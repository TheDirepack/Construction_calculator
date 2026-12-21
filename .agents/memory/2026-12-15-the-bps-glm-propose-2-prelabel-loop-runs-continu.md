---
id: "2026-12-15-the-bps-glm-propose-2-prelabel-loop-runs-continu"
type: "fact"
status: "active"
confidence: "verified"
updated: "2026-12-15T10:27:31Z"
tags: ["symbol-detector", "label-store", "prelabel-loop"]
supersedes: []
sources: ["SESSION4_step5_summary.md store table"]
---

The bps-glm-propose-2 prelabel loop runs continuously and grows the batch_07 label store by ~500-1000 model boxes plus several new documents per audit session (session 4: 1702 -> 2264 boxes net of 1198 deletions, 58 -> 68 labelled docs). Audit agents must screen the whole store at session start and end (work/screen_audit.py) and re-run the objective passes on whatever appeared; freshly labelled pages are audit targets.
