package com.thedirepack.constructioncalc.feature.drawings

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.thedirepack.constructioncalc.core.data.AtomicFiles
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One OCR-recognized line in rendered page points (0,0 = top-left of the displayed page). */
@Serializable
internal data class OcrLine(
    val text: String,
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
)

internal data class OcrPage(
    val page: Int,
    val lines: List<OcrLine> = emptyList(),
    val widthPoints: Double = 0.0,
    val heightPoints: Double = 0.0,
)

private const val OCR_CACHE_FORMAT = "construction-calc/sheet-ocr"
private const val OCR_CACHE_VERSION = 2
private const val MAX_OCR_CACHE_CHARS = 1_000_000
private const val MAX_OCR_LINES = 4_000
private val validOcrSha256 = Regex("^[0-9a-f]{64}$")
private val ocrJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

@Serializable
private data class OcrCacheFile(
    val format: String = OCR_CACHE_FORMAT,
    val version: Int = OCR_CACHE_VERSION,
    val page: Int,
    val lines: List<OcrLine>,
    val widthPoints: Double = 0.0,
    val heightPoints: Double = 0.0,
)

internal fun encodeOcrCache(page: OcrPage): String =
    ocrJson.encodeToString(
        OcrCacheFile.serializer(),
        OcrCacheFile(
            page = page.page,
            lines = page.lines.take(MAX_OCR_LINES),
            widthPoints = page.widthPoints,
            heightPoints = page.heightPoints,
        ),
    )

internal fun decodeOcrCache(raw: String, expectedPage: Int): OcrPage? {
    if (raw.length > MAX_OCR_CACHE_CHARS) return null
    val decoded = runCatching { ocrJson.decodeFromString(OcrCacheFile.serializer(), raw) }.getOrNull()
        ?: return null
    if (decoded.format != OCR_CACHE_FORMAT || decoded.version != OCR_CACHE_VERSION) return null
    if (decoded.page != expectedPage || decoded.lines.size > MAX_OCR_LINES) return null
    return OcrPage(
        page = decoded.page,
        lines = decoded.lines,
        widthPoints = decoded.widthPoints.coerceAtLeast(0.0),
        heightPoints = decoded.heightPoints.coerceAtLeast(0.0),
    )
}

private data class CompactLineMapping(
    val normText: String,
    val compactText: String,
    /** Maps each index in [compactText] to its start index in [normText]. */
    val compactToNorm: IntArray,
)

private fun buildCompactMapping(rawText: String): CompactLineMapping {
    val norm = normalizeOcrText(rawText)
    val compact = StringBuilder(norm.length)
    val indices = IntArray(norm.length)
    var pos = 0
    var i = 0
    while (i < norm.length) {
        val ch = norm[i]
        // Treat mixed-fraction hyphen ("1-1/2") as ignorable space in search so "1 1/2" and "1-1/2" match.
        val isMixedFractionHyphen = ch == '-' &&
            i > 0 && norm[i - 1].isDigit() &&
            hasFractionAfter(norm, i + 1)
        if (ch != ' ' && !isMixedFractionHyphen) {
            compact.append(ch)
            indices[pos++] = i
        }
        i++
    }
    return CompactLineMapping(norm, compact.toString(), indices.copyOf(pos))
}

private fun hasFractionAfter(text: String, start: Int): Boolean {
    var i = start
    if (i >= text.length || !text[i].isDigit()) return false
    while (i < text.length && text[i].isDigit()) i++
    if (i >= text.length || text[i] != '/') return false
    i++
    return i < text.length && text[i].isDigit()
}

/**
 * Finds [query] inside OCR lines. Matching normalizes quotes, primes, dashes, fractions,
 * dimensions, and whitespace (so `"PANEL A1"` matches `"PANELA1"`, `"12'-6\""` matches
 * `"12’ - 6″"`, and `"1/2\""` matches `"½\""`). Also matches multi-word queries that wrap across
 * up to 3 spatially adjacent lines in reading order. Every occurrence gets its own box so repeated
 * matches can be stepped through individually.
 */
