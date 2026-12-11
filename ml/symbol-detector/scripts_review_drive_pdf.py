"""Look at a Drive review file against its PDF, and fix it.

A Drive "review" file describes one document: every device box the review
found (``devices``, boxes in pixels of that review's own render), what each
page looked like (``page_results``) and the review's ``page_range``. A person
or a model checking that work needs to see the drawing with those boxes on it
and, where the box is wrong, move it.

    python scripts_review_drive_pdf.py render --pdf plans.pdf --review r.json --page 12
    python scripts_review_drive_pdf.py render --pdf plans.pdf --review r.json --page 12 \
        --crop 1200,600,1800,1100 --out work/vlm_views/p12_crop.png
    python scripts_review_drive_pdf.py boxes --review r.json --page 12
    python scripts_review_drive_pdf.py map --review r.json
    python scripts_review_drive_pdf.py move --review r.json --page 12 --index 3 --box 1200,600,1260,660
    python scripts_review_drive_pdf.py drop --review r.json --page 12 --index 3
    python scripts_review_drive_pdf.py note --review r.json --page 12 --status scanned --note "no symbols"

Coordinates are the pixels of the review's own render, exactly as stored in
the file; --crop is in the pixels of the page as rendered by this script.
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

import cv2

from annotator.web import _import_fitz
from blueprint_symbols.rendering import MAX_PAGE_PIXELS, DEFAULT_PAGE_DPI, page_render_scale

_COLORS = {"inkling": (60, 170, 60), "manual": (170, 80, 200), "other": (0, 170, 220)}


def _review_scale(page, review: dict) -> float:
    """Pixels per PDF point of the raster the review's boxes were made on."""
    dpi = float(review.get("render_dpi") or DEFAULT_PAGE_DPI)
    cap = int(review.get("max_pixels") or MAX_PAGE_PIXELS)
    return page_render_scale(page.rect.width, page.rect.height, dpi, cap)


def _open(pdf: Path, page_number: int):
    fitz = _import_fitz()
    doc = fitz.open(pdf)
    if not 1 <= page_number <= len(doc):
        doc.close()
        raise SystemExit(f"page {page_number} is outside {pdf.name} (1..{len(doc)})")
    return fitz, doc


def _draw(image, boxes, scale: float, reference_scale: float):
    """Review boxes onto a raster whose scale is ``scale``."""
    for entry in boxes:
        factor = scale / reference_scale if reference_scale else 0.0
        x0, y0, x1, y1 = [round(float(v) * factor) for v in entry["box"]]
        status = str(entry.get("status") or "other")
        color = _COLORS.get(status.split("_")[0], _COLORS["other"])
        cv2.rectangle(image, (x0, y0), (x1, y1), color, 2)
        label = entry.get("class") or entry.get("device_type") or "?"
        cv2.putText(image, f"{entry['index']}:{label}", (x0, max(12, y0 - 4)),
                    cv2.FONT_HERSHEY_SIMPLEX, 0.45, color, 1, cv2.LINE_AA)
    return image


def _render_page(pdf: Path, page_number: int, review: dict | None, dpi: float):
    import numpy as np
    fitz, doc = _open(pdf, page_number)
    with doc:
        page = doc[page_number - 1]
        scale = page_render_scale(page.rect.width, page.rect.height, dpi, MAX_PAGE_PIXELS)
        pix = page.get_pixmap(matrix=fitz.Matrix(scale, scale), colorspace=fitz.csRGB, alpha=False)
        rgb = np.frombuffer(pix.samples, dtype=np.uint8).reshape(pix.height, pix.width, pix.n)
        image = cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR)
        reference = _review_scale(page, review) if review else scale
        boxes = []
        if review:
            for index, box in enumerate(review.get("devices") or []):
                if _page_of(box) != page_number:
                    continue
                pixels = _box_pixels(box)
                if pixels is None and isinstance(box.get("box_pdf_tl"), (list, tuple)) \
                        and len(box["box_pdf_tl"]) == 4:
                    pixels = [float(v) * reference for v in box["box_pdf_tl"]]
                if pixels:
                    boxes.append({"index": index, "class": _class_of(box),
                                  "status": box.get("status"), "box": pixels})
        _draw(image, boxes, scale, reference)
    return image, scale, reference


def _crop(image, raw: str):
    x0, y0, x1, y1 = (float(v) for v in raw.split(","))
    h, w = image.shape[:2]
    x0, y0 = max(0, int(x0)), max(0, int(y0))
    x1, y1 = min(w, int(x1)), min(h, int(y1))
    if x1 <= x0 or y1 <= y0:
        raise SystemExit(f"crop {raw} is empty for a {w}x{h} render")
    return image[y0:y1, x0:x1], [x0, y0, x1, y1]


