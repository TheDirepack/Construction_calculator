"""Compact the PDF corpus by the near-duplicate page index.

Reads a ``scripts_dedup_pages.py`` index and rewrites, in place, every PDF
that carries pages already present elsewhere: the duplicate pages are
dropped and the pages after them are renumbered in the label store so every
box stays bound to its own page. Whole documents whose every page duplicates
another PDF are dropped outright when the label store holds nothing for them.

Rules:

* A page with ANY label-store record (labels, attestations, page files) is
  never stripped - the human's marks are inviolable. Pages without records
  are the only ones removed.
* Stripping shifts later pages, so each affected document's store entries are
  renumbered in the same run: ``document.json`` targets, the labels JSON's
  page keys and ``page_index``, the page image files, and page JSON files.
* Every rewrite is verified before it replaces the original: the kept pages
  of the new PDF are re-fingerprinted with the indexer's own recipe and must
  match the index rows exactly. A mismatch keeps the original untouched.
* The original is moved aside to ``work/compact_backup/`` only after its
  replacement verifies, and deleted immediately after - the point of the run
  is the space, so the peak is one extra PDF at a time.

    python scripts_compact_duplicates.py --index work/dedup_report.json \
        --data-root data/blueprints_and_libraries      # plan only
    ... --apply                                        # rewrite in place

The PDFs and the label store live beside each other (``devices/`` next to
each drawing), so the store root defaults to the data root itself.
"""
from __future__ import annotations

import argparse
import importlib.util
import json
import re
import shutil
import subprocess
import sys
from pathlib import Path

PAGE_FILE_RE = re.compile(r"^(?P<stem>.+?)_p(?P<num>\d{4,})\.json$")
IMAGE_FILE_RE = re.compile(r"^(?P<stem>.+?_)?page_(?P<num>\d{4,})_(?P<rest>.+)$")


def _load_json(path: Path) -> dict:
    if path.is_file():
        try:
            return json.loads(path.read_text(encoding="utf-8"))
        except ValueError:
            return {}
    return {}


def _write_json(path: Path, data: dict) -> None:
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, indent=2, default=str), encoding="utf-8")
    tmp.replace(path)


def _import_indexer(repo: Path):
    spec = importlib.util.spec_from_file_location("dedup_pages", repo / "scripts_dedup_pages.py")
    module = importlib.util.module_from_spec(spec)
    sys.modules["dedup_pages"] = module
    spec.loader.exec_module(module)
    return module


# ------------------------------------------------------------------ store side

def store_documents(store: Path) -> dict[str, Path]:
    """PDF basename -> its label-store document folder."""
    out: dict[str, Path] = {}
    for folder in (store / "devices", store / "evaluation" / "devices"):
        if not folder.is_dir():
            continue
        for doc in folder.iterdir():
            meta = _load_json(doc / "document.json")
            if not meta:
                continue
            source = meta.get("source") or (meta.get("document") or {}).get("path") or ""
            name = Path(str(source)).name
            if name:
                out.setdefault(name, doc)
    return out


def doc_records(doc_dir: Path) -> dict[int, dict]:
    """Page number -> what the store holds for it (labels JSON entry, page
    JSON file, image file); empty when nothing was ever saved for the page."""
    records: dict[int, dict] = {}
    labels = _load_json(doc_dir / f"{_prefix(doc_dir)}_labels.json")
    for key, entry in (labels.get("pages") or {}).items():
        records[int(key)] = {"entry": True}
    for page_json in doc_dir.glob("*_p*.json"):
        m = PAGE_FILE_RE.match(page_json.name)
        if m:
            records.setdefault(int(m.group("num")), {})["page_file"] = page_json.name
    images = doc_dir / "images"
    if images.is_dir():
        for image in images.iterdir():
            m = IMAGE_FILE_RE.match(image.name)
            if m:
                records.setdefault(int(m.group("num")), {})["image"] = image.name
    return records


def _prefix(doc_dir: Path) -> str:
    meta = _load_json(doc_dir / "document.json")
    return meta.get("json_prefix") or doc_dir.name


