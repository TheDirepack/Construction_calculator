package com.thedirepack.constructioncalc.feature.drawings

import android.content.Context
import com.thedirepack.constructioncalc.core.data.AtomicFiles
import com.thedirepack.constructioncalc.core.data.PlanExports
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.File
import java.io.Writer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class SheetLabel(val number: String, val title: String = "") {
    fun matches(query: String) = "$number $title".contains(query, ignoreCase = true)
}

internal data class CachedPdfText(
    val hasText: Boolean,
    val pages: Map<Int, String>,
    /** First 0-based page not covered by [pages], or `null` when all pages of the PDF are covered. */
    val nextUncachedPage: Int? = null,
)

private val sheetNumber = Regex("""[A-Z]{1,3}[-.]?\d{1,3}(?:[.-]\d{1,2})?[A-Z]?""")
private val sheetTitleBoilerplate = Regex(
    """^(?:PROJECT\s*NO\.?|ISSUE\s*DATE|DRAWN\s*BY|CHECKED\s*BY|APPROVED\s*BY|SCALE|DATE|REV(?:ISION)?|SHEET\s*(?:NO\.?|NUMBER)|DWG\s*NO\.?|AUTHOR|CAD\s*FILE)\b.*""",
    RegexOption.IGNORE_CASE,
)
private val validSha256 = Regex("^[0-9a-f]{64}$")

private const val LABELS_CACHE_HEADER = "CC-SHEET-LABELS-V1"
private const val TEXT_CACHE_HEADER = "CC-PDF-TEXT-V2"
private const val TEXT_CACHE_COMPLETE = "*"
private const val MAX_PAGE_TEXT_CHARS = 65_536
private const val MAX_CACHE_READ_CHARS = 8 * 1024 * 1024
private val MAX_TEXT_CACHE_HEADER_CHARS = TEXT_CACHE_HEADER.length + 1 + 1 + 1 + 10 + 1

internal fun resolveSheetLabel(explicit: String?, repeatedLabels: Set<String>, inferred: SheetLabel?): SheetLabel? {
    val cleanExplicit = explicit?.takeIf { it.isNotBlank() && it !in repeatedLabels }?.take(80)
        ?: return inferred
    val inferredTitle = inferred?.title.orEmpty()
    val redundant = inferredTitle.isNotBlank() &&
        normalizeSheetText(cleanExplicit).contains(normalizeSheetText(inferredTitle), ignoreCase = true)
    return SheetLabel(cleanExplicit, if (redundant) "" else inferredTitle)
}

internal fun titleBlockLabel(text: String): SheetLabel? {
    val lines = text.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
    val index = lines.indexOfLast(sheetNumber::matches)
    if (index < 0) return null
    val above = lines.take(index)
    val titleStart = above.indexOfLast { it.startsWith("SHEET TITLE:", ignoreCase = true) }
    val titleLines = if (titleStart >= 0) {
        listOf(above[titleStart].substringAfter(':').trim()) + above.drop(titleStart + 1)
    } else above.takeLast(4)
    val title = titleLines.takeWhile { !it.startsWith("SHEET NUMBER:", ignoreCase = true) }
        .filter { line ->
            val words = line.split(' ').filter { it.isNotEmpty() }
            val hasRealWord = words.any { w -> w.count(Char::isLetter) >= 3 && !sheetTitleBoilerplate.matches(w) }
            hasRealWord && ':' !in line && !sheetTitleBoilerplate.matches(line)
        }
        .takeLast(3).joinToString(" ")
    return SheetLabel(lines[index], title.take(120))
}

private fun escapeCacheField(value: String): String = buildString(value.length) {
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '\t' -> append("\\t")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            else -> append(ch)
        }
    }
}

private fun unescapeCacheField(value: String): String = buildString(value.length) {
    var i = 0
    while (i < value.length) {
        val ch = value[i]
        if (ch == '\\' && i + 1 < value.length) {
            when (value[i + 1]) {
                '\\' -> { append('\\'); i += 2; continue }
                't' -> { append('\t'); i += 2; continue }
                'n' -> { append('\n'); i += 2; continue }
                'r' -> { append('\r'); i += 2; continue }
            }
        }
        append(ch)
        i++
    }
}