internal fun findOcrTextHits(page: OcrPage, query: String): List<PdfTextHit> {
    val compactQuery = normalizeForOcrSearch(query)
    if (compactQuery.isEmpty() || page.lines.isEmpty()) return emptyList()

    val mappings = page.lines.map { buildCompactMapping(it.text) }
    val hits = mutableListOf<PdfTextHit>()

    // 1. Single-line matches with proportional horizontal highlight boxes.
    for (lineIdx in page.lines.indices) {
        val line = page.lines[lineIdx]
        val map = mappings[lineIdx]
        val compactLine = map.compactText
        if (compactLine.length < compactQuery.length) continue
        val span = (line.right - line.left).takeIf { it > 0.0 } ?: continue
        var from = 0
        while (from <= compactLine.length - compactQuery.length) {
            val idx = compactLine.indexOf(compactQuery, startIndex = from, ignoreCase = true)
            if (idx < 0) break
            val end = idx + compactQuery.length
            val originalStart = map.compactToNorm[idx]
            val originalEnd = if (end < map.compactToNorm.size) {
                map.compactToNorm[end]
            } else {
                map.normText.length
            }
            val startFraction = originalStart.toDouble() / map.normText.length
            val endFraction = originalEnd.toDouble() / map.normText.length
            val boxLeft = line.left + span * startFraction
            val boxRight = line.left + span * endFraction
            if (boxRight > boxLeft) {
                hits += PdfTextHit(
                    page = page.page,
                    left = boxLeft,
                    top = line.top,
                    right = boxRight,
                    bottom = line.bottom,
                    text = map.normText.substring(originalStart, originalEnd).trim(),
                )
            }
            from = end
        }
    }

    // 2. Cross-line matches across consecutive spatially adjacent lines (up to 3 lines).
    if (page.lines.size >= 2 && compactQuery.length >= 2) {
        val crossLineHitKeys = mutableSetOf<String>()
        for (startIdx in 0 until page.lines.lastIndex) {
            val chain = mutableListOf(startIdx)
            var combined = StringBuilder(mappings[startIdx].compactText)
            val lineOffsets = mutableListOf(0)
            var nextIdx = startIdx + 1
            while (nextIdx < page.lines.size && chain.size < 3) {
                if (!areConsecutiveColumnLines(page.lines[chain.last()], page.lines[nextIdx])) break
                lineOffsets += combined.length
                combined.append(mappings[nextIdx].compactText)
                chain += nextIdx
                nextIdx++

                val joined = combined.toString()
                if (joined.length < compactQuery.length) continue
                val firstLineLen = mappings[startIdx].compactText.length
                val lastLineStart = lineOffsets.last()
                var from = 0
                while (from <= joined.length - compactQuery.length) {
                    val idx = joined.indexOf(compactQuery, startIndex = from, ignoreCase = true)
                    if (idx < 0) break
                    val end = idx + compactQuery.length
                    // Only emit hits that genuinely start in chain.first() and reach into chain.last().
                    if (idx < firstLineLen && end > lastLineStart) {
                        val key = "${chain.first()}:$idx:${chain.last()}:$end"
                        if (crossLineHitKeys.add(key)) {
                            buildCrossLineHit(page, mappings, chain, lineOffsets, idx, end)?.let { hits += it }
                        }
                    }
                    from = end
                }
            }
        }
    }

    return hits
}

