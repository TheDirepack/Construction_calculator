import json
from types import SimpleNamespace

import pytest

from annotator import web
from scripts_label_pdf_inkling import MODEL, run


def test_pdf_wide_reference_gallery_resume_and_labeler_import(tmp_path, monkeypatch):
    fitz = pytest.importorskip("fitz")
    pdf = tmp_path / "electrical.pdf"
    with fitz.open() as doc:
        for number in range(1, 21):
            sheet = doc.new_page(width=200, height=200)
            if number in (1, 20):
                sheet.draw_rect(fitz.Rect(40, 50, 70, 80), color=(0, 0, 0))
                sheet.draw_circle(fitz.Point(55, 65), 9, color=(0, 0, 0))
        doc.set_toc([[1, "E-01 Lighting Plan", 1], [1, "E-20 Lighting Plan", 20]])
        doc.save(pdf)

    monkeypatch.setattr(web, "DEFAULT_WORK_DIR", tmp_path)
    sha = web.cached_sha256(pdf)
    output = tmp_path / "inkling_proposals" / f"electrical_{sha[:12]}.json"
    labels = tmp_path / "electrical_labels.json"
    label_data = {
        "pages": {
            "1": {
                "source_pdf_sha256": sha,
                "instances": [{
                    "symbol_family": "luminaire", "symbol_variant": "troffer_2x2",
                    "review_status": "accepted", "bbox_norm": [0.2, 0.25, 0.35, 0.4],
                }],
            },
            "2": {"source_pdf_sha256": sha, "verified_no_symbols": True},
        }
    }
    labels.write_text(json.dumps(label_data))
    start = labels.read_bytes()

    class FakeInkling:
        model = MODEL
        scans = 0
        index_calls = 0
        last_gallery = None

        def read(self, prompt, images):
            if "Read the sheet index" in prompt:
                self.index_calls += 1
                assert "E-20 Lighting Plan" in prompt
                return {"pages": {"1": "E-01", "20": "E-20"}, "legend_pages": []}
            self.scans += 1
            assert "1 = luminaire.troffer_2x2" in prompt
            assert len(images) == 2
            if self.last_gallery is None:
                self.last_gallery = images[0]
            else:
                assert images[0] == self.last_gallery
            if self.scans == 2:
                raise RuntimeError("simulated runtime stop on page 20")
            return {"symbols": [
                {"class": "luminaire.troffer_2x4", "reference_id": 1,
                 "box": [200, 250, 350, 400]},
                {"class": "made.up", "box": [200, 250, 350, 400]},
                {"class": "luminaire.troffer_2x2", "box": [500, 250, 350, 400]},
            ]}

    args = SimpleNamespace(pdf=pdf, output=output, labels=labels,
                           start_page=1, end_page=None, dpi=72, tile_size=768, tile_workers=4)
    model = FakeInkling()
    with pytest.raises(RuntimeError, match="runtime stop"):
        run(args, model)
    assert not output.exists()
    assert run(args, model) == output
    assert model.index_calls == 1
    assert model.scans == 3
    assert labels.read_bytes() == start
    data = json.loads(output.read_text())
    assert data["page_results"]["2"]["status"] == "verified_blank"
    assert list(data["page_results"]) == [str(i) for i in range(1, 21)]
    assert [(d["pdf_page"], d["subtype"]) for d in data["devices"]] == [
        (1, "troffer_2x2"), (20, "troffer_2x2"),
    ]
    assert data["references"] == [
        {"id": 1, "class": "luminaire.troffer_2x2", "pdf_page": 1, "source": "reviewed"}
    ]
    assert "gallery" not in data
    assert web._find_proposals_for_pdf(pdf, tmp_path) == output
    assert web._build_proposal_lookup(tmp_path, tmp_path)(pdf) == output

    session = web.LabelingSession(pdf=pdf, dpi=144, out_dir=tmp_path / "store")
    loaded, _, _ = session.page_document(19)
    instance, = loaded["instances"]
    assert instance["symbol_variant"] == "troffer_2x2"
    assert instance["review_source"] == "inkling"
    assert instance["review_status"] == "unreviewed"
    assert instance["verified_ground_truth"] is False
    assert instance["bbox_xyxy"] == [80, 100, 140, 160]


