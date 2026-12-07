"""Phase-1 SSL system tests: convergence, loss invariants, checkpoint lifecycle, and fork-safe caching."""
from __future__ import annotations

import json
import math
import multiprocessing as mp
import os
import sqlite3
import sys
import types
from collections import Counter
from pathlib import Path
from types import SimpleNamespace

import cv2
import numpy as np
import pytest

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

torch = pytest.importorskip("torch")
ultralytics = pytest.importorskip("ultralytics")
import torch.nn.functional as F  # noqa: E402

from blueprint_symbols.label_schema import CATALOG_DEVICES  # noqa: E402
from blueprint_symbols.page_hash_cache import EVALUATION, PageHashCache  # noqa: E402
from blueprint_symbols.partial_supervision import (  # noqa: E402
    build_masked_detection_trainer,
    read_supervision,
)
from blueprint_symbols.partial_yolo import PartialDetectionModel  # noqa: E402
from blueprint_symbols.ssl_pretrain import (  # noqa: E402
    BlueprintSSLDataset,
    BlueprintSSLLoss,
    Yolo26P2SSLModel,
)
from blueprint_symbols.ssl_transfer import (  # noqa: E402
    ARCHITECTURE,
    KIND,
    build_ssl_detection_trainer,
    read_ssl_backbone,
)
from scripts_pretrain_ssl import (  # noqa: E402
    _normalize_bucket_weights,
    build_ssl_dataloaders,
    build_ssl_lr_lambda,
    build_ssl_optimizer,
    build_pretrain_manifests,
    evaluate_ssl_model,
    install_ssl_initialization,
    save_checkpoints,
)
from scripts_verify_ssl_transfer import verify_transfer  # noqa: E402


def _identity_collate(batch):
    """Preserve per-sample metadata dicts across DataLoader workers."""
    return batch


