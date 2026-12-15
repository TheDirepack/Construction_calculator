"""Opt-in reader for the page near-duplicate skip index (scripts_dedup_pages.py).

The pass writes ``<data_root>/duplicate_page_skip_index.json``: every scanned
page of every indexed PDF, its 4096-bit difference fingerprint, and, for
near-duplicate pages, the FIRST occurrence of that content (``duplicate_of``)
with the match distance and method. A separate section lists whole PDFs whose
every page duplicates another PDF (``fully_duplicate_documents``).

Consumers (training/eval enumeration, the annotator, the triage queue) only
*read* it, and only when asked to:

    from blueprint_symbols.duplicate_page_index import from_env
    index = from_env()                       # $DUPLICATE_PAGE_INDEX, or None

``DUPLICATE_PAGE_INDEX`` unset (or an index not passed) means behavior is
EXACTLY as before: every page is enumerated. An env var that names a missing
or invalid file is an error, never a silent fallback.

What the reader never does: move, merge or rewrite labels. A page's labels
stay bound to its own page file. Skipping a page leaves its labels unused;
``page_state``/report warnings exist so a human can decide what to do when a
kept page is unlabeled while a skipped duplicate is labeled.

Empty-label propagation (derived state, never a hand attestation): when the
kept page is marked "no target symbols" (verified empty), every duplicate
carries ``verified_no_symbols_derived_from`` pointing at that kept page, with
the match distance and method. Only the empty state propagates; positive
boxes never do (their coordinates are page-local, and renditions differ).

Keys are ``<path relative to the index's data_root>#p<1-based page>``, so an
index built on one machine reads the same on another (absolute paths are also
accepted when a consumer hands one in).
"""
from __future__ import annotations

import json
import os
from dataclasses import dataclass
from pathlib import Path

INDEX_FILENAME = "duplicate_page_skip_index.json"
INDEX_ENV = "DUPLICATE_PAGE_INDEX"
INDEX_FORMAT_VERSION = 1
INDEX_PURPOSE = "blueprint_page_near_duplicate_index"

# Page label states recorded in the index (and used for the alignment warnings).
LABEL_STATES = ("none", "partial", "complete", "verified_empty")


def page_key(pdf: str | Path, page: int, data_root: str | Path | None = None) -> str:
    """``<relative-or-absolute pdf>#p<1-based page>``, the index's page key."""
    pdf = Path(pdf)
    if data_root is not None:
        try:
            pdf = Path(pdf).resolve().relative_to(Path(data_root).resolve())
        except ValueError:
            pass                                  # outside the data root: absolute key
    return f"{pdf.as_posix()}#p{int(page)}"


