package com.thedirepack.constructioncalc.feature.drawings

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SheetOcrTest {
    @get:Rule val temp = TemporaryFolder()

    private val page = OcrPage(
        page = 3,
        lines = listOf(
            OcrLine("PANEL LP-1A", left = 100.0, top = 200.0, right = 260.0, bottom = 220.0),
            OcrLine("LP-1A / LP-1A", left = 0.0, top = 300.0, right = 140.0, bottom = 320.0),
            OcrLine("  circuit   12  ", left = 50.0, top = 400.0, right = 170.0, bottom = 420.0),
            OcrLine("PANELA1", left = 20.0, top = 500.0, right = 160.0, bottom = 520.0),
        ),
    )

    @Test
    fun ocrHitsNormalizeWhitespaceMatchCaseInsensitivelyAndSplitRepeatedMatches() {
        val hits = findOcrTextHits(page, "lp-1a")
        assertEquals(3, hits.size)
        assertEquals(listOf(3, 3, 3), hits.map { it.page })
        assertEquals("LP-1A", hits[0].text)
        // Proportional horizontal span within the OCR line box.
        assertEquals(100.0 + 160.0 * 6.0 / 11.0, hits[0].left, 0.001)
        assertEquals(260.0, hits[0].right, 0.001)
        // Repeated occurrence on the second line gets its own box further right.
        assertEquals(0.0, hits[1].left, 0.001)
        assertTrue(hits[2].left > hits[1].left)
        assertTrue(hits[2].right > hits[1].right)

        val circuit = findOcrTextHits(page, "CIRCUIT 12")
        assertEquals(1, circuit.size)
        assertEquals(400.0, circuit.single().top, 0.001)
        assertEquals(420.0, circuit.single().bottom, 0.001)
        assertEquals(50.0, circuit.single().left, 0.001)
        assertEquals(170.0, circuit.single().right, 0.001)

        // OCR may drop spaces that the query has, or insert spaces the query does not.
        val droppedSpace = findOcrTextHits(page, "PANEL A1")
        assertEquals(listOf("PANELA1"), droppedSpace.map { it.text })
        assertEquals(20.0, droppedSpace.single().left, 0.001)
        assertEquals(160.0, droppedSpace.single().right, 0.001)
        assertEquals(listOf("circuit 12"), findOcrTextHits(page, "CIRCUIT12").map { it.text })

        assertTrue(findOcrTextHits(page, "GFI").isEmpty())
        assertTrue(findOcrTextHits(page, "   ").isEmpty())
    }

    @Test
    fun ocrCacheRoundTripsAndRejectsWrongPageOrVersion() {
        val dimensionedPage = page.copy(widthPoints = 3024.0, heightPoints = 2160.0)
        val encoded = encodeOcrCache(dimensionedPage)
        assertEquals(dimensionedPage, decodeOcrCache(encoded, expectedPage = 3))
        assertNull(decodeOcrCache(encoded, expectedPage = 4))
        assertNull(decodeOcrCache("not json", expectedPage = 3))
        assertNull(decodeOcrCache(encoded.replace("\"version\":2", "\"version\":1"), expectedPage = 3))
        assertNull(decodeOcrCache(encoded.replace("construction-calc/sheet-ocr", "other"), expectedPage = 3))
    }

    @Test
    fun detailedTextSearchReportsOnlyPagesWithEmbeddedText() = runBlocking {
        val pages = listOf("SHEET A101", "", "PANEL LP-1")
        val cache = temp.newFile("text.v2")
        cache.delete()

        suspend fun search(query: String): PdfTextSearchResult = searchPdfTextWithCacheDetailed(
            cache = cache,
            fileExists = { true },
            query = query,
            extractFromPage = { startPageIndex, onPage ->
                for (index in startPageIndex until pages.size) onPage(index, pages[index])
            },
        )

        val cold = search("LP-1")
        assertEquals(PdfTextMatches(pages = setOf(2)), cold.matches)
        assertEquals(setOf(0, 2), cold.textPages)
        assertTrue(cache.isFile)

        val warm = search("SHEET")
        assertEquals(PdfTextMatches(pages = setOf(0)), warm.matches)
        assertEquals(setOf(0, 2), warm.textPages)
    }

    @Test
    fun scannedOnlyPdfHasNoTextPagesSoBrowserCanOfferOcr() = runBlocking {
        val cache = File(temp.root, "scanned.v2")
        val result = searchPdfTextWithCacheDetailed(
            cache = cache,
            fileExists = { true },
            query = "PANEL",
            extractFromPage = { _, onPage -> onPage(0, ""); onPage(1, "   ") },
        )
        assertTrue(result.matches.pages.isEmpty())
        assertTrue(result.textPages.isEmpty())
        assertTrue(result.matches.status!!.contains("OCR"))
    }

    @Test
    fun titleBlockLabelFiltersBoilerplateAndGarbledCoverFragments() {
        val noisy = """
            PROJECT NO.
            80479.32
            ISSUE DATE
            08.28.26
            DRAWN BY
            Author
            CHECKED BY
            MO
            A1.51
        """.trimIndent()
        val label = titleBlockLabel(noisy)
        assertEquals("A1.51", label?.number)
        assertEquals("", label?.title)

        // Garbled vertical cover-page fragment with spaces must not match as a sheet number.
        assertNull(titleBlockLabel("ERIT ECT NO.804"))
    }
}
