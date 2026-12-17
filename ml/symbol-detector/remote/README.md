# Training machine setup (llmserver, 192.168.1.30)

Symbol detection for the PDF plans feature: a small detector that finds and
labels plan symbols (receptacles first) so the Drawings tool can offer them
as takeoff candidates. Everything here runs on the remote GPU machine. The
app side comes later, as an exported LiteRT model.

SSL geometric variability no longer mirrors the crop: mirrored lettering and
asymmetric electrical glyphs are not valid drawing variations, so only aligned
rotations and perspective remain (the `page_geometry_augmentation` fingerprint
records this as `aligned_multiwarp_v3_no_mirrors`). Crop-bank seeds and view
counts are unchanged, but the target images do change, so use a fresh `SSL_OUT`
(or warm-start through `SSL_INIT_WEIGHTS`) rather than an optimizer resume from
the old objective. Batch diversity across physical microbatches and the
paper-relative ink/paper balance are already part of the dataset plan and the
SSL loss. Rendering throughput and downstream detection quality need
measurement on the GPU server.

## Machine

| | |
| --- | --- |
| GPU | RTX 2060, 6 GB, sm_75 (Turing) |
| RAM | 7.7 GB + 7.7 GB zram swap |
| OS | CachyOS, system Python 3.14 (not used) |
| `/tmp` | 3.9 GB tmpfs, too small for pip's torch wheel; installs use `TMPDIR` on disk |

## Layout on the remote

```
~/Projects/blueprint-symbols/
  .venv/        Python 3.12 (uv-managed CPython), torch 2.11+cu128, ultralytics 8.4.216
  code/         this folder (ml/symbol-detector), pushed with scp or remote/sync.sh
  data/blueprints_and_libraries/   raw sources, same layout as the repo's copy
  work/<RUN>/   normalized/ composited/ prepared/ runs/   (all generated)
```

Recreate the venv:

```bash
cd ~/Projects/blueprint-symbols
~/.local/share/uv/python/cpython-3.12.10-linux-x86_64-gnu/bin/python3.12 -m venv .venv
mkdir -p .piptmp && export TMPDIR=$PWD/.piptmp
.venv/bin/pip install torch torchvision --index-url https://download.pytorch.org/whl/cu128
.venv/bin/pip install ultralytics==8.4.216 ezdxf cairosvg pymupdf numpy opencv-python-headless pytest svgpathtools
rm -rf .piptmp
```

Use the real interpreter path above. The `~/.local/bin/python3.12` symlink
gives a broken venv (`No module named 'encodings'`).

## Moving data

Copy from the laptop with scp over **Ethernet**; Wi-Fi measured about 0.2 MB/s.
The remote downloads from the internet at about 28 MB/s, so public sources can
also be fetched there directly. Run long jobs (copies, pool builds, training)
as systemd user units (`systemd-run --user --unit=NAME --collect ...`):
processes started from a T3 session die when the T3 server restarts.

## Running

```bash
cd ~/Projects/blueprint-symbols/code
remote/run_pipeline.sh            # pool -> layouts -> import -> composite -> prepare -> verify
remote/run_pipeline.sh smoke      # + 2-epoch GPU run
systemd-run --user --unit=bps-train --collect -E RUN=v1 \
    -p WorkingDirectory=$HOME/Projects/blueprint-symbols/code remote/run_pipeline.sh train
```

Each stage skips itself if its output exists; delete `work/<RUN>/<stage>` to
redo it. The page pool (`work/pool`) is shared and incremental: new files in
`data/` are rendered on the next run.

## Every source has a role

`class_maps/page_roles.json` assigns each raw file (or each page of a scanned
set) one role. The first matching rule wins:

| Role | What happens | Sources |
| --- | --- | --- |
| `background` | electrical glyphs are composited onto it with exact boxes | architectural, structural, civil, mechanical and plumbing sheets (Rinker, NJATC scan sheets 1-22, 24-25), HABS/HAER, UW, Olmsted, LoC, Wikimedia, pattern books, innerscene and open-source CAD renders, rendered ResPlan/CubiCasa/HouseExpo layouts, FloorPlanCAD |
| `label_queue` | real electrical symbols, no labels yet: model proposals + human review, then real training and test data | NJATC scan sheets 23 and 26-49, field album 1, Rinker `electrical/` and `fire_protection/`, USFS power/lighting DXFs, electrical pages of vector PDFs (found by text) |
| `asset` | symbol libraries to harvest glyph shapes from | innerscene `*symbol*`, NECA, EdrawMax, SimpleDiagrams, Draftsperson |
| `skip` | not plan symbols | panel photos (album 2), Google Open Buildings |

