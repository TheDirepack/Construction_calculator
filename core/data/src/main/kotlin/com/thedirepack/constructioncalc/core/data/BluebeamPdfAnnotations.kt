package com.thedirepack.constructioncalc.core.data

import com.thedirepack.constructioncalc.core.measure.Quantity
import com.thedirepack.constructioncalc.core.model.PlanArrowStyle
import com.thedirepack.constructioncalc.core.model.PlanCustomSymbol
import com.thedirepack.constructioncalc.core.model.PlanDashStyle
import com.thedirepack.constructioncalc.core.model.PlanDrawing
import com.thedirepack.constructioncalc.core.model.PlanDrawingPdfState
import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.thedirepack.constructioncalc.core.model.PlanMarkStatus
import com.thedirepack.constructioncalc.core.model.PlanPath
import com.thedirepack.constructioncalc.core.model.PlanPathMeasurement
import com.thedirepack.constructioncalc.core.model.PlanPoint
import com.thedirepack.constructioncalc.core.model.PlanReviewState
import com.thedirepack.constructioncalc.core.model.PlanRunRoute
import com.thedirepack.constructioncalc.core.model.PlanSymbolPlacement
import com.thedirepack.constructioncalc.core.model.PlanSymbolSource
import com.thedirepack.constructioncalc.core.model.measurePath
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.common.PDStream
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceGray
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceRGB
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.filter.FilterFactory
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationUnknown
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Calendar
import java.util.IdentityHashMap
import java.util.Locale
import java.util.TimeZone
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.InflaterInputStream
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Reading and writing of Bluebeam-compatible ISO 32000 annotations embedded in PDFs: count
 * measurements (`/Polygon` + `/IT /PolygonCount`), calibrated measurements (`/LineDimension` and
 * friends with `/Measure`), callouts, clouds, text boxes and rectangles, plus the hidden
 * `/Text` state replies that carry the markups-list checkbox and review status.
 *
 * The reader never mutates the document; the writer loads its own copy of the source PDF and
 * saves to a new stream, so the caller's file is never modified. All coordinates cross the
 * boundary between PDF user space (unrotated, origin bottom-left) and Construction Calc page
 * points (top-left origin, rotation applied) through [PageGeometry], which is the exact inverse
 * of [PlanExports]' `cropBoxInUserSpace`.
 */

// ---------------------------------------------------------------------------
// Results
// ---------------------------------------------------------------------------

/** A count group reconstructed from `/PolygonCount` annotations. */
data class ImportedCountGroup(
    val label: String,
    val color: Long?,
    val status: PlanMarkStatus,
    /** Ids of the imported [PlanMark]s (one per pin, root first). */
    val pinMarkIds: List<String>,
    /** The root annotation's `/NumCounts`, kept verbatim for the audit; may not match the pin count. */
    val reportedCount: Int,
) {
    val pinCount: Int get() = pinMarkIds.size
}

/** A measurement reconstructed from a dimension annotation. */
data class ImportedDimension(
    /** The DIMENSION mark created for linear/poly-line measurements, or null for area measurements. */
    val mark: PlanMark?,
    /** Display string from `/Contents` with CRLF normalized; may be blank. */
    val display: String,
    /** Measured value in [unit] (square units when [area]); null when no `/Measure` scale was found. */
    val measured: Double?,
    val unit: String,
    /** True for `/PolygonDimension`, whose value is an area. */
    val area: Boolean = false,
)

/** An embedded image annotation recovered from a PDF (JPEG or PNG bytes, keyed by SHA-256). */
class ImportedBluebeamPhoto(val sha256: String, val data: ByteArray)

/** A calibrated ISO 32000-1 §12.9 `/VP` viewport recovered from a PDF page. */
data class ImportedPdfViewport(
    val page: Int,
    val name: String,
    val first: PlanPoint,
    val second: PlanPoint,
    /** Real inches per rendered display point along the display X and Y axes. */
    val inchesPerPointX: Double,
    val inchesPerPointY: Double,
    /** True when the viewport covers essentially the entire page (>= 85% width and height). */
    val fullPage: Boolean,
)

data class ImportedBluebeamResult(
    /** Every imported markup, in page and annotation order. */
    val marks: List<PlanMark>,
    val countGroups: List<ImportedCountGroup>,
    val dimensions: List<ImportedDimension>,
    val callouts: List<PlanMark>,
    val clouds: List<PlanMark>,
    val textBoxes: List<PlanMark>,
    val rectangles: List<PlanMark>,
    /** Generated checkmark glyphs needed by the imported count marks. */
    val customSymbols: List<PlanCustomSymbol> = emptyList(),
    /** Non-fatal problems found while reading (stale counts, missing reply targets, ...). */
    val warnings: List<String> = emptyList(),
    val inks: List<PlanMark> = emptyList(),
    val highlights: List<PlanMark> = emptyList(),
    val lines: List<PlanMark> = emptyList(),
    val arrows: List<PlanMark> = emptyList(),
    val cloudCallouts: List<PlanMark> = emptyList(),
    /** Embedded image payloads referenced by imported PHOTO marks. */
    val photos: List<ImportedBluebeamPhoto> = emptyList(),
    /** Standard ISO 32000 `/VP` scale viewports (page scale and detail scale zones). */
    val viewports: List<ImportedPdfViewport> = emptyList(),
    /** Lossless Construction Calc state from `/Root /PieceInfo /ConstructionCalc`, when present. */
    val embeddedState: PlanDrawingPdfState? = null,
) {
    val isEmpty: Boolean get() = marks.isEmpty() && viewports.isEmpty() && embeddedState == null

    companion object {
        fun empty() = ImportedBluebeamResult(
            emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
        )
    }
}

// ---------------------------------------------------------------------------
// Page geometry: unrotated PDF user space <-> displayed page points
// ---------------------------------------------------------------------------

internal data class PageGeometry(val crop: PDRectangle, val rotation: Int, val userUnit: Float) {
    val displayWidth: Float get() = if (rotation == 90 || rotation == 270) crop.height else crop.width
    val displayHeight: Float get() = if (rotation == 90 || rotation == 270) crop.width else crop.height

    /** PDF user space (unrotated, bottom-left origin) to displayed page points (top-left origin). */
    fun toDisplay(x: Float, y: Float): PlanPoint {
        val rx = x - crop.lowerLeftX
        val ry = y - crop.lowerLeftY
        val (sx, sy) = when (rotation) {
            90 -> ry to rx
            180 -> (crop.width - rx) to ry
            270 -> (crop.height - ry) to (crop.width - rx)
            else -> rx to (crop.height - ry)
        }
        return PlanPoint(sx.toDouble(), sy.toDouble())
    }

    /** Displayed page points (top-left origin) to PDF user space. */
    fun toUserSpace(sx: Float, sy: Float): FloatArray = when (rotation) {
        90 -> floatArrayOf(crop.lowerLeftX + sy, crop.lowerLeftY + sx)
        180 -> floatArrayOf(crop.lowerLeftX + crop.width - sx, crop.lowerLeftY + sy)
        270 -> floatArrayOf(crop.lowerLeftX + crop.width - sy, crop.lowerLeftY + crop.height - sx)
        else -> floatArrayOf(crop.lowerLeftX + sx, crop.lowerLeftY + crop.height - sy)
    }

    fun pointToUserSpace(point: PlanPoint): FloatArray = toUserSpace(point.x.toFloat(), point.y.toFloat())

    /** User-space axis-aligned bounds of a displayed-space rectangle. */
    fun rectToUserSpace(left: Float, top: Float, right: Float, bottom: Float): FloatArray {
        val corners = listOf(
            toUserSpace(left, top),
            toUserSpace(right, top),
            toUserSpace(right, bottom),
            toUserSpace(left, bottom),
        )
        val xs = corners.map { it[0] }
        val ys = corners.map { it[1] }
        return floatArrayOf(xs.min(), ys.min(), xs.max(), ys.max())
    }

    /** Bounding rectangle of a set of user-space points. */
    fun boundsOf(points: List<FloatArray>): FloatArray {
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (p in points) {
            minX = minOf(minX, p[0]); maxX = maxOf(maxX, p[0])
            minY = minOf(minY, p[1]); maxY = maxOf(maxY, p[1])
        }
        return floatArrayOf(minX, minY, maxX, maxY)
    }

    /** Unit vectors of the display axes in user space: right and down. */
    fun displayAxes(): Pair<FloatArray, FloatArray> {
        val o = toUserSpace(0f, 0f)
        val rx = toUserSpace(1f, 0f)
        val dy = toUserSpace(0f, 1f)
        fun unit(v: FloatArray): FloatArray {
            val len = hypot((v[0] - o[0]).toDouble(), (v[1] - o[1]).toDouble()).toFloat()
            return floatArrayOf((v[0] - o[0]) / len, (v[1] - o[1]) / len)
        }
        return unit(rx) to unit(dy)
    }

    companion object {
        fun of(page: PDPage): PageGeometry {
            val crop = page.cropBox ?: page.mediaBox
                ?: throw IOException("A PDF page has no bounds.")
            val rotation = ((page.rotation % 360) + 360) % 360
            val normalized = when {
                rotation >= 45 && rotation < 135 -> 90
                rotation >= 135 && rotation < 225 -> 180
                rotation >= 225 && rotation < 315 -> 270
                else -> 0
            }
            val userUnit = runCatching { page.userUnit }.getOrDefault(1f).let { if (it.isFinite() && it > 0f) it else 1f }
            return PageGeometry(crop, normalized, userUnit)
        }
    }
}

// ---------------------------------------------------------------------------
// Small PDF helpers
// ---------------------------------------------------------------------------

private fun name(value: String): COSName = COSName.getPDFName(value)

private fun dictFloatArray(d: COSDictionary, key: String): FloatArray? =
    d.getCOSArray(name(key))?.toFloatArray()?.takeIf { it.isNotEmpty() }

private fun dictFloat(d: COSDictionary, key: String): Float? =
    (d.getDictionaryObject(name(key)) as? COSNumber)?.floatValue()

private fun dictInt(d: COSDictionary, key: String): Int? =
    (d.getDictionaryObject(name(key)) as? COSNumber)?.intValue()

private fun dictString(d: COSDictionary, key: String): String? = d.getString(name(key))

private fun floatArray(values: FloatArray): COSArray =
    COSArray().also { arr -> values.forEach { arr.add(COSFloat(it)) } }

private fun floatArray(values: List<Float>): COSArray =
    COSArray().also { arr -> values.forEach { arr.add(COSFloat(it)) } }

private fun cosString(s: String): COSString = COSString(s)

private fun resolveIndirect(base: COSBase?): COSDictionary? = when (base) {
    is COSDictionary -> base
    is COSObject -> (base.getObject() as? COSDictionary)
    else -> null
}

/** Dictionaries read back from a saved file come back wrapped in [COSObject] indirect references. */
private fun asDict(base: COSBase?): COSDictionary? = resolveIndirect(base)

private fun resolveBase(base: COSBase?): COSBase? = when (base) {
    is COSObject -> base.getObject()
    else -> base
}


/** `D:YYYYMMDDHHmmSSOHH'mm'` → epoch millis, or null when unparseable. */
internal fun parsePdfDate(raw: String?): Long? {
    if (raw.isNullOrBlank()) return null
    val match = Regex("""^D:(\d{4})(\d{2})?(\d{2})?(\d{2})?(\d{2})?(\d{2})?\s*([Zz]|[+-]\d{2}'?\d{2}'?)?$""").matchEntire(raw.trim())
        ?: return null
    val groups = match.groupValues
    fun part(i: Int, default: Int) = groups[i].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: default
    val year = part(1, 1970)
    val month = part(2, 1)
    val day = part(3, 1)
    val hour = part(4, 0)
    val minute = part(5, 0)
    val second = part(6, 0)
    val tzGroup = groups[7]
    val tz: TimeZone = when {
        tzGroup.isEmpty() || tzGroup.equals("Z", ignoreCase = true) -> TimeZone.getTimeZone("UTC")
        else -> {
            val sign = if (tzGroup.startsWith("-")) "-" else "+"
            val digits = tzGroup.drop(1).replace("'", "")
            val hours = digits.take(2).toIntOrNull() ?: 0
            val minutes = digits.drop(2).take(2).toIntOrNull() ?: 0
            // java.util.TimeZone only accepts GMT±hh:mm style IDs
            TimeZone.getTimeZone("GMT$sign${"%02d".format(hours)}:${"%02d".format(minutes)}")
        }
    }
    return runCatching {
        Calendar.getInstance(tz, Locale.US).apply {
            clear()
            set(year, month - 1, day, hour, minute, second)
        }.timeInMillis
    }.getOrNull()
}

/** Epoch millis → `D:YYYYMMDDHHmmSSOHH'mm'` in the local time zone. */
internal fun formatPdfDate(millis: Long): String {
    val tz = TimeZone.getDefault()
    val cal = Calendar.getInstance(tz, Locale.US).apply { timeInMillis = millis }
    val offsetMs = tz.getOffset(millis)
    val sign = if (offsetMs >= 0) "+" else "-"
    val absMs = abs(offsetMs)
    val oh = absMs / 3_600_000
    val om = (absMs % 3_600_000) / 60_000
    return String.format(
        Locale.US,
        "D:%04d%02d%02d%02d%02d%02d%s%02d'%02d'",
        cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH),
        cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), cal.get(Calendar.SECOND),
        sign, oh, om,
    )
}

private val NM_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"

/**
 * Deterministic 16-letter uppercase annotation name for [seed] (a string that already contains the
 * drawing id and an ordinal), in the same style Bluebeam writes. Deriving names from the exported
 * drawing instead of a random source keeps identical inputs byte-identical across runs and gives
 * the same annotation the same /NM every time it is exported.
 */
internal fun newAnnotationName(seed: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest("construction-calc/annot/$seed".encodeToByteArray())
    return buildString(16) {
        for (i in 0 until 16) append(NM_ALPHABET[(digest[i].toInt() and 0xFF) % NM_ALPHABET.length])
    }
}

private fun clampColorComponent(v: Float): Int = (v.coerceIn(0f, 1f) * 255f).roundToInt()

private fun rgbLong(r: Float, g: Float, b: Float): Long =
    (0xFFL shl 24) or (clampColorComponent(r).toLong() shl 16) or (clampColorComponent(g).toLong() shl 8) or clampColorComponent(b).toLong()

private fun cosColorToLong(arr: FloatArray?): Long? = when {
    arr == null -> null
    arr.size >= 4 -> rgbLong(arr[arr.size - 3], arr[arr.size - 2], arr[arr.size - 1])
    arr.size == 3 -> rgbLong(arr[0], arr[1], arr[2])
    arr.size == 1 -> rgbLong(arr[0], arr[0], arr[0])
    else -> null
}

private fun longToRgbFloats(color: Long): FloatArray = floatArrayOf(
    ((color shr 16) and 0xFF).toFloat() / 255f,
    ((color shr 8) and 0xFF).toFloat() / 255f,
    (color and 0xFF).toFloat() / 255f,
)

private fun colorHex(color: Long): String = String.format(Locale.US, "%02X%02X%02X", (color shr 16) and 0xFF, (color shr 8) and 0xFF, color and 0xFF)

