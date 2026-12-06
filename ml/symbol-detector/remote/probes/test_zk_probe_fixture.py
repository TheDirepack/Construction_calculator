"""Print the fixture head's raw output to see where the box size comes from."""
from __future__ import annotations

import sys

import numpy as np
import torch

sys.path.insert(0, "/home/max/Projects/blueprint-symbols/work/_sb_exp")

TEST_NAMES = {0: "receptacle.duplex", 1: "switch.single_pole", 2: "luminaire.recessed_downlight"}


def test_fixture_raw(tmp_path):
    import cv2
    from blueprint_symbols.partial_yolo import PartialDetectionModel
    from blueprint_symbols.page_detector import decode_onnx_tile_outputs

    torch.manual_seed(2026)
    model = PartialDetectionModel("yolo26n-p2.yaml", nc=3, verbose=False)
    detect = model.model[-1]
    print("cv2 layout:", [list(m.named_children()) and type(m[0]).__name__ for m in detect.cv2])
    print("cv3 layout:", [list(m.named_children()) and type(m[0]).__name__ for m in detect.cv3])
    with torch.no_grad():
        for box_head in detect.cv2:
            box_head[-1].bias[:] = 32.0
            print("box bias set to:", box_head[-1].bias.tolist())
        for cls_head in detect.cv3:
            cls_head[-1].bias[:] = -6.0
            cls_head[-1].bias[0] = 2.0
    model.eval()
    with torch.inference_mode():
        out = model(torch.zeros(1, 3, 128, 128))
    pred = out[0] if isinstance(out, (tuple, list)) else out
    print("raw box row values (first 8 anchors):", pred[0, :4, :8].tolist())
    print("cls row values (first 6 anchors):", pred[0, 4:, :6].tolist())
    dets = decode_onnx_tile_outputs(pred[0].numpy(), confidence=0.05,
                                    output_layout="xywh_cls_probs")
    print("det count:", len(dets))
    for box, cls, score in dets[:6]:
        print("   ", [round(float(v), 1) for v in box], cls, round(float(score), 4))
    sizes = {(round(float(b[2] - b[0])), round(float(b[3] - b[1]))) for b, _, _ in dets}
    print("box sizes:", sorted(sizes)[:10])