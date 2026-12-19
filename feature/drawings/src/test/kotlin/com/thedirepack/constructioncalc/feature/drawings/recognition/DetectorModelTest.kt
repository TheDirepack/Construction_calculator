package com.thedirepack.constructioncalc.feature.drawings.recognition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DetectorModelTest {
    @Test
    fun decodesMinimalTfliteManifest() {
        val manifest = DetectorModelManifest.decode(
            """
            {
              "name": "Blueprint detector",
              "format": "tflite",
              "output_layout": "end2end_xyxy_score_cls",
              "image_size": 512,
              "class_names": ["receptacle.duplex", "switch.single_pole"]
            }
            """.trimIndent(),
        )

        assertEquals(DetectorModelFormat.LITERT_TFLITE, manifest.format)
        assertEquals(YoloOutputLayout.END2END_XYXY_SCORE_CLS, manifest.layout)
        assertEquals(512, manifest.imageSize)
        assertEquals(listOf("receptacle.duplex", "switch.single_pole"), manifest.classNames)
        assertEquals(0.25f, manifest.minConfidence, 0f)
        assertEquals("symbol-detector.tflite", manifest.modelFileName)
    }

    @Test
    fun decodesOnnxExportSidecarAndRecommendedThresholds() {
        val manifest = DetectorModelManifest.decode(
            """
            {
              "format_version": 1,
              "kind": "blueprint_only_detector_onnx_yolo26n_p2",
              "architecture": "yolo26n-p2",
              "imgsz": 512,
              "end2end": true,
              "output_layout": "end2end_xyxy_score_cls",
              "names": {"2": "switch.single_pole", "1": "receptacle.duplex"},
              "recommended_confidence": 0.42,
              "recommended_class_base_confidence": 0.31,
              "recommended_class_confidence": {"switch.single_pole": 0.55}
            }
            """.trimIndent(),
            fallbackName = "Trained detector",
        )

        assertEquals(DetectorModelFormat.ONNX_QNN, manifest.format)
        assertEquals(listOf("receptacle.duplex", "switch.single_pole"), manifest.classNames)
        assertEquals("Trained detector", manifest.name)
        assertEquals(0.42f, manifest.minConfidence, 0f)
        assertEquals(0.55f, manifest.confidenceFor("switch.single_pole"), 0f)
        assertEquals(0.42f, manifest.confidenceFor("receptacle.duplex"), 0f)
    }

    @Test
    fun damagedManifestsFailPlainly() {
        assertThrows(IllegalArgumentException::class.java) {
            DetectorModelManifest.decode("""{"format":"onnx","output_layout":"bad","image_size":512,"names":{"0":"a"}}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DetectorModelManifest.decode("""{"format":"onnx","output_layout":"xywh_cls_probs","image_size":512}""")
        }
    }
}