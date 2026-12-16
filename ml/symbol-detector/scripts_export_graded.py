"""Export the graded model proposals into training data.

The model-proposal review store (annotator/model_review.py) holds the human's
grading decisions; training reads the label store plus hard-negative windows.
This moves the graded work across:

* **accepted proposals** — the reviewer says a device is there (the box is the
  region; the exact shape is a little variable by nature). They are written
  into the training label store as human-verified instances
  (``review_source=human``, ``verified_ground_truth=true``), keeping their
  model provenance and review time, so they join the verified-label crops and
  count as positives wherever their page trains. Idempotent: a proposal
  already merged is left alone.
* **no-device rejections** — the reviewer says nothing is at that spot. They
  become ``phase2_hard_negative_windows`` rows (the format
  scripts_mine_hard_negatives.py emits and scripts_export_yolo_tiles.py
  consumes): each graded miss is a region the next run explicitly trains as
  background, which is the direct counter to constant over-labelling.
* **wrong-label rejections** — a device IS there but the class was wrong.
  With a suggested class they become a positive of the suggested class
  (geometry from the drawn box); without one they join the hard-negative
  windows for the model's original class only.

Nothing here attests page completeness: grading proposals does not say
"every symbol on this page is labelled", so pages keep their gate. Writes go
through the annotator's own session (revision check, atomic save).

    python scripts_export_graded.py --proposals-dir work/model_proposals_store \
        --store data/blueprints_and_libraries/1_blueprints \
        --out work/graded_negatives.json
"""
from __future__ import annotations

import argparse
import json
import time
from collections import Counter
from pathlib import Path

FORMAT = 'phase2_hard_negative_windows'
FORMAT_VERSION = 1
TILE = 512          # window size, as in scripts_mine_hard_negatives.py
MAX_WINDOWS_PER_PAGE = 48


def _load_json(path: Path) -> dict:
    if path.is_file():
        try:
            return json.loads(path.read_text(encoding='utf-8'))
        except ValueError:
            return {}
    return {}


def _save_json(path: Path, data: dict) -> None:
    tmp = path.with_suffix('.tmp')
    tmp.write_text(json.dumps(data, indent=1, default=str), encoding='utf-8')
    tmp.replace(path)


def _prefix(doc_dir: Path) -> str:
    meta = _load_json(doc_dir / 'document.json')
    return meta.get('json_prefix') or doc_dir.name


def real_doc_dir(store: Path, name: str) -> Path | None:
    """The training-store document folder with this proposals-store name."""
    for folder in (store / 'devices', store / 'evaluation' / 'devices'):
        candidate = folder / name
        if (candidate / 'document.json').is_file():
            return candidate
    return None


def _windows(dets: list[dict], width: int, height: int) -> list[dict]:
    """512-px windows centred on the graded misses, strongest first."""
    order = sorted(dets, key=lambda d: -float(d['confidence']))
    windows: list[dict] = []
    for det in order:
        x0, y0, x1, y1 = (float(v) for v in det['bbox_xyxy'])
        cx, cy = (x0 + x1) / 2, (y0 + y1) / 2
        home = next((w for w in windows
                     if abs(cx - w['_c'][0]) <= TILE / 4 and abs(cy - w['_c'][1]) <= TILE / 4), None)
        row = {'symbol_family': det['symbol_family'], 'confidence': det['confidence'],
               'bbox_xyxy': det['bbox_xyxy']}
        if home is not None:
            home['detections'].append(row)
            continue
        if len(windows) >= MAX_WINDOWS_PER_PAGE:
            continue
        span_w, span_h = min(TILE, width), min(TILE, height)
        wx = max(0.0, min(cx - span_w / 2, max(0.0, width - span_w)))
        wy = max(0.0, min(cy - span_h / 2, max(0.0, height - span_h)))
        windows.append({'_c': (cx, cy),
                        'window_xyxy': [round(wx, 2), round(wy, 2),
                                        round(wx + span_w, 2), round(wy + span_h, 2)],
                        'max_confidence': det['confidence'], 'detections': [row]})
    for win in windows:
        del win['_c']
    return windows


