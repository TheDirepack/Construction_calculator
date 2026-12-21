# Drawings

PDF plans, calibration, takeoff, markups, routes, revision clouds, and on-device symbol
recognition.

## Symbol recognition models

Symbol recognition is not bundled. Install a model and its manifest beside each other:

- **App assets**: `app/src/main/assets/models/symbol-detector.tflite` and
  `app/src/main/assets/models/symbol-detector.tflite.json` (or `symbol-detector.onnx`
  and `symbol-detector.onnx.json`).
- **Installed runtime files** under app storage: `files/symbol-detector/`
  (same two file names). Use this for downloaded or tested models without shipping a new APK.

Supported formats:

| Manifest `format` | Model file | Runtime | Hardware order |
| --- | --- | --- | --- |
| `litert_tflite` or `tflite` | `.tflite` | LiteRT `CompiledModel` | NPU → GPU → CPU |
| `onnx_qnn` or `onnx` | `.onnx` | ONNX Runtime QNN package | QNN HTP NPU → NNAPI → CPU |

The manifest also selects the YOLO output layout, so the app never guesses tensor shape:

```json
{
  "name": "Blueprint detector",
  "format": "tflite",
  "output_layout": "end2end_xyxy_score_cls",
  "image_size": 512,
  "class_names": ["receptacle.duplex", "switch.single_pole"],
  "min_confidence": 0.25,
  "recommended_class_confidence": {
    "switch.single_pole": 0.55
  }
}
```

The exporter already writes a compatible sidecar for ONNX checkpoints. Keep the manifest's
`imgsz` equal to the detector tile size; `docs/ARCHITECTURE.md` still requires 200 DPI into
512 px tiles with 160 px overlap for the existing training pipeline.

### Recognized device review

Recognition proposes pending symbols. They do not count until reviewed. Use the symbol
review dialog or the selected-symbol controls:

- **Accept** counts the symbol.
- **Reject / correct** opens the correction dialog.
- **Change class** fixes a detected class without recording a training miss.

The correction dialog records:

- correction type: not a device, wrong tag, box too large/small, wrong shape, misplaced,
  duplicate, or other;
- the corrected device tag when the type is wrong tag;
- a training note, required for `Other`;
- model name, model format, model image size and confidence threshold;
- drawing id/name/SHA-256, page, page size, predicted class, corrected class, confidence,
  and page-relative bounding box.

That payload is enough for retraining without a screenshot because the original drawing PDF
is already in the project and is identified by its SHA-256.

### Exporting corrections

When corrections exist, the Symbol toolbar shows **Corrections (n)** and shares a JSON file
through the Android share sheet. The file uses:

```json
{
  "format": "construction-calc/detection-feedback",
  "version": 1,
  "exported_at": 1765760000000,
  "app": "Construction Calc",
  "items": [
    {
      "id": "detection-correction-1765760000000-mark-id",
      "mark_id": "mark-id",
      "drawing_id": "drawing-id",
      "drawing_name": "Power plan",
      "drawing_sha256": "…64 hex…",
      "page": 1,
      "page_width": 600.0,
      "page_height": 400.0,
      "predicted_device_id": "receptacle.duplex",
      "corrected_device_id": "switch.single_pole",
      "confidence": 0.9,
      "box": {"left": 90.0, "top": 190.0, "right": 110.0, "bottom": 210.0},
      "kind": "wrong_device_tag",
      "note": "…",
      "created_at": 1765760000000,
      "model": {
        "name": "Blueprint detector",
        "format": "ONNX_QNN",
        "image_size": 512,
        "min_confidence": 0.25
      }
    }
  ]
}
```

Corrections are part of the Drawings tool backup, so a full app backup and restore keeps
them.

## Text search and offline OCR

**Find in sheet** (the header search button) and **Sheets → PDF text** always prefer the text
layer integrated in the PDF. PDFBox supplies the exact text and boxes, and pages that have any
embedded text are never sent through OCR — a query miss on a vector sheet stays a miss rather
than producing duplicate or stale scan text.

Image-only pages fall back to on-device OCR:

- **In-sheet search**: if the current page has no embedded text at all, the page is rendered
  and recognized locally, and hits are highlighted on the canvas with the normal next/previous
  controls. The bar notes when results came from scanned text (OCR).
