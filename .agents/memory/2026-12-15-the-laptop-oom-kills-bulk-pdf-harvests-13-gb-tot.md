---
id: "2026-12-15-the-laptop-oom-kills-bulk-pdf-harvests-13-gb-tot"
type: "fact"
status: "active"
confidence: "inferred"
updated: "2026-12-15T04:17:22Z"
tags: []
supersedes: []
sources: []
---

The laptop OOM-kills bulk PDF harvests (13 GB total RAM, ~1 GB available with browser + 2 Android emulators running; repeated exit-137 kills at 40+ MB downloads). Run large harvests on pi-b/pool boards instead, and sync back with scripts/pi_harvest_sync.sh (rsync + manifest merge) into /home/max/.t3/projects/construction-calculator/blueprints_and_libraries.
