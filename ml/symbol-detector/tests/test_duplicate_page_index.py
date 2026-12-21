"""Page near-duplicate indexing and its opt-in consumers (scripts_dedup_pages.py).

The pass is read-only: it writes an index JSON plus a fingerprint cache, and
no source file, label file or annotation is ever modified.
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

import pytest

fitz = pytest.importorskip("fitz")

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import scripts_dedup_pages as dedup  # noqa: E402
from annotator import label_store  # noqa: E402
from annotator.web import LabelingSession, openable_pdfs  # noqa: E402
from blueprint_symbols.blueprint_sets import blueprint_sets, pdf_page_entries  # noqa: E402
from blueprint_symbols.duplicate_page_index import (  # noqa: E402
    INDEX_ENV,
    DuplicatePageIndex,
    from_env,
)


@pytest.fixture(autouse=True)
def _no_flat_store(monkeypatch):
    # conftest points every test at a flat store; these tests use the real
    # layout (labels beside the drawing).
    monkeypatch.delenv("BPS_LABELS_DIR", raising=False)
    monkeypatch.delenv(INDEX_ENV, raising=False)


_NOTES = ("GENERAL NOTES all dimensions are in inches unless noted otherwise "
          "the contractor shall verify all existing conditions before starting work "
          "report any discrepancy to the engineer immediately do not scale this drawing "
          "all work shall conform to the applicable building code and local amendments "
          "consult the project specifications for additional requirements and finishes")

_OTHER_NOTES = ("STRUCTURAL NOTES refer to the structural drawings for foundation and "
                "framing details all embeds and anchor bolts shall be located by the "
                "structural engineer prior to pouring concrete field verify every "
                "opening dimension submit any discrepancy for resolution before "
                "fabrication welding symbols follow the reference standard shown")


def _sheet(path: Path, *, tag: str, pages: int = 1, big_circle: bool = False,
           notes: str = _NOTES) -> Path:
    """A vector drawing set: ``pages`` sheets sharing a border/title frame and
    general notes, each with its own detail (a circle at a per-set, per-page
    position) and a stamp naming the sheet, so the sheets of one set are
    distinct from each other and from another set's sheets."""
    import hashlib
    path.parent.mkdir(parents=True, exist_ok=True)
    seed = int(hashlib.sha256(tag.encode()).hexdigest(), 16)
    doc = fitz.open()
    for index in range(pages):
        page = doc.new_page(width=792, height=612)
        page.draw_rect(fitz.Rect(50, 50, 300, 300), color=(0, 0, 0))
        page.draw_line(fitz.Point(50, 50), fitz.Point(700, 560), color=(0, 0, 0))
        if big_circle:
            page.draw_circle(fitz.Point(620, 460), 200, color=(0, 0, 0))
        else:
            centre_x = 180 + (seed % 5) * 140 + 40 * index
            centre_y = 150 + ((seed >> 8) % 3) * 150 + 70 * index
            radius = 55 + ((seed >> 16) % 4) * 45 + 25 * index
            page.draw_circle(fitz.Point(centre_x, centre_y), radius, color=(0, 0, 0))
            page.draw_line(fitz.Point(500, 120), fitz.Point(700, 300 + 150 * index), color=(0, 0, 0))
        page.insert_textbox(fitz.Rect(60, 330, 500, 560), notes, fontsize=9)
        page.insert_text((60, 60), f"STANDARD SHEET {tag}-{index}", fontsize=24)
    doc.save(path)
    doc.close()
    return path


def _rescan(source: Path, target: Path, *, quality: int = 35, scale: float = 0.8,
            dpi: int = 150) -> Path:
    """The same sheets, rasterized through a JPEG and re-embedded on
    differently sized pages (a rescan/re-issue at other DPI and compression)."""
    target.parent.mkdir(parents=True, exist_ok=True)
    src = fitz.open(source)
    out = fitz.open()
    tmp = source.parent / "_rescan_tmp.jpg"
    for page in src:
        pix = page.get_pixmap(matrix=fitz.Matrix(dpi / 72, dpi / 72),
                              colorspace=fitz.csRGB, alpha=False)
        pix.save(tmp, output="jpeg", jpg_quality=quality)
        width, height = pix.width, pix.height
        sheet = out.new_page(width=width * scale * 80 / 100, height=height * scale * 80 / 100)
        sheet.insert_image(sheet.rect, filename=tmp)
    out.save(target)
    out.close()
    src.close()
    tmp.unlink(missing_ok=True)
    return target


