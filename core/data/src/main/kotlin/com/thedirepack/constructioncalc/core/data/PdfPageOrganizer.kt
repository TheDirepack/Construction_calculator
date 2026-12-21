package com.thedirepack.constructioncalc.core.data

import android.content.Context
import com.thedirepack.constructioncalc.core.model.PlanDrawing
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import java.io.File
import java.io.IOException

/**
 * Crash-safe PDF page organization operations (permanent 90° rotation, page reorder, page delete,
 * and addendum PDF merge). Every operation writes to a temp file, validates the output PDF via
 * [verifyWrittenPdf], and commits via [PlanFiles.storeLocalPdf] so a failure can never corrupt
 * the existing PDF.
 */
object PdfPageOrganizer {

    /**
     * Remaps all page indices in [drawing] according to [newIndexForOldPage] (returning `null` for
     * deleted pages). Used after reordering or deleting pages so markups, measurements, zones,
     * calibration references, routes, paths, revisions, and internal detail links stay aligned.
     */
    fun remapDrawingPages(
        drawing: PlanDrawing,
        newIndexForOldPage: (Int) -> Int?,
    ): PlanDrawing {
        val newMarks = drawing.marks.mapNotNull { mark ->
            val mappedPage = newIndexForOldPage(mark.page) ?: return@mapNotNull null
            val mappedTarget = if (mark.targetPage != null && (mark.targetDrawingId == null || mark.targetDrawingId == drawing.id)) {
                newIndexForOldPage(mark.targetPage!!)
            } else {
                mark.targetPage
            }
            mark.copy(page = mappedPage, targetPage = mappedTarget)
        }
        val newMeasurements = drawing.measurements.mapNotNull { m ->
            val mapped = newIndexForOldPage(m.page) ?: return@mapNotNull null
            m.copy(page = mapped)
        }
        val newRoutes = drawing.routes.mapNotNull { r ->
            val mapped = newIndexForOldPage(r.page) ?: return@mapNotNull null
            r.copy(page = mapped)
        }
        val newPaths = drawing.paths.mapNotNull { p ->
            val mapped = newIndexForOldPage(p.page) ?: return@mapNotNull null
            p.copy(page = mapped)
        }
        val newZones = drawing.zones.mapNotNull { z ->
            val mapped = newIndexForOldPage(z.page) ?: return@mapNotNull null
            val refs = z.references.mapNotNull { ref ->
                val refPage = newIndexForOldPage(ref.page) ?: return@mapNotNull null
                ref.copy(page = refPage)
            }
            z.copy(page = mapped, references = refs)
        }
        val newCalRefs = drawing.calibration.references.mapNotNull { ref ->
            val mapped = newIndexForOldPage(ref.page) ?: return@mapNotNull null
            ref.copy(page = mapped)
        }
        val newPageModes = buildMap {
            for ((oldPage, mode) in drawing.calibration.pageModes) {
                val mapped = newIndexForOldPage(oldPage)
                if (mapped != null) put(mapped, mode)
            }
        }
        val newRevisions = buildMap {
            for ((oldPage, rev) in drawing.sheetRevisions) {
                val mapped = newIndexForOldPage(oldPage)
                if (mapped != null) put(mapped, rev)
            }
        }
        val newAlignments = drawing.overlayAlignments.mapNotNull { al ->
            val mappedBase = newIndexForOldPage(al.basePage) ?: return@mapNotNull null
            val mappedOther = if (al.otherDrawingId == drawing.id) {
                newIndexForOldPage(al.otherPage) ?: return@mapNotNull null
            } else {
                al.otherPage
            }
            al.copy(basePage = mappedBase, otherPage = mappedOther)
        }
        return drawing.copy(
            calibration = drawing.calibration.copy(
                references = newCalRefs,
                pageModes = newPageModes,
            ),
            zones = newZones,
            measurements = newMeasurements,
            marks = newMarks,
            routes = newRoutes,
            paths = newPaths,
            sheetRevisions = newRevisions,
            overlayAlignments = newAlignments,
        )
    }

