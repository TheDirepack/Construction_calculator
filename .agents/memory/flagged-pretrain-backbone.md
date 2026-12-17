---
name: flagged-pretrain-backbone
description: Post-training always starts from one flagged pretrained backbone (work/best_pretrain on the training box); labels are pushed from the laptop before each run
metadata:
  node_type: memory
  type: project
  originSessionId: ae5c5e05-5174-4f81-a98f-aec3237baf51
  modified: 2026-11-25T20:10:43.011Z
---

The user wants ONE flagged pretrained backbone reused for every post-training run, improving only the post-training data over time (2026-11-25). On the training box it lives at `~/Projects/blueprint-symbols/work/best_pretrain/backbone.pt` with `info.json`. `remote/promote_pretrain.sh <run>` flags a run and keeps the previous one under `previous/`. `run_phase2_train.sh` defaults to it, and each run uses a new `PHASE2_WORK` folder.

Human labels are made on the laptop store (`ml/symbol-detector/work/labels`) and must be pushed with `remote/push_labels.sh` before post-training. `remote/post_train_after_pretrain.sh` chains wait → push → promote → post-train.

**Why:** the user said "keep the flag the best pre-trained model. We're just going to keep reusing that over and over with better and better post-trained data."

**How to apply:** don't re-run pretraining for label changes. Re-run post-training with a fresh `PHASE2_WORK`.

Data sets are read from the folders at runtime, never from an index or manifest. Training is `1_blueprints/*.pdf` (root only) plus `1_blueprints/devices`. Evaluation is `1_blueprints/evaluation` plus `evaluation/devices`. Other subfolders count as neither (`blueprint_symbols/blueprint_sets.py`, user request 2026-11-25). Post-training val/test are the fully labelled pages of evaluation drawings; the user is labelling those. Related: [[device-classes-not-categories]], [[source-pdfs-in-trash]].

Pretraining also reads image datasets from their folders: all of FloorPlanCAD `extracted/*.png`, ArchCAD `extracted/png`, and every CubiCasa floor. These were added 2026-11-25 (v7, warm-started from v6 epoch 13). User rule (2026-11-25): the datasets have no labels useful for post-training. Only walls-only images can count as symbol-free: rendered layouts, and ArchCAD/FloorPlanCAD drawn from their structure lines. Everything else is positive-only unless hand-flagged in `symbol_free_images.txt`. Walls-only images get heavy mutation, and real drawings must stay the dominant composite background. FloorPlanCAD IDs here are 1 wall, 2 curtain wall, 9 window, 35 cars, so don't trust the published class list. The training box has only 7.7 GB RAM: never run the manifest builder or other heavy Python there while pretraining runs, because a dry run was OOM-killed.

The laptop is the source of truth for the drawing sets. A PDF removed from the laptop must be removed from the training box too (user, 2026-11-25). `remote/sync.sh --blueprints` mirrors `1_blueprints/*.pdf`, `evaluation/` and `devices/` with deletion. Everything else in the remote data tree is never mirror-deleted, because the remote holds datasets the laptop never had (CubiCasa, `_recovered_from_pool`).