def test_sam2_finds_candidates_inkling_reviews_and_blank_is_flagged(tmp_path):
    import numpy as np

    fitz = pytest.importorskip("fitz")
    pdf = tmp_path / "hybrid.pdf"
    with fitz.open() as doc:
        for number in range(1, 4):
            page = doc.new_page(width=200, height=200)
            if number < 3:
                page.draw_rect(fitz.Rect(40, 50, 70, 80), color=(0, 0, 0))
                page.draw_rect(fitz.Rect(105, 105, 118, 118), color=(0, 0, 0))
        doc.save(pdf)

    class Segmenter:
        model = "test/sam2"
        scanned = 0

        def masks(self, image):
            self.scanned += 1
            for x0, y0, x1, y1 in ((40, 50, 71, 81), (105, 105, 119, 119)):
                mask = np.zeros((image.height, image.width), dtype=bool)
                mask[y0:y1, x0:x1] = True
                yield mask

    class Inkling:
        model = MODEL
        reviewed = 0

        def read(self, prompt, images):
            if "Read the sheet index" in prompt:
                return {"pages": {"1": "Lighting Plan", "2": "Level Two"}, "legend_pages": []}
            if "Review the numbered" in prompt:
                self.reviewed += 1
                assert "1 = luminaire.troffer_2x2" in prompt
                assert len(images) == 2
                return {"accepted": [{"id": 1, "reference_id": 1}]}
            if "Lighting Plan" in prompt:
                return {"symbols": [{"class": "luminaire.troffer_2x2", "box": [200, 250, 350, 400]}]}
            return {"symbols": []}

    output = tmp_path / "hybrid.json"
    segmenter = Segmenter()
    model = Inkling()
    args = SimpleNamespace(pdf=pdf, output=output, labels=None, start_page=1, end_page=None,
                           dpi=72, tile_size=768, tile_workers=1, segmenter=segmenter)
    run(args, model)
    data = json.loads(output.read_text())
    assert data["seed_pages"] == ["1"]
    assert data["page_results"]["3"] == {"status": "blank_page", "proposals": 0}
    assert data["page_results"]["2"]["segmentation_candidates"] == 2
    assert data["page_results"]["2"]["segmentation_accepted"] == 1
    assert segmenter.scanned == model.reviewed == 2
    assert [(row["pdf_page"], row["subtype"], row["discovery"]) for row in data["devices"]] == [
        (1, "troffer_2x2", "sam2_inkling_review"), (2, "troffer_2x2", "sam2_inkling_review")
    ]
    session = web.LabelingSession(pdf=pdf, proposals=output, dpi=72, out_dir=tmp_path / "store")
    assert session.inkling_page_hint(2) == "Inkling scan: the rendered page is blank."


@pytest.mark.parametrize("more_candidates, expected_passes", [(1, 3), (7, 5)])
def test_yolo_passes_mask_decisions_and_stop_on_duplicates(more_candidates, expected_passes):
    import numpy as np
    from PIL import Image

    from scripts_label_pdf_inkling import YOLO_PASS_SCALES, review_yolo_page

    boxes = [(4 + i * 10, 4, 10 + i * 10, 10) for i in range(3 + more_candidates)]
    raw = np.full((20, 120, 3), 240, dtype=np.uint8)
    for x0, y0, x1, y1 in boxes:
        raw[y0:y1, x0:x1] = 0
    image = Image.fromarray(raw)

    class Detector:
        def __init__(self):
            self.calls = []

        def predict_page(self, working, *, confidence, scales):
            assert confidence == .28
            iteration = len(self.calls)
            self.calls.append(scales[0])
            if iteration == 0:
                candidates = boxes[:3]
            else:
                for box in boxes[:2] + boxes[3:iteration + 2]:
                    x0, y0, x1, y1 = box
                    assert (working[y0:y1, x0:x1] == 255).all()
                x0, y0, x1, y1 = boxes[2]
                assert (working[y0:y1, x0:x1] == 0).all()  # an uncertain crop stays visible
                candidates = boxes[:3] + boxes[iteration + 2:iteration + 3]
            return [
                {"bbox_xyxy": list(box), "symbol_family": "receptacle",
                 "symbol_variant": "duplex", "model_confidence": .9}
                for box in candidates
            ], {}

    class Reviewer:
        reviews = 0

        def read(self, prompt, images):
            assert '"rejected":[4]' in prompt
            self.reviews += 1
            assert np.array_equal(np.asarray(image), raw)
            return {
                "accepted": [{"id": 1, "class": "receptacle.duplex"}],
                "rejected": [2] if self.reviews == 1 else [],
            }

    detector = Detector()
    reviewer = Reviewer()
    selected, rejected, passes = review_yolo_page(image, detector, reviewer, [], {}, "", 1)
    assert detector.calls == list(YOLO_PASS_SCALES[:expected_passes])
    assert rejected == [boxes[1]]
    assert passes[0] == {
        "scale": 1.0, "new_candidates": 3, "approved": 1, "rejected": 1, "uncertain": 1,
    }
    assert [row[1] for row in selected] == [boxes[0], *boxes[3:3 + min(more_candidates, 4)]]
    assert {row[2] for row in selected} == {"yolo_inkling_review"}
    assert passes[-1]["new_candidates"] == (0 if expected_passes == 3 else 1)
