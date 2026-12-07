"""Real-data and GPU (RTX 2060 6 GiB) acceptance tests.

All tests in this module treat ``real_data_root`` and ``real_work_root`` as
strictly read-only: every generated image, SQLite DB, manifest, YOLO export,
checkpoint, and ONNX artifact is written inside pytest's ``tmp_path``.
"""
from __future__ import annotations

import csv
import json
import math
import os
import subprocess
import sys
from pathlib import Path

import cv2
import numpy as np
import pytest

from annotator import label_store
from blueprint_symbols import label_schema, real_page_eval, symbol_library
from blueprint_symbols.blueprint_sets import blueprint_sets, pdf_page_entries
from blueprint_symbols.dataset_manifest import build_manifest, trusted_training_instance
from blueprint_symbols.multiscale import plan_pyramid_tiles
from blueprint_symbols.neca_svg_compositor import NecaSymbolBank
from blueprint_symbols.page_detector import LocalPageDetector, decode_onnx_tile_outputs, is_blank_tile
from blueprint_symbols.partial_supervision import DEFAULT_PHASE2_LOSS_CFG, read_supervision
from scripts_export_onnx_detector import LAYOUT_XYWH_CLS_PROBS, export_onnx_detector
from scripts_export_yolo_tiles import run as export_yolo_tiles
from scripts_phase2_readiness import audit_prepared_evaluation, audit_training_negatives
from scripts_verify_yolo_export import verify_export

VRAM_LIMIT_BYTES = int(5.5 * (1 << 30))


def _require_real_data_root(real_data_root: Path | None) -> Path:
    if real_data_root is None:
        pytest.skip("real_data_root not configured (pass --real-data-root)")
    root = Path(real_data_root)
    if not root.is_dir():
        pytest.skip(f"real_data_root does not exist: {root}")
    return root


def _require_real_work_root(real_work_root: Path | None) -> Path:
    if real_work_root is None:
        pytest.skip("real_work_root not configured (pass --real-work-root)")
    root = Path(real_work_root)
    if not root.is_dir():
        pytest.skip(f"real_work_root does not exist: {root}")
    return root


def _require_cuda():
    torch = pytest.importorskip("torch")
    if not torch.cuda.is_available():
        pytest.skip("CUDA GPU unavailable")
    return torch


def _resolve_ref_image(ref: Path, raw: dict) -> Path:
    parsed = label_schema.parse_page_ref(ref)
    if parsed is not None:
        img_raw = Path(str(raw["image_path"]))
        return img_raw if img_raw.is_absolute() else (parsed[0].parent / img_raw).resolve()
    return (Path(ref).parent / str(raw["image_path"])).resolve()


def _assert_all_finite(torch, obj) -> None:
    if isinstance(obj, torch.Tensor):
        assert torch.isfinite(obj).all(), f"Non-finite tensor output: shape={tuple(obj.shape)}"
    elif isinstance(obj, (tuple, list)):
        for item in obj:
            _assert_all_finite(torch, item)
    elif isinstance(obj, dict):
        for value in obj.values():
            _assert_all_finite(torch, value)


def _assert_batch_parity(pt_out: np.ndarray, ort_out: np.ndarray, batch_size: int,
                         num_classes: int) -> None:
    # This project trains, evaluates and deploys the ordinary one-to-many head:
    # output0 is (batch, 4 + nc, anchors) with decoded pixel xywh and per-anchor
    # sigmoid class probabilities (see scripts_export_onnx_detector).
    assert pt_out.shape == ort_out.shape
    assert ort_out.ndim == 3 and ort_out.shape[0] == batch_size
    assert ort_out.shape[1] == 4 + num_classes, ort_out.shape
    assert np.isfinite(ort_out).all()
    abs_diff = np.abs(pt_out - ort_out)
    max_diff = float(abs_diff.max())
    if max_diff < 1e-3:
        return
    assert float(np.quantile(abs_diff, 0.98)) < 1e-3, f"ONNX/PyTorch parity diff too large: max={max_diff}"
    for b in range(batch_size):
        pt_dets = decode_onnx_tile_outputs(
            pt_out[b], confidence=0.25, output_layout=LAYOUT_XYWH_CLS_PROBS
        )
        ort_dets = decode_onnx_tile_outputs(
            ort_out[b], confidence=0.25, output_layout=LAYOUT_XYWH_CLS_PROBS
        )
        assert len(pt_dets) == len(ort_dets)
        for (p_box, p_cls, p_score), (o_box, o_cls, o_score) in zip(pt_dets, ort_dets):
            assert p_cls == o_cls
            assert np.allclose(p_box, o_box, atol=1e-2)
            assert np.isclose(p_score, o_score, atol=1e-3)