Unlabeled sheets that contain real electrical symbols never enter supervised
training as-is: the detector would learn that receptacles are background.

The model is **electrical-only** (receptacle, switch, luminaire, junction box,
data outlet, fire alarm device, panelboard). Most backgrounds have unlabeled
doors and windows, so architectural classes would get false negatives. Verified
FloorPlanCAD door/window labels are dropped to background in composites. A
separate door/window model can be trained from FloorPlanCAD and CubiCasa later.

The innerscene `.dxf` files are mixed: real DXF, plus DWG R10-R12, PSD, ZIP,
PDF and SVG under a `.dxf` name. The pool builder detects the real type from
the file contents. DWG files wait for LibreDWG (`yay -S libredwg`) and are
listed in `work/pool/dwg_unconverted.json`.

ArchCAD (gated on Hugging Face) needs an approved account token before it can
be downloaded.

## First smoke run (2026-11-21, FloorPlanCAD only, before the page pool)

`RUN=smoke COPIES=1 TILES=4 VARIANTS=2 remote/run_pipeline.sh smoke` completed end to end:

- 1000 FloorPlanCAD pages → 188 drawing groups split 132 / 28 / 28 (train / val / test)
- 18,000 composited electrical symbols; 12 classes (7 electrical, 5 architectural)
- 2,656 training tiles; val 785 tiles (7,611 symbols), test 810 tiles
- YOLO26n-P2, batch 8: 2.0 GB VRAM, about 40 s per epoch
- after 2 epochs: receptacle recall 0.70, mAP50 0.30. Everything else was still near zero, as expected this early.

Held-out tiling uses scales 1 and 2 (`EVAL_SCALES`). At scale 1 alone, the dense
1000 px pages left about 4,400 symbols clipped in every tile, and the export's
coverage gate refused to continue.

Full-run defaults (2 composites per page, 16 tiles, 3 variants) give roughly
65k training tiles, about 15 min per epoch (an estimate scaled from the smoke
run). Early stopping (patience 40) can end it before 300 epochs; that has not
been measured yet.


## Grouped-shape SAM 3.1 proposals (self-hosted)

Goal: detect real electrical devices without flooding Nemotron VLM review with
hundreds of overlapping or false bounding boxes. Missing rare objects is
acceptable; never mark a partially annotated page as exhaustive.

### Audited NECA reference hierarchy

The source vector library contains **466 SVG entries**. A full local visual
audit classifies each source entry as: **250 base glyphs, 34 switch
base-plus-suffix composites, 35 standalone/additive modifiers and 147
excluded/non-device** (including routing symbols). The inspected base
artwork is grouped into **166 visual groups**. These are reference grouping
counts, **not verified model detections**. Use `--visual-audit-out` to export
the full mapping of NECA ID → group, role, and known attributes.

- **Switches**: `S` and dollar-form switch are separate base prototypes.
  `S3`, `S4`, `SLV`, `SK`, `ST`, etc. reuse those bases;
  trailing 3/4/LV/K/T/... marks represent attributes, not new devices.
  Boxed D dimmers and diamond M occupancy sensors have genuinely
  different core artwork and retain independent coarse references.
- **Receptacles**: single, duplex, quad, emergency-filled, ceiling, floor,
  specialty, multioutlet and junction-box geometries are separate groups.
  Do not collapse them into one generic circle.
- **Luminaires**: round/rectangular/triangular fixtures, strips, tracks,
  spots, exit signs, emergency heads, pole and site luminaires preserve
  visibly different silhouettes. Mounting, aiming and emergency markers
  in modifier-only sections do not produce independent device boxes.
- **Detection/communications/control**: fire-alarm hexagons with changing
  internal letters, HVAC lettered circles/squares, security lettered
  boxes, and other repeated shell shapes share a base group. Wide HVAC
  HOA selectors and rectangular CCTV/control boxes remain separate from
  square versions. Internal letters and external functional marks still
  require subsequent VLM or OCR verification.
