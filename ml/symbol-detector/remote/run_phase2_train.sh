#!/usr/bin/env bash
# Phase 2: real labeled pages from the unified label store (human-verified
# boxes and verified page attestations, from the annotator and agent review) +
# wall-touching & free-space composited NECA/legend/harvested symbols on real
# architectural, walls-only, and dataset sheets, trained with YOLO26n-P2 MuSGD
# on our own SSL backbone. The detector learns exact catalog devices
# (switch.three_way, receptacle.duplex_gfci, ...), with class-masked partial
# supervision and fail-closed verified-real evaluation.
set -euo pipefail

BASE="${BLUEPRINT_BASE:-$HOME/Projects/blueprint-symbols}"
CODE="$BASE/code"
DATA="$BASE/data/blueprints_and_libraries"
LABELS="${BPS_LABELS_DIR:-$DATA/1_blueprints}"   # labels: devices/ beside each PDF
# Read from the folders when this runs (no index or manifest): labelled pages of
# $DATA/1_blueprints/*.pdf train; fully labelled pages of
# $DATA/1_blueprints/evaluation/*.pdf are validation and test.
# A new PHASE2_WORK for every run: composites and the prepared dataset are
# cached there and are not rebuilt when it already exists.
WORK="${PHASE2_WORK:-$BASE/work/phase2_v4}"
# The flagged pretrained backbone (remote/promote_pretrain.sh) is reused by
# every post-training run; set PHASE2_INIT_WEIGHTS or PRETRAIN_WEIGHTS to start
# from another SSL backbone or a Phase-2 detector checkpoint (best.pt).
PRETRAIN_WEIGHTS="${PRETRAIN_WEIGHTS:-$BASE/work/best_pretrain/backbone.pt}"
INIT_WEIGHTS="${PHASE2_INIT_WEIGHTS:-$PRETRAIN_WEIGHTS}"
# A supervised scratch baseline uses the same prepared data and loss. Do not
# silently substitute random weights when a checkpoint is missing.
PHASE2_FROM_SCRATCH="${PHASE2_FROM_SCRATCH:-0}"
case "$PHASE2_FROM_SCRATCH" in
  0) DEFAULT_RUN_NAME=phase2_mixed_ssl_v5 ;;
  1)
    if [[ -n "${PHASE2_INIT_WEIGHTS:-}" ]]; then
      echo "PHASE2_FROM_SCRATCH=1 conflicts with PHASE2_INIT_WEIGHTS" >&2
      exit 2
    fi
    DEFAULT_RUN_NAME=phase2_scratch_v5 ;;
  *) echo "PHASE2_FROM_SCRATCH must be 0 or 1" >&2; exit 2 ;;