def _load_review(path: Path) -> dict:
    data = json.loads(path.read_text(encoding="utf-8"))
    if "devices" not in data:
        raise SystemExit(f"{path} has no devices list; is it a review file?")
    return data


def _save(path: Path, data: dict) -> None:
    backup = path.with_suffix(path.suffix + ".before_edit")
    if not backup.is_file():
        backup.write_bytes(path.read_bytes())
    path.write_text(json.dumps(data, indent=1) + "\n", encoding="utf-8")


def _box_pixels(box: dict) -> list[float] | None:
    """A review box's pixels on the review's own render (top-left origin).

    Review files came from several passes: most store ``box_px_tl`` pixels,
    some ``bbox_px``, some PDF points in ``box_pdf_tl`` (converted by the
    caller's scale when that is the only one present).
    """
    for key in ("box_px_tl", "bbox_px"):
        value = box.get(key)
        if isinstance(value, (list, tuple)) and len(value) == 4:
            return [float(v) for v in value]
    return None


def _page_of(box: dict) -> int:
    for key in ("pdf_page", "page"):
        value = box.get(key)
        if isinstance(value, int) and value > 0:
            return value
        if isinstance(value, str) and value.isdigit():
            return int(value)
    return 0


def _class_of(box: dict) -> str:
    family = box.get("device_type") or box.get("family") or "?"
    subtype = box.get("subtype")
    return f"{family}.{subtype}" if subtype else str(family)