- All uncommon standalone artwork remains in its own group by default;
  grouping never silently drops an unfamiliar shape solely due to a
  semantic name mismatch.

### Production pipeline

`--scan-mode grouped` is the default and uses **same-image visual
exemplars**, the supported SAM 3 prompting arrangement. A compact strip
of quality-approved NECA SVGs is inserted at the right of **each tile**.
The blueprint crop occupies the left; positive prompt boxes point only to
reference glyphs in the strip. The model vision encoder processes the
combined frame once, and each glyph reuses this frame's cached features.
Predicted boxes are accepted only within the blueprint area; any box
touching the reference strip is rejected. There is **no off-image geometry
embedding transfer** on the default path.

At the standard `1008×1008` resolution, 166 grouped references fit in
six 36px-wide columns (24px maximum glyph size), leaving a `792×1008`
blueprint crop. This uses more horizontal tiles than a full-page 1008px
crop but avoids 166 separate vision encodes per tile. The reference strip
and small glyph sizes may affect detection performance and remain a
**required weighted-GPU evaluation item**. Any layout overflow fails
preflight instead of dropping categories.

It queries one base reference per visually distinct group. An optional
backup SVG is rasterized if the first fails quality checks. Suffix
composites are not SAM queries. Only *base device* boxes are emitted.
Detections are filtered for routing lines, blank regions, tile-overlap
duplicates, nested boxes and detection floods. Overlaps are merged
**before** per-tile quotas so multiple references matching the same
symbol don't crowd out distinct devices.

For switches, the code also extracts the trailing label from each NECA
switch SVG and tests those small templates in a bounded crop immediately
beside already detected `S` or dollar-form switches. The local matching
pass does **not run SAM again**; it attaches provisional marks to the
base device by geometry. Multiple nonoverlapping marks may attach to one
switch (e.g. three-way + low-voltage + dimmer). Ambiguous, conflicting or
distant marks are not treated as trusted attributes, nor as new device
boxes. Real drawing validation is mandatory, especially for custom
symbols outside NECA's conventions.

```bash
python scripts_run_sam3_pdfs.py \
  --neca-dir ../data/blueprints_and_libraries/2_component_libraries/neca_100_2013_svgs/NECA_100_Vector_Library \
  --data-root ../data/blueprints_and_libraries \
  --out ../work/sam3_proposals

# Export complete 466-entry visual taxonomy without loading the model:
python scripts_run_sam3_pdfs.py --catalog-only \
  --neca-dir ../data/blueprints_and_libraries/2_component_libraries/neca_100_2013_svgs/NECA_100_Vector_Library \
  --data-root ../data/blueprints_and_libraries \
  --out ../work/sam3_proposals \
  --visual-audit-out ../work/neca_visual_groups.json

# Grouped settings: one visual prompt per group, score 0.72
#   --scan-mode grouped --visual-prototypes-per-group 1
#   --shared-reference-px 24 --shared-slot-pitch 36
#   --switch-suffix-score 0.92 --switch-suffix-margin 0.06
#   --no-switch-suffixes         disables local modifier matching
#   --no-core-crop              disables conservative cropping of outside
#                               circuit/schedule labels from reference icons
#   --max-detections-per-tile 64   hard ceiling on post-gated boxes
#   --fine-family-limit 24     ceiling on boxes per device family
#   --no-prompt-cache           disables local SVG/suffix raster caches
#   --family-thresholds FILE    per-family confidence overrides
#   --prompt-allowlist FILE     explicit NECA references
#   --prompt-denylist FILE      manually reviewed noisy reference IDs

# Old UNVALIDATED off-image transfer modes, for research only:
#   --scan-mode hierarchical --fine-per-family 12
#   --scan-mode flat --max-prompts 96 --prompts-per-category 12
```

The grouped defaults are **engineering settings**, not benchmarked optima.
The number of prompts per tile can be higher than a severely limited old
hierarchical coarse pass because every visually distinct group is now
represented; total runtime improvement is not guaranteed. However,
compound switch variants no longer each trigger a costly model query,
and modifiers do not generate extra bounding boxes.

