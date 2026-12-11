#!/usr/bin/env python3
"""Run a resumable queue of blueprint PDFs against the notebook's local Inkling server."""
from __future__ import annotations

import argparse
import json
import shutil
import tempfile
from pathlib import Path
from types import SimpleNamespace

import requests
from PIL import Image, ImageDraw

from annotator.web import cached_sha256, default_out_dir
from blueprint_symbols.inkling_segmentation import Segmenter
from blueprint_symbols.inkling_training import export_labels
from blueprint_symbols.page_detector import get_cached_detector
from blueprint_symbols.sam_resume import atomic_write_json
from scripts_label_pdf_inkling import (
    MODEL,
    YOLO_CHECKPOINT_SUFFIX,
    YOLO_PIPELINE_REVISION,
    Inkling,
    image_part,
    run,
)


def load_json(path: Path, default=None):
    if not path.is_file():
        return default
    return json.loads(path.read_text(encoding="utf-8"))


def pdf_queue(root: Path, state: dict, pipeline_revision: int = 1) -> list[Path]:
    folder = root / "inputs"
    pdfs = []
    for path in folder.rglob("*"):
        relative = path.relative_to(folder).as_posix()
        if not path.is_file() or path.suffix.lower() != ".pdf" or relative.startswith("."):
            continue
        stat = path.stat()
        completed = state.get(relative)
        if (completed and completed["stamp"] == [stat.st_size, stat.st_mtime_ns]
                and completed.get("pipeline_revision", 1) == pipeline_revision
                and (root / "review" / completed["output"]).is_file()):
            continue
        pdfs.append(path)
    return sorted(pdfs, key=lambda p: (
        not p.with_name(f"{p.stem}_labels.json").is_file(), str(p).casefold(),
    ))


def snapshot_labels(root: Path, pdf: Path, sha: str) -> Path | None:
    folder = root / "state" / "labels"
    snapshot = folder / f"{sha}.json"
    if snapshot.is_file():
        return snapshot
    candidates = [pdf.with_name(f"{pdf.stem}_labels.json"),
                  *sorted(default_out_dir(pdf, sha).glob("*_labels.json"))]
    source = next((path for path in candidates if path.is_file()), None)
    if source is None:
        return None
    data = load_json(source)
    if not isinstance(data, dict) or not isinstance(data.get("pages"), dict):
        raise TypeError(f"Invalid label file {source.name}")
    if any(page.get("source_pdf_sha256") != sha for page in data["pages"].values()):
        raise ValueError(f"Labels in {source.name} belong to a different PDF revision")
    atomic_write_json(snapshot, data)
    return snapshot


def probe(model: Inkling) -> None:
    image = Image.new("RGB", (96, 96), "white")
    ImageDraw.Draw(image).rectangle((24, 24, 72, 72), outline="black", width=4)
    result = model.read(
        'Look at the image. Return one JSON object with key "shape" and the lowercase name '
        "of the four-sided figure shown. Return JSON only.", [image_part(image)],
    )
    if result.get("shape") not in ("square", "rectangle"):
        raise ValueError(f"Inkling failed the multimodal smoke test: {result}")


def publish_checkpoints(root: Path) -> int:
    """Make finished pages available for review even when a runtime stops mid-PDF."""
    count = 0
    for path in sorted((root / "review").glob("*.json*.partial")):
        data = load_json(path)
        if not data or not data.get("page_results"):
            continue
        output = path.with_name(path.name.removesuffix(".partial").removesuffix(".sam2")
                                .removesuffix(".hybrid").removesuffix(".yolo").removesuffix(".yolo-feedback")
                                .removesuffix(".yolo-vision"))
        old = load_json(output, {})
        old_revision = old.get("pipeline_revision", 1)
        revision = data.get("pipeline_revision", 1)
        if (old_revision > revision or old_revision == revision
                and not old.get("coverage_limit") and old.get("page_results")):
            continue
        data.pop("gallery", None)
        data["coverage_limit"] = "Only checkpointed pages have been scanned"
        atomic_write_json(output, data)
        count += 1
    return count


