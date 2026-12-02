package com.thedirepack.constructioncalc.feature.drawings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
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
}