private fun buildCrossLineHit(
    page: OcrPage,
    mappings: List<CompactLineMapping>,
    chain: List<Int>,
    lineOffsets: List<Int>,
    matchStart: Int,
    matchEnd: Int,
): PdfTextHit? {
    var minX = Double.POSITIVE_INFINITY
    var minY = Double.POSITIVE_INFINITY
    var maxX = Double.NEGATIVE_INFINITY
    var maxY = Double.NEGATIVE_INFINITY
    val textParts = mutableListOf<String>()

    for (pos in chain.indices) {
        val lineIdx = chain[pos]
        val line = page.lines[lineIdx]
        val map = mappings[lineIdx]
        val offset = lineOffsets[pos]
        val lineEnd = offset + map.compactText.length
        val localStart = max(0, matchStart - offset)
        val localEnd = min(map.compactText.length, matchEnd - offset)
        if (localEnd <= localStart || map.normText.isEmpty()) continue

        val normStart = map.compactToNorm[localStart]
        val normEnd = if (localEnd < map.compactToNorm.size) map.compactToNorm[localEnd] else map.normText.length
        val span = line.right - line.left
        if (span <= 0.0) continue
        val boxLeft = line.left + span * (normStart.toDouble() / map.normText.length)
        val boxRight = line.left + span * (normEnd.toDouble() / map.normText.length)
        if (boxLeft < minX) minX = boxLeft
        if (line.top < minY) minY = line.top
        if (boxRight > maxX) maxX = boxRight
        if (line.bottom > maxY) maxY = line.bottom
        textParts += map.normText.substring(normStart, normEnd).trim()
    }
    if (!minX.isFinite() || maxX <= minX || maxY <= minY) return null
    return PdfTextHit(
        page = page.page,
        left = minX,
        top = minY,
        right = maxX,
        bottom = maxY,
        text = textParts.filter { it.isNotEmpty() }.joinToString(" "),
    )
}

private val latinRecognizer: TextRecognizer by lazy {
    TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
}

private suspend fun recognizeText(bitmap: Bitmap): Text = suspendCoroutine { continuation ->
    // The ML Kit task cannot be cancelled; let it finish before the bitmap is recycled.
    latinRecognizer.process(InputImage.fromBitmap(bitmap, 0))
        .addOnSuccessListener { text -> continuation.resume(text) }
        .addOnFailureListener { error -> continuation.resumeWithException(error) }
        .addOnCanceledListener { continuation.resumeWithException(IOException("OCR was cancelled.")) }
}

private data class RenderedPage(
    val bitmap: Bitmap,
    val widthPoints: Double,
    val heightPoints: Double,
    val scale: Double,
)

private data class RenderedRoi(
    val bitmap: Bitmap,
    val transform: OcrCoordinateTransform,
)

private fun renderPageForOcr(file: File, pageIndex: Int, maxPixels: Double, maxSide: Int): RenderedPage {
    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
        PdfRenderer(descriptor).use { renderer ->
            if (pageIndex !in 0 until renderer.pageCount) {
                throw IOException("PDF page ${pageIndex + 1} is out of range.")
            }
            renderer.openPage(pageIndex).use { page ->
                val width = page.width.toDouble()
                val height = page.height.toDouble()
                if (width <= 0.0 || height <= 0.0) {
                    throw IOException("PDF page ${pageIndex + 1} has invalid dimensions.")
                }
                val area = width * height
                var scale = min(4.0, maxSide / max(width, height))
                if (area * scale * scale > maxPixels) scale = sqrt(maxPixels / area)
                val bitmapWidth = max(1, (width * scale).roundToInt())
                val bitmapHeight = max(1, (height * scale).roundToInt())
                val bitmap = Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                } catch (error: Throwable) {
                    bitmap.recycle()
                    throw error
                }
                return RenderedPage(bitmap, width, height, scale)
            }
        }
    }
}

private fun renderForOcr(file: File, pageIndex: Int): RenderedPage =
    try {
        // Up to ~32 MiB of ARGB pixels, capped at 4096 px on the long side.
        renderPageForOcr(file, pageIndex, maxPixels = 8_000_000.0, maxSide = 4096)
    } catch (_: OutOfMemoryError) {
        // Retry once at a lower resolution before giving up on the sheet.
        renderPageForOcr(file, pageIndex, maxPixels = 3_000_000.0, maxSide = 2048)
    }

/**
 * Renders the bottom-right title-block ROI at higher DPI for large plan sheets where full-page
 * downscaling makes small title-block text hard to read. Returns null on OOM or small sheets.
 */
