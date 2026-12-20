package com.thedirepack.constructioncalc.core.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import com.thedirepack.constructioncalc.core.measure.Quantity
import com.thedirepack.constructioncalc.core.model.PlanArrowStyle
import com.thedirepack.constructioncalc.core.model.PlanCustomSymbol
import com.thedirepack.constructioncalc.core.model.PlanDashStyle
import com.thedirepack.constructioncalc.core.model.PlanDrawing
import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.thedirepack.constructioncalc.core.model.PlanOverlayAlignment
import com.thedirepack.constructioncalc.core.model.PlanPathMeasurement
import com.thedirepack.constructioncalc.core.model.PlanRunRoute
import com.thedirepack.constructioncalc.core.model.PlanSheetSource
import com.thedirepack.constructioncalc.core.model.measurePath
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.multipdf.LayerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination
import com.tom_roush.pdfbox.util.Matrix
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Controls whether a single-sheet or viewport-crop export preserves vector PDF content or flattens to a raster snapshot. */
enum class PlanSheetExportMode { VECTOR, RASTER }

/** Bounds in displayed source-page points, with the origin at the top left. */
data class PlanExportCrop(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    init {
        require(listOf(left, top, right, bottom).all(Float::isFinite))
        require(left >= 0 && top >= 0 && right > left && bottom > top)
    }

    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

/**
 * Computes the PDF transform matrix that maps unrotated source page coordinates inside
 * `[cropX, cropX + cropW] × [cropY, cropY + cropH]` to output page coordinates inside the
 * region placed at `(contentLeft, contentBottom)`.
 */
internal fun vectorSheetSourceMatrix(
    cropX: Float,
    cropY: Float,
    cropW: Float,
    cropH: Float,
    rotationDegrees: Int,
    region: PlanExportCrop,
    contentLeft: Float,
    contentBottom: Float,
): Matrix {
    val rot = ((rotationDegrees % 360) + 360) % 360
    val displayedH = if (rot == 90 || rot == 270) cropW else cropH
    val shiftX = contentLeft - region.left
    val shiftY = contentBottom - (displayedH - region.bottom)
    return when (rot) {
        90 -> Matrix(0f, -1f, 1f, 0f, shiftX - cropY, shiftY + cropX + cropW)
        180 -> Matrix(-1f, 0f, 0f, -1f, shiftX + cropX + cropW, shiftY + cropY + cropH)
        270 -> Matrix(0f, 1f, -1f, 0f, shiftX + cropY + cropH, shiftY - cropX)
        else -> Matrix(1f, 0f, 0f, 1f, shiftX - cropX, shiftY - cropY)
    }
}

object PlanExports {
    /**
     * PDFBox fills in a missing trailer /ID from the wall clock when saving, which would make two
     * exports of unchanged input differ byte-for-byte. Stamp a deterministic, [seed]-derived /ID
     * before saving freshly built documents; a document that already carries one is left alone.
     */
    internal fun stampDeterministicDocumentId(document: PDDocument, seed: String) {
        val trailer = document.document.trailer
        if (trailer.getItem(COSName.ID) != null) return
        val digest = MessageDigest.getInstance("MD5").digest(seed.encodeToByteArray())
        val id = COSArray()
        id.add(COSString(digest))
        id.add(COSString(digest))
        trailer.setItem(COSName.ID, id)
    }

    fun pdfBoxMemory(cacheDir: File, fileLengthBytes: Long = Long.MAX_VALUE): MemoryUsageSetting {
        val scratchDir = File(cacheDir, "pdfbox-scratch").apply { mkdirs() }
        return if (fileLengthBytes >= 16L * 1024 * 1024) {
            MemoryUsageSetting.setupTempFileOnly().setTempDir(scratchDir)
        } else {
            MemoryUsageSetting.setupMixed(8L * 1024 * 1024).setTempDir(scratchDir)
        }
    }

    fun clearDashCache() {
        dashCache.evictAll()
    }

    internal fun validateSourcePdf(source: File) {
        if (!source.isFile) throw IOException("The original PDF is missing. Re-import it and try again.")
        val head = source.inputStream().use { it.readNBytesCompat(PlanFiles.PDF_HEADER_WINDOW) }
        PlanFiles.pdfHeaderProblem(head)?.let { throw IOException(it) }
    }

    fun writeJson(drawing: PlanDrawing, out: OutputStream) {
        val bytes = DrawingJson.encode(drawing).encodeToByteArray()
        if (bytes.size > PlanFiles.MAX_JSON_BYTES) throw IOException("Drawing JSON is too large to export.")
        out.write(bytes)
    }

    /**
     * Exports the drawing's markups as Bluebeam-compatible ISO 32000 annotations embedded in a copy
     * of [source] (the original file is never modified; the copy is written to [out]). When
     * [pageIndex] is non-null, only that 0-based sheet is exported as a standalone 1-page PDF. The
     * result opens in Bluebeam Revu with live count groups, calibrated measurements, review
     * statuses, and renders correctly everywhere because every annotation carries an appearance
     * stream. Exporting the same inputs twice produces byte-identical files except for the
     * annotations' /CreationDate, which records [createdAtEpochMs] (the real export instant by
     * default) because that date is metadata Revu displays.
     */
    fun writeBluebeamPdf(
        source: File,
        drawing: PlanDrawing,
        out: OutputStream,
        formatLength: (Quantity) -> String,
        cacheDir: File = File(System.getProperty("java.io.tmpdir") ?: "."),
        initPdfBox: () -> Unit = {},
        pageIndex: Int? = null,
        loadPhoto: ((String) -> ByteArray?)? = null,
        createdAtEpochMs: Long = System.currentTimeMillis(),
    ) {
        validateSourcePdf(source)
        initPdfBox()
        PDDocument.load(source, pdfBoxMemory(cacheDir, source.length())).use { original ->
            original.isAllSecurityToBeRemoved = true
            BluebeamPdfWriter.annotate(
                original,
                drawing,
                formatLength,
                pageIndex = pageIndex,
                loadPhoto = loadPhoto,
                createdAtEpochMs = createdAtEpochMs,
            )
            if (pageIndex != null) {
                for (i in original.numberOfPages - 1 downTo 0) {
                    if (i != pageIndex) original.removePage(i)
                }
            }
            stampDeterministicDocumentId(original, "bluebeam-export|$pageIndex|${DrawingJson.encode(drawing)}")
            original.save(out)
        }
    }

    /** Adds a vector form to each marked source page. The PDF in project storage is never written. */
    fun writePdf(
        context: Context,
        drawing: PlanDrawing,
        out: OutputStream,
        format: (Quantity) -> String,
        routeLabel: (runId: String) -> String = { "Run" },
    ) {
        val source = PlanFiles(context).file(drawing.sha256)
        writePdf(
            source = source,
            cacheDir = context.cacheDir,
            drawing = drawing,
            out = out,
            format = format,
            routeLabel = routeLabel,
            initPdfBox = { PDFBoxResourceLoader.init(context.applicationContext) },
        )
    }

    internal fun writePdf(
        source: File,
        cacheDir: File,
        drawing: PlanDrawing,
        out: OutputStream,
        format: (Quantity) -> String,
        routeLabel: (runId: String) -> String = { "Run" },
        initPdfBox: () -> Unit = {},
        overlayWriter: (File, File, PlanDrawing, List<Int>, (Quantity) -> String, (String) -> String) -> List<Pair<Int, Int>> =
            { src, ovl, drw, pages, fmt, rLbl -> writeOverlay(src, ovl, drw, pages, fmt, rLbl, includeRevisionStamp = true) },
    ) {
        validateSourcePdf(source)
        val markedPages = (
            drawing.marks.map { it.page } +
                drawing.measurements.map { it.page } +
                drawing.routes.map { it.page } +
                drawing.paths.map { it.page } +
                drawing.sheetRevisions.keys.filter { it >= 0 }
            )
            .distinct().sorted()
        if (markedPages.isEmpty()) {
            source.inputStream().use { it.copyTo(out) }
            return
        }
        val overlay = File.createTempFile("plan-overlay-", ".pdf", cacheDir)
        try {
            val sizes = overlayWriter(source, overlay, drawing, markedPages, format, routeLabel)
            initPdfBox()
            PDDocument.load(source, pdfBoxMemory(cacheDir, source.length())).use { original ->
                original.isAllSecurityToBeRemoved = true
                PDDocument.load(overlay, pdfBoxMemory(cacheDir, overlay.length())).use { markup ->
                    val layers = LayerUtility(original)
                    markedPages.forEachIndexed { index, pageNumber ->
                        if (pageNumber !in 0 until original.numberOfPages) {
                            throw IOException("A markup refers to a missing PDF page.")
                        }
                        val page = original.getPage(pageNumber)
                        appendOverlayForm(original, page, layers, markup, index, sizes[index])
                    }
                    stampDeterministicDocumentId(
                        original,
                        "plan-export|${DrawingJson.encode(drawing)}|${markedPages.joinToString(",")}",
                    )
                    original.save(out)
                }
            }
        } finally {
            overlay.delete()
        }
    }

    private fun writeOverlay(
        source: File,
        overlay: File,
        drawing: PlanDrawing,
        markedPages: List<Int>,
        format: (Quantity) -> String,
        routeLabel: (String) -> String,
        includeRevisionStamp: Boolean = true,
    ): List<Pair<Int, Int>> {
        val descriptor = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try {
            PdfRenderer(descriptor)
        } catch (error: OutOfMemoryError) {
            descriptor.close()
            throw IOException("Not enough memory to render this PDF.", error)
        } catch (error: Throwable) {
            descriptor.close()
            throw error
        }
        val sizes = renderer.use {
            markedPages.map { page ->
                if (page !in 0 until it.pageCount) throw IOException("A markup refers to a missing PDF page.")
                it.openPage(page).use { original ->
                    if (original.width <= 0 || original.height <= 0) {
                        throw IOException("A PDF page has invalid dimensions.")
                    }
                    original.width to original.height
                }
            }
        }
        val document = PdfDocument()
        try {
            markedPages.forEachIndexed { index, pageNumber ->
                val (width, height) = sizes[index]
                val page = document.startPage(PdfDocument.PageInfo.Builder(width, height, index + 1).create())
                try {
                    drawAnnotations(page.canvas, drawing, pageNumber, format, routeLabel, includeRevisionStamp)
                } finally {
                    document.finishPage(page)
                }
            }
            overlay.outputStream().use(document::writeTo)
        } finally {
            document.close()
        }
        return sizes
    }

    private fun drawAnnotations(
        canvas: Canvas,
        drawing: PlanDrawing,
        pageNumber: Int,
        format: (Quantity) -> String,
        routeLabel: (String) -> String,
        includeRevisionStamp: Boolean = false,
    ) {
        if (includeRevisionStamp) {
            drawing.sheetRevisions[pageNumber]?.let { rev ->
                val stamp = "Sheet ${rev.sheetId} · Rev ${rev.revision}"
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                }
                val padX = 7f
                val w = paint.measureText(stamp) + padX * 2f
                val rect = RectF(10f, 10f, 10f + w, 30f)
                paint.color = 0xEEFFFFFF.toInt()
                paint.style = Paint.Style.FILL
                canvas.drawRoundRect(rect, 4f, 4f, paint)
                paint.color = 0xFF155CBD.toInt()
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.2f
                canvas.drawRoundRect(rect, 4f, 4f, paint)
                paint.style = Paint.Style.FILL
                canvas.drawText(stamp, 10f + padX, 24f, paint)
            }
        }
        val dimensionFormatter: (PlanMark) -> String = { mark ->
            val measured = drawing.dimensionLength(mark)?.let { "≈ ${format(it)}" } ?: "Uncalibrated"
            if (mark.text.isBlank()) measured else "${mark.text}: $measured"
        }
        // Exports show what counts: pending and rejected detections stay in the app.
        drawing.marks.filter { it.page == pageNumber && it.symbol?.counts != false }.forEach {
            drawPlanMark(canvas, it, dimensionLabel = dimensionFormatter, customSymbols = drawing.customSymbols, showReview = false)
        }
        drawing.paths.filter { it.page == pageNumber }.forEach { savedPath ->
            val androidPath = Path().apply {
                val first = savedPath.points.first()
                moveTo(first.x.toFloat(), first.y.toFloat())
                savedPath.points.drop(1).forEach { lineTo(it.x.toFloat(), it.y.toFloat()) }
                if (savedPath.closed) close()
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            if (savedPath.closed) {
                paint.color = 0x22007a73
                paint.style = Paint.Style.FILL
                canvas.drawPath(androidPath, paint)
            }
            paint.color = 0xff007a73.toInt()
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f
            paint.strokeJoin = Paint.Join.ROUND
            paint.strokeCap = Paint.Cap.ROUND
            canvas.drawPath(androidPath, paint)

            val label = when (val measured = drawing.measurePath(savedPath)) {
                PlanPathMeasurement.CrossesZones -> "Spans multiple scales"
                PlanPathMeasurement.Uncalibrated -> "Uncalibrated"
                is PlanPathMeasurement.Measured ->
                    measured.area?.let { "Perimeter ≈ ${format(measured.length)} · Area ≈ ${format(it)}" }
                        ?: "Length ≈ ${format(measured.length)}"
            }
            paint.style = Paint.Style.FILL
            paint.textSize = 11f
            paint.typeface = Typeface.DEFAULT_BOLD
            val anchor = savedPath.points.first()
            canvas.drawText(label, anchor.x.toFloat() + 4f, anchor.y.toFloat() - 4f, paint)
        }
        drawing.routes.filter { it.page == pageNumber }.forEach { route ->
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xcc7b1fa2.toInt()
                strokeWidth = 2f
                style = Paint.Style.STROKE
                strokeJoin = Paint.Join.ROUND
            }
            val path = Path().apply {
                moveTo(route.points.first().x.toFloat(), route.points.first().y.toFloat())
                route.points.drop(1).forEach { lineTo(it.x.toFloat(), it.y.toFloat()) }
            }
            canvas.drawPath(path, paint)
            paint.style = Paint.Style.FILL
            paint.textSize = 10f
            paint.typeface = Typeface.DEFAULT_BOLD
            val start = route.points.first()
            val label = routeAnnotationLabel(route, routeLabel)
            canvas.drawText(label, start.x.toFloat() + 3f, start.y.toFloat() - 4f, paint)
        }
        drawing.measurements.filter { it.page == pageNumber }.forEach { measure ->
            val value = drawing.length(measure)?.let { "≈ ${format(it)}" } ?: "Uncalibrated"
            val label = if (measure.label.isBlank()) value else "${measure.label}: $value"
            val x1 = measure.first.x.toFloat()
            val y1 = measure.first.y.toFloat()
            val x2 = measure.second.x.toFloat()
            val y2 = measure.second.y.toFloat()
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff08765d.toInt(); strokeWidth = 2f }
            canvas.drawLine(x1, y1, x2, y2, paint)
            canvas.drawCircle(x1, y1, 3f, paint)
            canvas.drawCircle(x2, y2, 3f, paint)
            paint.textSize = 13f
            paint.typeface = Typeface.DEFAULT_BOLD
            val len = hypot(x2 - x1, y2 - y1).coerceAtLeast(1f)
            var nx = -(y2 - y1) / len
            var ny = (x2 - x1) / len
            if (ny > 0f) {
                nx = -nx
                ny = -ny
            }
            val cx = (x1 + x2) / 2f + nx * 8f
            val cy = (y1 + y2) / 2f + ny * 8f
            paint.textAlign = Paint.Align.CENTER
            drawHaloText(canvas, paint, label, cx, cy, 0xff08765d.toInt(), 255)
            paint.textAlign = Paint.Align.LEFT
        }
    }

    /**
     * Exports a single sheet or viewport crop. By default ([vector] = true), preserves native
     * vector linework and searchable text with PDFBox; pass [vector] = false for a flattened
     * raster snapshot via [writeSheetRasterPdf].
     */
    fun writeSheetPdf(
        context: Context,
        drawing: PlanDrawing,
        source: PlanSheetSource,
        crop: PlanExportCrop?,
        out: OutputStream,
        format: (Quantity) -> String,
        routeLabel: (String) -> String = { "Run" },
        vector: Boolean = true,
    ) {
        if (!vector) {
            writeSheetRasterPdf(context, drawing, source, crop, out, format, routeLabel)
            return
        }
        require(source.drawingId == drawing.id && source.sha256 == drawing.sha256)
        val file = PlanFiles(context).file(source.sha256)
        writeSheetVectorPdf(
            sourceFile = file,
            cacheDir = context.cacheDir,
            drawing = drawing,
            source = source,
            crop = crop,
            out = out,
            format = format,
            routeLabel = routeLabel,
            initPdfBox = { PDFBoxResourceLoader.init(context.applicationContext) },
        )
    }

    /** Exports one sheet or viewport crop using an explicit [PlanSheetExportMode]. */
    fun writeSheetPdf(
        context: Context,
        drawing: PlanDrawing,
        source: PlanSheetSource,
        crop: PlanExportCrop?,
        out: OutputStream,
        format: (Quantity) -> String,
        routeLabel: (String) -> String = { "Run" },
        mode: PlanSheetExportMode,
    ) = writeSheetPdf(
        context = context,
        drawing = drawing,
        source = source,
        crop = crop,
        out = out,
        format = format,
        routeLabel = routeLabel,
        vector = mode == PlanSheetExportMode.VECTOR,
    )

    /** A flattened sheet or viewport crop. Only visible pixels enter the exported PDF. */
    fun writeSheetRasterPdf(
        context: Context,
        drawing: PlanDrawing,
        source: PlanSheetSource,
        crop: PlanExportCrop?,
        out: OutputStream,
        format: (Quantity) -> String,
        routeLabel: (String) -> String = { "Run" },
    ) {
        require(source.drawingId == drawing.id && source.sha256 == drawing.sha256)
        val file = PlanFiles(context).file(source.sha256)
        validateSourcePdf(file)
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try {
            PdfRenderer(descriptor)
        } catch (oom: OutOfMemoryError) {
            descriptor.close()
            throw IOException("Not enough memory to render this sheet.", oom)
        } catch (error: Throwable) {
            descriptor.close()
            throw error
        }
        renderer.use { r ->
            if (source.page !in 0 until r.pageCount) {
                throw IOException("Sheet refers to missing PDF page ${source.page + 1}.")
            }
            r.openPage(source.page).use { page ->
                if (page.width <= 0 || page.height <= 0) {
                    throw IOException("This PDF page has invalid dimensions.")
                }
                val region = crop ?: PlanExportCrop(0f, 0f, page.width.toFloat(), page.height.toFloat())
                require(
                    region.width > 0f &&
                        region.height > 0f &&
                        region.left >= -1f &&
                        region.top >= -1f &&
                        region.right <= page.width + 1f &&
                        region.bottom <= page.height + 1f,
                )
                val clamped = PlanExportCrop(
                    left = region.left.coerceIn(0f, page.width.toFloat()),
                    top = region.top.coerceIn(0f, page.height.toFloat()),
                    right = region.right.coerceIn(0f, page.width.toFloat()),
                    bottom = region.bottom.coerceIn(0f, page.height.toFloat()),
                )
                require(clamped.width > 0f && clamped.height > 0f)
                val staged = File.createTempFile("plan-sheet-", ".pdf", context.cacheDir)
                try {
                    renderRasterSheet(page, drawing, source, clamped, staged, format, routeLabel)
                    staged.inputStream().use { it.copyTo(out) }
                } finally {
                    staged.delete()
                }
            }
        }
    }

    private fun renderRasterSheet(
        page: PdfRenderer.Page,
        drawing: PlanDrawing,
        source: PlanSheetSource,
        clamped: PlanExportCrop,
        staged: File,
        format: (Quantity) -> String,
        routeLabel: (String) -> String,
    ) {
        var lastOom: OutOfMemoryError? = null
        for (maxPx in floatArrayOf(2048f, 1024f)) {
            var bitmap: Bitmap? = null
            try {
                val detail = min(3f, maxPx / maxOf(clamped.width, clamped.height))
                val rendered = Bitmap.createBitmap(
                    ceil(clamped.width * detail).toInt().coerceAtLeast(1),
                    ceil(clamped.height * detail).toInt().coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888,
                )
                bitmap = rendered
                rendered.eraseColor(Color.WHITE)
                val map = android.graphics.Matrix().apply {
                    setTranslate(-clamped.left, -clamped.top)
                    postScale(rendered.width / clamped.width, rendered.height / clamped.height)
                }
                page.render(rendered, null, map, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                val pixels = Canvas(rendered)
                pixels.concat(map)
                drawAnnotations(pixels, drawing, source.page, format, routeLabel)
                staged.outputStream().use { writeStampedSheet(rendered, clamped, source, it) }
                return
            } catch (oom: OutOfMemoryError) {
                lastOom = oom
            } finally {
                if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
            }
        }
        throw IOException("Not enough memory to export this sheet image.", lastOom)
    }

    /**
     * Exports a flattened single-page revision comparison PDF: [basePage] of [baseFile] rendered in
     * grayscale with [overlayPage] of [overlayFile] tinted blue and composited via
     * [PorterDuff.Mode.DARKEN] using [alignment]. Retries at 1024px if 2048px exhausts memory.
     */
    fun writeRevisionOverlayPdf(
        baseFile: File,
        basePage: Int,
        overlayFile: File,
        overlayPage: Int,
        alignment: PlanOverlayAlignment,
        out: OutputStream,
        headerLabel: String? = null,
    ) {
        validateSourcePdf(baseFile)
        validateSourcePdf(overlayFile)
        if (basePage < 0) throw IOException("Base sheet refers to missing PDF page ${basePage + 1}.")
        if (overlayPage < 0) throw IOException("Overlay sheet refers to missing PDF page ${overlayPage + 1}.")

        withPdfRenderer(baseFile) { baseRenderer ->
            if (basePage !in 0 until baseRenderer.pageCount) {
                throw IOException("Base sheet refers to missing PDF page ${basePage + 1}.")
            }
            withPdfRenderer(overlayFile) { overlayRenderer ->
                if (overlayPage !in 0 until overlayRenderer.pageCount) {
                    throw IOException("Overlay sheet refers to missing PDF page ${overlayPage + 1}.")
                }
                baseRenderer.openPage(basePage).use { basePdfPage ->
                    if (basePdfPage.width <= 0 || basePdfPage.height <= 0) {
                        throw IOException("Base PDF page has invalid dimensions.")
                    }
                    overlayRenderer.openPage(overlayPage).use { overlayPdfPage ->
                        if (overlayPdfPage.width <= 0 || overlayPdfPage.height <= 0) {
                            throw IOException("Overlay PDF page has invalid dimensions.")
                        }
                        renderRevisionOverlayComposite(
                            basePdfPage = basePdfPage,
                            overlayPdfPage = overlayPdfPage,
                            alignment = alignment,
                            out = out,
                            headerLabel = headerLabel,
                        )
                    }
                }
            }
        }
    }

    private inline fun <T> withPdfRenderer(file: File, block: (PdfRenderer) -> T): T {
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try {
            PdfRenderer(descriptor)
        } catch (oom: OutOfMemoryError) {
            descriptor.close()
            throw IOException("Not enough memory to render this PDF.", oom)
        } catch (error: Throwable) {
            descriptor.close()
            throw error
        }
        return renderer.use(block)
    }

    private fun renderRevisionOverlayComposite(
        basePdfPage: PdfRenderer.Page,
        overlayPdfPage: PdfRenderer.Page,
        alignment: PlanOverlayAlignment,
        out: OutputStream,
        headerLabel: String?,
    ) {
        val baseW = basePdfPage.width.toFloat()
        val baseH = basePdfPage.height.toFloat()
        val ovlW = overlayPdfPage.width.toFloat()
        val ovlH = overlayPdfPage.height.toFloat()
        var lastOom: OutOfMemoryError? = null

        for (maxPx in floatArrayOf(2048f, 1024f)) {
            var baseBitmap: Bitmap? = null
            var overlayBitmap: Bitmap? = null
            var compositeBitmap: Bitmap? = null
            try {
                val (baseBmpW, baseBmpH) = boundedRenderSize(baseW, baseH, maxPx)
                val (ovlBmpW, ovlBmpH) = boundedRenderSize(ovlW, ovlH, maxPx)

                baseBitmap = Bitmap.createBitmap(baseBmpW, baseBmpH, Bitmap.Config.ARGB_8888)
                baseBitmap.eraseColor(Color.WHITE)
                val baseRenderMatrix = android.graphics.Matrix().apply {
                    setScale(baseBmpW / baseW, baseBmpH / baseH)
                }
                basePdfPage.render(baseBitmap, null, baseRenderMatrix, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)

                compositeBitmap = Bitmap.createBitmap(baseBmpW, baseBmpH, Bitmap.Config.ARGB_8888)
                compositeBitmap.eraseColor(Color.WHITE)
                val canvas = Canvas(compositeBitmap)

                val grayscalePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                    colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
                }
                canvas.drawBitmap(baseBitmap, 0f, 0f, grayscalePaint)
                baseBitmap.recycle()
                baseBitmap = null

                overlayBitmap = Bitmap.createBitmap(ovlBmpW, ovlBmpH, Bitmap.Config.ARGB_8888)
                overlayBitmap.eraseColor(Color.WHITE)
                val ovlRenderMatrix = android.graphics.Matrix().apply {
                    setScale(ovlBmpW / ovlW, ovlBmpH / ovlH)
                }
                overlayPdfPage.render(overlayBitmap, null, ovlRenderMatrix, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)

                val overlayTransform = android.graphics.Matrix().apply {
                    setValues(
                        revisionOverlayTransformValues(
                            basePageWidth = baseW,
                            basePageHeight = baseH,
                            baseBitmapWidth = baseBmpW,
                            baseBitmapHeight = baseBmpH,
                            overlayPageWidth = ovlW,
                            overlayPageHeight = ovlH,
                            overlayBitmapWidth = ovlBmpW,
                            overlayBitmapHeight = ovlBmpH,
                            alignment = alignment,
                        ),
                    )
                }
                val overlayPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                    colorFilter = ColorMatrixColorFilter(ColorMatrix(blueTintColorMatrixValues()))
                    xfermode = PorterDuffXfermode(PorterDuff.Mode.DARKEN)
                    alpha = (alignment.opacity.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
                }
                canvas.drawBitmap(overlayBitmap, overlayTransform, overlayPaint)
                overlayBitmap.recycle()
                overlayBitmap = null

                val staged = runCatching { File.createTempFile("plan-rev-overlay-", ".pdf") }.getOrNull()
                if (staged != null) {
                    try {
                        staged.outputStream().use { writeRevisionOverlayPage(compositeBitmap, baseW, baseH, headerLabel, it) }
                        staged.inputStream().use { it.copyTo(out) }
                    } finally {
                        staged.delete()
                    }
                } else {
                    writeRevisionOverlayPage(compositeBitmap, baseW, baseH, headerLabel, out)
                }
                return
            } catch (oom: OutOfMemoryError) {
                lastOom = oom
            } finally {
                if (baseBitmap != null && !baseBitmap.isRecycled) baseBitmap.recycle()
                if (overlayBitmap != null && !overlayBitmap.isRecycled) overlayBitmap.recycle()
                if (compositeBitmap != null && !compositeBitmap.isRecycled) compositeBitmap.recycle()
            }
        }
        throw IOException("Not enough memory to export this revision overlay.", lastOom)
    }

    private fun writeRevisionOverlayPage(
        bitmap: Bitmap,
        baseWidth: Float,
        baseHeight: Float,
        headerLabel: String?,
        out: OutputStream,
    ) {
        val cleanHeader = headerLabel?.trim()?.takeIf { it.isNotEmpty() }
        val headerHeight = if (cleanHeader != null) 28 else 0
        val pageWidth = if (cleanHeader != null) {
            maxOf(180, ceil(baseWidth).toInt())
        } else {
            ceil(baseWidth).toInt().coerceAtLeast(1)
        }
        val pageHeight = ceil(baseHeight).toInt().coerceAtLeast(1) + headerHeight
        val left = (pageWidth - baseWidth) / 2f
        val document = PdfDocument()
        try {
            val page = document.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, 1).create())
            try {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                if (cleanHeader != null) {
                    paint.color = Color.WHITE
                    paint.style = Paint.Style.FILL
                    page.canvas.drawRect(0f, 0f, pageWidth.toFloat(), headerHeight.toFloat(), paint)
                    paint.color = 0xFF155CBD.toInt()
                    paint.typeface = Typeface.DEFAULT_BOLD
                    paint.textSize = 11f
                    paint.textScaleX = 1f
                    paint.textScaleX = min(1f, (pageWidth - 16f) / paint.measureText(cleanHeader).coerceAtLeast(1f))
                    page.canvas.drawText(cleanHeader, 8f, 18f, paint)
                    paint.textScaleX = 1f
                    paint.color = 0xFFD0D7DE.toInt()
                    paint.strokeWidth = 1f
                    page.canvas.drawLine(0f, headerHeight - 0.5f, pageWidth.toFloat(), headerHeight - 0.5f, paint)
                }
                page.canvas.drawBitmap(
                    bitmap,
                    null,
                    RectF(left, headerHeight.toFloat(), left + baseWidth, headerHeight + baseHeight),
                    paint,
                )
            } finally {
                document.finishPage(page)
            }
            document.writeTo(out)
        } finally {
            document.close()
        }
    }

    internal fun boundedRenderSize(width: Float, height: Float, maxPx: Float): Pair<Int, Int> {
        require(width.isFinite() && height.isFinite() && width > 0f && height > 0f)
        require(maxPx.isFinite() && maxPx >= 1f)
        val scale = min(3f, maxPx / maxOf(width, height))
        val cap = maxPx.toInt().coerceAtLeast(1)
        val bmpW = (width * scale).roundToInt().coerceIn(1, cap)
        val bmpH = (height * scale).roundToInt().coerceIn(1, cap)
        return bmpW to bmpH
    }

    internal fun revisionOverlayTransformValues(
        basePageWidth: Float,
        basePageHeight: Float,
        baseBitmapWidth: Int,
        baseBitmapHeight: Int,
        overlayPageWidth: Float,
        overlayPageHeight: Float,
        overlayBitmapWidth: Int,
        overlayBitmapHeight: Int,
        alignment: PlanOverlayAlignment,
    ): FloatArray {
        val sx0 = overlayPageWidth / overlayBitmapWidth.toFloat()
        val sy0 = overlayPageHeight / overlayBitmapHeight.toFloat()
        val sx1 = baseBitmapWidth.toFloat() / basePageWidth
        val sy1 = baseBitmapHeight.toFloat() / basePageHeight
        val radians = Math.toRadians(alignment.rotationDegrees.toDouble())
        val a = (alignment.scale * cos(radians)).toFloat()
        val b = (alignment.scale * sin(radians)).toFloat()
        return floatArrayOf(
            sx1 * a * sx0, -sx1 * b * sy0, sx1 * alignment.offsetX,
            sy1 * b * sx0, sy1 * a * sy0, sy1 * alignment.offsetY,
            0f, 0f, 1f,
        )
    }

    /** Maps grayscale luminance [0..255] onto [#155CBD .. white] so white background stays neutral under DARKEN. */
    internal fun blueTintColorMatrixValues(): FloatArray {
        val lumR = 0.299f
        val lumG = 0.587f
        val lumB = 0.114f
        val targetR = 21f
        val targetG = 92f
        val targetB = 189f
        val kR = 1f - targetR / 255f
        val kG = 1f - targetG / 255f
        val kB = 1f - targetB / 255f
        return floatArrayOf(
            kR * lumR, kR * lumG, kR * lumB, 0f, targetR,
            kG * lumR, kG * lumG, kG * lumB, 0f, targetG,
            kB * lumR, kB * lumG, kB * lumB, 0f, targetB,
            0f, 0f, 0f, 1f, 0f,
        )
    }

    internal fun writeSheetPdf(
        sourceFile: File,
        cacheDir: File,
        drawing: PlanDrawing,
        source: PlanSheetSource,
        crop: PlanExportCrop?,
        out: OutputStream,
        format: (Quantity) -> String,
        routeLabel: (String) -> String = { "Run" },
        vector: Boolean = true,
        initPdfBox: () -> Unit = {},
        overlayWriter: (File, File, PlanDrawing, List<Int>, (Quantity) -> String, (String) -> String) -> List<Pair<Int, Int>> =
            { src, ovl, drw, pages, fmt, rLbl -> writeOverlay(src, ovl, drw, pages, fmt, rLbl, includeRevisionStamp = false) },
        rasterWriter: (File, PlanDrawing, PlanSheetSource, PlanExportCrop?, OutputStream, (Quantity) -> String, (String) -> String) -> Unit =
            { _, _, _, _, _, _, _ -> error("Raster fallback requires an Android Context.") },
    ) {
        require(source.drawingId == drawing.id && source.sha256 == drawing.sha256)
        if (!vector) {
            rasterWriter(sourceFile, drawing, source, crop, out, format, routeLabel)
            return
        }
        writeSheetVectorPdf(
            sourceFile = sourceFile,
            cacheDir = cacheDir,
            drawing = drawing,
            source = source,
            crop = crop,
            out = out,
            format = format,
            routeLabel = routeLabel,
            initPdfBox = initPdfBox,
            overlayWriter = overlayWriter,
        )
    }

    internal fun writeSheetVectorPdf(
        sourceFile: File,
        cacheDir: File,
        drawing: PlanDrawing,
        source: PlanSheetSource,
        crop: PlanExportCrop?,
        out: OutputStream,
        format: (Quantity) -> String,
        routeLabel: (String) -> String = { "Run" },
        initPdfBox: () -> Unit = {},
        overlayWriter: (File, File, PlanDrawing, List<Int>, (Quantity) -> String, (String) -> String) -> List<Pair<Int, Int>> =
            { src, ovl, drw, pages, fmt, rLbl -> writeOverlay(src, ovl, drw, pages, fmt, rLbl, includeRevisionStamp = false) },
    ) {
        require(source.drawingId == drawing.id && source.sha256 == drawing.sha256)
        validateSourcePdf(sourceFile)
        initPdfBox()
        PDDocument.load(sourceFile, pdfBoxMemory(cacheDir, sourceFile.length())).use { original ->
            original.isAllSecurityToBeRemoved = true
            if (source.page !in 0 until original.numberOfPages) {
                throw IOException("Sheet refers to missing PDF page ${source.page + 1}.")
            }
            val sourcePage = original.getPage(source.page)
            val sourceBox = sourcePage.cropBox ?: sourcePage.mediaBox
                ?: throw IOException("This PDF page has no bounds.")
            if (!sourceBox.width.isFinite() || !sourceBox.height.isFinite() ||
                sourceBox.width <= 0f || sourceBox.height <= 0f
            ) {
                throw IOException("This PDF page has an empty crop box.")
            }
            val targetCropBox = crop?.let { cropBoxInUserSpace(sourceBox, sourcePage.rotation, it) }
            if (targetCropBox != null && (
                    !targetCropBox.width.isFinite() || !targetCropBox.height.isFinite() ||
                        targetCropBox.width <= 0f || targetCropBox.height <= 0f
                    )
            ) {
                throw IOException("Invalid export crop bounds.")
            }
            val hasOverlay = hasPageAnnotations(drawing, source.page)
            val overlay = if (hasOverlay) File.createTempFile("plan-sheet-overlay-", ".pdf", cacheDir) else null
            try {
                val sizes = if (overlay != null) {
                    overlayWriter(sourceFile, overlay, drawing, listOf(source.page), format, routeLabel)
                } else emptyList()
                PDDocument(pdfBoxMemory(cacheDir, 0L)).use { exported ->
                    exported.isAllSecurityToBeRemoved = true
                    val page = importSinglePage(exported, sourcePage)
                    if (overlay != null) {
                        PDDocument.load(overlay, pdfBoxMemory(cacheDir, overlay.length())).use { markup ->
                            val layers = LayerUtility(exported)
                            appendOverlayForm(exported, page, layers, markup, 0, sizes[0])
                        }
                    }
                    if (targetCropBox != null) {
                        page.cropBox = targetCropBox
                    }
                    stampVectorHeader(exported, page, source)
                    stampDeterministicDocumentId(
                        exported,
                        "sheet-export|${source.drawingId}|${source.page}|$crop|${DrawingJson.encode(drawing)}",
                    )
                    exported.save(out)
                }
            } finally {
                overlay?.delete()
            }
        }
    }

    private fun appendOverlayForm(
        document: PDDocument,
        page: PDPage,
        layers: LayerUtility,
        markup: PDDocument,
        markupPageIndex: Int,
        size: Pair<Int, Int>,
    ) {
        val form = layers.importPageAsForm(markup, markupPageIndex)
        // Clear any inherited form matrix so overlayMatrix maps directly into the page space.
        form.cosObject.removeItem(COSName.MATRIX)
        val (width, height) = size
        PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.saveGraphicsState()
            stream.transform(overlayMatrix(page, width.toFloat(), height.toFloat()))
            stream.drawForm(form)
            stream.restoreGraphicsState()
        }
    }

    private fun importSinglePage(target: PDDocument, sourcePage: PDPage): PDPage {
        val imported = target.importPage(sourcePage)
        if (!sourcePage.cosObject.containsKey(COSName.RESOURCES)) {
            sourcePage.resources?.let { imported.resources = it }
        }
        imported.cosObject.removeItem(COSName.B)
        imported.cosObject.removeItem(COSName.STRUCT_PARENTS)
        if (imported.cosObject.containsKey(COSName.ANNOTS)) {
            imported.annotations.forEach { annot ->
                annot.setPage(imported)
                if (annot is PDAnnotationLink) {
                    val dest = runCatching { annot.destination }.getOrNull()
                    if (dest is PDPageDestination) dest.page = null
                    val action = annot.action
                    if (action is PDActionGoTo) {
                        val goDest = action.destination
                        if (goDest is PDPageDestination) goDest.page = null
                    }
                }
            }
        }
        return imported
    }

    private fun stampVectorHeader(document: PDDocument, page: PDPage, source: PlanSheetSource) {
        val box = page.cropBox ?: page.mediaBox ?: return
        val turn = ((page.rotation % 360) + 360) % 360
        val dispW = if (turn == 90 || turn == 270) box.height else box.width
        val dispH = if (turn == 90 || turn == 270) box.width else box.height
        if (dispW <= 0f || dispH <= 0f) return

        val rawLines = sheetHeaderLines(source)
        val baseFontSize = 10.5f
        val lineHeight = 13f
        val padX = 7f
        val padY = 5f
        val usePdfBoxFont = PDFBoxResourceLoader.isReady()
        val font: PDFont? = if (usePdfBoxFont) PDType1Font.HELVETICA_BOLD else null
        val lines = rawLines.map { line ->
            if (font != null) encodeSafeText(font, line) else encodeWinAnsiFallback(line)
        }
        val maxTextW = lines.maxOf { line ->
            if (font != null) font.getStringWidth(line) / 1000f * baseFontSize
            else measureHelveticaBoldPoints(line, baseFontSize)
        }.coerceAtLeast(1f)
        val rawBadgeW = maxTextW + padX * 2f
        val rawBadgeH = lineHeight * lines.size + padY * 2f
        val margin = minOf(10f, dispW * 0.05f, dispH * 0.05f)
        val availW = (dispW - margin * 2f).coerceAtLeast(1f)
        val availH = (dispH - margin * 2f).coerceAtLeast(1f)
        val scale = minOf(1f, availW / rawBadgeW, availH / rawBadgeH)

        val badgeW = rawBadgeW * scale
        val badgeH = rawBadgeH * scale
        val boxLeft = margin
        val boxBottom = dispH - margin - badgeH
        val fontSize = baseFontSize * scale
        val textX = boxLeft + padX * scale
        val fallbackFontName = if (font == null) ensureStandardHelveticaBoldFont(page) else null

        PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.saveGraphicsState()
            stream.transform(overlayMatrix(page, dispW, dispH))
            stream.setNonStrokingColor(1f, 1f, 1f)
            stream.addRect(boxLeft, boxBottom, badgeW, badgeH)
            stream.fill()

            stream.setStrokingColor(21f / 255f, 92f / 255f, 189f / 255f)
            stream.setLineWidth((1.2f * scale).coerceAtLeast(0.4f))
            stream.addRect(boxLeft, boxBottom, badgeW, badgeH)
            stream.stroke()

            stream.setNonStrokingColor(21f / 255f, 92f / 255f, 189f / 255f)
            lines.forEachIndexed { index, line ->
                val baseline = boxBottom + badgeH - (padY + baseFontSize * 0.9f + index * lineHeight) * scale
                if (font != null) {
                    stream.beginText()
                    stream.setFont(font, fontSize)
                    stream.newLineAtOffset(textX, baseline)
                    stream.showText(line)
                    stream.endText()
                } else {
                    val escaped = escapePdfLiteral(line)
                    appendTextOp(
                        stream,
                        String.format(
                            Locale.US,
                            "BT /%s %.4f Tf %.4f %.4f Td (%s) Tj ET\n",
                            fallbackFontName,
                            fontSize,
                            textX,
                            baseline,
                            escaped,
                        ),
                    )
                }
            }
            stream.restoreGraphicsState()
        }
    }

    @Suppress("DEPRECATION")
    private fun appendTextOp(stream: PDPageContentStream, commands: String) {
        stream.appendRawCommands(commands)
    }

    private fun ensureStandardHelveticaBoldFont(page: PDPage): String {
        val resources = page.resources ?: PDResources().also { page.resources = it }
        val resDict = resources.cosObject
        val fontsDict = (resDict.getDictionaryObject(COSName.FONT) as? COSDictionary)
            ?: COSDictionary().also { resDict.setItem(COSName.FONT, it) }
        var index = 1
        while (fontsDict.containsKey("CCHdr$index")) index++
        val key = "CCHdr$index"
        val fontDict = COSDictionary().apply {
            setItem(COSName.TYPE, COSName.FONT)
            setItem(COSName.SUBTYPE, COSName.TYPE1)
            setName(COSName.BASE_FONT, "Helvetica-Bold")
            setItem(COSName.ENCODING, COSName.WIN_ANSI_ENCODING)
        }
        fontsDict.setItem(COSName.getPDFName(key), fontDict)
        return key
    }

    private fun encodeWinAnsiFallback(text: String): String = buildString(text.length) {
        for (ch in text) {
            val code = ch.code
            when {
                ch == '\n' || ch == '\r' || ch == '\t' -> append(' ')
                code in 32..126 || code in 160..255 -> append(ch)
                else -> append('?')
            }
        }
    }

    private fun escapePdfLiteral(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '\\', '(', ')' -> {
                    append('\\')
                    append(ch)
                }
                else -> {
                    val code = ch.code
                    if (code in 32..126) append(ch)
                    else append('\\').append((code and 0xff).toString(8).padStart(3, '0'))
                }
            }
        }
    }

    internal fun measureHelveticaBoldPoints(text: String, fontSize: Float): Float {
        var total = 0
        for (ch in text) {
            val code = ch.code
            total += if (code in 32..126) HELVETICA_BOLD_WIDTHS[code - 32] else 600
        }
        return total / 1000f * fontSize
    }

    internal fun cropBoxInUserSpace(
        sourceBox: PDRectangle,
        rotation: Int,
        crop: PlanExportCrop,
    ): PDRectangle {
        val llx = sourceBox.lowerLeftX
        val lly = sourceBox.lowerLeftY
        val urx = sourceBox.upperRightX
        val ury = sourceBox.upperRightY
        val cw = sourceBox.width
        val ch = sourceBox.height
        val turn = ((rotation % 360) + 360) % 360
        val dispW = if (turn == 90 || turn == 270) ch else cw
        val dispH = if (turn == 90 || turn == 270) cw else ch
        require(crop.left < dispW && crop.top < dispH && crop.right <= dispW + 1f && crop.bottom <= dispH + 1f) {
            "Crop $crop exceeds displayed page bounds ${dispW}x$dispH."
        }
        val left = crop.left.coerceIn(0f, dispW)
        val top = crop.top.coerceIn(0f, dispH)
        val right = crop.right.coerceIn(0f, dispW)
        val bottom = crop.bottom.coerceIn(0f, dispH)
        require(right > left && bottom > top) {
            "Crop $crop has non-positive size within displayed page bounds ${dispW}x$dispH."
        }
        return when (turn) {
            90 -> PDRectangle(llx + top, lly + left, bottom - top, right - left)
            180 -> PDRectangle(urx - right, lly + top, right - left, bottom - top)
            270 -> PDRectangle(urx - bottom, ury - right, bottom - top, right - left)
            else -> PDRectangle(llx + left, ury - bottom, right - left, bottom - top)
        }
    }

    internal fun sheetHeaderLines(source: PlanSheetSource): List<String> = listOf(
        "Sheet ${source.sheetId}",
        source.revision?.let { "Revision $it" } ?: "Revision unassigned",
    )

    internal fun routeAnnotationLabel(route: PlanRunRoute, routeLabel: (String) -> String): String {
        val name = routeLabel(route.runId)
        return if (route.circuitTag.isBlank()) name else "$name · ${route.circuitTag}"
    }

    private fun hasPageAnnotations(drawing: PlanDrawing, page: Int): Boolean =
        drawing.marks.any { it.page == page && it.symbol?.counts != false } ||
            drawing.paths.any { it.page == page } ||
            drawing.routes.any { it.page == page } ||
            drawing.measurements.any { it.page == page }

    private fun encodeSafeText(font: PDFont, text: String): String = buildString(text.length) {
        for (ch in text) {
            if (ch == '\n' || ch == '\r' || ch == '\t') {
                append(' ')
                continue
            }
            val ok = runCatching { font.encode(ch.toString()) }.isSuccess
            append(if (ok) ch else '?')
        }
    }

    private fun drawSheetHeader(canvas: Canvas, width: Float, source: PlanSheetSource, paint: Paint) {
        val lines = sheetHeaderLines(source)
        paint.color = Color.BLACK
        paint.style = Paint.Style.FILL
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = 11f
        lines.forEachIndexed { index, line ->
            paint.textScaleX = 1f
            paint.textScaleX = min(1f, (width - 16f) / paint.measureText(line).coerceAtLeast(1f))
            canvas.drawText(line, 8f, 13f + index * 14f, paint)
        }
        paint.textScaleX = 1f
    }

    private fun writeStampedSheet(bitmap: Bitmap, region: PlanExportCrop, source: PlanSheetSource, out: OutputStream) {
        val header = 36
        val width = maxOf(180, ceil(region.width).toInt())
        val left = (width - region.width) / 2
        val document = PdfDocument()
        try {
            val page = document.startPage(PdfDocument.PageInfo.Builder(width, ceil(region.height).toInt() + header, 1).create())
            try {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                drawSheetHeader(page.canvas, width.toFloat(), source, paint)
                page.canvas.drawBitmap(bitmap, null, RectF(left, header.toFloat(), left + region.width, header + region.height), paint)
            } finally {
                document.finishPage(page)
            }
            document.writeTo(out)
        } finally {
            document.close()
        }
    }

    /** The form uses bottom-left coordinates in the displayed page orientation. */
    private fun overlayMatrix(page: PDPage, width: Float, height: Float): Matrix {
        val crop = page.cropBox ?: page.mediaBox ?: throw IOException("PDF page has no bounds.")
        val x = crop.lowerLeftX
        val y = crop.lowerLeftY
        val w = crop.width
        val h = crop.height
        if (!width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f ||
            !w.isFinite() || !h.isFinite() || w <= 0f || h <= 0f
        ) {
            throw IOException("Invalid PDF page dimensions.")
        }
        val rotation = ((page.rotation % 360) + 360) % 360
        return when (rotation) {
            90 -> Matrix(0f, h / width, -w / height, 0f, x + w, y)
            180 -> Matrix(-w / width, 0f, 0f, -h / height, x + w, y + h)
            270 -> Matrix(0f, -h / width, w / height, 0f, x, y + h)
            else -> Matrix(w / width, 0f, 0f, h / height, x, y)
        }
    }
}

