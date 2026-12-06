package com.thedirepack.constructioncalc.feature.drawings.recognition

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.File
import java.io.IOException

/**
 * Renders tiles straight from the PDF with its own renderer, so a long recognition run never holds
 * the viewer's render queue. Each tile is drawn at the grid's scale (vector sheets stay sharp, scans
 * keep all their detail); one bitmap per tile size is reused.
 */
internal class PdfTileSource(file: File) : PageRasterSource, Closeable {
    private val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = try {
        PdfRenderer(descriptor)
    } catch (error: Throwable) {
        descriptor.close()
        throw error
    }
    private val bitmaps = HashMap<Pair<Int, Int>, Bitmap>()

    override val pageCount: Int get() = renderer.pageCount

    override fun pageSize(page: Int): Pair<Double, Double> {
        if (page !in 0 until renderer.pageCount) throw IOException("PDF page ${page + 1} is out of range.")
        return renderer.openPage(page).use {
            if (it.width <= 0 || it.height <= 0) throw IOException("PDF page ${page + 1} has invalid dimensions.")
            it.width.toDouble() to it.height.toDouble()
        }
    }

    override fun render(page: Int, grid: TileGrid, tile: TileSpec): TileImage {
        if (page !in 0 until renderer.pageCount) throw IOException("PDF page ${page + 1} is out of range.")
        require(tile.width > 0 && tile.height > 0) { "Invalid tile dimensions." }
        val bitmap = bitmaps.getOrPut(tile.width to tile.height) {
            Bitmap.createBitmap(tile.width, tile.height, Bitmap.Config.ARGB_8888)
        }
        bitmap.eraseColor(Color.WHITE)
        renderer.openPage(page).use { pdfPage ->
            if (pdfPage.width <= 0 || pdfPage.height <= 0) throw IOException("PDF page ${page + 1} has invalid dimensions.")
            val scale = grid.scale.toFloat()
            val transform = Matrix().apply {
                setTranslate(-grid.region.left.toFloat(), -grid.region.top.toFloat())
                postScale(scale, scale)
                postTranslate(-tile.pxLeft.toFloat(), -tile.pxTop.toFloat())
            }
            pdfPage.render(bitmap, null, transform, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        }
        val pixels = IntArray(tile.width * tile.height)
        bitmap.getPixels(pixels, 0, tile.width, 0, 0, tile.width, tile.height)
        return TileImage(tile.width, tile.height, pixels)
    }

    override fun close() {
        try {
            bitmaps.values.forEach { if (!it.isRecycled) it.recycle() }
            bitmaps.clear()
            renderer.close()
        } finally {
            descriptor.close()
        }
    }
}
