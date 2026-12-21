package com.thedirepack.constructioncalc.core.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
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

/**
 * Shared offline on-device OCR engine (bundled ML Kit Latin recognizer + OpenCV adaptive
 * illumination normalization and small-angle deskew). Runs fully on-device with no network calls.
 */
object OcrImageRecognizer {
    private const val MAX_PHOTO_SIDE = 3000
    private const val MAX_PHOTO_PIXELS = 6_000_000.0
    private const val MIN_UPSCALE_LONG_SIDE = 1400
    private const val MAX_LINES = 4_000

    private val latinRecognizer: TextRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    @Volatile
    private var openCvReady: Boolean = false

    private fun ensureOpenCv(): Boolean {
        if (openCvReady) return true
        return runCatching {
            val ok = OpenCVLoader.initLocal()
            if (ok) openCvReady = true
            ok
        }.getOrDefault(false)
    }

    /**
     * Decodes an image from [uri] (bounding memory and applying EXIF orientation on API 28+),
     * preprocesses uneven lighting/shadows and small-angle skew, and runs bundled ML Kit Latin OCR.
     */
    suspend fun recognizeImageUri(context: Context, uri: Uri): OcrImageResult = withContext(Dispatchers.IO) {
        val bitmap = decodeBoundedBitmap(context, uri)
            ?: throw IOException("Could not open the selected image.")
        try {
            recognizeBitmap(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Runs adaptive OpenCV preprocessing + bundled ML Kit Latin OCR on [bitmap] and returns
     * recognized lines in the bitmap's original pixel coordinates (or [targetWidth] x [targetHeight]).
     */
    suspend fun recognizeBitmap(
        bitmap: Bitmap,
        targetWidth: Double = bitmap.width.toDouble(),
        targetHeight: Double = bitmap.height.toDouble(),
    ): OcrImageResult = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val baseTransform = OcrCoordinateTransform(
            scaleX = bitmap.width / targetWidth.coerceAtLeast(1.0),
            scaleY = bitmap.height / targetHeight.coerceAtLeast(1.0),
            targetWidth = targetWidth,
            targetHeight = targetHeight,
        )
        val preprocessed = preprocessBitmap(bitmap, baseTransform)
        try {
            currentCoroutineContext().ensureActive()
            val result = processMlKit(preprocessed.bitmap)
            val lines = result.textBlocks.asSequence()
                .flatMap { it.lines.asSequence() }
                .mapNotNull { line ->
                    val text = line.text.trim()
                    val box = line.boundingBox
                    if (text.isEmpty() || box == null || box.width() <= 0 || box.height() <= 0) {
                        null
                    } else {
                        val mapped = preprocessed.transform.mapBitmapBox(
                            left = box.left.toDouble(),
                            top = box.top.toDouble(),
                            right = box.right.toDouble(),
                            bottom = box.bottom.toDouble(),
                        ) ?: return@mapNotNull null
                        OcrTextLine(
                            text = text,
                            left = mapped.left,
                            top = mapped.top,
                            right = mapped.right,
                            bottom = mapped.bottom,
                        )
                    }
                }
                .take(MAX_LINES)
                .toList()
            OcrImageResult(
                lines = lines,
                width = targetWidth,
                height = targetHeight,
                deskewDegrees = preprocessed.transform.deskewDegrees,
            )
        } finally {
            if (preprocessed.ownsBitmap) preprocessed.bitmap.recycle()
        }
    }

    private suspend fun processMlKit(bitmap: Bitmap): Text = suspendCoroutine { cont ->
        latinRecognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { cont.resume(it) }
            .addOnFailureListener { cont.resumeWithException(it) }
            .addOnCanceledListener { cont.resumeWithException(IOException("OCR was cancelled.")) }
    }

    private fun decodeBoundedBitmap(context: Context, uri: Uri): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width.toDouble().coerceAtLeast(1.0)
                val h = info.size.height.toDouble().coerceAtLeast(1.0)
                var scale = min(1.0, MAX_PHOTO_SIDE / max(w, h))
                if (w * h * scale * scale > MAX_PHOTO_PIXELS) {
                    scale = sqrt(MAX_PHOTO_PIXELS / (w * h))
                }
                if (scale < 1.0) {
                    decoder.setTargetSize(
                        max(1, (w * scale).roundToInt()),
                        max(1, (h * scale).roundToInt()),
                    )
                }
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (
            max(bounds.outWidth / sample, bounds.outHeight / sample) > MAX_PHOTO_SIDE ||
            (bounds.outWidth / sample).toDouble() * (bounds.outHeight / sample).toDouble() > MAX_PHOTO_PIXELS
        ) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    private data class Preprocessed(
        val bitmap: Bitmap,
        val transform: OcrCoordinateTransform,
        val ownsBitmap: Boolean,
    )

    private fun preprocessBitmap(source: Bitmap, baseTransform: OcrCoordinateTransform): Preprocessed {
        if (source.width < 32 || source.height < 32 || !ensureOpenCv()) {
            return Preprocessed(source, baseTransform, ownsBitmap = false)
        }
        val rgba = Mat()
        val gray = Mat()
        val small = Mat()
        var workingGray: Mat? = null
        var deskewed: Mat? = null
        var upscaled: Mat? = null
        var outRgba: Mat? = null
        try {
            Utils.bitmapToMat(source, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)

            val analysisScale = min(1.0, 960.0 / max(gray.cols(), gray.rows()))
            val smallW = max(16, (gray.cols() * analysisScale).roundToInt())
            val smallH = max(16, (gray.rows() * analysisScale).roundToInt())
            Imgproc.resize(gray, small, Size(smallW.toDouble(), smallH.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)

            val needsIlluminationFix = needsIlluminationNormalization(small)
            val skewAngle = estimateSkewFromGray(small)
            val longSide = max(source.width, source.height)
            val upscaleFactor = if (longSide < MIN_UPSCALE_LONG_SIDE) {
                min(2.0, MIN_UPSCALE_LONG_SIDE.toDouble() / longSide)
            } else {
                1.0
            }
            if (!needsIlluminationFix && skewAngle == 0.0 && upscaleFactor <= 1.01) {
                return Preprocessed(source, baseTransform, ownsBitmap = false)
            }

            val enhanced = if (needsIlluminationFix) {
                normalizeIlluminationAndContrast(gray).also { workingGray = it }
            } else {
                gray
            }
            val oriented = if (skewAngle != 0.0) {
                rotateGrayKeepingBounds(enhanced, skewAngle).also { deskewed = it }
            } else {
                enhanced
            }
            val finalGray = if (upscaleFactor > 1.01) {
                val upW = max(1, (oriented.cols() * upscaleFactor).roundToInt())
                val upH = max(1, (oriented.rows() * upscaleFactor).roundToInt())
                Mat().also { dst ->
                    Imgproc.resize(oriented, dst, Size(upW.toDouble(), upH.toDouble()), 0.0, 0.0, Imgproc.INTER_CUBIC)
                    upscaled = dst
                }
            } else {
                oriented
            }

            outRgba = Mat()
            Imgproc.cvtColor(finalGray, outRgba, Imgproc.COLOR_GRAY2RGBA)
            val outBitmap = Bitmap.createBitmap(outRgba.cols(), outRgba.rows(), Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(outRgba, outBitmap)

            return Preprocessed(
                bitmap = outBitmap,
                transform = baseTransform.copy(
                    scaleX = baseTransform.scaleX * (outBitmap.width.toDouble() / source.width),
                    scaleY = baseTransform.scaleY * (outBitmap.height.toDouble() / source.height),
                    deskewDegrees = skewAngle,
                    pivotX = outBitmap.width * 0.5,
                    pivotY = outBitmap.height * 0.5,
                ),
                ownsBitmap = true,
            )
        } catch (_: Throwable) {
            return Preprocessed(source, baseTransform, ownsBitmap = false)
        } finally {
            rgba.release()
            gray.release()
            small.release()
            workingGray?.release()
            deskewed?.release()
            upscaled?.release()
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

            Core.max(bgFull, Scalar(16.0), bgFull)
            Core.divide(gray, bgFull, divided, 255.0, CvType.CV_8U)

            val clahe = Imgproc.createCLAHE(2.0, Size(8.0, 8.0))
            clahe.apply(divided, claheOut)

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
}
