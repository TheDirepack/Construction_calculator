"""Compare raw tile detections between the ONNX and PyTorch full-page paths."""
from __future__ import annotations

import sys
from pathlib import Path

import numpy as np
import torch

sys.path.insert(0, "/home/max/Projects/blueprint-symbols/work/_sb_exp")

TEST_NAMES = {0: "receptacle.duplex", 1: "switch.single_pole", 2: "luminaire.recessed_downlight"}


def _make_blueprint_tile(size: int, seed: int) -> np.ndarray:
    import cv2
    rng = np.random.default_rng(seed)
    img = np.full((size, size, 3), 248, dtype=np.uint8)
    step = max(16, size // 4)
    for pos in range(step // 2, size, step):
        cv2.line(img, (pos, 4), (pos, size - 4), (30, 30, 30), 2)
        cv2.line(img, (4, pos), (size - 4, pos), (30, 30, 30), 2)
    for _ in range(3):
        cx = int(rng.integers(18, size - 18))
        cy = int(rng.integers(18, size - 18))
        cv2.circle(img, (cx, cy), int(rng.integers(6, 12)), (0, 0, 0), 2)
    return img


def _make_nonblank_page(size: int = 256) -> np.ndarray:
    import cv2
    img = np.full((size, size, 3), 248, dtype=np.uint8)
    for pos in range(24, size, 32):
        cv2.line(img, (pos, 4), (pos, size - 4), (25, 25, 25), 2)
        cv2.line(img, (4, pos), (size - 4, pos), (25, 25, 25), 2)
    for cy in (48, 128, 208):
        for cx in (48, 128, 208):
            cv2.circle(img, (cx, cy), 10, (0, 0, 0), 2)
            cv2.rectangle(img, (cx - 14, cy - 14), (cx + 14, cy + 14), (40, 40, 40), 1)
    return img


def _set_detecting_head(model, imgsz: int = 128, box_bias: float = 6.0,
                        cls_spread: float = 0.5) -> None:
    detect = model.model[-1]
    with torch.no_grad():
        for box_head in detect.cv2:
            box_head[-1].bias[:] = box_bias
        for cls_head in detect.cv3:
            cls_head[-1].bias[:] = -6.0
            cls_head[-1].bias[0] = 2.0
        model.eval()
        feats = {}
        handle = detect.register_forward_pre_hook(lambda m, a: feats.setdefault("x", a[0]))
        try:
            probe = _make_blueprint_tile(imgsz, 7)
            probe_np = np.ascontiguousarray(
                probe[:, :, ::-1].astype(np.float32).transpose(2, 0, 1)[None] / 255.0,
                dtype=np.float32)
            with torch.inference_mode():
                model(torch.from_numpy(probe_np))
        finally:
            handle.remove()
        for i, cls_head in enumerate(detect.cv3):
            hidden = cls_head[1](cls_head[0](feats["x"][i]))
            proj = (cls_head[-1].weight[0:1] * hidden).sum(dim=1)
            spread = float(proj.std())
            if spread > 0:
                cls_head[-1].weight[0:1] *= cls_spread / spread


def _fixture(tmp_path: Path) -> Path:
    import copy
    import json as _json
    from blueprint_symbols.partial_yolo import PartialDetectionModel
    torch.manual_seed(2026)
    model = PartialDetectionModel("yolo26n-p2.yaml", nc=3, verbose=False)
    model.names = dict(TEST_NAMES)
    _set_detecting_head(model)
    ckpt = copy.deepcopy(model).eval().cpu()
    ckpt.criterion = None
    path = tmp_path / "best_real.pt"
    torch.save({"epoch": 4, "best_fitness": 0.75, "model": ckpt, "names": {str(k): v for k, v in TEST_NAMES.items()},
                "train_args": {"model": "yolo26n-p2.yaml", "pretrained": False},
                "real_eval": {"epoch": 5, "recommended_confidence": 0.45, "eligible": True,
                              "page_pool": "real_holdout", "val_test_independent": True,
                              "metrics_scope": "selection only", "selection_tier": 2,
                              "margin": 0.05, "margin_ok": True, "min_recall": 0.05,
                              "blank_pages": 2, "complete_pages": 2,
                              "chosen_threshold": {"threshold": 0.45}, "real_score": 0.75,
                              "recommended_class_base_confidence": 0.45,
                              "recommended_class_confidence": {"receptacle.duplex": 0.45},
                              "selection": {"evaluated": True, "truth_symbols": 10,
                                            "role": "selection"},
                              "test": {"evaluated": True, "truth_symbols": 10, "role": "test"},
                              "cross_document": {"evaluated": True, "truth_symbols": 12,
                                                 "role": "cross_document"}}}, path)
    return path


def test_raw_diff(tmp_path):
    import cv2
    from blueprint_symbols import real_page_eval
    from blueprint_symbols.page_detector import LocalPageDetector
    from scripts_export_onnx_detector import export_onnx_detector

    ckpt = _fixture(tmp_path)
    from ultralytics import YOLO
    pt = YOLO(str(ckpt)).model.float().eval().cpu()
    pt.fuse()
    pt.model[-1].export = True
    page = _make_nonblank_page(256)
    cv2.imwrite(str(tmp_path / "v.png"), page[:128, :128])
    export_onnx_detector(ckpt, output=tmp_path / "d.onnx", imgsz=128,
                         verify_image=tmp_path / "v.png")
    det = LocalPageDetector(tmp_path / "d.onnx")

    onnx_raw, onnx_tiles, info = det.collect_raw_detections(page, confidence=0.05, overlap=32)
    # replicate the PyTorch path's raw detections (predict_full_page_torch merges
    # internally, so rebuild its raw list the same way)
    from blueprint_symbols.multiscale import plan_pyramid_tiles
    from blueprint_symbols.page_detector import tile_raw_detections
    pt_raw = []
    tiles = plan_pyramid_tiles(page.shape[1], page.shape[0], tile_size=128, overlap=32,
                               source_scales=(1.0,))
    for start in range(0, len(tiles), 2):
        chunk = tiles[start:start + 2]
        batch_np = np.stack([
            LocalPageDetector._extract_tile_native(page, t)[:, :, ::-1].transpose(2, 0, 1)
            for t in chunk], axis=0)
        tensor = torch.from_numpy(np.ascontiguousarray(batch_np)).float() / 255.0
        with torch.inference_mode():
            out = pt(tensor)
        out = out[0] if isinstance(out, (tuple, list)) else out
        pred_np = out.float().cpu().numpy()
        for idx, tile in enumerate(chunk):
            from blueprint_symbols.page_detector import decode_onnx_tile_outputs
            dets = decode_onnx_tile_outputs(pred_np[idx], confidence=0.05,
                                            output_layout="xywh_cls_probs")
            pt_raw += tile_raw_detections(tile, dets, names=dict(TEST_NAMES),
                                          width=page.shape[1], height=page.shape[0],
                                          tile_index=start + idx)
    print("onnx raw:", len(onnx_raw), "pt raw:", len(pt_raw))
    def sig(d):
        return (d["tile_index"], tuple(round(v, 1) for v in d["bbox_xyxy"]),
                round(d["confidence"], 4))
    so = {sig(d) for d in onnx_raw}
    sp = {sig(d) for d in pt_raw}
    print("raw identical:", so == sp, "| only onnx:", len(so - sp), "| only pt:", len(sp - so))
    for x in sorted(so - sp)[:6]:
        print("   only onnx:", x)
    for x in sorted(sp - so)[:6]:
        print("   only pt  :", x)
    pt_dets, n_tiles = real_page_eval.predict_full_page_torch(
        pt, page, names=dict(TEST_NAMES), imgsz=128, overlap=32, confidence=0.05,
        batch_size=2, device=torch.device("cpu"), max_raw=None)
    print("tiles:", info["tiles"], "evaluated:", info["evaluated_tiles"], "pt tiles:", n_tiles)
    by_tile_onnx: dict = {}
    for d in onnx_raw:
        by_tile_onnx.setdefault(d.get("tile_index"), []).append(d)
    print("onnx raw per tile:", {k: len(v) for k, v in sorted(by_tile_onnx.items())})
    # scores distribution
    scores = sorted(d["confidence"] for d in onnx_raw)
    print("onnx raw score range:", round(scores[0], 5), round(scores[-1], 5),
          "distinct:", len({round(s, 5) for s in scores}))
    merged_onnx, _ = det.detect_page(page, confidence=0.05, overlap=32)
    print("merged onnx:", len(merged_onnx), "merged pt:", len(pt_raw))
    for o, p in list(zip(merged_onnx, pt_raw))[:6]:
        print("   onnx", [round(float(v), 1) for v in o["bbox_xyxy"]],
              round(float(o["confidence"]), 4),
              "| pt", [round(float(v), 1) for v in p["bbox_xyxy"]],
              round(float(p["confidence"]), 4))