def test_rescan_at_other_compression_and_size_is_a_duplicate(data_root):
    # The same sheet saved at different JPEG qualities and page sizes: raster
    # re-issues of one source (the corpus' rescan pattern).
    original = _sheet(_pdfs(data_root) / "aaa_set.pdf", tag="aaa", pages=2)
    _rescan(original, _pdfs(data_root) / "bbb_rescan.pdf", quality=85)
    _rescan(original, _pdfs(data_root) / "bbb_rescan2.pdf", quality=30, scale=0.8)
    _rescan(original, _pdfs(data_root) / "bbb_rescan3.pdf", quality=90, scale=1.15)
    index = _run_pass(data_root, "--no-label-store")
    rows = index["pages"]
    assert rows["1_blueprints/aaa_set.pdf#p1"]["kept"]
    for name in ("bbb_rescan2.pdf", "bbb_rescan3.pdf"):
        row = rows[f"1_blueprints/{name}#p1"]
        assert row["duplicate_of"] == "1_blueprints/bbb_rescan.pdf#p1"
        assert row["method"] == "fingerprint"
        assert 0 < row["distance"] <= 128           # a real distance, still under the threshold
    # every page of a rescan repeats an earlier page: a fully duplicate document
    documents = {row["pdf"]: row for row in index["fully_duplicate_documents"]}
    assert "1_blueprints/bbb_rescan2.pdf" in documents
    assert documents["1_blueprints/bbb_rescan2.pdf"]["method"] == "all_pages_duplicate"


def test_vector_sheet_reissued_as_jpeg_is_caught_with_headroom(data_root):
    """A vector sheet re-issued as a JPEG raster (letter-reduced re-issues) adds
    one resampling step: ~160-170 bits, caught with the headroom threshold and
    left in place by the strict SAME_PAGE_MAX_BITS."""
    original = _sheet(_pdfs(data_root) / "aaa_set.pdf", tag="aaa", pages=1)
    _rescan(original, _pdfs(data_root) / "bbb_rescan.pdf", quality=30)
    _rescan(original, _pdfs(data_root) / "bbb_rescan2.pdf", quality=90, scale=1.0)
    index = _run_pass(data_root, "--no-label-store", "--threshold", "192")
    for name in ("bbb_rescan.pdf", "bbb_rescan2.pdf"):
        row = index["pages"][f"1_blueprints/{name}#p1"]
        assert row["duplicate_of"] == "1_blueprints/aaa_set.pdf#p1"
    # The strict threshold still links the two raster re-issues of one another
    # (identical geometry, ~7 bits) but leaves the vector original apart.
    strict = _run_pass(data_root, "--no-label-store", "--threshold", "64")
    assert strict["pages"]["1_blueprints/aaa_set.pdf#p1"]["kept"]
    assert strict["pages"]["1_blueprints/bbb_rescan2.pdf#p1"]["duplicate_of"] == \
        "1_blueprints/bbb_rescan.pdf#p1"


def _raster_chain(store: Path, base: str, *, pages: int = 1):
    """(vector original, first raster re-issue, second raster re-issue of the
    same source at other JPEG quality and page size). The two re-issues are
    near-duplicates of each other at the default threshold (a few bits); the
    vector original and a raster re-issue sit in the harder vector->raster
    band (~161 bits) that needs --threshold 192."""
    original = _sheet(store / f"{base}_orig.pdf", tag=base, pages=pages)
    first = _rescan(original, store / f"{base}.pdf", quality=85)
    duplicate = _rescan(original, store / f"{base}_dup.pdf", quality=30, scale=0.85)
    return original, first, duplicate


@pytest.fixture
def data_root(tmp_path):
    root = tmp_path / "blueprints_and_libraries"
    (root / "1_blueprints" / "evaluation").mkdir(parents=True)
    return root


def _run_pass(data_root: Path, *extra: str) -> dict:
    output = data_root / "duplicate_page_skip_index.json"
    dedup.main(["--data-root", str(data_root), "--output", str(output),
                "--cache", str(data_root / "cache.json"), *extra])
    return json.loads(output.read_text())


def _pdfs(root: Path) -> Path:
    return root / "1_blueprints"


