"""Real/synthetic mixed phase-two supervision for the pinned Ultralytics YOLO26.

The regular YOLO BCE target is zero for every unlabeled class/anchor. On a
partially annotated real drawing that trains missed true objects as negatives.
A source can verify background *per target class* with exhaustive_families;
only those classes receive negative classification gradients. All assigned,
known positive target scores remain trainable, even for otherwise incomplete
classes.

This module is used by the actual Ultralytics E2E one-to-many + one-to-one
criterion. It never invents bounding boxes or pseudo labels; hard-negative
mining only re-weights entries that are already verified negatives.
"""
from __future__ import annotations

import json
import math
from pathlib import Path

# Precision-first negative weighting (all values are floats: Ultralytics
# checkpoints and the CLI carry this dict as plain numbers).
#
# hard_neg_mining=1 (default): on verified blank / complete tiles every
# far-from-GT background entry keeps the ordinary YOLO weight
# hard_neg_base_weight; only the hard_neg_topk highest-scoring anchors per
# tile per class get the extra role weight (real_blank_neg_weight,
# real_complete_far_neg_weight, synthetic_complete_neg_weight) times the
# fp_boost modulation (1 + fp_boost * p). Each tile/class extra mass is capped
# at hard_neg_tile_cap * role_weight * (number of hard entries for that class),
# so unrelated cold classes cannot dilute the cap. Applying the extra weight
# uniformly to ~20k anchors x every class only lowered every class bias
# (missing symbols) instead of teaching devices apart from linework.
# hard_neg_mining=0 restores the old uniform behaviour exactly.
# Near-GT background, fg-anchor wrong classes, verified positives and partial
# tiles (unverified background stays zero-weight) are identical in both modes.
DEFAULT_PHASE2_LOSS_CFG = {
    'real_blank_neg_weight': 10.0,
    'real_complete_far_neg_weight': 7.0,
    'real_complete_near_neg_weight': 2.0,
    'real_complete_wrong_cls_weight': 6.0,
    'real_complete_pos_weight': 1.0,
    'synthetic_complete_neg_weight': 2.5,
    'synthetic_complete_wrong_cls_weight': 3.5,
    'partial_wrong_cls_weight': 3.0,
    'fp_boost': 8.0,
    'hard_neg_mining': 1.0,
    'hard_neg_topk': 32.0,
    'hard_neg_base_weight': 1.0,
    # Optional focal-style weighting of ordinary verified far negatives only.
    'easy_neg_gamma': 0.0,
    # Independent far-background reduction and confidence-gated mining bonus.
    # The server launcher enables them; raw criterion defaults retain legacy behavior.
    'far_neg_normalize': 0.0,
    'hard_neg_bonus_gamma': 0.0,
    'hard_neg_tile_cap': 2.0,
    # Weight of the separately-normalised negative term of the classification
    # loss (see PartialDetectionLoss._classification_loss). 1.0 preserves the
    # historical relative negative strength without the head/batch imbalance
    # of dividing the whole BCE sum by the positive count.
    'cls_neg_scale': 1.0,
    # 'upstream' divides the whole weighted BCE sum by the head's positive count
    # (Ultralytics' v8DetectionLoss normalisation). 'balanced' normalises the
    # positive and negative terms over their own supports, which removes the
    # one2one amplification and the 0-positive-microbatch spike but measured
    # worse on this dataset's own metrics (mAP50 0 at epochs 1-2 for scales
    # 0.25/1.0 against 0.0006/0.00445 for upstream), so it is opt-in.
    'cls_normalization': 'upstream',
    # Weight of the shape-prior term (PartialDetectionLoss._shape_prior_loss):
    # a soft reward for assigned-positive boxes that keep their device class's
    # ideal aspect (a 2x2 troffer square, a 2x4 twice as long). Each positive
    # adds weight * log(a' / r')^2, weighted by the assignment score and
    # normalised like the CIoU term it joins, inside the graph so the gradient
    # reaches the box head; a' = max(a, 1/a) and r' = max(r, 1/r) make it
    # rotation-independent, so a 2x4 drawn either way round is on-shape.
    # 0.0 (default) is inert, and without BPS_SHAPE_PRIORS every class ideal
    # is unknown and the term stays at exactly zero, so existing runs are
    # bit-identical.
    'shape_prior_weight': 0.0,
}


