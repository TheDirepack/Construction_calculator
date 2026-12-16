"""Merge label data written against split chunks back onto the original PDFs.

The Drive-side labeling runs on the page chunks produced by
``scripts_split_large_pdfs.py`` (whole PDFs over ~10 MB cannot be opened there),
so review files arrive keyed by chunk: their ``pdf_page`` counts pages inside the
chunk and their boxes are in the chunk render's pixel space. This script reads the
split manifest, maps every chunk page back to the original document's page number,
rescales boxes when the chunk's render parameters differ from the original's, and
writes one merged review file per source document.

    python scripts_reconcile_split_labels.py \
        --chunks-remote blueprint-inkling:inputs/1_blueprints_chunks \
        --labels-remote blueprint-inkling:review \
        --out-remote   blueprint-inkling:reconciled \
        [--source NAME ...] [--dry-run]

Output (one JSON per source document, same device schema as the review files):

    {"source_file": "01-21301-plans.pdf",
     "source_pdf_sha256": "...",
     "render_dpi": 150, "max_pixels": 50000000,
     "source_parts": ["01-21301-plans__part38_p501-p522.pdf", ...],
     "devices": [{"box_px_tl": [...], "pdf_page": 507,
                  "device_type": ..., "from_chunk": "..."}, ...]}

* Whole-document review files (not chunk-based) pass through unchanged and merge
  with the chunk-derived ones.
* Duplicate boxes (same page, same device, IoU >= 0.5) are merged; the newest
  upload wins.
* Box scaling only downloads the source PDF when the chunk's render_dpi/max_pixels
  differ from the original's; with identical render parameters the geometry is 1:1.
"""
from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import pymupdf

sys.path.insert(0, str(Path(__file__).resolve().parent))
from blueprint_symbols.rendering import DEFAULT_PAGE_DPI, MAX_PAGE_PIXELS  # noqa: E402

MANIFEST_NAME = "split_manifest.json"
TAG_RE = re.compile(r"^(?P<base>.+)_(?P<sha>[0-9a-f]{12})_.*$")


def rclone_json(args: list[str]) -> list | dict:
    return json.loads(subprocess.run(["rclone", "lsjson", *args], check=True,
                                     capture_output=True).stdout)


def rclone_cat(path: str) -> bytes:
    return subprocess.run(["rclone", "cat", path], check=True,
                          capture_output=True).stdout


def rclone_rcat(path: str, data: bytes) -> None:
    subprocess.run(["rclone", "rcat", path], check=True, input=data)


def load_manifest(chunks_remote: str) -> dict[str, dict]:
    manifest = json.loads(rclone_cat(f"{chunks_remote}/{MANIFEST_NAME}"))
    return {entry["chunk_file"][:-4]: entry for entry in manifest["chunks"]}


def label_files(labels_remote: str) -> list[dict]:
    rows = rclone_json([labels_remote, "-R", "--files-only"])
    return [r for r in rows if not r.get("IsDir") and r["Name"].endswith(".json")
            and r["Name"] != MANIFEST_NAME]


def parse_review_name(name: str) -> str:
    """Review filename -> the document/chunk stem its boxes belong to."""
    stem = name[:-5]
    match = TAG_RE.match(stem)
    return match.group("base") if match else stem


def render_factor(source_pdf: bytes, original_page: int, dpi: float,
                  max_pixels: int) -> float:
    """Original-render pixels per chunk-render pixel for one page."""
    with pymupdf.open(stream=source_pdf, filetype="pdf") as doc:
        page = doc[original_page - 1]
        width, height = float(page.rect.width), float(page.rect.height)
    scale = min(1.0, dpi / 72.0) if not max_pixels else min(
        dpi / 72.0, (max_pixels / max(1.0, width * height)) ** 0.5)
    chunk_px = max(1.0, width * scale)
    default_scale = min(1.0, DEFAULT_PAGE_DPI / 72.0) if not MAX_PAGE_PIXELS else min(
        DEFAULT_PAGE_DPI / 72.0, (MAX_PAGE_PIXELS / max(1.0, width * height)) ** 0.5)
    orig_px = max(1.0, width * default_scale)
    return orig_px / chunk_px


