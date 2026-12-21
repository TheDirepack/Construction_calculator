"""Pickle-safe Ultralytics YOLO26 class-masked criterion and dataset.

Pinned to ultralytics==8.4.216. Classes must live at module scope:
Ultralytics saves complete detector model objects in checkpoints, while local
functions/classes inserted on model instances cannot be pickled reliably.
"""
from __future__ import annotations

import os
from pathlib import Path
import math

import torch
import torch.nn as nn
import torch.nn.functional as F

from ultralytics.data.dataset import YOLODataset
from ultralytics.nn.tasks import DetectionModel
from ultralytics.utils.loss import E2ELoss, v8DetectionLoss
from ultralytics.utils.tal import make_anchors

from . import shape_priors as _shape_priors
from .partial_supervision import DEFAULT_PHASE2_LOSS_CFG

ROLE_PARTIAL = 0
ROLE_SYNTHETIC_COMPLETE = 1
ROLE_REAL_COMPLETE = 2
ROLE_REAL_BLANK = 3

ROLE_NAME_TO_ID = {
    'partial': ROLE_PARTIAL,
    'synthetic_complete': ROLE_SYNTHETIC_COMPLETE,
    'real_complete': ROLE_REAL_COMPLETE,
    'real_blank': ROLE_REAL_BLANK,
}

# Ultralytics version whose v8DetectionLoss normalisation this module overrides.
PINNED_ULTRALYTICS = '8.4.216'

_SHAPE_PRIORS_ENV = 'BPS_SHAPE_PRIORS'
_env_priors_cache: dict | None = None
_env_priors_loaded = False


def _env_shape_priors() -> dict | None:
    """Shape priors from $BPS_SHAPE_PRIORS, loaded once (set ``BPS_SHAPE_PRIORS``
    to a priors JSON, as written by scripts_build_shape_priors.py, so training
    knows each device class's ideal width/height ratio)."""
    global _env_priors_cache, _env_priors_loaded
    if not _env_priors_loaded:
        _env_priors_loaded = True
        path = os.environ.get(_SHAPE_PRIORS_ENV)
        if path and Path(path).is_file():
            try:
                _env_priors_cache = _shape_priors.load_priors(path)
            except (OSError, ValueError):
                _env_priors_cache = None
    return _env_priors_cache


def shape_prior_ideals(names, nc: int, priors: dict | None) -> list[float]:
    """Per-class ideal width/height ratios; 0.0 where no trusted ideal exists.

    ``priors`` must come from a configured source (the ``shape_priors``
    argument, or ``$BPS_SHAPE_PRIORS`` as loaded by ``_env_shape_priors``).
    With no priors configured no class has a trusted ideal and the table is
    all zeros, which keeps the shape-prior term inert instead of silently
    falling back to a different default set. ``names`` maps class id to the
    training class name (``family.variant``); a 0.0 entry is never penalised,
    so classes without an ideal - and models without a names map - contribute
    exactly zero to the term.
    """
    if not priors:
        return [0.0] * nc
    table = []
    for index in range(nc):
        name = names.get(index) if isinstance(names, dict) else None
        ideal = _shape_priors.ideal_aspect(name, priors) if name else None
        table.append(float(ideal) if ideal is not None and ideal > 0
                     and math.isfinite(ideal) else 0.0)
    return table


def _upstream_normalization() -> bool:
    """True when the installed Ultralytics is not the pinned version.

    The normalisation override below mirrors v8DetectionLoss 8.4.216 line by
    line apart from the classification term. On any other version the safest
    behaviour is the stock one, so a version bump degrades to upstream instead
    of silently mis-normalising.
    """
    try:
        import ultralytics
    except Exception:  # pragma: no cover - ultralytics is a hard dependency
        return True
    return ultralytics.__version__ != PINNED_ULTRALYTICS


def hard_negative_mask(logits: torch.Tensor, eligible: torch.Tensor, topk: int) -> torch.Tensor:
    """Top-``topk`` eligible anchors per (tile, class) by predicted score.

    ``logits`` and ``eligible`` are (B, A, C). Returns a bool (B, A, C) mask
    that is True only on eligible entries; fewer than ``topk`` are selected
    where a (tile, class) has fewer eligible anchors.
    """
    if topk <= 0 or logits.shape[1] == 0:
        return torch.zeros_like(eligible)
    k = min(int(topk), int(logits.shape[1]))
    masked = logits.detach().masked_fill(~eligible, float('-inf'))
    idx = masked.topk(k, dim=1).indices  # (B, k, C)
    selected = torch.zeros_like(eligible)
    selected.scatter_(1, idx, True)
    return selected & eligible


