"""LR sweep on the diverging 28-step MuSGD probe + gradient magnitudes."""
from __future__ import annotations

import cv2
import numpy as np
import torch


def _batch():
    tile0 = np.full((128, 128, 3), 250, dtype=np.uint8)
    cv2.circle(tile0, (64, 64), 10, (15, 15, 15), 2)
    cv2.line(tile0, (52, 64), (76, 64), (15, 15, 15), 2)
    cv2.line(tile0, (64, 52), (64, 76), (15, 15, 15), 2)
    tile1 = np.full((128, 128, 3), 250, dtype=np.uint8)
    img = torch.from_numpy(np.stack([tile0, tile1], axis=0).transpose(0, 3, 1, 2)).float() / 255.0
    return img, {
        "img": img,
        "batch_idx": torch.tensor([0.0], dtype=torch.float32),
        "cls": torch.tensor([[0.0]], dtype=torch.float32),
        "bboxes": torch.tensor([[0.5, 0.5, 24.0 / 128.0, 24.0 / 128.0]], dtype=torch.float32),
        "verified_class_mask": torch.ones((2, 2), dtype=torch.bool),
        "sample_role": torch.zeros(2, dtype=torch.long),
    }


def _run(lr: float, optimizer_kind: str, steps: int = 28):
    from ultralytics.cfg import get_cfg
    from ultralytics.utils.loss import E2ELoss
    from blueprint_symbols.page_detector import decode_onnx_tile_outputs
    from blueprint_symbols.partial_yolo import PartialDetectionLoss, PartialDetectionModel
    from scripts_pretrain_ssl import build_musgd_optimizer

    torch.manual_seed(0)
    model = PartialDetectionModel("yolo26n-p2.yaml", nc=2, verbose=False)
    model.args = get_cfg()
    model.criterion = E2ELoss(model, PartialDetectionLoss)
    img, batch = _batch()
    detect = model.model[-1]
    cv2_params = list(detect.cv2.parameters())
    box_final = detect.cv2[0][-1]
    if optimizer_kind == "MuSGD":
        optimizer = build_musgd_optimizer(model, lr=lr)
    else:
        optimizer = torch.optim.SGD(model.parameters(), lr=lr, momentum=0.937, nesterov=True)

    losses = []
    grad_max_first = None
    model.train()
    for step in range(steps):
        optimizer.zero_grad(set_to_none=True)
        loss, _ = model.loss(batch)
        total = loss.sum()
        losses.append(float(total.item()))
        total.backward()
        if step == 0:
            grad_max_first = max(float(p.grad.abs().max()) for p in model.parameters() if p.grad is not None)
            box_grad_first = max(float(p.grad.abs().max()) for p in cv2_params if p.grad is not None)
            print(f"    step0 grad max (all params): {grad_max_first:.6g}, cv2: {box_grad_first:.6g}")
        optimizer.step()

    model.eval()
    with torch.inference_mode():
        out = model(img)
    pred = out[0] if isinstance(out, (tuple, list)) else out
    pred_np = pred.detach().float().cpu().numpy()
    dets = decode_onnx_tile_outputs(pred_np[0], confidence=0.05, output_layout="xywh_cls_probs")
    scores = [d[2] for d in dets]
    print(f"  loss {losses[0]:.4f} -> {losses[-1]:.4f} (ratio {losses[-1]/losses[0]:.4f})")
    print(f"  box |raw| max: {float(np.abs(pred_np[0][:4]).max()):.6g}")
    print(f"  box head last-conv weight |max|: {float(box_final.weight.abs().max()):.6g}")
    print(f"  decoded @0.05: n={len(dets)}, score max={max(scores, default=0.0):.4f}")
    print(f"  all boxes finite & within tile: "
          f"{all(np.isfinite(d[0]).all() and -1 <= d[0][0] and d[0][2] <= 129 for d in dets)}")


def test_lr_sweep_musgd_and_sgd():
    for kind, lr in (("MuSGD", 0.01), ("MuSGD", 0.003), ("MuSGD", 0.001), ("SGD", 0.01), ("SGD", 0.003)):
        print(f"=== {kind} lr={lr} ===")
        _run(lr, kind)