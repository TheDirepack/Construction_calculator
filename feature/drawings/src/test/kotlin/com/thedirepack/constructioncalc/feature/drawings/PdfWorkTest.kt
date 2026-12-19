package com.thedirepack.constructioncalc.feature.drawings

import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PdfWorkTest {
    @Test
    fun pageChangeDropsQueuedRenderAndLetsActiveRenderFinish() = runBlocking {
        val activeStarted = CompletableDeferred<Unit>()
        val finishActive = CountDownLatch(1)
        val active = async {
            PdfWork.render {
                activeStarted.complete(Unit)
                check(finishActive.await(10, TimeUnit.SECONDS))
            }
        }

        try {
            withTimeout(5_000) { activeStarted.await() }
            val obsolete = launch(start = CoroutineStart.UNDISPATCHED) {
                PdfWork.render { fail("A render for a skipped page started") }
            }
            obsolete.cancelAndJoin()

            val latest = async(start = CoroutineStart.UNDISPATCHED) { PdfWork.render { 16 } }
            assertFalse(latest.isCompleted)
            finishActive.countDown()
            withTimeout(5_000) { active.await() }
            assertEquals(16, withTimeout(5_000) { latest.await() })
        } finally {
            finishActive.countDown()
        }
    }

    @Test
    fun probePdfPageCountHandlesSuccessFailureOomAndCancellation() = runBlocking {
        val dummyFile = File("sample.pdf")

        var oomTrimCalls = 0
        val loaded = probePdfPageCount(
            file = dummyFile,
            countPages = { 12 },
            onOutOfMemory = { oomTrimCalls++ },
        )
        assertEquals(PageCountResult.Loaded(12), loaded)
        assertEquals(0, oomTrimCalls)

        assertEquals(
            PageCountResult.Failed,
            probePdfPageCount(dummyFile, countPages = { 0 }, onOutOfMemory = { oomTrimCalls++ }),
        )
        assertEquals(
            PageCountResult.Failed,
            probePdfPageCount(dummyFile, countPages = { -3 }, onOutOfMemory = { oomTrimCalls++ }),
        )
        assertEquals(
            PageCountResult.Failed,
            probePdfPageCount(dummyFile, countPages = { throw IOException("bad pdf") }, onOutOfMemory = { oomTrimCalls++ }),
        )
        assertEquals(
            PageCountResult.Failed,
            probePdfPageCount(dummyFile, countPages = { throw SecurityException("locked") }, onOutOfMemory = { oomTrimCalls++ }),
        )
        assertEquals(0, oomTrimCalls)

        val oomResult = probePdfPageCount(
            file = dummyFile,
            countPages = { throw OutOfMemoryError("oom") },
            onOutOfMemory = { oomTrimCalls++ },
        )
        assertEquals(PageCountResult.OutOfMemory, oomResult)
        assertEquals(1, oomTrimCalls)

        var cancelled = false
        try {
            probePdfPageCount(
                file = dummyFile,
                countPages = { throw CancellationException("cancelled") },
                onOutOfMemory = { oomTrimCalls++ },
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(1, oomTrimCalls)
    }

    @Test fun countingPagesTakesTheRenderLockSoNativePdfOpensNeverRace() = runBlocking {
        val activeStarted = CompletableDeferred<Unit>()
        val finishActive = CountDownLatch(1)
        val active = async {
            PdfWork.render {
                activeStarted.complete(Unit)
                check(finishActive.await(10, TimeUnit.SECONDS))
            }
        }
        try {
            withTimeout(5_000) { activeStarted.await() }
            val counted = AtomicInteger(0)
            // Counting opens a PdfRenderer of its own: while a render holds the lock it must wait
            // rather than open a second one beside it.
            val probe = async(start = CoroutineStart.UNDISPATCHED) {
                probePdfPageCount(File("sample.pdf"), countPages = { counted.incrementAndGet(); 9 })
            }
            var waited = 0L
            while (counted.get() == 0 && waited < 100L) {
                delay(5)
                waited += 5
            }
            assertEquals("The page count waited for the render to finish", 0, counted.get())

            finishActive.countDown()
            withTimeout(5_000) { active.await() }
            assertEquals(PageCountResult.Loaded(9), withTimeout(5_000) { probe.await() })
            assertEquals(1, counted.get())
        } finally {
            finishActive.countDown()
        }
    }
}
