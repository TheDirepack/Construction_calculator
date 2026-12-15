package com.thedirepack.constructioncalc.feature.drawings.recognition

import org.junit.Assert.assertEquals
import org.junit.Test

class YoloOutputDecoderTest {
    private val classes = listOf("receptacle.duplex", "switch.single_pole")
    private val thresholds = mapOf("switch.single_pole" to 0.55f)

    private fun confidenceFor(name: String): Float = thresholds[name] ?: 0.25f

    @Test
    fun decodesEndToEndBoxesAndDropsLowConfidenceBadClassesAndNonFiniteRows() {
        val output = floatArrayOf(
            10f, 20f, 30f, 40f, 0.8f, 0f, // duplex
            100f, 110f, 200f, 220f, 0.1f, 0f, // duplex below 0.25 minimum confidence
            300f, 200f, 400f, 260f, 0.7f, 1f, // switch, above 0.55
            1f, 2f, 3f, 4f, 0.9f, 7f, // bad class id
            Float.NaN, 2f, 3f, 4f, 0.9f, 0f, // non-finite box
        )
        val detections = YoloOutputDecoder.decode(
            output = output,
            shape = intArrayOf(1, 4, 6),
            layout = YoloOutputLayout.END2END_XYXY_SCORE_CLS,
            classNames = classes,
            tileSize = 512,
            confidenceFor = ::confidenceFor,
        )

        assertEquals(2, detections.size)
        val detection = detections.first { it.classId == "switch.single_pole" }
        assertEquals("switch.single_pole", detection.classId)
        assertEquals(0.7f, detection.confidence, 1e-6f)
        assertEquals(300f, detection.box.left, 1e-6f)
        assertEquals(200f, detection.box.top, 1e-6f)
        assertEquals(400f, detection.box.right, 1e-6f)
        assertEquals(260f, detection.box.bottom, 1e-6f)
    }

    @Test
    fun decodesChannelFirstDetectionHeadWithPerClassThresholds() {
        // channel-first [1, 4 + 2 classes, 2 detections]
        val output = floatArrayOf(
            100f, 300f, // center x
            110f, 200f, // center y
            20f, 40f, // width
            30f, 20f, // height
            0.9f, 0.1f, // class 0 scores
            0.1f, 0.8f, // class 1 scores
        )
        val detections = YoloOutputDecoder.decode(
            output = output,
            shape = intArrayOf(1, 6, 2),
            layout = YoloOutputLayout.XYWH_CLASS_PROBS,
            classNames = classes,
            tileSize = 512,
            confidenceFor = ::confidenceFor,
        )

        assertEquals(2, detections.size)
        val duplex = detections.first { it.classId == "receptacle.duplex" }
        assertEquals(90f, duplex.box.left, 1e-6f)
        assertEquals(95f, duplex.box.top, 1e-6f)
        assertEquals(110f, duplex.box.right, 1e-6f)
        assertEquals(125f, duplex.box.bottom, 1e-6f)

        val single = detections.first { it.classId == "switch.single_pole" }
        assertEquals(0.8f, single.confidence, 1e-6f)
        assertEquals(280f, single.box.left, 1e-6f)
        assertEquals(190f, single.box.top, 1e-6f)
        assertEquals(320f, single.box.right, 1e-6f)
        assertEquals(210f, single.box.bottom, 1e-6f)
    }

    @Test
    fun unsupportedShapesReturnNoDetections() {
        val empty = YoloOutputDecoder.decode(
            output = FloatArray(6),
            shape = intArrayOf(6),
            layout = YoloOutputLayout.END2END_XYXY_SCORE_CLS,
            classNames = classes,
            tileSize = 512,
            confidenceFor = ::confidenceFor,
        )
        assertEquals(emptyList<RawDetection>(), empty)
    }
}