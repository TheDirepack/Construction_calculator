# Export and save formats: inventory and decisions

Every file the app writes outside its own memory, what each format is for, and the decisions
behind MIME types, extensions, validation, and reproducibility. Verified December 2026 with the
tests listed at the end. [ProjectSharing](../../core/data/src/main/kotlin/com/thedirepack/constructioncalc/core/data/ProjectSharing.kt) · [PlanExports](../../core/data/src/main/kotlin/com/thedirepack/constructioncalc/core/data/PlanExports.kt) · [PdfZip](../../core/data/src/main/kotlin/com/thedirepack/constructioncalc/core/data/PdfZip.kt)

## Inventory

| What is written | Format | Extension | MIME | Writer | Read back by |
|---|---|---|---|---|---|
| Original drawing PDFs | PDF (stored verbatim) | `<sha256>.pdf` | internal store | `PlanFiles.stage/commit` | `PdfRenderer`, PDFBox |
| Saved annotated PDFs | PDF, ISO 32000-1 injected annotations | `plan-annotated/<id>.pdf` | internal store | `PlanFiles.syncAnnotatedPdf` | Construction Calc, Bluebeam Revu, any reader |
| Field photos | JPEG (normal) or PNG (extracted stamps) | `<sha256>.jpg` | internal store | `PlanPhotos` | `BitmapFactory` |
| One project, no drawings | pretty JSON envelope | `Name.project.json` | `application/json` | `ProjectCodec.encode` | `ProjectCodec.decode` |
| One project with drawings | ZIP: document + PDFs + photos + manifest | `Name.project.zip` | `application/zip` | `ProjectArchive.write` | `ProjectArchive.read` |
| Full backup | same ZIP layout, `backup.json` first | `Label 2026-12-19.backup.zip` | `application/zip` | `BackupArchive.write` | `BackupArchive.read` |
| Settings-only backup | pretty JSON envelope | `….backup.json` | `application/json` | `AppFileCodec` | `AppFileCodec.decode` |
| Drawing JSON (markups) | JSON, `construction-calc/drawing` v1 | `Name.drawing.json` | `application/json` | `PlanExports.writeJson` | `PlanFiles.importDrawingJson` |
| Annotated PDF (whole document) | PDF, ISO 32000-1 injected annotations | `Name annotated.pdf` | `application/pdf` | `PlanExports.writePdf` | Construction Calc, Bluebeam Revu, any reader |
| One sheet, vector | PDF, imported page + ISO 32000-1 annotations | `Sheet - Rev N - annotated.pdf` | `application/pdf` | `PlanExports.writeSheetPdf(VECTOR)` | Construction Calc, Bluebeam Revu, any reader |
| One sheet, raster snapshot | PDF, rendered bitmap page | `Sheet - Rev N - snapshot.pdf` | `application/pdf` | `PlanExports.writeSheetPdf(RASTER)` | any PDF reader |
| Revision diff | PDF, grayscale base + blue overlay | `Sheet-rev-diff.pdf` | `application/pdf` | `PlanExports.writeRevisionOverlayPdf` | any PDF reader |
| Panel schedule | PDF (Skia `PdfDocument`, Letter) | `Project panel schedule.pdf` | `application/pdf` | `PanelPdf.write` | any PDF reader |
| Panel schedule image | PNG, 3× Letter raster | `Project Panel schedule.png` | `image/png` | `PanelPng.write` | any image viewer |
| Panel schedule / takeoff data | RFC 4180 CSV | `….csv` | `text/csv` | `ScheduleCsv` | spreadsheets |
| Wire pull report | PDF (Skia `PdfDocument`) | `Run pull report.pdf` | `application/pdf` | `PullReportPdf.write` | any PDF reader |
| Detection corrections | JSON | `…corrections <epoch>.json` | `application/json` | `DetectionFeedbackExporter` | retraining scripts |
| Saved projects | JSON per project | `projects/<id>.json` | internal store | `FileProjectStore` | `ProjectCodec.decode` |
| Symbol libraries | JSON per symbol | `plan-symbols/<uuid>.json` | internal store | `PlanSymbols` | `PlanSymbols.list` |
| Line/OCR caches | JSON per page/drawing | `plan-lines/`, `sheet-index/` | internal cache | `PlanLineStore`, `SheetText`, `SheetOcr` | same tool |

