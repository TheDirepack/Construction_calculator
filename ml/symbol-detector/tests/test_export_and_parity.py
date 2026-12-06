"""ONNX export, promotion metadata, dynamic-batch, and full-page parity tests.

The contract under test is the one this architecture actually trains,
evaluates and deploys with (``yolo26n-p2.yaml`` with the ordinary one-to-many
head; Ultralytics only selects the NMS-free one-to-one head when a caller
explicitly asks for it, which no code path here does): ``output0`` is
``(batch, 4 + nc, num_anchors)`` with decoded pixel ``xywh`` and per-anchor
sigmoid class probabilities, NMS in post-processing.
"""
from __future__ import annotations

import copy
import json
from pathlib import Path

import cv2
import numpy as np
import pytest

from blueprint_symbols import real_page_eval
from blueprint_symbols.page_detector import LocalPageDetector, decode_onnx_tile_outputs
from scripts_export_onnx_detector import (
    LAYOUT_END2END,
    LAYOUT_XYWH_CLS_PROBS,
    PARITY_LIMITS,
    export_onnx_detector,
    real_eval_metadata,
    validate_promotion_metadata,
)

TEST_NAMES = {
    0: "receptacle.duplex",
    1: "switch.single_pole",
    2: "luminaire.recessed_downlight",
}
NUM_CLASSES = len(TEST_NAMES)
# Deterministic head layout for the synthetic checkpoint, so a detection above
# 0.05 is meaningful instead of a coin flip on random weights (an untrained
# head scores every anchor at ~1e-4). The box head predicts left/top/right/
# bottom offsets in GRID units (``dist2bbox`` then x stride): a bias of 6
# yields 12-grid-unit boxes, so every anchor pair at the default NMS IoU of
# 0.70 is either clearly suppressed (0.72) or clearly kept (0.55) and no pair
# sits on the boundary where a 1e-8 runtime difference could flip which of
# two neighbouring anchors survives.
# Class bias: class 0 at 0.881, the others at 0.0025.
BOX_BIAS = 6.0
CLS_BIAS_HIGH = -2.0         # logit below the 0.05 floor on its own (0.12)
CLS_BIAS_LOW = -6.0          # sigmoid -> 0.0025
# Logit the class-0 head reaches on the anchor of the strongest hidden
# response, i.e. the class fires only where that feature channel responds.
CLS_PEAK_LOGIT = 4.0         # sigmoid -> 0.982
# Standard deviation of the class-0 logit across anchors of one level.
# Without it every anchor is scored by its bias alone, tied to ~1e-7, and a
# 1e-7 FP difference between two FP32 runtimes reorders NMS - the fixture would
# then be testing FP noise, not the export. Scaling to a standard deviation
# (not a mean magnitude, which has heavy tails and saturates the sigmoid)
# keeps every anchor between ~0.1 and ~0.98, above the detection floor and
# nowhere near saturation.
CLS_SCORE_SPREAD = 0.5


