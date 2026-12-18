package com.thedirepack.constructioncalc.feature.drawings

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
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

internal data class OcrPage(val page: Int, val lines: List<OcrLine> = emptyList())

private const val OCR_CACHE_FORMAT = "construction-calc/sheet-ocr"
private const val OCR_CACHE_VERSION = 1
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
)

internal fun encodeOcrCache(page: OcrPage): String =
    ocrJson.encodeToString(
        OcrCacheFile.serializer(),
        OcrCacheFile(page = page.page, lines = page.lines.take(MAX_OCR_LINES)),
    )

internal fun decodeOcrCache(raw: String, expectedPage: Int): OcrPage? {
    if (raw.length > MAX_OCR_CACHE_CHARS) return null
    val decoded = runCatching { ocrJson.decodeFromString(OcrCacheFile.serializer(), raw) }.getOrNull()
        ?: return null
    if (decoded.format != OCR_CACHE_FORMAT || decoded.version != OCR_CACHE_VERSION) return null
    if (decoded.page != expectedPage || decoded.lines.size > MAX_OCR_LINES) return null
    return OcrPage(decoded.page, decoded.lines)
}

/**
 * Finds [query] inside OCR lines. OCR often drops or inserts spaces (for example "PANEL A1"
 * comes back as "PANELA1"), so matching ignores all whitespace while boxes still map to the
 * original character span within the line. Every occurrence gets its own box so repeated matches
 * can be stepped through individually.
 */
internal fun findOcrTextHits(page: OcrPage, query: String): List<PdfTextHit> {
    val compactQuery = normalizeSheetText(query).replace(" ", "")
    if (compactQuery.isEmpty() || page.lines.isEmpty()) return emptyList()
    val hits = mutableListOf<PdfTextHit>()
    for (line in page.lines) {
        val normLine = normalizeSheetText(line.text)
        val compactLine = normLine.replace(" ", "")
        if (compactLine.length < compactQuery.length) continue
        val span = (line.right - line.left).takeIf { it > 0.0 } ?: continue
        val compactIndices = IntArray(compactLine.length)
        var compactPos = 0
        for (index in normLine.indices) {
            if (normLine[index] != ' ') compactIndices[compactPos++] = index
        }
        var from = 0
        while (from <= compactLine.length - compactQuery.length) {
            val idx = compactLine.indexOf(compactQuery, startIndex = from, ignoreCase = true)
            if (idx < 0) break
            val end = idx + compactQuery.length
            val originalStart = compactIndices[idx]
            val originalEnd = if (end < compactIndices.size) compactIndices[end] else normLine.length
            val startFraction = originalStart.toDouble() / normLine.length
            val endFraction = originalEnd.toDouble() / normLine.length
            val boxLeft = line.left + span * startFraction
            val boxRight = line.left + span * endFraction
            if (boxRight > boxLeft) {
                hits += PdfTextHit(
                    page = page.page,
                    left = boxLeft,
                    top = line.top,
                    right = boxRight,
                    bottom = line.bottom,
                    text = normLine.substring(originalStart, originalEnd),
                )
            }
            from = end
        }
    }
    return hits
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
                return RenderedPage(bitmap, width, height)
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
 * Recognizes text on one image-only PDF page with the bundled on-device Latin model. Results are
 * cached per PDF hash and page so repeated searches are instant. Callers must only use this when
 * the page has no embedded text layer.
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
    val lines: List<OcrLine>
    try {
        currentCoroutineContext().ensureActive()
        val result = recognizeText(rendered.bitmap)
        val scaleX = rendered.bitmap.width / rendered.widthPoints
        val scaleY = rendered.bitmap.height / rendered.heightPoints
        lines = result.textBlocks.asSequence()
            .flatMap { it.lines.asSequence() }
            .mapNotNull { line ->
                val text = line.text.trim()
                val box = line.boundingBox
                if (text.isEmpty() || box == null || box.width() <= 0 || box.height() <= 0) {
                    null
                } else {
                    OcrLine(
                        text = text,
                        left = (box.left / scaleX).coerceIn(0.0, rendered.widthPoints),
                        top = (box.top / scaleY).coerceIn(0.0, rendered.heightPoints),
                        right = (box.right / scaleX).coerceIn(0.0, rendered.widthPoints),
                        bottom = (box.bottom / scaleY).coerceIn(0.0, rendered.heightPoints),
                    ).takeIf { it.right > it.left && it.bottom > it.top }
                }
            }
            .take(MAX_OCR_LINES)
            .toList()
    } finally {
        rendered.bitmap.recycle()
    }
    val page = OcrPage(pageIndex, lines)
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
