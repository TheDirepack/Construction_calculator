package com.thedirepack.constructioncalc.feature.panels.domain

import com.thedirepack.constructioncalc.core.model.Circuit
import com.thedirepack.constructioncalc.core.model.CircuitKind
import com.thedirepack.constructioncalc.core.model.Panel
import com.thedirepack.constructioncalc.core.model.PanelSystem
import com.thedirepack.constructioncalc.core.model.design.PanelLayout
import com.thedirepack.constructioncalc.core.ocr.OcrImageResult
import com.thedirepack.constructioncalc.core.ocr.OcrTextLine
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** One parsed circuit row proposed by panel-schedule OCR for user review. */
data class ParsedPanelCircuit(
    val slot: Int,
    val poles: Int = 1,
    val breakerAmps: Int? = 20,
    val description: String = "",
    val kind: CircuitKind = CircuitKind.LOAD,
    /** True when the slot was inferred by row-spacing interpolation or ditto expansion. */
    val inferred: Boolean = false,
)

/** Structured panel schedule extracted from OCR lines of a panelboard directory photo or scan. */
data class ParsedPanelSchedule(
    val suggestedName: String = "",
    val location: String = "",
    val system: PanelSystem? = null,
    val spaces: Int = 42,
    val busAmps: Int? = null,
    val mainAmps: Int? = null,
    val fedFromNote: String = "",
    val circuits: List<ParsedPanelCircuit> = emptyList(),
    val unassignedLines: List<String> = emptyList(),
) {
    /** Builds a valid [Panel] from this parsed schedule (with non-overlapping circuits). */
    fun toPanel(
        name: String = suggestedName.ifBlank { "Scanned Panel" },
        system: PanelSystem = this.system ?: PanelSystem.WYE_208_120,
        spaces: Int = this.spaces,
        busAmps: Int? = this.busAmps ?: 225,
        mainAmps: Int? = this.mainAmps,
        location: String = this.location,
        selectedCircuits: List<ParsedPanelCircuit> = this.circuits,
    ): Panel {
        val validSpaces = Panel.snapSpacesToBus(spaces.coerceIn(8, 84), system.phases)
        val note = if (fedFromNote.isNotBlank()) "Fed from: $fedFromNote" else ""
        var panel = Panel(
            name = name.trim().ifBlank { "Scanned Panel" },
            location = location.trim(),
            system = system,
            spaces = validSpaces,
            busAmps = busAmps?.takeIf { it > 0 },
            mainAmps = mainAmps?.takeIf { it > 0 },
            note = note,
        )
        panel = applyCircuitsToPanel(panel, selectedCircuits)
        return panel
    }

    /** Merges [selectedCircuits] into an existing [panel], skipping slots that are already occupied. */
    fun mergeInto(panel: Panel, selectedCircuits: List<ParsedPanelCircuit> = this.circuits): Panel =
        applyCircuitsToPanel(panel, selectedCircuits)

    private fun applyCircuitsToPanel(base: Panel, entries: List<ParsedPanelCircuit>): Panel {
        var panel = base
        val maxPoles = if (panel.system.phases >= 3) 3 else 2
        val added = panel.circuits.toMutableList()
        for (entry in entries.sortedBy { it.slot }) {
            if (entry.slot !in 1..panel.spaces) continue
            val desiredPoles = entry.poles.coerceIn(1, maxPoles)
            // Fall back to 1-pole if a multi-pole span doesn't fit cleanly.
            val fittedPoles = when {
                PanelLayout.canPlace(panel, entry.slot, desiredPoles) -> desiredPoles
                PanelLayout.canPlace(panel, entry.slot, 1) -> 1
                else -> continue
            }
            val amps = if (entry.kind == CircuitKind.SPACE) null else entry.breakerAmps?.takeIf { it > 0 }
            val circuit = Circuit(
                slot = entry.slot,
                poles = fittedPoles,
                breakerAmps = amps,
                description = entry.description.trim().take(120),
                kind = entry.kind,
                neutral = fittedPoles == 1 && entry.kind == CircuitKind.LOAD,
            )
            added += circuit
            panel = panel.copy(circuits = added.sortedBy { it.slot })
        }
        return panel
    }
}

private val standardBreakerAmps = setOf(
    15, 20, 25, 30, 35, 40, 45, 50, 60, 70, 80, 90, 100, 110, 125, 150, 175, 200, 225, 250, 300, 350, 400,
)
private val standardBusAmps = setOf(
    60, 100, 125, 150, 200, 225, 250, 400, 600, 800, 1000, 1200,
)

private val panelWhitespace = Regex("""[\s\p{Z}]+""")
private val quoteVariants = Regex("[\u2018\u2019\u2032\u201C\u201D\u2033\u3003]")
private val dashVariants = Regex("[\u2010\u2011\u2012\u2013\u2014\u2212]")

