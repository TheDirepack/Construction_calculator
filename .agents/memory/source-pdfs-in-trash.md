---
name: source-pdfs-in-trash
description: "Where symbol-detector source documents and labels live (label store, flattened PDFs, pool-only copies); check for single-copy data before deleting"
metadata:
  node_type: memory
  type: project
  originSessionId: ae5c5e05-5174-4f81-a98f-aec3237baf51
  modified: 2026-11-26T14:19:25.962Z
---

Labeling works straight from PDFs since 2026-11-24. Human, agent and model labels share one format (`blueprint_symbols/label_schema.py`), and training reads store pages via `--label-store`.

**Since 2026-11-25 (user's choice), labels live in the devices folder beside each drawing**: `1_blueprints/devices/<stem>_<sha12>/` and `1_blueprints/evaluation/devices/<stem>_<sha12>/`. **Since 2026-11-26 (user's choice): ONE `<prefix>_labels.json` per PDF holds every page and every source** (human, agent, model, DEVICES/SAM/CircuitNet proposals as pending). The user reviews, approves and rejects by hand; agent pages may be overwritten. Old page files are moved into `page_files_converted/`. `scripts_merge_labels.py --apply` merges sources; backups go to work/merge_backups. Remote agent pages were pulled read-only to work/remote_labels on 2026-11-26. The folder also holds document.json, legend/, survey.json, and images/. The store argument is the `1_blueprints` folder. Batches and the scan memory are in `1_blueprints/devices/`. `BPS_LABELS_DIR` still selects a flat store. The labeler opens only PDFs directly in `1_blueprints/` and `evaluation/`.
- Laptop: 3 documents (22 training pages) were copied from `ml/symbol-detector/work/labels` on 2026-11-25. The old store was kept; I did not delete it.
- Training box: as of 2026-11-25 it still has the old `work/labels`, which holds the agent and model proposals. It needs the new code synced and then `scripts_migrate_label_store.py --from work/labels --to data/blueprints_and_libraries/1_blueprints --apply`. Until then the remote scripts' new defaults point at empty devices folders.
- `remote/sync.sh --blueprints` excludes the label folders, so a mirror cannot delete the agents' labels.

Source PDFs sit flattened and renamed in `blueprints_and_libraries/1_blueprints/` (laptop) = `data/blueprints_and_libraries/1_blueprints/` (remote). They are matched by normalized filename (`vlm_tools.find_pdf`).

Single-copy data:
- `user_scans/njatc_manufacturing_plant.pdf` was lost; it was rebuilt from 49 pool rasters on 2026-11-24. The user values it as a scan-distortion example, not as a top labeling priority.
- Field photo originals are only on the laptop (`blueprints_and_libraries/field_plans_album_1` and `field_panels_album_2`), rsynced to the remote 2026-11-24.
- Pool-only rasters were copied to remote `data/.../_recovered_from_pool/`.
- 4_archives exists only on the laptop.
- On 2026-11-24 I deleted pool `reserve` and `negative`. That lost ~116 raster pages that had no other copy (library_of_congress, wikimedia, etc.). /home has no snapper snapshots.

**Why:** the pool was the only copy of several sources, and nobody had recorded that.

**How to apply:** before deleting any derived data, check whether its original still exists anywhere (both machines). The pool's `label_queue`, `background` and `background_layouts` are still read by SSL pretraining and phase-2 compositing. See [[symbol-detector-data]].