private fun normalizeNewlines(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n')

/** Strips XFA/XHTML markup (`/RC`) down to plain text lines. */
private fun stripRichText(rc: String): String =
    rc.replace(Regex("(?i)<br\\s*/?>"), "\n")
        .replace(Regex("(?i)</p\\s*>"), "\n")
        .replace(Regex("(?i)</div\\s*>"), "\n")
        .replace(Regex("<[^>]*>"), "")
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&nbsp;", " ")
        .lines().map { it.trim() }.joinToString("\n")
        .trim('\n')

/** State name → plan status, per the markup-list mapping used by Bluebeam revu. */
private fun statusForState(state: String?): PlanMarkStatus = when (state?.trim()?.lowercase(Locale.US)) {
    "marked", "accepted", "completed" -> PlanMarkStatus.VERIFIED
    "rejected", "cancelled", "canceled" -> PlanMarkStatus.RESOLVED
    "inprogress", "in progress", "in_progress" -> PlanMarkStatus.IN_PROGRESS
    else -> PlanMarkStatus.OPEN
}

private fun pdfSafeLiteral(text: String): String = buildString(text.length) {
    for (ch in text) {
        when (ch) {
            '\\', '(', ')' -> append('\\').append(ch)
            '\n', '\r', '\t' -> append(' ')
            else -> {
                val code = ch.code
                if (code in 32..126) append(ch) else append('?')
            }
        }
    }
}
// ───────────────────────────────────────────────────────────────────────────
// Reader
// ───────────────────────────────────────────────────────────────────────────

/**
 * Reads Bluebeam/ISO-32000 annotations from a PDF. Never throws for malformed individual
 * annotations: a broken annotation is skipped with a warning instead of failing the import.
 */
object BluebeamPdfReader {

    /** Reads every page (or just [page], 0-based) of [file]. */
    fun read(
        file: File,
        page: Int? = null,
        skipManagedWhenPieceInfoPresent: Boolean = false,
    ): ImportedBluebeamResult {
        if (!file.isFile) throw IOException("The source PDF is missing.")
        val cache = file.parentFile ?: File(System.getProperty("java.io.tmpdir") ?: ".")
        PDDocument.load(file, PlanExports.pdfBoxMemory(cache, file.length())).use { document ->
            return read(document, page, skipManagedWhenPieceInfoPresent)
        }
    }

    internal fun read(
        document: PDDocument,
        targetPage: Int? = null,
        skipManagedWhenPieceInfoPresent: Boolean = false,
    ): ImportedBluebeamResult {
        val pageCount = document.numberOfPages
        if (targetPage != null && targetPage !in 0 until pageCount) {
            throw IOException("Page ${targetPage + 1} is outside this PDF ($pageCount pages).")
        }
        val embeddedState = if (targetPage == null) readConstructionCalcPieceInfo(document) else null
        val skipManaged = skipManagedWhenPieceInfoPresent && embeddedState != null
        val pages = if (targetPage != null) listOf(targetPage) else (0 until pageCount).toList()
        val acc = Accumulator(embeddedState = embeddedState)
        val destinations = namedDestinations(document)
        for (pageIndex in pages) {
            readPage(document, pageIndex, acc, destinations, skipManaged = skipManaged)
        }
        return acc.build()
    }

    private class Accumulator(val embeddedState: PlanDrawingPdfState? = null) {
        val marks = mutableListOf<PlanMark>()
        val countGroups = mutableListOf<ImportedCountGroup>()
        val dimensions = mutableListOf<ImportedDimension>()
        val callouts = mutableListOf<PlanMark>()
        val clouds = mutableListOf<PlanMark>()
        val textBoxes = mutableListOf<PlanMark>()
        val rectangles = mutableListOf<PlanMark>()
        val inks = mutableListOf<PlanMark>()
        val highlights = mutableListOf<PlanMark>()
        val lines = mutableListOf<PlanMark>()
        val arrows = mutableListOf<PlanMark>()
        val cloudCallouts = mutableListOf<PlanMark>()
        val customSymbols = linkedMapOf<String, PlanCustomSymbol>()
        val photosBySha = linkedMapOf<String, ImportedBluebeamPhoto>()
        val viewports = mutableListOf<ImportedPdfViewport>()
        val warnings = mutableListOf<String>()

        fun warn(message: String) {
            if (warnings.size < 50) warnings += message
        }

        fun build() = ImportedBluebeamResult(
            marks = marks.toList(),
            countGroups = countGroups.toList(),
            dimensions = dimensions.toList(),
            callouts = callouts.toList(),
            clouds = clouds.toList(),
            textBoxes = textBoxes.toList(),
            rectangles = rectangles.toList(),
            customSymbols = customSymbols.values.toList(),
            warnings = warnings.toList(),
            inks = inks.toList(),
            highlights = highlights.toList(),
            lines = lines.toList(),
            arrows = arrows.toList(),
            cloudCallouts = cloudCallouts.toList(),
            photos = photosBySha.values.toList(),
            viewports = viewports.toList(),
            embeddedState = embeddedState,
        )
    }

    private class PageContext(
        val pageIndex: Int,
        val geometry: PageGeometry,
        val document: PDDocument,
        val dicts: List<COSDictionary>,
        val indexOf: IdentityHashMap<COSDictionary, Int>,
        val byNm: Map<String, Int>,
        val pageDictionary: COSDictionary,
        /** Latest state reply per (target annotation index, model). */
        val latestState: Map<Pair<Int, String>, StateReply>,
        /** Named destinations from the catalog (`/Dests` and the `/Names /Dests` name tree). */
        val destinations: Map<String, COSBase>,
        val warnings: MutableList<String>,
    ) {
        val subtypeOf: (Int) -> String = { dicts[it].getNameAsString(name("Subtype")) ?: "" }
        val intentOf: (Int) -> String? = { dicts[it].getNameAsString(name("IT")) }

        fun irtIndexOf(d: COSDictionary): Int? {
            val target = resolveIndirect(d.getItem(name("IRT"))) ?: return null
            return indexOf[target]
        }

        /** Latest state reply for [index], preferring the `Marked` model over `Review`. */
        fun statusOf(index: Int): Pair<PlanMarkStatus, Long?> {
            val reply = latestState[index to "marked"] ?: latestState[index to "review"]
                ?: return PlanMarkStatus.OPEN to null
            return statusForState(reply.state) to reply.time
        }
    }

    private data class StateReply(val target: Int, val model: String, val state: String, val time: Long)

    private fun readPage(
        document: PDDocument,
        pageIndex: Int,
        acc: Accumulator,
        destinations: Map<String, COSBase>,
        skipManaged: Boolean = false,
    ) {
        val page = document.getPage(pageIndex)
        val geometry = PageGeometry.of(page)
        readPageViewports(page, pageIndex, geometry, acc, skipManaged = skipManaged)
        val annots = page.annotations
        val managedName = name(CC_MANAGED_KEY)
        val dicts = if (skipManaged) {
            annots.map { it.cosObject }.filterNot { it.getBoolean(managedName, false) }
        } else {
            annots.map { it.cosObject }
        }

        val indexOf = IdentityHashMap<COSDictionary, Int>()
        dicts.forEachIndexed { i, d -> indexOf[d] = i }
        val byNm = HashMap<String, Int>()
        dicts.forEachIndexed { i, d ->
            dictString(d, "NM")?.takeIf { it.isNotBlank() }?.let { nm -> byNm.putIfAbsent(nm, i) }
        }

        // Step 3: index hidden state replies first. They are never surfaced as marks.
        val replyIndices = HashSet<Int>()
        val replies = mutableListOf<StateReply>()
        dicts.forEachIndexed { i, d ->
            if (d.getNameAsString(name("Subtype")) != "Text") return@forEachIndexed
            val model = d.getString(name("StateModel"))
            if (model != null) replyIndices += i // hidden status reply, not a markup
            if (model == null) return@forEachIndexed
            val irtDict = resolveIndirect(d.getItem(name("IRT")))
            val target = irtDict?.let { indexOf[it] }
            if (target == null) {
                acc.warn("Page ${pageIndex + 1}: ignored a state reply whose /IRT target is outside the page.")
                return@forEachIndexed
            }
            val time = parsePdfDate(d.getString(name("M")))
                ?: parsePdfDate(d.getString(name("CreationDate")))
                ?: (Long.MIN_VALUE + i)
            replies += StateReply(target, model.trim().lowercase(), d.getString(name("State"))?.trim() ?: "", time)
        }
        val latestState = HashMap<Pair<Int, String>, StateReply>()
        replies.forEach { reply ->
            val key = reply.target to reply.model
            val current = latestState[key]
            if (current == null || reply.time >= current.time) latestState[key] = reply
        }

        val ctx = PageContext(
            pageIndex = pageIndex,
            geometry = geometry,
            document = document,
            dicts = dicts,
            indexOf = indexOf,
            byNm = byNm,
            pageDictionary = page.cosObject,
            latestState = latestState,
            destinations = destinations,
            warnings = acc.warnings,
        )

        // Step 4: count groups first so their pins are not double-processed as generic polygons.
        val consumed = BooleanArray(dicts.size)
        readCountGroups(ctx, acc, consumed)

        for (i in replyIndices) consumed[i] = true

        // Steps 5-6: everything else.
        for (i in dicts.indices) {
            if (consumed[i]) continue
            val d = dicts[i]
            val subtype = ctx.subtypeOf(i)
            try {
                when (subtype) {
                    "Line" -> when (ctx.intentOf(i)) {
                        "LineDimension" -> readMeasureLine(ctx, acc, i)
                        else -> readNonDimensionLine(ctx, acc, i)
                    }
                    "PolyLine" -> readMeasurePolyline(ctx, acc, i)
                    "Polygon" -> when (ctx.intentOf(i)) {
                        "PolygonDimension" -> readMeasurePolygon(ctx, acc, i)
                        "PolygonCloud" -> readCloud(ctx, acc, i)
                        else -> Unit // PolygonCount pins were consumed by the count-group pass.
                    }
                    "FreeText" -> when (ctx.intentOf(i)) {
                        "FreeTextCallout" -> readCallout(ctx, acc, i)
                        else -> readTextBox(ctx, acc, i)
                    }
                    "Square" -> readSquare(ctx, acc, i)
                    "Ink" -> readInk(ctx, acc, i)
                    "Text" -> readStickyNote(ctx, acc, i)
                    "Highlight", "Underline", "StrikeOut", "Squiggly" -> readTextMarkup(ctx, acc, i)
                    "Stamp" -> readStamp(ctx, acc, i)
                    "Link" -> readLink(ctx, acc, i)
                    else -> Unit // Unsupported annotation types are ignored.
                }
            } catch (error: Exception) {
                acc.warn("Page ${pageIndex + 1}: skipped annotation ${i + 1} ($subtype): ${error.message ?: error.javaClass.simpleName}")
            }
        }
    }

    // --- Count groups (Section 4.1 step 4) -----------------------------------

    private fun readCountGroups(ctx: PageContext, acc: Accumulator, consumed: BooleanArray) {
        val indices = ctx.dicts.indices.filter { idx ->
            ctx.subtypeOf(idx) == "Polygon" && ctx.intentOf(idx) == "PolygonCount"
        }
        if (indices.isEmpty()) return
        val inGroup = indices.toSet()
        val roots = indices.filter { ctx.irtIndexOf(ctx.dicts[it]) == null }

        // children[child] = root index; built from /IRT first, then the /GroupNesting fallback.
        val childrenOf = LinkedHashMap<Int, MutableList<Int>>()
        val attached = HashSet<Int>()
        for (child in indices) {
            val parent = ctx.irtIndexOf(ctx.dicts[child]) ?: continue
            if (parent in inGroup && ctx.irtIndexOf(ctx.dicts[parent]) == null) {
                childrenOf.getOrPut(parent) { mutableListOf() } += child
                attached += child
            }
        }
        for (root in roots) {
            val nesting = ctx.dicts[root].getCOSArray(name("GroupNesting")) ?: continue
            val seen = childrenOf[root]?.toMutableSet() ?: mutableSetOf()
            for (i in 0 until nesting.size()) {
                val nm = when (val item = nesting.get(i)) {
                    is COSName -> item.name
                    is COSString -> item.string
                    else -> null
                } ?: continue
                val childIndex = ctx.byNm[nm] ?: continue
                if (childIndex == root || childIndex !in inGroup || childIndex in attached) continue
                if (seen.add(childIndex)) {
                    childrenOf.getOrPut(root) { mutableListOf() } += childIndex
                    attached += childIndex
                }
            }
        }

        for (root in roots) {
            attachCountGroup(ctx, acc, root, (childrenOf[root] ?: emptyList()).distinct().sorted(), consumed)
        }
        // Orphaned pins (their root vanished) become singleton groups rather than disappearing.
        for (idx in indices) {
            if (consumed[idx]) continue
            val hasParent = ctx.irtIndexOf(ctx.dicts[idx]) != null
            if (hasParent) {
                acc.warn("Page ${ctx.pageIndex + 1}: count pin ${dictString(ctx.dicts[idx], "NM") ?: "?"} has a missing root; imported as a singleton.")
            }
            attachCountGroup(ctx, acc, idx, emptyList(), consumed)
        }
    }

    private fun attachCountGroup(
        ctx: PageContext,
        acc: Accumulator,
        root: Int,
        children: List<Int>,
        consumed: BooleanArray,
    ) {
        val rootDict = ctx.dicts[root]
        val members = listOf(root) + children
        consumed[root] = true
        children.forEach { consumed[it] = true }

        val label = countLabel(rootDict)
        val color = cosColorToLong(dictFloatArray(rootDict, "IC")) ?: cosColorToLong(dictFloatArray(rootDict, "C"))
        val (status, statusTime) = ctx.statusOf(root)
        val reported = dictInt(rootDict, "NumCounts") ?: -1
        if (reported != members.size) {
            acc.warn(
                "Page ${ctx.pageIndex + 1}: count group \"$label\" has ${members.size} pins but the root annotation reports $reported.",
            )
        }

        val symbolId = countSymbolId(label, color)
        acc.customSymbols.getOrPut(symbolId) { countSymbol(symbolId, label, color ?: 0xFF008000L) }
        val placement = PlanSymbolPlacement(
            deviceId = symbolId,
            size = 24.0,
            source = PlanSymbolSource.MANUAL,
            reviewState = PlanReviewState.ACCEPTED,
        )
        val memberMarks = members.mapIndexed { memberOrdinal, memberIndex ->
            val pin = pinPosition(ctx, ctx.dicts[memberIndex], memberOrdinal, acc, ctx.pageIndex)
            PlanMark(
                page = ctx.pageIndex,
                kind = PlanMarkKind.SYMBOL,
                points = listOf(ctx.geometry.toDisplay(pin[0], pin[1])),
                text = label,
                symbol = placement,
                color = color,
                status = status,
                statusUpdatedAtEpochMs = statusTime,
            )
        }
        acc.marks += memberMarks
        acc.countGroups += ImportedCountGroup(
            label = label,
            color = color,
            status = status,
            pinMarkIds = memberMarks.map { it.id },
            reportedCount = reported,
        )
    }

    private fun countLabel(d: COSDictionary): String {
        dictString(d, "Label")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        dictString(d, "Contents")?.let { contents ->
            normalizeNewlines(contents).lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.all { ch -> ch.isDigit() } }
                ?.let { return it }
        }
        dictString(d, "Subj")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return "Count"
    }

    private fun countSymbolId(label: String, color: Long?): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("count:${label.trim().lowercase()}:${color ?: 0}".toByteArray(Charsets.UTF_8))
        val hash = digest.take(6).joinToString("") { "%02x".format(it) }
        val slug = label.trim().lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .take(40)
            .ifEmpty { "group" }
        return "custom:count-$slug-$hash"
    }

    private fun countSymbol(id: String, label: String, color: Long): PlanCustomSymbol {
        val hex = colorHex(color)
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24"><path d="M4 12.5l5 5L20 6.5" fill="none" stroke="#$hex" stroke-width="2.6" stroke-linecap="round" stroke-linejoin="round"/></svg>"""
        return PlanCustomSymbol(id = id, name = label.take(240), svg = svg)
    }

    /** User-space pin position: vertex centroid, falling back to the rectangle centre. */
    private fun pinPosition(
        ctx: PageContext,
        d: COSDictionary,
        memberOrdinal: Int,
        acc: Accumulator,
        pageIndex: Int,
    ): FloatArray {
        dictFloatArray(d, "Vertices")?.let { arr ->
            if (arr.size >= 6 && arr.size % 2 == 0) {
                var sx = 0f
                var sy = 0f
                val n = arr.size / 2
                for (i in 0 until n) {
                    sx += arr[i * 2]
                    sy += arr[i * 2 + 1]
                }
                return floatArrayOf(sx / n, sy / n)
            }
        }
        dictFloatArray(d, "Rect")?.let { rect ->
            if (rect.size >= 4) {
                return floatArrayOf((rect[0] + rect[2]) / 2f, (rect[1] + rect[3]) / 2f)
            }
        }
        acc.warn("Page ${pageIndex + 1}: count pin $memberOrdinal has neither /Vertices nor a usable /Rect.")
        return floatArrayOf(0f, 0f)
    }

    // --- Measurements (Section 4.1 step 5) ─────────────────────────────────────

    private fun readMeasureLine(ctx: PageContext, acc: Accumulator, index: Int) {
        val d = ctx.dicts[index]
        val l = dictFloatArray(d, "L")
        if (l == null || l.size < 4) {
            acc.warn("Page ${ctx.pageIndex + 1}: /LineDimension annotation without a usable /L.")
            return
        }
        val userPoints = listOf(floatArrayOf(l[0], l[1]), floatArrayOf(l[2], l[3]))
        emitDimensionMeasure(
            ctx, acc, index,
            userPoints = userPoints,
            markPoints = userPoints,
        )
    }

    private fun readMeasurePolyline(ctx: PageContext, acc: Accumulator, index: Int) {
        val d = ctx.dicts[index]
        val vertices = verticesUserSpace(d)
        if (vertices.size < 2) {
            acc.warn("Page ${ctx.pageIndex + 1}: /PolyLineDimension annotation without at least two vertices.")
            return
        }
        emitDimensionMeasure(
            ctx, acc, index,
            userPoints = vertices,
            markPoints = listOf(vertices.first(), vertices.last()),
        )
    }

    private fun readMeasurePolygon(ctx: PageContext, acc: Accumulator, index: Int) {
        val d = ctx.dicts[index]
        val vertices = verticesUserSpace(d)
        if (vertices.size < 3) {
            acc.warn("Page ${ctx.pageIndex + 1}: /PolygonDimension annotation without at least three vertices.")
            return
        }
        var twiceArea = 0.0
        for (i in vertices.indices) {
            val a = vertices[i]
            val b = vertices[(i + 1) % vertices.size]
            twiceArea += a[0].toDouble() * b[1] - b[0].toDouble() * a[1]
        }
        val areaPts = abs(twiceArea) / 2.0
        val measure = resolveMeasure(ctx, d, vertices)
        val cx = measureX(measure, "X")
        val cy = measureY(measure, "X")
        val userUnit = ctx.geometry.userUnit.toDouble()
        val measured = if (cx != null) areaPts * userUnit * userUnit * cx * cy else null
        val unit = measureUnit(measure)
        val display = measurementDisplay(d)
        acc.dimensions += ImportedDimension(
            mark = null,
            display = display,
            measured = measured,
            unit = if (unit.isEmpty()) "" else "$unit²",
            area = true,
        )
    }

    private fun emitDimensionMeasure(
        ctx: PageContext,
        acc: Accumulator,
        index: Int,
        userPoints: List<FloatArray>,
        markPoints: List<FloatArray>,
    ) {
        val d = ctx.dicts[index]
        val measure = resolveMeasure(ctx, d, userPoints)
        val cx = measureX(measure, "X")
        val cy = measureY(measure, "X")
        val unit = measureUnit(measure)
        val userUnit = ctx.geometry.userUnit.toDouble()
        val measured = if (cx != null) {
            var total = 0.0
            for (i in 1 until userPoints.size) {
                val dx = (userPoints[i][0] - userPoints[i - 1][0]).toDouble() * userUnit * cx
                val dy = (userPoints[i][1] - userPoints[i - 1][1]).toDouble() * userUnit * cy
                total += hypot(dx, dy)
            }
            total
        } else {
            null
        }
        val (status, statusTime) = ctx.statusOf(index)
        val display = measurementDisplay(d)
        val color = cosColorToLong(dictFloatArray(d, "C"))
        val pair = markPoints.map { ctx.geometry.toDisplay(it[0], it[1]) }
        val mark = PlanMark(
            page = ctx.pageIndex,
            kind = PlanMarkKind.DIMENSION,
            points = pair,
            text = display,
            color = color,
            arrowStyle = PlanArrowStyle.BOTH,
            status = status,
            statusUpdatedAtEpochMs = statusTime,
        )
        acc.marks += mark
        acc.dimensions += ImportedDimension(mark = mark, display = display, measured = measured, unit = unit, area = false)
        if (measured == null) {
            acc.warn("Page ${ctx.pageIndex + 1}: a calibrated measurement carried no usable /Measure scale.")
        }
    }

    private fun readNonDimensionLine(ctx: PageContext, acc: Accumulator, index: Int) {
        val d = ctx.dicts[index]
        val l = dictFloatArray(d, "L")
        if (l == null || l.size < 4) {
            acc.warn("Page ${ctx.pageIndex + 1}: /Line annotation without a usable /L.")
            return
        }
        val leArray = d.getCOSArray(name("LE"))
        fun leName(pos: Int): String {
            if (leArray == null || pos >= leArray.size()) return "None"
            return when (val item = leArray.get(pos)) {
                is COSName -> item.name
                is COSString -> item.string
                else -> "None"
            }
        }
        val startLe = leName(0)
        val endLe = leName(1)
        val arrowNames = setOf("OpenArrow", "ClosedArrow", "ROpenArrow", "RClosedArrow")
        val filledNames = setOf("ClosedArrow", "RClosedArrow")
        val startArrow = startLe in arrowNames
        val endArrow = endLe in arrowNames
        val isFilled = startLe in filledNames || endLe in filledNames
        val flipPoints = startArrow && !endArrow
        val arrowStyle = when {
            !startArrow && !endArrow -> PlanArrowStyle.NONE
            startArrow && endArrow -> if (isFilled) PlanArrowStyle.FILLED_BOTH else PlanArrowStyle.BOTH
            else -> if (isFilled) PlanArrowStyle.FILLED_END else PlanArrowStyle.END
        }
        val kind = if (arrowStyle == PlanArrowStyle.NONE) PlanMarkKind.LINE else PlanMarkKind.ARROW
        val p0 = ctx.geometry.toDisplay(l[0], l[1])
        val p1 = ctx.geometry.toDisplay(l[2], l[3])
        val points = if (flipPoints) listOf(p1, p0) else listOf(p0, p1)
        val (width, dash) = readBorderStyle(d)
        val opacity = (dictFloat(d, "CA") ?: 1f).coerceIn(0.05f, 1f)
        val (status, statusTime) = ctx.statusOf(index)
        val mark = PlanMark(
            page = ctx.pageIndex,
            kind = kind,
            points = points,
            text = annotationText(d),
            width = width,
            color = cosColorToLong(dictFloatArray(d, "C")),
            opacity = opacity,
            dash = dash,
            arrowStyle = arrowStyle,
            status = status,
            statusUpdatedAtEpochMs = statusTime,
        )
        acc.marks += mark
        if (kind == PlanMarkKind.ARROW) acc.arrows += mark else acc.lines += mark
    }

    private fun readInk(ctx: PageContext, acc: Accumulator, index: Int) {
        val d = ctx.dicts[index]
        val inkList = d.getCOSArray(name("InkList"))
        if (inkList == null || inkList.size() == 0) {
            acc.warn("Page ${ctx.pageIndex + 1}: /Ink annotation without a usable /InkList.")
            return
        }
        val strokes = mutableListOf<List<PlanPoint>>()
        for (sIdx in 0 until inkList.size()) {
            val arr = (inkList.getObject(sIdx) as? COSArray)?.toFloatArray() ?: continue
            if (arr.size < 2 || arr.size % 2 != 0) continue
            strokes += (0 until arr.size / 2).map { k ->
                ctx.geometry.toDisplay(arr[k * 2], arr[k * 2 + 1])
            }
        }
        if (strokes.isEmpty()) {
            acc.warn("Page ${ctx.pageIndex + 1}: /Ink annotation had no valid stroke paths.")
            return
        }
        val (apAlpha, apBlendMode) = readAppearanceExtGState(d)
        val ca = dictFloat(d, "CA") ?: apAlpha ?: 1f
        val subj = dictString(d, "Subj")?.trim()
        val isHighlight = subj.equals("Highlight", ignoreCase = true) ||
            (apBlendMode.equals("Multiply", ignoreCase = true) && ca < 1f)
        val kind = if (isHighlight) PlanMarkKind.HIGHLIGHT else PlanMarkKind.INK
        val (width, dash) = readBorderStyle(d)
        val color = cosColorToLong(dictFloatArray(d, "C"))
        val opacity = ca.coerceIn(0.05f, 1f)
        val text = annotationText(d)
        val (status, statusTime) = ctx.statusOf(index)
        for (points in strokes) {
            val mark = PlanMark(
                page = ctx.pageIndex,
                kind = kind,
                points = points,
                text = text,
                width = width,
                color = color,
                opacity = opacity,
                dash = dash,
                status = status,
                statusUpdatedAtEpochMs = statusTime,
            )
            acc.marks += mark
            if (kind == PlanMarkKind.HIGHLIGHT) acc.highlights += mark else acc.inks += mark
        }
    }

    private fun readBorderStyle(d: COSDictionary): Pair<Double, PlanDashStyle> {
        val bs = asDict(d.getDictionaryObject(name("BS")))
        val width = (bs?.let { dictFloat(it, "W") } ?: 2f).toDouble().coerceIn(0.5, 1000.0)
        val style = bs?.getNameAsString(name("S"))
        val dashArr = bs?.let { dictFloatArray(it, "D") }
        val dash = when {
            style == "D" || (dashArr != null && dashArr.isNotEmpty()) -> {
                val on = dashArr?.getOrNull(0) ?: 4f
                val off = dashArr?.getOrNull(1) ?: on
                if (on <= maxOf(1.5f, width.toFloat() * 1.2f) && on < off) PlanDashStyle.DOTTED
                else PlanDashStyle.DASHED
            }
            else -> PlanDashStyle.SOLID
        }
        return width to dash
    }

    private fun readAppearanceExtGState(d: COSDictionary): Pair<Float?, String?> {
        val ap = asDict(d.getDictionaryObject(name("AP"))) ?: return null to null
        val n = asDict(ap.getDictionaryObject(name("N"))) ?: return null to null
        val res = asDict(n.getDictionaryObject(COSName.RESOURCES)) ?: return null to null
        val extGs = asDict(res.getDictionaryObject(COSName.EXT_G_STATE)) ?: return null to null
        var alpha: Float? = null
        var blendMode: String? = null
        for (key in extGs.keySet()) {
            val gs = asDict(extGs.getDictionaryObject(key)) ?: continue
            if (alpha == null) {
                alpha = dictFloat(gs, "CA") ?: dictFloat(gs, "ca")
            }
            if (blendMode == null) {
                blendMode = when (val bm = gs.getDictionaryObject(name("BM"))) {
                    is COSName -> bm.name
                    is COSArray -> (0 until bm.size()).firstNotNullOfOrNull { (bm.getObject(it) as? COSName)?.name }
                    else -> null
                }
            }
        }
        return alpha to blendMode
    }

    private fun measurementDisplay(d: COSDictionary): String =
        normalizeNewlines(dictString(d, "Contents") ?: "").trim()

    /** /Measure from the annotation itself, else the last page /VP viewport whose /BBox encloses the geometry. */
    private fun resolveMeasure(ctx: PageContext, d: COSDictionary, userPoints: List<FloatArray>): COSDictionary? {
        (d.getDictionaryObject(name("Measure")) as? COSDictionary)?.let { return it }
        val vpArray = ctx.pageDictionary.getCOSArray(name("VP")) ?: return null
        var result: COSDictionary? = null
        for (i in 0 until vpArray.size()) {
            val viewport = asDict(vpArray.get(i)) ?: continue
            val bbox = dictFloatArray(viewport, "BBox") ?: continue
            if (bbox.size < 4) continue
            val inside = userPoints.all { p ->
                p[0] >= bbox[0] - 0.5f && p[1] >= bbox[1] - 0.5f && p[0] <= bbox[2] + 0.5f && p[1] <= bbox[3] + 0.5f
            }
            if (inside) {
                (viewport.getDictionaryObject(name("Measure")) as? COSDictionary)?.let { result = it }
            }
        }
        return result
        // If no viewport encloses the geometry we deliberately return null rather than guess.
    }

    /** /X[0]/C (or /Y[0]/C when [xKey] is "Y") of a /Measure dictionary. */
    private fun measureX(measure: COSDictionary?, xKey: String): Double? {
        val array = measure?.getCOSArray(name(xKey)) ?: return null
        if (array.size() == 0) return null
        val first = asDict(array.get(0)) ?: return null
        return dictFloat(first, "C")?.toDouble()
    }

    private fun measureY(measure: COSDictionary?, xKey: String): Double {
        // Per ISO 32000 the /Y number format array is optional; the X format doubles as Y's.
        val yArray = measure?.getCOSArray(name("Y"))
        val cy = yArray?.let { arr ->
            if (arr.size() == 0) null else asDict(arr.get(0))?.let { dictFloat(it, "C")?.toDouble() }
        }
        return cy ?: measureX(measure, xKey) ?: 1.0
    }

    private fun measureUnit(measure: COSDictionary?): String {
        val array = measure?.getCOSArray(name("X")) ?: return ""
        if (array.size() == 0) return ""
        val first = asDict(array.get(0)) ?: return ""
        return first.getString(name("U"))?.trim() ?: ""
    }

    private fun inchesPerUnit(unit: String): Double? = when (unit.trim().lowercase(Locale.US)) {
        "'", "ft", "feet", "foot" -> 12.0
        "\"", "in", "inch", "inches" -> 1.0
        "mm" -> 1.0 / 25.4
        "cm" -> 1.0 / 2.54
        "m", "meter", "meters", "metre", "metres" -> 1.0 / 0.0254
        else -> null
    }

    /** Reads standard ISO 32000-1 §12.9 `/VP` viewports (page scale and detail scale zones). */
    private fun readPageViewports(
        page: PDPage,
        pageIndex: Int,
        geometry: PageGeometry,
        acc: Accumulator,
        skipManaged: Boolean,
    ) {
        val vpArray = page.cosObject.getCOSArray(name("VP")) ?: return
        val managedName = name(CC_MANAGED_KEY)
        for (i in 0 until vpArray.size()) {
            val vp = asDict(vpArray.get(i)) ?: continue
            if (skipManaged && vp.getBoolean(managedName, false)) continue
            val bbox = dictFloatArray(vp, "BBox") ?: continue
            if (bbox.size < 4) continue
            val measure = asDict(vp.getDictionaryObject(name("Measure"))) ?: continue
            val cxRaw = measureX(measure, "X") ?: continue
            val cyRaw = measureY(measure, "X")
            if (!cxRaw.isFinite() || cxRaw <= 0.0 || !cyRaw.isFinite() || cyRaw <= 0.0) continue
            val unitInches = inchesPerUnit(measureUnit(measure)) ?: continue
            val userInPerPtX = cxRaw * geometry.userUnit * unitInches
            val userInPerPtY = cyRaw * geometry.userUnit * unitInches
            val (dispInPerPtX, dispInPerPtY) = if (geometry.rotation == 90 || geometry.rotation == 270) {
                userInPerPtY to userInPerPtX
            } else {
                userInPerPtX to userInPerPtY
            }
            val corners = listOf(
                geometry.toDisplay(bbox[0], bbox[1]),
                geometry.toDisplay(bbox[2], bbox[1]),
                geometry.toDisplay(bbox[2], bbox[3]),
                geometry.toDisplay(bbox[0], bbox[3]),
            )
            val minX = corners.minOf { it.x }
            val maxX = corners.maxOf { it.x }
            val minY = corners.minOf { it.y }
            val maxY = corners.maxOf { it.y }
            if (maxX - minX < 1.0 || maxY - minY < 1.0) continue
            val fullPage = (maxX - minX) >= geometry.displayWidth * 0.85 &&
                (maxY - minY) >= geometry.displayHeight * 0.85
            acc.viewports += ImportedPdfViewport(
                page = pageIndex,
                name = dictString(vp, "Name")?.trim().orEmpty(),
                first = PlanPoint(minX, minY),
                second = PlanPoint(maxX, maxY),
                inchesPerPointX = dispInPerPtX,
                inchesPerPointY = dispInPerPtY,
                fullPage = fullPage,
            )
        }
    }

    private fun verticesUserSpace(d: COSDictionary): List<FloatArray> {
        val arr = dictFloatArray(d, "Vertices") ?: return emptyList()
        if (arr.size < 4 || arr.size % 2 != 0) return emptyList()
        return (0 until arr.size / 2).map { i -> floatArrayOf(arr[i * 2], arr[i * 2 + 1]) }
    }

    // --- Callouts, clouds, squares, text boxes (Section 4.1 step 6) ─────────────

    private fun readCallout(ctx: PageContext, acc: Accumulator, index: Int) {
        val d = ctx.dicts[index]
        val cl = dictFloatArray(d, "CL")
        if (cl == null || cl.size < 4 || cl.size % 2 != 0) {
            acc.warn("Page ${ctx.pageIndex + 1}: callout without a usable /CL leader line.")
            return
        }
        val tip = floatArrayOf(cl[0], cl[1])
        val anchor = floatArrayOf(cl[cl.size - 2], cl[cl.size - 1])
        val text = annotationText(d)
        val fontSize = parseDaFontSize(d.getString(name("DA"))) ?: 12f
        val (status, statusTime) = ctx.statusOf(index)
        val mark = PlanMark(
            page = ctx.pageIndex,
            kind = PlanMarkKind.CALLOUT,
            points = listOf(ctx.geometry.toDisplay(tip[0], tip[1]), ctx.geometry.toDisplay(anchor[0], anchor[1])),
            text = text,
            width = fontSize.toDouble(),
            color = cosColorToLong(dictFloatArray(d, "C")),
            status = status,
            statusUpdatedAtEpochMs = statusTime,
        )
        acc.marks += mark
        acc.callouts += mark
    }

    private fun readCloud(ctx: PageContext, acc: Accumulator, index: Int) {
        val d = ctx.dicts[index]
        val bounds = boundsOfDisplayVertices(ctx, d) ?: run {
            acc.warn("Page ${ctx.pageIndex + 1}: cloud annotation without usable /Vertices.")
            return
        }
        val (status, statusTime) = ctx.statusOf(index)
        val interior = cosColorToLong(dictFloatArray(d, "IC"))
        val text = annotationText(d)
        val subj = dictString(d, "Subj")?.trim()
        val isCallout = text.isNotEmpty() || subj.equals("Cloud+", ignoreCase = true)
        val kind = if (isCallout) PlanMarkKind.CLOUD_CALLOUT else PlanMarkKind.CLOUD
        val (borderWidth, _) = readBorderStyle(d)
        val width = parseDaFontSize(d.getString(name("DA")))?.toDouble() ?: borderWidth
        val mark = PlanMark(
            page = ctx.pageIndex,
            kind = kind,
            points = listOf(
                PlanPoint(bounds[0].toDouble(), bounds[1].toDouble()),
                PlanPoint(bounds[2].toDouble(), bounds[3].toDouble()),
            ),
            text = text,
            width = width,
            color = cosColorToLong(dictFloatArray(d, "C")) ?: interior,
            fillColor = interior,
            fillOpacity = if (interior != null) 0.18f else 0f,
            status = status,
            statusUpdatedAtEpochMs = statusTime,
        )
        acc.marks += mark
        acc.clouds += mark
        if (isCallout) acc.cloudCallouts += mark
    }

    private fun readSquare(ctx: PageContext, acc: Accumulator, index: Int) {
        val d = ctx.dicts[index]
        if (ctx.intentOf(index) == "SquareImage") {
            readImageStamp(ctx, acc, index, d, "SquareImage")
            return
        }
        val rect = dictFloatArray(d, "Rect") ?: return
        if (rect.size < 4) return
        val corners = listOf(
            ctx.geometry.toDisplay(rect[0], rect[1]),
            ctx.geometry.toDisplay(rect[2], rect[1]),
            ctx.geometry.toDisplay(rect[2], rect[3]),
            ctx.geometry.toDisplay(rect[0], rect[3]),
        )
        val minX = corners.minOf { it.x }
        val minY = corners.minOf { it.y }
        val maxX = corners.maxOf { it.x }
        val maxY = corners.maxOf { it.y }
        val interior = cosColorToLong(dictFloatArray(d, "IC"))
        val (status, statusTime) = ctx.statusOf(index)
        val mark = PlanMark(
            page = ctx.pageIndex,
            kind = PlanMarkKind.RECTANGLE,
            points = listOf(PlanPoint(minX, minY), PlanPoint(maxX, maxY)),
            text = normalizeNewlines(dictString(d, "Contents") ?: "").trim(),
            color = cosColorToLong(dictFloatArray(d, "C")),
            fillColor = interior,
            fillOpacity = if (interior != null) 0.18f else 0f,
            status = status,
            statusUpdatedAtEpochMs = statusTime,
        )
        acc.marks += mark
        acc.rectangles += mark
    }

    private fun readTextBox(ctx: PageContext, acc: Accumulator, index: Int) {
        val d = ctx.dicts[index]
        val rect = dictFloatArray(d, "Rect")
        val anchor = if (rect != null && rect.size >= 4) {
            val corners = listOf(
                ctx.geometry.toDisplay(rect[0], rect[1]),
                ctx.geometry.toDisplay(rect[2], rect[1]),
                ctx.geometry.toDisplay(rect[2], rect[3]),
                ctx.geometry.toDisplay(rect[0], rect[3]),
            )
            PlanPoint(corners.minOf { it.x }, corners.minOf { it.y })
        } else {
            PlanPoint(0.0, 0.0)
        }
        val (status, statusTime) = ctx.statusOf(index)
        val mark = PlanMark(
            page = ctx.pageIndex,
            kind = PlanMarkKind.TEXT,
            points = listOf(anchor),
            text = annotationText(d),
            width = (parseDaFontSize(d.getString(name("DA"))) ?: 12f).toDouble(),
            color = cosColorToLong(dictFloatArray(d, "C")),
            status = status,
            statusUpdatedAtEpochMs = statusTime,
        )
        acc.marks += mark
        acc.textBoxes += mark
    }

    private fun readStickyNote(ctx: PageContext, acc: Accumulator, index: Int) {
        // Subtype /Text without /StateModel: an ordinary sticky note, not a hidden status reply.
        readTextBox(ctx, acc, index)
    }

    // --- Embedded images, stamps, text markup and links (ISO 32000-1 §12.5) ---

    private fun displayRectBounds(ctx: PageContext, rect: FloatArray): FloatArray? {
        if (rect.size < 4) return null
        val corners = listOf(
            ctx.geometry.toDisplay(rect[0], rect[1]),
            ctx.geometry.toDisplay(rect[2], rect[1]),
            ctx.geometry.toDisplay(rect[2], rect[3]),
            ctx.geometry.toDisplay(rect[0], rect[3]),
        )
        return floatArrayOf(
            corners.minOf { it.x }.toFloat(), corners.minOf { it.y }.toFloat(),
            corners.maxOf { it.x }.toFloat(), corners.maxOf { it.y }.toFloat(),
        )
    }

    private fun readImageStamp(
        ctx: PageContext,
        acc: Accumulator,
        index: Int,
        d: COSDictionary,
        intent: String,
        extracted: ExtractedAnnotationImage? = null,
    ) {
        val rect = dictFloatArray(d, "Rect")
        val bounds = rect?.let { displayRectBounds(ctx, it) }
        if (bounds == null) {
            acc.warn("Page ${ctx.pageIndex + 1}: /$intent annotation without a usable /Rect.")
            return
        }
        val image = extracted ?: extractAnnotationImage(d)
        if (image == null) {
            acc.warn("Page ${ctx.pageIndex + 1}: could not decode the embedded image in /$intent.")
            return
        }
        if (image.bytes.size > PlanPhotos.MAX_PHOTO_BYTES) {
            acc.warn("Page ${ctx.pageIndex + 1}: embedded image in /$intent is too large to import.")
            return
        }
        acc.photosBySha.putIfAbsent(image.sha256, ImportedBluebeamPhoto(image.sha256, image.bytes))
        val (status, statusTime) = ctx.statusOf(index)
        val caption = annotationText(d).take(2_000)
        val mark = PlanMark(
            page = ctx.pageIndex,
            kind = PlanMarkKind.PHOTO,
            points = listOf(PlanPoint((bounds[0] + bounds[2]) / 2.0, (bounds[1] + bounds[3]) / 2.0)),
            text = caption,
            width = 24.0,
            color = cosColorToLong(dictFloatArray(d, "C")),
            photoSha256 = image.sha256,
            status = status,
            statusUpdatedAtEpochMs = statusTime,
        )
        acc.marks += mark
    }

    private fun readStamp(ctx: PageContext, acc: Accumulator, index: Int) {
        val d = ctx.dicts[index]
        // Image stamps can expose the image through /AP /N resources (standard) or /Image.
        val image = extractAnnotationImage(d)
        if (image != null) {
            readImageStamp(ctx, acc, index, d, "Stamp", image)
            return
        }
        val rect = dictFloatArray(d, "Rect") ?: return
        val bounds = displayRectBounds(ctx, rect) ?: return
        val text = annotationText(d).ifBlank {
            dictString(d, "Name") ?: dictString(d, "Subj") ?: "Stamp"
        }.take(2_000)
        val (status, statusTime) = ctx.statusOf(index)
        val mark = PlanMark(
            page = ctx.pageIndex,
            kind = PlanMarkKind.TEXT,
            points = listOf(PlanPoint(bounds[0].toDouble(), bounds[1].toDouble())),
            text = text,
            width = 12.0,
            color = cosColorToLong(dictFloatArray(d, "C")),
            status = status,
            statusUpdatedAtEpochMs = statusTime,
        )
        acc.marks += mark
        acc.textBoxes += mark
    }

    private fun readTextMarkup(ctx: PageContext, acc: Accumulator, index: Int) {
        val d = ctx.dicts[index]
        val subtype = ctx.subtypeOf(index)
        val quads = dictFloatArray(d, "QuadPoints")
        if (quads == null || quads.size < 8 || quads.size % 8 != 0) {
            acc.warn("Page ${ctx.pageIndex + 1}: /$subtype annotation without usable /QuadPoints.")
            return
        }
        val color = cosColorToLong(dictFloatArray(d, "C"))
        val borderWidth = readBorderStyle(d).first.toFloat()
        val ca = (dictFloat(d, "CA") ?: 1f).coerceIn(0.05f, 1f)
        val text = annotationText(d)
        val (status, statusTime) = ctx.statusOf(index)
        for (q in 0 until quads.size / 8) {
            val base = q * 8
            val ul = floatArrayOf(quads[base], quads[base + 1])
            val ur = floatArrayOf(quads[base + 2], quads[base + 3])
            val ll = floatArrayOf(quads[base + 4], quads[base + 5])
            val lr = floatArrayOf(quads[base + 6], quads[base + 7])
            val ulD = ctx.geometry.toDisplay(ul[0], ul[1])
            val urD = ctx.geometry.toDisplay(ur[0], ur[1])
            val llD = ctx.geometry.toDisplay(ll[0], ll[1])
            val lrD = ctx.geometry.toDisplay(lr[0], lr[1])
            val middleLeft = PlanPoint((ulD.x + llD.x) / 2.0, (ulD.y + llD.y) / 2.0)
            val middleRight = PlanPoint((urD.x + lrD.x) / 2.0, (urD.y + lrD.y) / 2.0)
            when (subtype) {
                "Highlight" -> {
                    val height = maxOf(2.0, hypot(ulD.x - llD.x, ulD.y - llD.y))
                    if (hypot(middleRight.x - middleLeft.x, middleRight.y - middleLeft.y) < 0.5) continue
                    val mark = PlanMark(
                        page = ctx.pageIndex,
                        kind = PlanMarkKind.HIGHLIGHT,
                        points = listOf(middleLeft, middleRight),
                        text = text,
                        width = height,
                        color = color,
                        opacity = if (ca >= 0.95f) 0.35f else ca,
                        status = status,
                        statusUpdatedAtEpochMs = statusTime,
                    )
                    acc.marks += mark
                    acc.highlights += mark
                }
                else -> {
                    val bottomLeft = when (subtype) {
                        "StrikeOut" -> PlanPoint((ulD.x + llD.x) / 2.0, (ulD.y + llD.y) / 2.0)
                        else -> llD
                    }
                    val bottomRight = when (subtype) {
                        "StrikeOut" -> PlanPoint((urD.x + lrD.x) / 2.0, (urD.y + lrD.y) / 2.0)
                        else -> lrD
                    }
                    if (hypot(bottomRight.x - bottomLeft.x, bottomRight.y - bottomLeft.y) < 0.5) continue
                    val mark = PlanMark(
                        page = ctx.pageIndex,
                        kind = PlanMarkKind.LINE,
                        points = listOf(bottomLeft, bottomRight),
                        text = text,
                        width = maxOf(1.5f, borderWidth).toDouble(),
                        color = color,
                        opacity = ca,
                        dash = if (subtype == "Squiggly") PlanDashStyle.DOTTED else PlanDashStyle.SOLID,
                        arrowStyle = PlanArrowStyle.NONE,
                        status = status,
                        statusUpdatedAtEpochMs = statusTime,
                    )
                    acc.marks += mark
                    acc.lines += mark
                }
            }
        }
    }

    private fun readLink(ctx: PageContext, acc: Accumulator, index: Int) {
        val d = ctx.dicts[index]
        val rect = dictFloatArray(d, "Rect") ?: return
        val bounds = displayRectBounds(ctx, rect) ?: return
        val targetPage = linkTargetPage(ctx, d) ?: return
        if (targetPage !in 0 until ctx.document.numberOfPages) return
        val (status, statusTime) = ctx.statusOf(index)
        val mark = PlanMark(
            page = ctx.pageIndex,
            kind = PlanMarkKind.DETAIL_LINK,
            points = listOf(PlanPoint((bounds[0] + bounds[2]) / 2.0, (bounds[1] + bounds[3]) / 2.0)),
            text = annotationText(d).take(2_000),
            width = 24.0,
            color = cosColorToLong(dictFloatArray(d, "C")),
            targetPage = targetPage,
            status = status,
            statusUpdatedAtEpochMs = statusTime,
        )
        acc.marks += mark
    }

    /**
     * Page index a `/Link` annotation jumps to, following ISO 32000-1 12.5.6.5 and 12.6.4:
     * `/Dest` (array or named), `/A << /S /GoTo /D ... >>`, and the `/Named` navigation actions.
     * External actions (`/URI`, `/Launch`, `/SubmitForm`, `/JavaScript`) and embedded-file
     * destinations resolve to no page and are skipped.
     */
    private fun linkTargetPage(ctx: PageContext, d: COSDictionary): Int? {
        val direct = resolveBase(d.getDictionaryObject(name("Dest")))
        if (direct != null) {
            destinationTargetPage(ctx.document, direct, ctx.destinations)?.let { return it }
        }
        val action = asDict(d.getDictionaryObject(name("A"))) ?: return null
        val actionType = (action.getDictionaryObject(name("S")) as? COSName)?.name ?: return null
        when (actionType) {
            "GoTo" -> {
                val dest = resolveBase(action.getDictionaryObject(name("D"))) ?: return null
                return destinationTargetPage(ctx.document, dest, ctx.destinations)
            }
            "Named" -> {
                val named = resolveBase(action.getDictionaryObject(name("N"))) ?: return null
                val actionName = when (named) {
                    is COSName -> named.name
                    is COSString -> named.string
                    else -> return null
                }
                val last = ctx.document.numberOfPages - 1
                return when (actionName) {
                    "NextPage" -> (ctx.pageIndex + 1).takeIf { it in 0..last }
                    "PrevPage" -> (ctx.pageIndex - 1).takeIf { it in 0..last }
                    "FirstPage" -> 0
                    "LastPage" -> last
                    else -> null
                }
            }
            else -> return null
        }
    }

    /** Resolves an explicit or named destination value to a page index. */
    private fun destinationTargetPage(
        document: PDDocument,
        dest: COSBase?,
        named: Map<String, COSBase>,
    ): Int? {
        val resolved = resolveBase(dest) ?: return null
        if (resolved is COSArray) return pageFromDestinationArray(document, resolved)
        if (resolved is COSNumber) return resolved.intValue()
        val key = when (resolved) {
            is COSName -> resolved.name
            is COSString -> resolved.string
            else -> return null
        }
        val target = named[key] ?: return null
        return destinationTargetPage(document, target, named)
    }

    /** Catalog named destinations: the `/Dests` dictionary plus the `/Names /Dests` name tree. */
    private fun namedDestinations(document: PDDocument): Map<String, COSBase> {
        val catalog = document.documentCatalog.cosObject
        val found = HashMap<String, COSBase>()
        val dests = asDict(catalog.getDictionaryObject(name("Dests")))
        if (dests != null) {
            for (key in dests.keySet()) {
                val value = resolveBase(dests.getItem(key)) ?: continue
                val target = if (value is COSDictionary) resolveBase(value.getDictionaryObject(name("D"))) else value
                if (target != null) found.putIfAbsent(key.name, target)
            }
        }
        val names = asDict(catalog.getDictionaryObject(name("Names")))
        collectNameTree(asDict(names?.getDictionaryObject(name("Dests"))), found, 0)
        return found
    }

    /** Walks a name tree (`/Names` alternating key/value pairs, `/Kids` children). */
    private fun collectNameTree(node: COSDictionary?, out: MutableMap<String, COSBase>, depth: Int) {
        if (node == null || depth > 64) return
        val pairs = node.getDictionaryObject(name("Names"))
        if (pairs is COSArray) {
            var i = 0
            while (i + 1 < pairs.size()) {
                val key = when (val keyValue = resolveBase(pairs.get(i))) {
                    is COSName -> keyValue.name
                    is COSString -> keyValue.string
                    else -> null
                }
                val value = resolveBase(pairs.get(i + 1))
                if (key != null && value != null) {
                    val target = if (value is COSDictionary) resolveBase(value.getDictionaryObject(name("D"))) else value
                    if (target != null) out.putIfAbsent(key, target)
                }
                i += 2
            }
        }
        val kids = node.getDictionaryObject(name("Kids"))
        if (kids is COSArray) {
            for (i in 0 until kids.size()) {
                collectNameTree(asDict(kids.get(i)), out, depth + 1)
            }
        }
    }

    /** Page index from an explicit destination array (`[<page> /Fit]`, `/XYZ`, ...). */
    private fun pageFromDestinationArray(document: PDDocument, array: COSArray): Int? {
        if (array.size() == 0) return null
        val first = array.getObject(0)
        if (first is COSNumber) return first.intValue()
        val dict = asDict(first) ?: return null
        for (i in 0 until document.numberOfPages) {
            if (document.getPage(i).cosObject === dict) return i
        }
        return null
    }

    // --- Embedded image decoding ---------------------------------------------

    private class ExtractedAnnotationImage(val sha256: String, val bytes: ByteArray)

    private fun extractAnnotationImage(d: COSDictionary): ExtractedAnnotationImage? {
        val stream = annotationImageStream(d) ?: return null
        val bytes = jpegStreamBytes(stream) ?: pngStreamBytes(stream) ?: return null
        if (PlanPhotos.imageHeaderProblem(bytes) != null) return null
        return ExtractedAnnotationImage(sha256Hex(bytes), bytes)
    }

    private fun annotationImageStream(d: COSDictionary): COSStream? {
        (resolveBase(d.getDictionaryObject(name("Image"))) as? COSStream)?.let { return it }
        val ap = asDict(d.getDictionaryObject(name("AP"))) ?: return null
        val normal = resolveBase(ap.getDictionaryObject(COSName.N))
        if (normal is COSStream && (normal.getDictionaryObject(name("Subtype")) as? COSName)?.name == "Image") {
            return normal
        }
        val form = asDict(normal) ?: return null
        val resources = asDict(form.getDictionaryObject(COSName.RESOURCES)) ?: return null
        val xObjects = asDict(resources.getDictionaryObject(name("XObject"))) ?: return null
        for (key in xObjects.keySet()) {
            val candidate = resolveBase(xObjects.getDictionaryObject(key))
            if (candidate is COSStream) {
                val subtype = (candidate.getDictionaryObject(name("Subtype")) as? COSName)?.name
                val width = (candidate.getDictionaryObject(name("Width")) as? COSNumber)?.intValue() ?: 0
                if ((subtype == null || subtype == "Image") && width > 0) return candidate
            }
        }
        return null
    }

    private fun jpegStreamBytes(stream: COSStream): ByteArray? {
        if (stream.getDictionaryObject(name("SMask")) != null) return null
        val filters = streamFilterNames(stream) ?: return null
        if (filters.isEmpty() || filters.last() != "DCTDecode") return null
        var data = runCatching {
            stream.createRawInputStream().use { it.readBounded(PlanPhotos.MAX_PHOTO_BYTES.toInt()) }
        }.getOrNull() ?: return null
        // JPEG streams may carry a filter in front of DCTDecode (/RunLengthDecode, /ASCIIHexDecode,
        // /FlateDecode, ...). Run the earlier filters first, then keep the raw DCT bytes.
        filters.dropLast(1).forEachIndexed { index, prefix ->
            if (prefix == "DCTDecode") return null
            data = applyImageFilter(stream, prefix, index, data) ?: return null
        }
        if (data.size < 3 || data[0] != 0xFF.toByte() || data[1] != 0xD8.toByte() || data[2] != 0xFF.toByte()) {
            return null
        }
        return data
    }

    /** `/Filter` as a list of filter names, or null when malformed. */
    private fun streamFilterNames(stream: COSStream): List<String>? {
        val filter = stream.getFilters() ?: return null
        return when (filter) {
            is COSName -> listOf(filter.name)
            is COSArray -> {
                val names = ArrayList<String>(filter.size())
                for (i in 0 until filter.size()) {
                    val entry = resolveBase(filter.get(i)) as? COSName ?: return null
                    names += entry.name
                }
                names
            }
            else -> null
        }
    }

    /** Runs one leading image filter through PDFBox's own filter factory. */
    private fun applyImageFilter(stream: COSStream, filter: String, index: Int, data: ByteArray): ByteArray? {
        val instance = runCatching { FilterFactory.INSTANCE.getFilter(name(filter)) }.getOrNull() ?: return null
        val out = ByteArrayOutputStream()
        return runCatching {
            instance.decode(ByteArrayInputStream(data), out, stream, index)
            out.toByteArray()
        }.getOrNull()
    }

    private fun pngStreamBytes(stream: COSStream): ByteArray? {
        val width = (stream.getDictionaryObject(name("Width")) as? COSNumber)?.intValue() ?: return null
        val height = (stream.getDictionaryObject(name("Height")) as? COSNumber)?.intValue() ?: return null
        val bpc = (stream.getDictionaryObject(name("BitsPerComponent")) as? COSNumber)?.intValue() ?: 8
        if (width <= 0 || height <= 0) return null
        if (width.toLong() * height.toLong() > 16_000_000L) return null
        if (bpc != 8 && bpc != 1) return null
        val layout = imageSampleLayout(stream) ?: return null
        val stored = if (bpc == 1) {
            ((width + 7) / 8).toLong() * height
        } else {
            width.toLong() * height.toLong() * layout.channels
        }
        if (stored > Int.MAX_VALUE) return null
        val pixels = runCatching {
            stream.createInputStream().use { it.readBounded(stored.toInt()) }
        }.getOrNull() ?: return null
        if (pixels.size.toLong() != stored) return null
        val alpha = (resolveBase(stream.getDictionaryObject(name("SMask"))) as? COSStream)?.let { smask ->
            runCatching { smask.createInputStream().use { it.readBounded(width * height) } }.getOrNull()
                ?: return null
        }
        if (alpha != null && alpha.size != width * height) return null
        val samples = if (bpc == 1) unpackBiLevel(width, height, pixels, layout.decode) ?: return null else pixels
        return encodePng(
            width = width,
            height = height,
            channels = layout.channels,
            pixels = samples,
            alpha = alpha,
            palette = layout.palette,
            decode = if (bpc == 1) null else layout.decode,
        )
    }

    /** Samples per pixel, an optional palette (indexed spaces), and the `/Decode` remap. */
    private class ImageSampleLayout(
        val channels: Int,
        val palette: ByteArray?,
        val decode: FloatArray?,
    )

    private fun imageSampleLayout(stream: COSStream): ImageSampleLayout? {
        val colorSpace = resolveBase(stream.getDictionaryObject(name("ColorSpace")))
        val palette = indexedPalette(colorSpace)
        if (palette != null) {
            return ImageSampleLayout(channels = 1, palette = palette, decode = decodePairs(stream, 1))
        }
        val channels = colorChannels(colorSpace)?.takeIf { it == 1 || it == 3 || it == 4 } ?: return null
        return ImageSampleLayout(channels = channels, palette = null, decode = decodePairs(stream, channels))
    }

    /** `/Decode [dmin dmax ...]` per component, or null when absent or malformed. */
    private fun decodePairs(stream: COSStream, channels: Int): FloatArray? {
        val values = stream.getCOSArray(name("Decode"))?.toFloatArray() ?: return null
        if (values.size != channels * 2 || values.any { !it.isFinite() }) return null
        return values
    }

    /**
     * RGB palette for `/Indexed` color spaces (ISO 32000-1 8.6.6.5), flattened to 3 bytes per
     * entry. The lookup table is a string or a stream; gray and CMYK bases are converted the
     * same way samples are.
     */
    private fun indexedPalette(colorSpace: COSBase?): ByteArray? {
        val array = colorSpace as? COSArray ?: return null
        if ((resolveBase(array.getObject(0)) as? COSName)?.name != "Indexed") return null
        val baseChannels = colorChannels(resolveBase(array.getObject(1))) ?: return null
        if (baseChannels !in 1..4) return null
        val hival = (resolveBase(array.getObject(2)) as? COSNumber)?.intValue() ?: return null
        if (hival !in 0..255) return null
        val lookup = when (val value = resolveBase(array.getObject(3))) {
            is COSString -> value.bytes ?: return null
            is COSStream -> runCatching {
                value.createInputStream().use { it.readBounded((hival + 1) * baseChannels) }
            }.getOrNull() ?: return null
            else -> return null
        }
        if (lookup.size < (hival + 1) * baseChannels) return null
        val rgb = ByteArray((hival + 1) * 3)
        for (i in 0..hival) {
            val src = i * baseChannels
            val dst = i * 3
            when (baseChannels) {
                1 -> {
                    val g = lookup[src].toInt() and 0xFF
                    rgb[dst] = g.toByte()
                    rgb[dst + 1] = g.toByte()
                    rgb[dst + 2] = g.toByte()
                }
                3 -> {
                    rgb[dst] = lookup[src]
                    rgb[dst + 1] = lookup[src + 1]
                    rgb[dst + 2] = lookup[src + 2]
                }
                else -> {
                    val k = lookup[src + 3].toInt() and 0xFF
                    rgb[dst] = cmykChannelToRgb(lookup[src].toInt() and 0xFF, k)
                    rgb[dst + 1] = cmykChannelToRgb(lookup[src + 1].toInt() and 0xFF, k)
                    rgb[dst + 2] = cmykChannelToRgb(lookup[src + 2].toInt() and 0xFF, k)
                }
            }
        }
        return rgb
    }

    private fun cmykChannelToRgb(c: Int, k: Int): Byte = ((255 - c) * (255 - k) / 255).toByte()

    /** Expands 1-bit samples (ISO 32000-1 8.9.3.2) to one byte per pixel, honoring `/Decode`. */
    private fun unpackBiLevel(width: Int, height: Int, packed: ByteArray, decode: FloatArray?): ByteArray? {
        val rowBytes = (width + 7) / 8
        if (packed.size < rowBytes * height) return null
        val out = ByteArray(width * height)
        for (y in 0 until height) {
            val row = y * rowBytes
            for (x in 0 until width) {
                val bit = (packed[row + (x shr 3)].toInt() shr (7 - (x and 7))) and 1
                out[y * width + x] = (bit * 255).toByte()
            }
        }
        val low = decode?.getOrNull(0) ?: 0f
        val high = decode?.getOrNull(1) ?: 1f
        if (low != 0f || high != 1f) {
            for (i in out.indices) {
                val value = out[i].toInt() and 0xFF
                out[i] = ((low + (value / 255f) * (high - low)) * 255f).roundToInt().coerceIn(0, 255).toByte()
            }
        }
        return out
    }

    /** Maps one sample component through `/Decode [dmin dmax]` onto 0-255. */
    private fun decodeSample(value: Int, component: Int, decode: FloatArray?): Int {
        if (decode == null) return value
        val index = component * 2
        if (index + 1 >= decode.size) return value
        val low = decode[index]
        val high = decode[index + 1]
        if (low == 0f && high == 1f) return value
        return ((low + (value / 255f) * (high - low)) * 255f).roundToInt().coerceIn(0, 255)
    }

    private fun colorChannels(base: COSBase?): Int? {
        val cs = resolveBase(base) ?: return null
        return when (cs) {
            is COSName -> when (cs.name) {
                "DeviceGray", "G", "CalGray" -> 1
                "DeviceRGB", "RGB", "CalRGB" -> 3
                "DeviceCMYK", "CMYK" -> 4
                else -> null
            }
            is COSArray -> when ((resolveBase(cs.getObject(0)) as? COSName)?.name) {
                "DeviceGray", "G", "CalGray" -> 1
                "DeviceRGB", "RGB", "CalRGB" -> 3
                "DeviceCMYK", "CMYK" -> 4
                "ICCBased" -> (resolveBase(cs.getObject(1)) as? COSDictionary)?.let { dictInt(it, "N") }
                else -> null
            }
            is COSDictionary -> dictInt(cs, "N")
            else -> null
        }
    }

    private fun encodePng(
        width: Int,
        height: Int,
        channels: Int,
        pixels: ByteArray,
        alpha: ByteArray?,
        palette: ByteArray? = null,
        decode: FloatArray? = null,
    ): ByteArray {
        val gray = channels == 1 && palette == null
        val hasAlpha = alpha != null
        val colorType = when {
            gray && hasAlpha -> 4
            gray -> 0
            hasAlpha -> 6
            else -> 2
        }
        val bpp = (if (gray) 1 else 3) + (if (hasAlpha) 1 else 0)
        val rowBytes = width * bpp
        val raw = ByteArray((rowBytes + 1) * height)
        var dst = 0
        for (y in 0 until height) {
            raw[dst++] = 0 // filter type None
            val rowStart = y * width
            for (x in 0 until width) {
                val px = rowStart + x
                val i = px * channels
                if (palette != null) {
                    val index = decodeSample(pixels[px].toInt() and 0xFF, 0, decode)
                        .coerceIn(0, palette.size / 3 - 1)
                    val o = index * 3
                    raw[dst++] = palette[o]
                    raw[dst++] = palette[o + 1]
                    raw[dst++] = palette[o + 2]
                } else if (gray) {
                    raw[dst++] = decodeSample(pixels[px].toInt() and 0xFF, 0, decode).toByte()
                } else {
                    val c0 = decodeSample(pixels[i].toInt() and 0xFF, 0, decode)
                    val c1 = decodeSample(pixels[i + 1].toInt() and 0xFF, 1, decode)
                    val c2 = decodeSample(pixels[i + 2].toInt() and 0xFF, 2, decode)
                    if (channels == 3) {
                        raw[dst++] = c0.toByte()
                        raw[dst++] = c1.toByte()
                        raw[dst++] = c2.toByte()
                    } else {
                        val k = decodeSample(pixels[i + 3].toInt() and 0xFF, 3, decode)
                        raw[dst++] = cmykChannelToRgb(c0, k)
                        raw[dst++] = cmykChannelToRgb(c1, k)
                        raw[dst++] = cmykChannelToRgb(c2, k)
                    }
                }
                if (alpha != null) raw[dst++] = alpha[px]
            }
        }
        check(dst == raw.size) { "PNG row encoding size mismatch." }
        val compressed = deflateBytes(raw)
        val out = ByteArrayOutputStream(compressed.size + 64)
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteArray(13)
        fun putInt(dest: ByteArray, offset: Int, value: Int) {
            dest[offset] = (value ushr 24).toByte()
            dest[offset + 1] = (value ushr 16).toByte()
            dest[offset + 2] = (value ushr 8).toByte()
            dest[offset + 3] = value.toByte()
        }
        putInt(ihdr, 0, width)
        putInt(ihdr, 4, height)
        ihdr[8] = 8 // bit depth
        ihdr[9] = colorType.toByte()
        ihdr[10] = 0
        ihdr[11] = 0
        ihdr[12] = 0
        fun chunk(type: String, data: ByteArray) {
            val typeBytes = type.toByteArray(Charsets.US_ASCII)
            val length = ByteArray(4)
            putInt(length, 0, data.size)
            out.write(length)
            out.write(typeBytes)
            out.write(data)
            val crc = CRC32()
            crc.update(typeBytes)
            crc.update(data)
            val crcBytes = ByteArray(4)
            putInt(crcBytes, 0, crc.value.toInt())
            out.write(crcBytes)
        }
        chunk("IHDR", ihdr)
        chunk("IDAT", compressed)
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** /Contents, with CRLF normalized; falls back to stripping the /RC XHTML when blank. */
    private fun annotationText(d: COSDictionary): String {
        val contents = normalizeNewlines(dictString(d, "Contents") ?: "").trim()
        if (contents.isNotEmpty()) return contents
        val rc = d.getString(name("RC")) ?: return ""
        return stripRichText(rc)
    }

    private fun parseDaFontSize(da: String?): Float? {
        if (da.isNullOrBlank()) return null
        val match = Regex("""/([0-9]+(?:\.[0-9]+)?)\s+Tf""").find(da) ?: return null
        return match.groupValues[1].toFloatOrNull()
    }

    private fun boundsOfDisplayVertices(ctx: PageContext, d: COSDictionary): FloatArray? {
        val vertices = verticesUserSpace(d)
        if (vertices.isEmpty()) {
            val rect = dictFloatArray(d, "Rect") ?: return null
            if (rect.size < 4) return null
            val corners = listOf(
                ctx.geometry.toDisplay(rect[0], rect[1]),
                ctx.geometry.toDisplay(rect[2], rect[1]),
                ctx.geometry.toDisplay(rect[2], rect[3]),
                ctx.geometry.toDisplay(rect[0], rect[3]),
            )
            return floatArrayOf(
                corners.minOf { it.x.toFloat() }, corners.minOf { it.y.toFloat() },
                corners.maxOf { it.x.toFloat() }, corners.maxOf { it.y.toFloat() },
            )
        }
        val display = vertices.map { ctx.geometry.toDisplay(it[0], it[1]) }
        return floatArrayOf(
            display.minOf { it.x.toFloat() }, display.minOf { it.y.toFloat() },
            display.maxOf { it.x.toFloat() }, display.maxOf { it.y.toFloat() },
        )
    }
}
// ───────────────────────────────────────────────────────────────────────────
// Writer
// ───────────────────────────────────────────────────────────────────────────