class PositiveAwareBCE(nn.Module):
    """Suppress false negative gradients for unverified classes/background,
    and apply precision-first penalties on verified blank/complete real pages."""

    def __init__(
        self,
        *,
        real_blank_neg_weight: float = DEFAULT_PHASE2_LOSS_CFG['real_blank_neg_weight'],
        real_complete_far_neg_weight: float = DEFAULT_PHASE2_LOSS_CFG['real_complete_far_neg_weight'],
        real_complete_near_neg_weight: float = DEFAULT_PHASE2_LOSS_CFG['real_complete_near_neg_weight'],
        real_complete_wrong_cls_weight: float = DEFAULT_PHASE2_LOSS_CFG['real_complete_wrong_cls_weight'],
        real_complete_pos_weight: float = DEFAULT_PHASE2_LOSS_CFG['real_complete_pos_weight'],
        synthetic_complete_neg_weight: float = DEFAULT_PHASE2_LOSS_CFG['synthetic_complete_neg_weight'],
        synthetic_complete_wrong_cls_weight: float = DEFAULT_PHASE2_LOSS_CFG['synthetic_complete_wrong_cls_weight'],
        partial_wrong_cls_weight: float = DEFAULT_PHASE2_LOSS_CFG['partial_wrong_cls_weight'],
        fp_boost: float = DEFAULT_PHASE2_LOSS_CFG['fp_boost'],
        hard_neg_mining: float = DEFAULT_PHASE2_LOSS_CFG['hard_neg_mining'],
        hard_neg_topk: float = DEFAULT_PHASE2_LOSS_CFG['hard_neg_topk'],
        hard_neg_base_weight: float = DEFAULT_PHASE2_LOSS_CFG['hard_neg_base_weight'],
        hard_neg_tile_cap: float = DEFAULT_PHASE2_LOSS_CFG['hard_neg_tile_cap'],
        easy_neg_gamma: float = DEFAULT_PHASE2_LOSS_CFG['easy_neg_gamma'],
        cls_neg_scale: float = DEFAULT_PHASE2_LOSS_CFG['cls_neg_scale'],
        cls_normalization: str = DEFAULT_PHASE2_LOSS_CFG['cls_normalization'],
        far_neg_normalize: float = DEFAULT_PHASE2_LOSS_CFG['far_neg_normalize'],
        hard_neg_bonus_gamma: float = DEFAULT_PHASE2_LOSS_CFG['hard_neg_bonus_gamma'],
    ):
        super().__init__()
        self.real_blank_neg_weight = float(real_blank_neg_weight)
        self.real_complete_far_neg_weight = float(real_complete_far_neg_weight)
        self.real_complete_near_neg_weight = float(real_complete_near_neg_weight)
        self.real_complete_wrong_cls_weight = float(real_complete_wrong_cls_weight)
        self.real_complete_pos_weight = float(real_complete_pos_weight)
        self.synthetic_complete_neg_weight = float(synthetic_complete_neg_weight)
        self.synthetic_complete_wrong_cls_weight = float(synthetic_complete_wrong_cls_weight)
        self.partial_wrong_cls_weight = float(partial_wrong_cls_weight)
        self.fp_boost = float(fp_boost)
        self.hard_neg_mining = float(hard_neg_mining) > 0.5
        self.hard_neg_topk = int(round(float(hard_neg_topk)))
        self.hard_neg_base_weight = float(hard_neg_base_weight)
        self.hard_neg_tile_cap = float(hard_neg_tile_cap)
        self.easy_neg_gamma = float(easy_neg_gamma)
        # Weight of the (separately normalised) negative term of the
        # classification loss; 1.0 keeps the historical relative strength.
        self.cls_neg_scale = float(cls_neg_scale)
        self.cls_normalization = str(cls_normalization)
        if self.cls_normalization not in ('upstream', 'balanced'):
            raise ValueError("cls_normalization must be 'upstream' or 'balanced'")
        self.positive_class_weights = None
        if far_neg_normalize not in (0., 1.):
            raise ValueError('far_neg_normalize must be 0 or 1')
        self.far_neg_normalize = bool(far_neg_normalize)
        self.hard_neg_bonus_gamma = float(hard_neg_bonus_gamma)
        if not math.isfinite(self.hard_neg_bonus_gamma) or self.hard_neg_bonus_gamma < 0:
            raise ValueError('hard_neg_bonus_gamma must be finite and nonnegative')
        if not math.isfinite(self.easy_neg_gamma) or self.easy_neg_gamma < 0:
            raise ValueError('easy_neg_gamma must be finite and nonnegative')
        if self.hard_neg_mining and self.hard_neg_topk < 1:
            raise ValueError('hard_neg_topk must be >= 1 when hard_neg_mining is enabled')
        if self.hard_neg_base_weight < 0:
            raise ValueError('hard_neg_base_weight must be >= 0')
        self.verified_class_mask = None
        self.sample_role = None
        # Per-sample trust weight (1.0 = human-verified data, lower for
        # model-contributed pages), threaded from the supervision sidecar.
        self.sample_weight = None
        self.near_gt_mask = None
        # Trainable-entry mask of the last forward pass, published for the
        # head-balanced classification normalisation in PartialDetectionLoss.
        self.last_allowed_mask = None

    def forward(self, logits: torch.Tensor, scores: torch.Tensor) -> torch.Tensor:
        coverage = self.verified_class_mask
        if coverage is None:
            raise RuntimeError('actual YOLO loss received no verified-class mask')
        if (coverage.ndim != 2 or coverage.shape[0] != logits.shape[0] or
                coverage.shape[1] != logits.shape[-1]):
            raise ValueError('phase-two class mask mismatches YOLO output')
        # Assigned known positives are always trainable; at a verified
        # foreground anchor every other class is an explicit wrong-class
        # negative even on positive-only partial tiles, while unverified
        # background anchors receive zero negative gradient.
        pos_mask = scores > 0
        fg_anchor = pos_mask.any(dim=-1, keepdim=True)  # (B, A, 1)
        allowed = coverage[:, None, :] | pos_mask | fg_anchor
        base_loss = F.binary_cross_entropy_with_logits(logits, scores, reduction='none')
        weights = allowed.to(dtype=logits.dtype)

        role = self.sample_role
        if role is None:
            # Validation (and any unroled caller) has no role weighting. Drop
            # the mask with it: leaving the previous training call's mask in
            # place would make PartialDetectionLoss normalise the *validation*
            # loss over the training allowed set, which is a different set of
            # entries and produces a meaningless metric.
            self.last_allowed_mask = None
            return base_loss * weights
        if role.ndim != 1 or role.shape[0] != logits.shape[0]:
            raise ValueError('phase-two sample_role mismatches batch size')

        neg_allowed = allowed & (~pos_mask)
        p_det = torch.sigmoid(logits.detach()).to(dtype=logits.dtype)
        fp_factor = 1.0 + self.fp_boost * p_det
        half_fp_factor = 1.0 + 0.5 * self.fp_boost * p_det
        self.last_allowed_mask = weights > 0

        near_mask = self.near_gt_mask
        if near_mask is not None:
            if near_mask.shape != (logits.shape[0], logits.shape[1]):
                raise ValueError('phase-two near_gt_mask mismatches batch/anchor shape')
            near_anchor = near_mask[:, :, None] | fg_anchor
        else:
            near_anchor = fg_anchor

        is_partial = (role == ROLE_PARTIAL)[:, None, None]
        if is_partial.any():
            partial_wrong = is_partial & fg_anchor & (~pos_mask)
            weights = torch.where(partial_wrong, self.partial_wrong_cls_weight * fp_factor, weights)

        is_syn_complete = (role == ROLE_SYNTHETIC_COMPLETE)[:, None, None]
        if is_syn_complete.any():
            syn_wrong = is_syn_complete & neg_allowed & fg_anchor
            if self.hard_neg_mining:
                # Far background is handled by the hard-negative pass below;
                # near-GT background keeps its old local weight.
                syn_near = is_syn_complete & neg_allowed & near_anchor & (~fg_anchor)
                weights = torch.where(syn_near, self.synthetic_complete_neg_weight * half_fp_factor, weights)
            else:
                syn_bg = is_syn_complete & neg_allowed & (~fg_anchor)
                weights = torch.where(syn_bg, self.synthetic_complete_neg_weight * half_fp_factor, weights)
            weights = torch.where(syn_wrong, self.synthetic_complete_wrong_cls_weight * fp_factor, weights)

        is_real_blank = (role == ROLE_REAL_BLANK)[:, None, None]
        if is_real_blank.any() and not self.hard_neg_mining:
            blank_neg = is_real_blank & neg_allowed
            weights = torch.where(blank_neg, self.real_blank_neg_weight * fp_factor, weights)

        is_real_complete = (role == ROLE_REAL_COMPLETE)[:, None, None]
        if is_real_complete.any():
            far_bg = is_real_complete & neg_allowed & (~near_anchor)
            near_bg = is_real_complete & neg_allowed & near_anchor & (~fg_anchor)
            wrong_cls = is_real_complete & neg_allowed & fg_anchor
            right_cls = is_real_complete & pos_mask
            if not self.hard_neg_mining:
                weights = torch.where(far_bg, self.real_complete_far_neg_weight * fp_factor, weights)
            weights = torch.where(near_bg, self.real_complete_near_neg_weight * half_fp_factor, weights)
            weights = torch.where(wrong_cls, self.real_complete_wrong_cls_weight * fp_factor, weights)
            pos_w = weights.new_tensor(self.real_complete_pos_weight)
            weights = torch.where(right_cls, pos_w, weights)

        if self.hard_neg_mining:
            weights = self._apply_hard_negatives(
                logits, weights, role, neg_allowed, near_anchor, fp_factor, half_fp_factor)
        if self.positive_class_weights is not None:
            # Upstream cls_pw also weights negatives, which would amplify
            # rare-class background gradients. Keep the verified negative
            # and wrong-class penalties unchanged, boost only assigned positives.
            class_weights = self.positive_class_weights.to(device=weights.device, dtype=weights.dtype)
            weights = torch.where(pos_mask, weights * class_weights, weights)
        sample_weight = self.sample_weight
        if sample_weight is not None:
            if sample_weight.ndim != 1 or sample_weight.shape[0] != logits.shape[0]:
                raise ValueError('phase-two sample_weight mismatches batch size')
            weights = weights * sample_weight.to(
                device=weights.device, dtype=weights.dtype)[:, None, None]
        weighted = base_loss * weights
        if self.far_neg_normalize:
            # v8DetectionLoss divides the summed BCE by assigned target mass S
            # (clamped at 1), then multiplies by the physical batch size B.
            # Cancel that denominator for verified far background only:
            #     cls = (sum(near/positive)/S + sum(far)/B) * B
            # This uses the same target scores supplied by the pinned criterion
            # (up to its AMP cast). Return a reduced scalar: upstream consumes
            # only .sum(), and PartialDetectionLoss clears native class_weights.
            # Reduce the two disjoint terms separately, avoiding cancellation
            # and a full B x anchors x classes normalization tensor.
            far = neg_allowed & (~near_anchor)
            reduce_dtype = torch.float32 if weighted.dtype in (torch.float16, torch.bfloat16) else weighted.dtype
            mass = scores.detach().sum(dtype=reduce_dtype).clamp_min(1.)
            far_sum = weighted.masked_fill(~far, 0.).sum(dtype=reduce_dtype)
            local_sum = weighted.masked_fill(far, 0.).sum(dtype=reduce_dtype)
            return local_sum + far_sum * (mass / logits.shape[0])
        return weighted

    def _apply_hard_negatives(self, logits, weights, role, neg_allowed, near_anchor,
                              fp_factor, half_fp_factor):
        """Ordinary weight on all far background; extra only on the hardest entries."""
        role_w = torch.zeros(role.shape[0], dtype=logits.dtype, device=logits.device)
        role_w = torch.where(role == ROLE_REAL_BLANK, role_w.new_tensor(self.real_blank_neg_weight), role_w)
        role_w = torch.where(role == ROLE_REAL_COMPLETE, role_w.new_tensor(self.real_complete_far_neg_weight), role_w)
        role_w = torch.where(role == ROLE_SYNTHETIC_COMPLETE,
                             role_w.new_tensor(self.synthetic_complete_neg_weight), role_w)
        hard_role = ((role == ROLE_REAL_BLANK) | (role == ROLE_REAL_COMPLETE) |
                     (role == ROLE_SYNTHETIC_COMPLETE))[:, None, None]
        if not hard_role.any():
            return weights
        # Blank pages have no GT, so near_anchor is all False there.
        far_bg = hard_role & neg_allowed & (~near_anchor)
        weights = torch.where(far_bg, weights.new_tensor(self.hard_neg_base_weight), weights)
        hard = hard_negative_mask(logits, far_bg, self.hard_neg_topk)
        if self.easy_neg_gamma > 0 or self.hard_neg_bonus_gamma > 0:
            prob = torch.sigmoid(logits.detach().float())
        if self.easy_neg_gamma > 0:
            # Focal-inspired detached modulation, restricted to non-mined
            # far-background entries. Do not change the soft positive target,
            # wrong-class loss, near-GT loss, or the hard-negative gradient.
            easy_factor = prob.pow(self.easy_neg_gamma).to(logits.dtype)
            weights = torch.where(far_bg & ~hard, weights * easy_factor, weights)
        is_syn = (role == ROLE_SYNTHETIC_COMPLETE)[:, None, None]
        modulation = torch.where(is_syn, half_fp_factor, fp_factor)
        if self.hard_neg_bonus_gamma > 0:
            # Top-k alone gives every cold class a fixed extra weight even
            # when its confidence is negligible. Gate only the bonus, not
            # the ordinary BCE floor or local wrong-class/near-GT penalties.
            modulation = modulation * prob.pow(self.hard_neg_bonus_gamma).to(logits.dtype)
        hard_f = hard.to(dtype=logits.dtype)
        if self.hard_neg_tile_cap > 0:
            # Cap mean modulation per tile AND class. Unrelated cold classes
            # must not hide extreme hard-negative gradients in a hot class.
            # Many catalog classes or hot anchors can overflow half-precision
            # reductions even when every individual weight is finite.
            reduce_dtype = torch.float32 if logits.dtype in (torch.float16, torch.bfloat16) else logits.dtype
            n_hard = hard_f.sum(dim=1, dtype=reduce_dtype)
            mod_sum = (modulation * hard_f).sum(dim=1, dtype=reduce_dtype)
            scale = (self.hard_neg_tile_cap * n_hard / mod_sum.clamp(min=1e-6)).clamp(max=1.0).to(logits.dtype)
        else:
            scale = torch.ones_like(role_w)[:, None]
        extra = (role_w[:, None] * scale)[:, None, :] * modulation * hard_f
        return weights + extra


