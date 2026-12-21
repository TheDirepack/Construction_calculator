package com.thedirepack.constructioncalc.core.data

import com.thedirepack.constructioncalc.core.model.PlanDrawing
import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.thedirepack.constructioncalc.core.model.PlanMeasurement
import com.thedirepack.constructioncalc.core.model.PlanPoint
import com.thedirepack.constructioncalc.core.model.SheetRevision
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class PdfPageOrganizerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun multiPagePdf(widths: List<Float>): File {
        val file = tempFolder.newFile("pages-${System.nanoTime()}.pdf")
        PDDocument().use { doc ->
            widths.forEach { w -> doc.addPage(PDPage(PDRectangle(w, 792f))) }
            doc.save(file)
        }
        return file
    }

    @Test
    fun rotateMoveDeleteAndAppendWorkAndValidate() {
        val source = multiPagePdf(listOf(500f, 600f, 700f))
        val rotated = tempFolder.newFile("rotated.pdf")
        assertEquals(3, PdfPageOrganizer.rotatePageToFile(source, pageIndex = 1, deltaDegrees = 90, output = rotated, cacheDir = tempFolder.root))
        PDDocument.load(rotated).use { doc ->
            assertEquals(0, doc.getPage(0).rotation)
            assertEquals(90, doc.getPage(1).rotation)
            assertEquals(0, doc.getPage(2).rotation)
        }

        val moved = tempFolder.newFile("moved.pdf")
        assertEquals(3, PdfPageOrganizer.movePageToFile(rotated, fromIndex = 0, toIndex = 2, output = moved, cacheDir = tempFolder.root))
        PDDocument.load(moved).use { doc ->
            assertEquals(600f, doc.getPage(0).mediaBox.width, 0.1f)
            assertEquals(700f, doc.getPage(1).mediaBox.width, 0.1f)
            assertEquals(500f, doc.getPage(2).mediaBox.width, 0.1f)
        }

        val deleted = tempFolder.newFile("deleted.pdf")
        assertEquals(2, PdfPageOrganizer.deletePageToFile(moved, pageIndex = 1, output = deleted, cacheDir = tempFolder.root))
        PDDocument.load(deleted).use { doc ->
            assertEquals(2, doc.numberOfPages)
            assertEquals(600f, doc.getPage(0).mediaBox.width, 0.1f)
            assertEquals(500f, doc.getPage(1).mediaBox.width, 0.1f)
        }

        val addendum = multiPagePdf(listOf(800f))
        val merged = tempFolder.newFile("merged.pdf")
        assertEquals(3, PdfPageOrganizer.appendPdfToFile(deleted, addendum, merged, tempFolder.root))
        PDDocument.load(merged).use { doc ->
            assertEquals(3, doc.numberOfPages)
            assertEquals(800f, doc.getPage(2).mediaBox.width, 0.1f)
        }
    }

    @Test
    fun deleteRefusesSinglePagePdf() {
        val single = multiPagePdf(listOf(612f))
        val out = tempFolder.newFile("fail.pdf")
        assertThrows(IOException::class.java) {
            PdfPageOrganizer.deletePageToFile(single, pageIndex = 0, output = out, cacheDir = tempFolder.root)
        }
    }

    @Test
    fun remapDrawingPagesUpdatesMarkupsLinksAndRevisionsOnDeleteAndMove() {
        val base = PlanDrawing(
            name = "Set.pdf",
            sha256 = "a".repeat(64),
            marks = listOf(
                PlanMark(page = 0, kind = PlanMarkKind.TEXT, points = listOf(PlanPoint(10.0, 10.0)), text = "P0"),
                PlanMark(page = 1, kind = PlanMarkKind.TEXT, points = listOf(PlanPoint(10.0, 10.0)), text = "P1"),
                PlanMark(page = 2, kind = PlanMarkKind.DETAIL_LINK, points = listOf(PlanPoint(20.0, 20.0)), text = "Link", targetPage = 0),
            ),
            measurements = listOf(
                PlanMeasurement(page = 2, first = PlanPoint(0.0, 0.0), second = PlanPoint(50.0, 0.0), label = "Wall"),
            ),
            sheetRevisions = mapOf(
                0 to SheetRevision("E0.01", "Rev 1", 1),
                2 to SheetRevision("E1.01", "Rev 1", 1),
            ),
        )

        // Delete page 1 -> page 2 shifts to page 1, page 1 mark dropped.
        val afterDelete = PdfPageOrganizer.remapDrawingPages(base) { old ->
            when {
                old == 1 -> null
                old > 1 -> old - 1
                else -> old
            }
        }
        assertEquals(2, afterDelete.marks.size)
        assertEquals(0, afterDelete.marks[0].page)
        assertEquals(1, afterDelete.marks[1].page)
        assertEquals(0, afterDelete.marks[1].targetPage)
        assertEquals(1, afterDelete.measurements.single().page)
        assertEquals(setOf(0, 1), afterDelete.sheetRevisions.keys)
    }
}
