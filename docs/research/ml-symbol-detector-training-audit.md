# Blueprint Symbol Detector — Training-System Audit and Test Hardening Plan

**Component:** [`ml/symbol-detector`](../../ml/symbol-detector) (blueprint-only, two-phase: Phase 1 SSL
pretraining → Phase 2 supervised YOLO26n-P2 detection, ONNX export for mobile).
**Date:** 2026-12-06. **Method:** forensic code read of every training/eval/export subsystem,
cross-referenced against published best practice (YOLO26 paper and Ultralytics recipe, SparK,
FCMAE/MAE, DINOv2/iBOT, GroupNorm/BatchRenorm re-examination of ImageNet pretraining, SAHI/WBF/NWD
for tiling and small-object fusion, PU-detection, Focal/EQLv2, temperature scaling, and Karpathy's
empirical ML-QA recipe). Every claim below cites the exact source line.

## 1. Status

**Fixed and merged** (before this document): PRs
[#26](https://github.com/TheDirepack/Construction_calculator/pull/26)–#30 — training defaults and
scratch control, class-gradient balance for rare symbols and easy background, confirmed audit
defects (wall-rotation direction in the SVG compositor, `variants.skew` masked label drop, SSL
bucket/batching corrections, locked-manifest handling).

**In flight at time of writing** (test hardening, not yet merged): pytest marker taxonomy
(`unit`, `torch_cpu`, `onnx`, `browser`, `gpu`, `real_data`, `slow`) with a no-PyTorch collection
gate, Phase 1 SSL suite, Phase 2 training suite, real ONNX export/parity suite, and a remote
RTX 2060 + real-collected-data acceptance harness. See §6.

---

## 2. Executive Summary

Your ML system in [`ml/symbol-detector`](../../ml/symbol-detector) is a **blueprint-only, scratch-initialized two-phase pipeline** targeting **Ultralytics YOLO26n-P2** (`yolo26n-p2.yaml`, stride-4 P2 head, NMS-free dual `one2many`/`one2one` head, DFL-free, `MuSGD`) on a single 6 GB RTX 2060 (`sm_75`), aiming to detect up to **180 fine-grained electrical catalog devices** (README says 173; [`electrical_device_catalog.json:4`](../../ml/symbol-detector/annotator/electrical_device_catalog.json#L4) has 180) on multi-megapixel construction PDFs for eventual mobile LiteRT/CoreML deployment.

### What the System Already Gets Right
Before detailing defects, several architectural choices align strongly with literature best practices:
- **Never wholesale-resizing plans:** Both training and inference operate on continuous-coordinate 512 px tiles with 192 px overlap, matching SAHI tiled-training best practices.
- **Explicit partial-label awareness:** Refusing to treat unverified real pages as exhaustive background and separating verified empty pages from positive-only pages directly addresses the Positive-Unlabeled (PU) false-negative trap.
- **Strict provenance discipline:** SHA-256 checks on source annotations/images, atomic checkpoint writes, verified bit-exact tensor transfer (`torch.equal`) in [`ssl_transfer.py`](../../ml/symbol-detector/blueprint_symbols/ssl_transfer.py), and refusing generic COCO/ImageNet leakage.
- **Native PDF multi-DPI clip rendering** ([`pdf_crop.py`](../../ml/symbol-detector/blueprint_symbols/pdf_crop.py)) avoiding 24 MP full-page decode bottlenecks during SSL.

### Bottom-Line Verdict
Despite strong engineering intent around provenance and data hygiene, **the training system currently has severe mathematical, geometric, statistical, and parity bugs across all four stages (SSL, Phase 2 training, data/compositing, and eval/export)** that actively degrade learned features, corrupt synthetic supervision, destabilize `one2one` head convergence, overfit checkpoint selection, and leave mobile export unbuilt. Below is the literature baseline followed by a forensic audit of every subsystem and a prioritized fix plan.

---

## 3. Reference Benchmark: How to Train This Class of Model (Online Literature & Best Practices)

| Dimension | Authoritative References & Industry Best Practices |
|---|---|
| **YOLO26n-P2 Architecture & Training Recipe** | Per the **YOLO26 paper (arXiv:2606.03748)** and **Ultralytics YOLO26 Training Recipe**: YOLO26 removes DFL (`reg_max=1`, repurposing `dfl` as an image-normalized L1 box-distance gain), trains NMS-free via `E2ELoss` combining `one2many` (`tal_topk=10`) and `one2one` (`tal_topk=7, tal_topk2=1`), uses **ProgLoss** (linearly shifting loss weight from `o2m=0.8 / o2o=0.2` early to `o2m=0.1 / o2o=0.9` at final epoch), **STAL** (small-target-aware assignment), and **MuSGD** (orthogonalized Muon updates on 2D/4D conv weights + SGD on BN/bias). Official scratch-like Objects365 pretraining runs 150 epochs at batch 128 (`lr0=0.01`, `dfl=6`, `wd=0.0005`, `momentum=0.937`). For edge deployment, YOLO26 natively targets **LiteRT (`w8a32`, `w8a16`, `INT8` PTQ)** thanks to DFL/NMS removal. |
| **CNN Self-Supervised Pretraining (SSL) for Object Detection** | Per **SparK (ICLR 2023)**, **ConvNeXt-V2 FCMAE (CVPR 2023)**, **MAE (CVPR 2022)**, and **DINOv2 / iBOT**: (1) Classic pixel-level denoising autoencoders overfit low-level textures/edges rather than discriminative semantics; (2) Standard dense convolutions on masked-block fills create **mask-boundary artifacts and BatchNorm distribution shift** (SparK solves this with hierarchical sparse convolutions); (3) **High-resolution skip connections (e.g., P2 stride-4) + unmasked pixels in the loss create a reconstruction shortcut** that starves deeper semantic layers (P4/P5); (4) MAE/FCMAE compute loss **only on masked patches** at high masking ratios (60–75%) with an asymmetric decoder, or pair MIM with self-distillation (iBOT/DINOv2) for discriminative symbol features; (5) Fine-tuning from generative SSL requires careful **warmup / head-first stabilization** and **BatchNorm recalibration** to avoid optimization shock. |
| **Non-Natural Domains & Small-Batch BatchNorm** | Per **He et al. (*Rethinking ImageNet Pre-training*, ICCV 2019)**, **Wu & He (*Group Normalization*, ECCV 2018)**, and **Ioffe (*Batch Renormalization*)**: Training detectors from scratch on non-natural domains (CAD/medical/satellite) works well with `2×–3×` schedules, **provided BatchNorm sees diverse, uncorrelated batches**. Gradient accumulation fixes optimizer step variance but **never fixes BatchNorm statistics**; correlated views inside a physical microbatch silently collapse effective BN batch size. |
| **Blueprint / P&ID / Floorplan Symbol Detection** | Per **SynthPID**, **FloorPlanCAD**, **SAHI**, **WBF (Solovyev et al.)**, and **Wang et al. (*Normalized Wasserstein Distance / NWD*)**: (1) Naive isolated symbol pasting fails due to **structural/topological domain gap** (real symbols touch walls, intersect wire arcs/callouts, match local stroke weights, and respect drafting orientation/text readability); (2) **Train-inference tiling parity** (exact DPI, overlap, padding, blank filtering, and fusion) is critical; (3) For **10–16 px symbols**, a 2–3 px shift drops IoU below `0.50` (smaller than one stride-4 P2 cell), so single-IoU=0.50 evaluation is brittle—supplement with mAP@50:95, IoU=0.3/center-distance or NWD, and size-band metrics; (4) **180 fine-grained long-tail classes on a nano (`width=0.25`) model** is a classic capacity bottleneck—literature favors **coarse/family detection + lightweight crop classifier / legend-matching metric head** or decoupled two-stage head retraining + class-balanced sampling. |
| **Partial-Label / PU Detection & Calibration** | Per **PU object detection (Co-mining / BG-masking)**, **Focal Loss (Lin et al.)**, **EQLv2 (Tan et al.)**, and **Guo et al. (*On Calibration of Modern Neural Networks*)**: Masking unlabeled classes is essential, but **hard-negative reweighting must normalize across batch/head/class scales** and vanish on easy negatives (like Focal/ASL) rather than imposing a fixed floor across all `C` classes. Post-hoc calibration should use **low-DoF temperature scaling** or regularized per-class thresholds on a **truly independent (cross-document) validation set**—fitting `C` unconstrained thresholds on a tiny val set guarantees severe overfitting. |
| **ML Training System Testing** | Per **Karpathy's neural-net recipe & ML QA standards**: Automated suites must go beyond schema unit tests to include **overfit-one-batch convergence tests**, **end-to-end gradient-mask checks**, **train/eval/export numerical parity tests on real inputs and dynamic batches**, and **quantization regression checks**. |

---

## 4. Subsystem Audit (Codebase vs. Best Practices)

### A. Phase 1: Blueprint-Only SSL Pretraining & Backbone Transfer

**Primary files:** [`ssl_pretrain.py`](../../ml/symbol-detector/blueprint_symbols/ssl_pretrain.py), [`ssl_augmentation.py`](../../ml/symbol-detector/blueprint_symbols/ssl_augmentation.py), [`ssl_transfer.py`](../../ml/symbol-detector/blueprint_symbols/ssl_transfer.py), [`scripts_pretrain_ssl.py`](../../ml/symbol-detector/scripts_pretrain_ssl.py), [`pdf_crop.py`](../../ml/symbol-detector/blueprint_symbols/pdf_crop.py), [`page_hash_cache.py`](../../ml/symbol-detector/blueprint_symbols/page_hash_cache.py), [`remote/run_pretrain_v3.sh`](../../ml/symbol-detector/remote/run_pretrain_v3.sh).

#### Architectural & Objective Pitfalls (vs. SparK / FCMAE / Document SSL)
1. **P2 Skip-Connection Shortcut & Full-Image Identity Loss ([`ssl_pretrain.py:1065-1076`](../../ml/symbol-detector/blueprint_symbols/ssl_pretrain.py#L1065-L1076), [`1127-1150`](../../ml/symbol-detector/blueprint_symbols/ssl_pretrain.py#L1127-L1150)):**
   - `Yolo26P2SSLModel` sums all 4 neck taps `[P2, P3, P4, P5]` at P2 (`128×128`) resolution into a shallow conv decoder (`fuse -> up1 -> up2`).
   - `BlueprintSSLLoss` computes L1 loss over **all pixels** (`1.0` unmasked, `3.5` masked), ~18.3% of samples are pure identity passes (`deg == clean`, `mask == 0`), and MIM uses small patches (`8 px`, `16 px` half the time) at low ratio (`15–55%`).
   - **Consequence:** Shallow stride-4 layers (`0..2, 18..19`) can trivially satisfy pixel restoration via local interpolation, starving deep semantic layers (`C3k2`/`SPPF`/`C2PSA` at P4/P5) of gradient—the exact failure mode MAE/FCMAE/SparK avoid by removing low-level unmasked skips and supervising masked patches only.
2. **Dense Conv2d on Paper-Filled MIM Blocks ([`ssl_pretrain.py:422-463`](../../ml/symbol-detector/blueprint_symbols/ssl_pretrain.py#L422-L463)):**
   - Filling rectangular blocks (`8..64 px`) with `paper_median + N(0, 4)` and running dense convolutions creates sharp synthetic block-edge cues and shifts BN statistics—precisely why **SparK** introduced sparse convolutions for CNN MIM. Worse, original blueprint symbols (unlike newly inserted synthetic ones) are unprotected and can be 100% erased inside a `64×64` block, producing unsolvable hallucination targets.
3. **`BlueprintSSLLoss` Mathematical Flaws ([`ssl_pretrain.py:1127-1150`](../../ml/symbol-detector/blueprint_symbols/ssl_pretrain.py#L1127-L1150)):**
   - **Ultra-sparse ink explosion:** A nearly blank crop with 1–5 stray pixels `< 0.80` assigns `2/3` of the entire crop's L1 loss to those few pixels (~500,000× paper-pixel gradient).
   - **Hardcoded `lum < 0.80` (`204/255`):** Misses faint cyan/gray CAD strokes while misclassifying **entire sheets of paper as "ink"** when `mutate_linework` tints paper down to ~170 ([`ssl_augmentation.py:224-228`](../../ml/symbol-detector/blueprint_symbols/ssl_augmentation.py#L224-L228)).
   - **Per-sample normalization cancels `mask_weight` across samples:** Clean (`mask=0`) and 55%-masked samples contribute equal L1 weight `1.0` to the batch average.
   - **Sobel `edge_l1` (`:1148`) is unweighted and unmasked:** Averages uniformly over all 512×512 pixels (~95% flat paper).
4. **Correlated 4-View Bursts Corrupt BatchNorm ([`scripts_pretrain_ssl.py:937-942`](../../ml/symbol-detector/scripts_pretrain_ssl.py#L937-L942), [`ssl_pretrain.py:674-704`](../../ml/symbol-detector/blueprint_symbols/ssl_pretrain.py#L674-L704)):**
   - `train_loader` uses `shuffle=False` (despite a false comment at [`scripts_pretrain_ssl.py:1029`](../../ml/symbol-detector/scripts_pretrain_ssl.py#L1029) saying it shuffles), feeding 4 consecutive views of the exact same crop (`crop_reuse_views=4`).
   - At `SSL_BATCH=14`, each BN pass sees only **3.5–4 distinct source crops**. At CLI default `microbatch=2`, **every BN forward pass sees 2 views of 1 single crop**, AND `num_workers=2` splits every 4-view burst across Worker 0 (`[0,1]`) and Worker 1 (`[2,3]`), defeating worker-local caching.
5. **Contaminated Clean Targets & Policy Contradictions ([`ssl_pretrain.py:184-210`](../../ml/symbol-detector/blueprint_symbols/ssl_pretrain.py#L184-L210), [`890-929`](../../ml/symbol-detector/blueprint_symbols/ssl_pretrain.py#L890-L929)):**
   - `apply_geometric_variability` applies **50% hflip + 50% vflip** *before* symbol insertion—mirroring real blueprint text (`S3`, `GFI`, `WP`, exit arrows) on 75% of non-clean views (directly contradicting Phase 2's strict `mirror: false` rule) and mixing mirrored real text with unmirrored synthetic symbols on the same crop.
   - `mutate_linework` (broken scan dropouts, `np.roll` wraparound ghosting, dark paper ramps), `symbol_chaos` (`dry_pen`, `misregistration`, `low_dpi`, `ink_fade`, `blur`), and double bilinear warps (`apply_geometric_variability` + `warp_whole_page`) are all baked into the **clean reconstruction target**, teaching the encoder to reconstruct scan damage rather than clean linework.

#### Concrete SSL Bugs
- **SQLite `fork()` corruption hazard ([`page_hash_cache.py:31-50`](../../ml/symbol-detector/blueprint_symbols/page_hash_cache.py#L31-L50), [`ssl_pretrain.py:599-601, 750`](../../ml/symbol-detector/blueprint_symbols/ssl_pretrain.py#L599-L601)):** Opens a live `sqlite3.Connection` in `BlueprintSSLDataset.__init__` before Linux `fork()`; `__getstate__`/`__setstate__` never run under `fork`, so all workers share one raw SQLite file descriptor (errors silently swallowed at `:750`). Also leaks unclosed `pymupdf.open(pdf)` handles in `register_evaluation` (`:86`), and `val_ds` pollutes the global SQLite cache with `role='train'`.
- **Leakage & broken group exclusion ([`scripts_pretrain_ssl.py:153-156, 175-190, 432-443, 534-541`](../../ml/symbol-detector/scripts_pretrain_ssl.py#L153-L156)):**
  - Never excludes Phase-2's `real_holdout` pages (1-in-4 held-out pages of training PDFs) from SSL `real_pdf_pages`.
  - `locked_eval_groups` sanitizes filenames with `re.sub(...).lower()`, which does not match `label_schema.source_group()` (`"set:..."` / `"file_1_blueprints_..."`) at `:183`.
  - `load_extra_glyphs` (`:534-541`) extracts verified crops from all `label_store.training_pages`, leaking SSL val-monitor PDFs into SSL train.
- **Unnormalized bucket weights silently dilute real PDFs ([`scripts_pretrain_ssl.py:281-386, 477-480`](../../ml/symbol-detector/scripts_pretrain_ssl.py#L281-L386)):** Train weights sum to `1.85`, diluting `real_pdf_pages` from intended `62%` down to **`33.5%`**. Val weights sum to `1.61` with 0% FloorPlanCAD/ArchCAD/walls-only and `2.3×` train's CubiCasa share (`18.6%` vs `8.1%`).
- **`NaN`/`Inf` val loss silently crowns `train_loss` as `*BEST*` ([`scripts_pretrain_ssl.py:1077-1080`](../../ml/symbol-detector/scripts_pretrain_ssl.py#L1077-L1080)).**
- **LR schedule & logging bugs ([`scripts_pretrain_ssl.py:961-969, 1054, 1090`](../../ml/symbol-detector/scripts_pretrain_ssl.py#L961-L969)):** Epoch-only warmup jumps immediately to `lr/3` on step 1, duplicates peak `1.0` on epochs 3 and 4, and logs `lr` *after* `scheduler.step()` (off by +1 epoch in `metrics.jsonl`).
- **Broken scripts & caches:**
  - [`remote/run_pretrain_v2.sh:36-38`](../../ml/symbol-detector/remote/run_pretrain_v2.sh#L36-L38) crashes immediately (`8192 % 12 != 0`).
  - [`remote/run_pretrain_v3.sh:57-95`](../../ml/symbol-detector/remote/run_pretrain_v3.sh#L57-L95) runs `rm -rf "$LABELS"` and re-ingests data even when `SSL_RESUME=1`, risking fingerprint invalidation before resume.
  - `DataLoader` uses `persistent_workers=False` ([`scripts_pretrain_ssl.py:937-946`](../../ml/symbol-detector/scripts_pretrain_ssl.py#L937-L946)), wiping all worker caches every epoch; `vector_walls` passes `crop_rng` instead of `rng` ([`ssl_pretrain.py:819`](../../ml/symbol-detector/blueprint_symbols/ssl_pretrain.py#L819)), redrawing the exact same wall pixels 4× per burst; `PdfCropSampler._crops` has ~0% hit rate because `dpi_variant` varies across all 4 burst views.
  - Periodic `epoch_NNN_backbone.pt` checkpoints ([`scripts_pretrain_ssl.py:1107-1111`](../../ml/symbol-detector/scripts_pretrain_ssl.py#L1107-L1111)) lack `kind`/`architecture`/`detect_layer_index` (rejected by Phase-2 transfer) and are non-atomic.
  - `--resume` loads the full checkpoint directly onto CUDA ([`scripts_pretrain_ssl.py:978`](../../ml/symbol-detector/scripts_pretrain_ssl.py#L978)), risking OOM on a 6 GB GPU.
  - Non-PDF symbol sizing bug ([`ssl_augmentation.py:99-102`](../../ml/symbol-detector/blueprint_symbols/ssl_augmentation.py#L99-L102) / [`neca_svg_compositor.py:1162-1171`](../../ml/symbol-detector/blueprint_symbols/neca_svg_compositor.py#L1162-L1171)): shrinks NECA glyphs by `0.70×` (`8.4–56 px`) on 66.5% of data while procedural glyphs scale unbounded by stroke width.
  - `toner_bleed` `addWeighted` weights don't sum to 1 ([`scan_chaos.py:237-239`](../../ml/symbol-detector/blueprint_symbols/scan_chaos.py#L237-L239)), randomly darkening or clipping crops ±32%; `--optimizer SGD` puts weight decay on BN/biases ([`scripts_pretrain_ssl.py:819-821`](../../ml/symbol-detector/scripts_pretrain_ssl.py#L819-L821)).
- **Transfer & BN shock ([`ssl_transfer.py:202-228`](../../ml/symbol-detector/blueprint_symbols/ssl_transfer.py#L202-L228)):** Transfers **both backbone AND full PAN-FPN neck** (layers `0..28`) plus non-EMA corrupted-view BN running stats verbatim into Phase 2 without BN recalibration or head warmup. Note that in SSL-for-detection literature, transferring the neck from a pixel-reconstruction task can hurt compared to backbone-only transfer unless validated empirically against a scratch control (`PHASE2_FROM_SCRATCH=1`).

---

### B. Phase 2: Supervised YOLO26n-P2 Training & Custom Loss

**Primary files:** [`scripts_train_ultralytics.py`](../../ml/symbol-detector/scripts_train_ultralytics.py), [`partial_yolo.py`](../../ml/symbol-detector/blueprint_symbols/partial_yolo.py), [`partial_supervision.py`](../../ml/symbol-detector/blueprint_symbols/partial_supervision.py), [`remote/run_phase2_train.sh`](../../ml/symbol-detector/remote/run_phase2_train.sh).

#### Critical Loss, Optimizer & Schedule Flaws
1. **8–10× `one2one` vs. `one2many` Negative Gradient Imbalance ([`partial_yolo.py:95-204, 286-287`](../../ml/symbol-detector/blueprint_symbols/partial_yolo.py#L95-L204)):**
   - `E2ELoss(self, PartialDetectionLoss)` applies the exact same `PositiveAwareBCE` weights to `one2many` (`tal_topk=10`) and `one2one` (`tal_topk=7, tal_topk2=1`).
   - Ultralytics' `v8DetectionLoss` divides total BCE sum by `max(target_scores.sum(), 1)`. Because `one2one` assigns strictly 1 positive anchor per GT while `one2many` assigns up to 10, `target_scores.sum()` is **~8–10× smaller on `one2one`**—amplifying every background/hard-negative gradient **~8–10× more strongly on the deployed `one2one` inference head**! As ProgLoss shifts weight from `o2m` (0.8→0.1) to `o2o` (0.2→0.9), negative pressure surges and drives the deployed head toward recall collapse.
2. **Severe 0-Positive Microbatch Gradient Spikes ([`partial_yolo.py:170, 202-203`](../../ml/symbol-detector/blueprint_symbols/partial_yolo.py#L170)):**
   - `PositiveAwareBCE` never normalizes by batch composition, `weights.sum()`, or `C`. Because Phase 2 exports dense empty-tile counts (`64` tiles/page × up to `150` blank pages + `85%` empty tiles on `real_complete` pages), physical batches of 12 frequently contain 0–2 positives (`target_scores.sum() ≈ 1`).
   - Identical blank tiles produce **10×–100× larger gradients** in a 0-positive microbatch than in a 20-positive microbatch, dominating accumulated gradients (`accumulate=5`) and saturating `clip_grad_norm_(10.0)`.
3. **Broken Per-Tile Hard-Negative Cap & Unconditional Top-$k$ Floor at $C \approx 180$ ([`partial_yolo.py:35-49, 187-203`](../../ml/symbol-detector/blueprint_symbols/partial_yolo.py#L35-L49)):**
   - `hard_negative_mask` selects top-32 anchors **per `(tile, class)`** (`32 × 180 = 5,760` entries/tile) with **zero confidence/logit floor**. Even cold classes ($p \approx 0$) still get 32 entries at floor weight `1 + role_w` (`11×` on `real_blank`), unlike Focal Loss which decays to 0 as $p \to 0$.
   - `hard_neg_tile_cap = 2.0` (`:197-199`) averages modulation over **all** `32 × C` entries of the tile. At $C=180$, if 3 classes suffer catastrophic FPs ($p=1.0 \Rightarrow M=9.0$) while 177 are cold ($M=1.0$), the mean modulation is $(27+177)/180 = 1.13 < 2.0$, so **`scale = 1.0` and the cap never triggers**—hitting those hot anchors with **`1 + 10 × 9 = 91×` weight** while rare classes face relentless `11×` logit collapse.
4. **Unconfigured `warmup_bias_lr = 0.1` Bomb ([`scripts_train_ultralytics.py:51-83, 240, 390-394`](../../ml/symbol-detector/scripts_train_ultralytics.py#L51-L83)):**
   - Explicit `optimizer='MuSGD'` (or `AdamW`) bypasses Ultralytics' `auto` override, leaving `warmup_bias_lr` at Ultralytics' default **`0.1`**—**33.3× larger than `lr0=0.003`** (and **125× larger** if using `AdamW` at `0.0008`)! During the 3-epoch warmup (when `accumulate` also starts at `1`), `Detect` classification biases take massive early updates under amplified negative BCE, immediately wrecking `Detect.bias_init()`.
5. **`epochs=300` "Cap" Starves Both Cosine LR Annealing and YOLO26 ProgLoss ([`remote/run_phase2_train.sh:43-48`](../../ml/symbol-detector/remote/run_phase2_train.sh#L43-L48), [`scripts_train_ultralytics.py:56, 69`](../../ml/symbol-detector/scripts_train_ultralytics.py#L56)):**
   - Both `cos_lr=True` and `E2ELoss.decay()` scale strictly with `epochs=300`. If `real_patience=12` (60 epochs) halts training around epoch 60–90, LR is still at **79–90% of peak `lr0`** and ProgLoss still gives the deployed `one2one` head only **0.34–0.41** weight (`o2m` still dominates at `0.59–0.66`).
6. **Online `scale=0.2, translate=0.05` Injects Dark Gray `(114,114,114)` Borders & Unmasked Clipped-Symbol Hard Negatives ([`remote/run_phase2_train.sh:72, 290`](../../ml/symbol-detector/remote/run_phase2_train.sh#L72)):**
   - Ultralytics `RandomPerspective` fills exposed white blueprint borders with dark mid-gray `(114,114,114)` bars.
   - When zoom/shift clips a labeled symbol below `box_candidates`'s `area_thr=0.10`, Ultralytics drops the label box **without painting out the remaining ink**, turning real clipped symbols on complete tiles into **hard-negative false-negative penalties** (subverting the exporter's `coverage >= 0.98` + `mask_ignored()` invariant).
7. **No Head-Only Warmup Before Full `MuSGD` Unfreezing ([`scripts_train_ultralytics.py:51-83`](../../ml/symbol-detector/scripts_train_ultralytics.py#L51-L83)):**
   - The SSL backbone+neck are unfrozen from step 0 with a randomly initialized 180-class `Detect` head under `MuSGD` (whose Newton-Schulz updates are gradient-norm-invariant), risking early feature destruction (classic LP-FT / MIM transfer shock).
8. **Callback & Checkpoint Lifecycle Bugs:**
   - **`best.pt` vs. `best_real.pt` broken contract ([`scripts_train_ultralytics.py:154-201`](../../ml/symbol-detector/scripts_train_ultralytics.py#L154-L201), [`real_page_eval.py:1265-1289`](../../ml/symbol-detector/blueprint_symbols/real_page_eval.py#L1265-L1289)):** `best.pt` is copied from `last.pt` (missing `real_eval`, so exporting it fails promotion); if *no* epoch ever becomes eligible, `save_model` never activates the `best_tile_map.pt` redirect, silently leaving Ultralytics' tile-mAP checkpoint on disk as `weights/best.pt`.
   - **Missing `done` guard in `build_real_eval_callback` ([`real_page_eval.py:1211-1264`](../../ml/symbol-detector/blueprint_symbols/real_page_eval.py#L1211-L1264)):** Ultralytics' `final_eval()` increments `trainer.epoch += 1` and re-fires `on_fit_epoch_end`, causing a duplicate full-page eval and bogus `epoch: 301` log entry.
   - **Unusable `train/cls_loss` vs. `val/cls_loss` comparison:** Validation sets `sample_role=None` (plain unweighted BCE) while training uses `3×–91×` weighted BCE ([`partial_yolo.py:290-301`](../../ml/symbol-detector/blueprint_symbols/partial_yolo.py#L290-L301)).
   - **Tight `ultralytics==8.4.216` & pickle coupling:** `model.__class__ = PartialDetectionModel` ([`partial_supervision.py:182`](../../ml/symbol-detector/blueprint_symbols/partial_supervision.py#L182)) prevents unpickling any `.pt` without `blueprint_symbols` on `PYTHONPATH`. Also `remote/run_phase2_train.sh:157, 241` reuses cached `composited_neca` / `prepared` without checking if data-prep env vars changed.
   - **Legacy/dead modules still wired or confusingly exposed:** `models.py`, `training.py`, `scripts_train_detector.py` (never calls `set_epoch`), `precision_training.py`, `precision_dataset.py`, `scripts_train_refiner.py` (incompatible save format with `scripts_export_models.py`), `remote/run_pipeline.sh` (trains with `distance_gain=1.5`, `lr0=0.01`, no partial loss), and `scripts_generate_phase2_wall_only.py` (still hooked into `run_phase2_train.sh:191-203` even though 100% of its legacy 6-class boxes map to `__unmapped__` and get painted out!).

---

### C. Data Preparation, 180-Class Taxonomy, Splitting & Synthetic Compositing

**Primary files:** [`neca_svg_compositor.py`](../../ml/symbol-detector/blueprint_symbols/neca_svg_compositor.py), [`placement_policy.py`](../../ml/symbol-detector/blueprint_symbols/placement_policy.py), [`scripts_export_yolo_tiles.py`](../../ml/symbol-detector/scripts_export_yolo_tiles.py), [`dataset_manifest.py`](../../ml/symbol-detector/blueprint_symbols/dataset_manifest.py), [`variants.py`](../../ml/symbol-detector/blueprint_symbols/variants.py), [`scripts_composite_neca_svg.py`](../../ml/symbol-detector/scripts_composite_neca_svg.py), [`scripts_phase2_readiness.py`](../../ml/symbol-detector/scripts_phase2_readiness.py).

#### Severe Synthetic Geometry, Orientation & Domain-Gap Bugs
1. **Every Vertical-Wall Composite Symbol Is Rotated 180° Backwards INTO the Wall ([`neca_svg_compositor.py:603-618`](../../ml/symbol-detector/blueprint_symbols/neca_svg_compositor.py#L603-L618) vs. [`wall_alignment.py:26-32`](../../ml/symbol-detector/blueprint_symbols/wall_alignment.py#L26-L32)):**
   - `wall_rotation_degrees(nx, ny)` uses OpenCV's counter-clockwise convention (`90°` CCW, `270°` CCW = 90° CW), matching `_resize_and_rotate_alpha`'s `else:` branch (`cv2.getRotationMatrix2D`, CCW).
   - **Bug:** The fast-path `if/elif` maps `angle == 90` → `cv2.ROTATE_90_CLOCKWISE` and `angle == 270` → `cv2.ROTATE_90_COUNTERCLOCKWISE`—the exact opposite sign! Roughly **50% of all wall-mounted synthetic training symbols** (every vertical wall) point backwards into the wall with their attachment base facing open space.
2. **`placement_policy.py` Is Broken for 106/180 Catalog Devices ([`placement_policy.py:27-53`](../../ml/symbol-detector/blueprint_symbols/placement_policy.py#L27-L53)):**
   - Still matches legacy v7 names (`light_fixture`, `2x4`, `pull_station`, `occupancy_sensor`, `thermostat`) instead of catalog names (`luminaire.troffer_2x4_emergency`, `fire_alarm_device.manual_pull_station`, `sensor.occupancy_sensor_ceiling`).
   - Result: **106 of 180 devices** fall through to `p_wall = 0.60`, and **16 ceiling/floor/troffer/pendant devices** are actively wall-mounted at **60%–88.2%** (`receptacle.ceiling_mounted`: 88.2%, `data_outlet.data_floor`: 88.2%, `luminaire.recessed_downlight` / `troffer_1x4` / `pendant` / `high_bay`: 60.0%).
3. **Contradictory Orientation Bugs: Upside-Down Text in Compositor + Dead 180° Rotation in Exporter:**
   - `composite_neca_page()` ([`neca_svg_compositor.py:1215, 1249`](../../ml/symbol-detector/blueprint_symbols/neca_svg_compositor.py#L1215)) never calls `label_schema.allowed_rotations()`, rotating 130 text-bearing devices (`S3`, `GFCI`, `WP`, `EXIT`, etc.) **upside down (180°)** on 25% of free-space and all bottom-horizontal wall placements.
   - Conversely, `train_variant()` ([`scripts_export_yolo_tiles.py:187-190`](../../ml/symbol-detector/scripts_export_yolo_tiles.py#L187-L190)) initializes `allowed = set(allowed_rotations(None)) = {0, 90, 270}` before intersecting with each target's allowed set, making `180°` **mathematically unreachable** for all 50 graphic symbols explicitly whitelisted for 180° in the catalog!
4. **Spurious Scan-Artifact Confound on Empty/Blank Tiles ([`scripts_export_yolo_tiles.py:419-425`](../../ml/symbol-detector/scripts_export_yolo_tiles.py#L419-L425)):**
   - With `train_variants = 3`, `v0=clean`, `v1=vector_random`, `v2=scan_random`. Because `is_blank` caps at `2` variants and `verified_source` is `False` for `real_complete` empty tiles AND `walls_only` composites (missing `wall_only_background_verified`), **all blank tiles and `real_complete`/`walls_only` empty tiles NEVER receive `v2=scan_random`** (bilevel/noise/speckle). This teaches a spurious correlation: *"scanned/noisy tile ⇒ positive symbol present!"*—directly encouraging false positives on scanned real blanks.
   - Furthermore, `walls_only` composites drop to `train_negative_fraction=0.12` instead of `0.65` because [`dataset_backgrounds.py:61-74`](../../ml/symbol-detector/blueprint_symbols/dataset_backgrounds.py#L61-L74) never sets `wall_only_background_verified=True`.
5. **180-Class Capacity & Data-Sparsity Bottleneck on a Nano Model:**
   - `YOLO26n-P2` (`width=0.25`) predicts `21,760 × 180 × 2 = 7.83M` logits/tile across classes that often differ only by 4–6 px subscripts (`S`, `S3`, `S4`, `SD`, `SK`, `SLV`) or emergency fill.
   - Because `synthetic_catalog_symbols` covers all 180 devices and `NecaSymbolBank.sample()` draws uniformly `1/180`, `nc=180` is forced every run; across 300 default composites × 24 glyphs = 7,200 placements, each class gets only **~40 placements total**, and ~89 tail classes have **100% OpenCV-synthesized `CadCanvas` drawings** with zero real-world validation.
   - `RasterTileDataset` computes inverse-sqrt class weights (`n**-0.5`), but only applies them *within* a single page ([`raster_training.py:134-177`](../../ml/symbol-detector/blueprint_symbols/raster_training.py#L134-L177)), failing to balance rare classes confined to few pages.
6. **Phase-2 Compositor Leaves Realism Modules Disabled & Isolates Symbols:**
   - [`scripts_composite_neca_svg.py:418-430`](../../ml/symbol-detector/scripts_composite_neca_svg.py#L418-L430) leaves `match_local_ink=False`, `symbol_chaos_probability=0.0`, and `placement_chaos=0.0` (so `ink_style`, `symbol_chaos`, `page_chaos`, and `scan_chaos` are unused in Phase 2).
   - Zero stroke-width normalization (`render_height=128` scaled linearly across `20..140 px`), 2–9 px wall standoff gap ([`wall_alignment.py:163-173`](../../ml/symbol-detector/blueprint_symbols/wall_alignment.py#L163-L173)), and strict `max_clutter_ink=0.08` forbid realistic wall contact, circuit-wire intersections, callout text overlap, and ganged switches.
7. **Unmasked Label Drop in `skew()` ([`variants.py:72-92`](../../ml/symbol-detector/blueprint_symbols/variants.py#L72-L92)):**
   - Drops edge boxes pushed `< 90%` visible **without masking their remaining ink**, turning up to 89%-visible real symbols into labeled-background hard negatives (`7×–10×` weight). Also omits bounding-box expansion on rotated elongated luminaires.

#### Splitting, Leakage & Gate Bugs
- **`--locked-manifest` is silently ignored ([`dataset_manifest.py:276-280, 434-482`](../../ml/symbol-detector/blueprint_symbols/dataset_manifest.py#L276-L280)):** Whenever `evaluation_files` is non-empty, `_evaluation_folder_split` ignores `locked_manifest` entirely; adding 1 evaluation PDF reshuffles existing projects between `val` and `test` (`0::2`/`1::2`) and shifts alphabetical `class_ids`.
- **Single-evaluation-project crash ([`dataset_manifest.py:458-460, 413`](../../ml/symbol-detector/blueprint_symbols/dataset_manifest.py#L458-L460)):** Duplicating `eval_groups[0]` into both `val` and `test` unconditionally crashes `validate_manifest_sources`, tile export, verification, and preflight.
- **Phase-2 background leakage ([`scripts_composite_neca_svg.py:73-114, 135-225`](../../ml/symbol-detector/scripts_composite_neca_svg.py#L73-L114)):** `render_training_backgrounds` never calls `PageHashCache.register_evaluation()` (only SSL does), and `verified_blank_training_backgrounds` never deduplicates against `evaluation` or `holdout` (and once composited, `verified_no_symbols=False` bypasses manifest `PageFingerprints`).
- **Cross-machine silent disable of `SourceExclusions` hash checks ([`scripts_extract_legend_symbols.py:82-88, 148-151`](../../ml/symbol-detector/scripts_extract_legend_symbols.py#L82-L88)):** Skips hash exclusion whenever `crop["source_root"]` doesn't exist on the remote host.
- **Fake `source_group_verified=True` & per-file grouping ([`class_maps/page_roles.json:158-166`](../../ml/symbol-detector/class_maps/page_roles.json#L158-L166), [`label_schema.py:628-630`](../../ml/symbol-detector/blueprint_symbols/label_schema.py#L628-L630)):** Flat `1_blueprints/*.pdf` gets per-file IDs unconditionally stamped `source_group_verified=True`, nullifying the verified-grouping gate if multi-file revisions or sibling discipline PDFs exist for the same building.
- **Broken `scripts_phase2_readiness.py` CLI (`--annotations`) ([`scripts_phase2_readiness.py:16, 42-43, 69-83`](../../ml/symbol-detector/scripts_phase2_readiness.py#L16)):** Defaults `families` to legacy 6-class `SAMPLING_GROUPS`, failing 100% of modern 15-family human-verified pages.
- **Val/Test tile distortion & inflated tile mAP ([`scripts_export_yolo_tiles.py:466, 469-476`](../../ml/symbol-detector/scripts_export_yolo_tiles.py#L466)):** `val`/`test` tiles run `mask_ignored()` (painting flat paper cutouts over edge-clipped/unmapped symbols) AND randomly drop **75%** of nonblank empty tiles and **98%** of blank tiles despite line 451's "Full-coverage / No random sampling" comment.
- **dHash false duplicate collapse ([`label_schema.py:558-597`](../../ml/symbol-detector/blueprint_symbols/label_schema.py#L558-L597)):** `SAME_PAGE_MAX_BITS = 64` collapses distinct sparse blank sheets (each setting `< 32` bits) as false duplicates, and lexicographic sort (`dataset_manifest.py:92`) drops shared blank sheets from `evaluation` rather than `train`.

---

### D. Evaluation, Checkpoint Selection, Full-Page Inference, Export & Mobile Parity

**Primary files:** [`real_page_eval.py`](../../ml/symbol-detector/blueprint_symbols/real_page_eval.py), [`page_detector.py`](../../ml/symbol-detector/blueprint_symbols/page_detector.py), [`scripts_export_onnx_detector.py`](../../ml/symbol-detector/scripts_export_onnx_detector.py), [`scripts_export_models.py`](../../ml/symbol-detector/scripts_export_models.py), [`remote/pull_best_model.sh`](../../ml/symbol-detector/remote/pull_best_model.sh), [`feature/drawings/.../recognition/`](feature/drawings/src/main/kotlin/com/thedirepack/constructioncalc/feature/drawings/recognition/SymbolDetector.kt).

#### Critical Evaluation & Selection Defects
1. **Per-Class Cutoff Selection vs. Global-Only Deployment Disconnect ([`real_page_eval.py:768-797, 971-986`](../../ml/symbol-detector/blueprint_symbols/real_page_eval.py#L768-L797), [`page_detector.py:126-160, 872-1066`](../../ml/symbol-detector/blueprint_symbols/page_detector.py#L126-L160), [`annotator/web_ui.js:3920-3940`](../../ml/symbol-detector/annotator/web_ui.js#L3920-L3940)):**
   - `checkpoint_selection_score` promotes `best_real.pt` using `per_class_cutoffs`, which fits up to `C` independent thresholds directly to `selection` blank-page maxima (`class_max + 0.05`), guaranteeing `0` blank FPs on `selection` by silently **disabling noisy classes (`cutoff > 1.0`)** while dropping unseen classes down to `base=0.15`—with **zero penalty for `disabled_classes` or `macro_recall`**.
   - **Yet deployment (`LocalPageDetector`, `annotator/web.py`, `web_ui.js`, `pull_best_model.sh`) NEVER reads or applies `recommended_class_confidence`!** It uses only the single scalar `recommended_confidence`, and `web_ui.js` snaps even that scalar to a coarse `<select>` dropdown (`0.25, 0.35, ..., 0.95`), potentially snapping **below** `blank_max_conf + margin`.
2. **`F0.25` Weights Precision 16:1 Over Recall (Comment Erroneously Says 4:1) ([`real_page_eval.py:47, 50, 599-612`](../../ml/symbol-detector/blueprint_symbols/real_page_eval.py#L47)):**
   - With `FP_SCORE_BETA = 0.25`, $\beta^2 = 0.0625$ weights precision **$16\times$** recall in $F_\beta$. Combined with `DEFAULT_MIN_RECALL = 0.05`, a collapsed model finding **6% of symbols at 100% precision** (`F0.25 = 0.5204`) **beats** a model finding **90% of symbols at 50% precision** (`F0.25 = 0.5134`).
3. **Within-Drawing Leakage in `selection` & `test` ([`label_store.py:415-433`](../../ml/symbol-detector/annotator/label_store.py#L415-L433), [`real_page_eval.py:10-17, 167-180`](../../ml/symbol-detector/blueprint_symbols/real_page_eval.py#L10-L17)):**
   - Both `selection` (which picks `best_real.pt`, early stopping, and cutoffs) and `test` are 1-in-4 held-out pages from **the exact same training PDFs** whose sibling 3-in-4 pages and extracted symbol/legend crops trained the model. Only `cross_document` (`1_blueprints/evaluation`) is building-disjoint—and it is never used for selection and pools `val` + `test` together (`:161-165`).
   - Additionally, `real_page_eval` Clopper-Pearson/Poisson 95% CIs (`:514-530`) assume i.i.d. symbols/pages, yielding anti-conservative intervals when documents are few.
4. **Hardcoded `match_iou = 0.50` & Missing Standard Metrics ([`real_page_eval.py:327, 567`](../../ml/symbol-detector/blueprint_symbols/real_page_eval.py#L327)):**
   - For a `10–16 px` symbol, a `2–3 px` shift (<1 P2 stride-4 grid cell) drops IoU below `0.50`, recording simultaneous FP + FN. Meanwhile `real_page_eval.py` reports **no mAP@50, no mAP@50:95, no PR-AUC, no size-band recall, and no center-error/NWD**.
   - Offline evaluators have live bugs: [`scripts_score_full_pages.py:51-52`](../../ml/symbol-detector/scripts_score_full_pages.py#L51-L52) and [`scripts_predict_full_pages.py:35-36`](../../ml/symbol-detector/scripts_predict_full_pages.py#L35-L36) crash on `verified_no_symbols=True` pages (`exhaustive_families: []`); [`detection_eval.py:31, 82, 100`](../../ml/symbol-detector/blueprint_symbols/detection_eval.py#L31) hardcodes `* 512` and always reports `precision = 1.0` for `size:*` bands.
5. **Toothless Promotion Gate ([`scripts_export_onnx_detector.py:146-158`](../../ml/symbol-detector/scripts_export_onnx_detector.py#L146-L158)):**
   - `validate_promotion_metadata` checks only `evaluated is True` and `truth_symbols > 0` on `test` and `cross_document` (ignoring `margin_ok`, recall, precision, and blank FPs). A model with 0% recall and 500 blank FPs on unseen drawings still promotes to `work/models/latest`.

#### Inference, Fusion & Export / Mobile Parity Bugs
- **Eval vs. Deployment Fusion Non-Equivalence ([`real_page_eval.py:816-819`](../../ml/symbol-detector/blueprint_symbols/real_page_eval.py#L816-L819) vs. [`page_detector.py:872-902`](../../ml/symbol-detector/blueprint_symbols/page_detector.py#L872-L902)):** Eval merges once at `0.10` (`max_raw=4000`, `allowed_classes=None`, all tiles) then thresholds post-merge; deployment merges directly at `threshold` (`mapped_only=True`, no `max_raw`, skipping blank tiles). Sub-threshold boxes shift WBF centroids and trigger premature cross-class suppression.
- **Fusion Bugs in [`page_detector.py`](../../ml/symbol-detector/blueprint_symbols/page_detector.py):**
  - `cross_thr = min(cross_class_iou, dedup_iou)` (`:575`) makes default `cross_class_iou=0.60` dead (always `0.45`), suppressing distinct adjacent/ganged devices.
  - Stage-2 same-class absorption (`:583-592`) updates `_tiles` without recomputing `min_tile_confidence`, `mean_confidence`, `wbf_confidence`, or `bbox_xyxy`, breaking `unstable_score` (`:638`).
  - `decode_onnx_tile_outputs` end-to-end branch (`:217-226`) lacks `isfinite` checks (`NaN` passes `score < confidence` and crashes `int(round(cls_raw))`).
  - Offline prelabeling (`scripts_model_prelabel.py`, `scripts_predict_full_pages.py`) uses `scales=(0.75, 1.0, 1.5)`, `overlap=160` (dropping symbols >117 px via `touches_inner_edge` at scale 0.75!), `conf=0.20`, and legacy `consolidate_predictions` instead of `merge_tile_detections` at `scale=1.0, overlap=192`.
- **ONNX Export Flaws & Missing Mobile Export:**
  - [`scripts_export_onnx_detector.py:218, 224-234`](../../ml/symbol-detector/scripts_export_onnx_detector.py#L218): Exports dynamic batch axis via legacy TorchScript (`dynamo=False`) with dummy `batch=1` and **never verifies `batch > 1`**; runs parity on a blank synthetic gradient unless `--verify-image` is passed (omitted in `pull_best_model.sh`), and compares `(1, 300, 6)` raw outputs elementwise (fragile to `TopK` rank-swaps); `onnx`/`onnxruntime` are missing from all `requirements*.txt` and CI workflows.
  - **No LiteRT / CoreML / Quantization Export for YOLO26n-P2:** [`scripts_export_models.py:13-52`](../../ml/symbol-detector/scripts_export_models.py#L13-L52) only exports the unused prototype `SymbolDetector`/`AnchorRefiner` (FP32 only, checks LiteRT parity on `torch.zeros`, zero parity check for CoreML).
  - **Android Recognition Scaffolding Has 5 Parity Bugs** ([`SymbolDetector.kt`](feature/drawings/src/main/kotlin/com/thedirepack/constructioncalc/feature/drawings/recognition/SymbolDetector.kt), [`Tiling.kt`](feature/drawings/src/main/kotlin/com/thedirepack/constructioncalc/feature/drawings/recognition/Tiling.kt), [`SymbolRecognizer.kt`](feature/drawings/src/main/kotlin/com/thedirepack/constructioncalc/feature/drawings/recognition/SymbolRecognizer.kt)): currently `NotInstalledDetector` (no bundled model/runtime), and its tiler/merger mismatches Python on DPI (**200 unclamped** vs. **150 clamped at 30M px**), overlap (`160` vs. `192`), missing `touches_inner_edge` drop, box-union NMS instead of WBF, and a blank-tile filter (`inkFraction < 0.002` at `lum < 160, stride=2`) that **silently drops tiles containing a lone 24×24 receptacle or pale gray/blue linework**.

---

### E. Testing & Verification Suite Audit

Across **81 test files (655 tests)** in [`ml/symbol-detector/tests/`](../../ml/symbol-detector/tests):
- **Strong coverage:** Provenance/hashing, split-group invariants, Format-2 label store, `PositiveAwareBCE` unit weights, `merge_tile_detections` unit cases, and bit-exact `ssl_transfer` loading into `DetectionTrainer.get_model`.
- **Broken local CPU-only test promise (verified live):** README claims tests run without PyTorch, yet running `python3 -m pytest -q tests` without `torch` crashes collection with **4 `ModuleNotFoundError` errors** in [`test_negative_controls.py:10`](../../ml/symbol-detector/tests/test_negative_controls.py#L10), [`test_pdf_native_pretrain.py:14`](../../ml/symbol-detector/tests/test_pdf_native_pretrain.py#L14), [`test_sam_page_scanner.py:17`](../../ml/symbol-detector/tests/test_sam_page_scanner.py#L17), and [`test_sam_reference_cache.py:7`](../../ml/symbol-detector/tests/test_sam_reference_cache.py#L7).
- **Critical missing ML tests (compared to ML QA best practices):**
  1. **Zero overfit-one-batch convergence tests** for either Phase 1 SSL (`Yolo26P2SSLModel + BlueprintSSLLoss + MuSGD`) or Phase 2 (`PartialDetectionModel + E2ELoss(PartialDetectionLoss) + MuSGD`).
  2. **Zero end-to-end gradient-masking tests through `E2ELoss`** verifying exact zero negative gradient on unverified classes in **both** `cv3` (`one2many`) and `one2one_cv3` (`one2one`) heads.
  3. **Zero real `DetectionTrainer` 1-epoch training tests** (every trainer test bypasses `__init__`/`train()` via `trainer_type.__new__`).
  4. **Zero real ONNX export or `onnxruntime` tests** (`export_onnx_detector()` is never called; `onnxruntime` is 100% monkeypatched; `batch > 1` dynamic axis is untested).
  5. **Zero full-page PyTorch-vs-ONNX parity or `real_page_eval(0.10)`-vs-`LocalPageDetector(chosen)` parity tests.**
  6. **Zero LiteRT/CoreML export or INT8/FP16 quantization regression tests** and **zero Python-vs-Android tiling/merge parity tests**.
  7. **Zero SSL-vs-scratch controlled ablation gate** (an explicit hypothesis in README, still unmeasured).

---

## 5. Prioritized Remediation Roadmap

### P0 — Fix Immediately (Silent Data Corruption, Loss Collapse & Broken Selection)
1. **Fix synthetic orientation & placement bugs:**
   - Swap `ROTATE_90_CLOCKWISE` / `ROTATE_90_COUNTERCLOCKWISE` in [`neca_svg_compositor.py:605-610`](../../ml/symbol-detector/blueprint_symbols/neca_svg_compositor.py#L605-L610) to match CCW `wall_rotation_degrees` (add a visual/pixel unit test asserting attachment edge touches the wall on all 4 cardinal wall orientations).
   - Enforce `label_schema.allowed_rotations()` inside `composite_neca_page()` and fix the dead `180°` intersection in [`scripts_export_yolo_tiles.py:187-190`](../../ml/symbol-detector/scripts_export_yolo_tiles.py#L187-L190).
   - Update [`placement_policy.py`](../../ml/symbol-detector/blueprint_symbols/placement_policy.py) to use catalog `<family>.<variant>` names (verify ceiling/floor/troffer devices never default to wall-mounted).
2. **Stabilize Phase-2 custom loss & optimizer dynamics:**
   - **Fix `one2one` vs `one2many` negative scaling:** Either normalize `PositiveAwareBCE` negative terms independently of `tal_topk` / `target_scores.sum()` (e.g., separate positive and per-tile/per-anchor negative normalization, or scale `one2one` negative weight by `1/8`–`1/10`) and replace the fixed `1 + role_w` floor on cold classes with a **probability-gated / Focal-style negative factor** (e.g., `p^gamma`) + **per-class** cap instead of averaging across all 180 classes.
   - **Explicitly set `warmup_bias_lr = lr0`** (or lower) in [`scripts_train_ultralytics.py`](../../ml/symbol-detector/scripts_train_ultralytics.py) so bias LR doesn't start at `0.1`.
   - **Fix online `scale/translate` border & clipping conflict:** Either set `--scale 0 --translate 0` (since tile export already covers scale/position jitter) or subclass `RandomPerspective` to fill with paper white `(255,255,255)` and mask dropped boxes. Also fix `skew()` in [`variants.py:72-92`](../../ml/symbol-detector/blueprint_symbols/variants.py#L72-L92) to mask out boxes dropped for `< 90%` visibility.
   - **Fix the `scan_random` negative confound:** Give empty/blank tiles the same variant distribution (`clean`, `vector_random`, `scan_random`) as positive tiles in [`scripts_export_yolo_tiles.py:419-425`](../../ml/symbol-detector/scripts_export_yolo_tiles.py#L419-L425), and mark `walls_only` backgrounds `wall_only_background_verified=True`.
3. **Fix checkpoint selection, metrics & deployment mismatch:**
   - Replace `F0.25` (16:1 precision bias) with a balanced objective (e.g. `F0.5` or `F1` subject to an explicit blank-FP/page ceiling + macro-recall floor), and **either apply `recommended_class_confidence` in `LocalPageDetector`/UI or stop ranking checkpoints by per-class cutoffs**. Penalize disabled classes and regularize thresholds (shrinkage/temperature scaling) instead of hard `max + 0.05`.
   - Unify `best.pt` and `best_real.pt` (write `best_real.pt` cleanly, stop leaving tile-mAP `best.pt` on disk when ineligible, add a `done` guard to `build_real_eval_callback`), and tighten `validate_promotion_metadata` with real `cross_document` recall/blank-FP gates.
   - Set `epochs` to your realistic convergence budget (e.g. `100–150`) rather than `300` with early stopping at ~60–90 so both cosine LR and YOLO26 ProgLoss (`o2m → o2o`) actually complete.

### P1 — Fix Next (SSL Representation Quality, Leakage & Taxonomy Capacity)
4. **Fix SSL bugs & redesign the SSL pretext task:**
   - Fix `PageHashCache` fork safety (lazy per-PID connection opening, close PDFs in `register_evaluation`, keep `val_ds` read-only) and call `register_evaluation()` in Phase-2 [`scripts_composite_neca_svg.py`](../../ml/symbol-detector/scripts_composite_neca_svg.py).
   - Remove `shuffle=False` 4-view batch correlation (interleave views across bursts so every physical batch of 14 has 14 independent drawings for BatchNorm), set `persistent_workers=True`, and remove horizontal/vertical flips and scan-damage artifacts from the **clean SSL target**.
   - Fix `BlueprintSSLLoss` (adaptive paper-relative ink mask, minimum ink-pixel floor before normalizing, mask-only or strongly masked-biased MIM loss, ink-weighted edge loss), and **decouple the P2 skip shortcut** (reconstruct primarily from deeper features P3–P5 or use sparse/high-ratio masking, or add a lightweight contrastive/self-distillation head on P4/P5 so deep layers learn symbol semantics).
   - **Run the mandatory SSL-vs-scratch ablation** (`PHASE2_FROM_SCRATCH=1` vs SSL backbone-only vs SSL backbone+neck, with optional 3–5 epoch head-only freeze warmup + BN recalibration) before investing more GPU weeks in SSL v5+.
5. **Close remaining leakage & split bugs:**
   - Exclude `real_holdout` pages from SSL, fix `locked_eval_groups` matching, honor `--locked-manifest` when `evaluation_files` is non-empty, fix `scripts_phase2_readiness.py` to use modern 15-family catalog names, stop running `mask_ignored()` and empty-tile subsampling on `val`/`test` exports, and split `cross_document` into true `val_cross_doc` (for selection/thresholds) vs locked `test_cross_doc` (reported once).
6. **Re-evaluate the 180-class single-stage nano design:**
   - Benchmark a **two-level hierarchy** (15-family or ~30–40 visually distinct coarse-group YOLO26n-P2 detector + tiny crop classifier / legend-aware matcher for fine-grained variants & subscripts) against the flat 180-class head, or restrict active classes to devices with real labeled support (`>= N` real instances) rather than forcing 89 zero-real-example synthetic classes into a nano head.

### P2 — Inference, Export, Mobile Parity & Test Suite Hardening
7. **Fix inference & export parity:**
   - Fix `cross_thr = min(cross_class_iou, dedup_iou)` (`page_detector.py:575`), recompute cluster stats on Stage-2 absorption, add `isfinite` guards in `decode_onnx_tile_outputs`, and reconcile eval (`0.10`) vs deployment (`chosen`) merge semantics.
   - Add `onnx` + `onnxruntime` to dev/CI requirements, verify `batch=1` AND `batch=4` on real blueprint tiles during export, and implement actual **YOLO26n-P2 LiteRT (`format="litert"`, FP16 / `w8a16` / calibrated `INT8`) + CoreML export** with numerical & full-page accuracy verification (retiring or separating legacy `scripts_export_models.py` / `models.py`).
   - Align Android's [`SymbolDetector.kt`](feature/drawings/src/main/kotlin/com/thedirepack/constructioncalc/feature/drawings/recognition/SymbolDetector.kt) / [`Tiling.kt`](feature/drawings/src/main/kotlin/com/thedirepack/constructioncalc/feature/drawings/recognition/Tiling.kt) / [`SymbolRecognizer.kt`](feature/drawings/src/main/kotlin/com/thedirepack/constructioncalc/feature/drawings/recognition/SymbolRecognizer.kt) to exact Python parity (150 DPI + 30M-px cap, 192 overlap, `touches_inner_edge`, WBF, safe blank-tile threshold `min >= 250`).
8. **Add missing high-leverage ML tests:**
   - Add `pytest.importorskip("torch")` to the 4 broken test files so CPU-only `pytest -q tests` actually passes.
   - Add **overfit-one-batch tests** (SSL and Phase-2 `PartialDetectionModel`), **dual-head `one2many`+`one2one` zero-gradient partial-mask tests**, **1-epoch real `DetectionTrainer` + callback smoke test**, **real `export_onnx_detector` + `onnxruntime` dynamic-batch & full-page parity test**, and **mAP@50 / mAP@50:95 / IoU=0.3 / size-band reporting** in `real_page_eval.py`.


## 6. Test-Hardening Plan (training system only)

Scope of this pass: the **testing system for model training** — Phase 1 SSL pre-training, Phase 2
supervised detection training, evaluation/selection, export and inference parity — validated on the
remote RTX 2060 workstation against the real collected blueprints and the real trained checkpoints.
The annotator web UI, browser tests, label store and data-compositing scripts are deliberately out
of scope (documented as findings in §4C/§4D, not remediated here).

### Design

1. **Marker taxonomy** ([`ml/symbol-detector/pytest.ini`](../../ml/symbol-detector/pytest.ini)):
   `unit` (no torch/ultralytics/onnx), `torch_cpu`, `onnx`, `gpu`, `real_data`, `slow`
   (plus the pre-existing `browser` marker for the annotator UI). Defaults are safe: a bare
   `pytest -q tests` never errors, and hardware/data tests self-skip.
2. **Runtime gating** ([`ml/symbol-detector/tests/conftest.py`](../../ml/symbol-detector/tests/conftest.py)):
   `--run-gpu` / `BPS_RUN_GPU`, `--real-data-root` / `BPS_TEST_DATA_ROOT`,
   `--real-work-root` / `BPS_TEST_WORK_ROOT`. `gpu` and `real_data` items are skipped with a stated
   reason when the prerequisite is absent, so CI and a torch-less checkout both stay green.
3. **Training-system suites:**
   - [`tests/test_phase1_ssl_system.py`](../../ml/symbol-detector/tests/test_phase1_ssl_system.py) —
     overfit-one-batch SSL convergence with a frozen `Detect` head, `BlueprintSSLLoss` invariants
     (paper-relative ink weighting, mask weighting, edge term), save/resume/transfer lifecycle
     (bit-exact tensor transfer into a Phase-2 `PartialDetectionModel`), `PageHashCache`
     `fork()`/multi-worker safety.
   - [`tests/test_phase2_training_system.py`](../../ml/symbol-detector/tests/test_phase2_training_system.py) —
     overfit-one-batch Phase-2 convergence, dual-head (`one2many`/`one2one`) partial-mask
     zero-gradient check, a real multi-epoch `DetectionTrainer` run, multi-symbol rotation and
     scoring behaviour.
   - [`tests/test_export_and_parity.py`](../../ml/symbol-detector/tests/test_export_and_parity.py) —
     real `export_onnx_detector` runs, sidecar promotion metadata contract, real `onnxruntime`
     dynamic-batch (1/2/4) numerical parity against the fused PyTorch model, and
     `LocalPageDetector` vs `real_page_eval.predict_full_page_torch` full-page parity.
   - [`tests/test_real_data_gpu_acceptance.py`](../../ml/symbol-detector/tests/test_real_data_gpu_acceptance.py) —
     read-only acceptance against the real collected blueprints, component libraries, SSL
     checkpoints and the Phase-2 `best_real.pt` on the RTX 2060, including a real ONNX export and
     full-page parity check on held-out drawings.
4. **Remote harness** ([`ml/symbol-detector/remote/run_remote_tests.sh`](../../ml/symbol-detector/remote/run_remote_tests.sh)):
   syncs the worktree into an isolated sandbox, runs `compileall` + shell syntax checks + the CPU
   suite and the GPU/real-data suite, then removes the sandbox. `gpu`/`all` runs take an exclusive
   `flock` so concurrent agents serialise on the single GPU, and each sandbox gets its own pytest
   basetemp so parallel runs cannot clobber each other.

### Verified facts (measured on the remote RTX 2060 host, 2026-12-06)

* Architecture actually in use: `yolo26n-p2.yaml` builds the **one-to-many head**
  (`model.end2end=False`, `detect.end2end=False`); the NMS-free one-to-one head is
  never selected by any code path. Real `best_real.pt`: `nc=176`, eval output
  `(1, 180, 21760)` at 512 px (4 + nc rows, strides 4/8/16/32).
* `output0` is `(batch, 4 + nc, anchors)` with decoded pixel `cx,cy,w,h` and
  per-anchor sigmoid class probabilities; `decode_onnx_tile_outputs` matches
  `ultralytics.utils.nms.non_max_suppression` box-for-box (508/509 identical
  detections on a real holdout tile, identical top-3 scores).
* Real-page decode is sane: top detection on a real holdout tile has IoU **0.878**
  with its labelled instance; boxes finite, inside the tile, positive size.
* ONNX/PyTorch raw-tensor difference on real tiles at 512 px is **2.26e-3**
  (fp32 accumulation ordering), while decoded detections match exactly - hence
  the export gate is scale-aware (`box_atol_px=5e-3`, `cls_atol=2e-3`) and
  detection-based, and exports are verified at batches 1, 2 and 4.
* `LocalPageDetector` (ONNX, 512 px tiles, 192 overlap) and
  `real_page_eval.predict_full_page_torch` agree exactly on a real held-out
  page: 130 detections each, identical class sequence, max box difference
  **0.00047 px**, max confidence difference **1.08e-5**.

### Status (command output, 2026-12-06)

| Gate | Result |
|---|---|
| Local full suite, no PyTorch (`pytest -q tests`) | **769 passed, 48 skipped**, 802 collected, 0 collection errors |
| Remote full CPU suite (`remote/run_remote_tests.sh --mode cpu`, torch 2.11 + ultralytics 8.4.216) | **899 passed, 14 skipped** in 8m50s |
| Remote full GPU + real-data suite (`--mode gpu`, RTX 2060, real blueprints + real checkpoints) | **5 passed, 4 skipped, 1 xfailed** in 2m52s |
| `tests/test_export_and_parity.py` (remote) | **4 passed** - export + sidecar contract, dynamic-batch parity, full-page parity, promotion gate |
| `tests/test_phase1_ssl_system.py` (remote) | **24 passed, 1 skipped** in 6m47s |
| `tests/test_phase2_training_system.py` (remote) | **6 passed** in 31s |
| `tests/test_real_data_gpu_acceptance.py::test_real_phase2_checkpoint_onnx_export_and_full_page_parity` (remote, real `best_real.pt`) | **1 passed** in 33s |

Known-open items (not fixed in this pass, pinned instead of silently ignored):

1. **The newest prepared Phase-2 dataset is not evaluation-grade** - its `val`/`test`
   splits are synthetic walls-only composites cached from an earlier run, with zero
   reviewed real positive symbols. Pinned by a strict `xfail` in
   `tests/test_real_data_gpu_acceptance.py`; §7.6.
2. **MuSGD diverges on small batches at the project's `lr0`** (box head to 1e12,
   classifier saturated at exactly 1.0 on 330 of 1360 anchors in 28 steps) - the
   Phase-2 overfit test therefore trains its fixture with SGD, and the divergence
   is measured in §7.5 rather than asserted.
3. **P2 skip-connection reconstruction shortcut** in `Yolo26P2SSLModel` -
   `test_p2_skip_connection_lets_the_shallow_path_reconstruct_on_its_own` asserts
   the current behaviour; §7.4 has the activation evidence.
4. **Evaluator vs deployment fusion non-equivalence** (eval merges at the sweep
   floor and thresholds afterwards, deployment merges at the chosen cutoff) -
   `remote/probes/test_zk_probe_fusion_semantics.py` measures it; §4D.1.
5. **The workflow files** in `.github/workflows/` were updated by the earlier
   test-infra pass and were YAML-validated only; their job content was not
   re-reviewed in this pass.
6. **`cross_document` selection is empty for `best_real.pt`, and the cause is
   upstream**: `real_page_eval.py:161-191` builds the `cross_document` set from
   `splits['val'] + splits['test']`, but in the r11 prepared manifest those
   splits hold only archcad/resplan CAD drawings while **59 of the 115 held-out
   evaluation PDFs sit in `splits['train']`**. `select_real_eval_pages` reports
   the empty set (`evaluated=False, reason="no pages"`) instead of failing
   silently, so the deployed model was never scored on the building-disjoint
   set its own contract names. Root cause is in the manifest build /
   export pipeline.
7. **The real detector's precision on the real test split is very low**:
   `scripts_score_full_pages.py` on the real checkpoints gives
   `{tp: 4, fp: 1588, fn: 140}` at the recommended confidence (reproducible),
   and `real_score=0.937` was measured on a 4-blank + 3-complete page subset,
   not the full selection set. Treat 0.937 as a subset number, and treat the
   fp/tp ratio as the honest quality signal for the current model.

---

## 7. Model and Training-Run Forensics (measured 2026-12-06, remote host)

### 7.1 What the runs actually were

| Run | epochs | lr0 | optimizer | batch | imgsz | scale | mosaic | patience | nc in `best_real.pt` |
|---|---|---|---|---|---|---|---|---|---|
| `phase2_v8_r5` (oldest) | 200 | 0.0015 | MuSGD | 12 | 512 | 0.2 | 0 | 40 | **180** |
| `phase2_v8_r7` (middle) | 200 | 0.0015 | MuSGD | 12 | 512 | 0.5 | 0 | 0 | **180** |
| `phase2_v8_r11` (newest) | 50 | 0.0015 | MuSGD | 6 | 512 | 0.5 | 0 | 0 | **176** |

The newest run (`best_real.pt`, epoch 40 of 50) is the deployed detector. Its class
count dropped from 180 to 176 between r7 and r11 - the head of r11 is not a
continuation of r7's head, which the vector comparison below confirms. `mosaic=0`,
`degrees=0` (no rotation augmentation), `scale` is the only geometric jitter, and
`epochs=50` is a hard cap rather than the 200 planned earlier (see §4B.5 - the LR
cosine and YOLO26 ProgLoss both scale with `epochs`).

### 7.2 Weight vectors across runs (cosine similarity, per layer group)

| Pair | backbone early (165 tensors) | backbone late + neck (320) | Detect head (256-272) |
|---|---|---|---|
| r5 vs r7 | mean 0.932 (min -0.018) | mean 0.919 (min -0.154) | mean 0.880 (min 0.523) |
| r5 vs r11 | mean 0.833 (min -0.001) | mean 0.817 (min -0.109) | **mean 0.535 (min -0.227)** |
| r7 vs r11 | mean 0.836 (min -0.007) | mean 0.818 (min -0.791) | **mean 0.544 (min -0.121)** |

Detect-head L2 norm falls across runs: 538.6 (r5) -> 493.1 (r7) -> 452.9 (r11),
i.e. the classification head keeps shrinking while the backbone stays put.

### 7.3 Does Phase-1 SSL survive into the detector?

The newest pre-training checkpoint (`pretrain_v8/last_yolo26n_p2_backbone.pt`,
epoch 59, `best_val` 0.358) carries `backbone_neck_state_dict` with 582 tensors /
2,320,113 parameters - it transfers the backbone **and** the PAN-FPN neck, not the
backbone alone. Compared against the newest Phase-2 detector:

* cosine similarity 0.763 (early backbone) / 0.755 (late + neck): SSL features are
  still recognisably present, but
* the transferred tensors have moved by a **median relative L2 of 0.40** and a
  **maximum of 242** - some layers are effectively rewritten. The audit's §4A
  "transfer shock / neck overwrite" finding is visible in the numbers.

`best_pretrain/backbone.pt` (epoch 56, same `best_val`) is numerically identical to
the v8 checkpoint in these statistics - the two are the same training state.

### 7.4 How the model actually analyses a blueprint tile

Hook capture on a real 512 px holdout tile (one labelled `luminaire` at its centre)
versus a blank page tile, on the fused newest detector:

* The four Detect neck taps are P2 `(1,32,128,128)`, P3 `(1,64,64,64)`,
  P4 `(1,128,32,32)`, P5 `(1,256,16,16)`.
* **Symbol-vs-blank magnitude discrimination is strongest at P2 (1.20x) and
  almost absent at P4/P5 (1.07x / 1.04x)** - while the *pattern* difference grows
  with depth (cosine of symbol vs blank activations: 0.77 at P2, 0.67 at P3,
  0.41 at P4, 0.28 at P5). The deep layers separate the two tiles, but with barely
  any magnitude signal; the shallow stride-4 pathway carries most of the response.
  This is consistent with the audit's P2 shortcut finding (§4A.1).
* The most discriminating channel in every module is **channel 0** (ratio up to
  1.55) - discrimination sits in the residual/identity path, not in learned filters.
* No dead ReLU channels anywhere in the trunk; the Detect class-head final convs
  are all-negative logits except where symbols are (as expected).
* Against a scratch YOLO26n-P2 on the same tile, activation cosine similarity runs
  from **-0.29** (`model.2.m.0.cv1.conv`) to **+0.99** (the head's final convs):
  early-trunk features are completely re-written by training, the head barely moves.

### 7.5 Training-instability measurement (why the Phase-2 overfit test trains with SGD)

On the single synthetic batch the Phase-2 suite uses, measured directly:

| recipe | loss | box rows after | class head |
|---|---|---|---|
| MuSGD lr=0.01, 28 steps | 19.70 -> 10.97 | `cx` up to 8.0e11, `w` down to -1.4e12 | 330/1360 anchors at exactly 1.0 |

The box head is `reg_max=1` (DFL is `nn.Identity`, raw unclamped ltrb
regression), which is why a diverged step lands at 1e12 px instead of being
bounded by a DFL expectation. MuSGD's SGD half applies the raw gradient at
`lr x 0.5`, and the Phase-2 loss opens with `|grad| ~ 4.5e3` on the detector
convs, so one step at `lr=0.01` moves them ~22 units. Production is stable
because it runs `lr0=0.0015` with 3 warmup epochs, `cos_lr` and `nbs=64`
gradient accumulation (verified in `work/phase2_v8_r11`'s run config and loss
curve) - the divergence is a *small-batch micro-test* property, not a trainer
defect. Separately, the one-batch eval-mode assertion is bounded by BatchNorm:
train mode sees the 2-image batch statistics (which amplify the symbol tile and
normalise the blank tile to ~0 variance) while eval mode uses running
statistics, so train-mode foreground anchors reach 0.94-0.99 while eval-mode
class-0 stays at 0.0062 on both tiles until ~step 200.
| MuSGD lr=0.01, 5 steps | 19.70 -> 18.54 | already 1e18 | 467 anchors saturated |
| MuSGD lr=1e-3, 28 steps | 19.70 -> 5.03 | +-5e3 | 988 anchors saturated |
| SGD lr=1e-3, 28 steps | 19.70 -> 7.06 | +-2.7e4 | 47 saturated |
| **SGD lr=1e-3, 200 steps** | **19.70 -> 2.50** | **in-tile, `w` max 162** | **0 saturated** |

With the converging recipe the symbol tile scores class 0 at **0.342** against the
blank tile's **0.0007** (475x) - a real, assertable separation. MuSGD at the
project's configured `lr0` on a small batch diverges in the box head and saturates
the classifier, which is why `tests/test_phase2_training_system.py` trains its
overfit fixture with SGD and records the MuSGD behaviour here rather than asserting
a separation that the diverged recipe cannot produce.

### 7.6 Data defect the acceptance suite caught

`work/phase2_v8_r11/prepared/source_manifest.json` (the newest prepared Phase-2
dataset) splits `val` and `test` from **synthetic walls-only composites cached in
`work/phase2_v8_r7/composited_neca/`**, with **zero reviewed real positive symbols**
in either split, so `scripts_phase2_readiness.audit_prepared_evaluation` correctly
reports it as not evaluation-grade. `tests/test_real_data_gpu_acceptance.py::
test_real_prepared_phase2_dataset_passes_gates` pins this as a strict `xfail` with
the evidence; fixing the prepared manifest clears it.

---

## 8. Training fixes made after the test suite (2026-12-06, remote RTX 2060)

### 8.1 Phase-2 classification loss: head balance and batch composition

`PartialDetectionLoss` now normalises the positive and negative terms of the
classification loss over their own supports instead of dividing the whole
weighted BCE sum by the head's positive count. Two measured defects, both
visible in the old code:

* `one2one` assigns one positive per ground truth where `one2many` assigns up to
  `tal_topk` (10), so the head that is actually deployed had its negative
  gradient amplified ~8-10x - and ProgLoss shifts the training weight onto that
  head over a run (`o2m` 0.8 -> 0.1, `o2o` 0.2 -> 0.9).
* a microbatch with no positives floored the denominator at 1, so the full
  weighted negative mass became the loss: identical blank tiles then produced
  10-100x larger gradients than a batch that happened to contain a symbol. This
  is what made an untested recipe diverge (§7.5).

The override mirrors `v8DetectionLoss` 8.4.216 line by line apart from the
classification term and falls back to the stock normalisation on any other
Ultralytics version. `cls_neg_scale` (default 1.0) keeps the old relative
negative strength an explicit knob.

A validation-only bug in the first version of this change is also fixed: an
unroled (validation) forward returned before publishing the allowed-entry mask,
so the validation `cls` loss was normalised over the previous *training* call's
mask - a different set of entries - and the reported metric was meaningless.

### 8.2 Phase-1 SSL loss

* **Paper-relative ink mask.** The absolute `lum < 0.80` threshold read faint
  cyan/gray CAD strokes (0.80-0.85 on blue-white scans) as paper, and read a
  whole tinted sheet (paper darkened to ~0.70 by `mutate_linework`) as ink,
  collapsing the ink/paper balance into a plain L1. Ink is now decided relative
  to each crop's own paper level (90th-percentile luminance) minus a 0.05
  margin, clamped to [0.45, 0.92].
* **Ink- and mask-weighted edge term.** The Sobel term was a plain mean over
  every pixel (~95% flat paper), so neither the MIM mask nor the ink weighting
  touched it. It is now weighted by the same mask and ink emphasis and
  normalised over that support - still a mean, still the same scale, but
  concentrated on strokes.
* **Mask-aware batch weighting.** Per-sample normalisation cancels
  `mask_weight` *across* samples, so a fully masked MIM crop and a clean one
  contributed the same weight to the batch average, diluting the
  masked-restoration objective. Each sample's contribution is now weighted by
  how much of it is masked.

Verified: 6/6 targeted tests, 24 passed / 1 skipped for the whole Phase-1 SSL
suite on the remote (548 s), and the SSL overfit test passes at its unchanged
0.55 convergence threshold.

### 8.3 Controlled A/B against the r11 recipe (same data, batch, lr, schedule, seed)

First attempt was confounded and discarded: with `--epochs 2` Ultralytics
clamps the warmup to `epochs/3`, so the run jumped straight to peak LR
(`lr/pg0` 0.0045 instead of r11's epoch-1 0.0015). Re-run with `--epochs 10`
so the warmup trajectory matches:

| epoch-1 metric | r11 (old normalisation) | balanced (new normalisation, matched LR) |
|---|---|---|
| `lr/pg0` | 0.00149979 | 0.00149979 |
| `train/box_loss` | 2.556 | 2.858 |
| `train/cls_loss` | 5.959 | 3.406 |
| `precision(B)` | 0.00033 | **0.42983** |
| `recall(B)` | 0.0636 | 0.00219 |
| `val/box_loss` | 2.076 | 2.741 |
| `val/cls_loss` | 14.97 | 835.29 (measured before the validation-mask fix) |

Read this as a **trade-off shift, not a clean win**: the new normalisation is
far more conservative about false positives (precision 0.43 vs 0.0003, the
fp/tp pathology §7.6 describes) while recall at epoch 1 collapses. r11's
`best_real` was chosen at epoch 40, so one epoch cannot decide the comparison;
a full 10-epoch run of each arm is the experiment that can, and it is running
on the remote (`work/_sb_p2/runs/balanced_ab3`).

### 8.4 Phase-2 data-prep, compositing & inference hardening (2026-12-07)

Follow-up fixes applied after making balanced classification normalisation opt-in (`cls_normalization='upstream'` default):

* **Modern catalog placement policy ([`placement_policy.py`](../../ml/symbol-detector/blueprint_symbols/placement_policy.py)):** Updated `wall_placement_probability` so ceiling/floor/overhead catalog devices (`receptacle.ceiling_mounted`, `data_outlet.data_floor`, `data_outlet.wap`, `luminaire.recessed_downlight`, `troffer_1x4`, `troffer_*_emergency`, `pendant`, `high_bay`, `strip_luminaire`, `fire_alarm_device.smoke_detector_sounder_base`, `heat_detector_rate_of_rise`, `sensor.occupancy_sensor_ceiling`) prefer free space (`< 0.15`) while wall-mounted catalog devices (`luminaire.wall_mounted`, `wall_sconce_emergency`, `wallpack`, `fire_alarm_device.manual_pull_station`, `horn_and_strobe`, `sensor.thermostat`, `disconnect.*`, `motor_control.*`) prefer walls (`> 0.80`).
* **Free-space rotation orientation ([`neca_svg_compositor.py:1247-1257`](../../ml/symbol-detector/blueprint_symbols/neca_svg_compositor.py#L1247-L1257)):** Enforced `label_schema.allowed_rotations()` on free-space placements so text-bearing symbols (`S3`, `GFCI`, `WP`, `EXIT`) are never rotated 180° upside down.
* **Removed `scan_random` negative-tile confound ([`scripts_export_yolo_tiles.py:422-436`](../../ml/symbol-detector/scripts_export_yolo_tiles.py#L422-L436)):** When `n_variants < train_variants` (blank tiles and unverified-source empty tiles), variant indices now cycle across `1..train_variants-1` alongside `0` (`clean`) so blank/empty negatives receive `scan_random` at the same rate as positive tiles.
* **ONNX end2end non-finite guard ([`page_detector.py:221-226`](../../ml/symbol-detector/blueprint_symbols/page_detector.py#L221-L226)):** Added `math.isfinite` filtering in `decode_onnx_tile_outputs` so `NaN`/`Inf` rows cannot pass `score < confidence` or crash `int(round(cls_raw))`.
* **No-PyTorch collection gate restored ([`tests/test_real_data_gpu_acceptance.py`](../../ml/symbol-detector/tests/test_real_data_gpu_acceptance.py)):** Deferred `read_blueprint_weights` import out of module scope so local CPU-only `pytest` runs cleanly without `torch`.

Verified after these fixes:
* Local non-browser CPU (`python3 -m pytest -q tests -k "not test_browser"`): **747 passed, 49 skipped, 25 deselected** (0 failed).
* Remote full harness (`bash ml/symbol-detector/remote/run_remote_tests.sh all` on RTX 2060): **903 passed, 14 skipped** (CPU/PyTorch/ONNX) + **4 passed, 5 skipped, 1 xfailed** (GPU + real-data acceptance), exit code 0.
* Controlled `r11_warmup_fix_4ep` GPU sanity check (`best_pretrain/backbone.pt`, `warmup_bias_lr=0.0`, `cls_normalization=upstream` on `r11`'s 43k-tile export): confirmed smooth finite epoch-1 convergence (`box=2.748, cls=6.645, dfl=0.01622` at 4241/7228 batches, `2.6 GiB` VRAM) before stopping to free the GPU for the full remote test run.

### 8.5 GPU / CUDA / AMP & checkpoint lifecycle hardening (2026-12-07)

Full GPU code-path audit across Phase 1 SSL, Phase 2 supervised training, evaluation, hard-negative mining, and ONNX export surfaced and fixed the following GPU-specific bugs:

* **Phase-1 SSL epoch-1 CUDA JSON crash ([`scripts_pretrain_ssl.py:929-936`](../../ml/symbol-detector/scripts_pretrain_ssl.py#L929-L936)):** `evaluate_ssl_model()` returned CUDA `torch.Tensor`s under `tensor_stats=True`, crashing `json.dumps(row)` and leaking a CUDA tensor into `best_val`. Now reduces on-device and converts to Python `float`s via a single `.cpu().tolist()`.
* **Phase-1 SSL `persistent_workers=True` epoch freeze ([`ssl_pretrain.py:568-575, 756-762, 801-806`](../../ml/symbol-detector/blueprint_symbols/ssl_pretrain.py#L568-L575)):** `train_ds.set_epoch(epoch)` only updated the main process while persistent workers stayed frozen at epoch 0. Backed epoch tracking with `multiprocessing.RawValue("i", 0)` and synced workers lazily in `__getitem__` while preserving worker raster caches.
* **Phase-1 SSL `--resume` CUDA OOM & `NaN` guard ([`scripts_pretrain_ssl.py:1084-1105`](../../ml/symbol-detector/scripts_pretrain_ssl.py#L1084-L1105)):** Changed `torch.load(..., map_location="cpu")`, guarded `best_val` with `math.isfinite`, deleted `ckpt`, and called `torch.cuda.empty_cache()` so 6 GiB GPUs never hold duplicate model + MuSGD states on CUDA. Also set `batch_interleave=max(microbatch, args.batch)` and gated `pin_memory` on `torch.cuda.is_available()`.
* **Phase-1 `BlueprintSSLLoss` FP16 autocast precision/overflow ([`ssl_pretrain.py:1210-1267`](../../ml/symbol-detector/blueprint_symbols/ssl_pretrain.py#L1210-L1267)):** Wrapped `BlueprintSSLLoss.forward()` in `torch.amp.autocast(enabled=False)` with FP32 casts so Sobel edges do not quantize faint strokes and `paper_mass.sum()` (~9e5 at 512 px) cannot overflow FP16 max (`65,504`).
* **Phase-2 `best.pt` metadata & atomic ONNX promotion ([`scripts_train_ultralytics.py:200-210`](../../ml/symbol-detector/scripts_train_ultralytics.py#L200-L210), [`scripts_export_onnx_detector.py:512-562`](../../ml/symbol-detector/scripts_export_onnx_detector.py#L512-L562)):** `best.pt` now copies `best_real.pt` (preserving `real_eval`) instead of `last.pt`; `export_onnx_detector` validates promotion metadata *before* committing `.onnx` via `os.replace`, and falls back to `real_eval["epoch"]` when Ultralytics strips `epoch` to `-1`.
* **Phase-2 GPU/CPU device safety & VRAM hygiene ([`real_page_eval.py:232-254, 1236-1239, 1290, 1323`](../../ml/symbol-detector/blueprint_symbols/real_page_eval.py#L232-L254), [`partial_yolo.py:450`](../../ml/symbol-detector/blueprint_symbols/partial_yolo.py#L450), [`scripts_mine_hard_negatives.py:188-192`](../../ml/symbol-detector/scripts_mine_hard_negatives.py#L188-L192), [`dataset_backgrounds.py:72-74`](../../ml/symbol-detector/blueprint_symbols/dataset_backgrounds.py#L72-L74)):** Normalized string/int devices and FP16-on-CPU casts in `predict_full_page_torch`, moved `eval_model` to CPU before `.half()` when saving `best_real.pt`, added main-rank guard + strict `val_test_independent is not True` check, cleared `self.bce.last_allowed_mask` in `finally:` (~90 MB VRAM freed), normalized `--device 0` in hard-negative mining, and stamped `wall_only_background_verified`/`synthetic_targets_only` in `dataset_backgrounds._write_page`.
* **Un-skipped real-data GPU acceptance tests ([`tests/test_real_data_gpu_acceptance.py`](../../ml/symbol-detector/tests/test_real_data_gpu_acceptance.py)):** Fixed label-store discovery (`work_root/labels` + positive real annotations) so `test_phase2_real_data_micro_pipeline_gpu_2epochs` runs end-to-end on the RTX 2060, and added `test_gpu_ssl_eval_amp_persistent_workers_and_torch_device_coercion`.

Final verification after all fixes:
* Local non-browser CPU (`python3 -m pytest -q tests -k "not test_browser"`): **747 passed, 50 skipped, 25 deselected** (0 failed, `40.62s`).
* Remote full harness (`bash ml/symbol-detector/remote/run_remote_tests.sh all` on RTX 2060): **903 passed, 15 skipped** (CPU/PyTorch/ONNX, `638.43s`) + **6 passed, 4 skipped, 1 xfailed** (RTX 2060 GPU + real-data acceptance, `183.87s`), exit code 0.

