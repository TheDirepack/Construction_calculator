"""Rewriting a PDF without its duplicate pages, including sources MuPDF can't open."""
import sys
import time
from pathlib import Path

import pymupdf

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import scripts_compact_duplicates as compact


class Indexer:
    @staticmethod
    def page_rows_for_pdf(path):
        with pymupdf.open(path) as doc:
            return [{"page": n, "fingerprint": page.get_text().strip()} for n, page in enumerate(doc, start=1)]


def _pdf(path: Path, pages: int) -> Path:
    doc = pymupdf.open()
    for number in range(1, pages + 1):
        doc.new_page().insert_text((72, 72), f"page {number}")
    doc.save(path)
    doc.close()
    return path


def test_kept_pages_are_written_and_verified(tmp_path, monkeypatch):
    pdf, out = _pdf(tmp_path / "a.pdf", 3), tmp_path / "a.pdf.compacting"
    monkeypatch.setattr(compact, "_index_rows",
                        {("a.pdf", n): {"fingerprint": f"page {n}"} for n in (1, 2, 3)}, raising=False)
    assert compact.compact_pdf(pdf, "a.pdf", [1, 3], out, Indexer)
    assert [row["fingerprint"] for row in Indexer.page_rows_for_pdf(out)] == ["page 1", "page 3"]


def test_corrupt_pdf_is_a_failure_not_a_crash(tmp_path):
    pdf = tmp_path / "bad.pdf"
    pdf.write_bytes(b"%PDF-1.7 not really")
    assert not compact.compact_pdf(pdf, "bad.pdf", [1], tmp_path / "out.pdf", Indexer)


def _hang(*_args):
    time.sleep(60)


def test_hanging_pdf_is_stopped_at_the_time_limit(tmp_path, monkeypatch):
    monkeypatch.setattr(compact, "PDF_TIMEOUT_S", 0.5)
    monkeypatch.setattr(compact, "_write_kept_pages", _hang)
    started = time.monotonic()
    assert not compact.compact_pdf(tmp_path / "x.pdf", "x.pdf", [1], tmp_path / "out.pdf", Indexer)
    assert time.monotonic() - started < 30