def test_byte_identical_copy_is_a_fully_duplicate_document(data_root):
    original = _sheet(_pdfs(data_root) / "aaa_set.pdf", tag="aaa", pages=2)
    copy = _pdfs(data_root) / "zzz_copy.pdf"
    copy.write_bytes(original.read_bytes())
    index = _run_pass(data_root, "--no-label-store")
    documents = {row["pdf"]: row for row in index["fully_duplicate_documents"]}
    assert documents["1_blueprints/zzz_copy.pdf"]["duplicate_of"] == "1_blueprints/aaa_set.pdf"
    assert documents["1_blueprints/zzz_copy.pdf"]["method"] == "byte_identical_file"
    rows = index["pages"]
    assert rows["1_blueprints/zzz_copy.pdf#p1"]["method"] == "exact_sha"


def test_distinct_pages_are_not_duplicates(data_root):
    _sheet(_pdfs(data_root) / "aaa_set.pdf", tag="aaa", pages=2)
    # a genuinely different drawing, and a same-layout sheet whose notes are a
    # different text: a perceptual hash alone would collide on the shared
    # border/title frame, so the text gate has to separate them
    _sheet(_pdfs(data_root) / "ddd_other.pdf", tag="ddd", pages=1, big_circle=True)
    _sheet(_pdfs(data_root) / "ccc_same_layout.pdf", tag="ccc", pages=1, notes=_OTHER_NOTES)
    index = _run_pass(data_root, "--no-label-store")
    rows = index["pages"]
    assert rows["1_blueprints/aaa_set.pdf#p1"]["kept"]
    assert rows["1_blueprints/aaa_set.pdf#p2"]["kept"]       # different sheet of the same set
    assert rows["1_blueprints/ccc_same_layout.pdf#p1"]["kept"]
    assert rows["1_blueprints/ddd_other.pdf#p1"]["kept"]
    assert index["summary"]["pages_duplicate"] == {}


def _label_one_page(pdf: Path, store: Path, *, complete: bool, empty: bool) -> None:
    session = LabelingSession(pdf=pdf, blueprints_dir=store, auto_proposals=False)
    instances = []
    if complete:
        instances = [{
            "instance_id": "dup-1", "symbol_family": "receptacle", "symbol_variant": "duplex",
            "bbox_xyxy": [20, 20, 60, 60], "uncertain": False,
            "review_status": "accepted", "review_source": "human",
            "verified_ground_truth": True,
        }]
    session.save(0, revision=None, instances=instances, rejected=[],
                 metadata={"page_complete": complete, "verified_no_symbols": empty})


def test_labeled_duplicate_is_skipped_and_labels_never_move(data_root):
    store = _pdfs(data_root)
    _original, kept_pdf, duplicate = _raster_chain(store, "aaa")
    _label_one_page(duplicate, store, complete=True, empty=False)
    labels = sorted((store / "devices").rglob("*_labels.json"))
    assert labels, "the duplicate PDF has a saved labels file"
    before = [path.read_bytes() for path in labels]
    index = _run_pass(data_root)
    row = index["pages"]["1_blueprints/aaa_dup.pdf#p1"]
    assert row["duplicate_of"] == "1_blueprints/aaa.pdf#p1"
    assert row["label_state"] == "complete"
    # The alignment invariant: nothing was rewritten, transferred or merged.
    assert [path.read_bytes() for path in labels] == before
    # A human must decide: the kept page is unlabeled while the skipped one is not.
    warnings = [w for w in index["warnings"] if w["kind"] == "labeled_duplicate_skipped"]
    assert warnings and warnings[0]["page"] == "1_blueprints/aaa_dup.pdf#p1"
    assert warnings[0]["kept_label_state"] == "none"
    assert warnings[0]["duplicate_label_state"] == "complete"


