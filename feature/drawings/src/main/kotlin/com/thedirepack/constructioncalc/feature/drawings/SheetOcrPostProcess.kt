package com.thedirepack.constructioncalc.feature.drawings

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private val invisibleChars = Regex("[\u200B\u200C\u200D\uFEFF\u00AD]")
private val ocrWhitespace = Regex("[\\s\\p{Zs}\\u2028\\u2029]+")
private val singleQuoteVariants = Regex("[\u2018\u2019\u2032\u0060\u00B4]")
private val doubleQuoteVariants = Regex("[\u201C\u201D\u2033]")
private val dashVariants = Regex("[\u2010\u2011\u2012\u2013\u2014\u2212]")
private val doubleApostropheAfterDigit = Regex("""(\d)''""")

private val vulgarFractions = mapOf(
    '\u00BD' to "1/2",
    '\u00BC' to "1/4",
    '\u00BE' to "3/4",
    '\u215B' to "1/8",
    '\u215C' to "3/8",
    '\u215D' to "5/8",
    '\u215E' to "7/8",
    '\u2153' to "1/3",
    '\u2154' to "2/3",
    '\u2159' to "1/6",
    '\u215A' to "5/6",
)

// Dimension normalization patterns (only match unmistakable imperial dimension contexts).
private val digitOFeet = Regex("""(\d)[Oo]'(?=\s*-|\s*\d|\s|$)""")
private val zeroOFeet = Regex("""(?<![A-Za-z0-9])[Oo]'(?=\s*-?\s*[\dOo]+")""")
private val feetZeroOInches = Regex("""(\d+'\s*-?\s*)[Oo]""" + "\"")
private val feetDigitOInches = Regex("""(\d+'\s*-?\s*\d)[Oo]""" + "\"")
private val spacedFractionInches = Regex("""(\d+)\s*/\s*(\d+)\s*""" + "\"")
private val spacedMixedFractionInches = Regex("""(\d+)\s*-\s*(\d+/\d+)""" + "\"")
private val spacedFeetDashInches = Regex("""(\d+)\s*'\s*-\s*(\d+(?:[\s-]\d+/\d+)?)\s*""" + "\"")
private val spacedFeetSpaceInches = Regex("""(\d+)\s*'\s+(\d+(?:[\s-]\d+/\d+)?)\s*""" + "\"")
private val spacedStandaloneInches = Regex("""(\d+)\s+""" + "\"")
private val spacedStandaloneFeet = Regex("""(\d+)\s+'(?=$|\s|[,;.)\]])""")
private val scaleExpression = Regex("""(\d+(?:/\d+)?")\s*=\s*(\d+'-\d+")""")
private val searchMixedFractionHyphen = Regex("""(\d)-(\d+/\d+)""")

// De-hyphenation patterns.
private val trailingHyphenWord = Regex("""^(.*?(?:^|\s))([A-Za-z]{3,})-$""")
private val leadingContinuationWord = Regex("""^([A-Za-z]{2,})([\s,.;:!?)\]]*.*)$""")

// Title-block sheet number & boilerplate patterns.
private val labeledSheetNumber = Regex(
    """(?:SHEET|DWG|DRAWING)\s*(?:NO\.?|NUMBER|#)\s*[:.]?\s*([A-Z]{1,3}[- .]?\d{1,3}(?:[.-]\d{1,2})?[A-Z]?)""",
    RegexOption.IGNORE_CASE,
)
private val standaloneSheetNumber = Regex("""^[A-Z]{1,3}[- .]?\d{1,3}(?:[.-]\d{1,2})?[A-Z]?$""")
private val nonSheetPrefix = Regex("""^(?:REV|NO|FIG|TYP|DET|SEC|REF|RM|CIR|CKT|QTY)\b""", RegexOption.IGNORE_CASE)
private val titleBlockBoilerplate = Regex(
    """^(?:DRAWN\s*BY|CHECKED\s*BY|APPROVED\s*BY|ISSUE\s*DATE|DATE|SCALE|PROJECT\s*(?:NO\.?|NUMBER)|JOB\s*NO\.?|REV(?:ISION)?|SHEET\s*(?:NO\.?|NUMBER|TITLE)?|DWG\s*NO\.?|CAD\s*FILE|FILE\s*NAME|CLIENT|OWNER|ARCHITECT|ENGINEER)\b.*""",
    RegexOption.IGNORE_CASE,
)
private val dateOrTimeLine = Regex("""^\d{1,4}[./-]\d{1,2}[./-]\d{1,4}(?:\s+\d{1,2}:\d{2}(?::\d{2})?(?:\s*[AP]M)?)?$""", RegexOption.IGNORE_CASE)
private val numericOrScaleOnly = Regex("""^[\d\s.,/'"=:()#-]+$""")