private val boilerplatePattern = Regex(
    """^(?:WARNING|ADVERTENCIA|AVERTISSEMENT|DANGER|PELIGRO|CIRCUIT\s+DIRECTORY|LISTE\s+DES\s+CIRCUITS|PANELBOARD\s*/|LOAD\s*/\s*CHARGE|MADE\s+IN\s+U\.?S\.?A|NEMA\s+NUMBERING|IF\s+BREAKER\s+TRIPS|HANDLE\s+IN\s+MID|MANETTE\s+EN\s+POSITION|SQUARE\s*D|SIEMENS|EATON|GENERAL\s+ELECTRIC|UL\s+LISTED|ELECTRIC\s+CABINET|CAT\.?\s*NO\.?|SALES\s+ORDER|ITEM\s+NUMBER|PROD\.?\s*ORDER|GROUND\s+WHEN\s+REQUIRED|BONDING\s+JUMPER|TO\s+RESTORE\s+SERVICE|DESCRIPTION|CIR\.?$|CKT\.?$|AMPS?$|POLES?$|A\s+B\s+C$).*""",
    RegexOption.IGNORE_CASE,
)

private val labeledPanelName = Regex(
    """(?:PANELBOARD|PANEL\s*(?:NO\.?|NAME|ID|#)?)\s*[:#-]\s*([A-Z0-9][A-Z0-9 ._-]{0,24})""",
    RegexOption.IGNORE_CASE,
)
private val inlinePanelboardName = Regex(
    """^PANELBOARD\s+([A-Z0-9][A-Z0-9._-]{0,15})$""",
    RegexOption.IGNORE_CASE,
)
private val labeledName = Regex("""^NAME\s*[:#]\s*(.+)$""", RegexOption.IGNORE_CASE)
private val labeledLocation = Regex("""^(?:LOCATION|LOC\.?|ROOM)\s*[:#]?\s*(.+)$""", RegexOption.IGNORE_CASE)
private val roomLine = Regex("""^.*\b(?:ROOM|RM\.?|CLOSET|CORRIDOR|BASEMENT|GARAGE|MECH(?:ANICAL)?|ELEC(?:TRICAL)?)\b.*$""", RegexOption.IGNORE_CASE)
private val labeledFedFrom = Regex("""^(?:FED\s*FROM|SOURCE|SUPPLY)\s*[:#]?\s*(.+)$""", RegexOption.IGNORE_CASE)
private val busAmpPattern = Regex("""\b(\d{2,4})\s*(?:A\b|AMP[S]?\.?\b)""", RegexOption.IGNORE_CASE)
private val standaloneSlotPattern = Regex("""^(\d{1,2})\.?$""")
private val gluedLeadingSlotPattern = Regex("""^(\d{1,2})\s*[-.):]?\s*([A-Za-z#("\'].+)$""")
private val unitPrefixAfterNumber = Regex("""^(?:KW|KVA|VA|HP|V|VOLT|VOLTS|A|AMP|AMPS|PH|PHASE|W|WATTS|HZ)\b""", RegexOption.IGNORE_CASE)
private val gluedTrailingSlotPattern = Regex("""^([A-Za-z#("\'].*?)\s+(\d{1,2})$""")
private val breakerAmpToken = Regex("""^(\d{2,3})\s*(?:A|AMP|AMPS)?$""", RegexOption.IGNORE_CASE)
private val inlineAmpSuffix = Regex("""\b(\d{2,3})\s*A(?:MP[S]?)?\b""", RegexOption.IGNORE_CASE)
private val explicitPolesPattern = Regex("""\b([23])\s*-?\s*(?:P|POLE)\b""", RegexOption.IGNORE_CASE)
private val dittoOnlyPattern = Regex("""^["'`]{1,3}$|^(?:SAME|DO\.?|DITTO)$""", RegexOption.IGNORE_CASE)
private val sparePattern = Regex("""^SPARES?$""", RegexOption.IGNORE_CASE)
private val spacePattern = Regex("""^(?:SPACES?|OPEN|BLANK|EMPTY|UNUSED|NONE)$""", RegexOption.IGNORE_CASE)
private val pureNumericPattern = Regex("""^[\d\s.,/-]+$""")
private val centerPairPattern = Regex("""^(\d{2,4})$""")
private val panelCodeCandidate = Regex("""^[A-Z]{1,4}[- ]?\d{1,3}[A-Z]?$""")

private val nonPanelWords = setOf(
    "PANNEAU", "TABLERO", "DIRECTORY", "SCHEDULE", "LOAD", "FED", "FROM", "SOURCE", "DATE", "VOLT", "PHASE", "CIR", "CKT",
)

/**
 * Parses OCR output from a photographed or scanned electrical panelboard directory into a
 * structured [ParsedPanelSchedule]. Supports all common real-world directory layouts:
 * - Standard 2-column `CIR | DESC | CIR | DESC`
 * - Center-numbered `DESC | ODD | EVEN | DESC`
 * - Breaker-center `ODD | DESC | AMPS | AMPS | DESC | EVEN`
 * - Outer-numbered `ODD | DESC | DESC | EVEN`
 * - Top-down (`1..42`) and bottom-up (`40..2 / 39..1`) numbering
 * - Occluded slot interpolation, ditto-mark expansion, SPARE/SPACE, and multi-pole detection.
 */
object PanelScheduleOcrParser {

    fun parse(result: OcrImageResult): ParsedPanelSchedule =
        parse(result.lines, result.width, result.height)

