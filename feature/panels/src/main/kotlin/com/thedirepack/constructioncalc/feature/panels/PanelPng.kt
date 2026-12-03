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
 * Print-ready high-DPI PNG renderer for one panel schedule, reusing [PanelPdf]'s Letter page
 * layout at 3× scale (1836 × 2376 px, 216 DPI) and expanding canvas height dynamically for tall
 * single-column distribution panels so all circuits, totals, and footers fit without clipping.
 * Each fallback scale renders and compresses into an isolated buffer via [PanelPngRetry] before
 * writing to `out`.
 */
internal object PanelPng {
    private val FALLBACK_SCALES = PanelPngRetry.FALLBACK_SCALES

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
        val overflowHint = "all are in the shared text"
        val distPng = if (layout == PanelExportLayout.DISTRIBUTION_SINGLE) {
            planDistributionPng(project, design, panel, header, overflowHint)
        } else {
            null
        }
        val canvasHeightPt = distPng?.canvasHeightPt ?: PanelExportMetrics.PAGE_H.toFloat()

        PanelPngRetry.writeWithFallback(out, FALLBACK_SCALES) { scale, buffer ->
            val (widthPx, heightPx) = PanelPngRetry.pngDimensionsPx(
                PanelExportMetrics.PAGE_W.toFloat(),
                canvasHeightPt,
                scale,
            )
            var bitmap: Bitmap? = null
            try {
                val created = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
                bitmap = created
                val canvas = Canvas(created)
                canvas.drawColor(Color.WHITE)
                canvas.save()
                canvas.scale(scale, scale)
                if (distPng != null) {
                    PanelPdf.drawDistributionSingleCanvas(
                        canvas = canvas,
                        project = project,
                        design = design,
                        panel = panel,
                        pngLayout = distPng,
                        header = header,
                        date = date,
                        pageNumber = pageNumber,
                        pageCount = pageCount,
                    )
                } else {
                    PanelPdf.drawPanel(
                        canvas,
                        project,
                        design,
                        panel,
                        header,
                        date,
                        pageNumber,
                        pageCount,
                        overflowHint = overflowHint,
                        layout = layout,
                    )
                }
                canvas.restore()
                if (!created.compress(Bitmap.CompressFormat.PNG, 100, buffer)) {
                    throw IOException("Couldn't encode the panel PNG image.")
                }
            } finally {
                if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
            }
        }
    }
}