- **Sheets browser**: **PDF text** searches embedded text across all pages. When pages without
  an embedded text layer exist, **OCR N scanned sheet(s)** explicitly scans those pages (and
  only those pages); progress is shown while it runs, and matching scanned sheets join the
  results.
- OCR uses the bundled ML Kit Latin text recognizer (`com.google.mlkit:text-recognition`).
  The model ships in the APK, requires no Google Play Services, needs no model download, and
  recognition runs fully on-device. ML Kit may schedule its own non-blocking library telemetry,
  which fails harmlessly offline.
- Scanned pages go through adaptive on-device pre-processing (using the already-bundled OpenCV
  library): uneven shadows or low-contrast scans receive background illumination normalization,
  gentle CLAHE, and unsharp masking (leaving crisp white-background scans intact), small-angle
  skew (`0.7°–10°`) is deskewed with exact inverse coordinate mapping back to page points, and
  large plan sheets receive a higher-DPI title-block ROI pass so small sheet numbers stay legible.
- Recognized OCR lines are post-processed before caching: quotes/primes/dashes/vulgar fractions
  and imperial dimensions (`12'-6"`, `1-1/2"`, `1/8" = 1'-0"`) are normalized, overlapping
  full-page/ROI duplicates are removed, same-row fragments are merged without crossing column
  gutters, multi-column layouts are ordered with recursive XY-cut, and hyphenated line breaks are
  rejoined while preserving hyphenated identifiers (`L4A-16`, `LP-1A`).
- OCR search matching ignores whitespace differences, normalizes quotes/primes/dashes/fractions,
  and bridges multi-word queries wrapped across up to 3 spatially adjacent lines. When scanned
  sheets are OCR'd in the Sheets browser, discovered title-block sheet numbers and titles populate
  unlabeled sheets without overriding embedded or custom labels.
- **One-time idle background embedding**: when a scanned PDF is open in an editable project and
  the editor is idle (no indexing, export, search, symbol recognition, or canvas interaction), a
  low-priority background pass runs OCR once across the document's image-only pages, embeds the
  recognized text as an invisible searchable PDF text layer (`Tr 3` wrapped in `/CC_OCR` marked
  content) with document (`CC_OcrComplete`, `ConstructionCalc:OcrStatus=complete`) and per-page
  (`CC_TextSource=OCR`) markers, stores the updated PDF under its new SHA-256, and swaps the
  drawing reference (preserving favorites, recent sheets, and custom labels). Once embedded, OCR
  never runs on that document again — search and title-block indexing read the embedded text layer
  directly while still labeling hits from OCR'd pages as OCR content.
- Recognized lines are cached per PDF SHA-256 and page in the app cache (`sheet-ocr/`, v2 format)
  while a document is awaiting embedding, and cleared once permanently embedded into the PDF.
- Limits: Latin script recognition at bundled-model accuracy; small CAD text on very large
  sheets is scaled up to a bounded render size (up to 4096 px / ~8M pixels with an OOM retry at
  lower resolution), and the first OCR pass on a page takes a few seconds. Rotated scans rely
  on the rendered page orientation.

## On-device runtimes and APK size

The two model formats pull two runtimes, and the Qualcomm NPU pieces are large:

- ONNX Runtime QNN (`onnxruntime-android-qnn`) depends on `com.qualcomm.qti:qnn-runtime`,
  which carries the full QNN stack (~180 MB unpacked: `libQnnHtp.so`, the HTP V66–V81 skels,
  and `libQnnHtpPrepare.so`, which `libQnnHtp.so` dlopens for on-device graph preparation).
  Nothing in that stack can be dropped while NPU support is wanted — pruning skels silently
  drops NPU on those DSP generations.
- LiteRT's Qualcomm NPU plugin (`litert-npu-runtime-qualcomm`) is small itself, but it dlopens
  `libQnnHtp.so`/`libQnnSystem.so` too, so the same `qnn-runtime` artifact is what makes the
  LiteRT NPU path work on Qualcomm devices.

Release builds therefore package only `arm64-v8a` and `armeabi-v7a` (debug stays universal so
emulator instrumentation tests still run); x86/x86_64 are excluded from release packaging.
A slim APK means dropping the ONNX QNN runtime and accepting LiteRT GPU → CPU only — a product
call, not a build flag.