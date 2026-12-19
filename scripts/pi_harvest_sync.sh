#!/usr/bin/env bash
# Pull the pool-board harvest results back into the main project data root and merge manifests.
# Board: pi-b (direct SSH; broker lease for pi-a is stale/unreachable).
set -u
BOARD=root@pi-b.netbird.selfhosted
WORK=/mnt/arm-pool/projects/home-max-.t3-worktrees-construction-calculator-t3-3f3482c8-15f6df7b65c6cfd8
LOCAL=/home/max/.t3/projects/construction-calculator/blueprints_and_libraries

echo "== board status =="
ssh -o BatchMode=yes -o ConnectTimeout=15 "$BOARD" \
  "cd $WORK && pgrep -c -f download_bid_portal; grep -c '^  \[OK' harvest.log" || echo "board unreachable"

echo "== pulling new PDFs =="
rsync -a --ignore-existing --info=stats1 \
  "$BOARD:$WORK/blueprints_and_libraries/1_blueprints/" "$LOCAL/1_blueprints/" 2>&1 | grep -E "transferred|total size" | head -2

echo "== pulling manifests =="
rsync -a "$BOARD:$WORK/blueprints_and_libraries/_download_logs/manifests/" "$LOCAL/_download_logs/manifests_board/" 2>&1 | tail -1

echo "== merging manifests (union by URL, laptop copy wins on conflicts) =="
python3 - "$LOCAL" <<'PY'
import json, sys
from pathlib import Path
root = Path(sys.argv[1])
for board_m in sorted((root / '_download_logs' / 'manifests_board').glob('*.json')):
    local_m = root / '_download_logs' / 'manifests' / board_m.name
    try:
        board = json.loads(board_m.read_text())
        local = json.loads(local_m.read_text()) if local_m.is_file() else {'items': []}
    except Exception as e:
        print(f'  skip {board_m.name}: {e}')
        continue
    local_by_key = {it.get('url') or it.get('file'): it for it in local.get('items', [])}
    added = 0
    for it in board.get('items', []):
        k = it.get('url') or it.get('file')
        if k not in local_by_key:
            local.setdefault('items', []).append(it); added += 1
    counts = {}
    ok_bytes = 0
    for it in local.get('items', []):
        counts[it.get('status', 'unknown')] = counts.get(it.get('status', 'unknown'), 0) + 1
        if it.get('status') in ('ok', 'existing'):
            ok_bytes += int(it.get('bytes') or 0)
    local['status_counts'] = counts
    local['downloaded_bytes'] = ok_bytes
    local['updated_at'] = 'merged from pi-b harvest'
    local_m.write_text(json.dumps(local, indent=2))
    if added:
        print(f'  {board_m.name}: +{added} items' if (added := added) else '')
print('merge done')
PY

echo "== final counts =="
find "$LOCAL/1_blueprints" -maxdepth 1 -name '*.pdf' | wc -l