def iou(a: list[float], b: list[float]) -> float:
    x0, y0 = max(a[0], b[0]), max(a[1], b[1])
    x1, y1 = min(a[2], b[2]), min(a[3], b[3])
    inter = max(0.0, x1 - x0) * max(0.0, y1 - y0)
    area_a = max(0.0, a[2] - a[0]) * max(0.0, a[3] - a[1])
    area_b = max(0.0, b[2] - b[0]) * max(0.0, b[3] - b[1])
    union = area_a + area_b - inter
    return inter / union if union else 0.0


def merge_devices(devices: list[dict]) -> list[dict]:
    """Deduplicate on (page, device, IoU>=0.5); oldest upload first, newest wins."""
    kept: list[dict] = []
    for device in sorted(devices, key=lambda d: d.get("_uploaded", "")):
        box = device.get("box_px_tl")
        dup = any(d["pdf_page"] == device["pdf_page"]
                  and (d.get("device_type"), d.get("subtype")) ==
                  (device.get("device_type"), device.get("subtype"))
                  and box and d.get("box_px_tl")
                  and iou(d["box_px_tl"], box) >= 0.5
                  for d in kept)
        if not dup:
            kept.append(device)
    return [{k: v for k, v in d.items() if not k.startswith("_")} for d in kept]


def load_json_tolerant(name: str, blob: bytes) -> dict:
    """Parse a label file; tolerate concatenated JSON documents (a newer version
    appended to the same Drive file) by keeping the last complete document."""
    try:
        return json.loads(blob)
    except json.JSONDecodeError:
        decoder = json.JSONDecoder()
        text = blob.decode("utf-8", "replace")
        docs = []
        index = 0
        while index < len(text):
            try:
                doc, end = decoder.raw_decode(text, index)
            except json.JSONDecodeError:
                break
            docs.append(doc)
            index = end
            while index < len(text) and text[index] in " \t\r\n":
                index += 1
        if not docs:
            raise
        print(f"warning: {name} holds {len(docs)} concatenated JSON documents; "
              f"using the last", file=sys.stderr)
        return docs[-1]


def fetch_labels(labels_remote: str, labels: list[dict], only: set[str] | None = None,
                 workers: int = 12) -> dict[str, dict]:
    """Download label files in parallel -> {name: row+review}.

    ``only`` limits the download to the given file names (None = all); used to skip
    whole-document reviews that no chunk-derived label merges with.
    """
    wanted = [row for row in labels if only is None or row["Name"] in only]

    def one(row: dict) -> tuple[str, dict]:
        name = row["Name"]
        review = load_json_tolerant(name, rclone_cat(f"{labels_remote}/{name}"))
        return name, {**row, "review": review}

    with ThreadPoolExecutor(max_workers=workers) as pool:
        return dict(pool.map(one, wanted))


