package com.thedirepack.constructioncalc.feature.drawings.recognition

import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.thedirepack.constructioncalc.core.model.PlanPoint
import com.thedirepack.constructioncalc.core.model.PlanReviewState
import com.thedirepack.constructioncalc.core.model.PlanSymbolPlacement
import com.thedirepack.constructioncalc.core.model.PlanSymbolSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DetectionFeedbackTest {
    private val manifest = DetectorModelManifest.decode(
        """
        {
          "name": "Trained detector",
          "format": "onnx",
          "output_layout": "end2end_xyxy_score_cls",
          "image_size": 512,
          "class_names": ["receptacle.duplex", "switch.single_pole"],
          "min_confidence": 0.4
        }
        """.trimIndent(),
    )

    private fun mark(id: String = "m1") = PlanMark(
        id = id,
        page = 1,
        kind = PlanMarkKind.SYMBOL,
        points = listOf(PlanPoint(100.0, 200.0)),
        symbol = PlanSymbolPlacement(
            deviceId = "receptacle.duplex",
            size = 20.0,
            source = PlanSymbolSource.DETECTED,
            confidence = 0.9f,
            reviewState = PlanReviewState.PENDING,
        ),
    )

    @Test
    fun buildsPageCoordinatesAndModelProvenanceFromMark() {
        val correction = detectionCorrectionFor(
            mark = mark(),
            drawingId = "d1",
            drawingName = "Power plan",
            drawingSha256 = "a".repeat(64),
            pageWidth = 600.0,
            pageHeight = 400.0,
            kind = DetectionCorrectionKind.NOT_A_DEVICE,
            model = manifest,
            correctedDeviceId = null,
            note = "",
            now = 1234L,
        )

        assertEquals(1, correction.page)
        assertEquals(90.0, correction.box.left, 1e-9)
        assertEquals(190.0, correction.box.top, 1e-9)
        assertEquals(110.0, correction.box.right, 1e-9)
        assertEquals(210.0, correction.box.bottom, 1e-9)
        assertEquals("receptacle.duplex", correction.predictedDeviceId)
        assertEquals("Trained detector", correction.model.name)
        assertEquals(DetectorModelFormat.ONNX_QNN, correction.model.format)
        assertEquals(512, correction.model.imageSize)
        assertEquals(0.4f, correction.model.minConfidence, 0f)
    }

    @Test
    fun otherReasonRequiresNote() {
        val described = detectionCorrectionFor(
            mark = mark(),
            drawingId = "d1",
            drawingName = "Power plan",
            drawingSha256 = "a".repeat(64),
            pageWidth = 600.0,
            pageHeight = 400.0,
            kind = DetectionCorrectionKind.OTHER,
            model = manifest,
            note = "Boundary glyphs look like outlets only at this scale.",
            now = 1234L,
        )

        assertEquals("Boundary glyphs look like outlets only at this scale.", described.note)
        assertThrows(IllegalArgumentException::class.java) { described.copy(note = "") }
    }

    @Test
    fun exportContainsProvenanceAndSortedItems() {
        val first = detectionCorrectionFor(
            mark = mark("m1"),
            drawingId = "d1",
            drawingName = "Power plan",
            drawingSha256 = "a".repeat(64),
            pageWidth = 600.0,
            pageHeight = 400.0,
            kind = DetectionCorrectionKind.BOX_TOO_LARGE,
            model = manifest,
            now = 100L,
        ).copy(id = "fixed-1", createdAt = 100L, markId = "fixed-1")
        val second = detectionCorrectionFor(
            mark = mark("m2"),
            drawingId = "d1",
            drawingName = "Power plan",
            drawingSha256 = "a".repeat(64),
            pageWidth = 600.0,
            pageHeight = 400.0,
            kind = DetectionCorrectionKind.WRONG_DEVICE_TAG,
            model = manifest,
            correctedDeviceId = "switch.single_pole",
            now = 50L,
        ).copy(id = "fixed-2", createdAt = 50L, markId = "fixed-2")

        val text = DetectionFeedbackExporter.encode(listOf(first, second), exportedAt = 999L)
        val root = Json.parseToJsonElement(text).jsonObject
        fun stringIn(obj: kotlinx.serialization.json.JsonObject, key: String): String =
            obj[key]?.jsonPrimitive?.contentOrNull ?: error("Missing $key")
        fun numberIn(obj: kotlinx.serialization.json.JsonObject, key: String): Double =
            obj[key]?.jsonPrimitive?.doubleOrNull ?: error("Missing $key")

        assertEquals("construction-calc/detection-feedback", stringIn(root, "format"))
        assertEquals(999.0, numberIn(root, "exported_at"), 0.0)
        val items = root["items"]?.jsonArray ?: error("Missing items")
        assertEquals(2, items.size)
        assertEquals(50.0, numberIn(items[0].jsonObject, "created_at"), 0.0)
        val item = items[0].jsonObject
        assertEquals("wrong_device_tag", stringIn(item, "kind"))
        assertEquals("switch.single_pole", stringIn(item, "corrected_device_id"))
        assertEquals("Power plan", stringIn(item, "drawing_name"))
        assertEquals(1.0, numberIn(item, "page"), 0.0)
        val box = item["box"]?.jsonObject ?: error("Missing box")
        assertEquals(90.0, numberIn(box, "left"), 1e-9)
        assertEquals(0.9, numberIn(item, "confidence"), 1e-9)
        assertEquals("a".repeat(64), stringIn(item, "drawing_sha256"))
        assertEquals("Trained detector", stringIn(item["model"]?.jsonObject ?: error("Missing model"), "name"))
    }
}