internal val HELVETICA_BOLD_WIDTHS = intArrayOf(
    278, 333, 474, 556, 556, 889, 722, 278, 333, 333, 389, 584, 278, 333, 278, 278,
    556, 556, 556, 556, 556, 556, 556, 556, 556, 556, 333, 333, 584, 584, 584, 611,
    975, 722, 722, 722, 722, 667, 611, 778, 722, 278, 556, 722, 611, 833, 722, 778,
    667, 778, 722, 667, 611, 722, 667, 944, 667, 667, 611, 333, 278, 333, 584, 556,
    278, 556, 611, 556, 611, 556, 333, 611, 611, 278, 278, 556, 278, 889, 611, 611,
    611, 611, 389, 556, 333, 611, 556, 778, 556, 556, 500, 389, 280, 389, 584,
)

private val dashCache = LruCache<String, DashPathEffect>(32)

private fun dashEffectFor(dash: PlanDashStyle, width: Float): DashPathEffect? {
    if (dash == PlanDashStyle.SOLID) return null
    val key = "${dash.name}:${(width * 10f).roundToInt()}"
    return dashCache.get(key) ?: when (dash) {
        PlanDashStyle.SOLID -> null
        PlanDashStyle.DASHED -> DashPathEffect(floatArrayOf(maxOf(4f, width * 4f), maxOf(3f, width * 2.5f)), 0f)
        PlanDashStyle.DOTTED -> DashPathEffect(floatArrayOf(maxOf(1f, width * 0.6f), maxOf(3f, width * 2.5f)), 0f)
    }?.also { dashCache.put(key, it) }
}

