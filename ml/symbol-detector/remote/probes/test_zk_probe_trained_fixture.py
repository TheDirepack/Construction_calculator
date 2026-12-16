"""Can a few real gradient steps give a stable, non-tied fixture head?"""
from __future__ import annotations

import sys

import cv2
import numpy as np
import torch

sys.path.insert(0, "/home/max/Projects/blueprint-symbols/work/_sb_exp")

TEST_NAMES = {0: "receptacle.duplex", 1: "switch.single_pole", 2: "luminaire.recessed_downlight"}


def _batch():
    tile0 = np.full((128, 128, 3), 250, dtype=np.uint8)
    cv2.circle(tile0, (64, 64), 10, (15, 15, 15), 2)
    cv2.line(tile0, (52, 64), (76, 64), (15, 15, 15), 2)
    cv2.line(tile0, (64, 52), (64, 76), (15, 15, 15), 2)
    tile1 = np.full((128, 128, 3), 250, dtype=np.uint8)
    img = torch.from_numpy(np.stack([tile0, tile1], axis=0).transpose(0, 3, 1, 2)).float() / 255.0
    return tile0, tile1, img, {
        "img": img,
        "batch_idx": torch.tensor([0.0]),
        "cls": torch.tensor([[0.0]]),
        "bboxes": torch.tensor([[0.5, 0.5, 24.0 / 128.0, 24.0 / 128.0]]),
        "verified_class_mask": torch.ones((2, 3), dtype=torch.bool),
        "sample_role": torch.zeros(2, dtype=torch.long),
    }


def _train(lr: float, steps: int):
    from blueprint_symbols.partial_yolo import (
        PartialDetectionLoss, PartialDetectionModel, ROLE_REAL_COMPLETE, ROLE_REAL_BLANK,
    )
    from ultralytics.cfg import get_cfg
    from ultralytics.utils.loss import E2ELoss

    torch.manual_seed(2026)
    model = PartialDetectionModel("yolo26n-p2.yaml", nc=3, verbose=False)
    model.names = dict(TEST_NAMES)
    model.args = get_cfg()
    model.criterion = E2ELoss(model, PartialDetectionLoss)
    optimizer = torch.optim.SGD(model.parameters(), lr=lr, momentum=0.9, nesterov=True)
    _, _, img, batch = _batch()
    batch["sample_role"] = torch.tensor([ROLE_REAL_COMPLETE, ROLE_REAL_BLANK])
    model.train()
    losses = []
    for _ in range(steps):
        optimizer.zero_grad(set_to_none=True)
        loss, _ = model.loss(batch)
        total = loss.sum()
        losses.append(float(total.item()))
        total.backward()
        optimizer.step()
    return model, losses, img


def test_trained_fixture_properties():
    from blueprint_symbols.page_detector import decode_onnx_tile_outputs
    for lr, steps in ((1e-4, 60), (3e-5, 120), (1e-5, 200)):
        print(f"=== lr={lr} steps={steps} ===")
        model, losses, img = _train(lr, steps)
        print("loss:", round(losses[0], 3), "->", round(losses[-1], 3))
        model.eval()
        with torch.inference_mode():
            out = model(img)
        pred = out[0] if isinstance(out, (tuple, list)) else out
        pred_np = pred.detach().float().cpu().numpy()
        print("raw box max abs:", round(float(np.abs(pred_np[0][:4]).max()), 2))
        print("cls0 prob range:", round(float(pred_np[0][4].min()), 5),
              round(float(pred_np[0][4].max()), 5))
        d0 = decode_onnx_tile_outputs(pred_np[0], confidence=0.05,
                                      output_layout="xywh_cls_probs")
        d1 = decode_onnx_tile_outputs(pred_np[1], confidence=0.05,
                                      output_layout="xywh_cls_probs")
        scores = [s for _, _, s in d0]
        print("det counts (symbol tile / blank tile):", len(d0), len(d1))
        print("distinct scores:", len({round(s, 5) for s in scores}),
              "max score:", round(max(scores, default=0.0), 5))
        print("saturated (>0.9999):", sum(1 for s in scores if s > 0.9999))
        bad = [b for b, _, _ in d0 if not (np.isfinite(b).all() and b[2] > b[0] and b[3] > b[1]
                                           and -64 < b[0] and b[2] < 192 and -64 < b[1]
                                           and b[3] < 192)]
        print("bad-geometry detections:", len(bad), bad[:2])
        print("tile0 best:", max(scores, default=0.0), "tile1 best:",
              max((s for _, _, s in d1), default=0.0))