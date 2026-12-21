"""Learn per-class shape priors from the trusted labels of a label store.

Fixed rules (2x2 square, 2x4 twice-as-long, trough ~4:1, square signs and
domes) come from the human; every other class gets the mean width/height of
its trusted boxes - "the boxes are all over the place, hopefully the mean is
good enough". Classes with fewer than LEARNED_MIN_COUNT trusted boxes are
kept with their count so consumers can decide, and the file records both.

    python scripts_build_shape_priors.py --store data/blueprints_and_libraries/1_blueprints \
        --out work/shape_priors.json
"""
from __future__ import annotations

import argparse
import json
import statistics
from collections import defaultdict
from pathlib import Path

from blueprint_symbols.shape_priors import FIXED_ASPECTS, LEARNED_MIN_COUNT, class_name


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--store', type=Path, required=True)
    p.add_argument('--out', type=Path, required=True)
    args = p.parse_args(argv)

    store = args.store.resolve()
    ratios: dict[str, list[float]] = defaultdict(list)
    for labels in store.rglob('*_labels.json'):
        try:
            data = json.loads(labels.read_text(encoding='utf-8'))
        except (OSError, ValueError):
            continue
        for page in (data.get('pages') or {}).values():
            for inst in (page.get('instances') or []):
                if not (inst.get('review_source') == 'human'
                        and inst.get('verified_ground_truth') is True):
                    continue
                box = inst.get('bbox_xyxy') or []
                if len(box) != 4:
                    continue
                w, h = float(box[2]) - float(box[0]), float(box[3]) - float(box[1])
                if w <= 2 or h <= 2:
                    continue
                name = class_name(str(inst.get('symbol_family')),
                                  str(inst.get('symbol_variant')))
                ratios[name].append(w / h)

    learned: dict[str, float] = {}
    counts: dict[str, int] = {}
    for name, values in sorted(ratios.items()):
        counts[name] = len(values)
        if len(values) >= LEARNED_MIN_COUNT:
            learned[name] = round(statistics.fmean(values), 3)

    out = args.out.resolve()
    out.parent.mkdir(parents=True, exist_ok=True)
    tmp = out.with_suffix('.tmp')
    tmp.write_text(json.dumps({'fixed': FIXED_ASPECTS, 'learned': learned,
                               'counts': counts,
                               'learned_min_count': LEARNED_MIN_COUNT},
                              indent=1) + '\n', encoding='utf-8')
    tmp.replace(out)
    print(json.dumps({'out': str(out), 'classes_with_counts': len(counts),
                      'classes_with_learned_ideal': len(learned),
                      'fixed_rules': len(FIXED_ASPECTS)}, indent=1))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
