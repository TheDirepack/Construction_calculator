"""Local SAM 3 "find more like these" for the labeler (ggml / Vulkan, no PyTorch).

The labeler passes boxes the user already drew for one device class (positive
exemplars) and boxes the user rejected (negative exemplars). SAM 3 only accepts
exemplars drawn on the image it is searching, so every 1008 px tile is built as
a canvas: the page content on top, a strip of pasted exemplar crops at the
bottom. Exemplar boxes point at the strip; detections inside the strip are
discarded. Detections come back as pending proposals, never as verified labels.

The model runs in a persistent ``sam3-worker`` process (see
``ml/symbol-detector/sam3_local/README.md`` for building it) so the weights are
loaded once per session of use; it is stopped after a few idle minutes.
"""
from __future__ import annotations

import os
import subprocess
import tempfile
import threading
from pathlib import Path

import cv2
import numpy as np

from blueprint_symbols.idle_release import IdleRelease

CANVAS = 1008                 # SAM 3 input size; fed unscaled so boxes stay exact
STRIP_MAX = 300               # tallest exemplar strip
CONTEXT = 6                   # px of surrounding drawing kept around each exemplar
TILE_OVERLAP = 160
MAX_POSITIVE = 6
MAX_NEGATIVE = 4

DEFAULT_ROOT = Path(os.environ.get("BPS_SAM3_ROOT", Path.home() / "sam3_local"))


class Sam3Unavailable(RuntimeError):
    pass


def default_paths() -> tuple[Path, Path]:
    binary = Path(os.environ.get("BPS_SAM3_WORKER", DEFAULT_ROOT / "src/sam3cpp/build/sam3-worker"))
    model = Path(os.environ.get("BPS_SAM3_MODEL", DEFAULT_ROOT / "models/sam3-image-q8_0.gguf"))
    return binary, model


def availability() -> dict:
    binary, model = default_paths()
    tensor_map = Path(str(model) + ".tensor_map.json")     # the loader needs it beside the weights
    ok = (binary.is_file() and model.is_file() and tensor_map.is_file()
          and model.stat().st_size > 1_000_000_000)
    return {"available": ok, "worker": str(binary), "model": str(model)}


class Sam3Worker:
    """One long-lived ggml process; requests are serialized."""

    def __init__(self, binary: Path, model: Path, *, cpu: bool = False):
        self._lock = threading.Lock()
        cmd = [str(binary), str(model)] + (["--cpu"] if cpu else [])
        # Keep every GPU submission short. On an integrated GPU one long submission trips the
        # kernel's ~10 s gfx-ring timeout, which resets the GPU and ends in "ErrorDeviceLost".
        env = dict(os.environ)
        env.setdefault("GGML_VK_NODES_PER_SUBMIT", "12")
        env.setdefault("GGML_VK_MUL_MAT_BYTES_PER_SUBMIT", "16000000")
        env.setdefault("SAM3_TRACE", "1")
        log_path = Path(os.environ.get("BPS_SAM3_LOG", Path(tempfile.gettempdir()) / "sam3_worker.log"))
        self._log = open(log_path, "a", buffering=1)          # stage timings; shows where a GPU hang happened
        self._proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, env=env,
                                      stderr=self._log, text=True, bufsize=1)
        first = self._proc.stdout.readline().strip()
        if first != "READY":
            self.close()
            raise Sam3Unavailable(f"sam3-worker did not start (said {first!r})")

    def run(self, image_path: str, threshold: float, boxes: list[tuple[float, float, float, float, int]]):
        req = [f"RUN {image_path} {threshold:.3f} {len(boxes)}"]
        req += [f"{b[0]:.2f} {b[1]:.2f} {b[2]:.2f} {b[3]:.2f} {int(b[4])}" for b in boxes]
        _WORKER_IDLE.touch()
        with self._lock:
            if self._proc.poll() is not None:
                raise Sam3Unavailable("sam3-worker exited")
            self._proc.stdin.write("\n".join(req) + "\n")
            self._proc.stdin.flush()
            dets = []
            while True:
                line = self._proc.stdout.readline()
                if not line:
                    raise Sam3Unavailable("sam3-worker closed its output")
                parts = line.split()
                if not parts:
                    continue
                if parts[0] == "END":
                    return dets
                if parts[0] == "ERR":
                    raise Sam3Unavailable(line.strip())
                if parts[0] == "DET":
                    dets.append((float(parts[1]), *map(float, parts[2:6])))

    def close(self) -> None:
        try:
            if self._proc.poll() is None:
                self._proc.stdin.write("QUIT\n")
                self._proc.stdin.flush()
                self._proc.wait(timeout=5)
        except Exception:
            self._proc.kill()


