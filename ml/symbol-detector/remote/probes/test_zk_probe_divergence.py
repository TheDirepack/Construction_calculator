"""Trace where the 1e12 box values appear in the head at lr=0.01."""
from __future__ import annotations

import cv2
import numpy as np
import torch


def test_trace_divergence():
    from ultralytics.cfg import get_cfg
    from ultralytics.utils.loss import E2ELoss
    from blueprint_symbols.partial_yolo import PartialDetectionLoss, PartialDetectionModel
    from scripts_pretrain_ssl import build_musgd_optimizer

    torch.manual_seed(0)
    model = PartialDetectionModel("yolo26n-p2.yaml", nc=2, verbose=False)
    model.args = get_cfg()
    model.criterion = E2ELoss(model, PartialDetectionLoss)
    optimizer = build_musgd_optimizer(model, lr=0.01)

    tile0 = np.full((128, 128, 3), 250, dtype=np.uint8)
    cv2.circle(tile0, (64, 64), 10, (15, 15, 15), 2)
    cv2.line(tile0, (52, 64), (76, 64), (15, 15, 15), 2)
    cv2.line(tile0, (64, 52), (64, 76), (15, 15, 15), 2)
    tile1 = np.full((128, 128, 3), 250, dtype=np.uint8)
    img = torch.from_numpy(np.stack([tile0, tile1], axis=0).transpose(0, 3, 1, 2)).float() / 255.0
    batch = {
        "img": img,
        "batch_idx": torch.tensor([0.0]),
        "cls": torch.tensor([[0.0]]),
        "bboxes": torch.tensor([[0.5, 0.5, 24.0 / 128.0, 24.0 / 128.0]]),
        "verified_class_mask": torch.ones((2, 2), dtype=torch.bool),
        "sample_role": torch.zeros(2, dtype=torch.long),
    }

    detect = model.model[-1]
    cv2_mods = list(detect.cv2)

    def head_report(tag):
        model.eval()
        feats = {}
        # capture neck outputs feeding the head
        hooks = []
        taps = [19, 22, 25, 28]
        for idx in taps:
            def mk(i):
                def hook(module, inp, out):
                    feats[f"neck{i}"] = float(out.abs().max())
                return hook
            hooks.append(model.model[idx].register_forward_hook(mk(idx)))
        with torch.inference_mode():
            y = model(img)
        for h in hooks:
            h.remove()
        pred = y[0] if isinstance(y, (tuple, list)) else y
        print(f"  [{tag}] neck max: " + ", ".join(f"{k}={v:.6g}" for k, v in feats.items()))
        for i, m in enumerate(cv2_mods):
            bns = [mod for mod in m.modules() if isinstance(mod, torch.nn.BatchNorm2d)]
            convs = [mod for mod in m.modules() if isinstance(mod, torch.nn.Conv2d)]
            parts = [f"cv2[{i}]"]
            for j, bn in enumerate(bns):
                parts.append(f"bn{j}.rv={float(bn.running_var.max()):.6g}")
            for j, cv in enumerate(convs):
                bias = 0.0 if cv.bias is None else float(cv.bias.abs().max())
                parts.append(f"conv{j}.w={float(cv.weight.detach().abs().max()):.6g},b={bias:.6g}")
            print("    " + " ".join(parts))
        print(f"  [{tag}] raw box max={float(pred[0][:4].abs().max()):.6g} "
              f"cls max={float(pred[0][4:].abs().max()):.6g}")

    head_report("before")
    model.train()
    for step in range(28):
        optimizer.zero_grad(set_to_none=True)
        loss, _ = model.loss(batch)
        loss.sum().backward()
        optimizer.step()
        if step in (0, 4, 9, 14, 19, 24, 27):
            print(f"step {step}: loss={float(loss.sum()):.4f}")
    head_report("after")