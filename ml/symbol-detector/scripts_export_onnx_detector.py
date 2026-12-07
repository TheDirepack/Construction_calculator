"""Export a verified blueprint-only Phase-2 detector checkpoint (.pt) to ONNX.

Runs strictly on CPU so training jobs on the GPU are undisturbed, checks
blueprint-only provenance via ``ssl_transfer.read_blueprint_weights``, exports
an ONNX graph alongside a metadata sidecar (``<output>.json``), and verifies
numerical parity against PyTorch using ``onnxruntime`` on CPU.

## Export contract for this architecture (``yolo26n-p2.yaml``)

The stock ``yolo26-p2.yaml`` sets ``end2end: True``, but Ultralytics only runs
the NMS-free one-to-one head when a caller explicitly selects it
(``model.end2end = args.nms is False``); a freshly built or trained
``YOLO26n-P2`` evaluates (``detect.end2end is False``) through the ordinary
one-to-many head, so that is the head this project trains, evaluates on real
pages (``real_page_eval.predict_full_page_torch``) and deploys
(``page_detector.LocalPageDetector``). The exported graph therefore carries
``output_layout: "xywh_cls_probs"``:

* ``output0`` has shape ``(batch, 4 + nc, num_anchors)`` with the anchor order
  of ``make_anchors`` at the model's four strides (P2/4, P3/8, P4/16, P5/32),
* rows ``0:4`` are already decoded to PIXEL ``cx, cy, w, h`` (anchor
  +/- DFL offsets scaled by stride) - no DFL or stride decode is left to the
  caller, and no NMS is baked in,
* rows ``4:`` are per-anchor SIGMOID class probabilities; NMS, the max-class
  selection and ``conf`` filtering happen in post-processing
  (``page_detector.decode_onnx_tile_outputs``, which matches
  ``ultralytics.utils.nms.non_max_suppression`` box-for-box).

The batch axis is dynamic. Exports are verified at batch sizes above 1 (not
only the single image used to trace), because a graph that silently collapses
the batch axis passes a one-image check and fails in deployment.

Parity is scale-aware: the box rows are pixel coordinates, so a single
absolute tolerance is meaningless (a 6e-3 px error at 512 px is fine, the same
error on a probability row is not). See ``PARITY_LIMITS``.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import sys
from pathlib import Path

import numpy as np

# Output layout written to the sidecar and read back by page_detector.
LAYOUT_XYWH_CLS_PROBS = "xywh_cls_probs"            # (4 + nc, anchors) pixel xywh + sigmoid probs
LAYOUT_END2END = "end2end_xyxy_score_cls"           # (max_det, 6) xyxy, score, cls (NMS-free)

# Scale-aware parity limits (see the module docstring). ``ratio`` is
# |pt - onnx| / (atol + rtol * |pt|) evaluated elementwise.
PARITY_LIMITS = {
    "box_atol_px": 5e-3,
    "box_rtol": 5e-5,
    "cls_atol": 2e-3,
    "cls_rtol": 0.0,
    "decoded_box_px": 1e-2,
    "decoded_score": 1e-3,
    "max_ratio": 1.0,
}
# Batch sizes the export is verified at (1 is the traced batch; >1 proves the
# dynamic batch axis really is per-image independent).
PARITY_BATCHES = (1, 2, 4)


def _sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _pad_crop(img: np.ndarray, imgsz: int, y0: int, x0: int) -> np.ndarray:
    crop = img[y0:y0 + imgsz, x0:x0 + imgsz]
    if crop.shape[0] != imgsz or crop.shape[1] != imgsz:
        pad = np.full((imgsz, imgsz, 3), 255, dtype=np.uint8)
        pad[:crop.shape[0], :crop.shape[1]] = crop
        crop = pad
    return crop


def _synthetic_tile(imgsz: int, seed: int) -> np.ndarray:
    """A deterministic, non-blank BGR tile: the parity probe with no real image."""
    import cv2

    img = np.full((imgsz, imgsz, 3), 248, dtype=np.uint8)
    step = max(16, imgsz // 4)
    for pos in range(step // 2, imgsz, step):
        cv2.line(img, (pos, 4), (pos, imgsz - 4), (30, 30, 30), 2)
        cv2.line(img, (4, pos), (imgsz - 4, pos), (30, 30, 30), 2)
    rng = np.random.default_rng(seed)
    for _ in range(3):
        cx = int(rng.integers(18, max(19, imgsz - 18)))
        cy = int(rng.integers(18, max(19, imgsz - 18)))
        cv2.circle(img, (cx, cy), int(rng.integers(6, 12)), (0, 0, 0), 2)
    return img


def _parity_tiles(imgsz: int, verify_image: Path | None, count: int) -> list[np.ndarray]:
    """``count`` deterministic, distinct ``imgsz`` square BGR tiles for the parity probe."""
    if verify_image is not None:
        import cv2

        img = cv2.imread(str(verify_image), cv2.IMREAD_COLOR)
        if img is None:
            raise FileNotFoundError(f"Could not read --verify-image: {verify_image}")
        h, w = img.shape[:2]
        tiles: list[np.ndarray] = []
        shift = max(1, imgsz // 2)
        for i in range(count):
            y0 = min((i // 2) * shift, max(0, h - imgsz)) if h > imgsz else max(0, (h - imgsz) // 2)
            x0 = min((i % 2) * shift, max(0, w - imgsz)) if w > imgsz else max(0, (w - imgsz) // 2)
            tiles.append(_pad_crop(img, imgsz, y0, x0))
        if any(not np.array_equal(t, tiles[0]) for t in tiles[1:]):
            return tiles[:count]
    return [_synthetic_tile(imgsz, seed=1000 + i) for i in range(count)]


def _to_tensor(tiles: list[np.ndarray]) -> np.ndarray:
    """BGR tiles -> the model's NCHW float32 RGB input in [0, 1]."""
    return np.ascontiguousarray(
        np.stack([t[:, :, ::-1].astype(np.float32).transpose(2, 0, 1) / 255.0 for t in tiles],
                 axis=0),
        dtype=np.float32,
    )


