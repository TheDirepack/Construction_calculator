"""Splitter + reconciler: chunk a synthetic PDF on local rclone paths, then merge
a fake chunk-keyed review back onto the original pages."""
import json
import subprocess
import sys
from pathlib import Path

import pymupdf
import pytest

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO))

SPLIT = REPO / "scripts_split_large_pdfs.py"
RECONCILE = REPO / "scripts_reconcile_split_labels.py"


def make_pdf(path: Path, pages: int) -> None:
    doc = pymupdf.open()
    for number in range(pages):
        page = doc.new_page(width=612, height=792)
        page.insert_text((72, 72), f"page {number + 1}")
        page.draw_rect(pymupdf.Rect(100, 100, 500, 700), color=(0, 0, 0), width=1.5)
        for row in range(12):
            page.insert_text((72, 120 + row * 24), f"line {row} of page {number + 1}")
    doc.save(str(path))
    doc.close()


def run(script: Path, *args: str) -> dict:
    out = subprocess.run([sys.executable, str(script), *args],
                         capture_output=True, text=True)
    assert out.returncode == 0, out.stderr
    return json.loads(out.stdout.strip().splitlines()[-1])


def run_env(script: Path, env_extra: dict, *args: str) -> dict:
    import os
    env = {**os.environ, **env_extra}
    out = subprocess.run([sys.executable, str(script), *args],
                         capture_output=True, text=True, env=env)
    assert out.returncode == 0, out.stderr
    return json.loads(out.stdout.strip().splitlines()[-1])


def test_split_and_reconcile(tmp_path: Path) -> None:
    src = tmp_path / "src"
    out = tmp_path / "chunks"
    src.mkdir()
    make_pdf(src / "sample.pdf", pages=25)

    report = run(SPLIT, "--remote", str(src), "--out-remote", str(out),
                 "--max-mb", "0.001", "--target-mb", "0.02",
                 "--state", str(tmp_path / "state.json"))
    assert report["split_this_run"] == 1

    manifest = json.loads((out / "split_manifest.json").read_text())
    entries = manifest["chunks"]
    assert sum(len(e["original_pages"]) for e in entries) == 25
    assert sorted(p for e in entries for p in e["original_pages"]) == list(range(1, 26))
    for entry in entries:
        assert entry["chunk_size_bytes"] > 0
        chunk = pymupdf.open(out / entry["chunk_file"])
        assert chunk.page_count == len(entry["original_pages"])
        chunk.close()

    again = run(SPLIT, "--remote", str(src), "--out-remote", str(out),
                "--max-mb", "0.001", "--target-mb", "0.02",
                "--state", str(tmp_path / "state.json"))
    assert again["split_this_run"] == 0          # idempotent resume

    labels = tmp_path / "labels"
    labels.mkdir()
    second = entries[1]
    (labels / f"{second['chunk_file'][:-4]}_{'a' * 12}_manual_gemini.json").write_text(
        json.dumps({
            "source_file": "sample.pdf",
            "render_dpi": 150, "max_pixels": 50000000,
            "devices": [{"box_px_tl": [100.0, 100.0, 140.0, 120.0],
                         "pdf_page": 2, "device_type": "receptacle",
                         "subtype": "duplex"}]}))
    (labels / f"sample_{'b' * 12}_manual_gemini.json").write_text(
        json.dumps({"source_file": "sample.pdf", "render_dpi": 150,
                    "max_pixels": 50000000,
                    "devices": [{"box_px_tl": [100.0, 100.0, 140.0, 120.0],
                                 "pdf_page": 3, "device_type": "receptacle",
                                 "subtype": "duplex"}]}))

    report = run(RECONCILE, "--chunks-remote", str(out),
                 "--labels-remote", str(labels),
                 "--out-remote", str(tmp_path / "reconciled"),
                 "--source-remote", str(src))
    assert report["chunk_labels"] == 1
    merged = json.loads((tmp_path / "reconciled" / "sample_reconciled.json").read_text())
    assert merged["source_file"] == "sample.pdf"
    pages = sorted(d["pdf_page"] for d in merged["devices"])
    original = second["original_pages"]
    assert pages == [3, original[1]]              # chunk page 2 -> original page
    assert merged["devices"][0]["from_chunk"].startswith("sample__part")
    box = next(d for d in merged["devices"] if d["pdf_page"] == original[1])
    assert box["box_px_tl"] == [100.0, 100.0, 140.0, 120.0]   # 1:1 geometry


def test_pypdf_backend(tmp_path: Path) -> None:
    src = tmp_path / "src2"
    out = tmp_path / "chunks2"
    src.mkdir()
    make_pdf(src / "sample.pdf", pages=12)
    report = run_env(SPLIT, {"SPLIT_FORCE_PYPDF": "1"},
                     "--remote", str(src), "--out-remote", str(out),
                     "--max-mb", "0.001", "--target-mb", "0.03",
                     "--state", str(tmp_path / "state2.json"))
    assert report["split_this_run"] == 1
    manifest = json.loads((out / "split_manifest.json").read_text())
    entries = manifest["chunks"]
    assert sum(len(e["original_pages"]) for e in entries) == 12
    assert all(e.get("backend") == "pypdf" for e in entries)
    for entry in entries:
        chunk = pymupdf.open(out / entry["chunk_file"])
        assert chunk.page_count == len(entry["original_pages"])
        chunk.close()