NECA SVG rasterization and suffix templates are cached locally across
runs. The grouped default computes geometry tokens **per tile from that
tile's own vision features**; there is no cross-image feature cache.
Experimental hierarchical/flat modes retain the legacy separately encoded
SVG tokens for comparison, but such cross-image transfer is not officially
supported by SAM 3 and must not be used as evidence of production quality.
GPU geometry/DETR query batches shrink automatically on out-of-memory
errors. The processor image resolution must match `--tile-size`.

### Precision, verification and review

The source PDF's symbol legend and schedule override any generic NECA
description. Numeric voltage/phase/amperage attributes must have explicit
drawing evidence. Proposed `analytic_attributes`, `modifier_evidence`
and `visual_group` appear in the VLM batch JSON but are **not** auto-approved.
The reviewer must visibly confirm every attribute before copying to the
accepted output. The review gate rejects unreviewed/uncertain items.

For false-positive exemplars, run:

```bash
python scripts_sam_prompt_feedback.py \
  --review-dir ../work/circuitnet_review_sheets \
  --out ../work/sam_prompt_feedback.json \
  --suggested-denylist ../work/sam_noisy_prompts_review.json
```

Manual denylist suggestions require at least 10 human rejections over two
PDFs, with no human-confirmed positive. Model-only decisions never
automatically eliminate references.

After reviewing and updating each `*_batch_NNN.json`, measure **the actual
false-box burden** from those review decisions:

```bash
python scripts_sam_precision_report.py \
  --review-dir "$SAM_OUTPUT/review" \
  --proposals-dir "$SAM_OUTPUT" \
  --out "$SAM_OUTPUT/review_precision.json"
```

The report separates human acceptance/rejection from VLM-only or unattributed
decisions, includes human-review coverage and per-family, per-visual-group and
score-band precision proxies, and counts high-score false proposals. It
rejects duplicate candidate IDs so duplicate exports cannot inflate
precision. With `--proposals-dir`, it reconciles every candidate against
the original SAM JSON and reports candidate boxes per scanned page. A
**complete human-only review** is required before publishing an actual
false-boxes-per-scanned-page rate; partial reviews yield only a lower bound.
**It never reports recall:** missing devices are absent from
the candidate list and require a separate exhaustive human audit. A small or
selectively reviewed sample should not be presented as general model
precision. Review crop rendering now refuses ambiguous PDF filename matches
and, for newly produced SAM outputs, mismatched **full-file PDF SHA256**.
This catches timestamp-preserving edits and also permits identical PDFs
copied to a different location. SHA256 requires one bounded-memory sequential
read per source PDF before scanning and when preparing review crops.
If a project PDF was replaced, regenerate detections before reviewing.

**Still unverified:** actual pretrained SAM3.1 checkpoint inference,
accuracy, VRAM use and throughput on electrical drawings. The default uses
same-image visual exemplars, as required by SAM3. CI runs the complete
low-level geometry/DETR layers **and** a tiny randomly initialized vision
model through the actual shared-canvas scanner; neither predicts meaningful
electrical-device labels without pretrained weights. Validate detected true
devices, false-positive counts, modifier attachment, and missed devices on
manually audited real PDF pages before treating the optional scanner as production-quality.

### Self-hosted GPU acceptance before production use

**CPU integration validation:** GitHub CI runs the complete detector
suite, including grouping, switch template tags, a small randomly initialized
SAM3 vision model, geometry, DETR/scoring, page inference, OOM retries,
annotation conversion, review gates, and the newer SSL tests on the
combined branch. The SAM-specific workflow also imports
Transformers 5.20.1 and CPU PyTorch 2.6.0 / torchvision 0.21.0
(including `torchvision.ops.roi_align`). This does not load the
SAM 3.1 weights or establish actual visual precision.

Install on the **self-hosted** GPU host, using a
CUDA-enabled, *version-matched* torch and torchvision from the official
PyTorch selector, **before** installing detector dependencies:

