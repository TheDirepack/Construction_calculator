"""Shape-prior loss tests: rotation-independent soft aspect reward on
assigned-positive boxes (blueprint_symbols.partial_yolo.PartialDetectionLoss).

The human's words: "put a gradient to push the model to reward it for being
closer to the ideal aspect ratio for the device." A 2x2 troffer is square and
a 2x4 is twice as long, in whichever orientation the sheet draws it, so a box
and its 90-degree rotation must cost the same.
"""
from __future__ import annotations

import math

import pytest

TROFFER_2X4 = "luminaire.troffer_2x4"
REC_DUPLEX = "receptacle.duplex"


def _require_pinned_torch_ultralytics():
    torch = pytest.importorskip("torch")
    ultralytics = pytest.importorskip("ultralytics")
    if ultralytics.__version__ != "8.4.216":
        pytest.skip(f"Phase-2 training tests pinned to ultralytics==8.4.216 (found {ultralytics.__version__})")
    return torch, ultralytics


@pytest.mark.unit
def test_shape_prior_knob_defaults_to_inert() -> None:
    pytest.importorskip("torch")     # partial_yolo imports torch at module level
    from blueprint_symbols.partial_supervision import DEFAULT_PHASE2_LOSS_CFG
    from blueprint_symbols.partial_yolo import shape_prior_ideals

    assert DEFAULT_PHASE2_LOSS_CFG["shape_prior_weight"] == 0.0
    # No priors and no names: no class has a trusted ideal, so nothing is
    # ever penalised.
    assert shape_prior_ideals(None, 4, None) == [0.0] * 4
    assert shape_prior_ideals({0: TROFFER_2X4, 1: REC_DUPLEX}, 2, None) == [0.0, 0.0]
    # The human's fixed rules and learned means both resolve once priors are
    # configured; the duplex (no rule, no mean) stays unpenalised.
    assert shape_prior_ideals({0: TROFFER_2X4, 1: REC_DUPLEX}, 2,
                              {"fixed": {TROFFER_2X4: 2.0}, "learned": {}, "counts": {}}) == [2.0, 0.0]
    assert shape_prior_ideals({0: TROFFER_2X4, 1: REC_DUPLEX}, 2,
                              {"fixed": {}, "learned": {REC_DUPLEX: 0.8}, "counts": {}}) == [0.0, 0.8]


@pytest.mark.torch_cpu
def test_shape_prior_is_rotation_independent_and_positive_only() -> None:
    """The exact math, on hand-built tensors.

    * 2:1 on a 2.0 ideal -> exactly zero penalty;
    * 0.5:1 on the same ideal -> also exactly zero (90-degree rotation);
    * 1:1 on it -> penalised, with a nonzero gradient on the box entry;
    * a class with no ideal contributes nothing, penalty and gradient (a
      wildly stretched box on it must not move the value or the gradient).
    """
    torch, _ = _require_pinned_torch_ultralytics()
    from ultralytics.cfg import get_cfg
    from blueprint_symbols.partial_yolo import PartialDetectionLoss, PartialDetectionModel

    torch.manual_seed(0)
    model = PartialDetectionModel("yolo26n-p2.yaml", nc=2, verbose=False)
    model.args = get_cfg()
    model.names = {0: TROFFER_2X4, 1: REC_DUPLEX}
    model.phase2_loss_cfg = {"shape_prior_weight": 1.0}
    priors = {"fixed": {TROFFER_2X4: 2.0}, "learned": {}, "counts": {}}
    criterion = PartialDetectionLoss(model, shape_priors=priors)

    # One image, three anchors: anchor 0 is a troffer_2x4 positive, anchor 1 a
    # duplex positive (no trusted ideal), anchor 2 background.
    fg_mask = torch.tensor([[True, True, False]])
    target_scores = torch.zeros(1, 3, 2)
    target_scores[0, 0, 0] = 1.0
    target_scores[0, 1, 1] = 1.0
    target_scores_sum = target_scores.sum().clamp(min=1)
    gt_labels = torch.tensor([[[0.0], [1.0], [0.0]]])
    target_gt_idx = torch.tensor([[0, 1, 0]])
    batch = {"sample_role": torch.zeros(1, dtype=torch.long)}

    def run(boxes: list[tuple[float, float, float, float]]):
        pred_bboxes = torch.tensor([boxes], requires_grad=True)
        penalty = criterion._shape_prior_loss(
            batch, pred_bboxes, target_scores, fg_mask, gt_labels, target_gt_idx,
            target_scores_sum)
        assert penalty is not None and torch.isfinite(penalty).all()
        penalty.backward()
        return float(penalty.item()), pred_bboxes.grad

    # The duplex anchor (index 1) is stretched 100:1 with no ideal for its
    # class; the troffer anchor (index 0) carries the only expected penalty.
    def stretched_ideal_box(aspect: float) -> tuple[float, float, float, float]:
        return (0.0, 0.0, 20.0 * aspect, 20.0)

    for aspect in (2.0, 0.5):
        value, _ = run([stretched_ideal_box(aspect),
                        (0.0, 0.0, 100.0, 1.0),
                        (0.0, 0.0, 10.0, 10.0)])
        assert value == 0.0, f"aspect {aspect} matches the 2.0 ideal exactly in some rotation"

    square = (0.0, 0.0, 20.0, 20.0)
    value, grad = run([square, (0.0, 0.0, 100.0, 1.0), square])
    # a'=1 vs r'=2 on one positive of the two the term is normalised over.
    expected = math.log(0.5) ** 2 / float(target_scores_sum.item())
    assert value == pytest.approx(expected, rel=1e-6)
    # The box head is pushed: nonzero gradient on the penalised entry, and
    # exactly zero on the class without a trusted ideal.
    assert float(grad[0, 0].abs().sum()) > 0.0
    assert float(grad[0, 1].abs().sum()) == 0.0

    # Weight 0.0 and no usable priors leave the term absent entirely.
    model.phase2_loss_cfg = {"shape_prior_weight": 0.0}
    assert criterion._shape_prior_loss(batch, torch.zeros(1, 3, 4), target_scores,
                                       fg_mask, gt_labels, target_gt_idx,
                                       target_scores_sum) is None
    model.phase2_loss_cfg = {"shape_prior_weight": 1.0}
    blind = PartialDetectionLoss(model)
    assert blind._shape_prior_loss(batch, torch.zeros(1, 3, 4), target_scores,
                                   fg_mask, gt_labels, target_gt_idx,
                                   target_scores_sum) is None


