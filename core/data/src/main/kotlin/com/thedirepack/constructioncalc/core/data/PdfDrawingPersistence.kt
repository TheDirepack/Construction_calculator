package com.thedirepack.constructioncalc.core.data

import android.content.Context
import com.thedirepack.constructioncalc.core.math.Rational
import com.thedirepack.constructioncalc.core.measure.Dimension
import com.thedirepack.constructioncalc.core.measure.Quantity
import com.thedirepack.constructioncalc.core.model.PlanCalibrationLayer
import com.thedirepack.constructioncalc.core.model.PlanDrawing
import com.thedirepack.constructioncalc.core.model.PlanDrawingPdfState
import com.thedirepack.constructioncalc.core.model.PlanPoint
import com.thedirepack.constructioncalc.core.model.PlanReference
import com.thedirepack.constructioncalc.core.model.PlanScaleMode
import com.thedirepack.constructioncalc.core.model.PlanZone
import com.thedirepack.constructioncalc.core.model.StoredQuantity
import com.thedirepack.constructioncalc.core.model.applyPdfState
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToLong

internal const val CC_MANAGED_KEY = "CCManaged"
internal const val CC_ORIGIN_KEY = "CCOrigin"
private const val PIECE_INFO_KEY = "PieceInfo"
private const val PIECE_INFO_APP_KEY = "ConstructionCalc"
private const val MAX_PIECE_INFO_BYTES = 16 * 1024 * 1024

/**
 * Writes Construction Calc's lossless drawing state into the PDF document catalog using the
 * standard ISO 32000-1 §14.5 `/PieceInfo` dictionary (`/Root /PieceInfo /ConstructionCalc`).
 */
internal fun writeConstructionCalcPieceInfo(
    document: PDDocument,
    drawing: PlanDrawing,
    pdfDate: String,
) {
    val state = PlanDrawingPdfState.from(drawing)
    val hasContent = state.calibration.preset != null ||
        state.calibration.references.isNotEmpty() ||
        state.zones.isNotEmpty() ||
        state.measurements.isNotEmpty() ||
        state.marks.isNotEmpty() ||
        state.routes.isNotEmpty() ||
        state.paths.isNotEmpty() ||
        state.sheetRevisions.isNotEmpty() ||
        state.overlayAlignments.isNotEmpty() ||
        state.customSymbols.isNotEmpty() ||
        state.scaleLocked
    val catalog = document.documentCatalog.cosObject
    val pieceInfoKey = COSName.getPDFName(PIECE_INFO_KEY)
    val existingPieceInfo = when (val existing = catalog.getDictionaryObject(pieceInfoKey)) {
        is COSDictionary -> existing
        is COSObject -> existing.getObject() as? COSDictionary
        else -> null
    }
    if (!hasContent) {
        existingPieceInfo?.removeItem(COSName.getPDFName(PIECE_INFO_APP_KEY))
        return
    }
    val payload = state.encode().toByteArray(Charsets.UTF_8)
    val pieceInfo = existingPieceInfo ?: COSDictionary().also { catalog.setItem(pieceInfoKey, it) }

    val appDict = COSDictionary()
    appDict.setString(COSName.LAST_MODIFIED, pdfDate)
    val privateStream = COSStream()
    privateStream.createOutputStream(COSName.FLATE_DECODE).use { out ->
        out.write(payload)
    }
    appDict.setItem(COSName.getPDFName("Private"), privateStream)
    pieceInfo.setItem(COSName.getPDFName(PIECE_INFO_APP_KEY), appDict)
}

/**
 * Reads Construction Calc's lossless drawing state from `/Root /PieceInfo /ConstructionCalc`,
 * returning null if the PDF does not carry one or if it cannot be decoded.
 */
internal fun readConstructionCalcPieceInfo(document: PDDocument): PlanDrawingPdfState? {
    val catalog = document.documentCatalog.cosObject
    val pieceInfo = catalog.getDictionaryObject(COSName.getPDFName(PIECE_INFO_KEY)) as? COSDictionary
        ?: return null
    val appDict = pieceInfo.getDictionaryObject(COSName.getPDFName(PIECE_INFO_APP_KEY)) as? COSDictionary
        ?: return null
    val privateStream = appDict.getDictionaryObject(COSName.getPDFName("Private")) as? COSStream
        ?: return null
    val bytes = runCatching {
        privateStream.createInputStream().use { input ->
            input.readBounded(MAX_PIECE_INFO_BYTES)
        }
    }.getOrNull() ?: return null
    return PlanDrawingPdfState.decode(bytes.decodeToString())
}

