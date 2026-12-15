package com.thedirepack.constructioncalc.feature.drawings.domain

import com.thedirepack.constructioncalc.core.math.Rational
import com.thedirepack.constructioncalc.core.measure.Quantity
import com.thedirepack.constructioncalc.core.model.PlanDrawing
import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.thedirepack.constructioncalc.core.model.PlanMarkStatus
import com.thedirepack.constructioncalc.core.model.PlanPoint
import com.thedirepack.constructioncalc.core.model.PlanSheetSource
import com.thedirepack.constructioncalc.core.model.Project
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The project-wide markups list: what the filter keeps, what order it comes back in, and what the
 * CSV writer emits (RFC-4180 escaping included, since a note like `He said "add 2" , right?` is an
 * ordinary field day note).
 */
class MarkupQueryTest {
    private val sha = "a".repeat(64)

    private fun drawing(id: String, name: String, marks: List<PlanMark>) =
        PlanDrawing(id = id, name = name, sha256 = sha, marks = marks)

    private fun mark(
        id: String,
        page: Int = 0,
        kind: PlanMarkKind = PlanMarkKind.TEXT,
        text: String = "",
        circuitTag: String = "",
        areaTag: String = "",
        status: PlanMarkStatus = PlanMarkStatus.OPEN,
        statusNote: String = "",
        updatedAt: Long? = null,
        photoSha256: String? = null,
    ) = PlanMark(
        id = id,
        page = page,
        kind = kind,
        points = listOf(PlanPoint(10.0, 20.0)),
        text = text,
        circuitTag = circuitTag,
        areaTag = areaTag,
        status = status,
        statusNote = statusNote,
        statusUpdatedAtEpochMs = updatedAt,
        photoSha256 = photoSha256,
    )

    private val project = Project.create("Job", 1L).copy(
        drawings = listOf(
            drawing(
                "d1",
                "Level 1.pdf",
                listOf(
                    mark("punch", text = "Punch before drywall", circuitTag = "5R4-B-36", areaTag = "Kitchen"),
                    mark("reloc", page = 1, text = "Relocate duplex", circuitTag = "5R4-B-36", status = PlanMarkStatus.RESOLVED,
                        statusNote = "Done by framers", updatedAt = 500L),
                    mark("cloud", page = 1, kind = PlanMarkKind.CLOUD, text = "", updatedAt = 100L),
                ),
            ),
            drawing(
                "d2",
                "Level 2.pdf",
                listOf(
                    mark("photo", kind = PlanMarkKind.PHOTO, text = "Panel as built", photoSha256 = "b".repeat(64), updatedAt = 900L),
                ),
            ),
        ),
    )

    private fun query(
        filter: MarkupListFilter = MarkupListFilter(),
        sort: MarkupListSort = MarkupListSort.PAGE_ASC,
        currentPage: Int = 0,
        currentDrawingId: String? = "d1",
    ) = queryMarkups(
        drawings = project.drawings,
        filter = filter,
        sort = sort,
        currentPage = currentPage,
        currentDrawingId = currentDrawingId,
        formatMeasure = { null },
    )

    @Test fun everythingMatchesWhenNothingIsFiltered() {
        val entries = query()
        assertEquals(4, entries.size)
        assertEquals(listOf("punch", "reloc", "cloud", "photo"), entries.map { it.mark.id })
        assertEquals("Level 1.pdf", entries.first().drawingName)
        assertTrue(entries.last().hasPhoto)
        assertFalse(entries.first().hasPhoto)
    }

    @Test fun searchMatchesTextTagsStatusNotesAndDrawingNames() {
        assertEquals(listOf("punch"), query(MarkupListFilter(search = "punch")).map { it.mark.id })
        assertEquals(listOf("reloc"), query(MarkupListFilter(search = "framers")).map { it.mark.id })
        assertEquals(listOf("punch", "reloc"), query(MarkupListFilter(search = "5R4-B-36")).map { it.mark.id })
        assertEquals(listOf("punch"), query(MarkupListFilter(search = "kitchen")).map { it.mark.id })
        assertEquals(listOf("reloc"), query(MarkupListFilter(search = "resolved")).map { it.mark.id })
        assertEquals(listOf("photo"), query(MarkupListFilter(search = "Level 2")).map { it.mark.id })
        assertTrue(query(MarkupListFilter(search = "nothing here")).isEmpty())
    }

