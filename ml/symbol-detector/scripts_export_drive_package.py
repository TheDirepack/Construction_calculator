"""Build the Drive export of the human's label work and graded proposals.

One folder with everything a person produced: the manually labelled pages,
the graded model proposals (approved/disapproved, with reject reasons), the
hard-negative windows those rejections became, the shape priors, and the
dimensionally fixed (shape-snapped) variants of the boxes.

    python scripts_export_drive_package.py \
        --store blueprints_and_libraries/1_blueprints \
        --graded-dir work/model_proposals_store \
        --shape-priors work/shape_priors.json \
        --windows work/graded_negatives.json \
        --out drive_export/blueprint-symbol-labels
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path

from blueprint_symbols import shape_priors as sp

INST_FIELDS = ("instance_id", "symbol_family", "symbol_variant", "bbox_xyxy",
               "verified_ground_truth", "review_status", "review_source")
REJ_FIELDS = ("instance_id", "symbol_family", "symbol_variant", "bbox_xyxy",
              "reject_reason", "suggested_family", "suggested_variant", "reviewed_at")


def _page_content(page: dict) -> tuple[list[dict], list[dict]]:
    instances = [i for i in (page.get("instances") or [])
                 if i.get("review_source") == "human" or i.get("review_status") == "accepted"]
    return instances, (page.get("rejected_proposals") or [])


def _pick(row: dict, fields: tuple[str, ...]) -> dict:
    return {k: row.get(k) for k in fields}


def collect_manual(store: Path, priors: dict) -> tuple[list[dict], list[dict]]:
    """(labelled pages, dimensionally fixed boxes) from a label store."""
    manual: list[dict] = []
    fixed: list[dict] = []
    for labels in sorted(store.rglob("*_labels.json")):
        try:
            data = json.loads(labels.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            continue
        doc = labels.parent.name
        for page_no, page in sorted((data.get("pages") or {}).items(),
                                    key=lambda kv: int(kv[0])):
            instances, rejected = _page_content(page)
            if not instances and not rejected:
                continue
            manual.append({
                "document": doc, "page": int(page_no),
                "image_width": page.get("image_width"),
                "image_height": page.get("image_height"),
                "attested_complete": page.get("annotation_completeness_verified") is True,
                "attested_blank": page.get("verified_no_symbols") is True,
                "instances": [_pick(i, INST_FIELDS) for i in instances],
                "rejected_proposals": [_pick(r, REJ_FIELDS) for r in rejected],
            })
            for inst in instances:
                snapped = sp.snap_instance({"symbol_family": inst.get("symbol_family"),
                                           "symbol_variant": inst.get("symbol_variant"),
                                           "bbox_xyxy": inst.get("bbox_xyxy")}, priors)
                if snapped:
                    fixed.append({
                        "document": doc, "page": int(page_no),
                        "instance_id": inst.get("instance_id"),
                        "symbol_family": snapped["symbol_family"],
                        "symbol_variant": snapped["symbol_variant"],
                        "bbox_xyxy": snapped["bbox_xyxy"],
                        "snapped_from": snapped["shape_snapped_from"],
                        "ideal_aspect": snapped["shape_ideal_aspect"],
                    })
    return manual, fixed


def collect_graded(graded_dir: Path) -> list[dict]:
    """Per-document accepted/rejected decisions from a proposals store."""
    out: list[dict] = []
    for labels in sorted(graded_dir.rglob("*_labels.json")):
        try:
            data = json.loads(labels.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            continue
        accepted, rejected = [], []
        for page in (data.get("pages") or {}).values():
            accepted.extend(i for i in (page.get("instances") or [])
                            if i.get("review_status") == "accepted"
                            and i.get("review_source") == "human")
            rejected.extend(page.get("rejected_proposals") or [])
        if not accepted and not rejected:
            continue
        out.append({
            "document": labels.parent.name,
            "accepted": [_pick(i, INST_FIELDS + ("model_tag", "model_confidence",
                                                 "geometry_source", "reviewed_at"))
                         for i in accepted],
            "rejected": [_pick(r, REJ_FIELDS) for r in rejected],
        })
    return out


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--store", type=Path, required=True)
    p.add_argument("--graded-dir", type=Path, required=True)
    p.add_argument("--shape-priors", type=Path, required=True)
    p.add_argument("--windows", type=Path, required=True)
    p.add_argument("--out", type=Path, required=True)
    args = p.parse_args(argv)

    store, graded_dir = args.store.resolve(), args.graded_dir.resolve()
    out = args.out.resolve()
    out.mkdir(parents=True, exist_ok=True)
    priors = sp.load_priors(args.shape_priors.resolve())

    manual, fixed = collect_manual(store, priors)
    graded = collect_graded(graded_dir)

    (out / "manual_labels.json").write_text(
        json.dumps(manual, indent=1) + "\n", encoding="utf-8")
    (out / "dimensionally_fixed.json").write_text(
        json.dumps(fixed, indent=1) + "\n", encoding="utf-8")
    (out / "graded_review.json").write_text(
        json.dumps(graded, indent=1) + "\n", encoding="utf-8")
    shutil_copy = args.windows.resolve()
    if shutil_copy.is_file():
        (out / "graded_negatives.json").write_text(
            shutil_copy.read_text(encoding="utf-8"), encoding="utf-8")
    (out / "shape_priors.json").write_text(
        (args.shape_priors.resolve()).read_text(encoding="utf-8"), encoding="utf-8")

    print(json.dumps({
        "out": str(out),
        "manual_pages": len(manual),
        "shape_fixed_boxes": len(fixed),
        "graded_documents": len(graded),
        "graded_accepted": sum(len(g["accepted"]) for g in graded),
        "graded_rejected": sum(len(g["rejected"]) for g in graded),
    }, indent=1))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())