def _make_synthetic_blueprint_batch(
    batch_size: int = 2,
    size: int = 128,
) -> tuple[torch.Tensor, torch.Tensor, torch.Tensor]:
    """Build a deterministic structured blueprint batch (degraded, clean, MIM mask)."""
    targets, degradeds, masks = [], [], []
    for idx in range(batch_size):
        clean = np.full((size, size, 3), 250, dtype=np.uint8)
        cv2.rectangle(clean, (12, 12), (size - 12, size - 12), (24, 24, 24), 2)
        cv2.line(clean, (12, size // 2 + idx * 8), (size - 12, size // 2 + idx * 8), (20, 20, 20), 2)
        cv2.line(clean, (size // 2 - idx * 8, 12), (size // 2 - idx * 8, size - 12), (20, 20, 20), 2)
        cv2.circle(clean, (36 + idx * 10, 36), 10, (15, 15, 15), 2)
        cv2.circle(clean, (size - 36, size - 36 - idx * 10), 8, (15, 15, 15), 2)
        cv2.putText(
            clean,
            "S3" if idx == 0 else "GFI",
            (26, size - 28),
            cv2.FONT_HERSHEY_SIMPLEX,
            0.5,
            (20, 20, 20),
            2,
        )

        mask = np.zeros((1, size, size), dtype=np.float32)
        mask[:, 24:56, 24:56] = 1.0
        mask[:, 72:96, 68:100] = 1.0

        degraded = cv2.GaussianBlur(clean, (3, 3), 0.7)
        degraded[mask[0] > 0.5] = 248

        clean_rgb = np.ascontiguousarray(clean[:, :, ::-1]).transpose(2, 0, 1)
        deg_rgb = np.ascontiguousarray(degraded[:, :, ::-1]).transpose(2, 0, 1)
        targets.append(torch.from_numpy(clean_rgb).float().div_(255.0))
        degradeds.append(torch.from_numpy(deg_rgb).float().div_(255.0))
        masks.append(torch.from_numpy(mask))
    return torch.stack(degradeds), torch.stack(targets), torch.stack(masks)


def _make_minimal_phase2_dataset(root: Path, names: dict[int, str]) -> Path:
    """Create minimal valid Phase-2 YOLO data.yaml + phase2_supervision.json for 6 classes."""
    (root / "images" / "train").mkdir(parents=True, exist_ok=True)
    (root / "labels" / "train").mkdir(parents=True, exist_ok=True)
    (root / "images" / "train" / "s0.png").write_bytes(b"PNG")
    (root / "labels" / "train" / "s0.txt").write_text("", encoding="utf-8")

    names_yaml = "\n".join(f"  {idx}: {name}" for idx, name in names.items())
    data_yaml = root / "data.yaml"
    data_yaml.write_text(
        f"path: .\ntrain: images/train\nval: images/train\nnames:\n{names_yaml}\n",
        encoding="utf-8",
    )
    (root / "phase2_supervision.json").write_text(
        json.dumps(
            {
                "format_version": 1,
                "partial_training_enabled": True,
                "class_ids": {name: idx for idx, name in names.items()},
                "samples": {"s0": []},
            }
        ),
        encoding="utf-8",
    )
    return data_yaml


def _extract_detection_neck_features(det_model: torch.nn.Module, probe: torch.Tensor) -> list[torch.Tensor]:
    """Capture [P2, P3, P4, P5] feature maps fed into the Detect layer during eval forward."""
    captured: list[torch.Tensor] = []

    def _capture_detect_inputs(_module, args):
        captured.extend(t.detach().clone() for t in args[0])

    was_training = det_model.training
    det_model.eval()
    hook = det_model.model[-1].register_forward_pre_hook(_capture_detect_inputs)
    try:
        with torch.inference_mode():
            _ = det_model(probe)
    finally:
        hook.remove()
        det_model.train(was_training)
    return captured


def _make_test_pdf(fitz_mod, path: Path, page_texts: list[str]) -> Path:
    """Create a real multi-page vector PDF with deterministic geometry and labels."""
    path.parent.mkdir(parents=True, exist_ok=True)
    doc = fitz_mod.open()
    try:
        for text in page_texts:
            page = doc.new_page(width=400, height=400)
            page.draw_rect(fitz_mod.Rect(24, 24, 376, 376), color=(0, 0, 0), width=2)
            page.draw_line((24, 200), (376, 200), color=(0, 0, 0), width=1.5)
            page.draw_line((200, 24), (200, 376), color=(0, 0, 0), width=1.5)
            page.draw_circle((110, 110), 16, color=(0, 0, 0), width=1.5)
            page.insert_text((42, 72), text, fontsize=14, color=(0, 0, 0))
        doc.save(path)
    finally:
        doc.close()
    return path


def _fork_worker_probe(cache: PageHashCache, pdf_a: Path, pdf_b: Path, queue) -> None:
    """Child-process worker verifying post-fork PID refresh and SQLite isolation."""
    try:
        pid = os.getpid()
        db = cache._db()
        dup_a0 = cache.is_duplicate(pdf_a, 0)
        dup_b0 = cache.is_duplicate(pdf_b, 0)
        dup_b1 = cache.is_duplicate(pdf_b, 1)
        queue.put((pid, cache._pid, id(db), dup_a0, dup_b0, dup_b1, None))
    except Exception as exc:  # pragma: no cover - surfaced in parent assertion
        queue.put((os.getpid(), getattr(cache, "_pid", None), None, None, None, None, repr(exc)))


@pytest.mark.torch_cpu
@pytest.mark.slow
def test_ssl_overfit_one_batch_converges_with_frozen_detect():
    """Overfit one structured synthetic batch: loss drops cleanly while Detect stays frozen."""
    torch.manual_seed(2026)
    previous_threads = torch.get_num_threads()
    torch.set_num_threads(min(previous_threads, 2))
    try:
        degraded, target, mask = _make_synthetic_blueprint_batch(batch_size=2, size=128)
        model = Yolo26P2SSLModel("yolo26n-p2.yaml", imgsz=128).train()
        detect = model.det_model.model[model.detect_idx]
        detect.requires_grad_(False)
        detect_snapshot = [p.detach().clone() for p in detect.parameters()]

        criterion = BlueprintSSLLoss()
        optimizer = build_ssl_optimizer(model, "MuSGD", lr=5e-3)

        initial_stats = None
        final_stats = None
        # The loss composition changed (ink-weighted edge term, mask-aware batch
        # weighting), so the same 30-step budget now yields a slightly different
        # reduction; a longer budget keeps this a strong convergence requirement
        # rather than a looser threshold.
        for step in range(60):
            optimizer.zero_grad(set_to_none=True)
            pred = model(degraded)
            loss, stats = criterion(pred, target, mask)
            loss.backward()

            if step == 0:
                assert pred.shape == target.shape
                assert torch.isfinite(pred).all()
                assert torch.isfinite(loss)
                initial_stats = stats
                for layer_idx in (0, 8, 10, 28):
                    grads = [
                        p.grad
                        for p in model.det_model.model[layer_idx].parameters()
                        if p.requires_grad
                    ]
                    assert grads and all(g is not None and torch.isfinite(g).all() for g in grads)
                    assert sum(float(g.abs().sum()) for g in grads) > 0.0
                assert all(p.grad is None for p in detect.parameters())

            torch.nn.utils.clip_grad_norm_(model.parameters(), 2.0)
            optimizer.step()
            final_stats = stats

        assert initial_stats is not None and final_stats is not None
        assert final_stats["loss"] < 0.55 * initial_stats["loss"]
        assert final_stats["l1"] < initial_stats["l1"]
        assert final_stats["edge"] < initial_stats["edge"]
        for before, after in zip(detect_snapshot, detect.parameters()):
            assert torch.equal(before, after)
    finally:
        torch.set_num_threads(previous_threads)


@pytest.mark.torch_cpu
def test_ssl_loss_ultra_sparse_ink_does_not_own_an_almost_blank_crop():
    """A few stray dark pixels must not take the ink share of a whole crop.

    Audit finding: ``BlueprintSSLLoss`` normalizes ink and paper separately
    and gives ink 2/3 of the crop loss, so a 256x256 crop holding three stray
    dark pixels put ~2.5 of loss (and ~175,000x the paper pixel gradient) on
    those three pixels. The ink denominator is floored, so an almost blank
    crop is reconstructed as paper while crops with real linework (>= 1.5%
    ink, the crop sampler's own acceptance rule) are untouched.
    """
    size = 256
    target = torch.ones((1, 3, size, size), dtype=torch.float32)
    for y, x in ((40, 40), (150, 90), (200, 200)):
        target[:, :, y, x] = 0.0
    mask = torch.zeros((1, 1, size, size), dtype=torch.float32)

    def run(min_ink_fraction: float) -> tuple[float, float, float]:
        criterion = BlueprintSSLLoss(mask_weight=0.0, edge_weight=0.0,
                                     min_ink_fraction=min_ink_fraction)
        pred = torch.full((1, 3, size, size), 0.5, dtype=torch.float32,
                          requires_grad=True)
        loss, stats = criterion(pred, target, mask)
        assert loss.item() == pytest.approx(stats["l1"])
        loss.backward()
        assert pred.grad is not None and torch.isfinite(pred.grad).all()
        ink_grad = float(pred.grad[:, :, [40, 150, 200], [40, 90, 200]].abs().sum())
        paper_grad = float(pred.grad.abs().sum()) - ink_grad
        return float(loss.item()), ink_grad, paper_grad

    legacy_loss, legacy_ink_grad, legacy_paper_grad = run(0.0)
    floored_loss, floored_ink_grad, floored_paper_grad = run(BlueprintSSLLoss().min_ink_fraction)

    # The pre-fix objective really did put most of the crop on 3 pixels.
    assert legacy_loss == pytest.approx(1.5, rel=1e-6)
    assert legacy_ink_grad > 1.5 * legacy_paper_grad
    # ... and the default objective no longer does.
    assert floored_loss < 0.5 * legacy_loss
    assert floored_ink_grad < 0.25 * floored_paper_grad
    assert floored_paper_grad > 0.0

    # Crops with actual linework keep their exact previous weighting: the
    # floor (0.05% of the crop) sits below the sampler's 1.5% ink rule.
    small = 64
    sparse = torch.ones((1, 3, small, small), dtype=torch.float32)
    sparse[:, :, 31:33, 31:33] = 0.0            # 4 ink pixels of 4096
    pred = torch.ones_like(sparse, requires_grad=True)
    loss, _ = BlueprintSSLLoss(mask_weight=0.0, edge_weight=0.0)(pred, sparse, mask[:, :, :small, :small])
    assert loss.item() == pytest.approx(2.0, rel=1e-6)   # unchanged: 2/3 * ink L1


@pytest.mark.torch_cpu
def test_ssl_loss_ink_threshold_is_paper_relative():
    """Ink is decided relative to each crop's own paper level.

    A faint cyan/gray CAD stroke (luminance 0.85 on 0.88 paper) must count as
    ink, and a sheet whose paper was darkened to 0.70 by ``mutate_linework``
    must not be counted as 100% ink - that degenerated the ink/paper balance
    into a plain L1 and removed the linework emphasis entirely.
    """
    criterion = BlueprintSSLLoss(mask_weight=0.0, edge_weight=0.0)
    size = 64
    mask = torch.zeros((1, 1, size, size), dtype=torch.float32)

    faint = torch.full((1, 3, size, size), 0.88, dtype=torch.float32)
    # A faint CAD stroke: 9% darker than this crop's paper level (0.80 on 0.88),
    # i.e. exactly the stroke an absolute 0.80 threshold reads as paper.
    faint[:, :, 20:44, 32:36] = 0.80
    assert float(criterion._ink_mask(faint.mean(dim=1, keepdim=True))
                 [:, :, 20:44, 32:36].sum()) > 0, "faint stroke must be ink"
    grad = torch.zeros_like(faint, requires_grad=True)
    loss, _ = criterion(grad, faint, mask)
    loss.backward()
    stroke_grad = float(grad.grad[:, :, 20:44, 32:36].abs().sum())
    paper_grad = float(grad.grad[:, :, :16, :].abs().sum())
    # Ink emphasis is 2:1 over paper, so an ink pixel now out-weights a paper one.
    per_pixel_stroke = stroke_grad / (24 * 4 * 3)
    per_pixel_paper = paper_grad / (16 * 64 * 3)
    assert per_pixel_stroke > per_pixel_paper * 1.5, (per_pixel_stroke, per_pixel_paper)

    tinted = torch.full((1, 3, size, size), 0.70, dtype=torch.float32)   # darkened paper
    tinted[:, :, 20:44, 32:36] = 0.12                                    # real ink
    ink_fraction = float(criterion._ink_mask(tinted.mean(dim=1, keepdim=True)).mean())
    assert ink_fraction < 0.10, f"tinted paper read as {ink_fraction:.2%} ink"
    _, tinted_stats = criterion(tinted, tinted, mask)
    assert tinted_stats["l1"] == 0.0                  # perfect prediction stays zero
    # A prediction that is wrong everywhere by the same amount is weighting-
    # invariant, so err the ink twice as hard as the paper: then the balanced
    # loss must differ from the plain mean, which is what the absolute
    # threshold used to make equal.
    wrong = (tinted + 0.2).clamp(0.0, 1.0)
    wrong[:, :, 20:44, 32:36] = (tinted[:, :, 20:44, 32:36] + 0.4).clamp(0.0, 1.0)
    _, wrong_stats = criterion(wrong, tinted, mask)
    plain_l1 = float((wrong - tinted).abs().sum(dim=1).mean())
    assert wrong_stats["l1"] != pytest.approx(plain_l1, rel=1e-3)


@pytest.mark.torch_cpu
def test_ssl_loss_mask_weight_reweights_samples_inside_a_batch():
    """Mask weighting must reach the batch, not just pixels inside a sample.

    Per-sample normalization keeps each crop's ink/paper balance intact, but on
    its own it cancels mask_weight ACROSS samples: a fully masked (MIM) crop and
    an unmasked clean one then contribute the same weight to the batch average,
    diluting the masked-restoration objective by whatever clean view shares the
    batch. Each sample's contribution is now weighted by how much is masked.
    """
    criterion = BlueprintSSLLoss(mask_weight=2.5, edge_weight=0.0)
    size = 64
    image = torch.ones((1, 3, size, size), dtype=torch.float32)
    image[:, :, 16:48, 16:48] = 0.1                # one ink block
    zero_mask = torch.zeros((1, 1, size, size), dtype=torch.float32)
    # A partial, non-uniform mask: per-sample normalisation is invariant to a
    # *uniform* weight, so a full mask cannot move the sample loss at all and
    # the batch-level test would be vacuous. A quadrant that straddles the ink
    # block changes the ink/paper mix inside that sample.
    part_mask = torch.zeros((1, 1, size, size), dtype=torch.float32)
    part_mask[:, :, :32, :32] = 1.0
    # Non-uniform error: per-sample normalisation is invariant to a uniform
    # weight whenever every pixel of a class carries the same error, so the
    # prediction has to differ across the masked quadrant for the sample loss
    # (and therefore the batch weighting) to move at all.
    pred = torch.full_like(image, 0.5)
    pred[:, :, :32, :32] = 0.9

    clean_loss, clean_stats = criterion(pred, image, zero_mask)
    masked_loss, masked_stats = criterion(pred, image, part_mask)
    assert masked_stats["l1"] != clean_stats["l1"]
    mask_fraction = float(part_mask.mean())
    contribution = 1.0 + 2.5 * mask_fraction
    batch_loss, batch_stats = criterion(
        pred.repeat(2, 1, 1, 1), image.repeat(2, 1, 1, 1),
        torch.cat([zero_mask, part_mask], dim=0),
    )
    # Batch mean is the mask-aware weighted mean, not the plain mean.
    expected = ((1.0 * clean_stats["l1"] + contribution * masked_stats["l1"])
                / (1.0 + contribution))
    assert batch_stats["l1"] == pytest.approx(expected, rel=1e-5)
    assert batch_stats["l1"] != pytest.approx(
        0.5 * (clean_stats["l1"] + masked_stats["l1"]), rel=1e-5)


@pytest.mark.torch_cpu
def test_ssl_loss_edge_term_follows_mask_and_ink():
    """The Sobel edge term must be weighted by the MIM mask and ink emphasis.

    It used to be a plain mean over every pixel - about 95% flat paper - so the
    mask (which pixels the model must actually restore) and the ink weighting
    had no effect on it at all. It is now weighted by the same mask and ink
    emphasis and normalised over that support, keeping it a mean (same scale)
    concentrated on strokes.
    """
    size = 64
    criterion = BlueprintSSLLoss(mask_weight=2.5, edge_weight=0.5)
    target = torch.ones((1, 3, size, size), dtype=torch.float32)
    target[:, :, 20:24, 10:54] = 0.0
    pred = F.avg_pool2d(target, 3, stride=1, padding=1)
    mask = torch.zeros((1, 1, size, size), dtype=torch.float32)
    mask[:, :, 20:24, 10:54] = 1.0

    _, unmasked = criterion(pred, target, mask * 0.0)
    _, masked = criterion(pred, target, mask)
    # Same crop, same prediction: only the mask differs, so the edge term must
    # move with it (it is now restricted to the masked stroke).
    assert masked["edge"] != unmasked["edge"]

    # The ink emphasis is inside the edge mass: with mask_weight 0 and no MIM
    # mask the mass is exactly (1 + ink), so the term is the ink-weighted mean
    # Sobel error rather than a plain mean over ~95% flat paper.
    px, py = criterion._edges(pred)
    tx, ty = criterion._edges(target)
    edge_err = (px - tx).abs() + (py - ty).abs()
    ink = criterion._ink_mask(target.mean(dim=1, keepdim=True))
    mass = 1.0 + ink
    expected = float((edge_err * mass).sum() / mass.sum())
    _, stats = criterion(pred, target, torch.zeros_like(mask))
    assert stats["edge"] == pytest.approx(expected, rel=1e-5)
    plain_mean = float(edge_err.mean())
    assert stats["edge"] != pytest.approx(plain_mean, rel=1e-3)


@pytest.mark.torch_cpu
def test_ssl_loss_zero_for_exact_prediction_across_regimes():
    """Exact pred == target yields exact 0.0 loss, l1, and edge across paper/ink/mask regimes."""
    criterion = BlueprintSSLLoss()
    ink_on_paper = torch.ones((1, 3, 64, 64), dtype=torch.float32)
    ink_on_paper[:, :, 16:32, 16:32] = 0.0
    all_white = torch.ones((1, 3, 64, 64), dtype=torch.float32)
    all_dark = torch.zeros((1, 3, 64, 64), dtype=torch.float32)

    mask_zero = torch.zeros((1, 1, 64, 64), dtype=torch.float32)
    mask_one = torch.ones((1, 1, 64, 64), dtype=torch.float32)

    for target in (ink_on_paper, all_white, all_dark):
        for mask in (mask_zero, mask_one):
            loss, stats = criterion(target, target, mask)
            assert float(loss.item()) == 0.0
            assert stats["loss"] == 0.0
            assert stats["l1"] == 0.0
            assert stats["edge"] == 0.0


@pytest.mark.torch_cpu
def test_ssl_loss_mask_weight_amplifies_masked_pixel_gradients():
    """mask_weight > 0 yields strictly larger gradient magnitude on masked vs unmasked pixels."""
    target = torch.ones((1, 3, 64, 64), dtype=torch.float32)
    # Two symmetric 12x12 ink blocks (~7.0% total ink >= 1%): one masked, one unmasked.
    target[:, :, 10:22, 26:38] = 0.0
    target[:, :, 42:54, 26:38] = 0.0

    mask = torch.zeros((1, 1, 64, 64), dtype=torch.float32)
    mask[:, :, :32, :] = 1.0

    for edge_weight in (0.0, 0.5):
        criterion = BlueprintSSLLoss(mask_weight=2.5, edge_weight=edge_weight)
        pred = torch.where(target > 0.5, 0.85, 0.15).detach().requires_grad_(True)
        loss, _ = criterion(pred, target, mask)
        loss.backward()
        assert pred.grad is not None and torch.isfinite(pred.grad).all()

        # Compare interior paper pixels (away from Sobel edges) and interior ink pixels.
        masked_paper_grad = float(pred.grad[:, :, 4, 8].abs().sum().item())
        unmasked_paper_grad = float(pred.grad[:, :, 60, 8].abs().sum().item())
        masked_ink_grad = float(pred.grad[:, :, 16, 32].abs().sum().item())
        unmasked_ink_grad = float(pred.grad[:, :, 48, 32].abs().sum().item())

        assert masked_paper_grad > unmasked_paper_grad > 0.0
        assert masked_ink_grad > unmasked_ink_grad > 0.0
        if edge_weight == 0.0:
            assert masked_paper_grad == pytest.approx(3.5 * unmasked_paper_grad, rel=1e-5)
            assert masked_ink_grad == pytest.approx(3.5 * unmasked_ink_grad, rel=1e-5)


@pytest.mark.torch_cpu
def test_ssl_loss_all_dark_crop_has_finite_loss_and_nonzero_gradients():
    """All-dark crops never divide by zero and produce finite non-zero gradients."""
    criterion = BlueprintSSLLoss()
    target = torch.zeros((1, 3, 64, 64), dtype=torch.float32)
    mask_zero = torch.zeros((1, 1, 64, 64), dtype=torch.float32)
    mask_half = torch.zeros((1, 1, 64, 64), dtype=torch.float32)
    mask_half[:, :, :32, :] = 1.0

    for mask in (mask_zero, mask_half):
        pred = torch.full((1, 3, 64, 64), 0.5, dtype=torch.float32, requires_grad=True)
        loss, stats = criterion(pred, target, mask)
        assert torch.isfinite(loss)
        assert loss.item() > 0.0
        assert math.isfinite(stats["l1"]) and stats["l1"] > 0.0
        loss.backward()
        assert pred.grad is not None
        assert torch.isfinite(pred.grad).all()
        assert pred.grad.abs().sum().item() > 0.0


@pytest.mark.torch_cpu
def test_ssl_loss_sobel_edge_term_penalizes_blurred_and_shifted_strokes():
    """Blurring or shifting crisp dark strokes on white paper increases Sobel edge error."""
    criterion = BlueprintSSLLoss()
    target = torch.ones((1, 3, 64, 64), dtype=torch.float32)
    target[:, :, 20:24, 10:54] = 0.0
    target[:, :, 10:54, 30:34] = 0.0
    mask = torch.zeros((1, 1, 64, 64), dtype=torch.float32)

    _, exact_stats = criterion(target, target, mask)
    blurred = F.avg_pool2d(target, kernel_size=3, stride=1, padding=1)
    _, blur_stats = criterion(blurred, target, mask)
    shifted = torch.roll(target, shifts=2, dims=-1)
    _, shift_stats = criterion(shifted, target, mask)

    assert exact_stats["edge"] == 0.0
    assert blur_stats["edge"] > exact_stats["edge"]
    assert shift_stats["edge"] > exact_stats["edge"]


def _run_short_ssl_training_for_checkpoint(out_dir: Path):
    """Train 2 CPU steps, save checkpoints at epoch=9, and return model + artifacts."""
    torch.manual_seed(77)
    model = Yolo26P2SSLModel("yolo26n-p2.yaml", imgsz=128).train()
    detect = model.det_model.model[model.detect_idx]
    detect.requires_grad_(False)
    ssl_detect_snapshot = [p.detach().clone() for p in detect.parameters()]

    criterion = BlueprintSSLLoss()
    optimizer = build_ssl_optimizer(model, "MuSGD", lr=5e-3)
    total_epochs = 20
    warmup_epochs = min(3, max(1, total_epochs // 15))

    def lr_lambda(ep: int) -> float:
        if ep < warmup_epochs:
            return float(ep + 1) / float(warmup_epochs)
        prog = (ep - warmup_epochs) / max(1, total_epochs - warmup_epochs)
        return 0.01 + 0.99 * 0.5 * (1.0 + math.cos(math.pi * prog))

    scheduler = torch.optim.lr_scheduler.LambdaLR(optimizer, lr_lambda)
    scaler = torch.amp.GradScaler("cuda", enabled=False)

    degraded, target, mask = _make_synthetic_blueprint_batch(batch_size=2, size=128)
    for _ in range(2):
        optimizer.zero_grad(set_to_none=True)
        pred = model(degraded)
        loss, _ = criterion(pred, target, mask)
        scaler.scale(loss).backward()
        scaler.unscale_(optimizer)
        torch.nn.utils.clip_grad_norm_(model.parameters(), 2.0)
        scaler.step(optimizer)
        scaler.update()
    scheduler.step()

    history = [
        {"epoch": 10, "train_loss": 0.42, "train_l1": 0.28, "train_edge": 0.28, "is_best": True}
    ]
    out_dir.mkdir(parents=True, exist_ok=True)
    save_checkpoints(
        out_dir,
        model,
        optimizer,
        scheduler,
        scaler,
        epoch=9,
        best_val=0.42,
        history=history,
        is_best=True,
        fingerprint="fp_phase1_system",
    )
    return model, optimizer, scheduler, scaler, history, ssl_detect_snapshot, lr_lambda


def _raster_ssl_manifest(root: Path, count: int = 6) -> tuple[Path, list[Path]]:
    """Write a small raster-only SSL manifest plus its source PNGs."""
    images_dir = root / "images"
    images_dir.mkdir(parents=True, exist_ok=True)
    paths: list[Path] = []
    for idx in range(count):
        img = np.full((96, 96, 3), 248, dtype=np.uint8)
        cv2.rectangle(img, (8, 8), (88, 88), (30, 30, 30), 2)
        cv2.line(img, (8, 48 + idx), (88, 48 + idx), (25, 25, 25), 2)
        cv2.circle(img, (30, 60), 8, (20, 20, 20), 2)
        path = images_dir / f"sheet_{idx}.png"
        cv2.imwrite(str(path), img)
        paths.append(path)
    manifest = {
        "buckets": {
            "raster_bucket": {
                "weight": 1.0,
                "groups": {f"group_{idx}": [str(path)] for idx, path in enumerate(paths)},
            }
        }
    }
    return manifest, paths


@pytest.mark.torch_cpu
def test_ssl_source_plan_spreads_burst_views_for_batchnorm_batch_diversity(tmp_path):
    """Every physical batch must hold distinct source crops, not one burst.

    Audit finding: ``train_loader`` uses ``shuffle=False`` and the dataset
    emitted the ``crop_reuse_views`` views of one source crop contiguously, so
    with the default ``microbatch=2`` every BatchNorm forward pass saw two
    views of a single drawing (an effective batch of one source). Views are
    now emitted ``batch_interleave`` items apart.
    """
    manifest, _ = _raster_ssl_manifest(tmp_path)
    kwargs = dict(items_per_epoch=16, seed=5, crop_reuse_views=4, crop_bank_size=8,
                  max_symbols=0, clean_fraction=1.0)

    contiguous = BlueprintSSLDataset(manifest, size=96, batch_interleave=1, **kwargs)
    spread = BlueprintSSLDataset(manifest, size=96, batch_interleave=2, **kwargs)
    assert spread._source_plan.shape == (16, 4)
    assert contiguous._source_plan.shape == (16, 4)
    assert spread._view_plan.shape == (16,)
    assert contiguous._view_plan.shape == (16,)

    def sources(plan: np.ndarray) -> list[tuple[int, int, int, int]]:
        return [tuple(int(v) for v in row) for row in plan]

    def views(view_plan: np.ndarray) -> list[int]:
        return [int(v) for v in view_plan]

    # batch_interleave=1 keeps the original contiguous burst layout: four
    # identical rows, one per PDF DPI view.
    cont = contiguous._source_plan
    for start in range(0, 16, 4):
        assert len(set(sources(cont[start:start + 4]))) == 1
    assert sorted(views(contiguous._view_plan[:4])) == [0, 1, 2, 3]

    # batch_interleave=2: each physical batch of two holds two distinct crops,
    # and every (source, view) pair of the epoch is still emitted exactly once.
    plan = spread._source_plan
    for start in range(0, 16, 2):
        rows = sources(plan[start:start + 2])
        assert len(set(rows)) == 2, f"batch at {start} shares one source crop: {rows}"
    assert sorted(views(spread._view_plan)) == [0] * 4 + [1] * 4 + [2] * 4 + [3] * 4
    assert len(set(zip(sources(plan), views(spread._view_plan)))) == 16
    assert Counter(sources(plan)) == Counter(sources(cont))   # same sources, new order

    # Interleaving must not change what a whole epoch contains.
    for ds in (contiguous, spread):
        first = sources(ds._source_plan)
        first_views = views(ds._view_plan)
        replay = BlueprintSSLDataset(manifest, size=96,
                                     batch_interleave=ds.batch_interleave, **kwargs)
        assert sources(replay._source_plan) == first
        assert views(replay._view_plan) == first_views
        ds.set_epoch(1)
        assert sources(ds._source_plan) != first
        assert views(ds._view_plan) == first_views      # views are epoch-stable


@pytest.mark.torch_cpu
def test_validation_dataset_never_claims_a_page_in_the_shared_hash_cache(tmp_path):
    """The SSL validation monitor must not write ownership into the cache.

    Audit finding: ``val_ds`` shared the training ``PageHashCache``, and
    ``is_duplicate`` registered every validation page it touched as a
    ``train`` owner of that content in one global SQLite file. Monitoring a
    drawing must not be able to take it away from (or hand it to) training.
    """
    fitz = pytest.importorskip("fitz")
    from blueprint_symbols.page_hash_cache import EVALUATION

    train_pdf = _make_test_pdf(fitz, tmp_path / "train_only.pdf", ["TRAIN_ONLY_A", "TRAIN_ONLY_B"])
    monitor_pdf = _make_test_pdf(fitz, tmp_path / "monitor_only.pdf", ["MONITOR_ONLY"])
    cache_path = tmp_path / "pdf_page_hashes.sqlite"

    manifest = {
        "buckets": {
            "real_pdf_pages": {
                "weight": 1.0,
                "groups": {
                    "monitor_group": [
                        {"image_path": str(monitor_pdf), "source_pdf": str(monitor_pdf),
                         "pdf_page_index": 0},
                    ],
                },
            }
        }
    }
    monitor_ds = BlueprintSSLDataset(
        manifest, size=96, items_per_epoch=1, seed=3, crop_reuse_views=1,
        max_symbols=0, clean_fraction=1.0, deterministic_eval=True,
        page_hash_cache=cache_path, claim_page_ownership=False,
    )
    assert len(monitor_ds) == 1
    deg, clean, mask = monitor_ds[0]
    assert deg.shape == (3, 96, 96) and clean.shape == (3, 96, 96)
    assert mask.shape == (1, 96, 96)
    assert Path(monitor_pdf).is_file()

    with sqlite3.connect(cache_path) as conn:
        owners = conn.execute("SELECT pdf, page, role FROM owners").fetchall()
    assert owners == [], f"read-only monitor claimed pages: {owners}"

    # The training dataset still claims ownership on the same cache.
    train_manifest = {
        "buckets": {
            "real_pdf_pages": {
                "weight": 1.0,
                "groups": {
                    "train_group": [
                        {"image_path": str(train_pdf), "source_pdf": str(train_pdf),
                         "pdf_page_index": 0},
                    ],
                },
            }
        }
    }
    train_ds = BlueprintSSLDataset(
        train_manifest, size=96, items_per_epoch=1, seed=3, crop_reuse_views=1,
        max_symbols=0, clean_fraction=1.0, deterministic_eval=True,
        page_hash_cache=cache_path,
    )
    deg, clean, mask = train_ds[0]
    assert deg.shape == (3, 96, 96)
    with sqlite3.connect(cache_path) as conn:
        owners = conn.execute("SELECT pdf, page, role FROM owners").fetchall()
    assert owners == [(str(train_pdf.resolve()), 0, "train")]


@pytest.mark.torch_cpu
def test_train_bucket_weights_are_normalized_into_explicit_sampling_shares(tmp_path):
    """The manifest must state the sampling probability of every bucket.

    Audit finding: the declared weights summed to 1.61-1.85 (1.85 when
    ``labeled_devices`` is present), so a weight of 0.62 for ``real_pdf_pages``
    described a *relative* weight while reading as an absolute 62% share: the
    run actually sampled real PDF pages 38.5% of the time and nothing on disk
    said so. Weights are therefore normalized to sum to 1 in the manifest and
    the resulting shares are published in the audit.
    """
    declared = {
        "real_pdf_pages": 0.62,
        "real_construction_drawings": 0.30,
        "pool_other_background": 0.08,
        "cubicasa5k_train": 0.15,
        "floorplancad_train": 0.18,
        "archcad_train": 0.12,
        "walls_only_cad": 0.10,
        "rendered_layouts_train": 0.06,
        "labeled_devices": 0.24,
    }
    declared_total = sum(declared.values())
    buckets = {name: {"weight": weight, "groups": {"g": ["x"]}} for name, weight in declared.items()}
    shares = _normalize_bucket_weights(buckets)
    assert set(shares) == set(declared)
    assert sum(shares.values()) == pytest.approx(1.0, rel=1e-9)
    for name, weight in declared.items():
        assert shares[name] == pytest.approx(weight / declared_total, rel=1e-9), name
        assert buckets[name]["weight"] == pytest.approx(weight / declared_total, rel=1e-9)

    # A manifest whose weights already sum to one is left untouched, and the
    # dataset's own normalization stays a no-op on it.
    manifest, _ = _raster_ssl_manifest(tmp_path)
    manifest["buckets"]["raster_bucket"]["weight"] = 0.62
    manifest["buckets"]["second_bucket"] = {
        "weight": 0.38,
        "groups": {"h": [str(manifest["buckets"]["raster_bucket"]["groups"]["group_0"][0])]},
    }
    shares = _normalize_bucket_weights(manifest["buckets"])
    assert shares == {"raster_bucket": pytest.approx(0.62), "second_bucket": pytest.approx(0.38)}
    ds = BlueprintSSLDataset(manifest, size=96, items_per_epoch=8, crop_reuse_views=1,
                             max_symbols=0, clean_fraction=1.0)
    assert ds.bucket_probs.tolist() == pytest.approx([0.62, 0.38], rel=1e-9)
    assert sum(ds.bucket_probs) == pytest.approx(1.0)


@pytest.mark.torch_cpu
def test_built_manifests_carry_normalized_bucket_shares(tmp_path):
    """End-to-end: the manifest builder emits shares that sum to one."""
    fitz = pytest.importorskip("fitz")
    root = tmp_path / "data"
    work = tmp_path / "work"
    work.mkdir(parents=True)
    blueprints = root / "1_blueprints"
    blueprints.mkdir(parents=True)
    for name in ("sheet_a.pdf", "sheet_b.pdf"):
        _make_test_pdf(fitz, blueprints / name, [f"{name} page 1", f"{name} page 2"])
    # FloorPlanCAD + ArchCAD train-only rasters.
    fpcad = root / "5_datasets" / "floorplancad_full" / "extracted"
    fpcad.mkdir(parents=True)
    for idx in range(3):
        cv2.imwrite(str(fpcad / f"plan-{idx}.png"),
                    np.full((96, 96, 3), 240, dtype=np.uint8))
    archcad_png = root / "5_datasets" / "archcad_400k" / "extracted" / "png"
    archcad_json = root / "5_datasets" / "archcad_400k" / "extracted" / "json"
    archcad_png.mkdir(parents=True)
    archcad_json.mkdir(parents=True)
    for idx in range(2):
        cv2.imwrite(str(archcad_png / f"slice-{idx}.png"),
                    np.full((96, 96, 3), 235, dtype=np.uint8))
        (archcad_json / f"slice-{idx}.json").write_text(
            json.dumps({"walls": [], "image_size": [96, 96]}), encoding="utf-8")

    train_manifest, val_manifest, audit = build_pretrain_manifests(root, work)
    train_buckets = train_manifest["buckets"]
    assert train_buckets, "expected real PDF and CAD buckets"
    # Buckets found here: real_pdf_pages 0.62, floorplancad 0.18, archcad 0.12,
    # walls_only 0.10 => declared total 1.02, which must be normalized away.
    declared = {"real_pdf_pages": 0.62, "floorplancad_train": 0.18,
                "archcad_train": 0.12, "walls_only_cad": 0.10}
    declared_total = sum(declared.values())
    assert set(train_buckets) == set(declared), sorted(train_buckets)
    total = sum(info["weight"] for info in train_buckets.values())
    assert total == pytest.approx(1.0, rel=1e-9)
    val_total = sum(info["weight"] for info in val_manifest["buckets"].values())
    assert val_total == pytest.approx(1.0, rel=1e-9)
    probabilities = audit["train_bucket_probabilities"]
    assert probabilities == {name: info["weight"] for name, info in train_buckets.items()}
    assert sum(probabilities.values()) == pytest.approx(1.0, rel=1e-9)
    for name, weight in declared.items():
        assert probabilities[name] == pytest.approx(weight / declared_total, rel=1e-9), name
    assert audit["val_bucket_probabilities"] == {
        name: info["weight"] for name, info in val_manifest["buckets"].items()}


@pytest.mark.torch_cpu
def test_ssl_checkpoint_save_resume_periodic_and_transfer_feature_parity(tmp_path):
    """Verify save_checkpoints, periodic epoch_010_backbone, resume, verify_transfer, and neck parity."""
    previous_threads = torch.get_num_threads()
    torch.set_num_threads(min(previous_threads, 2))
    try:
        out_dir = tmp_path / "pretrain_out"
        model, optimizer, scheduler, scaler, history, ssl_detect_snapshot, lr_lambda = (
            _run_short_ssl_training_for_checkpoint(out_dir)
        )

        last_ckpt_path = out_dir / "last_pretrain.pt"
        best_bb_path = out_dir / "best_yolo26n_p2_backbone.pt"
        periodic_bb_path = out_dir / "epoch_010_backbone.pt"
        assert last_ckpt_path.is_file()
        assert (out_dir / "last_yolo26n_p2_backbone.pt").is_file()
        assert best_bb_path.is_file()
        assert periodic_bb_path.is_file()

        expected_bb_keys = len(model.backbone_neck_state_dict())
        for bb_path in (best_bb_path, periodic_bb_path):
            payload = read_ssl_backbone(bb_path)
            assert payload["kind"] == KIND
            assert payload["architecture"] == ARCHITECTURE
            assert payload["epoch"] == 9
            report = verify_transfer(bb_path, classes=6)
            assert report["classes"] == 6
            assert 4 in report["stride"]
            assert report["transferred_tensors"] == expected_bb_keys
            assert report["untrained_head_tensors"] > 0

        # Resume full SSL checkpoint into a fresh model/optimizer/scheduler/scaler.
        ckpt = torch.load(last_ckpt_path, map_location="cpu", weights_only=False)
        assert ckpt["epoch"] == 9
        assert ckpt["best_val"] == pytest.approx(0.42)
        assert ckpt["history"] == history
        assert ckpt["run_fingerprint"] == "fp_phase1_system"

        resumed_model = Yolo26P2SSLModel("yolo26n-p2.yaml", imgsz=128)
        resumed_model.det_model.model[resumed_model.detect_idx].requires_grad_(False)
        resumed_opt = build_ssl_optimizer(resumed_model, "MuSGD", lr=5e-3)
        resumed_sched = torch.optim.lr_scheduler.LambdaLR(resumed_opt, lr_lambda)
        resumed_scaler = torch.amp.GradScaler("cuda", enabled=False)

        resumed_model.load_state_dict(ckpt["model"])
        resumed_opt.load_state_dict(ckpt["optimizer"])
        resumed_sched.load_state_dict(ckpt["scheduler"])
        resumed_scaler.load_state_dict(ckpt["scaler"])
        torch.set_rng_state(ckpt["torch_rng_state"].cpu())
        torch.cuda.set_rng_state_all([state.cpu() for state in ckpt["cuda_rng_state_all"]])

        assert resumed_sched.last_epoch == scheduler.last_epoch
        for key, expected_tensor in model.state_dict().items():
            assert torch.equal(resumed_model.state_dict()[key], expected_tensor), key

        # Transfer best backbone into a 6-class Phase-2 PartialDetectionModel.
        names = {idx: f"{fam}.{var}" for idx, (fam, var) in enumerate(CATALOG_DEVICES[:6])}
        data_yaml = _make_minimal_phase2_dataset(tmp_path / "phase2_ds", names)
        supervision = read_supervision(data_yaml)
        assert supervision is not None and supervision["has_partial"] is True

        if ultralytics.__version__ == "8.4.216":
            trainer_cls = build_masked_detection_trainer(data_yaml, best_bb_path)
        else:
            trainer_cls = build_ssl_detection_trainer(best_bb_path)
        trainer = trainer_cls.__new__(trainer_cls)
        trainer.args = SimpleNamespace(cls_remap=False)
        trainer.data = {"nc": 6, "channels": 3, "names": dict(names)}
        det_model = trainer.get_model(cfg=ARCHITECTURE, weights=None, verbose=False)
        if not isinstance(det_model, PartialDetectionModel):
            det_model.__class__ = PartialDetectionModel

        assert isinstance(det_model, PartialDetectionModel)
        assert det_model.model[-1].nc == 6

        probe = torch.rand((1, 3, 128, 128), dtype=torch.float32)
        model.eval()
        with torch.inference_mode():
            ssl_feats = model.extract_neck_features(probe)
        det_feats = _extract_detection_neck_features(det_model, probe)

        assert model.tap_indices == [19, 22, 25, 28]
        assert len(det_feats) == len(ssl_feats) == 4
        for det_feat, ssl_feat in zip(det_feats, ssl_feats):
            assert det_feat.shape == ssl_feat.shape
            assert torch.allclose(det_feat, ssl_feat, atol=1e-5, rtol=1e-5)

        det_head_params = list(det_model.model[-1].parameters())
        assert any(
            a.shape != b.shape or not torch.equal(a.detach().cpu(), b.cpu())
            for a, b in zip(det_head_params, ssl_detect_snapshot)
        )
    finally:
        torch.set_num_threads(previous_threads)


@pytest.mark.torch_cpu
def test_ssl_checkpoint_transfers_via_build_masked_detection_trainer(tmp_path):
    """Exercise build_masked_detection_trainer directly when pinned ultralytics==8.4.216 is installed."""
    if ultralytics.__version__ != "8.4.216":
        pytest.skip("partial trainer pinned to ultralytics==8.4.216")
    previous_threads = torch.get_num_threads()
    torch.set_num_threads(min(previous_threads, 2))
    try:
        out_dir = tmp_path / "pretrain_out"
        model, _, _, _, _, ssl_detect_snapshot, _ = _run_short_ssl_training_for_checkpoint(out_dir)
        best_bb_path = out_dir / "best_yolo26n_p2_backbone.pt"

        names = {idx: f"{fam}.{var}" for idx, (fam, var) in enumerate(CATALOG_DEVICES[:6])}
        data_yaml = _make_minimal_phase2_dataset(tmp_path / "phase2_ds", names)
        trainer_cls = build_masked_detection_trainer(data_yaml, best_bb_path)
        trainer = trainer_cls.__new__(trainer_cls)
        trainer.args = SimpleNamespace(cls_remap=False)
        trainer.data = {"nc": 6, "channels": 3, "names": dict(names)}
        det_model = trainer.get_model(cfg=ARCHITECTURE, weights=None, verbose=False)

        assert type(det_model) is PartialDetectionModel
        probe = torch.rand((1, 3, 128, 128), dtype=torch.float32)
        model.eval()
        with torch.inference_mode():
            ssl_feats = model.extract_neck_features(probe)
        det_feats = _extract_detection_neck_features(det_model, probe)
        assert len(det_feats) == len(ssl_feats) == 4
        for det_feat, ssl_feat in zip(det_feats, ssl_feats):
            assert torch.allclose(det_feat, ssl_feat, atol=1e-5, rtol=1e-5)
        assert any(
            a.shape != b.shape or not torch.equal(a.detach().cpu(), b.cpu())
            for a, b in zip(det_model.model[-1].parameters(), ssl_detect_snapshot)
        )
    finally:
        torch.set_num_threads(previous_threads)


@pytest.mark.torch_cpu
def test_page_hash_cache_fork_pid_isolation_and_owner_persistence(tmp_path):
    """Verify PageHashCache refreshes its SQLite connection across fork() without touching parent fds."""
    if "fork" not in mp.get_all_start_methods():
        pytest.skip("fork start method unavailable on this platform")

    pdf_a = tmp_path / "train_a.pdf"
    pdf_b = tmp_path / "train_b.pdf"
    pdf_e = tmp_path / "eval_c.pdf"
    for path, content in ((pdf_a, b"a"), (pdf_b, b"b"), (pdf_e, b"e")):
        path.write_bytes(b"%PDF-1.4\n" + content)

    cache_path = tmp_path / "hashes.sqlite"
    cache = PageHashCache(cache_path)
    parent_pid = cache._pid
    parent_db = cache._db()

    # Seed page hashes directly so fork isolation is tested even in PyTorch-only environments.
    for path, page, digest in (
        (pdf_a, 0, "hash_shared_a0_b0"),
        (pdf_b, 0, "hash_shared_a0_b0"),
        (pdf_b, 1, "hash_eval_c0"),
        (pdf_e, 0, "hash_eval_c0"),
    ):
        st = path.stat()
        parent_db.execute(
            "INSERT OR REPLACE INTO pages VALUES (?, ?, ?, ?, ?)",
            (str(path.resolve()), page, st.st_size, st.st_mtime_ns, digest),
        )
    parent_db.execute(
        "INSERT OR REPLACE INTO owners VALUES (?, ?, ?, ?)",
        ("hash_eval_c0", str(pdf_e.resolve()), 0, EVALUATION),
    )

    ctx = mp.get_context("fork")
    queue = ctx.Queue()
    workers = [
        ctx.Process(target=_fork_worker_probe, args=(cache, pdf_a, pdf_b, queue))
        for _ in range(2)
    ]
    for proc in workers:
        proc.start()
    for proc in workers:
        proc.join(timeout=15)
        assert proc.exitcode == 0

    results = [queue.get(timeout=5) for _ in workers]
    for child_pid, recorded_pid, child_db_id, dup_a0, dup_b0, dup_b1, err in results:
        assert err is None
        assert child_pid != parent_pid
        assert recorded_pid == child_pid
        assert child_db_id != id(parent_db)
        assert dup_b1 is True
        assert dup_a0 != dup_b0

    # Parent connection remains valid and evaluation ownership was preserved.
    assert cache._pid == parent_pid
    assert cache._db() is parent_db
    assert cache.is_duplicate(pdf_b, 1) is True


@pytest.mark.torch_cpu
def test_ssl_lr_schedule_is_warmed_up_and_logged_for_the_epoch_it_ran_in():
    """The logged ``lr`` must be the LR the epoch actually trained with.

    Audit finding: metrics.jsonl recorded ``optimizer.param_groups[0]['lr']``
    *after* ``scheduler.step()``, so every row showed the following epoch's
    learning rate. Epoch-only warmup also jumped straight to a third of the
    peak on the first update instead of ramping into it.
    """
    epochs = 60
    lr_lambda, warmup_epochs = build_ssl_lr_lambda(epochs)
    assert warmup_epochs == 3
    assert lr_lambda(0) == pytest.approx(1.0 / 3.0)
    assert lr_lambda(1) == pytest.approx(2.0 / 3.0)
    assert lr_lambda(2) == pytest.approx(1.0)
    assert lr_lambda(epochs - 1) == pytest.approx(0.01, abs=1e-3)
    assert all(lr_lambda(e + 1) <= lr_lambda(e) + 1e-12 for e in range(warmup_epochs, epochs - 1))
    build_ssl_lr_lambda(1)                     # degenerate schedules stay valid
    with pytest.raises(ValueError):
        build_ssl_lr_lambda(3, warmup_epochs=4)

    model = torch.nn.Linear(4, 4)
    base_lr = 5e-3
    optimizer = torch.optim.SGD(model.parameters(), lr=base_lr)
    scheduler = torch.optim.lr_scheduler.LambdaLR(optimizer, lr_lambda)
    # LambdaLR seeds epoch 0 at construction: the first epoch must already be
    # training at the warmup value, not the peak.
    assert optimizer.param_groups[0]["lr"] == pytest.approx(base_lr * lr_lambda(0), rel=1e-6)
    for epoch in range(epochs):
        assert optimizer.param_groups[0]["lr"] == pytest.approx(base_lr * lr_lambda(epoch),
                                                               rel=1e-6)
        scheduler.step()


@pytest.mark.torch_cpu
def test_ssl_validation_pass_is_read_only_and_matches_manual_scoring(tmp_path):
    """The validation monitor must not touch weights, gradients or BN stats."""
    from torch.utils.data import DataLoader

    manifest, _ = _raster_ssl_manifest(tmp_path, count=2)
    ds = BlueprintSSLDataset(manifest, size=96, items_per_epoch=4, crop_reuse_views=1,
                             max_symbols=0, clean_fraction=1.0)
    loader = DataLoader(ds, batch_size=2, shuffle=False)
    model = Yolo26P2SSLModel("yolo26n-p2.yaml", imgsz=96).train()
    criterion = BlueprintSSLLoss(tensor_stats=True)
    before = {k: v.detach().clone() for k, v in model.state_dict().items()}
    trainable = [p for p in model.parameters() if p.requires_grad]
    [p.requires_grad_(False) for p in model.det_model.model[model.detect_idx].parameters()]

    stats = evaluate_ssl_model(model, criterion, loader, device=torch.device("cpu"))

    for key, value in before.items():
        assert torch.equal(model.state_dict()[key].detach(), value), key
    assert all(p.grad is None for p in trainable)

    # Manual per-sample scoring reproduces the reported averages exactly.
    manual = {"loss": 0.0, "l1": 0.0, "edge": 0.0}
    items = 0
    with torch.inference_mode():
        for deg, clean, mask in loader:
            _, sample = criterion(model(deg), clean, mask)
            for key in manual:
                manual[key] += float(sample[key]) * int(deg.shape[0])
            items += int(deg.shape[0])
    for key in manual:
        assert stats[key] == pytest.approx(manual[key] / items, rel=1e-5), key
    empty = evaluate_ssl_model(model, criterion, iter([]), device=torch.device("cpu"))
    assert all(math.isnan(empty[key]) for key in empty)


@pytest.mark.torch_cpu
def test_ssl_best_checkpoint_is_never_promoted_from_a_failed_validation():
    """A NaN/Inf validation loss must not crown the training loss as BEST.

    Audit finding: ``ssl_checkpoint_monitor`` fell back to the incomparable
    training loss whenever validation produced a non-finite value, so a failed
    validation pass silently promoted a train-loss-ranked checkpoint.
    """
    from scripts_pretrain_ssl import ssl_checkpoint_monitor

    assert ssl_checkpoint_monitor(0.31, 0.28, has_validation=True) == 0.28
    assert ssl_checkpoint_monitor(0.31, 0.28, has_validation=False) == 0.31
    for broken in (float("nan"), float("inf"), float("-inf")):
        monitor = ssl_checkpoint_monitor(0.31, broken, has_validation=True)
        assert monitor == float("inf"), broken
        # best_val starts at +inf, so a failed validation can never be BEST.
        assert not monitor < float("inf")


@pytest.mark.torch_cpu
def test_ssl_accumulated_update_rejects_nonfinite_and_incomplete_batches():
    """One optimizer step must reject NaN losses and partial effective batches."""
    from scripts_pretrain_ssl import (
        accumulated_training_update,
        build_ssl_optimizer,
        resolve_batch_plan,
    )

    class _TinySSL(torch.nn.Module):
        def __init__(self) -> None:
            super().__init__()
            self.conv = torch.nn.Conv2d(3, 3, 3, padding=1)

        def forward(self, x: torch.Tensor) -> torch.Tensor:
            return torch.sigmoid(self.conv(x))

    def batch(n: int, poisoned: bool = False) -> tuple[torch.Tensor, torch.Tensor, torch.Tensor]:
        torch.manual_seed(4)
        clean = torch.rand((n, 3, 64, 64), dtype=torch.float32)
        deg = torch.nn.functional.avg_pool2d(clean, 3, stride=1, padding=1)
        if poisoned:
            deg[0, :, 0, 0] = float("nan")
        return deg, clean, torch.zeros((n, 1, 64, 64), dtype=torch.float32)

    assert resolve_batch_plan(4, 2) == (2, 2)
    with pytest.raises(ValueError):
        resolve_batch_plan(5, 2)

    model = _TinySSL()
    optimizer = build_ssl_optimizer(model, "MuSGD", lr=1e-3)
    scaler = torch.amp.GradScaler("cuda", enabled=False)
    device = torch.device("cpu")

    report = accumulated_training_update(
        model, BlueprintSSLLoss(tensor_stats=True), optimizer, scaler,
        iter([batch(2), batch(2)]), device=device, effective_batch=4)
    assert report["samples"] == 4.0
    assert report["grad_norm"] > 0.0
    assert all(math.isfinite(report[key]) for key in ("loss", "l1", "edge"))

    with pytest.raises(ValueError, match="incomplete SSL effective batch"):
        accumulated_training_update(
            model, BlueprintSSLLoss(tensor_stats=True), optimizer, scaler,
            iter([batch(2)]), device=device, effective_batch=4)
    with pytest.raises(ValueError, match="microbatches exceed configured effective batch"):
        accumulated_training_update(
            model, BlueprintSSLLoss(tensor_stats=True), optimizer, scaler,
            iter([batch(4), batch(2)]), device=device, effective_batch=4)
    with pytest.raises(FloatingPointError, match="nonfinite SSL pretraining loss"):
        accumulated_training_update(
            model, BlueprintSSLLoss(tensor_stats=True), optimizer, scaler,
            iter([batch(2, poisoned=True), batch(2)]), device=device, effective_batch=4)


@pytest.mark.torch_cpu
def test_ssl_dataloaders_keep_worker_caches_and_diverse_batches(tmp_path):
    """Loader wiring: persistent workers, no shuffling, microbatch batches.

    Audit findings: ``persistent_workers=False`` threw away every worker's
    raster/crop cache at each epoch boundary, and ``shuffle=False`` combined
    with contiguous bursts gave BatchNorm one drawing per forward pass.
    """
    from torch.utils.data import DataLoader, SequentialSampler

    manifest, _ = _raster_ssl_manifest(tmp_path)
    train_ds = BlueprintSSLDataset(
        manifest, size=96, items_per_epoch=8, crop_reuse_views=2, batch_interleave=2,
        max_symbols=0, clean_fraction=1.0,
    )
    val_ds = BlueprintSSLDataset(
        manifest, size=96, items_per_epoch=4, crop_reuse_views=2, batch_interleave=2,
        deterministic_eval=True, max_symbols=0, clean_fraction=1.0,
    )
    args = SimpleNamespace(workers=2, pin_memory=False)
    train_loader, val_loader = build_ssl_dataloaders(train_ds, val_ds, args, microbatch=2)

    assert train_loader.batch_size == 2 and val_loader.batch_size == 2
    assert isinstance(train_loader.sampler, SequentialSampler)
    assert isinstance(val_loader.sampler, SequentialSampler)
    assert train_loader.drop_last is True and val_loader.drop_last is False
    assert train_loader.num_workers == 2 and val_loader.num_workers == 2
    assert train_loader.persistent_workers is True and val_loader.persistent_workers is True
    assert train_loader.pin_memory is False

    # Every physical batch is made of distinct source crops (the BatchNorm
    # effective batch), verified through the real DataLoader + workers: each
    # raster source is a distinct drawing, so no two crops in a batch match.
    for deg, clean, mask in train_loader:
        assert deg.shape == (2, 3, 96, 96)
        assert not torch.equal(clean[0], clean[1]), "batch holds one source crop"
        assert not torch.equal(deg[0], deg[1]), "batch holds one source crop"

    single_loader, no_val = build_ssl_dataloaders(
        train_ds, None, SimpleNamespace(workers=0, pin_memory=False), microbatch=2)
    assert no_val is None
    assert single_loader.num_workers == 0
    assert single_loader.persistent_workers is False
    assert isinstance(single_loader, DataLoader)


@pytest.mark.torch_cpu
def test_periodic_backbone_checkpoint_is_transfer_ready_and_atomic(tmp_path):
    """Periodic ``epoch_NNN_backbone.pt`` must survive Phase-2 transfer.

    Audit finding: periodic saves were written from a bare tensor dict
    (no ``kind``/``architecture``/``detect_layer_index``) and non-atomically,
    so ``read_ssl_backbone``/Phase-2 transfer rejected them and a crash could
    leave a half-written file. The real ``pretrain_v8/epoch_010_backbone.pt``
    on the remote box is that older artefact: it has exactly two keys.
    """
    out_dir = tmp_path / "pretrain_out"
    model, optimizer, scheduler, scaler, history, _, _ = _run_short_ssl_training_for_checkpoint(out_dir)
    periodic = out_dir / "epoch_010_backbone.pt"
    assert periodic.is_file()
    payload = read_ssl_backbone(periodic)
    assert payload["kind"] == KIND
    assert payload["architecture"] == ARCHITECTURE
    assert payload["detect_layer_index"] == model.detect_idx
    assert sorted(payload["backbone_neck_state_dict"]) == sorted(model.backbone_neck_state_dict())
    # Atomic writes leave no temporary files behind.
    assert not list(out_dir.glob("*.tmp"))
    # Legacy (metadata-less) periodic checkpoints still warm-start.
    legacy = torch.load(periodic, map_location="cpu", weights_only=True)
    legacy = {k: v for k, v in legacy.items() if k in ("epoch", "backbone_neck_state_dict")}
    installed = install_ssl_initialization(model, legacy)
    assert installed == "backbone+neck"


@pytest.mark.torch_cpu
def test_p2_skip_connection_lets_the_shallow_path_reconstruct_on_its_own(tmp_path):
    """Document the P2 reconstruction shortcut (audit finding, not fixed here).

    ``Yolo26P2SSLModel`` sums all four neck taps at P2 resolution into a
    shallow decoder, so the stride-4 layers can satisfy the pixel objective
    locally and the deep P4/P5 semantics get little gradient -- the failure
    mode SparK/FCMAE/MAE avoid by removing low-level skips or supervising
    masked patches only. Fixing it means changing the SSL objective itself,
    so this test only pins the measured behaviour: a decoder fed P2 alone
    still fits the batch.
    """
    previous_threads = torch.get_num_threads()
    torch.set_num_threads(min(previous_threads, 2))
    try:
        degraded, target, mask = _make_synthetic_blueprint_batch(batch_size=2, size=128)
        criterion = BlueprintSSLLoss(mask_weight=0.0, edge_weight=0.0)

        def train_steps(model, steps: int) -> list[float]:
            detect = model.det_model.model[model.detect_idx]
            detect.requires_grad_(False)
            optimizer = build_ssl_optimizer(model, "MuSGD", lr=5e-3)
            losses = []
            for _ in range(steps):
                optimizer.zero_grad(set_to_none=True)
                loss, _ = criterion(model(degraded), target, mask)
                loss.backward()
                torch.nn.utils.clip_grad_norm_(model.parameters(), 2.0)
                optimizer.step()
                losses.append(float(loss.item()))
            return losses

        torch.manual_seed(11)
        full = Yolo26P2SSLModel("yolo26n-p2.yaml", imgsz=128).train()
        full_losses = train_steps(full, 30)
        assert full_losses[-1] < 0.8 * full_losses[0]

        # Same decoder, fed the stride-4 P2 tap only: no P3/P4/P5 at all.
        def p2_only_forward(self, x: torch.Tensor) -> torch.Tensor:
            feats = self.extract_neck_features(x)
            h = self.fuse(self.projs[0](feats[0]))
            h = F.interpolate(h, scale_factor=2.0, mode='bilinear', align_corners=False)
            h = self.up1(h)
            h = F.interpolate(h, scale_factor=2.0, mode='bilinear', align_corners=False)
            h = self.up2(h)
            return torch.sigmoid(self.head(h))

        torch.manual_seed(11)
        shallow = Yolo26P2SSLModel("yolo26n-p2.yaml", imgsz=128).train()
        shallow.forward = types.MethodType(p2_only_forward, shallow)
        p2_only_losses = train_steps(shallow, 30)
        assert p2_only_losses[-1] < 0.8 * p2_only_losses[0]
        # The shallow path fits the batch about as well as the full decoder,
        # which is exactly why the deep taps are not forced to learn semantics.
        assert p2_only_losses[-1] < 1.5 * full_losses[-1]
    finally:
        torch.set_num_threads(previous_threads)


@pytest.mark.torch_cpu
@pytest.mark.real_data
def test_real_ssl_checkpoint_transfers_bit_exact_into_phase2_model(real_work_root, tmp_path):
    """Prove Phase-1 -> Phase-2 transfer on the SSL checkpoint we really trained.

    Loads the collected ``work/pretrain_*/best_yolo26n_p2_backbone.pt``,
    transfers it into a real Phase-2 ``PartialDetectionModel`` and requires
    bit-exact (``torch.equal``) tensors for every transferred key plus
    identical neck features, i.e. the trained SSL backbone really does reach
    Phase 2 unchanged.
    """
    work_root = real_work_root
    if work_root is None:
        work_root = Path(os.environ.get("BPS_TEST_WORK_ROOT", ""))
    if not work_root or not work_root.is_dir():
        pytest.skip("real SSL work root unavailable")

    candidates = sorted(work_root.glob("*/best_yolo26n_p2_backbone.pt"))
    candidates += sorted(work_root.glob("*/best_yolo26n_p2_backbone.pt".replace("best_", "last_")))
    usable = []
    for path in candidates:
        payload = torch.load(path, map_location="cpu", weights_only=True)
        if payload.get("kind") == KIND and payload.get("backbone_neck_state_dict"):
            usable.append((path, payload))
    assert usable, f"no verified SSL backbone checkpoint under {work_root}"
    # Highest epoch, newest run wins a tie.
    path, payload = max(usable, key=lambda item: (int(item[1].get("epoch", -1)),
                                                 item[0].stat().st_mtime))
    assert payload["architecture"] == ARCHITECTURE

    names = {idx: f"{fam}.{var}" for idx, (fam, var) in enumerate(CATALOG_DEVICES[:6])}
    data_yaml = _make_minimal_phase2_dataset(tmp_path / "phase2_ds", names)
    trainer_cls = build_masked_detection_trainer(data_yaml, path)
    trainer = trainer_cls.__new__(trainer_cls)
    trainer.args = SimpleNamespace(cls_remap=False)
    trainer.data = {"nc": 6, "channels": 3, "names": dict(names)}
    det_model = trainer.get_model(cfg=ARCHITECTURE, weights=None, verbose=False)
    assert isinstance(det_model, PartialDetectionModel)

    installed = det_model.state_dict()
    transferred = 0
    for key, expected in payload["backbone_neck_state_dict"].items():
        assert key in installed, key
        assert torch.equal(installed[key].detach().cpu(), expected.cpu()), key
        transferred += 1
    assert transferred == len(payload["backbone_neck_state_dict"])
    assert transferred > 500
    # The Detect head is not transferred by an SSL backbone checkpoint.
    head_prefix = f"model.{payload['detect_layer_index']}."
    assert any(k.startswith(head_prefix) for k in installed)
    # ... and the trained backbone features reach the Phase-2 model unchanged.
    ssl_model = Yolo26P2SSLModel(ARCHITECTURE, imgsz=128)
    ssl_model.det_model.load_state_dict(
        {k: v for k, v in payload["backbone_neck_state_dict"].items()}, strict=False)
    ssl_model.eval()
    probe = torch.rand((1, 3, 128, 128), dtype=torch.float32)
    with torch.inference_mode():
        ssl_feats = ssl_model.extract_neck_features(probe)
    det_feats = _extract_detection_neck_features(det_model, probe)
    assert len(det_feats) == len(ssl_feats) == 4
    for det_feat, ssl_feat in zip(det_feats, ssl_feats):
        assert det_feat.shape == ssl_feat.shape
        assert torch.allclose(det_feat, ssl_feat, atol=1e-5, rtol=1e-5)


@pytest.mark.torch_cpu
def test_dataloader_num_workers_2_with_page_hash_cache_fork_safety(tmp_path):
    """Iterate BlueprintSSLDataset with DataLoader(num_workers=2) across epochs with PageHashCache."""
    fitz = pytest.importorskip("fitz")
    from torch.utils.data import DataLoader

    train_a = _make_test_pdf(fitz, tmp_path / "train_a.pdf", ["SHARED_A0_B0", "UNIQUE_A1"])
    train_b = _make_test_pdf(fitz, tmp_path / "train_b.pdf", ["SHARED_A0_B0", "EVAL_HELD_C0"])
    eval_c = _make_test_pdf(fitz, tmp_path / "eval_c.pdf", ["EVAL_HELD_C0"])

    cache_path = tmp_path / "pdf_page_hashes.sqlite"
    assert PageHashCache(cache_path).register_evaluation([eval_c]) == 1

    manifest = {
        "buckets": {
            "real_pdf_pages": {
                "weight": 1.0,
                "groups": {
                    "group_a": [
                        {"image_path": str(train_a), "source_pdf": str(train_a), "pdf_page_index": 0},
                        {"image_path": str(train_a), "source_pdf": str(train_a), "pdf_page_index": 1},
                    ],
                    "group_b": [
                        {"image_path": str(train_b), "source_pdf": str(train_b), "pdf_page_index": 0},
                        {"image_path": str(train_b), "source_pdf": str(train_b), "pdf_page_index": 1},
                    ],
                },
            }
        }
    }

    mp_ctx = "fork" if "fork" in mp.get_all_start_methods() else None

    def make_dataset(*, return_metadata: bool) -> BlueprintSSLDataset:
        return BlueprintSSLDataset(
            manifest,
            size=128,
            items_per_epoch=8,
            seed=2,
            crop_reuse_views=2,
            crop_bank_size=4,
            max_symbols=0,
            clean_fraction=1.0,
            page_hash_cache=cache_path,
            return_metadata=return_metadata,
        )

    ds_tensors = make_dataset(return_metadata=False)
    plan_ep0 = ds_tensors._source_plan.copy()

    loader_ep0 = DataLoader(
        ds_tensors,
        batch_size=2,
        shuffle=False,
        num_workers=2,
        multiprocessing_context=mp_ctx,
    )
    batches_ep0_run1 = [batch for batch in loader_ep0]
    assert len(batches_ep0_run1) == 4
    for deg, clean, mask in batches_ep0_run1:
        assert deg.shape == (2, 3, 128, 128)
        assert clean.shape == (2, 3, 128, 128)
        assert mask.shape == (2, 1, 128, 128)
        assert torch.isfinite(deg).all() and torch.isfinite(clean).all()

    # Deterministic replay for identical (seed, epoch).
    ds_replay = make_dataset(return_metadata=False)
    assert np.array_equal(ds_replay._source_plan, plan_ep0)
    loader_replay = DataLoader(
        ds_replay,
        batch_size=2,
        shuffle=False,
        num_workers=2,
        multiprocessing_context=mp_ctx,
    )
    batches_ep0_run2 = [batch for batch in loader_replay]
    for (d1, c1, m1), (d2, c2, m2) in zip(batches_ep0_run1, batches_ep0_run2):
        assert torch.equal(d1, d2)
        assert torch.equal(c1, c2)
        assert torch.equal(m1, m2)

    # set_epoch(1) must alter _source_plan and iterate cleanly across workers.
    ds_tensors.set_epoch(1)
    plan_ep1 = ds_tensors._source_plan.copy()
    assert not np.array_equal(plan_ep0, plan_ep1)
    batches_ep1 = [batch for batch in loader_ep0]
    assert len(batches_ep1) == 4

    # Verify via metadata collation across workers that eval_c's duplicate page is never returned.
    ds_meta = make_dataset(return_metadata=True)
    loader_meta = DataLoader(
        ds_meta,
        batch_size=2,
        shuffle=False,
        num_workers=2,
        collate_fn=_identity_collate,
        multiprocessing_context=mp_ctx,
    )
    seen_pages = set()
    for ep in (0, 1):
        ds_meta.set_epoch(ep)
        for batch in loader_meta:
            for deg, clean, mask, meta in batch:
                assert deg.shape == (3, 128, 128)
                assert clean.shape == (3, 128, 128)
                assert mask.shape == (1, 128, 128)
                seen_pages.add((meta["source"], meta["pdf_crop"]["pdf_page_index"]))

    assert (str(train_b.resolve()), 1) not in seen_pages

    with sqlite3.connect(cache_path) as conn:
        rows = conn.execute("SELECT pdf, page, role FROM owners").fetchall()
    eval_owners = [(pdf, page, role) for pdf, page, role in rows if role == EVALUATION]
    assert (str(eval_c.resolve()), 0, EVALUATION) in eval_owners
    assert not any(pdf == str(train_b.resolve()) and page == 1 for pdf, page, _ in rows)