internal fun encodeSheetLabelsCache(labels: Map<Int, SheetLabel>): String = buildString {
    append(LABELS_CACHE_HEADER).append('\n')
    labels.toSortedMap().forEach { (page, label) ->
        if (page >= 0) {
            append(page).append('\t')
                .append(escapeCacheField(label.number.take(80))).append('\t')
                .append(escapeCacheField(label.title.take(120))).append('\n')
        }
    }
}

internal fun decodeSheetLabelsCache(raw: String): Map<Int, SheetLabel>? {
    if (raw.length > MAX_CACHE_READ_CHARS) return null
    val lines = raw.lineSequence().iterator()
    if (!lines.hasNext() || lines.next() != LABELS_CACHE_HEADER) return null
    val result = linkedMapOf<Int, SheetLabel>()
    while (lines.hasNext()) {
        val line = lines.next()
        if (line.isEmpty()) continue
        val parts = line.split('\t')
        if (parts.size != 3) return null
        val page = parts[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        result[page] = SheetLabel(unescapeCacheField(parts[1]), unescapeCacheField(parts[2]))
    }
    return result
}

private fun encodedPdfTextLineLength(page: Int, escapedText: String): Int =
    page.toString().length + 1 + escapedText.length + 1

internal fun encodePdfTextCache(data: CachedPdfText, maxCacheChars: Int = MAX_CACHE_READ_CHARS): String {
    val body = StringBuilder()
    var nextUncached = data.nextUncachedPage?.takeIf { it >= 0 }
    var totalChars = MAX_TEXT_CACHE_HEADER_CHARS
    for ((page, text) in data.pages.toSortedMap()) {
        if (page < 0) continue
        if (nextUncached != null && page >= nextUncached) break
        val escaped = escapeCacheField(text.take(MAX_PAGE_TEXT_CHARS))
        val lineLen = encodedPdfTextLineLength(page, escaped)
        if (totalChars + lineLen > maxCacheChars) {
            nextUncached = page
            break
        }
        body.append(page).append('\t').append(escaped).append('\n')
        totalChars += lineLen
    }
    return buildString(MAX_TEXT_CACHE_HEADER_CHARS + body.length) {
        append(TEXT_CACHE_HEADER).append('\t')
            .append(if (data.hasText) 1 else 0).append('\t')
            .append(nextUncached?.toString() ?: TEXT_CACHE_COMPLETE).append('\n')
        append(body)
    }
}

internal fun decodePdfTextCache(raw: String, maxCacheChars: Int = MAX_CACHE_READ_CHARS): CachedPdfText? {
    if (raw.length > maxCacheChars) return null
    val lines = raw.lineSequence().iterator()
    if (!lines.hasNext()) return null
    val header = lines.next().split('\t')
    if (header.size != 3 || header[0] != TEXT_CACHE_HEADER) return null
    val hasText = when (header[1]) {
        "1" -> true
        "0" -> false
        else -> return null
    }
    val nextUncachedPage = when (val coverage = header[2]) {
        TEXT_CACHE_COMPLETE -> null
        else -> coverage.toIntOrNull()?.takeIf { it >= 0 } ?: return null
    }
    val pages = linkedMapOf<Int, String>()
    while (lines.hasNext()) {
        val line = lines.next()
        if (line.isEmpty()) continue
        val tab = line.indexOf('\t')
        if (tab <= 0) return null
        val page = line.substring(0, tab).toIntOrNull()?.takeIf { it >= 0 } ?: return null
        if (nextUncachedPage != null && page >= nextUncachedPage) return null
        pages[page] = unescapeCacheField(line.substring(tab + 1))
    }
    if (!hasText && pages.isNotEmpty()) return null
    return CachedPdfText(hasText, pages, nextUncachedPage)
}

private fun cacheFile(context: Context, sha256: String, suffix: String): File? {
    if (!validSha256.matches(sha256)) return null
    return File(File(context.cacheDir, "sheet-index"), "$sha256.$suffix")
}

private fun writeCacheAtomic(target: File, content: String) {
    runCatching {
        AtomicFiles.write(target, content.encodeToByteArray(), "${target.name}.")
    }
}

private fun readCacheText(target: File?, maxChars: Int = MAX_CACHE_READ_CHARS): String? {
    if (target == null || !target.isFile || target.length() > maxChars.toLong() * 3L) return null
    return runCatching { target.readText(Charsets.UTF_8) }.getOrNull()
}

internal suspend fun indexSheets(context: Context, sha256: String, file: File, update: (Int, SheetLabel) -> Unit) =
    withContext(Dispatchers.IO) {
        val cache = cacheFile(context, sha256, "labels.v1")
        val cached = readCacheText(cache)?.let(::decodeSheetLabelsCache)
        if (cached != null) {
            withContext(Dispatchers.Main) {
                cached.forEach { (index, label) -> update(index, label) }
            }
            return@withContext
        }
        if (cache != null && cache.isFile) cache.delete()
        if (!file.isFile) return@withContext

        PDFBoxResourceLoader.init(context)
        val resolved = linkedMapOf<Int, SheetLabel>()
        coroutineScope {
            val channel = Channel<Pair<Int, SheetLabel>>(Channel.UNLIMITED)
            val emitter = launch(Dispatchers.Main) {
                for ((index, label) in channel) update(index, label)
            }
            try {
                PDDocument.load(file, PlanExports.pdfBoxMemory(context.cacheDir, file.length())).use { pdf ->
                    val labels = pdf.documentCatalog.pageLabels?.labelsByPageIndices
                    val repeated = labels.orEmpty().asIterable().groupingBy { it }.eachCount()
                        .filterValues { it > 1 }.keys
                    // Page labels also apply to image-only pages with no text stream.
                    labels?.forEachIndexed { index, value ->
                        currentCoroutineContext().ensureActive()
                        if (value.isNotBlank() && value !in repeated && value != (index + 1).toString()) {
                            val label = SheetLabel(value.take(80))
                            resolved[index] = label
                            channel.trySend(index to label)
                        }
                    }
                    extractPageText(pdf, titleBlockOnly = true) { index, text ->
                        val inferred = titleBlockLabel(text) ?: return@extractPageText
                        val explicit = labels?.getOrNull(index)?.takeIf { it.isNotBlank() && it != (index + 1).toString() }
                        resolveSheetLabel(explicit, repeated, inferred)?.let { label ->
                            resolved[index] = label
                            channel.trySend(index to label)
                        }
                    }
                }
            } catch (_: OutOfMemoryError) {
                // Keep whatever labels were found so far; don't cache an incomplete pass.
                channel.close()
                emitter.join()
                return@coroutineScope
            } finally {
                channel.close()
            }
            emitter.join()
            cache?.let { writeCacheAtomic(it, encodeSheetLabelsCache(resolved)) }
        }
    }

private class BoundedPageWriter(private val maxChars: Int) : Writer() {
    private val buffer = StringBuilder()

    override fun write(cbuf: CharArray, off: Int, len: Int) {
        val remaining = maxChars - buffer.length
        if (remaining > 0) {
            buffer.append(cbuf, off, minOf(len, remaining))
        }
    }

    override fun flush() = Unit

    override fun close() = Unit

    fun takeAndReset(): String {
        val text = buffer.toString()
        buffer.setLength(0)
        if (buffer.capacity() > maxChars) buffer.trimToSize()
        return text
    }
}

private suspend fun extractPageText(
    pdf: PDDocument,
    titleBlockOnly: Boolean = false,
    startPageIndex: Int = 0,
    onText: (Int, String) -> Unit,
) {
    if (startPageIndex < 0 || startPageIndex >= pdf.numberOfPages) return
    val jobContext = currentCoroutineContext()
    val output = BoundedPageWriter(MAX_PAGE_TEXT_CHARS * 2)
    val stripper = object : PDFTextStripper() {
        override fun processPage(page: PDPage) {
            jobContext.ensureActive()
            val pageIndex = currentPageNo - 1
            if (pageIndex < startPageIndex) return
            super.processPage(page)
            onText(pageIndex, output.takeAndReset())
        }

        override fun processTextPosition(text: TextPosition) {
            if (!titleBlockOnly || text.xDirAdj > text.pageWidth * .85f && text.yDirAdj > text.pageHeight * .80f) {
                super.processTextPosition(text)
            }
        }
    }.apply {
        sortByPosition = true
        this.startPage = startPageIndex + 1
    }
    stripper.writeText(pdf, output)
}

internal data class PdfTextHit(
    val page: Int,
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
    val text: String,
)

private val NullWriter = object : Writer() {
    override fun write(cbuf: CharArray, off: Int, len: Int) = Unit
    override fun flush() = Unit
    override fun close() = Unit
}

private fun isSheetWhitespace(ch: Char): Boolean =
    ch.isWhitespace() || Character.getType(ch) == Character.SPACE_SEPARATOR.toInt() ||
        Character.getType(ch) == Character.LINE_SEPARATOR.toInt() ||
        Character.getType(ch) == Character.PARAGRAPH_SEPARATOR.toInt()

private fun mapCropUserPointToDisplay(
    ux: Double,
    uy: Double,
    cropWidth: Double,
    cropHeight: Double,
    rotation: Int,
): Pair<Double, Double> = when (rotation) {
    90 -> uy to ux
    180 -> (cropWidth - ux) to uy
    270 -> (cropHeight - uy) to (cropWidth - ux)
    else -> ux to (cropHeight - uy)
}

internal data class AnnotationTextBox(
    val text: String,
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
)

internal class EmbeddedPageText(
    val page: Int,
    val text: String,
    val positions: List<TextPosition?>,
    val cropWidth: Double = 0.0,
    val cropHeight: Double = 0.0,
    val rotation: Int = 0,
    val isOcrContent: Boolean = false,
    val documentOcrComplete: Boolean = false,
    val annotations: List<AnnotationTextBox> = emptyList(),
)

/** Reads one page's embedded text layer and per-character positions, or null if the page is out of range. */
internal fun readEmbeddedPageText(file: File, pageIndex: Int, cacheDir: File? = null): EmbeddedPageText? {
    if (pageIndex < 0 || !file.isFile) return null
    val rawChars = StringBuilder()
    val charPositions = ArrayList<TextPosition?>()
    var cropWidth = 0.0
    var cropHeight = 0.0
    var cropLowerLeftX = 0.0
    var cropLowerLeftY = 0.0
    var pageRotation = 0
    var pageIsOcr = false
    var docOcrComplete = false
    val annotationBoxes = mutableListOf<AnnotationTextBox>()

    val doc = if (cacheDir != null) {
        PDDocument.load(file, PlanExports.pdfBoxMemory(cacheDir, file.length()))
    } else {
        PDDocument.load(file)
    }
    doc.use { pdf ->
        if (pageIndex !in 0 until pdf.numberOfPages) return null
        docOcrComplete = isDocumentOcrComplete(pdf)
        val targetPage = pdf.getPage(pageIndex)
        pageIsOcr = isPageOcrContent(targetPage)
        val stripper = object : PDFTextStripper() {
            override fun processPage(page: PDPage) {
                val box = page.cropBox ?: page.mediaBox ?: return
                cropLowerLeftX = box.lowerLeftX.toDouble()
                cropLowerLeftY = box.lowerLeftY.toDouble()
                cropWidth = box.width.toDouble()
                cropHeight = box.height.toDouble()
                val rawRot = ((page.rotation % 360) + 360) % 360
                pageRotation = when {
                    rawRot in 45..134 -> 90
                    rawRot in 135..224 -> 180
                    rawRot in 225..314 -> 270
                    else -> 0
                }
                super.processPage(page)
            }

            override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
                if (text.isEmpty()) return
                if (textPositions.size == text.length) {
                    for (i in text.indices) {
                        rawChars.append(text[i])
                        charPositions.add(textPositions[i])
                    }
                    return
                }
                var charIdx = 0
                for (tp in textPositions) {
                    val count = tp.unicode?.length?.coerceAtLeast(1) ?: 1
                    repeat(count) {
                        if (charIdx < text.length) {
                            rawChars.append(text[charIdx])
                            charPositions.add(tp)
                            charIdx++
                        }
                    }
                }
                val fallback = textPositions.lastOrNull()
                while (charIdx < text.length) {
                    rawChars.append(text[charIdx])
                    charPositions.add(fallback)
                    charIdx++
                }
            }

            override fun writeString(text: String) {
                for (ch in text) {
                    rawChars.append(ch)
                    charPositions.add(null)
                }
            }

            override fun writeWordSeparator() {
                rawChars.append(' ')
                charPositions.add(null)
            }

            override fun writeLineSeparator() {
                rawChars.append('\n')
                charPositions.add(null)
            }
        }.apply {
            sortByPosition = true
            startPage = pageIndex + 1
            endPage = pageIndex + 1
        }
        stripper.writeText(pdf, NullWriter)
        // Collect searchable PDF annotation text (e.g. Bluebeam FreeText / Callout markups).
        if (cropWidth > 0.0 && cropHeight > 0.0) {
            for (annot in targetPage.annotations.orEmpty()) {
                val content = normalizeSheetText(annot.contents.orEmpty())
                val rect = annot.rectangle ?: continue
                if (content.isEmpty()) continue
                val ux1 = rect.lowerLeftX.toDouble() - cropLowerLeftX
                val uy1 = rect.lowerLeftY.toDouble() - cropLowerLeftY
                val ux2 = rect.upperRightX.toDouble() - cropLowerLeftX
                val uy2 = rect.upperRightY.toDouble() - cropLowerLeftY
                val corners = arrayOf(
                    ux1 to uy1,
                    ux2 to uy1,
                    ux2 to uy2,
                    ux1 to uy2,
                )
                var minX = Double.POSITIVE_INFINITY
                var minY = Double.POSITIVE_INFINITY
                var maxX = Double.NEGATIVE_INFINITY
                var maxY = Double.NEGATIVE_INFINITY
                for ((cx, cy) in corners) {
                    val (dx, dy) = mapCropUserPointToDisplay(cx, cy, cropWidth, cropHeight, pageRotation)
                    if (dx < minX) minX = dx
                    if (dy < minY) minY = dy
                    if (dx > maxX) maxX = dx
                    if (dy > maxY) maxY = dy
                }
                if (minX.isFinite() && maxX > minX && maxY > minY) {
                    annotationBoxes += AnnotationTextBox(content, minX, minY, maxX, maxY)
                }
            }
        }
    }

    if (cropWidth <= 0.0 || cropHeight <= 0.0 || rawChars.isEmpty()) {
        return EmbeddedPageText(
            page = pageIndex,
            text = "",
            positions = emptyList(),
            cropWidth = cropWidth,
            cropHeight = cropHeight,
            rotation = pageRotation,
            isOcrContent = pageIsOcr,
            documentOcrComplete = docOcrComplete,
            annotations = annotationBoxes,
        )
    }

    val normChars = StringBuilder(rawChars.length)
    val normPositions = ArrayList<TextPosition?>(rawChars.length)
    var pendingSpace = false
    for (i in 0 until rawChars.length) {
        val ch = rawChars[i]
        if (isSheetWhitespace(ch)) {
            if (normChars.isNotEmpty()) pendingSpace = true
        } else {
            if (pendingSpace) {
                normChars.append(' ')
                normPositions.add(null)
                pendingSpace = false
            }
            normChars.append(ch)
            normPositions.add(charPositions[i])
        }
    }
    return EmbeddedPageText(
        page = pageIndex,
        text = normChars.toString(),
        positions = normPositions,
        cropWidth = cropWidth,
        cropHeight = cropHeight,
        rotation = pageRotation,
        isOcrContent = pageIsOcr,
        documentOcrComplete = docOcrComplete,
        annotations = annotationBoxes,
    )
}

