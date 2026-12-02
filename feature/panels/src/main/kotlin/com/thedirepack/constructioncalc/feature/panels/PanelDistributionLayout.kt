package com.thedirepack.constructioncalc.feature.panels

import com.thedirepack.constructioncalc.core.measure.UnitSystem
import com.thedirepack.constructioncalc.core.model.CircuitKind
import com.thedirepack.constructioncalc.core.model.Panel
import com.thedirepack.constructioncalc.core.model.Project
import com.thedirepack.constructioncalc.core.model.design.PanelLayout
import com.thedirepack.constructioncalc.core.model.design.ProjectDesign
import com.thedirepack.constructioncalc.core.model.design.Wire
import com.thedirepack.constructioncalc.feature.panels.domain.PanelExportLayout
import com.thedirepack.constructioncalc.feature.panels.domain.PanelFacts
import com.thedirepack.constructioncalc.feature.panels.domain.ScheduleLayout
import com.thedirepack.constructioncalc.feature.panels.domain.ScheduleText
import java.util.Locale
import kotlin.math.ceil

/** Shared page geometry and single-column distribution schedule metrics (pure Kotlin, no Android UI dependencies). */
internal object PanelExportMetrics {
    const val PAGE_W = 612
    const val PAGE_H = 792
    const val MARGIN = 36f
    const val MAX_PAGE_WARNINGS = 4
    const val EXTRA_PAGE_LINE_HEIGHT = 14f
    const val EXTRA_PAGE_HEADER_RESERVE = 56f
    const val DIST_HEADER_ROW_H = 16f
    const val DIST_MIN_ROW_H = 8.5f
    const val DIST_MAX_ROW_H = 20f
    const val DIST_CONTINUATION_FOOTER_RESERVE = 24f
}

/** One row in the single-column distribution / feeder schedule table. */
internal data class DistRow(
    val slots: String,
    val phase: String,
    val breaker: String,
    val description: String,
    val wire: String,
    val loadVa: String,
    val status: String,
    val muted: Boolean = false,
    val warning: Boolean = false,
)

/** One paginated Letter-page slice of a `DISTRIBUTION_SINGLE` panel schedule. */
internal data class DistributionPdfPage(
    val panelPageIndex: Int,
    val panelPageCount: Int,
    val rows: List<DistRow>,
    val firstRowIndex: Int,
    val isLastPage: Boolean,
    val availableTableBodyHeight: Float,
)

/** Multi-page layout plan for a `DISTRIBUTION_SINGLE` panel exported to PDF. */
internal data class DistributionPdfPlan(
    val panel: Panel,
    val allRows: List<DistRow>,
    val warnings: List<String>,
    val headerBottomY: Float,
    val totalsHeight: Float,
    val rowHeight: Float,
    val fontSize: Float,
    val pages: List<DistributionPdfPage>,
) {
    val pageCount: Int get() = pages.size
}

/** Dynamically sized single-canvas layout for a `DISTRIBUTION_SINGLE` PNG export. */
internal data class DistributionPngLayout(
    val rows: List<DistRow>,
    val warnings: List<String>,
    val headerBottomY: Float,
    val totalsHeight: Float,
    val canvasHeightPt: Float,
    val rowHeight: Float,
    val fontSize: Float,
) {
    val tableTopY: Float get() = headerBottomY
    val tableBodyTopY: Float get() = headerBottomY + PanelExportMetrics.DIST_HEADER_ROW_H
    val tableBottomY: Float get() = tableBodyTopY + rowHeight * rows.size.coerceAtLeast(1)
    val totalsStartY: Float get() = tableBottomY + 16f
    val wireLegendY: Float get() = canvasHeightPt - PanelExportMetrics.MARGIN + 6f
    val pageFooterY: Float get() = canvasHeightPt - PanelExportMetrics.MARGIN + 16f
}

/** One PDF page planned for [PanelPdf.write]. */
internal sealed interface PanelPdfPageEntry {
    val pageNumber: Int