```bash
cd ml/symbol-detector
# Install torch and torchvision together for this GPU's CUDA/driver first.
python -m pip install -r requirements-sam3.txt
python -m pytest -q tests

# Substitute local directories actually mounted on the host:
python scripts_run_sam3_pdfs.py --catalog-only \
  --neca-dir "$NECA_ROOT" --data-root "$BLUEPRINT_ROOT" \
  --out "$SAM_OUTPUT" \
  --visual-audit-out "$SAM_OUTPUT/neca_visual_groups.json"

# Smoke: up to TWO eligible electrical pages from one real PDF;
# the output is marked partial and has a distinct resume fingerprint.
python scripts_run_sam3_pdfs.py --scan-mode grouped \
  --neca-dir "$NECA_ROOT" --data-root "$BLUEPRINT_ROOT" \
  --subdirs "$DRAWING_SUBDIR" --out "$SAM_OUTPUT" \
  --limit-pdfs 1 --max-pages-per-pdf 2

# Inspect actual proposal boxes and VLM contact sheet:
python scripts_circuitnet_review_sheets.py render \
  --proposals-dir "$SAM_OUTPUT" --data-root "$BLUEPRINT_ROOT" \
  --out "$SAM_OUTPUT/review" --limit-pdfs 1

# AFTER humans confirm/reject each review item:
python scripts_sam_precision_report.py \
  --review-dir "$SAM_OUTPUT/review" \
  --proposals-dir "$SAM_OUTPUT" \
  --out "$SAM_OUTPUT/review_precision.json"
```

**Do not use these provisional detections as production-quality output until**
a weighted same-image SAM 3.1 run finishes
without an unsupported internal API, missing reference group, CUDA OOM,
or invalid PDF coordinates. Inspect grouped contact sheets for actual
devices, false positives, and modifier attachment. For a valid
performance comparison use the **same-image grouped path** with different
quality/score settings and `--no-switch-suffixes`; the old
`hierarchical` and `flat` modes rely on unsupported cross-image
feature transfer and are not an authoritative performance baseline.
A partially scanned PDF does not establish full-document recall.
The `--allow-missing-visual-groups` override is for diagnosis only:
the default requires every selected coarse silhouette to survive
reference screening. If there are no valid devices in the test PDF,
that is not sufficient evidence of recall.

### Phase-two detection training after SSL v3

The SSL reconstruction model provides a blueprint-specific YOLO26n-P2
**backbone and neck**, not a trained object detector. Phase two initializes a
new detection head from scratch for the active catalog device classes in the
training split and fine-tunes all trainable detection layers with MuSGD.
Check the checkpoint and evaluation sources before starting a GPU job:

```bash
BASE="$HOME/Projects/blueprint-symbols"
ls -lh "$BASE/work/best_pretrain/backbone.pt"
cd "$BASE/code"
"$BASE/.venv/bin/python" scripts_verify_ssl_transfer.py \
  "$BASE/work/best_pretrain/backbone.pt" --classes 6
```

Unreviewed proposals and incomplete real pages train only as **partial
positives** via `--allow-partial-training` (class-masked YOLO loss); boxes
with `verified_ground_truth=false` are never promoted to supervised targets.
Never set `PHASE2_ALLOW_UNVERIFIED=1` or pass `--allow-unverified-completeness`.

Validation and test come from fully reviewed pages in
`1_blueprints/evaluation/devices/*/*_labels.json` across at least 2
independent project groups (`annotation_completeness_verified=true` or
`verified_no_symbols=true`, with real reviewed positives in both splits).
Proven symbol-free walls-only backgrounds and optional `PHASE2_WALL_MANIFEST`
sources supplement background rejection, but do not replace fully supervised
real-negative training tiles. Missing real-negative tiles, overlapping projects
or empty held-out positives **fail closed** before GPU training starts.
Until such pages exist, `PHASE2_HOLDOUT_EVAL=1` explicitly scores on the
held-out pages of training drawings instead (1 in 4 verified pages, never
trained, checked the same way). Those scores compare runs with each other; they
are no evidence about drawings the model has never seen.
Device boxes drawn by a vision model (the Google Drive `review/` files) can
join training as positive-only pages: `scripts_import_drive_reviews.py` turns
chosen upload days of a Drive snapshot into pages, and
`PHASE2_EXTRA_ANNOTATIONS='DIR/*.json'` adds them. They never validate or test.
Look at random samples before choosing days: of the 2026-12-10 snapshot, the
2 to 4 December uploads (about 49,000 of 62,000 boxes) were mostly off the symbol.
Training-page fallback is diagnostic only. `remote/pull_best_model.sh`
requires an eligible real checkpoint with independent positive test reports;
diagnostic checkpoints can still be exported directly without promotion.

