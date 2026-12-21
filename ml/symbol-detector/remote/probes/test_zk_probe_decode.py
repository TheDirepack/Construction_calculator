"""Isolate decode_onnx_tile_outputs behaviour on the diverged head output."""
from __future__ import annotations

import numpy as np
import torch


def _run_28_steps():
    from ultralytics.cfg import get_cfg
    from ultralytics.utils.loss import E2ELoss
    import cv2
    from blueprint_symbols.partial_yolo import (
        PartialDetectionLoss,
        PartialDetectionModel,
        ROLE_REAL_BLANK,
        ROLE_REAL_COMPLETE,
    )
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
        "batch_idx": torch.tensor([0.0], dtype=torch.float32),
        "cls": torch.tensor([[0.0]], dtype=torch.float32),
        "bboxes": torch.tensor([[0.5, 0.5, 24.0 / 128.0, 24.0 / 128.0]], dtype=torch.float32),
        "verified_class_mask": torch.ones((2, 2), dtype=torch.bool),
        "sample_role": torch.tensor([ROLE_REAL_COMPLETE, ROLE_REAL_BLANK], dtype=torch.long),
    }
    model.train()
    for _ in range(28):
        optimizer.zero_grad(set_to_none=True)
        loss, _ = model.loss(batch)
        loss.sum().backward()
        optimizer.step()
    model.eval()
    with torch.inference_mode():
        out = model(img)
    pred = out[0] if isinstance(out, (tuple, list)) else out
    return pred.detach().float().cpu().numpy()


def test_decode_on_diverged_head():
    from blueprint_symbols.page_detector import decode_onnx_tile_outputs
    pred_np = _run_28_steps()
    arr = pred_np[0]
    print("=== raw tensor ===")
    print("shape:", arr.shape, "dtype:", arr.dtype)
    print("box rows min/max:", float(arr[:4].min()), float(arr[:4].max()))
    print("cls  rows min/max:", float(arr[4:].min()), float(arr[4:].max()))
    print("cls row0 min/max:", float(arr[4].min()), float(arr[4].max()))
    print("cls row1 min/max:", float(arr[5].min()), float(arr[5].max()))

    # step-by-step replication of decode_onnx_tile_outputs
    a = np.asarray(arr, dtype=np.float32)
    preds = a.T
    print("\n=== decode steps ===")
    print("preds shape:", preds.shape)
    cls_probs = preds[:, 4:]
    cls_ids = np.argmax(cls_probs, axis=1)
    scores = cls_probs[np.arange(len(preds)), cls_ids]
    print("cls_probs shape:", cls_probs.shape, "min/max:", float(cls_probs.min()), float(cls_probs.max()))
    print("scores min/max:", float(scores.min()), float(scores.max()))
    print("unique cls_ids:", np.unique(cls_ids, return_counts=True))
    mask = scores >= 0.0
    print("mask any:", bool(mask.any()), "count:", int(mask.sum()))
    preds = preds[mask]
    cls_ids = cls_ids[mask]
    scores = scores[mask]
    print("after mask:", preds.shape, "scores min/max:", float(scores.min()), float(scores.max()))
    cx, cy, bw, bh = preds[:, 0], preds[:, 1], preds[:, 2], preds[:, 3]
    valid = (bw > 0) & (bh > 0)
    print("valid count:", int(valid.sum()), "of", len(valid))
    print("bw>0 count:", int((bw > 0).sum()), "bh>0 count:", int((bh > 0).sum()))
    print("cx range:", float(cx.min()), float(cx.max()))
    print("bw range:", float(bw.min()), float(bw.max()))
    print("bh range:", float(bh.min()), float(bh.max()))

    dets = decode_onnx_tile_outputs(pred_np[0], confidence=0.0, output_layout="xywh_cls_probs")
    print("\ndecode count:", len(dets))
    for box, cls, score in dets[:8]:
        print("   ", tuple(round(float(v), 2) for v in box), cls, round(float(score), 8))
    print("score min/max of dets:", min((d[2] for d in dets), default=None), max((d[2] for d in dets), default=None))