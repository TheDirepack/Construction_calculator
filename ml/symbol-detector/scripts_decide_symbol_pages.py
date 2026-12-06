"""CLI for fast multimodal page screening via OpenRouter's Decisions API.

Walks PDF drawings page-by-page from page 1, skips pages already tagged as
complete or verified symbol-free in the read-only label store, sends static
instructions + visual symbol reference sheet + the single variable page at
the end of the request (for prompt-cache efficiency and zero context leakage),
and writes resumable JSONL results plus optional ``annotator.web --page-presence``
review queues.

Usage:
    python scripts_decide_symbol_pages.py drawings/ \\
        --model google/gemini-decision-1 \\
        --output work/openrouter_page_decisions.jsonl \\
        --export-page-presence work/openrouter_review_queue.json

API keys are read from ``--api-key-file``, ``$OPENROUTER_API_KEY``, or automatically
from ``~/.config/calibre-autonomous-tagger/openrouter.env`` (fallback
``~/.config/rga/openrouter.env``).
"""
from __future__ import annotations

import argparse
import json
import os
import sys
from pathlib import Path

from blueprint_symbols.openrouter_decisions import (
    DEFAULT_API_KEY_ENV,
    DEFAULT_CATEGORY_THRESHOLD,
    DEFAULT_ENDPOINT,
    DEFAULT_IMAGE_FORMAT,
    DEFAULT_IMAGE_TRANSPORT,
    DEFAULT_JPEG_QUALITY,
    DEFAULT_MAX_SIDE,
    DEFAULT_MODEL,
    DEFAULT_RATE_LIMIT_MAX_RETRIES,
    DEFAULT_RATE_LIMIT_WAIT_S,
    DEFAULT_THRESHOLD,
    DecisionConfig,
    OpenRouterAPIError,
    apply_decisions_to_label_store,
    export_page_presence_queue,
    load_config_file,
    load_questions_file,
    run_screening,
)


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "inputs",
        type=Path,
        nargs="*",
        help="PDF files or directories (defaults to blueprints_and_libraries/1_blueprints)",
    )
    parser.add_argument("--config", type=Path, help="Optional JSON config file for model/endpoint/options")
    parser.add_argument("--model", type=str, help=f"OpenRouter decision model (default: {DEFAULT_MODEL})")
    parser.add_argument("--endpoint", type=str, help=f"Decisions API URL (default: {DEFAULT_ENDPOINT})")
    parser.add_argument(
        "--api-key-env",
        type=str,
        default=DEFAULT_API_KEY_ENV,
        help=f"Env var holding OpenRouter API key (default: {DEFAULT_API_KEY_ENV})",
    )
    parser.add_argument("--api-key-file", type=Path, help="Path to file containing OpenRouter API key")
    parser.add_argument(
        "--image-transport",
        choices=("state_image_url", "assets"),
        help=f"Multimodal payload encoding (default: {DEFAULT_IMAGE_TRANSPORT})",
    )
    parser.add_argument("--store", type=Path, help="Optional label store path (read-only tag check)")
    parser.add_argument("--blueprints-dir", type=Path, help="Explicit 1_blueprints directory when no inputs given")
    parser.add_argument(
        "--include-evaluation",
        action="store_true",
        help="Also screen evaluation PDFs when auto-discovering 1_blueprints",
    )
    parser.add_argument("--start-page", type=int, default=1, help="1-based page number to start at (default: 1)")
    parser.add_argument(
        "--start-at",
        type=Path,
        help="Begin the sorted PDF walk at this document (path or file name) and continue from there",
    )
    parser.add_argument("--limit", type=int, help="Maximum total untagged pages to screen across all PDFs")
    parser.add_argument("--max-pages-per-pdf", type=int, help="Maximum untagged pages to screen per PDF")
    parser.add_argument("--max-side", type=int, help=f"Max rendered page dimension in pixels; 0 keeps the annotator's native page raster (default: {DEFAULT_MAX_SIDE})")
    parser.add_argument("--image-format", choices=("jpeg", "png"), help=f"Page image format (default: {DEFAULT_IMAGE_FORMAT})")
    parser.add_argument("--jpeg-quality", type=int, help=f"JPEG quality 1-100 (default: {DEFAULT_JPEG_QUALITY})")
    parser.add_argument(
        "--example-sheet",
        type=Path,
        action="append",
        help="Custom symbol reference image path (repeatable; overrides generated sheet)",
    )
    parser.add_argument("--symbol-library", type=Path, help="Optional crop library dir for generated reference sheet")
    parser.add_argument("--save-example-sheet", type=Path, help="Save the generated reference sheet image to this path")
    parser.add_argument("--no-example-sheet", action="store_true", help="Send pages without reference symbol sheet")
    parser.add_argument("--threshold", type=float, help=f"Probability threshold for has_relevant_symbols (default: {DEFAULT_THRESHOLD})")
    parser.add_argument(
        "--category-threshold",
        type=float,
        help=f"Probability threshold for per-category noul decisions (default: {DEFAULT_CATEGORY_THRESHOLD})",
    )
    parser.add_argument(
        "--minimal-questions",
        action="store_true",
        help="Ask only has_relevant_symbols + page_type (skip symbol_density and 10 categories)",
    )
    parser.add_argument("--questions-file", type=Path, help="Custom Decisions API questions JSON file")
    parser.add_argument(
        "--output",
        type=Path,
        default=Path("work/openrouter_page_decisions.jsonl"),
        help="Output JSONL log path (default: work/openrouter_page_decisions.jsonl)",
    )
    parser.add_argument("--no-resume", action="store_true", help="Re-evaluate pages already present in --output")
    parser.add_argument("--export-page-presence", type=Path, help="Export annotator.web --page-presence JSON queue")
    parser.add_argument(
        "--overwrite-page-presence",
        action="store_true",
        help="Allow replacing an existing --export-page-presence file",
    )
    parser.add_argument(
        "--apply-to-label-store",
        action="store_true",
        help="Apply screened results into the shared Web UI / VLM agent label store after completion",
    )
    parser.add_argument(
        "--negative-threshold",
        type=float,
        help="Lower cutoff with --apply-to-label-store: uncertain band below --threshold, and the "
             "verified_no_symbols cutoff with --write-negatives (required then)",
    )
    parser.add_argument(
        "--write-negatives",
        action="store_true",
        help="With --apply-to-label-store: also mark pages below --negative-threshold verified_no_symbols",
    )
    parser.add_argument(
        "--clear-machine-proposals",
        action="store_true",
        help="With --write-negatives: delete unverified machine proposal boxes on negative pages",
    )
    parser.add_argument(
        "--dedupe-identical-pages",
        action="store_true",
        help="Reuse prior decision for identical rendered page bytes (same image_sha256)",
    )
    parser.add_argument("--response-cache", action="store_true", help="Send X-OpenRouter-Cache: true header")
    parser.add_argument("--session-id", type=str, help="Explicit OpenRouter sticky-routing session_id")
    parser.add_argument("--concurrency", type=int, default=1, help="Parallel worker threads after first-page warmup (default: 1)")
    parser.add_argument("--timeout", type=float, help="HTTP request timeout in seconds (default: 45)")
    parser.add_argument("--max-retries", type=int, help="Retries for 5xx/network errors (default: 3)")
    parser.add_argument(
        "--rate-limit-wait-s",
        type=float,
        help=f"Seconds to wait before retrying on rate limit (default: {DEFAULT_RATE_LIMIT_WAIT_S:.0f})",
    )
    parser.add_argument(
        "--rate-limit-max-retries",
        type=int,
        help=f"Max rate-limit waits per request, 0 for unlimited (default: {DEFAULT_RATE_LIMIT_MAX_RETRIES})",
    )
    parser.add_argument("--dry-run", action="store_true", help="Discover untagged pages and inspect prefix without API calls")
    parser.add_argument("--quiet", action="store_true", help="Suppress per-page progress lines")
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = _build_parser()
    args = parser.parse_args(argv)
    if args.write_negatives and args.negative_threshold is None:
        parser.error("--write-negatives needs an explicit --negative-threshold")

    file_cfg = load_config_file(args.config) if args.config else {}
    env_model = os.environ.get("OPENROUTER_DECISION_MODEL", "").strip()

    cfg = DecisionConfig(
        model=args.model or file_cfg.get("model") or env_model or DEFAULT_MODEL,
        endpoint=args.endpoint or file_cfg.get("endpoint") or DEFAULT_ENDPOINT,
        api_key_env=args.api_key_env,
        image_transport=args.image_transport or file_cfg.get("image_transport") or DEFAULT_IMAGE_TRANSPORT,
        max_side=int(args.max_side if args.max_side is not None else file_cfg.get("max_side", DEFAULT_MAX_SIDE)),
        image_format=args.image_format or file_cfg.get("image_format") or DEFAULT_IMAGE_FORMAT,
        jpeg_quality=int(
            args.jpeg_quality if args.jpeg_quality is not None else file_cfg.get("jpeg_quality", DEFAULT_JPEG_QUALITY)
        ),
        threshold=float(args.threshold if args.threshold is not None else file_cfg.get("threshold", DEFAULT_THRESHOLD)),
        category_threshold=float(
            args.category_threshold
            if args.category_threshold is not None
            else file_cfg.get("category_threshold", DEFAULT_CATEGORY_THRESHOLD)
        ),
        timeout_s=float(args.timeout if args.timeout is not None else file_cfg.get("timeout_s", 45.0)),
        max_retries=int(args.max_retries if args.max_retries is not None else file_cfg.get("max_retries", 3)),
        rate_limit_wait_s=float(
            args.rate_limit_wait_s
            if args.rate_limit_wait_s is not None
            else file_cfg.get("rate_limit_wait_s", DEFAULT_RATE_LIMIT_WAIT_S)
        ),
        rate_limit_max_retries=int(
            args.rate_limit_max_retries
            if args.rate_limit_max_retries is not None
            else file_cfg.get("rate_limit_max_retries", DEFAULT_RATE_LIMIT_MAX_RETRIES)
        ),
        response_cache=bool(args.response_cache or file_cfg.get("response_cache", False)),
        http_referer=file_cfg.get("http_referer"),
        app_title=file_cfg.get("app_title", "Construction Calculator Blueprint Screener"),
        provider=file_cfg.get("provider"),
        session_id=args.session_id or file_cfg.get("session_id"),
    )
    if cfg.max_side < 0:
        parser.error("--max-side must be 0 (native page resolution) or a positive pixel count")

    questions = load_questions_file(args.questions_file) if args.questions_file else None

    def _log_record(rec: dict) -> None:
        if args.quiet:
            return
        prob = rec.get("has_relevant_symbols_prob")
        prob_str = f"{prob:.3f}" if isinstance(prob, (int, float)) else "n/a"
        cats = ",".join(rec.get("detected_categories") or []) or "-"
        usage = rec.get("usage") or {}
        cached = usage.get("cached_tokens", 0)
        inp = usage.get("input_tokens", 0)
        dedupe_tag = " [deduped]" if rec.get("cache_deduped_from") else ""
        sys.stderr.write(
            f"{Path(rec['source_pdf']).name}#p{rec['pdf_page']}: "
            f"relevant={rec.get('has_relevant_symbols')} ({prob_str}) "
            f"type={rec.get('page_type')} cats=[{cats}] "
            f"tokens={inp} (cached={cached}){dedupe_tag}\n"
        )
        sys.stderr.flush()

    def _log_rate_limit(wait_s: float, attempt: int, max_attempts: int, reason: str) -> None:
        if args.quiet:
            return
        max_str = "inf" if max_attempts <= 0 else str(max_attempts)
        sys.stderr.write(
            f"Rate limit reached ({reason}); waiting {wait_s:.0f}s before retry {attempt}/{max_str}...\n"
        )
        sys.stderr.flush()

    def _log_error(message: str) -> None:
        if args.quiet:
            return
        sys.stderr.write(f"Skipped ({message})\n")
        sys.stderr.flush()

    try:
        summary = run_screening(
            inputs=args.inputs or None,
            blueprints_dir=args.blueprints_dir,
            include_evaluation=args.include_evaluation,
            start_at=args.start_at,
            store=args.store,
            start_page=args.start_page,
            limit=args.limit,
            max_pages_per_pdf=args.max_pages_per_pdf,
            config=cfg,
            questions=questions,
            minimal_questions=args.minimal_questions,
            example_sheets=args.example_sheet,
            symbol_library=args.symbol_library,
            use_example_sheet=not args.no_example_sheet,
            save_example_sheet=args.save_example_sheet,
            output_jsonl=None if args.dry_run else args.output,
            resume=not args.no_resume,
            dedupe_identical_pages=args.dedupe_identical_pages,
            concurrency=args.concurrency,
            dry_run=args.dry_run,
            api_key_file=args.api_key_file,
            on_record=_log_record,
            on_rate_limit=_log_rate_limit,
            on_error=_log_error,
            keep_records=args.dry_run,
        )
    except KeyboardInterrupt:
        sys.stderr.write("Interrupted; already-saved pages remain in output JSONL.\n")
        return 130
    except (OpenRouterAPIError, RuntimeError, ValueError, FileNotFoundError) as exc:
        sys.stderr.write(f"Error: {exc}\n")
        return 2

    exported_docs = None
    if args.export_page_presence and not args.dry_run and args.output.is_file():
        queue = export_page_presence_queue(
            args.output,
            args.export_page_presence,
            threshold=cfg.threshold,
            overwrite=args.overwrite_page_presence,
        )
        exported_docs = len(queue["documents"])

    apply_report = None
    if args.apply_to_label_store and not args.dry_run and args.output.is_file():
        apply_report = apply_decisions_to_label_store(
            args.output,
            store=args.store,
            threshold=cfg.threshold,
            negative_threshold=args.negative_threshold,
            clear_unverified_proposals=args.clear_machine_proposals,
            write_negatives=args.write_negatives,
        )

    out_summary = {k: v for k, v in summary.items() if k != "records"}
    if not args.dry_run:
        out_summary["output_jsonl"] = str(args.output)
    if exported_docs is not None:
        out_summary["export_page_presence"] = str(args.export_page_presence)
        out_summary["exported_documents"] = exported_docs
    if apply_report is not None:
        out_summary["label_store_apply"] = apply_report
    sys.stdout.write(json.dumps(out_summary, indent=2) + "\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