esac
RUN_NAME="${PHASE2_RUN_NAME:-$DEFAULT_RUN_NAME}"
PHASE2_BATCH="${PHASE2_BATCH:-12}"
# YOLO26's supervised Objects365 stage used lr0=.01 at batch128, dfl=6.
# Smaller effective batch, P2 and role-weighted BCE warrant a conservative LR.
# 300 epochs is a cap, not a mandatory duration; real-page patience applies.
PHASE2_EPOCHS="${PHASE2_EPOCHS:-300}"
PHASE2_LR0="${PHASE2_LR0:-0.003}"
PHASE2_DISTANCE_GAIN="${PHASE2_DISTANCE_GAIN:-6.0}"
PHASE2_FAR_NEG_NORMALIZE="${PHASE2_FAR_NEG_NORMALIZE:-1}"
PHASE2_HARD_NEG_BONUS_GAMMA="${PHASE2_HARD_NEG_BONUS_GAMMA:-1}"
PHASE2_OPTIMIZER="${PHASE2_OPTIMIZER:-MuSGD}"
PHASE2_REAL_PATIENCE="${PHASE2_REAL_PATIENCE:-12}"
PHASE2_TRAIN_SEED="${PHASE2_TRAIN_SEED:-2026}"
PHASE2_NOMINAL_BATCH="${PHASE2_NOMINAL_BATCH:-64}"
PHASE2_LR_FINAL_FACTOR="${PHASE2_LR_FINAL_FACTOR:-0.01}"
PHASE2_WARMUP_EPOCHS="${PHASE2_WARMUP_EPOCHS:-3.0}"
PHASE2_REAL_BLANK_TILES="${PHASE2_REAL_BLANK_TILES:-64}"
PHASE2_REAL_COMPLETE_TILES="${PHASE2_REAL_COMPLETE_TILES:-64}"
PHASE2_VERIFIED_BLANK_PAGES="${PHASE2_VERIFIED_BLANK_PAGES:-150}"
PHASE2_REAL_EVAL_EVERY="${PHASE2_REAL_EVAL_EVERY:-5}"
PHASE2_REAL_EVAL_BLANK_PAGES="${PHASE2_REAL_EVAL_BLANK_PAGES:-1000}"     # every held-out page
PHASE2_REAL_EVAL_COMPLETE_PAGES="${PHASE2_REAL_EVAL_COMPLETE_PAGES:-1000}"
# Shape prior: a soft box-term reward for assigned positives that hold their
# device class's ideal aspect (a 2x2 troffer square, a 2x4 twice as long),
# rotation-independent, so a 2x4 drawn either way round is on-shape. Opt-in,
# and inert without an ideal-aspect table: PHASE2_SHAPE_PRIOR_WEIGHT=0 (the
# default) leaves every previous run bit-identical, and BPS_SHAPE_PRIORS must
# point at a priors JSON (scripts_build_shape_priors.py writes
# $WORK/../work/shape_priors.json; it also serves real-page shape scoring).
PHASE2_SHAPE_PRIOR_WEIGHT="${PHASE2_SHAPE_PRIOR_WEIGHT:-0}"
# Ideal-aspect table for the shape-prior term (and real-page shape scoring);
# unset keeps every run as it is (the loss term then has no trusted ideal).
[[ -n "${BPS_SHAPE_PRIORS:-}" ]] && export BPS_SHAPE_PRIORS || true
# Composite symbol sizes in page px (150 DPI, as inference sees them): real
# devices reach ~115 px, so PHASE2_LARGE_SHARE of symbols are drawn at
# PHASE2_LARGE_PX..PHASE2_MAX_PX.
PHASE2_MIN_PX="${PHASE2_MIN_PX:-20}"
PHASE2_MAX_PX="${PHASE2_MAX_PX:-140}"
PHASE2_LARGE_PX="${PHASE2_LARGE_PX:-90}"
PHASE2_LARGE_SHARE="${PHASE2_LARGE_SHARE:-0.35}"
# Unlabelled hard negatives (dashed match lines, wall stubs, bars, columns,
# concentric circles, trees, dimension text) per composite on attested
# symbol-free backgrounds; 0 = off.
PHASE2_DISTRACTORS_PER_PAGE="${PHASE2_DISTRACTORS_PER_PAGE:-16}"
# The export already samples symbol size and position. RandomPerspective can
# paint dark borders and drop clipped labels without erasing their remaining ink.
# Keep geometry disabled by default; nonzero overrides are experimental.
PHASE2_SCALE_AUG="${PHASE2_SCALE_AUG:-0.0}"
PHASE2_TRANSLATE_AUG="${PHASE2_TRANSLATE_AUG:-0.0}"
# By default validation and test must be fully labelled evaluation drawings.
# PHASE2_HOLDOUT_EVAL=1 scores on the held-out pages of training drawings
# instead (1 in 4 verified pages, never trained); val/test tiles are then
# synthetic. It is no evidence about drawings the model has never seen.
case "${PHASE2_HOLDOUT_EVAL:-0}" in
  0) PREPARE_EVAL_ARGS=(--require-real-eval); READINESS_EVAL_ARGS=(); EVAL_FRACTION=0.14 ;;
  # Synthetic val/test tiles only monitor training, so hold few of them back.
  1) PREPARE_EVAL_ARGS=(); READINESS_EVAL_ARGS=(--holdout-eval); EVAL_FRACTION=0.04 ;;
  *) echo "PHASE2_HOLDOUT_EVAL must be 0 or 1" >&2; exit 2 ;;
esac
PY="$BASE/.venv/bin/python"

export PYTHONPATH="$CODE"
export PYTHONUNBUFFERED=1
cd "$CODE"
mkdir -p "$WORK"

# One seed picks every composite, tile and variant. A new PHASE2_WORK gets a
# new seed (derived from its path), so a new run re-samples the data; the
# seed is kept in $WORK/phase2_seed, so re-running the same PHASE2_WORK (or
# any run with the same PHASE2_SEED) rebuilds exactly the same data.
SEED_FILE="$WORK/phase2_seed"
if [[ -s "$SEED_FILE" ]]; then
  SAVED_SEED="$(cat "$SEED_FILE")"
  if [[ -n "${PHASE2_SEED:-}" && "$PHASE2_SEED" != "$SAVED_SEED" ]]; then
    echo "PHASE2_SEED=$PHASE2_SEED but $WORK was built with seed $SAVED_SEED; use a new PHASE2_WORK." >&2
    exit 2
  fi
  PHASE2_SEED="$SAVED_SEED"