    @Test fun searchIsCaseInsensitiveAndTrims() {
        assertEquals(listOf("punch"), query(MarkupListFilter(search = "  DRYWALL ")).map { it.mark.id })
    }

    @Test fun kindFilterKeepsOnlyThatKind() {
        assertEquals(listOf("punch", "reloc"), query(MarkupListFilter(kind = PlanMarkKind.TEXT)).map { it.mark.id })
        assertEquals(listOf("cloud"), query(MarkupListFilter(kind = PlanMarkKind.CLOUD)).map { it.mark.id })
        assertEquals(listOf("photo"), query(MarkupListFilter(kind = PlanMarkKind.PHOTO)).map { it.mark.id })
    }

    @Test fun statusFilterKeepsOnlyThatStatus() {
        assertTrue(query(MarkupListFilter(status = PlanMarkStatus.OPEN)).map { it.mark.id }.containsAll(listOf("punch", "cloud", "photo")))
        assertEquals(listOf("reloc"), query(MarkupListFilter(status = PlanMarkStatus.RESOLVED)).map { it.mark.id })
        assertTrue(query(MarkupListFilter(status = PlanMarkStatus.VERIFIED)).isEmpty())
    }

    @Test fun tagFiltersMatchTheWholeTagIgnoringCase() {
        assertEquals(listOf("punch", "reloc"), query(MarkupListFilter(circuitTag = "5r4-b-36")).map { it.mark.id })
        assertTrue(query(MarkupListFilter(circuitTag = "5R4")).isEmpty())
        assertEquals(listOf("punch"), query(MarkupListFilter(areaTag = "kitchen")).map { it.mark.id })
        assertTrue(query(MarkupListFilter(areaTag = "Mech")).isEmpty())
    }

    @Test fun currentPageOnlyKeepsTheCurrentSheetOfTheCurrentDrawing() {
        assertEquals(listOf("punch"), query(MarkupListFilter(currentPageOnly = true)).map { it.mark.id })
        assertEquals(listOf("reloc", "cloud"), query(MarkupListFilter(currentPageOnly = true), currentPage = 1).map { it.mark.id })
        // Page 1 of the second drawing has only "photo", and page 2 of d2 is empty.
        assertEquals(listOf("photo"), query(MarkupListFilter(currentPageOnly = true), currentPage = 0, currentDrawingId = "d2").map { it.mark.id })
        assertTrue(query(MarkupListFilter(currentPageOnly = true), currentPage = 1, currentDrawingId = "d2").isEmpty())
    }

    @Test fun sortingIsStableAndPredictable() {
        val byPage = query(sort = MarkupListSort.PAGE_ASC).map { it.mark.id }
        assertEquals(listOf("punch", "reloc", "cloud", "photo"), byPage)
        val byStatus = query(sort = MarkupListSort.STATUS).map { it.mark.id }
        assertEquals("Resolved sorts after Open", listOf("punch", "cloud", "photo", "reloc"), byStatus)
        val byKind = query(sort = MarkupListSort.KIND).map { it.mark.id }
        assertEquals("Text before cloud before photo", listOf("punch", "reloc", "cloud", "photo"), byKind)
        val byUpdated = query(sort = MarkupListSort.UPDATED_DESC).map { it.mark.id }
        assertEquals("Most recently changed first, never-changed last", listOf("photo", "reloc", "cloud", "punch"), byUpdated)
    }

    @Test fun isActiveReportsWhenAFilterWouldNarrowTheList() {
        assertTrue(MarkupListFilter(search = "x").isActive)
        assertTrue(MarkupListFilter(status = PlanMarkStatus.OPEN).isActive)
        assertTrue(MarkupListFilter(currentPageOnly = true).isActive)
        assertFalse(MarkupListFilter().isActive)
        assertFalse(MarkupListFilter(search = "   ").isActive)
    }