def export_document(pdir: Path, store: Path) -> tuple[Counter, list[dict]]:
    """Merge one proposals-store document's graded decisions.

    Returns (counts, negative rows) — a row per graded miss, carrying the
    page's identity and dimensions so windows can be built afterwards.
    """
    from annotator import label_store

    counts: Counter = Counter()
    neg_rows: list[dict] = []
    name = pdir.name
    target = real_doc_dir(store, name)
    prop_pages = {int(k): v for k, v in
                  (_load_json(pdir / f'{_prefix(pdir)}_labels.json').get('pages') or {}).items()}
    graded = any(p.get('instances') or p.get('rejected_proposals') for p in prop_pages.values())
    if target is None:
        if not graded:
            return counts, neg_rows
        # The PDF was scanned straight into the proposals store and never got
        # a training-store folder. Graded content needs one: register the
        # document with every graded page as a triage target.
        import fitz

        from annotator import label_store as ls
        meta = _load_json(pdir / 'document.json')
        pdf = ((meta.get('document') or {}).get('path') or meta.get('source')) or None
        if not pdf or not Path(pdf).is_file():
            counts['docs_without_pdf'] += 1
            return counts, neg_rows
        total = fitz.open(pdf).page_count
        targets = {int(k): 'graded_review' for k in prop_pages if 1 <= int(k) <= total}
        doc = ls.create_document(store, Path(pdf), targets=targets,
                                 meta={'origin': 'graded_export'})
        target = Path(doc.folder)
        counts['bootstrapped_docs'] += 1

    if not prop_pages:
        return counts, neg_rows

    real_meta = _load_json(target / 'document.json')
    real_prefix = real_meta.get('json_prefix') or target.name

    for page_number, prop_page in sorted(prop_pages.items()):
        accepted = [i for i in (prop_page.get('instances') or [])
                    if i.get('review_status') == 'accepted'
                    and i.get('review_source') == 'human']
        rejected = [r for r in (prop_page.get('rejected_proposals') or [])
                    if isinstance(r.get('bbox_xyxy'), list) and len(r['bbox_xyxy']) == 4]
        if not accepted and not rejected:
            continue
        counts['graded_pages'] += 1

        # ---- positives: accepts, plus wrong-label rejects with a suggested class
        positives = list(accepted)
        for rej in rejected:
            if rej.get('reject_reason') == 'wrong_label' and rej.get('suggested_family'):
                positives.append(rej)
        if positives:
            page_json = target / f'{real_prefix}_p{page_number:04d}.json'
            session, index, _ = label_store.open_page(page_json)
            doc, revision, _image = session.page_document(index)
            if doc.get('verified_no_symbols'):
                counts['skipped_blank_page'] += len(positives)
            else:
                existing_ids = {str(i.get('instance_id'))
                                for i in (doc.get('instances') or [])}
                existing_boxes = [[round(float(v), 1) for v in i.get('bbox_xyxy') or []]
                                  for i in (doc.get('instances') or [])]
                additions = []
                for inst in positives:
                    box = [round(float(v), 2) for v in inst['bbox_xyxy']]
                    ident = f"graded_{inst.get('instance_id')}"
                    rounded = [round(v, 1) for v in box]
                    if ident in existing_ids or any(
                            all(abs(a - b) <= 1.0 for a, b in zip(rounded, other))
                            for other in existing_boxes if len(other) == 4):
                        counts['already_merged'] += 1
                        continue
                    additions.append({
                        'instance_id': ident,
                        'symbol_family': inst.get('suggested_family') or inst.get('symbol_family'),
                        'symbol_variant': inst.get('suggested_variant')
                        or inst.get('symbol_variant') or 'unspecified',
                        'bbox_xyxy': box,
                        'attributes_from_text': [],
                        'rotation_degrees': 0.0,
                        'is_truncated': False,
                        'is_occluded': False,
                        'uncertain': False,
                        'review_status': 'accepted',
                        'review_source': 'human',
                        'verified_ground_truth': True,
                        'graded_from_proposal': inst.get('instance_id'),
                        'model_tag': inst.get('model_tag'),
                        'model_confidence': inst.get('model_confidence'),
                        'geometry_source': inst.get('geometry_source') or 'model',
                        'reviewed_at': inst.get('reviewed_at'),
                    })
                if additions:
                    session.save(index, revision=revision,
                                 instances=(doc.get('instances') or []) + additions,
                                 rejected=doc.get('rejected_proposals') or [])
                    counts['merged_positives'] += len(additions)

        # ---- negatives: every graded miss becomes a window row
        width = int(prop_page.get('image_width') or 0)
        height = int(prop_page.get('image_height') or 0)
        for rej in rejected:
            counts['graded_negatives'] += 1
            neg_rows.append({
                'page_ref': f'{name}#p{page_number}',
                'image_path': prop_page.get('image_path'),
                'image_sha256': prop_page.get('image_sha256'),
                'document_id': (real_meta.get('document') or {}).get('document_id') or name,
                'project_family_id': prop_page.get('project_family_id'),
                'page_index': int(page_number) - 1,
                'split': 'train',
                'source_scale': 1.0,
                'width': width, 'height': height,
                'symbol_family': str(rej.get('suggested_family')
                                     or rej.get('symbol_family') or 'unknown'),
                'confidence': round(float(rej.get('model_confidence') or 0), 4),
                'bbox_xyxy': [round(float(v), 2) for v in rej['bbox_xyxy']],
            })
    return counts, neg_rows