def reconcile(args) -> None:
    chunks = load_manifest(args.chunks_remote)
    all_rows = label_files(args.labels_remote)
    # Pass 1: chunk-keyed labels only (the ones that actually change on merge).
    chunk_names = {row["Name"] for row in all_rows
                   if parse_review_name(row["Name"]) in chunks}
    labels = fetch_labels(args.labels_remote, all_rows, only=chunk_names)
    chunked_sources = set()
    for name, row in labels.items():
        entry = chunks.get(parse_review_name(name))
        if entry and (not args.source or entry["source_file"] in args.source):
            chunked_sources.add(entry["source_file"])
    # Pass 2: whole-document reviews, but only for sources that have chunk content.
    extra_names = {row["Name"] for row in all_rows
                   if row["Name"] not in labels
                   and f"{parse_review_name(row['Name'])}.pdf" in chunked_sources}
    labels.update(fetch_labels(args.labels_remote, all_rows, only=extra_names))
    stats = {"chunk_labels": len(chunk_names), "whole_doc_merged": len(extra_names),
             "total_labels_considered": len(labels),
             "chunk_sources": len(chunked_sources)}
    by_source: dict[str, dict] = {}
    source_cache: dict[str, bytes] = {}

    for name, row in labels.items():
        uploaded = row.get("ModTime", "")
        stem = parse_review_name(name)
        entry = chunks.get(stem)
        review = row["review"]

        if entry is None:
            source = f"{stem}.pdf"
            if args.source and source not in args.source:
                continue
            devices = [{**box, "_uploaded": uploaded}
                       for box in review.get("devices") or [] if box.get("pdf_page")]
            sha = review.get("source_pdf_sha256")
            parts: set[str] = set()
        else:
            source = entry["source_file"]
            if args.source and source not in args.source:
                continue
            sha = entry["source_pdf_sha256"]
            pages = entry["original_pages"]
            dpi = float(review.get("render_dpi") or DEFAULT_PAGE_DPI)
            max_px = int(review.get("max_pixels") or MAX_PAGE_PIXELS)
            factor = 1.0
            if (dpi, max_px) != (float(DEFAULT_PAGE_DPI), int(MAX_PAGE_PIXELS)):
                if source not in source_cache:
                    source_cache[source] = rclone_cat(f"{args.source_remote}/{source}")
                factor = render_factor(source_cache[source],
                                       pages[0], dpi, max_px)
            devices = []
            for box in review.get("devices") or []:
                cpage = box.get("pdf_page")
                if not cpage or cpage > len(pages):
                    continue
                out = {**box, "pdf_page": pages[cpage - 1],
                       "from_chunk": entry["chunk_file"], "_uploaded": uploaded}
                coords = box.get("box_px_tl") or box.get("bbox_px")
                if coords:
                    out["box_px_tl"] = [round(v * factor, 2) for v in coords]
                    out.pop("bbox_px", None)
                devices.append(out)
            parts = {entry["chunk_file"]}

        stats.setdefault("boxes_merged", 0)
        stats["boxes_merged"] += len(devices)
        slot = by_source.setdefault(source, {"sha": sha, "parts": set(),
                                             "devices": []})
        slot["sha"] = sha or slot["sha"]
        slot["parts"] |= parts
        slot["devices"].extend(devices)

    for source, payload in by_source.items():
        payload["devices"] = merge_devices(payload["devices"])

    for source, payload in sorted(by_source.items()):
        if not payload["parts"] and not args.include_whole_doc:
            continue                       # pass-through review, nothing to merge
        merged = {
            "source_file": source,
            "source_pdf_sha256": payload["sha"],
            "render_dpi": DEFAULT_PAGE_DPI,
            "max_pixels": MAX_PAGE_PIXELS,
            "source_parts": sorted(payload["parts"]),
            "generated_by": "scripts_reconcile_split_labels.py",
            "devices": payload["devices"],
        }
        out_name = f"{source[:-4]}_reconciled.json"
        if args.dry_run:
            print(f"would write {out_name}: {len(payload['devices'])} devices from "
                  f"{len(payload['parts'])} part(s)")
        else:
            rclone_rcat(f"{args.out_remote}/{out_name}",
                        json.dumps(merged, indent=1).encode())
            print(f"wrote {out_name}: {len(payload['devices'])} devices, "
                  f"{len(payload['parts'])} part(s)", file=sys.stderr)
    print(json.dumps({**stats, "sources": len(by_source)}))


def main() -> None:
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--chunks-remote", required=True,
                        help="rclone path holding split_manifest.json")
    parser.add_argument("--labels-remote", required=True, help="rclone path of review/*.json")
    parser.add_argument("--out-remote", required=True)
    parser.add_argument("--source-remote", default="blueprint-inkling:inputs/1_blueprints",
                        help="where the original PDFs live (read only when scaling differs)")
    parser.add_argument("--source", action="append", default=[],
                        help="only reconcile this source file (repeatable)")
    parser.add_argument("--include-whole-doc", action="store_true",
                        help="also write sources whose reviews are all whole-document "
                             "(pass-through); by default only sources with chunk-derived "
                             "labels get a merged file")
    parser.add_argument("--dry-run", action="store_true")
    reconcile(parser.parse_args())


if __name__ == "__main__":
    main()