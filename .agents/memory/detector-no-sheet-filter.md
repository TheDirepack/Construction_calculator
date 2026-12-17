---
name: detector-no-sheet-filter
description: User rules (2026-11-28) — never filter out non-electrical sheets; legend/schedule icons count as real devices; no solid-bar panelboard glyph
metadata:
  node_type: memory
  type: feedback
  originSessionId: ae5c5e05-5174-4f81-a98f-aec3237baf51
  modified: 2026-11-28T07:13:11.018Z
---

On 2026-11-28 the user ruled: **do not filter out non-electrical sheets**. The detector must handle them properly itself.

- `blueprint_symbols/sheet_gate.py` (title-block sheet classifier) exists but is **off by default** (`DEFAULT_GATE_MODE = "off"`; annotator `--sheet-gate off`).
- Never switch it on as a way to cut false detections.

Other rules from the same day:
- Legend and schedule icons may be labelled exactly like real devices. Don't add ignore zones or a separate legend class.
- The synthetic catalog panelboard has no solid filled-bar style. It matched dashes of bold dashed lines pixel for pixel and taught that false detection. Style 0 is now an outline plus an "LP-1" tag.

**Why:** the user wants a model that is robust on every sheet type, not a pipeline that hides the problem.

**How to apply:** fix blank-page false detections through data, loss and evaluation, never by skipping pages. Related: [[real-page-holdout]], [[device-class-decisions]].