/** Writes Bluebeam-compatible annotations onto a loaded copy of a source document. */
internal object BluebeamPdfWriter {
    private const val COUNT_MEASUREMENT_SUBJECT = "Count Measurement"
    private const val LENGTH_MEASUREMENT_SUBJECT = "Length Measurement"
    private const val DEFAULT_COUNT_COLOR = 0xFF008000L // Bluebeam-style green

    fun annotate(
        document: PDDocument,
        drawing: PlanDrawing,
        formatLength: (Quantity) -> String,
        routeLabel: (String) -> String = { "Run" },
        pageIndex: Int? = null,
        loadPhoto: ((String) -> ByteArray?)? = null,
        createdAtEpochMs: Long = System.currentTimeMillis(),
    ) {
        val pageCount = document.numberOfPages
        val managedName = name(CC_MANAGED_KEY)
        val pagesToProcess = if (pageIndex != null) {
            if (pageIndex !in 0 until pageCount) {
                throw IOException("Page ${pageIndex + 1} is outside this PDF ($pageCount pages).")
            }
            listOf(pageIndex)
        } else {
            val referenced = (
                drawing.marks.map { it.page } +
                    drawing.paths.map { it.page } +
                    drawing.zones.map { it.page } +
                    drawing.measurements.map { it.page } +
                    drawing.routes.map { it.page }
                ).distinct().sorted()
            val outOfRange = referenced.firstOrNull { it !in 0 until pageCount }
            if (outOfRange != null) throw IOException("A markup refers to a missing PDF page.")
            val hasDocScale = drawing.calibration.fit(0) != null
            if (hasDocScale) {
                (0 until pageCount).toList()
            } else {
                val managedPages = (0 until pageCount).filter { p ->
                    val page = document.getPage(p)
                    page.annotations.any { it.cosObject.getBoolean(managedName, false) } ||
                        (page.cosObject.getCOSArray(name("VP"))?.let { vp ->
                            (0 until vp.size()).any { i -> asDict(vp.get(i))?.getBoolean(managedName, false) == true }
                        } == true)
                }
                (referenced + managedPages).distinct().sorted()
            }
        }

        val now = formatPdfDate(createdAtEpochMs)
        val usedNames = HashSet<String>()
        var nameOrdinal = 0
        fun newName(): String {
            while (true) {
                val candidate = newAnnotationName("${drawing.id}/${nameOrdinal++}")
                if (usedNames.add(candidate)) return candidate
            }
        }
        val detailDestinations = mutableListOf<Pair<String, COSArray>>()

        val marksByPage = drawing.marks.groupBy { it.page }
        val pathsByPage = drawing.paths.groupBy { it.page }
        val measurementsByPage = drawing.measurements.groupBy { it.page }
        val routesByPage = drawing.routes.groupBy { it.page }

        for (p in pagesToProcess) {
            val page = document.getPage(p)
            val geo = PageGeometry.of(page)
            // Idempotent re-save: strip previously written Construction Calc annotations while
            // preserving all unmanaged third-party annotations from Foxit/Acrobat/Bluebeam.
            val existingAnnots = page.annotations.filterNot { it.cosObject.getBoolean(managedName, false) }
            val annots = mutableListOf<PDAnnotation>()
            val replyTargets = mutableListOf<Pair<COSDictionary, PlanMarkStatus>>()
            // Exports show what counts: pending and rejected detections stay in the app (and in /PieceInfo).
            val ordered = marksByPage[p].orEmpty().filter { it.symbol?.counts != false }

            // Count groups: one /Polygon per pin, rooted at the first pin of each page+label group.
            val symbols = ordered.filter { it.kind == PlanMarkKind.SYMBOL && it.symbol != null }
            val groups = LinkedHashMap<String, MutableList<PlanMark>>()
            for (mark in symbols) {
                val key = mark.text.trim().ifBlank { mark.symbol!!.deviceId }.trim()
                if (key.isEmpty()) continue
                groups.getOrPut(key) { mutableListOf() } += mark
            }
            for ((label, pins) in groups) {
                writeCountGroup(document, geo, label, pins, now, ::newName, annots, replyTargets)
            }

            for (mark in ordered) {
                when (mark.kind) {
                    PlanMarkKind.SYMBOL -> Unit // written above as count pins
                    PlanMarkKind.INK -> writeInk(document, geo, mark, isHighlight = false, now, ::newName, annots, replyTargets)
                    PlanMarkKind.HIGHLIGHT -> writeInk(document, geo, mark, isHighlight = true, now, ::newName, annots, replyTargets)
                    PlanMarkKind.LINE -> writeLineOrArrow(document, geo, mark, isArrow = false, now, ::newName, annots, replyTargets)
                    PlanMarkKind.ARROW -> writeLineOrArrow(document, geo, mark, isArrow = true, now, ::newName, annots, replyTargets)
                    PlanMarkKind.DIMENSION -> writeDimension(document, drawing, geo, p, mark, now, ::newName, annots, replyTargets, formatLength)
                    PlanMarkKind.CALLOUT -> writeCallout(document, geo, mark, now, ::newName, annots, replyTargets)
                    PlanMarkKind.CLOUD -> writeCloud(document, geo, mark, isCallout = false, now, ::newName, annots, replyTargets)
                    PlanMarkKind.CLOUD_CALLOUT -> writeCloud(document, geo, mark, isCallout = true, now, ::newName, annots, replyTargets)
                    PlanMarkKind.RECTANGLE -> writeRectangle(document, geo, mark, now, ::newName, annots, replyTargets)
                    PlanMarkKind.TEXT -> writeTextBox(document, geo, mark, now, ::newName, annots, replyTargets)
                    PlanMarkKind.PHOTO -> writePhoto(document, geo, mark, now, ::newName, annots, replyTargets, loadPhoto)
                    PlanMarkKind.DETAIL_LINK -> writeDetailLink(document, geo, p, drawing, mark, now, ::newName, annots, replyTargets, detailDestinations)
                }
            }

            for (savedPath in pathsByPage[p].orEmpty()) {
                writePath(document, drawing, geo, p, savedPath, now, ::newName, annots, formatLength)
            }

            // Standalone PlanMeasurement items -> standard ISO 32000 /LineDimension annotations.
            for (measurement in measurementsByPage[p].orEmpty()) {
                val beforeCount = annots.size
                val lengthText = drawing.length(measurement)?.let(formatLength).orEmpty()
                val labelText = listOf(measurement.label.trim(), lengthText)
                    .filter { it.isNotEmpty() }
                    .joinToString(" · ")
                val synthetic = PlanMark(
                    page = p,
                    kind = PlanMarkKind.DIMENSION,
                    points = listOf(measurement.first, measurement.second),
                    text = labelText,
                )
                writeDimension(document, drawing, geo, p, synthetic, now, ::newName, annots, replyTargets, formatLength)
                for (i in beforeCount until annots.size) {
                    annots[i].cosObject.setString(name(CC_ORIGIN_KEY), "measurement")
                }
            }

            // Traced PlanRunRoute items -> standard ISO 32000 /PolyLineDimension annotations.
            for (route in routesByPage[p].orEmpty()) {
                if (route.points.size < 2) continue
                val beforeCount = annots.size
                writePath(
                    document, drawing, geo, p, PlanPath(page = p, points = route.points, closed = false),
                    now, ::newName, annots, formatLength,
                    label = PlanExports.routeAnnotationLabel(route, routeLabel),
                    color = ROUTE_COLOR,
                    lineWidth = 2.5f,
                )
                val routeSubj = route.circuitTag.trim().ifEmpty { "Conduit Route" }
                for (i in beforeCount until annots.size) {
                    annots[i].cosObject.setString(name("Subj"), routeSubj)
                    annots[i].cosObject.setString(name(CC_ORIGIN_KEY), "route")
                }
            }

            for ((target, status) in replyTargets) {
                stateReply(geo, target, status, now, ::newName)?.let { annots += PDAnnotationUnknown(it) }
            }

            writeCalibratedZones(page, drawing, p, geo)

            val pageRef = indirectReference(document, page.cosObject)
            for (annot in annots) {
                val d = annot.cosObject
                d.setBoolean(managedName, true)
                if (pageRef != null && !d.containsKey(name("P"))) d.setItem(name("P"), pageRef)
            }
            if (annots.isNotEmpty() || existingAnnots.size != page.annotations.size) {
                page.annotations = existingAnnots + annots
            }
        }
        writeNamedDestinations(document, detailDestinations)
        if (pageIndex == null) {
            writeConstructionCalcPieceInfo(document, drawing, now)
        }
    }