internal fun findEmbeddedTextHits(embedded: EmbeddedPageText, normQuery: String): List<PdfTextHit> {
    if (normQuery.isEmpty()) return emptyList()
    val normText = embedded.text
    val normPositions = embedded.positions
    val hits = mutableListOf<PdfTextHit>()
    var searchFrom = 0
    while (searchFrom <= normText.length - normQuery.length) {
        val idx = normText.indexOf(normQuery, startIndex = searchFrom, ignoreCase = true)
        if (idx < 0) break
        val end = idx + normQuery.length
        val matchedTps = (idx until end).mapNotNull { normPositions[it] }
        if (matchedTps.isNotEmpty()) {
            var minX = Double.POSITIVE_INFINITY
            var minY = Double.POSITIVE_INFINITY
            var maxX = Double.NEGATIVE_INFINITY
            var maxY = Double.NEGATIVE_INFINITY
            for (tp in matchedTps) {
                val tm = tp.textMatrix
                val tx = tm.translateX.toDouble()
                val ty = tm.translateY.toDouble()
                val ex = tp.endX.toDouble()
                val ey = tp.endY.toDouble()
                val sx = tm.shearX.toDouble()
                val sy = tm.scaleY.toDouble()
                val len = kotlin.math.hypot(sx, sy)
                val ux = if (len > 1e-6) sx / len else 0.0
                val uy = if (len > 1e-6) sy / len else 1.0
                val h = (if (tp.height > 0f) tp.height else tp.fontSize * 0.75f).toDouble().coerceAtLeast(1.0)
                val corners = arrayOf(
                    tx to ty,
                    ex to ey,
                    (tx + ux * h) to (ty + uy * h),
                    (ex + ux * h) to (ey + uy * h),
                )
                for ((cx, cy) in corners) {
                    val (dx, dy) = mapCropUserPointToDisplay(cx, cy, embedded.cropWidth, embedded.cropHeight, embedded.rotation)
                    if (dx < minX) minX = dx
                    if (dy < minY) minY = dy
                    if (dx > maxX) maxX = dx
                    if (dy > maxY) maxY = dy
                }
            }
            if (minX.isFinite() && minY.isFinite() && maxX > minX && maxY > minY) {
                hits += PdfTextHit(
                    page = embedded.page,
                    left = minX,
                    top = minY,
                    right = maxX,
                    bottom = maxY,
                    text = normText.substring(idx, end),
                )
            }
        }
        searchFrom = end
    }
    // Also match PDF annotation text (e.g. Bluebeam FreeText / Callout circuit tags).
    for (annot in embedded.annotations) {
        if (annot.text.contains(normQuery, ignoreCase = true)) {
            hits += PdfTextHit(
                page = embedded.page,
                left = annot.left,
                top = annot.top,
                right = annot.right,
                bottom = annot.bottom,
                text = annot.text,
            )
        }
    }
    return hits
}