def _deterministic_test_tensor(imgsz: int, verify_image: Path | None = None) -> np.ndarray:
    return _to_tensor(_parity_tiles(imgsz, verify_image, 1))


def _cutoff(raw) -> float | None:
    if isinstance(raw, (int, float)) and not isinstance(raw, bool) and 0.05 < float(raw) < 1.0:
        return round(float(raw), 4)
    return None


def _compact_set(rep) -> dict | None:
    """A page set's report without its full sweep (``real_page_eval._set_report``)."""
    if not isinstance(rep, dict):
        return None
    keep = ("role", "used_for_selection", "evaluated", "reason", "documents", "blank_pages",
            "complete_pages", "available_blank_pages", "available_complete_pages", "truth_symbols",
            "blank_max_conf", "at_chosen", "at_class_cutoffs", "blank_fp_classes_by_cutoff", "per_document")
    return {k: rep[k] for k in keep if k in rep}


def real_eval_metadata(real_eval: dict | None) -> dict:
    """ONNX sidecar fields from a checkpoint's ``real_eval`` (``real_page_eval``).

    ``recommended_confidence`` is the cutoff the SELECTION pages chose, which
    clears the highest blank-page score by the configured margin
    (``recommended_confidence_source`` says how it was obtained; checkpoints
    from before the selection/test split fall back to their margin-free
    ``best_threshold``). ``recommended_class_confidence`` holds per-class
    cutoffs (zero blank-page false detections on the selection pages), to be
    applied as ``recommended_class_confidence.get(cls, recommended_class_base_confidence)``;
    a value above 1 disables the class. In ``real_eval_summary`` only
    ``selection`` (and the legacy top-level numbers) chose anything; ``test``,
    ``cross_document`` and ``stress`` are reported only."""
    out = {
        "recommended_confidence": None,
        "recommended_confidence_source": None,
        "recommended_class_base_confidence": None,
        "recommended_class_confidence": None,
        "real_eval_summary": None,
    }
    if real_eval is None:
        return out
    summary = {
        "epoch": real_eval.get("epoch"),
        "real_score": real_eval.get("real_score"),
        "blank_pages": real_eval.get("blank_pages"),
        "complete_pages": real_eval.get("complete_pages"),
        "best_threshold": real_eval.get("best_threshold"),
        "at_blank_fp_budget": real_eval.get("at_blank_fp_budget"),
        "at_zero_blank_fp": real_eval.get("at_zero_blank_fp"),
    }
    if "recommended_confidence" in real_eval:           # selection/test-split evaluation
        summary.update({
            "scores_used_for_selection": "selection",
            "metrics_scope": real_eval.get("metrics_scope"),
            "page_pool": real_eval.get("page_pool"),
            "val_test_independent": real_eval.get("val_test_independent"),
            "eligible": real_eval.get("eligible"),
            "selection_tier": real_eval.get("selection_tier"),
            "selection_note": real_eval.get("selection_note"),
            "chosen_threshold": real_eval.get("chosen_threshold"),
            "margin": real_eval.get("margin"),
            "min_recall": real_eval.get("min_recall"),
            "blank_max_conf": real_eval.get("blank_max_conf"),
            "blank_margin_gap": real_eval.get("blank_margin_gap"),
            "margin_ok": real_eval.get("margin_ok"),
            "per_class_point": real_eval.get("per_class_point"),
            "blank_max_by_class": real_eval.get("blank_max_by_class"),
            "selection": _compact_set(real_eval.get("selection")),
            "test": _compact_set(real_eval.get("test")),
            "cross_document": _compact_set(real_eval.get("cross_document")),
            "stress": real_eval.get("stress"),
        })
        rec = _cutoff(real_eval.get("recommended_confidence")) if real_eval.get("eligible") else None
        out["recommended_confidence"] = rec
        if rec is not None:
            out["recommended_confidence_source"] = (
                "selection_pages_with_blank_margin" if real_eval.get("margin_ok")
                else "selection_pages_margin_not_reached")
        base = _cutoff(real_eval.get("recommended_class_base_confidence"))
        classes = real_eval.get("recommended_class_confidence")
        if rec is not None and base is not None and isinstance(classes, dict):
            out["recommended_class_base_confidence"] = base
            out["recommended_class_confidence"] = {
                str(k): round(float(v), 4) for k, v in classes.items()
                if isinstance(v, (int, float)) and not isinstance(v, bool)}
    else:                                               # older checkpoint: no margin, no split
        best_th = real_eval.get("best_threshold") if isinstance(real_eval.get("best_threshold"), dict) else {}
        rec = _cutoff(best_th.get("threshold"))
        if rec is not None and rec < 0.999:
            out["recommended_confidence"] = rec
            out["recommended_confidence_source"] = "legacy_best_threshold_no_margin_no_test_split"
    out["real_eval_summary"] = summary
    return out


