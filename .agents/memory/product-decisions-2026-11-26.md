---
name: product-decisions-2026-11-26
description: "User decisions 2026-11-26 — resistance-first reel length, per-circuit upsize, NEC base+amendment jurisdictions, first-launch setup, multi-trade, ML recognize-page workflow"
metadata:
  node_type: memory
  type: project
  originSessionId: dbb9175f-c3e0-4064-95dc-f30dc1504027
  modified: 2026-11-26T23:30:15.505Z
---

User decisions stated 2026-11-26 (implemented and pushed in main ecca753f):
- Reel Length: resistance-to-length (Table 8) is the PRIMARY workflow; geometric reel estimate is "guessing", kept only as a secondary labelled estimate.
- Foot-Inch: wants grouped editable tape + named memory slots ("very useful").
- "Upsize wire" on a circuit affects ONLY that circuit.
- Jurisdictions = base NEC edition + region amendment layer; everything not amended inherits from the base. Never fabricate amendments.
- First-launch setup: trade, region/NEC edition, units, keypad style (split or not). App will later expand to plumbing/HVAC with their own calculators — design for multiple trades, electrical first.
- ML: on-device, inputs mostly vector + scanned PDFs (not camera photos). Workflow: open page → "Recognize all symbols", or run over all pages/drawings; detections snap to the full device catalog, reviewed before counting. Detect all catalog classes directly. Never downscale a full page into the model; tiles at native resolution with realistic variations.
**Why:** user's explicit answers to the audit questions.
**How to apply:** treat as settled; related [[construction-calc-vision]], [[device-class-decisions]], [[app-design-rules]].