/**
 * Normalizes OCR text for display and storage: collapses Unicode whitespace, standardizes
 * quotes/primes/dashes/vulgar fractions, and cleans up imperial dimension spacing.
 */
internal fun normalizeOcrText(raw: String): String {
    if (raw.isEmpty()) return ""
    var text = invisibleChars.replace(raw, "")
    text = singleQuoteVariants.replace(text, "'")
    text = doubleQuoteVariants.replace(text, "\"")
    text = dashVariants.replace(text, "-")
    text = replaceVulgarFractions(text)
    text = ocrWhitespace.replace(text, " ").trim()
    if (text.isEmpty()) return ""
    text = doubleApostropheAfterDigit.replace(text, "$1\"")
    text = normalizeOcrDimensions(text)
    return text
}

private fun replaceVulgarFractions(text: String): String {
    var hasFraction = false
    for (ch in text) {
        if (ch in vulgarFractions) {
            hasFraction = true
            break
        }
    }
    if (!hasFraction) return text
    return buildString(text.length + 8) {
        for (i in text.indices) {
            val ch = text[i]
            val replacement = vulgarFractions[ch]
            if (replacement != null) {
                if (i > 0 && text[i - 1].isDigit()) append('-')
                append(replacement)
            } else {
                append(ch)
            }
        }
    }
}

/**
 * Normalizes imperial construction dimensions and scale expressions without altering regular
 * prose or panel/circuit identifiers.
 */
internal fun normalizeOcrDimensions(text: String): String {
    var out = text
    out = digitOFeet.replace(out) { "${it.groupValues[1]}0'" }
    out = zeroOFeet.replace(out, "0'")
    out = feetZeroOInches.replace(out) { "${it.groupValues[1]}0\"" }
    out = feetDigitOInches.replace(out) { "${it.groupValues[1]}0\"" }
    out = spacedFractionInches.replace(out, "$1/$2\"")
    out = spacedMixedFractionInches.replace(out, "$1-$2\"")
    out = spacedFeetDashInches.replace(out, "$1'-$2\"")
    out = spacedFeetSpaceInches.replace(out, "$1'-$2\"")
    out = spacedStandaloneInches.replace(out, "$1\"")
    out = spacedStandaloneFeet.replace(out, "$1'")
    out = scaleExpression.replace(out, "$1 = $2")
    return out
}

/**
 * Canonical compact form used for OCR search matching. Normalizes quotes, primes, dashes,
 * fractions, and dimensions, treats `1-1/2"` and `1 1/2"` equivalently, and strips spaces.
 */
internal fun normalizeForOcrSearch(text: String): String {
    val norm = normalizeOcrText(text)
    if (norm.isEmpty()) return ""
    return searchMixedFractionHyphen.replace(norm, "$1 $2").replace(" ", "")
}

/**
 * Runs the full OCR post-processing pipeline: text normalization, duplicate removal, same-row
 * fragment merging, column-aware reading-order reconstruction, and cross-line de-hyphenation.
 */
internal fun postProcessOcrLines(rawLines: List<OcrLine>): List<OcrLine> {
    if (rawLines.isEmpty()) return emptyList()
    val normalized = rawLines.mapNotNull { line ->
        val clean = normalizeOcrText(line.text)
        if (clean.isEmpty() || line.right <= line.left || line.bottom <= line.top) {
            null
        } else {
            line.copy(text = clean)
        }
    }
    if (normalized.isEmpty()) return emptyList()
    val deduped = deduplicateOcrLines(normalized)
    val merged = mergeSameRowOcrLines(deduped)
    val ordered = orderOcrLines(merged)
    return dehyphenateOcrLines(ordered)
}