```bash
cd "$HOME/Projects/blueprint-symbols/code"
PHASE2_DRY_RUN=1 bash remote/run_phase2_train.sh
# Only after dry-run preflight passes:
systemd-run --user --unit=bps-phase2-v4 --collect \
  bash "$HOME/Projects/blueprint-symbols/code/remote/run_phase2_train.sh"
journalctl --user -fu bps-phase2-v4.service
```

The script writes to `work/phase2_v4/` by default, preserves incomplete
exports rather than deleting them (`rm -rf`), and defaults to batch 12,
512px tiles, and up to 300 epochs (`PHASE2_BATCH`, `PHASE2_EPOCHS`, `PHASE2_RUN_NAME`,
`PHASE2_WORK`). A prepared directory freezes the input inventory; preflight
rechecks annotation and image hashes, including held-out pages. Use a new
`PHASE2_WORK` after editing labels or changing data-preparation settings.
Older prepared manifests lacking holdout annotation hashes must be rebuilt.
For controlled training comparisons, keep `PHASE2_WORK` and seed fixed and use a
fresh `PHASE2_RUN_NAME`. `PHASE2_OPTIMIZER`, `PHASE2_LR0`, `PHASE2_REAL_PATIENCE`
and optional loss overrides (`PHASE2_FP_BOOST`, `PHASE2_HARD_NEG_TOPK`,
`PHASE2_HARD_NEG_TILE_CAP`, `PHASE2_REAL_BLANK_NEG_WEIGHT`,
`PHASE2_REAL_COMPLETE_FAR_NEG_WEIGHT`, `PHASE2_REAL_COMPLETE_POS_WEIGHT`,
`PHASE2_PARTIAL_WRONG_CLS_WEIGHT`) are recorded by the trainer. Full-page
metrics include per-device precision/recall, confusion, macro recall and disabled
classes at the selected cutoffs. Role-aware loss applies to complete as well as
partial exports. Checkpoint selection uses the better eligible global or
per-class operating point on selection pages; global threshold metrics remain
available separately. This prevents a high-confidence false positive from one
class from penalizing otherwise useful detections of every other class.
`PHASE2_TRAIN_SEED`, `PHASE2_NOMINAL_BATCH`,
`PHASE2_LR_FINAL_FACTOR` and `PHASE2_WARMUP_EPOCHS` configure the optimizer
schedule without changing the prepared data. The nominal batch defaults to
Ultralytics' 64 (gradient accumulation/weight decay), not the physical GPU batch.
Native loss gains can be varied through `PHASE2_BOX_GAIN`, `PHASE2_CLS_GAIN`,
and `PHASE2_DISTANCE_GAIN` (YOLO26's `dfl` parameter weights normalized L1 box
distances, not distribution focal loss). All existing role/hard-negative
weights are exposed as `PHASE2_*` overrides in the launcher.

Research-informed Phase 2 starting recipe (not a measured accuracy claim):

| Setting | New launcher default | Prior v4 |
| --- | --- | --- |
| Initialization | Own SSL backbone; optional supervised scratch | Own SSL backbone |
| Epoch cap | 300 | 200 |
| MuSGD initial LR | 0.003 | 0.0015 |
| Warmup / final LR factor | 3 / 0.01 | 3 / 0.01 |
| Physical / nominal batch | 12 / 64 (~60 after warmup) | 12 / 64 |
| Box / classification / distance gains | 7.5 / 0.5 / 6 | 7.5 / 0.5 / 1.5 |
| Online scale / translate | 0 / 0 | 0.5 / 0.05 |
| Warmup bias LR | 0 | Ultralytics default 0.1 |
| Real-eval patience | 12 evaluations | 8 evaluations |

The official YOLO26 supervised Objects365 pretraining stage used 150 epochs
at 640px, batch 128, MuSGD LR .01, distance gain 6, momentum .937 and weight
decay .0005. Its COCO stage is **not** a random-initialization recipe. Other
scratch-trained nano YOLO studies use 300 epochs and SGD LR .01 with smaller
physical batches. LR .003 is deliberately conservative for our effective
batch, P2 head and amplified role-aware classification gradients; it is not
a universal scaling law. Keep real-page early stopping and all role penalties.
Do not copy mosaic, mixup, flips or color jitter from natural-image training:
they can violate partial-label masks or change electrical symbol semantics.

