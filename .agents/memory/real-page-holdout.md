---
name: real-page-holdout
description: User chose (2026-11-27) to hold back 1 in 4 verified pages of training PDFs as the real-page test; post-train runs start from the pretrain backbone so the test stays honest
metadata:
  node_type: memory
  type: project
  originSessionId: ae5c5e05-5174-4f81-a98f-aec3237baf51
  modified: 2026-11-27T20:00:49.644Z
---

On 2026-11-27 the user chose to hold out 1 in 4 verified pages of the training PDFs for the real-page test. Until then no evaluation/ drawing had finished pages, so the test (`real_page_eval`) scored the model on pages it trained on.

- `label_store.labeled_pages` returns a `holdout` key: a rounded quarter of each PDF's blank and fully labelled pages, chosen by hash. Groups under 4 pages keep everything.
- `BPS_REAL_HOLDOUT_EVERY=0` turns it off.
- Held-out pages never train. They are also kept out of symbol crops and composite backgrounds (matched by page hash).
- The first run with it, `phase2_v8_r4`, held out 37 blank and 5 fully labelled pages.

The labeler runs on the laptop, and its `<prefix>_labels.json` files are the source of truth. Exports in `work/annotator_labels/exports` are stale and empty. Run `remote/push_labels.sh` before every post-training run: r3 missed 4 labelled pages because the push was skipped.

**Why:** a perfect 100% recall on training pages hid how bad blank-page false positives really were.

**How to apply:** start post-training from `work/best_pretrain` (the default), never from earlier post-train weights, because those saw today's held-out pages. r3's epoch-5 weights are kept as `best_real_epoch5_keep.pt`. Related: [[flagged-pretrain-backbone]], [[source-pdfs-in-trash]].
