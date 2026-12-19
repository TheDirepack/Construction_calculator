package com.thedirepack.constructioncalc.feature.drawings.recognition

import kotlin.math.max
import kotlin.math.min

/** Decodes YOLO tensors into tile-pixel detections, with the layout supplied by the manifest. */
object YoloOutputDecoder {

    /**
     * Reads [output] (model order, normalized coordinates already scaled back is not assumed).
     * Coordinates in the returned [RawDetection] are tile pixels after clamping to
     * `[0, tileSize]`. A non-finite row, an out-of-range class, or an empty box is dropped.
     */
    fun decode(
        output: FloatArray,
        shape: IntArray,
        layout: YoloOutputLayout,
        classNames: List<String>,
        tileSize: Int,
        confidenceFor: (String) -> Float,
    ): List<RawDetection> {
        require(tileSize > 0)
        return when (layout) {
            YoloOutputLayout.END2END_XYXY_SCORE_CLS -> decodeEndToEnd(output, shape, classNames, tileSize, confidenceFor)
            YoloOutputLayout.XYWH_CLASS_PROBS -> decodeDetectionHead(output, shape, classNames, tileSize, confidenceFor)
        }
    }

    private fun decodeEndToEnd(
        output: FloatArray,
        shape: IntArray,
        classNames: List<String>,
        tileSize: Int,
        confidenceFor: (String) -> Float,
    ): List<RawDetection> {
        val itemCount = endToEndRows(shape) ?: return emptyList()
        val out = mutableListOf<RawDetection>()
        for (row in 0 until itemCount) {
            val base = row * END2END_ROW
            if (base + END2END_ROW > output.size) break
            val score = output[base + 4]
            if (!score.isFinite()) continue
            val classId = output[base + 5].toInt()
            if (classId !in classNames.indices) continue
            val className = classNames[classId]
            if (score < confidenceFor(className)) continue
            val left = min(output[base], output[base + 2])
            val top = min(output[base + 1], output[base + 3])
            val right = max(output[base], output[base + 2])
            val bottom = max(output[base + 1], output[base + 3])
            val box = PixelBox(
                left.coerceIn(0f, tileSize.toFloat()),
                top.coerceIn(0f, tileSize.toFloat()),
                right.coerceIn(0f, tileSize.toFloat()),
                bottom.coerceIn(0f, tileSize.toFloat()),
            )
            if (box.left >= box.right || box.top >= box.bottom) continue
            out += RawDetection(className, score.coerceIn(0f, 1f), box)
        }
        return out
    }

    private fun decodeDetectionHead(
        output: FloatArray,
        shape: IntArray,
        classNames: List<String>,
        tileSize: Int,
        confidenceFor: (String) -> Float,
    ): List<RawDetection> {
        val (channels, items) = channelFirstShape(shape) ?: return emptyList()
        val boxValues = 4 + classNames.size
        if (channels != boxValues) return emptyList()
        val out = mutableListOf<RawDetection>()
        for (item in 0 until items) {
            val cx = output[item]
            val cy = output[items + item]
            val width = output[2 * items + item]
            val height = output[3 * items + item]
            if (!cx.isFinite() || !cy.isFinite() || !width.isFinite() || !height.isFinite() ||
                width <= 0f || height <= 0f
            ) {
                continue
            }
            var bestClass = -1
            var bestScore = 0f
            for (classIndex in classNames.indices) {
                val score = output[(boxValues - classNames.size + classIndex) * items + item]
                if (score.isFinite() && score > bestScore) {
                    bestScore = score
                    bestClass = classIndex
                }
            }
            if (bestClass < 0) continue
            val className = classNames[bestClass]
            if (bestScore < confidenceFor(className)) continue
            val halfWidth = width / 2f
            val halfHeight = height / 2f
            val box = PixelBox(
                (cx - halfWidth).coerceIn(0f, tileSize.toFloat()),
                (cy - halfHeight).coerceIn(0f, tileSize.toFloat()),
                (cx + halfWidth).coerceIn(0f, tileSize.toFloat()),
                (cy + halfHeight).coerceIn(0f, tileSize.toFloat()),
            )
            if (box.left >= box.right || box.top >= box.bottom) continue
            out += RawDetection(className, bestScore.coerceIn(0f, 1f), box)
        }
        return out
    }

    private fun endToEndRows(shape: IntArray): Int? = when {
        shape.size == 3 && shape[0] == 1 && shape[2] == END2END_ROW -> shape[1]
        shape.size == 2 && shape[1] == END2END_ROW -> shape[0]
        else -> null
    }

    /** Returns `(channels, items)` for a channel-first `[channels, items]` tensor. */
    private fun channelFirstShape(shape: IntArray): Pair<Int, Int>? {
        if (shape.size == 2) return shape[0] to shape[1]
        if (shape.size == 3 && shape[0] == 1) return shape[1] to shape[2]
        return null
    }

    private const val END2END_ROW = 6
}