/**
 * Removes duplicate or heavily overlapping boxes that carry identical or redundant text.
 */
internal fun deduplicateOcrLines(lines: List<OcrLine>): List<OcrLine> {
    if (lines.size <= 1) return lines
    val kept = mutableListOf<OcrLine>()
    // Prefer longer text / larger boxes first so redundant fragments are dropped.
    val sorted = lines.sortedWith(
        compareByDescending<OcrLine> { normalizeForOcrSearch(it.text).length }
            .thenByDescending { boxArea(it) },
    )
    for (candidate in sorted) {
        val candSearch = normalizeForOcrSearch(candidate.text)
        val candArea = boxArea(candidate)
        val duplicate = kept.any { existing ->
            val inter = intersectionArea(candidate, existing)
            if (inter <= 0.0) return@any false
            val existArea = boxArea(existing)
            val union = candArea + existArea - inter
            val iou = if (union > 0.0) inter / union else 0.0
            val containment = if (candArea > 0.0) inter / candArea else 0.0
            if (iou < 0.65 && containment < 0.80) return@any false
            val existSearch = normalizeForOcrSearch(existing.text)
            existSearch.equals(candSearch, ignoreCase = true) ||
                (containment >= 0.80 && existSearch.contains(candSearch, ignoreCase = true))
        }
        if (!duplicate) kept += candidate
    }
    return kept
}

/**
 * Merges adjacent horizontal fragments that belong to the same visual line (for example `12'` +
 * `-6"` or `PANEL` + `LP-1A`), while respecting column gutters and distant floor-plan callouts.
 */
internal fun mergeSameRowOcrLines(lines: List<OcrLine>): List<OcrLine> {
    if (lines.size <= 1) return lines
    val sorted = lines.sortedWith(compareBy<OcrLine>({ it.top }, { it.left }))
    val rows = mutableListOf<MutableList<OcrLine>>()
    for (line in sorted) {
        val targetRow = rows.firstOrNull { row ->
            val anchor = row.first()
            isSameVisualRow(anchor, line)
        }
        if (targetRow != null) {
            targetRow += line
        } else {
            rows += mutableListOf(line)
        }
    }

    val result = mutableListOf<OcrLine>()
    for (row in rows) {
        row.sortBy { it.left }
        var current = row[0]
        for (i in 1 until row.size) {
            val next = row[i]
            if (shouldMergeRowFragments(current, next)) {
                val joined = joinRowFragmentText(current, next)
                current = OcrLine(
                    text = normalizeOcrText(joined),
                    left = min(current.left, next.left),
                    top = min(current.top, next.top),
                    right = max(current.right, next.right),
                    bottom = max(current.bottom, next.bottom),
                )
            } else {
                result += current
                current = next
            }
        }
        result += current
    }
    return result
}

private fun isSameVisualRow(a: OcrLine, b: OcrLine): Boolean {
    val hA = a.bottom - a.top
    val hB = b.bottom - b.top
    val minH = min(hA, hB)
    val maxH = max(hA, hB)
    if (minH <= 0.0 || minH / maxH < 0.5) return false
    val overlap = min(a.bottom, b.bottom) - max(a.top, b.top)
    return overlap >= 0.55 * minH
}

private fun shouldMergeRowFragments(left: OcrLine, right: OcrLine): Boolean {
    if (!isSameVisualRow(left, right)) return false
    val avgH = ((left.bottom - left.top) + (right.bottom - right.top)) * 0.5
    val gap = right.left - left.right
    if (gap < -0.4 * avgH) return false
    val charWLeft = (left.right - left.left) / max(1, left.text.length)
    val charWRight = (right.right - right.left) / max(1, right.text.length)
    val maxCharW = max(charWLeft, charWRight)
    val maxGap = min(0.95 * avgH, max(1.4 * maxCharW, 0.55 * avgH))
    return gap <= maxGap
}

