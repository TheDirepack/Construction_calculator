package com.thedirepack.constructioncalc.core.data

import com.thedirepack.constructioncalc.core.math.Rational
import com.thedirepack.constructioncalc.core.measure.Dimension
import com.thedirepack.constructioncalc.core.measure.Quantity
import com.thedirepack.constructioncalc.core.model.PlanCalibrationLayer
import com.thedirepack.constructioncalc.core.model.PlanDrawing
import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.thedirepack.constructioncalc.core.model.PlanMarkStatus
import com.thedirepack.constructioncalc.core.model.PlanMeasurement
import com.thedirepack.constructioncalc.core.model.PlanPath
import com.thedirepack.constructioncalc.core.model.PlanPoint
import com.thedirepack.constructioncalc.core.model.PlanReference
import com.thedirepack.constructioncalc.core.model.PlanRunRoute
import com.thedirepack.constructioncalc.core.model.PlanScaleMode
import com.thedirepack.constructioncalc.core.model.PlanZone
import com.thedirepack.constructioncalc.core.model.SheetRevision
import com.thedirepack.constructioncalc.core.model.StoredQuantity
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationUnknown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.math.abs

class PdfDrawingPersistenceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val dummySha = "a".repeat(64)

    private fun blankPdf(pages: Int = 2): File {
        val file = tempFolder.newFile("blank-${System.nanoTime()}.pdf")
        PDDocument().use { doc ->
            repeat(pages) { doc.addPage(PDPage(PDRectangle(612f, 792f))) }
            doc.save(file)
        }
        return file
    }

    private fun feet(value: Long): StoredQuantity =
        StoredQuantity.of(Quantity(Rational.of(value * 12L, 1L), Dimension.LENGTH))

    private fun formatLength(q: Quantity): String = "${"%.2f".format(q.value.toDouble() / 12.0)}'"

    private fun richDrawing(): PlanDrawing = PlanDrawing(
        name = "Floor Plan.pdf",
        sha256 = dummySha,
        calibration = PlanCalibrationLayer(
            references = listOf(
                PlanReference(PlanPoint(100.0, 100.0), PlanPoint(244.0, 100.0), feet(8), page = 0),
                PlanReference(PlanPoint(100.0, 100.0), PlanPoint(100.0, 244.0), feet(8), page = 0),
                PlanReference(PlanPoint(100.0, 100.0), PlanPoint(244.0, 244.0), StoredQuantity.of(Quantity(Rational.of(13576, 100), Dimension.LENGTH)), page = 0),
            ),
            mode = PlanScaleMode.AFFINE,
        ),
        zones = listOf(
            PlanZone(
                name = "Detail A",
                page = 0,
                first = PlanPoint(350.0, 400.0),
                second = PlanPoint(550.0, 600.0),
                preset = StoredQuantity.of(Quantity(Rational.of(1, 3), Dimension.LENGTH)),
            ),
        ),
        measurements = listOf(
            PlanMeasurement(
                page = 0,
                first = PlanPoint(120.0, 120.0),
                second = PlanPoint(264.0, 120.0),
                label = "Hallway",
            ),
        ),
        routes = listOf(
            PlanRunRoute(
                runId = "run-1",
                page = 0,
                points = listOf(PlanPoint(110.0, 150.0), PlanPoint(200.0, 150.0), PlanPoint(200.0, 250.0)),
                sentInches = 120.0,
                circuitTag = "L4A-12",
            ),
        ),
        paths = listOf(
            PlanPath(
                page = 0,
                points = listOf(PlanPoint(50.0, 50.0), PlanPoint(150.0, 50.0), PlanPoint(150.0, 150.0)),
                closed = true,
            ),
        ),
        marks = listOf(
            PlanMark(
                page = 0,
                kind = PlanMarkKind.CALLOUT,
                points = listOf(PlanPoint(180.0, 200.0), PlanPoint(280.0, 240.0)),
                text = "Check conduit stub",
                status = PlanMarkStatus.IN_PROGRESS,
                circuitTag = "L4A-12",
                areaTag = "North Wing",
            ),
        ),
        scaleLocked = true,
    )

    @Test
    fun fullRoundTripWritesStandardIso32000AndLosslessPieceInfo() {
        val source = blankPdf(pages = 2)
        val outFile = tempFolder.newFile("saved.pdf")
        val original = richDrawing()

        PDDocument.load(source).use { doc ->
            BluebeamPdfWriter.annotate(doc, original, ::formatLength)
            doc.save(outFile)
        }

        // Verify standard ISO 32000 structures exist in the saved PDF for external viewers.
        PDDocument.load(outFile).use { doc ->
            val page0 = doc.getPage(0)
            val annots = page0.annotations
            val intents = annots.mapNotNull { it.cosObject.getNameAsString(COSName.getPDFName("IT")) }
            assertTrue("Expected LineDimension for standalone measurement", "LineDimension" in intents)
            assertTrue("Expected PolyLineDimension for traced route", "PolyLineDimension" in intents)
            assertTrue("Expected PolygonDimension for area path", "PolygonDimension" in intents)
            assertTrue("Expected FreeTextCallout for callout mark", "FreeTextCallout" in intents)

            val vp = page0.cosObject.getCOSArray(COSName.getPDFName("VP"))
            assertNotNull("Expected /VP viewports on page 0", vp)
            val vpNames = (0 until vp!!.size()).mapNotNull {
                (vp.getObject(it) as? COSDictionary)?.getString(COSName.getPDFName("Name"))
            }
            assertTrue("Expected Page Scale viewport", "Page Scale" in vpNames)
            assertTrue("Expected Detail A zone viewport", "Detail A" in vpNames)

            // Page 1 should also get the document-wide Page Scale /VP viewport.
            val vp1 = doc.getPage(1).cosObject.getCOSArray(COSName.getPDFName("VP"))
            assertNotNull("Expected Page Scale /VP on page 1", vp1)
        }

        // Read back into a fresh drawing and assert 100% lossless restoration with zero duplication.
        val imported = BluebeamPdfReader.read(outFile, skipManagedWhenPieceInfoPresent = true)
        assertNotNull("Expected embedded Construction Calc PieceInfo", imported.embeddedState)
        assertTrue("Managed annotations should not duplicate into external marks", imported.marks.isEmpty())

        val restored = applyImportedPdfData(PlanDrawing(name = "Floor Plan.pdf", sha256 = dummySha), imported)
        assertEquals(PlanScaleMode.AFFINE, restored.calibration.mode)
        assertEquals(3, restored.calibration.references.size)
        assertEquals(1, restored.zones.size)
        assertEquals("Detail A", restored.zones.single().name)
        assertEquals(1, restored.measurements.size)
        assertEquals("Hallway", restored.measurements.single().label)
        assertEquals(1, restored.routes.size)
        assertEquals("L4A-12", restored.routes.single().circuitTag)
        assertEquals(1, restored.paths.size)
        assertEquals(1, restored.marks.size)
        assertEquals("L4A-12", restored.marks.single().circuitTag)
        assertEquals("North Wing", restored.marks.single().areaTag)
        assertTrue(restored.scaleLocked)
    }

    @Test
    fun repeatedSavesAreIdempotentAndPreserveThirdPartyAnnotations() {
        val pdfFile = blankPdf(pages = 1)
        // Add an unmanaged third-party annotation (as if created by Foxit or Acrobat).
        PDDocument.load(pdfFile).use { doc ->
            val ext = COSDictionary().apply {
                setName(COSName.TYPE, "Annot")
                setName(COSName.SUBTYPE, "FreeText")
                setItem(COSName.RECT, COSArray().apply {
                    add(COSFloat(40f)); add(COSFloat(40f)); add(COSFloat(160f)); add(COSFloat(90f))
                })
                setString(COSName.CONTENTS, "Foxit reviewer note")
            }
            doc.getPage(0).annotations = listOf(PDAnnotationUnknown(ext))
            doc.save(pdfFile)
        }

        val drawing = richDrawing()
        // Save twice in a row.
        repeat(2) {
            PDDocument.load(pdfFile).use { doc ->
                BluebeamPdfWriter.annotate(doc, drawing, ::formatLength)
                doc.save(pdfFile)
            }
        }

        val countAfterSecondSave = PDDocument.load(pdfFile).use { it.getPage(0).annotations.size }

        // Save a third time with all marks removed — managed marks must disappear, Foxit note must stay!
        val cleared = drawing.copy(marks = emptyList(), measurements = emptyList(), routes = emptyList(), paths = emptyList())
        PDDocument.load(pdfFile).use { doc ->
            BluebeamPdfWriter.annotate(doc, cleared, ::formatLength)
            doc.save(pdfFile)
        }

        PDDocument.load(pdfFile).use { doc ->
            val remaining = doc.getPage(0).annotations
            assertTrue("Expected earlier save to have > 1 annotation", countAfterSecondSave > 1)
            assertEquals("Only the unmanaged Foxit note should remain", 1, remaining.size)
            assertEquals("Foxit reviewer note", remaining.single().cosObject.getString(COSName.CONTENTS))
        }

        // Re-importing should restore cleared PieceInfo state AND still merge the unmanaged Foxit note.
        val imported = BluebeamPdfReader.read(pdfFile, skipManagedWhenPieceInfoPresent = true)
        val restored = applyImportedPdfData(PlanDrawing(name = "Floor Plan.pdf", sha256 = dummySha), imported)
        assertEquals(1, restored.marks.size)
        assertEquals("Foxit reviewer note", restored.marks.single().text)
    }

    @Test
    fun importsStandardIso32000ViewportScalesFromExternalPdf() {
        val pdfFile = blankPdf(pages = 1)
        // Build standard ISO 32000 /VP viewports without any Construction Calc /PieceInfo.
        // 1/4" = 1'-0" -> 1 pt (1/72 in) = 1/18 ft = 2/3 in.
        PDDocument.load(pdfFile).use { doc ->
            fun makeViewport(name: String, bbox: FloatArray, feetPerPt: Float): COSDictionary {
                val nf = COSDictionary().apply {
                    setName(COSName.TYPE, "NumberFormat")
                    setString(COSName.getPDFName("U"), "'")
                    setFloat(COSName.getPDFName("C"), feetPerPt)
                    setName(COSName.getPDFName("F"), "F")
                }
                val measure = COSDictionary().apply {
                    setName(COSName.TYPE, "Measure")
                    setName(COSName.SUBTYPE, "RL")
                    setItem(COSName.getPDFName("X"), COSArray().apply { add(nf) })
                }
                return COSDictionary().apply {
                    setName(COSName.TYPE, "Viewport")
                    setString(COSName.NAME, name)
                    setItem(COSName.getPDFName("BBox"), COSArray().apply { bbox.forEach { add(COSFloat(it)) } })
                    setItem(COSName.getPDFName("Measure"), measure)
                }
            }
            val vpArray = COSArray().apply {
                add(makeViewport("Architectural 1/4\"=1'", floatArrayOf(0f, 0f, 612f, 792f), 1f / 18f))
                add(makeViewport("Enlarged Detail 1/2\"=1'", floatArrayOf(300f, 100f, 550f, 350f), 1f / 36f))
            }
            doc.getPage(0).cosObject.setItem(COSName.getPDFName("VP"), vpArray)
            doc.save(pdfFile)
        }

        val imported = BluebeamPdfReader.read(pdfFile)
        assertEquals(2, imported.viewports.size)
        val restored = applyImportedPdfData(PlanDrawing(name = "External.pdf", sha256 = dummySha), imported)

        val pageFit = restored.calibration.fit(0)
        assertNotNull("Expected full-page /VP to calibrate drawing", pageFit)
        // 18 points at 1/4" = 1'-0" -> 12 inches (1 ft).
        val pageSpan = pageFit!!.distance(PlanPoint(100.0, 100.0), PlanPoint(118.0, 100.0)).value.toDouble()
        assertTrue("Expected ~12 in, got $pageSpan", abs(pageSpan - 12.0) < 0.05)

        assertEquals(1, restored.zones.size)
        val zoneFit = restored.zones.single().fit()
        assertNotNull("Expected sub-page /VP to create calibrated zone", zoneFit)
        // 36 points at 1/2" = 1'-0" -> 12 inches (1 ft).
        val zoneSpan = zoneFit!!.distance(PlanPoint(350.0, 500.0), PlanPoint(386.0, 500.0)).value.toDouble()
        assertTrue("Expected ~12 in in detail zone, got $zoneSpan", abs(zoneSpan - 12.0) < 0.05)
    }

    @Test
    fun stripManagedAnnotationsRemovesOnlyManagedOnes() {
        val clean = blankPdf(pages = 1)
        val strippedOut = File(tempFolder.root, "stripped.pdf")
        assertFalse(stripManagedAnnotations(clean, strippedOut, tempFolder.root))

        val saved = tempFolder.newFile("with-both.pdf")
        PDDocument.load(clean).use { doc ->
            val ext = COSDictionary().apply {
                setName(COSName.TYPE, "Annot")
                setName(COSName.SUBTYPE, "FreeText")
                setItem(COSName.RECT, COSArray().apply {
                    add(COSFloat(10f)); add(COSFloat(10f)); add(COSFloat(100f)); add(COSFloat(40f))
                })
                setString(COSName.CONTENTS, "External note")
            }
            doc.getPage(0).annotations = listOf(PDAnnotationUnknown(ext))
            BluebeamPdfWriter.annotate(doc, richDrawing(), ::formatLength)
            doc.save(saved)
        }

        assertTrue(stripManagedAnnotations(saved, strippedOut, tempFolder.root))
        PDDocument.load(strippedOut).use { doc ->
            val annots = doc.getPage(0).annotations
            assertEquals(1, annots.size)
            assertEquals("External note", annots.single().cosObject.getString(COSName.CONTENTS))
        }
    }

    @Test
    fun saveDeleteAndReloadRestoresEveryFieldExactly() {
        val originalSource = blankPdf(pages = 2)
        val exportedPdf = tempFolder.newFile("exported-full.pdf")
        val original = richDrawing().copy(
            calibration = richDrawing().calibration.copy(
                pageModes = mapOf(1 to PlanScaleMode.DISTORTED),
            ),
            sheetRevisions = mapOf(
                0 to SheetRevision(sheetId = "E1.01", revision = "Rev 2", issueOrder = 2),
            ),
        )

        PDDocument.load(originalSource).use { doc ->
            BluebeamPdfWriter.annotate(doc, original, ::formatLength)
            doc.save(exportedPdf)
        }
        verifyWrittenPdf(
            candidate = exportedPdf,
            expectedPageCount = 2,
            cacheDir = tempFolder.root,
            expectPieceInfo = true,
        )

        // Delete the original PDF completely so reload can only come from the saved PDF.
        assertTrue(originalSource.delete())
        assertFalse(originalSource.exists())

        // Reload from scratch (same flow as PlanFiles.import).
        val imported = BluebeamPdfReader.read(exportedPdf, skipManagedWhenPieceInfoPresent = true)
        val reloaded = applyImportedPdfData(
            PlanDrawing(name = "Reloaded.pdf", sha256 = "b".repeat(64)),
            imported,
        )

        assertEquals(original.calibration, reloaded.calibration)
        assertEquals(original.zones, reloaded.zones)
        assertEquals(original.measurements, reloaded.measurements)
        assertEquals(original.routes, reloaded.routes)
        assertEquals(original.paths, reloaded.paths)
        assertEquals(original.marks, reloaded.marks)
        assertEquals(original.sheetRevisions, reloaded.sheetRevisions)
        assertEquals(original.scaleLocked, reloaded.scaleLocked)
    }

    @Test
    fun verifyWrittenPdfRejectsTruncatedEmptyAndCorruptFiles() {
        val cache = tempFolder.root

        // 1. Empty file
        val empty = tempFolder.newFile("empty.pdf")
        assertThrows(IOException::class.java) {
            verifyWrittenPdf(empty, expectedPageCount = 1, cacheDir = cache, expectPieceInfo = false)
        }

        // 2. Garbage non-PDF file
        val garbage = tempFolder.newFile("garbage.pdf").apply { writeText("not a pdf at all") }
        assertThrows(IOException::class.java) {
            verifyWrittenPdf(garbage, expectedPageCount = 1, cacheDir = cache, expectPieceInfo = false)
        }

        // 3. Valid PDF truncated mid-write (missing %%EOF)
        val valid = blankPdf(pages = 2)
        val raw = valid.readBytes()
        val truncated = tempFolder.newFile("truncated.pdf").apply {
            writeBytes(raw.copyOf(raw.size / 2))
        }
        assertThrows(IOException::class.java) {
            verifyWrittenPdf(truncated, expectedPageCount = 2, cacheDir = cache, expectPieceInfo = false)
        }

        // 4. Page count mismatch
        assertThrows(IOException::class.java) {
            verifyWrittenPdf(valid, expectedPageCount = 3, cacheDir = cache, expectPieceInfo = false)
        }

        // 5. Missing /PieceInfo when expected
        assertThrows(IOException::class.java) {
            verifyWrittenPdf(valid, expectedPageCount = 2, cacheDir = cache, expectPieceInfo = true)
        }
    }

    @Test
    fun ensureEnoughDiskSpaceRejectsExcessiveRequirement() {
        assertThrows(IOException::class.java) {
            ensureEnoughDiskSpace(Long.MAX_VALUE / 4, tempFolder.root)
        }
    }

    @Test
    fun cleanupOrphanedPdfSaveTempsDeletesOnlyStaleTemps() {
        val now = System.currentTimeMillis()
        val staleSave = File(tempFolder.root, "cc-pdf-save-stale.pdf").apply {
            writeText("partial")
            setLastModified(now - 10L * 60 * 1000)
        }
        val activeSave = File(tempFolder.root, "cc-pdf-save-active.pdf").apply {
            writeText("in-progress")
            setLastModified(now)
        }
        val renderDir = File(tempFolder.root, "plan-render-base").apply { mkdirs() }
        val staleStrip = File(renderDir, ".strip-old.tmp").apply {
            writeText("partial")
            setLastModified(now - 10L * 60 * 1000)
        }
        val keepBase = File(renderDir, "${"a".repeat(64)}.pdf").apply {
            writeText("good-base")
            setLastModified(now - 10L * 60 * 1000)
        }

        val deleted = cleanupOrphanedPdfSaveTemps(tempFolder.root, nowMs = now)
        assertEquals(2, deleted)
        assertFalse(staleSave.exists())
        assertFalse(staleStrip.exists())
        assertTrue(activeSave.exists())
        assertTrue(keepBase.exists())
    }
}
