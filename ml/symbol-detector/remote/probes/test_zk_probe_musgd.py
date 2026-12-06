"""Reproduce the '28 MuSGD steps at lr=0.01, imgsz 128' probe with instrumentation."""
from __future__ import annotations

import math

import cv2
import numpy as np
import torch


def test_probe_musgd_28_steps():
    from ultralytics.cfg import get_cfg
    from ultralytics.utils.loss import E2ELoss
    from blueprint_symbols.page_detector import decode_onnx_tile_outputs
    from blueprint_symbols.partial_yolo import (
        PartialDetectionLoss,
        PartialDetectionModel,
        ROLE_REAL_BLANK,
        ROLE_REAL_COMPLETE,
    )
    from scripts_pretrain_ssl import build_musgd_optimizer

    prev = torch.get_num_threads()
    torch.set_num_threads(2)
    try:
        torch.manual_seed(0)
        model = PartialDetectionModel("yolo26n-p2.yaml", nc=2, verbose=False)
        model.args = get_cfg()
        criterion = E2ELoss(model, PartialDetectionLoss)
        model.criterion = criterion
        optimizer = build_musgd_optimizer(model, lr=0.01)
        detect = model.model[-1]

        # snapshot of head weights before training
        before = {k: v.detach().clone() for k, v in detect.state_dict().items()}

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
        losses = []
        for _ in range(28):
            optimizer.zero_grad(set_to_none=True)
            loss, _ = model.loss(batch)
            total = loss.sum()
            losses.append(float(total.item()))
            total.backward()
            optimizer.step()
        print("=== loss trajectory ===")
        print("first:", losses[0], "last:", losses[-1])
        print("ratio:", losses[-1] / losses[0])
        print("all finite:", all(math.isfinite(v) for v in losses))

        after = detect.state_dict()
        changed = {}
        for k in before:
            d = float((after[k] - before[k]).abs().max())
            if d > 0:
                changed[k] = d
        print("=== head tensors changed by training (max abs delta) ===")
        for k, v in sorted(changed.items(), key=lambda kv: -kv[1])[:12]:
            print(f"  {k}: {v:.6g}")
        print("total changed:", len(changed), "of", len(before))

        print("=== raw head output magnitudes AFTER training ===")
        model.eval()
        with torch.inference_mode():
            out = model(img)
        pred = out[0] if isinstance(out, (tuple, list)) else out
        print("eval out shape:", tuple(pred.shape))
        print("box rows abs max:", float(pred[:, :4].abs().max()))
        print("cls  rows abs max:", float(pred[:, 4:].abs().max()))
        print("cls sigmoid min/max:", float(pred[:, 4:].sigmoid().min()), float(pred[:, 4:].sigmoid().max()))
        print("end2end property:", bool(detect.end2end))

        pred_np = pred.detach().float().cpu().numpy()
        dets0 = decode_onnx_tile_outputs(pred_np[0], confidence=0.0, output_layout="xywh_cls_probs")
        dets1 = decode_onnx_tile_outputs(pred_np[1], confidence=0.0, output_layout="xywh_cls_probs")
        print("=== decoded tile0 (top 5) ===")
        for box, cls, score in dets0[:5]:
            print("  box", [round(float(v), 3) for v in box], "cls", cls, "score", round(float(score), 6))
        print("n dets tile0:", len(dets0), "tile1:", len(dets1))
        print("all finite boxes:", all(math.isfinite(v) for d in dets0 + dets1 for v in d[0]))
        print("max cls0 tile0:", max((s for _, c, s in dets0 if c == 0), default=0.0))
        print("max cls0 tile1:", max((s for _, c, s in dets1 if c == 0), default=0.0))
    finally:
        torch.set_num_threads(prev)


def test_probe_musgd_ssl_detect_frozen():
    """SSL probe: 28 MuSGD steps on Yolo26P2SSLModel, then decode detect output."""
    from blueprint_symbols.ssl_pretrain import Yolo26P2SSLModel, BlueprintSSLLoss
    from blueprint_symbols.page_detector import decode_onnx_tile_outputs
    from scripts_pretrain_ssl import build_musgd_optimizer

    torch.manual_seed(0)
    model = Yolo26P2SSLModel("yolo26n-p2.yaml", imgsz=128).train()
    detect_before = {
        k: v.detach().cpu().clone()
        for k, v in model.det_model.model[model.detect_idx].state_dict().items()
    }
    criterion = BlueprintSSLLoss(tensor_stats=True)
    optimizer = build_musgd_optimizer(model, lr=0.01)

    imgs = torch.rand(2, 3, 128, 128)
    losses = []
    model.train()
    for _ in range(28):
        optimizer.zero_grad(set_to_none=True)
        out = model(imgs)
        stats = criterion(out, imgs, torch.zeros(imgs.shape[0], 1, 128, 128))
        total = stats["loss"] if isinstance(stats, dict) else stats
        losses.append(float(total.item()))
        total.backward()
        optimizer.step()
    print("=== SSL MuSGD lr=0.01 imgsz=128 ===")
    print("loss first/last:", losses[0], losses[-1], "all finite:", all(math.isfinite(v) for v in losses))

    detect_after = model.det_model.model[model.detect_idx].state_dict()
    same = all(torch.equal(detect_before[k], detect_after[k]) for k in detect_before)
    print("detect head unchanged by SSL steps:", same)

    model.det_model.eval()
    with torch.inference_mode():
        out = model.det_model(imgs)
    pred = out[0] if isinstance(out, (tuple, list)) else out
    print("det_model eval out shape:", tuple(pred.shape))
    print("box abs max:", float(pred[:, :4].abs().max()), "cls sigmoid max:", float(pred[:, 4:].sigmoid().max()))
    dets = decode_onnx_tile_outputs(pred[0].numpy(), confidence=0.0, output_layout="xywh_cls_probs")
    print("decoded dets (top 3):", [(list(map(float, b)), int(c), round(float(s), 6)) for b, c, s in dets[:3]])
    print("all finite:", all(math.isfinite(v) for d in dets for v in d[0]))