def validate_promotion_metadata(meta: dict) -> None:
    """Guard the latest-model pointer; diagnostic ONNX exports remain available.

    Two independent gates: the checkpoint must have earned promotion on the
    held-out real pages, and an ONNX sidecar (when one is present) must be an
    honest export of THIS architecture - verified at a dynamic batch above 1,
    scale-aware parity within tolerance, and the decoding deployment performs
    returning the same detections as PyTorch. A sidecar that says it runs the
    NMS-free head this project never trains, or that was only parity-checked
    on the single traced image, is not a promotable artifact.
    """
    summary = meta.get("real_eval_summary") or {}
    if summary.get("margin_ok") is not True and summary.get("page_pool") == "real_holdout":
        raise ValueError(
            "model promotion requires a cutoff that clears the blank-page "
            "maximum by the margin (margin_ok)"
        )
    if (summary.get("eligible") is not True
            or summary.get("page_pool") != "real_holdout"
            or summary.get("val_test_independent") is not True
            or _cutoff(meta.get("recommended_confidence")) is None):
        raise ValueError("model promotion requires eligible independent held-out real-page evaluation")
    for name in ("test", "cross_document"):
        report = summary.get(name) or {}
        if report.get("evaluated") is not True or not report.get("truth_symbols"):
            raise ValueError(f"model promotion requires positive real {name} evaluation")

    # --- export contract (only checked when the metadata carries it) ---
    end2end = meta.get("end2end")
    layout = meta.get("output_layout")
    if "output_layout" in meta:
        if (layout == LAYOUT_END2END) != (end2end is True):
            raise ValueError(
                f"inconsistent export metadata: end2end={end2end!r} with layout={layout!r}"
            )
        if meta.get("kind") == "blueprint_only_detector_onnx_yolo26n_p2" and end2end is True:
            raise ValueError(
                "this project trains, evaluates and deploys the one-to-many head; an "
                f"{LAYOUT_END2END} export is not a promotable artifact"
            )
        if layout not in (LAYOUT_XYWH_CLS_PROBS, LAYOUT_END2END):
            raise ValueError(f"unknown output_layout={layout!r}")
    if "parity_max_abs_diff" in meta:
        if not np.isfinite(float(meta["parity_max_abs_diff"])):
            raise ValueError("non-finite ONNX parity difference")
        tolerance = meta.get("parity_tolerance") or PARITY_LIMITS
        if float(meta["parity_box_max_abs_diff"]) > tolerance["box_atol_px"] + \
                tolerance["box_rtol"] * float(meta.get("imgsz") or 0) * 2.0:
            raise ValueError("ONNX box parity difference exceeds the documented tolerance")
        if float(meta["parity_cls_max_abs_diff"]) > tolerance["cls_atol"]:
            raise ValueError("ONNX class-probability parity difference exceeds tolerance")
    if "parity_batches" in meta:
        batches = meta.get("parity_batches") or []
        if not any(int(b) > 1 for b in batches):
            raise ValueError("ONNX export was not parity-verified at a dynamic batch above 1")
    if meta.get("parity_detections_match") is False:
        raise ValueError("ONNX export decodes to different detections than PyTorch")