private fun joinRowFragmentText(left: OcrLine, right: OcrLine): String {
    val l = left.text
    val r = right.text
    if (l.isEmpty()) return r
    if (r.isEmpty()) return l
    val avgCharW = (((left.right - left.left) / max(1, l.length)) +
        ((right.right - right.left) / max(1, r.length))) * 0.5
    val gap = right.left - left.right
    val tightJoin = when {
        l.endsWith("'") && (r.startsWith("-") || r.first().isDigit()) -> true
        l.endsWith("-") && (r.first().isDigit() || r.startsWith("'") || r.startsWith("\"")) -> true
        l.endsWith("/") || r.startsWith("/") -> true
        gap <= 0.15 * avgCharW && r.first() in setOf('"', '\'', ',', '.', ':', ';', ')', ']') -> true
        else -> false
    }
    return if (tightJoin) "$l$r" else "$l $r"
}

/**
 * Reconstructs natural reading order using recursive XY-cut layout partitioning so multi-column
 * notes, two-column panel schedules, headers, and title blocks read in column order instead of
 * interleaved across gutters.
 */
internal fun orderOcrLines(lines: List<OcrLine>): List<OcrLine> {
    if (lines.size <= 1) return lines
    val medianH = medianHeight(lines)
    return xyCutOrder(lines, medianH, depth = 0)
}

private fun xyCutOrder(lines: List<OcrLine>, medianH: Double, depth: Int): List<OcrLine> {
    if (lines.size <= 1 || depth >= 32) return sortLeafLines(lines, medianH)

    // 1. Try horizontal gutter cut (top-to-bottom bands) when a clean gap separates sections.
    val ySplit = findHorizontalCut(lines, minGap = 1.6 * medianH)
    if (ySplit != null) {
        val (topGroup, bottomGroup) = ySplit
        return xyCutOrder(topGroup, medianH, depth + 1) + xyCutOrder(bottomGroup, medianH, depth + 1)
    }

    // 2. Try vertical gutter cut (left-to-right columns) when a clean column gutter exists.
    val regionLeft = lines.minOf { it.left }
    val regionRight = lines.maxOf { it.right }
    val regionWidth = regionRight - regionLeft
    val xSplit = findVerticalCut(lines, minGap = max(2.0 * medianH, 0.025 * regionWidth))
    if (xSplit != null) {
        val (leftGroup, rightGroup) = xSplit
        return xyCutOrder(leftGroup, medianH, depth + 1) + xyCutOrder(rightGroup, medianH, depth + 1)
    }

    // 3. Leaf block: sort top-to-bottom, bucketing visually aligned rows left-to-right.
    return sortLeafLines(lines, medianH)
}

private fun findHorizontalCut(lines: List<OcrLine>, minGap: Double): Pair<List<OcrLine>, List<OcrLine>>? {
    val byTop = lines.sortedBy { it.top }
    var runningBottom = byTop[0].bottom
    var bestGap = minGap
    var bestIndex = -1
    for (i in 1 until byTop.size) {
        val gap = byTop[i].top - runningBottom
        if (gap >= bestGap) {
            bestGap = gap
            bestIndex = i
        }
        if (byTop[i].bottom > runningBottom) runningBottom = byTop[i].bottom
    }
    if (bestIndex < 0) return null
    return byTop.subList(0, bestIndex) to byTop.subList(bestIndex, byTop.size)
}

private fun findVerticalCut(lines: List<OcrLine>, minGap: Double): Pair<List<OcrLine>, List<OcrLine>>? {
    if (lines.size < 4) return null
    val byLeft = lines.sortedBy { it.left }
    var runningRight = byLeft[0].right
    var bestGap = minGap
    var bestIndex = -1
    for (i in 1 until byLeft.size) {
        val gap = byLeft[i].left - runningRight
        val leftCount = i
        val rightCount = byLeft.size - i
        if (gap >= bestGap && leftCount >= 2 && rightCount >= 2) {
            bestGap = gap
            bestIndex = i
        }
        if (byLeft[i].right > runningRight) runningRight = byLeft[i].right
    }
    if (bestIndex < 0) return null
    return byLeft.subList(0, bestIndex) to byLeft.subList(bestIndex, byLeft.size)
}