Text schedules and compact shares (`CC1:…` gzip+base64, [CompactShare](../../core/model/src/main/kotlin/com/thedirepack/constructioncalc/core/model/CompactShare.kt)) travel as `text/plain` intents with no file at all, so nothing can mismatch.

## Decisions per format

### Sharing plumbing

Every user-facing file goes through [ProjectSharing.shareFileIntent](../../core/data/src/main/kotlin/com/thedirepack/constructioncalc/core/data/ProjectSharing.kt#L105) (share sheet) or an `ACTION_CREATE_DOCUMENT` launcher, and both pair the extension and MIME from one table: `application/pdf` ↔ `.pdf`, `image/png` ↔ `.png`, `text/csv` ↔ `.csv`, `application/json` ↔ `*.json`, `application/zip` ↔ `*.zip`. Save-to-file writes go through `ProjectSharing.stageDocument`: the bytes are written to a cache temp first, and only a fully written file is copied to the user-picked document, so a failed export never leaves a partial file behind. Files in `cache/shared/` expire after 24 h and stale exports are swept by [StorageMaintenance.cleanupStaleTemps](../../core/data/src/main/kotlin/com/thedirepack/constructioncalc/core/data/StorageMaintenance.kt).

### Original PDFs and photos (content-addressed stores)

Stored PDFs live at `plan-pdfs/<sha256>.pdf`, photos at `plan-photos/<sha256>.jpg`. Both are staged
to a `.tmp` file, hashed while writing, fsynced, then renamed into place with
[AtomicFiles.moveIntoPlace](../../core/data/src/main/kotlin/com/thedirepack/constructioncalc/core/data/AtomicFiles.kt), so a crash never leaves a half-written blob. An import validates the
`%PDF-` header (readers accept it anywhere in the first 1024 bytes), refuses password-protected or
unreadable files, and probes page 0 with `PdfRenderer`. The `.jpg` suffix is a store convention:
`PlanPhotos.import` always re-encodes to JPEG (stripping EXIF/GPS), but photo stamps extracted from
imported PDFs keep their original JPEG or PNG bytes, keyed by the content hash. Decoders sniff
content, and archive round-trips verify the hash, so a PNG payload under a `.jpg` name is harmless.
Nothing references a photo by extension.

### Project files (`.project.json` / `.project.zip`)

A project without drawings is plain pretty-printed JSON with a `construction-calc/project` envelope
(readable in any editor, diffable). Once drawings exist, [ProjectArchive](../../core/data/src/main/kotlin/com/thedirepack/constructioncalc/core/data/ProjectArchive.kt) packs a ZIP via
[PdfZip](../../core/data/src/main/kotlin/com/thedirepack/constructioncalc/core/data/PdfZip.kt): `project.json` first, then `drawings/<sha256>.pdf`,
`photos/<sha256>.jpg`, and `manifest.json` (kind, created time, SHA-256 of the document and every
media entry). A project ZIP must carry every referenced PDF (`requireAllPdfs`); missing media fails
the export before any bytes reach the destination. Import verifies the manifest checksums when
present and still accepts legacy archives without one.

### Backups (`.backup.zip` / `.backup.json`)

[BackupArchive](../../core/data/src/main/kotlin/com/thedirepack/constructioncalc/core/data/BackupArchive.kt) uses the same ZIP layout with `backup.json` first and relaxes
`requireAllPdfs`: a device missing media can still produce a backup, but only after
[BackupArchive.missingMedia](../../core/data/src/main/kotlin/com/thedirepack/constructioncalc/core/data/BackupArchive.kt#L45) lists every missing PDF and photo pin by name, the user
confirms, and `incomplete_media` is recorded in the JSON — restore surfaces the same list. Export
fails outright if media vanishes mid-write (`requireAllMedia`).

### Drawing JSON

`PlanExports.writeJson` emits `construction-calc/drawing` version 1: the full `PlanDrawing` inside a
format/version envelope, size-capped at 20 MB, encoded fully in memory before any byte is written so
a failure cannot truncate the destination. Import requires the matching original PDF and validates
every page reference (marks, detail links, zones, calibration, revisions, alignments) against it.

### Annotated PDF export & internal annotated PDFs (ISO 32000-1 injected data)

All vector PDF exports — whole-document (`PlanExports.writePdf`), single-sheet (`PlanExports.writeSheetPdf(VECTOR)`), and internal saved annotated PDFs (`plan-annotated/<drawingId>.pdf` via `PlanFiles.syncAnnotatedPdf`) — use the same **ISO 32000-1 embedded annotation format** specified in [bluebeam-pdf-annotations.md](bluebeam-pdf-annotations.md):

- Markups, count groups (`/PolygonCount` + `/GroupNesting` + `/IRT` + `/RT /Group`), calibrated measurements and routes (`/LineDimension`, `/PolyLineDimension`, `/PolygonDimension` with `/Measure /RL`), callouts (`/FreeTextCallout`), clouds (`/PolygonCloud`), photo stamps (`/SquareImage` with original JPEG/PNG bytes), ink/highlights, detail links (`/Link` + catalog `/Names /Dests`), review states (hidden `/Text` replies with `/F 30`, `/StateModel`, `/State`), and calibrated scale zones (page `/VP` viewports) are injected directly into the PDF's `/Annots` and `/VP` structures.
- Every annotation carries an `/AP /N` vector appearance stream (base-14 Helvetica-Bold, no font embedding needed) so it renders identically in Android `PdfRenderer`, Preview, Chrome, Acrobat, and Bluebeam Revu, while remaining live and editable in Construction Calc and Bluebeam Revu.
- All emitted metadata is branded for Construction Calc (`/T (Construction Calc)`, `xfa:APIVersion="ConstructionCalc:1.0"` in `/RC`, `/R (Construction Calc calibration)`), while keeping the exact ISO 32000-1 / Bluebeam-compatible dictionary keys.
- When a drawing has no markups, measurements, routes, paths, or zones, `PlanExports.writePdf` copies the source PDF verbatim byte for byte. The immutable original PDF at `plan-pdfs/<sha256>.pdf` is never modified; `plan-annotated/<drawingId>.pdf` is atomically updated alongside `projects/<id>.json` and garbage-collected by `StorageMaintenance`.

### Single-sheet export (vector and raster)

Vector mode injects the sheet's ISO 32000-1 annotations onto the source page, imports that single page into a fresh document, optionally crops it by mapping the display-space crop through the page rotation ([cropBoxInUserSpace](../../core/data/src/main/kotlin/com/thedirepack/constructioncalc/core/data/PlanExports.kt#L1122)), stamps a sheet/revision badge in Helvetica-Bold (raw Type 1 dictionary, no embedding needed), and saves.
Raster mode renders the page with `PdfRenderer` (2048 px, falling back to 1024 px on memory pressure), draws the markups on the bitmap, and wraps it in a `PdfDocument` with a text header. Both validate the page index and dimensions before writing; crop bounds are clamped and re-checked. The mode and crop also drive the suggested file name (`-annotated` / `-crop` / `-snapshot` / `-crop-snapshot`).

### Revision diff PDF

Renders the base page in grayscale and the overlay page tinted blue ([blueTintColorMatrixValues](../../core/data/src/main/kotlin/com/thedirepack/constructioncalc/core/data/PlanExports.kt#L821)),
composited with `DARKEN` so white stays neutral, with the alignment (offset/scale/rotation) applied
per [revisionOverlayTransformValues](../../core/data/src/main/kotlin/com/thedirepack/constructioncalc/core/data/PlanExports.kt#L795). An optional header band labels the comparison.

### Reports (panel schedules, pull report)

Skia `android.graphics.pdf.PdfDocument` output: Letter pages, vector text and rules, no embedded
images or fonts. Pagination is precomputed so page counts in footers are correct before drawing
begins; the single-column distribution layout paginates instead of clipping. PNG export reuses the
same layout at 3× through isolated retry buffers ([PanelPngRetry](../../feature/panels/src/main/kotlin/com/thedirepack/constructioncalc/feature/panels/PanelPngRetry.kt)).

### Internal project storage

[FileProjectStore](../../core/data/src/main/kotlin/com/thedirepack/constructioncalc/core/data/ProjectStore.kt) writes each project atomically. Batch updates publish a
`.restore-undo.zip` journal first and delete it to commit, so a crash mid-restore replays back to
the previous state. Unreadable project files are quarantined under `damaged/` (never deleted) and
reported, so startup is never bricked by one bad file. Symbol libraries and the line/OCR caches go
through the same `AtomicFiles` write pattern.

## Reproducibility

Identical inputs should produce byte-identical exports. What was found and decided:

- **ZIP archives stamped entries from the wall clock.** `ZipOutputStream` assigns
  `System.currentTimeMillis()` to entries with no time, so two exports of the same project differed.
  Fixed: every entry now carries the archive's own `createdAt` (`exported_at` for backups), so
  `.project.zip` and `.backup.zip` are byte-identical for identical inputs. Tests:
  `sameInputsProduceByteIdenticalArchives`, `sameInputsProduceByteIdenticalBackups`.
- **PDFBox regenerated a missing trailer `/ID` from the wall clock on every save**
  (`COSWriter.write`), which made the single-sheet vector export (built as a fresh `PDDocument`)
  differ per run. Fixed: [stampDeterministicDocumentId](../../core/data/src/main/kotlin/com/thedirepack/constructioncalc/core/data/PlanExports.kt#L112)
  stamps a content-derived `/ID` when the document has none; documents loaded from a source keep the
  source's ID. Tests: `vectorExportsAreByteIdenticalAcrossRunsForUnchangedInput`.
- **Bluebeam annotation names were `SecureRandom`.** Fixed: `/NM` values are derived from the
  drawing id plus an ordinal ([newAnnotationName](../../core/data/src/main/kotlin/com/thedirepack/constructioncalc/core/data/BluebeamPdfAnnotations.kt#L318)),
  so re-exporting unchanged input reproduces the same annotation names. Test: pinned-timestamp
  byte-identity in `BluebeamPdfAnnotationsTest`.
- **Bluebeam annotation dates stay the real export instant.** `/CreationDate` and `/M` record when
  the export happened because that date is visible markup metadata in Revu; it is injectable
  (`createdAtEpochMs`) so tests pin it and future batch exports can freeze it. This is the one
  intentional byte difference between two exports of unchanged input.
- **Drawing JSON and project/backup JSON** are deterministic kotlinx.serialization output with a
  fixed field order and fixed pretty-print indent. Test: `drawingJsonRoundTripsEveryDrawingField`.
- **Skia `PdfDocument` outputs** (raster snapshot, revision diff, panel/pull reports) write no
  creation dates and derive their document ID from content; these run in the Android framework, so
  byte-identity for them is asserted on device rather than in JVM tests.

## Failure behavior

Writers encode before writing (`writeJson`), stage to cache temporaries and copy only complete files
(`stageDocument`, `finalizeStagedSave`), and delete temporaries in `finally` blocks, so an OOM or
IO error surfaces as a message with no corrupt destination file. Imports validate before committing:
PDF header, renderer probe, size caps (`MAX_JSON_BYTES`, `MAX_PDF_BYTES`, `MAX_PHOTO_BYTES`), SHA-256
against the archive manifest, and page-reference validation. Missing media in a backup is a loud,
itemized failure unless explicitly confirmed as incomplete.

## Tests that pin these contracts

- `core/data`: `ProjectArchiveTest.sameInputsProduceByteIdenticalArchives`,
  `BackupArchiveTest.sameInputsProduceByteIdenticalBackups`,
  `PlanExportsTest.vectorExportsAreByteIdenticalAcrossRunsForUnchangedInput`,
  `BluebeamPdfAnnotationsTest` (pinned-timestamp byte identity, deterministic names),
  `PlanFilesImportTest.drawingJsonRoundTripsEveryDrawingField`, plus the existing round-trip,
  manifest-integrity, quarantine, and GC suites.
- `feature/drawings`: `SheetExportRequestTest` (mode → file-name suffix contract).
