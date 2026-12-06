#!/usr/bin/env bash
# Sync ml/symbol-detector/ into an isolated temporary sandbox on the remote
# GPU workstation, execute CPU and/or GPU+real-data test suites, and remove
# temporary sandbox files on exit (unless KEEP_REMOTE_SANDBOX=1).
#
# Usage:
#   bash remote/run_remote_tests.sh [--mode cpu|gpu|all]
#   bash remote/run_remote_tests.sh [cpu|gpu|all]
set -euo pipefail

MODE="all"
while (($#)); do
  case "$1" in
    --mode)
      if (($# < 2)); then
        echo "Missing argument for --mode" >&2
        exit 2
      fi
      MODE="$2"
      shift 2
      ;;
    --mode=*)
      MODE="${1#--mode=}"
      shift
      ;;
    cpu|gpu|all)
      MODE="$1"
      shift
      ;;
    -h|--help)
      echo "Usage: $0 [--mode cpu|gpu|all | cpu|gpu|all]"
      exit 0
      ;;
    *)
      echo "Unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

case "$MODE" in
  cpu|gpu|all) ;;
  *)
    echo "Invalid mode '$MODE' (expected cpu, gpu, or all)" >&2
    exit 2
    ;;
esac

REMOTE_HOST="${REMOTE_HOST:-max@192.168.1.30}"
REMOTE_BASE="${REMOTE_BASE:-/home/max/Projects/blueprint-symbols}"
REMOTE_SANDBOX="${REMOTE_SANDBOX:-$REMOTE_BASE/work/_test_code_sandbox}"
KEEP_REMOTE_SANDBOX="${KEEP_REMOTE_SANDBOX:-0}"

# GPU and full runs touch a single RTX 2060 and delete sandbox directories, so
# serialize them across concurrent agents with an exclusive lock. CPU-only runs
# stay lock-free.
if [[ "$MODE" != "cpu" ]]; then
  LOCK_FILE="${REMOTE_TESTS_LOCK:-/tmp/bps_remote_tests.lock}"
  exec 9>"$LOCK_FILE"
  if ! flock -w 3600 9; then
    echo "Timed out waiting for $LOCK_FILE (another remote gpu/all run is active)" >&2
    exit 1
  fi
fi

# Unique pytest basetemp per sandbox so concurrent runs cannot clobber each other.
SANDBOX_TAG="$(basename "$REMOTE_SANDBOX")"
REMOTE_BASETEMP="/tmp/bps_pytest_tmp_${SANDBOX_TAG}"

if [[ -z "$REMOTE_SANDBOX" || "$REMOTE_SANDBOX" == "/" || "$REMOTE_SANDBOX" == "$REMOTE_BASE" || "$REMOTE_SANDBOX" == "$REMOTE_BASE/work" ]]; then
  echo "Refusing unsafe REMOTE_SANDBOX path: $REMOTE_SANDBOX" >&2
  exit 2
fi

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

FREE_KB="$(ssh "$REMOTE_HOST" "df -Pk $(printf '%q' "$REMOTE_BASE") | awk 'NR==2 {print \$4}'")"
if ! [[ "$FREE_KB" =~ ^[0-9]+$ ]] || (( FREE_KB < 2097152 )); then
  echo "Insufficient remote free space under $REMOTE_BASE: ${FREE_KB:-unknown} KB (< 2097152 KB required)" >&2
  exit 1
fi

cleanup() {
  if [[ "$KEEP_REMOTE_SANDBOX" != "1" ]]; then
    ssh "$REMOTE_HOST" "rm -rf -- $(printf '%q' "$REMOTE_SANDBOX") $(printf '%q' "$REMOTE_BASETEMP")" >/dev/null 2>&1 || true
  else
    echo "KEEP_REMOTE_SANDBOX=1: preserved $REMOTE_HOST:$REMOTE_SANDBOX and $REMOTE_BASETEMP"
  fi
}
trap cleanup EXIT

ssh "$REMOTE_HOST" "mkdir -p $(printf '%q' "$REMOTE_SANDBOX")"

rsync -az --delete \
  --exclude '.git' \
  --exclude '__pycache__' \
  --exclude '.pytest_cache' \
  --exclude '/work' \
  --exclude '/data' \
  --exclude '/incoming' \
  --exclude '*.pt' \
  --exclude '*.onnx' \
  --exclude '*.tmp' \
  "$HERE/" "$REMOTE_HOST:$REMOTE_SANDBOX/"

if [[ "$MODE" == "cpu" || "$MODE" == "all" ]]; then
  echo "=== [remote] CPU checks + pytest ==="
  ssh "$REMOTE_HOST" 'bash -s' -- "$REMOTE_SANDBOX" "$REMOTE_BASE" "$REMOTE_BASETEMP" <<'EOF'
set -euo pipefail
REMOTE_SANDBOX="$1"
REMOTE_BASE="$2"
REMOTE_BASETEMP="$3"
export PYTHONPATH="$REMOTE_SANDBOX"
cd "$REMOTE_SANDBOX"
"$REMOTE_BASE/.venv/bin/python" -m compileall -q blueprint_symbols annotator adapters tests scripts_*.py
for s in remote/*.sh; do
  bash -n "$s"
done
"$REMOTE_BASE/.venv/bin/python" -m pytest -q --basetemp="$REMOTE_BASETEMP" tests
EOF
fi

if [[ "$MODE" == "gpu" || "$MODE" == "all" ]]; then
  echo "=== [remote] GPU + real-data acceptance tests ==="
  ssh "$REMOTE_HOST" 'bash -s' -- "$REMOTE_SANDBOX" "$REMOTE_BASE" "$REMOTE_BASETEMP" <<'EOF'
set -euo pipefail
REMOTE_SANDBOX="$1"
REMOTE_BASE="$2"
REMOTE_BASETEMP="$3"
export PYTHONPATH="$REMOTE_SANDBOX"
cd "$REMOTE_SANDBOX"
"$REMOTE_BASE/.venv/bin/python" -m pytest -v --basetemp="$REMOTE_BASETEMP" \
  -m "gpu or real_data" --run-gpu \
  --real-data-root "$REMOTE_BASE/data/blueprints_and_libraries" \
  --real-work-root "$REMOTE_BASE/work" \
  tests
EOF
fi