def test_verified_empty_kept_page_propagates_as_derived_state(data_root):
    store = _pdfs(data_root)
    _original, kept_pdf, duplicate = _raster_chain(store, "aaa")
    _label_one_page(kept_pdf, store, complete=False, empty=True)
    index = _run_pass(data_root)
    row = index["pages"]["1_blueprints/aaa_dup.pdf#p1"]
    assert row["duplicate_of"] == "1_blueprints/aaa.pdf#p1"
    assert row["verified_no_symbols_derived_from"] == "1_blueprints/aaa.pdf#p1"
    assert row["distance"] and row["method"]            # provenance: distance and method
    assert index["warnings"] == []                      # empty vs unlabeled is not a conflict
    loaded = DuplicatePageIndex.load(data_root / "duplicate_page_skip_index.json")
    assert loaded.derived_no_symbols(duplicate, 1) == "1_blueprints/aaa.pdf#p1"
    assert loaded.derived_no_symbols(kept_pdf, 1) is None
    # Only the empty state propagates: an annotated duplicate of an empty page
    # is a conflict, not a silent relabel.
    other = _rescan(_original, store / "ccc_rescan.pdf", quality=60, scale=0.9)
    _label_one_page(other, store, complete=True, empty=False)
    index2 = _run_pass(data_root)
    assert index2["pages"]["1_blueprints/ccc_rescan.pdf#p1"]["duplicate_of"] == \
        "1_blueprints/aaa.pdf#p1"
    assert index2["pages"]["1_blueprints/ccc_rescan.pdf#p1"][
        "verified_no_symbols_derived_from"] == "1_blueprints/aaa.pdf#p1"
    assert any(w["kind"] == "verified_empty_kept_page_vs_annotated_duplicate"
               for w in index2["warnings"])


def test_triage_queue_hides_duplicate_pages(data_root):
    import scripts_triage_pdf_symbol_pages as triage
    store = _pdfs(data_root)
    original = _sheet(store / "aaa_set.pdf", tag="aaa", pages=1)
    other = _sheet(store / "ddd_other.pdf", tag="ddd", pages=1, big_circle=True)
    _rescan(original, store / "bbb_rescan.pdf", quality=85)
    # a mixed set: page 1 is a rescan of aaa's page 1, page 2 is its own sheet
    mixed = fitz.open()
    for source, quality in ((original, 30), (other, 30)):
        src = fitz.open(source)
        pix = src[0].get_pixmap(matrix=fitz.Matrix(150 / 72, 150 / 72),
                                colorspace=fitz.csRGB, alpha=False)
        tmp = store / "_mixed_tmp.jpg"
        pix.save(tmp, output="jpeg", jpg_quality=quality)
        sheet = mixed.new_page(width=pix.width * 0.85, height=pix.height * 0.85)
        sheet.insert_image(sheet.rect, filename=tmp)
        src.close()
        tmp.unlink()
    mixed.save(store / "eee_mixed.pdf")
    mixed.close()
    _run_pass(data_root, "--no-label-store")
    index = DuplicatePageIndex.load(data_root / "duplicate_page_skip_index.json")
    paths = triage.discover_pdfs([store])
    plain = triage.scan_pdfs(paths, None)
    assert len(plain["documents"]) == 4 and not plain["skipped_duplicate_documents"]
    queued = triage.scan_pdfs(paths, index)
    rows = {(d["source_pdf"], r["page_index"])
            for d in queued["documents"] for r in d["pages"]}
    assert (str(store / "bbb_rescan.pdf"), 0) in rows          # the kept page is still queued
    assert (str(store / "eee_mixed.pdf"), 1) in rows            # its own sheet stays queued
    assert (str(store / "eee_mixed.pdf"), 0) not in rows       # the duplicate page is not
    skipped = {r["page_index"]: r for d in queued["documents"]
               if d["source_pdf"] == str(store / "eee_mixed.pdf")
               for r in d.get("skipped_duplicate_pages") or []}
    assert skipped and skipped[0]["duplicate_of"] == "1_blueprints/bbb_rescan.pdf#p1"
    # the annotator still accepts the filtered queue
    queue = data_root / "queue.json"
    queue.write_text(json.dumps(queued), encoding="utf-8")
    session = LabelingSession(pdf=store / "aaa_set.pdf", blueprints_dir=store,
                              page_presence=queue, auto_proposals=False)
    assert session.page_presence


