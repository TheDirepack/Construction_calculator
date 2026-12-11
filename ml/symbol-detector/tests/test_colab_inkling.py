import json

import pytest
import requests

from annotator.web import cached_sha256
from scripts_colab_inkling import process_queue, publish_checkpoints
from scripts_label_pdf_inkling import MODEL


def test_queue_publishes_resumable_results_and_skips_complete_pdfs(tmp_path):
    fitz = pytest.importorskip("fitz")
    root = tmp_path / "drive"
    inputs = root / "inputs"
    inputs.mkdir(parents=True)
    scratch = tmp_path / "scratch"
    scratch.mkdir()

    def make_pdf(name, pages):
        pdf = inputs / f"{name}.pdf"
        with fitz.open() as doc:
            for _ in range(pages):
                page = doc.new_page(width=200, height=200)
                page.draw_rect(fitz.Rect(40, 50, 70, 80), color=(0, 0, 0))
            doc.save(pdf)
        return pdf

    retry = make_pdf("a-retry", 3)
    done = make_pdf("b-complete", 1)
    reviewed = inputs / "a-retry_labels.json"
    reviewed.write_text(json.dumps({"pages": {"1": {
        "source_pdf_sha256": cached_sha256(retry),
        "instances": [{
            "symbol_family": "luminaire", "symbol_variant": "troffer_2x2",
            "review_status": "accepted", "bbox_norm": [0.2, 0.25, 0.35, 0.4],
        }],
    }}}))

    class FakeModel:
        model = MODEL
        indexes = 0
        scans = 0

        def read(self, prompt, images):
            if "four-sided figure" in prompt:
                return {"shape": "square"}
            if "Read the sheet index" in prompt:
                self.indexes += 1
                return {"pages": {}, "legend_pages": []}
            self.scans += 1
            if self.scans == 2:
                raise requests.Timeout("simulated timeout")
            return {"symbols": [{"class": "luminaire.troffer_2x2", "box": [200, 250, 350, 400]}]}

    model = FakeModel()
    first = process_queue(root, scratch, model, workers=1)
    assert first == {"queued": 2, "completed": 1, "failures": {"a-retry.pdf": "1 pages deferred for retry"}}
    assert publish_checkpoints(root) == 1
    result = root / "review" / f"{retry.stem}_{cached_sha256(retry)[:12]}.json"
    preview = json.loads(result.read_text())
    assert list(preview["page_results"]) == ["1", "3"]
    assert preview["coverage_limit"]
    assert "gallery" not in preview

    # The next session uses the frozen labels even if the reviewer edits the source file.
    reviewed.write_text("{}")
    second = process_queue(root, scratch, model, workers=1)
    assert second == {"queued": 1, "completed": 1, "failures": {}}
    assert model.indexes == 2
    assert model.scans == 5
    completed = json.loads(result.read_text())
    assert set(completed["page_results"]) == {"1", "2", "3"}
    assert "coverage_limit" not in completed
    assert (root / "review" / f"{done.stem}_{cached_sha256(done)[:12]}.json").is_file()
    assert process_queue(root, scratch, model, workers=1)["queued"] == 0