    /**
     * Registers every detail link's target as a named destination in the catalog name tree
     * (`/Root /Names /Dests`, ISO 32000-1 12.3.2.2), so link targets stay addressable by name in
     * viewers that resolve names instead of inline `/GoTo` destination arrays.
     */
    private fun writeNamedDestinations(document: PDDocument, entries: List<Pair<String, COSArray>>) {
        if (entries.isEmpty()) return
        val catalog = document.documentCatalog.cosObject
        var namesDict = asDict(catalog.getDictionaryObject(name("Names")))
        if (namesDict == null) {
            namesDict = COSDictionary()
            catalog.setItem(name("Names"), namesDict)
        }
        var destsDict = asDict(namesDict.getDictionaryObject(name("Dests")))
        if (destsDict == null) {
            destsDict = COSDictionary()
            namesDict.setItem(name("Dests"), destsDict)
        }
        var names = destsDict.getCOSArray(name("Names"))
        if (names == null) {
            names = COSArray()
            destsDict.setItem(name("Names"), names)
        }
        val merged = LinkedHashMap<String, COSBase>()
        for (i in 0 until names.size() step 2) {
            val key = when (val value = resolveBase(names.get(i))) {
                is COSString -> value.string
                is COSName -> value.name
                else -> continue
            }
            if (i + 1 < names.size()) merged.putIfAbsent(key, names.get(i + 1))
        }
        for ((key, dest) in entries) merged[key] = dest
        names.clear()
        for ((key, dest) in merged.toSortedMap()) {
            names.add(COSString(key))
            names.add(dest)
        }
    }

