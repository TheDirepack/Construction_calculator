"""Page-level near-duplicate index for the blueprint PDF corpus (read-only pass).

    python scripts_dedup_pages.py --data-root /path/to/blueprints_and_libraries
    python scripts_dedup_pages.py --pdfs 1_blueprints/wisdot_20220111001plan.pdf 1_blueprints/wisdot_20220111002plan.pdf
    python scripts_dedup_pages.py --limit 200          # incremental, cache-backed

Many pages repeat across drawing sets: DOT standard sheets bound into many
contracts, letter-reduced re-issues, addenda re-issuing sheets, rescans at
different DPI/compression. Byte hashes fail on all of those (recompression
changes every byte). This pass renders every page of every indexed PDF as a
normalized thumbnail and indexes near-duplicates so that training and the
labeling workflow can train / show each sheet once.

WHAT IT DOES
  1. Walk ``1_blueprints`` + ``1_blueprints/evaluation`` plus the PDFs behind
     the label stores (``--pdfs`` restricts the walk to named files; ``--limit``
     caps this run). Files are NEVER modified.
  2. Render every page at a normalized size (64 px long side, grayscale, from
     the page's own box so DPI is irrelevant) and record
       - the SHA-256 of that render (exact fast path: identical drawing ops,
         e.g. the same sheet bound into a rebuilt PDF, render identically);
       - a 4096-bit difference fingerprint
         (``blueprint_symbols.label_schema.page_fingerprint``: a 64x65
         INTER_AREA downscale, horizontal gradient bits with a +2 grey
         tolerance — robust to resize, JPEG recompression, brightness shifts).
  3. Cluster: exact-SHA groups first, then fingerprint matches within
     ``--threshold`` differing bits (default 128 of 4096; measured on this
     corpus: true duplicates 0-93, rescans 3-8, distinct text-poor sheets
     196+). Candidates are visited in the deterministic page order, the
     same-numbered page first, and the first candidate that passes the text
     gate owns the page. Keep-FIRST: the first occurrence of a cluster in
     (data-root-relative path, page) order is kept; later duplicates point
     at it with ``duplicate_of``, ``distance`` and ``method``.
  4. Whole PDFs whose every page duplicates one other PDF page-for-page are
     listed separately under ``fully_duplicate_documents``; consumers skip
     those PDFs completely.
  5. Label alignment is inviolable: a page's labels stay bound to its page
     file. Nothing is remapped, transferred or merged. When a kept page is
     unlabeled while a skipped duplicate is labeled, nothing moves — a
     WARNING row is written so a human can decide.
  6. Empty-label propagation (derived state only): when the kept page is
     marked "no target symbols" (verified empty), every duplicate gets
     ``verified_no_symbols_derived_from`` pointing at that kept page (with
     the match distance/method). Those pages count as effectively empty for
     labeling queues and may be used as verified negatives, but they are
     never written into any label file and never presented as a hand
     attestation; the annotator shows them as auto-resolved and the user can
     still inspect and override. Only the EMPTY state propagates — positive
     boxes never do: label coordinates are page-local and renditions differ
     geometrically, so a box from one rendition must never move to another.

OUTPUT: ``<data_root>/duplicate_page_skip_index.json`` (atomic write) plus a
sidecar cache ``duplicate_page_skip_index.cache.json`` keyed by the PDF file
SHA-256, so a rerun skips rendering for unchanged files. Consumers opt in with
``$DUPLICATE_PAGE_INDEX`` (or an explicit index argument); with no index,
enumeration everywhere is unchanged.

RESEARCH BASIS (page near-duplicate detection for rendered/scanned pages)
  * Meta's PDQ hash (256-bit DCT, production near-duplicate threshold <= 31
    of 256 bits): https://github.com/facebook/ThreatExchange/blob/main/pdq/README.md
  * Measured pHash vs dHash on re-encode/resize/brightness vs crop/rotate:
    https://cstsolution.com/blog/finding-duplicate-images (pHash recovers
    95.6% of photometric changes, dHash 93.6%; thresholds of 10 are too loose
    for 64-bit hashes; "0-5 bits usually means the same image")
  * Hamming distance moved by each transform (pHash / dHash / aHash), e.g.
    resize 50% + JPEG q40 = 0 bits, brightness +30% = 2/3/4 bits, 10% crop =
    24/20/11 bits, mirror = 32/46/28 bits:
    https://mojoauth.com/security-guides/phash-vs-dhash
  * Thresholds that keep 95% of true copies under a 64-bit hash: dHash <= 15
    (synthetic) / <= 7 (photographs); false-match rates measured per hash:
    https://gudoshnikovn.github.io/libphash/theory/comparing
  * Libraries benchmarked for "transformed" duplicates (imagededup):
    hashing methods find resized copies easily but lose transformed ones;
    https://idealo.github.io/imagededup/user_guide/benchmarks
  * Hybrid (text + image) document near-duplicate detection and the
    human-in-the-loop preference (KB digital heritage):
    http://www.victordeboer.com/finding-near-duplicates-in-digital-heritage-collections

DESIGN CONSEQUENCES: the corpus threat model is re-encode/resize/brightness
(rescans, JPEG recompression, letter-reduced re-issues) — exactly what
difference hashes survive — not rotation/cropping, which no perceptual hash
survives without dihedral indexing (noted as a known limit below).

TWO SIGNALS, ONE CANONICAL IMPLEMENTATION: a fingerprint match must be
confirmed by the page's text layer when both pages carry enough text — a
word-set MinHash (bottom-k, one permutation) estimating Jaccard >= 0.9, the
documented near-copy default (https://getinterlock.ai/docs/data-management/dataset-deduplication;
texts with too little evidence are left to the image hash alone). Measured on
this corpus: a re-issued DOT standard-sheet book differs from the earlier
issue by one word ("july" vs "january") and estimates 0.985-0.988, while a
genuinely different sheet estimates 0.2; the render fingerprints of the two
issues sit 7 bits apart against ~690+ for distinct sheets. For text-rich
documents text is the strongest duplicate signal (the KB near-duplicate study
found text hashing alone perfect on text-rich documents and recommended text +
image hybrids for scans:
http://www.victordeboer.com/finding-near-duplicates-in-digital-heritage-collections).
No new dependency is needed: the existing numpy + PyMuPDF stack implements the
render, the dHash (``label_schema.page_fingerprint`` / ``PageFingerprints``)
and the MinHash. Exact-SHA grouping of the normalized render follows the
established page-level-reuse pattern (fixed cleanup recipe, then SHA-256 of
the normalized raster: https://cspaper.org/articles/page-level-reuse), and
conflicting label states produce review warnings rather than automatic merges
(https://ocr.link/prevent-duplicate-ocr-processing-document-fingerprints-reprocessing-rules).

KNOWN LIMITS (honest reporting matters more than a big duplicate count):
rotated or cropped renditions, and rescans with skew/noise, are not matched
(no perceptual hash is, without dihedral indexing or feature matching); pages
whose nearest fingerprint match fails the text gate are kept, never dropped.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import sys
import tempfile
from collections import Counter, deque
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path
from typing import Any

import numpy as np

from blueprint_symbols.label_schema import SAME_PAGE_MAX_BITS, page_fingerprint

CACHE_FORMAT_VERSION = 4          # bump when the render/fingerprint recipe changes
INDEX_FILENAME = "duplicate_page_skip_index.json"
LONG_SIDE_PX = 64                 # normalized render: longest page side in pixels
MAX_SCAN_BYTES = 45 * 1024 * 1024  # files above this are recorded as skipped_too_large
# Text gate: an estimated word-set Jaccard at or above this (with at least
# MIN_TEXT_WORDS distinct words on both sides) accepts a fingerprint match.
# 0.9 is the documented near-copy default for text deduplication
# (https://getinterlock.ai/docs/data-management/dataset-deduplication); pages
# with less text than that carry too little evidence and are matched on the
# image hash alone.
TEXT_JACCARD_MIN = 0.9
TEXT_MIN_WORDS = 8
TEXT_MINHASH_K = 32                # 16-shingle minhash signal: small enough to keep the
                                   # whole-page table in RAM (the gate's estimator stays
                                   # unbiased at any k), replaces the 96-word recipe
# Bottom-k one-permutation MinHash over the page's distinct words: a compact
# text signature (the KB near-duplicate study found text hashing alone
# perfect on text-rich documents; MinHash is its standard estimator).
TEXT_MINHASH_K = 32
# Default near-duplicate threshold for this pass, measured with page_fingerprint
# (4096 bits) on this corpus and on controlled re-render probes:
#   * true duplicates in two real smoke batches (WisDOT/CDOT/ODOT standard
#     sheets re-bound into other contracts, canadabuys/usac re-issued
#     documents): 0-93 bits, median 7;
#   * a rescan of an already-rasterized sheet at other JPEG quality and page
#     size (the corpus' rescan pattern): 3-8 bits;
#   * a vector sheet re-issued as a JPEG raster (letter-reduced re-issues):
#     ~161-180 bits, whatever the quality or page size — the vector-vs-raster
#     render difference, not the rescale, dominates;
#   * DISTINCT text-poor (scanned) pages: closest pair measured 196 bits;
#   * distinct text-rich pages can sit at 7-15 bits (a shared template) and are
#     separated by the text gate, not by this threshold.
# 128 keeps ~37% headroom over the observed true duplicates and stays ~35%
# below the measured distinct-sheet floor. Use --threshold 192 to also catch
# the vector->raster re-issue band, or SAME_PAGE_MAX_BITS (64) for strict
# matching; the threshold is the pass' precision/recall knob.
DEFAULT_MAX_DISTANCE = 128


# --------------------------------------------------------------------------- data root

def default_data_root() -> Path:
    """``$BPS_DATA_ROOT``, else the ``blueprints_and_libraries`` folder beside
    this checkout (``data/`` first, as on the training machine)."""
    env = os.environ.get("BPS_DATA_ROOT")
    if env:
        return Path(env).expanduser().resolve()
    here = Path.cwd()
    candidates = [here / "data" / "blueprints_and_libraries",
                  here / "blueprints_and_libraries",
                  Path(__file__).resolve().parents[2] / "blueprints_and_libraries",
                  Path(__file__).resolve().parents[3] / "blueprints_and_libraries"]
    for candidate in candidates:
        if (candidate / "1_blueprints").is_dir():
            return candidate.resolve()
    return candidates[0].resolve()


# --------------------------------------------------------------------------- rendering

def _import_pymupdf():
    try:
        import pymupdf
    except ImportError as exc:
        raise RuntimeError("PyMuPDF is required: python -m pip install pymupdf") from exc
    return pymupdf


def file_sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def render_page(doc, page, *, long_side: int = LONG_SIDE_PX):
    """The normalized thumbnail of a PDF page: grayscale, longest side
    ``long_side`` pixels, scaled from the page's own box (a page's DPI and
    pixel size cancel out). Deterministic for identical page content."""
    rect = page.rect
    longest = max(rect.width, rect.height)
    if longest <= 0:
        raise ValueError(f"empty page box: {rect}")
    scale = long_side / longest
    pix = page.get_pixmap(matrix=_matrix(scale), colorspace=_cs_gray(), alpha=False)
    return np.frombuffer(pix.samples, dtype=np.uint8).reshape(pix.height, pix.width)


def _matrix(scale: float):
    return _import_pymupdf().Matrix(scale, scale)


def _cs_gray():
    return _import_pymupdf().csGRAY


def render_digest(image) -> str:
    """SHA-256 of the normalized render: equal bytes mean the same drawing
    ops produced identical pixels (the same sheet bound into a rebuilt PDF)."""
    digest = hashlib.sha256()
    digest.update(f"{image.shape[1]}x{image.shape[0]}|".encode())
    digest.update(np.ascontiguousarray(image, dtype=np.uint8).tobytes())
    return digest.hexdigest()


def normalized_text(page) -> str:
    """A page's text layer, whitespace-collapsed and casefolded: the second
    duplicate signal (``None`` for pages whose text cannot be extracted)."""
    try:
        raw = page.get_text("text") or ""
    except Exception:
        return ""
    return " ".join(raw.split()).casefold()


def text_minhash(text: str, k: int = TEXT_MINHASH_K) -> list[str]:
    """Bottom-k one-permutation MinHash over the page's distinct words: a
    compact signature whose overlap estimates the word-set Jaccard."""
    words = sorted(set(text.split()))
    if not words:
        return []
    digests = sorted(int.from_bytes(hashlib.blake2b(w.encode("utf-8"), digest_size=8).digest())
                     for w in words)
    return [f"{value:016x}" for value in digests[:k]]


def text_jaccard_estimate(a: list[str], b: list[str]) -> float:
    if not a or not b:
        return 0.0
    return len(set(a) & set(b)) / max(1, min(len(a), len(b)))


def page_rows_for_pdf(pdf: Path, *, long_side: int = LONG_SIDE_PX) -> list[dict]:
    """Every page of a PDF as an index row in progress (render SHA,
    fingerprint, geometry, ink statistics, text MinHash). Raises on
    unreadable PDFs."""
    pymupdf = _import_pymupdf()
    rows = []
    with pymupdf.open(pdf) as doc:
        for page in doc:
            try:
                image = render_page(doc, page, long_side=long_side)
                text = normalized_text(page)
            except Exception as exc:                     # a page we cannot rasterize
                rows.append({"page": page.number + 1, "error": f"{type(exc).__name__}: {exc}"})
                continue
            rows.append({
                "page": page.number + 1,
                "render_sha256": render_digest(image),
                "fingerprint": page_fingerprint(image),
                "page_width_pt": round(float(page.rect.width), 2),
                "page_height_pt": round(float(page.rect.height), 2),
                "ink_fraction": round(float((image < 200).mean()), 5),
                "featureless": bool(float(image.std()) < 3.0),
                "has_text": bool(text),
                "text_minhash": text_minhash(text, k=TEXT_MINHASH_K) if text else [],
            })
    return rows


# --------------------------------------------------------------------------- cache

def load_cache(path: Path) -> dict:
    if not path.is_file():
        return {"format_version": CACHE_FORMAT_VERSION, "pdfs": {}}
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {"format_version": CACHE_FORMAT_VERSION, "pdfs": {}}
    if not isinstance(data, dict) or data.get("format_version") != CACHE_FORMAT_VERSION:
        return {"format_version": CACHE_FORMAT_VERSION, "pdfs": {}}
    if not isinstance(data.get("pdfs"), dict):
        data["pdfs"] = {}
    return data


def write_json_atomic(path: Path, payload: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, name = tempfile.mkstemp(prefix="." + path.name + ".", suffix=".tmp", dir=path.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            json.dump(payload, handle, indent=1, ensure_ascii=False, sort_keys=False)
            handle.write("\n")
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(name, path)
    finally:
        if os.path.exists(name):
            os.unlink(name)


# --------------------------------------------------------------------------- discovery

def _direct_pdfs(folder: Path) -> list[Path]:
    if not folder.is_dir():
        return []
    return sorted(p.resolve() for p in folder.iterdir()
                  if p.is_file() and p.suffix.casefold() == ".pdf")


def label_store_sources(data_root: Path) -> list[Path]:
    """The PDFs behind the label stores (documents' sources, both drawing
    folders): a labeled drawing may live anywhere the store can see it."""
    from annotator import label_store
    blueprints = data_root / "1_blueprints"
    if not blueprints.is_dir():
        return []
    found: set[Path] = set()
    try:
        documents = list(label_store.iter_documents(blueprints, skip_missing=True))
    except Exception:
        return []
    for doc in documents:
        if doc.kind == "pdf":
            try:
                found.add(Path(doc.source).resolve())
            except OSError:
                continue
    return sorted(found)


def discover_pdfs(data_root: Path, *, only: list[Path] | None = None,
                  label_store: bool = True) -> list[Path]:
    """PDFs to index: both drawing folders, the label-store PDFs, or exactly
    ``only`` (an explicit ``--pdfs`` list). Casefolded-name duplicates between
    the folders keep the evaluation copy (blueprint_sets' rule)."""
    if only is not None:
        seen: dict[str, Path] = {}
        for pdf in only:
            path = Path(pdf).expanduser().resolve()
            if path.is_file():
                seen.setdefault(path.as_posix().casefold(), path)
        return sorted(seen.values(), key=lambda p: p.as_posix().casefold())
    blueprints = data_root / "1_blueprints"
    evaluation = blueprints / "evaluation"
    found = {p.as_posix().casefold(): p for p in _direct_pdfs(evaluation)}
    found.update({p.as_posix().casefold(): p for p in _direct_pdfs(blueprints)})
    if label_store:
        for pdf in label_store_sources(data_root):
            found.setdefault(pdf.as_posix().casefold(), pdf)
    return sorted(found.values(), key=lambda p: p.as_posix().casefold())


def source_role(pdf: Path, data_root: Path) -> str:
    try:
        rel = pdf.resolve().relative_to(data_root.resolve()).as_posix()
    except ValueError:
        return "label_store"
    if rel.startswith("1_blueprints/evaluation/"):
        return "evaluation"
    if rel.startswith("1_blueprints/"):
        return "train"
    return "label_store"


# --------------------------------------------------------------------------- label states

def label_states(store: Path, *, only_pdfs: set[Path] | None = None) -> dict[tuple[str, int], str]:
    """(resolved PDF, 1-based page) -> label state of that saved page, read
    from the label stores (nothing is written). ``only_pdfs`` restricts the
    scan to the documents whose source is in the indexed set."""
    from annotator import label_store
    states: dict[tuple[str, int], str] = {}
    try:
        documents = list(label_store.iter_documents(store, skip_missing=True))
    except Exception:
        return states
    for doc in documents:
        if doc.kind != "pdf":
            continue
        try:
            source = Path(doc.source).resolve()
        except OSError:
            continue
        if only_pdfs is not None and source not in only_pdfs:
            continue
        for page, data in doc.saved_pages().items():
            instances = [i for i in (data.get("instances") or []) if isinstance(i, dict)]
            if data.get("verified_no_symbols") is True:
                state = "verified_empty"
            elif data.get("annotation_completeness_verified") is True:
                state = "complete"
            elif instances:
                state = "partial"
            else:
                state = "none"
            states[(str(source), int(page))] = state
    return states


# --------------------------------------------------------------------------- clustering

def _text_gate(kept: dict | None, entry: dict) -> bool:
    """Second signal before a fingerprint match is accepted.

    Perceptual hashes alone collide on sparse, template-like line-art: two
    sheets sharing a border, title block or legend frame can hash within a
    few bits although their content differs. Extracted text is the strongest
    duplicate signal for text-rich pages (the KB near-duplicate study found
    text hashing alone perfect on text-rich documents and recommended text +
    image hybrids for scans:
    http://www.victordeboer.com/finding-near-duplicates-in-digital-heritage-collections).

    When BOTH pages carry enough text (``TEXT_MIN_WORDS`` distinct words), an
    estimated word-set Jaccard of at least ``TEXT_JACCARD_MIN`` is required:
    a re-issued sheet differing only in a revision stamp measures ~0.99, a
    different sheet ~0.2. Pages with too little text (or a scan with none)
    carry too little evidence and are matched on the image hash alone. A
    failed gate keeps the page (never a silent drop)."""
    kept = kept or {}
    if not kept.get("has_text") or not entry.get("has_text"):
        return True                                     # a scan: the image match stands alone
    a, b = kept.get("text_minhash") or [], entry.get("text_minhash") or []
    if len(a) < TEXT_MIN_WORDS or len(b) < TEXT_MIN_WORDS:
        return True                                     # too little evidence either way
    return text_jaccard_estimate(a, b) >= TEXT_JACCARD_MIN


def _render_task(args: tuple[str, int]) -> dict:
    """Worker process: render one PDF's page rows under the shared per-PDF timeout."""
    pdf, long_side = args
    return _render_task_timeout(pdf, long_side)


class _SeenPages:
    """The kept fingerprints with candidate matching.

    label_schema.PageFingerprints matches one candidate within
    SAME_PAGE_MAX_BITS; clustering needs every kept page within an explicit
    threshold (ordered by distance) plus the same-page-number preference, so
    the pass keeps its own small index instead of forking the core module.

    Fingerprints are stored packed (512 bytes per page) and distances are
    computed in chunks: a 35k-page corpus must not materialize a
    35k x 4096 bool temporary per page (that is what OOM-killed the first
    full-corpus run).
    """

    CHUNK = 2048

    def __init__(self) -> None:
        import numpy as np

        self._np = np
        self._packed = np.zeros((0, 512), dtype=np.uint8)
        self._names: list[str] = []

    @staticmethod
    def _unpack(fingerprint: str):
        import numpy as np

        return np.unpackbits(np.frombuffer(bytes.fromhex(fingerprint), np.uint8)).astype(bool)

    def _packed_bits(self) -> np.ndarray:
        return self._packed if self._packed.shape[0] else self._np.zeros((0, 512), np.uint8)

    def matches_within(self, fingerprint: str, *, threshold: int | None = None):
        threshold = SAME_PAGE_MAX_BITS if threshold is None else int(threshold)
        bits = self._unpack(fingerprint)
        if not self._names:
            return []
        np = self._np
        found: list[tuple[str, int]] = []
        for start in range(0, len(self._names), self.CHUNK):
            chunk = self._packed_bits()[start:start + self.CHUNK]
            distance = np.unpackbits(chunk, axis=1).astype(bool)
            gap = (distance != bits).sum(axis=1)
            for local in np.flatnonzero(gap <= threshold):
                found.append((self._names[start + int(local)], int(gap[local])))
        found.sort(key=lambda item: item[1])
        return found

    def add(self, fingerprint: str) -> None:
        import numpy as np

        self._packed = np.vstack([self._packed,
                                  np.packbits(self._unpack(fingerprint))[None]])
        self._names.append("")

    def name_last(self, key: str) -> None:
        self._names[-1] = key

CACHE_FORMAT_VERSION = 4          # bump when the render/fingerprint recipe changes
INDEX_FILENAME = "duplicate_page_skip_index.json"
LONG_SIDE_PX = 64                 # normalized render: longest page side in pixels
# Text gate: an estimated word-set Jaccard at or above this (with at least
# MIN_TEXT_WORDS distinct words on both sides) accepts a fingerprint match.
# 0.9 is the documented near-copy default for text deduplication
# (https://getinterlock.ai/docs/data-management/dataset-deduplication); pages
# with less text than that carry too little evidence and are matched on the
# image hash alone.
TEXT_JACCARD_MIN = 0.9
TEXT_MIN_WORDS = 8
# Bottom-k one-permutation MinHash over the page's distinct words: a compact
# text signature (the KB near-duplicate study found text hashing alone
# perfect on text-rich documents; MinHash is its standard estimator).
TEXT_MINHASH_K = 96
# Default near-duplicate threshold for this pass, measured with page_fingerprint
# (4096 bits) on this corpus and on controlled re-render probes:
#   * true duplicates in two real smoke batches (WisDOT/CDOT/ODOT standard
#     sheets re-bound into other contracts, canadabuys/usac re-issued
#     documents): 0-93 bits, median 7;
#   * a rescan of an already-rasterized sheet at other JPEG quality and page
#     size (the corpus' rescan pattern): 3-8 bits;
#   * a vector sheet re-issued as a JPEG raster (letter-reduced re-issues):
#     ~161-180 bits, whatever the quality or page size — the vector-vs-raster
#     render difference, not the rescale, dominates;
#   * DISTINCT text-poor (scanned) pages: closest pair measured 196 bits;
#   * distinct text-rich pages can sit at 7-15 bits (a shared template) and are
#     separated by the text gate, not by this threshold.
# 128 keeps ~37% headroom over the observed true duplicates and stays ~35%
# below the measured distinct-sheet floor. Use --threshold 192 to also catch
# the vector->raster re-issue band, or SAME_PAGE_MAX_BITS (64) for strict
# matching; the threshold is the pass' precision/recall knob.
DEFAULT_MAX_DISTANCE = 128


# --------------------------------------------------------------------------- data root


class ClusterState:
    """Streaming keep-first near-duplicate state: add one PDF's page rows at a
    time and duplicates are emitted immediately. No page list is ever held for
    the whole corpus — see ``from_cache``/``add_entries``."""

    def __init__(self, *, threshold: int):
        self.threshold = threshold
        self.exact: dict[str, str] = {}          # render SHA -> kept page key
        self.seen = _SeenPages()
        self.kept_meta: dict[str, dict] = {}
        self.rows: dict[str, dict] = {}

    def to_cache(self) -> dict:
        """The full streaming state, so a later chunk resumes instead of
        re-clustering every already-indexed page from scratch."""
        return {"threshold": self.threshold, "rows": self.rows,
                "exact": self.exact, "kept_meta": self.kept_meta}

    def load_cache(self, payload: dict) -> None:
        """Restore state written by ``to_cache`` and rebuild the fingerprint
        index in one bulk numpy operation (a per-page vstack would be O(n^2)).

        Only a seed produced under the SAME threshold is usable: decisions are
        threshold-dependent, so a changed threshold forces a full re-cluster
        (the caller treats a rejected seed as absent)."""
        import numpy as np
        if payload.get("threshold") != self.threshold:
            raise ValueError("cluster seed threshold mismatch")
        self.rows = dict(payload.get("rows") or {})
        self.exact = dict(payload.get("exact") or {})
        self.kept_meta = dict(payload.get("kept_meta") or {})
        kept_keys = [key for key, row in self.rows.items() if row.get("kept")]
        kept_rows = [self.rows[key] for key in kept_keys]
        if kept_rows:
            packed = np.frombuffer(b"".join(bytes.fromhex(row["fingerprint"]) for row in kept_rows),
                                   dtype=np.uint8).reshape(-1, 512)
            self.seen = _SeenPages()
            self.seen._packed = packed
            self.seen._names = list(kept_keys)

    def add_entries(self, entries: list[dict]) -> None:
        """Cluster one PDF's (or the cache's) page entries, in (rel, page) order."""
        ordered = sorted(entries, key=lambda e: (e["rel"].casefold(), e["page"]))
        exact, seen, kept_meta = self.exact, self.seen, self.kept_meta
        threshold = self.threshold
        for entry in ordered:
            key = f"{entry['rel']}#p{entry['page']}"
            row = {"pdf": entry["rel"], "page": int(entry["page"]),
                   "kept": True, "duplicate_of": None, "distance": None, "method": None,
                   "render_sha256": entry["render_sha256"], "fingerprint": entry["fingerprint"],
                   "page_width_pt": entry.get("page_width_pt"), "page_height_pt": entry.get("page_height_pt"),
                   "featureless": bool(entry.get("featureless")),
                   "verified_no_symbols_derived_from": None}
            kept_key = exact.get(entry["render_sha256"])
            if kept_key is not None:
                row.update(kept=False, duplicate_of=kept_key, distance=0, method="exact_sha")
            else:
                candidates = seen.matches_within(entry["fingerprint"], threshold=threshold)
                same_page = [c for c in candidates if _key_target(c[0])[1] == entry["page"]]
                chosen = None
                for name, distance in same_page + [c for c in candidates if c not in same_page]:
                    if _text_gate(kept_meta.get(name), entry):
                        chosen = (name, distance)
                        break
                if chosen is not None:
                    row.update(kept=False, duplicate_of=chosen[0], distance=int(chosen[1]),
                               method="fingerprint")
                else:
                    seen.add(entry["fingerprint"])
                    seen.name_last(key)
                    exact.setdefault(entry["render_sha256"], key)
                    kept_meta[key] = {"has_text": entry.get("has_text"),
                                      "text_minhash": entry.get("text_minhash")}
            self.rows[key] = row


def cluster(entries: list[dict], *, threshold: int) -> dict[str, dict]:
    """Compatibility wrapper over ClusterState (single-shot callers/tests)."""
    state = ClusterState(threshold=threshold)
    state.add_entries(entries)
    return state.rows




def _key_target(key: str) -> tuple[str, int]:
    path, page = key.rsplit("#p", 1)
    return path, int(page)


def annotate_label_alignment(rows: dict[str, dict], states: dict[tuple[str, int], str],
                             abs_paths: dict[str, str]) -> list[dict]:
    """Warnings for label conflicts around a skip, and derived-empty
    propagation. Labels NEVER move: a duplicate's labels simply stay unused."""
    warnings: list[dict] = []

    def state_of(key: str) -> str:
        path, page = _key_target(key)
        pdf = abs_paths.get(path)
        return states.get((pdf, page), "none") if pdf else "none"

    for key, row in rows.items():
        if not row.get("duplicate_of"):
            continue
        kept = row["duplicate_of"]
        kept_state, dup_state = state_of(kept), state_of(key)
        row["label_state"] = dup_state
        usable = ("complete", "verified_empty")
        if kept_state == "verified_empty" and dup_state in ("partial", "complete"):
            warnings.append({
                "kind": "verified_empty_kept_page_vs_annotated_duplicate",
                "page": key, "duplicate_of": kept,
                "distance": row["distance"], "method": row["method"],
                "kept_label_state": kept_state, "duplicate_label_state": dup_state,
                "note": "the kept page is verified empty while this near-duplicate "
                        "carries annotations (an addenda revision?): the pages are "
                        "similar but not proven identical; review before trusting "
                        "the derived-empty state",
            })
        elif dup_state in usable and (kept_state not in usable or kept_state != dup_state):
            warnings.append({
                "kind": "labeled_duplicate_skipped",
                "page": key, "duplicate_of": kept,
                "distance": row["distance"], "method": row["method"],
                "kept_label_state": kept_state, "duplicate_label_state": dup_state,
                "note": "the skipped page carries labels the kept page does not have; "
                        "labels stay bound to their page file (nothing was moved): "
                        "a human decides whether to label the kept page",
            })
    # Derived empty: a duplicate of a verified-empty page is effectively empty.
    for key, row in rows.items():
        if row.get("kept") and state_of(key) == "verified_empty":
            for other, candidate in rows.items():
                if candidate.get("duplicate_of") == key:
                    candidate["verified_no_symbols_derived_from"] = key
    return warnings


# --------------------------------------------------------------------------- documents

def fully_duplicate_documents(rows: dict[str, dict], page_counts: dict[str, int],
                              shas: dict[str, str]) -> list[dict]:
    """Whole PDFs whose every page duplicates one other PDF.

    Page-for-page identity is required as a multiset (each page of B maps to
    a distinct page of A): the nearest-fingerprint match between two
    near-identical pages can pick the wrong index by a page without the
    documents being any less identical."""
    by_pdf: dict[str, list[tuple[int, dict]]] = {}
    for key, row in rows.items():
        path, page = _key_target(key)
        by_pdf.setdefault(path, []).append((page, row))
    documents = []
    for rel in sorted(by_pdf, key=str.casefold):
        pages = sorted(by_pdf[rel])
        if not pages or [p for p, _ in pages] != list(range(1, page_counts.get(rel, 0) + 1)):
            continue                                    # some pages are not indexed
        if any(row.get("duplicate_of") is None for _, row in pages):
            continue
        targets = {_key_target(row["duplicate_of"])[0] for _, row in pages}
        if len(targets) != 1:
            continue                                    # duplicates of several PDFs
        kept = next(iter(targets))
        if kept == rel:
            continue
        if sorted(_key_target(row["duplicate_of"])[1] for _, row in pages) != [p for p, _ in pages]:
            continue                                    # not one-to-one with the kept PDF
        byte_identical = shas.get(rel) and shas.get(rel) == shas.get(kept)
        documents.append({
            "pdf": rel, "duplicate_of": kept, "page_count": len(pages),
            "method": "byte_identical_file" if byte_identical else "all_pages_duplicate",
            "distances": {str(page): row["distance"] for page, row in pages},
        })
    return documents


# --------------------------------------------------------------------------- pass

class _PdfTimeout(Exception):
    """One PDF took too long to render; it is skipped, not fatal."""


def _with_pdf_timeout(fn, pdf: Path, *, long_side: int, timeout_s: int = 300):
    """Run fn(pdf) under an alarm; a hung render raises _PdfTimeout."""
    import signal

    def _raise(signum, frame):
        raise _PdfTimeout(timeout_s)

    previous = signal.signal(signal.SIGALRM, _raise)
    signal.alarm(timeout_s)
    try:
        return fn(pdf, long_side=long_side)
    finally:
        signal.alarm(0)
        signal.signal(signal.SIGALRM, previous)


def _render_task_timeout(pdf: str, long_side: int) -> dict:
    """Worker-side render with the same timeout as the serial path."""
    try:
        rows = _with_pdf_timeout(page_rows_for_pdf, Path(pdf), long_side=long_side)
        return {"ok": True, "rows": rows}
    except Exception as exc:  # noqa: BLE001 - workers never propagate
        return {"ok": False, "error": f"{type(exc).__name__}: {exc}"}


def build_index(data_root: Path, pdfs: list[Path], *, long_side: int, threshold: int, jobs: int = 1,
                cache_path: Path, label_store: Path | None,
                progress: bool = False) -> dict:
    cache = load_cache(cache_path)
    cached_pdfs = cache["pdfs"]
    failures: list[dict] = []
    page_counts: dict[str, int] = {}
    shas: dict[str, str] = {}
    abs_paths: dict[str, str] = {}
    scanned = from_cache = failed = 0
    skipped_large: list[dict] = []
    # First pass: rel + digest for every PDF (streaming SHA256), so the cluster
    # state can be seeded from the cache before any rendering happens.
    digest_by_rel: dict[str, str] = {}
    digest_errors: list[dict] = []
    for pdf in pdfs:
        rel = _relative_key(pdf, data_root)
        abs_paths[rel] = str(pdf)
        try:
            digest = file_sha256(pdf)
        except OSError as exc:
            digest_errors.append({"pdf": rel, "error": f"{type(exc).__name__}: {exc}"})
            continue
        shas[rel] = digest
        digest_by_rel[rel] = digest
    failures.extend(digest_errors)
    # Pages are streamed per PDF, each PDF by its own rel: byte-identical files
    # share a digest (one render, one cache entry) but each still gets its own
    # cluster row, so a copy stays a duplicate of the original, never of itself.
    state = ClusterState(threshold=threshold)
    seed = cache.get("cluster")
    if isinstance(seed, dict) and seed.get("rows"):
        try:
            state.load_cache(seed)
            print(f"[dedup] cluster state resumed: {len(state.rows)} pages "
                  f"({sum(1 for r in state.rows.values() if r.get('kept'))} kept)", file=sys.stderr)
        except (ValueError, KeyError, TypeError) as exc:
            state = ClusterState(threshold=threshold)
            print(f"[dedup] cluster seed rejected ({exc}); re-clustering", file=sys.stderr)
    indexed_rels = {key.rsplit("#p", 1)[0] for key in state.rows}
    rendered: dict[str, list] = {}      # digest -> page rows (shared by identical files)
    ordered = sorted(pdfs, key=lambda p: _relative_key(p, data_root).casefold())
    # Parallel rendering pipeline (jobs > 1): worker processes render ahead
    # while this process clusters. Results are consumed strictly in sorted
    # order, so the output is identical to a serial run.
    pool = (ProcessPoolExecutor(max_workers=jobs) if jobs > 1 else None)
    pending: deque = deque()          # (index, pdf, future), submitted in order

    def handle(pdf: Path, rel: str, digest: str, pages: list, source: str) -> None:
        """Cluster one PDF's rows now (streaming: the list is released after)."""
        if progress:
            print(f"[dedup] {source} {rel} ({len(pages)} pages)", file=sys.stderr)
        if not pages:
            return
        for row in pages:
            if "error" in row:
                failures.append({"pdf": rel, "page": row["page"], "error": row["error"]})
                continue
            page_counts[rel] = page_counts.get(rel, 0) + 1
        if rel in indexed_rels:
            # The seed already carries this PDF's pages and decisions.
            pass
        else:
            entries = [{"rel": rel, **{k: row[k] for k in (
                "page", "render_sha256", "fingerprint", "page_width_pt", "page_height_pt",
                "featureless", "has_text", "text_minhash")}}
                       for row in pages if "error" not in row]
            state.add_entries(entries)
            indexed_rels.add(rel)
            del entries
        if source == "scanned":
            rendered[digest] = pages
            cached_pdfs[digest] = {"page_count": len(pages), "pages": pages}

    def take_future(future_pdf: Path, future) -> None:
        """Consume one pipeline result in order (cluster or record the failure)."""
        nonlocal scanned, failed
        rel = _relative_key(future_pdf, data_root)
        result = future.result()
        digest = digest_by_rel.get(rel)
        if result.get("ok") and digest is not None:
            handle(future_pdf, rel, digest, result["rows"] or [], "scanned")
            scanned += 1
        elif not result.get("ok"):
            failures.append({"pdf": rel, "error": result.get("error", "render failed")})
            failed += 1

    for index, pdf in enumerate(ordered):
        handled_here = False
        # Drain earlier-submitted futures in submission order (strict order),
        # including this index's own future if it was submitted already.
        while pending and pending[0][0] <= index:
            future_index, future_pdf, future = pending.popleft()
            take_future(future_pdf, future)
            if future_index == index:
                handled_here = True
        if handled_here:
            continue
        rel = _relative_key(pdf, data_root)
        digest = digest_by_rel.get(rel)
        if digest is None:
            continue                    # hashing failed in the pre-pass
        cached = cached_pdfs.get(digest)
        if isinstance(cached, dict) and cached.get("skipped_too_large"):
            continue                    # already recorded as un-scannable here
        if cached is not None and isinstance(cached.get("pages"), list):
            handle(pdf, rel, digest, cached["pages"], "cached")
            from_cache += 1
            continue
        if digest in rendered:
            handle(pdf, rel, digest, rendered[digest], "rendered")
            continue
        try:
            too_big = pdf.stat().st_size > MAX_SCAN_BYTES
        except OSError:
            too_big = False
        if too_big:
            # Memory ceiling: a >45 MiB scan OOM-kills the pass on this machine.
            # Recorded as skipped so a bigger machine can scan them later; never cached.
            size = pdf.stat().st_size
            skipped_large.append({"pdf": rel, "bytes": size})
            # Record the skip in the cache so the run's --limit selection moves
            # past it: an unrecorded skip would be re-picked (and re-skipped) by
            # every later chunk, freezing the queue.
            cached_pdfs[digest] = {"skipped_too_large": True, "bytes": size}
            print(f"[dedup] skip-large {rel} ({size/1048576:.0f} MiB)", file=sys.stderr)
            continue
        if pool is not None:
            pending.append((index, pdf, pool.submit(_render_task, (str(pdf), long_side))))
            continue
        try:
            pages = _with_pdf_timeout(page_rows_for_pdf, pdf, long_side=long_side)
        except _PdfTimeout as exc:
            failures.append({"pdf": rel, "error": f"timeout after {exc.args[0]}s: skipped"})
            failed += 1
            continue
        except Exception as exc:
            failures.append({"pdf": rel, "error": f"{type(exc).__name__}: {exc}"})
            failed += 1
            continue
        handle(pdf, rel, digest, pages, "scanned")
        scanned += 1
        del pages

    while pending:                     # drain the tail in submission order
        _index, future_pdf, future = pending.popleft()
        take_future(future_pdf, future)
    if pool is not None:
        pool.shutdown(wait=True)

    rows = state.rows
    states = (label_states(label_store, only_pdfs={Path(p) for p in abs_paths.values()})
              if label_store is not None else {})
    warnings = annotate_label_alignment(rows, states, abs_paths)
    documents = fully_duplicate_documents(rows, page_counts, shas)
    cache["cluster"] = state.to_cache()
    write_json_atomic(cache_path, cache)
    return {
        "data_root": str(data_root),
        "rows": rows, "documents": documents, "warnings": warnings, "failures": failures,
        "skipped_too_large": skipped_large, "scanned": scanned, "from_cache": from_cache,
        "page_counts": page_counts, "shas": shas, "abs_paths": abs_paths,
        "scanned": scanned, "from_cache": from_cache, "failed": failed,
        "states": states,
    }


def _relative_key(pdf: Path, data_root: Path) -> str:
    try:
        return pdf.resolve().relative_to(data_root.resolve()).as_posix()
    except ValueError:
        return pdf.resolve().as_posix()


def _source_counts(data_root: Path, pdfs: list[Path]) -> dict[str, int]:
    counts: Counter[str] = Counter()
    for pdf in pdfs:
        counts[source_role(pdf, data_root)] += 1
    return dict(counts)


def index_payload(data_root: Path, pdfs: list[Path], built: dict, *, long_side: int,
                  threshold: int, args: argparse.Namespace) -> dict:
    rows = built["rows"]
    kept = [r for r in rows.values() if r.get("kept")]
    duplicates = [r for r in rows.values() if r.get("duplicate_of")]
    by_method = Counter(r["method"] for r in duplicates)
    distances = sorted(r["distance"] for r in duplicates if r.get("method") == "fingerprint")
    featureless = sum(1 for r in rows.values() if r.get("featureless"))
    return {
        "format_version": 1,
        "purpose": "blueprint_page_near_duplicate_index",
        "generated_at": _timestamp(),
        "generator": "scripts_dedup_pages.py",
        "data_root": str(data_root),
        "fingerprint": {
            "algorithm": "blueprint_symbols.label_schema.page_fingerprint",
            "description": "difference hash of a normalized render: 64px long-side grayscale "
                           "thumbnail (page-box scaled, DPI cancels), 64x65 INTER_AREA "
                           "downscale, horizontal gradient bits with a +2 grey tolerance",
            "bits": 4096,
            "max_distance": threshold,
            "render": {"long_side_px": long_side, "colorspace": "gray", "alpha": False},
        },
        "indexed_pdfs": [
            {"pdf": _relative_key(pdf, data_root), "source": source_role(pdf, data_root),
             "pages": built["page_counts"].get(_relative_key(pdf, data_root), 0),
             "sha256": built["shas"].get(_relative_key(pdf, data_root), "")}
            for pdf in pdfs],
        "pages": {key: rows[key] for key in sorted(rows)},
        "fully_duplicate_documents": built["documents"],
        "warnings": built["warnings"],
        "failures": built["failures"],
        "summary": {
            "pdfs_requested": len(pdfs),
            "pdfs_scanned": built["scanned"],
            "pdfs_from_cache": built["from_cache"],
            "pdfs_failed": built["failed"],
            "pdfs_by_source": _source_counts(data_root, pdfs),
            "pages_indexed": len(rows),
            "pages_kept": len(kept),
            "pages_duplicate": dict(by_method),
            "fingerprint_distances": {
                "min": distances[0] if distances else None,
                "median": distances[len(distances) // 2] if distances else None,
                "max": distances[-1] if distances else None,
            },
            "featureless_pages": featureless,
            "labeled_duplicates_skipped": sum(1 for r in duplicates
                                              if r.get("label_state") in ("complete", "verified_empty")),
            "fully_duplicate_documents": len(built["documents"]),
            "warnings": len(built["warnings"]),
            "failures": len(built["failures"]),
            "run": {"limit": args.limit, "pdfs": len(args.pdfs or [])},
        },
    }


def _timestamp() -> str:
    import time
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--data-root", type=Path, default=None,
                        help="the blueprints_and_libraries folder (default: $BPS_DATA_ROOT or the "
                             "folder beside this checkout)")
    parser.add_argument("--output", type=Path, default=None,
                        help=f"index JSON (default: <data-root>/{INDEX_FILENAME})")
    parser.add_argument("--cache", type=Path, default=None,
                        help="fingerprint cache keyed by PDF SHA-256 "
                             "(default: <output>.cache.json; reruns skip unchanged PDFs)")
    parser.add_argument("--label-store", type=Path, default=None,
                        help="label store for the label-alignment warnings and derived-empty "
                             "propagation (default: <data-root>/1_blueprints)")
    parser.add_argument("--no-label-store", action="store_true",
                        help="skip reading the label stores (no warnings, no derived-empty)")
    parser.add_argument("--list", type=Path, default=None,
                        help="file with one PDF path per line: index exactly those (parallel shards)")
    parser.add_argument("--pdfs", type=Path, nargs="*", default=None,
                        help="index exactly these PDFs (partial run)")
    parser.add_argument("--limit", type=int, default=None,
                        help="index at most this many not-yet-cached PDFs this run (partial run)")
    parser.add_argument("--threshold", type=int, default=DEFAULT_MAX_DISTANCE,
                        help=f"max differing fingerprint bits for a near-duplicate "
                             f"(default: {DEFAULT_MAX_DISTANCE} of 4096; measured true "
                             f"duplicates 0-93, rescans 3-8, vector->raster re-issues "
                             f"~161-180 (use 192), distinct text-poor sheets 196+)")
    parser.add_argument("--long-side", type=int, default=LONG_SIDE_PX,
                        help=f"normalized render long side in pixels (default: {LONG_SIDE_PX})")
    parser.add_argument("--progress", action="store_true", help="print each PDF as it is handled")
    parser.add_argument("--jobs", type=int, default=1,
                        help="parallel render workers (default 1; output identical)")
    args = parser.parse_args(argv)

    data_root = (args.data_root or default_data_root()).expanduser().resolve()
    if not (data_root / "1_blueprints").is_dir():
        print(f"no 1_blueprints folder under {data_root}", file=sys.stderr)
        return 2
    output = (args.output or data_root / INDEX_FILENAME).resolve()
    cache_path = (args.cache or output.with_name(output.name + ".cache.json")).resolve()
    store = None if args.no_label_store else (
        args.label_store or (data_root / "1_blueprints"))
    if store is not None:
        store = store.resolve()

    only = args.pdfs
    if only is None and args.list:
        only = [line.strip() for line in args.list.read_text().splitlines() if line.strip()]
    pdfs = discover_pdfs(data_root, only=only)
    if args.limit is not None and args.pdfs is None:
        # Every already-cached PDF is free this run (its hashes are reused);
        # only not-yet-cached PDFs count against --limit.
        cache = load_cache(cache_path)
        chosen, budget = [], args.limit
        for pdf in pdfs:
            try:
                cached = file_sha256(pdf) in cache.get("pdfs", {})
            except OSError:
                chosen.append(pdf)
                continue
            if cached or budget > 0:
                chosen.append(pdf)
                budget -= 0 if cached else 1
        pdfs = chosen
    if not pdfs:
        print("no PDFs to index", file=sys.stderr)
        return 2

    built = build_index(data_root, pdfs, long_side=args.long_side, threshold=args.threshold,
                        cache_path=cache_path, label_store=store, progress=args.progress,
                        jobs=args.jobs)
    payload = index_payload(data_root, pdfs, built, long_side=args.long_side,
                            threshold=args.threshold, args=args)
    write_json_atomic(output, payload)
    print(json.dumps(payload["summary"], indent=2))
    if payload["warnings"]:
        print(f"{len(payload['warnings'])} label-alignment warning(s) in {output} "
              "(labels were never moved):", file=sys.stderr)
        for row in payload["warnings"][:20]:
            print(f"  [{row['kind']}] {row['page']} duplicate_of {row['duplicate_of']}",
                  file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())