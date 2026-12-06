"""Auditing a Drive review file against its PDF, page by page."""
from __future__ import annotations

import json
from pathlib import Path

import pytest

pytest.importorskip("cv2")
fitz = pytest.importorskip("fitz")

from scripts_review_drive_pdf import main as review_main  # noqa: E402


def _pdf(path: Path, *, pages: int = 2) -> Path:
    doc = fitz.open()
    for index in range(pages):
        page = doc.new_page(width=400, height=300)
        page.draw_rect(fitz.Rect(40 + index, 60, 120 + index, 140), color=(0, 0, 0))
    doc.save(path)
    doc.close()
    return path


def _review(path: Path) -> Path:
    data = {
        "schema_version": 1,
        "pipeline_revision": 5,
        "source_file": "plans.pdf",
        "render_dpi": 150,
        "max_pixels": 30_000_000,
        "page_range": [1, 2],
        "page_results": {"1": {"pdf_page": 1, "status": "scanned", "proposals": 1,
                               "coverage_limit": "Full 150-DPI manual visual review."}},
        "devices": [{"pdf_page": 1, "device_type": "receptacle", "subtype": "duplex",
                     "box_px_tl": [300.0, 200.0, 360.0, 260.0], "status": "inkling",
                     "discovery": "manual_visual_review"}],
    }
    path.write_text(json.dumps(data), encoding="utf-8")
    return path


def test_render_boxes_map_and_edits(tmp_path, capsys):
    pdf = _pdf(tmp_path / "plans.pdf")
    review = _review(tmp_path / "plans_aaa_review.json")

    out = review_main(["render", "--pdf", str(pdf), "--review", str(review),
                       "--page", "1", "--out", str(tmp_path / "page1.png")])
    assert out == 0
    meta = json.loads(capsys.readouterr().out)
    assert meta["output"] == str(tmp_path / "page1.png")
    assert meta["boxes_on_page"] == 1
    assert (tmp_path / "page1.png").is_file()
    assert meta["page_pixels"] == [834, 625]

    assert review_main(["boxes", "--review", str(review), "--page", "1"]) == 0
    boxes = json.loads(capsys.readouterr().out)["boxes"]
    assert boxes[0]["class"] == "receptacle.duplex"
    assert boxes[0]["box_px_tl"] == [300.0, 200.0, 360.0, 260.0]

    assert review_main(["map", "--review", str(review)]) == 0
    mapping = json.loads(capsys.readouterr().out)
    assert [p["pdf_page"] for p in mapping["pages"]] == [1, 2]
    assert mapping["pages"][0]["boxes"] == 1 and mapping["pages"][1]["boxes"] == 0
    assert mapping["pages"][0]["page_result"]["status"] == "scanned"

    assert review_main(["move", "--review", str(review), "--page", "1", "--index", "0",
                        "--box", "310,210,370,270"]) == 0
    capsys.readouterr()
    moved = json.loads(review_text(review))["devices"][0]
    assert moved["box_px_tl"] == [310.0, 210.0, 370.0, 270.0]
    assert review.with_name(review.name + ".before_edit").is_file()

    assert review_main(["add", "--review", str(review), "--page", "2",
                        "--box", "10,10,40,40", "--device-type", "switch",
                        "--subtype", "single_pole"]) == 0
    capsys.readouterr()
    added = json.loads(review_text(review))["devices"]
    assert len(added) == 2 and added[1]["pdf_page"] == 2

    assert review_main(["drop", "--review", str(review), "--page", "2", "--index", "1"]) == 0
    capsys.readouterr()
    assert len(json.loads(review_text(review))["devices"]) == 1

    assert review_main(["note", "--review", str(review), "--page", "2",
                        "--status", "blank", "--note", "no device symbols",
                        "--proposals", "0"]) == 0
    capsys.readouterr()
    noted = json.loads(review_text(review))
    assert noted["page_results"]["2"]["status"] == "blank"
    assert noted["page_results"]["2"]["coverage_note"] == "no device symbols"


def test_verdict_writes_one_audit_file_per_document(tmp_path, capsys):
    review = _review(tmp_path / "plans_bbb_review.json")
    assert review_main(["verdict", "--review", str(review), "--status", "confirmed_complete",
                        "--note", "all pages checked", "--pages", "1:good,2:empty",
                        "--out", str(tmp_path / "audit" / "plans_bbb.audit.json")]) == 0
    written = json.loads(capsys.readouterr().out)["written_to"]
    assert Path(written) == tmp_path / "audit" / "plans_bbb.audit.json"
    report = json.loads(Path(written).read_text())
    assert report["status"] == "confirmed_complete"
    assert report["pages"] == {"1": "good", "2": "empty"}


def review_text(path: Path) -> str:
    return path.read_text(encoding="utf-8")