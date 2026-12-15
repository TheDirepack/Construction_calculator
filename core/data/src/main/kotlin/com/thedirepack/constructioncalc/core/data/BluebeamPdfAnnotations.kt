package com.thedirepack.constructioncalc.core.data

import com.thedirepack.constructioncalc.core.measure.Quantity
import com.thedirepack.constructioncalc.core.model.PlanCustomSymbol
import com.thedirepack.constructioncalc.core.model.PlanDrawing
import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.thedirepack.constructioncalc.core.model.PlanMarkStatus
import com.thedirepack.constructioncalc.core.model.PlanPoint
import com.thedirepack.constructioncalc.core.model.PlanReviewState
import com.thedirepack.constructioncalc.core.model.PlanSymbolPlacement
import com.thedirepack.constructioncalc.core.model.PlanSymbolSource
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.common.PDStream
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationUnknown
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Calendar
import java.util.IdentityHashMap
import java.util.Locale
import java.util.TimeZone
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
) {
    val isEmpty: Boolean get() = marks.isEmpty()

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

private val secureRandom = SecureRandom()
private val NM_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"

/** Random 16-letter uppercase annotation name, per Bluebeam practice. */
internal fun newAnnotationName(): String = buildString(16) { repeat(16) { append(NM_ALPHABET[secureRandom.nextInt(NM_ALPHABET.length)]) } }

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
    fun read(file: File, page: Int? = null): ImportedBluebeamResult {
        if (!file.isFile) throw IOException("The source PDF is missing.")
        val cache = file.parentFile ?: File(System.getProperty("java.io.tmpdir") ?: ".")
        PDDocument.load(file, PlanExports.pdfBoxMemory(cache, file.length())).use { document ->
            return read(document, page)
        }
    }

    internal fun read(document: PDDocument, targetPage: Int? = null): ImportedBluebeamResult {
        val pageCount = document.numberOfPages
        if (targetPage != null && targetPage !in 0 until pageCount) {
            throw IOException("Page ${targetPage + 1} is outside this PDF ($pageCount pages).")
        }
        val pages = if (targetPage != null) listOf(targetPage) else (0 until pageCount).toList()
        val acc = Accumulator()
        for (pageIndex in pages) {
            readPage(document, pageIndex, acc)
        }
        return acc.build()
    }

    private class Accumulator {
        val marks = mutableListOf<PlanMark>()
        val countGroups = mutableListOf<ImportedCountGroup>()
        val dimensions = mutableListOf<ImportedDimension>()
        val callouts = mutableListOf<PlanMark>()
        val clouds = mutableListOf<PlanMark>()
        val textBoxes = mutableListOf<PlanMark>()
        val rectangles = mutableListOf<PlanMark>()
        val customSymbols = linkedMapOf<String, PlanCustomSymbol>()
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
        )
    }

    private class PageContext(
        val pageIndex: Int,
        val geometry: PageGeometry,
        val dicts: List<COSDictionary>,
        val indexOf: IdentityHashMap<COSDictionary, Int>,
        val byNm: Map<String, Int>,
        val pageDictionary: COSDictionary,
        /** Latest state reply per (target annotation index, model). */
        val latestState: Map<Pair<Int, String>, StateReply>,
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

    private fun readPage(document: PDDocument, pageIndex: Int, acc: Accumulator) {
        val page = document.getPage(pageIndex)
        val geometry = PageGeometry.of(page)
        val annots = page.annotations
        val dicts = annots.map { it.cosObject }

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
            dicts = dicts,
            indexOf = indexOf,
            byNm = byNm,
            pageDictionary = page.cosObject,
            latestState = latestState,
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
                    "Line" -> readMeasureLine(ctx, acc, i)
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
                    "Text" -> readStickyNote(ctx, acc, i)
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
        val pdfLength = hypot((l[2] - l[0]).toDouble(), (l[3] - l[1]).toDouble())
        emitDimensionMeasure(
            ctx, acc, index,
            userPoints = userPoints,
            markPoints = userPoints,
            pdfLength = pdfLength,
        )
    }

    private fun readMeasurePolyline(ctx: PageContext, acc: Accumulator, index: Int) {
        val d = ctx.dicts[index]
        val vertices = verticesUserSpace(d)
        if (vertices.size < 2) {
            acc.warn("Page ${ctx.pageIndex + 1}: /PolyLineDimension annotation without at least two vertices.")
            return
        }
        var pdfLength = 0.0
        for (i in 1 until vertices.size) {
            pdfLength += hypot(
                (vertices[i][0] - vertices[i - 1][0]).toDouble(),
                (vertices[i][1] - vertices[i - 1][1]).toDouble(),
            )
        }
        emitDimensionMeasure(
            ctx, acc, index,
            userPoints = vertices,
            markPoints = listOf(vertices.first(), vertices.last()),
            pdfLength = pdfLength,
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
        pdfLength: Double,
    ) {
        val d = ctx.dicts[index]
        val measure = resolveMeasure(ctx, d, userPoints)
        val cx = measureX(measure, "X")
        val unit = measureUnit(measure)
        val userUnit = ctx.geometry.userUnit.toDouble()
        val measured = if (cx != null) pdfLength * userUnit * cx else null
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
            arrowStyle = com.thedirepack.constructioncalc.core.model.PlanArrowStyle.BOTH,
            status = status,
            statusUpdatedAtEpochMs = statusTime,
        )
        acc.marks += mark
        acc.dimensions += ImportedDimension(mark = mark, display = display, measured = measured, unit = unit, area = false)
        if (measured == null) {
            acc.warn("Page ${ctx.pageIndex + 1}: a calibrated measurement carried no usable /Measure scale.")
        }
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
        val mark = PlanMark(
            page = ctx.pageIndex,
            kind = PlanMarkKind.CLOUD,
            points = listOf(
                PlanPoint(bounds[0].toDouble(), bounds[1].toDouble()),
                PlanPoint(bounds[2].toDouble(), bounds[3].toDouble()),
            ),
            text = annotationText(d),
            color = cosColorToLong(dictFloatArray(d, "C")) ?: interior,
            fillColor = interior,
            fillOpacity = if (interior != null) 0.18f else 0f,
            status = status,
            statusUpdatedAtEpochMs = statusTime,
        )
        acc.marks += mark
        acc.clouds += mark
    }

    private fun readSquare(ctx: PageContext, acc: Accumulator, index: Int) {
        val d = ctx.dicts[index]
        if (ctx.intentOf(index) == "SquareImage") {
            acc.warn("Page ${ctx.pageIndex + 1}: skipped an embedded image stamp (/SquareImage).")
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

    fun annotate(document: PDDocument, drawing: PlanDrawing, formatLength: (Quantity) -> String) {
        val pageCount = document.numberOfPages
        val byPage = drawing.marks.groupBy { it.page }
        val outOfRange = byPage.keys.firstOrNull { it !in 0 until pageCount }
        if (outOfRange != null) throw IOException("A markup refers to a missing PDF page.")

        val now = formatPdfDate(System.currentTimeMillis())
        val usedNames = HashSet<String>()
        fun newName(): String {
            while (true) {
                val candidate = newAnnotationName()
                if (usedNames.add(candidate)) return candidate
            }
        }

        for ((pageIndex, pageMarks) in byPage) {
            val page = document.getPage(pageIndex)
            val geo = PageGeometry.of(page)
            val annots = mutableListOf<PDAnnotation>()
            val replyTargets = mutableListOf<Pair<COSDictionary, PlanMarkStatus>>()
            val ordered = pageMarks // keep markup order stable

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
                    PlanMarkKind.DIMENSION -> writeDimension(document, drawing, geo, pageIndex, mark, now, ::newName, annots, replyTargets, formatLength)
                    PlanMarkKind.CALLOUT -> writeCallout(document, geo, mark, now, ::newName, annots, replyTargets)
                    PlanMarkKind.CLOUD -> writeCloud(document, geo, mark, now, ::newName, annots, replyTargets)
                    PlanMarkKind.RECTANGLE -> writeRectangle(document, geo, mark, now, ::newName, annots, replyTargets)
                    PlanMarkKind.TEXT -> writeTextBox(document, geo, mark, now, ::newName, annots, replyTargets)
                    else -> Unit // Other kinds have no Bluebeam equivalent; skipped by design.
                }
            }

            for ((target, status) in replyTargets) {
                stateReply(geo, target, status, now, ::newName)?.let { annots += PDAnnotationUnknown(it) }
            }

            writeCalibratedZones(document, page, drawing, pageIndex, geo)

            if (annots.isNotEmpty()) {
                page.annotations = page.annotations + annots
            }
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

    private fun setVertices(dict: COSDictionary, points: List<FloatArray>) {
        dict.setItem(name("Vertices"), floatArray(points.flatMap { listOf(it[0], it[1]) }))
    }

    private fun borderStyle(dict: COSDictionary, width: Float) {
        val bs = COSDictionary()
        bs.setName(name("Type"), "Border")
        bs.setName(name("S"), "S")
        bs.setFloat(name("W"), width)
        dict.setItem(name("BS"), bs)
    }

    private fun attachAppearance(document: PDDocument, dict: COSDictionary, rect: FloatArray, withFont: Boolean, draw: (PdfCanvas) -> Unit) {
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
            }
            val fonts = COSDictionary()
            fonts.setItem(name("F1"), font)
            resources.cosObject.setItem(COSName.FONT, fonts)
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
        if (groupStatus == PlanMarkStatus.VERIFIED || groupStatus == PlanMarkStatus.RESOLVED) {
            replyTargets += dicts[0] to groupStatus
        }
        for (i in dicts.indices) {
            out += PDAnnotationUnknown(dicts[i])
        }
    }

    private fun rcDocument(lines: List<String>, r: Float, g: Float, b: Float): String {
        val colorHex = String.format(Locale.US, "#%02X%02X%02X", clampColorComponent(r), clampColorComponent(g), clampColorComponent(b))
        val body = lines.joinToString("") { "<p>${xmlEscape(it)}</p>" }
        return """<?xml version="1.0"?><body xmlns:xfa="http://www.xfa.org/schema/xfa-data/1.0/" """ +
            """xfa:contentType="text/html" xfa:APIVersion="BluebeamPDFRevu:3.10.18.79" xfa:spec="2.2.0" """ +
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
        d.setItem(name("Measure"), rectilinearMeasure(measureConstant))
        setColor(d, "C", color)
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
        if (mark.status == PlanMarkStatus.VERIFIED || mark.status == PlanMarkStatus.RESOLVED) {
            replyTargets += d to mark.status
        }
    }

    /** Standard ISO 32000 rectilinear measurement dictionary, Bluebeam-flavored. */
    private fun rectilinearMeasure(cFeetPerPoint: Double): COSDictionary {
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
        val c = cFeetPerPoint.toFloat()
        measure.setItem(name("X"), COSArray().also { it.add(numberFormat("'", c, ss = "", denominator = 16)) })
        measure.setItem(name("D"), COSArray().also {
            it.add(numberFormat("'", 1f, ss = "-", ps = "", denominator = 16))
            it.add(numberFormat("\"", 12f, ss = "", ps = "", denominator = 16))
        })
        measure.setItem(name("A"), COSArray().also { it.add(numberFormat("sf", 1f, ss = "", denominator = 10000)) })
        measure.setItem(name("T"), COSArray().also { it.add(numberFormat("°", 1f, ps = "", ss = "", denominator = 10000)) })
        return measure
    }

    /** /VP dictionaries for calibrated zones on [pageIndex]. */
    private fun writeCalibratedZones(
        document: PDDocument,
        page: PDPage,
        drawing: PlanDrawing,
        pageIndex: Int,
        geo: PageGeometry,
    ) {
        val zones = drawing.zones.filter { it.page == pageIndex }
        if (zones.isEmpty()) return
        val cosPage = page.cosObject
        val array = cosPage.getCOSArray(name("VP")) ?: COSArray()
        for (zone in zones) {
            val fit = zone.fit() ?: continue
            val cx = (zone.first.x + zone.second.x) / 2.0
            val cy = (zone.first.y + zone.second.y) / 2.0
            val inches = fit.distance(
                com.thedirepack.constructioncalc.core.model.PlanPoint(cx - 50.0, cy),
                com.thedirepack.constructioncalc.core.model.PlanPoint(cx + 50.0, cy),
            ).value.toDouble()
            val c = ((inches / 12.0) / (100.0 * geo.userUnit)).toFloat()
            if (!c.isFinite() || c <= 0f) continue
            val bbox = geo.rectToUserSpace(
                minOf(zone.first.x, zone.second.x).toFloat(),
                minOf(zone.first.y, zone.second.y).toFloat(),
                maxOf(zone.first.x, zone.second.x).toFloat(),
                maxOf(zone.first.y, zone.second.y).toFloat(),
            )
            val viewport = COSDictionary()
            viewport.setName(name("Type"), "Viewport")
            viewport.setItem(name("BBox"), floatArray(bbox))
            viewport.setString(name("Name"), zone.name.take(200))
            val measure = COSDictionary()
            measure.setName(name("Type"), "Measure")
            measure.setName(name("Subtype"), "RL")
            measure.setString(name("R"), zone.name.take(100))
            measure.setFloat(name("TargetUnitConversion"), (1.0 / 864.0).toFloat())
            measure.setItem(name("X"), COSArray().also {
                val x = COSDictionary()
                x.setName(name("Type"), "NumberFormat")
                x.setString(name("U"), "'")
                x.setFloat(name("C"), c)
                x.setName(name("F"), "F")
                x.setInt(name("D"), 16)
                x.setBoolean(name("FD"), true)
                it.add(x)
            })
            viewport.setItem(name("Measure"), measure)
            array.add(viewport)
        }
        cosPage.setItem(name("VP"), array)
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
        val fill = mark.fillColor?.let { longToRgbFloats(it) }
        val d = baseDictionary("FreeText", "Callout", rect, now, newName())
        d.setName(name("IT"), "FreeTextCallout")
        d.setItem(name("CL"), floatArray(cl))
        d.setName(name("LE"), "OpenArrow")
        d.setItem(name("RD"), floatArray(floatArrayOf(pad, pad, pad, pad)))
        d.setString(name("Contents"), normalizeNewlines(mark.text).replace("\n", "\r"))
        d.setString(name("DA"), "${fmtColor(r)} ${fmtColor(g)} ${fmtColor(b)} rg /Helv ${fmtNum(fontSize)} Tf")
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
        if (mark.status == PlanMarkStatus.VERIFIED || mark.status == PlanMarkStatus.RESOLVED) {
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
            val c = cos(angle).toFloat()
            val s = sin(angle).toFloat()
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
        val fill = mark.fillColor?.let { longToRgbFloats(it) }
        val d = baseDictionary("Polygon", "Cloud", rect, now, newName())
        d.setName(name("IT"), "PolygonCloud")
        d.setItem(name("Vertices"), floatArray(corners.flatMap { listOf(it[0], it[1]) }))
        val be = COSDictionary()
        be.setName(name("S"), "C")
        be.setInt(name("I"), 2)
        d.setItem(name("BE"), be)
        setColor(d, "C", color)
        if (mark.fillColor != null) setColor(d, "IC", mark.fillColor)
        val content = mark.text.trim()
        if (content.isNotEmpty()) {
            d.setString(name("Contents"), content.replace("\n", "\r"))
        }
        borderStyle(d, mark.width.toFloat().coerceIn(0.5f, 10f))
        val lineWidth = mark.width.toFloat().coerceIn(0.5f, 10f)
        val local = corners.map { floatArrayOf(it[0] - rect[0], it[1] - rect[1]) }
        attachAppearance(document, d, rect, withFont = content.isNotEmpty()) { canvas ->
            canvas.setStrokeColor(r, g, b)
            canvas.setLineWidth(lineWidth)
            canvas.setLineJoinRound()
            if (fill != null) canvas.setFillColor(fill[0], fill[1], fill[2]) else canvas.setFillColor(r, g, b)
            canvas.cloud(local, fill = fill != null)
            if (content.isNotEmpty()) {
                // Caption centered in the cloud.
                val lines = content.split('\n')
                val fontSize = 11f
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
        if (mark.status == PlanMarkStatus.VERIFIED || mark.status == PlanMarkStatus.RESOLVED) {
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
        val fill = mark.fillColor?.let { longToRgbFloats(it) }
        val d = baseDictionary("Square", "Rectangle", rect, now, newName())
        d.setItem(name("RD"), floatArray(floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f)))
        setColor(d, "C", color)
        if (mark.fillColor != null) setColor(d, "IC", mark.fillColor)
        if (mark.text.isNotBlank()) d.setString(name("Contents"), mark.text.replace("\n", "\r"))
        borderStyle(d, mark.width.toFloat().coerceIn(0.5f, 10f))
        val local = floatArrayOf(0f, 0f, rect[2] - rect[0], rect[3] - rect[1])
        attachAppearance(document, d, rect, withFont = false) { canvas ->
            canvas.setLineWidth(mark.width.toFloat().coerceIn(0.5f, 10f))
            canvas.setStrokeColor(r, g, b2)
            if (fill != null) canvas.setFillColor(fill[0], fill[1], fill[2]) else canvas.setFillColor(r, g, b2)
            canvas.rect(local[0], local[1], local[2], local[3], fill = fill != null)
        }
        out += PDAnnotationUnknown(d)
        if (mark.status == PlanMarkStatus.VERIFIED || mark.status == PlanMarkStatus.RESOLVED) {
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
        val fill = mark.fillColor?.let { longToRgbFloats(it) }
        val d = baseDictionary("FreeText", "Text Box", rect, now, newName())
        d.setString(name("Contents"), text.replace("\n", "\r"))
        d.setString(name("DA"), "${fmtColor(r)} ${fmtColor(g)} ${fmtColor(b)} rg /Helv ${fmtNum(fontSize)} Tf")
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
        if (mark.status == PlanMarkStatus.VERIFIED || mark.status == PlanMarkStatus.RESOLVED) {
            replyTargets += d to mark.status
        }
    }

    private fun fontSizeOf(mark: PlanMark, default: Float): Float =
        if (mark.width >= 6.0) mark.width.toFloat() else default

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
     * VERIFIED → `Marked` model/`Marked`; RESOLVED → `Review` model/`Completed`. OPEN and
     * IN_PROGRESS produce nothing.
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
            PlanMarkStatus.RESOLVED -> Triple("Review", "Completed", "Completed set by Construction Calc")
            else -> return null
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
    fun cloud(box: List<FloatArray>, fill: Boolean) {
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
                val mx = a[0] + dx * tm
                val my = a[1] + dy * tm
                val c1x = sx + ux * segLen * 0.25f + nx * outward * lift * 0.9f
                val c1y = sy + uy * segLen * 0.25f + ny * outward * lift * 0.9f
                val c2x = ex - ux * segLen * 0.25f + nx * outward * lift * 0.9f
                val c2y = ey - uy * segLen * 0.25f + ny * outward * lift * 0.9f
                sb.append("${num(c1x)} ${num(c1y)} ${num(c2x)} ${num(c2y)} ${num(ex)} ${num(ey)} c\n")
            }
        }
        sb.append("h\n")
        sb.append(if (fill) "B\n" else "S\n")
    }

    /** Draws text with a rotation matrix from glyph-x to [right] and glyph-y to [up]. */
    fun text(x: Float, y: Float, right: FloatArray, up: FloatArray, value: String, size: Float, r: Float, g: Float, b: Float) {
        val escaped = pdfEscapeLiteral(value)
        sb.append("BT\n")
        sb.append("/F1 ${fmtNum(size)} Tf\n")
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
