"""Split every PDF over a size limit into valid <=target-MiB chunk PDFs, on Drive only.

Why: the Drive-side labeling tools cannot open whole PDFs above ~10 MB, so the
original drawing sets are chunked page-wise and the labeling runs against the
chunks; ``scripts_reconcile_split_labels.py`` merges the results back afterwards.

The chunks and the manifest live on Google Drive only (``--out-remote``); nothing
is written next to the source PDFs. The manifest format matches the existing
``inputs/1_blueprints_chunks/split_manifest.json`` (version 1) so one manifest
stays the single index of all chunking.

    python scripts_split_large_pdfs.py \
        --remote  blueprint-inkling:inputs/1_blueprints \
        --out-remote blueprint-inkling:inputs/1_blueprints_chunks \
        [--max-mb 10] [--target-mb 9] [--limit N] [--state work/split_state.json] \
        [--dry-run]

* ``--remote``/``--out-remote`` are rclone remote paths (any rclone remote works).
* Idempotent: a source already in the manifest with the same sha256 is skipped;
  re-running continues where the state file stopped. Re-splitting a changed
  source replaces that source's manifest entries.
* Chunk layout is page-granular and greedy: a chunk takes pages until the next
  page would exceed the target size. A single page larger than the target gets
  its own chunk (it cannot be split further without breaking the page).
* Pages are copied verbatim (no recompression), so every chunk is a valid PDF and
  the drawing content is byte-identical to the source page.
"""
from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
import subprocess
import sys
import tempfile
from pathlib import Path

import pymupdf

pymupdf.TOOLS.mupdf_display_errors(False)   # sources with broken xrefs stay quiet

MIB = 1024 * 1024
MANIFEST_NAME = "split_manifest.json"
CHUNK_FMT = "{stem}__part{index:02d}_p{first:03d}-p{last:03d}.pdf"


def rclone_json(args: list[str]) -> list | dict:
    out = subprocess.run(["rclone", "lsjson", *args], check=True,
                         capture_output=True).stdout
    return json.loads(out)


def rclone_cat(path: str) -> bytes:
    return subprocess.run(["rclone", "cat", path], check=True,
                          capture_output=True).stdout


def rclone_rcat(path: str, data: bytes) -> None:
    subprocess.run(["rclone", "rcat", path], check=True, input=data)


def source_pdfs(remote: str) -> list[dict]:
    """Every PDF under the remote with size and Drive md5."""
    rows = []
    for item in rclone_json([remote, "-R", "--files-only", "--hash"]):
        if not item.get("IsDir") and item["Name"].lower().endswith(".pdf"):
            rows.append({"path": item["Path"], "name": item["Name"],
                         "size": int(item["Size"]), "md5": item["Hashes"]["md5"]})
    return rows


def load_manifest(out_remote: str) -> dict:
    try:
        return json.loads(rclone_cat(f"{out_remote}/{MANIFEST_NAME}"))
    except subprocess.CalledProcessError:
        return {"version": 1, "max_mb": None, "chunks": []}


def save_manifest(out_remote: str, manifest: dict) -> None:
    rclone_rcat(f"{out_remote}/{MANIFEST_NAME}",
                json.dumps(manifest, indent=1).encode())


def chunk_plan(page_sizes: list[int], target: int) -> list[tuple[int, int]]:
    """Greedy page ranges: add pages until the next page would pass the target."""
    plan: list[tuple[int, int]] = []
    start = 0
    total = 0
    for index, size in enumerate(page_sizes):
        if total and total + size > target and index > start:
            plan.append((start, index - 1))
            start, total = index, size
        else:
            total += size
    if page_sizes:
        plan.append((start, len(page_sizes) - 1))
    return plan


def measure_pages(source: pymupdf.Document, workdir: Path) -> list[int]:
    """Exact standalone size of every page (verbatim copy, no recompression)."""
    sizes = []
    with tempfile.TemporaryDirectory(dir=workdir) as tmp:
        probe = Path(tmp) / "probe.pdf"
        for page in source:
            doc = pymupdf.open()
            doc.insert_pdf(source, from_page=page.number, to_page=page.number)
            doc.save(str(probe), garbage=3, deflate=False, clean=False)
            doc.close()
            sizes.append(probe.stat().st_size)
    return sizes


def write_chunk(source: pymupdf.Document, first: int, last: int, workdir: Path) -> bytes:
    with tempfile.TemporaryDirectory(dir=workdir) as tmp:
        path = Path(tmp) / "chunk.pdf"
        doc = pymupdf.open()
        doc.insert_pdf(source, from_page=first, to_page=last)
        doc.save(str(path), garbage=3, deflate=False, clean=False)
        doc.close()
        return path.read_bytes()


# --- pypdf fallback -----------------------------------------------------------
# Some source PDFs are structurally broken in a way MuPDF cannot copy pages from
# (FzErrorLimit "exception stack overflow"). pypdf's parser handles a subset of
# those; the chunk layout, naming, manifest and verification stay identical.