    data class BranchOrDoor(override val pageNumber: Int, val panel: Panel) : PanelPdfPageEntry

    data class Distribution(
        override val pageNumber: Int,
        val plan: DistributionPdfPlan,
        val slice: DistributionPdfPage,
    ) : PanelPdfPageEntry

    data class EmptyPanels(override val pageNumber: Int) : PanelPdfPageEntry

    data class Extras(override val pageNumber: Int, val lines: List<String>) : PanelPdfPageEntry
}

/** Full multi-panel PDF page plan with exact sequential page numbering. */
internal data class PanelPdfDocumentPlan(val pages: List<PanelPdfPageEntry>) {
    val totalPages: Int get() = pages.size
}

/** Summary fact lines shown below the panel title on every exported panel header. */
internal fun panelHeaderFacts(project: Project, panel: Panel): List<String> = buildList {
    add(PanelFacts.summary(panel))
    if (panel.location.isNotBlank()) add("Location: ${panel.location.trim()}")
    PanelFacts.fedFromText(project, panel)?.let { add("Fed from: $it") }
    if (panel.note.isNotBlank()) add("Note: ${panel.note.trim().replace('\n', ' ')}")
}

/** Bottom Y coordinate of the panel header matching [PanelPdf.drawPanelHeader]. */
internal fun panelHeaderBottomY(headerLineCount: Int, factCount: Int): Float {
    var y = PanelExportMetrics.MARGIN
    if (headerLineCount > 0) y += 10f * headerLineCount + 6f
    y += 18f + 13f + 4f + 12f * factCount + 10f
    return y
}

/** Every conflict and note for [panel], in schedule order. */
internal fun panelWarningsOf(design: ProjectDesign, panel: Panel): List<String> {
    val pd = design.panels.firstOrNull { it.panel.id == panel.id }
    return pd?.conflicts.orEmpty() + pd?.notes.orEmpty().map { it.text }
}

/** Page-capped warnings list shown under a panel's totals block. */
internal fun panelPageWarnings(design: ProjectDesign, panel: Panel, overflowHint: String): List<String> {
    val all = panelWarningsOf(design, panel)
    return if (all.size <= PanelExportMetrics.MAX_PAGE_WARNINGS) {
        all
    } else {
        all.take(PanelExportMetrics.MAX_PAGE_WARNINGS - 1) +
            "${all.size - PanelExportMetrics.MAX_PAGE_WARNINGS + 1} more — $overflowHint"
    }
}

/** Reserved vertical points for the totals, summary line, [warningCount] warnings, and footer on a distribution page. */
internal fun distributionTotalsHeight(warningCount: Int): Float = 16f + 12f * (4 + warningCount) + 24f

/** Formats sorted slot integers into compact ranges like `"19–24, 27, 29–30"`. */
internal fun formatSlotRanges(slots: List<Int>): String {
    if (slots.isEmpty()) return ""
    val parts = mutableListOf<String>()
    var start = slots.first()
    var prev = start
    for (i in 1 until slots.size) {
        val s = slots[i]
        if (s == prev + 1) {
            prev = s
        } else {
            parts += if (start == prev) "$start" else "$start–$prev"
            start = s
            prev = s
        }
    }
    parts += if (start == prev) "$start" else "$start–$prev"
    return parts.joinToString(", ")
}

