"""Turn a Google Drive snapshot of model-drawn device boxes into training pages.

    python scripts_import_drive_reviews.py SNAPSHOT --data-root blueprints_and_libraries \\
        --output OUT --days 2026-12-01 2026-12-05:2026-12-10

SNAPSHOT holds ``drive-listing.json`` (``rclone lsjson -R --hash``) and
``review/<md5>/<Path>``. The boxes come from a vision model, not a person, so:

* only files uploaded on ``--days`` are used (quality differs a lot by batch;
  look at samples before choosing days);
* boxes on empty paper, unknown devices, panelboards and repeats are dropped;
* pages are positive-only (``MODEL_REVIEW``): other symbols on them are
  unknown, never background, and they can never be validation or test;
* a page saved in the label store, or any copy of a held-out or evaluation
  page, is skipped, so the real-page test keeps its pages and stays untrained.

OUT is self-contained (page JSONs and images): copy it to the training machine
and pass it as ``PHASE2_EXTRA_ANNOTATIONS='OUT/*.json'``.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from collections import Counter, defaultdict
from pathlib import Path

import cv2
import numpy as np

from blueprint_symbols.dataset_manifest import MODEL_REVIEW
from blueprint_symbols.label_schema import (
    PageFingerprints, canonical_device, device_class, device_for_legend_text, iou,
    page_fingerprint, page_header, pending_instance, read_page,
)
from blueprint_symbols.rendering import DEFAULT_PAGE_DPI, MAX_PAGE_PIXELS, page_render_scale

EXCLUDED_FAMILIES = {"panelboard"}      # too ambiguous to detect (user, 2026-12-03)
MIN_INK = .03


def in_days(day: str, ranges: list[str]) -> bool:
    return any(lo <= day <= (hi or lo) for lo, _, hi in (r.partition(":") for r in ranges))


def ink_fraction(image: np.ndarray, box) -> float:
    """Share of a box that differs from its own paper colour (0 = nothing drawn)."""
    x0, y0, x1, y1 = (int(round(v)) for v in box)
    crop = image[y0:y1, x0:x1]
    if not crop.size:
        return 0.0
    gray = cv2.cvtColor(crop, cv2.COLOR_BGR2GRAY).astype(np.int16)
    values, counts = np.unique(gray // 16, return_counts=True)
    paper = values[counts.argmax()] * 16 + 8
    return float((np.abs(gray - paper) > 40).mean())


def box_device(box: dict) -> tuple[str, str] | None:
    device = canonical_device(box.get("device_type"), box.get("subtype"))
    if device and device_class(*device):
        return device
    device = device_for_legend_text(str(box.get("label") or box.get("subtype") or "").replace("_", " "))
    return device if device and device_class(*device) else None


def collect(snapshot: Path, days: list[str], stats: Counter) -> dict[tuple[str, str], dict[int, list]]:
    """{(pdf name, sha256): {page: [(device, box, dpi, max_pixels, md5)]}}, newest upload first."""
    listing = json.loads((snapshot / "drive-listing.json").read_text())
    files = {i["Hashes"]["md5"]: i for i in listing
             if i["Path"].startswith("review/") and i["Path"].endswith(".json")}
    out: dict = defaultdict(lambda: defaultdict(list))
    for md5, item in sorted(files.items(), key=lambda kv: (kv[1]["ModTime"], kv[0]), reverse=True):
        raw = (snapshot / "review" / md5 / item["Path"]).read_bytes()
        if hashlib.md5(raw).hexdigest() != md5:
            raise ValueError(f"corrupt snapshot file: {item['Path']}")
        review = json.loads(raw)
        boxes = review.get("devices") or []
        stats["boxes_in_snapshot"] += len(boxes)
        if not in_days(item["ModTime"][:10], days):
            stats["boxes_other_days"] += len(boxes)
            continue
        name, sha = Path(review.get("source_file") or "").name, review.get("source_pdf_sha256")
        for box in boxes:
            coords, page = box.get("box_px_tl") or box.get("bbox_px"), box.get("pdf_page")
            if not (name and sha and page and isinstance(coords, list) and len(coords) == 4):
                stats["boxes_bad_schema"] += 1
                continue
            device = box_device(box)
            if device is None:
                stats["boxes_unknown_device"] += 1
            elif device[0] in EXCLUDED_FAMILIES:
                stats["boxes_panelboard"] += 1
            else:
                out[name, sha][int(page)].append(
                    (device, coords, review["render_dpi"], review.get("max_pixels") or MAX_PAGE_PIXELS, md5))
    return out


def store_pages(data_root: Path) -> tuple[set, PageFingerprints]:
    """(pdf name, page number) of every usable label-store page, and the
    fingerprints of the pages that score the model."""
    from annotator import label_store

    saved, scored = set(), PageFingerprints()
    for role, pages in label_store.labeled_pages(data_root / "1_blueprints", data_root=data_root).items():
        for ref in pages:
            page = read_page(ref)
            saved.add((Path(page["document_id"]).name, int(page["page_index"]) + 1))
            if role != "train":
                image = cv2.imread(str(Path(str(ref).split("#")[0]).parent / page["image_path"]))
                if image is None:
                    raise FileNotFoundError(f"page image of {ref}")
                if scored.match(page_fingerprint(image)) is None:
                    scored.name_last(str(ref))
    return saved, scored


def page_instances(image: np.ndarray, scale: float, size_pt, boxes: list, stats: Counter) -> list[dict]:
    height, width = image.shape[:2]
    kept: list[dict] = []
    for device, coords, dpi, cap, md5 in boxes:
        factor = scale / page_render_scale(*size_pt, dpi, cap)
        box = [float(v) * factor for v in coords]
        if not (0 <= box[0] < box[2] <= width and 0 <= box[1] < box[3] <= height):
            stats["boxes_outside_page"] += 1
        elif ink_fraction(image, box) < MIN_INK:
            stats["boxes_on_empty_paper"] += 1
        elif any(iou(box, k["bbox_xyxy"]) >= .5 for k in kept):
            stats["boxes_repeated"] += 1
        else:
            kept.append(pending_instance(f"drive_{len(kept) + 1}", *device, box, review_source="model",
                                         source={"kind": MODEL_REVIEW, "not_ground_truth": True,
                                                 "drive_md5": md5}))
    return kept


def main() -> None:
    import pymupdf

    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("snapshot", type=Path)
    parser.add_argument("--data-root", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--days", nargs="+", required=True, help="upload days (UTC): YYYY-MM-DD or FROM:TO")
    args = parser.parse_args()
    if args.output.exists() and any(args.output.iterdir()):
        parser.error(f"refusing to write into non-empty {args.output}")
    (args.output / "images").mkdir(parents=True, exist_ok=True)

    stats: Counter = Counter()
    classes: Counter = Counter()
    documents = collect(args.snapshot, args.days, stats)
    saved, scored = store_pages(args.data_root)
    rasters: set[str] = set()
    for (name, sha), pages in sorted(documents.items()):
        pdf = args.data_root / "1_blueprints" / name      # evaluation/ drawings are never read
        if not pdf.is_file() or hashlib.sha256(pdf.read_bytes()).hexdigest() != sha:
            stats["boxes_without_matching_training_pdf"] += sum(map(len, pages.values()))
            continue
        with pymupdf.open(pdf) as doc:
            for number, boxes in sorted(pages.items()):
                if (name, number) in saved:
                    stats["pages_already_labelled"] += 1
                    continue
                if not 1 <= number <= len(doc):
                    stats["boxes_outside_page"] += len(boxes)
                    continue
                size_pt = doc[number - 1].rect.width, doc[number - 1].rect.height
                scale = page_render_scale(*size_pt, DEFAULT_PAGE_DPI, MAX_PAGE_PIXELS)
                pix = doc[number - 1].get_pixmap(matrix=pymupdf.Matrix(scale, scale),
                                                 colorspace=pymupdf.csRGB, alpha=False)
                image = np.frombuffer(pix.samples, np.uint8).reshape(pix.height, pix.width, 3)[:, :, ::-1].copy()
                if scored.contains(page_fingerprint(image)):
                    stats["pages_copy_of_test_page"] += 1
                    continue
                instances = page_instances(image, scale, size_pt, boxes, stats)
                if not instances:
                    stats["pages_without_usable_boxes"] += 1
                    continue
                png = cv2.imencode(".png", image)[1].tobytes()
                digest = hashlib.sha256(png).hexdigest()
                if digest in rasters:
                    stats["pages_repeated"] += 1
                    continue
                rasters.add(digest)
                stem = f"{sha[:12]}_p{number:04d}"
                (args.output / "images" / f"{stem}.png").write_bytes(png)
                page = page_header(source=Path("/blueprints_and_libraries/1_blueprints") / name, document_id=name,
                                   page_index=number - 1, source_type=f"real_construction_pdf_{MODEL_REVIEW}",
                                   source_sha256=sha, image_path=f"images/{stem}.png", image_sha256=digest,
                                   width=pix.width, height=pix.height)
                page["instances"] = instances
                (args.output / f"{stem}.json").write_text(json.dumps(page))
                stats["pages_written"] += 1
                stats["boxes_written"] += len(instances)
                classes.update(device_class(i["symbol_family"], i["symbol_variant"]) for i in instances)
    report = {"days": args.days, "counts": dict(sorted(stats.items())), "classes": dict(classes.most_common())}
    (args.output / "images" / "import_report.json").write_text(json.dumps(report, indent=1))
    print(json.dumps(report, indent=1))


if __name__ == "__main__":
    main()