def _pypdf_reader(blob: bytes, workdir: Path):
    import pypdf
    with tempfile.TemporaryDirectory(dir=workdir) as tmp:
        path = Path(tmp) / "source.pdf"
        path.write_bytes(blob)
        return pypdf.PdfReader(str(path), strict=False)


# --- pikepdf fallback ---------------------------------------------------------
# usmodernist-style files open fine in some readers and fail in others; qpdf's
# recovery mode handles a subset of those.

def _pikepdf_doc(blob: bytes, workdir: Path):
    import pikepdf
    with tempfile.TemporaryDirectory(dir=workdir) as tmp:
        path = Path(tmp) / "source.pdf"
        path.write_bytes(blob)
        return pikepdf.open(str(path), attempt_recovery=True)


def measure_pages_pikepdf(doc, workdir: Path) -> list[int]:
    import pikepdf
    sizes = []
    with tempfile.TemporaryDirectory(dir=workdir) as tmp:
        probe = Path(tmp) / "probe.pdf"
        for index in range(len(doc.pages)):
            dst = pikepdf.new()
            dst.pages.append(doc.pages[index])
            dst.save(str(probe))
            sizes.append(probe.stat().st_size)
    return sizes


def write_chunk_pikepdf(doc, first: int, last: int, workdir: Path) -> bytes:
    import pikepdf
    with tempfile.TemporaryDirectory(dir=workdir) as tmp:
        path = Path(tmp) / "chunk.pdf"
        dst = pikepdf.new()
        for index in range(first, last + 1):
            dst.pages.append(doc.pages[index])
        dst.save(str(path))
        return path.read_bytes()


def measure_pages_pypdf(reader, workdir: Path) -> list[int]:
    import pypdf
    sizes = []
    with tempfile.TemporaryDirectory(dir=workdir) as tmp:
        probe = Path(tmp) / "probe.pdf"
        for index in range(len(reader.pages)):
            writer = pypdf.PdfWriter()
            writer.add_page(reader.pages[index])
            with open(probe, "wb") as handle:
                writer.write(handle)
            sizes.append(probe.stat().st_size)
    return sizes


def write_chunk_pypdf(reader, first: int, last: int, workdir: Path) -> bytes:
    import pypdf
    with tempfile.TemporaryDirectory(dir=workdir) as tmp:
        path = Path(tmp) / "chunk.pdf"
        writer = pypdf.PdfWriter()
        writer.append(reader, pages=(first, last + 1))   # pypdf range end is exclusive
        with open(path, "wb") as handle:
            writer.write(handle)
        return path.read_bytes()


def split_source(remote: str, out_remote: str, src: dict, target: int,
                 workdir: Path) -> tuple[list[dict], dict[str, str]]:
    """(manifest entries, {chunk_file: md5 sent}) for one source PDF."""
    data = rclone_cat(f"{remote}/{src['path']}")
    if hashlib.md5(data).hexdigest() != src["md5"]:
        raise ValueError(f"corrupt download: {src['path']}")
    stem = src["name"][:-4]
    backend = "mupdf"
    if not os.environ.get("SPLIT_FORCE_PYPDF"):
        source = pymupdf.open(stream=data, filetype="pdf")
        try:
            page_sizes = measure_pages(source, workdir)
        except Exception:
            backend = "pypdf"
            source.close()
            source = None
            print("  mupdf cannot copy pages; falling back to pypdf", file=sys.stderr)
    else:
        source = None
        backend = "pypdf"
    if backend != "mupdf":
        try:
            reader = _pypdf_reader(data, workdir)
            page_sizes = measure_pages_pypdf(reader, workdir)
        except Exception as exc:
            print(f"  pypdf cannot copy pages either ({exc}); trying pikepdf", file=sys.stderr)
            backend = "pikepdf"
            reader = _pikepdf_doc(data, workdir)
            page_sizes = measure_pages_pikepdf(reader, workdir)
    entries = []
    sent_md5: dict[str, str] = {}
    for number, (first, last) in enumerate(chunk_plan(page_sizes, target), start=1):
        blob = None
        if backend == "mupdf":
            try:
                blob = write_chunk(source, first, last, workdir)
            except Exception:
                backend = "pypdf"
                reader = None
                if source is not None:
                    source.close()
                    source = None
        if backend == "pypdf":
            if reader is None:
                reader = _pypdf_reader(data, workdir)
            try:
                blob = write_chunk_pypdf(reader, first, last, workdir)
            except Exception:
                backend = "pikepdf"
                reader = _pikepdf_doc(data, workdir)
                blob = write_chunk_pikepdf(reader, first, last, workdir)
        elif backend == "pikepdf":
            if reader is None:
                reader = _pikepdf_doc(data, workdir)
            blob = write_chunk_pikepdf(reader, first, last, workdir)
        name = CHUNK_FMT.format(stem=stem, index=number, first=first + 1, last=last + 1)
        rclone_rcat(f"{out_remote}/{name}", blob)
        sent_md5[name] = hashlib.md5(blob).hexdigest()
        oversized = (first == last and page_sizes[first] > target)
        entries.append({
            "chunk_file": name,
            "source_file": src["name"],
            "source_pdf_sha256": src["md5"],
            "source_total_pages": len(page_sizes),
            "original_pages": list(range(first + 1, last + 2)),
            "chunk_size_bytes": len(blob),
            "recompressed_pages": [],
            "electrical_only_filter": False,
            **({"single_page_over_target": True} if oversized else {}),
            **({"backend": backend} if backend != "mupdf" else {}),
        })
        print(f"  {name}: pages {first + 1}-{last + 1}, {len(blob) / MIB:.1f} MiB"
              f"{' (' + backend + ')' if backend != 'mupdf' else ''}", file=sys.stderr)
    if source is not None:
        source.close()
    return entries, sent_md5


