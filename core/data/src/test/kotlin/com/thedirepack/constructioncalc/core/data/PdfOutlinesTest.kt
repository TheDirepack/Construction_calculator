package com.thedirepack.constructioncalc.core.data

import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageXYZDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PdfOutlinesTest {
    @get:Rule val temp = TemporaryFolder()

    private fun createBlankPdf(name: String, pageCount: Int, configure: (PDDocument) -> Unit = {}): File {
        val file = temp.newFile(name)
        PDDocument().use { doc ->
            repeat(pageCount) { doc.addPage(PDPage(PDRectangle.LETTER)) }
            configure(doc)
            doc.save(file)
        }
        return file
    }

    @Test fun readsNestedOutlinesWithExactTitlesPagesAndDepths() {
        val cacheDir = temp.newFolder("cache")
        val pdf = createBlankPdf("nested.pdf", pageCount = 5) { doc ->
            val outline = PDDocumentOutline()
            doc.documentCatalog.documentOutline = outline

            val architectural = PDOutlineItem().apply {
                title = "Architectural"
                setDestination(doc.getPage(0))
            }
            outline.addLast(architectural)

            val floorPlans = PDOutlineItem().apply {
                title = "Floor Plans"
                setDestination(doc.getPage(1))
            }
            architectural.addLast(floorPlans)

            val level1 = PDOutlineItem().apply {
                title = "A101 - Level 1"
                setDestination(doc.getPage(2))
            }
            floorPlans.addLast(level1)

            val electrical = PDOutlineItem().apply {
                title = "Electrical"
                action = PDActionGoTo().apply {
                    destination = PDPageXYZDestination().apply { page = doc.getPage(3) }
                }
            }
            outline.addLast(electrical)

            val lighting = PDOutlineItem().apply {
                title = "E201 - Lighting"
                setDestination(doc.getPage(4))
            }
            electrical.addLast(lighting)
        }

        val entries = PdfOutlines.read(pdf, cacheDir = cacheDir)
        assertEquals(
            listOf(
                PdfOutlineEntry("Architectural", page = 0, depth = 0),
                PdfOutlineEntry("Floor Plans", page = 1, depth = 1),
                PdfOutlineEntry("A101 - Level 1", page = 2, depth = 2),
                PdfOutlineEntry("Electrical", page = 3, depth = 0),
                PdfOutlineEntry("E201 - Lighting", page = 4, depth = 1),
            ),
            entries,
        )
    }

    @Test fun returnsEmptyListWhenPdfHasNoOutlines() {
        val pdf = createBlankPdf("no-outlines.pdf", pageCount = 2)
        assertEquals(emptyList<PdfOutlineEntry>(), PdfOutlines.read(pdf))
    }

    @Test fun guardsAgainstCircularSiblingAndChildOutlineLoops() {
        PDDocument().use { doc ->
            repeat(2) { doc.addPage(PDPage(PDRectangle.LETTER)) }
            val outline = PDDocumentOutline()
            doc.documentCatalog.documentOutline = outline

            val first = PDOutlineItem().apply {
                title = "First"
                setDestination(doc.getPage(0))
            }
            val second = PDOutlineItem().apply {
                title = "Second"
                setDestination(doc.getPage(1))
            }
            outline.addLast(first)
            outline.addLast(second)

            // Inject circular sibling loop (second -> first) and circular child loop (second -> second)
            second.cosObject.setItem(COSName.NEXT, first.cosObject)
            second.cosObject.setItem(COSName.FIRST, second.cosObject)

            val entries = PdfOutlines.read(doc)
            assertEquals(
                listOf(
                    PdfOutlineEntry("First", page = 0, depth = 0),
                    PdfOutlineEntry("Second", page = 1, depth = 0),
                ),
                entries,
            )
        }
    }

    @Test fun enforcesMaxDepthAndMaxItemCaps() {
        PDDocument().use { doc ->
            doc.addPage(PDPage(PDRectangle.LETTER))
            val outline = PDDocumentOutline()
            doc.documentCatalog.documentOutline = outline

            var parent: PDOutlineItem? = null
            for (d in 0..11) {
                val item = PDOutlineItem().apply {
                    title = "Level $d"
                    setDestination(doc.getPage(0))
                }
                if (parent == null) outline.addLast(item) else parent.addLast(item)
                parent = item
            }

            val deepEntries = PdfOutlines.read(doc)
            assertEquals(PdfOutlines.MAX_DEPTH + 1, deepEntries.size)
            assertTrue(deepEntries.all { it.depth <= PdfOutlines.MAX_DEPTH })
            assertEquals("Level ${PdfOutlines.MAX_DEPTH}", deepEntries.last().title)
        }

        PDDocument().use { doc ->
            doc.addPage(PDPage(PDRectangle.LETTER))
            val outline = PDDocumentOutline()
            doc.documentCatalog.documentOutline = outline
            repeat(PdfOutlines.MAX_ITEMS + 100) { idx ->
                outline.addLast(
                    PDOutlineItem().apply {
                        title = "Sheet $idx"
                        setDestination(doc.getPage(0))
                    },
                )
            }

            val capped = PdfOutlines.read(doc)
            assertEquals(PdfOutlines.MAX_ITEMS, capped.size)
        }
    }

    @Test fun skipsItemsWithoutDestinationWhileKeepingChildren() {
        PDDocument().use { doc ->
            doc.addPage(PDPage(PDRectangle.LETTER))
            val outline = PDDocumentOutline()
            doc.documentCatalog.documentOutline = outline

            val folder = PDOutlineItem().apply { title = "Section Header" }
            outline.addLast(folder)
            folder.addLast(
                PDOutlineItem().apply {
                    title = "S101 - Foundation"
                    setDestination(doc.getPage(0))
                },
            )

            assertEquals(
                listOf(PdfOutlineEntry("S101 - Foundation", page = 0, depth = 0)),
                PdfOutlines.read(doc),
            )
        }
    }
}