    // --- Shared annotation construction helpers -------------------------------

    private fun baseDictionary(
        subtype: String,
        subject: String,
        rect: FloatArray,
        now: String,
        nm: String,
        flags: Int = 4,
    ): COSDictionary {
        val dict = COSDictionary()
        dict.setItem(name("Type"), COSName.ANNOT)
        dict.setName(name("Subtype"), subtype)
        dict.setItem(name("Rect"), floatArray(rect))
        dict.setString(name("NM"), nm)
        dict.setString(name("T"), "Construction Calc")
        dict.setString(name("Subj"), subject)
        dict.setInt(name("F"), flags)
        dict.setString(name("CreationDate"), now)
        dict.setString(name("M"), now)
        return dict
    }

    private fun setColor(dict: COSDictionary, key: String, color: Long?) {
        if (color != null) dict.setItem(name(key), floatArray(longToRgbFloats(color)))
    }

    /** Returns the indirect object cookie for [base] when it already lives in the source PDF. */
    private fun indirectReference(document: PDDocument, base: COSBase): COSBase? {
        val key = document.document.getKey(base) ?: return null
        return runCatching { document.document.getObjectFromPool(key) }.getOrNull()
    }

    /** CSS-like default style string (/DS) Bluebeam writes for FreeText and text-bearing markups. */
    private fun dsStyle(
        color: Long,
        align: String = "left",
        withMargin: Boolean = false,
        fontSize: Float = 12f,
        lineHeight: Float = fontSize * 1.15f,
    ): String {
        val margin = if (withMargin) "margin:0pt; " else ""
        return "font: Helvetica ${fmtNum(fontSize.coerceIn(6f, 72f))}pt; text-align:${align}; " +
            "${margin}line-height:${fmtNum(lineHeight.coerceIn(7f, 90f))}pt; color:#${colorHex(color)}"
    }

    private fun setVertices(dict: COSDictionary, points: List<FloatArray>) {
        dict.setItem(name("Vertices"), floatArray(points.flatMap { listOf(it[0], it[1]) }))
    }

    private fun borderStyle(dict: COSDictionary, width: Float, dashArray: FloatArray? = null) {
        val bs = COSDictionary()
        bs.setName(name("Type"), "Border")
        if (dashArray != null && dashArray.isNotEmpty()) {
            bs.setName(name("S"), "D")
            bs.setItem(name("D"), floatArray(dashArray))
        } else {
            bs.setName(name("S"), "S")
        }
        bs.setFloat(name("W"), width)
        dict.setItem(name("BS"), bs)
    }

    private fun dashArrayFor(dash: PlanDashStyle, width: Float): FloatArray? = when (dash) {
        PlanDashStyle.SOLID -> null
        PlanDashStyle.DASHED -> floatArrayOf(maxOf(4f, width * 4f), maxOf(3f, width * 2.5f))
        PlanDashStyle.DOTTED -> floatArrayOf(maxOf(1f, width * 0.6f), maxOf(3f, width * 2.5f))
    }

    private fun attachAppearance(
        document: PDDocument,
        dict: COSDictionary,
        rect: FloatArray,
        withFont: Boolean,
        extGStates: Map<String, Pair<Float, String?>> = emptyMap(),
        draw: (PdfCanvas) -> Unit,
    ) {
        val canvas = PdfCanvas()
        draw(canvas)
        val width = (rect[2] - rect[0]).coerceAtLeast(1f)
        val height = (rect[3] - rect[1]).coerceAtLeast(1f)
        val stream = PDStream(document)
        stream.createOutputStream().use { it.write(canvas.toByteArray()) }
        val form = PDFormXObject(stream)
        form.bBox = PDRectangle(0f, 0f, width, height)
        val resources = PDResources()
        if (withFont) {
            val font = COSDictionary().apply {
                setName(name("Type"), "Font")
                setName(name("Subtype"), "Type1")
                setName(name("BaseFont"), "Helvetica-Bold")
                setName(name("Encoding"), "WinAnsiEncoding")
            }
            val fonts = COSDictionary()
            fonts.setItem(name("Helv"), font)
            resources.cosObject.setItem(COSName.FONT, fonts)
        }
        resources.cosObject.setItem(name("ProcSet"), COSArray().apply {
            add(name("PDF"))
            if (withFont) add(name("Text"))
        })
        if (extGStates.isNotEmpty()) {
            val gsDict = COSDictionary()
            for ((gsName, spec) in extGStates) {
                val (alpha, blendMode) = spec
                val gs = COSDictionary().apply {
                    setName(name("Type"), "ExtGState")
                    setFloat(name("CA"), alpha.coerceIn(0.01f, 1f))
                    setFloat(name("ca"), alpha.coerceIn(0.01f, 1f))
                    if (blendMode != null) setName(name("BM"), blendMode)
                }
                gsDict.setItem(name(gsName), gs)
            }
            resources.cosObject.setItem(COSName.EXT_G_STATE, gsDict)
        }
        form.resources = resources
        val ap = COSDictionary()
        ap.setItem(COSName.N, form)
        dict.setItem(name("AP"), ap)
    }

    private fun inflate(rect: FloatArray, by: Float): FloatArray =
        floatArrayOf(rect[0] - by, rect[1] - by, rect[2] + by, rect[3] + by)

    private fun unionPoints(points: List<FloatArray>): FloatArray {
        var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
        for (p in points) {
            minX = minOf(minX, p[0]); maxX = maxOf(maxX, p[0])
            minY = minOf(minY, p[1]); maxY = maxOf(maxY, p[1])
        }
        return floatArrayOf(minX, minY, maxX, maxY)
    }

    private fun annotRectFromDisplayBox(geo: PageGeometry, left: Float, top: Float, right: Float, bottom: Float): FloatArray {
        val corners = listOf(
            geo.toUserSpace(left, top),
            geo.toUserSpace(right, top),
            geo.toUserSpace(right, bottom),
            geo.toUserSpace(left, bottom),
        )
        return unionPoints(corners)
    }

    // --- Checkmark geometry ---------------------------------------------------

    /** The classic Bluebeam checkmark inside a 27 x 22.476 pt box (as observed in the field). */
    private val CHECK_BASE = floatArrayOf(
        0f, 6.554f,
        2.038f, 8.592f,
        6.556f, 4.070f,
        15.957f, 13.476f,
        18.000f, 11.442f,
        6.562f, 0f,
    )

    /**
     * Rotates the checkmark CCW by the page rotation so it reads upright once the page is
     * displayed rotated CW, then centers it on [center] (user space) and returns absolute
     * vertices plus the tight [rect] (with a small pad).
     */
    private fun checkMarkGeometry(center: FloatArray, pageRotation: Int, size: Float): Pair<List<FloatArray>, FloatArray> {
        val scale = (size / 18f).coerceIn(0.4f, 8f)
        val rot = ((pageRotation % 360) + 360) % 360
        val radians = Math.toRadians(rot.toDouble())
        val cos = cos(radians).toFloat()
        val sin = sin(radians).toFloat()
        val points = (0 until CHECK_BASE.size / 2).map { i ->
            // Re-center the glyph box on the origin (bbox center) before rotating.
            val x0 = (CHECK_BASE[i * 2] - 9f) * scale
            val y0 = (CHECK_BASE[i * 2 + 1] - 6.738f) * scale
            floatArrayOf(x0 * cos - y0 * sin, x0 * sin + y0 * cos)
        }
        // Place the vertex centroid on the pin: the reader recovers a pin's position by
        // averaging /Vertices, so this is what makes the round trip exact.
        val centroidX = points.sumOf { it[0].toDouble() }.toFloat() / points.size
        val centroidY = points.sumOf { it[1].toDouble() }.toFloat() / points.size
        val moved = points.map { floatArrayOf(it[0] - centroidX + center[0], it[1] - centroidY + center[1]) }
        val tight = unionPoints(moved)
        val pad = 2.2f * scale
        return moved to floatArrayOf(tight[0] - pad, tight[1] - pad, tight[2] + pad, tight[3] + pad)
    }

    // --- Count groups ----------------------------------------------------------

    private fun writeCountGroup(
        document: PDDocument,
        geo: PageGeometry,
        label: String,
        pins: List<PlanMark>,
        now: String,
        newName: () -> String,
        out: MutableList<PDAnnotation>,
        replyTargets: MutableList<Pair<COSDictionary, PlanMarkStatus>>,
    ) {
        val n = pins.size
        val color = pins.firstNotNullOfOrNull { it.color } ?: DEFAULT_COUNT_COLOR
        val (r, g, b) = longToRgbFloats(color)
        val groupStatus = when {
            pins.any { it.status == PlanMarkStatus.VERIFIED } -> PlanMarkStatus.VERIFIED
            pins.any { it.status == PlanMarkStatus.RESOLVED } -> PlanMarkStatus.RESOLVED
            pins.any { it.status == PlanMarkStatus.IN_PROGRESS } -> PlanMarkStatus.IN_PROGRESS
            else -> PlanMarkStatus.OPEN
        }
        val names = List(n) { newName() }
        val geometry = pins.map { pin ->
            val p = pin.points.first()
            checkMarkGeometry(geo.pointToUserSpace(p), geo.rotation, pin.symbol?.size?.toFloat() ?: 24f)
        }
        val dicts = Array(n) { i ->
            val (vertices, rect) = geometry[i]
            val d = baseDictionary("Polygon", COUNT_MEASUREMENT_SUBJECT, rect, now, names[i], flags = 4)
            d.setItem(name("IT"), name("PolygonCount"))
            d.setInt(name("MeasurementTypes"), 128)
            d.setInt(name("Version"), 1)
            d.setInt(name("NumCounts"), n)
            setColor(d, "C", color)
            setColor(d, "IC", color)
            borderStyle(d, 0f)
            setVertices(d, vertices)
            d.setString(name("DS"), dsStyle(color, align = "center"))
            d
        }
        for (d in dicts) d.setName(name("CountStyle"), "Checkmark")

        val contentsRoot = "$label\r$n"
        val rcRoot = rcDocument(listOf(label, n.toString()), r, g, b)
        for (i in dicts.indices) {
            val d = dicts[i]
            if (i == 0) {
                d.setString(name("Label"), label)
                d.setString(name("Contents"), contentsRoot)
                d.setString(name("RC"), rcRoot)
            } else {
                d.setString(name("Label"), "")
                d.setString(name("Contents"), n.toString())
                d.setString(name("RC"), rcDocument(listOf(n.toString()), r, g, b))
                d.setItem(name("IRT"), dicts[0])
                d.setName(name("RT"), "Group")
            }
        }
        if (n >= 2) {
            val nesting = COSArray()
            nesting.add(cosString(COUNT_MEASUREMENT_SUBJECT))
            names.forEach { nesting.add(COSName.getPDFName(it)) }
            dicts[0].setItem(name("GroupNesting"), nesting)
        }
        for (i in dicts.indices) {
            val (vertices, rect) = geometry[i]
            val local = vertices.map { floatArrayOf(it[0] - rect[0], it[1] - rect[1]) }
            attachAppearance(document, dicts[i], rect, withFont = false) { canvas ->
                canvas.setStrokeColor(r, g, b)
                canvas.setLineWidth(0f)
                canvas.setFillColor(r, g, b)
                canvas.polygon(local, close = true, fill = true, stroke = false)
            }
        }
        if (groupStatus != PlanMarkStatus.OPEN) {
            replyTargets += dicts[0] to groupStatus
        }
        for (i in dicts.indices) {
            out += PDAnnotationUnknown(dicts[i])
        }
    }

    /**
     * XFA XHTML rich text string (`/RC`, ISO 32000-1 §12.7.3.4; see
     * `docs/research/bluebeam-pdf-annotations.md` §3.1/§3.4) branded for Construction Calc while
     * preserving full Bluebeam Revu compatibility.
     */
    private fun rcDocument(lines: List<String>, r: Float, g: Float, b: Float): String {
        val colorHex = String.format(Locale.US, "#%02X%02X%02X", clampColorComponent(r), clampColorComponent(g), clampColorComponent(b))
        val body = lines.joinToString("") { "<p>${xmlEscape(it)}</p>" }
        return """<?xml version="1.0"?><body xmlns:xfa="http://www.xfa.org/schema/xfa-data/1.0/" """ +
            """xfa:contentType="text/html" xfa:APIVersion="ConstructionCalc:1.0" xfa:spec="2.2.0" """ +
            """style="font:Helvetica 12pt; text-align:center; color:$colorHex" xmlns="http://www.w3.org/1999/xhtml">$body</body>"""
    }