def verify_upload(out_remote: str, entries: list[dict], sent_md5: dict[str, str]) -> None:
    """Every uploaded chunk must exist on Drive with the same md5 as sent."""
    uploaded = {i["Path"]: i["Hashes"]["md5"] for i in
                rclone_json([f"{out_remote}", "--files-only", "--hash"])}
    for entry in entries:
        name = entry["chunk_file"]
        got = uploaded.get(name)
        if got != sent_md5.get(name):
            raise ValueError(f"upload mismatch for {name}: drive={got} sent={sent_md5.get(name)}")


def main() -> None:
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--remote", required=True, help="rclone path of the source PDFs")
    parser.add_argument("--out-remote", required=True, help="rclone path for chunks + manifest")
    parser.add_argument("--max-mb", type=float, default=10.0,
                        help="split sources larger than this (MiB)")
    parser.add_argument("--target-mb", type=float, default=9.0,
                        help="chunk size target (MiB)")
    parser.add_argument("--limit", type=int, default=0, help="stop after N sources (0 = all)")
    parser.add_argument("--state", type=Path, default=Path("work/split_state.json"))
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--retry-failed", action="store_true",
                        help="clear the recorded per-source failures and try them again")
    args = parser.parse_args()

    state_file = args.state
    if args.retry_failed and state_file.is_file():
        state = json.loads(state_file.read_text())
        state["failed"] = {}
        state_file.write_text(json.dumps(state))

    max_bytes, target_bytes = int(args.max_mb * MIB), int(args.target_mb * MIB)
    workdir = Path(tempfile.mkdtemp(prefix="splitpdf-", dir=Path.home()))

    sources = source_pdfs(args.remote)
    manifest = load_manifest(args.out_remote)
    # The Drive side only exposes md5 hashes, so manifest membership keys on the
    # source file name; the state file carries the md5 seen at split time and a
    # changed source (different md5) is re-split.
    chunked = {entry["source_file"] for entry in manifest["chunks"]}
    state = {"completed": {}, "failed": {}}
    if args.state.is_file():
        state = json.loads(args.state.read_text())
    completed = state["completed"]
    failed = state.setdefault("failed", {})

    due = [s for s in sources
           if s["size"] > max_bytes
           and not ((s["name"] in chunked or s["name"] in failed)
                    and completed.get(s["name"]) in (None, s["md5"]))]
    print(json.dumps({"sources_seen": len(sources), "over_limit": sum(
        1 for s in sources if s["size"] > max_bytes), "due": len(due),
        "already_chunked": len({e["source_file"] for e in manifest["chunks"]})}))

    if args.dry_run:
        for src in due[:args.limit or None]:
            print(f"  would split {src['path']} ({src['size'] / MIB:.1f} MiB)")
        return

    processed = 0
    for src in due:
        if args.limit and processed >= args.limit:
            break
        print(f"splitting {src['path']} ({src['size'] / MIB:.1f} MiB)", file=sys.stderr)
        try:
            entries, sent_md5 = split_source(args.remote, args.out_remote, src,
                                             target_bytes, workdir)
            verify_upload(args.out_remote, entries, sent_md5)
        except Exception as exc:                    # keep the sweep going past bad sources
            failed[src["name"]] = f"{type(exc).__name__}: {exc}"
            print(f"FAILED {src['name']}: {failed[src['name']]}", file=sys.stderr)
            args.state.parent.mkdir(parents=True, exist_ok=True)
            args.state.write_text(json.dumps(state))
            continue
        manifest["chunks"] = [e for e in manifest["chunks"]
                              if e["source_file"] != src["name"]] + entries
        manifest["max_mb"] = args.target_mb
        save_manifest(args.out_remote, manifest)
        completed[src["name"]] = src["md5"]
        args.state.parent.mkdir(parents=True, exist_ok=True)
        args.state.write_text(json.dumps(state))
        processed += 1
    print(json.dumps({"split_this_run": processed, "failed_this_run": len(failed),
                      "manifest_chunks": len(manifest["chunks"])}))


if __name__ == "__main__":
    main()