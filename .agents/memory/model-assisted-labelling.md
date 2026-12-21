---
name: model-assisted-labelling
description: User decision (2026-12-10) — start using the detector to pre-label PDFs that the user then grades/corrects as future training examples
metadata:
  node_type: memory
  type: project
  originSessionId: 2cc0e433-c80a-403a-8a15-419bd0a6c311
  modified: 2026-12-10T21:16:15.981Z
---

User (2026-12-10): "It's about time that we start using the model itself to improve the model." After phase2_v11_drive finishes, run the best post-trained model (chosen on held-out test pages) over a couple of PDFs and show the user the results so they can accept, reject and correct them in the annotator. The reviewed pages become training examples.

**How to apply:** use the existing `scripts_model_prelabel.py`, not new code. Run it on the laptop store (the source of truth), on CPU at about 100 s a page. Pass `--model-tag <run>` explicitly, because pulled weights otherwise get the tag "models-<sha>". Proposals are unreviewed, and rejections are remembered as negatives. Push with `remote/push_labels.sh` only after the user has reviewed them. Start with the flagged queue in 01-21301-plans2 and plans1. These are the only documents with triage targets as of Dec 10. Related: [[flagged-pretrain-backbone]], [[real-page-holdout]], [[openrouter-page-screener]].