/**
 * Used for the on-screen markup and its vector appearance in an exported PDF. The editor passes
 * its own [paint] and [path] so drawing every mark each frame allocates nothing; both are reset here.
 */
fun drawPlanMark(
    canvas: Canvas,
    mark: PlanMark,
    paint: Paint = Paint(),
    path: Path = Path(),
    dimensionLabel: ((PlanMark) -> String?)? = null,
    /** Artwork for `custom:` symbol marks (the drawing's [PlanDrawing.customSymbols]). */
    customSymbols: List<PlanCustomSymbol> = emptyList(),
    /** Draw pending and rejected symbols in their review styles (false: draw only accepted ones). */
    showReview: Boolean = true,
) {
    val points = mark.points
    val first = points.first()
    val last = points.last()
    val x = first.x.toFloat()
    val y = first.y.toFloat()
    val endX = last.x.toFloat()
    val endY = last.y.toFloat()
    val width = mark.width.toFloat()
    val baseColor = mark.color?.toInt() ?: if (mark.kind == PlanMarkKind.HIGHLIGHT) 0x66ffe43c else 0xff155cbd.toInt()
    val effectiveAlpha = (Color.alpha(baseColor) * mark.opacity).roundToInt().coerceIn(0, 255)
    val dashEffect = dashEffectFor(mark.dash, width)

    fun resetStrokePaint() {
        paint.reset()
        paint.isAntiAlias = true
        paint.color = baseColor
        paint.alpha = effectiveAlpha
        paint.strokeWidth = width
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        paint.pathEffect = dashEffect
    }

    fun applyFillPaint(): Boolean {
        val fill = mark.fillColor?.toInt() ?: return false
        if (mark.fillOpacity <= 0f) return false
        paint.reset()
        paint.isAntiAlias = true
        paint.color = fill
        paint.alpha = (255f * mark.fillOpacity * mark.opacity).roundToInt().coerceIn(0, 255)
        paint.style = Paint.Style.FILL
        return true
    }

    resetStrokePaint()
    when (mark.kind) {
        PlanMarkKind.INK, PlanMarkKind.HIGHLIGHT -> {
            paint.pathEffect = null
            if (points.size == 1) {
                canvas.drawCircle(x, y, width * (mark.pressures.firstOrNull() ?: 1f) / 2, paint)
            } else if (paint.alpha == 255 && mark.pressures.isNotEmpty()) {
                for (index in 0 until points.lastIndex) {
                    val from = points[index]
                    val to = points[index + 1]
                    paint.strokeWidth = width * (mark.pressures[index] + mark.pressures[index + 1]) / 2
                    canvas.drawLine(from.x.toFloat(), from.y.toFloat(), to.x.toFloat(), to.y.toFloat(), paint)
                }
            } else {
                path.reset()
                path.moveTo(x, y)
                for (index in 1 until points.size) path.lineTo(points[index].x.toFloat(), points[index].y.toFloat())
                paint.style = Paint.Style.STROKE
                canvas.drawPath(path, paint)
            }
        }
        PlanMarkKind.LINE, PlanMarkKind.ARROW -> {
            paint.style = Paint.Style.STROKE
            canvas.drawLine(x, y, endX, endY, paint)
            paint.pathEffect = null
            val arrowStyle = mark.arrowStyle ?: if (mark.kind == PlanMarkKind.ARROW) PlanArrowStyle.END else PlanArrowStyle.NONE
            drawStyledArrowHeads(canvas, paint, path, arrowStyle, x, y, endX, endY)
        }
        PlanMarkKind.RECTANGLE -> {
            val left = minOf(x, endX)
            val top = minOf(y, endY)
            val right = maxOf(x, endX)
            val bottom = maxOf(y, endY)
            if (applyFillPaint()) {
                canvas.drawRect(left, top, right, bottom, paint)
                resetStrokePaint()
            }
            paint.style = Paint.Style.STROKE
            canvas.drawRect(left, top, right, bottom, paint)
        }
        PlanMarkKind.TEXT -> {
            paint.pathEffect = null
            paint.textSize = width
            val lines = mark.text.lines()
            val fm = paint.fontMetrics
            val lineHeight = (fm.descent - fm.ascent).coerceAtLeast(width)
            if (applyFillPaint()) {
                val inset = width * 0.25f
                val maxW = lines.maxOfOrNull { paint.measureText(it) } ?: 0f
                canvas.drawRoundRect(
                    x - inset,
                    y - inset * 0.5f,
                    x + maxW + inset,
                    y + lines.size * lineHeight + inset * 0.5f,
                    inset,
                    inset,
                    paint,
                )
                resetStrokePaint()
                paint.pathEffect = null
                paint.textSize = width
            }
            paint.style = Paint.Style.FILL
            drawMultilineText(canvas, mark.text, x, y - fm.ascent, lineHeight, paint)
        }
        PlanMarkKind.CALLOUT -> {
            paint.pathEffect = null
            val hasFill = mark.fillColor != null && mark.fillOpacity > 0f
            drawCalloutNote(
                canvas = canvas,
                paint = paint,
                anchorX = x,
                anchorY = y,
                boxLeft = endX,
                boxTop = endY,
                edgeStartX = x,
                edgeStartY = y,
                text = mark.text,
                fontSize = width,
                strokeColor = baseColor,
                strokeAlpha = effectiveAlpha,
                fillColor = mark.fillColor?.toInt() ?: Color.TRANSPARENT,
                fillAlpha = if (hasFill) (255f * mark.fillOpacity * mark.opacity).roundToInt().coerceIn(0, 255) else 0,
            )
        }
        PlanMarkKind.DIMENSION -> {
            val len = hypot(endX - x, endY - y)
            if (len <= 0f) return
            val nx = -(endY - y) / len
            val ny = (endX - x) / len
            val tickHalf = maxOf(6f, width * 3.5f)
            // Witness extension ticks are always solid.
            paint.pathEffect = null
            paint.style = Paint.Style.STROKE
            canvas.drawLine(x - nx * tickHalf, y - ny * tickHalf, x + nx * tickHalf, y + ny * tickHalf, paint)
            canvas.drawLine(endX - nx * tickHalf, endY - ny * tickHalf, endX + nx * tickHalf, endY + ny * tickHalf, paint)
            // Main dimension line
            paint.pathEffect = dashEffect
            canvas.drawLine(x, y, endX, endY, paint)
            paint.pathEffect = null
            val arrowStyle = mark.arrowStyle ?: PlanArrowStyle.BOTH
            drawStyledArrowHeads(canvas, paint, path, arrowStyle, x, y, endX, endY)
            // Bold legible label offset off the dimension line, transparent by default (optional fill via style).
            val labelText = dimensionLabel?.invoke(mark) ?: mark.text.ifBlank { "Dimension" }
            val labelSize = maxOf(18f, width * 7.5f).coerceAtMost(44f)
            paint.typeface = Typeface.DEFAULT_BOLD
            paint.textSize = labelSize
            val textW = paint.measureText(labelText)
            // Orient normal toward screen top so label sits cleanly above horizontal lines.
            val upNx = if (ny > 0f) -nx else nx
            val upNy = if (ny > 0f) -ny else ny
            val cx = (x + endX) / 2f + upNx * (labelSize * 0.72f)
            val cy = (y + endY) / 2f + upNy * (labelSize * 0.72f)
            val fm = paint.fontMetrics
            val baselineY = cy - (fm.ascent + fm.descent) / 2f
            if (applyFillPaint()) {
                val padX = labelSize * 0.35f
                val padY = labelSize * 0.25f
                canvas.drawRoundRect(
                    cx - textW / 2f - padX,
                    baselineY + fm.ascent - padY,
                    cx + textW / 2f + padX,
                    baselineY + fm.descent + padY,
                    3f,
                    3f,
                    paint,
                )
            }
            paint.textAlign = Paint.Align.CENTER
            if (mark.fillColor != null && mark.fillOpacity > 0f) {
                paint.style = Paint.Style.FILL
                paint.color = baseColor
                paint.alpha = effectiveAlpha
                canvas.drawText(labelText, cx, baselineY, paint)
            } else {
                drawHaloText(canvas, paint, labelText, cx, baselineY, baseColor, effectiveAlpha)
            }
            paint.textAlign = Paint.Align.LEFT
        }
        PlanMarkKind.CLOUD -> {
            val left = minOf(x, endX)
            val top = minOf(y, endY)
            val right = maxOf(x, endX)
            val bottom = maxOf(y, endY)
            buildCloudPath(path, left, top, right, bottom, maxOf(10f, width * 5f))
            if (applyFillPaint()) {
                canvas.drawPath(path, paint)
                resetStrokePaint()
            }
            paint.style = Paint.Style.STROKE
            canvas.drawPath(path, paint)
            if (mark.text.isNotBlank()) {
                drawTextInsideRect(
                    canvas = canvas,
                    paint = paint,
                    text = mark.text,
                    left = left,
                    top = top,
                    right = right,
                    bottom = bottom,
                    preferredSize = maxOf(11f, width * 4.5f),
                    color = baseColor,
                    alpha = effectiveAlpha,
                )
            }
        }
        PlanMarkKind.CLOUD_CALLOUT -> {
            val p1 = points.getOrElse(1) { first }
            val left = minOf(x, p1.x.toFloat())
            val top = minOf(y, p1.y.toFloat())
            val right = maxOf(x, p1.x.toFloat())
            val bottom = maxOf(y, p1.y.toFloat())
            val fontSize = maxOf(width, 9f)
            val strokeW = maxOf(1.6f, fontSize / 7.0f)
            paint.strokeWidth = strokeW
            buildCloudPath(path, left, top, right, bottom, maxOf(10f, strokeW * 6f))
            if (applyFillPaint()) {
                canvas.drawPath(path, paint)
                resetStrokePaint()
                paint.strokeWidth = strokeW
            }
            paint.style = Paint.Style.STROKE
            canvas.drawPath(path, paint)
            paint.pathEffect = null
            drawTextInsideRect(
                canvas = canvas,
                paint = paint,
                text = mark.text.ifBlank { "Revision" },
                left = left,
                top = top,
                right = right,
                bottom = bottom,
                preferredSize = fontSize,
                color = baseColor,
                alpha = effectiveAlpha,
            )
        }
        PlanMarkKind.PHOTO -> {
            paint.pathEffect = null
            val badge = maxOf(18f, min(width, 48f))
            val half = badge / 2f
            paint.style = Paint.Style.FILL
            paint.color = mark.fillColor?.toInt() ?: baseColor
            paint.alpha = effectiveAlpha
            canvas.drawRoundRect(x - half, y - half, x + half, y + half, badge * 0.22f, badge * 0.22f, paint)
            // Inner camera body & lens in white
            paint.color = Color.WHITE
            paint.alpha = effectiveAlpha
            val bodyW = badge * 0.56f
            val bodyH = badge * 0.38f
            canvas.drawRoundRect(x - bodyW / 2f, y - bodyH / 2f + badge * 0.04f, x + bodyW / 2f, y + bodyH / 2f + badge * 0.04f, 2f, 2f, paint)
            paint.color = mark.fillColor?.toInt() ?: baseColor
            canvas.drawCircle(x, y + badge * 0.04f, badge * 0.11f, paint)
            if (mark.text.isNotBlank()) {
                drawBadgeCaption(canvas, paint, x + half + 4f, y, mark.text, maxOf(10f, badge * 0.45f), baseColor, effectiveAlpha)
            }
        }
        PlanMarkKind.DETAIL_LINK -> {
            paint.pathEffect = null
            val badge = maxOf(18f, min(width, 48f))
            val r = badge / 2f
            paint.style = Paint.Style.FILL
            paint.color = mark.fillColor?.toInt() ?: Color.WHITE
            paint.alpha = (235f * mark.opacity).roundToInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, r, paint)
            paint.style = Paint.Style.STROKE
            paint.color = baseColor
            paint.alpha = effectiveAlpha
            paint.strokeWidth = maxOf(1.5f, badge * 0.09f)
            canvas.drawCircle(x, y, r, paint)
            canvas.drawCircle(x, y, r * 0.72f, paint)
            paint.style = Paint.Style.FILL
            paint.typeface = Typeface.DEFAULT_BOLD
            val label = mark.text.ifBlank { "Detail" }
            drawBadgeCaption(canvas, paint, x + r + 4f, y, label, maxOf(10f, badge * 0.45f), baseColor, effectiveAlpha)
        }
        PlanMarkKind.SYMBOL -> DeviceGlyphs.drawSymbolMark(canvas, mark, paint, customSymbols, showReview)
    }
}