@pytest.mark.real_data
def test_real_blueprint_sets_and_label_store_isolation(real_data_root: Path | None) -> None:
    root = _require_real_data_root(real_data_root)

    sets = blueprint_sets(root)
    assert len(sets.training_pdfs()) > 0
    assert len(sets.pdfs("evaluation")) > 0
    assert not (set(sets.train) & set(sets.evaluation))

    pages = label_store.labeled_pages(root / "1_blueprints", data_root=root)
    assert set(pages.keys()) == {"train", "holdout", "evaluation"}
    train_refs = set(pages["train"])
    holdout_refs = set(pages["holdout"])
    eval_refs = set(pages["evaluation"])
    assert not (train_refs & holdout_refs)
    assert not (train_refs & eval_refs)
    assert not (holdout_refs & eval_refs)

    catalog_pairs = set(label_schema.CATALOG_DEVICES)
    catalog_classes = {f"{fam}.{var}" for fam, var in catalog_pairs}

    for split in ("train", "holdout", "evaluation"):
        for ref in pages[split][:20]:
            raw = label_schema.read_page(ref)
            tview = label_schema.load_training_page(ref)
            width = int(raw["image_width"])
            height = int(raw["image_height"])
            assert width > 0 and height > 0
            assert _resolve_ref_image(ref, raw).is_file()

            raw_instances = raw.get("instances") or []
            view_instances = tview.get("instances") or []
            assert len(raw_instances) == len(view_instances)
            for raw_inst, view_inst in zip(raw_instances, view_instances):
                x0, y0, x1, y1 = (float(v) for v in raw_inst["bbox_xyxy"])
                assert all(math.isfinite(v) for v in (x0, y0, x1, y1))
                assert 0.0 <= x0 < x1 <= float(width) and 0.0 <= y0 < y1 <= float(height)
                if trusted_training_instance(raw_inst):
                    cls_name = view_inst.get("symbol_family")
                    assert cls_name in catalog_classes, (
                        f"Non-catalog trusted instance on {ref}: {raw_inst.get('symbol_family')}.{raw_inst.get('symbol_variant')} -> {cls_name}"
                    )

    neca_dir = root / "2_component_libraries" / "neca_100_2013_svgs" / "NECA_100_Vector_Library"
    bank = NecaSymbolBank(neca_dir)
    assert bank.active_classes
    assert sum(bank.summary().values()) > 0
    for pool in bank.by_class.values():
        for glyph in pool:
            assert glyph.symbol_id
            assert glyph.alpha is not None and glyph.alpha.ndim == 2 and glyph.alpha.size > 0
            assert glyph.alpha.dtype == np.uint8 and bool((glyph.alpha > 0).any())
    for device_key in bank.by_device:
        assert device_key in catalog_classes

    libs_checked = 0
    for lib_name in (
        "legend_symbol_crops",
        "harvested_symbols",
        "blueprint_legend_crops",
        "synthetic_catalog_symbols",
    ):
        lib_dir = root / "2_component_libraries" / lib_name
        if not (lib_dir / "crops.json").is_file():
            continue
        libs_checked += 1
        all_glyphs, all_stats = symbol_library.library_glyphs(lib_dir, labeled_only=False)
        lbl_glyphs, lbl_stats = symbol_library.library_glyphs(lib_dir, labeled_only=True)
        assert all_stats["counts"].get("unreadable", 0) == 0
        assert lbl_stats["counts"].get("unreadable", 0) == 0
        for glyph in all_glyphs:
            assert glyph.alpha is not None and glyph.alpha.ndim == 2 and glyph.alpha.size > 0
            assert bool((glyph.alpha > 0).any())
        for glyph in lbl_glyphs:
            assert (glyph.family, glyph.variant) in catalog_pairs
    assert libs_checked >= 1


@pytest.mark.real_data
@pytest.mark.xfail(
    strict=True,
    reason=(
        "known data defect, not a test defect: the newest prepared Phase-2 "
        "manifest (work/phase2_v8_r11/prepared/source_manifest.json) splits "
        "val/test from synthetic walls-only composites cached from an earlier "
        "run (work/phase2_v8_r7/composited_neca/...) with zero reviewed real "
        "positive symbols, so `audit_prepared_evaluation` correctly reports it "
        "as not evaluation-grade. Fix the prepared manifest, and this xfail "
        "flips the suite red until the marker is removed. See "
        "docs/research/ml-symbol-detector-training-audit.md section 4C."
    ),
)
def test_real_prepared_phase2_dataset_passes_gates(real_work_root: Path | None) -> None:
    work_root = _require_real_work_root(real_work_root)
    preferred = work_root / "phase2_v8_r11" / "prepared" / "source_manifest.json"
    if preferred.is_file():
        manifest_path = preferred
    else:
        candidates = sorted(
            work_root.glob("phase2_v8*/prepared/source_manifest.json"),
            key=lambda p: p.stat().st_mtime_ns,
            reverse=True,
        )
        if not candidates:
            pytest.skip("no prepared phase2_v8* source_manifest.json found in real_work_root")
        manifest_path = candidates[0]

    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    assert manifest.get("val_test_independent") is True
    split_groups = manifest.get("split_groups") or {}
    for split in ("train", "val", "test"):
        assert split_groups.get(split), f"empty split_groups[{split}] in {manifest_path}"
    train_g = set(split_groups["train"])
    val_g = set(split_groups["val"])
    test_g = set(split_groups["test"])
    assert not (train_g & val_g)
    assert not (train_g & test_g)
    assert not (val_g & test_g)

    class_ids = manifest.get("class_ids") or {}
    assert class_ids and sorted(class_ids.values()) == list(range(len(class_ids)))

    readiness = audit_prepared_evaluation(manifest_path)
    assert readiness["ready"] is True, (
        f"Prepared manifest readiness failed for {manifest_path}: {readiness['problems']}"
    )

    data_yaml = manifest_path.parent / "yolo" / "data.yaml"
    assert data_yaml.is_file()
    supervision = read_supervision(data_yaml)
    assert supervision is not None
    assert supervision["class_ids"] == class_ids
    assert len(supervision["samples"]) > 0
    neg_audit = audit_training_negatives(data_yaml)
    assert neg_audit["ready"] is True, f"Training negative audit failed: {neg_audit['problems']}"


