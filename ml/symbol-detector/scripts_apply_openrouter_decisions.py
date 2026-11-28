"""Convert OpenRouter Decisions API screening results into the shared label store.

Applies JSONL screening outputs (from ``scripts_decide_symbol_pages.py``) to the
per-PDF label store (``annotator.label_store`` / ``annotator.document_labels``)
used by both the Web UI (``annotator.web``) and VLM labeling agents
(``annotator.agent_cli`` / ``annotator.agent_api``):

* Negative pages: left alone unless ``--write-negatives`` (with an explicit
  ``--negative-threshold``) is given, because training and the real-page holdout
  treat ``verified_no_symbols`` as human-verified. When written they are marked
  ``verified_no_symbols: true`` with validated advisory ``vlm_assessment``
  (``symbols_present: "no", labeling_complete: true``) in
  ``<prefix>_labels.json`` so both the Web UI and VLM agents treat the page as
  done without re-injecting pending ``DEVICES.json`` proposals.
* Positive pages (``has_relevant_symbols == True``): queued in
  ``document.json`` ``targets`` with detected category/type hints (and no
  ``vlm_assessment``, so ``agent_cli next`` delivers them to VLM agents for
  boxing and the Web UI loads proposals normally).

Human annotations, VLM agent boxes, existing non-OpenRouter VLM assessments, and
already-tagged pages are always preserved. Safe and idempotent to re-run while
screening is in progress.

Usage:
    python3 scripts_apply_openrouter_decisions.py --dry-run
    python3 scripts_apply_openrouter_decisions.py
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from blueprint_symbols.openrouter_decisions import (
    DEFAULT_THRESHOLD,
    apply_decisions_to_label_store,
    export_page_presence_queue,
)


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument(
        "--input",
        type=Path,
        default=Path("work/openrouter_page_decisions.jsonl"),
        help="Input OpenRouter decisions JSONL path (default: work/openrouter_page_decisions.jsonl)",
    )
    parser.add_argument(
        "--store",
        type=Path,
        help="Optional label store path (default: annotator.label_store.default_store())",
    )
    parser.add_argument(
        "--threshold",
        type=float,
        default=DEFAULT_THRESHOLD,
        help=f"Probability cutoff at or above which a page is queued as positive (default: {DEFAULT_THRESHOLD})",
    )
    parser.add_argument(
        "--negative-threshold",
        type=float,
        help="Lower cutoff: pages in [negative_threshold, threshold) are queued as uncertain, and with "
             "--write-negatives pages below it are marked verified_no_symbols (required then)",
    )
    parser.add_argument(
        "--clear-machine-proposals",
        action="store_true",
        help="With --write-negatives: delete unverified machine proposal boxes on negative pages "
             "(default: skip those pages)",
    )
    parser.add_argument(
        "--no-targets",
        action="store_true",
        help="Do not write positive/uncertain page targets to document.json",
    )
    parser.add_argument(
        "--write-negatives",
        action="store_true",
        help="Mark pages below --negative-threshold verified_no_symbols (off by default; "
             "training and the real-page holdout read that flag as human-verified)",
    )
    parser.add_argument(
        "--overwrite-vlm-assessments",
        action="store_true",
        help="Allow overwriting existing non-OpenRouter advisory vlm_assessment entries on untagged pages",
    )
    parser.add_argument(
        "--reapply-openrouter",
        action="store_true",
        help="Update pages previously tagged by OpenRouter if thresholds changed",
    )
    parser.add_argument(
        "--pdf",
        action="append",
        help="Filter to specific PDF filename(s) or path(s) (repeatable)",
    )
    parser.add_argument(
        "--export-page-presence",
        type=Path,
        help="Also export a legacy annotator.web --page-presence JSON queue",
    )
    parser.add_argument(
        "--overwrite-page-presence",
        action="store_true",
        help="Allow overwriting an existing --export-page-presence file",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Report planned changes without modifying any label-store files or folders",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = _build_parser()
    args = parser.parse_args(argv)

    try:
        report = apply_decisions_to_label_store(
            args.input,
            store=args.store,
            threshold=args.threshold,
            negative_threshold=args.negative_threshold,
            clear_unverified_proposals=args.clear_machine_proposals,
            write_positive_targets=not args.no_targets,
            write_negatives=args.write_negatives,
            overwrite_vlm_assessments=args.overwrite_vlm_assessments,
            reapply_openrouter=args.reapply_openrouter,
            dry_run=args.dry_run,
            pdf_filter=set(args.pdf) if args.pdf else None,
        )
        if args.export_page_presence and not args.dry_run:
            queue = export_page_presence_queue(
                args.input,
                args.export_page_presence,
                threshold=args.threshold,
                overwrite=args.overwrite_page_presence,
            )
            report["export_page_presence"] = str(args.export_page_presence)
            report["exported_documents"] = len(queue["documents"])
    except (FileNotFoundError, FileExistsError, ValueError, RuntimeError, OSError) as exc:
        sys.stderr.write(f"Error: {exc}\n")
        return 2

    sys.stdout.write(json.dumps(report, indent=2) + "\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
