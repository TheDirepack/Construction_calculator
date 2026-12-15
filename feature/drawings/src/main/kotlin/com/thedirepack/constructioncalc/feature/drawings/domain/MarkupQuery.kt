package com.thedirepack.constructioncalc.feature.drawings.domain

import com.thedirepack.constructioncalc.core.model.design.ScheduleCsv
import com.thedirepack.constructioncalc.core.model.PlanDrawing
import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.thedirepack.constructioncalc.core.model.PlanMarkStatus
import com.thedirepack.constructioncalc.core.measure.Quantity

/** One markup in the project-wide list: where it lives, and how it will be shown. */
data class MarkupListEntry(
    val drawingId: String,
    val drawingName: String,
    val mark: PlanMark,
    /** The measured value for a dimension mark, already formatted, or null when there is none. */
    val formattedMeasure: String? = null,
    val hasPhoto: Boolean = false,
)

/**
 * Which markups the list shows. An empty filter shows everything. Text matches a mark's text,
 * status note, status label, circuit and area tags and its drawing's name; [circuitTag] and
 * [areaTag] match the whole tag (ignoring case and surrounding spaces), the way the canvas stamps
 * them onto new marks.
 */
data class MarkupListFilter(
    val search: String = "",
    val kind: PlanMarkKind? = null,
    val status: PlanMarkStatus? = null,
    val circuitTag: String = "",
    val areaTag: String = "",
    val currentPageOnly: Boolean = false,
) {
    val isActive: Boolean
        get() = search.isNotBlank() || kind != null || status != null ||
            circuitTag.isNotBlank() || areaTag.isNotBlank() || currentPageOnly

    /** True when [entry] passes this filter. */
    fun accepts(entry: MarkupListEntry): Boolean {
        val mark = entry.mark
        if (kind != null && mark.kind != kind) return false
        if (status != null && mark.status != status) return false
        if (circuitTag.isNotBlank() && !mark.circuitTag.equals(circuitTag.trim(), ignoreCase = true)) return false
        if (areaTag.isNotBlank() && !mark.areaTag.equals(areaTag.trim(), ignoreCase = true)) return false
        val query = search.trim()
        if (query.isNotEmpty()) {
            val haystack = listOf(
                mark.text,
                mark.statusNote,
                mark.status.label,
                mark.circuitTag,
                mark.areaTag,
                mark.kind.name,
                entry.drawingName,
            ).joinToString("\n")
            if (!haystack.contains(query, ignoreCase = true)) return false
        }
        return true
    }
}

/** The order the markups list is shown in. */
enum class MarkupListSort { PAGE_ASC, STATUS, KIND, UPDATED_DESC }

/**
 * Filters and sorts every markup of every drawing into [MarkupListEntry]s.
 *
 * Pure: the caller supplies the formatted measured value for dimension marks (formatting needs the
 * user's unit settings, which live in the UI). Entries come back in a stable order — drawing order,
 * then page, then the mark's position in the drawing — so the list never reshuffles under a tap.
 */
fun queryMarkups(
    drawings: List<PlanDrawing>,
    filter: MarkupListFilter = MarkupListFilter(),
    sort: MarkupListSort = MarkupListSort.PAGE_ASC,
    currentPage: Int = 0,
    currentDrawingId: String? = null,
    formatMeasure: (PlanMark) -> String? = { null },
): List<MarkupListEntry> {
    // A matched markup plus where it came from, so the order is stable and testable.
    data class Ranked(val entry: MarkupListEntry, val drawingIndex: Int, val markIndex: Int)

    val ranked = ArrayList<Ranked>()
    drawings.forEachIndexed { drawingIndex, drawing ->
        drawing.marks.forEachIndexed { markIndex, mark ->
            val entry = MarkupListEntry(
                drawingId = drawing.id,
                drawingName = drawing.name,
                mark = mark,
                formattedMeasure = if (mark.kind == PlanMarkKind.DIMENSION) formatMeasure(mark) else null,
                hasPhoto = mark.photoSha256 != null,
            )
            if (filter.currentPageOnly && (mark.page != currentPage || (currentDrawingId != null && drawing.id != currentDrawingId))) {
                return@forEachIndexed
            }
            if (!filter.accepts(entry)) return@forEachIndexed
            ranked += Ranked(entry, drawingIndex, markIndex)
        }
    }
    // Drawing order, then page, then the mark's position in the drawing: the list never reshuffles
    // under a tap. Every sort keys off that order, because both Kotlin sorts are stable.
    val ordered = ranked.sortedWith(compareBy({ it.drawingIndex }, { it.entry.mark.page }, { it.markIndex }))
    return when (sort) {
        MarkupListSort.PAGE_ASC -> ordered.map { it.entry }
        MarkupListSort.STATUS -> ordered.sortedBy { it.entry.mark.status.ordinal }.map { it.entry }
        MarkupListSort.KIND -> ordered.sortedBy { it.entry.mark.kind.ordinal }.map { it.entry }
        // Most recently changed first; marks that never changed keep their page order at the end.
        MarkupListSort.UPDATED_DESC ->
            ordered.sortedByDescending { it.entry.mark.statusUpdatedAtEpochMs ?: Long.MIN_VALUE }.map { it.entry }
    }
}

