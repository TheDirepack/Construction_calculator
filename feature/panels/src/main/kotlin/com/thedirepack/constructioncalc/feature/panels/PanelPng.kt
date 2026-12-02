package com.thedirepack.constructioncalc.feature.panels

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import com.thedirepack.constructioncalc.core.model.Panel
import com.thedirepack.constructioncalc.core.model.Project
import com.thedirepack.constructioncalc.core.model.design.ProjectDesign
import com.thedirepack.constructioncalc.feature.panels.domain.PanelExportLayout
import java.io.IOException
import java.io.OutputStream

/**
 * Print-ready high-DPI PNG renderer for one panel schedule, reusing [PanelPdf]'s exact Letter
 * page layout at 3× scale (1836 × 2376 px, 216 DPI) so it prints crisply for a panel door or
 * job binder.
 */
internal object PanelPng {
    private const val SCALE = 3f
    private val FALLBACK_SCALES = floatArrayOf(SCALE, 2f, 1.5f, 1f)

    fun write(
        out: OutputStream,
        project: Project,
        design: ProjectDesign,
        panel: Panel,
        header: List<String>,
        date: String,
        pageNumber: Int = 1,
        pageCount: Int = 1,
        layout: PanelExportLayout = PanelExportLayout.BRANCH_STANDARD,
    ) {
        var lastOom: OutOfMemoryError? = null
        for (scale in FALLBACK_SCALES) {
            val widthPx = (PanelPdf.PAGE_W * scale).toInt().coerceAtLeast(1)
            val heightPx = (PanelPdf.PAGE_H * scale).toInt().coerceAtLeast(1)
            var bitmap: Bitmap? = null
            try {
                val created = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
                bitmap = created
                val canvas = Canvas(created)
                canvas.drawColor(Color.WHITE)
                canvas.save()
                canvas.scale(scale, scale)
                PanelPdf.drawPanel(
                    canvas,
                    project,
                    design,
                    panel,
                    header,
                    date,
                    pageNumber,
                    pageCount,
                    overflowHint = "all are in the shared text",
                    layout = layout,
                )
                canvas.restore()
                if (!created.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    throw IOException("Couldn't encode the panel PNG image.")
                }
                out.flush()
                return
            } catch (oom: OutOfMemoryError) {
                lastOom = oom
            } finally {
                if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
            }
        }
        throw IOException("Not enough memory to render the panel PNG.", lastOom)
    }
}