private fun drawMultilineText(canvas: Canvas, text: String, left: Float, firstBaseline: Float, lineHeight: Float, paint: Paint) {
    var line = 0
    var start = 0
    while (start <= text.length) {
        val end = text.indexOf('\n', start).let { if (it < 0) text.length else it }
        canvas.drawText(text, start, end, left, firstBaseline + lineHeight * line, paint)
        line++
        start = end + 1
    }
}

private fun drawHaloText(
    canvas: Canvas,
    paint: Paint,
    text: String,
    x: Float,
    baselineY: Float,
    color: Int,
    alpha: Int,
) {
    val prevStrokeJoin = paint.strokeJoin
    val prevStrokeWidth = paint.strokeWidth
    paint.style = Paint.Style.STROKE
    paint.strokeJoin = Paint.Join.ROUND
    paint.strokeWidth = maxOf(1.2f, paint.textSize * 0.18f)
    paint.color = Color.WHITE
    paint.alpha = (alpha * 0.86f).roundToInt().coerceIn(0, 255)
    canvas.drawText(text, x, baselineY, paint)
    paint.strokeWidth = prevStrokeWidth
    paint.strokeJoin = prevStrokeJoin
    paint.style = Paint.Style.FILL
    paint.color = color
    paint.alpha = alpha
    canvas.drawText(text, x, baselineY, paint)
}