def read_supervision(data_yaml: Path) -> dict | None:
    """Read versioned sample masks and enforce exact on-disk coverage."""
    root = data_yaml.resolve().parent
    path = root / 'phase2_supervision.json'
    if not path.is_file():
        # Every dataset from our exporter carries provenance and a sidecar.
        # Without the sidecar, ordinary YOLO would train unknown devices as
        # background. External fully labeled YOLO datasets remain supported.
        if (root / 'sample_provenance.jsonl').is_file() or (
                data_yaml.is_file() and
                'phase2_supervision:' in data_yaml.read_text(encoding='utf-8')):
            raise ValueError('missing phase-two supervision sidecar; cannot use ordinary YOLO loss')
        return None
    raw = json.loads(path.read_text())
    if not isinstance(raw, dict) or raw.get('format_version') != 1:
        raise ValueError('unsupported phase-two supervision metadata version')
    classes = raw.get('class_ids')
    if (not isinstance(classes, dict) or not classes or
            any(not isinstance(name, str) or not name.strip() or
                type(index) is not int for name, index in classes.items()) or
            sorted(classes.values()) != list(range(len(classes)))):
        raise ValueError('invalid phase-two class mapping')
    samples = raw.get('samples')
    if not isinstance(samples, dict) or not samples:
        raise ValueError('missing phase-two sample-level supervision masks')
    files = list((root / 'images' / 'train').glob('*'))
    seen = {p.stem for p in files if p.is_file() and p.suffix.lower() in (
        '.jpg', '.jpeg', '.png', '.webp', '.bmp', '.tif', '.tiff')}
    if not seen or set(samples) != seen:
        raise ValueError('phase-two supervision masks differ from training images')
    image_stems = [p.stem for p in files if p.is_file() and p.suffix.lower() in (
        '.jpg', '.jpeg', '.png', '.webp', '.bmp', '.tif', '.tiff')]
    if len(image_stems) != len(seen):
        raise ValueError('duplicate training-image stems in phase-two dataset')
    labels = root / 'labels' / 'train'
    if ({p.stem for p in labels.glob('*.txt')} if labels.is_dir() else set()) != seen:
        raise ValueError('phase-two label files differ from training images')
    n = len(classes)
    for name, class_ids in samples.items():
        if (not isinstance(class_ids, list) or
                any(type(i) is not int or i < 0 or i >= n for i in class_ids) or
                class_ids != sorted(set(class_ids))):
            raise ValueError(f'invalid verified-negative class mask for sample {name}')
    raw['has_partial'] = any(len(ids) != n for ids in samples.values())
    if raw['has_partial'] and raw.get('partial_training_enabled') is not True:
        raise ValueError('partial training masks require explicit partial_training_enabled=true')
    roles = raw.get('sample_roles')
    if roles is not None:
        valid_roles = {'partial', 'synthetic_complete', 'real_complete', 'real_blank'}
        if (not isinstance(roles, dict) or set(roles) != seen
                or any(role not in valid_roles for role in roles.values())):
            raise ValueError('invalid phase-two sample_roles metadata')
    weights = raw.get('sample_weights')
    if weights is not None:
        if (not isinstance(weights, dict)
                or any(not isinstance(stem, str) or stem not in seen for stem in weights)
                or any(type(w) not in (int, float) or not math.isfinite(w)
                       or not 0.0 < float(w) <= 2.0 for w in weights.values())):
            raise ValueError('invalid phase-two sample_weights metadata')
    return raw