@pytest.mark.real_data
@pytest.mark.gpu
def test_real_ssl_backbone_transfers_and_runs_on_cuda(real_work_root: Path | None) -> None:
    torch = _require_cuda()
    pytest.importorskip("ultralytics")
    from blueprint_symbols.partial_yolo import PartialDetectionModel
    from blueprint_symbols.ssl_transfer import install_blueprint_weights, read_blueprint_weights
    from scripts_verify_ssl_transfer import verify_transfer

    work_root = _require_real_work_root(real_work_root)
    bb_path = work_root / "best_pretrain" / "backbone.pt"
    if not bb_path.is_file():
        pytest.skip(f"missing SSL backbone checkpoint: {bb_path}")

    report = verify_transfer(bb_path, classes=10)
    assert 4 in report["stride"]
    assert report["classes"] == 10
    assert report["transferred_tensors"] > 0

    payload = read_blueprint_weights(bb_path)
    torch.cuda.reset_peak_memory_stats()
    model = None
    x = None
    out = None
    try:
        model = PartialDetectionModel("yolo26n-p2.yaml", nc=10, verbose=False)
        transfer_report = install_blueprint_weights(model, payload)
        assert transfer_report["transferred_tensors"] == report["transferred_tensors"]

        model = model.to("cuda:0").eval()
        x = torch.rand((2, 3, 512, 512), device="cuda:0", dtype=torch.float32)
        with torch.inference_mode():
            with torch.amp.autocast("cuda", dtype=torch.float16):
                out = model(x)
        _assert_all_finite(torch, out)
        assert torch.cuda.max_memory_allocated() < VRAM_LIMIT_BYTES
    finally:
        del out, x, model
        torch.cuda.empty_cache()


@pytest.mark.real_data
@pytest.mark.gpu
@pytest.mark.slow
def test_phase1_ssl_real_pdfs_gpu_amp_steps(real_data_root: Path | None, tmp_path: Path) -> None:
    torch = _require_cuda()
    pytest.importorskip("ultralytics")
    pytest.importorskip("fitz")
    from torch.utils.data import DataLoader

    from blueprint_symbols.ssl_pretrain import BlueprintSSLDataset, BlueprintSSLLoss, Yolo26P2SSLModel
    from blueprint_symbols.ssl_transfer import read_ssl_backbone
    from scripts_pretrain_ssl import (
        _worker_init,
        accumulated_training_update,
        build_ssl_optimizer,
        save_checkpoints,
    )

    root = _require_real_data_root(real_data_root)
    sets = blueprint_sets(root)
    pdf_groups: dict[str, list[dict]] = {}
    pdfs_used = 0
    for pdf in sets.training_pdfs():
        try:
            entries = pdf_page_entries(pdf)
        except Exception:
            continue
        if not entries:
            continue
        gid = str(entries[0]["project_family_id"])
        pdf_groups.setdefault(gid, []).extend(entries)
        pdfs_used += 1
        if pdfs_used >= 4:
            break
    if not pdf_groups:
        pytest.skip("no readable training PDFs with drawable pages found")

    train_manifest = {
        "buckets": {
            "real_pdf_pages": {
                "weight": 1.0,
                "groups": pdf_groups,
            }
        }
    }
    neca_candidate = root / "2_component_libraries" / "neca_100_2013_svgs" / "NECA_100_Vector_Library"
    neca_dir = neca_candidate if (neca_candidate / "symbols.json").is_file() else None

    train_ds = BlueprintSSLDataset(
        train_manifest,
        size=512,
        items_per_epoch=16,
        seed=2026,
        uint8_output=True,
        neca_dir=neca_dir,
        page_hash_cache=tmp_path / "hashes.sqlite",
        pdf_thumbnail_cache_dir=tmp_path / "thumbs",
    )
    train_ds.set_epoch(0)
    train_loader = DataLoader(
        train_ds,
        batch_size=4,
        shuffle=False,
        num_workers=2,
        pin_memory=True,
        drop_last=True,
        worker_init_fn=_worker_init,
    )

    device = torch.device("cuda:0")
    torch.cuda.reset_peak_memory_stats()
    model = None
    criterion = None
    optimizer = None
    scheduler = None
    scaler = None
    try:
        model = Yolo26P2SSLModel("yolo26n-p2.yaml", imgsz=512).to(device)
        model.det_model.model[model.detect_idx].requires_grad_(False)
        detect_before = {
            k: v.detach().cpu().clone()
            for k, v in model.det_model.model[model.detect_idx].state_dict().items()
        }
        backbone_before = model.det_model.model[0].conv.weight.detach().cpu().clone()

        criterion = BlueprintSSLLoss(tensor_stats=True).to(device)
        optimizer = build_ssl_optimizer(model, "MuSGD", lr=5e-3)
        scheduler = torch.optim.lr_scheduler.LambdaLR(optimizer, lambda _: 1.0)
        scaler = torch.amp.GradScaler("cuda")

        model.train()
        steps = 0
        finite_grad_norms = 0
        history: list[dict] = []
        for batch in train_loader:
            stats = accumulated_training_update(
                model,
                criterion,
                optimizer,
                scaler,
                [batch],
                device=device,
                effective_batch=4,
            )
            assert math.isfinite(stats["loss"])
            assert math.isfinite(stats["l1"])
            assert math.isfinite(stats["edge"])
            if math.isfinite(stats["grad_norm"]):
                finite_grad_norms += 1
            history.append(stats)
            steps += 1
            if steps >= 4:
                break

        assert steps == 4
        assert finite_grad_norms >= 1
        assert torch.cuda.max_memory_allocated() < VRAM_LIMIT_BYTES

        detect_after = model.det_model.model[model.detect_idx].state_dict()
        for key, expected in detect_before.items():
            assert torch.equal(detect_after[key].detach().cpu(), expected), f"Detect changed: {key}"

        backbone_after = model.det_model.model[0].conv.weight.detach().cpu()
        assert torch.isfinite(backbone_after).all()
        assert not torch.equal(backbone_before, backbone_after)

        out_dir = tmp_path / "ssl_out"
        out_dir.mkdir(parents=True, exist_ok=True)
        save_checkpoints(
            out_dir,
            model,
            optimizer,
            scheduler,
            scaler,
            epoch=0,
            best_val=float(history[-1]["loss"]),
            history=history,
            is_best=True,
            fingerprint="real_pdfs_gpu_acceptance",
        )
        bb = read_ssl_backbone(out_dir / "best_yolo26n_p2_backbone.pt")
        assert bb["architecture"] == "yolo26n-p2.yaml"
        assert (out_dir / "last_pretrain.pt").is_file()
    finally:
        del scaler, scheduler, optimizer, criterion, model
        torch.cuda.empty_cache()