def _worst_ratio(diff: np.ndarray, values: np.ndarray, atol: float, rtol: float) -> float:
    """Largest |diff| / (atol + rtol * |values|); 1.0 is the pass/fail boundary."""
    if diff.size == 0:
        return 0.0
    scale = atol + rtol * np.abs(values)
    return float((diff / np.maximum(scale, np.finfo(np.float64).tiny)).max())


def _match_detections(
    a: list[tuple[tuple[float, float, float, float], int, float]],
    b: list[tuple[tuple[float, float, float, float], int, float]],
    *,
    box_px: float,
    score: float,
) -> bool:
    """Whether two decoded detection lists are the same multiset.

    Compared per detection, not per row: near-tied neighbouring anchors with
    numerically identical boxes can swap order between FP32 runtimes (the same
    happens inside Ultralytics' own NMS), and the order carries no meaning.
    Every detection of each list must still be present in the other with the
    same class, a box within ``box_px`` and a score within ``score``.
    """
    if len(a) != len(b):
        return False
    remaining = list(b)
    for det in a:
        box, cls_id, sc = det
        best = None
        best_key = None
        for i, other in enumerate(remaining):
            if other[1] != cls_id:
                continue
            dist = float(np.abs(np.asarray(other[0]) - np.asarray(box)).max())
            key = (dist, abs(other[2] - sc))
            if best_key is None or key < best_key:
                best, best_key = i, key
        if best is None or best_key[0] > box_px or best_key[1] > score:
            return False
        remaining.pop(best)
    return not remaining