def _make_blueprint_tile(size: int, seed: int) -> np.ndarray:
    """Create a deterministic non-blank BGR tile with grid lines and symbols."""
    rng = np.random.default_rng(seed)
    img = np.full((size, size, 3), 248, dtype=np.uint8)
    step = max(16, size // 4)
    for pos in range(step // 2, size, step):
        cv2.line(img, (pos, 4), (pos, size - 4), (30, 30, 30), 2)
        cv2.line(img, (4, pos), (size - 4, pos), (30, 30, 30), 2)
    for _ in range(3):
        cx = int(rng.integers(18, size - 18))
        cy = int(rng.integers(18, size - 18))
        cv2.circle(img, (cx, cy), int(rng.integers(6, 12)), (0, 0, 0), 2)
    x0 = int(rng.integers(8, max(9, size // 2)))
    y0 = int(rng.integers(8, max(9, size // 2)))
    cv2.rectangle(img, (x0, y0), (x0 + 20, y0 + 20), (15, 15, 15), 2)
    return img


def _make_nonblank_page(size: int = 256) -> np.ndarray:
    """Create a 256x256 synthetic page where every 128x128 tile has ink (<250)."""
    img = np.full((size, size, 3), 248, dtype=np.uint8)
    for pos in range(24, size, 32):
        cv2.line(img, (pos, 4), (pos, size - 4), (25, 25, 25), 2)
        cv2.line(img, (4, pos), (size - 4, pos), (25, 25, 25), 2)
    for cy in (48, 128, 208):
        for cx in (48, 128, 208):
            cv2.circle(img, (cx, cy), 10, (0, 0, 0), 2)
            cv2.rectangle(img, (cx - 14, cy - 14), (cx + 14, cy + 14), (40, 40, 40), 1)
    return img


def _eligible_real_eval() -> dict:
    return {
        "epoch": 5,
        "real_score": 0.75,
        "blank_pages": 2,
        "complete_pages": 2,
        "metrics_scope": "selection only",
        "page_pool": "real_holdout",
        "val_test_independent": True,
        "eligible": True,
        "selection_tier": 2,
        "selection_note": None,
        "margin": 0.05,
        "min_recall": 0.05,
        "blank_max_conf": 0.22,
        "blank_margin_gap": 0.23,
        "margin_ok": True,
        "chosen_threshold": {
            "threshold": 0.45,
            "fp_score": 0.75,
            "blank_fp": 0,
            "labelled_fp": 0,
            "found": 8,
            "gt_total": 10,
        },
        "recommended_confidence": 0.45,
        "recommended_class_base_confidence": 0.45,
        "recommended_class_confidence": {"receptacle.duplex": 0.45},
        "selection": {
            "role": "selection",
            "used_for_selection": True,
            "evaluated": True,
            "documents": 2,
            "blank_pages": 2,
            "complete_pages": 2,
            "truth_symbols": 10,
        },
        "test": {
            "role": "test",
            "used_for_selection": False,
            "evaluated": True,
            "documents": 2,
            "blank_pages": 2,
            "complete_pages": 2,
            "truth_symbols": 10,
        },
        "cross_document": {
            "role": "cross_document",
            "used_for_selection": False,
            "evaluated": True,
            "documents": 2,
            "blank_pages": 2,
            "complete_pages": 2,
            "truth_symbols": 12,
        },
    }


def _set_detecting_head(model, imgsz: int = 128) -> None:
    """Give the one-to-many head a deterministic, non-degenerate response.

    A freshly built head scores every anchor at ~1e-4 (so nothing survives
    0.05) and its previous fixture pushed the bias of the *one-to-one* head,
    a branch this deployment path never runs. Here the one-to-many heads get:

    * a box bias of ``BOX_BIAS`` on every corner (12 grid units, so 48 px at
      stride 4 through 384 px at stride 32);
    * a class bias of ``CLS_BIAS_HIGH`` on class 0 and ``CLS_BIAS_LOW`` on the
      rest, so exactly one class fires;
    * the class-0 row of the final conv rescaled per level so the logit
      varies across anchors by ``CLS_SCORE_SPREAD``, breaking the tie that
      would otherwise let 1e-7 FP noise reorder NMS.
    """
    detect = model.model[-1]
    torch = pytest.importorskip("torch")
    with torch.no_grad():
        for box_head in detect.cv2:
            box_head[-1].bias[:] = BOX_BIAS
        for cls_head in detect.cv3:
            cls_head[-1].bias[:] = CLS_BIAS_LOW
            cls_head[-1].bias[0] = CLS_BIAS_HIGH
        model.eval()
        feats: dict[str, object] = {}

        def _capture(_module, args):
            feats["x"] = args[0]

        handle = detect.register_forward_pre_hook(_capture)
        try:
            # A real (synthetic) tile, not a zero tensor: BatchNorm makes an
            # all-zero image produce all-zero activations, so the probe would
            # measure zeros and leave every anchor tied.
            probe = _make_blueprint_tile(imgsz, seed=7)
            probe_np = np.ascontiguousarray(
                probe[:, :, ::-1].astype(np.float32).transpose(2, 0, 1)[None] / 255.0,
                dtype=np.float32,
            )
            with torch.inference_mode():
                model(torch.from_numpy(probe_np))
        finally:
            handle.remove()
        tap_feats = list(feats["x"])
        for i, cls_head in enumerate(detect.cv3):
            hidden = cls_head[1](cls_head[0](tap_feats[i]))
            proj = (cls_head[-1].weight[0:1] * hidden).sum(dim=1)
            spread = float(proj.std())
            if spread > 0:
                cls_head[-1].weight[0:1] *= CLS_SCORE_SPREAD / spread


def _build_synthetic_best_real_checkpoint(tmp_path: Path) -> Path:
    """A deterministic Phase-2 checkpoint that really detects its symbols."""
    torch = pytest.importorskip("torch")
    pytest.importorskip("ultralytics")
    from blueprint_symbols.partial_yolo import PartialDetectionModel

    torch.manual_seed(2026)
    model = PartialDetectionModel("yolo26n-p2.yaml", nc=NUM_CLASSES, verbose=False)
    model.names = dict(TEST_NAMES)
    assert getattr(model.model[-1], "one2one_cv2", None) is not None, "expected the dual-head layout"
    _set_detecting_head(model)
    ckpt_model = copy.deepcopy(model).eval().cpu()
    if hasattr(ckpt_model, "criterion"):
        ckpt_model.criterion = None
    ckpt_path = tmp_path / "best_real.pt"
    torch.save(
        {
            "epoch": 4,
            "best_fitness": 0.75,
            "model": ckpt_model,
            "ema": None,
            "updates": None,
            "optimizer": None,
            "train_args": {"model": "yolo26n-p2.yaml", "pretrained": False},
            "real_eval": _eligible_real_eval(),
        },
        ckpt_path,
    )
    _assert_fixture_detects(ckpt_path)
    return ckpt_path


def _assert_fixture_detects(ckpt_path: Path) -> None:
    """Guard against a vacuous fixture: it must really detect above 0.05."""
    torch = pytest.importorskip("torch")
    model = _load_fused_fp32_pt_model(ckpt_path)
    page = _make_nonblank_page(256)
    tile = page[:128, :128]
    arr = np.ascontiguousarray(
        tile[:, :, ::-1].astype(np.float32).transpose(2, 0, 1)[None] / 255.0,
        dtype=np.float32,
    )
    with torch.no_grad():
        raw = model(torch.from_numpy(arr))
    pred = (raw[0] if isinstance(raw, (tuple, list)) else raw).cpu().numpy()
    assert pred.shape[1] == 4 + NUM_CLASSES
    dets = decode_onnx_tile_outputs(pred[0], confidence=0.05,
                                    output_layout=LAYOUT_XYWH_CLS_PROBS)
    assert len(dets) >= 5, f"fixture must detect its symbols, got {len(dets)}"
    assert len(dets) < 300, "fixture must not flood NMS (max_det would truncate)"
    for box, cls_id, score in dets:
        assert np.isfinite(box).all()
        # A 48 px half-box around edge anchors reaches a little past the tile.
        assert -192.0 <= box[0] < box[2] <= 320.0, box
        assert -192.0 <= box[1] < box[3] <= 320.0, box
        assert box[2] - box[0] > 0.0 and box[3] - box[1] > 0.0, box
        assert cls_id == 0, dets[:3]
        assert score > 0.05
    # The class score must actually vary across anchors, otherwise NMS order
    # is decided by 1e-7 FP noise rather than by signal.
    scores = sorted({round(score, 4) for _, _, score in dets})
    assert len(scores) >= 3, f"fixture scores are degenerate: {scores[:5]}"


def _best_matching(
    onnx_dets: list[dict],
    pt_dets: list[dict],
    *,
    box_tol: float,
    score_tol: float,
) -> list[tuple[int, int, float, float]]:
    """Maximum matching between the two detection lists (class, box, score).

    Returns ``(onnx_index, pt_index, box_gap_px, score_gap)`` for the matched
    pairs of a maximum bipartite matching, which may be partial when a
    detection has no counterpart within tolerance. A maximum (not greedy)
    matching is required because a synthetic fixture stacks several near-equal
    detections in one neighbourhood: a greedy pass pairs the wrong two and
    reports a spurious difference.
    """
    adjacency: list[list[int]] = []
    for det in onnx_dets:
        box = np.asarray(det["bbox_xyxy"], dtype=np.float64)
        row: list[int] = []
        for j, other in enumerate(pt_dets):
            if other["symbol_family"] != det["symbol_family"]:
                continue
            gap = float(np.abs(
                np.asarray(other["bbox_xyxy"], dtype=np.float64) - box).max())
            if gap <= box_tol and abs(
                    float(other["confidence"]) - float(det["confidence"])) <= score_tol:
                row.append(j)
        adjacency.append(row)

    matched_to: list[int] = [-1] * len(pt_dets)

    def augment(i: int, seen: list[bool]) -> bool:
        for j in adjacency[i]:
            if seen[j]:
                continue
            seen[j] = True
            if matched_to[j] == -1 or augment(matched_to[j], seen):
                matched_to[j] = i
                return True
        return False

    for i in range(len(onnx_dets)):
        augment(i, [False] * len(pt_dets))

    pairs: list[tuple[int, int, float, float]] = []
    for j, i in enumerate(matched_to):
        if i < 0:
            continue
        gap = float(np.abs(
            np.asarray(pt_dets[j]["bbox_xyxy"], dtype=np.float64)
            - np.asarray(onnx_dets[i]["bbox_xyxy"], dtype=np.float64)).max())
        pairs.append((i, j, gap,
                      abs(float(pt_dets[j]["confidence"])
                          - float(onnx_dets[i]["confidence"]))))
    return pairs


def _assert_page_parity(
    onnx_dets: list[dict],
    pt_dets: list[dict],
    *,
    score_tol: float = PARITY_LIMITS["decoded_score"],
    box_tol: float = 16.0,
    strict_fraction: float = 0.90,
    strict_tol: float = PARITY_LIMITS["decoded_box_px"],
) -> None:
    """Full-page agreement of the ONNX and PyTorch deployment paths.

    Both paths tile, decode and fuse the same page, but with different FP32
    runtimes at different batch sizes. Weighted box fusion averages cluster
    members, so a cluster that absorbs one more (or fewer) near-tied member than
    the other runtime lands a few pixels away - that is the ``box_tol`` slack.
    ``strict_fraction`` of the matched detections must still land within
    ``strict_tol``: a wrong layout, tile plan or fusion path moves *every* box,
    which this catches, and an ONNX/PyTorch difference beyond fp32 noise moves
    all of them far outside ``box_tol``.
    """
    assert len(onnx_dets) > 0
    assert len(onnx_dets) == len(pt_dets), (
        f"detection count differs: onnx={len(onnx_dets)} pytorch={len(pt_dets)}"
    )
    pairs = _best_matching(onnx_dets, pt_dets,
                           box_tol=strict_tol, score_tol=score_tol)
    close = len(pairs)
    assert close >= strict_fraction * len(onnx_dets), (
        f"only {close}/{len(onnx_dets)} detections agree within {strict_tol} px "
        f"and {score_tol} confidence; the two deployment paths are not decoding "
        "the same tiles"
    )
    # Everything else must still be the same detection in the same
    # neighbourhood: weighted fusion can shift a cluster by a few pixels - and
    # change its fused score - when a near-tied member joins or leaves, but it
    # cannot move it across the page or change its class.
    for det in onnx_dets:
        box = np.asarray(det["bbox_xyxy"], dtype=np.float64)
        assert any(
            o["symbol_family"] == det["symbol_family"]
            and float(np.abs(np.asarray(o["bbox_xyxy"], dtype=np.float64) - box).max()) <= box_tol
            for o in pt_dets
        ), (
            f"onnx {det['symbol_family']} at {det['bbox_xyxy']} conf "
            f"{det['confidence']} has no pytorch detection within {box_tol} px"
        )
    for det in pt_dets:
        box = np.asarray(det["bbox_xyxy"], dtype=np.float64)
        assert any(
            o["symbol_family"] == det["symbol_family"]
            and float(np.abs(np.asarray(o["bbox_xyxy"], dtype=np.float64) - box).max()) <= box_tol
            for o in onnx_dets
        ), (
            f"pytorch {det['symbol_family']} at {det['bbox_xyxy']} conf "
            f"{det['confidence']} has no onnx detection within {box_tol} px"
        )


def _load_fused_fp32_pt_model(ckpt_path: Path):
    from ultralytics import YOLO

    pt_model = YOLO(str(ckpt_path)).model.float().eval().cpu()
    pt_model.fuse()
    pt_model.model[-1].export = True
    return pt_model


def _assert_batch_parity(pt_out: np.ndarray, ort_out: np.ndarray, batch_size: int,
                         *, layout: str = LAYOUT_XYWH_CLS_PROBS) -> None:
    """Numerical parity of a raw-layout export: pixel xywh rows plus sigmoid probs.

    Rows 0:4 are pixel coordinates (so the tolerance is scale-aware) and rows
    4: are probabilities. Above tolerance the decoded detections must still
    agree box-for-box, which is what deployment depends on.
    """
    assert pt_out.shape == ort_out.shape
    assert ort_out.ndim == 3 and ort_out.shape[0] == batch_size
    assert ort_out.shape[1] == 4 + NUM_CLASSES if layout == LAYOUT_XYWH_CLS_PROBS else True
    assert ort_out.shape[2] > 0
    assert np.isfinite(ort_out).all(), "ONNX output contains non-finite values"
    diff = np.abs(pt_out.astype(np.float64) - ort_out.astype(np.float64))
    box_ratio = (diff[:, :4] / (PARITY_LIMITS["box_atol_px"]
                                + PARITY_LIMITS["box_rtol"]
                                * np.maximum(np.abs(pt_out[:, :4]), 1e-9))).max()
    cls_ratio = float((diff[:, 4:] / max(PARITY_LIMITS["cls_atol"], 1e-12)).max())
    if box_ratio < PARITY_LIMITS["max_ratio"] and cls_ratio < PARITY_LIMITS["max_ratio"]:
        return
    assert min(box_ratio, cls_ratio) < PARITY_LIMITS["max_ratio"], (
        f"ONNX/PyTorch batch diff too large: box ratio {box_ratio:.4g}, "
        f"cls ratio {cls_ratio:.4g}"
    )
    for b in range(batch_size):
        pt_dets = decode_onnx_tile_outputs(
            pt_out[b], confidence=0.05, output_layout=layout
        )
        ort_dets = decode_onnx_tile_outputs(
            ort_out[b], confidence=0.05, output_layout=layout
        )
        assert len(pt_dets) == len(ort_dets)
        for (p_box, p_cls, p_score), (o_box, o_cls, o_score) in zip(pt_dets, ort_dets):
            assert p_cls == o_cls
            assert np.allclose(p_box, o_box, atol=PARITY_LIMITS["decoded_box_px"])
            assert np.isclose(p_score, o_score, atol=PARITY_LIMITS["decoded_score"])


@pytest.mark.onnx
def test_export_onnx_detector_dynamic_batch_and_sidecar(tmp_path: Path) -> None:
    torch = pytest.importorskip("torch")
    pytest.importorskip("ultralytics")
    pytest.importorskip("onnx")
    ort = pytest.importorskip("onnxruntime")

    ckpt_path = _build_synthetic_best_real_checkpoint(tmp_path)
    verify_img = tmp_path / "verify_tile.png"
    tiles = [_make_blueprint_tile(128, seed=100 + i) for i in range(4)]
    assert cv2.imwrite(str(verify_img), tiles[0])

    onnx_path = tmp_path / "detector.onnx"
    report = export_onnx_detector(
        ckpt_path,
        output=onnx_path,
        imgsz=128,
        verify_image=verify_img,
    )
    meta_path = Path(f"{onnx_path}.json")
    assert onnx_path.is_file()
    assert meta_path.is_file()

    meta = json.loads(meta_path.read_text(encoding="utf-8"))
    # The architecture this project deploys: one-to-many head, decoded pixel
    # xywh + per-anchor sigmoid probabilities, NMS in post-processing.
    assert meta["output_layout"] == LAYOUT_XYWH_CLS_PROBS != LAYOUT_END2END
    assert meta["end2end"] is False
    assert report["output_layout"] == LAYOUT_XYWH_CLS_PROBS
    assert report["end2end"] is False
    assert meta["imgsz"] == 128
    assert meta["classes"] == NUM_CLASSES
    assert meta["stride"] == [4, 8, 16, 32]
    assert meta["output_shape"][0] == 1
    assert meta["output_shape"][1] == 4 + NUM_CLASSES
    assert meta["num_anchors"] == meta["output_shape"][2] > 0
    assert meta["names"] == {str(k): v for k, v in TEST_NAMES.items()}
    assert isinstance(meta["source_pt_sha256"], str) and len(meta["source_pt_sha256"]) == 64
    assert isinstance(meta["onnx_sha256"], str) and len(meta["onnx_sha256"]) == 64
    assert meta["recommended_confidence"] == pytest.approx(0.45)
    # The export is only promotable if it was verified at a batch above 1 with
    # scale-aware, decode-equivalent parity.
    assert meta["parity_batches"] == [1, 2, 4]
    assert any(b > 1 for b in meta["parity_batches"])
    assert meta["parity_detections_match"] is True
    assert meta["parity_probe_detections"] > 0
    assert meta["parity_box_max_abs_diff"] <= meta["parity_tolerance"]["box_atol_px"]
    assert meta["parity_cls_max_abs_diff"] <= meta["parity_tolerance"]["cls_atol"]
    validate_promotion_metadata(meta)

    sess = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"])
    pt_model = _load_fused_fp32_pt_model(ckpt_path)
    input_name = sess.get_inputs()[0].name
    output_name = sess.get_outputs()[0].name

    single_ort_outputs: list[np.ndarray] = []
    for tile in tiles:
        arr = np.ascontiguousarray(
            tile[:, :, ::-1].astype(np.float32).transpose(2, 0, 1)[None] / 255.0,
            dtype=np.float32,
        )
        single_ort_outputs.append(sess.run([output_name], {input_name: arr})[0][0])
        dets = decode_onnx_tile_outputs(single_ort_outputs[-1], confidence=0.05,
                                        output_layout=LAYOUT_XYWH_CLS_PROBS)
        assert dets, "the fixture detector must fire on a real page tile"
        assert all(box[2] - box[0] > 0 and box[3] - box[1] > 0 for box, _, _ in dets)

    for batch_size in (1, 2, 4):
        batch_np = np.ascontiguousarray(
            np.stack(
                [
                    t[:, :, ::-1].astype(np.float32).transpose(2, 0, 1) / 255.0
                    for t in tiles[:batch_size]
                ],
                axis=0,
            ),
            dtype=np.float32,
        )
        with torch.no_grad():
            pt_raw = pt_model(torch.from_numpy(batch_np))
            pt_out = (pt_raw[0] if isinstance(pt_raw, (tuple, list)) else pt_raw).cpu().numpy()
        ort_out = sess.run([output_name], {input_name: batch_np})[0]
        _assert_batch_parity(pt_out, ort_out, batch_size)
        for i in range(batch_size):
            # Each batched image must equal the same image run alone.
            assert np.allclose(ort_out[i], single_ort_outputs[i],
                               atol=PARITY_LIMITS["box_atol_px"] * 10)
        if batch_size >= 2:
            # ... and distinct images must stay distinct inside the batch.
            for i in range(1, batch_size):
                assert not np.allclose(ort_out[i], ort_out[0], atol=1e-3)


@pytest.mark.onnx
def test_onnx_and_pytorch_full_page_detector_parity(tmp_path: Path) -> None:
    torch = pytest.importorskip("torch")
    pytest.importorskip("ultralytics")
    pytest.importorskip("onnx")
    pytest.importorskip("onnxruntime")

    ckpt_path = _build_synthetic_best_real_checkpoint(tmp_path)
    page_bgr = _make_nonblank_page(256)
    verify_img = tmp_path / "verify_tile.png"
    assert cv2.imwrite(str(verify_img), page_bgr[:128, :128])

    onnx_path = tmp_path / "detector.onnx"
    report = export_onnx_detector(
        ckpt_path,
        output=onnx_path,
        imgsz=128,
        verify_image=verify_img,
    )
    assert report["output_layout"] == LAYOUT_XYWH_CLS_PROBS

    detector = LocalPageDetector(onnx_path)
    assert detector.output_layout == LAYOUT_XYWH_CLS_PROBS
    pt_model = _load_fused_fp32_pt_model(ckpt_path)

    onnx_dets, info = detector.detect_page(page_bgr, confidence=0.05, overlap=32)
    pt_dets, n_tiles_pt = real_page_eval.predict_full_page_torch(
        pt_model,
        page_bgr,
        names=dict(TEST_NAMES),
        imgsz=128,
        overlap=32,
        confidence=0.05,
        batch_size=2,
        device=torch.device("cpu"),
        max_raw=None,
    )

    assert info["skipped_blank_tiles"] == 0
    assert info["tiles"] == info["evaluated_tiles"] == n_tiles_pt
    assert info["raw_detections"] > 0
    # At the fixture's detection floor, weighted-fusion cluster membership is
    # genuinely FP32-sensitive: the same page can fuse into a 0.53-scoring
    # cluster on one runtime and a 0.30-scoring one on the other when a
    # near-tied anchor joins or leaves. Scores may therefore differ by a few
    # 1e-3 here (5e-3 slack) while counts, classes and boxes must still line up.
    _assert_page_parity(
        onnx_dets,
        pt_dets,
        score_tol=5e-3,
        box_tol=16.0,
        strict_fraction=0.85,
    )

    # Well above the fixture's detection floor, where weighted-fusion cluster
    # membership is no longer decided by near-tied anchors, the two deployment
    # paths must agree box-for-box - not merely in count and class.
    strict_onnx, strict_info = detector.detect_page(page_bgr, confidence=0.45, overlap=32)
    strict_pt, _ = real_page_eval.predict_full_page_torch(
        pt_model,
        page_bgr,
        names=dict(TEST_NAMES),
        imgsz=128,
        overlap=32,
        confidence=0.45,
        batch_size=2,
        device=torch.device("cpu"),
        max_raw=None,
    )
    assert strict_info["tiles"] == n_tiles_pt
    _assert_page_parity(
        strict_onnx,
        strict_pt,
        box_tol=PARITY_LIMITS["decoded_box_px"],
        strict_fraction=1.0,
    )


@pytest.mark.onnx
def test_validate_promotion_metadata_guards() -> None:
    base_meta = real_eval_metadata(_eligible_real_eval())
    validate_promotion_metadata(base_meta)

    ineligible = copy.deepcopy(_eligible_real_eval())
    ineligible["eligible"] = False
    ineligible_meta = real_eval_metadata(ineligible)
    assert ineligible_meta["recommended_confidence"] is None
    with pytest.raises(ValueError, match="eligible"):
        validate_promotion_metadata(ineligible_meta)

    not_indep = copy.deepcopy(base_meta)
    not_indep["real_eval_summary"]["val_test_independent"] = False
    with pytest.raises(ValueError, match="independent"):
        validate_promotion_metadata(not_indep)

    bad_pool = copy.deepcopy(base_meta)
    bad_pool["real_eval_summary"]["page_pool"] = "training_pages_fallback"
    with pytest.raises(ValueError, match="held-out"):
        validate_promotion_metadata(bad_pool)

    for bad_conf in (None, 0.05, 1.0, True):
        missing_conf = copy.deepcopy(base_meta)
        missing_conf["recommended_confidence"] = bad_conf
        with pytest.raises(ValueError, match="eligible"):
            validate_promotion_metadata(missing_conf)

    test_not_eval = copy.deepcopy(base_meta)
    test_not_eval["real_eval_summary"]["test"]["evaluated"] = False
    with pytest.raises(ValueError, match="positive real test"):
        validate_promotion_metadata(test_not_eval)

    zero_cross = copy.deepcopy(base_meta)
    zero_cross["real_eval_summary"]["cross_document"]["truth_symbols"] = 0
    with pytest.raises(ValueError, match="positive real cross_document"):
        validate_promotion_metadata(zero_cross)


@pytest.mark.onnx
def test_export_contract_gates_promotion(tmp_path: Path) -> None:
    """The export sidecar must be an honest, batch-verified raw-head export."""
    torch = pytest.importorskip("torch")
    pytest.importorskip("ultralytics")
    pytest.importorskip("onnx")
    pytest.importorskip("onnxruntime")

    ckpt_path = _build_synthetic_best_real_checkpoint(tmp_path)
    verify_img = tmp_path / "verify_tile.png"
    assert cv2.imwrite(str(verify_img), _make_blueprint_tile(128, seed=7))

    onnx_path = tmp_path / "detector.onnx"
    export_onnx_detector(ckpt_path, output=onnx_path, imgsz=128,
                         verify_image=verify_img)
    meta = json.loads(Path(f"{onnx_path}.json").read_text(encoding="utf-8"))
    validate_promotion_metadata(meta)

    untested_batch = copy.deepcopy(meta)
    untested_batch["parity_batches"] = [1]
    with pytest.raises(ValueError, match="above 1"):
        validate_promotion_metadata(untested_batch)

    broken_parity = copy.deepcopy(meta)
    broken_parity["parity_detections_match"] = False
    with pytest.raises(ValueError, match="different detections"):
        validate_promotion_metadata(broken_parity)

    wide_box_parity = copy.deepcopy(meta)
    wide_box_parity["parity_box_max_abs_diff"] = 64.0
    with pytest.raises(ValueError, match="box parity"):
        validate_promotion_metadata(wide_box_parity)

    wide_cls_parity = copy.deepcopy(meta)
    wide_cls_parity["parity_cls_max_abs_diff"] = 0.75
    with pytest.raises(ValueError, match="class-probability parity"):
        validate_promotion_metadata(wide_cls_parity)

    # An NMS-free layout this project never trains, evaluated or deployed must
    # not be promotable even with perfect numbers.
    end2end = copy.deepcopy(meta)
    end2end["end2end"] = True
    end2end["output_layout"] = LAYOUT_END2END
    with pytest.raises(ValueError, match="two-many|one-to-many"):
        validate_promotion_metadata(end2end)

    inconsistent = copy.deepcopy(meta)
    inconsistent["output_layout"] = LAYOUT_END2END
    with pytest.raises(ValueError, match="inconsistent"):
        validate_promotion_metadata(inconsistent)

    unknown_layout = copy.deepcopy(meta)
    unknown_layout["output_layout"] = "something_else"
    with pytest.raises(ValueError, match="unknown output_layout"):
        validate_promotion_metadata(unknown_layout)