_WORKER: Sam3Worker | None = None
_WORKER_LOCK = threading.Lock()


def _release_worker() -> None:
    global _WORKER
    with _WORKER_LOCK:
        worker, _WORKER = _WORKER, None
    if worker is not None:
        with worker._lock:                      # let a request in progress finish first
            worker.close()


_WORKER_IDLE = IdleRelease(_release_worker)


def get_worker() -> Sam3Worker:
    global _WORKER
    _WORKER_IDLE.touch()
    with _WORKER_LOCK:
        if _WORKER is not None and _WORKER._proc.poll() is None:
            return _WORKER
        info = availability()
        if not info["available"]:
            raise Sam3Unavailable(
                f"Local SAM 3 is not set up (need {info['worker']} and {info['model']}); "
                "see ml/symbol-detector/sam3_local/README.md")
        _WORKER = Sam3Worker(Path(info["worker"]), Path(info["model"]),
                             cpu=os.environ.get("BPS_SAM3_CPU") == "1")
        return _WORKER


def _iou(a, b) -> float:
    x0, y0, x1, y1 = max(a[0], b[0]), max(a[1], b[1]), min(a[2], b[2]), min(a[3], b[3])
    inter = max(0.0, x1 - x0) * max(0.0, y1 - y0)
    union = (a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - inter
    return inter / union if union > 0 else 0.0


def nms(dets: list[tuple[float, float, float, float, float]], iou_thr: float = 0.5):
    kept: list = []
    for d in sorted(dets, key=lambda d: -d[0]):
        if all(_iou(d[1:], k[1:]) < iou_thr for k in kept):
            kept.append(d)
    return kept


def _crop(image: np.ndarray, box) -> np.ndarray | None:
    h, w = image.shape[:2]
    x0, y0 = max(0, int(box[0]) - CONTEXT), max(0, int(box[1]) - CONTEXT)
    x1, y1 = min(w, int(box[2]) + CONTEXT), min(h, int(box[3]) + CONTEXT)
    if x1 - x0 < 4 or y1 - y0 < 4:
        return None
    return image[y0:y1, x0:x1]


def build_strip(image: np.ndarray, positives, negatives):
    """Pack exemplar crops into one strip. Returns (strip, [(box_in_strip, label)])."""
    items = []
    for label, boxes, cap in ((1, positives, MAX_POSITIVE), (0, negatives, MAX_NEGATIVE)):
        for box in list(boxes)[:cap]:
            crop = _crop(image, box)
            if crop is None or crop.shape[0] > STRIP_MAX - 8 or crop.shape[1] > CANVAS // 2:
                continue
            ctx_x = int(box[0]) - max(0, int(box[0]) - CONTEXT)
            ctx_y = int(box[1]) - max(0, int(box[1]) - CONTEXT)
            items.append((label, crop, ctx_x, ctx_y, box))
    if not items or not any(i[0] == 1 for i in items):
        return None, []
    strip_h = min(STRIP_MAX, max(c.shape[0] for _, c, *_ in items) + 8)
    strip = np.full((strip_h, CANVAS, 3), 255, np.uint8)
    placed, x = [], 4
    for label, crop, ctx_x, ctx_y, box in items:
        ch, cw = crop.shape[:2]
        if x + cw + 4 > CANVAS:
            break
        strip[4:4 + ch, x:x + cw] = crop
        bw, bh = box[2] - box[0], box[3] - box[1]
        placed.append(((x + ctx_x, 4 + ctx_y, x + ctx_x + bw, 4 + ctx_y + bh), label))
        x += cw + 14
    return strip, placed


def tile_origins(length: int, content: int) -> list[int]:
    if length <= content:
        return [0]
    step = content - TILE_OVERLAP
    starts = list(range(0, length - content, step))
    starts.append(length - content)
    return starts


def find_similar(image: np.ndarray, positives, negatives, *, threshold: float = 0.5,
                 progress=None, worker: Sam3Worker | None = None) -> tuple[list, dict]:
    """positives/negatives: lists of xyxy boxes in page pixels. Returns (dets, stats)
    where dets is [(score, x0, y0, x1, y1)] in page pixels."""
    strip, placed = build_strip(image, positives, negatives)
    if strip is None:
        raise ValueError("no usable positive exemplar boxes (too large or empty)")
    worker = worker or get_worker()
    h, w = image.shape[:2]
    content_h = CANVAS - strip.shape[0]
    xs, ys = tile_origins(w, CANVAS), tile_origins(h, content_h)
    exemplar_boxes = [(*b, label) for b, label in placed]
    dets: list = []
    total = len(xs) * len(ys)
    done = 0
    with tempfile.TemporaryDirectory(prefix="sam3_tile_") as tmp:
        path = os.path.join(tmp, "tile.png")
        for ty in ys:
            for tx in xs:
                canvas = np.full((CANVAS, CANVAS, 3), 255, np.uint8)
                piece = image[ty:ty + content_h, tx:tx + CANVAS]
                canvas[:piece.shape[0], :piece.shape[1]] = piece
                if (piece.min(axis=2) < 128).mean() < 0.0005:
                    done += 1                          # blank margin: nothing to find, ~45 s saved
                    if progress:
                        progress(done, total)
                    continue
                canvas[content_h:] = strip
                shifted = [(b[0], b[1] + content_h, b[2], b[3] + content_h, b[4]) for b in exemplar_boxes]
                cv2.imwrite(path, canvas)
                for score, x0, y0, x1, y1 in worker.run(path, threshold, shifted):
                    cy = (y0 + y1) / 2
                    if cy >= content_h or x1 <= x0 or y1 <= y0:
                        continue                      # inside the exemplar strip
                    box = (x0 + tx, y0 + ty, x1 + tx, y1 + ty)
                    if x0 >= piece.shape[1] or y0 >= piece.shape[0]:
                        continue                      # in the white padding past the page edge
                    dets.append((score, *box))
                done += 1
                if progress:
                    progress(done, total)
    # When SAM 3 answers with a part of the exemplars, that part is the evidence: whole-size boxes
    # then only add look-alikes that lack it (an empty rectangle next to a rectangle with a circle).
    candidates = part_candidates(dets, positives) or whole_object_candidates(dets, positives)
    kept = verify_by_template(image, candidates, positives, list(positives) + list(negatives))
    return nms(kept), {"tiles": total, "raw": len(dets), "candidates": len(candidates),
                       "verified": len(kept), "exemplars_used": len(placed)}


# SAM 3 was trained on photographs. On thin-line CAD symbols it often answers with one
# distinctive *part* (the circle inside a troffer) instead of the whole symbol. So its
# detections are only proposals: boxes of the right size are kept, small part detections
# are grown to the whole symbol using how the parts sit inside the user's own exemplars,
# and every candidate must then look like the exemplars (normalised cross-correlation) or
# it is dropped. A missed symbol is acceptable; a false one is not.
TEMPLATE_MIN_NCC = 0.70
ANCHOR_SIZE_TOL = (0.7, 1.4)


def _median_size(boxes) -> tuple[float, float]:
    return (float(np.median([b[2] - b[0] for b in boxes])),
            float(np.median([b[3] - b[1] for b in boxes])))


def whole_object_candidates(dets, positives) -> list[tuple[float, float, float, float]]:
    mw, mh = _median_size(positives)
    return [tuple(d[1:]) for d in dets
            if 0.4 * mw <= d[3] - d[1] <= 2.5 * mw and 0.4 * mh <= d[4] - d[2] <= 2.5 * mh]


def part_candidates(dets, positives) -> list[tuple[float, float, float, float]]:
    """Grow small detections to a whole symbol, using the part SAM 3 finds inside each exemplar."""
    anchors = []
    for box in positives:
        inside = [d for d in dets
                  if box[0] <= (d[1] + d[3]) / 2 <= box[2] and box[1] <= (d[2] + d[4]) / 2 <= box[3]
                  and (d[3] - d[1]) < 0.8 * (box[2] - box[0]) and (d[4] - d[2]) < 0.8 * (box[3] - box[1])]
        if not inside:
            continue
        d = max(inside, key=lambda d: d[0])
        w, h = d[3] - d[1], d[4] - d[2]
        anchors.append(((box[0] - d[1]) / w, (box[1] - d[2]) / h, (box[2] - d[1]) / w, (box[3] - d[2]) / h, w, h))
    if not anchors:
        return []
    ox0, oy0, ox1, oy1, aw, ah = np.median(np.array(anchors), axis=0)
    out = []
    for d in dets:
        w, h = d[3] - d[1], d[4] - d[2]
        if ANCHOR_SIZE_TOL[0] <= w / aw <= ANCHOR_SIZE_TOL[1] and ANCHOR_SIZE_TOL[0] <= h / ah <= ANCHOR_SIZE_TOL[1]:
            out.append((d[1] + ox0 * w, d[2] + oy0 * h, d[1] + ox1 * w, d[2] + oy1 * h))
    return out


def verify_by_template(image: np.ndarray, candidates, positives, exclude, *, pad: int = 4):
    """Keep candidates whose pixels match the median exemplar. Drops ones on top of known boxes."""
    gray = cv2.cvtColor(image, cv2.COLOR_BGR2GRAY) if image.ndim == 3 else image
    crops = []
    for b in positives:
        c = gray[max(0, int(b[1])):int(b[3]), max(0, int(b[0])):int(b[2])]
        if c.size:
            crops.append(c)
    if not crops:
        return []
    tw = int(round(np.median([c.shape[1] for c in crops])))
    th = int(round(np.median([c.shape[0] for c in crops])))
    if tw < 4 or th < 4:
        return []
    template = np.median(np.stack([cv2.resize(c, (tw, th), interpolation=cv2.INTER_AREA) for c in crops]),
                         axis=0).astype(np.uint8)
    h, w = gray.shape[:2]
    kept = []
    for box in candidates:
        if any(_iou(box, e) > 0.5 for e in exclude):
            continue
        cx, cy = (box[0] + box[2]) / 2, (box[1] + box[3]) / 2
        x0, y0 = int(round(cx - tw / 2)), int(round(cy - th / 2))
        wx0, wy0, wx1, wy1 = max(0, x0 - pad), max(0, y0 - pad), min(w, x0 + tw + pad), min(h, y0 + th + pad)
        window = gray[wy0:wy1, wx0:wx1]
        if window.shape[0] < th or window.shape[1] < tw:
            continue
        res = cv2.matchTemplate(window, template, cv2.TM_CCOEFF_NORMED)
        _, score, _, loc = cv2.minMaxLoc(res)
        if not np.isfinite(score) or score < TEMPLATE_MIN_NCC:
            continue
        bx, by = wx0 + loc[0], wy0 + loc[1]
        kept.append((float(score), bx, by, bx + tw, by + th))
    return kept