/** Builds the ordered single-column rows for [panel] and an optional open-spaces summary row. */
internal fun buildDistributionRows(panel: Panel, design: ProjectDesign): List<DistRow> {
    val schedule = ScheduleLayout.build(panel)
    val unplacedIds = schedule.unplaced.map { it.id }.toSet()
    return buildList {
        panel.circuits.sortedBy { it.slot }.forEach { c ->
            val d = design.circuits[c.id]
            val slotsText = c.slots.joinToString(",")
            val phaseText = PanelFacts.phaseText(c, panel.system.phases)
            val brkText = if (c.kind == CircuitKind.SPACE) "space" else ScheduleLayout.breakerText(c)
            val descText = when {
                c.kind == CircuitKind.SPACE -> "Space" + c.description.takeIf { it.isNotBlank() }?.let { " – ${it.trim()}" }.orEmpty()
                c.kind == CircuitKind.SPARE -> "Spare" + c.description.takeIf { it.isNotBlank() }?.let { " – ${it.trim()}" }.orEmpty()
                else -> c.description.trim().ifEmpty { "(no description)" }
            }
            val wireText = if (c.kind == CircuitKind.LOAD) d?.let(Wire::text).orEmpty() else ""
            val vaText = if (c.kind == CircuitKind.LOAD) {
                (d?.loadVa ?: c.loadVa)?.let { va ->
                    String.format(Locale.US, "%,.0f", va) + if (d?.loadFromFedPanels == true) " (fed)" else ""
                }.orEmpty()
            } else {
                ""
            }
            val warningText = when {
                c.id in unplacedIds -> "Unplaced (past ${panel.spaces} / overlap)"
                else -> d?.notes?.firstOrNull { it.isWarning }?.text
            }
            val statusText = when {
                warningText != null -> warningText
                c.kind == CircuitKind.SPACE -> c.note.trim().ifEmpty { "Space" }
                c.kind == CircuitKind.SPARE -> c.note.trim().ifEmpty { "Spare" }
                else -> listOfNotNull(
                    d?.amps?.let(Wire::amps),
                    if (c.continuous) "Cont." else null,
                    d?.voltageDropPercent?.let { "VD ${Wire.percent(it)}" },
                    c.note.trim().takeIf { it.isNotEmpty() },
                ).joinToString(" · ").ifEmpty { if (d?.loadFromFedPanels == true) "Feeder" else "" }
            }
            add(
                DistRow(
                    slots = slotsText,
                    phase = phaseText,
                    breaker = brkText,
                    description = descText,
                    wire = wireText,
                    loadVa = vaText,
                    status = statusText,
                    muted = c.kind == CircuitKind.SPACE,
                    warning = warningText != null,
                ),
            )
        }
        val occupied = PanelLayout.occupancy(panel).keys
        val openSlots = (1..panel.spaces).filter { it !in occupied }
        if (openSlots.isNotEmpty()) {
            add(
                DistRow(
                    slots = formatSlotRanges(openSlots),
                    phase = "—",
                    breaker = "space",
                    description = if (panel.circuits.isEmpty()) "No circuits assigned" else "Available spaces",
                    wire = "",
                    loadVa = "",
                    status = "${openSlots.size} open",
                    muted = true,
                ),
            )
        }
    }
}

private fun distributionRowCapacity(available: Float): Int {
    if (available <= 0f) return 1
    var cap = (available / PanelExportMetrics.DIST_MIN_ROW_H).toInt()
    while (cap > 1 && cap * PanelExportMetrics.DIST_MIN_ROW_H > available) {
        cap--
    }
    return cap.coerceAtLeast(1)
}