def near_gt_anchors(anchor_xy: torch.Tensor, boxes: torch.Tensor, *, chunk_size: int = 16) -> torch.Tensor:
    """Compute the exact near-GT anchor mask without a large B x M x A temporary."""
    if chunk_size < 1:
        raise ValueError("chunk_size must be positive")
    result = torch.zeros((boxes.shape[0], anchor_xy.shape[0]), dtype=torch.bool,
                         device=boxes.device)
    ax = anchor_xy[:, 0].view(1, 1, -1)
    ay = anchor_xy[:, 1].view(1, 1, -1)
    for gt in boxes.split(chunk_size, dim=1):
        bw = (gt[..., 2] - gt[..., 0]).clamp(min=0.0)
        bh = (gt[..., 3] - gt[..., 1]).clamp(min=0.0)
        valid = (bw > 0) & (bh > 0)
        margin = torch.maximum(0.25 * torch.maximum(bw, bh), torch.full_like(bw, 12.0))
        gx0, gy0 = (gt[..., 0] - margin).unsqueeze(-1), (gt[..., 1] - margin).unsqueeze(-1)
        gx1, gy1 = (gt[..., 2] + margin).unsqueeze(-1), (gt[..., 3] + margin).unsqueeze(-1)
        inside = valid.unsqueeze(-1) & (ax >= gx0) & (ax <= gx1) & (ay >= gy0) & (ay <= gy1)
        result |= inside.any(dim=1)
    return result