def process_queue(root: Path, scratch: Path, model: Inkling, *, workers: int,
                  segmenter: Segmenter | None = None, detector=None) -> dict:
    ledger_path = root / "state" / "complete.json"
    completed = load_json(ledger_path, {})
    revision = YOLO_PIPELINE_REVISION if detector else 2 if segmenter else 1
    pdfs = pdf_queue(root, completed, revision)
    summary = {"queued": len(pdfs), "completed": 0, "failures": {}}
    if not pdfs:
        return summary
    probe(model)
    if segmenter:
        segmenter.masks(Image.new("RGB", (128, 128), "white"))
    for pdf in pdfs:
        relative = pdf.relative_to(root / "inputs").as_posix()
        try:
            with tempfile.TemporaryDirectory(prefix="inkling-", dir=scratch) as folder:
                staged = Path(folder) / pdf.name
                before = pdf.stat()
                shutil.copyfile(pdf, staged)
                after = pdf.stat()
                stamp = [after.st_size, after.st_mtime_ns]
                if stamp != [before.st_size, before.st_mtime_ns]:
                    raise ValueError("PDF changed during staging")
                sha = cached_sha256(staged)
                tag = f"_v{revision}" if detector else ""
                output = root / "review" / f"{pdf.stem}_{sha[:12]}{tag}.json"
                old = load_json(output, {})
                page_range = old.get("page_range", [])
                finished = (old.get("source_pdf_sha256") == sha and not old.get("coverage_limit")
                            and old.get("pipeline_revision", 1) == revision
                            and len(page_range) == 2 and page_range[0] == 1
                            and len(old.get("page_results", {})) == page_range[1])
                if not finished:
                    suffix = YOLO_CHECKPOINT_SUFFIX if detector else ".sam2.partial" if segmenter else ".partial"
                    partial = load_json(output.with_suffix(output.suffix + suffix), {})
                    # A resumed run that started without labels keeps that snapshot.
                    labels = None if partial.get("label_snapshot_sha256", "") is None else snapshot_labels(root, pdf, sha)
                    args = SimpleNamespace(
                        pdf=staged, output=output, labels=labels, start_page=1, end_page=None,
                        dpi=150, tile_size=768, tile_workers=workers, continue_after_page_error=True,
                        segmenter=segmenter, detector=detector,
                    )
                    print(f"Scanning {relative}", flush=True)
                    run(args, model)
                if detector:
                    export_labels(staged, relative, load_json(output), root / "training")
                completed[relative] = {"stamp": stamp, "output": output.name,
                                       "pipeline_revision": revision}
                atomic_write_json(ledger_path, completed)
                summary["completed"] += 1
        except (OSError, ValueError, RuntimeError, requests.RequestException, KeyError, TypeError) as exc:
            summary["failures"][relative] = str(exc)
            print(f"{relative}: {exc}. Continuing with the next PDF.", flush=True)
        atomic_write_json(root / "state" / "last_batch.json", summary)
    return summary


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("--scratch", type=Path, default=Path(tempfile.gettempdir()))
    parser.add_argument("--endpoint", default="http://127.0.0.1:8000/v1/chat/completions")
    parser.add_argument("--tile-workers", type=int, default=8)
    parser.add_argument("--detector", type=Path, help="Catalog-mapped YOLO ONNX weights")
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--count", action="store_true", help="Print pending PDF count without inference")
    action.add_argument("--publish-checkpoints", action="store_true")
    args = parser.parse_args()
    if not 1 <= args.tile_workers <= 16:
        parser.error("tile workers must be between 1 and 16")
    root = args.root.resolve()
    if args.publish_checkpoints:
        print(f"Checkpoint previews published: {publish_checkpoints(root)}")
    elif args.count:
        revision = YOLO_PIPELINE_REVISION if args.detector else 2
        print(len(pdf_queue(root, load_json(root / "state" / "complete.json", {}), revision)))
    else:
        args.scratch.mkdir(parents=True, exist_ok=True)
        summary = process_queue(root, args.scratch, Inkling(args.endpoint, MODEL),
                                workers=args.tile_workers, segmenter=None if args.detector else Segmenter(),
                                detector=get_cached_detector(args.detector) if args.detector else None)
        print(json.dumps(summary, indent=2))
        if summary["failures"]:
            raise SystemExit(1)


if __name__ == "__main__":
    main()