def _inspect_page(ref: Path) -> dict | None:
    try:
        raw = label_schema.read_page(ref)
        tview = label_schema.load_training_page(ref)
    except (OSError, ValueError, FileNotFoundError):
        return None
    if not isinstance(raw, dict):
        return None
    if not (raw.get("annotation_completeness_verified") is True or raw.get("verified_no_symbols") is True):
        return None
    if not _resolve_ref_image(ref, raw).is_file():
        return None
    is_blank = raw.get("verified_no_symbols") is True and not raw.get("instances")
    is_complete = raw.get("annotation_completeness_verified") is True and not raw.get("verified_no_symbols")
    if not is_blank and not is_complete:
        return None
    trusted = [
        inst for inst in (tview.get("instances") or [])
        if trusted_training_instance(inst) and inst.get("symbol_family") != label_schema.UNMAPPED
    ]
    max_box = max(
        (
            max(float(b[2]) - float(b[0]), float(b[3]) - float(b[1]))
            for inst in trusted
            for b in [inst["bbox_xyxy"]]
        ),
        default=0.0,
    )
    return {
        "ref": ref,
        "group": str(raw.get("project_family_id") or ""),
        "doc_id": str(raw.get("document_id") or ""),
        "image_sha256": str(raw.get("image_sha256") or ""),
        "is_blank": is_blank,
        "trusted_count": len(trusted),
        "max_box": max_box,
        "classes": {str(inst.get("symbol_family")) for inst in trusted},
    }


def _resolve_label_store_pages(root: Path, work_root: Path | None) -> dict[str, list[Path]]:
    """Discover labeled pages from ``work_root/labels`` (remote workstation layout)
    with fallback to ``root/1_blueprints``."""
    candidates: list[Path] = []
    if work_root is not None and (work_root / "labels").is_dir():
        candidates.append(work_root / "labels")
    candidates.append(root / "1_blueprints")
    for store in candidates:
        pages = label_store.labeled_pages(store, data_root=root)
        if any(pages.values()):
            return pages
    return {"train": [], "holdout": [], "evaluation": []}


def _discover_positive_real_annotations(work_root: Path | None, limit: int = 8) -> list[Path]:
    """Find positive, complete real blueprint annotations from prepared runs when
    the label store contains only verified-blank pages."""
    if work_root is None:
        return []
    manifest_path = work_root / "phase2_v8_r11" / "prepared" / "source_manifest.json"
    if not manifest_path.is_file():
        return []
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    found: list[Path] = []
    seen: set[str] = set()
    for row in manifest.get("real_holdout") or []:
        if row.get("verified_no_symbols"):
            continue
        ann = Path(str(row.get("annotation") or ""))
        if ann.is_file() and str(ann) not in seen:
            seen.add(str(ann))
            found.append(ann)
            if len(found) >= limit:
                return found
    for raw_path in (manifest.get("splits") or {}).get("train") or []:
        if "composited" in str(raw_path):
            continue
        ann = Path(str(raw_path))
        if not ann.is_file() or str(ann) in seen:
            continue
        info = _inspect_page(ann)
        if info is not None and not info["is_blank"] and info["trusted_count"] > 0:
            seen.add(str(ann))
            found.append(ann)
            if len(found) >= limit:
                return found
    return found