    private fun xmlEscape(s: String): String = buildString(s.length) {
        for (ch in s) when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> append(ch)
        }
    }

    // --- Measurements ─────────────────────────────────────────────────────────

    private const val DEFAULT_DIMENSION_COLOR = 0xFF08765DL

    private fun writeDimension(
        document: PDDocument,
        drawing: PlanDrawing,
        geo: PageGeometry,
        pageIndex: Int,
        mark: PlanMark,
        now: String,
        newName: () -> String,
        out: MutableList<PDAnnotation>,
        replyTargets: MutableList<Pair<COSDictionary, PlanMarkStatus>>,
        formatLength: (Quantity) -> String,
    ) {
        if (mark.points.size < 2) return
        val first = mark.points.first()
        val last = mark.points.last()
        val p0 = geo.pointToUserSpace(first)
        val p1 = geo.pointToUserSpace(last)
        val displayLength = hypot(last.x - first.x, last.y - first.y)
        if (displayLength < 1e-3) return
        val measuredInches = drawing.calibrationFor(pageIndex, first, last)?.distance(first, last)?.value?.toDouble()
        val measureConstant = if (measuredInches != null) {
            (measuredInches / 12.0) / (displayLength * geo.userUnit)
        } else {
            1.0 / 864.0 // 1 user unit per point, feet per point at 72 dpi
        }
        val contents = mark.text.trim().ifBlank { drawing.dimensionLength(mark)?.let(formatLength) ?: "" }
        val color = mark.color ?: DEFAULT_DIMENSION_COLOR
        val (r, g, b) = longToRgbFloats(color)
        val rect = inflate(unionPoints(listOf(p0, p1)), 18f)

        val d = baseDictionary("Line", LENGTH_MEASUREMENT_SUBJECT, rect, now, newName())
        d.setItem(name("L"), floatArray(floatArrayOf(p0[0], p0[1], p1[0], p1[1])))
        d.setItem(name("LE"), COSArray().also {
            it.add(COSName.getPDFName("ClosedArrow"))
            it.add(COSName.getPDFName("ClosedArrow"))
        })
        d.setBoolean(name("Cap"), true)
        d.setFloat(name("LL"), 10f)
        d.setFloat(name("LLE"), 2f)
        d.setInt(name("MeasurementTypes"), 130)
        d.setName(name("IT"), "LineDimension")
        d.setString(name("Contents"), contents.replace("\n", "\r"))
        d.setString(name("Label"), "")
        d.setInt(name("PitchRun"), 12)
        d.setInt(name("SlopeType"), 0)
        d.setItem(name("Measure"), rectilinearMeasure(measureConstant))
        d.setString(name("DS"), dsStyle(color, align = "center"))
        d.setString(name("RC"), rcDocument(listOf(contents), r, g, b))
        setColor(d, "C", color)
        setColor(d, "IC", color)
        borderStyle(d, mark.width.toFloat().coerceIn(0.5f, 10f))

        val (right, down) = geo.displayAxes()
        val up = floatArrayOf(-down[0], -down[1])
        val lineWidth = mark.width.toFloat().coerceIn(0.5f, 10f)
        val fontSize = 10f
        val captionWidth = PlanExports.measureHelveticaBoldPoints(contents, fontSize)
        val local = floatArrayOf(p0[0] - rect[0], p0[1] - rect[1], p1[0] - rect[0], p1[1] - rect[1])
        attachAppearance(document, d, rect, withFont = contents.isNotEmpty()) { canvas ->
            canvas.setStrokeColor(r, g, b)
            canvas.setFillColor(r, g, b)
            canvas.setLineWidth(lineWidth)
            canvas.setLineJoinRound()
            canvas.line(local[0], local[1], local[2], local[3])
            // End ticks perpendicular to the measurement line.
            val dx = local[2] - local[0]
            val dy = local[3] - local[1]
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1e-3f)
            val nx = -dy / len
            val ny = dx / len
            val tick = 5f
            canvas.line(local[0] - nx * tick, local[1] - ny * tick, local[0] + nx * tick, local[1] + ny * tick)
            canvas.line(local[2] - nx * tick, local[3] - ny * tick, local[2] + nx * tick, local[3] + ny * tick)
            drawFilledArrow(canvas, local[2], local[3], dx / len, dy / len)
            drawFilledArrow(canvas, local[0], local[1], -dx / len, -dy / len)
            if (contents.isNotEmpty()) {
                val midX = (local[0] + local[2]) / 2f + up[0] * 7f
                val midY = (local[1] + local[3]) / 2f + up[1] * 7f
                val startX = midX - right[0] * (captionWidth / 2f)
                val startY = midY - right[1] * (captionWidth / 2f)
                canvas.text(startX, startY, right, up, contents, fontSize, r, g, b)
            }
        }
        out += PDAnnotationUnknown(d)
        if (mark.status != PlanMarkStatus.OPEN) {
            replyTargets += d to mark.status
        }
    }

    // --- Ink & Highlights ───────────────────────────────────────────────────

    private const val DEFAULT_HIGHLIGHT_COLOR = 0x66FFE43CL

    private fun writeInk(
        document: PDDocument,
        geo: PageGeometry,
        mark: PlanMark,
        isHighlight: Boolean,
        now: String,
        newName: () -> String,
        out: MutableList<PDAnnotation>,
        replyTargets: MutableList<Pair<COSDictionary, PlanMarkStatus>>,
    ) {
        if (mark.points.isEmpty()) return
        val userPoints = mark.points.map { geo.pointToUserSpace(it) }
        val lineWidth = mark.width.toFloat().coerceIn(0.5f, 100f)
        val color = mark.color ?: if (isHighlight) DEFAULT_HIGHLIGHT_COLOR else 0xFF155CBDL
        val (r, g, b) = longToRgbFloats(color)
        val colorAlpha = ((color ushr 24) and 0xFF).toFloat() / 255f
        val rawOpacity = colorAlpha * mark.opacity
        val opacity = if (isHighlight && rawOpacity >= 0.95f) 0.35f else rawOpacity.coerceIn(0.05f, 1f)
        val rect = inflate(unionPoints(userPoints), maxOf(2f, lineWidth / 2f + 1f))

        val d = baseDictionary("Ink", if (isHighlight) "Highlight" else "Ink", rect, now, newName())
        val strokeArr = floatArray(userPoints.flatMap { listOf(it[0], it[1]) })
        d.setItem(name("InkList"), COSArray().apply { add(strokeArr) })
        setColor(d, "C", color)
        d.setFloat(name("CA"), opacity)
        borderStyle(d, lineWidth)
        if (mark.text.isNotBlank()) {
            d.setString(name("Contents"), normalizeNewlines(mark.text).replace("\n", "\r"))
        }

        val local = userPoints.map { floatArrayOf(it[0] - rect[0], it[1] - rect[1]) }
        val extGStates = if (isHighlight || opacity < 0.999f) {
            mapOf("GS1" to (opacity to if (isHighlight) "Multiply" else null))
        } else {
            emptyMap()
        }
        attachAppearance(document, d, rect, withFont = false, extGStates = extGStates) { canvas ->
            if (extGStates.isNotEmpty()) canvas.setExtGState("GS1")
            canvas.setStrokeColor(r, g, b)
            canvas.setFillColor(r, g, b)
            canvas.setLineWidth(lineWidth)
            canvas.setLineJoinRound()
            if (local.size == 1) {
                canvas.circle(local[0][0], local[0][1], lineWidth / 2f, fill = true)
            } else {
                canvas.polygon(local, close = false, fill = false, stroke = true)
            }
        }
        out += PDAnnotationUnknown(d)
        if (mark.status != PlanMarkStatus.OPEN) {
            replyTargets += d to mark.status
        }
    }

    // --- Lines & Arrows ─────────────────────────────────────────────────────

    private fun writeLineOrArrow(
        document: PDDocument,
        geo: PageGeometry,
        mark: PlanMark,
        isArrow: Boolean,
        now: String,
        newName: () -> String,
        out: MutableList<PDAnnotation>,
        replyTargets: MutableList<Pair<COSDictionary, PlanMarkStatus>>,
    ) {
        if (mark.points.size < 2) return
        val p0 = geo.pointToUserSpace(mark.points.first())
        val p1 = geo.pointToUserSpace(mark.points.last())
        val lineWidth = mark.width.toFloat().coerceIn(0.5f, 20f)
        val arrowStyle = mark.arrowStyle ?: if (isArrow) PlanArrowStyle.END else PlanArrowStyle.NONE
        val (startLe, endLe) = when (arrowStyle) {
            PlanArrowStyle.NONE -> "None" to "None"
            PlanArrowStyle.END -> "None" to "OpenArrow"
            PlanArrowStyle.BOTH -> "OpenArrow" to "OpenArrow"
            PlanArrowStyle.FILLED_END -> "None" to "ClosedArrow"
            PlanArrowStyle.FILLED_BOTH -> "ClosedArrow" to "ClosedArrow"
        }
        val color = mark.color ?: 0xFF155CBDL
        val (r, g, b) = longToRgbFloats(color)
        val opacity = mark.opacity.coerceIn(0.05f, 1f)
        val dashArray = dashArrayFor(mark.dash, lineWidth)
        val pad = maxOf(12f, lineWidth * 5.5f + 4f)
        val rect = inflate(unionPoints(listOf(p0, p1)), pad)

        val subject = if (arrowStyle == PlanArrowStyle.NONE) "Line" else "Arrow"
        val d = baseDictionary("Line", subject, rect, now, newName())
        d.setItem(name("L"), floatArray(floatArrayOf(p0[0], p0[1], p1[0], p1[1])))
        d.setItem(name("LE"), COSArray().apply {
            add(name(startLe))
            add(name(endLe))
        })
        setColor(d, "C", color)
        if (opacity < 0.999f) d.setFloat(name("CA"), opacity)
        borderStyle(d, lineWidth, dashArray)
        if (mark.text.isNotBlank()) {
            d.setString(name("Contents"), normalizeNewlines(mark.text).replace("\n", "\r"))
        }

        val local = floatArrayOf(p0[0] - rect[0], p0[1] - rect[1], p1[0] - rect[0], p1[1] - rect[1])
        val extGStates = if (opacity < 0.999f) mapOf("GS1" to (opacity to null)) else emptyMap()
        attachAppearance(document, d, rect, withFont = false, extGStates = extGStates) { canvas ->
            if (extGStates.isNotEmpty()) canvas.setExtGState("GS1")
            canvas.setStrokeColor(r, g, b)
            canvas.setFillColor(r, g, b)
            canvas.setLineWidth(lineWidth)
            canvas.setLineJoinRound()
            if (dashArray != null) canvas.setDash(dashArray)
            canvas.line(local[0], local[1], local[2], local[3])
            if (dashArray != null) canvas.setDash(null)

            val dx = local[2] - local[0]
            val dy = local[3] - local[1]
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1e-3f)
            when (arrowStyle) {
                PlanArrowStyle.NONE -> Unit
                PlanArrowStyle.END -> drawOpenArrow(canvas, local[2], local[3], local[0], local[1])
                PlanArrowStyle.BOTH -> {
                    drawOpenArrow(canvas, local[2], local[3], local[0], local[1])
                    drawOpenArrow(canvas, local[0], local[1], local[2], local[3])
                }
                PlanArrowStyle.FILLED_END -> drawFilledArrow(canvas, local[2], local[3], dx / len, dy / len)
                PlanArrowStyle.FILLED_BOTH -> {
                    drawFilledArrow(canvas, local[2], local[3], dx / len, dy / len)
                    drawFilledArrow(canvas, local[0], local[1], -dx / len, -dy / len)
                }
            }
        }
        out += PDAnnotationUnknown(d)
        if (mark.status != PlanMarkStatus.OPEN) {
            replyTargets += d to mark.status
        }
    }

    // --- Saved PlanPath measurements (/PolyLineDimension & /PolygonDimension)

    private const val DEFAULT_PATH_COLOR = 0xFF007A73L

    private const val ROUTE_COLOR = 0xFFD97706L

    private fun writePath(
        document: PDDocument,
        drawing: PlanDrawing,
        geo: PageGeometry,
        pageIndex: Int,
        savedPath: PlanPath,
        now: String,
        newName: () -> String,
        out: MutableList<PDAnnotation>,
        formatLength: (Quantity) -> String,
        label: String = "",
        color: Long = DEFAULT_PATH_COLOR,
        lineWidth: Float = 2f,
    ) {
        val minPts = if (savedPath.closed) 3 else 2
        if (savedPath.points.size < minPts) return
        val userPoints = savedPath.points.map { geo.pointToUserSpace(it) }
        val measurement = drawing.measurePath(savedPath)
        val measured = when (measurement) {
            PlanPathMeasurement.CrossesZones -> "Spans multiple scales"
            PlanPathMeasurement.Uncalibrated -> "Uncalibrated"
            is PlanPathMeasurement.Measured ->
                measurement.area?.let { "Perimeter \u2248 ${formatLength(measurement.length)} \u00b7 Area \u2248 ${formatLength(it)}" }
                    ?: formatLength(measurement.length)
        }
        // A named route without a scale is captioned by its name alone.
        val contents = when {
            label.isBlank() -> measured
            measurement == PlanPathMeasurement.Uncalibrated -> label
            else -> "$label \u00b7 $measured"
        }
        val safeCaption = pdfSafeText(contents)
        val fit = when (measurement) {
            is PlanPathMeasurement.Measured ->
                measurement.zoneId?.let { zid -> drawing.zones.firstOrNull { it.id == zid }?.fit() }
                    ?: drawing.calibration.fit(pageIndex)
            else -> null
        }
        val (cxFtPerPt, cyFtPerPt) = if (fit != null) {
            val cxDisp = savedPath.points.sumOf { it.x } / savedPath.points.size
            val cyDisp = savedPath.points.sumOf { it.y } / savedPath.points.size
            val centerDisplay = PlanPoint(cxDisp, cyDisp)
            val centerUser = geo.pointToUserSpace(centerDisplay)
            val stepX = geo.toDisplay(centerUser[0] + 100f, centerUser[1])
            val stepY = geo.toDisplay(centerUser[0], centerUser[1] + 100f)
            val cx = (fit.distance(centerDisplay, stepX).value.toDouble() / 12.0) / (100.0 * geo.userUnit)
            val cy = (fit.distance(centerDisplay, stepY).value.toDouble() / 12.0) / (100.0 * geo.userUnit)
            val validX = if (cx.isFinite() && cx > 0.0) cx else 1.0 / 864.0
            val validY = if (cy.isFinite() && cy > 0.0) cy else validX
            validX to validY
        } else {
            (1.0 / 864.0) to (1.0 / 864.0)
        }

        val (right, down) = geo.displayAxes()
        val up = floatArrayOf(-down[0], -down[1])
        val fontSize = 10f
        val captionWidth = PlanExports.measureHelveticaBoldPoints(safeCaption, fontSize)
        val anchorUser = if (savedPath.closed) {
            floatArrayOf(
                userPoints.sumOf { it[0].toDouble() }.toFloat() / userPoints.size,
                userPoints.sumOf { it[1].toDouble() }.toFloat() / userPoints.size,
            )
        } else {
            floatArrayOf(
                (userPoints[0][0] + userPoints[1][0]) / 2f + up[0] * 7f,
                (userPoints[0][1] + userPoints[1][1]) / 2f + up[1] * 7f,
            )
        }
        val captionStart = floatArrayOf(
            anchorUser[0] - right[0] * (captionWidth / 2f),
            anchorUser[1] - right[1] * (captionWidth / 2f),
        )
        val captionEnd = floatArrayOf(
            captionStart[0] + right[0] * captionWidth,
            captionStart[1] + right[1] * captionWidth,
        )
        val captionTopStart = floatArrayOf(captionStart[0] + up[0] * fontSize, captionStart[1] + up[1] * fontSize)
        val captionTopEnd = floatArrayOf(captionEnd[0] + up[0] * fontSize, captionEnd[1] + up[1] * fontSize)
        val rect = inflate(unionPoints(userPoints + listOf(captionStart, captionEnd, captionTopStart, captionTopEnd)), 8f)

        val (r, g, b) = longToRgbFloats(color)
        val d = if (savedPath.closed) {
            baseDictionary("Polygon", "Area Measurement", rect, now, newName()).apply {
                setName(name("IT"), "PolygonDimension")
                setColor(this, "IC", color)
            }
        } else {
            baseDictionary("PolyLine", LENGTH_MEASUREMENT_SUBJECT, rect, now, newName()).apply {
                setName(name("IT"), "PolyLineDimension")
            }
        }
        if (label.isNotBlank()) d.setString(name("Label"), label)
        setVertices(d, userPoints)
        setColor(d, "C", color)
        borderStyle(d, lineWidth)
        d.setString(name("Contents"), contents.replace("\n", "\r"))
        d.setString(name("DS"), dsStyle(color, align = "center"))
        d.setString(name("RC"), rcDocument(listOf(contents), r, g, b))
        d.setItem(name("Measure"), rectilinearMeasure(cxFtPerPt, cyFtPerPt))

        val local = userPoints.map { floatArrayOf(it[0] - rect[0], it[1] - rect[1]) }
        val extGStates = if (savedPath.closed) {
            mapOf("GSFill" to (0.15f to null), "GSOpaque" to (1.0f to null))
        } else {
            emptyMap()
        }
        attachAppearance(document, d, rect, withFont = safeCaption.isNotEmpty(), extGStates = extGStates) { canvas ->
            canvas.setStrokeColor(r, g, b)
            canvas.setFillColor(r, g, b)
            canvas.setLineWidth(lineWidth)
            canvas.setLineJoinRound()
            if (savedPath.closed) {
                canvas.save()
                canvas.setExtGState("GSFill")
                canvas.polygon(local, close = true, fill = true, stroke = false)
                canvas.restore()
                canvas.setExtGState("GSOpaque")
                canvas.polygon(local, close = true, fill = false, stroke = true)
            } else {
                canvas.polygon(local, close = false, fill = false, stroke = true)
            }
            if (safeCaption.isNotEmpty()) {
                canvas.text(
                    captionStart[0] - rect[0],
                    captionStart[1] - rect[1],
                    right,
                    up,
                    safeCaption,
                    fontSize,
                    r,
                    g,
                    b,
                )
            }
        }
        out += PDAnnotationUnknown(d)
    }

    /** Standard ISO 32000 rectilinear measurement dictionary, Bluebeam-flavored. */
    private fun rectilinearMeasure(cxFeetPerPoint: Double, cyFeetPerPoint: Double? = null): COSDictionary {
        fun numberFormat(u: String, c: Float, ss: String? = null, ps: String? = null, denominator: Int? = null): COSDictionary {
            val d = COSDictionary()
            d.setName(name("Type"), "NumberFormat")
            d.setString(name("U"), u)
            d.setFloat(name("C"), c)
            d.setName(name("F"), "F")
            if (denominator != null) {
                d.setInt(name("D"), denominator)
                d.setBoolean(name("FD"), true)
            }
            if (ss != null) d.setString(name("SS"), ss)
            if (ps != null) d.setString(name("PS"), ps)
            return d
        }
        val measure = COSDictionary()
        measure.setName(name("Type"), "Measure")
        measure.setName(name("Subtype"), "RL")
        measure.setString(name("R"), "Construction Calc calibration")
        measure.setFloat(name("TargetUnitConversion"), (1.0 / 864.0).toFloat())
        val cx = cxFeetPerPoint.toFloat()
        measure.setItem(name("X"), COSArray().also { it.add(numberFormat("'", cx, ss = "", denominator = 16)) })
        if (cyFeetPerPoint != null && cyFeetPerPoint > 0.0 && abs(cyFeetPerPoint - cxFeetPerPoint) / cxFeetPerPoint > 1e-4) {
            val cy = cyFeetPerPoint.toFloat()
            measure.setItem(name("Y"), COSArray().also { it.add(numberFormat("'", cy, ss = "", denominator = 16)) })
        }
        measure.setItem(name("D"), COSArray().also {
            it.add(numberFormat("'", 1f, ss = "-", ps = "", denominator = 16))
            it.add(numberFormat("\"", 12f, ss = "", ps = "", denominator = 16))
        })
        measure.setItem(name("A"), COSArray().also { it.add(numberFormat("sf", 1f, ss = "", denominator = 10000)) })
        measure.setItem(name("T"), COSArray().also { it.add(numberFormat("°", 1f, ps = "", ss = "", denominator = 10000)) })
        return measure
    }

    /** /VP dictionaries for page-wide calibration and calibrated zones on [pageIndex], idempotent via /CCManaged. */
    private fun writeCalibratedZones(
        page: PDPage,
        drawing: PlanDrawing,
        pageIndex: Int,
        geo: PageGeometry,
    ) {
        val pageFit = drawing.calibration.fit(pageIndex)
        val zones = drawing.zones.filter { it.page == pageIndex }
        val cosPage = page.cosObject
        val managedName = name(CC_MANAGED_KEY)
        val existing = cosPage.getCOSArray(name("VP"))
        val kept = mutableListOf<COSBase>()
        var hadManaged = false
        if (existing != null) {
            for (i in 0 until existing.size()) {
                val item = existing.get(i)
                val dict = asDict(item)
                if (dict?.getBoolean(managedName, false) == true) {
                    hadManaged = true
                } else {
                    kept += item
                }
            }
        }
        if (pageFit == null && zones.isEmpty()) {
            if (hadManaged) {
                if (kept.isEmpty()) {
                    cosPage.removeItem(name("VP"))
                } else {
                    val result = COSArray()
                    kept.forEach { result.add(it) }
                    cosPage.setItem(name("VP"), result)
                }
            }
            return
        }

        if (pageFit != null) {
            val centerDisplay = PlanPoint(geo.displayWidth / 2.0, geo.displayHeight / 2.0)
            val centerUser = geo.pointToUserSpace(centerDisplay)
            val cx = (pageFit.distance(centerDisplay, geo.toDisplay(centerUser[0] + 100f, centerUser[1])).value.toDouble() / 12.0) / (100.0 * geo.userUnit)
            val cy = (pageFit.distance(centerDisplay, geo.toDisplay(centerUser[0], centerUser[1] + 100f)).value.toDouble() / 12.0) / (100.0 * geo.userUnit)
            if (cx.isFinite() && cx > 0.0) {
                val bbox = floatArrayOf(geo.crop.lowerLeftX, geo.crop.lowerLeftY, geo.crop.upperRightX, geo.crop.upperRightY)
                val viewport = COSDictionary()
                viewport.setName(name("Type"), "Viewport")
                viewport.setItem(name("BBox"), floatArray(bbox))
                viewport.setString(name("Name"), "Page Scale")
                viewport.setBoolean(managedName, true)
                viewport.setItem(name("Measure"), rectilinearMeasure(cx, cy.takeIf { it.isFinite() && it > 0.0 }))
                kept += viewport
            }
        }

        for (zone in zones) {
            val fit = zone.fit() ?: continue
            val cxDisp = (zone.first.x + zone.second.x) / 2.0
            val cyDisp = (zone.first.y + zone.second.y) / 2.0
            val centerDisplay = PlanPoint(cxDisp, cyDisp)
            val centerUser = geo.pointToUserSpace(centerDisplay)
            val cx = (fit.distance(centerDisplay, geo.toDisplay(centerUser[0] + 100f, centerUser[1])).value.toDouble() / 12.0) / (100.0 * geo.userUnit)
            val cy = (fit.distance(centerDisplay, geo.toDisplay(centerUser[0], centerUser[1] + 100f)).value.toDouble() / 12.0) / (100.0 * geo.userUnit)
            if (!cx.isFinite() || cx <= 0.0) continue
            val zoneName = zone.name.take(200)
            val bbox = geo.rectToUserSpace(
                minOf(zone.first.x, zone.second.x).toFloat(),
                minOf(zone.first.y, zone.second.y).toFloat(),
                maxOf(zone.first.x, zone.second.x).toFloat(),
                maxOf(zone.first.y, zone.second.y).toFloat(),
            )
            // Remove any existing viewport with the same /Name and /BBox so repeated exports stay idempotent.
            kept.removeAll { item ->
                val dict = asDict(item) ?: return@removeAll false
                val n = dictString(dict, "Name")
                val b = dictFloatArray(dict, "BBox")
                n == zoneName && b != null && b.size >= 4 &&
                    (0..3).all { k -> abs(b[k] - bbox[k]) < 0.05f }
            }
            val viewport = COSDictionary()
            viewport.setName(name("Type"), "Viewport")
            viewport.setItem(name("BBox"), floatArray(bbox))
            viewport.setString(name("Name"), zoneName)
            viewport.setBoolean(managedName, true)
            val measure = rectilinearMeasure(cx, cy.takeIf { it.isFinite() && it > 0.0 })
            measure.setString(name("R"), zone.name.take(100))
            viewport.setItem(name("Measure"), measure)
            kept += viewport
        }
        val result = COSArray()
        kept.forEach { result.add(it) }
        cosPage.setItem(name("VP"), result)
    }

    private fun drawFilledArrow(canvas: PdfCanvas, tipX: Float, tipY: Float, dirX: Float, dirY: Float) {
        val size = 9f
        val baseX = tipX - dirX * size
        val baseY = tipY - dirY * size
        val nx = -dirY * size * 0.36f
        val ny = dirX * size * 0.36f
        canvas.polygon(
            listOf(
                floatArrayOf(tipX, tipY),
                floatArrayOf(baseX + nx, baseY + ny),
                floatArrayOf(baseX - nx, baseY - ny),
            ),
            close = true,
            fill = true,
            stroke = false,
        )
    }

    // --- Callouts ───────────────────────────────────────────────────────────

    private fun writeCallout(
        document: PDDocument,
        geo: PageGeometry,
        mark: PlanMark,
        now: String,
        newName: () -> String,
        out: MutableList<PDAnnotation>,
        replyTargets: MutableList<Pair<COSDictionary, PlanMarkStatus>>,
    ) {
        if (mark.points.size < 2) return
        val tipDisplay = mark.points[0]
        val boxDisplay = mark.points[1]
        val tip = geo.pointToUserSpace(tipDisplay)
        val lines = normalizeNewlines(mark.text).split('\n').filter { true }
        val fontSize = fontSizeOf(mark, default = 12f)
        val lineHeight = fontSize * 1.25f
        val pad = 4f
        val textWidth = lines.maxOfOrNull { PlanExports.measureHelveticaBoldPoints(pdfSafeText(it), fontSize) } ?: fontSize
        val boxW = textWidth + pad * 2
        val boxH = lines.size * lineHeight + pad * 2

        // The text box hangs off the anchor point, extending away from the arrow tip.
        val (right, down) = geo.displayAxes()
        val boxOrigin = geo.pointToUserSpace(boxDisplay)
        val boxCorners = listOf(
            boxOrigin,
            floatArrayOf(boxOrigin[0] + right[0] * boxW, boxOrigin[1] + right[1] * boxW),
            floatArrayOf(boxOrigin[0] + right[0] * boxW + down[0] * boxH, boxOrigin[1] + right[1] * boxW + down[1] * boxH),
            floatArrayOf(boxOrigin[0] + down[0] * boxH, boxOrigin[1] + down[1] * boxH),
        )
        val anchorEnd = cornerTowardTip(boxCorners, tip)
        val cl = floatArrayOf(tip[0], tip[1], anchorEnd[0], anchorEnd[1])
        val allPoints = listOf(tip) + boxCorners
        val rect = inflate(unionPoints(allPoints), 2f)

        val color = mark.color ?: DEFAULT_STROKE
        val (r, g, b) = longToRgbFloats(color)
        val fillColorLong = mark.fillColor
        val fill = fillColorLong?.let { longToRgbFloats(it) }
        val d = baseDictionary("FreeText", "Callout", rect, now, newName())
        d.setName(name("IT"), "FreeTextCallout")
        d.setItem(name("CL"), floatArray(cl))
        d.setName(name("LE"), "OpenArrow")
        d.setItem(name("RD"), floatArray(floatArrayOf(pad, pad, pad, pad)))
        d.setString(name("Contents"), normalizeNewlines(mark.text).replace("\n", "\r"))
        d.setString(name("DA"), "${fmtColor(r)} ${fmtColor(g)} ${fmtColor(b)} rg /Helv ${fmtNum(fontSize)} Tf")
        d.setString(name("DS"), dsStyle(color, align = "left", withMargin = true, fontSize = fontSize))
        d.setString(name("RC"), rcDocument(lines, r, g, b))
        setColor(d, "C", color)
        borderStyle(d, mark.width.toFloat().coerceIn(0.5f, 10f))

        val local = { p: FloatArray -> floatArrayOf(p[0] - rect[0], p[1] - rect[1]) }
        val localBox = boxCorners.map(local)
        val localTip = local(tip)
        val localAnchor = local(anchorEnd)
        val textRight = right
        val up = floatArrayOf(-down[0], -down[1])
        attachAppearance(document, d, rect, withFont = lines.any { it.isNotBlank() }) { canvas ->
            // Leader line + open arrow at the tip.
            canvas.setStrokeColor(r, g, b)
            canvas.setLineWidth(mark.width.toFloat().coerceIn(0.5f, 10f))
            canvas.line(localTip[0], localTip[1], localAnchor[0], localAnchor[1])
            drawOpenArrow(canvas, localTip[0], localTip[1], localAnchor[0], localAnchor[1])
            // Text box.
            if (fill != null) {
                canvas.setFillColor(fill[0], fill[1], fill[2])
            } else {
                canvas.setFillColor(1f, 1f, 1f)
            }
            canvas.polygon(localBox, close = true, fill = true, stroke = false)
            canvas.polygon(localBox, close = true, fill = false, stroke = true)
            var baseline = floatArrayOf(
                local(boxCorners[0])[0] + right[0] * pad + down[0] * (pad + fontSize * 0.9f),
                local(boxCorners[0])[1] + right[1] * pad + down[1] * (pad + fontSize * 0.9f),
            )
            val lineAdvance = floatArrayOf(down[0] * lineHeight, down[1] * lineHeight)
            lines.forEachIndexed { index, line ->
                if (line.isNotBlank()) {
                    canvas.text(baseline[0], baseline[1], textRight, up, pdfSafeText(line), fontSize, r, g, b)
                }
                if (index < lines.lastIndex) {
                    baseline = floatArrayOf(baseline[0] + lineAdvance[0], baseline[1] + lineAdvance[1])
                }
            }
        }
        out += PDAnnotationUnknown(d)
        if (mark.status != PlanMarkStatus.OPEN) {
            replyTargets += d to mark.status
        }
    }

    /** The corner of [box] nearest to [tip] (used as the end of the leader line). */
    private fun cornerTowardTip(box: List<FloatArray>, tip: FloatArray): FloatArray {
        var best = box[0]
        var bestDist = Float.MAX_VALUE
        for (corner in box) {
            val dx = corner[0] - tip[0]
            val dy = corner[1] - tip[1]
            val dist = dx * dx + dy * dy
            if (dist < bestDist) {
                bestDist = dist
                best = corner
            }
        }
        return best
    }

    private fun drawOpenArrow(canvas: PdfCanvas, tipX: Float, tipY: Float, fromX: Float, fromY: Float) {
        val dx = tipX - fromX
        val dy = tipY - fromY
        val len = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1e-3f)
        val ux = dx / len
        val uy = dy / len
        val size = minOf(10f, len * 0.4f).coerceAtLeast(4f)
        val spread = 0.42f
        fun rotate(ux: Float, uy: Float, angle: Float): FloatArray {
            val c = cos(angle)
            val s = sin(angle)
            return floatArrayOf(ux * c - uy * s, ux * s + uy * c)
        }
        // Wings fan backwards from the tip, straddling the reverse leader direction.
        val w1 = rotate(-ux, -uy, spread)
        val w2 = rotate(-ux, -uy, -spread)
        canvas.line(tipX, tipY, tipX + w1[0] * size, tipY + w1[1] * size)
        canvas.line(tipX, tipY, tipX + w2[0] * size, tipY + w2[1] * size)
    }

    // --- Clouds ─────────────────────────────────────────────────────────────

    private fun writeCloud(
        document: PDDocument,
        geo: PageGeometry,
        mark: PlanMark,
        isCallout: Boolean,
        now: String,
        newName: () -> String,
        out: MutableList<PDAnnotation>,
        replyTargets: MutableList<Pair<COSDictionary, PlanMarkStatus>>,
    ) {
        if (mark.points.size < 2) return
        val p0 = mark.points[0]
        val p1 = mark.points[1]
        val corners = listOf(
            geo.toUserSpace(minOf(p0.x, p1.x).toFloat(), minOf(p0.y, p1.y).toFloat()),
            geo.toUserSpace(maxOf(p0.x, p1.x).toFloat(), minOf(p0.y, p1.y).toFloat()),
            geo.toUserSpace(maxOf(p0.x, p1.x).toFloat(), maxOf(p0.y, p1.y).toFloat()),
            geo.toUserSpace(minOf(p0.x, p1.x).toFloat(), maxOf(p0.y, p1.y).toFloat()),
        )
        val rect = unionPoints(corners).let { inflate(it, 4f) }
        val color = mark.color ?: DEFAULT_COUNT_COLOR
        val (r, g, b) = longToRgbFloats(color)
        val fillColorLong = mark.fillColor
        val fill = fillColorLong?.let { longToRgbFloats(it) }
        val subject = if (isCallout) "Cloud+" else "Cloud"
        val d = baseDictionary("Polygon", subject, rect, now, newName())
        d.setName(name("IT"), "PolygonCloud")
        d.setItem(name("Vertices"), floatArray(corners.flatMap { listOf(it[0], it[1]) }))
        val be = COSDictionary()
        be.setName(name("S"), "C")
        be.setInt(name("I"), 2)
        d.setItem(name("BE"), be)
        setColor(d, "C", color)
        if (mark.fillColor != null) setColor(d, "IC", mark.fillColor)
        val content = normalizeNewlines(mark.text).trim()
        val fontSize = if (isCallout) fontSizeOf(mark, default = 11f) else 11f
        val lineWidth = if (isCallout) maxOf(1.6f, fontSize / 7.0f) else mark.width.toFloat().coerceIn(0.5f, 10f)
        if (isCallout || content.isNotEmpty()) {
            val lines = content.split('\n')
            d.setString(name("Contents"), content.replace("\n", "\r"))
            d.setString(name("DS"), dsStyle(color, align = "center", fontSize = fontSize))
            d.setString(name("RC"), rcDocument(lines, r, g, b))
            if (isCallout || content.isNotEmpty()) {
                d.setString(name("DA"), "${fmtColor(r)} ${fmtColor(g)} ${fmtColor(b)} rg /Helv ${fmtNum(fontSize)} Tf")
            }
        }
        borderStyle(d, lineWidth)
        val local = corners.map { floatArrayOf(it[0] - rect[0], it[1] - rect[1]) }
        val fillAlpha = when {
            fillColorLong == null -> 1f
            mark.fillOpacity > 0f -> mark.fillOpacity.coerceIn(0.05f, 1f)
            else -> ((fillColorLong ushr 24) and 0xFF).toFloat().div(255f).let { if (it in 0.05f..0.99f) it else 0.2f }
        }
        val extGStates = if (fill != null && fillAlpha < 0.999f) {
            mapOf("GSFill" to (fillAlpha to null), "GSOpaque" to (1f to null))
        } else {
            emptyMap()
        }
        attachAppearance(document, d, rect, withFont = content.isNotEmpty(), extGStates = extGStates) { canvas ->
            canvas.setStrokeColor(r, g, b)
            canvas.setLineWidth(lineWidth)
            canvas.setLineJoinRound()
            if (fill != null) canvas.setFillColor(fill[0], fill[1], fill[2]) else canvas.setFillColor(r, g, b)
            if (fill != null && fillAlpha < 0.999f) {
                canvas.save()
                canvas.setExtGState("GSFill")
                canvas.cloud(local, fill = true, stroke = false)
                canvas.restore()
                canvas.setExtGState("GSOpaque")
                canvas.cloud(local, fill = false, stroke = true)
            } else {
                canvas.cloud(local, fill = fill != null, stroke = true)
            }
            if (content.isNotEmpty()) {
                // Caption centered in the cloud.
                val lines = content.split('\n')
                val lineHeight = fontSize * 1.25f
                val (right, down) = geo.displayAxes()
                val up = floatArrayOf(-down[0], -down[1])
                val center = floatArrayOf(
                    (local[0][0] + local[1][0] + local[2][0] + local[3][0]) / 4f,
                    (local[0][1] + local[1][1] + local[2][1] + local[3][1]) / 4f,
                )
                val blockHeight = lines.size * lineHeight
                var along = blockHeight / 2f - fontSize * 0.75f
                for (line in lines) {
                    val width = PlanExports.measureHelveticaBoldPoints(pdfSafeText(line), fontSize)
                    val cx = center[0] + up[0] * along - right[0] * (width / 2f)
                    val cy = center[1] + up[1] * along - right[1] * (width / 2f)
                    canvas.text(cx, cy, right, up, pdfSafeText(line), fontSize, r, g, b)
                    along -= lineHeight
                }
            }
        }
        out += PDAnnotationUnknown(d)
        if (mark.status != PlanMarkStatus.OPEN) {
            replyTargets += d to mark.status
        }
    }

    // --- Rectangles ─────────────────────────────────────────────────────────

    private fun writeRectangle(
        document: PDDocument,
        geo: PageGeometry,
        mark: PlanMark,
        now: String,
        newName: () -> String,
        out: MutableList<PDAnnotation>,
        replyTargets: MutableList<Pair<COSDictionary, PlanMarkStatus>>,
    ) {
        if (mark.points.size < 2) return
        val a = mark.points[0]
        val b = mark.points[1]
        val rect = annotRectFromDisplayBox(
            geo,
            minOf(a.x, b.x).toFloat(), minOf(a.y, b.y).toFloat(),
            maxOf(a.x, b.x).toFloat(), maxOf(a.y, b.y).toFloat(),
        )
        val color = mark.color ?: DEFAULT_STROKE
        val (r, g, b2) = longToRgbFloats(color)
        val fillColorLong = mark.fillColor
        val fill = fillColorLong?.let { longToRgbFloats(it) }
        val d = baseDictionary("Square", "Rectangle", rect, now, newName())
        d.setItem(name("RD"), floatArray(floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f)))
        setColor(d, "C", color)
        if (mark.fillColor != null) setColor(d, "IC", mark.fillColor)
        if (mark.text.isNotBlank()) {
            d.setString(name("Contents"), mark.text.replace("\n", "\r"))
            d.setString(name("DS"), dsStyle(color, align = "left", withMargin = true))
            d.setString(name("RC"), rcDocument(normalizeNewlines(mark.text).split('\n'), r, g, b2))
        }
        borderStyle(d, mark.width.toFloat().coerceIn(0.5f, 10f))
        val local = floatArrayOf(0f, 0f, rect[2] - rect[0], rect[3] - rect[1])
        attachAppearance(document, d, rect, withFont = false) { canvas ->
            canvas.setLineWidth(mark.width.toFloat().coerceIn(0.5f, 10f))
            canvas.setStrokeColor(r, g, b2)
            if (fill != null) canvas.setFillColor(fill[0], fill[1], fill[2]) else canvas.setFillColor(r, g, b2)
            canvas.rect(local[0], local[1], local[2], local[3], fill = fill != null)
        }
        out += PDAnnotationUnknown(d)
        if (mark.status != PlanMarkStatus.OPEN) {
            replyTargets += d to mark.status
        }
    }

    // --- Text boxes ─────────────────────────────────────────────────────────

    private fun writeTextBox(
        document: PDDocument,
        geo: PageGeometry,
        mark: PlanMark,
        now: String,
        newName: () -> String,
        out: MutableList<PDAnnotation>,
        replyTargets: MutableList<Pair<COSDictionary, PlanMarkStatus>>,
    ) {
        val anchorDisplay = mark.points.firstOrNull() ?: return
        val text = normalizeNewlines(mark.text).trim('\n')
        if (text.isBlank()) return
        val lines = text.split('\n')
        val fontSize = fontSizeOf(mark, default = 12f)
        val lineHeight = fontSize * 1.25f
        val pad = 4f
        val textWidth = lines.maxOf { PlanExports.measureHelveticaBoldPoints(pdfSafeText(it), fontSize) }
        val boxW = textWidth + pad * 2
        val boxH = lines.size * lineHeight + pad * 2
        val (right, down) = geo.displayAxes()
        val up = floatArrayOf(-down[0], -down[1])
        val origin = geo.pointToUserSpace(anchorDisplay)
        val corners = listOf(
            origin,
            floatArrayOf(origin[0] + right[0] * boxW, origin[1] + right[1] * boxW),
            floatArrayOf(origin[0] + right[0] * boxW + down[0] * boxH, origin[1] + right[1] * boxW + down[1] * boxH),
            floatArrayOf(origin[0] + down[0] * boxH, origin[1] + down[1] * boxH),
        )
        val rect = unionPoints(corners)
        val color = mark.color ?: DEFAULT_STROKE
        val (r, g, b) = longToRgbFloats(color)
        val fillColorLong = mark.fillColor
        val fill = fillColorLong?.let { longToRgbFloats(it) }
        val d = baseDictionary("FreeText", "Text Box", rect, now, newName())
        d.setString(name("Contents"), text.replace("\n", "\r"))
        d.setString(name("DA"), "${fmtColor(r)} ${fmtColor(g)} ${fmtColor(b)} rg /Helv ${fmtNum(fontSize)} Tf")
        d.setString(name("DS"), dsStyle(color, align = "left", withMargin = true, fontSize = fontSize))
        d.setString(name("RC"), rcDocument(lines, r, g, b))
        setColor(d, "C", color)
        borderStyle(d, mark.width.toFloat().coerceIn(0.5f, 10f))
        val localCorners = corners.map { floatArrayOf(it[0] - rect[0], it[1] - rect[1]) }
        attachAppearance(document, d, rect, withFont = true) { canvas ->
            canvas.setLineWidth(mark.width.toFloat().coerceIn(0.5f, 10f))
            canvas.setStrokeColor(r, g, b)
            if (fill != null) canvas.setFillColor(fill[0], fill[1], fill[2]) else canvas.setFillColor(1f, 1f, 1f)
            canvas.polygon(localCorners, close = true, fill = true, stroke = true)
            var lineStart = floatArrayOf(
                localCorners[0][0] + right[0] * pad + down[0] * (pad + fontSize * 0.9f),
                localCorners[0][1] + right[1] * pad + down[1] * (pad + fontSize * 0.9f),
            )
            for (line in lines) {
                if (line.isNotBlank()) {
                    canvas.text(lineStart[0], lineStart[1], right, up, pdfSafeText(line), fontSize, r, g, b)
                }
                lineStart = floatArrayOf(lineStart[0] + down[0] * lineHeight, lineStart[1] + down[1] * lineHeight)
            }
        }
        out += PDAnnotationUnknown(d)
        if (mark.status != PlanMarkStatus.OPEN) {
            replyTargets += d to mark.status
        }
    }

    private fun fontSizeOf(mark: PlanMark, default: Float): Float =
        if (mark.width >= 6.0) mark.width.toFloat() else default

    // --- Embedded image stamps (/Square + /IT /SquareImage + /Image) ────────

    private fun writePhoto(
        document: PDDocument,
        geo: PageGeometry,
        mark: PlanMark,
        now: String,
        newName: () -> String,
        out: MutableList<PDAnnotation>,
        replyTargets: MutableList<Pair<COSDictionary, PlanMarkStatus>>,
        loadPhoto: ((String) -> ByteArray?)?,
    ) {
        val sha = mark.photoSha256 ?: return
        val bytes = loadPhoto?.invoke(sha) ?: return
        val image = createPdfImage(document, bytes) ?: return
        val imgW = image.width.coerceAtLeast(1)
        val imgH = image.height.coerceAtLeast(1)
        val center = mark.points.firstOrNull() ?: return
        // Show a 2-inch thumbnail (aspect preserved) so other PDF apps render the photo itself.
        val scale = 144f / maxOf(imgW, imgH).toFloat()
        val dispW = (imgW * scale).coerceAtLeast(12f)
        val dispH = (imgH * scale).coerceAtLeast(12f)
        val left = center.x.toFloat() - dispW / 2f
        val top = center.y.toFloat() - dispH / 2f
        val rightEdge = left + dispW
        val bottom = top + dispH
        val corners = listOf(
            geo.toUserSpace(left, top),
            geo.toUserSpace(rightEdge, top),
            geo.toUserSpace(rightEdge, bottom),
            geo.toUserSpace(left, bottom),
        )
        val rect = unionPoints(corners)
        val rectW = (rect[2] - rect[0]).coerceAtLeast(1f)
        val rectH = (rect[3] - rect[1]).coerceAtLeast(1f)
        val color = mark.color ?: DEFAULT_COUNT_COLOR
        val (r, g, b) = longToRgbFloats(color)
        val d = baseDictionary("Square", "Image", rect, now, newName())
        d.setName(name("IT"), "SquareImage")
        setColor(d, "C", color)
        borderStyle(d, 0f)
        d.setItem(name("RD"), floatArray(floatArrayOf(0f, 0f, 0f, 0f)))
        d.setItem(name("Image"), image)
        val caption = normalizeNewlines(mark.text).trim()
        if (caption.isNotEmpty()) {
            d.setString(name("Contents"), caption.replace("\n", "\r"))
            d.setString(name("DS"), dsStyle(color, align = "left", withMargin = true))
            d.setString(name("RC"), rcDocument(caption.split('\n'), r, g, b))
            d.setString(name("DA"), "${fmtColor(r)} ${fmtColor(g)} ${fmtColor(b)} rg /Helv 12 Tf")
        }

        val (displayRight, displayDown) = geo.displayAxes()
        val displayUp = floatArrayOf(-displayDown[0], -displayDown[1])
        val origin = geo.toUserSpace(left, bottom)
        val localX = origin[0] - rect[0]
        val localY = origin[1] - rect[1]
        val a = displayRight[0] * dispW
        val bb = displayRight[1] * dispW
        val c = displayUp[0] * dispH
        val dd = displayUp[1] * dispH
        val content = "q ${fmtNum(a)} ${fmtNum(bb)} ${fmtNum(c)} ${fmtNum(dd)} ${fmtNum(localX)} ${fmtNum(localY)} cm /Image Do Q\n"
        val stream = PDStream(document)
        stream.createOutputStream().use { it.write(content.toByteArray(Charsets.US_ASCII)) }
        val form = PDFormXObject(stream)
        form.bBox = PDRectangle(0f, 0f, rectW, rectH)
        val resources = PDResources()
        val xObjects = COSDictionary()
        xObjects.setItem(name("Image"), image)
        resources.cosObject.setItem(COSName.XOBJECT, xObjects)
        val procSet = COSArray()
        procSet.add(name("PDF"))
        if (caption.isNotEmpty()) procSet.add(name("Text"))
        procSet.add(name("ImageC"))
        procSet.add(name("ImageB"))
        resources.cosObject.setItem(name("ProcSet"), procSet)
        if (caption.isNotEmpty()) {
            val font = COSDictionary().apply {
                setName(name("Type"), "Font")
                setName(name("Subtype"), "Type1")
                setName(name("BaseFont"), "Helvetica-Bold")
                setName(name("Encoding"), "WinAnsiEncoding")
            }
            val fonts = COSDictionary()
            fonts.setItem(name("Helv"), font)
            resources.cosObject.setItem(COSName.FONT, fonts)
        }
        form.resources = resources
        d.setItem(name("AP"), COSDictionary().apply { setItem(COSName.N, form) })
        out += PDAnnotationUnknown(d)
        if (mark.status != PlanMarkStatus.OPEN) replyTargets += d to mark.status
    }

    /** Builds a PDF image XObject from stored JPEG or PNG bytes without Android bitmap APIs. */
    private fun createPdfImage(document: PDDocument, bytes: ByteArray): PDImageXObject? {
        if (bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            val jpeg = jpegImageInfo(bytes) ?: return null
            val colorSpace = when (jpeg.components) {
                1 -> PDDeviceGray.INSTANCE
                3 -> PDDeviceRGB.INSTANCE
                else -> return null
            }
            return try {
                PDImageXObject(
                    document,
                    ByteArrayInputStream(bytes),
                    COSName.DCT_DECODE,
                    jpeg.width,
                    jpeg.height,
                    8,
                    colorSpace,
                )
            } catch (_: Exception) {
                null
            }
        }
        val png = decodePng(bytes) ?: return null
        return try {
            val colorSpace = if (png.gray) PDDeviceGray.INSTANCE else PDDeviceRGB.INSTANCE
            val image = PDImageXObject(
                document,
                ByteArrayInputStream(deflateBytes(png.pixels)),
                COSName.FLATE_DECODE,
                png.width,
                png.height,
                8,
                colorSpace,
            )
            if (png.alpha != null) {
                val mask = PDImageXObject(
                    document,
                    ByteArrayInputStream(deflateBytes(png.alpha)),
                    COSName.FLATE_DECODE,
                    png.width,
                    png.height,
                    8,
                    PDDeviceGray.INSTANCE,
                )
                image.cosObject.setItem(name("SMask"), mask)
            }
            image
        } catch (_: Exception) {
            null
        }
    }

    // --- Detail links (/Link GoTo action) ─────────────────────────────────

    private fun writeDetailLink(
        document: PDDocument,
        geo: PageGeometry,
        pageIndex: Int,
        drawing: PlanDrawing,
        mark: PlanMark,
        now: String,
        newName: () -> String,
        out: MutableList<PDAnnotation>,
        replyTargets: MutableList<Pair<COSDictionary, PlanMarkStatus>>,
        detailDestinations: MutableList<Pair<String, COSArray>>,
    ) {
        val targetDrawingId = mark.targetDrawingId
        if (targetDrawingId != null && targetDrawingId != drawing.id) return
        val targetPage = mark.targetPage ?: pageIndex
        if (targetPage !in 0 until document.numberOfPages) return
        val center = mark.points.firstOrNull() ?: return
        val half = maxOf(9f, minOf(mark.width.toFloat().coerceAtLeast(18f), 48f) * 0.5f)
        val rect = annotRectFromDisplayBox(
            geo,
            center.x.toFloat() - half, center.y.toFloat() - half,
            center.x.toFloat() + half, center.y.toFloat() + half,
        )
        val destPageRef = indirectReference(document, document.getPage(targetPage).cosObject) ?: return
        val dest = COSArray()
        dest.add(destPageRef)
        dest.add(COSName.getPDFName("Fit"))
        val action = COSDictionary().apply {
            setName(name("Type"), "Action")
            setName(name("S"), "GoTo")
            setItem(name("D"), dest)
        }
        val d = baseDictionary("Link", mark.text.ifBlank { "Detail link" }, rect, now, newName())
        d.setItem(name("Border"), floatArray(floatArrayOf(0f, 0f, 0f)))
        setColor(d, "C", mark.color ?: DEFAULT_STROKE)
        d.setItem(name("A"), action)
        val label = normalizeNewlines(mark.text).trim()
        if (label.isNotEmpty()) d.setString(name("Contents"), label.replace("\n", "\r"))
        detailDestinations += detailDestinationName(targetPage, detailDestinations) to dest
        out += PDAnnotationUnknown(d)
        if (mark.status != PlanMarkStatus.OPEN) replyTargets += d to mark.status
    }

    /** Unique, readable name for a detail destination ("Detail to page 3", then "(2)" ...). */
    private fun detailDestinationName(targetPage: Int, used: List<Pair<String, COSArray>>): String {
        val base = "Detail to page ${targetPage + 1}"
        var candidate = base
        var suffix = 1
        while (used.any { it.first == candidate }) {
            suffix += 1
            candidate = "$base ($suffix)"
        }
        return candidate
    }


    private fun pdfSafeText(text: String): String = buildString(text.length) {
        for (ch in text) {
            when {
                ch == '\n' || ch == '\r' || ch == '\t' -> append(' ')
                ch.code in 32..126 -> append(ch)
                ch.code in 160..255 -> append(ch)
                else -> append('?')
            }
        }
    }

    // --- State replies (review / marked status) ─────────────────────────────

    private const val DEFAULT_STROKE = 0xFF1A1A1AL

    /**
     * Emits the hidden `/Text` state-change annotation ISO 32000 requires for review state.
     * VERIFIED → `Marked` model/`Marked`; RESOLVED → `Review` model/`Cancelled`;
     * IN_PROGRESS → `Review` model/`InProgress`. OPEN produces nothing.
     */
    private fun stateReply(
        geo: PageGeometry,
        target: COSDictionary,
        status: PlanMarkStatus,
        now: String,
        newName: () -> String,
    ): COSDictionary? {
        val (model, state, contents) = when (status) {
            PlanMarkStatus.VERIFIED -> Triple("Marked", "Marked", "Marked set by Construction Calc")
            PlanMarkStatus.RESOLVED -> Triple("Review", "Cancelled", "Cancelled set by Construction Calc")
            PlanMarkStatus.IN_PROGRESS -> Triple("Review", "InProgress", "In progress set by Construction Calc")
            PlanMarkStatus.OPEN -> return null
        }
        val targetRect = dictFloatArray(target, "Rect")
        val rect = if (targetRect != null && targetRect.size >= 4) {
            floatArrayOf(targetRect[0], targetRect[1], targetRect[0] + 18f, targetRect[1] + 18f)
        } else {
            floatArrayOf(0f, 0f, 18f, 18f)
        }
        val d = baseDictionary("Text", "Note", rect, now, newName(), flags = 30) // Hidden | Print | NoZoom | NoRotate
        d.setName(name("Name"), "Note")
        d.setItem(name("IRT"), target)
        d.setString(name("StateModel"), model)
        d.setString(name("State"), state)
        d.setString(name("Contents"), contents)
        d.setItem(name("C"), floatArray(floatArrayOf(1f, 1f, 0f)))
        return d
    }
}

