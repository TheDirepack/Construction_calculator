"""Run one model-proposal batch on the GPU: the next 16 PDFs by review state.

Selection order (user request, Dec 12): first PDFs with no labels at all, then
partially labelled ones, then fully labelled ones — the point is more negatives
and more positives, and nothing is skipped or repeated until every document has
been through.

Proposals never touch the training label store (``--store``). They are written
to a separate proposals store (``--proposals-dir``): unlabelled PDFs are
bootstrapped there, partial/labelled documents have their label JSONs copied in
(read-only, so the prelabeller can dedup against human boxes), and
scripts_model_prelabel runs against the proposals store. Graded results stay in
the proposals store until they are explicitly exported into training data.

Safe to re-run and safe next to training: refuses to start while a training
process is running (the GPU belongs to training), refuses below a disk floor,
and bootstraps each PDF's folder through the annotator's own session
(annotator.web.LabelingSession), so no rendering logic is duplicated.

The model review server (annotator/model_review.py) starts this detached on
its "scan 16 more" button; it also runs standalone:
    python scripts_prelabel_batch.py --store .../1_blueprints \
        --proposals-dir .../work/model_proposals_store \
        --data-root .../blueprints_and_libraries \
        --weights .../best_real.pt [--batch-size 16]
"""
from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
import time
from pathlib import Path

BATCH_DIR_NAME = "batches_prelabel"
DISK_FLOOR_GB = 8.0
MAX_PAGES_PER_PDF = 120
ORDER = {"unlabelled": 0, "partial": 1, "labelled": 2}
SCAN_STATE = "scan_state.json"


def training_running() -> bool:
    return subprocess.run(["pgrep", "-f", "scripts_train_ultralytics.py"],
                          capture_output=True).returncode == 0


def disk_free_gb(path: Path) -> float:
    st = os.statvfs(path)
    return st.f_bavail * st.f_frsize / 2**30


def doc_state(doc_dir: Path) -> str:
    """unlabelled | partial | labelled, from the human signal in the store.

    Model proposals never live in the training store any more, so the state
    only reads human review signal.
    """
    labels = doc_dir / f"{_prefix(doc_dir)}_labels.json"
    if not labels.is_file():
        return "unlabelled"
    data = json.loads(labels.read_text(encoding="utf-8"))
    verified = 0
    has_human = False
    for page in (data.get("pages") or {}).values():
        if (page.get("annotation_completeness_verified") is True
                or page.get("verified_no_symbols") is True):
            verified += 1
        if any(i.get("review_status") == "accepted" or i.get("review_source") == "human"
               for i in (page.get("instances") or [])):
            has_human = True
    if verified:
        return "labelled"
    if has_human:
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


def load_scan_state(proposals_dir: Path) -> dict:
    path = proposals_dir / SCAN_STATE
    if path.is_file():
        try:
            return json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            pass
    return {}


def save_scan_state(proposals_dir: Path, state: dict) -> None:
    proposals_dir.mkdir(parents=True, exist_ok=True)
    tmp = proposals_dir / (SCAN_STATE + ".tmp")
    tmp.write_text(json.dumps(state, indent=1, default=str), encoding="utf-8")
    tmp.replace(proposals_dir / SCAN_STATE)


def pick(batch_size: int, store: Path, processed: set[str]) -> list[tuple[str, Path]]:
    """The next ``(stem, target)`` pairs to propose on, in review-state order.

    ``target`` is the document folder for partial/labelled PDFs, the PDF itself
    for unlabelled ones (their folder is created in the proposals store only).
    Stems already processed by an earlier batch are skipped, so every click of
    the scan button produces new content.
    """
    by_stem = pdf_docs(store)
    candidates: list[tuple[int, str, Path]] = []
    for pdf in all_pdfs(store):
        if pdf.stem in processed:
            continue
        folders = by_stem.get(pdf.stem, [])
        state = "unlabelled"
        for folder in folders:
            s = doc_state(folder)
            if ORDER[s] < ORDER[state]:
                state = s
        target = folders[0] if folders else pdf
        candidates.append((ORDER[state], pdf.stem, target))
    candidates.sort(key=lambda c: (c[0], c[1]))
    return [(stem, target) for _order, stem, target in candidates[:batch_size]]