/** A human label for a mark's kind, the way the lists and CSV show it. */
fun PlanMarkKind.label(): String = name.lowercase().replace('_', ' ').replaceFirstChar { it.titlecase() }

private const val CSV_CRLF = "\r\n"

private fun csvRow(vararg cells: String): String = cells.joinToString(",", transform = ScheduleCsv::escape)

/**
 * RFC-4180 CSV of the markups in [entries], one row per markup. The columns match what the
 * markups list shows, so an exported walk sheet reads back the same way: Drawing, Page, Kind,
 * Label/Text, Circuit, Area, Status, Status Note, Measured Value, Has Photo.
 */
fun exportMarkupsCsv(entries: List<MarkupListEntry>): String {
    val out = StringBuilder()
    out.append(
        csvRow(
            "Drawing",
            "Page",
            "Kind",
            "Label/Text",
            "Circuit",
            "Area",
            "Status",
            "Status Note",
            "Measured Value",
            "Has Photo",
        ),
    ).append(CSV_CRLF)
    for (entry in entries) {
        val mark = entry.mark
        out.append(
            csvRow(
                entry.drawingName,
                (mark.page + 1).toString(),
                mark.kind.label(),
                mark.text.trim(),
                mark.circuitTag.trim(),
                mark.areaTag.trim(),
                mark.status.label,
                mark.statusNote.trim(),
                entry.formattedMeasure.orEmpty(),
                if (entry.hasPhoto) "Yes" else "No",
            ),
        ).append(CSV_CRLF)
    }
    return out.toString()
}

/**
 * RFC-4180 CSV of a drawing's takeoff totals (measured lengths by page and label, counts, routes
 * sent to runs and saved paths), in the same shape as the takeoff dialog: Section, Item, Count,
 * Total.
 */
fun exportTakeoffCsv(
    takeoff: TakeoffSummary,
    format: (Quantity) -> String = { it.toString() },
): String {
    val out = StringBuilder()
    out.append(csvRow("Section", "Item", "Count", "Total")).append(CSV_CRLF)
    if (takeoff.sources.isNotEmpty()) {
        out.append(csvRow("Sheets", takeoff.sources.joinToString("; ") { it.label }, "", "")).append(CSV_CRLF)
    }
    if (takeoff.measuredCount > 0) {
        out.append(csvRow("Measured lengths", "All pages", takeoff.measuredCount.toString(), format(takeoff.measuredTotal))).append(CSV_CRLF)
        for ((page, group) in takeoff.byPage) {
            out.append(csvRow("Measured lengths", "Page ${page + 1}", group.count.toString(), format(group.total))).append(CSV_CRLF)
        }
    }
    for (group in takeoff.byLabel) {
        out.append(csvRow("By label", group.name, group.count.toString(), format(group.total))).append(CSV_CRLF)
    }
    if (takeoff.pathPolylineCount > 0) {
        out.append(csvRow("Saved paths", "Polylines", takeoff.pathPolylineCount.toString(), format(takeoff.pathPolylineTotal))).append(CSV_CRLF)
    }
    if (takeoff.pathPolygonCount > 0) {
        out.append(csvRow("Saved paths", "Areas", takeoff.pathPolygonCount.toString(), format(takeoff.pathPolygonArea))).append(CSV_CRLF)
        out.append(csvRow("Saved paths", "Area perimeter", takeoff.pathPolygonCount.toString(), format(takeoff.pathPolygonPerimeter))).append(CSV_CRLF)
    }
    for (symbol in takeoff.symbols) {
        val item = listOf(symbol.name, symbol.circuit.takeIf { it.isNotBlank() }, symbol.area.takeIf { it.isNotBlank() })
            .filterNotNull()
            .joinToString(" · ")
        out.append(csvRow("Counts", item, symbol.count.toString(), "")).append(CSV_CRLF)
    }
    if (takeoff.textNotes > 0) {
        out.append(csvRow("Counts", "Text notes", takeoff.textNotes.toString(), "")).append(CSV_CRLF)
    }
    if (takeoff.uncalibratedCount > 0) {
        out.append(csvRow("Excluded", "Measurements with no scale", takeoff.uncalibratedCount.toString(), "")).append(CSV_CRLF)
    }
    if (takeoff.pendingSymbols > 0) {
        out.append(csvRow("Excluded", "Symbols waiting for review", takeoff.pendingSymbols.toString(), "")).append(CSV_CRLF)
    }
    for (entry in takeoff.routes) {
        val item = listOf("Route", entry.route.circuitTag.takeIf { it.isNotBlank() }).filterNotNull().joinToString(" · ")
        val total = entry.current?.let { format(it) } ?: "Uncalibrated"
        out.append(csvRow("Routes sent to runs", item, "", "$total (sent ${format(entry.sent)})")).append(CSV_CRLF)
    }
    return out.toString()
}