package com.thedirepack.constructioncalc.feature.drawings.recognition

import android.content.Context
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.BuiltinNpuAcceleratorProvider
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import java.io.File
import java.nio.FloatBuffer

/** Pixels of one rendered tile: ARGB, row-major, [width] × [height]. */
class TileImage(val width: Int, val height: Int, val pixels: IntArray) {
    init {
        require(width > 0 && height > 0 && pixels.size == width * height)
    }
}

/** A box in a tile's pixels. */
data class PixelBox(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    init {
        require(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite())
    }
}

/** One raw detector output: its own class name (snapped to the catalog later) and confidence. */
data class RawDetection(val classId: String, val confidence: Float, val box: PixelBox)

/**
 * How a detector wants pages fed to it. Pages are rendered at [dpi] and cut into [tileSizePx]
 * tiles overlapping by [overlapPx], so every symbol is seen whole in at least one tile at the
 * scale the model was trained on (the training pipeline renders at 200 DPI into 512 px tiles with
 * 160 px overlap). Detections under [minConfidence] are dropped.
 */
data class DetectorConfig(
    val dpi: Float = 200f,
    val tileSizePx: Int = 512,
    val overlapPx: Int = 160,
    val minConfidence: Float = 0.25f,
) {
    init {
        require(dpi in 36f..1200f && tileSizePx in 64..4096 && overlapPx in 0 until tileSizePx && minConfidence in 0f..1f)
    }
}

sealed interface DetectorStatus {
    /** No model on this device; recognition can't run. */
    data object NotInstalled : DetectorStatus

    /** A model is loaded and ready. */
    data class Ready(val name: String) : DetectorStatus

    /** A model exists but couldn't be loaded. */
    data class Failed(val message: String) : DetectorStatus
}

/**
 * An on-device symbol detector. Implementations must be safe to call from a background thread;
 * [detect] may block for the length of one inference.
 */
interface SymbolDetector {
    val status: DetectorStatus
    val config: DetectorConfig
    /** Metadata for the loaded model; null when no model is running. */
    val manifest: DetectorModelManifest?
    fun detect(tile: TileImage): List<RawDetection>
}

/** The default until a model ships: says plainly that recognition isn't available. */
object NotInstalledDetector : SymbolDetector {
    override val status: DetectorStatus = DetectorStatus.NotInstalled
    override val config: DetectorConfig = DetectorConfig()
    override val manifest: DetectorModelManifest? = null
    override fun detect(tile: TileImage): List<RawDetection> =
        throw IllegalStateException("The symbol recognition model isn't installed.")
}

/** The model files the detector found and the metadata it must run with. */
private data class DetectorBundle(
    val manifest: DetectorModelManifest,
    val modelPath: String? = null,
    val assetPath: String? = null,
)

/** NPU first, then GPU, then CPU is the required accelerator order. */
private val liteRtAcceleratorOrder = listOf(Accelerator.NPU, Accelerator.GPU, Accelerator.CPU)

private data class LiteRtDetector(
    override val status: DetectorStatus,
    override val config: DetectorConfig,
    private val model: CompiledModel,
    override val manifest: DetectorModelManifest,
) : SymbolDetector {
    /** Pre-allocated I/O buffers: one recognition pass runs hundreds of tiles. */
    private val input = model.createInputBuffers()
    private val output = model.createOutputBuffers()

    override fun detect(tile: TileImage): List<RawDetection> {
        input.first().writeFloat(tile.toModelInput(manifest.imageSize))
        model.run(input, output)
        val tensor = output.first()
        val shape = model.getOutputTensorType("", "").layout
            ?.dimensions
            ?.mapInts()
            ?: intArrayOf()
        val detections = YoloOutputDecoder.decode(
            output = tensor.readFloat(),
            shape = shape,
            layout = manifest.layout,
            classNames = manifest.classNames,
            tileSize = manifest.imageSize,
            confidenceFor = manifest::confidenceFor,
        )
        return detections.map { scaleToTile(it, tile, manifest.imageSize) }
    }
}

