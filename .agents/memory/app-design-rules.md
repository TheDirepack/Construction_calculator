---
name: app-design-rules
description: User's standing rules for the construction-calc app UX: one settings screen, minimal animations w/ off switch, minimal permissions, integrated tools
metadata:
  type: feedback
---
- ONE settings screen only: General (theme, animations) + Measurements + a page per tool that needs options. Opening settings from inside a tool goes straight to that tool's page. Tools never get their own settings menus/sheets.
- Animations: as few as possible, and always a setting to turn them off (implemented app-wide via MotionDurationScale in MainActivity).
- Permissions: as minimal as possible (currently none); OK to add later when a feature truly needs one.
- Everything should feel like one integrated system: shared calculator backend, results usable across tools, projects → runs → items shareable as one file by text/email, importable.
- Save/load EVERYTHING: projects, all settings, tool data — export/import/share easily. Files are plain JSON (`Name.project.json`, `… .backup.json`), not custom formats; user pushed back on custom extensions. Zip only if attachments (photos/PDFs) are ever needed.
- Niche/extra features (AR measuring, location/geofencing, Bluetooth meters, arc-flash, PV/power quality, link sharing, PDF assembly…) are OPTIONAL modules, off by default and switched on in Settings — never required for the core app to work. (User, 2026-11-21.)
- Pre-release: NO backward compatibility needed (no users, nothing tested yet). Restructure models/files freely; don't add compat cruft. User will test on device later themselves.
- User said "don't worry about building" (APKs/screenshots) — focus on architecture/design/implementation; compile to verify.
**Why:** stated by user 2026-11-20 while defining the app.
**How to apply:** check new tool work against docs/ARCHITECTURE.md rules; related [[construction-calc-vision]].
