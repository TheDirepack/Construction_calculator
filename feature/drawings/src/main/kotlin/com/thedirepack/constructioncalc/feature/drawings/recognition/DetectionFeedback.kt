package com.thedirepack.constructioncalc.feature.drawings.recognition

import android.content.Context
import com.thedirepack.constructioncalc.core.data.AtomicFiles
import com.thedirepack.constructioncalc.core.model.ProjectCodec
import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanSymbolPlacement
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException

/** File writes keep explicit nulls so a cleared corrected tag stays cleared on restore. */
private val feedbackFileJson = Json(ProjectCodec.json) { explicitNulls = true }

/** Why a detected symbol was wrong. These are the training labels the model needs. */
@Serializable
enum class DetectionCorrectionKind(val label: String, val exportName: String) {
    @SerialName("not_a_device")
    NOT_A_DEVICE("Not a device", "not_a_device"),
    @SerialName("wrong_device_tag")
    WRONG_DEVICE_TAG("Wrong device / tag", "wrong_device_tag"),
    @SerialName("box_too_large")
    BOX_TOO_LARGE("Box too large", "box_too_large"),
    @SerialName("box_too_small")
    BOX_TOO_SMALL("Box too small", "box_too_small"),
    @SerialName("box_wrong_shape")
    BOX_WRONG_SHAPE("Box shape is wrong", "box_wrong_shape"),
    @SerialName("box_misplaced")
    BOX_MISPLACED("Box misplaced", "box_misplaced"),
    @SerialName("duplicate_box")
    DUPLICATE_BOX("Duplicate box", "duplicate_box"),
    @SerialName("other")
    OTHER("Other (describe in note)", "other"),
    ;

    companion object {
        fun fromExport(value: String?): DetectionCorrectionKind =
            entries.firstOrNull { it.exportName == value || it.name == value } ?: OTHER
    }
}

/** A box in rendered page points. Coordinates are page-relative, not tile pixels. */
@Serializable
data class DetectionFeedbackBox(
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
) {
    init {
        require(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite())
        require(right >= left && bottom >= top)
    }
}

/** The model run that produced the incorrect detection, kept so later exports stay reproducible. */
@Serializable
data class DetectionFeedbackModel(
    val name: String,
    val format: DetectorModelFormat,
    @SerialName("image_size") val imageSize: Int,
    @SerialName("min_confidence") val minConfidence: Float,
)

/** One reviewer correction for one detected symbol. */
@Serializable
data class DetectionCorrection(
    val id: String,
    @SerialName("mark_id") val markId: String,
    @SerialName("drawing_id") val drawingId: String,
    @SerialName("drawing_name") val drawingName: String,
    @SerialName("drawing_sha256") val drawingSha256: String,
    val page: Int,
    @SerialName("page_width") val pageWidth: Double,
    @SerialName("page_height") val pageHeight: Double,
    @SerialName("predicted_device_id") val predictedDeviceId: String,
    @SerialName("corrected_device_id") val correctedDeviceId: String? = null,
    val confidence: Float? = null,
    val box: DetectionFeedbackBox,
    val kind: DetectionCorrectionKind,
    val note: String = "",
    @SerialName("created_at") val createdAt: Long,
    val model: DetectionFeedbackModel,
) {
    init {
        require(id.isNotBlank() && id.length <= 120)
        require(markId.isNotBlank() && markId.length <= 120)
        require(page >= 0)
        require(pageWidth.isFinite() && pageWidth > 0.0)
        require(pageHeight.isFinite() && pageHeight > 0.0)
        require(predictedDeviceId.isNotBlank() && predictedDeviceId.length <= 120)
        require(correctedDeviceId == null || correctedDeviceId.isNotBlank() && correctedDeviceId.length <= 120)
        require(confidence == null || confidence.isFinite() && confidence in 0f..1f)
        require(note.length <= 1_000)
        require(kind != DetectionCorrectionKind.OTHER || note.isNotBlank()) {
            "Describe an \"Other\" correction in the note."
        }
        require(model.imageSize in 64..4096)
        require(model.minConfidence.isFinite() && model.minConfidence in 0f..1f)
    }
}