    fun parse(
        rawLines: List<OcrTextLine>,
        imageWidth: Double = 0.0,
        imageHeight: Double = 0.0,
    ): ParsedPanelSchedule {
        val lines = rawLines.mapNotNull { line ->
            val cleaned = cleanLine(line.text)
            if (cleaned.isEmpty() || line.right <= line.left || line.bottom <= line.top) null
            else line.copy(text = cleaned)
        }
        if (lines.isEmpty()) return ParsedPanelSchedule()

        val width = if (imageWidth > 0.0) imageWidth else lines.maxOf { it.right }
        val height = if (imageHeight > 0.0) imageHeight else lines.maxOf { it.bottom }

        // 1. Filter out manufacturer warnings and directory boilerplate, then find slot anchors.
        val contentLines = lines.filterNot { isBoilerplate(it.text) }
        val anchors = detectSlotAnchors(contentLines)

        // 2. Parse table first so we know where the directory rows live, then extract metadata from non-row lines.
        val (leftCircuits, rightCircuits, consumedIds, maxAnchorSlot) = parseTwoColumnTable(contentLines, anchors, width)
        val headerFooterLines = lines.filter { line ->
            val idx = contentLines.indexOf(line)
            idx < 0 || idx !in consumedIds
        }
        val meta = extractMetadata(headerFooterLines.ifEmpty { lines }, height)

        // 3. Post-process each side independently (ditto expansion, SPARE/SPACE, multi-pole merge).
        val processedLeft = postProcessSide(leftCircuits)
        val processedRight = postProcessSide(rightCircuits)
        val allCircuits = (processedLeft + processedRight).sortedBy { it.slot }

        val highestCircuitSlot = allCircuits.maxOfOrNull { it.slot + 2 * (it.poles - 1) } ?: 0
        val highestSlot = max(highestCircuitSlot, maxAnchorSlot)
        val phases = meta.system?.phases ?: 3
        val spaces = if (highestSlot > 0) Panel.snapSpacesToBus(max(highestSlot, 12), phases) else 42

        val unassigned = contentLines.filterIndexed { idx, _ -> idx !in consumedIds }
            .map { it.text }
            .filter { it.length >= 2 && !isMetadataLine(it) && !standaloneSlotPattern.matches(it) }
            .distinct()

        return ParsedPanelSchedule(
            suggestedName = meta.name,
            location = meta.location,
            system = meta.system,
            spaces = spaces,
            busAmps = meta.busAmps,
            mainAmps = meta.mainAmps,
            fedFromNote = meta.fedFrom,
            circuits = allCircuits,
            unassignedLines = unassigned,
        )
    }

    private data class PanelMetadata(
        val name: String = "",
        val location: String = "",
        val system: PanelSystem? = null,
        val busAmps: Int? = null,
        val mainAmps: Int? = null,
        val fedFrom: String = "",
    )

    private fun extractMetadata(lines: List<OcrTextLine>, height: Double): PanelMetadata {
        val sorted = lines.sortedWith(compareBy({ it.top }, { it.left }))
        var name = ""
        var location = ""
        var system: PanelSystem? = null
        var busAmps: Int? = null
        var mainAmps: Int? = null
        var fedFrom = ""
        var sawCircuitDirectoryHeader = false

        for (line in sorted) {
            val t = line.text
            val upper = t.uppercase()

            if (upper.contains("CIRCUIT DIRECTORY")) {
                sawCircuitDirectoryHeader = true
            }

            if (system == null) {
                system = detectPanelSystem(upper)
            }

            // Bus / main amp ratings from non-circuit header/footer lines.
            busAmpPattern.find(t)?.groupValues?.get(1)?.toIntOrNull()?.let { amps ->
                if (amps in standardBusAmps) {
                    if (busAmps == null) busAmps = amps
                    if (upper.contains("MAIN") && !upper.contains("LUG") && !upper.contains("MLO")) {
                        mainAmps = amps
                    }
                }
            }

            if (name.isEmpty()) {
                labeledPanelName.find(t)?.groupValues?.get(1)?.trim()?.let { cand ->
                    if (isValidPanelName(cand)) name = cand
                } ?: inlinePanelboardName.find(t)?.groupValues?.get(1)?.trim()?.let { cand ->
                    if (isValidPanelName(cand)) name = cand
                } ?: labeledName.find(t)?.groupValues?.get(1)?.trim()?.let { cand ->
                    val cleaned = busAmpPattern.replace(cand, "").trim().trimEnd('-', ':')
                    if (cleaned.isNotEmpty()) {
                        val parts = cleaned.split(Regex("""\s*-\s*"""), limit = 2)
                        name = parts[0].trim()
                        if (parts.size == 2 && location.isEmpty()) location = parts[1].trim()
                    }
                } ?: if (sawCircuitDirectoryHeader && panelCodeCandidate.matches(upper)) {
                    name = upper
                } else Unit
            } else if (location.isEmpty()) {
                labeledName.find(t)?.groupValues?.get(1)?.trim()?.let { cand ->
                    val cleaned = busAmpPattern.replace(cand, "").trim().trimEnd('-', ':')
                    val parts = cleaned.split(Regex("""\s*-\s*"""), limit = 2)
                    if (parts.size == 2 && parts[1].isNotBlank()) location = parts[1].trim()
                }
            }

            if (location.isEmpty()) {
                labeledLocation.find(t)?.groupValues?.get(1)?.trim()?.let { loc ->
                    if (loc.length >= 2) location = loc
                } ?: if (roomLine.matches(t) && !t.any { it == ':' } && !upper.contains("DIRECTORY") && t.length >= 6) {
                    location = t
                } else Unit
            }

            if (fedFrom.isEmpty()) {
                labeledFedFrom.find(t)?.groupValues?.get(1)?.trim()?.let { src ->
                    if (src.isNotEmpty() && src.uppercase() !in nonPanelWords) fedFrom = src
                }
            }
        }
        return PanelMetadata(name, location, system, busAmps, mainAmps, fedFrom)
    }