@pytest.mark.real_data
@pytest.mark.gpu
@pytest.mark.slow
def test_phase2_real_data_micro_pipeline_gpu_2epochs(
    real_data_root: Path | None,
    real_work_root: Path | None,
    tmp_path: Path,
) -> None:
    torch = _require_cuda()
    ultralytics = pytest.importorskip("ultralytics")
    from ultralytics import YOLO

    from blueprint_symbols.partial_supervision import build_masked_detection_trainer
    from blueprint_symbols.real_page_eval import build_real_eval_callback
    import scripts_train_ultralytics as train_cli

    root = _require_real_data_root(real_data_root)
    pages = _resolve_label_store_pages(root, real_work_root)

    # Select up to 2 evaluation pages from distinct project groups when available.
    eval_infos = [info for ref in pages["evaluation"] if (info := _inspect_page(ref)) is not None]
    eval_complete = sorted(
        (i for i in eval_infos if not i["is_blank"] and i["trusted_count"] > 0),
        key=lambda i: (i["max_box"] > 180.0, i["trusted_count"]),
    )
    eval_blank = [i for i in eval_infos if i["is_blank"]]
    selected_eval_infos: list[dict] = []
    seen_eval_groups: set[str] = set()
    for info in eval_complete:
        if info["group"] not in seen_eval_groups:
            selected_eval_infos.append(info)
            seen_eval_groups.add(info["group"])
            if len(selected_eval_infos) >= 2:
                break
    if len(selected_eval_infos) < 2:
        for info in eval_blank:
            if info["group"] not in seen_eval_groups:
                selected_eval_infos.append(info)
                seen_eval_groups.add(info["group"])
                if len(selected_eval_infos) >= 2:
                    break
    if len(selected_eval_infos) < 2:
        for info in eval_complete + eval_blank:
            if info["ref"] not in {s["ref"] for s in selected_eval_infos}:
                selected_eval_infos.append(info)
                seen_eval_groups.add(info["group"])
                if len(selected_eval_infos) >= 2:
                    break
    if not selected_eval_infos:
        pytest.skip("no usable evaluation pages found in label store")

    eval_classes = set().union(*(i["classes"] for i in selected_eval_infos))

    # Select up to 4 complete + 2 blank train pages outside evaluation project groups.
    train_infos = [
        info for ref in pages["train"]
        if (info := _inspect_page(ref)) is not None and info["group"] not in seen_eval_groups
    ]
    train_complete = sorted(
        (i for i in train_infos if not i["is_blank"] and i["trusted_count"] > 0),
        key=lambda i: (not bool(i["classes"] & eval_classes), i["max_box"] > 180.0, i["trusted_count"]),
    )
    if not train_complete:
        extra_pos = [
            info
            for ref in _discover_positive_real_annotations(real_work_root, limit=8)
            if (info := _inspect_page(ref)) is not None
            and not info["is_blank"]
            and info["trusted_count"] > 0
            and info["group"] not in seen_eval_groups
        ]
        train_complete = sorted(
            extra_pos,
            key=lambda i: (i["max_box"] > 180.0, i["trusted_count"]),
        )
    if not train_complete:
        pytest.skip("no positive complete train pages found in label store")
    selected_train_complete = train_complete[:4]
    selected_train_shas = {i["image_sha256"] for i in selected_train_complete if i["image_sha256"]}

    selected_train_blank: list[dict] = []
    seen_blank_docs: set[str] = set()
    for info in (i for i in train_infos if i["is_blank"]):
        if info["image_sha256"] and info["image_sha256"] in selected_train_shas:
            continue
        if info["doc_id"] in seen_blank_docs and len(selected_train_blank) < 2:
            continue
        selected_train_blank.append(info)
        if info["image_sha256"]:
            selected_train_shas.add(info["image_sha256"])
        seen_blank_docs.add(info["doc_id"])
        if len(selected_train_blank) >= 2:
            break
    if len(selected_train_blank) < 2:
        for info in (i for i in train_infos if i["is_blank"]):
            if info["ref"] not in {s["ref"] for s in selected_train_blank} and (
                not info["image_sha256"] or info["image_sha256"] not in selected_train_shas
            ):
                selected_train_blank.append(info)
                if len(selected_train_blank) >= 2:
                    break

    # Select up to 2 holdout pages (1 complete + 1 blank if available).
    holdout_infos = [
        info for ref in pages["holdout"]
        if (info := _inspect_page(ref)) is not None and info["group"] not in seen_eval_groups
    ]
    selected_holdout: list[Path] = []
    for want_blank in (False, True):
        for info in holdout_infos:
            if info["is_blank"] is want_blank and (
                want_blank or info["trusted_count"] > 0
            ):
                selected_holdout.append(info["ref"])
                break

    selected_train = [i["ref"] for i in selected_train_complete + selected_train_blank]
    selected_eval = [i["ref"] for i in selected_eval_infos]

    prep_dir = tmp_path / "prepared"
    prep_dir.mkdir(parents=True, exist_ok=True)
    manifest = build_manifest(
        selected_train + selected_eval,
        val_fraction=0.25,
        test_fraction=0.25,
        allow_partial_training=True,
        evaluation_files=selected_eval,
        holdout_files=selected_holdout,
        require_independent_test=len(seen_eval_groups) >= 2,
    )
    manifest_path = prep_dir / "source_manifest.json"
    manifest_path.write_text(json.dumps(manifest, indent=2), encoding="utf-8")

    yolo_dir = prep_dir / "yolo"
    export_yolo_tiles(
        manifest_path,
        yolo_dir,
        samples=2,
        train_variants=1,
        scales=(1.0,),
        overlap=192,
        allow_partial_training=True,
        real_blank_tiles_per_page=2,
        real_complete_tiles_per_page=2,
        real_blank_negative_fraction=1.0,
        real_complete_negative_fraction=1.0,
        eval_empty_keep_fraction=1.0,
        eval_blank_keep_fraction=1.0,
    )
    verify_report = verify_export(yolo_dir)
    assert verify_report["ok"] is True

    repo_root = Path(__file__).resolve().parents[1]
    env = dict(os.environ)
    env["PYTHONPATH"] = (
        f"{repo_root}{os.pathsep}{env['PYTHONPATH']}" if env.get("PYTHONPATH") else str(repo_root)
    )
    preflight_proc = subprocess.run(
        [sys.executable, str(repo_root / "scripts_preflight_training.py"), str(manifest_path), "--samples", "2"],
        env=env,
        capture_output=True,
        text=True,
        check=True,
    )
    preflight_report = json.loads(preflight_proc.stdout)
    assert preflight_report["sampled_tiles"] > 0

    if ultralytics.__version__ != "8.4.216":
        pytest.skip(f"Phase-2 masked trainer requires ultralytics==8.4.216, got {ultralytics.__version__}")

    init_weights = None
    if real_work_root is not None:
        candidate = Path(real_work_root) / "best_pretrain" / "backbone.pt"
        if candidate.is_file():
            init_weights = candidate

    data_yaml = yolo_dir / "data.yaml"
    config = train_cli.plan(
        data_yaml,
        batch=4,
        epochs=2,
        imgsz=512,
        workers=0,
        real_eval_every=1,
        real_eval_manifest=manifest_path,
        real_eval_blank_pages=2,
        real_eval_complete_pages=2,
        real_patience=0,
        init_weights=init_weights,
    )
    ssl_trainer = build_masked_detection_trainer(
        data_yaml, init_weights, loss_cfg=DEFAULT_PHASE2_LOSS_CFG
    )

    projects_dir = tmp_path / "runs"
    run_name = "micro_phase2"
    torch.cuda.reset_peak_memory_stats()
    model = None
    try:
        model = YOLO(config["architecture"])
        model.add_callback(
            "on_fit_epoch_end",
            build_real_eval_callback(
                manifest_path=manifest_path,
                every_epochs=1,
                max_blank_pages=2,
                max_complete_pages=2,
                imgsz=512,
            ),
        )
        selection = train_cli.build_real_selection_callbacks(patience=0)
        model.add_callback("on_train_start", selection["on_train_start"])
        model.add_callback("on_fit_epoch_end", selection["on_fit_epoch_end"])

        keywords = {
            k: v for k, v in config.items() if k in (
                "epochs", "imgsz", "batch", "optimizer", "lr0", "amp", "device", "workers",
                "cache", "mosaic", "mixup", "close_mosaic", "hsv_h", "hsv_s", "hsv_v",
                "fliplr", "flipud", "degrees", "translate", "scale", "shear",
                "perspective", "patience", "cos_lr", "seed", "pretrained", "nbs", "lrf",
                "warmup_epochs", "warmup_bias_lr", "box", "cls", "dfl", "cls_pw",
            )
        }
        keywords["project"] = str(projects_dir)
        keywords["name"] = run_name
        keywords["exist_ok"] = True
        keywords["plots"] = False

        model.train(data=config["data"], trainer=ssl_trainer, **keywords)
        assert torch.cuda.max_memory_allocated() < VRAM_LIMIT_BYTES
    finally:
        del model
        torch.cuda.empty_cache()

    run_dir = projects_dir / run_name
    assert (run_dir / "weights" / "last.pt").is_file()

    eval_jsonl = run_dir / "real_eval_metrics.jsonl"
    assert eval_jsonl.is_file()
    eval_rows = [
        json.loads(line)
        for line in eval_jsonl.read_text(encoding="utf-8").splitlines()
        if line.strip()
    ]
    assert len(eval_rows) == 2
    for row in eval_rows:
        assert math.isfinite(float(row["real_score"]))

    results_csv = run_dir / "results.csv"
    assert results_csv.is_file()
    with results_csv.open("r", encoding="utf-8") as handle:
        csv_rows = [
            {k.strip(): v.strip() for k, v in row.items() if k is not None}
            for row in csv.DictReader(handle)
        ]
    assert len(csv_rows) == 2
    for row in csv_rows:
        loss_keys = [k for k in row if k.startswith("train/") and k.endswith("_loss")]
        assert loss_keys
        for k in loss_keys:
            assert math.isfinite(float(row[k])), f"Non-finite training loss {k}={row[k]}"


