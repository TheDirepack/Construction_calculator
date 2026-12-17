---
name: openrouter-page-screener
description: "OpenRouter Decisions page screener (gemini-decision-1) — calibration vs human pages, 0.2 threshold, model negatives never auto-verified"
metadata:
  node_type: memory
  type: project
  originSessionId: 04703548-bb93-4803-a8e1-111994eb9b4a
  modified: 2026-11-28T03:32:52.798Z
---

`scripts_decide_symbol_pages.py` screens every untagged 1_blueprints page with OpenRouter's Decisions API (google/gemini-decision-1, ~$0.0001/page) into `ml/symbol-detector/work/openrouter_page_decisions.jsonl`. `scripts_calibrate_openrouter_decisions.py` scores it against human-settled pages (149 verified blanks + 26 human-boxed pages as of 2026-11-27).

- The original prompt told the model architectural sheets are non-target, so it missed exit signs on life-safety plans and troffers on RCPs (recall 0.19 at 0.5, AUC 0.84). Rewritten prompt (fingerprint e82ceaa30dd09894): AUC 0.95, recall 0.92 / 15% blanks kept at 0.2, 100% recall below 0.1. Default threshold is now 0.2. Old-prompt results archived as `work/openrouter_page_decisions_old_prompt_426e.jsonl`.
- Prompt was tuned on the same 175 pages it was scored on (3 iterations), so numbers are optimistic; re-run calibration as more human pages exist.
- Full re-screen launched 2026-11-27 22:40 stopped at 595 pages (01-21301-plans, plans1, part of plans2): OpenRouter credits ran out (HTTP 402). Resume with the same command after the user adds credits; log `work/openrouter_screen.log`.
- Output format = the store's existing triage format: `document.json` `targets` {page: "openrouter_decisions:symbols=true|uncertain;p=..;type=..;density=..;cats=.."}, applied 2026-11-28 with `--threshold 0.2 --negative-threshold 0.1` (147 likely + 93 uncertain). The web labeler shows the target reason under the page checkboxes and has a "Flagged ›" button (Shift+F) to the next flagged page not marked done.

**Why:** applying model negatives as `verified_no_symbols` would feed training and the real-page holdout ([[real-page-holdout]]) false "verified blank" pages; the old default would have marked ~1,470 pages that way and deleted SAM proposals.

**How to apply:** `scripts_apply_openrouter_decisions.py` now only queues positives/uncertain as document.json targets by default; `--write-negatives` needs an explicit `--negative-threshold`, and `--clear-machine-proposals` is opt-in. Ask the user before writing negatives or applying to the real store. Possible human label issue: 01-21301 p480 (E5.2 marked blank but has sensor/photocell glyphs in diagrams). 01-20024 p8 is labeled correctly (user confirmed 2026-11-27): the troffers are the circle squares, the X/diagonal squares are the diffusers/grilles; it is a real screener miss (0.13): faint background luminaires on mechanical sheets. Inspect boxes at full resolution before calling a human label wrong.