elif [[ -z "${PHASE2_SEED:-}" && -d "$WORK/composited_neca" ]]; then
  PHASE2_SEED=2026          # built before per-run seeds: keep its fixed seed
elif [[ -z "${PHASE2_SEED:-}" ]]; then
  PHASE2_SEED=$(( $(printf '%s' "$WORK" | cksum | cut -d' ' -f1) % 1000000000 ))
fi
if ! [[ "$PHASE2_SEED" =~ ^[0-9]+$ ]]; then
  echo "PHASE2_SEED must be a non-negative integer: $PHASE2_SEED" >&2
  exit 2
fi
echo "$PHASE2_SEED" > "$SEED_FILE"
echo "data seed: $PHASE2_SEED ($SEED_FILE)"

if [[ "${PHASE2_ALLOW_UNVERIFIED:-0}" != "0" ]]; then
  echo 'ERROR: PHASE2_ALLOW_UNVERIFIED is forbidden. Use class-masked --allow-partial-training.' >&2
  exit 2
fi
INIT_ARGS=()
if [[ "$PHASE2_FROM_SCRATCH" == "1" ]]; then
  echo "=== [1/6] Random initialization (no checkpoint transfer) ==="
else
  if [[ ! -s "$INIT_WEIGHTS" ]]; then
    echo "Missing fresh SSL or Phase-2 checkpoint: $INIT_WEIGHTS" >&2
    exit 2
  fi
  echo "=== [1/6] VERIFY CHECKPOINT TRANSFER BEFORE EXPENSIVE DATA PREP ==="
  "$PY" scripts_verify_ssl_transfer.py "$INIT_WEIGHTS" --classes 6
  INIT_ARGS=(--weights "$INIT_WEIGHTS")
fi

echo "=== [2/6] LABEL STORE: PAGES WITH VERIFIED LABELS ==="
PYTHONPATH="$CODE" "$PY" - "$LABELS" "$DATA" <<'PY'
import sys
from pathlib import Path
from annotator import label_store
from blueprint_symbols.label_schema import read_page

pages = label_store.labeled_pages(Path(sys.argv[1]), data_root=Path(sys.argv[2]))
complete = [p for p in pages["evaluation"]
            if read_page(p).get("annotation_completeness_verified") is True
            or read_page(p).get("verified_no_symbols") is True]
print(f"{len(pages['train'])} training pages (1_blueprints/*.pdf); "
      f"{len(pages['holdout'])} held out of training for the real-page test; "
      f"{len(pages['evaluation'])} evaluation pages (1_blueprints/evaluation), "
      f"{len(complete)} fully labelled -> validation/test")
if len(complete) == 0:
    print("0 fully labelled pages in 1_blueprints/evaluation; "
          "strict Phase 2 training requires reviewed evaluation projects.")
PY

