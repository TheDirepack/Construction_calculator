---
name: symbol-detector-data
description: "Plan-symbol detector (ml/symbol-detector) must train on every downloaded source, incl. field photos and user scans; runs on llmserver"
metadata:
  node_type: memory
  type: project
  originSessionId: 67de45d4-85d1-41b5-8cae-c24caa91e121
  modified: 2026-11-21T22:03:31.098Z
---

The vision model for the PDF plans feature (find/label receptacles etc.) lives in `ml/symbol-detector/` and trains on the remote GPU box `max@192.168.1.30` (RTX 2060 6 GB, 7.7 GB RAM) under `~/Projects/blueprint-symbols/` (venv, code/, data/, work/).

The user wants **all** datasets used as training data, "the more the better", including the field photo albums and their own scanned plan sets (first one: a 49-sheet commercial MEP scan, 2026-11-21).

**Why:** the user explicitly corrected a FloorPlanCAD-only first pass.

**How to apply:** every source needs a role: labeled training, composite background (non-electrical pages only), real-label queue (pages with real electrical symbols: teacher proposals + human review), or symbol-asset source. Never put unlabeled electrical sheets into supervised training as-is; they would teach receptacles as background. Copy data from the laptop with scp over Ethernet (Wi-Fi was ~0.2 MB/s); run long jobs as systemd user units so a T3 restart does not kill them. See [[android-toolchain]] for the laptop side.

**Not part of the app yet (user, 2026-11-21):** the detector, its training and its datasets are a separate component the user wants added eventually, but it isn't ready. Keep it out of the Android build and the normal test setup (no PyTorch in normal tests). App features such as line snapping in Drawings must work on their own, without the detector.
