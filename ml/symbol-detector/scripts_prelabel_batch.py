"""Run one model-proposal batch on the GPU: the next 16 PDFs by review state.

Selection order (user request, Dec 12): first PDFs with no labels at all, then
partially labelled ones, then fully labelled ones — the point is more negatives
and more positives, and nothing is skipped or repeated until every document has
been through.

Safe to re-run and safe next to training: refuses to start while a training
process is running (the GPU belongs to training), refuses below a disk floor,
and bootstraps each PDF's label-store folder through the annotator's own
session (annotator.web.LabelingSession), so no rendering logic is duplicated.

The model review server (annotator/model_review.py) starts this detached on
its "scan 16 more" button; it also runs standalone:
    python scripts_prelabel_batch.py --store .../1_blueprints \
        --data-root .../blueprints_and_libraries \
        --weights .../best_real.pt [--batch-size 16]
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
from pathlib import Path

BATCH_DIR_NAME = "batches_prelabel"
DISK_FLOOR_GB = 8.0


def training_running() -> bool:
    return subprocess.run(["pgrep", "-f", "scripts_train_ultralytics.py"],
                          capture_output=True).returncode == 0


def disk_free_gb(path: Path) -> float:
    st = os.statvfs(path)
    return st.f_bavail * st.f_frsize / 2**30


def doc_state(doc_dir: Path) -> str:
    """unlabelled | partial | labelled.

    A document the pre-labeller has already proposed on counts as partial even
    before a human looks at it, so the scan button always produces a *new*
    batch instead of re-proposing on the same documents.
    """
    labels = doc_dir / f"{_prefix(doc_dir)}_labels.json"
    if not labels.is_file():
        return "unlabelled"
    data = json.loads(labels.read_text(encoding="utf-8"))
    verified = 0
    has_model_proposals = False
    has_human = False
    for page in (data.get("pages") or {}).values():
        if (page.get("annotation_completeness_verified") is True
                or page.get("verified_no_symbols") is True):
            verified += 1
        for i in (page.get("instances") or []):
            if i.get("review_source") == "model" and i.get("review_status") == "unreviewed":
                has_model_proposals = True
            if i.get("review_source") == "human":
                has_human = True
    if verified:
        return "labelled"
    if has_human or has_model_proposals:
        return "partial"
    return "unlabelled"


def _prefix(doc_dir: Path) -> str:
    meta = json.loads((doc_dir / "document.json").read_text(encoding="utf-8"))
    return meta.get("json_prefix") or doc_dir.name


def pdf_docs(store: Path) -> dict[str, list[Path]]:
    """PDF stem -> its label-store document folders (a PDF can have more than
    one if it was imported twice with different content hashes)."""
    out: dict[str, list[Path]] = {}
    for devices in (store / "devices", store / "evaluation" / "devices"):
        if devices.is_dir():
            for folder in devices.iterdir():
                if not (folder / "document.json").is_file():
                    continue
                try:
                    meta = json.loads((folder / "document.json").read_text(encoding="utf-8"))
                except (OSError, ValueError):
                    continue
                pdf = (meta.get("document") or {}).get("path") or meta.get("file") or ""
                stem = Path(pdf).stem or folder.name
                out.setdefault(stem, []).append(folder)
    return out


def all_pdfs(store: Path) -> list[Path]:
    return sorted(p for p in store.glob("*.pdf") if p.is_file())


def pick(batch_size: int, store: Path) -> list[Path]:
    """The next document folders to propose on, in review-state order."""
    by_stem = pdf_docs(store)
    order = {"unlabelled": 0, "partial": 1, "labelled": 2}
    candidates: list[tuple[int, str, Path]] = []
    for pdf in all_pdfs(store):
        folders = by_stem.get(pdf.stem, [])
        state = "unlabelled"
        for folder in folders:
            s = doc_state(folder)
            if order[s] < order[state]:
                state = s
        if folders and state == "unlabelled":
            # folders exist but carry no human signal: still unlabelled
            state = "unlabelled"
        candidates.append((order[state], pdf.stem, folders[0] if folders else pdf))
    candidates.sort(key=lambda c: (c[0], c[1]))
    out = []
    for _order, _stem, target in candidates:
        if len(out) >= batch_size:
            break
        out.append(target)
    return out


def bootstrap(pdf: Path, store: Path) -> Path | None:
    """Create the label-store folder for an unlabelled PDF by opening each page
    through the annotator's own session (the web UI's exact rendering path)."""
    from annotator.web import LabelingSession
    import fitz

    session = LabelingSession(pdf=pdf, blueprints_dir=store)
    total = fitz.open(pdf).page_count
    for index in range(min(total, MAX_PAGES_PER_PDF)):
        doc, _revision, _image = session.page_document(index)
    folder = Path(doc.folder) if doc else None
    print(f"  bootstrapped {pdf.name}: {min(total, MAX_PAGES_PER_PDF)} of {total} pages -> {folder}",
          flush=True)
    return folder


MAX_PAGES_PER_PDF = 120


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--store", type=Path, required=True)
    p.add_argument("--data-root", type=Path, required=True)
    p.add_argument("--weights", type=Path, required=True)
    p.add_argument("--batch-size", type=int, default=16)
    p.add_argument("--model-tag", default="prelabel")
    p.add_argument("--out", type=Path,
                   default=Path(__file__).resolve().parent / "work" / "model_proposals")
    p.add_argument("--device", default="cuda:0")
    args = p.parse_args(argv)

    store, data_root = args.store.resolve(), args.data_root.resolve()
    if training_running():
        print(json.dumps({"skipped": "training is running; the GPU belongs to training"}))
        return 0
    free = disk_free_gb(data_root)
    if free < DISK_FLOOR_GB:
        print(json.dumps({"skipped": f"only {free:.1f} GB free (floor {DISK_FLOOR_GB} GB); "
                                    "free space first"}))
        return 0

    targets = pick(args.batch_size, store)
    if not targets:
        print(json.dumps({"done": "every document has been through the pre-labeller"}))
        return 0
    print(json.dumps({"batch": [t.name for t in targets]}), flush=True)

    folders: list[Path] = []
    for target in targets:
        if training_running():
            print(json.dumps({"skipped": "training started mid-batch; the GPU belongs to training"}))
            return 0
        if (target / "document.json").is_file():
            folders.append(target)
            continue
        folder = bootstrap(target, store)
        if folder is not None:
            folders.append(folder)

    batch_file = store / BATCH_DIR_NAME
    batch_file.mkdir(parents=True, exist_ok=True)
    listing = batch_file / f"batch_{time.strftime('%Y%m%d_%H%M%S')}.txt"
    listing.write_text("\n".join(str(f) for f in folders) + "\n", encoding="utf-8")

    cmd = [sys.executable, str(Path(__file__).with_name("scripts_model_prelabel.py")),
           "--weights", str(args.weights), "--batch", str(listing),
           "--out", str(args.out), "--device", args.device,
           "--model-tag", args.model_tag, "--store", str(store)]
    print(json.dumps({"running": " ".join(cmd)}), flush=True)
    started = time.time()
    result = subprocess.run(cmd)
    print(json.dumps({"exit": result.returncode, "seconds": round(time.time() - started, 1),
                      "free_gb": round(disk_free_gb(data_root), 1)}), flush=True)
    return result.returncode


if __name__ == "__main__":
    raise SystemExit(main())