def renumber_store(doc_dir: Path, mapping: dict[int, int]) -> dict:
    """Move a document's store entries from old to new page numbers.

    ``mapping`` is old page -> new page for the kept pages only.
    """
    moved = {"labels": 0, "page_files": 0, "images": 0, "targets": 0}
    # document.json targets (1-based page keys)
    meta_path = doc_dir / "document.json"
    meta = _load_json(meta_path)
    targets = meta.get("targets") or {}
    if targets:
        meta["targets"] = {str(mapping[int(k)]): v for k, v in targets.items() if int(k) in mapping}
        moved["targets"] = len(meta["targets"])
        _write_json(meta_path, meta)
    # labels JSON page keys + page_index
    labels_path = doc_dir / f"{_prefix(doc_dir)}_labels.json"
    labels = _load_json(labels_path)
    pages = labels.get("pages") or {}
    if pages:
        new_pages = {}
        for key, entry in pages.items():
            new = mapping.get(int(key))
            if new is None:
                continue
            entry = dict(entry)
            if "page_index" in entry:
                entry["page_index"] = new - 1
            new_pages[str(new)] = entry
            moved["labels"] += 1
        labels["pages"] = {k: new_pages[k] for k in sorted(new_pages, key=int)}
        _write_json(labels_path, labels)
    # page JSON files and page images: renamed through a staging suffix so a
    # renumbering can't collide, and a stripped page's file goes with it
    for directory, pattern, key in ((doc_dir, PAGE_FILE_RE, "page_files"),
                                    (doc_dir / "images", IMAGE_FILE_RE, "images")):
        if not directory.is_dir():
            continue
        moves = []
        for candidate in sorted(directory.iterdir()):
            m = pattern.match(candidate.name)
            if not m:
                continue
            old = int(m.group("num"))
            new = mapping.get(old)
            if new is None:
                candidate.unlink(missing_ok=True)    # stripped page's artefacts
                moved[key] += 1
                continue
            if new != old:
                moves.append((candidate, old, new))
        for path, _old, _new in moves:
            path.rename(path.with_name(path.name + ".renum"))
        for path, old, new in moves:
            staged = path.with_name(path.name + ".renum")
            new_name = re.sub(rf"(?<=_)0*{old}(?=_)", f"{new:04d}", path.name)
            staged.rename(path.with_name(new_name))
            moved[key] += 1
    return moved


# ------------------------------------------------------------------ pdf side

PDF_TIMEOUT_S = 120     # fitz can block forever on a malformed xref


def _write_kept_pages(pdf: Path, kept_pages: list[int], out_path: Path) -> None:
    import fitz

    with fitz.open(pdf) as doc:
        doc.select([p - 1 for p in kept_pages])
        doc.save(out_path, garbage=4, deflate=True)


def compact_pdf(pdf: Path, rel: str, kept_pages: list[int], out_path: Path, indexer) -> bool:
    """Write ``pdf``'s kept pages to ``out_path`` and verify the fingerprints.

    The write runs in a child process with a time limit, so a corrupt PDF that
    hangs or crashes MuPDF is reported as a failure instead of stopping the run.
    """
    import multiprocessing

    writer = multiprocessing.Process(target=_write_kept_pages, args=(pdf, kept_pages, out_path), daemon=True)
    writer.start()
    writer.join(PDF_TIMEOUT_S)
    if writer.is_alive():
        writer.kill()
        writer.join()
    if writer.exitcode != 0:
        return False
    rows = {row["page"]: row for row in indexer.page_rows_for_pdf(out_path)}
    for new, old in enumerate(kept_pages, start=1):
        want = _index_rows.get((rel, old))
        got = rows.get(new)
        if got is None or want is None or got.get("fingerprint") != want.get("fingerprint"):
            return False
    return True


_index_rows: dict[tuple[str, int], dict] = {}