private data class OnnxSymbolDetector(
    override val status: DetectorStatus,
    override val config: DetectorConfig,
    private val session: OrtSession,
    private val environment: OrtEnvironment,
    override val manifest: DetectorModelManifest,
) : SymbolDetector {
    override fun detect(tile: TileImage): List<RawDetection> {
        val inputName = session.inputNames.firstOrNull() ?: return emptyList()
        val input = tile.toModelInput(manifest.imageSize)
        val tensor = OnnxTensor.createTensor(
            environment,
            FloatBuffer.wrap(input),
            longArrayOf(1, 3, manifest.imageSize.toLong(), manifest.imageSize.toLong()),
        )
        tensor.use {
            session.run(mapOf(inputName to tensor)).use { results ->
                val output = results.get(0) as? OnnxTensor ?: return emptyList()
                val shape = output.info.shape.map { it.toInt() }.toIntArray()
                val buffer = output.floatBuffer
                val values = FloatArray(buffer.remaining()).also { buffer.get(it) }
                val detections = YoloOutputDecoder.decode(
                    output = values,
                    shape = shape,
                    layout = manifest.layout,
                    classNames = manifest.classNames,
                    tileSize = manifest.imageSize,
                    confidenceFor = manifest::confidenceFor,
                )
                return detections.map { scaleToTile(it, tile, manifest.imageSize) }
            }
        }
    }
}

private fun scaleToTile(detection: RawDetection, tile: TileImage, modelSize: Int): RawDetection {
    if (tile.width == modelSize && tile.height == modelSize) return detection
    val scaleX = tile.width.toFloat() / modelSize
    val scaleY = tile.height.toFloat() / modelSize
    val box = PixelBox(
        detection.box.left * scaleX,
        detection.box.top * scaleY,
        detection.box.right * scaleX,
        detection.box.bottom * scaleY,
    )
    return detection.copy(box = box)
}

/** Nearest-neighbour tile pixels into normalized model input (`CHW`, 0..1). */
private fun TileImage.toModelInput(size: Int): FloatArray {
    val out = FloatArray(size * size * 3)
    for (y in 0 until size) {
        val sourceY = (y.toLong() * height / size).toInt().coerceIn(0, height - 1)
        for (x in 0 until size) {
            val sourceX = (x.toLong() * width / size).toInt().coerceIn(0, width - 1)
            val color = pixels[sourceY * width + sourceX]
            val index = (y * size + x) * 3
            out[index] = ((color shr 16) and 0xff) / 255f
            out[index + 1] = ((color shr 8) and 0xff) / 255f
            out[index + 2] = (color and 0xff) / 255f
        }
    }
    return out
}

private fun List<Int>.mapInts(): IntArray = IntArray(size) { this[it] }

object SymbolDetectors {
    private val ASSET_MODEL_DIR = "models"
    private val FILE_MODEL_DIR = "symbol-detector"

    /**
     * The detector this install has. The model is trained separately (`ml/symbol-detector`); put
     * `symbol-detector.tflite`/`.onnx` and its `.json` manifest either in app assets under
     * `models/` or in app storage under `files/symbol-detector/`.
     *
     * Runtime accelerator order is NPU → GPU → CPU where the runtime supports it.
     */
    fun installed(context: Context): SymbolDetector {
        val bundle = findBundle(context) ?: return NotInstalledDetector
        val manifest = bundle.manifest
        val config = DetectorConfig(
            tileSizePx = manifest.imageSize,
            overlapPx = (manifest.imageSize / 4).coerceIn(0, manifest.imageSize - 1),
            minConfidence = manifest.minConfidence,
        )
        return try {
            when (manifest.format) {
                DetectorModelFormat.LITERT_TFLITE -> liteRtDetector(context, bundle, manifest, config)
                DetectorModelFormat.ONNX_QNN -> onnxQnnDetector(context, bundle, manifest, config)
            }
        } catch (error: Throwable) {
            SymbolDetectorPlaceholder(status = DetectorStatus.Failed(error.message ?: "The detector model couldn't be loaded."), config = config)
        }
    }

