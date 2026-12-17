---
name: construction-calc-vision
description: Product vision for the construction-calculator Android app (multi-mode electrician/builder toolbox)
metadata:
  type: project
---
Android app (Kotlin/Compose) with multiple modes. v1 = feet-inch-fraction calculator (reference: ArchCalc). Planned: conduit bending/offsets, conduit fill, voltage drop, SIMpull-style pull planning, partial reel, conversions, VFD sizing, well drilling, and "Projects & Runs" linking calculations together and sharing whole runs. Roadmap lives in docs/ROADMAP.md; reference-app research in docs/research/.
Status 2026-11-21: all tools built except Well & Pump (deliberately LAST). Pull Planner follows Southwire's SIMpull workbook/apps as the reference when choices arise (user's call): W floor 1.4 for 4+ cables, 25 lb default incoming tension. Reference hub + Electrical Formulas built 2026-11-21 (NEC citations go through CodeRule; edition update checklist docs/CODE_UPDATES.md). Imperial/Metric app-wide setting requested 2026-11-21 (FieldScale as the measurement example; plan docs/plans/unit-system.md: store base units, convert only at display/typing). Long idea list from the user lives in docs/plans/feature-ideas.md (triaged next/later/probably-not; user expects most aren't for now) — ROADMAP.md stays authoritative.
**Why:** user wants one shareable toolbox instead of many single-purpose apps.
**How to apply:** keep shared engine code in core/, each tool in feature/<tool>; design for values flowing between tools. Related: [[android-toolchain]].
