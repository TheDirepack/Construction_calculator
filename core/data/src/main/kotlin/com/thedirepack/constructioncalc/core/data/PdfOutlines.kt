package com.thedirepack.constructioncalc.core.data

import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap

data class PdfOutlineEntry(
    val title: String,
    val page: Int,
    val depth: Int,
)

/** Reads ISO 32000 PDF `/Outlines` (bookmarks / TOC) safely, guarding against cyclic or deep outline trees. */
object PdfOutlines {
    const val MAX_DEPTH = 8
    const val MAX_ITEMS = 2000

    fun read(file: File, cacheDir: File? = null): List<PdfOutlineEntry> {
        PlanExports.validateSourcePdf(file)
        val scratchRoot = cacheDir ?: file.parentFile ?: File(System.getProperty("java.io.tmpdir") ?: ".")
        return PDDocument.load(file, PlanExports.pdfBoxMemory(scratchRoot, file.length())).use { doc ->
            read(doc)
        }
    }

    internal fun read(doc: PDDocument): List<PdfOutlineEntry> {
        val outline = doc.documentCatalog?.documentOutline ?: return emptyList()
        val firstRoot = outline.firstChild ?: return emptyList()

        val pageCount = doc.numberOfPages
        if (pageCount <= 0) return emptyList()

        val pageIndexByCos = IdentityHashMap<COSDictionary, Int>(pageCount)
        doc.pages.forEachIndexed { index, page ->
            pageIndexByCos[page.cosObject] = index
        }

        val entries = mutableListOf<PdfOutlineEntry>()
        val visited = Collections.newSetFromMap(IdentityHashMap<COSDictionary, Boolean>())
        val maxVisits = MAX_ITEMS * 4

        fun walkSiblings(start: PDOutlineItem?, depth: Int) {
            if (start == null || depth > MAX_DEPTH || entries.size >= MAX_ITEMS || visited.size >= maxVisits) return
            var current: PDOutlineItem? = start
            while (current != null && entries.size < MAX_ITEMS && visited.size < maxVisits) {
                val dict = current.cosObject
                if (!visited.add(dict)) break

                val title = current.title
                    ?.replace(Regex("""[\r\n\t]+"""), " ")
                    ?.trim()
                    ?.take(240)
                    .orEmpty()

                val destPage = runCatching { current.findDestinationPage(doc) }.getOrNull()
                val pageIndex = if (destPage != null) {
                    pageIndexByCos[destPage.cosObject] ?: doc.pages.indexOf(destPage)
                } else {
                    -1
                }

                val emitted = title.isNotEmpty() && pageIndex in 0 until pageCount
                if (emitted) {
                    entries += PdfOutlineEntry(title = title, page = pageIndex, depth = depth)
                }

                if (depth < MAX_DEPTH && entries.size < MAX_ITEMS && visited.size < maxVisits) {
                    val child = runCatching { current.firstChild }.getOrNull()
                    walkSiblings(child, if (emitted) depth + 1 else depth)
                }

                current = runCatching { current.nextSibling }.getOrNull()
            }
        }

        walkSiblings(firstRoot, 0)
        return entries
    }
}
