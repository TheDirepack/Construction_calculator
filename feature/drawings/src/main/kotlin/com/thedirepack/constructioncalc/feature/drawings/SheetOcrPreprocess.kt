package com.thedirepack.constructioncalc.feature.drawings

import android.graphics.Bitmap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

internal data class OcrBox(
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
)

/**
 * Maps bounding boxes from a preprocessed/cropped/deskewed OCR bitmap back into rendered PDF page
 * points (0,0 = top-left of the displayed page).
 */
internal data class OcrCoordinateTransform(
    val scaleX: Double,
    val scaleY: Double,
    val pageWidthPoints: Double,
    val pageHeightPoints: Double,
    val originXPoints: Double = 0.0,
    val originYPoints: Double = 0.0,
    /** Rotation in degrees applied to the bitmap (OpenCV getRotationMatrix2D convention: +CCW). */
    val deskewDegrees: Double = 0.0,
    val pivotX: Double = 0.0,
    val pivotY: Double = 0.0,
) {
    fun mapBitmapBoxToPage(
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
        // OpenCV getRotationMatrix2D(+theta) rotates image content CCW in screen coords (y-down):
        //   x' = cx + (x - cx)*cos(t) + (y - cy)*sin(t)
        //   y' = cy - (x - cx)*sin(t) + (y - cy)*cos(t)
        // Its inverse maps (x', y') back to the original unrotated bitmap:
        //   x  = cx + (x' - cx)*cos(t) - (y' - cy)*sin(t)
        //   y  = cy + (x' - cx)*sin(t) + (y' - cy)*cos(t)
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
            val px = (originXPoints + origX / scaleX).coerceIn(0.0, pageWidthPoints)
            val py = (originYPoints + origY / scaleY).coerceIn(0.0, pageHeightPoints)
            if (px < minX) minX = px
            if (py < minY) minY = py
            if (px > maxX) maxX = px
            if (py > maxY) maxY = py
        }
        if (!minX.isFinite() || maxX <= minX || maxY <= minY) return null
        return OcrBox(minX, minY, maxX, maxY)
    }
}

internal data class PreprocessedOcrBitmap(
    val bitmap: Bitmap,
    val transform: OcrCoordinateTransform,
    /** True when [bitmap] is a newly allocated bitmap that the caller should recycle. */
    val ownsBitmap: Boolean,
)

/**
 * Computes a consensus small-angle skew (in degrees, in `[-10, 10]`) from detected line segment
 * angles. Vertical lines are folded by ±90° so both horizontal and vertical plan/grid lines vote.
 * Returns `0.0` when there is insufficient consensus or the skew is negligible (< 0.7°).
 */