    private fun liteRtDetector(
        context: Context,
        bundle: DetectorBundle,
        manifest: DetectorModelManifest,
        config: DetectorConfig,
    ): SymbolDetector {
        val environment = runCatching { Environment.create(context, BuiltinNpuAcceleratorProvider(context)) }
            .getOrElse { Environment.create(context) }
        val available = runCatching { environment.getAvailableAccelerators() }.getOrDefault(emptySet())
        var ordered = (liteRtAcceleratorOrder.filter { it in available } + available - setOf(Accelerator.NONE))
            .distinct()
        if (Accelerator.CPU !in ordered) ordered += Accelerator.CPU
        val options = CompiledModel.Options(ordered.toSet())
        val model = when {
            bundle.assetPath != null -> CompiledModel.create(context.assets, bundle.assetPath, options, environment)
            bundle.modelPath != null -> CompiledModel.create(bundle.modelPath, options, environment)
            else -> throw IllegalStateException("The LiteRT model path is missing.")
        }
        val requested = liteRtAcceleratorOrder.filter { it in available }
        val backendText = if (requested.isEmpty()) {
            "CPU"
        } else {
            requested.joinToString(" → ") {
                when (it) {
                    Accelerator.NPU -> "NPU"
                    Accelerator.GPU -> "GPU"
                    else -> "CPU"
                }
            }
        }
        return LiteRtDetector(DetectorStatus.Ready("${manifest.name} · $backendText"), config, model, manifest)
    }

    private fun onnxQnnDetector(
        context: Context,
        bundle: DetectorBundle,
        manifest: DetectorModelManifest,
        config: DetectorConfig,
    ): SymbolDetector {
        val modelBytes = bundle.modelPath?.let(::File)?.readBytes()
            ?: bundle.assetPath?.let { path ->
                context.assets.open(path).use { it.readBytes() }
            }
            ?: throw IllegalStateException("The ONNX model path is missing.")
        val environment = OrtEnvironment.getEnvironment()
        // Try Qualcomm NPU (HTP), Android NNAPI, then plain CPU. ONNX Runtime also keeps unsupported
        // subgraphs on CPU unless CPU fallback is explicitly disabled.
        val (session, backend) = qnnSession(environment, modelBytes)?.let { it to "QNN NPU → CPU" }
            ?: nnapiSession(environment, modelBytes)?.let { it to "NNAPI → CPU" }
            ?: (environment.createSession(modelBytes) to "CPU")
        return OnnxSymbolDetector(DetectorStatus.Ready("${manifest.name} · $backend"), config, session, environment, manifest)
    }

    private fun qnnSession(environment: OrtEnvironment, model: ByteArray): OrtSession? = runCatching {
        val options = OrtSession.SessionOptions().apply {
            addQnn(mapOf("backend_path" to "libQnnHtp.so"))
        }
        environment.createSession(model, options)
    }.getOrNull()

    private fun nnapiSession(environment: OrtEnvironment, model: ByteArray): OrtSession? = runCatching {
        val options = OrtSession.SessionOptions().apply { addNnapi() }
        environment.createSession(model, options)
    }.getOrNull()

    private fun findBundle(context: Context): DetectorBundle? {
        val fileDir = File(context.filesDir, FILE_MODEL_DIR)
        val fileModel = fileDir.listFiles()
            ?.firstOrNull { it.isFile && (it.name.endsWith(".tflite") || it.name.endsWith(".onnx")) }
        val fileManifest = fileModel?.let { File(fileDir, "${it.name}.json") }
        if (fileModel != null && fileManifest != null && fileManifest.isFile) {
            val manifest = DetectorModelManifest.decode(fileManifest.readText(), fileModel.nameWithoutExtension)
            if (manifest.modelFileName == fileModel.name) {
                return DetectorBundle(manifest, fileModel.absolutePath)
            }
        }
        val assetFiles = context.assets.list(ASSET_MODEL_DIR).orEmpty().toList()
        val assetModel = assetFiles.firstOrNull { it.endsWith(".tflite") || it.endsWith(".onnx") }
        if (assetModel != null) {
            val manifestPath = "$ASSET_MODEL_DIR/$assetModel.json"
            val manifest = runCatching {
                context.assets.open(manifestPath).use { it.readBytes().decodeToString() }
            }.getOrNull()?.let { DetectorModelManifest.decode(it, assetModel) }
            if (manifest != null && manifest.modelFileName == assetModel) {
                return DetectorBundle(manifest, assetPath = "$ASSET_MODEL_DIR/$assetModel")
            }
        }
        return null
    }
}

/** A detector object with no runtime: used when the model exists but cannot be loaded. */
private data class SymbolDetectorPlaceholder(
    override val status: DetectorStatus,
    override val config: DetectorConfig,
) : SymbolDetector {
    override val manifest: DetectorModelManifest? = null
    override fun detect(tile: TileImage): List<RawDetection> = emptyList()
}