With the same prepared `PHASE2_WORK`, run the default SSL initialization and
a supervised scratch control with `PHASE2_FROM_SCRATCH=1` and a distinct
`PHASE2_RUN_NAME`. The scratch control passes no weights and does not require a
pretrained checkpoint; all other training settings are identical. If explicitly
warm-starting an already trained detector, a smaller LR (e.g. .0015) may be
appropriate. To reproduce the prior recipe, override
`PHASE2_EPOCHS=200 PHASE2_LR0=0.0015 PHASE2_DISTANCE_GAIN=1.5
PHASE2_SCALE_AUG=0.5 PHASE2_TRANSLATE_AUG=0.05 PHASE2_REAL_PATIENCE=8`.
The bias warmup correction remains active. The default disables online
geometry because clipping labels without removing their ink creates false
negative training targets; prepared tiles already contain geometric variants.
For newly prepared tiles, skew preserves every label and uses transformed
corners; if any label would clip the warp is rejected. Cardinal NECA rotations
now follow the same CCW convention as wall normals. Regenerate composites and
tiles in a new `PHASE2_WORK` to benefit from those geometry corrections.

Training comparisons (hypotheses, not measured improvements):
- Keep prepared data, initialization (except the explicit scratch control),
  training seed and evaluation settings fixed. Use a fresh run name for each.
- Compare the prior recipe and new starting recipe. If the new recipe regresses,
  isolate LR and distance gain changes. Online geometry stays off by default.
  The hard-negative modulation cap applies per tile/class, not a mean across
  all catalog classes.
- The launcher enables `PHASE2_FAR_NEG_NORMALIZE=1`: verified far-background
  BCE is divided by physical tile count rather than assigned-positive mass.
  This removes the target-count dependence of blank-tile gradients and the
  corresponding one-to-one / one-to-many normalization mismatch, to FP16 cast
  precision. Near-GT, wrong-class and assigned-positive terms retain native
  normalization. `PHASE2_HARD_NEG_BONUS_GAMMA=1` gates only the mined extra
  weight by detached confidence, so cold top-k entries do not receive a fixed
  bonus. The ordinary BCE floor and verified masks remain. Set both to 0 to
  compare against the previous loss. The bonus setting has no effect when
  hard-negative mining is disabled. Downstream precision/recall still needs GPU validation.
- If recall is poor while blank-page FPs are low, test a lower
  `PHASE2_HARD_NEG_BASE_WEIGHT` (e.g. 0.25) without changing hard-negative
  boosts or partial-label masks. If FPs increase, reject the setting.
- Alternatively try `PHASE2_EASY_NEG_GAMMA=1` (default 0): focal-inspired
  attenuation of only non-mined, verified far-background gradients. Mined
  hard negatives, near-GT and wrong-class losses, and all positive gradients
  are unchanged. This is not standard Focal Loss on soft YOLO targets.
- If rare device recall is weak, try `PHASE2_CLASS_WEIGHT_POWER=0.5` (default
  0). Reuse the pinned Ultralytics `cls_pw` count and inverse-frequency
  weighting; the role-aware criterion limits its effect to positive entries
  and clamps the multiplier to [1, 3]. Do not amplify rare-class background
  penalties. This avoids a separate sampler or additional dataset generation.
- If localization recall is high but IoU is poor, compare the native
  box/distance gain ratio with the baseline. The published YOLO26n fine-tuning
  recipe uses 5.63/0.56/9.04 for box/cls/dfl; this is a candidate comparison,
  not a default for blueprint-specific training.
- Use full-page per-class metrics, location recall and blank FP counts;
  repeat promising runs at another seed before adopting settings.

