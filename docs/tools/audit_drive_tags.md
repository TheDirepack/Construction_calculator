# Drive tag audit brief

You are auditing blueprint labelling work for its correctness. Your shard is a
list of documents: a PDF plus the review JSON files that hold the device boxes
someone drew on it. Your job is to look at the drawing, check the boxes, fix
what is wrong, and say plainly what state each page is in.

## Get your bearings first

1. **The sheet list.** Each PDF has a table of contents — bookmarks/outline,
   and usually a cover or index sheet that names every sheet (e.g. "E101 -
   ELECTRICAL POWER PLAN"). Open the PDF and read it: that tells you which pages
   are plans worth labels, and which are covers, indexes, schedules, general
   notes or civil sheets that need none. Use the `read` tool on the PDF, or
   `python3 -c "import fitz; ...get_toc()"`.
2. **What a device glyph looks like.**
   `python3 scripts_review_drive_pdf.py examples` writes a contact sheet of the
   catalog's own symbol crops (`work/vlm_views/reference_symbols.jpg`, class
   printed as `family.variant`). Read that image once before you start, so you
   know what a receptacle, a wall pack or a troffer actually looks like — the
   review files' class names must match those glyphs.
3. **One review file per document**, the newest one, is current. Its `map`
   output tells you what the review claims per page. A page with no entry was
   never looked at: look at it yourself.

## Work page by page

```
python3 scripts_review_drive_pdf.py map     --review <json>
python3 scripts_review_drive_pdf.py render  --pdf <pdf> --review <json> --page 12
python3 scripts_review_drive_pdf.py render  --pdf <pdf> --review <json> --page 12 \
        --crop 900,300,1500,900 --out work/vlm_views/p12_crop1.jpg
python3 scripts_review_drive_pdf.py boxes   --review <json> --page 12
```

`render` writes a readable JPEG (longest edge 1400) with the review's boxes
drawn on it, green rectangles labelled with the box index and its class.
`--crop x0,y0,x1,y1` takes pixels of the render it produces, so a crop at
native scale is a zoomed-in look at that region — use it whenever a symbol is
too small to judge, and read it with the `read` tool. Do **not** judge a page
from statistics, and do not use a browser: look at the images.

While you look at a page, check every box:

* `move --review <json> --page 12 --index 3 --box 1200,600,1260,660` — the box
  is off the symbol (coordinates are the review's own pixels, which is what
  `boxes` prints)
* `add  --review <json> --page 12 --box x0,y0,x1,y1 --device-type receptacle
  --subtype duplex` — a device on the page has no box
* `drop --review <json> --page 12 --index 3` — the box is not a device: blank
  paper, a text word, a dimension, a title-block mark, a door tag
* wrong class is a `move` plus a `drop`/`add` when the class name changes

Then `note --review <json> --page 12 --status symbols --note "10 receptacles,
2 wall packs; boxes 4 and 7 shifted"` so the next pass sees your reasoning.

## Decide each page

* `empty` — no catalogued device symbol anywhere on it (cover, index, schedule,
  general notes, elevation, civil). Nothing to tag.
* `good` — every device on it has a box and every box is the right class on the
  right glyph.
* `fixed` — you moved, added or dropped boxes and it is now right.
* `unsure` — you cannot tell (unreadable render, clipped symbol, genuinely
  ambiguous class). Say why in the note. Unsure pages are the user's to
  finish; never guess a class to avoid this.

## Write down what you found

1. Per document, `verdict --review <json> --status confirmed_complete |
   no_tags_needed | needs_user_review --note "..." [--pages "1:empty,2:good,..."]`
2. Your shard report to
   `work/inkling_colab/r12/audit/<shard>.report.json`:

```json
{"shard": "<shard id>", "documents": [
  {"pdf_name": "x.pdf", "reviews": [".../x.json"],
   "status": "confirmed_complete|no_tags_needed|needs_user_review",
   "pages_total": 12, "pages_checked": 12,
   "empty_pages": [1, 4], "good_pages": [2, 3], "fixed_pages": [5],
   "unsure_pages": [7],
   "boxes_before": 42, "boxes_after": 47,
   "note": "p7 has a clipped symbol at the sheet edge"}]}
```

Rules: never write outside your shard's documents; never mark a page `good`
because the previous review said so (say so yourself); keep notes short and
concrete; if a PDF will not open, mark that document `needs_user_review` and
say so.