private fun wrapLines(text: String, paint: Paint, maxWidth: Float): List<String> {
    val result = mutableListOf<String>()
    for (paragraph in text.lines()) {
        if (paragraph.isBlank()) {
            result += ""
            continue
        }
        val words = paragraph.trim().split(Regex("""\s+"""))
        var current = ""
        for (word in words) {
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (current.isNotEmpty() && paint.measureText(candidate) > maxWidth) {
                result += current
                current = word
            } else {
                current = candidate
            }
        }
        if (current.isNotEmpty()) result += current
    }
    return if (result.isEmpty()) listOf("") else result
}

private fun drawTextInsideRect(
    canvas: Canvas,
    paint: Paint,
    text: String,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    preferredSize: Float,
    color: Int,
    alpha: Int,
) {
    val boxW = abs(right - left).coerceAtLeast(12f)
    val boxH = abs(bottom - top).coerceAtLeast(12f)
    val innerW = boxW * 0.78f
    val innerH = boxH * 0.78f
    paint.typeface = Typeface.DEFAULT_BOLD
    var size = preferredSize.coerceIn(7f, maxOf(7f, innerH * 0.6f))
    var lines = emptyList<String>()
    var lineH = size
    for (attempt in 0 until 8) {
        paint.textSize = size
        lines = wrapLines(text, paint, innerW)
        val fm = paint.fontMetrics
        lineH = (fm.descent - fm.ascent).coerceAtLeast(size)
        val widest = lines.maxOfOrNull { paint.measureText(it) } ?: 0f
        if (lines.size * lineH <= innerH && widest <= innerW) break
        if (size <= 7f) break
        size = max(7f, size * 0.82f)
    }
    paint.textSize = size
    val fm = paint.fontMetrics
    lineH = (fm.descent - fm.ascent).coerceAtLeast(size)
    val totalH = lines.size * lineH
    val startY = (top + bottom) / 2f - totalH / 2f - fm.ascent
    val cx = (left + right) / 2f
    paint.textAlign = Paint.Align.CENTER
    lines.forEachIndexed { index, line ->
        drawHaloText(canvas, paint, line, cx, startY + index * lineH, color, alpha)
    }
    paint.textAlign = Paint.Align.LEFT
}