def _parity_report(
    pt_out: np.ndarray,
    ort_out: np.ndarray,
    *,
    layout: str,
    confidence: float,
    limits: dict | None = None,
) -> dict:
    """Scale-aware PyTorch-vs-ONNX comparison plus a decoded-detection check.

    For the raw layout rows 0:4 are pixel xywh and rows 4: are probabilities,
    so each part is judged against its own tolerance. The decoded-detection
    comparison is what deployment actually depends on: the same tiles must
    produce the same boxes and classes through ``decode_onnx_tile_outputs``.
    """
    limits = dict(PARITY_LIMITS if limits is None else limits)
    from blueprint_symbols.page_detector import decode_onnx_tile_outputs

    if pt_out.shape != ort_out.shape:
        raise RuntimeError(f"ONNX output shape {ort_out.shape} != PyTorch {pt_out.shape}")
    if not np.isfinite(ort_out).all() or not np.isfinite(pt_out).all():
        raise RuntimeError("non-finite outputs in the parity check")
    diff = np.abs(pt_out.astype(np.float64) - ort_out.astype(np.float64))
    cls_start = 0 if layout == LAYOUT_XYWH_CLS_PROBS else None
    if cls_start is not None:
        box_ratio = _worst_ratio(diff[:, :4], pt_out[:, :4],
                                 limits["box_atol_px"], limits["box_rtol"])
        cls_ratio = _worst_ratio(diff[:, 4:], pt_out[:, 4:],
                                 limits["cls_atol"], limits["cls_rtol"])
        box_abs = float(diff[:, :4].max())
        cls_abs = float(diff[:, 4:].max())
    else:                                   # end-to-end: xyxy pixels, score, class per row
        box_ratio = _worst_ratio(diff, pt_out, limits["box_atol_px"], limits["box_rtol"])
        cls_ratio = box_ratio
        box_abs = float(diff.max())
        cls_abs = 0.0
    worst = max(box_ratio, cls_ratio)

    probe_confidence = float(confidence)
    ort_dets = decode_onnx_tile_outputs(ort_out[0], confidence=probe_confidence,
                                        output_layout=layout)
    pt_dets = decode_onnx_tile_outputs(pt_out[0], confidence=probe_confidence,
                                       output_layout=layout)
    detections_match = _match_detections(ort_dets, pt_dets,
                                        box_px=limits["decoded_box_px"],
                                        score=limits["decoded_score"])
    return {
        "box_max_abs_diff": box_abs,
        "cls_max_abs_diff": cls_abs,
        "box_ratio": box_ratio,
        "cls_ratio": cls_ratio,
        "worst_ratio": worst,
        "max_abs_diff": float(diff.max()),
        "probe_confidence": probe_confidence,
        "probe_detection_count": len(ort_dets),
        "detections_match": bool(detections_match),
    }