private fun renderTitleBlockRoiForOcr(
    file: File,
    pageIndex: Int,
    widthPoints: Double,
    heightPoints: Double,
): RenderedRoi? = try {
    val roiLeft = widthPoints * 0.70
    val roiTop = heightPoints * 0.68
    val roiWidth = widthPoints - roiLeft
    val roiHeight = heightPoints - roiTop
    if (roiWidth <= 10.0 || roiHeight <= 10.0) {
        null
    } else {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            PdfRenderer(descriptor).use { renderer ->
                if (pageIndex !in 0 until renderer.pageCount) return@use null
                renderer.openPage(pageIndex).use { page ->
                    val maxPixels = 2_000_000.0
                    val maxSide = 2048.0
                    var scale = min(4.0, maxSide / max(roiWidth, roiHeight))
                    val area = roiWidth * roiHeight
                    if (area * scale * scale > maxPixels) scale = sqrt(maxPixels / area)
                    val bitmapWidth = max(1, (roiWidth * scale).roundToInt())
                    val bitmapHeight = max(1, (roiHeight * scale).roundToInt())
                    val bitmap = Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888)
                    try {
                        bitmap.eraseColor(Color.WHITE)
                        val matrix = Matrix().apply {
                            postTranslate(-roiLeft.toFloat(), -roiTop.toFloat())
                            postScale(scale.toFloat(), scale.toFloat())
                        }
                        page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    } catch (error: Throwable) {
                        bitmap.recycle()
                        throw error
                    }
                    RenderedRoi(
                        bitmap = bitmap,
                        transform = OcrCoordinateTransform(
                            scaleX = bitmapWidth / roiWidth,
                            scaleY = bitmapHeight / roiHeight,
                            pageWidthPoints = widthPoints,
                            pageHeightPoints = heightPoints,
                            originXPoints = roiLeft,
                            originYPoints = roiTop,
                        ),
                    )
                }
            }
        }
    }
} catch (_: Throwable) {
    null
}

private suspend fun recognizeBitmapLines(
    bitmap: Bitmap,
    baseTransform: OcrCoordinateTransform,
): List<OcrLine> {
    val preprocessed = preprocessBitmapForOcr(bitmap, baseTransform)
    try {
        currentCoroutineContext().ensureActive()
        val result = recognizeText(preprocessed.bitmap)
        return result.textBlocks.asSequence()
            .flatMap { it.lines.asSequence() }
            .mapNotNull { line ->
                val text = line.text.trim()
                val box = line.boundingBox
                if (text.isEmpty() || box == null || box.width() <= 0 || box.height() <= 0) {
                    null
                } else {
                    val mapped = preprocessed.transform.mapBitmapBoxToPage(
                        left = box.left.toDouble(),
                        top = box.top.toDouble(),
                        right = box.right.toDouble(),
                        bottom = box.bottom.toDouble(),
                    ) ?: return@mapNotNull null
                    OcrLine(
                        text = text,
                        left = mapped.left,
                        top = mapped.top,
                        right = mapped.right,
                        bottom = mapped.bottom,
                    )
                }
            }
            .take(MAX_OCR_LINES)
            .toList()
    } finally {
        if (preprocessed.ownsBitmap) preprocessed.bitmap.recycle()
    }
}

private fun ocrCacheFile(cacheDir: File, sha256: String, pageIndex: Int): File? {
    if (!validOcrSha256.matches(sha256) || pageIndex < 0) return null
    return File(File(cacheDir, "sheet-ocr"), "$sha256.$pageIndex.json")
}

private fun readOcrCache(file: File?, pageIndex: Int): OcrPage? {
    if (file == null || !file.isFile || file.length() > MAX_OCR_CACHE_CHARS * 3L) return null
    return runCatching { decodeOcrCache(file.readText(Charsets.UTF_8), pageIndex) }.getOrNull()
}

private fun writeOcrCache(file: File?, page: OcrPage) {
    if (file == null) return
    runCatching {
        file.parentFile?.mkdirs()
        AtomicFiles.write(file, encodeOcrCache(page).encodeToByteArray(), "${file.name}.")
    }
}

/**
 * Recognizes text on one image-only PDF page with the bundled on-device Latin model. Applies
 * adaptive image pre-processing, high-resolution title-block ROI recognition on large sheets, and
 * structural post-processing (normalization, deduplication, same-row merging, reading-order
 * reconstruction, and de-hyphenation). Results are cached per PDF hash and page so repeated
 * searches are instant. Callers must only use this when the page has no embedded text layer.
 */