/**
 * Copies [source] to [target] with all Construction Calc-managed (`/CCManaged true`) annotations
 * removed so [android.graphics.pdf.PdfRenderer] renders only the clean base sheet and any
 * unmanaged third-party annotations — preventing double-rendering against the interactive canvas.
 *
 * Returns `true` if managed annotations were found and stripped into [target], or `false` if
 * [source] has no managed annotations and can be rendered directly without copying.
 */
fun stripManagedAnnotations(source: File, target: File, cacheDir: File): Boolean {
    if (!source.isFile) return false
    var hadManaged = false
    PDDocument.load(source, PlanExports.pdfBoxMemory(cacheDir, source.length())).use { document ->
        val managedName = COSName.getPDFName(CC_MANAGED_KEY)
        for (p in 0 until document.numberOfPages) {
            val page = document.getPage(p)
            val annots = page.annotations
            if (annots.isEmpty()) continue
            val kept = annots.filterNot { it.cosObject.getBoolean(managedName, false) }
            if (kept.size != annots.size) {
                hadManaged = true
                page.annotations = kept
            }
        }
        if (!hadManaged) return false
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.${UUID.randomUUID()}.tmp")
        try {
            temp.outputStream().use { out ->
                document.save(out)
                out.flush()
                runCatching { out.fd.sync() }
            }
            AtomicFiles.moveIntoPlace(temp, target)
        } catch (error: Throwable) {
            temp.delete()
            throw error
        }
    }
    return true
}

/**
 * Returns a file suitable for [android.graphics.pdf.PdfRenderer] in the interactive editor:
 * if [source] carries `/CCManaged` annotations, returns a cached stripped copy under
 * `cacheDir/plan-render-base/$sha256.pdf`; otherwise returns [source] directly.
 */
fun renderBasePdfForEditor(cacheDir: File, source: File, sha256: String): File {
    if (!source.isFile || !PlanFiles.isValidHash(sha256)) return source
    val dir = File(cacheDir, "plan-render-base")
    val stripped = File(dir, "$sha256.pdf")
    if (stripped.isFile && stripped.length() > 0L) return stripped
    val cleanMarker = File(dir, "$sha256.clean")
    if (cleanMarker.isFile) return source
    return runCatching {
        if (stripManagedAnnotations(source, stripped, cacheDir)) {
            stripped
        } else {
            dir.mkdirs()
            runCatching { cleanMarker.createNewFile() }
            source
        }
    }.getOrDefault(source)
}

/**
 * Applies embedded ISO 32000 data (annotations, `/VP` viewports, and optional
 * `/PieceInfo /ConstructionCalc` lossless state) onto [base].
 */
fun applyImportedPdfData(base: PlanDrawing, imported: ImportedBluebeamResult): PlanDrawing {
    val restored = imported.embeddedState?.let { base.applyPdfState(it) } ?: base
    val knownSymbols = restored.customSymbols.mapTo(HashSet()) { it.id }
    val newSymbols = imported.customSymbols.filter { knownSymbols.add(it.id) }
    var out = restored.copy(
        marks = restored.marks + imported.marks,
        customSymbols = restored.customSymbols + newSymbols,
    )
    // Apply standard ISO 32000 /VP viewports when the drawing isn't already calibrated
    // (for example, a PDF calibrated in Foxit, Acrobat, or Bluebeam).
    if (imported.viewports.isNotEmpty() && imported.embeddedState == null) {
        out = applyImportedViewports(out, imported.viewports)
    }
    return out
}

