package com.thedirepack.constructioncalc.feature.drawings

import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SheetTextTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun encodeAndDecodeRespectCoverageAndRejectInvalidOrLegacyV1Caches() {
        val complete = CachedPdfText(
            hasText = true,
            pages = mapOf(0 to "SHEET A101", 3 to "PANEL LP-1"),
            nextUncachedPage = null,
        )
        val encodedComplete = encodePdfTextCache(complete, maxCacheChars = 512)
        assertEquals(complete, decodePdfTextCache(encodedComplete, maxCacheChars = 512))

        val partial = CachedPdfText(
            hasText = true,
            pages = mapOf(0 to "ALPHA", 1 to "BETA"),
            nextUncachedPage = 2,
        )
        val encodedPartial = encodePdfTextCache(partial, maxCacheChars = 512)
        assertEquals(partial, decodePdfTextCache(encodedPartial, maxCacheChars = 512))

        // When pages exceed the budget, encoding truncates within maxCacheChars and records nextUncachedPage.
        val overBudget = CachedPdfText(
            hasText = true,
            pages = mapOf(
                0 to "FIRST " + "A".repeat(40),
                1 to "SECOND " + "B".repeat(40),
                2 to "THIRD " + "C".repeat(40),
            ),
            nextUncachedPage = null,
        )
        val tightBudget = 120
        val truncatedRaw = encodePdfTextCache(overBudget, maxCacheChars = tightBudget)
        assertTrue(truncatedRaw.length <= tightBudget)
        val decodedTruncated = decodePdfTextCache(truncatedRaw, maxCacheChars = tightBudget)!!
        assertEquals(true, decodedTruncated.hasText)
        assertEquals(1, decodedTruncated.nextUncachedPage)
        assertEquals(setOf(0), decodedTruncated.pages.keys)

        // Rejects corrupt, legacy unmarked V1, out-of-range page, and inconsistent empty/hasText combinations.
        assertNull(decodePdfTextCache("CC-PDF-TEXT-V1\t1\n0\tPAGE ZERO\n"))
        assertNull(decodePdfTextCache("CC-PDF-TEXT-V2\t1\n"))
        assertNull(decodePdfTextCache("CC-PDF-TEXT-V2\t2\t*\n"))
        assertNull(decodePdfTextCache("CC-PDF-TEXT-V2\t1\t-1\n"))
        assertNull(decodePdfTextCache("CC-PDF-TEXT-V2\t1\t1\n1\tOUT_OF_RANGE\n"))
        assertNull(decodePdfTextCache("CC-PDF-TEXT-V2\t0\t*\n0\tUNEXPECTED\n"))
        assertNull(decodePdfTextCache(encodedComplete, maxCacheChars = encodedComplete.length - 1))
    }

    @Test
    fun coldAndWarmSearchProduceIdenticalResultsWhenTextExceedsCacheBudgetAndMatchIsOnLastPage() = runBlocking {
        val pages = listOf(
            "COVER SHEET " + "X".repeat(60) + " COMMON_TOKEN",
            "FLOOR PLAN " + "Y".repeat(60),
            "POWER PLAN " + "Z".repeat(60),
            "ENLARGED DETAIL " + "W".repeat(60) + " COMMON_TOKEN FINAL_PANEL_NEEDLE",
        )
        val cacheFile = temp.newFile("text.v2")
        cacheFile.delete()
        val budget = 160

        val coldStarts = mutableListOf<Int>()
        suspend fun runSearch(query: String): PdfTextMatches = searchPdfTextWithCache(
            cache = cacheFile,
            fileExists = { true },
            query = query,
            maxCacheChars = budget,
            extractFromPage = { startPageIndex, onPage ->
                coldStarts.add(startPageIndex)
                for (page in startPageIndex until pages.size) {
                    onPage(page, pages[page])
                }
            },
        )

        // Cold search builds bounded prefix cache and still matches the last page.
        val coldLastOnly = runSearch("FINAL_PANEL_NEEDLE")
        assertEquals(PdfTextMatches(pages = setOf(3), status = null), coldLastOnly)
        assertEquals(listOf(0), coldStarts)
        assertTrue(cacheFile.isFile)
        val persistedText = cacheFile.readText()
        assertTrue(persistedText.length <= budget)
        val persisted = decodePdfTextCache(persistedText, maxCacheChars = budget)!!
        val expectedNextUncached = persisted.nextUncachedPage!!
        assertTrue("Expected partial cache with nextUncachedPage < last page, got $persisted", expectedNextUncached in 1 until pages.lastIndex)

        // Warm searches must match cold results identically and start extraction from nextUncachedPage.
        val queries = listOf("FINAL_PANEL_NEEDLE", "COMMON_TOKEN", "COVER SHEET", "NO_SUCH_MATCH")
        for (query in queries) {
            coldStarts.clear()
            val warm = runSearch(query)
            val coldDirect = searchPdfTextWithCache(
                cache = null,
                fileExists = { true },
                query = query,
                maxCacheChars = budget,
                extractFromPage = { startPageIndex, onPage ->
                    for (page in startPageIndex until pages.size) onPage(page, pages[page])
                },
            )
            assertEquals("Mismatch for query '$query'", coldDirect, warm)
            assertEquals(listOf(expectedNextUncached), coldStarts)
        }
    }

    @Test
    fun warmCompleteCacheSkipsPdfExtractionForSearchableAndBlankPdfs() = runBlocking {
        val searchablePages = listOf("SHEET E101", "SHEET E102 PANEL MDP")
        val searchableCache = temp.newFile("complete.text.v2").apply { delete() }
        var extractCalls = 0
        val cold = searchPdfTextWithCache(
            cache = searchableCache,
            fileExists = { true },
            query = "MDP",
            maxCacheChars = 1024,
            extractFromPage = { startPageIndex, onPage ->
                extractCalls++
                for (page in startPageIndex until searchablePages.size) onPage(page, searchablePages[page])
            },
        )
        assertEquals(PdfTextMatches(setOf(1), null), cold)
        assertEquals(1, extractCalls)
        assertNull(decodePdfTextCache(searchableCache.readText(), maxCacheChars = 1024)!!.nextUncachedPage)

        val warm = searchPdfTextWithCache(
            cache = searchableCache,
            fileExists = { true },
            query = "E101",
            maxCacheChars = 1024,
            extractFromPage = { _, _ -> throw AssertionError("Complete warm cache must not re-extract PDF") },
        )
        assertEquals(PdfTextMatches(setOf(0), null), warm)

        val blankCache = temp.newFile("blank.text.v2").apply { delete() }
        var blankExtractCalls = 0
        val coldBlank = searchPdfTextWithCache(
            cache = blankCache,
            fileExists = { true },
            query = "ANY",
            maxCacheChars = 1024,
            extractFromPage = { _, onPage ->
                blankExtractCalls++
                onPage(0, "   \n  ")
                onPage(1, "")
            },
        )
        assertEquals(1, blankExtractCalls)
        assertFalse(coldBlank.status.isNullOrBlank())
        assertEquals(emptySet<Int>(), coldBlank.pages)

        val warmBlank = searchPdfTextWithCache(
            cache = blankCache,
            fileExists = { true },
            query = "ANY",
            maxCacheChars = 1024,
            extractFromPage = { _, _ -> throw AssertionError("Blank warm cache must not re-extract PDF") },
        )
        assertEquals(coldBlank, warmBlank)
    }

    @Test
    fun pageZeroOverBudgetAndLegacyV1CacheOnDiskStillFindLastPage() = runBlocking {
        val hugePages = listOf(
            "PAGE0 " + "A".repeat(200),
            "PAGE1 LAST_PAGE_TAG",
        )
        val cache = temp.newFile("v2.cache").apply {
            writeText("CC-PDF-TEXT-V1\t1\n0\tPAGE0\n")
        }
        val tightBudget = 120

        val starts = mutableListOf<Int>()
        suspend fun search(q: String) = searchPdfTextWithCache(
            cache = cache,
            fileExists = { true },
            query = q,
            maxCacheChars = tightBudget,
            extractFromPage = { startPageIndex, onPage ->
                starts.add(startPageIndex)
                for (page in startPageIndex until hugePages.size) onPage(page, hugePages[page])
            },
        )

        // Legacy V1 cache is rejected/deleted, cold scan runs from 0 and finds page 1 despite page 0 overflowing budget.
        assertEquals(PdfTextMatches(setOf(1), null), search("LAST_PAGE_TAG"))
        assertEquals(listOf(0), starts)
        assertFalse(cache.exists())

        // Second search also scans from 0 cleanly and finds both page 0 and page 1.
        starts.clear()
        assertEquals(PdfTextMatches(setOf(0), null), search("PAGE0"))
        assertEquals(listOf(0), starts)
    }

    @Test
    fun searchPropagatesCancellationAndHandlesOutOfMemoryGracefully() = runBlocking {
        val cache = temp.newFile("oom.cache").apply { delete() }
        val oomResult = searchPdfTextWithCache(
            cache = cache,
            fileExists = { true },
            query = "MDP",
            maxCacheChars = 1024,
            extractFromPage = { _, _ -> throw OutOfMemoryError("oom") },
        )
        assertEquals(emptySet<Int>(), oomResult.pages)
        assertEquals("Not enough memory to search text in this PDF.", oomResult.status)
        assertFalse(cache.exists())

        var cancelled = false
        try {
            searchPdfTextWithCache(
                cache = cache,
                fileExists = { true },
                query = "MDP",
                maxCacheChars = 1024,
                extractFromPage = { _, _ -> throw CancellationException("cancelled") },
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    private fun registerStandardFont(page: PDPage, name: String, baseFont: String) {
        val resources = page.resources ?: PDResources().also { page.resources = it }
        val resDict = resources.cosObject
        val fonts = (resDict.getDictionaryObject(COSName.FONT) as? COSDictionary)
            ?: COSDictionary().also { resDict.setItem(COSName.FONT, it) }
        fonts.setItem(
            COSName.getPDFName(name),
            COSDictionary().apply {
                setItem(COSName.TYPE, COSName.FONT)
                setItem(COSName.SUBTYPE, COSName.TYPE1)
                setName(COSName.BASE_FONT, baseFont)
                setItem(COSName.ENCODING, COSName.WIN_ANSI_ENCODING)
            },
        )
    }

    @Suppress("DEPRECATION")
    private fun writePdfPage(
        name: String,
        mediaBox: PDRectangle = PDRectangle(0f, 0f, 600f, 400f),
        cropBox: PDRectangle = mediaBox,
        rotation: Int = 0,
        textBlocks: List<Triple<Float, Float, String>>,
    ): File {
        val file = temp.newFile(name)
        PDDocument().use { doc ->
            val page = PDPage(mediaBox).apply {
                this.rotation = rotation
                this.cropBox = cropBox
            }
            registerStandardFont(page, "F1", "Helvetica")
            doc.addPage(page)
            PDPageContentStream(doc, page).use { stream ->
                for ((x, y, rawCmd) in textBlocks) {
                    stream.appendRawCommands(String.format(Locale.US, "BT /F1 12 Tf %.2f %.2f Td %s ET\n", x, y, rawCmd))
                }
            }
            doc.save(file)
        }
        return file
    }

    @Test
    fun findPageTextHitsMatchesCaseInsensitiveMultipleHitsAndBounds() {
        val pdf = writePdfPage(
            name = "hits.pdf",
            textBlocks = listOf(
                Triple(60f, 320f, "(PANEL LP-1 NORTH) Tj"),
                Triple(260f, 180f, "[(panel) -500 (lp-1) -500 (south)] TJ"),
                Triple(60f, 80f, "(PANEL LP-2 EAST) Tj"),
            ),
        )

        val panelHits = findPageTextHits(pdf, pageIndex = 0, query = "  pAnEl  ")
        assertEquals(3, panelHits.size)
        for (hit in panelHits) {
            assertEquals(0, hit.page)
            assertTrue("Expected left < right for $hit", hit.left < hit.right)
            assertTrue("Expected top < bottom for $hit", hit.top < hit.bottom)
            assertTrue("Expected hit inside page width: $hit", hit.left >= 0.0 && hit.right <= 600.0)
            assertTrue("Expected hit inside page height: $hit", hit.top >= 0.0 && hit.bottom <= 400.0)
        }

        val lp1Hits = findPageTextHits(pdf, pageIndex = 0, query = "panel lp-1")
        assertEquals(2, lp1Hits.size)
        // First hit is near y=320 user-space -> top ≈ 400 - 320 = 80; second is near y=180 -> top ≈ 220.
        assertTrue(lp1Hits[0].top < lp1Hits[1].top)
        assertTrue(lp1Hits[1].left > 250.0)

        assertTrue(findPageTextHits(pdf, pageIndex = 0, query = "   ").isEmpty())
        assertTrue(findPageTextHits(pdf, pageIndex = 5, query = "panel").isEmpty())
        assertTrue(findPageTextHits(File(temp.root, "missing.pdf"), pageIndex = 0, query = "panel").isEmpty())
    }

    @Test
    fun findPageTextHitsRespectsCropBoxAndRotationAcrossAllOrientations() {
        val mediaBox = PDRectangle(0f, 0f, 700f, 500f)
        val cropBox = PDRectangle(50f, 80f, 500f, 300f) // ux in [0..500], uy in [0..300]
        // Place marker near user-space (cropBox.llx + 40, cropBox.lly + 30) -> (ux=40, uy=30)
        val tx = cropBox.lowerLeftX + 40f
        val ty = cropBox.lowerLeftY + 30f

        // 0 deg: disp (500 x 300), dispX ≈ 40, dispY ≈ 300 - 30 = 270 (bottom-left quadrant)
        val r0 = findPageTextHits(
            writePdfPage("r0.pdf", mediaBox, cropBox, rotation = 0, listOf(Triple(tx, ty, "(TARGET) Tj"))),
            0,
            "target",
        ).single()
        assertTrue("r0=$r0", r0.left in 38.0..45.0 && r0.bottom in 265.0..275.0)

        // 90 deg CW: disp (300 x 500), dispX = uy ≈ 30, dispY = ux ≈ 40 (top-left quadrant)
        val r90 = findPageTextHits(
            writePdfPage("r90.pdf", mediaBox, cropBox, rotation = 90, listOf(Triple(tx, ty, "(TARGET) Tj"))),
            0,
            "target",
        ).single()
        assertTrue("r90=$r90", r90.left in 15.0..35.0 && r90.top in 38.0..45.0)

        // 180 deg: disp (500 x 300), dispX = 500 - ux ≈ 460 (right), dispY = uy ≈ 30 (top-right quadrant)
        val r180 = findPageTextHits(
            writePdfPage("r180.pdf", mediaBox, cropBox, rotation = 180, listOf(Triple(tx, ty, "(TARGET) Tj"))),
            0,
            "target",
        ).single()
        assertTrue("r180=$r180", r180.right in 455.0..465.0 && r180.top in 25.0..45.0)

        // 270 deg CW: disp (300 x 500), dispX = 300 - uy ≈ 270 (right), dispY = 500 - ux ≈ 460 (bottom-right quadrant)
        val r270 = findPageTextHits(
            writePdfPage("r270.pdf", mediaBox, cropBox, rotation = 270, listOf(Triple(tx, ty, "(TARGET) Tj"))),
            0,
            "target",
        ).single()
        assertTrue("r270=$r270", r270.right in 265.0..285.0 && r270.bottom in 455.0..465.0)
    }
}
