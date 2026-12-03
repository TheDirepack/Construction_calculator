package com.thedirepack.constructioncalc.feature.panels

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlin.math.ceil

/**
 * Pure-Kotlin PNG fallback-scale helper that isolates each compression attempt in a temporary
 * buffer so an [OutOfMemoryError] after partial writes never corrupts or duplicates output in [out].
 */
internal object PanelPngRetry {
    const val DEFAULT_SCALE = 3f
    val FALLBACK_SCALES = floatArrayOf(DEFAULT_SCALE, 2f, 1.5f, 1f)

    /** Pixel canvas dimensions for [pageWidthPt] × [pageHeightPt] points at [scale]. */
    fun pngDimensionsPx(pageWidthPt: Float, pageHeightPt: Float, scale: Float): Pair<Int, Int> =
        ceil(pageWidthPt * scale).toInt().coerceAtLeast(1) to
            ceil(pageHeightPt * scale).toInt().coerceAtLeast(1)

    /**
     * Tries [scales] in descending order, passing a fresh [ByteArrayOutputStream] to [encodeAtScale]
     * on each attempt. Bytes are written to [out] only after an attempt finishes without error.
     */
    fun writeWithFallback(
        out: OutputStream,
        scales: FloatArray = FALLBACK_SCALES,
        encodeAtScale: (scale: Float, buffer: OutputStream) -> Unit,
    ) {
        var lastOom: OutOfMemoryError? = null
        var completed: ByteArrayOutputStream? = null
        for (scale in scales) {
            val attemptBuffer = ByteArrayOutputStream()
            try {
                encodeAtScale(scale, attemptBuffer)
                completed = attemptBuffer
                break
            } catch (oom: OutOfMemoryError) {
                lastOom = oom
            }
        }
        val payload = completed ?: throw IOException("Not enough memory to render the panel PNG.", lastOom)
        payload.writeTo(out)
        out.flush()
    }
}
