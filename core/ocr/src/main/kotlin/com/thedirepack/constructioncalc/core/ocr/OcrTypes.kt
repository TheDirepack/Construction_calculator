package com.thedirepack.constructioncalc.core.ocr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Axis-aligned bounding box in target document/image coordinates (0,0 = top-left). */
data class OcrBox(
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
) {
    val width: Double get() = (right - left).coerceAtLeast(0.0)
    val height: Double get() = (bottom - top).coerceAtLeast(0.0)
    val centerX: Double get() = (left + right) * 0.5
    val centerY: Double get() = (top + bottom) * 0.5
}

/** One OCR-recognized line of text with its bounding box in image coordinates. */
data class OcrTextLine(
    val text: String,
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
) {
    val width: Double get() = (right - left).coerceAtLeast(0.0)
    val height: Double get() = (bottom - top).coerceAtLeast(0.0)
    val centerX: Double get() = (left + right) * 0.5
    val centerY: Double get() = (top + bottom) * 0.5
}

/** Output of recognizing text in an image or photo. */
data class OcrImageResult(
    val lines: List<OcrTextLine>,
    val width: Double,
    val height: Double,
    val deskewDegrees: Double = 0.0,
)

/**
 * Maps bounding boxes from a preprocessed/cropped/deskewed OCR bitmap back into target image or
 * page coordinates (0,0 = top-left).
 */
data class OcrCoordinateTransform(
    val scaleX: Double,
    val scaleY: Double,
    val targetWidth: Double,
    val targetHeight: Double,
    val originX: Double = 0.0,
    val originY: Double = 0.0,
    /** Rotation in degrees applied to the bitmap (OpenCV getRotationMatrix2D convention: +CCW). */
    val deskewDegrees: Double = 0.0,
    val pivotX: Double = 0.0,
    val pivotY: Double = 0.0,
) {
    fun mapBitmapBox(
        left: Double,
        top: Double,
        right: Double,
        bottom: Double,
    ): OcrBox? {
        if (scaleX <= 0.0 || scaleY <= 0.0 || right <= left || bottom <= top) return null
        val corners = arrayOf(
            left to top,
            right to top,
            right to bottom,
            left to bottom,
        )
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY

        val rotate = abs(deskewDegrees) > 1e-4
        val rad = deskewDegrees * PI / 180.0
        val cosT = if (rotate) cos(rad) else 1.0
        val sinT = if (rotate) sin(rad) else 0.0

        for ((bx, by) in corners) {
            val origX: Double
            val origY: Double
            if (rotate) {
                val dx = bx - pivotX
                val dy = by - pivotY
                origX = pivotX + dx * cosT - dy * sinT
                origY = pivotY + dx * sinT + dy * cosT
            } else {
                origX = bx
                origY = by
            }
            val px = (originX + origX / scaleX).coerceIn(0.0, targetWidth)
            val py = (originY + origY / scaleY).coerceIn(0.0, targetHeight)
            if (px < minX) minX = px
            if (py < minY) minY = py
            if (px > maxX) maxX = px
            if (py > maxY) maxY = py
        }
        if (!minX.isFinite() || maxX <= minX || maxY <= minY) return null
        return OcrBox(minX, minY, maxX, maxY)
    }
}

/**
 * Computes a consensus small-angle skew (in degrees, in `[-10, 10]`) from detected line segment
 * angles. Vertical lines are folded by ±90° so both horizontal and vertical grid lines vote.
 */
fun computeDominantSkewAngle(rawSegmentAnglesDegrees: List<Double>): Double {
    val folded = rawSegmentAnglesDegrees.mapNotNull { angle ->
        var a = angle % 180.0
        if (a > 90.0) a -= 180.0
        if (a < -90.0) a += 180.0
        val skew = when {
            a > 45.0 -> a - 90.0
            a < -45.0 -> a + 90.0
            else -> a
        }
        skew.takeIf { abs(it) <= 12.0 }
    }
    if (folded.size < 6) return 0.0
    val sorted = folded.sorted()
    val median = sorted[sorted.size / 2]
    val inliers = sorted.filter { abs(it - median) <= 1.5 }
    if (inliers.size < 6 || inliers.size < folded.size * 0.45) return 0.0
    val consensus = inliers[inliers.size / 2]
    return if (abs(consensus) in 0.7..10.0) consensus else 0.0
}
