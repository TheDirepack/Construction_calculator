---
name: nec-2023-reference
description: Local NEC 2023 PDF location, page numbers of key tables, and how to read them (OCR text vs page images)
metadata:
  type: reference
---
The user has NFPA 70 NEC 2023 locally: `~/Documents/NFPA 70 NEC 2023 National Fire Protection Association -- NFPA -- 2023 -- NFPA -- 832d6f3c4c3ba12bf82df4dcf8b13fe7 -- Anna’s Archive.pdf` (917 pages, scanned + OCR). Use it as the source of truth for all code tables; never copy the PDF or its text into the repo.

PDF page numbers (for `pdftoppm -f N -l N -r 150 -png`): 240.6 std ampere ratings p127; Table 310.16 p190; Table 430.248 p366; Table 430.250 p367; Ch.9 Table 1 p718; Table 4 p719+; Table 5 p723+; Table 8 p728; Table 9 p729.
`pdftotext -layout` gives clean text for some tables (Table 8 OK) but garbles others (Table 9 unreadable) — render the page image and read it instead.
**How to apply:** verify every value in core/electrical against this book; related [[app-design-rules]].

**One source rule (user, 2026-11-21):** every NEC-derived value AND citation lives in the edition source (`core/electrical/.../code/`, `Nec2023` via `Code.book`); calculation code holds only math and reads values from it, so a new edition is one place to update. The math stays the same across editions; values and numbering may change. Never hard-code an NEC number/factor in a tool.