internal fun findPageTextHits(
    file: File,
    pageIndex: Int,
    query: String,
    cacheDir: File? = null,
): List<PdfTextHit> {
    val normQuery = normalizeSheetText(query)
    if (normQuery.isEmpty() || pageIndex < 0 || !file.isFile) return emptyList()
    val embedded = readEmbeddedPageText(file, pageIndex, cacheDir) ?: return emptyList()
    return findEmbeddedTextHits(embedded, normQuery)
}

internal data class PdfTextMatches(val pages: Set<Int> = emptySet(), val status: String? = null)

internal data class PdfTextSearchResult(
    val matches: PdfTextMatches,
    /** Pages that carry an embedded text layer (not OCR). Pages missing here are scans. */
    val textPages: Set<Int> = emptySet(),
)

private const val NO_SEARCHABLE_TEXT = "This PDF has no searchable text. You can label scanned sheets or scan them with OCR."

internal suspend fun searchPdfText(context: Context, sha256: String, file: File, query: String): PdfTextMatches =
    searchPdfTextDetailed(context, sha256, file, query).matches

internal suspend fun searchPdfTextDetailed(context: Context, sha256: String, file: File, query: String): PdfTextSearchResult =
    withContext(Dispatchers.IO) {
        cacheFile(context, sha256, "text.v1")?.takeIf { it.isFile }?.delete()
        val cache = cacheFile(context, sha256, "text.v2")
        searchPdfTextWithCacheDetailed(
            cache = cache,
            fileExists = { file.isFile },
            query = query,
            extractFromPage = { startPageIndex, onPage ->
                PDFBoxResourceLoader.init(context)
                PDDocument.load(file, PlanExports.pdfBoxMemory(context.cacheDir, file.length())).use { pdf ->
                    extractPageText(pdf, startPageIndex = startPageIndex, onText = onPage)
                }
            },
        )
    }