    /** Permanently rotates [pageIndex] by [deltaDegrees] (multiple of 90) into [output]. */
    internal fun rotatePageToFile(source: File, pageIndex: Int, deltaDegrees: Int, output: File, cacheDir: File): Int {
        PDDocument.load(source, PlanExports.pdfBoxMemory(cacheDir, source.length())).use { doc ->
            val count = doc.numberOfPages
            if (pageIndex !in 0 until count) throw IOException("Page ${pageIndex + 1} is out of range.")
            val page = doc.getPage(pageIndex)
            val next = (((page.rotation + deltaDegrees) % 360) + 360) % 360
            page.rotation = next
            output.outputStream().use { out ->
                doc.save(out)
                out.flush()
                runCatching { out.fd.sync() }
            }
            verifyWrittenPdf(output, expectedPageCount = count, cacheDir = cacheDir, expectPieceInfo = false)
            return count
        }
    }

    /** Moves [fromIndex] to [toIndex] in [source] and writes the reordered PDF into [output]. */
    internal fun movePageToFile(source: File, fromIndex: Int, toIndex: Int, output: File, cacheDir: File): Int {
        PDDocument.load(source, PlanExports.pdfBoxMemory(cacheDir, source.length())).use { doc ->
            val count = doc.numberOfPages
            if (fromIndex !in 0 until count || toIndex !in 0 until count) {
                throw IOException("Page move is out of range.")
            }
            if (fromIndex != toIndex) {
                val moved = doc.getPage(fromIndex)
                val target = doc.getPage(toIndex)
                doc.pages.remove(moved)
                if (toIndex > fromIndex) {
                    doc.pages.insertAfter(moved, target)
                } else {
                    doc.pages.insertBefore(moved, target)
                }
            }
            output.outputStream().use { out ->
                doc.save(out)
                out.flush()
                runCatching { out.fd.sync() }
            }
            verifyWrittenPdf(output, expectedPageCount = count, cacheDir = cacheDir, expectPieceInfo = false)
            return count
        }
    }

    /** Removes [pageIndex] from [source] (requires >= 2 pages) and writes into [output]. */
    internal fun deletePageToFile(source: File, pageIndex: Int, output: File, cacheDir: File): Int {
        PDDocument.load(source, PlanExports.pdfBoxMemory(cacheDir, source.length())).use { doc ->
            val count = doc.numberOfPages
            if (count <= 1) throw IOException("Can't delete the only page in a PDF.")
            if (pageIndex !in 0 until count) throw IOException("Page ${pageIndex + 1} is out of range.")
            doc.removePage(pageIndex)
            output.outputStream().use { out ->
                doc.save(out)
                out.flush()
                runCatching { out.fd.sync() }
            }
            verifyWrittenPdf(output, expectedPageCount = count - 1, cacheDir = cacheDir, expectPieceInfo = false)
            return count - 1
        }
    }

    /** Appends all pages of [addendum] onto the end of [source] and writes into [output]. */
    internal fun appendPdfToFile(source: File, addendum: File, output: File, cacheDir: File): Int {
        PDDocument.load(source, PlanExports.pdfBoxMemory(cacheDir, source.length())).use { baseDoc ->
            PDDocument.load(addendum, PlanExports.pdfBoxMemory(cacheDir, addendum.length())).use { extraDoc ->
                val total = baseDoc.numberOfPages + extraDoc.numberOfPages
                if (total > PlanFiles.MAX_PAGES) {
                    throw IOException("Combined PDF exceeds the ${PlanFiles.MAX_PAGES}-page limit.")
                }
                for (i in 0 until extraDoc.numberOfPages) {
                    baseDoc.importPage(extraDoc.getPage(i))
                }
                output.outputStream().use { out ->
                    baseDoc.save(out)
                    out.flush()
                    runCatching { out.fd.sync() }
                }
                verifyWrittenPdf(output, expectedPageCount = total, cacheDir = cacheDir, expectPieceInfo = false)
                return total
            }
        }
    }

