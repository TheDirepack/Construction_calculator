"""Diagnose the ONNX/PyTorch detection mismatch for the bias-forced fixture."""
from __future__ import annotations

import sys
from pathlib import Path

import numpy as np
import torch

sys.path.insert(0, "/home/max/Projects/blueprint-symbols/work/_sb_exp")

CLS_BIAS_HIGH = 2.0
CLS_BIAS_LOW = -6.0
TEST_NAMES = {0: "receptacle.duplex", 1: "switch.single_pole", 2: "luminaire.recessed_downlight"}


def _fixture(tmp_path: Path) -> Path:
    import copy
    import json as _json
    from blueprint_symbols.partial_yolo import PartialDetectionModel
    torch.manual_seed(2026)
    model = PartialDetectionModel("yolo26n-p2.yaml", nc=len(TEST_NAMES), verbose=False)
    model.names = dict(TEST_NAMES)
    detect = model.model[-1]
    with torch.no_grad():
        for head in detect.cv3:
            head[-1].bias[:] = CLS_BIAS_LOW
            head[-1].bias[0] = CLS_BIAS_HIGH
    ckpt = copy.deepcopy(model).eval().cpu()
    ckpt.criterion = None
    path = tmp_path / "best_real.pt"
    torch.save({"epoch": 4, "best_fitness": 0.75, "model": ckpt, "ema": None,
                "updates": None, "optimizer": None,
                "train_args": {"model": "yolo26n-p2.yaml", "pretrained": False},
                "real_eval": {"epoch": 5, "real_score": 0.75, "blank_pages": 2,
                              "complete_pages": 2, "metrics_scope": "selection only",
                              "page_pool": "real_holdout", "val_test_independent": True,
                              "eligible": True, "selection_tier": 2, "selection_note": None,
                              "margin": 0.05, "min_recall": 0.05, "blank_max_conf": 0.22,
                              "blank_margin_gap": 0.23, "margin_ok": True,
                              "chosen_threshold": {"threshold": 0.45, "fp_score": 0.75,
                                                   "blank_fp": 0, "labelled_fp": 0,
                                                   "found": 8, "gt_total": 10},
                              "recommended_confidence": 0.45,
                              "recommended_class_base_confidence": 0.45,
                              "recommended_class_confidence": {"receptacle.duplex": 0.45},
                              "selection": {"role": "selection", "used_for_selection": True,
                                            "evaluated": True, "documents": 2, "blank_pages": 2,
                                            "complete_pages": 2, "truth_symbols": 10},
                              "test": {"role": "test", "used_for_selection": False,
                                       "evaluated": True, "documents": 2, "blank_pages": 2,
                                       "complete_pages": 2, "truth_symbols": 10},
                              "cross_document": {"role": "cross_document",
                                                 "used_for_selection": False, "evaluated": True,
                                                 "documents": 2, "blank_pages": 2,
                                                 "complete_pages": 2, "truth_symbols": 12}}},
               path)
    return path


def test_diagnose(tmp_path):
    import cv2
    from blueprint_symbols.page_detector import decode_onnx_tile_outputs
    from scripts_export_onnx_detector import (
        LAYOUT_XYWH_CLS_PROBS, _parity_tiles, _to_tensor,
    )

    ckpt = _fixture(tmp_path)
    from ultralytics import YOLO
    pt = YOLO(str(ckpt)).model.float().eval().cpu()
    pt.fuse()
    pt.model[-1].export = True

    class W(torch.nn.Module):
        def __init__(self, inner):
            super().__init__()
            self.inner = inner

        def forward(self, x):
            out = self.inner(x)
            return out[0] if isinstance(out, (tuple, list)) else out

    wrapper = W(pt).eval().cpu()
    torch.onnx.export(wrapper, torch.zeros(1, 3, 128, 128), str(tmp_path / "d.onnx"),
                      input_names=["images"], output_names=["output0"],
                      dynamic_axes={"images": {0: "batch"}, "output0": {0: "batch"}},
                      opset_version=17, dynamo=False)
    import onnxruntime as ort
    sess = ort.InferenceSession(str(tmp_path / "d.onnx"), providers=["CPUExecutionProvider"])

    tiles = _parity_tiles(128, None, 1)
    x = _to_tensor(tiles)
    with torch.no_grad():
        p = wrapper(torch.from_numpy(x)).numpy()
    o = sess.run(["output0"], {"images": x})[0]
    print("tensor max abs diff:", float(np.abs(p - o).max()))
    print("box rows diff:", float(np.abs(p[:, :4] - o[:, :4]).max()),
          "cls rows diff:", float(np.abs(p[:, 4:] - o[:, 4:]).max()))
    pd = decode_onnx_tile_outputs(p[0], confidence=0.05, output_layout=LAYOUT_XYWH_CLS_PROBS)
    od = decode_onnx_tile_outputs(o[0], confidence=0.05, output_layout=LAYOUT_XYWH_CLS_PROBS)
    print("pt dets:", len(pd), "ort dets:", len(od))
    pb = np.array([d[0] for d in pd]) if pd else np.zeros((0, 4))
    ob = np.array([d[0] for d in od]) if od else np.zeros((0, 4))
    print("pt box sample:", pb[:3].tolist())
    print("ort box sample:", ob[:3].tolist())
    if len(pb) and len(ob):
        d = np.abs(pb[None, :, :] - ob[:, None, :]).max(-1)
        best = d.min(axis=1)
        print("best-match distance: max", float(best.max()), "mean", float(best.mean()),
              "p95", float(np.percentile(best, 95)))
        print("how many ORT dets have a PT det within 0.01px:", int((best <= 0.01).sum()),
              "of", len(ob))
        print("how many within 1px:", int((best <= 1.0).sum()))
        print("scores pt range:", min(d[2] for d in pd), max(d[2] for d in pd))