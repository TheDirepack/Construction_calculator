"""Score the OpenRouter page screener against human ground truth.

Screens exactly the pages a person has already settled (``verified_no_symbols``
blanks, and pages carrying human-verified boxes) with the same request the
production screener sends, writes them to a separate JSONL so they never mix
with the production log, and prints recall / false-positive rate per
threshold plus every miss. Use it to pick the cutoffs for
``scripts_apply_openrouter_decisions.py`` and to check a prompt change.

    python scripts_calibrate_openrouter_decisions.py
    python scripts_calibrate_openrouter_decisions.py --report-only

Ground truth is read-only; nothing is written to the label store.
"""
from __future__ import annotations

import argparse
import json
import sys
from collections import Counter, defaultdict
from pathlib import Path

from annotator import label_store
from blueprint_symbols.openrouter_decisions import (
    DEFAULT_MODEL,
    DecisionConfig,
    OpenRouterAPIError,
    _dedupe_latest_decisions,
    _is_openrouter_tagged,
    run_screening,
)

THRESHOLDS = (0.03, 0.05, 0.08, 0.10, 0.15, 0.20, 0.25, 0.30, 0.40, 0.50, 0.60, 0.70)


def _human_boxes(page: dict) -> list[dict]:
    return [
        i for i in page.get("instances") or []
        if isinstance(i, dict) and (
            i.get("verified_ground_truth") is True
            or i.get("review_status") == "accepted"
            or i.get("review_source") in ("human", "manual_draft")
        )
    ]


def collect_ground_truth(store: Path) -> dict[tuple[str, int], dict]:
    """``(resolved pdf, pdf_page) -> {"label": "blank"|"positive", "devices": [...]}``.

    Blanks are human ``verified_no_symbols`` pages (not ones the screener wrote);
    positives are pages with at least one human-verified box. Pages with only
    machine proposals are left out: they are not ground truth either way.
    """
    truth: dict[tuple[str, int], dict] = {}
    for doc in label_store.iter_documents(store, skip_missing=True):
        if doc.kind != "pdf" or not Path(doc.source).is_file():
            continue
        for page_no, page in doc.saved_pages().items():
            if not isinstance(page, dict):
                continue
            human = _human_boxes(page)
            if page.get("verified_no_symbols") is True and not human:
                if _is_openrouter_tagged(page):
                    continue
                label = "blank"
            elif human:
                label = "positive"
            else:
                continue
            truth[(str(Path(doc.source).resolve()), int(page_no))] = {
                "label": label,
                "complete": page.get("page_complete") is True,
                "devices": sorted({
                    f"{i.get('symbol_family')}.{i.get('symbol_variant')}" for i in human
                }),
                "boxes": len(human),
            }
    return truth


def _auc(pos: list[float], neg: list[float]) -> float | None:
    if not pos or not neg:
        return None
    wins = sum((p > n) + 0.5 * (p == n) for p in pos for n in neg)
    return wins / (len(pos) * len(neg))