    @Test fun exportsEveryFilteredRowWithAllColumns() {
        val csv = exportMarkupsCsv(query(filter = MarkupListFilter(search = "punch")))
        val lines = csv.trim().lines()
        assertEquals("Drawing,Page,Kind,Label/Text,Circuit,Area,Status,Status Note,Measured Value,Has Photo", lines.first())
        assertEquals(
            "Level 1.pdf,1,Text,Punch before drywall,5R4-B-36,Kitchen,Open,,,No",
            lines.last(),
        )
    }

    @Test fun dimensionsCarryTheirFormattedMeasure() {
        val withMeasure = mark("dim", kind = PlanMarkKind.DIMENSION, text = "Chase")
        val drawings = listOf(drawing("dx", "D.pdf", listOf(withMeasure)))
        val entries = queryMarkups(drawings = drawings, formatMeasure = { "6'-4\"" })
        assertEquals("6'-4\"", entries.single().formattedMeasure)
        // Only dimensions ask for a measure, and the call is cheap.
        val other = queryMarkups(drawings = listOf(drawing("dx", "D.pdf", listOf(mark("t", text = "note")))), formatMeasure = { error("should not format") })
        assertNull(other.single().formattedMeasure)
    }

    @Test fun csvEscapesCommasQuotesAndNewlines() {
        val nasty = listOf(
            mark("a", text = "Add 2 conduit, 3/4\""),
            mark("b", text = "He said \"move it\",\nso we did"),
            mark("c", areaTag = "Room, A/B"),
        )
        val csv = exportMarkupsCsv(queryMarkups(drawings = listOf(drawing("d", "Nasty.pdf", nasty))))
        val rows = csv.split("\r\n").dropLastWhile { it.isEmpty() }
        assertEquals(4, rows.size)
        // A comma and a quote force quoting, and the quote doubles.
        assertEquals("Nasty.pdf,1,Text,\"Add 2 conduit, 3/4\"\"\",,,Open,,,No", rows[1])
        // A comma, a quote and a newline force quoting, and the newline stays inside the field.
        assertEquals("Nasty.pdf,1,Text,\"He said \"\"move it\"\",\nso we did\",,,Open,,,No", rows[2])
        assertEquals("Nasty.pdf,1,Text,,,\"Room, A/B\",Open,,,No", rows[3])
    }

    @Test fun takeoffCsvOutputsConsistentFourColumnRows() {
        val summary = TakeoffSummary(
            measuredCount = 2,
            measuredTotal = Quantity.feet(Rational.of(25)),
            byPage = listOf(0 to LengthGroup("Page 1", 2, Quantity.feet(Rational.of(25)))),
            byLabel = listOf(LengthGroup("Branch", 2, Quantity.feet(Rational.of(25)))),
            symbols = listOf(SymbolCount(name = "Duplex", count = 3, circuit = "C1", area = "Lab")),
            textNotes = 1,
            uncalibratedCount = 0,
            pendingSymbols = 1,
            routes = emptyList(),
            sources = listOf(PlanSheetSource(drawingId = "d1", sha256 = sha, page = 0, sheetId = "E1.01", revision = "A")),
        )
        val csv = exportTakeoffCsv(summary) { "25 ft" }
        val rows = csv.split("\r\n").dropLastWhile { it.isEmpty() }
        assertEquals("Section,Item,Count,Total", rows.first())
        assertTrue(rows.any { it == "Sheets,E1.01 · Rev A,," })
        assertTrue(rows.any { it == "Measured lengths,All pages,2,25 ft" })
        assertTrue(rows.any { it == "Counts,Duplex · C1 · Lab,3," })
        assertTrue(rows.any { it == "Excluded,Symbols waiting for review,1," })
    }

    @Test fun emptyCsvIsJustTheHeader() {
        assertEquals(
            "Drawing,Page,Kind,Label/Text,Circuit,Area,Status,Status Note,Measured Value,Has Photo\r\n",
            exportMarkupsCsv(emptyList()),
        )
    }
}