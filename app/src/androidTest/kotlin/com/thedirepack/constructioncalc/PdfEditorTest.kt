package com.thedirepack.constructioncalc

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.platform.app.InstrumentationRegistry
import com.thedirepack.constructioncalc.core.data.PlanFiles
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.hypot

class PdfEditorTest : AppUiTest() {
    @Test
    fun importsTwoPagesAndNavigatesInBothDirections() {
        importPlan()
        icon("Previous page").assertIsNotEnabled()
        icon("Next page").activate()
        awaitPage(2)
        icon("Next page").assertIsNotEnabled()
        icon("Previous page").activate()
        awaitPage(1)
        assertEquals(1, savedProject().drawings.size)
    }

    @Test
    fun markupUndoRedoPersistsAndRoundTripsThroughBothExports() {
        val source = importPlan()
        selectMarkup("More tools", "Text")
        tapPage(1)
        await(hasText("Place text"))
        compose.onNode(hasSetTextAction()).performTextReplacement("VERIFY FIELD ROUTE")
        click("Save")
        assertEquals("VERIFY FIELD ROUTE", savedProject().drawings.single().marks.single().text)

        icon("Next page").activate()
        awaitPage(2)
        selectMarkup("Text", "Rectangle")
        icon("Drawing page 2.", substring = true).performTouchInput {
            val halfSpan = Offset(width * 0.14f, height * 0.08f)
            swipe(center - halfSpan, center + halfSpan)
        }
        val marks = savedProject().drawings.single().marks
        assertEquals(listOf(PlanMarkKind.TEXT, PlanMarkKind.RECTANGLE), marks.map { it.kind })
        assertEquals(listOf(0, 1), marks.map { it.page })
        icon("Undo").activate()
        assertEquals(marks.take(1), savedProject().drawings.single().marks)
        icon("Redo").activate()
        assertEquals(marks, savedProject().drawings.single().marks)

        relaunch()
        openProject()
        click("Drawings · 1", scroll = true)
        click("Drawing.pdf")
        awaitPage(2)
        icon("Previous page").activate()
        awaitPage(1)
        assertEquals(marks, savedProject().drawings.single().marks)
        icon("More drawing options").activate()
        click("Page measurements and markups")
        compose.onNodeWithText("VERIFY FIELD ROUTE").assertIsDisplayed()
        click("Done")

        val annotated = export("Export whole PDF (searchable)", "annotated.pdf", "Annotated PDF saved.")
        PDFBoxResourceLoader.init(context)
        PDDocument.load(annotated).use { pdf ->
            assertEquals(2, pdf.numberOfPages)
            for ((index, expected) in listOf("FIELD PLAN NORTH", "FIELD PLAN EAST").withIndex()) {
                val page = pdf.getPage(index)
                assertEquals(index * 90, page.rotation)
                val text = PDFTextStripper().apply {
                    startPage = index + 1
                    endPage = index + 1
                }.getText(pdf)
                // PDFBox can insert line breaks between glyphs on a rotated page.
                assertTrue("Missing source text on page ${index + 1}: $text",
                    expected.filterNot(Char::isWhitespace) in text.filterNot(Char::isWhitespace))
                val resources = page.resources
                assertTrue("Missing annotation form on page ${index + 1}",
                    resources.xObjectNames.any { resources.getXObject(it) is PDFormXObject })
            }
        }
        val drawing = savedProject().drawings.single()
        assertTrue(source.readBytes().contentEquals(PlanFiles(context).file(drawing.sha256).readBytes()))

        val editable = export("Export drawing JSON", "editable.json", "Drawing JSON saved.")
        back()
        withDocumentResult(Intent.ACTION_OPEN_DOCUMENT, editable) { click("Import drawing JSON") }
        // "Drawing.pdf" is already in the project, so the import asks for a name first.
        await(hasText("Name imported drawing"))
        compose.onNode(hasSetTextAction() and hasText("Drawing (copy).pdf")).assertIsDisplayed()
        click("Save")
        awaitPage(1)
        val copies = savedProject().drawings
        assertEquals(2, copies.size)
        val copy = copies.last()
        assertEquals("Drawing (copy).pdf", copy.name)
        assertEquals(drawing, copy.copy(id = drawing.id, name = drawing.name))
    }