def report(truth: dict[tuple[str, int], dict], decisions: list[dict], *, fingerprint: str | None) -> dict:
    rows = []
    for rec in decisions:
        if fingerprint and rec.get("prompt_prefix_fingerprint") != fingerprint:
            continue
        key = (str(Path(rec["source_pdf"]).resolve()), int(rec["pdf_page"]))
        gt = truth.get(key)
        prob = rec.get("has_relevant_symbols_prob")
        if gt is None or not isinstance(prob, (int, float)):
            continue
        rows.append({**gt, "pdf": Path(key[0]).name, "page": key[1], "prob": float(prob),
                     "page_type": rec.get("page_type")})
    pos = [r["prob"] for r in rows if r["label"] == "positive"]
    neg = [r["prob"] for r in rows if r["label"] == "blank"]
    by_threshold = []
    for t in THRESHOLDS:
        tp = sum(p >= t for p in pos)
        fp = sum(n >= t for n in neg)
        by_threshold.append({
            "threshold": t,
            "recall": round(tp / len(pos), 4) if pos else None,
            "positives_missed": len(pos) - tp,
            "blank_false_positive_rate": round(fp / len(neg), 4) if neg else None,
            "blanks_kept_for_review": fp,
            "blanks_screened_out": len(neg) - fp,
        })
    misses = sorted((r for r in rows if r["label"] == "positive"), key=lambda r: r["prob"])
    type_mix: dict[str, Counter] = defaultdict(Counter)
    for r in rows:
        type_mix[r["label"]][r["page_type"]] += 1
    return {
        "pages_scored": len(rows),
        "positives": len(pos),
        "blanks": len(neg),
        "roc_auc": round(_auc(pos, neg), 4) if _auc(pos, neg) is not None else None,
        "by_threshold": by_threshold,
        "page_type_by_label": {k: dict(v) for k, v in type_mix.items()},
        "lowest_scored_positives": [
            {k: r[k] for k in ("pdf", "page", "prob", "page_type", "boxes", "devices")}
            for r in misses[:15]
        ],
        "highest_scored_blanks": [
            {k: r[k] for k in ("pdf", "page", "prob", "page_type")}
            for r in sorted((r for r in rows if r["label"] == "blank"), key=lambda r: -r["prob"])[:10]
        ],
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--store", type=Path, help="Label store (default: annotator.label_store.default_store())")
    parser.add_argument("--model", default=DEFAULT_MODEL)
    parser.add_argument("--output", type=Path, default=Path("work/openrouter_calibration.jsonl"))
    parser.add_argument("--concurrency", type=int, default=4)
    parser.add_argument("--report-only", action="store_true", help="Score the existing --output without API calls")
    parser.add_argument("--all-prompts", action="store_true",
                        help="Score every record in --output, not only the current prompt's")
    args = parser.parse_args(argv)

    store = (args.store or label_store.default_store()).resolve()
    truth = collect_ground_truth(store)
    if not truth:
        sys.stderr.write(f"No human ground-truth pages found in {store}\n")
        return 1
    only_pages: dict[Path, set[int]] = defaultdict(set)
    for pdf, page in truth:
        only_pages[Path(pdf)].add(page)

    fingerprint = None
    if not args.report_only:
        cfg = DecisionConfig(model=args.model)
        try:
            summary = run_screening(
                inputs=sorted(only_pages),
                store=store,
                config=cfg,
                output_jsonl=args.output,
                include_tagged=True,
                only_pages=dict(only_pages),
                concurrency=args.concurrency,
                keep_records=False,
                on_error=lambda m: sys.stderr.write(f"Skipped ({m})\n"),
            )
        except (OpenRouterAPIError, RuntimeError, ValueError) as exc:
            sys.stderr.write(f"Error: {exc}\n")
            return 2
        fingerprint = summary["prompt_prefix_fingerprint"]
        sys.stderr.write(
            f"screened {summary['pages_processed']} pages ({summary['pages_failed']} failed), "
            f"cost ${summary['total_cost']:.4f}\n"
        )
    if not args.output.is_file():
        sys.stderr.write(f"{args.output} does not exist; run without --report-only first\n")
        return 1
    raw = [json.loads(line) for line in args.output.read_text(encoding="utf-8").splitlines() if line.strip()]
    if fingerprint is None and not args.all_prompts and raw:
        fingerprint = raw[-1].get("prompt_prefix_fingerprint")
    if not args.all_prompts:
        raw = [r for r in raw if r.get("prompt_prefix_fingerprint") == fingerprint]
    out = report(truth, _dedupe_latest_decisions(raw), fingerprint=None)
    out["ground_truth_pages"] = len(truth)
    out["prompt_prefix_fingerprint"] = fingerprint
    sys.stdout.write(json.dumps(out, indent=2) + "\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
