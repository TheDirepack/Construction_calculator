---
name: device-class-decisions
description: "User's rules for symbol-detector device classes (one name per device, no wall/ceiling variants, receptacle defaults, emergency variants)"
metadata:
  node_type: memory
  type: feedback
  originSessionId: fea69b56-a7a4-45ef-b69f-d3d0c338e08d
  modified: 2026-11-26T16:23:45.935Z
---

On 2026-11-26 the user ruled that the annotator's device list (`annotator/electrical_device_catalog.json`) is the one set of classes. Every source (DEVICES, SAM, CircuitNet, VLM, agents, model, training) must use it. Two names for one device "would just cause issues."

- **No separate wall- or ceiling-mounted versions, EXCEPT occupancy sensors.** Occupancy sensors are split into ceiling and wall mounts, each wired or wireless, plus plain versions for an unknown mount. wall_corner merges into wall.
- **Other wall/ceiling versions were merged:** Exit sign wall/ceiling, smoke detector ceiling, horn/strobe, strobe and speaker/strobe wall/ceiling, data and speaker wall/ceiling were all merged. The catalog's `naming.renamed` maps the old ids.
- **Folded together:** linear_strip into strip_luminaire.
- **Kept separate:**
  - luminaire wall_mounted vs wall_sconce
  - downlight vs recessed_downlight
  - switch.occupancy_sensor vs sensor.occupancy_sensor (very different devices)
  - receptacle ceiling_mounted and floor_mounted (my call)
- **Receptacle defaults:** a plain receptacle is a duplex, and plain GFCI means GFCI duplex. Weatherproof is a suffix added on top of any receptacle class (`<variant>_weatherproof`), applied when the source's attributes or legend say weatherproof. Named subtypes without a class (switched_duplex) stay `receptacle.unspecified`.
- **Lights:** every light has an `_emergency` variant. Exit signs keep their arrow/face variants.

- **Training flag:** training uses only PDFs the user marks "PDF done → training" in the labeler (`training_ready` in the labels file).

**Why:** duplicate classes for one device confuse training.

**How to apply:** route names through `label_schema.canonical_device`. Add new source names as catalog aliases, never as new classes. Never merge two distinct devices to fill a gap. Ask the user before adding or merging classes. See [[device-classes-not-categories]].
