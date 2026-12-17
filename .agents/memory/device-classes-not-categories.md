---
name: device-classes-not-categories
description: Symbol detector trains on exact catalog devices (family.variant); the device catalog JSON is the single source of truth for every module
metadata:
  node_type: memory
  type: feedback
  originSessionId: ae5c5e05-5174-4f81-a98f-aec3237baf51
  modified: 2026-11-25T02:27:40.597Z
---

The symbol detector's training classes are the exact catalog devices, written `family.variant` (e.g. `switch.three_way`). Categories and coarse classes play no part in training. `annotator/electrical_device_catalog.json` is the one source of truth for what every symbol is: devices, aliases (NECA glyph names, DEVICES.json types) and names that are not devices. Every module reads it through `blueprint_symbols/label_schema.py`.

**Why:** the user said training "shouldn't be caring about category… it should just be the final device type. The full thing", and that there should be one file as the source of truth for every module (2026-11-24).

**How to apply:** never add per-module class lists or mapping tables. Put new names and aliases in the catalog. Boxes without a catalog device become ignore regions, never a made-up class. Related: [[source-pdfs-in-trash]], [[symbol-detector-data]].
