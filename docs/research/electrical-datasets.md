# Pre-labeled electrical-device datasets — verified sweep (2026-12-14)

Companion to `blueprint-sources.md`. Every entry below was verified live during the sweep
(dataset page opened, class list and/or sample imagery seen). FloorPlanCAD, ArchCAD-400k,
CubiCasa5K, RPLAN, NECA-100 and generic COCO/O365/OpenImages sets are excluded — already in use.

Feeds the label pipeline: Roboflow/YOLO exports map onto
`annotator/electrical_device_catalog.json` via `blueprint_symbols/label_schema.py` (source names
become catalog aliases, never new classes); COCO-format sets import through
`scripts_import_coco.py`. Per project policy these are **blueprint source annotations**, and
completeness claims (`exhaustive_families`) may only be attested after per-set verification.

## Rank A — pre-labeled ELECTRICAL devices on real construction/MEP drawings

### A1. DELP / SkeySpot (IIT Gandhinagar) — the real electrical-layout benchmark
- **Links:** https://universe.roboflow.com/iitgn-motpy/delp (mirror) · https://github.com/HAIx-Lab/SkeySpot · paper arXiv:2508.10449
- **Imagery:** 45 real scanned UK housing electrical layout plans; public Roboflow mirror = 403 annotated crops. Paper reports 2,450 instances / 34 classes.
- **Labels:** YOLO txt (mirror) / Pascal VOC (full set). Classes include Single/Double Socket, USB Double Socket, Outside Socket, Shaver Socket, Light Switch, Grid Switch, Fused Spur, Hob/Oven Switch, **Consumer Unit (=panel)**, Electric Meter Box, Cat 6 Data Socket, Co-Ax TV Socket, Downlighter, Pendant/Wall/Track/Strip lights, Ceiling Fan w/ Light, Extractor Fan, **Mains Wired Smoke Detector**, **Programmable Room Thermostat**, Underfloor Heating Manifold.
- **License:** full 45-plan set CC BY-NC-ND 4.0, gated (request to authors); Roboflow mirror uploader-declared CC BY 4.0.
- **VERIFIED:** yes.

