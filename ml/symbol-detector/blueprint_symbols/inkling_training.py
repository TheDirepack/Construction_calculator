"""Export vision-reviewed blueprint detections as train-only, positive-only labels."""

from __future__ import annotations

import json
import os
from collections import defaultdict
from pathlib import Path

from blueprint_symbols.label_schema import (
    device_class,
    page_header,
    pending_instance,
    write_labels_file,
)
from blueprint_symbols.sam_resume import atomic_write_json

SOURCE_TYPE = "real_construction_pdf_inkling_pseudo"


def supported_pseudo_instance(instance: dict) -> bool:
    """Accept explicitly exported weak labels from the current and legacy pipelines."""
    source = instance.get("source")
    return (
        isinstance(source, dict)
        and source.get("kind") in {"inkling_vision_accepted", "inkling_yolo_agreement"}
        and source.get("not_ground_truth") is True
        and instance.get("verified_ground_truth") is False
        and instance.get("review_status") == "unreviewed"
        and instance.get("review_source") == "inkling"
    )


def export_labels(pdf: Path, source_relative: str, result: dict, directory: Path) -> Path | None:
    from annotator.web import _import_fitz, sha256_file
    from scripts_label_pdf_inkling import render

    parts = Path(source_relative).parts
    if len(parts) > 1 and (parts[0] != "1_blueprints" or len(parts) != 2):
        return None
    eligible = defaultdict(list)
    for item in result["devices"]:
        if item.get("vision_accepted") is True and device_class(item["device_type"], item["subtype"]):
            eligible[item["pdf_page"]].append(item)
    root = directory / f"{pdf.stem}_{result['source_pdf_sha256'][:12]}"
    labels = root / f"{pdf.stem}_labels.json"
    if not eligible and not labels.is_file():
        return None

    source = Path("/blueprints_and_libraries") / (
        source_relative if len(parts) > 1 else f"1_blueprints/{source_relative}"
    )
    (root / "images").mkdir(parents=True, exist_ok=True)
    fitz = _import_fitz()
    pages = {}
    with fitz.open(pdf) as doc:
        for number, items in sorted(eligible.items()):
            image = render(doc[number - 1], fitz, result["render_dpi"], result["max_pixels"])
            raster = root / "images" / f"page_{number:04d}.png"
            temporary = raster.with_suffix(f".{os.getpid()}.tmp")
            try:
                image.save(temporary, format="PNG")
                temporary.replace(raster)
            finally:
                temporary.unlink(missing_ok=True)
            width, height = image.size
            page = page_header(
                source=source, document_id=pdf.name, page_index=number - 1,
                source_type=SOURCE_TYPE, source_sha256=result["source_pdf_sha256"],
                image_path=raster.relative_to(root).as_posix(), image_sha256=sha256_file(raster),
                width=width, height=height,
            )
            for item in items:
                box = item["box_px_tl"]
                if not 0 <= box[0] < box[2] <= width or not 0 <= box[1] < box[3] <= height:
                    continue
                page["instances"].append(pending_instance(
                    f"m_inkling_{len(page['instances']) + 1}", item["device_type"], item["subtype"],
                    box, review_source="inkling",
                    source={"kind": "inkling_vision_accepted", "not_ground_truth": True,
                            "model": result["model"], "discovery": item["discovery"]},
                ))
            if page["instances"]:
                pages[number] = page
    if not pages:
        if labels.is_file():
            previous = json.loads(labels.read_text(encoding="utf-8"))
            if previous.get("training_ready", {}).get("set_by") != "importer:inkling_pseudo":
                raise ValueError(f"refusing to replace non-Inkling labels at {labels}")
            previous["pages"] = {}
            atomic_write_json(labels, previous)
        return None
    return write_labels_file(labels, pages, imported_by="inkling_pseudo", training_ready=False)