// ───────────────────────────────────────────────────────────────────────────
// Content-stream builder for appearance streams
// ───────────────────────────────────────────────────────────────────────────

internal class PdfCanvas {
    private val sb = StringBuilder()

    private fun num(v: Float): String = fmtNum(v)

    fun save() {
        sb.append("q\n")
    }

    fun restore() {
        sb.append("Q\n")
    }

    fun setExtGState(name: String) {
        sb.append("/$name gs\n")
    }

    fun setDash(onOff: FloatArray?) {
        if (onOff == null || onOff.isEmpty()) {
            sb.append("[] 0 d\n")
        } else {
            sb.append("[${onOff.joinToString(" ") { num(it) }}] 0 d\n")
        }
    }

    fun setStrokeColor(r: Float, g: Float, b: Float) {
        sb.append("${fmtColor(r)} ${fmtColor(g)} ${fmtColor(b)} RG\n")
    }

    fun setFillColor(r: Float, g: Float, b: Float) {
        sb.append("${fmtColor(r)} ${fmtColor(g)} ${fmtColor(b)} rg\n")
    }

    fun setLineWidth(width: Float) = sb.append("${num(width)} w\n").let { }
    fun setLineJoinRound() = sb.append("1 j\n1 J\n").let { }

    fun line(x0: Float, y0: Float, x1: Float, y1: Float) {
        sb.append("${num(x0)} ${num(y0)} m ${num(x1)} ${num(y1)} l S\n")
    }