    private fun detectPanelSystem(upper: String): PanelSystem? = when {
        upper.contains("480/277") || upper.contains("277/480") || upper.contains("480Y") -> PanelSystem.WYE_480_277
        upper.contains("208/120") || upper.contains("120/208") || upper.contains("208Y") -> PanelSystem.WYE_208_120
        upper.contains("120/240") || upper.contains("240/120") ||
            upper.contains("1 PHASE") || upper.contains("1PH") || upper.contains("SINGLE PHASE") -> PanelSystem.SINGLE_120_240
        upper.contains("480") && (upper.contains("3 PHASE") || upper.contains("3PH") || upper.contains("DELTA")) -> PanelSystem.DELTA_480
        upper.contains("240") && (upper.contains("3 PHASE") || upper.contains("3PH") || upper.contains("DELTA")) -> PanelSystem.DELTA_240
        else -> null
    }

    private fun isValidPanelName(candidate: String): Boolean {
        val clean = candidate.trim()
        if (clean.isEmpty() || clean.length > 24) return false
        return clean.uppercase() !in nonPanelWords
    }

    private data class SlotAnchor(
        val slot: Int,
        val lineIndex: Int,
        val line: OcrTextLine,
        val gluedDescription: String? = null,
        val trailingSlot: Boolean = false,
    )

    private fun detectSlotAnchors(lines: List<OcrTextLine>): List<SlotAnchor> {
        val raw = mutableListOf<SlotAnchor>()
        for (i in lines.indices) {
            val line = lines[i]
            val t = line.text
            standaloneSlotPattern.matchEntire(t)?.let { m ->
                val num = m.groupValues[1].toIntOrNull()
                if (num != null && num in 1..84) {
                    raw += SlotAnchor(num, i, line)
                }
                return@let
            }
            // Center-numbered cards often fuse adjacent odd+even numbers ("12", "34", "910", "1718").
            parseCenterSlotPair(t)?.let { (oddSlot, evenSlot) ->
                val midX = line.centerX
                raw += SlotAnchor(oddSlot, i, line.copy(right = midX))
                raw += SlotAnchor(evenSlot, i, line.copy(left = midX))
                return@let
            }
            gluedLeadingSlotPattern.matchEntire(t)?.let { m ->
                val num = m.groupValues[1].toIntOrNull()
                val desc = m.groupValues[2].trim()
                if (num != null && num in 1..84 && desc.isNotEmpty() && !unitPrefixAfterNumber.containsMatchIn(desc)) {
                    raw += SlotAnchor(num, i, line, gluedDescription = desc)
                }
                return@let
            }
            gluedTrailingSlotPattern.matchEntire(t)?.let { m ->
                val desc = m.groupValues[1].trim()
                val num = m.groupValues[2].toIntOrNull()
                // Only treat trailing number as a slot candidate if it's even (right-hand column of outer-numbered schedules)
                // and not a breaker amp rating or room number unless confirmed by column alignment later.
                if (num != null && num in 2..84 && num % 2 == 0 && desc.isNotEmpty()) {
                    raw += SlotAnchor(num, i, line, gluedDescription = desc, trailingSlot = true)
                }
            }
        }
        return raw
    }

    private data class RawSideEntry(
        val slot: Int,
        val description: String,
        val breakerAmps: Int?,
        val centerY: Double,
        val inferred: Boolean = false,
    )

    private data class TwoColumnParseResult(
        val oddEntries: List<RawSideEntry>,
        val evenEntries: List<RawSideEntry>,
        val consumedIndices: Set<Int>,
        val maxAnchorSlot: Int,
    )

