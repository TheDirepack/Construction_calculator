# Drive tag audit brief

You are auditing one shard of blueprint labelling work. For each document you
are given a PDF and one or more **review JSONs** (the files that hold the
device boxes a vision model drew). Your job is to look at the drawing, check
the boxes, fix what is wrong, and say plainly what state each page is in.

## What you are given

Your prompt lists your shard: documents by `pdf` (absolute path), `pdf_name`,
`pages` (page count), `reviews` (the JSON files to audit, in Drive-copy order,
the newest last), and `newest` (the file to treat as current). Every file is
already on this machine.

## The tool

`python3 scripts_review_drive_pdf.py` run from `ml/symbol-detector`:

```
render --pdf <pdf> --review <json> --page 12 [--crop x0,y0,x1,y1] [--max-side 1600] [--grid]
boxes  --review <json> [--page 12 ...]     # every box on the page as JSON
map    --review <json>                      # per-page status, proposals, coverage notes

move --review <json> --page 12 --index 3 --box 1200,600,1260,660   # box was drawn wrong
add  --review <json> --page 12 --box x0,y0,x1,y1 --device-type receptacle --subtype duplex
drop --review <json> --page 12 --index 3     # box is not a device
note --review <json> --page 12 --status scanned --note "no device symbols on this sheet"
verdict --review <json> --status confirmed_complete|no_tags_needed|needs_user_review --note "..." [--pages "1:empty,2:good,..."]
```

* `render` writes a PNG and prints its size. Draw a crop when you need to read
  a symbol closely: `--crop` takes pixels of the render it produces, and the
  printed `render_pixels_per_point` tells you how the review's pixels map to
  them (both are 2.0833 at 150 dpi unless the sheet was clamped).
* `move`, `add` and `drop` edit the review file in place and keep one
  `.before_edit` backup. Coordinates are the review's own pixels, which is what
  `boxes` prints. Do not invent a different coordinate system.
* `note` records what a page looks like, so the next pass sees your reasoning.

## What you decide, per page

* `empty` — you looked at the whole page and no catalogued device symbol
  exists (cover, index, schedule, general notes, civil). Nothing to tag.
* `good` — every device on the page has a box, and each box is on the right
  symbol with the right class. If a box is off, fix it with `move` and call the
  page `fixed`.
* `unsure` — you cannot tell (the render is unreadable, a symbol is cut off by
  the edge, or the class is genuinely ambiguous). Say why in the note. Unsure
  pages are the user's to finish; do not guess a class.

Work page by page through the document. Use `map` first: it tells you which
pages the review claims to have covered, which pages were skipped, and how many
boxes it found there. **A page with no entry at all has never been looked at** —
look at it yourself.

## What you write

1. Fix boxes as you go (`move` / `add` / `drop`), one document at a time.
2. For the newest review file of each document, write a verdict with
   `verdict`. Use one of:
   * `confirmed_complete` — every page of this document is `empty` or `good`
     (after your fixes) and no page was left unlooked. This document is done.
   * `no_tags_needed` — the whole document carries no device symbols.
   * `needs_user_review` — anything else; list the pages in the note. These
     pages are left for the user; never guess to avoid this status.
3. Finish by writing your shard report:
   `<cwd>/work/inkling_colab/r12/audit/<shard>.report.json`

```json
{"shard": "<shard id>", "documents": [
   {"pdf_name": "x.pdf", "reviews": [".../x.json"], "status": "confirmed_complete|no_tags_needed|needs_user_review",
    "pages_total": 12, "pages_checked": 12,
    "empty_pages": [1, 4], "good_pages": [2, 3],
    "fixed_pages": [5], "unsure_pages": [7],
    "boxes_before": 42, "boxes_after": 47,
    "note": "p7 has a clipped symbol at the sheet edge"}]}
```

Rules: never write outside your shard's documents; never mark a page `good`
because the previous review said so (say so yourself); keep every note short
and concrete; if a document is corrupt or its PDF will not open, mark the
document `needs_user_review` and say so.