# Backgrounds: real training-PDF pages stay dominant (~62%). Walls-only pages
# (walls drawn from ArchCAD/FloorPlanCAD line labels, rendered wall layouts)
# are proven symbol-free, so their composites are completely labelled. Other
# dataset images may hold symbols: positive-only unless listed in
# $DATA/symbol_free_images.txt.
# Verified-blank backgrounds are the label store's TRAIN pages marked "no
# target symbols on this page" (never held-out or evaluation pages), spread
# over documents (a document's share grows with the square root of its
# pages), and the export caps each document's real blank tiles. MORE
# NON-ELECTRICAL BLANK SHEETS come only from labelling: in the annotator,
# open architectural / landscape / civil / plumbing / ADA-detail sheets of
# training drawings ($DATA/1_blueprints/*.pdf) and mark them "no target
# symbols on this page". Each such page joins the next run as a real blank
# page, a composite background and a hard-negative mining page.
# Symbol-library crops cut from held-out or evaluation pages are dropped.
echo "=== [3/6] COMPOSITE DEVICES: NECA 100-2013 GLYPHS + LEGEND-SHEET AND CAD-LIBRARY CROPS + CROPS OF VERIFIED LABELS ON TRAINING-PDF, WALLS-ONLY AND DATASET PAGES ==="
if [[ ! -d "$WORK/composited_neca" ]]; then
  "$PY" scripts_composite_neca_svg.py \
    --neca-dir "$DATA/2_component_libraries/neca_100_2013_svgs/NECA_100_Vector_Library" \
    --label-store "$LABELS" --data-root "$DATA" \
    --symbol-library "$DATA/2_component_libraries/legend_symbol_crops" \
    --symbol-library "$DATA/2_component_libraries/harvested_symbols" \
    --symbol-library "$DATA/2_component_libraries/blueprint_legend_crops" \
    --symbol-library "$DATA/2_component_libraries/synthetic_catalog_symbols" \
    --verified-blank-pages "$PHASE2_VERIFIED_BLANK_PAGES" \
    --background-pages "${PHASE2_BACKGROUND_PAGES:-30}" \
    --walls-only-pages "${PHASE2_WALLS_ONLY_PAGES:-120}" \
    --layouts-dir "$BASE/work/pool/background_layouts" \
    --dataset-pages "${PHASE2_DATASET_PAGES:-0}" \
    --page-hash-cache "$BASE/work/pdf_page_hashes.sqlite" \
    --output "$WORK/composited_neca" \
    --copies 1 \
    --per-page 24 \
    --wall-fraction 0.60 \
    --min-px "$PHASE2_MIN_PX" \
    --max-px "$PHASE2_MAX_PX" \
    --large-px "$PHASE2_LARGE_PX" \
    --large-share "$PHASE2_LARGE_SHARE" \
    --distractors-per-page "$PHASE2_DISTRACTORS_PER_PAGE" \
    --preview 5 \
    --seed "$PHASE2_SEED"
fi
if ! compgen -G "$WORK/composited_neca/*.json" >/dev/null; then
  echo "No composited NECA symbol annotations in $WORK/composited_neca" >&2
  exit 2
fi

ANNOTATIONS=("$WORK/composited_neca/*.json")
# Optional positive-only pages with model-drawn boxes (quoted glob), written by
# scripts_import_drive_reviews.py. They train, and never validate or test.
if [[ -n "${PHASE2_EXTRA_ANNOTATIONS:-}" ]]; then
  if ! compgen -G "$PHASE2_EXTRA_ANNOTATIONS" >/dev/null; then
    echo "No pages match PHASE2_EXTRA_ANNOTATIONS=$PHASE2_EXTRA_ANNOTATIONS" >&2
    exit 2
  fi
  ANNOTATIONS+=("$PHASE2_EXTRA_ANNOTATIONS")
fi
# Optional reviewed zero-symbol sources: script verifies every target family,
# retaining truly empty negatives AND synthetic-inserted positive variants.
if [[ -n "${PHASE2_WALL_MANIFEST:-}" ]]; then
  if [[ ! -f "$PHASE2_WALL_MANIFEST" ]]; then
    echo "Verified wall manifest not found: $PHASE2_WALL_MANIFEST" >&2
    exit 2
  fi
  if [[ ! -d "$WORK/composited_verified_walls" ]]; then
    "$PY" scripts_generate_phase2_wall_only.py \
      "$PHASE2_WALL_MANIFEST" "$WORK/composited_verified_walls" \
      --neca-root "$DATA/2_component_libraries/neca_100_2013_svgs/NECA_100_Vector_Library" \
      --copies 8 --empty-fraction 0.30 --max-symbols 32
  fi
  ANNOTATIONS+=("$WORK/composited_verified_walls/*.json")
fi

# Optional hard negatives: PHASE2_HARD_NEGATIVES=<path to windows JSON>.
# If the file does not exist and PHASE2_MINE_WEIGHTS names a checkpoint
# (e.g. the previous run's best.pt), it is mined first: tiled inference over
# the verified-blank TRAIN pages (never held-out or evaluation pages), every
# detection >= PHASE2_MINE_FLOOR becomes a 512 px window. The export turns
# each window into PHASE2_HARD_NEGATIVE_VARIANTS (default 4) verified-empty
# training tiles. Only a fresh prepare (new PHASE2_WORK) reads it.
if [[ -n "${PHASE2_HARD_NEGATIVES:-}" ]]; then
  if [[ ! -s "$PHASE2_HARD_NEGATIVES" ]]; then
    if [[ -z "${PHASE2_MINE_WEIGHTS:-}" ]]; then
      echo "PHASE2_HARD_NEGATIVES=$PHASE2_HARD_NEGATIVES does not exist; set PHASE2_MINE_WEIGHTS to mine it." >&2
      exit 2
    fi
    echo "=== [3b/6] MINE HARD NEGATIVES WITH $PHASE2_MINE_WEIGHTS ==="
    "$PY" scripts_mine_hard_negatives.py "$PHASE2_MINE_WEIGHTS" \
      --label-store "$LABELS" --data-root "$DATA" \
      --output "$PHASE2_HARD_NEGATIVES" \
      --floor "${PHASE2_MINE_FLOOR:-0.05}"
  fi
  export PHASE2_HARD_NEGATIVES
  export PHASE2_HARD_NEGATIVE_VARIANTS="${PHASE2_HARD_NEGATIVE_VARIANTS:-4}"
  echo "hard negatives: $PHASE2_HARD_NEGATIVES (${PHASE2_HARD_NEGATIVE_VARIANTS} variants per window)"