    private fun parseTwoColumnTable(
        tableLines: List<OcrTextLine>,
        allAnchors: List<SlotAnchor>,
        width: Double,
    ): TwoColumnParseResult {
        if (tableLines.isEmpty()) return TwoColumnParseResult(emptyList(), emptyList(), emptySet(), 0)

        // Separate odd anchors vs even anchors (preferring non-trailing anchors to find column geometry).
        val rawOddAnchors = allAnchors.filter { it.slot % 2 == 1 && !it.trailingSlot }
        val rawEvenAnchors = allAnchors.filter { it.slot % 2 == 0 && !it.trailingSlot }
        val trailingEvenAnchors = allAnchors.filter { it.slot % 2 == 0 && it.trailingSlot }
        val oddAnchors = filterConsistentAnchors(selectBestSlotColumn(rawOddAnchors, width))
        val evenAnchors = filterConsistentAnchors(
            selectBestSlotColumn(
                if (rawEvenAnchors.size >= 2) rawEvenAnchors else rawEvenAnchors + trailingEvenAnchors,
                width,
            ),
        )
        val effectiveEvenAnchors = evenAnchors
        val maxAnchorSlot = (oddAnchors + effectiveEvenAnchors).maxOfOrNull { it.slot } ?: 0

        val hasBothSides = oddAnchors.isNotEmpty() && effectiveEvenAnchors.isNotEmpty()
        if (!hasBothSides) {
            val singleAnchors = filterConsistentAnchors(oddAnchors.ifEmpty { effectiveEvenAnchors })
            val (entries, consumed) = parseSingleSide(tableLines, singleAnchors, parity = null)
            val left = entries.filter { it.slot % 2 == 1 }
            val right = entries.filter { it.slot % 2 == 0 }
            return TwoColumnParseResult(left, right, consumed, maxAnchorSlot)
        }

        val oddX = medianOf(oddAnchors.map { it.line.left })
        val evenX = medianOf(effectiveEvenAnchors.map { if (it.trailingSlot) it.line.right else it.line.left })

        // Determine which side (left vs right of image) holds odd vs even slots.
        val oddIsLeft = oddX <= evenX
        val leftAnchors = if (oddIsLeft) oddAnchors else effectiveEvenAnchors
        val rightAnchors = if (oddIsLeft) effectiveEvenAnchors else oddAnchors
        val leftParity = if (oddIsLeft) 1 else 0
        val rightParity = if (oddIsLeft) 0 else 1

        // Restrict table rows vertically to the span of consistent anchors so header/cabinet text is excluded.
        val medianH = medianLineHeight(tableLines)
        val minAnchorY = (leftAnchors + rightAnchors).minOf { it.line.top } - medianH * 1.1
        val maxAnchorY = (leftAnchors + rightAnchors).maxOf { it.line.bottom } + medianH * 1.1

        val leftAnchorMedianLeft = medianOf(leftAnchors.map { it.line.left })
        val leftAnchorMedianRight = medianOf(leftAnchors.map { it.line.right })
        val rightAnchorMedianLeft = medianOf(rightAnchors.map { it.line.left })
        val rightAnchorMedianRight = medianOf(rightAnchors.map { it.line.right })

        val splitX = when {
            abs(rightAnchorMedianLeft - leftAnchorMedianRight) < width * 0.14 -> {
                (leftAnchorMedianRight + rightAnchorMedianLeft) * 0.5
            }
            rightAnchorMedianLeft > width * 0.72 -> {
                (leftAnchorMedianLeft + rightAnchorMedianRight) * 0.5
            }
            else -> {
                rightAnchorMedianLeft - max(4.0, width * 0.015)
            }
        }

        val leftAnchorIndices = leftAnchors.map { it.lineIndex }.toSet()
        val rightAnchorIndices = rightAnchors.map { it.lineIndex }.toSet()

        val leftIndices = mutableListOf<Int>()
        val rightIndices = mutableListOf<Int>()
        for (i in tableLines.indices) {
            val line = tableLines[i]
            if (line.centerY !in minAnchorY..maxAnchorY) continue
            val goesLeft = when {
                i in leftAnchorIndices && i !in rightAnchorIndices -> true
                i in rightAnchorIndices && i !in leftAnchorIndices -> false
                else -> line.centerX < splitX
            }
            if (goesLeft) leftIndices += i else rightIndices += i
        }

        val leftSubLines = leftIndices.map { tableLines[it] }
        val rightSubLines = rightIndices.map { tableLines[it] }
        val leftIndexMap = leftIndices.withIndex().associate { (sub, orig) -> orig to sub }
        val rightIndexMap = rightIndices.withIndex().associate { (sub, orig) -> orig to sub }

        val leftSubAnchors = leftAnchors.mapNotNull { a ->
            leftIndexMap[a.lineIndex]?.let { a.copy(lineIndex = it) }
        }
        val rightSubAnchors = rightAnchors.mapNotNull { a ->
            rightIndexMap[a.lineIndex]?.let { a.copy(lineIndex = it) }
        }

        val (leftEntries, leftConsumedSub) = parseSingleSide(leftSubLines, leftSubAnchors, leftParity)
        val (rightEntries, rightConsumedSub) = parseSingleSide(rightSubLines, rightSubAnchors, rightParity)

        val consumed = mutableSetOf<Int>()
        leftConsumedSub.forEach { consumed += leftIndices[it] }
        rightConsumedSub.forEach { consumed += rightIndices[it] }

        val oddEntries = if (oddIsLeft) leftEntries else rightEntries
        val evenEntries = if (oddIsLeft) rightEntries else leftEntries
        return TwoColumnParseResult(oddEntries, evenEntries, consumed, maxAnchorSlot)
    }