def _prune_empty(path: Path, stop: Path) -> None:
    """Remove now-empty backup directories up to (not including) ``stop``."""
    try:
        path.relative_to(stop)
    except ValueError:
        return
    while path != stop:
        try:
            path.rmdir()
        except OSError:
            return
        path = path.parent


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--index", type=Path, required=True)
    p.add_argument("--data-root", type=Path, required=True)
    p.add_argument("--apply", action="store_true",
                   help="rewrite in place; without it only the plan is printed")
    p.add_argument("--backup-dir", type=Path, default=None,
                   help="where replaced originals go before deletion "
                        "(default <data-root>/../work/compact_backup)")
    args = p.parse_args(argv)

    data_root = args.data_root.resolve()
    store = data_root / "1_blueprints"      # PDFs and label folders live here
    if not (store / "devices").is_dir():
        store = data_root
    repo = Path(__file__).resolve().parent
    indexer = _import_indexer(repo)

    index = json.loads(args.index.read_text())
    rows = index.get("pages") or {}
    global _index_rows
    _index_rows = {(row["pdf"], int(row["page"])): row for row in rows.values()}

    by_pdf: dict[str, dict[int, dict]] = {}
    for row in rows.values():
        by_pdf.setdefault(row["pdf"], {})[int(row["page"])] = row

    whole_docs = {d["pdf"]: d for d in index.get("fully_duplicate_documents") or []}
    docs_by_name = store_documents(store)
    backup_dir = args.backup_dir or (store.parent.parent / "work" / "compact_backup")

    plan: list[dict] = []
    for rel in sorted(by_pdf, key=str.casefold):
        pdf = data_root / rel
        if not pdf.is_file():
            continue
        page_rows = by_pdf[rel]
        all_pages = sorted(page_rows)
        dup_pages = {p for p, r in page_rows.items() if r.get("duplicate_of")}
        doc_dir = docs_by_name.get(pdf.name)
        records = doc_records(doc_dir) if doc_dir else {}
        protected = {p for p in records if p in dup_pages}
        strip = dup_pages - protected

        if not strip:
            if dup_pages:
                plan.append({"pdf": rel, "action": "keep", "reason": "duplicates all carry labels"})
            continue
        kept = [p for p in all_pages if p not in strip]

        if not kept:
            # every page is a duplicate: drop the whole PDF when nothing is
            # recorded for it, otherwise keep it untouched
            if records:
                plan.append({"pdf": rel, "action": "keep", "reason": "whole-document duplicate but labelled"})
                continue
            plan.append({"pdf": rel, "action": "drop_document", "pages": len(all_pages)})
            if args.apply:
                target = backup_dir / rel
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.move(str(pdf), target)
                target.unlink(missing_ok=True)
                _prune_empty(target.parent, backup_dir)
            continue

        mapping = {old: new for new, old in enumerate(kept, start=1)}
        entry = {"pdf": rel, "action": "compact", "stripped": sorted(strip),
                 "kept_pages": len(kept), "label_protected": sorted(protected),
                 "store": doc_dir.name if doc_dir else None}
        plan.append(entry)
        if not args.apply:
            continue

        tmp = pdf.with_name(pdf.name + ".compacting")
        if not compact_pdf(pdf, rel, kept, tmp, indexer):
            tmp.unlink(missing_ok=True)
            entry["action"] = "keep"
            entry["reason"] = "PDF could not be rewritten or verified; original untouched"
            continue
        target = backup_dir / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.move(str(pdf), target)                 # original aside, first
        try:
            tmp.replace(pdf)                         # compacted PDF in place
            if records:
                entry["renumbered"] = renumber_store(doc_dir, mapping)
        except Exception as exc:                     # any failure: restore
            shutil.move(str(target), pdf)
            tmp.unlink(missing_ok=True)
            entry["action"] = "keep"
            entry["reason"] = f"store renumbering failed ({exc}); original restored"
            continue
        target.unlink(missing_ok=True)               # the point is the space
        _prune_empty(target.parent, backup_dir)
        entry["bytes_after"] = pdf.stat().st_size

    before = sum((data_root / rel).stat().st_size for rel in by_pdf if (data_root / rel).is_file())
    after = sum((data_root / rel).stat().st_size for rel in by_pdf if (data_root / rel).is_file())
    print(json.dumps({
        "apply": args.apply,
        "documents": len(plan),
        "compacted": sum(1 for e in plan if e.get("action") == "compact"),
        "dropped": sum(1 for e in plan if e.get("action") == "drop_document"),
        "kept": sum(1 for e in plan if e.get("action") == "keep"),
        "plan": plan,
        "corpus_gib_before": round(before / 2**30, 2),
        "corpus_gib_after": round(after / 2**30, 2),
    }, indent=1))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())