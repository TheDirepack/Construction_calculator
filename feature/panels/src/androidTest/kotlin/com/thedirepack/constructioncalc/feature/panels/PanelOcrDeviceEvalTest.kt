package com.thedirepack.constructioncalc.feature.panels

import android.graphics.BitmapFactory
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.thedirepack.constructioncalc.core.ocr.OcrImageRecognizer
import com.thedirepack.constructioncalc.feature.panels.domain.PanelScheduleOcrParser
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Local on-device evaluation harness for panel-schedule OCR. Skips cleanly when no local photos
 * are staged under the test package's external files `eval/` directory (third-party reference
 * photos are never committed to the repository).
 */
class PanelOcrDeviceEvalTest {

    @Test
    fun evaluateStagedPanelSchedulePhotos() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val evalDir = File(context.getExternalFilesDir(null), "eval")
        val images = evalDir.listFiles { f ->
            f.isFile && (f.name.endsWith(".jpg", true) || f.name.endsWith(".jpeg", true) || f.name.endsWith(".png", true))
        }?.sortedBy { it.name }.orEmpty()
        assumeTrue("No local panel photos staged in ${evalDir.absolutePath}", images.isNotEmpty())

        val report = StringBuilder()
        for (file in images) {
            val bitmap = BitmapFactory.decodeFile(file.absolutePath) ?: continue
            val result = try {
                OcrImageRecognizer.recognizeBitmap(bitmap)
            } finally {
                bitmap.recycle()
            }
            val parsed = PanelScheduleOcrParser.parse(result)
            val section = buildString {
                appendLine("=== ${file.name} (${result.width.toInt()}x${result.height.toInt()}, deskew=${"%.1f".format(result.deskewDegrees)}°) ===")
                appendLine("Raw ML Kit lines: ${result.lines.size}")
                for (l in result.lines.sortedWith(compareBy({ it.top }, { it.left }))) {
                    appendLine("  [${l.left.toInt()},${l.top.toInt()}-${l.right.toInt()},${l.bottom.toInt()}] ${l.text}")
                }
                appendLine("Parsed header: name='${parsed.suggestedName}' loc='${parsed.location}' sys=${parsed.system} spaces=${parsed.spaces} bus=${parsed.busAmps} main=${parsed.mainAmps} fedFrom='${parsed.fedFromNote}'")
                appendLine("Parsed circuits (${parsed.circuits.size}):")
                for (c in parsed.circuits) {
                    val tag = if (c.inferred) " [inferred]" else ""
                    appendLine("  #${c.slot} (${c.poles}P, ${c.breakerAmps ?: "-"}A, ${c.kind}): ${c.description}$tag")
                }
                if (parsed.unassignedLines.isNotEmpty()) {
                    appendLine("Unassigned (${parsed.unassignedLines.size}): ${parsed.unassignedLines.take(12).joinToString(" | ")}")
                }
                appendLine()
            }
            Log.i("PanelOcrEval", section)
            report.append(section)
        }
        File(evalDir, "ocr_eval_report.txt").writeText(report.toString())
    }
}
