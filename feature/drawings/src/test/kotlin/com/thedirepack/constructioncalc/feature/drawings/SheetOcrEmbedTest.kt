package com.thedirepack.constructioncalc.feature.drawings

import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SheetOcrEmbedTest {
    @get:Rule val temp = TemporaryFolder()

    private fun createHybridPdf(target: File): File {
        PDDocument().use { doc ->
            // Page 0: native vector text.
            val p0 = PDPage(PDRectangle(600f, 400f))
            doc.addPage(p0)
            PDPageContentStream(doc, p0).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 14f)
                cs.newLineAtOffset(40f, 320f)
                cs.showText("NATIVE VECTOR SHEET A101")
                cs.endText()
            }
            // Page 1: image-only / blank (no text layer).
            doc.addPage(PDPage(PDRectangle(600f, 400f)))
            doc.save(target)
        }
        return target
    }

    private fun createRotatedBlankPdf(target: File, rotation: Int): File {
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle(600f, 400f))
            page.rotation = rotation
            doc.addPage(page)
            doc.save(target)
        }
        return target
    }

    @Test
    fun embedsOcrAsSearchableTextLabeledAsOcrContentAndLeavesNativePagesUntouched() {
        val src = createHybridPdf(File(temp.root, "hybrid.pdf"))
        val before = inspectPdfOcrState(src)
        assertNotNull(before)
        assertFalse(before!!.ocrComplete)
        assertEquals(listOf(1), before.pagesNeedingOcr)
        assertTrue(before.ocrPages.isEmpty())

        val out = File(temp.root, "hybrid-ocr.pdf")
        val ocrPage = OcrPage(
            page = 1,
            widthPoints = 600.0,
            heightPoints = 400.0,
            lines = listOf(
                OcrLine("PANEL LP-1A", left = 100.0, top = 80.0, right = 240.0, bottom = 100.0),
                OcrLine("HEIGHT 12'-6\" AFF", left = 100.0, top = 140.0, right = 280.0, bottom = 160.0),
            ),
        )
        assertTrue(embedOcrIntoPdf(src, out, mapOf(1 to ocrPage)))

        val after = inspectPdfOcrState(out)
        assertNotNull(after)
        assertTrue(after!!.ocrComplete)
        assertTrue(after.pagesNeedingOcr.isEmpty())
        assertEquals(setOf(1), after.ocrPages)

        // Page 0 remains native vector text (not labeled as OCR content).
        val embedded0 = readEmbeddedPageText(out, 0)!!
        assertTrue(embedded0.text.contains("NATIVE VECTOR SHEET A101"))
        assertFalse(embedded0.isOcrContent)
        assertTrue(embedded0.documentOcrComplete)

        // Page 1 now has embedded searchable text labeled as OCR content, with accurate hit boxes.
        val embedded1 = readEmbeddedPageText(out, 1)!!
        assertTrue(embedded1.text.contains("PANEL LP-1A"))
        assertTrue(embedded1.text.contains("12'-6\""))
        assertTrue(embedded1.isOcrContent)
        assertTrue(embedded1.documentOcrComplete)

        val hits = findEmbeddedTextHits(embedded1, "PANEL LP-1A")
        assertEquals(1, hits.size)
        assertEquals(100.0, hits.single().left, 12.0)
        assertEquals(240.0, hits.single().right, 18.0)
        assertEquals(80.0, hits.single().top, 12.0)
        assertEquals(100.0, hits.single().bottom, 12.0)
    }

    @Test
    fun embeddedOcrTextPositionsAlignAcrossAllPageRotations() {
        for (rotation in listOf(0, 90, 180, 270)) {
            val src = createRotatedBlankPdf(File(temp.root, "rot-$rotation.pdf"), rotation)
            val out = File(temp.root, "rot-$rotation-ocr.pdf")
            val displayW = if (rotation == 90 || rotation == 270) 400.0 else 600.0
            val displayH = if (rotation == 90 || rotation == 270) 600.0 else 400.0
            val line = OcrLine("CIRCUIT 12", left = 80.0, top = 120.0, right = 220.0, bottom = 140.0)
            assertTrue(embedOcrIntoPdf(src, out, mapOf(0 to OcrPage(0, listOf(line), displayW, displayH))))

            val embedded = readEmbeddedPageText(out, 0)!!
            assertTrue("rotation=$rotation should be labeled OCR", embedded.isOcrContent)
            val hits = findEmbeddedTextHits(embedded, "CIRCUIT 12")
            assertEquals("rotation=$rotation hit count", 1, hits.size)
            val hit = hits.single()
            assertEquals("rotation=$rotation left", 80.0, hit.left, 16.0)
            assertEquals("rotation=$rotation right", 220.0, hit.right, 22.0)
            assertEquals("rotation=$rotation top", 120.0, hit.top, 16.0)
            assertEquals("rotation=$rotation bottom", 140.0, hit.bottom, 16.0)
        }
    }

    @Test
    fun idleDocumentOcrWaitsForIdleRunsOnceAndNeverRepeats() = runBlocking {
        val src = createHybridPdf(File(temp.root, "idle-src.pdf"))
        val storedFile = File(temp.root, "idle-stored.pdf")
        val idle = AtomicBoolean(false)
        val ocrCalls = mutableListOf<Int>()

        // Flip idle to true after a short delay to prove the background job waits while busy.
        val unblocker = launch {
            delay(60)
            assertTrue("OCR should not start while busy", ocrCalls.isEmpty())
            idle.set(true)
        }

        val newSha = embedDocumentOcrWhenIdle(
            source = src,
            cacheDir = temp.root,
            isIdle = { idle.get() },
            initialIdleDelayMs = 30L,
            interPageDelayMs = 0L,
            pollDelayMs = 15L,
            recognizePage = { pageIndex ->
                ocrCalls += pageIndex
                OcrPage(
                    page = pageIndex,
                    widthPoints = 600.0,
                    heightPoints = 400.0,
                    lines = listOf(OcrLine("PANEL MDP-1", 50.0, 50.0, 180.0, 70.0)),
                )
            },
            storeEmbeddedPdf = { embedded ->
                embedded.copyTo(storedFile, overwrite = true)
                "b".repeat(64)
            },
        )
        unblocker.join()

        assertEquals("b".repeat(64), newSha)
        // Only image-only page 1 was OCR'd; native page 0 was skipped.
        assertEquals(listOf(1), ocrCalls)
        assertTrue(storedFile.isFile)

        // Running again on the stored PDF must do ZERO OCR work.
        val secondRunCalls = mutableListOf<Int>()
        val secondResult = embedDocumentOcrWhenIdle(
            source = storedFile,
            cacheDir = temp.root,
            isIdle = { true },
            initialIdleDelayMs = 0L,
            interPageDelayMs = 0L,
            pollDelayMs = 10L,
            recognizePage = { pageIndex ->
                secondRunCalls += pageIndex
                OcrPage(pageIndex)
            },
            storeEmbeddedPdf = { "c".repeat(64) },
        )
        assertNull(secondResult)
        assertTrue("OCR must not re-run once embedded", secondRunCalls.isEmpty())
    }

    @Test
    fun pureNativeTextPdfIsSkippedWithoutRewriting() = runBlocking {
        val nativePdf = File(temp.root, "native-only.pdf")
        PDDocument().use { doc ->
            val p0 = PDPage(PDRectangle(600f, 400f))
            doc.addPage(p0)
            PDPageContentStream(doc, p0).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 12f)
                cs.newLineAtOffset(50f, 300f)
                cs.showText("SHEET E1.01 POWER PLAN")
                cs.endText()
            }
            doc.save(nativePdf)
        }
        var recognizeCalled = false
        var storeCalled = false
        val result = embedDocumentOcrWhenIdle(
            source = nativePdf,
            cacheDir = temp.root,
            isIdle = { true },
            initialIdleDelayMs = 0L,
            interPageDelayMs = 0L,
            pollDelayMs = 10L,
            recognizePage = { recognizeCalled = true; OcrPage(it) },
            storeEmbeddedPdf = { storeCalled = true; "d".repeat(64) },
        )
        assertNull(result)
        assertFalse(recognizeCalled)
        assertFalse(storeCalled)
    }
}