@pytest.mark.torch_cpu
def test_shape_prior_inert_by_default_and_active_when_configured(monkeypatch, tmp_path) -> None:
    """End-to-end through PartialDetectionLoss.loss on a real YOLO26n-P2 batch.

    * no knob, knob 0.0 with priors, and knob 1.0 with no priors reproduce the
      previous loss bit-for-bit;
    * with knob 1.0 and priors the box loss grows, stays finite, and pushes a
      nonzero gradient into the box head.
    """
    torch, _ = _require_pinned_torch_ultralytics()
    import json
    from ultralytics.cfg import get_cfg
    from ultralytics.utils.loss import E2ELoss
    import blueprint_symbols.partial_yolo as partial_yolo
    from blueprint_symbols.partial_yolo import PartialDetectionLoss, PartialDetectionModel

    # Never read a real priors file from the environment: unset it and reset
    # the loader cache for the "no priors" arm.
    monkeypatch.delenv("BPS_SHAPE_PRIORS", raising=False)
    monkeypatch.setattr(partial_yolo, "_env_priors_cache", None)
    monkeypatch.setattr(partial_yolo, "_env_priors_loaded", False)

    def build_model():
        torch.manual_seed(0)
        model = PartialDetectionModel("yolo26n-p2.yaml", nc=2, verbose=False)
        model.args = get_cfg()
        model.names = {0: TROFFER_2X4, 1: REC_DUPLEX}
        return model

    img = torch.full((2, 3, 128, 128), 250.0 / 255.0)
    batch = {
        "img": img,
        "batch_idx": torch.tensor([0.0, 0.0]),
        "cls": torch.tensor([[0.0], [1.0]]),
        # A 2x4 and a duplex, both drawn square (off-shape for the 2x4).
        "bboxes": torch.tensor([[0.5, 0.5, 24.0 / 128.0, 24.0 / 128.0],
                                [0.5, 0.5, 24.0 / 128.0, 24.0 / 128.0]]),
        "verified_class_mask": torch.ones((2, 2), dtype=torch.bool),
        "sample_role": torch.tensor([1, 3], dtype=torch.long),  # synthetic, blank
        "sample_weight": torch.ones(2),
    }

    model = build_model()
    priors = {"fixed": {TROFFER_2X4: 2.0}, "learned": {}, "counts": {}}

    def branch_loss(loss_cfg, priors_arg=None):
        model.phase2_loss_cfg = loss_cfg
        criterion = PartialDetectionLoss(model, shape_priors=priors_arg)
        model.train()
        preds = model(img)
        loss, items = criterion.loss(preds["one2many"], batch)
        return loss, items

    plain, _ = branch_loss({})
    zero_weight, _ = branch_loss({"shape_prior_weight": 0.0}, priors)
    weight_no_priors, _ = branch_loss({"shape_prior_weight": 1.0})
    assert torch.equal(plain, zero_weight), "knob 0.0 must reproduce the previous loss exactly"
    assert torch.equal(plain, weight_no_priors), "no priors must reproduce the previous loss exactly"

    shaped, items = branch_loss({"shape_prior_weight": 1.0}, priors)
    assert torch.isfinite(shaped).all()
    assert float(shaped.sum().detach()) > float(plain.sum().detach()), "the shape prior must add box-loss mass"
    assert float(items["box_loss"]) > 0.0

    # The gradient must reach the box head through the real graph.
    model.zero_grad(set_to_none=True)
    model.train()
    preds = model(img)
    model.phase2_loss_cfg = {"shape_prior_weight": 1.0}
    criterion = PartialDetectionLoss(model, shape_priors=priors)
    loss, _ = criterion.loss(preds["one2many"], batch)
    loss.sum().backward()
    box_head = model.model[-1].cv2
    grads = [p.grad for module in box_head for p in module.parameters() if p.grad is not None]
    assert grads, "no gradient reached the box head"
    assert any(float(g.abs().sum()) > 0.0 for g in grads), "box head received no gradient"