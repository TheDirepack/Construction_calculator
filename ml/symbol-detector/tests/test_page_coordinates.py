"""Labels are positioned relative to the page, not to one render's pixels.

A page saved at one DPI must open at another DPI with every box, anchor and
snap vector in the same place on the drawing; x and y scale independently.
"""
from __future__ import annotations

import json
from pathlib import Path

import pytest

from annotator import coordinates, document_labels

fitz = pytest.importorskip("fitz")


def _item(**extra) -> dict:
    item = {
        "instance_id": "b1",
        "symbol_family": "receptacle",
        "symbol_variant": "duplex",
        "bbox_xyxy": [100.0, 50.0, 140.0, 90.0],
        "verified_ground_truth": True,
        "review_status": "accepted",
        "review_source": "human",
    }
    item.update(extra)
    return item


def test_box_norm_round_trips_at_any_scale():
    norm = coordinates.box_to_norm([100.0, 50.0, 140.0, 90.0], 400, 300)
    assert norm == [0.25, pytest.approx(50 / 300, abs=1e-6), 0.35, 0.3]
    assert coordinates.box_from_norm(norm, 400, 300) == [100.0, 50.0, 140.0, 90.0]
    # Same fractions, twice the raster: exactly twice the pixels.
    assert coordinates.box_from_norm(norm, 800, 600) == [200.0, 100.0, 280.0, 180.0]


def test_page_relative_document_attaches_fractions_to_every_box():
    page = {
        "image_width": 400, "image_height": 300,
        "instances": [_item()],
        "rejected_proposals": [dict(_item(instance_id="r1"), review_status="rejected")],
    }
    coordinates.with_page_relative_document(page)
    assert page["instances"][0]["bbox_norm"] == [0.25, pytest.approx(50 / 300, abs=1e-6), 0.35, 0.3]
    assert page["rejected_proposals"][0]["bbox_norm"] is not None
    # The pixel box is what the annotator edits; it is not rewritten here.
    assert page["instances"][0]["bbox_xyxy"] == [100.0, 50.0, 140.0, 90.0]


def test_rescale_scales_x_and_y_independently():
    page = {
        "image_width": 400, "image_height": 300,
        "instances": [_item(anchors={"a": {"xy": [100.0, 50.0], "visible": True}},
                            snap_vector={"origin": [100.0, 50.0], "direction": [1.0, 0.0]})],
        "rejected_proposals": [],
    }
    out = coordinates.rescale_document(page, 800, 600)
    item = out["instances"][0]
    assert out["image_width"] == 800 and out["image_height"] == 600
    assert item["bbox_xyxy"] == [200.0, 100.0, 280.0, 180.0]
    assert item["anchors"]["a"]["xy"] == [200.0, 100.0]
    assert item["snap_vector"]["origin"] == [200.0, 100.0]
    assert item["bbox_norm"] == [0.25, pytest.approx(50 / 300, abs=1e-6), 0.35, 0.3]

    wide = coordinates.rescale_document(page, 400, 150)      # horizontal unchanged, vertical halved
    box = wide["instances"][0]["bbox_xyxy"]
    assert box == [100.0, 25.0, 140.0, 45.0]


def test_rotated_box_keeps_its_angle_under_uniform_scale_and_flattens_otherwise():
    item = _item(bbox_rotated={"cx": 120.0, "cy": 70.0, "w": 40.0, "h": 20.0, "angle_deg": 30.0},
                 rotation_degrees=30.0)
    page = {"image_width": 400, "image_height": 300, "instances": [item], "rejected_proposals": []}
    uniform = coordinates.rescale_document(page, 800, 600)["instances"][0]
    assert uniform["bbox_rotated"]["angle_deg"] == 30.0
    assert uniform["bbox_rotated"]["cx"] == 240.0 and uniform["bbox_rotated"]["w"] == 80.0

    stretched = coordinates.rescale_document(page, 800, 300)["instances"][0]
    # A rotated rectangle scaled unevenly is a parallelogram: keep the hull,
    # scaled once (x doubled, y unchanged).
    assert stretched["bbox_rotated"]["angle_deg"] == 0.0
    assert stretched["bbox_xyxy"] == pytest.approx(
        [195.36, 51.34, 284.64, 88.66], abs=0.01)


def test_stored_fractions_win_over_stale_pixels():
    page = {
        "image_width": 400, "image_height": 300,
        "instances": [dict(_item(), bbox_xyxy=[0.0, 0.0, 4.0, 4.0],
                           bbox_norm=[0.25, 0.2, 0.35, 0.3])],
        "rejected_proposals": [],
    }
    out = coordinates.rescale_document(page, 800, 600)
    assert out["instances"][0]["bbox_xyxy"] == [200.0, 120.0, 280.0, 180.0]