internal fun computeDominantSkewAngle(rawSegmentAnglesDegrees: List<Double>): Double {
    val folded = rawSegmentAnglesDegrees.mapNotNull { angle ->
        var a = angle % 180.0
        if (a > 90.0) a -= 180.0
        if (a < -90.0) a += 180.0
        // Fold near-vertical lines into near-horizontal skew space.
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

@Volatile
private var ocrOpenCvReady: Boolean = false

private fun ensureOcrOpenCvLoaded(): Boolean {
    if (ocrOpenCvReady) return true
    return runCatching {
        val loaded = OpenCVLoader.initLocal()
        if (loaded) ocrOpenCvReady = true
        loaded
    }.getOrDefault(false)
}

/**
 * Enhances a rendered scanned sheet bitmap for on-device ML Kit OCR:
 * - Adaptive illumination normalization + gentle CLAHE + unsharp mask when the scan has uneven
 *   lighting, shadows, or low contrast (leaves already crisp white-background scans intact).
 * - Small-angle deskew (0.7°–10°) when dominant horizontal/vertical plan lines show consensus,
 *   returning an [OcrCoordinateTransform] that maps recognized boxes back to original page points.
 *
 * Falls back safely to the original bitmap if OpenCV is unavailable or memory is tight.
 */
internal fun preprocessBitmapForOcr(
    source: Bitmap,
    baseTransform: OcrCoordinateTransform,
): PreprocessedOcrBitmap {
    if (source.width < 32 || source.height < 32 || !ensureOcrOpenCvLoaded()) {
        return PreprocessedOcrBitmap(source, baseTransform, ownsBitmap = false)
    }

    val rgba = Mat()
    val gray = Mat()
    val small = Mat()
    var workingGray: Mat? = null
    var deskewed: Mat? = null
    var outRgba: Mat? = null
    try {
        Utils.bitmapToMat(source, rgba)
        Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)

        // Downsample for fast illumination & skew analysis.
        val analysisScale = min(1.0, 960.0 / max(gray.cols(), gray.rows()))
        val smallW = max(16, (gray.cols() * analysisScale).roundToInt())
        val smallH = max(16, (gray.rows() * analysisScale).roundToInt())
        Imgproc.resize(gray, small, Size(smallW.toDouble(), smallH.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)

        val needsIlluminationFix = needsIlluminationNormalization(small)
        val skewAngle = estimateSkewFromGray(small)
        if (!needsIlluminationFix && skewAngle == 0.0) {
            return PreprocessedOcrBitmap(source, baseTransform, ownsBitmap = false)
        }

        val enhanced = if (needsIlluminationFix) {
            normalizeIlluminationAndContrast(gray).also { workingGray = it }
        } else {
            gray
        }

        val finalGray = if (skewAngle != 0.0) {
            rotateGrayKeepingBounds(enhanced, angleDegrees = skewAngle).also { deskewed = it }
        } else {
            enhanced
        }

        outRgba = Mat()
        Imgproc.cvtColor(finalGray, outRgba, Imgproc.COLOR_GRAY2RGBA)
        val outBitmap = Bitmap.createBitmap(outRgba.cols(), outRgba.rows(), Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(outRgba, outBitmap)

        val updatedTransform = baseTransform.copy(
            deskewDegrees = skewAngle,
            pivotX = source.width * 0.5,
            pivotY = source.height * 0.5,
        )
        return PreprocessedOcrBitmap(outBitmap, updatedTransform, ownsBitmap = true)
    } catch (_: Throwable) {
        return PreprocessedOcrBitmap(source, baseTransform, ownsBitmap = false)
    } finally {
        rgba.release()
        gray.release()
        small.release()
        workingGray?.release()
        deskewed?.release()
        outRgba?.release()
    }
}

private fun needsIlluminationNormalization(smallGray: Mat): Boolean {
    val mean = MatOfDouble()
    val std = MatOfDouble()
    val bg = Mat()
    val bgMean = MatOfDouble()
    val bgStd = MatOfDouble()
    try {
        Core.meanStdDev(smallGray, mean, std)
        val globalMean = mean.toArray().firstOrNull() ?: 255.0
        val globalStd = std.toArray().firstOrNull() ?: 0.0

        val kernel = ((min(smallGray.cols(), smallGray.rows()) / 12) or 1).coerceIn(15, 75)
        Imgproc.GaussianBlur(smallGray, bg, Size(kernel.toDouble(), kernel.toDouble()), 0.0)
        Core.meanStdDev(bg, bgMean, bgStd)
        val backgroundStd = bgStd.toArray().firstOrNull() ?: 0.0

        // Uneven lighting/shadow across the sheet, dark photo background, or faint low-contrast scan.
        return backgroundStd > 14.0 || globalMean < 185.0 || globalStd < 32.0
    } finally {
        mean.release()
        std.release()
        bg.release()
        bgMean.release()
        bgStd.release()
    }
}

private fun normalizeIlluminationAndContrast(gray: Mat): Mat {
    val bgSmall = Mat()
    val bgBlur = Mat()
    val bgFull = Mat()
    val divided = Mat()
    val claheOut = Mat()
    val softBlur = Mat()
    val sharpened = Mat()
    try {
        val quarterW = max(16, gray.cols() / 4)
        val quarterH = max(16, gray.rows() / 4)
        Imgproc.resize(gray, bgSmall, Size(quarterW.toDouble(), quarterH.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        val kernel = ((min(quarterW, quarterH) / 10) or 1).coerceIn(15, 65)
        Imgproc.GaussianBlur(bgSmall, bgBlur, Size(kernel.toDouble(), kernel.toDouble()), 0.0)
        Imgproc.resize(bgBlur, bgFull, gray.size(), 0.0, 0.0, Imgproc.INTER_LINEAR)

        // Avoid divide-by-zero in very dark shadow corners.
        Core.max(bgFull, Scalar(16.0), bgFull)
        Core.divide(gray, bgFull, divided, 255.0, CvType.CV_8U)

        val clahe = Imgproc.createCLAHE(2.0, Size(8.0, 8.0))
        clahe.apply(divided, claheOut)

        // Mild unsharp mask to crisp up small CAD text without breaking thin strokes.
        Imgproc.GaussianBlur(claheOut, softBlur, Size(3.0, 3.0), 0.0)
        Core.addWeighted(claheOut, 1.25, softBlur, -0.25, 0.0, sharpened)
        return sharpened
    } catch (error: Throwable) {
        sharpened.release()
        throw error
    } finally {
        bgSmall.release()
        bgBlur.release()
        bgFull.release()
        divided.release()
        claheOut.release()
        softBlur.release()
    }
}

private fun estimateSkewFromGray(smallGray: Mat): Double {
    val edges = Mat()
    val lines = Mat()
    try {
        Imgproc.Canny(smallGray, edges, 50.0, 150.0)
        val minLineLen = max(30.0, min(smallGray.cols(), smallGray.rows()) * 0.08)
        Imgproc.HoughLinesP(edges, lines, 1.0, PI / 180.0, 50, minLineLen, 10.0)
        if (lines.rows() < 6) return 0.0
        val angles = ArrayList<Double>(lines.rows())
        for (i in 0 until lines.rows()) {
            val pts = lines.get(i, 0) ?: continue
            if (pts.size < 4) continue
            val dx = pts[2] - pts[0]
            val dy = pts[3] - pts[1]
            if (dx * dx + dy * dy < minLineLen * minLineLen * 0.5) continue
            angles += atan2(dy, dx) * 180.0 / PI
        }
        return computeDominantSkewAngle(angles)
    } finally {
        edges.release()
        lines.release()
    }
}

private fun rotateGrayKeepingBounds(gray: Mat, angleDegrees: Double): Mat {
    val center = Point(gray.cols() * 0.5, gray.rows() * 0.5)
    val rotMat = Imgproc.getRotationMatrix2D(center, angleDegrees, 1.0)
    val rotated = Mat()
    try {
        Imgproc.warpAffine(
            gray,
            rotated,
            rotMat,
            gray.size(),
            Imgproc.INTER_CUBIC,
            Core.BORDER_CONSTANT,
            Scalar(255.0),
        )
        return rotated
    } catch (error: Throwable) {
        rotated.release()
        throw error
    } finally {
        rotMat.release()
    }
}
