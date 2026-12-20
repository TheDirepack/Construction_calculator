package com.thedirepack.constructioncalc.core.data

import com.thedirepack.constructioncalc.core.model.PlanDrawing
import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.thedirepack.constructioncalc.core.model.PlanMeasurement
import com.thedirepack.constructioncalc.core.model.PlanOverlayAlignment
import com.thedirepack.constructioncalc.core.model.PlanPath
import com.thedirepack.constructioncalc.core.model.PlanPoint
import com.thedirepack.constructioncalc.core.model.PlanReference
import com.thedirepack.constructioncalc.core.model.PlanRunRoute
import com.thedirepack.constructioncalc.core.model.PlanScaleMode
import com.thedirepack.constructioncalc.core.model.PlanSymbolPlacement
import com.thedirepack.constructioncalc.core.model.PlanZone
import com.thedirepack.constructioncalc.core.model.SheetRevision
import com.thedirepack.constructioncalc.core.model.stored
import com.thedirepack.constructioncalc.core.math.Rational
import com.thedirepack.constructioncalc.core.measure.Quantity
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.IOException

class PlanFilesImportTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun acceptsAPdfHeaderAtTheStartOrAfterLeadingJunk() {
        assertNull(PlanFiles.pdfHeaderProblem("%PDF-1.7\n%âãÏÓ".encodeToByteArray()))
        // Some generators put a few bytes (a BOM, a mail header) before the marker.
        assertNull(PlanFiles.pdfHeaderProblem(("﻿junk\r\n" + "%PDF-1.4").encodeToByteArray()))
        val late = ByteArray(1000) { ' '.code.toByte() } + "%PDF-1.5".encodeToByteArray()
        assertNull(PlanFiles.pdfHeaderProblem(late))
    }

    @Test fun rejectsEmptyFilesAndOtherFormats() {
        assertEquals("This file is empty.", PlanFiles.pdfHeaderProblem(ByteArray(0)))
        assertEquals("This file isn't a PDF.", PlanFiles.pdfHeaderProblem("<!doctype html><html>".encodeToByteArray()))
        assertEquals("This file isn't a PDF.", PlanFiles.pdfHeaderProblem(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())))
        // A marker past the first 1024 bytes doesn't count.
        val tooLate = ByteArray(1100) { ' '.code.toByte() } + "%PDF-1.5".encodeToByteArray()
        assertEquals("This file isn't a PDF.", PlanFiles.pdfHeaderProblem(tooLate))
        // Shorter than the marker.
        assertEquals("This file isn't a PDF.", PlanFiles.pdfHeaderProblem("%PD".encodeToByteArray()))
    }

    @Test fun readsTheHeadAcrossShortReads() {
        val data = ByteArray(3000) { (it % 251).toByte() }
        // A provider stream that hands back a few bytes at a time.
        val trickle = object : InputStream() {
            private val source = ByteArrayInputStream(data)
            override fun read(): Int = source.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = source.read(b, off, minOf(len, 7))
        }
        assertArrayEquals(data.copyOf(1024), trickle.readNBytesCompat(1024))
        assertArrayEquals(byteArrayOf(1, 2), ByteArrayInputStream(byteArrayOf(1, 2)).readNBytesCompat(1024))
    }

    @Test fun drawingJsonRoundTripsEveryDrawingField() {
        val first = PlanPoint(0.0, 0.0)
        val second = PlanPoint(600.0, 400.0)
        val drawing = PlanDrawing(
            name = "A101 - Floor Plan.pdf",
            sha256 = "a".repeat(64),
            zones = listOf(
                PlanZone(
                    name = "Detail A", page = 0, first = first, second = second,
                    preset = Quantity.inches(Rational.ONE).stored(),
                ),
            ),
            measurements = listOf(PlanMeasurement(page = 0, first = first, second = second, label = "Corridor")),
            marks = listOf(
                PlanMark(page = 0, kind = PlanMarkKind.TEXT, points = listOf(first), text = "Panel LP-1"),
                PlanMark(page = 0, kind = PlanMarkKind.SYMBOL, points = listOf(second), symbol = PlanSymbolPlacement(deviceId = "receptacle.duplex")),
            ),
            routes = listOf(PlanRunRoute(runId = "run-1", page = 0, points = listOf(first, second))),
            paths = listOf(PlanPath(page = 0, points = listOf(first, second, PlanPoint(600.0, 0.0)), closed = true)),
            sheetRevisions = mapOf(0 to SheetRevision("A101", "2", 1)),
            overlayAlignments = listOf(
                PlanOverlayAlignment(basePage = 0, otherDrawingId = "other", otherPage = 1),
            ),
            scaleLocked = true,
        )
        val restored = DrawingJson.decode(DrawingJson.encode(drawing))
        assertEquals(drawing, restored)
        // Encoding twice yields the same bytes, so exported drawing JSON is reproducible.
        assertEquals(DrawingJson.encode(drawing), DrawingJson.encode(restored))
    }

    @Test fun drawingJsonRejectsMissingPagesInTheMatchingPdf() {
        val drawing = PlanDrawing(name = "Plans", sha256 = "a".repeat(64))
        val first = PlanPoint(0.0, 0.0)
        val second = PlanPoint(1.0, 1.0)
        val points = listOf(first, second)
        val mark = PlanMark(page = 1, kind = PlanMarkKind.DETAIL_LINK, points = listOf(first), targetPage = 1)
        val zone = PlanZone(name = "Detail", page = 1, first = first, second = second)
        val reference = PlanReference(first, second, Quantity.inches(Rational.ONE).stored(), page = 2)
        val valid = drawing.copy(marks = listOf(mark))
        DrawingJson.validatePages(DrawingJson.decode(DrawingJson.encode(valid)), 2)
        DrawingJson.validatePages(drawing.copy(marks = listOf(mark.copy(targetPage = 5, targetDrawingId = "another"))), 2)

        val invalid = listOf(
            drawing.copy(marks = listOf(mark.copy(page = 2))),
            drawing.copy(marks = listOf(mark.copy(targetPage = 2, targetDrawingId = drawing.id))),
            drawing.copy(measurements = listOf(PlanMeasurement(page = 2, first = first, second = second))),
            drawing.copy(routes = listOf(PlanRunRoute(runId = "run", page = 2, points = points))),
            drawing.copy(paths = listOf(PlanPath(page = 2, points = points))),
            drawing.copy(zones = listOf(zone.copy(page = 2))),
            drawing.copy(zones = listOf(zone.copy(references = listOf(reference)))),
            drawing.copy(calibration = drawing.calibration.copy(references = listOf(reference))),
            drawing.copy(calibration = drawing.calibration.copy(pageModes = mapOf(2 to PlanScaleMode.UNIFORM))),
            drawing.copy(sheetRevisions = mapOf(2 to SheetRevision("A1", "1", 1))),
        )
        for (candidate in invalid) {
            val error = assertThrows(IOException::class.java) { DrawingJson.validatePages(candidate, 2) }
            assertTrue(error.message.orEmpty().endsWith("missing PDF page 3."))
        }
    }

    @Test fun storageMaintenanceRefCountsProtectionAndCleansOnlyStaleTemps() {
        val pdfHash = "a".repeat(64)
        val photoHash = "b".repeat(64)
        StorageMaintenance.protectPdf(pdfHash)
        StorageMaintenance.protectPdf(pdfHash)
        StorageMaintenance.protectPhoto(photoHash)
        try {
            assertTrue(pdfHash in StorageMaintenance.protectedPdfHashes())
            StorageMaintenance.unprotectPdf(pdfHash)
            assertTrue(pdfHash in StorageMaintenance.protectedPdfHashes())
            StorageMaintenance.unprotectPdf(pdfHash)
            assertFalse(pdfHash in StorageMaintenance.protectedPdfHashes())
            assertTrue(photoHash in StorageMaintenance.protectedPhotoHashes())
        } finally {
            StorageMaintenance.unprotectPhoto(photoHash)
        }
        assertFalse(photoHash in StorageMaintenance.protectedPhotoHashes())

        val filesDir = temp.newFolder("app-files")
        val cacheDir = temp.newFolder("app-cache")
        val processStart = 1_700_000_000_000L
        val oldTime = processStart - 10_000L
        val expiredExportTime = processStart - 25L * 60 * 60 * 1000L
        val freshExportTime = processStart - 5L * 60 * 1000L

        val oldPdfTmp = File(filesDir, "plan-pdfs/drawing-1.tmp").apply { parentFile!!.mkdirs(); writeText("x"); setLastModified(oldTime) }
        val keptPdf = File(filesDir, "plan-pdfs/$pdfHash.pdf").apply { writeText("ok"); setLastModified(oldTime) }
        val newPdfTmp = File(filesDir, "plan-pdfs/drawing-2.tmp").apply { writeText("live"); setLastModified(processStart + 1000L) }
        val oldOverlay = File(cacheDir, "plan-overlay-1.pdf").apply { writeText("ovl"); setLastModified(oldTime) }
        val freshExport = File(cacheDir, "plan-export-1.pdf").apply { writeText("export"); setLastModified(freshExportTime) }
        val staleExport = File(cacheDir, "plan-sheet-2.pdf").apply { writeText("old-export"); setLastModified(expiredExportTime) }
        val scratchFile = File(cacheDir, "pdfbox-scratch/tmp1.buf").apply { parentFile!!.mkdirs(); writeText("buf"); setLastModified(oldTime) }

        StorageMaintenance.cleanupStaleTemps(filesDir, cacheDir, processStartMs = processStart)

        assertFalse(oldPdfTmp.exists())
        assertTrue(keptPdf.isFile)
        assertTrue(newPdfTmp.isFile)
        assertFalse(oldOverlay.exists())
        assertTrue("Exports under 24h must survive for SAF Save", freshExport.isFile)
        assertFalse(staleExport.exists())
        assertFalse(scratchFile.exists())
    }

    @Test fun syncAnnotatedPdfInjectsIso32000DataLeavesSourceUntouchedAndGarbageCollects() {
        val source = temp.newFile("source-plan.pdf")
        PDDocument().use { doc ->
            doc.addPage(PDPage(PDRectangle(600f, 400f)))
            doc.save(source)
        }
        val originalBytes = source.readBytes()
        val annotatedDir = temp.newFolder("plan-annotated")
        val cacheDir = temp.newFolder("sync-cache")
        val drawing = PlanDrawing(
            id = "drawing-sync-1",
            name = "E101.pdf",
            sha256 = "a".repeat(64),
            marks = listOf(
                PlanMark(
                    page = 0,
                    kind = PlanMarkKind.TEXT,
                    points = listOf(PlanPoint(120.0, 140.0)),
                    text = "Panel LP-1",
                ),
            ),
            measurements = listOf(
                PlanMeasurement(
                    page = 0,
                    first = PlanPoint(50.0, 80.0),
                    second = PlanPoint(250.0, 80.0),
                    label = "Feeder",
                ),
            ),
            routes = listOf(
                PlanRunRoute(
                    runId = "run-1",
                    page = 0,
                    points = listOf(PlanPoint(40.0, 200.0), PlanPoint(180.0, 200.0)),
                    circuitTag = "Ckt 1",
                ),
            ),
        )

        val saved = PlanFiles.syncAnnotatedPdf(
            source = source,
            annotatedDir = annotatedDir,
            cacheDir = cacheDir,
            drawing = drawing,
            formatLength = { it.toString() },
            routeLabel = { "Home Run" },
            createdAtEpochMs = 1_700_000_000_000L,
        )
        assertTrue(saved.isFile)
        assertArrayEquals(originalBytes, source.readBytes())

        PDDocument.load(saved).use { doc ->
            val annots = doc.getPage(0).annotations
            assertEquals(3, annots.size)
            assertTrue(annots.all { it.cosObject.getString(COSName.T) == "Construction Calc" })
            assertTrue(annots.all { it.cosObject.getString(COSName.getPDFName("RC"))?.contains("ConstructionCalc:1.0") == true })
        }

        val imported = BluebeamPdfReader.read(saved)
        assertTrue(imported.marks.any { it.text.contains("Panel LP-1") })
        assertTrue(imported.dimensions.isNotEmpty())

        assertEquals(0, PlanFiles.garbageCollectAnnotated(annotatedDir, setOf(drawing.id)))
        assertTrue(saved.isFile)
        assertEquals(1, PlanFiles.garbageCollectAnnotated(annotatedDir, emptySet()))
        assertFalse(saved.exists())
    }
}