    @Test
    fun measuresAgainstAnArchitecturalScalePreset() {
        importPlan()
        icon("Scale status").activate()
        click("¼″ = 1′", scroll = true)
        click("Done")
        icon("Measure").performScrollTo().activate()
        placeSpan(1)

        compose.onNodeWithText("Published ✓", substring = true).assertIsDisplayed()
        val drawing = savedProject().drawings.single()
        val measurement = drawing.measurements.single()
        // A quarter inch on paper represents 12 inches on site. A paper inch is 72 points.
        val points = hypot(measurement.second.x - measurement.first.x, measurement.second.y - measurement.first.y)
        assertTrue(points > 10.0)
        val measuredInches = checkNotNull(drawing.length(measurement)).value.toDouble()
        assertEquals(points * 2 / 3, measuredInches, 0.01)
    }

    @Test
    fun badPdfAndBrokenDrawingJsonLeaveTheProjectEmpty() {
        openEmptyDrawings()
        val broken = File(fixtures, "broken.pdf").apply { writeText("Plain text, never a PDF") }
        withDocumentResult(Intent.ACTION_OPEN_DOCUMENT, broken) { click("Import PDF") }
        await(hasText("isn't a PDF", substring = true))
        compose.onNodeWithText("No PDFs in this project.").assertIsDisplayed()
        val malformed = File(fixtures, "broken.json").apply { writeText("{}") }
        withDocumentResult(Intent.ACTION_OPEN_DOCUMENT, malformed) { click("Import drawing JSON") }
        // The list stays empty and the picker becomes available again after the failed import.
        await(hasText("This is not a supported drawing JSON file."))
        compose.onNodeWithText("No PDFs in this project.").assertIsDisplayed()
        assertTrue(savedProject().drawings.isEmpty())
    }

    @Test
    fun scannedSheetSearchFallsBackToOcrWhenNoTextLayerExists() {
        openEmptyDrawings()
        val source = scannedPlan()
        withDocumentResult(Intent.ACTION_OPEN_DOCUMENT, source) { click("Import PDF") }
        await(hasText("1 page.", substring = true))
        click("Import")
        awaitPage(1)

        icon("Find in sheet").activate()
        compose.onNode(hasSetTextAction()).performTextReplacement("PANEL A1")
        compose.waitUntil(conditionDescription = "OCR search hit", timeoutMillis = 60_000) {
            compose.onAllNodes(hasText("1 / 1")).fetchSemanticsNodes().isNotEmpty()
        }
        await(hasText("Scanned text (OCR)", substring = true))
    }

    private fun scannedPlan(): File {
        val pageWidth = 612
        val pageHeight = 792
        val bitmap = Bitmap.createBitmap(1700, 2200, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 64f
            typeface = Typeface.DEFAULT_BOLD
        }
        canvas.drawText("PANEL A1", 150f, 500f, paint)
        canvas.drawText("CIRCUIT 12", 150f, 1100f, paint)
        val document = PdfDocument()
        val page = document.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, 1).create())
        page.canvas.drawBitmap(
            bitmap,
            null,
            RectF(0f, 0f, pageWidth.toFloat(), pageHeight.toFloat()),
            null,
        )
        document.finishPage(page)
        val file = File(fixtures, "scanned-plan.pdf")
        file.outputStream().use { document.writeTo(it) }
        document.close()
        bitmap.recycle()
        return file
    }

    private fun openEmptyDrawings() {
        createProject()
        click("Drawings · 0", scroll = true)
        compose.onNodeWithText("No PDFs in this project.").assertIsDisplayed()
    }

    private fun importPlan(): File {
        openEmptyDrawings()
        val source = File(fixtures, "field-plan.pdf")
        InstrumentationRegistry.getInstrumentation().context.assets
            .open(source.name).use { input -> source.outputStream().use { input.copyTo(it) } }
        withDocumentResult(Intent.ACTION_OPEN_DOCUMENT, source) { click("Import PDF") }
        await(hasText("2 pages.", substring = true))
        click("Import")
        awaitPage(1)
        return source
    }

    private fun export(menuEntry: String, name: String, message: String): File {
        val file = File(fixtures, name).apply { createNewFile() }
        icon("More drawing options").activate()
        withDocumentResult(Intent.ACTION_CREATE_DOCUMENT, file) { click(menuEntry) }
        await(hasText(message))
        return file
    }

    private fun awaitPage(page: Int) = await(hasContentDescription("Drawing page $page.", substring = true))

    private fun selectMarkup(menu: String, tool: String) {
        icon(menu).activate()
        click(tool)
    }

    private fun tapPage(page: Int) {
        icon("Drawing page $page.", substring = true).performTouchInput { click(center) }
    }

    private fun placeSpan(page: Int) {
        val canvas = icon("Drawing page $page.", substring = true)
        canvas.performTouchInput { click(center - Offset(width * 0.14f, 0f)) }
        canvas.performTouchInput { click(center + Offset(width * 0.14f, 0f)) }
    }
}