    private fun parseCenterSlotPair(text: String): Pair<Int, Int>? {
        if (!centerPairPattern.matches(text)) return null
        if (text.length == 2) {
            val a = text.substring(0, 1).toInt()
            val b = text.substring(1, 2).toInt()
            if (a % 2 == 1 && b == a + 1) return a to b
        } else if (text.length == 3) {
            val a = text.substring(0, 1).toInt()
            val b = text.substring(1, 3).toInt()
            if (a == 9 && b == 10) return 9 to 10
        } else if (text.length == 4) {
            val a = text.substring(0, 2).toInt()
            val b = text.substring(2, 4).toInt()
            if (a in 11..83 && a % 2 == 1 && b == a + 1) return a to b
        }
        return null
    }

    /**
     * Rejects outlier anchors (such as street numbers or cabinet labels above the directory) whose
     * slot number breaks monotonic progression down the column (tolerating perspective foreshortening).
     */
    private fun filterConsistentAnchors(anchors: List<SlotAnchor>): List<SlotAnchor> {
        if (anchors.size <= 2) return anchors
        val byY = anchors.sortedBy { it.line.centerY }
        val ascending = longestMonotonicAnchors(byY, increasing = true)
        val descending = longestMonotonicAnchors(byY, increasing = false)
        val best = if (ascending.size >= descending.size) ascending else descending
        return if (best.size >= 2) best else anchors
    }

    private fun longestMonotonicAnchors(byY: List<SlotAnchor>, increasing: Boolean): List<SlotAnchor> {
        val n = byY.size
        val dp = IntArray(n) { 1 }
        val prev = IntArray(n) { -1 }
        for (i in 0 until n) {
            for (j in 0 until i) {
                val a = byY[j]
                val b = byY[i]
                val delta = if (increasing) b.slot - a.slot else a.slot - b.slot
                if (delta <= 0 || delta % 2 != 0) continue
                val dy = b.line.centerY - a.line.centerY
                val pitch = dy / (delta / 2.0)
                if (pitch in 6.0..300.0 && dp[j] + 1 > dp[i]) {
                    dp[i] = dp[j] + 1
                    prev[i] = j
                }
            }
        }
        var bestIdx = 0
        for (i in 1 until n) if (dp[i] > dp[bestIdx]) bestIdx = i
        val chain = mutableListOf<SlotAnchor>()
        var cur = bestIdx
        while (cur >= 0) {
            chain += byY[cur]
            cur = prev[cur]
        }
        return chain.asReversed()
    }

    /**
     * Groups candidate slot anchors by horizontal column and picks the column with the most unique
     * slot numbers. This prevents a repeated breaker-amp column (e.g. many "20"s) from masquerading
     * as the even circuit-number column.
     */
    private fun selectBestSlotColumn(candidates: List<SlotAnchor>, width: Double): List<SlotAnchor> {
        if (candidates.size <= 1) return candidates
        val tolerance = max(24.0, width * 0.08)
        val clusters = mutableListOf<MutableList<SlotAnchor>>()
        for (anchor in candidates.sortedBy { if (it.trailingSlot) it.line.right else it.line.left }) {
            val x = if (anchor.trailingSlot) anchor.line.right else anchor.line.left
            val cluster = clusters.firstOrNull { group ->
                val refX = if (group[0].trailingSlot) group[0].line.right else group[0].line.left
                abs(x - refX) <= tolerance
            }
            if (cluster != null) cluster += anchor else clusters += mutableListOf(anchor)
        }
        return clusters.maxWith(
            compareBy<List<SlotAnchor>> { group -> group.map { it.slot }.distinct().size }
                .thenBy { group -> group.map { it.slot }.distinct().size.toDouble() / group.size },
        )
    }