else
  unset PHASE2_HARD_NEGATIVES
fi

echo "=== [4/6] PREPARE CLASS-MASKED, BUILDING-ISOLATED YOLO DATASET (REAL + NECA COMPOSITED) ==="
# Scale: pages are rendered at 150 DPI (annotator, label store), where device
# symbols measure ~24-115 px. Validation/test tile each page at that native
# resolution (--eval-scales 1), like full-page inference; downscaled scales
# (2, 4, 8, 16) only shrank a 32 px symbol to 16, 8, 4 and 2 px. Training
# tiles stay within 0.6-2.2 source px per model px (scripts_export_yolo_tiles
# PIXEL_BANDS / TRAIN_SCALE_LIMITS). The overlap (192 px) exceeds the largest
# symbols, so every symbol is whole in at least one tile.
# Pages not marked "every symbol labeled" are POSITIVE-ONLY and train with
# class-masked loss so unlabelled symbols are never taught as background.
if [[ ! -f "$WORK/prepared/yolo/data.yaml" ]]; then
  if [[ -d "$WORK/prepared" ]] && [[ -n "$(ls -A "$WORK/prepared")" ]]; then
    echo "Incomplete previous export exists at $WORK/prepared; inspect/move it manually, never delete it implicitly." >&2
    exit 2
  fi
  "$PY" scripts_prepare_training_data.py \
    --label-store "$LABELS" --data-root "$DATA" \
    --annotations "${ANNOTATIONS[@]}" \
    --output "$WORK/prepared" \
    --train-tiles-per-page 18 \
    --train-variants 3 \
    --real-blank-tiles-per-page "$PHASE2_REAL_BLANK_TILES" \
    --real-complete-tiles-per-page "$PHASE2_REAL_COMPLETE_TILES" \
    --real-blank-negative-fraction "${PHASE2_REAL_BLANK_NEG_FRACTION:-0.85}" \
    --real-complete-negative-fraction "${PHASE2_REAL_COMPLETE_NEG_FRACTION:-0.85}" \
    --val-fraction "${PHASE2_VAL_FRACTION:-$EVAL_FRACTION}" \
    --test-fraction "${PHASE2_TEST_FRACTION:-$EVAL_FRACTION}" \
    --eval-scales 1 \
    --eval-overlap 192 \
    --seed "$PHASE2_SEED" \
    "${PREPARE_EVAL_ARGS[@]}" --require-independent-test \
    --allow-partial-training
fi

echo "=== [5/6] VERIFY EXPORT, HELD-OUT READINESS, AND NEGATIVE-TILE MASKS ==="
"$PY" scripts_phase2_readiness.py --prepared-manifest "$WORK/prepared/source_manifest.json" \
  "${READINESS_EVAL_ARGS[@]}"
"$PY" scripts_verify_yolo_export.py "$WORK/prepared/yolo"
"$PY" scripts_preflight_training.py "$WORK/prepared/source_manifest.json"
"$PY" scripts_phase2_readiness.py --training-yaml "$WORK/prepared/yolo/data.yaml"

echo "=== [6/6] VERIFY DYNAMIC-CLASS CHECKPOINT TRANSFER, THEN TRAIN YOLO26N-P2 ==="
# One class per catalog device that occurs in the training split.
NCLASSES=$("$PY" -c "import json,sys; print(len(json.load(open(sys.argv[1]))['class_ids']))" "$WORK/prepared/source_manifest.json")
echo "device classes: $NCLASSES"
if [[ "$PHASE2_FROM_SCRATCH" == "0" ]]; then
  "$PY" scripts_verify_ssl_transfer.py "$INIT_WEIGHTS" --data-yaml "$WORK/prepared/yolo/data.yaml"