private fun sortLeafLines(lines: List<OcrLine>, medianH: Double): List<OcrLine> {
    if (lines.size <= 1) return lines
    val byCenterY = lines.sortedBy { (it.top + it.bottom) * 0.5 }
    val tolerance = max(1.0, 0.45 * medianH)
    val rows = mutableListOf<MutableList<OcrLine>>()
    for (line in byCenterY) {
        val centerY = (line.top + line.bottom) * 0.5
        val lastRow = rows.lastOrNull()
        if (lastRow != null) {
            val anchorY = (lastRow[0].top + lastRow[0].bottom) * 0.5
            if (abs(centerY - anchorY) <= tolerance) {
                lastRow += line
                continue
            }
        }
        rows += mutableListOf(line)
    }
    val out = ArrayList<OcrLine>(lines.size)
    for (row in rows) {
        row.sortBy { it.left }
        out.addAll(row)
    }
    return out
}

/**
 * Merges hyphenated word breaks across consecutive lines in reading order (for example
 * `RECEPTA-` + `CLES` -> `RECEPTACLES`), while preserving hyphenated identifiers such as
 * `L4A-16`, `LP-1A`, and `12'-6"`.
 */
internal fun dehyphenateOcrLines(orderedLines: List<OcrLine>): List<OcrLine> {
    if (orderedLines.size <= 1) return orderedLines
    val out = mutableListOf<OcrLine>()
    var i = 0
    while (i < orderedLines.size) {
        var current = orderedLines[i]
        while (i + 1 < orderedLines.size) {
            val next = orderedLines[i + 1]
            if (!areConsecutiveColumnLines(current, next)) break
            val headMatch = trailingHyphenWord.matchEntire(current.text) ?: break
            val tailMatch = leadingContinuationWord.matchEntire(next.text) ?: break

            val prefix = headMatch.groupValues[1]
            val brokenStart = headMatch.groupValues[2]
            val continuation = tailMatch.groupValues[1]
            val remainder = tailMatch.groupValues[2].trimStart()

            val mergedWord = brokenStart + continuation
            val newCurrentText = normalizeOcrText(prefix + mergedWord)
            if (remainder.isEmpty()) {
                current = OcrLine(
                    text = newCurrentText,
                    left = min(current.left, next.left),
                    top = min(current.top, next.top),
                    right = max(current.right, next.right),
                    bottom = max(current.bottom, next.bottom),
                )
                i++
            } else {
                current = current.copy(text = newCurrentText)
                out += current
                val consumedFraction = continuation.length.toDouble() / max(1, next.text.length)
                val nextSpan = next.right - next.left
                val trimmedLeft = (next.left + nextSpan * consumedFraction).coerceAtMost(next.right - 1e-3)
                current = next.copy(
                    text = normalizeOcrText(remainder),
                    left = trimmedLeft,
                )
                i++
            }
        }
        out += current
        i++
    }
    return out
}

internal fun areConsecutiveColumnLines(first: OcrLine, second: OcrLine): Boolean {
    val h1 = first.bottom - first.top
    val h2 = second.bottom - second.top
    if (h1 <= 0.0 || h2 <= 0.0) return false
    val minH = min(h1, h2)
    val maxH = max(h1, h2)
    if (minH / maxH < 0.55) return false
    val verticalGap = second.top - first.bottom
    if (verticalGap < -0.25 * maxH || verticalGap > 2.0 * maxH) return false
    val leftDelta = abs(second.left - first.left)
    val horizontalOverlap = min(first.right, second.right) - max(first.left, second.left)
    return leftDelta <= 2.5 * maxH || horizontalOverlap > 0.0
}

/**
 * Formats an [OcrPage] into readable multi-line text with blank lines inserted between distinct
 * sections/columns.
 */
internal fun formatOcrPageText(page: OcrPage): String {
    if (page.lines.isEmpty()) return ""
    val sb = StringBuilder()
    for (i in page.lines.indices) {
        val line = page.lines[i]
        if (i > 0) {
            val prev = page.lines[i - 1]
            val avgH = ((prev.bottom - prev.top) + (line.bottom - line.top)) * 0.5
            val vGap = line.top - prev.bottom
            val sameBlock = areConsecutiveColumnLines(prev, line) && vGap <= 1.2 * avgH
            sb.append(if (sameBlock) "\n" else "\n\n")
        }
        sb.append(line.text)
    }
    return sb.toString()
}

/**
 * Extracts a [SheetLabel] (sheet number and title) from OCR lines, prioritizing the bottom-right
 * title block when page dimensions are available.
 */