def _find_symbol_library() -> Path | None:
    """The catalog's synthetic symbol crops: what a glyph is supposed to look like."""
    for parent in Path(__file__).resolve().parents:
        candidate = (parent / "blueprints_and_libraries" / "2_component_libraries"
                     / "synthetic_catalog_symbols")
        if (candidate / "crops.json").is_file() and (candidate / "crops").is_dir():
            return candidate
    return None


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    render = sub.add_parser("render", help="Render a page with its review boxes drawn on it")
    render.add_argument("--pdf", type=Path, required=True)
    render.add_argument("--review", type=Path, help="Review JSON whose boxes are drawn")
    render.add_argument("--page", type=int, required=True, help="1-based PDF page")
    render.add_argument("--out", type=Path, help="Output path (default work/vlm_views/pNNNN.jpg)")
    render.add_argument("--crop", help="Crop in rendered pixels: x0,y0,x1,y1")
    render.add_argument("--grid", action="store_true", help="Draw a 200 px coordinate grid")
    render.add_argument("--max-side", type=int, default=1400,
                        help="Longest edge of the output image; the full raster is far too large "
                             "for a model to read (default 1400)")
    render.add_argument("--quality", type=int, default=82, help="JPEG quality (default 82)")
    render.add_argument("--full", action="store_true",
                        help="Keep the full-resolution raster (PNG); only for measurements")

    boxes = sub.add_parser("boxes", help="One review's boxes as JSON")
    boxes.add_argument("--review", type=Path, required=True)
    boxes.add_argument("--page", type=int, action="append", help="Only these 1-based pages")

    mapping = sub.add_parser("map", help="Per-page summary: page_results plus box counts")
    mapping.add_argument("--review", type=Path, required=True)

    move = sub.add_parser("move", help="Move a box to new coordinates (review pixels)")
    move.add_argument("--review", type=Path, required=True)
    move.add_argument("--page", type=int, required=True)
    move.add_argument("--index", type=int, required=True, help="Box index from the boxes command")
    move.add_argument("--box", required=True, help="x0,y0,x1,y1 in the review's pixels")

    drop = sub.add_parser("drop", help="Delete a box that is not a device")
    drop.add_argument("--review", type=Path, required=True)
    drop.add_argument("--page", type=int, required=True)
    drop.add_argument("--index", type=int, required=True)

    add = sub.add_parser("add", help="Add a box (review pixels)")
    add.add_argument("--review", type=Path, required=True)
    add.add_argument("--page", type=int, required=True)
    add.add_argument("--box", required=True, help="x0,y0,x1,y1 in the review's pixels")
    add.add_argument("--device-type", required=True)
    add.add_argument("--subtype", default="unspecified")

    note = sub.add_parser("note", help="Record what one page looks like")
    note.add_argument("--review", type=Path, required=True)
    note.add_argument("--page", type=int, required=True)
    note.add_argument("--status", required=True,
                      help="scanned, cover_or_index, schedule_only, blank or symbols")
    note.add_argument("--note", required=True)
    note.add_argument("--proposals", type=int, default=0)

    examples = sub.add_parser("examples", help="Contact sheet of the catalog's symbol crops")
    examples.add_argument("--class", dest="classes", action="append",
                          help="Only these family.variant classes (repeatable)")
    examples.add_argument("--out", type=Path,
                          help="Image path (default work/vlm_views/reference_symbols.jpg)")

    verdict = sub.add_parser("verdict", help="Write this document's audit verdict")
    verdict.add_argument("--review", type=Path, required=True)
    verdict.add_argument("--status", required=True,
                         help="confirmed_complete, no_tags_needed or needs_user_review")
    verdict.add_argument("--out", type=Path,
                         help="Where to write the verdict (default: <run>/audit/<review>.audit.json)")
    verdict.add_argument("--note", required=True)
    verdict.add_argument("--pages", default="", help="page:verdict,page:verdict (leave blank for all)")

    args = parser.parse_args(argv)

    if args.command == "render":
        review = _load_review(args.review) if args.review else None
        image, scale, reference = _render_page(args.pdf, args.page, review, DEFAULT_PAGE_DPI)
        if args.grid:
            for x in range(0, image.shape[1], 200):
                cv2.line(image, (x, 0), (x, image.shape[0]), (90, 140, 190), 1)
            for y in range(0, image.shape[0], 200):
                cv2.line(image, (0, y), (image.shape[1], y), (90, 140, 190), 1)
        origin = [0, 0]
        if args.crop:
            image, origin = _crop(image, args.crop)
        if args.max_side and max(image.shape[:2]) > args.max_side:
            factor = args.max_side / max(image.shape[:2])
            image = cv2.resize(image, (round(image.shape[1] * factor), round(image.shape[0] * factor)),
                               interpolation=cv2.INTER_AREA)
            shown = f"^ {factor:.4f}"
        else:
            shown = "native"
        out = args.out or Path("work/vlm_views") / f"p{args.page:04d}.jpg"
        out.parent.mkdir(parents=True, exist_ok=True)
        if args.full:
            cv2.imwrite(str(out), image)
        else:
            cv2.imwrite(str(out), image, [cv2.IMWRITE_JPEG_QUALITY, int(args.quality)])
        boxes_on_page = sum(1 for b in (review or {}).get("devices") or []
                            if _page_of(b) == args.page)
        json.dump({"output": str(out), "page": args.page, "page_pixels": [image.shape[1], image.shape[0]],
                   "crop_origin": origin, "scale": shown, "boxes_on_page": boxes_on_page,
                   "review_pixels_per_point": reference, "render_pixels_per_point": scale},
                  sys.stdout, indent=2)
        sys.stdout.write("\n")
        return 0

    if args.command == "boxes":
        review = _load_review(args.review)
        pages = set(args.page or [])
        out = []
        for index, box in enumerate(review.get("devices") or []):
            number = _page_of(box)
            if pages and number not in pages:
                continue
            out.append({"index": index, "pdf_page": number, "class": _class_of(box),
                        "status": box.get("status"), "box_px_tl": _box_pixels(box),
                        "box_pdf_tl": box.get("box_pdf_tl")})
        json.dump({"review": str(args.review), "boxes": out}, sys.stdout, indent=1)
        sys.stdout.write("\n")
        return 0

    if args.command == "map":
        review = _load_review(args.review)
        counts: dict[int, int] = {}
        for box in review.get("devices") or []:
            number = _page_of(box)
            counts[number] = counts.get(number, 0) + 1
        results = review.get("page_results") or {}
        if isinstance(results, list):                      # some passes stored a list
            results = {str(entry.get("pdf_page") or entry.get("page")): entry
                      for entry in results if isinstance(entry, dict)}
        numbers = sorted(set(counts) | {int(k) for k in results if str(k).isdigit()
                                       and str(k) != "None"})
        spread = review.get("page_range")
        if isinstance(spread, list) and len(spread) == 2:
            # Every page of the document, so a page nobody looked at shows up
            # as a gap rather than looking unresolved.
            numbers = sorted(set(numbers) | set(range(int(spread[0]), int(spread[1]) + 1)))
        json.dump({"review": str(args.review), "source_file": review.get("source_file"),
                   "render_dpi": review.get("render_dpi"), "status": review.get("status"),
                   "page_range": review.get("page_range"),
                   "coverage_limit": review.get("coverage_limit"),
                   "pages": [{"pdf_page": number, "boxes": counts.get(number, 0),
                              "page_result": results.get(str(number))} for number in numbers]},
                  sys.stdout, indent=1)
        sys.stdout.write("\n")
        return 0

    if args.command in ("move", "drop", "add", "note"):
        review = _load_review(args.review)
        devices = review.setdefault("devices", [])
        mine = [i for i, b in enumerate(devices) if _page_of(b) == args.page]
        if args.command == "drop":
            if args.index not in mine:
                raise SystemExit(f"box {args.index} is not on page {args.page}; run boxes --page {args.page}")
            del devices[args.index]
        elif args.command == "move":
            if args.index not in mine:
                raise SystemExit(f"box {args.index} is not on page {args.page}")
            x0, y0, x1, y1 = (float(v) for v in args.box.split(","))
            devices[args.index]["box_px_tl"] = [x0, y0, x1, y1]
        elif args.command == "add":
            x0, y0, x1, y1 = (float(v) for v in args.box.split(","))
            devices.append({"pdf_page": args.page, "device_type": args.device_type,
                            "subtype": args.subtype, "box_px_tl": [x0, y0, x1, y1],
                            "status": review.get("status") or "inkling",
                            "discovery": "audit_review"})
        else:
            results = review.setdefault("page_results", {})
            if isinstance(results, list):
                results = {str(entry.get("pdf_page") or entry.get("page")): entry
                          for entry in results if isinstance(entry, dict)}
                review["page_results"] = results
            entry = dict(results.get(str(args.page)) or {})
            entry.update(status=args.status, proposals=int(args.proposals),
                         coverage_note=args.note)
            results[str(args.page)] = entry
        _save(args.review, review)
        json.dump({"review": str(args.review), "command": args.command, "page": args.page,
                   "boxes_on_page": sum(1 for b in devices if _page_of(b) == args.page)},
                  sys.stdout, indent=2)
        sys.stdout.write("\n")
        return 0

    if args.command == "examples":
        from blueprint_symbols.openrouter_decisions import _load_crop_lookup
        from PIL import Image, ImageDraw
        library = _find_symbol_library()
        lookup = _load_crop_lookup(library) if library else {}
        wanted = [c.lower() for c in (args.classes or [])]
        entries = sorted((cls, p) for cls, p in lookup.items()
                         if not wanted or cls.lower() in wanted)
        if not entries:
            raise SystemExit("no reference crops for " + ", ".join(wanted or ["anything"]))
        cols, thumb, tile_h, label_h = 10, 64, 100, 26
        rows = (len(entries) + cols - 1) // cols
        sheet = Image.new("RGB", (cols * tile_h, 40 + rows * (thumb + label_h + 8)), (250, 250, 250))
        draw = ImageDraw.Draw(sheet)
        draw.text((8, 6), f"REFERENCE SYMBOLS ({len(entries)} classes) - crops are synthetic catalog glyphs",
                  fill=(0, 0, 0))
        for index, (cls, path) in enumerate(entries):
            row, column = divmod(index, cols)
            x, y = column * tile_h, 26 + row * (thumb + label_h + 8)
            with Image.open(path) as crop:
                image = crop.convert("RGB")
                image.thumbnail((thumb, thumb))
            sheet.paste(image, (x + (tile_h - image.width) // 2, y))
            draw.text((x, y + thumb + 2), cls[:28], fill=(0, 0, 0))
        out = args.out or Path("work/vlm_views") / "reference_symbols.jpg"
        out.parent.mkdir(parents=True, exist_ok=True)
        sheet.save(out, quality=86)
        json.dump({"output": str(out), "classes": [cls for cls, _ in entries],
                   "library": str(library)}, sys.stdout, indent=1)
        sys.stdout.write("\n")
        return 0

    if args.command == "verdict":
        stem = args.review.name.replace(".json", "")
        target = args.out or (args.review.resolve().parent.parent / "audit" / f"{stem}.audit.json")
        target.parent.mkdir(parents=True, exist_ok=True)
        report = {"review": str(args.review), "status": args.status, "note": args.note,
                  "pages": dict(pair.split(":", 1) for pair in args.pages.split(",") if ":" in pair)}
        target.write_text(json.dumps(report, indent=1) + "\n", encoding="utf-8")
        json.dump({"verdict": report, "written_to": str(target)}, sys.stdout, indent=2)
        sys.stdout.write("\n")
        return 0

    parser.error("unknown command")
    return 2


if __name__ == "__main__":
    raise SystemExit(main())