internal suspend fun searchPdfTextWithCache(
    cache: File?,
    fileExists: () -> Boolean,
    query: String,
    maxCacheChars: Int = MAX_CACHE_READ_CHARS,
    extractFromPage: suspend (startPageIndex: Int, onPage: (Int, String) -> Unit) -> Unit,
): PdfTextMatches = searchPdfTextWithCacheDetailed(cache, fileExists, query, maxCacheChars, extractFromPage).matches

internal suspend fun searchPdfTextWithCacheDetailed(
    cache: File?,
    fileExists: () -> Boolean,
    query: String,
    maxCacheChars: Int = MAX_CACHE_READ_CHARS,
    extractFromPage: suspend (startPageIndex: Int, onPage: (Int, String) -> Unit) -> Unit,
): PdfTextSearchResult {
    val cached = readCacheText(cache, maxCacheChars)?.let { decodePdfTextCache(it, maxCacheChars) }
    if (cached == null && cache != null && cache.isFile) cache.delete()

    if (cached != null) {
        val textPages = cached.pages.filterValues { it.isNotBlank() }.keys.toMutableSet()
        val matches = cached.pages.mapNotNullTo(linkedSetOf()) { (page, normalized) ->
            if (normalized.contains(query, ignoreCase = true)) page else null
        }
        val nextUncached = cached.nextUncachedPage
            ?: return PdfTextSearchResult(
                PdfTextMatches(matches, if (cached.hasText) null else NO_SEARCHABLE_TEXT),
                textPages,
            )
        if (!fileExists()) {
            return PdfTextSearchResult(PdfTextMatches(matches, "The original PDF is missing."), textPages)
        }
        var hasText = cached.hasText
        try {
            extractFromPage(nextUncached) { page, text ->
                if (page < nextUncached || text.isBlank()) return@extractFromPage
                hasText = true
                textPages.add(page)
                val normalized = normalizeSheetText(text).take(MAX_PAGE_TEXT_CHARS)
                if (normalized.contains(query, ignoreCase = true)) matches.add(page)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: OutOfMemoryError) {
            return PdfTextSearchResult(
                PdfTextMatches(status = "Not enough memory to search text in this PDF."),
                textPages,
            )
        }
        return PdfTextSearchResult(
            PdfTextMatches(matches, if (hasText) null else NO_SEARCHABLE_TEXT),
            textPages,
        )
    }

    if (!fileExists()) return PdfTextSearchResult(PdfTextMatches(status = "The original PDF is missing."))
    val matches = linkedSetOf<Int>()
    val textPages = linkedSetOf<Int>()
    val cachedPages = linkedMapOf<Int, String>()
    var hasText = false
    var nextUncachedPage: Int? = null
    var budgetUsed = MAX_TEXT_CACHE_HEADER_CHARS
    try {
        extractFromPage(0) { page, text ->
            if (text.isBlank()) return@extractFromPage
            hasText = true
            if (page >= 0) textPages.add(page)
            val normalized = normalizeSheetText(text).take(MAX_PAGE_TEXT_CHARS)
            if (normalized.contains(query, ignoreCase = true)) matches.add(page)
            if (nextUncachedPage == null && page >= 0) {
                val escaped = escapeCacheField(normalized)
                val lineLen = encodedPdfTextLineLength(page, escaped)
                if (budgetUsed + lineLen <= maxCacheChars) {
                    cachedPages[page] = normalized
                    budgetUsed += lineLen
                } else {
                    nextUncachedPage = page
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: OutOfMemoryError) {
        return PdfTextSearchResult(
            PdfTextMatches(status = "Not enough memory to search text in this PDF."),
            textPages,
        )
    }
    val built = CachedPdfText(hasText, cachedPages, nextUncachedPage)
    if (cache != null && (built.nextUncachedPage == null || built.pages.isNotEmpty())) {
        writeCacheAtomic(cache, encodePdfTextCache(built, maxCacheChars))
    }
    return PdfTextSearchResult(
        PdfTextMatches(matches, if (hasText) null else NO_SEARCHABLE_TEXT),
        textPages,
    )
}