/** Builds a correction from the drawing's current mark and the detector that proposed it. */
fun detectionCorrectionFor(
    mark: PlanMark,
    drawingId: String,
    drawingName: String,
    drawingSha256: String,
    pageWidth: Double,
    pageHeight: Double,
    kind: DetectionCorrectionKind,
    model: DetectorModelManifest,
    correctedDeviceId: String? = null,
    note: String = "",
    now: Long,
): DetectionCorrection {
    val symbol = requireNotNull(mark.symbol) { "Only detected symbols can be corrected." }
    val half = symbol.size / 2.0
    val center = mark.points.first()
    return DetectionCorrection(
        id = newCorrectionId(now, mark.id),
        markId = mark.id,
        drawingId = drawingId,
        drawingName = drawingName,
        drawingSha256 = drawingSha256,
        page = mark.page,
        pageWidth = pageWidth,
        pageHeight = pageHeight,
        predictedDeviceId = symbol.deviceId,
        correctedDeviceId = correctedDeviceId,
        confidence = symbol.confidence,
        box = DetectionFeedbackBox(
            left = center.x - half,
            top = center.y - half,
            right = center.x + half,
            bottom = center.y + half,
        ),
        kind = kind,
        note = note,
        createdAt = now,
        model = DetectionFeedbackModel(
            name = model.name,
            format = model.format,
            imageSize = model.imageSize,
            minConfidence = model.minConfidence,
        ),
    )
}

private fun newCorrectionId(now: Long, markId: String): String =
    "detection-correction-$now-${markId.take(24)}"

/** A JSON export containing every field the training pipeline needs to relearn from the correction. */
object DetectionFeedbackExporter {
    fun encode(
        items: List<DetectionCorrection>,
        exportedAt: Long,
        appName: String = "Construction Calc",
    ): String {
        val itemsJson = feedbackFileJson.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(DetectionCorrection.serializer()),
            items.sortedBy { it.createdAt },
        )
        val doc = buildJsonObject {
            put("format", "construction-calc/detection-feedback")
            put("version", 1)
            put("exported_at", exportedAt)
            put("app", appName)
            put("items", Json.parseToJsonElement(itemsJson))
        }
        return feedbackFileJson.encodeToString(JsonObject.serializer(), doc)
    }

    fun fileLabel(now: Long): String = "Construction Calc detection corrections $now"
}

/** Saves corrections in app storage and includes them in a full Drawings backup. */
class DetectionFeedbackStore(context: Context) {
    private val file = File(context.filesDir, FILE_NAME)
    private val json = Json { ignoreUnknownKeys = true }

    /** Removes the stored corrections (used by backup rollback). */
    fun clear() {
        runCatching { file.delete() }
    }

    fun all(): List<DetectionCorrection> =
        if (!file.isFile) emptyList() else runCatching {
            json.decodeFromString(ListSerializer(), file.readText())
        }.getOrDefault(emptyList())

    fun add(item: DetectionCorrection): List<DetectionCorrection> {
        val next = all().filterNot { it.markId == item.markId } + item
        write(next)
        return next
    }

    fun find(markId: String): DetectionCorrection? = all().firstOrNull { it.markId == markId }

    fun exportDocument(): kotlinx.serialization.json.JsonElement? =
        if (!file.isFile) null else json.parseToJsonElement(file.readText())

    fun importDocument(data: kotlinx.serialization.json.JsonElement, replace: Boolean) {
        val imported = runCatching {
            json.decodeFromJsonElement(ListSerializer(), data)
        }.getOrDefault(emptyList())
        val merged = if (replace) imported else all().mergeById(imported)
        write(merged)
    }

    private fun List<DetectionCorrection>.mergeById(incoming: List<DetectionCorrection>): List<DetectionCorrection> {
        val byId = associateBy { it.id }.toMutableMap()
        incoming.forEach { byId[it.id] = it }
        return byId.values.sortedBy { it.createdAt }
    }

    private fun write(items: List<DetectionCorrection>) {
        val text = if (items.isEmpty()) "[]" else feedbackFileJson.encodeToString(ListSerializer(), items)
        AtomicFiles.write(file, text.encodeToByteArray(), ".detection-feedback-")
    }

    private companion object {
        const val FILE_NAME = "detection-feedback.json"

        fun ListSerializer() = kotlinx.serialization.builtins.ListSerializer(DetectionCorrection.serializer())
    }
}

internal fun sharedFeedbackJson(items: List<DetectionCorrection>, now: Long): String =
    DetectionFeedbackExporter.encode(items, now)