/** Splits a `DISTRIBUTION_SINGLE` schedule across one or more Letter pages so no circuits clip. */
internal fun planDistributionPdf(
    project: Project,
    design: ProjectDesign,
    panel: Panel,
    header: List<String>,
    overflowHint: String = "see the warnings page",
    pageHeight: Float = PanelExportMetrics.PAGE_H.toFloat(),
): DistributionPdfPlan {
    val rows = buildDistributionRows(panel, design)
    val facts = panelHeaderFacts(project, panel)
    val headerBottomY = panelHeaderBottomY(header.size, facts.size)
    val warnings = panelPageWarnings(design, panel, overflowHint)
    val totalsHeight = distributionTotalsHeight(warnings.size)
    val bodyTop = headerBottomY + PanelExportMetrics.DIST_HEADER_ROW_H
    val finalAvailable = pageHeight - PanelExportMetrics.MARGIN - totalsHeight - bodyTop
    val continuationAvailable = pageHeight - PanelExportMetrics.MARGIN - PanelExportMetrics.DIST_CONTINUATION_FOOTER_RESERVE - bodyTop

    val capFinal = distributionRowCapacity(finalAvailable)
    val capCont = distributionRowCapacity(continuationAvailable)

    val pages: List<DistributionPdfPage>
    val rowHeight: Float
    if (rows.size <= capFinal) {
        pages = listOf(
            DistributionPdfPage(
                panelPageIndex = 1,
                panelPageCount = 1,
                rows = rows,
                firstRowIndex = 0,
                isLastPage = true,
                availableTableBodyHeight = finalAvailable,
            ),
        )
        rowHeight = (finalAvailable / rows.size.coerceAtLeast(1))
            .coerceIn(PanelExportMetrics.DIST_MIN_ROW_H, PanelExportMetrics.DIST_MAX_ROW_H)
    } else {
        val extraRows = rows.size - capFinal
        val pageCount = 1 + ((extraRows + capCont - 1) / capCont)
        val builtPages = ArrayList<DistributionPdfPage>(pageCount)
        var offset = 0
        for (i in 0 until pageCount) {
            val isLast = i == pageCount - 1
            val remainingRows = rows.size - offset
            val remainingPages = pageCount - i
            val capThis = if (isLast) capFinal else capCont
            val maxRest = if (isLast) 0 else (pageCount - 2 - i) * capCont + capFinal
            val minThis = (remainingRows - maxRest).coerceAtLeast(1)
            val maxThis = minOf(capThis, remainingRows - (remainingPages - 1))
            val ideal = (remainingRows + remainingPages - 1) / remainingPages
            val count = if (isLast) remainingRows else ideal.coerceIn(minThis, maxThis)
            builtPages += DistributionPdfPage(
                panelPageIndex = i + 1,
                panelPageCount = pageCount,
                rows = rows.subList(offset, offset + count),
                firstRowIndex = offset,
                isLastPage = isLast,
                availableTableBodyHeight = if (isLast) finalAvailable else continuationAvailable,
            )
            offset += count
        }
        pages = builtPages
        rowHeight = pages.minOf { page ->
            (page.availableTableBodyHeight / page.rows.size.coerceAtLeast(1))
                .coerceIn(PanelExportMetrics.DIST_MIN_ROW_H, PanelExportMetrics.DIST_MAX_ROW_H)
        }
    }

    val fontSize = (rowHeight * 0.54f).coerceIn(5.8f, 8.5f)
    return DistributionPdfPlan(
        panel = panel,
        allRows = rows,
        warnings = warnings,
        headerBottomY = headerBottomY,
        totalsHeight = totalsHeight,
        rowHeight = rowHeight,
        fontSize = fontSize,
        pages = pages,
    )
}

