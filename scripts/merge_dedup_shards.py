#!/usr/bin/env python3
"""Merge the parallel dedup shard caches into one page near-duplicate index.

The sharded campaign (one ``scripts_dedup_pages.py --list shard_N.txt`` per
worker) fills a sha256-keyed cache per shard. Monolithic re-clustering of the
merged caches OOMs a memory-bound machine (a single 594-file shard's final
cluster needs ~3.6 GB; the whole corpus needs far more), so this tool clusters
INCREMENTALLY: one PDF at a time, in deterministic (rel, page) order, against a
growing kept-page table. Memory is bounded by the table plus the largest single
PDF, exactly like the streaming pass.

Inputs:
  --cache   merged shard cache JSON  {"pdfs": {sha256: {"pages": [...]}}}
  --relmap  digest->relative-path map {"sha256": "1_blueprints/x.pdf", ...}
            (built once with scripts_build_relmap.py, or inline --data-root)
Output: the same index schema as scripts_dedup_pages.py writes.

    BLUEPRINTS_ROOT=... python3 scripts/merge_dedup_shards.py \
        --cache work/dedup_cache_merged.json --relmap work/relmap.json \
        --output work/duplicate_page_skip_index.json --data-root .../blueprints_and_libraries
"""
from __future__ import annotations

import argparse
import json
import sys
import threading
from collections import Counter
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from blueprint_dl_utils import CTX, DEFAULT_HEADERS  # noqa: F401  (re-exported helpers)

ML = Path(__file__).resolve().parent.parent / 'ml' / 'symbol-detector'
sys.path.insert(0, str(ML))


def _load_dedup_module():
    """The dedup module from THIS worktree (its ClusterState streams per PDF)."""
    import importlib.util
    spec = importlib.util.spec_from_file_location('dedup_pages', ML / 'scripts_dedup_pages.py')
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def build_relmap(data_root: Path, cache_pdfs: dict) -> dict[str, str]:
    """sha256 -> relative path for every PDF in the walk behind the cache."""
    d = _load_dedup_module()
    relmap: dict[str, str] = {}
    for pdf in d.discover_pdfs(data_root):
        rel = d._relative_key(pdf, data_root)
        digest = d.file_sha256(pdf)
        if digest in cache_pdfs:
            relmap[digest] = rel
    return relmap


def merge(cache_path: Path, relmap: dict[str, str], data_root: Path, *,
          threshold: int | None = None, label_store: bool = True,
          progress: bool = False) -> dict:
    d = _load_dedup_module()
    cache = json.loads(cache_path.read_text(encoding='utf-8'))
    pdfs = cache.get('pdfs', {})
    threshold = threshold if threshold is not None else 128

    # One ordered pass over (rel, page): the streaming state emits duplicates as
    # each PDF's pages arrive, and nothing but the state and one PDF's rows is
    # ever held.
    state = d.ClusterState(threshold=threshold)
    page_counts: Counter[str] = Counter()
    failures: list[dict] = []
    skipped_large: list[dict] = []
    ordered = sorted(((relmap[digest], digest) for digest in pdfs if digest in relmap),
                     key=lambda t: t[0].casefold())
    for rel, digest in ordered:
        entry = pdfs[digest]
        if entry.get('skipped_too_large'):
            skipped_large.append({'pdf': rel, 'bytes': entry.get('bytes')})
            continue
        pages = entry.get('pages') or []
        good = []
        for row in pages:
            if 'error' in row:
                failures.append({'pdf': rel, 'page': row['page'], 'error': row['error']})
                continue
            page_counts[rel] += 1
            good.append(row)
        if good:
            entries = [{'rel': rel, **{k: r[k] for k in (
                'page', 'render_sha256', 'fingerprint', 'page_width_pt', 'page_height_pt',
                'featureless', 'has_text', 'text_minhash')}} for r in good]
            state.add_entries(entries)
            # Compact the rows just added: the full fingerprint and text minhash
            # live on in `seen` (packed bits) and `kept_meta` for matching, so
            # keeping them in the output rows too doubles peak memory for
            # nothing (~1 KB per page x the whole corpus).
            for key in (f"{rel}#p{r['page']}" for r in good):
                row = state.rows.get(key)
                if row is not None:
                    row.pop('fingerprint', None)
                    row.pop('text_minhash', None)
            del entries
        if progress:
            print(f'[merge] {rel} ({len(good)} pages)', file=sys.stderr)

    store = (data_root / '1_blueprints') if label_store else None
    states = (d.label_states(store) if store is not None else {})
    warnings = d.annotate_label_alignment(state.rows, states,
                                          {rel: str(data_root / rel) for rel in page_counts})
    documents = d.fully_duplicate_documents(state.rows, dict(page_counts), {})
    kept = sum(1 for r in state.rows.values() if r.get('kept'))
    duplicates = sum(1 for r in state.rows.values() if r.get('duplicate_of'))
    return {
        'format_version': 1,
        'purpose': 'blueprint_page_near_duplicate_index',
        'generator': 'scripts/merge_dedup_shards.py',
        'data_root': str(data_root),
        'fingerprint': d.__dict__.get('_FP_DESC', 'dHash of a normalized render'),
        'threshold': threshold,
        'pages_indexed': len(state.rows),
        'pages_kept': kept,
        'pages_duplicate': duplicates,
        'by_method': dict(Counter(r['method'] for r in state.rows.values() if r.get('method'))),
        'rows': state.rows,
        'documents': documents,
        'warnings': warnings,
        'failures': failures,
        'skipped_too_large': skipped_large,
        'page_counts': dict(page_counts),
        'pdfs_merged': len(ordered),
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--cache', type=Path, required=True, help='merged shard cache JSON')
    parser.add_argument('--relmap', type=Path, default=None,
                        help='digest->rel map JSON (built if omitted with --data-root)')
    parser.add_argument('--data-root', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--threshold', type=int, default=None)
    parser.add_argument('--no-label-store', action='store_true')
    parser.add_argument('--progress', action='store_true')
    args = parser.parse_args()

    cache_pdfs = json.loads(args.cache.read_text(encoding='utf-8')).get('pdfs', {})
    if args.relmap and args.relmap.is_file():
        relmap = json.loads(args.relmap.read_text(encoding='utf-8'))
    else:
        print('[merge] building digest->rel map (hashing the corpus once)...', file=sys.stderr)
        relmap = build_relmap(args.data_root.resolve(), cache_pdfs)
        if args.relmap:
            args.relmap.write_text(json.dumps(relmap))
    payload = merge(args.cache, relmap, args.data_root.resolve(),
                    threshold=args.threshold, label_store=not args.no_label_store,
                    progress=args.progress)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    tmp = args.output.with_suffix('.json.tmp')
    tmp.write_text(json.dumps(payload, indent=1))
    tmp.replace(args.output)
    print(json.dumps({k: v for k, v in payload.items() if k != 'rows'}, indent=1)[:2000])


if __name__ == '__main__':
    main()