@dataclass(frozen=True)
class DuplicatePageIndex:
    """A loaded skip index. Rows come straight from the JSON; lookups accept
    any path spelling of a PDF (resolved, relative to the data root, or by
    file name inside the folders the index knows)."""

    data_root: Path
    pages: dict[str, dict]                       # page key -> row
    documents: dict[str, dict]                   # relative pdf -> fully-duplicate document row
    warnings: tuple[dict, ...]
    source: Path | None = None

    # ------------------------------------------------------------------ load

    @classmethod
    def load(cls, path: str | Path) -> "DuplicatePageIndex":
        path = Path(path).expanduser()
        if not path.is_file():
            raise FileNotFoundError(f"duplicate page index not found: {path} "
                                    f"(run scripts_dedup_pages.py first, or unset {INDEX_ENV})")
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except ValueError as exc:
            raise ValueError(f"invalid duplicate page index JSON: {path}: {exc}") from exc
        if (not isinstance(data, dict) or data.get("format_version") != INDEX_FORMAT_VERSION
                or data.get("purpose") != INDEX_PURPOSE):
            raise ValueError(f"not a duplicate page skip index: {path}")
        root = Path(str(data.get("data_root") or path.parent)).resolve()
        pages = data.get("pages")
        if not isinstance(pages, dict):
            raise ValueError(f"index has no pages map: {path}")
        rows = {str(k): v for k, v in pages.items() if isinstance(v, dict)}
        documents = {}
        for row in data.get("fully_duplicate_documents") or []:
            if isinstance(row, dict) and row.get("pdf"):
                documents[str(row["pdf"])] = row
        return cls(data_root=root, pages=rows, documents=documents,
                   warnings=tuple(w for w in (data.get("warnings") or []) if isinstance(w, dict)),
                   source=path.resolve())

    @classmethod
    def from_dict(cls, data: dict, *, data_root: str | Path) -> "DuplicatePageIndex":
        """Build from an in-memory index (tests, script-internal reuse)."""
        return cls._from(data, Path(data_root).resolve())

    @classmethod
    def _from(cls, data: dict, root: Path) -> "DuplicatePageIndex":
        rows = {str(k): v for k, v in (data.get("pages") or {}).items() if isinstance(v, dict)}
        documents = {str(r["pdf"]): r for r in (data.get("fully_duplicate_documents") or [])
                     if isinstance(r, dict) and r.get("pdf")}
        return cls(data_root=root, pages=rows, documents=documents,
                   warnings=tuple(w for w in (data.get("warnings") or []) if isinstance(w, dict)))

    # ------------------------------------------------------------------ keys

    def key(self, pdf: str | Path, page: int) -> str:
        """The key a page would have in this index (data-root relative)."""
        return page_key(pdf, page, self.data_root)

    def _row(self, pdf: str | Path, page: int) -> dict | None:
        row = self.pages.get(self.key(pdf, page))
        if row is None and str(pdf) in self.pages:        # a full absolute key handed in
            row = self.pages[str(pdf)]
        return row

    # ------------------------------------------------------------------ lookups

    def page_skip(self, pdf: str | Path, page: int) -> dict | None:
        """The index row when this page is a marked duplicate of an earlier
        page (``duplicate_of`` set), else None — including when the page was
        never scanned (an absent index never excludes anything)."""
        row = self._row(pdf, page)
        return row if row is not None and row.get("duplicate_of") else None

    def page_row(self, pdf: str | Path, page: int) -> dict | None:
        """The row of any scanned page, kept or duplicate."""
        return self._row(pdf, page)

    def document_skip(self, pdf: str | Path) -> dict | None:
        """The row when the WHOLE PDF is a fully duplicate document (every
        page duplicates one other PDF, one page for one page): consumers skip
        it entirely. None otherwise. Matched by data-root-relative path (the
        index's key form) or by the exact absolute path spelling."""
        name = self._rel(pdf)
        if name is not None and name in self.documents:
            return self.documents[name]
        return self.documents.get(Path(pdf).as_posix())

    def derived_no_symbols(self, pdf: str | Path, page: int) -> str | None:
        """Page key of the verified-empty kept page this page duplicates
        (``verified_no_symbols_derived_from``), or None. Derived state: the
        duplicate is effectively empty, never relabeled, never trusted as a
        hand attestation."""
        row = self._row(pdf, page)
        return str(row["verified_no_symbols_derived_from"]) if row and row.get(
            "verified_no_symbols_derived_from") else None

    # ------------------------------------------------------------------ helpers

    def _rel(self, pdf: str | Path) -> str | None:
        try:
            return Path(pdf).resolve().relative_to(self.data_root).as_posix()
        except (ValueError, OSError):
            return None

    def summary(self) -> dict:
        return {"pages": len(self.pages),
                "duplicate_pages": sum(1 for r in self.pages.values() if r.get("duplicate_of")),
                "fully_duplicate_documents": len(self.documents),
                "warnings": len(self.warnings)}


# A loaded index per (path, mtime): blueprint_sets() and the annotator read the
# env index on every call, and re-reading a multi-megabyte JSON each time is waste.
_LOADED: dict[str, tuple[int, DuplicatePageIndex]] = {}


def from_env(env: str | None = None) -> DuplicatePageIndex | None:
    """The index named by ``$DUPLICATE_PAGE_INDEX`` (None when unset: nothing
    is filtered anywhere). A set variable naming a missing/invalid file raises:
    an opt-in filter must not silently degrade to "no filter"."""
    name = os.environ.get(INDEX_ENV) if env is None else env
    if not name:
        return None
    path = Path(name).expanduser()
    try:
        stamp = path.stat().st_mtime_ns
    except OSError as exc:
        raise FileNotFoundError(f"${INDEX_ENV} names a missing index: {path} "
                                f"(run scripts_dedup_pages.py, or unset {INDEX_ENV})") from exc
    cached = _LOADED.get(str(path))
    if cached is not None and cached[0] == stamp:
        return cached[1]
    index = DuplicatePageIndex.load(path)
    _LOADED[str(path)] = (stamp, index)
    return index