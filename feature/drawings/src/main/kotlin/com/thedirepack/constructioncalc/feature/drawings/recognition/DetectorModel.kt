package com.thedirepack.constructioncalc.feature.drawings.recognition

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** Model file type the Android app can run on-device. */
@Serializable
enum class DetectorModelFormat(val extension: String) {
    /** LiteRT / TensorFlow Lite, accelerated through LiteRT (NPU → GPU → CPU fallback). */
    LITERT_TFLITE("tflite"),

    /** ONNX model run through ONNX Runtime QNN (NPU → CPU fallback). */
    ONNX_QNN("onnx"),
}

/**
 * YOLO output layout. The training export writes this into its metadata sidecar, so the Android
 * parser never guesses whether a `[1, 6, N]` tensor is end-to-end detections or a transposed
 * YOLO detection head.
 */
@Serializable
enum class YoloOutputLayout {
    /** One row per box: `x1, y1, x2, y2, score, class_id`. */
    END2END_XYXY_SCORE_CLS,

    /** YOLO head rows: four box values, then class probabilities down the channel axis. */
    XYWH_CLASS_PROBS,
}

/** A model file plus the metadata the detector needs beside it. */
@Serializable
data class DetectorModelManifest(
    val name: String,
    val format: DetectorModelFormat,
    val layout: YoloOutputLayout,
    val imageSize: Int,
    val classNames: List<String>,
    val minConfidence: Float = 0.25f,
    /** Optional per-class thresholds; a missing class uses [minConfidence]. */
    val classConfidence: Map<String, Float> = emptyMap(),
) {
    init {
        require(name.isNotBlank() && name.length <= 120)
        require(imageSize in 64..4096)
        require(classNames.isNotEmpty() && classNames.none { it.isBlank() })
        require(minConfidence.isFinite() && minConfidence in 0f..1f)
        require(classConfidence.values.all { it.isFinite() && it in 0f..1f })
    }

    val modelFileName: String get() = "symbol-detector.${format.extension}"
    val manifestFileName: String get() = "$modelFileName.json"

    fun confidenceFor(className: String): Float {
        val configured = classConfidence[className] ?: return minConfidence
        return configured.coerceIn(0f, 1f)
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Reads a manifest beside a model file. A minimal manifest is accepted:
         * `format`, `layout`, `image_size` and `class_names` (or `names`).
         */
        fun decode(text: String, fallbackName: String = "YOLO detector"): DetectorModelManifest {
            val root = try {
                json.parseToJsonElement(text).jsonObject
            } catch (_: Exception) {
                throw IllegalArgumentException("The detector manifest is damaged.")
            }
            val format = when (
                root.string("format")?.lowercase()
                    ?: root.string("kind")?.lowercase()?.takeIf { "onnx" in it || "qnn" in it }?.let { "onnx" }
            ) {
                "litert_tflite", "tflite", "lite_rt_tflite" -> DetectorModelFormat.LITERT_TFLITE
                "onnx_qnn", "onnx" -> DetectorModelFormat.ONNX_QNN
                else -> throw IllegalArgumentException("Unsupported detector format ${root.string("format") ?: "(missing)"}.")
            }
            val layout = when (root.string("output_layout") ?: root.string("layout")) {
                "end2end_xyxy_score_cls", "END2END_XYXY_SCORE_CLS" -> YoloOutputLayout.END2END_XYXY_SCORE_CLS
                "xywh_cls_probs", "XYWH_CLASS_PROBS" -> YoloOutputLayout.XYWH_CLASS_PROBS
                else -> throw IllegalArgumentException("Unsupported YOLO output layout ${root.string("output_layout") ?: "(missing)"}.")
            }
            val names = root.names("class_names")
                ?: root.names("classes")
                ?: sortedNumericMapValues(root["names"])
                ?: throw IllegalArgumentException("The detector manifest has no class names.")
            val imageSize = root.int("image_size")
                ?: root.int("imgsz")
                ?: throw IllegalArgumentException("The detector manifest has no image_size.")
            val recommended = root.float("recommended_confidence")
                ?: root.float("min_confidence")
            val classBase = root.float("recommended_class_base_confidence")
            val perClass = root["recommended_class_confidence"]
                ?.let { runCatching { json.decodeFromString<Map<String, Float>>(it.toString()) }.getOrNull() }
                .orEmpty()
            return DetectorModelManifest(
                name = root.string("name")?.takeIf(String::isNotBlank) ?: fallbackName,
                format = format,
                layout = layout,
                imageSize = imageSize,
                classNames = names,
                minConfidence = recommended ?: classBase ?: 0.25f,
                classConfidence = perClass.filterValues { it.isFinite() && it in 0f..1f },
            )
        }

        private fun JsonObject.string(key: String): String? =
            this[key]?.let { runCatching { it.toString().trim('"') }.getOrNull() }?.takeIf { it.isNotBlank() }

        private fun JsonObject.int(key: String): Int? =
            this[key]?.toString()?.trim()?.trim('"')?.toIntOrNull()

        private fun JsonObject.float(key: String): Float? =
            this[key]?.toString()?.trim()?.trim('"')?.toFloatOrNull()

        private fun JsonObject.names(key: String): List<String>? =
            this[key]?.let { runCatching { json.decodeFromString<List<String>>(it.toString()) }.getOrNull() }
                ?.filter { it.isNotBlank() }

        private fun sortedNumericMapValues(element: kotlinx.serialization.json.JsonElement?): List<String>? {
            val map = element as? JsonObject ?: return null
            val names = map.mapNotNull { (key, value) ->
                val index = key.toIntOrNull() ?: return@mapNotNull null
                index to (value.toString().trim('"'))
            }.sortedBy { it.first }.map { it.second }.filter { it.isNotBlank() }
            return names.ifEmpty { null }
        }
    }
}