def build_windows(neg_rows: list[dict]) -> list[dict]:
    """Group the graded misses into per-page windows, strongest first overall."""
    by_page: dict[str, list[dict]] = {}
    for row in neg_rows:
        if not (row['width'] and row['height']):
            continue
        by_page.setdefault(row['page_ref'], []).append(row)
    windows: list[dict] = []
    for page_ref in sorted(by_page):
        rows = by_page[page_ref]
        dets = [{'symbol_family': r['symbol_family'], 'confidence': r['confidence'],
                 'bbox_xyxy': r['bbox_xyxy']} for r in rows]
        page = rows[0]
        for win in _windows(dets, page['width'], page['height']):
            windows.append({**{k: page[k] for k in
                               ('page_ref', 'image_path', 'image_sha256', 'document_id',
                                'project_family_id', 'page_index', 'split', 'source_scale')},
                            **win})
    windows.sort(key=lambda w: (-float(w['max_confidence']), str(w['page_ref'])))
    return windows


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--proposals-dir', type=Path, required=True)
    p.add_argument('--store', type=Path, required=True,
                   help='training label store the positives merge into')
    p.add_argument('--out', type=Path, required=True,
                   help='hard-negative windows JSON for the next run (PHASE2_HARD_NEGATIVES)')
    args = p.parse_args(argv)

    store, prop = args.store.resolve(), args.proposals_dir.resolve()
    docs = sorted(d for d in prop.iterdir()
                  if d.is_dir() and (d / 'document.json').is_file())
    totals: Counter = Counter()
    neg_rows: list[dict] = []
    for pdir in docs:
        counts, rows = export_document(pdir, store)
        totals.update(counts)
        neg_rows.extend(rows)

    out = args.out.resolve()
    out.parent.mkdir(parents=True, exist_ok=True)
    previous = _load_json(out)
    merged = {(w.get('page_ref'), json.dumps(w.get('window_xyxy'))): w
              for w in (previous.get('windows') or [])}
    for win in build_windows(neg_rows):
        merged.setdefault((win.get('page_ref'), json.dumps(win.get('window_xyxy'))), win)
    rows = sorted(merged.values(), key=lambda w: (-float(w.get('max_confidence') or 0),
                                                  str(w.get('page_ref'))))
    _save_json(out, {'format': FORMAT, 'format_version': FORMAT_VERSION,
                     'generated_at': time.strftime('%Y-%m-%dT%H:%M:%S'),
                     'windows': rows})

    print(json.dumps({'totals': dict(totals), 'windows': len(rows), 'out': str(out)},
                     indent=1))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