class PartialDetectionLoss(v8DetectionLoss):
    """One branch of YOLO26's detection loss with verified negative masking.

    ``shape_priors`` optionally supplies the shape-prior ideal table (class
    name -> ideal width/height); it defaults to the ``$BPS_SHAPE_PRIORS``
    file, and with no priors configured the shape-prior term is inert.
    """

    def __init__(self, model, tal_topk=10, tal_topk2=None, shape_priors: dict | None = None):
        super().__init__(model, tal_topk=tal_topk, tal_topk2=tal_topk2)
        raw_cfg = getattr(model, 'phase2_loss_cfg', None) or {}
        loss_kwargs = {
            k: (raw_cfg[k] if k == 'cls_normalization' else float(raw_cfg[k]))
            for k in DEFAULT_PHASE2_LOSS_CFG if k in raw_cfg
        }
        # The shape-prior weight belongs to the box term, not the
        # classification module: keep it out of PositiveAwareBCE's kwargs.
        self.shape_prior_weight = float(loss_kwargs.pop(
            'shape_prior_weight', DEFAULT_PHASE2_LOSS_CFG['shape_prior_weight']))
        if not math.isfinite(self.shape_prior_weight) or self.shape_prior_weight < 0:
            raise ValueError('shape_prior_weight must be finite and nonnegative')
        self.bce = PositiveAwareBCE(**loss_kwargs)
        self.cls_neg_scale = self.bce.cls_neg_scale
        # Ideal aspect per class index, resolved once: explicit priors (tests)
        # or $BPS_SHAPE_PRIORS. Empty when the weight is 0 or no priors are
        # configured, so the term is never even evaluated.
        self.shape_prior_ideals = (
            shape_prior_ideals(getattr(model, 'names', None), self.nc,
                               shape_priors if shape_priors is not None else _env_shape_priors())
            if self.shape_prior_weight > 0 else [])
        if self.class_weights is not None:
            # Reuse Ultralytics' train-label counts and normalized inverse
            # frequency weights. A bounded boost avoids suppressing common
            # classes or extreme changes in the gradient for very rare ones.
            self.bce.positive_class_weights = self.class_weights.detach().clamp(1.0, 3.0)
            self.class_weights = None

    def _classification_loss(self, bce_loss: torch.Tensor, target_scores: torch.Tensor,
                             target_scores_sum: torch.Tensor) -> torch.Tensor:
        """Head-balanced, batch-composition-stable classification loss.

        Ultralytics normalises the whole (already weighted) BCE sum by the
        head's positive count: ``bce.sum() / max(target_scores.sum(), 1)``.
        Two consequences this project cannot accept:

        * **Head imbalance.** ``one2one`` assigns a single positive per ground
          truth where ``one2many`` assigns up to ``tal_topk`` (10), so its
          denominator is ~8-10x smaller while its numerator - the weighted mass
          over every anchor and all 176 classes - is the same size. Every
          negative gradient on the head that is actually deployed is therefore
          amplified ~8-10x, and ProgLoss shifts the training weight onto
          exactly that head over the run (o2m 0.8 -> 0.1, o2o 0.2 -> 0.9).
        * **Batch-composition dependence.** A microbatch with no positives
          floors the denominator at 1, so the full weighted negative mass
          becomes the loss. Identical blank tiles then produce 10-100x larger
          gradients in a 0-positive microbatch than in one that happens to
          contain a symbol, which is what made an untested recipe diverge
          (box head to 1e12 px, classifier saturated at 1.0).

        Normalising the positive and negative terms over their own supports
        makes both heads, both batch compositions and all four sample roles
        comparable, and ``cls_neg_scale`` keeps the old relative negative
        strength an explicit knob instead of an accident of head assignment.
        """
        if (self.bce.cls_normalization != 'balanced'
                or _upstream_normalization()
                or getattr(self.bce, 'last_allowed_mask', None) is None):
            return bce_loss.sum() / target_scores_sum
        pos = target_scores > 0
        allowed = self.bce.last_allowed_mask.to(device=bce_loss.device)
        neg = (~pos) & allowed
        pos_loss = (bce_loss * pos.to(bce_loss.dtype)).sum() / pos.sum().clamp(min=1)
        neg_loss = (bce_loss * neg.to(bce_loss.dtype)).sum() / neg.sum().clamp(min=1)
        return pos_loss + self.cls_neg_scale * neg_loss

    def _shape_prior_loss(self, batch, pred_bboxes, target_scores, fg_mask,
                          gt_labels, target_gt_idx, target_scores_sum):
        """Soft shape prior: reward assigned positives for holding their class
        ideal aspect (a 2x2 troffer square, a 2x4 twice as long, ...).

        For every foreground anchor the matched ground truth's class gives an
        ideal width/height ratio ``r``; with the predicted box aspect
        ``a = w / h`` the anchor adds

            weight * (log(a' / r'))^2 * assignment_score

        where both aspects are rotation-normalised first, in log space:

            a' = max(a, 1 / a),   r' = max(r, 1 / r)

        A 2x4 light is 2:1 however it is drawn on the sheet, so a box and its
        90-degree rotation are the same shape and must cost the same: 0.5:1 on
        a 2.0 ideal costs exactly zero, like 2:1, while a square box on the
        same class is penalised. The sum is divided by
        ``target_scores_sum`` - the same normalisation the CIoU box term uses -
        so the penalty is batch-composition stable. Everything is computed on
        ``pred_bboxes`` inside the autograd graph, so the gradient flows into
        the box head. The term is exactly zero (never NaN) where a class has
        no trusted ideal, where a predicted box is degenerate (w <= 0 or
        h <= 0), and on every non-positive anchor. It joins ``loss[0]`` before
        the box gain, so ``hyp.box`` scales it exactly like the IoU term.
        Returns ``None`` when nothing would contribute, leaving the box loss
        tensor untouched.
        """
        if (self.shape_prior_weight <= 0
                or not any(self.shape_prior_ideals)
                # Validation and unroled callers (no sample_role) keep the
                # plain loss; the term is a training-time prior only.
                or batch.get('sample_role') is None
                or not torch.is_grad_enabled()):
            return None
        fg_b, fg_a = fg_mask.nonzero(as_tuple=True)
        if fg_b.numel() == 0:
            return None
        gt = target_gt_idx[fg_b, fg_a].long()
        cls = gt_labels[fg_b, gt, 0].long()
        box = pred_bboxes[fg_b, fg_a]
        w = (box[..., 2] - box[..., 0]).float()
        h = (box[..., 3] - box[..., 1]).float()
        ideals = torch.as_tensor(self.shape_prior_ideals, device=w.device,
                                 dtype=torch.float32)[cls]
        valid = (ideals > 0) & (w > 0) & (h > 0)
        if not bool(valid.any()):
            return None
        # Substitute neutral values off the valid set so a missing ideal or a
        # degenerate box contributes exactly zero and cannot produce NaN.
        one = torch.ones_like(w)
        safe_w = torch.where(valid, w, one)
        safe_h = torch.where(valid, h, one)
        safe_r = torch.where(valid, ideals, one)
        # Rotation normalisation, in log space: max(a, 1/a) is exp(|log a|),
        # so fold log-aspect and log-ideal with an absolute value. A plain
        # torch.maximum / torch.abs is zero-gradient at the exactly-square
        # cusp, where the box would then receive no push at all; the fold
        # below keeps that cusp's branch gradient (the wider of the two
        # equivalent rotations) so a square box on a 2x4 class is corrected.
        log_aspect = torch.log(safe_w / safe_h)
        folded_aspect = torch.where(log_aspect >= 0, log_aspect, -log_aspect)
        folded_ideal = torch.abs(torch.log(safe_r))
        dev = folded_aspect - folded_ideal
        penalty = torch.where(valid, dev * dev, torch.zeros_like(dev))
        anchor_score = target_scores[fg_b, fg_a].sum(-1).to(penalty.dtype)
        return self.shape_prior_weight * (penalty * anchor_score).sum() / target_scores_sum

    def get_assigned_targets_and_loss(self, preds, batch, **assign_kwargs):
        """v8DetectionLoss.get_assigned_targets_and_loss (ultralytics 8.4.216)
        with the balanced classification normalisation above and the
        opt-in shape prior below.

        ``loss[1]`` is the only always-changed term (see
        ``_classification_loss``); ``loss[0]`` gains the shape-prior term only
        when the knob and the priors configure it, and stays bit-identical
        otherwise (see ``_shape_prior_loss``).
        """
        loss = torch.zeros(3, device=self.device)  # box, cls, dfl
        pred_distri, pred_scores = (
            preds["boxes"].permute(0, 2, 1).contiguous(),
            preds["scores"].permute(0, 2, 1).contiguous(),
        )
        anchor_points, stride_tensor = make_anchors(preds["feats"], self.stride, 0.5)

        dtype = pred_scores.dtype
        batch_size = pred_scores.shape[0]
        imgsz = torch.tensor(preds["feats"][0].shape[2:], device=self.device, dtype=dtype) * self.stride[0]

        # Targets
        targets = torch.cat((batch["batch_idx"].view(-1, 1), batch["cls"].view(-1, 1), batch["bboxes"]), 1)
        targets = self.preprocess(targets.to(self.device), batch_size, scale_tensor=imgsz[[1, 0, 1, 0]])
        gt_labels, gt_bboxes = targets.split((1, 4), 2)  # cls, xyxy
        mask_gt = gt_bboxes.sum(2, keepdim=True).gt_(0.0)

        # Pboxes
        pred_bboxes = self.bbox_decode(anchor_points, pred_distri)  # xyxy, (b, h*w, 4)

        _, target_bboxes, target_scores, fg_mask, target_gt_idx = self.assigner(
            pred_scores.detach().sigmoid(),
            (pred_bboxes.detach() * stride_tensor).type(gt_bboxes.dtype),
            anchor_points * stride_tensor,
            gt_labels,
            gt_bboxes,
            mask_gt,
            **assign_kwargs,
        )

        target_scores_sum = target_scores.sum().clamp_(min=1)  # on the device: no host sync

        # Cls loss with optional class weighting
        bce_loss = self.bce(pred_scores, target_scores.to(dtype))  # (bs, num_anchors, nc)
        if self.class_weights is not None:
            bce_loss *= self.class_weights
        loss[1] = self._classification_loss(bce_loss, target_scores.to(dtype), target_scores_sum)

        # Bbox loss: zero on an empty foreground, and pred_distri stays in the graph either way
        loss[0], loss[2] = self.bbox_loss(
            pred_distri,
            pred_bboxes,
            anchor_points,
            target_bboxes / stride_tensor,
            target_scores,
            target_scores_sum,
            fg_mask,
            imgsz,
            stride_tensor,
        )

        # Shape prior: reward positives whose predicted box keeps the class's
        # ideal aspect. Opt-in, inert by default, and zero for classes with
        # no trusted ideal (see _shape_prior_loss).
        shape_prior = self._shape_prior_loss(
            batch, pred_bboxes, target_scores, fg_mask, gt_labels, target_gt_idx,
            target_scores_sum)
        if shape_prior is not None:
            loss[0] = loss[0] + shape_prior

        loss[0] *= self.hyp.box  # box gain
        loss[1] *= self.hyp.cls  # cls gain
        loss[2] *= self.hyp.dfl  # dfl gain
        return (
            (fg_mask, target_gt_idx, target_bboxes, anchor_points, stride_tensor),
            loss,
            dict(zip(self.loss_names, loss.detach())),
        )  # loss(box, cls, dfl)

    def _compute_near_gt_mask(self, preds: dict[str, torch.Tensor], batch: dict[str, torch.Tensor]) -> torch.Tensor:
        pred_scores = preds['scores']
        batch_size = pred_scores.shape[0]
        anchor_points, stride_tensor = make_anchors(preds['feats'], self.stride, 0.5)
        anchor_xy = anchor_points * stride_tensor  # (A, 2)
        num_anchors = anchor_xy.shape[0]
        if batch['bboxes'].numel() == 0:
            return torch.zeros((batch_size, num_anchors), dtype=torch.bool, device=self.device)
        dtype = pred_scores.dtype
        imgsz = torch.tensor(preds['feats'][0].shape[2:], device=self.device, dtype=dtype) * self.stride[0]
        targets = torch.cat((batch['batch_idx'].view(-1, 1), batch['cls'].view(-1, 1), batch['bboxes']), 1)
        targets = self.preprocess(targets.to(self.device), batch_size, scale_tensor=imgsz[[1, 0, 1, 0]])
        _, gt_bboxes = targets.split((1, 4), 2)  # (B, M, 4) xyxy pixels
        if gt_bboxes.shape[1] == 0:
            return torch.zeros((batch_size, num_anchors), dtype=torch.bool, device=self.device)
        return near_gt_anchors(anchor_xy, gt_bboxes)

    def loss(self, preds, batch):
        coverage = batch.get('verified_class_mask')
        if not isinstance(coverage, torch.Tensor):
            raise RuntimeError('partial real-image training batch lacks class mask')
        self.bce.verified_class_mask = coverage.to(device=self.device, dtype=torch.bool)
        role = batch.get('sample_role')
        if isinstance(role, torch.Tensor):
            role_dev = role.to(device=self.device, dtype=torch.long)
            self.bce.sample_role = role_dev
            # Hard-negative mining also keeps synthetic near-GT anchors out of
            # the mined set, so it needs the mask for synthetic tiles too.
            needs_near = (role_dev == ROLE_REAL_COMPLETE)
            if self.bce.hard_neg_mining:
                needs_near = needs_near | (role_dev == ROLE_SYNTHETIC_COMPLETE)
            self.bce.near_gt_mask = (
                self._compute_near_gt_mask(preds, batch)
                if self.bce.far_neg_normalize or bool(needs_near.any())
                else None
            )
        else:
            self.bce.sample_role = None
            self.bce.near_gt_mask = None
        weight = batch.get('sample_weight')
        if isinstance(weight, torch.Tensor):
            self.bce.sample_weight = weight.to(device=self.device, dtype=torch.float32)
        else:
            self.bce.sample_weight = None
        try:
            return super().loss(preds, batch)
        finally:
            self.bce.verified_class_mask = None
            self.bce.sample_role = None
            self.bce.sample_weight = None
            self.bce.near_gt_mask = None
            self.bce.last_allowed_mask = None