    private fun parseSingleSide(
        sideLines: List<OcrTextLine>,
        anchors: List<SlotAnchor>,
        parity: Int?,
    ): Pair<List<RawSideEntry>, Set<Int>> {
        if (sideLines.isEmpty()) return emptyList<RawSideEntry>() to emptySet()
        val consumed = mutableSetOf<Int>()
        val medianH = medianLineHeight(sideLines)

        // Filter anchors to consistent parity if known, keeping the cleanest anchor per slot.
        val validAnchors = anchors
            .filter { parity == null || it.slot % 2 == parity }
            .groupBy { it.slot }
            .values
            .map { group -> group.minBy { it.line.left } }
            .sortedBy { it.line.centerY }

        // Estimate vertical row pitch (pixels per 2-slot step; positive = top-down, negative = bottom-up).
        val rowPitch = estimateRowPitch(validAnchors)
        val rowTolerance = if (rowPitch != null) abs(rowPitch) * 0.48 else max(medianH * 0.8, 10.0)

        val bySlot = linkedMapOf<Int, MutableList<Pair<Int, String>>>()
        val ampsBySlot = linkedMapOf<Int, Int>()
        val yBySlot = linkedMapOf<Int, Double>()
        val inferredSlots = mutableSetOf<Int>()

        // 1. Seed each anchored slot.
        for (a in validAnchors) {
            consumed += a.lineIndex
            yBySlot[a.slot] = a.line.centerY
            val bucket = bySlot.getOrPut(a.slot) { mutableListOf() }
            if (!a.gluedDescription.isNullOrBlank()) {
                val (desc, amps) = splitDescriptionAndAmps(a.gluedDescription)
                if (amps != null) ampsBySlot[a.slot] = amps
                if (desc.isNotEmpty()) bucket += a.lineIndex to desc
            }
        }

        // 2. Pair remaining lines on this side to the nearest anchored row (or interpolated slot if occluded).
        val unconsumed = sideLines.indices.filter { it !in consumed }.sortedBy { sideLines[it].left }
        for (idx in unconsumed) {
            val line = sideLines[idx]
            val t = line.text

            // Check if it's a standalone breaker amp rating (e.g. "20", "45A").
            val ampOnly = parseBreakerAmpToken(t)

            // Find closest anchored slot within vertical tolerance.
            val nearestAnchor = validAnchors.minByOrNull { abs(it.line.centerY - line.centerY) }
            val nearestDist = nearestAnchor?.let { abs(it.line.centerY - line.centerY) } ?: Double.POSITIVE_INFINITY

            if (nearestAnchor != null && nearestDist <= rowTolerance) {
                consumed += idx
                if (ampOnly != null) {
                    ampsBySlot.putIfAbsent(nearestAnchor.slot, ampOnly)
                } else {
                    val (desc, inlineAmps) = splitDescriptionAndAmps(t)
                    if (inlineAmps != null) ampsBySlot.putIfAbsent(nearestAnchor.slot, inlineAmps)
                    if (desc.isNotEmpty()) {
                        bySlot.getOrPut(nearestAnchor.slot) { mutableListOf() } += idx to desc
                    }
                }
            } else if (rowPitch != null && validAnchors.size >= 2 && ampOnly == null && !pureNumericPattern.matches(t)) {
                // Occluded slot interpolation ONLY strictly between the first and last known anchors on this side.
                val minY = validAnchors.first().line.centerY
                val maxY = validAnchors.last().line.centerY
                val interpolated = if (line.centerY in minY..maxY) {
                    interpolateSlot(line.centerY, validAnchors, rowPitch, parity)
                } else {
                    null
                }
                if (interpolated != null && interpolated in 1..84) {
                    consumed += idx
                    inferredSlots += interpolated
                    yBySlot.putIfAbsent(interpolated, line.centerY)
                    val stripped = t.removePrefix("$interpolated ").removePrefix("$interpolated").trim()
                    val (desc, inlineAmps) = splitDescriptionAndAmps(if (t.startsWith("$interpolated ")) stripped else t)
                    if (inlineAmps != null) ampsBySlot.putIfAbsent(interpolated, inlineAmps)
                    if (desc.isNotEmpty()) {
                        bySlot.getOrPut(interpolated) { mutableListOf() } += idx to desc
                    }
                }
            }
        }

        val entries = bySlot.keys.sorted().mapNotNull { slot ->
            val parts = bySlot[slot].orEmpty()
                .sortedWith(compareBy({ sideLines[it.first].top }, { sideLines[it.first].left }))
                .map { it.second }
            var joined = parts.joinToString(" ").replace(panelWhitespace, " ").trim()
            // On 2-column cards, ML Kit occasionally merges the adjacent right-column slot number (slot+1) onto an odd row.
            if (slot % 2 == 1 && joined.endsWith(" ${slot + 1}")) {
                joined = joined.removeSuffix(" ${slot + 1}").trim()
            }
            val amps = ampsBySlot[slot]
            if ((joined.isEmpty() || pureNumericPattern.matches(joined)) && amps == null) {
                null
            } else {
                RawSideEntry(
                    slot = slot,
                    description = if (pureNumericPattern.matches(joined)) "" else joined,
                    breakerAmps = amps,
                    centerY = yBySlot[slot] ?: 0.0,
                    inferred = slot in inferredSlots,
                )
            }
        }
        return entries to consumed
    }

    private fun estimateRowPitch(anchors: List<SlotAnchor>): Double? {
        if (anchors.size < 2) return null
        val pitches = mutableListOf<Double>()
        for (i in 0 until anchors.lastIndex) {
            val a = anchors[i]
            val b = anchors[i + 1]
            val slotDelta = b.slot - a.slot
            if (slotDelta == 0 || slotDelta % 2 != 0) continue
            val steps = slotDelta / 2.0
            val dy = b.line.centerY - a.line.centerY
            val pitch = dy / steps
            if (abs(pitch) in 6.0..300.0) {
                pitches += pitch
            }
        }
        if (pitches.isEmpty()) return null
        return medianOf(pitches)
    }

    private fun interpolateSlot(
        centerY: Double,
        anchors: List<SlotAnchor>,
        rowPitch: Double,
        parity: Int?,
    ): Int? {
        if (abs(rowPitch) < 1.0) return null
        val ref = anchors.minByOrNull { abs(it.line.centerY - centerY) } ?: return null
        val exactSteps = (centerY - ref.line.centerY) / rowPitch
        val roundedSteps = exactSteps.roundToInt()
        if (abs(exactSteps - roundedSteps) > 0.35) return null
        val candidate = ref.slot + roundedSteps * 2
        if (candidate !in 1..84) return null
        if (parity != null && candidate % 2 != parity) return null
        return candidate
    }