private fun applyImportedViewports(drawing: PlanDrawing, viewports: List<ImportedPdfViewport>): PlanDrawing {
    var calibration = drawing.calibration
    val zones = drawing.zones.toMutableList()
    for (vp in viewports) {
        val sx = vp.inchesPerPointX
        val sy = vp.inchesPerPointY
        if (!sx.isFinite() || sx <= 0.0 || !sy.isFinite() || sy <= 0.0) continue
        val anisotropic = abs(sy - sx) / sx > 1e-3
        if (vp.fullPage) {
            if (calibration.preset == null && calibration.references.isEmpty()) {
                calibration = if (!anisotropic) {
                    calibration.copy(
                        preset = StoredQuantity.of(Quantity(rationalApprox(sx), Dimension.LENGTH)),
                        mode = PlanScaleMode.UNIFORM,
                    )
                } else {
                    val span = 100.0
                    val origin = PlanPoint(
                        (vp.first.x + vp.second.x) / 2.0,
                        (vp.first.y + vp.second.y) / 2.0,
                    )
                    calibration.copy(
                        references = listOf(
                            PlanReference(
                                first = origin,
                                second = PlanPoint(origin.x + span, origin.y),
                                length = StoredQuantity.of(Quantity(rationalApprox(span * sx), Dimension.LENGTH)),
                                page = vp.page,
                            ),
                            PlanReference(
                                first = origin,
                                second = PlanPoint(origin.x, origin.y + span),
                                length = StoredQuantity.of(Quantity(rationalApprox(span * sy), Dimension.LENGTH)),
                                page = vp.page,
                            ),
                        ),
                        mode = PlanScaleMode.AXES,
                    )
                }
            }
        } else {
            val width = abs(vp.second.x - vp.first.x)
            val height = abs(vp.second.y - vp.first.y)
            if (width < 1.0 || height < 1.0) continue
            val candidate = if (!anisotropic) {
                PlanZone(
                    name = vp.name.ifBlank { "Scale zone" }.take(120),
                    page = vp.page,
                    first = vp.first,
                    second = vp.second,
                    preset = StoredQuantity.of(Quantity(rationalApprox(sx), Dimension.LENGTH)),
                    mode = PlanScaleMode.UNIFORM,
                )
            } else {
                val x0 = minOf(vp.first.x, vp.second.x) + width * 0.1
                val y0 = minOf(vp.first.y, vp.second.y) + height * 0.1
                val dx = width * 0.8
                val dy = height * 0.8
                PlanZone(
                    name = vp.name.ifBlank { "Scale zone" }.take(120),
                    page = vp.page,
                    first = vp.first,
                    second = vp.second,
                    references = listOf(
                        PlanReference(
                            first = PlanPoint(x0, y0),
                            second = PlanPoint(x0 + dx, y0),
                            length = StoredQuantity.of(Quantity(rationalApprox(dx * sx), Dimension.LENGTH)),
                            page = vp.page,
                        ),
                        PlanReference(
                            first = PlanPoint(x0, y0),
                            second = PlanPoint(x0, y0 + dy),
                            length = StoredQuantity.of(Quantity(rationalApprox(dy * sy), Dimension.LENGTH)),
                            page = vp.page,
                        ),
                    ),
                    mode = PlanScaleMode.AXES,
                )
            }
            if (zones.none { it.overlaps(candidate) }) {
                zones += candidate
            }
        }
    }
    return drawing.copy(calibration = calibration, zones = zones)
}

private fun rationalApprox(value: Double): Rational {
    val denom = 1_000_000L
    val numer = (value * denom).roundToLong().coerceAtLeast(1L)
    return Rational.of(numer, denom)
}

/**
 * Persists all edits in [drawing] directly into a new content-addressed PDF file (standard
 * ISO 32000 annotations, `/VP` scale viewports, `/Names /Dests`, and `/PieceInfo /ConstructionCalc`),
 * stores it via [PlanFiles.storeLocalPdf], and returns the updated SHA-256.
 */
fun saveDrawingIntoPdf(
    context: Context,
    source: File,
    drawing: PlanDrawing,
    formatLength: (Quantity) -> String,
): String {
    if (!source.isFile) throw IOException("The source PDF is missing.")
    val temp = File.createTempFile("cc-pdf-save-", ".pdf", context.cacheDir)
    return try {
        temp.outputStream().use { out ->
            PlanExports.writeBluebeamPdf(
                source = source,
                drawing = drawing,
                out = out,
                formatLength = formatLength,
                cacheDir = context.cacheDir,
                initPdfBox = { PDFBoxResourceLoader.init(context.applicationContext) },
                pageIndex = null,
                loadPhoto = { sha ->
                    runCatching { PlanPhotos(context).file(sha).takeIf(File::isFile)?.readBytes() }.getOrNull()
                },
            )
            out.flush()
            runCatching { out.fd.sync() }
        }
        val newSha = PlanFiles(context).storeLocalPdf(temp)
        // Warm the clean render-base cache for the new SHA by reusing the old base if available,
        // so PdfRenderer won't double-render the newly embedded /CCManaged annotations.
        val renderDir = File(context.cacheDir, "plan-render-base")
        val oldBase = File(renderDir, "${drawing.sha256}.pdf")
        val newBase = File(renderDir, "$newSha.pdf")
        if (newSha != drawing.sha256 && !newBase.isFile) {
            runCatching {
                renderDir.mkdirs()
                if (oldBase.isFile && oldBase.length() > 0L) {
                    oldBase.copyTo(newBase, overwrite = true)
                } else {
                    stripManagedAnnotations(PlanFiles(context).file(newSha), newBase, context.cacheDir)
                }
            }
        }
        newSha
    } finally {
        temp.delete()
    }
}