private fun drawCalloutNote(
    canvas: Canvas,
    paint: Paint,
    anchorX: Float,
    anchorY: Float,
    boxLeft: Float,
    boxTop: Float,
    edgeStartX: Float,
    edgeStartY: Float,
    text: String,
    fontSize: Float,
    strokeColor: Int,
    strokeAlpha: Int,
    fillColor: Int,
    fillAlpha: Int,
) {
    paint.textSize = fontSize
    val inset = fontSize * .35f
    val lines = text.lines()
    val fm = paint.fontMetrics
    val lineHeight = (fm.descent - fm.ascent).coerceAtLeast(fontSize)
    val right = boxLeft + (lines.maxOfOrNull { paint.measureText(it) } ?: 0f) + inset * 2
    val bottom = boxTop + lines.size * lineHeight + inset * 2
    paint.strokeWidth = maxOf(1.2f, fontSize / 8f)
    paint.color = strokeColor
    paint.alpha = strokeAlpha
    val edgeX = edgeStartX.coerceIn(boxLeft, right)
    val edgeY = edgeStartY.coerceIn(boxTop, bottom)
    if (edgeX != anchorX || edgeY != anchorY) {
        canvas.drawLine(anchorX, anchorY, edgeX, edgeY, paint)
        drawArrowHead(canvas, paint, edgeX, edgeY, anchorX, anchorY)
    }
    if (fillAlpha > 0) {
        paint.style = Paint.Style.FILL
        paint.color = fillColor
        paint.alpha = fillAlpha
        canvas.drawRect(boxLeft, boxTop, right, bottom, paint)
    }
    paint.color = strokeColor
    paint.alpha = strokeAlpha
    paint.style = Paint.Style.STROKE
    canvas.drawRect(boxLeft, boxTop, right, bottom, paint)
    paint.style = Paint.Style.FILL
    drawMultilineText(canvas, text, boxLeft + inset, boxTop + inset - fm.ascent, lineHeight, paint)
}