    /** Permanently rotates [pageIndex] 90° CW and commits the updated PDF into [PlanFiles]. */
    fun rotatePage(context: Context, source: File, pageIndex: Int, deltaDegrees: Int = 90): String {
        PDFBoxResourceLoader.init(context.applicationContext)
        ensureEnoughDiskSpace(source.length(), context.cacheDir, File(context.filesDir, "plan-pdfs"))
        val temp = File.createTempFile("cc-pdf-save-", ".pdf", context.cacheDir)
        return try {
            rotatePageToFile(source, pageIndex, deltaDegrees, temp, context.cacheDir)
            PlanFiles(context).storeLocalPdf(temp, validatePdf = true)
        } finally {
            runCatching { temp.delete() }
        }
    }

    /** Reorders [fromIndex] to [toIndex], commits the new PDF, and returns `(newSha256, remappedDrawing)`. */
    fun movePage(context: Context, source: File, drawing: PlanDrawing, fromIndex: Int, toIndex: Int): Pair<String, PlanDrawing> {
        PDFBoxResourceLoader.init(context.applicationContext)
        ensureEnoughDiskSpace(source.length(), context.cacheDir, File(context.filesDir, "plan-pdfs"))
        val temp = File.createTempFile("cc-pdf-save-", ".pdf", context.cacheDir)
        return try {
            movePageToFile(source, fromIndex, toIndex, temp, context.cacheDir)
            val newSha = PlanFiles(context).storeLocalPdf(temp, validatePdf = true)
            val remapped = remapDrawingPages(drawing) { old ->
                when {
                    old == fromIndex -> toIndex
                    fromIndex < toIndex && old in (fromIndex + 1)..toIndex -> old - 1
                    fromIndex > toIndex && old in toIndex until fromIndex -> old + 1
                    else -> old
                }
            }.copy(sha256 = newSha)
            newSha to remapped
        } finally {
            runCatching { temp.delete() }
        }
    }

    /** Deletes [pageIndex], commits the new PDF, and returns `(newSha256, remappedDrawing)`. */
    fun deletePage(context: Context, source: File, drawing: PlanDrawing, pageIndex: Int): Pair<String, PlanDrawing> {
        PDFBoxResourceLoader.init(context.applicationContext)
        ensureEnoughDiskSpace(source.length(), context.cacheDir, File(context.filesDir, "plan-pdfs"))
        val temp = File.createTempFile("cc-pdf-save-", ".pdf", context.cacheDir)
        return try {
            deletePageToFile(source, pageIndex, temp, context.cacheDir)
            val newSha = PlanFiles(context).storeLocalPdf(temp, validatePdf = true)
            val remapped = remapDrawingPages(drawing) { old ->
                when {
                    old == pageIndex -> null
                    old > pageIndex -> old - 1
                    else -> old
                }
            }.copy(sha256 = newSha)
            newSha to remapped
        } finally {
            runCatching { temp.delete() }
        }
    }

    /** Appends [addendum] pages onto [source] and commits the merged PDF into [PlanFiles]. */
    fun appendPdf(context: Context, source: File, addendum: File): String {
        PDFBoxResourceLoader.init(context.applicationContext)
        ensureEnoughDiskSpace(source.length() + addendum.length(), context.cacheDir, File(context.filesDir, "plan-pdfs"))
        val temp = File.createTempFile("cc-pdf-save-", ".pdf", context.cacheDir)
        return try {
            appendPdfToFile(source, addendum, temp, context.cacheDir)
            PlanFiles(context).storeLocalPdf(temp, validatePdf = true)
        } finally {
            runCatching { temp.delete() }
        }
    }
}
