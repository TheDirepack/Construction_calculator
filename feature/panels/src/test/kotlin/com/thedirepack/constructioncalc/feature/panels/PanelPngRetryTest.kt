package com.thedirepack.constructioncalc.feature.panels

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

class PanelPngRetryTest {

    private val pngSignature = byteArrayOf(
        0x89.toByte(),
        0x50,
        0x4E,
        0x47,
        0x0D,
        0x0A,
        0x1A,
        0x0A,
    )

    private fun countOccurrences(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return 0
        var count = 0
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            count++
        }
        return count
    }

    @Test fun writesCompletePayloadOnFirstScale() {
        val out = ByteArrayOutputStream()
        val expected = pngSignature + byteArrayOf(10, 20, 30, 40)
        val attemptedScales = mutableListOf<Float>()

        PanelPngRetry.writeWithFallback(out) { scale, buffer ->
            attemptedScales += scale
            buffer.write(expected)
        }

        assertEquals(listOf(PanelPngRetry.DEFAULT_SCALE), attemptedScales)
        assertArrayEquals(expected, out.toByteArray())
    }

    @Test fun oomAfterPartialWriteDoesNotLeakOrAppendIntoDestinationStream() {
        val out = ByteArrayOutputStream()
        val partialAttempt = pngSignature + byteArrayOf(1, 2, 3, 4)
        val completeAttempt = pngSignature + byteArrayOf(9, 8, 7, 6, 5)
        val attemptedScales = mutableListOf<Float>()

        PanelPngRetry.writeWithFallback(out) { scale, buffer ->
            attemptedScales += scale
            if (scale == PanelPngRetry.DEFAULT_SCALE) {
                buffer.write(partialAttempt)
                buffer.flush()
                throw OutOfMemoryError("Simulated OOM mid-PNG compression")
            }
            buffer.write(completeAttempt)
        }

        assertEquals(listOf(3f, 2f), attemptedScales)
        val written = out.toByteArray()
        assertArrayEquals(completeAttempt, written)
        assertEquals(1, countOccurrences(written, pngSignature))
    }

    @Test fun multiplePartialWriteOomsLeaveDestinationCleanUntilLowestScaleSucceeds() {
        val out = ByteArrayOutputStream()
        val lowestPayload = pngSignature + "lowest-scale-ok".encodeToByteArray()
        val attemptedScales = mutableListOf<Float>()

        PanelPngRetry.writeWithFallback(out) { scale, buffer ->
            attemptedScales += scale
            if (scale > 1f) {
                buffer.write(pngSignature + "partial-$scale".encodeToByteArray())
                throw OutOfMemoryError("OOM at scale $scale")
            }
            buffer.write(lowestPayload)
        }

        assertEquals(listOf(3f, 2f, 1.5f, 1f), attemptedScales)
        val written = out.toByteArray()
        assertArrayEquals(lowestPayload, written)
        assertEquals(1, countOccurrences(written, pngSignature))
    }

    @Test fun allScalesOomAfterPartialWritesLeavesDestinationEmptyAndThrowsIOException() {
        val out = ByteArrayOutputStream()
        val attemptedScales = mutableListOf<Float>()
        val finalOom = OutOfMemoryError("Final OOM at 1x")

        try {
            PanelPngRetry.writeWithFallback(out) { scale, buffer ->
                attemptedScales += scale
                buffer.write(pngSignature + byteArrayOf(scale.toInt().toByte()))
                if (scale == 1f) throw finalOom else throw OutOfMemoryError("OOM at $scale")
            }
            fail("Expected IOException when all fallback scales fail with OutOfMemoryError")
        } catch (error: IOException) {
            assertSame(finalOom, error.cause)
        }

        assertEquals(PanelPngRetry.FALLBACK_SCALES.toList(), attemptedScales)
        assertEquals(0, out.size())
    }

    @Test fun ioExceptionAfterPartialWriteDoesNotRetryOrTouchDestination() {
        val out = ByteArrayOutputStream()
        val attemptedScales = mutableListOf<Float>()
        val ioFailure = IOException("Encoder returned false after partial write")

        try {
            PanelPngRetry.writeWithFallback(out) { scale, buffer ->
                attemptedScales += scale
                buffer.write(pngSignature + byteArrayOf(42))
                throw ioFailure
            }
            fail("Expected IOException to propagate without fallback retry")
        } catch (error: IOException) {
            assertSame(ioFailure, error)
        }

        assertEquals(listOf(PanelPngRetry.DEFAULT_SCALE), attemptedScales)
        assertEquals(0, out.size())
    }

    @Test fun oomDuringDestinationCommitDoesNotRetryAndAppend() {
        val failingDest = object : OutputStream() {
            override fun write(b: Int) {
                throw OutOfMemoryError("Destination stream OOM during commit")
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                throw OutOfMemoryError("Destination stream OOM during bulk commit")
            }
        }
        var invocations = 0

        try {
            PanelPngRetry.writeWithFallback(failingDest) { _, buffer ->
                invocations++
                buffer.write(pngSignature + byteArrayOf(7, 7, 7))
            }
            fail("Expected OutOfMemoryError during destination commit to propagate")
        } catch (oom: OutOfMemoryError) {
            assertTrue(oom.message?.contains("commit") == true)
        }

        assertEquals(1, invocations)
    }
}