def test_build_manifest_skips_indexed_duplicate_pages(data_root):
    from blueprint_symbols.dataset_manifest import build_manifest
    from blueprint_symbols.label_schema import parse_page_ref
    store = _pdfs(data_root)
    _original, kept_pdf, duplicate = _raster_chain(store, "aaa")
    other = _sheet(store / "ddd_other.pdf", tag="ddd", pages=1, big_circle=True,
                   notes=_OTHER_NOTES)
    _label_one_page(kept_pdf, store, complete=True, empty=False)
    _label_one_page(duplicate, store, complete=True, empty=False)
    _label_one_page(other, store, complete=True, empty=False)
    _label_one_page(_original, store, complete=True, empty=False)
    _run_pass(data_root)
    index = DuplicatePageIndex.load(data_root / "duplicate_page_skip_index.json")
    pages = [str(p) for p in label_store.labeled_pages(store, index=False)["train"]]
    assert len(pages) == 4
    refs = [parse_page_ref(p) for p in pages]
    assert all(refs)
    manifest = build_manifest(pages, val_fraction=.2, test_fraction=.2,
                              duplicate_index=index)
    assert manifest["skipped_duplicate_pages"]
    skipped = {row["duplicate_of"] for row in manifest["skipped_duplicate_pages"]}
    # aaa_dup.pdf duplicates aaa.pdf page for page: a whole-document skip
    assert "1_blueprints/aaa.pdf" in skipped or "1_blueprints/aaa.pdf#p1" in skipped
    assert any("aaa_dup" in row["annotation"] for row in manifest["skipped_duplicate_pages"])
    assert any("duplicate page skip index" in w for w in manifest["warnings"])
    # Without the index both pages are in the manifest, as before.
    plain = build_manifest(pages, val_fraction=.2, test_fraction=.2)
    assert plain["skipped_duplicate_pages"] == []
    assert len(plain["source_images"]) == 4
    assert len(manifest["source_images"]) == 3


def test_absent_index_changes_no_enumeration(data_root, monkeypatch):
    store = _pdfs(data_root)
    original = _sheet(store / "aaa_set.pdf", tag="aaa", pages=2)
    other = _sheet(store / "ddd_other.pdf", tag="ddd", pages=1, big_circle=True)
    _raster_chain(store, "bbb")                            # bbb.pdf kept, bbb_dup.pdf skipped
    copy = store / "zzz_copy.pdf"
    copy.write_bytes(original.read_bytes())                # byte-identical copy
    # a mixed set: page 1 repeats aaa's page 1, page 2 is its own new sheet
    mixed = fitz.open()
    src = fitz.open(original)
    page = mixed.new_page(width=src[0].rect.width, height=src[0].rect.height)
    page.show_pdf_page(page.rect, src, 0)
    src.close()
    own = _sheet(store / "_eee_page2.pdf", tag="eee", pages=1, notes=_OTHER_NOTES)
    src = fitz.open(own)
    page = mixed.new_page(width=src[0].rect.width, height=src[0].rect.height)
    page.show_pdf_page(page.rect, src, 0)
    src.close()
    mixed.save(store / "eee_mixed.pdf")
    mixed.close()
    own.unlink()
    # No index anywhere: everything is enumerated, exactly as before.
    monkeypatch.delenv(INDEX_ENV, raising=False)
    sets = blueprint_sets(data_root, index=False)
    assert sorted(p.name for p in sets.training_pdfs()) == [
        "aaa_set.pdf", "bbb.pdf", "bbb_dup.pdf", "bbb_orig.pdf",
        "ddd_other.pdf", "eee_mixed.pdf", "zzz_copy.pdf"]
    assert len(pdf_page_entries(original, index=False)) == 2
    assert len(pdf_page_entries(copy, index=False)) == 2
    assert len(pdf_page_entries(store / "eee_mixed.pdf", index=False)) == 2
    pages = label_store.labeled_pages(store, index=False)
    assert pages["train"] == [] and pages["evaluation"] == []   # nothing labeled yet
    # With the index: duplicate pages and fully duplicate PDFs disappear.
    _run_pass(data_root, "--no-label-store")
    index = DuplicatePageIndex.load(data_root / "duplicate_page_skip_index.json")
    sets = blueprint_sets(data_root, index=index)
    assert [p.name for p in sets.training_pdfs()] == [
        "aaa_set.pdf", "bbb.pdf", "bbb_orig.pdf", "ddd_other.pdf", "eee_mixed.pdf"]
    for skipped in (copy, store / "bbb_dup.pdf"):
        assert sets.role(skipped) is None                  # skipped documents belong to neither set
    assert len(pdf_page_entries(original, index=index)) == 2
    assert pdf_page_entries(copy, index=index) == []      # fully duplicate: nothing enumerated
    assert pdf_page_entries(store / "bbb_dup.pdf", index=index) == []
    assert len(pdf_page_entries(store / "eee_mixed.pdf", index=index)) == 1   # its own sheet stays
    # Env-var opt-in reads the same index.
    monkeypatch.setenv(INDEX_ENV, str(data_root / "duplicate_page_skip_index.json"))
    assert from_env() is not None
    assert blueprint_sets(data_root).role(copy) is None
    assert pdf_page_entries(copy) == []