def uses_role_aware_loss(supervision: dict | None) -> bool:
    """Complete annotated datasets still need source-role weighting."""
    return supervision is not None and (supervision['has_partial']
                                        or supervision.get('sample_roles') is not None
                                        or supervision.get('sample_weights') is not None)


def build_masked_detection_trainer(
    data_yaml: Path,
    weights: Path | None = None,
    *,
    loss_cfg: dict | None = None,
):
    """Real YOLO26 trainer using global (checkpoint-picklable) masked model/loss.

    Preserves the verified backbone transfer hook when an SSL checkpoint is
    supplied. A custom trainer is necessary because the standard YOLO
    criterion cannot represent unknown-background labels.
    """
    from ultralytics import __version__ as ultralytics_version
    from ultralytics.models.yolo.detect import DetectionTrainer
    from ultralytics.utils import colorstr
    from ultralytics.utils.torch_utils import unwrap_model
    from .partial_yolo import PartialYOLODataset, PartialDetectionModel

    if ultralytics_version != '8.4.216':
        raise RuntimeError('partial-label YOLO loss requires tested ultralytics==8.4.216; '
                           f'installed {ultralytics_version}')
    supervision = read_supervision(data_yaml)
    if not uses_role_aware_loss(supervision):
        raise ValueError('masked trainer requires partial or role-aware supervision metadata')
    nc = len(supervision['class_ids'])
    if weights is not None:
        from .ssl_transfer import build_ssl_detection_trainer
        base = build_ssl_detection_trainer(weights)
    else:
        base = DetectionTrainer

    class PartialTrainer(base):
        def build_dataset(self, img_path, mode='train', batch=None):
            if mode != 'train':
                return super().build_dataset(img_path, mode, batch)
            cfg = self.args
            if cfg.mosaic or cfg.mixup or cfg.cutmix or cfg.copy_paste:
                raise ValueError('mosaic/mixup/cutmix/copy-paste unsupported with partial masks')
            if cfg.multi_scale:
                raise ValueError('multi_scale augmentation unsupported with partial masks')
            if cfg.single_cls or cfg.classes is not None or cfg.fraction != 1.0:
                raise ValueError('partial supervision requires unfiltered original classes/images')
            if int(self.data['nc']) != nc:
                raise ValueError('phase-two class count does not match model dataset')
            names = self.data['names']
            if isinstance(names, dict):
                names = [names[i] for i in range(nc)]
            if {name: i for i, name in enumerate(names)} != supervision['class_ids']:
                raise ValueError('phase-two class identities do not match YOLO data.yaml')
            stride = max(int(unwrap_model(self.model).stride.max()), 32)
            return PartialYOLODataset(
                img_path=img_path, imgsz=cfg.imgsz, batch_size=batch,
                augment=True, hyp=cfg, rect=cfg.rect, cache=cfg.cache or None,
                single_cls=False, stride=stride, pad=0.0,
                prefix=colorstr('train: '), task=cfg.task,
                classes=None, data=self.data, fraction=1.0,
                tile=cfg.tile, coverage=supervision['samples'],
                num_classes=nc,
                sample_roles=supervision.get('sample_roles'),
                sample_weights=supervision.get('sample_weights'),
            )

        def get_model(self, cfg=None, weights=None, verbose=True):
            model = super().get_model(cfg=cfg, weights=weights, verbose=verbose)
            if type(model).__name__ != 'DetectionModel':
                raise TypeError('unrecognized model type for phase-two partial supervision')
            if loss_cfg:
                model.phase2_loss_cfg = {k: (v if k == 'cls_normalization' else float(v))
                                for k, v in loss_cfg.items()}
            # Replace the method through a globally importable subclass.
            # Avoid setting a locally defined bound init_criterion function:
            # torch.save()/Ultralytics checkpoints must pickle this model.
            model.__class__ = PartialDetectionModel
            return model

    return PartialTrainer
