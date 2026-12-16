"""Move unreviewed model proposals out of the training label store.

One-off migration (Dec 14): the pre-labelling sweep used to write its
unreviewed model proposals straight into the training label store. Proposals
now live in a separate proposals store (scripts_prelabel_batch.py writes
there; annotator/model_review.py grades there). This moves the
already-written ones — unreviewed ``review_source=model`` instances and every
``rejected_proposals`` entry — into the proposal store and leaves the training
store human-only.

Every touched labels file is copied into a timestamped tarball beside the
proposal store first, so the operation is reversible.

    python remote/migrate_proposals_store.py --store .../1_blueprints \
        --proposals-dir .../work/model_proposals_store
"""
from __future__ import annotations

import argparse
import json
import shutil
import tarfile
import time
from pathlib import Path


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--store", type=Path, required=True)
    p.add_argument("--proposals-dir", type=Path, required=True)
    args = p.parse_args(argv)
    store, prop = args.store.resolve(), args.proposals_dir.resolve()
    prop.mkdir(parents=True, exist_ok=True)

    # ---- plan: which store files carry proposal data, and what moves where
    plans: list[dict] = []
    moved_instances = moved_rejected = 0
    for labels in sorted(store.rglob("*_labels.json")):
        try:
            data = json.loads(labels.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            continue
        prop_pages: dict[str, dict] = {}
        for key, page in (data.get("pages") or {}).items():
            inst = page.get("instances") or []
            pending = [i for i in inst
                       if i.get("review_source") == "model"
                       and i.get("review_status") == "unreviewed"]
            rejected = page.get("rejected_proposals") or []
            if not pending and not rejected:
                continue
            copy = dict(page)
            copy["instances"] = pending
            copy["rejected_proposals"] = rejected
            prop_pages[key] = copy
            page["instances"] = [i for i in inst if i not in pending]
            page["rejected_proposals"] = []
            moved_instances += len(pending)
            moved_rejected += len(rejected)
        if prop_pages:
            plans.append({"labels": labels, "data": data, "prop_pages": prop_pages})

    if not plans:
        print(json.dumps({"moved_instances": 0, "moved_rejected": 0,
                          "docs": 0, "note": "nothing to move"}))
        return 0

    # ---- backup every original file before touching anything
    stamp = time.strftime("%Y%m%d_%H%M%S")
    backup = prop / f"migration_backup_{stamp}.tar.gz"
    with tarfile.open(backup, "w:gz") as tar:
        for plan in plans:
            tar.add(plan["labels"], arcname=plan["labels"].relative_to(store))

    # ---- write the proposal-store side
    for plan in plans:
        labels: Path = plan["labels"]
        pdir = prop / labels.parent.name
        pdir.mkdir(parents=True, exist_ok=True)
        src_meta = labels.parent / "document.json"
        dst_meta = pdir / "document.json"
        if src_meta.is_file() and not dst_meta.is_file():
            shutil.copy2(src_meta, dst_meta)
        meta = json.loads(dst_meta.read_text(encoding="utf-8")) if dst_meta.is_file() else {}
        prefix = meta.get("json_prefix") or pdir.name
        plabels = pdir / f"{prefix}_labels.json"
        pdata = {}
        if plabels.is_file():
            try:
                pdata = json.loads(plabels.read_text(encoding="utf-8"))
            except ValueError:
                pdata = {}
        pages = pdata.setdefault("pages", {})
        for key, copy in plan["prop_pages"].items():
            existing = pages.get(key)
            if existing is None:
                pages[key] = copy
                continue
            merged = dict(existing)
            merged.setdefault("instances", []).extend(copy.get("instances") or [])
            merged.setdefault("rejected_proposals", []).extend(copy.get("rejected_proposals") or [])
            for k, v in copy.items():
                if k not in ("instances", "rejected_proposals"):
                    merged.setdefault(k, v)
            pages[key] = merged
        pdata.setdefault("document", meta.get("document", {}))
        pdata["kind"] = "document_labels"          # document_labels._read_file requires it
        tmp = plabels.with_suffix(".tmp")
        tmp.write_text(json.dumps(pdata, indent=2, default=str), encoding="utf-8")
        tmp.replace(plabels)

    # ---- write the (now human-only) training-store side
    for plan in plans:
        labels: Path = plan["labels"]
        tmp = labels.with_suffix(".tmp")
        tmp.write_text(json.dumps(plan["data"], indent=2, default=str), encoding="utf-8")
        tmp.replace(labels)

    print(json.dumps({"moved_instances": moved_instances, "moved_rejected": moved_rejected,
                      "docs": len(plans), "backup": str(backup)}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