def export_onnx_detector(
    weights: Path,
    *,
    output: Path | None = None,
    imgsz: int = 512,
    opset: int = 17,
    verify_image: Path | None = None,
    parity_batches: tuple[int, ...] = PARITY_BATCHES,
    parity_confidence: float = 0.05,
) -> dict:
    import onnxruntime as ort
    import torch
    from ultralytics import YOLO

    from blueprint_symbols.ssl_transfer import ARCHITECTURE, DETECTOR_KIND, read_blueprint_weights

    weights = Path(weights).resolve()
    if imgsz < 128 or imgsz % 32:
        raise ValueError(f"invalid imgsz={imgsz}: expected positive multiple of 32")

    payload = read_blueprint_weights(weights)
    if payload.get("kind") != DETECTOR_KIND:
        raise ValueError(
            f"Expected a Phase-2 detector checkpoint ({DETECTOR_KIND}), got {payload.get('kind')!r}"
        )

    out_onnx = Path(output).resolve() if output is not None else weights.with_suffix(".onnx")
    out_onnx.parent.mkdir(parents=True, exist_ok=True)
    out_meta = Path(f"{out_onnx}.json")
    pt_sha = _sha256(weights)
    names = {str(k): str(v) for k, v in payload["names"].items()}
    num_classes = len(names)

    yolo = YOLO(str(weights))
    model = yolo.model.float().eval().cpu()
    model.fuse()
    detect = model.model[-1]
    end2end = bool(getattr(detect, "end2end", False) or getattr(model, "end2end", False))
    layout = LAYOUT_END2END if end2end else LAYOUT_XYWH_CLS_PROBS
    detect.export = True

    class _SingleOutputWrapper(torch.nn.Module):
        def __init__(self, inner: torch.nn.Module) -> None:
            super().__init__()
            self.inner = inner

        def forward(self, x: torch.Tensor) -> torch.Tensor:
            out = self.inner(x)
            return out[0] if isinstance(out, (tuple, list)) else out

    wrapper = _SingleOutputWrapper(model).eval().cpu()
    dummy = torch.zeros(1, 3, imgsz, imgsz, dtype=torch.float32)

    batches = tuple(sorted({max(1, int(b)) for b in parity_batches}))
    if batches[0] != 1 or any(b < 2 for b in batches[1:]):
        raise ValueError("parity batches must start at 1 and then contain sizes above 1")
    max_batch = batches[-1]
    probe_tiles = _parity_tiles(imgsz, verify_image, max_batch)

    tmp_onnx = out_onnx.with_name(f".{out_onnx.name}.{os.getpid()}.tmp")
    try:
        with torch.no_grad():
            torch.onnx.export(
                wrapper,
                dummy,
                str(tmp_onnx),
                input_names=["images"],
                output_names=["output0"],
                dynamic_axes={"images": {0: "batch"}, "output0": {0: "batch"}},
                opset_version=opset,
                dynamo=False,
            )

        sess = ort.InferenceSession(str(tmp_onnx), providers=["CPUExecutionProvider"])
        tiles_tensor = _to_tensor(probe_tiles)
        with torch.no_grad():
            pt_single = [wrapper(torch.from_numpy(tiles_tensor[i:i + 1])).cpu().numpy()
                         for i in range(max_batch)]
        ort_single = [sess.run(["output0"], {"images": tiles_tensor[i:i + 1]})[0]
                      for i in range(max_batch)]

        ort_out = ort_single[0]
        for bs in batches:
            chunk = np.ascontiguousarray(tiles_tensor[:bs], dtype=np.float32)
            with torch.no_grad():
                pt_batch = wrapper(torch.from_numpy(chunk)).cpu().numpy()
            ort_batch = sess.run(["output0"], {"images": chunk})[0]
            if pt_batch.shape != ort_batch.shape:
                raise RuntimeError(
                    f"ONNX batch {bs} output shape {ort_batch.shape} != PyTorch {pt_batch.shape}"
                )
            if bs >= 2:
                # A dynamic batch axis must deliver per-image results, not one
                # broadcast image: every element of a batch differs, and each
                # equals the same image run alone.
                for i in range(bs):
                    if np.array_equal(ort_batch[i], ort_batch[(i + 1) % bs]):
                        raise RuntimeError(
                            f"ONNX batch {bs} repeats image {i}: the dynamic batch axis is inert"
                        )
                    invariance = _worst_ratio(
                        np.abs(ort_batch[i] - ort_single[i]), ort_single[i],
                        PARITY_LIMITS["box_atol_px"], PARITY_LIMITS["box_rtol"])
                    if invariance >= PARITY_LIMITS["max_ratio"]:
                        raise RuntimeError(
                            f"ONNX batch {bs} image {i} differs from its single-image run: "
                            f"worst ratio {invariance:.4g} >= 1"
                        )
            report = _parity_report(pt_batch, ort_batch, layout=layout,
                                    confidence=parity_confidence)
            if report["worst_ratio"] >= PARITY_LIMITS["max_ratio"]:
                raise RuntimeError(
                    f"ONNX parity check failed at batch {bs}: box abs "
                    f"{report['box_max_abs_diff']:.4g} px (ratio {report['box_ratio']:.4g}), "
                    f"cls abs {report['cls_max_abs_diff']:.4g} (ratio {report['cls_ratio']:.4g}); "
                    f"decoded detections match: {report['detections_match']}"
                )
            if not report["detections_match"]:
                raise RuntimeError(
                    f"ONNX batch {bs} decodes to different detections than PyTorch at "
                    f"confidence {report['probe_confidence']}"
                )
            parity = report

        epoch_0idx = payload.get("epoch")
        real_eval = payload.get("real_eval") if isinstance(payload.get("real_eval"), dict) else None
        eval_meta = real_eval_metadata(real_eval)
        if isinstance(epoch_0idx, int) and epoch_0idx >= 0:
            epoch_1idx = int(epoch_0idx) + 1
        elif isinstance((real_eval or {}).get("epoch"), int):
            epoch_1idx = int(real_eval["epoch"])
        else:
            epoch_1idx = None
        meta = {
            "format_version": 1,
            "kind": "blueprint_only_detector_onnx_yolo26n_p2",
            "architecture": ARCHITECTURE,
            "imgsz": imgsz,
            "stride": [int(v) for v in model.stride],
            "end2end": end2end,
            "output_layout": layout,
            "output_shape": list(ort_out.shape),
            "classes": num_classes,
            "num_anchors": int(ort_out.shape[2]) if ort_out.ndim == 3 else None,
            "names": names,
            "source_checkpoint": str(weights),
            "source_pt_sha256": pt_sha,
            "onnx_sha256": _sha256(tmp_onnx),
            "epoch_0idx": epoch_0idx,
            "epoch": epoch_1idx,
            "best_fitness": payload.get("best_fitness"),
            **eval_meta,
            "parity_batches": [int(b) for b in batches],
            "parity_probe_confidence": parity["probe_confidence"],
            "parity_probe_detections": parity["probe_detection_count"],
            "parity_detections_match": parity["detections_match"],
            "parity_box_max_abs_diff": parity["box_max_abs_diff"],
            "parity_cls_max_abs_diff": parity["cls_max_abs_diff"],
            "parity_max_abs_diff": parity["max_abs_diff"],
            "parity_tolerance": {k: v for k, v in PARITY_LIMITS.items()},
        }
        # The export IS the promotion: validate BEFORE committing either the .onnx
        # or its sidecar so an ineligible checkpoint never writes a deployable file.
        validate_promotion_metadata(meta)
        os.replace(tmp_onnx, out_onnx)
        tmp_meta = out_meta.with_name(f".{out_meta.name}.{os.getpid()}.tmp")
        tmp_meta.write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")
        os.replace(tmp_meta, out_meta)
    except Exception:
        if tmp_onnx.exists():
            tmp_onnx.unlink()
        raise
    return {
        "onnx": str(out_onnx),
        "metadata": str(out_meta),
        "classes": num_classes,
        "epoch": meta["epoch"],
        "best_fitness": meta["best_fitness"],
        "end2end": end2end,
        "output_layout": layout,
        "output_shape": meta["output_shape"],
        "names": names,
        "recommended_confidence": meta["recommended_confidence"],
        "recommended_confidence_source": meta["recommended_confidence_source"],
        "parity_batches": meta["parity_batches"],
        "parity_probe_confidence": parity["probe_confidence"],
        "parity_probe_detections": parity["probe_detection_count"],
        "parity_detections_match": parity["detections_match"],
        "parity_box_max_abs_diff": parity["box_max_abs_diff"],
        "parity_cls_max_abs_diff": parity["cls_max_abs_diff"],
        "parity_max_abs_diff": parity["max_abs_diff"],
    }


def main(argv: list[str] | None = None) -> int:
    os.environ["CUDA_VISIBLE_DEVICES"] = ""
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--weights", type=Path, required=True, help="Blueprint-only Phase-2 best.pt checkpoint")
    p.add_argument("--output", type=Path, default=None, help="Output .onnx path (default: <weights>.onnx)")
    p.add_argument("--imgsz", type=int, default=512)
    p.add_argument("--opset", type=int, default=17)
    p.add_argument("--verify-image", type=Path, default=None, help="Optional real image crop for parity check")
    args = p.parse_args(argv)
    report = export_onnx_detector(
        args.weights,
        output=args.output,
        imgsz=args.imgsz,
        opset=args.opset,
        verify_image=args.verify_image,
    )
    print(json.dumps(report, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