def stage(stem: str, target: Path, proposals_dir: Path) -> Path | None:
    """The doc folder for this PDF inside the proposals store (never the
    training store). An existing proposals folder is left untouched so grading
    decisions survive re-staging."""
    proposals_dir.mkdir(parents=True, exist_ok=True)
    if (target / "document.json").is_file():
        folder = proposals_dir / target.name
        if not (folder / "document.json").is_file():
            folder.mkdir(parents=True, exist_ok=True)
            for src in target.glob("*.json"):
                shutil.copy2(src, folder / src.name)
        return folder
    for d in proposals_dir.iterdir():
        if d.is_dir() and d.name.startswith(f"{stem}_") and (d / "document.json").is_file():
            return d
    return bootstrap(target, proposals_dir)


def bootstrap(pdf: Path, proposals_dir: Path) -> Path | None:
    """Create the proposals-store folder for an unlabelled PDF by opening each
    page through the annotator's own session (the web UI's rendering path).

    ``out_dir`` is pointed at the proposals store explicitly: a session's
    default is the folder *beside the PDF*, which would write into the
    training store.
    """
    from annotator.label_store import doc_folder_name
    from annotator.web import LabelingSession, cached_sha256
    import fitz

    folder = proposals_dir / doc_folder_name(pdf, cached_sha256(pdf))
    session = LabelingSession(pdf=pdf, out_dir=folder, auto_proposals=False)
    total = fitz.open(pdf).page_count
    for index in range(min(total, MAX_PAGES_PER_PDF)):
        session.page_document(index)
    print(f"  bootstrapped {pdf.name}: {min(total, MAX_PAGES_PER_PDF)} of {total} pages -> {folder}",
          flush=True)
    return folder


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--store", type=Path, required=True,
                   help="training label store (read-only here: PDFs and human review state)")
    p.add_argument("--proposals-dir", type=Path, required=True,
                   help="separate proposals store; every write lands here")
    p.add_argument("--data-root", type=Path, required=True)
    p.add_argument("--weights", type=Path, required=True)
    p.add_argument("--batch-size", type=int, default=16)
    p.add_argument("--model-tag", default="prelabel")
    p.add_argument("--device", default="cuda:0")
    args = p.parse_args(argv)

    store, proposals_dir = args.store.resolve(), args.proposals_dir.resolve()
    data_root = args.data_root.resolve()
    if training_running():
        print(json.dumps({"skipped": "training is running; the GPU belongs to training"}))
        return 0
    free = disk_free_gb(data_root)
    if free < DISK_FLOOR_GB:
        print(json.dumps({"skipped": f"only {free:.1f} GB free (floor {DISK_FLOOR_GB} GB); "
                                    "free space first"}))
        return 0

    state = load_scan_state(proposals_dir)
    processed = set(state.get("processed_stems") or [])
    targets = pick(args.batch_size, store, processed)
    if not targets:
        print(json.dumps({"done": "every document has been through the pre-labeller"}))
        return 0
    print(json.dumps({"batch": [stem for stem, _ in targets]}), flush=True)

    folders: list[Path] = []
    for stem, target in targets:
        if training_running():
            print(json.dumps({"skipped": "training started mid-batch; the GPU belongs to training"}))
            return 0
        folder = stage(stem, target, proposals_dir)
        if folder is not None:
            folders.append(folder)

    batch_dir = proposals_dir / BATCH_DIR_NAME
    batch_dir.mkdir(parents=True, exist_ok=True)
    listing = batch_dir / f"batch_{time.strftime('%Y%m%d_%H%M%S')}.txt"
    listing.write_text("\n".join(str(f) for f in folders) + "\n", encoding="utf-8")

    cmd = [sys.executable, str(Path(__file__).with_name("scripts_model_prelabel.py")),
           "--weights", str(args.weights), "--batch", str(listing),
           "--out", str(proposals_dir / "runs"), "--device", args.device,
           "--model-tag", args.model_tag]
    print(json.dumps({"running": " ".join(cmd)}), flush=True)
    started = time.time()
    result = subprocess.run(cmd)
    out = {"exit": result.returncode, "seconds": round(time.time() - started, 1),
           "free_gb": round(disk_free_gb(data_root), 1), "stems": [stem for stem, _ in targets]}
    print(json.dumps(out), flush=True)
    state = load_scan_state(proposals_dir)
    state.setdefault("processed_stems", []).extend(stem for stem, _ in targets)
    state["last_scan_result"] = out
    save_scan_state(proposals_dir, state)
    return result.returncode


if __name__ == "__main__":
    raise SystemExit(main())
