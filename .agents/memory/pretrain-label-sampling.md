---
name: pretrain-label-sampling
description: User rules (2026-12-10) for pretraining crops — labelled pages and areas weighted up, label boxes statistically even across the crop, every PDF page used
metadata:
  type: feedback
---

Pretraining must sample labelled pages more than unlabelled ones, and the labelled areas of those pages more than the rest. Over all crops of the whole training, every device should appear about equally often at every location of the crop, counting each pixel inside a bounding box as device. Every PDF page should be used as efficiently as possible.

**Why:** the model must not learn that a receptacle sits in the centre (or any fixed place).
**How to apply:** check any change to crop sampling with a label-box pixel heatmap, not just the picked device's centre (picking a device at random pulls its neighbours to the middle). Check page coverage over the whole run. Post-training crops (`raster_training.py`) still put the picked symbol in the middle 60% as of this date. See [[real-page-holdout]], [[flagged-pretrain-backbone]], [[symbol-detector-data]].
