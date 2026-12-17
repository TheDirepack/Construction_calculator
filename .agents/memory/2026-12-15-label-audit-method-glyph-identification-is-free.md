---
id: "2026-12-15-label-audit-method-glyph-identification-is-free"
type: "reference"
status: "active"
confidence: "verified"
updated: "2026-12-15T10:27:23Z"
tags: ["symbol-detector", "label-audit", "method"]
supersedes: []
sources: ["work/ascii_glyph.py + work/probe24.py on max@192.168.1.30 ~/Projects/blueprint-symbols/work"]
---

Label-audit method: glyph identification is free via ASCII probing (render a box region of the rendered page PNG as text; THR=215 env var raises the ink threshold for light-grey glyphs) - no vision budget is spent. This settled 15-18158 p24's 204 boxes, the 33330226/36c24226b0014 systematic classes and the 20230621_H59 p7 glyph. Also: on 20230621_H59 p9 the text command's coordinates are ~1.367x the page-image coordinates (text space 8610 wide vs image 6300) - multiply by 6300/8610 before aiming a view.