private fun drawBadgeCaption(
    canvas: Canvas,
    paint: Paint,
    x: Float,
    centerY: Float,
    text: String,
    textSize: Float,
    color: Int,
    alpha: Int,
) {
    paint.typeface = Typeface.DEFAULT_BOLD
    paint.textSize = textSize
    val fm = paint.fontMetrics
    val baselineY = centerY - (fm.ascent + fm.descent) / 2f
    drawHaloText(canvas, paint, text, x, baselineY, color, alpha)
}

private fun buildCloudPath(path: Path, left: Float, top: Float, right: Float, bottom: Float, stepTarget: Float) {
    path.reset()
    val w = right - left
    val h = bottom - top
    if (w <= 0f || h <= 0f) {
        path.addRect(left, top, right, bottom, Path.Direction.CW)
        return
    }
    path.moveTo(left, top)
    fun addEdge(x1: Float, y1: Float, x2: Float, y2: Float, outX: Float, outY: Float) {
        val len = hypot(x2 - x1, y2 - y1)
        val count = (len / stepTarget).roundToInt().coerceIn(2, 32)
        val segLen = len / count
        val bulge = segLen * 0.45f
        for (i in 0 until count) {
            val t0 = i.toFloat() / count
            val t1 = (i + 1).toFloat() / count
            val sx = x1 + (x2 - x1) * t0
            val sy = y1 + (y2 - y1) * t0
            val ex = x1 + (x2 - x1) * t1
            val ey = y1 + (y2 - y1) * t1
            val cx = (sx + ex) / 2f + outX * bulge
            val cy = (sy + ey) / 2f + outY * bulge
            path.quadTo(cx, cy, ex, ey)
        }
    }
    addEdge(left, top, right, top, 0f, -1f)
    addEdge(right, top, right, bottom, 1f, 0f)
    addEdge(right, bottom, left, bottom, 0f, 1f)
    addEdge(left, bottom, left, top, -1f, 0f)
    path.close()
}