class PartialDetectionModel(DetectionModel):
    """Global class so the trained weights/checkpoint remain serializable."""

    def init_criterion(self):
        if getattr(self.model[-1], 'one2one_cv2', None) is not None:
            return E2ELoss(self, PartialDetectionLoss)
        return PartialDetectionLoss(self)

    def loss(self, batch, preds=None):
        if (not self.training and not torch.is_grad_enabled()
                and 'verified_class_mask' not in batch):
            img = batch['img']
            nc = int(self.model[-1].nc)
            batch = dict(
                batch,
                verified_class_mask=torch.ones(
                    (img.shape[0], nc), dtype=torch.bool, device=img.device
                ),
            )
        return super().loss(batch, preds=preds)


class PartialYOLODataset(YOLODataset):
    """Attach per-image verified class masks and supervision roles to train batches."""

    def __init__(
        self,
        *args,
        coverage: dict[str, list[int]],
        num_classes: int,
        sample_roles: dict[str, str] | None = None,
        sample_weights: dict[str, float] | None = None,
        **kwargs,
    ):
        self.verified_coverage = coverage
        self.supervised_classes = num_classes
        self.sample_roles = sample_roles
        self.sample_weights = sample_weights
        super().__init__(*args, **kwargs)
        missing = [file for file in self.im_files if Path(file).stem not in coverage]
        if missing:
            raise ValueError(f'missing phase-two class mask for train images: {missing[:4]}')
        if sample_roles is not None:
            missing_roles = [file for file in self.im_files if Path(file).stem not in sample_roles]
            if missing_roles:
                raise ValueError(f'missing phase-two sample_roles for train images: {missing_roles[:4]}')

    def __getitem__(self, index):
        sample = super().__getitem__(index)
        image_name = Path(self.im_files[index]).stem
        verified_ids = self.verified_coverage[image_name]
        coverage = torch.zeros(self.supervised_classes, dtype=torch.bool)
        coverage[verified_ids] = True
        sample['verified_class_mask'] = coverage
        if self.sample_roles is not None:
            role_id = ROLE_NAME_TO_ID[self.sample_roles[image_name]]
        else:
            role_id = ROLE_PARTIAL if len(verified_ids) < self.supervised_classes else ROLE_SYNTHETIC_COMPLETE
        sample['sample_role'] = torch.tensor(role_id, dtype=torch.long)
        weight = 1.0 if self.sample_weights is None else float(
            self.sample_weights.get(image_name, 1.0))
        sample['sample_weight'] = torch.tensor(weight, dtype=torch.float32)
        return sample

    @staticmethod
    def collate_fn(batch):
        masks = torch.stack([sample.pop('verified_class_mask') for sample in batch])
        roles = [sample.pop('sample_role') for sample in batch] if all('sample_role' in s for s in batch) else None
        weights = torch.stack([sample.pop('sample_weight') for sample in batch])
        data = YOLODataset.collate_fn(batch)
        data['verified_class_mask'] = masks
        if roles is not None:
            data['sample_role'] = torch.stack(roles)
        data['sample_weight'] = weights
        return data