/** Plans every page and exact total page count for a single- or multi-panel PDF export. */
internal fun planPdfDocument(
    project: Project,
    design: ProjectDesign,
    panelIds: List<String>?,
    header: List<String>,
    units: UnitSystem = UnitSystem.IMPERIAL,
    layout: PanelExportLayout = PanelExportLayout.BRANCH_STANDARD,
): PanelPdfDocumentPlan {
    val panels = panelIds?.mapNotNull(project::panel) ?: project.panels
    val overflow = panels.mapNotNull { p ->
        panelWarningsOf(design, p).takeIf { it.size > PanelExportMetrics.MAX_PAGE_WARNINGS }?.let { p to it }
    }
    val warningLines = if (overflow.isEmpty()) emptyList() else buildList {
        add("WARNINGS")
        overflow.forEach { (p, list) -> add("  ${p.name}"); list.forEach { add("    $it") } }
        add("")
    }
    val extras = warningLines + ScheduleText.projectExtras(project, design, units)
    val linesPerExtraPage = (
        (PanelExportMetrics.PAGE_H - 2 * PanelExportMetrics.MARGIN - PanelExportMetrics.EXTRA_PAGE_HEADER_RESERVE) /
            PanelExportMetrics.EXTRA_PAGE_LINE_HEIGHT
        ).toInt().coerceAtLeast(1)
    val extraChunks = if (extras.isEmpty()) emptyList() else extras.chunked(linesPerExtraPage)

    val pages = mutableListOf<PanelPdfPageEntry>()
    var pageNumber = 0
    if (panels.isEmpty()) {
        pageNumber++
        pages += PanelPdfPageEntry.EmptyPanels(pageNumber)
    } else {
        panels.forEach { panel ->
            if (layout == PanelExportLayout.DISTRIBUTION_SINGLE) {
                val distPlan = planDistributionPdf(project, design, panel, header)
                distPlan.pages.forEach { slice ->
                    pageNumber++
                    pages += PanelPdfPageEntry.Distribution(pageNumber, distPlan, slice)
                }
            } else {
                pageNumber++
                pages += PanelPdfPageEntry.BranchOrDoor(pageNumber, panel)
            }
        }
    }
    extraChunks.forEach { chunk ->
        pageNumber++
        pages += PanelPdfPageEntry.Extras(pageNumber, chunk)
    }
    return PanelPdfDocumentPlan(pages)
}

/** Computes a single-page dynamic canvas layout for `DISTRIBUTION_SINGLE` PNG exports so all circuits and totals fit. */
internal fun planDistributionPng(
    project: Project,
    design: ProjectDesign,
    panel: Panel,
    header: List<String>,
    overflowHint: String = "all are in the shared text",
): DistributionPngLayout {
    val rows = buildDistributionRows(panel, design)
    val facts = panelHeaderFacts(project, panel)
    val headerBottomY = panelHeaderBottomY(header.size, facts.size)
    val warnings = panelPageWarnings(design, panel, overflowHint)
    val totalsHeight = distributionTotalsHeight(warnings.size)
    val rowCount = rows.size.coerceAtLeast(1)

    val minRequiredHeight =
        headerBottomY +
            PanelExportMetrics.DIST_HEADER_ROW_H +
            rowCount * PanelExportMetrics.DIST_MIN_ROW_H +
            totalsHeight +
            PanelExportMetrics.MARGIN
    val canvasHeightPt = maxOf(PanelExportMetrics.PAGE_H.toFloat(), ceil(minRequiredHeight))
    val available =
        canvasHeightPt -
            PanelExportMetrics.MARGIN -
            totalsHeight -
            headerBottomY -
            PanelExportMetrics.DIST_HEADER_ROW_H
    val rowHeight = (available / rowCount)
        .coerceIn(PanelExportMetrics.DIST_MIN_ROW_H, PanelExportMetrics.DIST_MAX_ROW_H)
    val fontSize = (rowHeight * 0.54f).coerceIn(5.8f, 8.5f)
    return DistributionPngLayout(
        rows = rows,
        warnings = warnings,
        headerBottomY = headerBottomY,
        totalsHeight = totalsHeight,
        canvasHeightPt = canvasHeightPt,
        rowHeight = rowHeight,
        fontSize = fontSize,
    )
}

/** Returns the logical canvas height in points for a PNG export of [panel] under [layout]. */
internal fun panelPngHeightPt(
    project: Project,
    design: ProjectDesign,
    panel: Panel,
    header: List<String>,
    layout: PanelExportLayout,
    overflowHint: String = "all are in the shared text",
): Float = when (layout) {
    PanelExportLayout.DISTRIBUTION_SINGLE -> planDistributionPng(project, design, panel, header, overflowHint).canvasHeightPt
    PanelExportLayout.BRANCH_STANDARD, PanelExportLayout.PANEL_DOOR -> PanelExportMetrics.PAGE_H.toFloat()
}