fi
# No flips: a mirrored tile shows mirrored text and arrows (S3, GFI, WP, exit
# arrows) that never occur in drawings. Rotation is done per device class in
# the export (catalog "augmentation": 90/270 for all, 180 for purely graphic
# symbols), so Ultralytics' own rotation stays off.
TRAIN_ARGS=(
  "$WORK/prepared/yolo/data.yaml"
  "${INIT_ARGS[@]}"
  --imgsz 512 --batch "$PHASE2_BATCH" --epochs "$PHASE2_EPOCHS"
  --optimizer "$PHASE2_OPTIMIZER" --lr0 "$PHASE2_LR0" \
  --real-patience "$PHASE2_REAL_PATIENCE"
  --seed "$PHASE2_TRAIN_SEED" --nominal-batch "$PHASE2_NOMINAL_BATCH"
  --lr-final-factor "$PHASE2_LR_FINAL_FACTOR" --warmup-epochs "$PHASE2_WARMUP_EPOCHS"
  --fliplr 0 --flipud 0 --scale "$PHASE2_SCALE_AUG" --translate "$PHASE2_TRANSLATE_AUG"
  --real-eval-every "$PHASE2_REAL_EVAL_EVERY"
  --real-eval-manifest "$WORK/prepared/source_manifest.json"
  --real-eval-blank-pages "$PHASE2_REAL_EVAL_BLANK_PAGES"
  --real-eval-complete-pages "$PHASE2_REAL_EVAL_COMPLETE_PAGES"
  --workers 2 --project "$WORK/runs"
  --name "$RUN_NAME"
)
# Reusing a prepared dataset is safe; overwriting an existing training run is not.
# A warm-start is a new run, not an optimizer-state resume.
if [[ "${PHASE2_DRY_RUN:-0}" != "1" && -e "$WORK/runs/$RUN_NAME" ]]; then
  echo "Training run already exists: $WORK/runs/$RUN_NAME; choose a fresh PHASE2_RUN_NAME." >&2
  exit 2
fi
# Optional loss overrides for controlled comparisons; omitted values retain
# the Python trainer's tested defaults.
for pair in \
  PHASE2_CLASS_WEIGHT_POWER:class-weight-power \
  PHASE2_EASY_NEG_GAMMA:easy-neg-gamma \
  PHASE2_FAR_NEG_NORMALIZE:far-neg-normalize \
  PHASE2_HARD_NEG_BONUS_GAMMA:hard-neg-bonus-gamma \
  PHASE2_BOX_GAIN:box-gain \
  PHASE2_CLS_GAIN:cls-gain \
  PHASE2_DISTANCE_GAIN:distance-gain \
  PHASE2_FP_BOOST:fp-boost \
  PHASE2_HARD_NEG_MINING:hard-neg-mining \
  PHASE2_HARD_NEG_BASE_WEIGHT:hard-neg-base-weight \
  PHASE2_HARD_NEG_TOPK:hard-neg-topk \
  PHASE2_HARD_NEG_TILE_CAP:hard-neg-tile-cap \
  PHASE2_REAL_BLANK_NEG_WEIGHT:real-blank-neg-weight \
  PHASE2_REAL_COMPLETE_FAR_NEG_WEIGHT:real-complete-far-neg-weight \
  PHASE2_REAL_COMPLETE_POS_WEIGHT:real-complete-pos-weight \
  PHASE2_REAL_COMPLETE_NEAR_NEG_WEIGHT:real-complete-near-neg-weight \
  PHASE2_REAL_COMPLETE_WRONG_CLS_WEIGHT:real-complete-wrong-cls-weight \
  PHASE2_SYNTHETIC_COMPLETE_NEG_WEIGHT:synthetic-complete-neg-weight \
  PHASE2_SYNTHETIC_COMPLETE_WRONG_CLS_WEIGHT:synthetic-complete-wrong-cls-weight \
  PHASE2_PARTIAL_WRONG_CLS_WEIGHT:partial-wrong-cls-weight \
  PHASE2_SHAPE_PRIOR_WEIGHT:shape-prior-weight; do
  var="${pair%%:*}"
  flag="${pair#*:}"
  if [[ -n "${!var:-}" ]]; then
    TRAIN_ARGS+=("--$flag" "${!var}")
  fi
done
if [[ "${PHASE2_DRY_RUN:-0}" == "1" ]]; then
  "$PY" scripts_train_ultralytics.py "${TRAIN_ARGS[@]}"
  echo "Preflight passed; PHASE2_DRY_RUN=1 did not train."
  exit 0
fi
exec "$PY" scripts_train_ultralytics.py "${TRAIN_ARGS[@]}" --run