def test_labeled_pages_exclude_duplicate_pages(data_root, monkeypatch):
    store = _pdfs(data_root)
    _original, kept_pdf, duplicate = _raster_chain(store, "aaa")
    _label_one_page(kept_pdf, store, complete=True, empty=False)
    _label_one_page(duplicate, store, complete=True, empty=False)
    _run_pass(data_root)
    labels = sorted(store.rglob("*_labels.json"))
    assert len(labels) == 2
    without = label_store.labeled_pages(store, index=False)
    assert len(without["train"]) == 2
    monkeypatch.setenv(INDEX_ENV, str(data_root / "duplicate_page_skip_index.json"))
    with_index = label_store.labeled_pages(store)
    train = [str(p) for p in with_index["train"]]
    assert len(train) == 1
    assert "aaa_labels.json#p1" in train[0]                 # the kept page trains
    assert not any("aaa_dup" in str(p) for p in with_index["train"])


def test_annotator_hides_fully_duplicate_documents_and_marks_pages(data_root, monkeypatch):
    store = _pdfs(data_root)
    original = _sheet(store / "aaa_set.pdf", tag="aaa", pages=2)
    copy = store / "zzz_copy.pdf"
    copy.write_bytes(original.read_bytes())
    _raster_chain(store, "bbb")
    _run_pass(data_root, "--no-label-store")
    index = DuplicatePageIndex.load(data_root / "duplicate_page_skip_index.json")
    # The document picker never offers a fully duplicate drawing.
    shown = [p.name for p in openable_pdfs(store, index=index)]
    assert "aaa_set.pdf" in shown and "bbb.pdf" in shown
    assert "zzz_copy.pdf" not in shown and "bbb_dup.pdf" not in shown
    # A duplicate page carries its verdict (and the derived-empty provenance).
    session = LabelingSession(pdf=store / "bbb_dup.pdf", blueprints_dir=store,
                              auto_proposals=False, duplicate_index=index)
    state = session.page_state(0)
    assert state["duplicate"]["duplicate_of"] == "1_blueprints/bbb.pdf#p1"
    assert state["duplicate"]["verified_no_symbols_derived_from"] is None
    overview = session.page_overview()
    rows = {row["page"]: row for row in overview["pages"]}
    assert rows and all(row.get("duplicate_of") for row in rows.values())
    # Without the index the annotator behaves exactly as before.
    monkeypatch.delenv(INDEX_ENV, raising=False)
    plain = LabelingSession(pdf=store / "bbb_dup.pdf", blueprints_dir=store,
                            auto_proposals=False, duplicate_index=False)
    assert plain.page_state(0)["duplicate"] is None
    assert "zzz_copy.pdf" in [p.name for p in openable_pdfs(store, index=False)]


def test_partial_runs_are_cache_backed_and_limit_pdfs(data_root):
    _sheet(_pdfs(data_root) / "aaa_set.pdf", tag="aaa", pages=1)
    _sheet(_pdfs(data_root) / "bbb_set.pdf", tag="bbb", pages=1)
    output = data_root / "duplicate_page_skip_index.json"
    cache = data_root / "cache.json"
    args = ["--data-root", str(data_root), "--output", str(output),
            "--cache", str(cache), "--no-label-store"]
    dedup.main(args + ["--pdfs", str(_pdfs(data_root) / "aaa_set.pdf")])
    first = json.loads(output.read_text())
    assert set(first["pages"]) == {"1_blueprints/aaa_set.pdf#p1"}
    # A rerun reuses the cached fingerprints for the same PDF (no re-render),
    # and --limit caps the not-yet-cached PDFs of a new run.
    dedup.main(args + ["--limit", "1"])
    second = json.loads(output.read_text())
    assert set(second["pages"]) == {"1_blueprints/aaa_set.pdf#p1", "1_blueprints/bbb_set.pdf#p1"}
    assert second["summary"]["pdfs_from_cache"] == 1
    assert second["summary"]["pdfs_scanned"] == 1