### A2. TradePlane MEP_Blueprints_Objects — full MEP sheets incl. fire alarm + HVAC
- **Link:** https://universe.roboflow.com/tradeplane/mep_blueprints_objects-alfmj
- **Imagery:** 32 real full MEP sheets (UCCS 2021, Naples AOB 2022, QCC mech/plumb/fire, SFRD #172), tiled from PDF pages.
- **Labels:** YOLO, 93 classes: duplex/quad/simplex receptacles (wall/ceiling/floor), junction box, downlight/recessed/2x2/strip/wall lights, ceiling fan, exhaust fan, **fire horn, fire strobe, manual pull station, thermostat**, temperature/CO2/occupancy sensors, data/phone/TV outlets, card readers, intercom/paging speakers, sprinkler heads, ducts.
- **License:** CC BY 4.0 (uploader-declared on bid-set sheets — provenance diligence before commercial use).
- **VERIFIED:** yes.

### A3. SEVESH SS mep_symbols — elec + mech sheets, fire alarm + diffusers
- **Link:** https://universe.roboflow.com/sevesh-ss/mep_symbols
- **Imagery:** 641 tiled real hospital/school bid-set sheets.
- **Labels:** YOLO, 22 classes: receptacles, **Junction Box, Panel Board**, Floor Box, **Fire Alarm, Manual Fire Alarm**, switches, Motor Connection, **Supply/Return Diffusers (round/square/linear)**, Fire Damper, Flex Duct, WSHP.
- **License:** CC BY 4.0. **VERIFIED:** yes.

### A4. ArchiTronixObjectDetection — broad electrical symbol inventory
- **Link:** https://universe.roboflow.com/architronix-detection/architronixobjectdetection
- **Imagery:** 400 floorplan/blueprint images and crops.
- **Labels:** YOLO, 345 classes — receptacles (duplex/240v/dedicated/GFCI/clock/emergency), switches (multi-gang/dimmer/pull), luminaires, **circuit_breaker, Electrical_Panel, panel_board, distribution_box**, junction boxes, **smoke_detector, fire_alarm**, doorbell, telecom outlets, HVAC.
- **License:** CC BY 4.0. **VERIFIED:** yes.

### A5. zhiminautomate LSB-receptacle — receptacle specialist set
- **Link:** https://universe.roboflow.com/zhiminautomate/lsb-receptacle
- **Imagery:** 853 tiled crops from real electrical sheets. **Labels:** YOLO, 12 receptacle classes (duplex/ceiling/above-counter/plug-load/GFCI/EM/EM-GFCI/WP-GFCI). **License:** CC BY 4.0. **VERIFIED:** yes.

### A6. bpai2 detect_bp_fixture — 5.9k lighting-outlet crops
- **Link:** https://universe.roboflow.com/bpai2/detect_bp_fixture-ncp3d
- **Imagery:** 5,859 crops from lighting schedules/blueprints. **Labels:** YOLO, 19 classes in Lutron-schedule vocabulary (recessed/strip/uplights, vacancy sensor, keypads, lighting outlet boxes, exhaust fan). **License:** CC BY 4.0. **VERIFIED:** yes.

### A7. nojoom ICAT Blueprint Symbol Detection — 3k real-sheet crops
- **Link:** https://universe.roboflow.com/nojoom/blueprint-symbol-detection-cg16j
- **Imagery:** 2,962 crops (v11: 5,466 with augmentations). **Labels:** YOLO, 25 classes, Lutron-style vocabulary. **License:** CC BY 4.0. **VERIFIED:** yes.

### A8. Rishabh Symbol Recognition 1 & 2 — panelboard + fire-alarm schedule symbols
- **Link:** https://universe.roboflow.com/rishabhs-workspace-vy6bq/symbol-recognition-2 (also symbol-recognition-feume)
- **Imagery:** 73 images each (electrical device schedule crops). **Labels:** YOLO: 120/208V and 277/480V panelboards, LED fixture types, GFCI duplexes, communications outlets, **smoke sensor with sounder base, combination notification device, CO sensor, addressable output module**, exit signs, occupancy-sensor combos. **License:** CC BY 4.0. **VERIFIED:** yes.

### A9. FusionCortex qto_symbols — quantity-takeoff symbols
- **Link:** https://universe.roboflow.com/fusioncortex-09y45/qto_symbols
- **Imagery:** 38–82 sheet crops. **Labels:** YOLO, 31 classes (receptacles, junction box, fixtures, exit/emergency lights, occupancy sensor, data/telephone, heater, transformer, speaker). **License:** CC BY 4.0. **VERIFIED:** yes.

### A10. Buildhomepro floor-electric-symbol-detector
- **Link:** https://universe.roboflow.com/buildhomeproelectricsymbol/floor-electric-symbol-detector
- **Imagery:** 1,726 floor-plan images. **Labels:** YOLO, 23 residential electrical classes. **License:** Public Domain (uploader-declared). **VERIFIED:** partially (class list truncated on page).

### A11. electricalsymboldetection final_dataset_merge_equal
- **Link:** https://universe.roboflow.com/electricalsymboldetection/final_dataset_merge_equal-6fj24
- **Imagery:** 1.8k plan crops. **Labels:** YOLO, 5 classes: duplex receptacle (+type_1), jbox, lighting fixture, quadraplex type_2. **License:** not shown. **VERIFIED:** yes.

### A12. Doxle electrical-plan (registry-verified)
- **Link:** universe.roboflow.com workspace "doxle", project electrical-plan (pinned in A-SHOJAEI/ConstructDrawingAI `datasets/preparers/yolo_generic`).
- **Imagery/labels:** 86 real-plan crops, 6 electrical classes, YOLO. **License:** CC BY (uploader-declared). **VERIFIED:** yes via ConstructDrawingAI registry audit.

**A-group gap note:** horns/strobes/pull stations only in A2 (+A8); diffusers only in A3; thermostats in A1/A2. No public set covers the full 173-device catalog on real drawings — A1–A3 are the backbone, A4–A7 add volume.

## Rank B — electrical-labeled synthetic/CAD/schematic imagery (pretraining/domain randomization)

| # | Dataset | Link | Contents | Labels | License | Verified |
|---|---|---|---|---|---|---|
| B1 | Dataset-P&ID / Digitize-PID | HF mirrors: hamzas/digitize-pid-symbols et al.; Kaggle hristohristov21/pid-symbols | 500 synthetic P&ID sheets | ~59k boxes, 32–214 classes | none declared (research-only) | yes |
| B2 | PID2Graph (DLR) | zenodo.org/records/14803338 | 762 sheets incl. 12 real OPEN100 P&IDs; 1.78M objects | GraphML bbox+class (11 classes) | CC BY-SA 4.0 | yes |
| B3 | SynthPID (IIT Bombay) | github.com/LatentSpaceIITB/SynthPID | 665 topology-preserving synthetic P&IDs | full graph GT | with paper (repo) | yes |
| B4 | P&ID Symbols for CV (mollous) | kaggle.com/datasets/mollous/p-and-id-symbols-for-computer-vision | 3,314 images | YOLO, 203 classes | CC BY 4.0 | yes |
| B5 | PID Connect P&ID Symbols (+R2) | universe.roboflow.com/pid-connect/p-id-symbols | 1,065 crops each | YOLO, 181/180 classes | CC BY 4.0 | yes |
| B6 | Gupta PID_dataset | zenodo.org/records/8028570 | real industry + scraped P&IDs | class-agnostic boxes + weights | CC BY 4.0 | yes |
| B7 | SESYD diagrams21 | mathieu.delalandre.free.fr/projects/sesyd/symbols/diagrams.html | 1,000 synthetic electrical diagrams + symbol bags | XML bbox+class | research, cite IJDAR 2010 | yes (⚠️ floorplans16 subset is furniture-only, not electrical) |
| B8 | covaga IEC-electrical-symbols | huggingface.co/datasets/covaga/IEC-electrical-symbols-dataset | 33.5k EPLAN symbol crops | per-image class metadata | HF-tagged MIT, EPLAN provenance risk | yes |
| B9 | CGHD (DFKI) | zenodo.org/records/15333233 · HF lowercaseonly/cghd | 3,269 hand-drawn circuit diagrams | VOC, 248k boxes, 59 classes | CC BY 4.0 | yes |
| B10 | AITEE | github.com/CKnievel/aitee-dataset | 831 rendered circuit diagrams | YOLO, 11 classes | Apache 2.0 | yes |
| B11 | SiED / Eng_Diagrams | github.com/heyad/Eng_Diagrams | 2,432 P&ID symbol crops | 39 classes, folder-per-class | academic, unstated | yes |
| B12 | PIDCon | github.com/sad123-yx/PIDCon | 600 P&ID images, 7,212 connections | boxes+lines+connections, 82 categories | unstated (Baidu Netdisk) | yes |
| B13 | ci2n_datasets | github.com/LAD021/ci2n_datasets | 2,914 circuit diagrams, 84k annotations | Labelme JSON + YOLO-OBB | repo-stated | yes |
| B14 | DEXPI TrainingTestCases | gitlab.com/dexpi/TrainingTestCases | semantic P&ID XML models | fully typed instances | open example data | yes |
| B15 | KiCad / QElectroTech symbol libraries | gitlab.com/kicad/libraries/kicad-symbols · github.com/qet/qet | thousands of named schematic symbols | .lib/.dcm, XML | CC-SA/GPL-family | yes |
| B16 | Compact Roboflow schematic sets | zavrsni/circuits-oxmv9 (1,160/12cls) · circuit-components/labeled-circuit-schematic (151/28, PD) · sarl/electronic-circuits-ifz6c (1,180) · VIT p-id-ai (526/~70) · yolo-ixgjm P&ID (480/32, CC BY-NC-SA) · joel-castagne P&ID (29, MIT) | schematic/P&ID sets | YOLO | mixed CC BY/PD/MIT/NC | yes (pages opened) |
| B17 | BlueprintSymVL | zenodo.org/records/17250377 | 200 blueprint regions (clean+occluded) | QA txt, 10 valve classes | CC BY 4.0 | yes |
| B18 | IEEE DataPort hand-drawn power converters | ieee-dataport.org/documents/hand-drawn-power-converter-circuit-diagrams | 760 photos | Pascal VOC | CC BY 4.0, login-gated | yes |

## Rank C — symbol-level labels but NON-electrical (walls/doors/fixtures)

1. **SESYD floorplans16** — 1,000 synthetic floorplans, XML bbox GT, 16 furniture classes; no electrical.
2. **FPLAN-POLY** (UAB) — 42–48 real floorplans DWG/PDF/DXF, 38 furniture classes. http://cvc.uab.es/~marcal/FPLAN-POLY/index.html
3. **CVC-FP** (UAB) — 122 scanned floorplans, structural GT. http://dag.cvc.uab.es/resources/floorplans/
4. **Raster-to-Vector / FloorplanTransformation** — 100k+ vector annotations; rasters not redistributable (LIFULL); fixtures only. github.com/art-programmer/FloorplanTransformation
5. **ROBIN / ROBIN++** — 510 real-estate plans, room/layout retrieval labels. github.com/gesstalt/ROBIN
6. **BRIDGE** — 13k floor plans with symbol bboxes + captions; historical availability problems.

## Rank D — relevant imagery without device labels (or wrong domain)

| Dataset | Link | What it is |
|---|---|---|
| packshotter/blueprint-dataset + -4k | huggingface.co/datasets/packshotter/blueprint-dataset | YOLO OCR/text-region boxes on blueprint pages |
| DattoResearch floorplan sample | huggingface.co/datasets/DattoResearch/architectural-floorplan-blueprint-cv-sample | 257 floorplan images, 0 annotations |
| DeepPatent2 (GoFigure-LANL) | github.com/GoFigure-LANL/DeepPatent2 | 2.4M public-domain patent drawings + captions |
| visualize/fire-alarm-panels | universe.roboflow.com/visualize/fire-alarm-panels | 842 photos of physical FACP panels, 175 classes |
| socket-vflei/socket-and-switch | universe.roboflow.com/socket-vflei/socket-and-switch | 6.5k photos of wall outlets/switches |
| control-panel-azure/control-panels | universe.roboflow.com/control-panel-azure/control-panels | 320 photos of distribution boards, 54 classes |
| sriom1/electrical-panels-dataset | huggingface.co/datasets/sriom1/electrical-panels-dataset | ~100k auto-scraped panel photos, YOLOE auto-labels |
| alex-novineer/blueprint2cad (BlueCAD-30K) | huggingface.co/datasets/alex-novineer/blueprint2cad | 30k mechanical drawing pairs (WACV 2027), no electrical |

## Known gated sets (do not chase)

- ESC-YOLOv8 SLD set — 6,700 PETRONAS single-line diagrams: **not public**.
- MDPI Appl.Sci. 13:8816 SLD set (600 sheets): on request, authorized access only.
- SAFE-YOLO SLD set (543 SLDs / 24 classes): availability unstated.
- Korean company-"H" 200 P&IDs (JCDE 2025), Caltech DigitalTwin 10 SLDs: private/unclear.
- R-FP-500 (Rakuten), LIFULL, ZInD: request-gated; walls only anyway.

## Field notes for merging

1. **Vocabulary mapping is the real work**: the same devices appear as `duplex_receptacle` / `Duplex Receptacle` / `duplex_recepticale` / `double_socket` / `120/208V receptacle` across A1–A11. A-SHOJAEI/ConstructDrawingAI (github.com/A-SHOJAEI/ConstructDrawingAI) ships a registry + label-mapping code that consolidates exactly these sets — reference for the catalog-alias pass.
2. **License reality**: every Roboflow electrical set is uploader-declared CC BY 4.0 on drawings the uploader almost certainly didn't own — fine for research/internal training; provenance diligence before commercial use. DELP full set is CC BY-NC-ND.
3. **Synthetic→real gap is documented**: PID2Graph/SynthPID quantify it (~8–34 pp edge-mAP for P&IDs). Treat Rank B as pretraining/domain-randomization (SSL composites), Rank A as the real-data scoreboard.
4. **Nothing public covers the full class list** — pull stations, horns/strobes and HVAC diffusers have coverage only in A2/A3 (small sets), so keep own annotations for those classes.