@pytest.mark.real_data
@pytest.mark.gpu
@pytest.mark.onnx
@pytest.mark.slow
def test_real_phase2_checkpoint_onnx_export_and_full_page_parity(
    real_data_root: Path | None,
    real_work_root: Path | None,
    tmp_path: Path,
) -> None:
    torch = _require_cuda()
    pytest.importorskip("ultralytics")
    pytest.importorskip("onnx")
    ort = pytest.importorskip("onnxruntime")
    from ultralytics import YOLO

    root = _require_real_data_root(real_data_root)
    work_root = _require_real_work_root(real_work_root)

    ckpt_path = work_root / "phase2_v8_r11" / "runs" / "phase2_v8_r11" / "weights" / "best_real.pt"
    if not ckpt_path.is_file():
        pytest.skip(f"missing Phase-2 checkpoint: {ckpt_path}")

    pages = _resolve_label_store_pages(root, work_root)
    # Prefer positive held-out real pages (when present), then building-disjoint
    # evaluation pages, then holdout pages.
    pos_holdout = _discover_positive_real_annotations(work_root, limit=4)
    eval_refs = pos_holdout + list(pages.get("evaluation") or []) + list(pages.get("holdout") or [])
    if not eval_refs:
        pytest.skip("no evaluation or holdout pages found in label store")

    chosen_img: np.ndarray | None = None
    chosen_raw: dict | None = None
    fallback: tuple[np.ndarray, dict] | None = None
    for ref in eval_refs:
        raw = label_schema.read_page(ref)
        img_path = _resolve_ref_image(ref, raw)
        if not img_path.is_file():
            continue
        img = cv2.imread(str(img_path), cv2.IMREAD_COLOR)
        if img is None:
            continue
        if fallback is None:
            fallback = (img, raw)
        if raw.get("annotation_completeness_verified") is True and not raw.get("verified_no_symbols") and raw.get("instances"):
            chosen_img, chosen_raw = img, raw
            break
    if chosen_img is None and fallback is not None:
        chosen_img, chosen_raw = fallback
    if chosen_img is None or chosen_raw is None:
        pytest.skip("no readable evaluation page PNG found")

    h, w = chosen_img.shape[:2]
    cx, cy = w // 2, h // 2
    for inst in chosen_raw.get("instances") or []:
        box = inst.get("bbox_xyxy")
        if isinstance(box, (list, tuple)) and len(box) == 4:
            cx = int(round(0.5 * (float(box[0]) + float(box[2]))))
            cy = int(round(0.5 * (float(box[1]) + float(box[3]))))
            break

    x0 = max(0, min(max(0, w - 512), cx - 256))
    y0 = max(0, min(max(0, h - 512), cy - 256))
    crop = chosen_img[y0:y0 + 512, x0:x0 + 512]
    if crop.shape[0] != 512 or crop.shape[1] != 512:
        pad = np.full((512, 512, 3), 255, dtype=np.uint8)
        pad[:crop.shape[0], :crop.shape[1]] = crop
        crop = pad
    verify_tile = tmp_path / "verify_tile.png"
    assert cv2.imwrite(str(verify_tile), crop)

    from blueprint_symbols.ssl_transfer import read_blueprint_weights

    onnx_path = tmp_path / "best_real.onnx"
    payload_eval = read_blueprint_weights(ckpt_path).get("real_eval") or {}
    checkpoint_margin_ok = payload_eval.get("margin_ok") is True
    torch.cuda.empty_cache()
    try:
        export_report = export_onnx_detector(
            ckpt_path,
            output=onnx_path,
            imgsz=512,
            verify_image=verify_tile,
        )
    except ValueError as exc:
        # The promotion gate is the point of this check: a checkpoint whose
        # cutoff does not clear the blank-page maximum must not become a
        # deployable artifact. r11's best_real.pt is exactly that case
        # (real_score -0.644, tier 1, margin_ok false, 31 blank false
        # positives on the locked test pages), so it is expected to be
        # refused here rather than silently exported as before.
        assert "blank-page" in str(exc), f"unexpected export refusal: {exc}"
        assert not checkpoint_margin_ok
        pytest.skip(f"{ckpt_path.name} fails the blank-margin promotion gate: {exc}")
    finally:
        torch.cuda.empty_cache()
    assert checkpoint_margin_ok, (
        "an export that passed the promotion gate must have had margin_ok"
    )

    meta_path = Path(f"{onnx_path}.json")
    assert onnx_path.is_file() and meta_path.is_file()
    meta = json.loads(meta_path.read_text(encoding="utf-8"))
    assert meta["output_layout"] == LAYOUT_XYWH_CLS_PROBS
    assert export_report["output_layout"] == LAYOUT_XYWH_CLS_PROBS
    assert meta["imgsz"] == 512
    assert meta["end2end"] is False
    assert meta["output_shape"][1] == 4 + len(meta["names"])
    assert any(int(b) > 1 for b in meta.get("parity_batches") or ())
    assert meta.get("parity_detections_match") is True

    # Build 4 distinct 512x512 tiles from the real evaluation page for B=1 and B=4 parity.
    tiles_4: list[np.ndarray] = []
    offsets = (
        (x0, y0),
        (max(0, min(max(0, w - 512), x0 + 192)), y0),
        (x0, max(0, min(max(0, h - 512), y0 + 192))),
        (max(0, min(max(0, w - 512), w // 3)), max(0, min(max(0, h - 512), h // 3))),
    )
    for ox, oy in offsets:
        patch = chosen_img[oy:oy + 512, ox:ox + 512]
        if patch.shape[0] != 512 or patch.shape[1] != 512:
            pad = np.full((512, 512, 3), 255, dtype=np.uint8)
            pad[:patch.shape[0], :patch.shape[1]] = patch
            patch = pad
        tiles_4.append(patch)

    pt_model = YOLO(str(ckpt_path)).model.float().eval().cpu()
    pt_model.fuse()
    pt_model.model[-1].export = True
    sess = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"])

    for batch_size in (1, 4):
        batch_np = np.ascontiguousarray(
            np.stack(
                [
                    t[:, :, ::-1].astype(np.float32).transpose(2, 0, 1) / 255.0
                    for t in tiles_4[:batch_size]
                ],
                axis=0,
            ),
            dtype=np.float32,
        )
        with torch.no_grad():
            pt_raw = pt_model(torch.from_numpy(batch_np))
            pt_out = (pt_raw[0] if isinstance(pt_raw, (tuple, list)) else pt_raw).cpu().numpy()
        ort_out = sess.run(["output0"], {"images": batch_np})[0]
        _assert_batch_parity(pt_out, ort_out, batch_size, len(meta["names"]))

    detector = LocalPageDetector(onnx_path)
    assert set(detector.mapped_classes()) == set(detector.names.values())

    onnx_dets, info = detector.detect_page(chosen_img, confidence=0.25, overlap=192)
    pt_dets, n_tiles_pt = real_page_eval.predict_full_page_torch(
        pt_model,
        chosen_img,
        names=detector.names,
        imgsz=512,
        overlap=192,
        confidence=0.25,
        batch_size=4,
        device=torch.device("cpu"),
        max_raw=None,
    )

    assert info["tiles"] == n_tiles_pt
    if info["skipped_blank_tiles"] > 0:
        # LocalPageDetector skips blank tiles (min >= 250) while predict_full_page_torch
        # evaluates all tiles; exclude any detection supported solely by blank tiles.
        all_tiles = plan_pyramid_tiles(w, h, tile_size=512, overlap=192, source_scales=(1.0,))
        evaluated_indices = {
            idx for idx, tile in enumerate(all_tiles)
            if not is_blank_tile(LocalPageDetector._extract_tile_native(chosen_img, tile))
        }
        pt_dets = [
            d for d in pt_dets
            if set(d.get("supporting_tiles") or ()) & evaluated_indices
        ]

    assert len(onnx_dets) == len(pt_dets)
    for od, pd in zip(onnx_dets, pt_dets):
        assert od["symbol_family"] == pd["symbol_family"]
        assert np.allclose(od["bbox_xyxy"], pd["bbox_xyxy"], atol=1e-2)
        assert np.isclose(od["confidence"], pd["confidence"], atol=1e-3)


@pytest.mark.gpu
def test_gpu_ssl_eval_amp_persistent_workers_and_torch_device_coercion(tmp_path: Path) -> None:
    """Verify GPU-specific SSL & Phase-2 invariants on CUDA:
    1. evaluate_ssl_model returns JSON-serializable Python floats under tensor_stats=True.
    2. BlueprintSSLLoss runs in FP32 inside FP16 autocast without overflow at 512px.
    3. BlueprintSSLDataset.set_epoch propagates across persistent_workers=True.
    4. predict_full_page_torch handles string/int CUDA devices and FP16 models on CPU.
    """
    torch = _require_cuda()
    pytest.importorskip("ultralytics")
    from torch.utils.data import DataLoader

    from blueprint_symbols.partial_yolo import PartialDetectionModel
    from blueprint_symbols.ssl_pretrain import BlueprintSSLDataset, BlueprintSSLLoss, Yolo26P2SSLModel
    from scripts_pretrain_ssl import _worker_init, evaluate_ssl_model

    # 1 & 2: BlueprintSSLLoss inside FP16 autocast at 512px + evaluate_ssl_model JSON floats.
    device = torch.device("cuda:0")
    criterion = BlueprintSSLLoss(tensor_stats=True).to(device)
    pred = torch.rand((2, 3, 512, 512), device=device, dtype=torch.float16)
    target = torch.full((2, 3, 512, 512), 0.96, device=device, dtype=torch.float16)
    target[:, :, 200:220, 200:220] = 0.05
    mask = torch.ones((2, 1, 512, 512), device=device, dtype=torch.float16)
    with torch.amp.autocast("cuda", dtype=torch.float16):
        loss, stats = criterion(pred, target, mask)
    assert loss.dtype == torch.float32
    assert torch.isfinite(loss).all()

    ssl_model = Yolo26P2SSLModel("yolo26n-p2.yaml", imgsz=128).to(device).eval()
    batch_deg = torch.randint(0, 255, (2, 3, 128, 128), dtype=torch.uint8)
    batch_clean = batch_deg.clone()
    batch_mask = torch.zeros((2, 1, 128, 128), dtype=torch.uint8)
    eval_metrics = evaluate_ssl_model(
        ssl_model, criterion, [(batch_deg, batch_clean, batch_mask)], device=device
    )
    for k in ("loss", "l1", "edge"):
        assert isinstance(eval_metrics[k], float), f"{k} must be Python float, got {type(eval_metrics[k])}"
        assert math.isfinite(eval_metrics[k])
    assert json.dumps(eval_metrics)
    del ssl_model, pred, target, mask
    torch.cuda.empty_cache()

    # 3: persistent_workers=True must see set_epoch(1) updates.
    img_path = tmp_path / "sheet.png"
    sheet = np.full((256, 256, 3), 248, dtype=np.uint8)
    cv2.rectangle(sheet, (40, 40), (210, 210), (20, 20, 20), 2)
    cv2.circle(sheet, (128, 128), 24, (10, 10, 10), 2)
    assert cv2.imwrite(str(img_path), sheet)
    manifest = {
        "buckets": {"rasters": {"weight": 1.0, "groups": {"g0": [str(img_path)]}}}
    }
    ds = BlueprintSSLDataset(
        manifest, size=128, items_per_epoch=4, seed=42, uint8_output=True,
        crop_reuse_views=1, batch_interleave=2, clean_fraction=0.0,
    )
    loader = DataLoader(
        ds, batch_size=2, shuffle=False, num_workers=2,
        worker_init_fn=_worker_init, persistent_workers=True,
    )
    ds.set_epoch(0)
    ep0 = torch.cat([deg for deg, _, _ in loader], dim=0)
    ds.set_epoch(1)
    ep1 = torch.cat([deg for deg, _, _ in loader], dim=0)
    assert not torch.equal(ep0, ep1), "persistent_workers froze dataset at epoch 0"

    # 4: predict_full_page_torch handles string/int CUDA devices and FP16 models on CPU.
    page = np.full((128, 128, 3), 245, dtype=np.uint8)
    cv2.circle(page, (64, 64), 12, (15, 15, 15), 2)
    det_model = PartialDetectionModel("yolo26n-p2.yaml", nc=2, verbose=False).eval()
    dets_cuda_str, n1 = real_page_eval.predict_full_page_torch(
        det_model, page, names={0: "a", 1: "b"}, imgsz=128, overlap=32, confidence=0.5, device="cuda:0"
    )
    dets_cuda_int, n2 = real_page_eval.predict_full_page_torch(
        det_model, page, names={0: "a", 1: "b"}, imgsz=128, overlap=32, confidence=0.5, device=0
    )
    half_cpu = det_model.cpu().half()
    dets_cpu_fp16, n3 = real_page_eval.predict_full_page_torch(
        half_cpu, page, names={0: "a", 1: "b"}, imgsz=128, overlap=32, confidence=0.5, device="cpu"
    )
    assert n1 == n2 == n3 == 1
    assert isinstance(dets_cuda_str, list) and isinstance(dets_cuda_int, list) and isinstance(dets_cpu_fp16, list)
    del det_model, half_cpu
    torch.cuda.empty_cache()