def test_fractions_survive_repeated_renders_without_drift():
    page = {"image_width": 400, "image_height": 300, "instances": [_item()],
            "rejected_proposals": []}
    page = coordinates.with_page_relative_document(page)
    original = page["instances"][0]["bbox_xyxy"]
    for size in ((400, 300), (1200, 900), (400, 300), (400, 300)):
        page = coordinates.rescale_document(page, *size)
    assert page["instances"][0]["bbox_xyxy"] == original


def test_write_page_stores_fractions_and_returns_the_stored_revision(tmp_path):
    entry = {"document_id": "plans.pdf", "page_index": 0, "image_width": 400,
             "image_height": 300, "coordinate_system": coordinates.PIXEL_COORDINATE_SYSTEM,
             "instances": [_item()], "rejected_proposals": []}
    revision = document_labels.write_page(tmp_path, "plans", 1, entry)
    stored, stored_revision = document_labels.get_page(tmp_path, "plans", 1)
    assert stored_revision == revision
    assert stored["instances"][0]["bbox_norm"] is not None
    # Rewriting with the returned revision is accepted, not a stale revision.
    document_labels.write_page(tmp_path, "plans", 1, stored, expected_revision=revision)


def _pdf(path: Path) -> Path:
    doc = fitz.open()
    page = doc.new_page(width=400, height=300)
    page.draw_rect(fitz.Rect(40, 70, 60, 90), color=(0, 0, 0))
    doc.save(path)
    doc.close()
    return path


def _box() -> dict:
    return {
        "instance_id": "manual_p1_1", "symbol_family": "receptacle",
        "symbol_variant": "duplex", "bbox_xyxy": [100.0, 50.0, 140.0, 90.0],
        "uncertain": False, "review_status": "accepted", "review_source": "human",
        "verified_ground_truth": True,
    }


def test_page_saved_at_one_dpi_opens_at_another(tmp_path):
    from annotator.web import LabelingSession
    pdf = _pdf(tmp_path / "plans.pdf")
    low = LabelingSession(pdf=pdf, out_dir=tmp_path / "labels", dpi=72)
    low_revision = low.save(0, revision=None, instances=[_box()], rejected=[])
    low_box = low.page_state(0)["document"]["instances"][0]["bbox_xyxy"]

    high = LabelingSession(pdf=pdf, out_dir=tmp_path / "labels", dpi=144)
    view = high.page_state(0)
    doc = view["document"]
    assert (doc["image_width"], doc["image_height"]) == (800, 600)
    assert doc["instances"][0]["bbox_xyxy"] == [2 * v for v in low_box]
    assert doc["instances"][0]["verified_ground_truth"] is True

    # Saving at the new DPI is not a conflict and keeps the position.
    high.save(0, revision=view["revision"], instances=doc["instances"],
              rejected=doc.get("rejected_proposals") or [])

    back = LabelingSession(pdf=pdf, out_dir=tmp_path / "labels", dpi=72)
    assert back.page_state(0)["document"]["instances"][0]["bbox_xyxy"] == low_box
    assert low_revision != back.page_state(0)["revision"]


def test_saved_pixels_always_match_the_raster_they_name(tmp_path):
    """What training reads: the stored pixels and the named raster agree, so a
    later session at another DPI never rewrites the file under it."""
    import cv2
    from annotator.web import LabelingSession
    pdf = _pdf(tmp_path / "plans.pdf")
    LabelingSession(pdf=pdf, out_dir=tmp_path / "labels", dpi=72).save(
        0, revision=None, instances=[_box()], rejected=[])
    LabelingSession(pdf=pdf, out_dir=tmp_path / "labels", dpi=144).page_state(0)

    pages = list((tmp_path / "labels").glob("*_labels.json"))
    assert len(pages) == 1
    entry = json.loads(pages[0].read_text(encoding="utf-8"))["pages"]["1"]
    image = cv2.imread(str(tmp_path / "labels" / entry["image_path"]))
    assert (entry["image_width"], entry["image_height"]) == (400, 300)
    assert (image.shape[1], image.shape[0]) == (400, 300)
    box = entry["instances"][0]["bbox_xyxy"]
    assert 0 <= box[0] < box[2] <= entry["image_width"]
    assert 0 <= box[1] < box[3] <= entry["image_height"]