    private fun postProcessSide(entries: List<RawSideEntry>): List<ParsedPanelCircuit> {
        if (entries.isEmpty()) return emptyList()
        val sorted = entries.sortedBy { it.slot }

        // 1. Expand standalone ditto marks (" / "" / '') from the preceding same-side entry.
        val expanded = mutableListOf<RawSideEntry>()
        for (entry in sorted) {
            val prev = expanded.lastOrNull()
            if (dittoOnlyPattern.matches(entry.description) && prev != null && prev.description.isNotEmpty() &&
                !sparePattern.matches(prev.description) && !spacePattern.matches(prev.description)
            ) {
                expanded += entry.copy(
                    description = prev.description,
                    breakerAmps = entry.breakerAmps ?: prev.breakerAmps,
                    inferred = true,
                )
            } else {
                expanded += entry
            }
        }

        // 2. Classify SPARE / SPACE / LOAD and merge multi-pole spans.
        val result = mutableListOf<ParsedPanelCircuit>()
        var i = 0
        while (i < expanded.size) {
            val cur = expanded[i]
            val desc = cur.description.trim()
            val kind = when {
                sparePattern.matches(desc) -> CircuitKind.SPARE
                spacePattern.matches(desc) -> CircuitKind.SPACE
                else -> CircuitKind.LOAD
            }

            if (kind != CircuitKind.LOAD) {
                result += ParsedPanelCircuit(
                    slot = cur.slot,
                    poles = 1,
                    breakerAmps = if (kind == CircuitKind.SPACE) null else cur.breakerAmps ?: 20,
                    description = "",
                    kind = kind,
                    inferred = cur.inferred,
                )
                i++
                continue
            }

            // Check for explicit 2P / 3P tag in description (e.g. "AC UNIT 3P").
            val explicitPoles = explicitPolesPattern.find(desc)?.groupValues?.get(1)?.toIntOrNull()

            // Check if consecutive same-side slots (s, s+2, [s+4]) repeat the exact same load description
            // (for example, ditto-expanded 3-pole "TRASH ROOM FAN" or printed 3-pole "LATHE 1" / "BED MILL 1").
            var runLen = 1
            while (
                runLen < 3 &&
                i + runLen < expanded.size &&
                expanded[i + runLen].slot == cur.slot + 2 * runLen &&
                expanded[i + runLen].description.equals(desc, ignoreCase = true) &&
                (expanded[i + runLen].breakerAmps == null || cur.breakerAmps == null ||
                    expanded[i + runLen].breakerAmps == cur.breakerAmps) &&
                !looksLikeRepeatedSinglePoleBranch(desc)
            ) {
                runLen++
            }

            val poles = when {
                runLen >= 2 -> runLen
                explicitPoles != null -> explicitPoles
                else -> 1
            }
            val amps = cur.breakerAmps
                ?: (1 until runLen).firstNotNullOfOrNull { expanded[i + it].breakerAmps }
                ?: 20

            result += ParsedPanelCircuit(
                slot = cur.slot,
                poles = poles,
                breakerAmps = amps,
                description = desc,
                kind = CircuitKind.LOAD,
                inferred = cur.inferred,
            )
            i += runLen
        }
        return result
    }

    /**
     * Generic branch-circuit labels like "RECEPTACLES", "LIGHTING", or "SERVICE REC." are commonly
     * separate 1-pole circuits on adjacent slots rather than a multi-pole breaker.
     */
    private fun looksLikeRepeatedSinglePoleBranch(description: String): Boolean {
        val upper = description.uppercase()
        return upper.contains("RECEPT") || upper.contains("REC.") || upper.contains("LIGHT") ||
            upper.contains("LTS") || upper.contains("LITE") || upper.contains("PLUG") ||
            upper.contains("OUTLET")
    }

    private fun parseBreakerAmpToken(text: String): Int? {
        val m = breakerAmpToken.matchEntire(text.trim()) ?: return null
        val amps = m.groupValues[1].toIntOrNull() ?: return null
        return amps.takeIf { it in standardBreakerAmps }
    }

    private fun splitDescriptionAndAmps(text: String): Pair<String, Int?> {
        val m = inlineAmpSuffix.find(text)
        val amps = m?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in standardBreakerAmps }
        return text.trim() to amps
    }

    private fun cleanLine(raw: String): String =
        raw.replace(quoteVariants, "\"")
            .replace(dashVariants, "-")
            .replace(panelWhitespace, " ")
            .trim()

    private fun isBoilerplate(text: String): Boolean =
        boilerplatePattern.matches(text.trim())

    private fun isMetadataLine(text: String): Boolean {
        val upper = text.uppercase()
        return labeledPanelName.containsMatchIn(text) ||
            inlinePanelboardName.matches(text) ||
            labeledName.matches(text) ||
            labeledLocation.matches(text) ||
            labeledFedFrom.matches(text) ||
            detectPanelSystem(upper) != null ||
            (busAmpPattern.containsMatchIn(text) && text.length <= 24)
    }

    private fun medianLineHeight(lines: List<OcrTextLine>): Double {
        if (lines.isEmpty()) return 14.0
        return medianOf(lines.map { max(1.0, it.height) })
    }

    private fun medianOf(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) * 0.5
    }
}
