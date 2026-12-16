"""Phase-2 training system tests: convergence, dual-head partial masks,
real end-to-end DetectionTrainer smoke test, and data/scoring invariants."""
from __future__ import annotations

import hashlib
import json
import math
import pickle
import sys
import types
from pathlib import Path
from types import SimpleNamespace

import cv2
import numpy as np
import pytest

from blueprint_symbols import label_schema, real_page_eval as rpe
from blueprint_symbols.dataset_manifest import build_manifest


REC_DUPLEX = "receptacle.duplex"
SW_SINGLE = "switch.single_pole"


def _require_pinned_torch_ultralytics():
    torch = pytest.importorskip("torch")
    ultralytics = pytest.importorskip("ultralytics")
    if ultralytics.__version__ != "8.4.216":
        pytest.skip(f"Phase-2 training tests pinned to ultralytics==8.4.216 (found {ultralytics.__version__})")
    return torch, ultralytics


def _draw_sheet(path: Path, *, seed: int, boxes: list[tuple[str, tuple[int, int, int, int]]] = (),
                size: tuple[int, int] = (128, 128)) -> None:
    rng = np.random.default_rng(seed)
    w, h = size
    img = np.full((h, w, 3), 248, dtype=np.uint8)
    for _ in range(8):
        p1 = (int(rng.integers(4, w - 4)), int(rng.integers(4, h - 4)))
        p2 = (int(rng.integers(4, w - 4)), int(rng.integers(4, h - 4)))
        cv2.line(img, p1, p2, (160, 160, 160), 1)
    cv2.putText(img, f"S{seed}", (6, 18), cv2.FONT_HERSHEY_SIMPLEX, 0.45, (40, 40, 40), 1)
    for cls_name, (x0, y0, x1, y1) in boxes:
        cx, cy = (x0 + x1) // 2, (y0 + y1) // 2
        rad = max(4, min(x1 - x0, y1 - y0) // 2 - 2)
        if cls_name.startswith("receptacle"):
            cv2.circle(img, (cx, cy), rad, (15, 15, 15), 2)
            cv2.line(img, (cx - rad, cy), (cx + rad, cy), (15, 15, 15), 2)
        else:
            cv2.rectangle(img, (cx - rad, cy - rad), (cx + rad, cy + rad), (15, 15, 15), 2)
            cv2.line(img, (cx - rad, cy - rad), (cx + rad, cy + rad), (15, 15, 15), 2)
    path.parent.mkdir(parents=True, exist_ok=True)
    assert cv2.imwrite(str(path), img)


def _verified_inst(cls_name: str, box: tuple[int, int, int, int], ident: str) -> dict:
    family, variant = cls_name.split(".", 1)
    return {
        "instance_id": ident,
        "symbol_family": family,
        "symbol_variant": variant,
        "bbox_xyxy": [float(v) for v in box],
        "uncertain": False,
        "review_status": "accepted",
        "review_source": "human",
        "verified_ground_truth": True,
    }


def _write_format2_page(
    folder: Path,
    stem: str,
    *,
    group: str,
    document_id: str,
    page_index: int,
    source_type: str,
    seed: int,
    boxes: list[tuple[str, tuple[int, int, int, int]]] = (),
    verified_no_symbols: bool = False,
    page_complete: bool = True,
    size: tuple[int, int] = (128, 128),
) -> Path:
    w, h = size
    img_name = f"{stem}_p{page_index}.png"
    _draw_sheet(folder / img_name, seed=seed, boxes=boxes, size=size)
    instances = [_verified_inst(cls_name, box, f"{stem}_{i}") for i, (cls_name, box) in enumerate(boxes)]
    comp = label_schema.completeness(verified_no_symbols=verified_no_symbols, page_complete=page_complete)
    page = {
        "format_version": 1,
        "project_family_id": group,
        "source_group_verified": True,
        "document_id": document_id,
        "page_index": page_index,
        "source_type": source_type,
        "image_path": img_name,
        "image_width": w,
        "image_height": h,
        "coordinate_system": label_schema.COORDINATE_SYSTEM,
        **comp,
        "instances": instances,
    }
    labels_path = label_schema.write_labels_file(
        folder / f"{stem}_labels.json",
        {page_index: page},
        imported_by="test",
        training_ready=True,
    )
    return label_schema.page_ref(labels_path, page_index)


# ---------------------------------------------------------------------------
# 1. Overfit-one-batch Phase-2 YOLO26n-P2 convergence test
# ---------------------------------------------------------------------------

@pytest.mark.torch_cpu
@pytest.mark.slow
def test_overfit_one_batch_yolo26n_p2_phase2_convergence() -> None:
    """Overfit one synthetic batch: the symbol tile must score class 0 far above
    the blank tile, with finite boxes and an unsaturated head.

    The optimizer recipe decides whether that is even possible. MuSGD at
    lr=0.01 - the value this test originally used, and close to the SSL
    pre-training default - diverges on this micro-batch: the box head reaches
    ~1e12 and the classifier saturates at exactly 1.0 on 330 of 1360 anchors
    within 28 steps, so both tiles score class 0 at 1.0 and no separation
    exists to assert. MuSGD at lr=1e-3 still saturates. SGD at lr=1e-3
    converges (loss 19.7 -> 2.5 in 200 steps, symbol-tile class 0 at 0.342 vs
    the blank tile's 0.0007, boxes inside the tile, nothing saturated), so that
    is what this test trains with. The MuSGD divergence is a training finding,
    documented in docs/research/ml-symbol-detector-training-audit.md, not
    something this test asserts.
    """
    torch, _ = _require_pinned_torch_ultralytics()
    from ultralytics.cfg import get_cfg
    from ultralytics.utils.loss import E2ELoss
    from blueprint_symbols.page_detector import decode_onnx_tile_outputs
    from blueprint_symbols.partial_yolo import (
        PartialDetectionLoss,
        PartialDetectionModel,
        ROLE_REAL_BLANK,
        ROLE_REAL_COMPLETE,
    )

    prev_threads = torch.get_num_threads()
    torch.set_num_threads(min(prev_threads, 2))
    try:
        torch.manual_seed(0)
        model = PartialDetectionModel("yolo26n-p2.yaml", nc=2, verbose=False)
        model.args = get_cfg()
        criterion = E2ELoss(model, PartialDetectionLoss)
        model.criterion = criterion
        optimizer = torch.optim.SGD(model.parameters(), lr=1e-3,
                                    momentum=0.9, nesterov=True)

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
        losses: list[float] = []
        for _ in range(200):
            optimizer.zero_grad(set_to_none=True)
            loss, _ = model.loss(batch)
            assert torch.isfinite(loss).all()
            total = loss.sum()
            losses.append(float(total.item()))
            total.backward()
            optimizer.step()

        assert all(math.isfinite(v) for v in losses)
        assert losses[-1] < 0.5 * losses[0], f"expected convergence, got {losses[0]:.4f} -> {losses[-1]:.4f}"

        model.eval()
        detect = model.model[-1]
        layout = (
            "end2end_xyxy_score_cls"
            if bool(getattr(detect, "end2end", False) or getattr(model, "end2end", False))
            else "xywh_cls_probs"
        )
        with torch.inference_mode():
            out = model(img)
        pred_tensor = out[0] if isinstance(out, (tuple, list)) else out
        pred_np = pred_tensor.detach().float().cpu().numpy()
        dets0 = decode_onnx_tile_outputs(pred_np[0], confidence=0.0, output_layout=layout)
        dets1 = decode_onnx_tile_outputs(pred_np[1], confidence=0.0, output_layout=layout)
        max_cls0_tile0 = max((score for _, cls_id, score in dets0 if cls_id == 0), default=0.0)
        max_cls0_tile1 = max((score for _, cls_id, score in dets1 if cls_id == 0), default=0.0)
        assert max_cls0_tile0 > 10.0 * max_cls0_tile1, (
            f"symbol tile must outscore the blank tile by 10x, got "
            f"{max_cls0_tile0:.6f} vs {max_cls0_tile1:.6f}"
        )
        assert max_cls0_tile0 > 0.05
        # A saturated head is the divergence signature, not learning.
        assert float(pred_np[0][4:].max()) < 0.99, (
            f"class head saturated at {float(pred_np[0][4:].max()):.6f}"
        )
        # The best symbol-tile detection must land on the labelled symbol, not
        # merely exist: the box head has to fit the mixed batch too.
        best0 = max((d for d in dets0 if d[1] == 0), key=lambda d: d[2], default=None)
        assert best0 is not None, "no class-0 detection decoded on the symbol tile"
        gt = (52.0, 52.0, 76.0, 76.0)
        ix0, iy0 = max(best0[0][0], gt[0]), max(best0[0][1], gt[1])
        ix1, iy1 = min(best0[0][2], gt[2]), min(best0[0][3], gt[3])
        inter = max(0.0, ix1 - ix0) * max(0.0, iy1 - iy0)
        area = ((best0[0][2] - best0[0][0]) * (best0[0][3] - best0[0][1])
                + (gt[2] - gt[0]) * (gt[3] - gt[1]) - inter)
        iou = inter / area if area > 0 else 0.0
        assert iou >= 0.5, (
            f"best symbol-tile detection {best0[0]} misses the labelled symbol {gt} (IoU {iou:.3f})"
        )
        for dets in (dets0, dets1):
            for box, cls_id, score in dets:
                assert np.isfinite(box).all()
                # Edge anchors legitimately predict a little outside the tile;
                # a diverged box head does so by 1e12.
                assert -128.0 <= box[0] < box[2] <= 256.0, box
                assert -128.0 <= box[1] < box[3] <= 256.0, box
                assert box[2] - box[0] > 0.0 and box[3] - box[1] > 0.0, box
                assert 0 <= cls_id < 2
                assert score >= 0.0
    finally:
        torch.set_num_threads(prev_threads)


# ---------------------------------------------------------------------------
# 2. True dual-head (one2many AND one2one) zero-gradient partial-mask test
# ---------------------------------------------------------------------------

@pytest.mark.torch_cpu
def test_dual_head_partial_mask_zero_gradients() -> None:
    torch, _ = _require_pinned_torch_ultralytics()
    from ultralytics.cfg import get_cfg
    from blueprint_symbols.partial_yolo import (
        PartialDetectionModel,
        ROLE_PARTIAL,
        ROLE_REAL_COMPLETE,
    )

    prev_threads = torch.get_num_threads()
    torch.set_num_threads(min(prev_threads, 2))
    try:
        torch.manual_seed(7)
        model = PartialDetectionModel("yolo26n-p2.yaml", nc=3, verbose=False).train()
        model.args = get_cfg()
        criterion = model.init_criterion()
        assert hasattr(criterion, "one2many") and hasattr(criterion, "one2one")

        imgs = np.full((3, 128, 128, 3), 246, dtype=np.uint8)
        cv2.circle(imgs[0], (64, 64), 14, (15, 15, 15), 2)
        cv2.rectangle(imgs[2], (50, 50), (78, 78), (15, 15, 15), 2)
        img_tensor = torch.from_numpy(imgs.transpose(0, 3, 1, 2)).float() / 255.0

        batch = {
            "img": img_tensor,
            "batch_idx": torch.tensor([0.0, 2.0], dtype=torch.float32),
            "cls": torch.tensor([[0.0], [2.0]], dtype=torch.float32),
            "bboxes": torch.tensor([[0.5, 0.5, 0.25, 0.25], [0.5, 0.5, 0.25, 0.25]], dtype=torch.float32),
            "verified_class_mask": torch.tensor(
                [[False, False, False], [False, True, False], [True, True, True]],
                dtype=torch.bool,
            ),
            "sample_role": torch.tensor([ROLE_PARTIAL, ROLE_PARTIAL, ROLE_REAL_COMPLETE], dtype=torch.long),
        }

        preds = model(batch["img"])
        assert "one2many" in preds and "one2one" in preds
        preds["one2many"]["scores"].retain_grad()
        preds["one2one"]["scores"].retain_grad()

        captured_scores: dict[str, torch.Tensor] = {}
        orig_forwards = {}
        for branch in ("one2many", "one2one"):
            bce = getattr(criterion, branch).bce
            orig = bce.forward
            orig_forwards[branch] = (bce, orig)

            def _wrapped(logits, scores, _orig=orig, _branch=branch):
                captured_scores[_branch] = scores.detach().clone()
                return _orig(logits, scores)

            bce.forward = _wrapped

        try:
            loss, _ = criterion(preds, batch)
            assert torch.isfinite(loss).all()
            loss.sum().backward()
        finally:
            for bce, orig in orig_forwards.values():
                bce.forward = orig

        for branch in ("one2many", "one2one"):
            bce = getattr(criterion, branch).bce
            assert bce.verified_class_mask is None
            assert bce.sample_role is None
            assert bce.near_gt_mask is None

            raw_grad = preds[branch]["scores"].grad
            assert raw_grad is not None
            grad = raw_grad.permute(0, 2, 1) if (raw_grad.shape[1] == 3 and raw_grad.shape[2] != 3) else raw_grad
            target_scores = captured_scores[branch]
            assert grad.shape == target_scores.shape

            # Image 1: ROLE_PARTIAL, 0 GTs, only class 1 verified negative.
            assert (grad[1, :, 0] == 0).all()
            assert (grad[1, :, 2] == 0).all()
            assert (grad[1, :, 1] != 0).all()

            # Image 0: ROLE_PARTIAL, 1 GT of class 0, all classes unverified.
            fg_anchors = target_scores[0, :, 0] > 0
            assert fg_anchors.any()
            assert not (target_scores[0, :, 1:] > 0).any()
            assert (grad[0, fg_anchors, :] != 0).all()
            assert (grad[0, ~fg_anchors, :] == 0).all()

            # Image 2: ROLE_REAL_COMPLETE, all classes verified.
            assert (grad[2] != 0).all()
    finally:
        torch.set_num_threads(prev_threads)


# ---------------------------------------------------------------------------
# 3. Real 2-epoch DetectionTrainer end-to-end smoke test
# ---------------------------------------------------------------------------

@pytest.mark.torch_cpu
@pytest.mark.slow
def test_real_detection_trainer_two_epoch_e2e_smoke(tmp_path: Path) -> None:
    torch, _ = _require_pinned_torch_ultralytics()
    from ultralytics import YOLO
    from blueprint_symbols.partial_supervision import build_masked_detection_trainer, read_supervision
    from blueprint_symbols.ssl_transfer import DETECTOR_KIND, read_blueprint_weights
    from scripts_train_ultralytics import _is_main_rank, build_real_selection_callbacks, plan

    prev_threads = torch.get_num_threads()
    torch.set_num_threads(min(prev_threads, 2))
    try:
        src_dir = tmp_path / "sources"
        box_rec = (24, 24, 56, 56)
        box_sw = (72, 72, 104, 104)

        train_refs = [
            _write_format2_page(
                src_dir / "tr_comp", "tr_comp", group="g_tr_comp", document_id="tr_comp.pdf",
                page_index=1, source_type="real_construction_pdf_manual", seed=101,
                boxes=[(REC_DUPLEX, box_rec), (SW_SINGLE, box_sw)], page_complete=True,
            ),
            _write_format2_page(
                src_dir / "tr_blank", "tr_blank", group="g_tr_blank", document_id="tr_blank.pdf",
                page_index=1, source_type="real_construction_pdf_manual", seed=102,
                boxes=[], verified_no_symbols=True, page_complete=False,
            ),
            _write_format2_page(
                src_dir / "tr_part", "tr_part", group="g_tr_part", document_id="tr_part.pdf",
                page_index=1, source_type="real_partially_labeled", seed=103,
                boxes=[(REC_DUPLEX, box_rec)], page_complete=False,
            ),
            _write_format2_page(
                src_dir / "tr_synth", "tr_synth", group="g_tr_synth", document_id="tr_synth.pdf",
                page_index=1, source_type="blueprint_with_neca_svg_devices", seed=104,
                boxes=[(REC_DUPLEX, box_rec), (SW_SINGLE, box_sw)], page_complete=True,
            ),
        ]
        eval_refs = [
            _write_format2_page(
                src_dir / "eval_a_comp", "eval_a_comp", group="eval_a", document_id="eval_a.pdf",
                page_index=1, source_type="real_construction_pdf_manual", seed=201,
                boxes=[(REC_DUPLEX, box_rec)], page_complete=True,
            ),
            _write_format2_page(
                src_dir / "eval_a_blank", "eval_a_blank", group="eval_a", document_id="eval_a.pdf",
                page_index=2, source_type="real_construction_pdf_manual", seed=202,
                boxes=[], verified_no_symbols=True, page_complete=False,
            ),
            _write_format2_page(
                src_dir / "eval_b_comp", "eval_b_comp", group="eval_b", document_id="eval_b.pdf",
                page_index=1, source_type="real_construction_pdf_manual", seed=203,
                boxes=[(SW_SINGLE, box_sw)], page_complete=True,
            ),
            _write_format2_page(
                src_dir / "eval_b_blank", "eval_b_blank", group="eval_b", document_id="eval_b.pdf",
                page_index=2, source_type="real_construction_pdf_manual", seed=204,
                boxes=[], verified_no_symbols=True, page_complete=False,
            ),
        ]
        holdout_refs = [
            _write_format2_page(
                src_dir / "hold_c0", "hold_c0", group="g_tr_comp", document_id="tr_comp.pdf",
                page_index=10, source_type="real_construction_pdf_manual", seed=301,
                boxes=[(REC_DUPLEX, box_rec)], page_complete=True,
            ),
            _write_format2_page(
                src_dir / "hold_c1", "hold_c1", group="g_tr_comp", document_id="tr_comp.pdf",
                page_index=11, source_type="real_construction_pdf_manual", seed=302,
                boxes=[(SW_SINGLE, box_sw)], page_complete=True,
            ),
            _write_format2_page(
                src_dir / "hold_b0", "hold_b0", group="g_tr_comp", document_id="tr_comp.pdf",
                page_index=20, source_type="real_construction_pdf_manual", seed=303,
                boxes=[], verified_no_symbols=True, page_complete=False,
            ),
            _write_format2_page(
                src_dir / "hold_b1", "hold_b1", group="g_tr_comp", document_id="tr_comp.pdf",
                page_index=21, source_type="real_construction_pdf_manual", seed=304,
                boxes=[], verified_no_symbols=True, page_complete=False,
            ),
        ]

        mf = build_manifest(
            train_refs + eval_refs,
            evaluation_files=eval_refs,
            holdout_files=holdout_refs,
            allow_partial_training=True,
        )
        assert mf["val_test_independent"] is True
        assert mf["real_holdout_sets"] == {
            "selection_blank": 1,
            "selection_complete": 1,
            "test_blank": 1,
            "test_complete": 1,
        }
        mf_path = tmp_path / "source_manifest.json"
        mf_path.write_text(json.dumps(mf), encoding="utf-8")

        yolo_dir = tmp_path / "yolo"
        for sub in ("images/train", "labels/train", "images/val", "labels/val"):
            (yolo_dir / sub).mkdir(parents=True, exist_ok=True)

        train_tiles = [
            ("t_real_comp", "real_complete", [0, 1], [(0, box_rec), (1, box_sw)], 401),
            ("t_real_blank", "real_blank", [0, 1], [], 402),
            ("t_partial", "partial", [], [(0, box_rec)], 403),
            ("t_synth_comp", "synthetic_complete", [0, 1], [(1, box_sw)], 404),
        ]
        samples_mask: dict[str, list[int]] = {}
        sample_roles: dict[str, str] = {}
        id_to_name = {0: REC_DUPLEX, 1: SW_SINGLE}
        for name, role, verified_ids, targets, seed in train_tiles:
            _draw_sheet(
                yolo_dir / "images/train" / f"{name}.png",
                seed=seed,
                boxes=[(id_to_name[cid], box) for cid, box in targets],
            )
            rows = [
                f"{cid} {(x0 + x1) / 256:.6f} {(y0 + y1) / 256:.6f} {(x1 - x0) / 128:.6f} {(y1 - y0) / 128:.6f}"
                for cid, (x0, y0, x1, y1) in targets
            ]
            (yolo_dir / "labels/train" / f"{name}.txt").write_text(
                "\n".join(rows) + ("\n" if rows else ""),
                encoding="utf-8",
            )
            samples_mask[name] = verified_ids
            sample_roles[name] = role

        for name, targets, seed in (("v_comp", [(0, box_rec), (1, box_sw)], 501), ("v_blank", [], 502)):
            _draw_sheet(
                yolo_dir / "images/val" / f"{name}.png",
                seed=seed,
                boxes=[(id_to_name[cid], box) for cid, box in targets],
            )
            rows = [
                f"{cid} {(x0 + x1) / 256:.6f} {(y0 + y1) / 256:.6f} {(x1 - x0) / 128:.6f} {(y1 - y0) / 128:.6f}"
                for cid, (x0, y0, x1, y1) in targets
            ]
            (yolo_dir / "labels/val" / f"{name}.txt").write_text(
                "\n".join(rows) + ("\n" if rows else ""),
                encoding="utf-8",
            )

        data_yaml = yolo_dir / "data.yaml"
        data_yaml.write_text(
            f"path: {yolo_dir.resolve()}\n"
            "train: images/train\n"
            "val: images/val\n"
            "phase2_supervision: phase2_supervision.json\n"
            "names:\n"
            f"  0: {REC_DUPLEX}\n"
            f"  1: {SW_SINGLE}\n",
            encoding="utf-8",
        )
        (yolo_dir / "phase2_supervision.json").write_text(
            json.dumps({
                "format_version": 1,
                "partial_training_enabled": True,
                "class_ids": {REC_DUPLEX: 0, SW_SINGLE: 1},
                "samples": samples_mask,
                "sample_roles": sample_roles,
            }, indent=2),
            encoding="utf-8",
        )
        sup = read_supervision(data_yaml)
        assert sup is not None and sup["has_partial"]

        trainer_cls = build_masked_detection_trainer(data_yaml, weights=None)
        model = YOLO("yolo26n-p2.yaml")
        model.add_callback(
            "on_fit_epoch_end",
            rpe.build_real_eval_callback(
                manifest_path=mf_path,
                every_epochs=1,
                imgsz=128,
                overlap=32,
                batch_size=2,
            ),
        )
        selection = build_real_selection_callbacks(patience=2)
        model.add_callback("on_train_start", selection["on_train_start"])
        model.add_callback("on_fit_epoch_end", selection["on_fit_epoch_end"])

        config = plan(
            data_yaml,
            batch=2,
            epochs=2,
            imgsz=128,
            workers=0,
            real_eval_every=1,
            real_eval_manifest=mf_path,
            real_patience=2,
            warmup_epochs=0.0,
        )

        def write_run_config(trainer) -> None:
            if _is_main_rank():
                out = Path(trainer.save_dir) / "phase2_run_config.json"
                out.parent.mkdir(parents=True, exist_ok=True)
                out.write_text(json.dumps(config, indent=2) + "\n", encoding="utf-8")

        model.add_callback("on_pretrain_routine_end", write_run_config)
        model.train(
            data=str(data_yaml),
            trainer=trainer_cls,
            epochs=2,
            imgsz=128,
            batch=2,
            device="cpu",
            workers=0,
            amp=False,
            pretrained=False,
            mosaic=0.0,
            mixup=0.0,
            close_mosaic=0,
            fliplr=0.0,
            flipud=0.0,
            scale=0.0,
            translate=0.0,
            hsv_h=0.0,
            hsv_s=0.0,
            hsv_v=0.0,
            degrees=0.0,
            shear=0.0,
            perspective=0.0,
            patience=0,
            warmup_epochs=0.0,
            warmup_bias_lr=0.0,
            plots=False,
            project=str(tmp_path / "runs"),
            name="smoke2ep",
        )

        run_dir = tmp_path / "runs" / "smoke2ep"
        jsonl_lines = (run_dir / "real_eval_metrics.jsonl").read_text(encoding="utf-8").splitlines()
        assert len(jsonl_lines) == 2
        rows = [json.loads(line) for line in jsonl_lines]
        assert [row["epoch"] for row in rows] == [1, 2]

        latest = json.loads((run_dir / "real_eval_latest.json").read_text(encoding="utf-8"))
        assert latest["epoch"] == 2
        assert latest["real_score"] == rows[-1]["real_score"]

        sel_state = json.loads((run_dir / "real_selection.json").read_text(encoding="utf-8"))
        assert sel_state["evals"] == 2
        assert len(sel_state["history"]) == 2

        assert (run_dir / "phase2_run_config.json").is_file()
        json.loads((run_dir / "phase2_run_config.json").read_text(encoding="utf-8"))

        last_pt = run_dir / "weights" / "last.pt"
        assert last_pt.is_file()
        bp = read_blueprint_weights(last_pt)
        assert bp["kind"] == DETECTOR_KIND
        assert bp["names"] == {0: REC_DUPLEX, 1: SW_SINGLE}

        ckpt = torch.load(last_pt, map_location="cpu", weights_only=False)
        saved_model = ckpt.get("ema") if ckpt.get("ema") is not None else ckpt.get("model")
        assert type(saved_model).__name__ == "PartialDetectionModel"
        assert ckpt["train_args"]["pretrained"] is False
        assert ckpt["train_args"]["model"] == "yolo26n-p2.yaml"
    finally:
        torch.set_num_threads(prev_threads)


# ---------------------------------------------------------------------------
# 4. Data, Callback Done-Guard, & Full-Page Scoring Invariants
# ---------------------------------------------------------------------------

@pytest.mark.unit
def test_real_eval_callback_done_guard_skips_final_eval_refire(tmp_path: Path, monkeypatch) -> None:
    src = tmp_path / "src"
    refs = [
        _write_format2_page(
            src / f"p{i}", f"p{i}", group=f"g{i // 2}", document_id=f"doc{i // 2}.pdf",
            page_index=i % 2 + 1, source_type="real_construction_pdf_manual", seed=70 + i,
            boxes=[(REC_DUPLEX, (24, 24, 56, 56))] if i % 2 == 0 else [],
            verified_no_symbols=(i % 2 == 1), page_complete=(i % 2 == 0),
        )
        for i in range(6)
    ]
    hold = [
        _write_format2_page(
            src / f"h{i}", f"h{i}", group="g0", document_id="doc0.pdf",
            page_index=10 + i, source_type="real_construction_pdf_manual", seed=90 + i,
            boxes=[(REC_DUPLEX, (24, 24, 56, 56))] if i < 2 else [],
            verified_no_symbols=(i >= 2), page_complete=(i < 2),
        )
        for i in range(4)
    ]
    mf = build_manifest(refs, evaluation_files=refs[4:], holdout_files=hold)
    mf_path = tmp_path / "source_manifest.json"
    mf_path.write_text(json.dumps(mf), encoding="utf-8")

    def fake_predict(model, image, *, names, imgsz=512, overlap=192, confidence=0.25,
                     batch_size=8, device=None, max_raw=None):
        return [], 1

    monkeypatch.setattr(rpe, "predict_full_page_torch", fake_predict)
    fake_torch = types.ModuleType("torch")
    fake_torch.save = lambda obj, path: Path(path).write_bytes(pickle.dumps(obj["real_eval"]))
    fake_torch.cuda = SimpleNamespace(is_available=lambda: False)
    monkeypatch.setitem(sys.modules, "torch", fake_torch)

    class FakeModel:
        names = {0: REC_DUPLEX}
        def half(self): return self
        def cpu(self): return self
        def eval(self): return self

    # Case 1: Normal completion where final_epoch sets stop=True before callbacks,
    # then final_eval() fires again with trainer.epoch incremented past total_epochs.
    run1 = tmp_path / "run_normal"
    cb1 = rpe.build_real_eval_callback(manifest_path=mf_path, every_epochs=1)
    tr1 = SimpleNamespace(epoch=0, epochs=2, stop=False, save_dir=run1,
                          model=FakeModel(), ema=None, data={"names": {0: REC_DUPLEX}},
                          args=SimpleNamespace(model="yolo26n-p2.yaml"))
    cb1(tr1)
    tr1.epoch = 1
    tr1.stop = True  # Ultralytics sets stop |= final_epoch before on_fit_epoch_end
    cb1(tr1)
    tr1.epoch = 2    # final_eval() re-firing on_fit_epoch_end
    cb1(tr1)
    rows1 = [json.loads(line) for line in (run1 / "real_eval_metrics.jsonl").read_text(encoding="utf-8").splitlines()]
    assert [r["epoch"] for r in rows1] == [1, 2]

    # Case 2: Early stop by selection callback on epoch 0 of 3, followed by final_eval().
    run2 = tmp_path / "run_early"
    cb2 = rpe.build_real_eval_callback(manifest_path=mf_path, every_epochs=1)
    tr2 = SimpleNamespace(epoch=0, epochs=3, stop=False, save_dir=run2,
                          model=FakeModel(), ema=None, data={"names": {0: REC_DUPLEX}},
                          args=SimpleNamespace(model="yolo26n-p2.yaml"))
    cb2(tr2)
    tr2.stop = True
    (run2 / "real_selection.json").write_text(json.dumps({"stopped_by_real_patience": True}), encoding="utf-8")
    for extra_ep in (0, 1, 2):
        tr2.epoch = extra_ep
        cb2(tr2)
    rows2 = [json.loads(line) for line in (run2 / "real_eval_metrics.jsonl").read_text(encoding="utf-8").splitlines()]
    assert [r["epoch"] for r in rows2] == [1]


@pytest.mark.unit
def test_train_variant_intersects_allowed_rotations_across_classes() -> None:
    from scripts_export_yolo_tiles import train_variant

    assert 180 in label_schema.allowed_rotations("receptacle.single")
    assert 180 not in label_schema.allowed_rotations("switch.three_way")

    img = np.full((512, 512, 3), 255, dtype=np.uint8)
    cv2.circle(img, (120, 120), 14, (0, 0, 0), 2)
    cv2.rectangle(img, (304, 304), (336, 336), (0, 0, 0), 2)
    classes = {"receptacle.single": 0, "switch.three_way": 1}

    mixed_targets = [(0, (100.0, 100.0, 140.0, 140.0)), (1, (300.0, 300.0, 340.0, 340.0))]
    for seed in range(30):
        _, out_targets, damage = train_variant(
            img, mixed_targets, classes, base_index=0, variant_index=1, seed=seed,
        )
        assert damage["rotation_degrees"] in {0, 90, 270}
        assert damage["rotation_degrees"] != 180
        assert [c for c, _ in out_targets] == [0, 1]

    single_targets = [(0, (100.0, 100.0, 140.0, 140.0))]
    seen_rotations = set()
    for seed in range(30):
        _, out_targets, damage = train_variant(
            img, single_targets, {"receptacle.single": 0}, base_index=0, variant_index=1, seed=seed,
        )
        seen_rotations.add(damage["rotation_degrees"])
        assert [c for c, _ in out_targets] == [0]
    assert 180 in seen_rotations


@pytest.mark.unit
def test_score_full_pages_handles_verified_no_symbols_blank_pages(tmp_path: Path) -> None:
    from scripts_predict_full_pages import predict_split
    from scripts_score_full_pages import score_full_pages

    def _page_json(name: str, group: str, seed: int, *, blank: bool) -> Path:
        img_path = tmp_path / f"{name}.png"
        _draw_sheet(
            img_path,
            seed=seed,
            boxes=[] if blank else [(REC_DUPLEX, (30, 30, 60, 60))],
            size=(128, 128),
        )
        payload = {
            "image_path": img_path.name,
            "image_width": 128,
            "image_height": 128,
            "project_family_id": group,
            "source_group_verified": True,
            "source_type": "real_construction_pdf_manual",
            **label_schema.completeness(verified_no_symbols=blank, page_complete=not blank),
            "instances": [] if blank else [_verified_inst(REC_DUPLEX, (30, 30, 60, 60), f"{name}_0")],
        }
        p = tmp_path / f"{name}.json"
        p.write_text(json.dumps(payload), encoding="utf-8")
        return p

    tr = _page_json("tr", "g_tr", 1, blank=False)
    val = _page_json("val", "g_val", 2, blank=False)
    test_blank = _page_json("test_blank", "g_test", 3, blank=True)

    loaded_blank = label_schema.load_training_page(test_blank)
    assert loaded_blank["verified_no_symbols"] is True
    assert loaded_blank["exhaustive_families"] == []

    mf = build_manifest([tr, val, test_blank], evaluation_files=[val, test_blank])
    # Force test_blank into test split and val into val split deterministically for this check.
    mf["splits"]["val"] = [str(val.resolve())]
    mf["splits"]["test"] = [str(test_blank.resolve())]
    mf["split_groups"]["val"] = ["g_val"]
    mf["split_groups"]["test"] = ["g_test"]
    mf_path = tmp_path / "manifest.json"
    mf_path.write_text(json.dumps(mf), encoding="utf-8")

    # 0 predictions on verified_no_symbols blank page.
    pred_path = tmp_path / "preds.json"
    pred_path.write_text(json.dumps({"predictions": []}), encoding="utf-8")
    res_zero = score_full_pages(mf_path, pred_path, split="test")
    assert res_zero["pages"] == 1
    assert res_zero["overall"] == {"tp": 0, "fp": 0, "fn": 0, "precision": 0.0, "recall": 0.0}

    # 1 false positive prediction on verified_no_symbols blank page.
    pred_path.write_text(
        json.dumps({
            "predictions": [{
                "annotation_path": str(test_blank.resolve()),
                "instances": [{
                    "symbol_family": REC_DUPLEX,
                    "bbox_xyxy": [20.0, 20.0, 50.0, 50.0],
                    "confidence": 0.85,
                }],
            }],
        }),
        encoding="utf-8",
    )
    res_fp = score_full_pages(mf_path, pred_path, split="test")
    assert res_fp["overall"] == {"tp": 0, "fp": 1, "fn": 0, "precision": 0.0, "recall": 0.0}
    assert res_fp["per_class"][REC_DUPLEX]["fp"] == 1

    # predict_split must also accept verified_no_symbols blank pages without raising.
    class _EmptyStubModel:
        names = {0: REC_DUPLEX}
        def predict(self, source, **_):
            return [SimpleNamespace(boxes=None)]

    pred_out = predict_split(_EmptyStubModel(), mf, split="test", scales=(1.0,), confidence=0.1, device="cpu")
    assert len(pred_out["predictions"]) == 1
    assert pred_out["predictions"][0]["instances"] == []

    # A non-blank page lacking exhaustive coverage must still fail closed.
    incomplete_raw = json.loads(test_blank.read_text(encoding="utf-8"))
    incomplete_raw["verified_no_symbols"] = False
    incomplete_raw["exhaustive_families"] = []
    test_blank.write_text(json.dumps(incomplete_raw), encoding="utf-8")
    # Update manifest sha256 so validate_manifest_sources passes and completeness check runs.
    for row in mf["source_images"]:
        if row["annotation"] == str(test_blank.resolve()):
            row["annotation_sha256"] = label_schema.annotation_sha256(test_blank)
    mf_path.write_text(json.dumps(mf), encoding="utf-8")
    with pytest.raises(ValueError, match="not annotated exhaustively"):
        score_full_pages(mf_path, pred_path, split="test")
    with pytest.raises(ValueError, match="missing complete target class annotations"):
        predict_split(_EmptyStubModel(), mf, split="test", scales=(1.0,), confidence=0.1, device="cpu")


# ---------------------------------------------------------------------------
# 7. Classification-loss normalisation: head balance and batch composition
# ---------------------------------------------------------------------------

@pytest.mark.torch_cpu
def test_classification_loss_is_head_balanced_and_composition_stable() -> None:
    """The deployed one2one head must not be normalised ~8-10x harder than the
    one2many head, and a batch with no positives must not explode the loss.

    Ultralytics divides the whole weighted BCE sum by the head's positive count
    (``max(target_scores.sum(), 1)``). With ``tal_topk`` 10 on one2many and 1 on
    one2one the denominator differs ~10x for the same negative mass, so the head
    that is actually deployed gets ~10x the negative gradient; and a 0-positive
    microbatch floors the denominator at 1, so the full negative mass becomes
    the loss. ``PartialDetectionLoss._classification_loss`` normalises the two
    terms over their own supports instead - these are the invariants.
    """
    torch, _ = _require_pinned_torch_ultralytics()
    from ultralytics.cfg import get_cfg
    from ultralytics.utils.loss import E2ELoss
    from blueprint_symbols.partial_yolo import PartialDetectionLoss, PartialDetectionModel

    torch.manual_seed(0)
    model = PartialDetectionModel("yolo26n-p2.yaml", nc=3, verbose=False)
    model.args = get_cfg()
    # This test pins the balanced normalisation, which is opt-in because it
    # measured worse on the project's own metrics (see
    # partial_supervision.DEFAULT_PHASE2_LOSS_CFG and the audit document).
    model.phase2_loss_cfg = {'cls_normalization': 'balanced'}
    model.criterion = E2ELoss(model, PartialDetectionLoss)
    one2many, one2one = model.criterion.one2many, model.criterion.one2one

    anchors, classes = 64, 3
    torch.manual_seed(11)
    logits = (torch.randn(anchors, classes) * 2.0)
    # Negative mass: every anchor/class entry carries the same weighted BCE,
    # exactly as a blank-tile batch does under the role weights.
    base = torch.nn.functional.binary_cross_entropy_with_logits(
        logits, torch.zeros_like(logits), reduction="none")
    weighted = base * 7.0

    def cls_loss(loss_obj, positives: int) -> torch.Tensor:
        target_scores = torch.zeros(anchors, classes)
        for i in range(positives):
            target_scores[i, i % classes] = 1.0
        allowed = torch.ones_like(logits, dtype=torch.bool)
        loss_obj.bce.last_allowed_mask = allowed
        return loss_obj._classification_loss(weighted, target_scores, target_scores.sum().clamp(min=1))

    # Head balance: 10 positives (one2many) vs 1 positive (one2one) over the
    # same negative mass must not differ by anywhere near 10x.
    many = float(cls_loss(one2many, 10))
    one = float(cls_loss(one2one, 1))
    assert many > 0 and one > 0
    ratio = one / many
    assert ratio < 2.0, f"one2one cls loss is {ratio:.2f}x one2many's (expected < 2x)"
    # Composition stability: a 0-positive batch must not dwarf the positive one.
    empty = float(cls_loss(one2many, 0))
    assert empty / many < 2.0, f"0-positive batch cls loss is {empty / many:.2f}x the positive batch"

    # The two terms stay separately weighted, so cls_neg_scale still bites.
    one2one.cls_neg_scale = 4.0
    scaled = float(cls_loss(one2one, 1))
    assert scaled > one, "cls_neg_scale must weight the negative term"