References: [YOLO26 training recipe](https://docs.ultralytics.com/guides/yolo26-training-recipe),
[engineering schematic detection study](https://doi.org/10.3390/electronics15173785),
[Focal Loss](https://arxiv.org/abs/1708.02002),
[Equalization Loss v2](https://arxiv.org/abs/2012.08548),
[scratch-trained nano YOLO comparison](https://doi.org/10.3390/math14142634),
[YOLOv5 scratch settings](https://github.com/ultralytics/yolov5/blob/master/data/hyps/hyp.scratch-low.yaml),
[Rethinking ImageNet Pre-training](https://arxiv.org/abs/1811.08883).
The published schematic study used fully annotated single-supplier sheets
and COCO initialization; its results are not a direct benchmark for this
partial-label, blueprint-only detector.

Existing run directories are preserved: use a new run name when warm-starting.
Phase 1 SSL remains at 60 epochs × 8190 views (491,400 views, 35,100 updates at
batch 14). Its reconstruction objective differs from supervised detection;
retain MuSGD LR .005 until downstream accuracy establishes a better setting.
`SSL_LR` and `SSL_OPTIMIZER` allow controlled comparisons; preserve the largest
physical batch that fits since gradient accumulation does not increase the
BatchNorm sample count per forward pass.
SSL validation must be finite to update the best checkpoint if a validation
loader exists. Periodic backbone checkpoints use the same atomic, verified
metadata format as the best and last backbone checkpoints; logged LR refers
to the epoch just trained.
SSL warm-start verifies the complete model or exact backbone tensor map; SGD
and MuSGD both exclude the frozen Detect head. SSL aggregates detached metrics
on the device instead of synchronizing for each loss scalar; Phase 2 computes
near-GT anchor masks in bounded chunks to reduce dense-page peak memory.

Training completion still does not prove real-world precision or
recall; measure held-out per-class recall/precision, false positives per negative
page, and localization errors before app integration.

## Label store: labeling straight from the PDFs

Labels live in the `devices/` folder beside each drawing, next to its
extracted `*_DEVICES.json`: `1_blueprints/devices/<stem>_<sha12>/` for training
drawings and `1_blueprints/evaluation/devices/<stem>_<sha12>/` for evaluation
drawings (`annotator/label_store.py`; the store is the `1_blueprints` folder).
Agent batches are in `1_blueprints/devices/batches/`. Each folder holds:

- `document.json`: the source PDF, its hash, page count and pages to label;
- `<name>_labels.json`: every saved page of the PDF in one file, keyed by
  1-based PDF page (human, agent, model and imported boxes, and the pending
  DEVICES/SAM/CircuitNet/VLM-reviewed proposals, with what each source said
  about the device), plus a record of its sources. `scripts_unify_labels.py`
  builds it from every device JSON, older page files and other machines'
  labels; training reads pages from it directly (`<name>_labels.json#p12`);
- `images/`: pages rendered from the PDF on demand;
- `legend/`, `survey.json` and `outline.json`.

Photos are one-page `image` documents, kept in the folder's `images/` under
`1_blueprints/devices/`. The page format is the web annotator's `--pdf` format,
and `python -m annotator.web --pdf X.pdf` opens the same pages that agents and
the model labeled. `remote/sync.sh --blueprints` never mirrors label folders,
so it cannot delete the agents' work; `remote/push_labels.sh` sends the
laptop's verified pages, which replace the same pages on the training machine.

Vision-model agents propose boxes through `annotator/agent_cli.py`, which
they drive from the laptop with `remote/vlm_label.sh`. Their instructions are
in `annotator/VLM_LABELING.md`. A detector pre-labels pages with
`remote/run_model_labeling.sh`. Both save boxes as `unreviewed`, so
`dataset_manifest` ignores them until a human accepts them.

```
# on the remote: add new PDFs (text triage) and append them to agent batches
code/remote/update_label_store.sh
# one-time migration from the old page pool (done 2026-11-24)
PYTHONPATH=code .venv/bin/python code/scripts_build_label_store.py --store work/labels \
  --data-root data/blueprints_and_libraries --from-pool work/pool
# one-time move of the old flat store into the devices folders (copies only)
PYTHONPATH=code .venv/bin/python code/scripts_migrate_label_store.py \
  --from work/labels --to data/blueprints_and_libraries/1_blueprints --apply
# from the laptop: progress
remote/vlm_label.sh status data/blueprints_and_libraries/1_blueprints
```

A backup of the pool queue JSONs from before the migration is in
`work/pool/label_queue_json_backup_20261124.tgz`.
