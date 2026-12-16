"""Per-level box response of the synthetic fixture head."""
from __future__ import annotations

import sys

import numpy as np
import torch

sys.path.insert(0, "/home/max/Projects/blueprint-symbols/work/_sb_exp")

TEST_NAMES = {0: "receptacle.duplex", 1: "switch.single_pole", 2: "luminaire.recessed_downlight"}


def _fixture(tmp_path):
    import copy
    from blueprint_symbols.partial_yolo import PartialDetectionModel
    torch.manual_seed(2026)
    model = PartialDetectionModel("yolo26n-p2.yaml", nc=3, verbose=False)
    detect = model.model[-1]
    with torch.no_grad():
        for box_head in detect.cv2:
            box_head[-1].bias[:] = 5.5
        for cls_head in detect.cv3:
            cls_head[-1].bias[:] = -6.0
            cls_head[-1].bias[0] = 2.0
    model.eval()
    feats = {}
    handle = detect.register_forward_pre_hook(lambda m, a: feats.setdefault("x", a[0]))
    with torch.inference_mode():
        model(torch.zeros(1, 3, 128, 128))
    handle.remove()
    with torch.no_grad():
        for i, cls_head in enumerate(detect.cv3):
            hidden = cls_head[1](cls_head[0](feats["x"][i]))
            proj = (cls_head[-1].weight[0:1] * hidden).sum(dim=1)
            spread = float(proj.abs().mean())
            cls_head[-1].weight[0:1] *= (0.3 / spread) if spread > 0 else 1.0
    ckpt = copy.deepcopy(model).eval().cpu()
    ckpt.criterion = None
    path = tmp_path / "best_real.pt"
    torch.save({"epoch": 4, "model": ckpt, "names": {str(k): v for k, v in TEST_NAMES.items()},
                "train_args": {"model": "yolo26n-p2.yaml", "pretrained": False},
                "best_fitness": 0.75}, path)
    return path


def test_levels(tmp_path):
    from blueprint_symbols.page_detector import decode_onnx_tile_outputs
    from ultralytics import YOLO
    ckpt = _fixture(tmp_path)
    yolo = YOLO(str(ckpt))
    pt = yolo.model.float().eval().cpu()
    pt.fuse()
    pt.model[-1].export = True
    detect = pt.model[-1]
    print("cv2 biases after reload:")
    for i, m in enumerate(detect.cv2):
        print("   level", i, m[-1].bias.tolist())
    print("cv3 biases after reload:")
    for i, m in enumerate(detect.cv3):
        print("   level", i, m[-1].bias.tolist())
    with torch.inference_mode():
        out = pt(torch.zeros(1, 3, 128, 128))
    pred = out[0] if isinstance(out, (tuple, list)) else out
    print("pred rows 2,3 (w,h) by level (min/max):")
    a = pred[0].numpy()
    # anchor counts at 128px: P2 32*32=1024, P3 16*16=256, P4 8*8=64, P5 4*4=16
    start = 0
    for name, n, stride in (("P2", 1024, 4), ("P3", 256, 8), ("P4", 64, 16), ("P5", 16, 32)):
        chunk = a[:, start:start + n]
        print(f"  {name} stride {stride}: w in [{chunk[2].min():.2f}, {chunk[2].max():.2f}] "
              f"h in [{chunk[3].min():.2f}, {chunk[3].max():.2f}] cls0 in "
              f"[{chunk[4].min():.3f}, {chunk[4].max():.3f}]")
        start += n
    dets = decode_onnx_tile_outputs(pred[0].numpy(), confidence=0.05,
                                    output_layout="xywh_cls_probs")
    sizes = {}
    for box, c, s in dets:
        sizes.setdefault((round(float(box[2] - box[0])), round(float(box[3] - box[1]))), 0)
        sizes[(round(float(box[2] - box[0])), round(float(box[3] - box[1])))] += 1
    print("det count:", len(dets))
    print("size histogram (top):", sorted(sizes.items(), key=lambda kv: -kv[1])[:8])
    print("distinct scores:", len({round(s, 4) for _, _, s in dets}))