    fun circle(cx: Float, cy: Float, r: Float, fill: Boolean) {
        val k = 0.5522848f * r
        sb.append("${num(cx + r)} ${num(cy)} m\n")
        sb.append("${num(cx + r)} ${num(cy + k)} ${num(cx + k)} ${num(cy + r)} ${num(cx)} ${num(cy + r)} c\n")
        sb.append("${num(cx - k)} ${num(cy + r)} ${num(cx - r)} ${num(cy + k)} ${num(cx - r)} ${num(cy)} c\n")
        sb.append("${num(cx - r)} ${num(cy - k)} ${num(cx - k)} ${num(cy - r)} ${num(cx)} ${num(cy - r)} c\n")
        sb.append("${num(cx + k)} ${num(cy - r)} ${num(cx + r)} ${num(cy - k)} ${num(cx + r)} ${num(cy)} c\n")
        sb.append("h\n")
        sb.append(if (fill) "f\n" else "S\n")
    }

    fun rect(x: Float, y: Float, width: Float, height: Float, fill: Boolean) {
        sb.append("${num(x)} ${num(y)} ${num(width)} ${num(height)} re\n")
        sb.append(if (fill) "B\n" else "S\n")
    }

    fun polygon(points: List<FloatArray>, close: Boolean, fill: Boolean, stroke: Boolean) {
        if (points.isEmpty()) return
        sb.append("${num(points[0][0])} ${num(points[0][1])} m\n")
        for (i in 1 until points.size) {
            sb.append("${num(points[i][0])} ${num(points[i][1])} l\n")
        }
        if (close) sb.append("h\n")
        when {
            fill && stroke -> sb.append("B\n")
            fill -> sb.append("f\n")
            else -> sb.append("S\n")
        }
    }

    /** A revision-cloud scalloped rectangle: arc-like bumps on every edge. */
    fun cloud(box: List<FloatArray>, fill: Boolean, stroke: Boolean = true) {
        if (box.size != 4) return
        // Walk the four corners in order, adding a bump every ~12 points along each edge.
        sb.append("${num(box[0][0])} ${num(box[0][1])} m\n")
        for (edge in 0 until 4) {
            val a = box[edge]
            val b = box[(edge + 1) % 4]
            val dx = b[0] - a[0]
            val dy = b[1] - a[1]
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (len <= 0f) continue
            val segments = (len / 14f).toInt().coerceIn(2, 40)
            val segLen = len / segments
            val lift = segLen * 0.42f
            val nx = -dy / len
            val ny = dx / len
            // Outward normal: choose the sign that points away from the box centre.
            val cx = (box[0][0] + box[2][0]) / 2f
            val cy = (box[0][1] + box[2][1]) / 2f
            val midX = (a[0] + b[0]) / 2f
            val midY = (a[1] + b[1]) / 2f
            val outward = if ((midX - cx) * nx + (midY - cy) * ny >= 0f) 1f else -1f
            val ux = dx / len
            val uy = dy / len
            for (i in 0 until segments) {
                val t0 = i.toFloat() / segments
                val t1 = (i + 1).toFloat() / segments
                val tm = (t0 + t1) / 2f
                val sx = a[0] + dx * t0
                val sy = a[1] + dy * t0
                val ex = a[0] + dx * t1
                val ey = a[1] + dy * t1
                val c1x = sx + ux * segLen * 0.25f + nx * outward * lift * 0.9f
                val c1y = sy + uy * segLen * 0.25f + ny * outward * lift * 0.9f
                val c2x = ex - ux * segLen * 0.25f + nx * outward * lift * 0.9f
                val c2y = ey - uy * segLen * 0.25f + ny * outward * lift * 0.9f
                sb.append("${num(c1x)} ${num(c1y)} ${num(c2x)} ${num(c2y)} ${num(ex)} ${num(ey)} c\n")
            }
        }
        sb.append("h\n")
        when {
            fill && stroke -> sb.append("B\n")
            fill -> sb.append("f\n")
            else -> sb.append("S\n")
        }
    }

    /** Draws text with a rotation matrix from glyph-x to [right] and glyph-y to [up]. */
    fun text(x: Float, y: Float, right: FloatArray, up: FloatArray, value: String, size: Float, r: Float, g: Float, b: Float) {
        val escaped = pdfEscapeLiteral(value)
        sb.append("BT\n")
        sb.append("/Helv ${fmtNum(size)} Tf\n")
        sb.append("${fmtColor(r)} ${fmtColor(g)} ${fmtColor(b)} rg\n")
        sb.append("${num(right[0])} ${num(right[1])} ${num(up[0])} ${num(up[1])} ${num(x)} ${num(y)} Tm\n")
        sb.append("($escaped) Tj\n")
        sb.append("ET\n")
    }

    fun toByteArray(): ByteArray = sb.toString().toByteArray(Charsets.US_ASCII)
}

private fun fmtNum(v: Float): String {
    var s = String.format(Locale.US, "%.3f", v)
    if (s.contains('.')) {
        s = s.trimEnd('0').trimEnd('.')
    }
    return if (s == "-0") "0" else s
}

private fun fmtColor(v: Float): String = fmtNum(v.coerceIn(0f, 1f))

private fun pdfEscapeLiteral(text: String): String = buildString(text.length) {
    for (ch in text) {
        when (ch) {
            '\\', '(', ')' -> append('\\').append(ch)
            else -> {
                val code = ch.code
                if (code in 32..126) append(ch) else append('?')
            }
        }
    }
}

private class JpegImageInfo(val width: Int, val height: Int, val components: Int)

/** Reads SOF dimensions so JPEGs can be embedded as DCTDecode without BitmapFactory. */
private fun jpegImageInfo(bytes: ByteArray): JpegImageInfo? {
    if (bytes.size < 4 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) return null
    var pos = 2
    while (pos + 3 < bytes.size) {
        while (pos < bytes.size && bytes[pos] != 0xFF.toByte()) pos++
        while (pos < bytes.size && bytes[pos] == 0xFF.toByte()) pos++
        if (pos >= bytes.size) break
        val marker = bytes[pos++].toInt() and 0xFF
        if (marker == 0xD9) break
        if (marker == 0x01 || marker in 0xD0..0xD7 || marker == 0x00) continue
        if (pos + 1 >= bytes.size) return null
        val length = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
        if (length < 2 || pos.toLong() + length > bytes.size) return null
        val isSof = (marker in 0xC0..0xC3 || marker in 0xC5..0xC7 ||
            marker in 0xC9..0xCB || marker in 0xCD..0xCF) && marker != 0xC8
        if (isSof) {
            if (length < 8) return null
            val precision = bytes[pos + 2].toInt() and 0xFF
            val height = ((bytes[pos + 3].toInt() and 0xFF) shl 8) or (bytes[pos + 4].toInt() and 0xFF)
            val width = ((bytes[pos + 5].toInt() and 0xFF) shl 8) or (bytes[pos + 6].toInt() and 0xFF)
            val components = bytes[pos + 7].toInt() and 0xFF
            if (precision != 8 || width <= 0 || height <= 0 || components <= 0) return null
            return JpegImageInfo(width, height, components)
        }
        pos += length
    }
    return null
}

private class DecodedPng(
    val width: Int,
    val height: Int,
    val gray: Boolean,
    val pixels: ByteArray,
    val alpha: ByteArray?,
)

/** Decodes non-interlaced 8-bit grayscale/RGB/RGBA PNGs (used for embedded PDF images). */
private fun decodePng(bytes: ByteArray): DecodedPng? {
    if (bytes.size < 8 ||
        bytes[0] != 0x89.toByte() || bytes[1] != 0x50.toByte() ||
        bytes[2] != 0x4E.toByte() || bytes[3] != 0x47.toByte() ||
        bytes[4] != 0x0D.toByte() || bytes[5] != 0x0A.toByte() ||
        bytes[6] != 0x1A.toByte() || bytes[7] != 0x0A.toByte()
    ) return null
    fun readInt(offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
    var pos = 8
    var width = 0
    var height = 0
    var bitDepth = 0
    var colorType = -1
    val idat = ByteArrayOutputStream()
    while (pos + 12 <= bytes.size) {
        val length = readInt(pos)
        if (length < 0 || pos.toLong() + 12L + length > bytes.size) return null
        val type = String(bytes, pos + 4, 4, Charsets.US_ASCII)
        val dataStart = pos + 8
        when (type) {
            "IHDR" -> {
                if (length < 13) return null
                width = readInt(dataStart)
                height = readInt(dataStart + 4)
                bitDepth = bytes[dataStart + 8].toInt() and 0xFF
                colorType = bytes[dataStart + 9].toInt() and 0xFF
                val compression = bytes[dataStart + 10].toInt() and 0xFF
                val filterMethod = bytes[dataStart + 11].toInt() and 0xFF
                val interlace = bytes[dataStart + 12].toInt() and 0xFF
                if (compression != 0 || filterMethod != 0 || interlace != 0) return null
            }
            "IDAT" -> idat.write(bytes, dataStart, length)
            "IEND" -> break
        }
        pos += 12 + length
    }
    if (width <= 0 || height <= 0 || bitDepth != 8) return null
    val channels = when (colorType) {
        0 -> 1
        2 -> 3
        4 -> 2
        6 -> 4
        else -> return null
    }
    val gray = colorType == 0 || colorType == 4
    if (width.toLong() * height.toLong() > 16_000_000L) return null
    val rowBytesLong = width.toLong() * channels
    val expectedLong = (rowBytesLong + 1L) * height
    if (rowBytesLong > Int.MAX_VALUE || expectedLong > 80_000_000L) return null
    val rowBytes = rowBytesLong.toInt()
    val filtered = ByteArray(expectedLong.toInt())
    var total = 0
    val inflated = runCatching {
        InflaterInputStream(ByteArrayInputStream(idat.toByteArray())).use { input ->
            while (total < filtered.size) {
                val read = input.read(filtered, total, filtered.size - total)
                if (read < 0) break
                total += read
            }
        }
    }.isSuccess
    if (!inflated || total != filtered.size) return null

    val raw = ByteArray(rowBytes * height)
    val previous = ByteArray(rowBytes)
    val current = ByteArray(rowBytes)
    for (y in 0 until height) {
        val rowStart = y * (rowBytes + 1)
        val filterType = filtered[rowStart].toInt() and 0xFF
        for (i in 0 until rowBytes) {
            val value = filtered[rowStart + 1 + i].toInt() and 0xFF
            val left = if (i >= channels) current[i - channels].toInt() and 0xFF else 0
            val up = previous[i].toInt() and 0xFF
            val upLeft = if (i >= channels) previous[i - channels].toInt() and 0xFF else 0
            val unfiltered = when (filterType) {
                0 -> value
                1 -> (value + left) and 0xFF
                2 -> (value + up) and 0xFF
                3 -> (value + ((left + up) ushr 1)) and 0xFF
                4 -> (value + paethPredictor(left, up, upLeft)) and 0xFF
                else -> return null
            }
            current[i] = unfiltered.toByte()
        }
        System.arraycopy(current, 0, raw, y * rowBytes, rowBytes)
        System.arraycopy(current, 0, previous, 0, rowBytes)
    }
    if (colorType == 0 || colorType == 2) return DecodedPng(width, height, gray, raw, null)
    val baseChannels = if (gray) 1 else 3
    val pixels = ByteArray(width * height * baseChannels)
    val alpha = ByteArray(width * height)
    val pixelCount = width * height
    var pixelDst = 0
    for (pixel in 0 until pixelCount) {
        val src = pixel * channels
        for (c in 0 until baseChannels) pixels[pixelDst++] = raw[src + c]
        alpha[pixel] = raw[src + baseChannels]
    }
    return DecodedPng(width, height, gray, pixels, alpha)
}

private fun paethPredictor(a: Int, b: Int, c: Int): Int {
    val p = a + b - c
    val pa = abs(p - a)
    val pb = abs(p - b)
    val pc = abs(p - c)
    return when {
        pa <= pb && pa <= pc -> a
        pb <= pc -> b
        else -> c
    }
}

private fun deflateBytes(data: ByteArray): ByteArray {
    val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
    try {
        deflater.setInput(data)
        deflater.finish()
        val out = ByteArrayOutputStream(data.size / 4 + 64)
        val buffer = ByteArray(16 * 1024)
        while (!deflater.finished()) {
            val count = deflater.deflate(buffer)
            if (count > 0) out.write(buffer, 0, count)
        }
        return out.toByteArray()
    } finally {
        deflater.end()
    }
}