private fun drawStyledArrowHeads(
    canvas: Canvas,
    paint: Paint,
    path: Path,
    style: PlanArrowStyle,
    x: Float,
    y: Float,
    endX: Float,
    endY: Float,
) {
    when (style) {
        PlanArrowStyle.NONE -> Unit
        PlanArrowStyle.END -> drawArrowHead(canvas, paint, x, y, endX, endY)
        PlanArrowStyle.BOTH -> {
            drawArrowHead(canvas, paint, x, y, endX, endY)
            drawArrowHead(canvas, paint, endX, endY, x, y)
        }
        PlanArrowStyle.FILLED_END -> drawFilledArrowHead(canvas, paint, path, x, y, endX, endY)
        PlanArrowStyle.FILLED_BOTH -> {
            drawFilledArrowHead(canvas, paint, path, x, y, endX, endY)
            drawFilledArrowHead(canvas, paint, path, endX, endY, x, y)
        }
    }
}

private fun drawArrowHead(canvas: Canvas, paint: Paint, x: Float, y: Float, endX: Float, endY: Float) {
    val length = hypot(endX - x, endY - y)
    if (length == 0f) return
    val size = min(paint.strokeWidth * 5f, length * .45f)
    val angle = atan2(endY - y, endX - x)
    for (side in 0..1) {
        val direction = if (side == 0) angle - .52f else angle + .52f
        canvas.drawLine(endX, endY, endX - cos(direction) * size, endY - sin(direction) * size, paint)
    }
}

private fun drawFilledArrowHead(canvas: Canvas, paint: Paint, path: Path, x: Float, y: Float, endX: Float, endY: Float) {
    val length = hypot(endX - x, endY - y)
    if (length == 0f) return
    val size = min(paint.strokeWidth * 5.5f, length * .45f)
    val angle = atan2(endY - y, endX - x)
    val prevStyle = paint.style
    paint.style = Paint.Style.FILL
    path.reset()
    path.moveTo(endX, endY)
    path.lineTo(endX - cos(angle - .48f) * size, endY - sin(angle - .48f) * size)
    path.lineTo(endX - cos(angle + .48f) * size, endY - sin(angle + .48f) * size)
    path.close()
    canvas.drawPath(path, paint)
    paint.style = prevStyle
}
