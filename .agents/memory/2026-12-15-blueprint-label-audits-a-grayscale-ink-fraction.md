---
id: "2026-12-15-blueprint-label-audits-a-grayscale-ink-fraction"
type: "gotcha"
status: "active"
confidence: "verified"
updated: "2026-12-15T04:51:50Z"
tags: ["blueprint-labels", "audit", "symbol-detector"]
supersedes: []
sources: ["batch_07 label audit 2026-12-14"]
---

Blueprint label audits: a grayscale ink-fraction screen (pixels <128) falsely flags boxes on colored-ink sheets — demolition plans (blue), site plans (grey) — as empty paper. Re-measure with a color-aware ink test (any channel >25 from the paper mode) before deleting anything; on the batch_07 drive slice, all 195 grayscale-empty boxes held real colored ink. Also: model boxes at identical coordinates across different sheets of one document are repeated sheet furniture (legend blocks, exhaust-fan glyphs, restroom fixtures, ceiling-grid markers) and are false positives; identical coordinates across sibling bid-set PDFs (same sheet re-issued) are real.
