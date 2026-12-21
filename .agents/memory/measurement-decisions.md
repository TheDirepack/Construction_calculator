---
name: measurement-decisions
description: User's decisions on how measurements behave (exact reuse, ft-in style setting, metric Auto at 1 m, PDF plan measuring next)
metadata:
  type: project
---
Decided by the user 2026-11-21 (FieldScale was the example app; its APK isn't on any mirror, notes in docs/research/fieldscale.md):
- Reused values (picked into other tools, chained, summed) carry the EXACT value; rounding is display-only.
- Imperial ft-in style is a Settings choice: `10' 4 3/16"` (default) or drawing style `10'-4 3/16"`.
- Metric Auto shows mm under 1 m, meters from 1 m (unchanged).
- PDF plan measuring (calibrate a drawing, measure lines/areas) is the NEXT big feature after the unit system.
**Why:** measurement behavior isn't trivial; the user wants to be asked about it rather than have agents decide.
**How to apply:** ask the user before changing measurement semantics; see [[app-design-rules]], [[construction-calc-vision]].