internal fun extractOcrTitleBlockLabel(
    page: OcrPage,
    pageWidth: Double = page.widthPoints,
    pageHeight: Double = page.heightPoints,
): SheetLabel? {
    if (page.lines.isEmpty()) return null
    val candidates = if (pageWidth > 0.0 && pageHeight > 0.0) {
        listOf(
            page.lines.filter {
                val cx = (it.left + it.right) * 0.5
                val cy = (it.top + it.bottom) * 0.5
                cx >= pageWidth * 0.68 && cy >= pageHeight * 0.65
            },
            page.lines.filter { (it.left + it.right) * 0.5 >= pageWidth * 0.78 },
            page.lines.filter { (it.top + it.bottom) * 0.5 >= pageHeight * 0.80 },
        )
    } else {
        listOf(page.lines)
    }

    for (region in candidates) {
        if (region.isEmpty()) continue
        extractTitleBlockFromRegion(region)?.let { return it }
    }
    return null
}

private fun extractTitleBlockFromRegion(region: List<OcrLine>): SheetLabel? {
    val ordered = orderOcrLines(region)
    val texts = ordered.map { normalizeOcrText(it.text) }.filter { it.isNotEmpty() }
    if (texts.isEmpty()) return null

    // 1. Prefer explicitly labeled sheet numbers ("SHEET NO: E1.01", "SHEET NUMBER: EP101").
    var numberIndex = -1
    var extractedNumber: String? = null
    for (i in texts.indices.reversed()) {
        val m = labeledSheetNumber.find(texts[i])
        if (m != null) {
            val candidate = m.groupValues[1].uppercase().replace(" ", "")
            if (!nonSheetPrefix.containsMatchIn(candidate)) {
                numberIndex = i
                extractedNumber = candidate
                break
            }
        }
    }

    // 2. Fall back to the last standalone sheet number in the title block.
    if (extractedNumber == null) {
        for (i in texts.indices.reversed()) {
            val t = texts[i].uppercase()
            if (standaloneSheetNumber.matches(t) && !nonSheetPrefix.containsMatchIn(t)) {
                numberIndex = i
                extractedNumber = t.replace(" ", "")
                break
            }
        }
    }
    val sheetNo = extractedNumber ?: return null

    val above = texts.take(numberIndex)
    val titleStart = above.indexOfLast {
        it.startsWith("SHEET TITLE", ignoreCase = true) || it.startsWith("DRAWING TITLE", ignoreCase = true)
    }
    val rawTitleLines = if (titleStart >= 0) {
        val afterColon = above[titleStart].substringAfter(':', "").trim()
        buildList {
            if (afterColon.isNotEmpty()) add(afterColon)
            addAll(above.drop(titleStart + 1))
        }
    } else {
        above.takeLast(6)
    }

    val title = rawTitleLines
        .takeWhile {
            !it.startsWith("SHEET NUMBER", ignoreCase = true) &&
                !it.startsWith("SHEET NO", ignoreCase = true) &&
                !it.startsWith("DWG NO", ignoreCase = true)
        }
        .filter { line ->
            line.count(Char::isLetter) >= 3 &&
                ':' !in line &&
                !titleBlockBoilerplate.matches(line) &&
                !dateOrTimeLine.matches(line) &&
                !numericOrScaleOnly.matches(line) &&
                !standaloneSheetNumber.matches(line.uppercase())
        }
        .takeLast(3)
        .joinToString(" ")
        .take(120)

    return SheetLabel(sheetNo.take(80), title)
}

private fun boxArea(line: OcrLine): Double =
    max(0.0, line.right - line.left) * max(0.0, line.bottom - line.top)

private fun intersectionArea(a: OcrLine, b: OcrLine): Double {
    val w = min(a.right, b.right) - max(a.left, b.left)
    val h = min(a.bottom, b.bottom) - max(a.top, b.top)
    return if (w > 0.0 && h > 0.0) w * h else 0.0
}

private fun medianHeight(lines: List<OcrLine>): Double {
    val heights = lines.map { max(1.0, it.bottom - it.top) }.sorted()
    val mid = heights.size / 2
    return if (heights.size % 2 == 1) heights[mid] else (heights[mid - 1] + heights[mid]) * 0.5
}