internal suspend fun ocrSheetPage(
    context: Context,
    sha256: String,
    file: File,
    pageIndex: Int,
    cacheDir: File = context.cacheDir,
): OcrPage = withContext(Dispatchers.IO) {
    val cache = ocrCacheFile(cacheDir, sha256, pageIndex)
    readOcrCache(cache, pageIndex)?.let { return@withContext it }
    if (!file.isFile) throw IOException("The original PDF is missing.")

    val rendered = renderForOcr(file, pageIndex)
    val rawLines = mutableListOf<OcrLine>()
    try {
        val baseTransform = OcrCoordinateTransform(
            scaleX = rendered.bitmap.width / rendered.widthPoints,
            scaleY = rendered.bitmap.height / rendered.heightPoints,
            pageWidthPoints = rendered.widthPoints,
            pageHeightPoints = rendered.heightPoints,
        )
        rawLines += recognizeBitmapLines(rendered.bitmap, baseTransform)
    } finally {
        rendered.bitmap.recycle()
    }

    // Large architectural/electrical sheets (e.g. 42"x30") get a higher-DPI title-block ROI pass
    // so small sheet numbers and title-block fields stay legible.
    if (max(rendered.widthPoints, rendered.heightPoints) >= 1200.0 && rendered.scale < 2.0) {
        currentCoroutineContext().ensureActive()
        val roi = renderTitleBlockRoiForOcr(file, pageIndex, rendered.widthPoints, rendered.heightPoints)
        if (roi != null) {
            try {
                rawLines += recognizeBitmapLines(roi.bitmap, roi.transform)
            } finally {
                roi.bitmap.recycle()
            }
        }
    }

    val processed = postProcessOcrLines(rawLines).take(MAX_OCR_LINES)
    val page = OcrPage(
        page = pageIndex,
        lines = processed,
        widthPoints = rendered.widthPoints,
        heightPoints = rendered.heightPoints,
    )
    writeOcrCache(cache, page)
    page
}

internal data class PageTextSearch(
    val hits: List<PdfTextHit> = emptyList(),
    val hasEmbeddedText: Boolean = false,
    val usedOcr: Boolean = false,
    val status: String? = null,
)

/**
 * Searches the current sheet for [query]. Text integrated in the PDF always wins; OCR runs only
 * when the page has no embedded text at all (an image-only scan). If embedded text exists but the
 * query is absent, the sheet is not OCR'd, so stale scan text cannot shadow or duplicate it.
 */
internal suspend fun searchSheetPageText(
    context: Context,
    sha256: String,
    file: File,
    pageIndex: Int,
    query: String,
): PageTextSearch = withContext(Dispatchers.IO) {
    val normQuery = normalizeSheetText(query)
    if (normQuery.isEmpty() || pageIndex < 0) return@withContext PageTextSearch()
    if (!file.isFile) return@withContext PageTextSearch(status = "The original PDF is missing.")

    val embedded = try {
        PDFBoxResourceLoader.init(context)
        readEmbeddedPageText(file, pageIndex, context.cacheDir)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: OutOfMemoryError) {
        return@withContext PageTextSearch(status = "Not enough memory to search text on this sheet.")
    } catch (_: Exception) {
        null
    }
    if (embedded != null && embedded.text.isNotEmpty()) {
        return@withContext PageTextSearch(
            hits = findEmbeddedTextHits(embedded, normQuery),
            hasEmbeddedText = true,
        )
    }

    val ocr = try {
        ocrSheetPage(context, sha256, file, pageIndex, context.cacheDir)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: OutOfMemoryError) {
        return@withContext PageTextSearch(usedOcr = true, status = "Not enough memory to scan this sheet.")
    } catch (_: Exception) {
        return@withContext PageTextSearch(usedOcr = true, status = "OCR could not read this sheet.")
    }
    PageTextSearch(
        hits = findOcrTextHits(ocr, normQuery),
        hasEmbeddedText = false,
        usedOcr = true,
    )
}
