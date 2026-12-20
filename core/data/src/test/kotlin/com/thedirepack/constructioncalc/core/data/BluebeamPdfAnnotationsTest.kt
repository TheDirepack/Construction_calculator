package com.thedirepack.constructioncalc.core.data

import com.thedirepack.constructioncalc.core.math.Rational
import com.thedirepack.constructioncalc.core.measure.Dimension
import com.thedirepack.constructioncalc.core.measure.Quantity
import com.thedirepack.constructioncalc.core.model.PlanArrowStyle
import com.thedirepack.constructioncalc.core.model.PlanCalibrationLayer
import com.thedirepack.constructioncalc.core.model.PlanDashStyle
import com.thedirepack.constructioncalc.core.model.PlanDrawing
import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.thedirepack.constructioncalc.core.model.PlanMarkStatus
import com.thedirepack.constructioncalc.core.model.PlanMarkKind as Kind
import com.thedirepack.constructioncalc.core.model.PlanPath
import com.thedirepack.constructioncalc.core.model.PlanPoint
import com.thedirepack.constructioncalc.core.model.PlanReviewState
import com.thedirepack.constructioncalc.core.model.PlanSymbolPlacement
import com.thedirepack.constructioncalc.core.model.PlanSymbolSource
import com.thedirepack.constructioncalc.core.model.PlanZone
import com.thedirepack.constructioncalc.core.model.StoredQuantity
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.cos.COSInteger
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceGray
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceRGB
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationUnknown
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Base64
import java.util.zip.Deflater
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

class BluebeamPdfAnnotationsTest {
    @get:Rule val temp = TemporaryFolder()

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun floatArray(vararg values: Float): COSArray =
        COSArray().apply { values.forEach { add(COSFloat(it)) } }

    private fun name(value: String): COSName = COSName.getPDFName(value)

    private fun deflate(bytes: ByteArray): ByteArray {
        val deflater = Deflater()
        val out = ByteArrayOutputStream()
        try {
            deflater.setInput(bytes)
            deflater.finish()
            val buffer = ByteArray(1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buffer)
                if (n > 0) out.write(buffer, 0, n)
            }
        } finally {
            deflater.end()
        }
        return out.toByteArray()
    }

    private fun createSourcePdf(
        name: String,
        pageCount: Int = 1,
        mediaBox: PDRectangle = PDRectangle(0f, 0f, 800f, 600f),
        cropBox: PDRectangle? = null,
        rotations: List<Int> = List(pageCount) { 0 },
    ): File {
        val file = temp.newFile(name)
        PDDocument().use { doc ->
            repeat(pageCount) { index ->
                val page = PDPage(mediaBox)
                page.rotation = rotations[index]
                if (cropBox != null) page.cropBox = cropBox
                doc.addPage(page)
            }
            doc.save(file)
        }
        return file
    }

    private fun symbolMark(
        page: Int,
        x: Double,
        y: Double,
        text: String,
        status: PlanMarkStatus = PlanMarkStatus.OPEN,
        color: Long? = 0xFF008000,
        size: Double = 24.0,
    ) = PlanMark(
        page = page,
        kind = PlanMarkKind.SYMBOL,
        points = listOf(PlanPoint(x, y)),
        text = text,
        symbol = PlanSymbolPlacement(
            deviceId = "custom:test-$text",
            size = size,
            source = PlanSymbolSource.MANUAL,
            reviewState = PlanReviewState.ACCEPTED,
        ),
        color = color,
        status = status,
    )

    private fun export(
        drawing: PlanDrawing,
        source: File,
        pageIndex: Int? = null,
        loadPhoto: ((String) -> ByteArray?)? = null,
    ): File {
        val out = ByteArrayOutputStream()
        PlanExports.writeBluebeamPdf(
            source = source,
            drawing = drawing,
            out = out,
            formatLength = { q -> String.format(java.util.Locale.US, "%.2f in", q.value.toDouble()) },
            cacheDir = temp.root,
            pageIndex = pageIndex,
            loadPhoto = loadPhoto,
        )
        val exported = temp.newFile("exported-${java.util.UUID.randomUUID()}-${source.name}")
        exported.writeBytes(out.toByteArray())
        return exported
    }

    private fun resolveDict(base: com.tom_roush.pdfbox.cos.COSBase?): COSDictionary? = when (base) {
        is COSDictionary -> base
        is COSObject -> base.getObject() as? COSDictionary
        else -> null
    }

    // --- Round trips ---------------------------------------------------------

    @Test
    fun `exporting unchanged input twice is byte-identical apart from the export date`() {
        val pdf = createSourcePdf("determinism.pdf")
        val drawing = PlanDrawing(
            name = "Determinism.pdf",
            sha256 = "b".repeat(64),
            marks = listOf(
                symbolMark(0, 120.0, 140.0, "Duplex", PlanMarkStatus.VERIFIED),
                PlanMark(
                    page = 0, kind = PlanMarkKind.DIMENSION,
                    points = listOf(PlanPoint(100.0, 500.0), PlanPoint(532.0, 500.0)),
                    text = "12'", arrowStyle = PlanArrowStyle.BOTH,
                    status = PlanMarkStatus.IN_PROGRESS,
                ),
            ),
            paths = listOf(
                PlanPath(page = 0, points = listOf(PlanPoint(40.0, 40.0), PlanPoint(140.0, 40.0)), closed = false),
            ),
        )
        fun pinnedExport(now: Long): ByteArray {
            val out = ByteArrayOutputStream()
            PlanExports.writeBluebeamPdf(
                source = pdf,
                drawing = drawing,
                out = out,
                formatLength = { q -> String.format(java.util.Locale.US, "%.2f in", q.value.toDouble()) },
                cacheDir = temp.root,
                createdAtEpochMs = now,
            )
            return out.toByteArray()
        }
        // Same input plus the same export instant → same bytes (names, dates, everything).
        assertArrayEquals(pinnedExport(1_700_000_000_000L), pinnedExport(1_700_000_000_000L))
        // A different export instant only shifts the annotation timestamps; the structure is unchanged.
        val other = PDDocument.load(pinnedExport(1_700_000_100_000L).inputStream())
        other.use { doc ->
            val dates = doc.pages.flatMap { page ->
                page.annotations.mapNotNull { annot -> annot.cosObject.getString(COSName.getPDFName("CreationDate")) }
            }
            assertTrue(dates.isNotEmpty())
            assertTrue(dates.all { it == dates.first() })
        }
    }

    @Test
    fun `annotation names are deterministic 16-letter uppercase names`() {
        val first = newAnnotationName("drawing-1/0")
        val second = newAnnotationName("drawing-1/0")
        val third = newAnnotationName("drawing-1/1")
        assertEquals(first, second)
        assertTrue(first.length == 16 && first.all { it in 'A'..'Z' })
        assertTrue(third.length == 16)
    }

    @Test
    fun `writer then reader round-trips every mark kind`() {
        val pdf = createSourcePdf("roundtrip.pdf")
        val drawing = PlanDrawing(
            name = "RoundTrip.pdf",
            sha256 = "a".repeat(64),
            marks = listOf(
                symbolMark(0, 120.0, 140.0, "Duplex", PlanMarkStatus.VERIFIED),
                symbolMark(0, 200.0, 160.0, "Duplex", PlanMarkStatus.VERIFIED),
                symbolMark(0, 260.0, 105.0, "Duplex", PlanMarkStatus.VERIFIED),
                symbolMark(0, 320.0, 400.0, "8AT", PlanMarkStatus.OPEN),
                PlanMark(
                    page = 0, kind = PlanMarkKind.DIMENSION,
                    points = listOf(PlanPoint(100.0, 500.0), PlanPoint(532.0, 500.0)),
                    text = "12'-1/8\"", arrowStyle = PlanArrowStyle.BOTH, color = 0xFF08765D,
                    status = PlanMarkStatus.IN_PROGRESS,
                ),
                PlanMark(
                    page = 0, kind = PlanMarkKind.CALLOUT,
                    points = listOf(PlanPoint(90.0, 320.0), PlanPoint(200.0, 380.0)),
                    text = "L4B-2,4,6,8\nPanel", color = 0xFFB00020,
                    status = PlanMarkStatus.RESOLVED,
                ),
                PlanMark(
                    page = 0, kind = PlanMarkKind.CLOUD,
                    points = listOf(PlanPoint(400.0, 200.0), PlanPoint(560.0, 320.0)),
                    text = "", color = 0xFFCC3300, fillColor = 0x33CC3300, fillOpacity = 0.2f,
                ),
                PlanMark(
                    page = 0, kind = PlanMarkKind.CLOUD_CALLOUT,
                    points = listOf(PlanPoint(420.0, 340.0), PlanPoint(580.0, 440.0)),
                    text = "Revision 2", color = 0xFFCC3300, fillColor = 0x33CC3300, fillOpacity = 0.2f,
                    width = 12.0, status = PlanMarkStatus.IN_PROGRESS,
                ),
                PlanMark(
                    page = 0, kind = PlanMarkKind.RECTANGLE,
                    points = listOf(PlanPoint(500.0, 40.0), PlanPoint(650.0, 110.0)),
                    color = 0xFF155CBD,
                ),
                PlanMark(
                    page = 0, kind = PlanMarkKind.TEXT,
                    points = listOf(PlanPoint(620.0, 520.0)),
                    text = "Verify torque on all breakers", width = 14.0, color = 0xFF333333,
                ),
                PlanMark(
                    page = 0, kind = PlanMarkKind.INK,
                    points = listOf(PlanPoint(50.0, 50.0), PlanPoint(90.0, 80.0), PlanPoint(140.0, 65.0)),
                    width = 3.0, color = 0xFF155CBD, opacity = 0.9f,
                    status = PlanMarkStatus.RESOLVED,
                ),
                PlanMark(
                    page = 0, kind = PlanMarkKind.HIGHLIGHT,
                    points = listOf(PlanPoint(70.0, 220.0), PlanPoint(210.0, 220.0)),
                    width = 14.0, color = 0xFFFFE43C, opacity = 0.35f,
                    status = PlanMarkStatus.VERIFIED,
                ),
                PlanMark(
                    page = 0, kind = PlanMarkKind.LINE,
                    points = listOf(PlanPoint(300.0, 40.0), PlanPoint(450.0, 80.0)),
                    width = 2.5, color = 0xFF222222, dash = PlanDashStyle.DASHED,
                    arrowStyle = PlanArrowStyle.NONE,
                ),
                PlanMark(
                    page = 0, kind = PlanMarkKind.ARROW,
                    points = listOf(PlanPoint(300.0, 120.0), PlanPoint(450.0, 160.0)),
                    width = 3.0, color = 0xFFD32F2F, dash = PlanDashStyle.DOTTED,
                    arrowStyle = PlanArrowStyle.FILLED_END, status = PlanMarkStatus.IN_PROGRESS,
                ),
            ),
        )
        val exported = export(drawing, pdf)
        val result = BluebeamPdfReader.read(exported)

        assertEquals(14, result.marks.size)
        // Count groups
        val duplex = result.countGroups.single { it.label == "Duplex" }
        assertEquals(3, duplex.pinMarkIds.size)
        assertEquals(3, duplex.reportedCount)
        assertEquals(PlanMarkStatus.VERIFIED, duplex.status)
        assertEquals(0xFF008000L, duplex.color)
        val eightAT = result.countGroups.single { it.label == "8AT" }
        assertEquals(1, eightAT.pinMarkIds.size)
        assertEquals(PlanMarkStatus.OPEN, eightAT.status)

        // Pins round-trip their positions
        val duplexPins = result.marks.filter { it.kind == Kind.SYMBOL && it.text == "Duplex" }
        assertEquals(3, duplexPins.size)
        val expected = listOf(120.0 to 140.0, 200.0 to 160.0, 260.0 to 105.0)
        for ((px, py) in expected) {
            val found = duplexPins.any { kotlin.math.abs(it.points.first().x - px) < 0.5 && kotlin.math.abs(it.points.first().y - py) < 0.5 }
            assertTrue("Missing pin at ($px, $py)", found)
        }
        // Imported marks carry the checkmark custom symbol so they render and re-export
        assertTrue(duplexPins.all { it.symbol?.deviceId?.startsWith("custom:count-") == true })
        assertTrue(result.customSymbols.any { it.id == duplexPins.first().symbol!!.deviceId })

        // Dimension
        val dim = result.dimensions.single()
        assertEquals("12'-1/8\"", dim.display)
        assertEquals("12'-1/8\"", dim.mark?.text)
        assertEquals(100.0, dim.mark!!.points[0].x, 0.5)
        assertEquals(500.0, dim.mark.points[0].y, 0.5)
        assertEquals(PlanArrowStyle.BOTH, dim.mark.arrowStyle)
        assertEquals(PlanMarkStatus.IN_PROGRESS, dim.mark.status)

        // Callout
        val callout = result.callouts.single()
        assertEquals("L4B-2,4,6,8\nPanel", callout.text)
        assertEquals(90.0, callout.points[0].x, 0.75)
        assertEquals(320.0, callout.points[0].y, 0.75)
        assertEquals(200.0, callout.points[1].x, 0.75)
        assertEquals(380.0, callout.points[1].y, 0.75)
        assertEquals(PlanMarkStatus.RESOLVED, callout.status)

        // Cloud (empty text) & Cloud Callout (note text)
        val plainCloud = result.marks.single { it.kind == Kind.CLOUD }
        assertEquals("", plainCloud.text)
        assertEquals(400.0, plainCloud.points[0].x, 0.75)
        assertEquals(200.0, plainCloud.points[0].y, 0.75)
        assertEquals(560.0, plainCloud.points[1].x, 0.75)
        assertEquals(320.0, plainCloud.points[1].y, 0.75)

        val cloudCallout = result.cloudCallouts.single()
        assertEquals(Kind.CLOUD_CALLOUT, cloudCallout.kind)
        assertEquals("Revision 2", cloudCallout.text)
        assertEquals(420.0, cloudCallout.points[0].x, 0.75)
        assertEquals(340.0, cloudCallout.points[0].y, 0.75)
        assertEquals(580.0, cloudCallout.points[1].x, 0.75)
        assertEquals(440.0, cloudCallout.points[1].y, 0.75)
        assertEquals(PlanMarkStatus.IN_PROGRESS, cloudCallout.status)

        val rect = result.rectangles.single()
        assertEquals(500.0, rect.points[0].x, 0.75)
        assertEquals(110.0, rect.points[1].y, 0.75)

        val text = result.textBoxes.single()
        assertEquals("Verify torque on all breakers", text.text)
        assertEquals(620.0, text.points[0].x, 1.0)

        // Ink
        val ink = result.inks.single()
        assertEquals(Kind.INK, ink.kind)
        assertEquals(3, ink.points.size)
        assertEquals(50.0, ink.points[0].x, 0.5)
        assertEquals(140.0, ink.points[2].x, 0.5)
        assertEquals(3.0, ink.width, 0.1)
        assertEquals(0.9f, ink.opacity, 0.02f)
        assertEquals(PlanMarkStatus.RESOLVED, ink.status)

        // Highlight
        val highlight = result.highlights.single()
        assertEquals(Kind.HIGHLIGHT, highlight.kind)
        assertEquals(2, highlight.points.size)
        assertEquals(70.0, highlight.points[0].x, 0.5)
        assertEquals(210.0, highlight.points[1].x, 0.5)
        assertEquals(14.0, highlight.width, 0.1)
        assertEquals(0.35f, highlight.opacity, 0.02f)
        assertEquals(PlanMarkStatus.VERIFIED, highlight.status)

        // Line
        val line = result.lines.single()
        assertEquals(Kind.LINE, line.kind)
        assertEquals(PlanArrowStyle.NONE, line.arrowStyle)
        assertEquals(PlanDashStyle.DASHED, line.dash)
        assertEquals(2.5, line.width, 0.1)
        assertEquals(300.0, line.points[0].x, 0.5)
        assertEquals(450.0, line.points[1].x, 0.5)

        // Arrow
        val arrow = result.arrows.single()
        assertEquals(Kind.ARROW, arrow.kind)
        assertEquals(PlanArrowStyle.FILLED_END, arrow.arrowStyle)
        assertEquals(PlanDashStyle.DOTTED, arrow.dash)
        assertEquals(3.0, arrow.width, 0.1)
        assertEquals(PlanMarkStatus.IN_PROGRESS, arrow.status)

        assertTrue(result.warnings.isEmpty())
    }

    @Test
    fun `source file is never modified by the writer`() {
        val pdf = createSourcePdf("immutable.pdf")
        val before = sha256(pdf)
        val drawing = PlanDrawing(
            name = "Immutable.pdf",
            sha256 = "b".repeat(64),
            marks = listOf(symbolMark(0, 100.0, 100.0, "Duplex")),
        )
        export(drawing, pdf)
        assertEquals(before, sha256(pdf))
    }

    @Test
    fun `empty drawing exports a valid PDF with no annotations`() {
        val pdf = createSourcePdf("empty.pdf")
        val drawing = PlanDrawing(name = "Empty.pdf", sha256 = "c".repeat(64))
        val exported = export(drawing, pdf)
        PDDocument.load(exported).use { doc ->
            assertEquals(1, doc.numberOfPages)
            assertEquals(0, doc.getPage(0).annotations.size)
        }
        assertTrue(BluebeamPdfReader.read(exported).isEmpty)
    }

    @Test
    fun `marks on a page beyond the source page count fail loudly`() {
        val pdf = createSourcePdf("short.pdf")
        val drawing = PlanDrawing(
            name = "Short.pdf",
            sha256 = "d".repeat(64),
            marks = listOf(symbolMark(3, 10.0, 10.0, "Duplex")),
        )
        assertThrows(Exception::class.java) { export(drawing, pdf) }
    }

    // --- Serialized annotation structure --------------------------------------

    @Test
    fun `written annotations carry AP streams NM ids and print flags`() {
        val pdf = createSourcePdf("structure.pdf")
        val drawing = PlanDrawing(
            name = "Structure.pdf",
            sha256 = "e".repeat(64),
            marks = listOf(
                symbolMark(0, 50.0, 50.0, "Duplex"),
                symbolMark(0, 150.0, 60.0, "Duplex"),
                symbolMark(0, 250.0, 70.0, "Duplex", PlanMarkStatus.VERIFIED),
            ),
        )
        val exported = export(drawing, pdf)
        PDDocument.load(exported).use { doc ->
            val annots = doc.getPage(0).annotations
            assertEquals("3 pins + 1 hidden state reply", 4, annots.size)

            val dicts = annots.map { it.cosObject }
            val nm = dicts.map { it.getString(COSName.getPDFName("NM")) }
            assertEquals("every annotation needs a unique 16-char NM", 4, nm.toSet().size)
            for (name in nm) assertTrue(name.matches(Regex("[A-Z]{16}")))
            for (dict in dicts) {
                val f = (dict.getDictionaryObject(COSName.getPDFName("F")) as com.tom_roush.pdfbox.cos.COSNumber).intValue()
                val isHiddenReply = dict.getNameAsString(COSName.getPDFName("Subtype")) == "Text" && f == 30
                if (isHiddenReply) continue // hidden state reply: AP intentionally absent, /F must be 30
                assertTrue("annotation has no /AP /N", dict.containsKey(COSName.getPDFName("AP")))
                assertTrue("annotation missing /Subtype", dict.containsKey(COSName.getPDFName("Subtype")))
                assertTrue("/F must have the Print bit", f and 4 != 0)
            }

            val polygons = dicts.filter { it.getNameAsString(COSName.getPDFName("Subtype")) == "Polygon" }
            assertEquals(3, polygons.size)
            val root = polygons.single { it.getItem(COSName.getPDFName("IRT")) == null }
            val children = polygons.filter { it.getItem(COSName.getPDFName("IRT")) != null }
            assertEquals(2, children.size)
            val nesting = root.getItem(COSName.getPDFName("GroupNesting")) as COSArray
            assertEquals(4, nesting.size()) // "Count Measurement" + 3 NMs
            assertEquals("NumCounts must be synced across the group", 3, (root.getDictionaryObject(COSName.getPDFName("NumCounts")) as com.tom_roush.pdfbox.cos.COSNumber).intValue())
            for (child in children) {
                assertEquals("Group", child.getNameAsString(COSName.getPDFName("RT")))
                assertEquals(3, (child.getDictionaryObject(COSName.getPDFName("NumCounts")) as com.tom_roush.pdfbox.cos.COSNumber).intValue())
                assertEquals("", child.getString(COSName.getPDFName("Label")))
            }

            // The hidden reply carries /F 30 and points at the root.
            val reply = dicts.single { it.getNameAsString(COSName.getPDFName("Subtype")) == "Text" }
            assertEquals(30, (reply.getDictionaryObject(COSName.getPDFName("F")) as com.tom_roush.pdfbox.cos.COSNumber).intValue())
            assertEquals("Marked", reply.getString(COSName.getPDFName("State")))
            assertEquals("Marked", reply.getString(COSName.getPDFName("StateModel")))
        }
    }

    @Test
    fun `singleton count has no GroupNesting and no children`() {
        val pdf = createSourcePdf("singleton.pdf")
        val drawing = PlanDrawing(
            name = "Singleton.pdf",
            sha256 = "f".repeat(64),
            marks = listOf(symbolMark(0, 100.0, 100.0, "8AT")),
        )
        val exported = export(drawing, pdf)
        PDDocument.load(exported).use { doc ->
            val annots = doc.getPage(0).annotations
            assertEquals(1, annots.size)
            val dict = annots[0].cosObject
            assertNull(dict.getItem(COSName.getPDFName("IRT")))
            assertNull(dict.getItem(COSName.getPDFName("GroupNesting")))
            assertEquals(1, (dict.getDictionaryObject(COSName.getPDFName("NumCounts")) as com.tom_roush.pdfbox.cos.COSNumber).intValue())
        }
    }

    @Test
    fun `exported document parses cleanly with the reader and reports counts`() {
        val pdf = createSourcePdf("counts.pdf")
        val drawing = PlanDrawing(
            name = "Counts.pdf",
            sha256 = "1".repeat(64),
            marks = listOf(
                symbolMark(0, 50.0, 50.0, "Duplex"), symbolMark(0, 150.0, 60.0, "Duplex"),
                symbolMark(0, 250.0, 70.0, "Duplex"), symbolMark(0, 350.0, 80.0, "Duplex"),
                symbolMark(0, 100.0, 200.0, "Data", color = 0xFF0000FF), symbolMark(0, 200.0, 210.0, "Data", color = 0xFF0000FF),
            ),
        )
        val exported = export(drawing, pdf)
        val result = BluebeamPdfReader.read(exported)
        assertEquals(2, result.countGroups.size)
        assertEquals(4, result.countGroups.first { it.label == "Duplex" }.pinMarkIds.size)
        assertEquals(2, result.countGroups.first { it.label == "Data" }.pinMarkIds.size)
        assertEquals(0xFF0000FFL, result.countGroups.first { it.label == "Data" }.color)
        assertEquals(6, result.marks.size)
    }

    // --- "Resume Count" quirk: stale child NumCounts must be ignored ───────

    @Test
    fun `reader trusts member count over stale child NumCounts and Label`() {
        val pdf = createSourcePdf("stale.pdf")
        val drawing = PlanDrawing(
            name = "Stale.pdf",
            sha256 = "2".repeat(64),
            marks = listOf(
                symbolMark(0, 60.0, 60.0, "Ded duplex"),
                symbolMark(0, 160.0, 70.0, "Ded duplex"),
                symbolMark(0, 260.0, 80.0, "Ded duplex"),
                symbolMark(0, 360.0, 90.0, "Ded duplex"),
            ),
        )
        val exported = export(drawing, pdf)
        // Simulate the Bluebeam resume bug: children keep stale NumCounts/Label/Contents.
        PDDocument.load(exported).use { doc ->
            for (annot in doc.getPage(0).annotations) {
                val dict = annot.cosObject
                if (dict.getNameAsString(COSName.getPDFName("Subtype")) != "Polygon") continue
                if (dict.getItem(COSName.getPDFName("IRT")) != null) {
                    dict.setInt(COSName.getPDFName("NumCounts"), 1)
                    dict.setString(COSName.getPDFName("Label"), "Stale")
                    dict.setString(COSName.getPDFName("Contents"), "1")
                }
            }
            doc.save(exported)
        }
        val result = BluebeamPdfReader.read(exported)
        val group = result.countGroups.single()
        assertEquals("stale child annotations must not inflate or shrink the group", 4, group.pinMarkIds.size)
        assertEquals(4, group.reportedCount)
        assertEquals("Ded duplex", group.label)
        // Pins keep their positions; none of them may carry the stale contents.
        assertEquals(4, result.marks.count { it.kind == Kind.SYMBOL })
    }

    @Test
    fun `reader warns when root NumCounts disagrees with the member count`() {
        val pdf = createSourcePdf("mismatch.pdf")
        val drawing = PlanDrawing(
            name = "Mismatch.pdf",
            sha256 = "3".repeat(64),
            marks = listOf(
                symbolMark(0, 60.0, 60.0, "Duplex"),
                symbolMark(0, 160.0, 70.0, "Duplex"),
            ),
        )
        val exported = export(drawing, pdf)
        PDDocument.load(exported).use { doc ->
            for (annot in doc.getPage(0).annotations) {
                val dict = annot.cosObject
                if (dict.getNameAsString(COSName.getPDFName("Subtype")) == "Polygon" &&
                    dict.getItem(COSName.getPDFName("IRT")) == null
                ) {
                    dict.setInt(COSName.getPDFName("NumCounts"), 7)
                }
            }
            doc.save(exported)
        }
        val result = BluebeamPdfReader.read(exported)
        assertEquals(2, result.countGroups.single().pinMarkIds.size)
        assertEquals(7, result.countGroups.single().reportedCount)
        assertTrue(result.warnings.any { it.contains("7") })
    }

    @Test
    fun `reader derives the label from root contents when Label is empty`() {
        val pdf = createSourcePdf("labelled.pdf")
        val drawing = PlanDrawing(
            name = "Labelled.pdf",
            sha256 = "4".repeat(64),
            marks = listOf(
                symbolMark(0, 60.0, 60.0, "Ded duplex"),
                symbolMark(0, 160.0, 70.0, "Ded duplex"),
            ),
        )
        val exported = export(drawing, pdf)
        PDDocument.load(exported).use { doc ->
            for (annot in doc.getPage(0).annotations) {
                val dict = annot.cosObject
                if (dict.getNameAsString(COSName.getPDFName("Subtype")) == "Polygon" &&
                    dict.getItem(COSName.getPDFName("IRT")) == null
                ) {
                    dict.setString(COSName.getPDFName("Label"), "")
                    dict.setString(COSName.getPDFName("Contents"), "Ded duplex\r2")
                }
            }
            doc.save(exported)
        }
        val result = BluebeamPdfReader.read(exported)
        assertEquals("Ded duplex", result.countGroups.single().label)
    }

    // --- Hidden state replies ────────────────────────────────────────────────

    /** Builds a page with [replyCount] hidden state-change /Text annotations aimed at one count root. */
    private fun writeStateReplyFixture(
        name: String,
        replies: List<Triple<String, String, String>>, // model to state to M-date
        extraTrailingRoot: Boolean = false,
    ): File {
        val file = temp.newFile(name)
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle(0f, 0f, 600f, 400f))
            doc.addPage(page)
            fun newAnnot(dict: COSDictionary) = PDAnnotationUnknown(dict)
            val polygon = COSDictionary().apply {
                setName(COSName.getPDFName("Subtype"), "Polygon")
                setItem(COSName.getPDFName("Type"), COSName.getPDFName("Annot"))
                setName(COSName.getPDFName("IT"), "PolygonCount")
                setString(COSName.getPDFName("NM"), "AAAAAAAAAAAAAAAA")
                setString(COSName.getPDFName("Label"), "Duplex")
                setString(COSName.getPDFName("Contents"), "Duplex\r1")
                setString(COSName.getPDFName("Subj"), "Count Measurement")
                setInt(COSName.getPDFName("NumCounts"), 1)
                setInt(COSName.getPDFName("F"), 4)
                setItem(COSName.getPDFName("Vertices"), com.tom_roush.pdfbox.cos.COSArray().apply {
                    listOf(100f, 100f, 110f, 105f, 105f, 110f, 115f, 100f).forEach { add(com.tom_roush.pdfbox.cos.COSFloat(it)) }
                })
                setItem(COSName.getPDFName("Rect"), com.tom_roush.pdfbox.cos.COSArray().apply {
                    listOf(95f, 95f, 125f, 115f).forEach { add(com.tom_roush.pdfbox.cos.COSFloat(it)) }
                })
            }
            val annots = mutableListOf(newAnnot(polygon))
            replies.forEachIndexed { index, (model, state, date) ->
                val reply = COSDictionary().apply {
                    setName(COSName.getPDFName("Subtype"), "Text")
                    setItem(COSName.getPDFName("Type"), COSName.getPDFName("Annot"))
                    setName(COSName.getPDFName("Name"), "Note")
                    setString(COSName.getPDFName("NM"), "REPLY%08d".format(index).takeLast(16).padStart(16, 'R'))
                    setInt(COSName.getPDFName("F"), 30)
                    setString(COSName.getPDFName("StateModel"), model)
                    setString(COSName.getPDFName("State"), state)
                    setString(COSName.getPDFName("M"), date)
                    setString(COSName.getPDFName("Contents"), "$state set by test")
                    setItem(COSName.getPDFName("IRT"), polygon)
                    setItem(COSName.getPDFName("Rect"), com.tom_roush.pdfbox.cos.COSArray().apply {
                        listOf(95f, 95f, 113f, 113f).forEach { add(com.tom_roush.pdfbox.cos.COSFloat(it)) }
                    })
                }
                annots += newAnnot(reply)
            }
            page.annotations = annots
            doc.save(file)
        }
        return file
    }

    @Test
    fun `latest Marked reply wins and hidden replies are not imported as marks`() {
        val file = writeStateReplyFixture(
            "replies.pdf",
            listOf(
                Triple("Marked", "Marked", "D:20260101090000Z"),
                Triple("Marked", "Unmarked", "D:20260102090000Z"),
                Triple("Marked", "Marked", "D:20260103090000Z"),
            ),
        )
        val result = BluebeamPdfReader.read(file)
        assertEquals(1, result.countGroups.size)
        assertEquals(PlanMarkStatus.VERIFIED, result.countGroups.single().status)
        assertEquals(1, result.marks.size) // pin only; replies are never surfaced
        assertEquals(isoUtc("2026-01-03T09:00:00Z"), result.marks.single().statusUpdatedAtEpochMs)
        assertTrue(result.textBoxes.isEmpty())
    }

    private fun isoUtc(iso: String): Long {
        val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
        sdf.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return sdf.parse(iso)!!.time
    }

    @Test
    fun `Review-model reply maps Rejected and Cancelled to RESOLVED`() {
        val file = writeStateReplyFixture(
            "review.pdf",
            listOf(
                Triple("Review", "Rejected", "D:20260201090000Z"),
            ),
        )
        assertEquals(PlanMarkStatus.RESOLVED, BluebeamPdfReader.read(file).countGroups.single().status)

        val cancelled = writeStateReplyFixture(
            "cancelled.pdf",
            listOf(Triple("Review", "Cancelled", "D:20260201090000Z")),
        )
        assertEquals(PlanMarkStatus.RESOLVED, BluebeamPdfReader.read(cancelled).countGroups.single().status)
    }

    @Test
    fun `Completed review maps to VERIFIED and Unmarked maps to OPEN`() {
        val completed = writeStateReplyFixture(
            "completed.pdf",
            listOf(Triple("Review", "Completed", "D:20260201090000Z")),
        )
        assertEquals(PlanMarkStatus.VERIFIED, BluebeamPdfReader.read(completed).countGroups.single().status)
        val unmarked = writeStateReplyFixture(
            "unmarked.pdf",
            listOf(Triple("Marked", "Unmarked", "D:20260201090000Z")),
        )
        assertEquals(PlanMarkStatus.OPEN, BluebeamPdfReader.read(unmarked).countGroups.single().status)
    }

    @Test
    fun `Marked model wins over Review model when both present`() {
        val file = writeStateReplyFixture(
            "mixed.pdf",
            listOf(
                Triple("Review", "Rejected", "D:20260203090000Z"), // later, but Review model
                Triple("Marked", "Marked", "D:20260201090000Z"),   // earlier, but Marked model
            ),
        )
        assertEquals(PlanMarkStatus.VERIFIED, BluebeamPdfReader.read(file).countGroups.single().status)
    }

    // --- Coordinates: rotation & crop box ─────────────────────────────────────

    @Test
    fun `coordinates round-trip across rotations and a non-zero crop box`() {
        val rotations = listOf(0, 90, 180, 270)
        val crop = PDRectangle(40f, 50f, 660f, 470f) // non-zero origin, smaller than media box
        for (rotation in rotations) {
            val pdf = createSourcePdf("rot-$rotation.pdf", pageCount = 1, mediaBox = PDRectangle(0f, 0f, 720f, 540f), cropBox = crop, rotations = listOf(rotation))
            val cropW = crop.width
            val cropH = crop.height
            val dispW = if (rotation == 90 || rotation == 270) cropH else cropW
            val dispH = if (rotation == 90 || rotation == 270) cropW else cropH
            val dimA = PlanPoint(dispW * 0.2, dispH * 0.25)
            val dimB = PlanPoint(dispW * 0.7, dispH * 0.6)
            val cloudA = PlanPoint(dispW * 0.15, dispH * 0.55)
            val cloudB = PlanPoint(dispW * 0.45, dispH * 0.8)
            val drawing = PlanDrawing(
                name = "rot.pdf",
                sha256 = "5".repeat(64),
                marks = listOf(
                    symbolMark(0, dispW * 0.5, dispH * 0.35, "Duplex"),
                    PlanMark(page = 0, kind = PlanMarkKind.DIMENSION,
                        points = listOf(dimA, dimB), text = "dim", arrowStyle = PlanArrowStyle.BOTH),
                    PlanMark(page = 0, kind = PlanMarkKind.CLOUD,
                        points = listOf(cloudA, cloudB), text = "cloud", color = 0xFFCC3300),
                ),
            )
            val exported = export(drawing, pdf)
            val result = BluebeamPdfReader.read(exported)
            val pin = result.marks.single { it.kind == Kind.SYMBOL }
            assertEquals("rot=$rotation pin x", dispW * 0.5, pin.points[0].x, 0.75)
            assertEquals("rot=$rotation pin y", dispH * 0.35, pin.points[0].y, 0.75)
            val dim = result.dimensions.single()
            assertEquals("rot=$rotation dim x1", dimA.x, dim.mark!!.points[0].x, 0.75)
            assertEquals("rot=$rotation dim y1", dimA.y, dim.mark.points[0].y, 0.75)
            assertEquals("rot=$rotation dim x2", dimB.x, dim.mark.points[1].x, 0.75)
            assertEquals("rot=$rotation dim y2", dimB.y, dim.mark.points[1].y, 0.75)
            val cloud = result.clouds.single()
            assertEquals(minOf(cloudA.x, cloudB.x), cloud.points[0].x, 0.75)
            assertEquals(minOf(cloudA.y, cloudB.y), cloud.points[0].y, 0.75)
            assertEquals(maxOf(cloudA.x, cloudB.x), cloud.points[1].x, 0.75)
            assertEquals(maxOf(cloudA.y, cloudB.y), cloud.points[1].y, 0.75)
        }
    }

    @Test
    fun `reader maps user space to displayed points with crop and rotation (rot 90)`() {
        // Reference geometry, checked by hand:
        // crop (100, 200)-(700, 500): 600 x 300; page rotated 90° -> displayed 300 x 600.
        val pdf = createSourcePdf("probe.pdf", 1, PDRectangle(0f, 0f, 800f, 700f), PDRectangle(100f, 200f, 700f, 500f), listOf(90))
        // Author an annotation by hand at a known user-space point: user (150, 250) must map to
        // display (sx, sy) with sx = uy - cropY = 50, sy = ux - cropX = 50.
        PDDocument.load(pdf).use { doc ->
            val page = doc.getPage(0)
            val rect = com.tom_roush.pdfbox.cos.COSArray().apply {
                listOf(140f, 240f, 170f, 270f).forEach { add(com.tom_roush.pdfbox.cos.COSFloat(it)) }
            }
            val square = COSDictionary().apply {
                setName(COSName.getPDFName("Subtype"), "Square")
                setItem(COSName.getPDFName("Type"), COSName.getPDFName("Annot"))
                setItem(COSName.getPDFName("Rect"), rect)
                setString(COSName.getPDFName("Contents"), "probe")
                setInt(COSName.getPDFName("F"), 4)
            }
            val existing = page.annotations
            page.annotations = existing + PDAnnotationUnknown(square)
            doc.save(pdf)
        }
        val result = BluebeamPdfReader.read(pdf)
        val rect = result.rectangles.single()
        assertEquals(40.0, rect.points[0].x, 0.5)
        assertEquals(40.0, rect.points[0].y, 0.5)
        assertEquals(70.0, rect.points[1].x, 0.5)
        assertEquals(70.0, rect.points[1].y, 0.5)
    }

    // --- Calibrated measurements ──────────────────────────────────────────────

    @Test
    fun `calibrated dimension reports real-world length through the measure dictionary`() {
        val pdf = createSourcePdf("calibrated.pdf")
        val calibration = PlanCalibrationLayer(preset = StoredQuantity.of(Quantity.inches(Rational.of(1, 720))))
        val drawing = PlanDrawing(
            name = "Calibrated.pdf",
            sha256 = "6".repeat(64),
            calibration = calibration,
            marks = listOf(
                PlanMark(
                    page = 0, kind = PlanMarkKind.DIMENSION,
                    points = listOf(PlanPoint(100.0, 100.0), PlanPoint(532.0, 100.0)),
                    text = "", arrowStyle = PlanArrowStyle.BOTH,
                ),
            ),
        )
        val exported = export(drawing, pdf)
        val result = BluebeamPdfReader.read(exported)
        val dim = result.dimensions.single()
        // 432 pt at 1/720 in per point = 0.6 in = 0.05 ft
        assertEquals(0.6 / 12.0, dim.measured!!, 1e-9)
        assertEquals("'", dim.unit)
        assertEquals("1 pt = 1/8640 ft", 1.0 / 8640.0, measureConstant(exported), 1e-9)
    }

    private fun measureConstant(file: File): Double {
        PDDocument.load(file).use { doc ->
            val annots = doc.getPage(0).annotations
            val dim = annots.single { it.cosObject.getNameAsString(COSName.getPDFName("Subtype")) == "Line" }
            val measure = dim.cosObject.getDictionaryObject(COSName.getPDFName("Measure")) as COSDictionary
            val x0 = measure.getCOSArray(COSName.getPDFName("X")).get(0)
            val x = (x0 as? COSDictionary)
                ?: (x0 as com.tom_roush.pdfbox.cos.COSObject).getObject() as COSDictionary
            return (x.getDictionaryObject(COSName.getPDFName("C")) as com.tom_roush.pdfbox.cos.COSNumber).floatValue().toDouble()
        }
    }

    @Test
    fun `viewport measure is used when the annotation carries no measure`() {
        val pdf = createSourcePdf("viewport.pdf")
        // Hand-author a page with a /VP and a /LineDimension without /Measure.
        PDDocument.load(pdf).use { doc ->
            val page = doc.getPage(0)
            val viewport = COSDictionary().apply {
                setName(COSName.getPDFName("Type"), "Viewport")
                setItem(COSName.getPDFName("BBox"), com.tom_roush.pdfbox.cos.COSArray().apply {
                    listOf(0f, 0f, 800f, 600f).forEach { add(com.tom_roush.pdfbox.cos.COSFloat(it)) }
                })
                setItem(COSName.getPDFName("Measure"), COSDictionary().apply {
                    setName(COSName.getPDFName("Type"), "Measure")
                    setName(COSName.getPDFName("Subtype"), "RL")
                    setItem(COSName.getPDFName("X"), com.tom_roush.pdfbox.cos.COSArray().apply {
                        add(COSDictionary().apply {
                            setName(COSName.getPDFName("Type"), "NumberFormat")
                            setString(COSName.getPDFName("U"), "'")
                            setFloat(COSName.getPDFName("C"), 0.037037f) // 3/8" = 1'
                        })
                    })
                })
            }
            page.cosObject.setItem(COSName.getPDFName("VP"), com.tom_roush.pdfbox.cos.COSArray().apply { add(viewport) })
            val line = COSDictionary().apply {
                setName(COSName.getPDFName("Subtype"), "Line")
                setItem(COSName.getPDFName("Type"), COSName.getPDFName("Annot"))
                setName(COSName.getPDFName("IT"), "LineDimension")
                setString(COSName.getPDFName("NM"), "LINE000000000001")
                setInt(COSName.getPDFName("F"), 4)
                setItem(COSName.getPDFName("L"), com.tom_roush.pdfbox.cos.COSArray().apply {
                    listOf(100f, 100f, 427f, 100f).forEach { add(com.tom_roush.pdfbox.cos.COSFloat(it)) }
                })
                setItem(COSName.getPDFName("Rect"), com.tom_roush.pdfbox.cos.COSArray().apply {
                    listOf(95f, 90f, 432f, 130f).forEach { add(com.tom_roush.pdfbox.cos.COSFloat(it)) }
                })
                setString(COSName.getPDFName("Contents"), "12'-0\"")
            }
            page.annotations = page.annotations + PDAnnotationUnknown(line)
            doc.save(pdf)
        }
        val result = BluebeamPdfReader.read(pdf)
        val dim = result.dimensions.single()
        // 327 pt * (3/8in in ft per pt) = 327 * 0.037037 = 12.111 ft
        assertEquals(327.0 * 0.037037, dim.measured!!, 1e-3)
        assertEquals("12'-0\"", dim.display)
    }

    @Test
    fun `calibrated zones are written as viewport entries`() {
        // Indirect references everywhere an array holds a dictionary.
        val pdf = createSourcePdf("zones.pdf")
        val zone = PlanZone(
            name = "Detail A",
            page = 0,
            first = PlanPoint(50.0, 60.0),
            second = PlanPoint(350.0, 260.0),
            preset = StoredQuantity.of(Quantity.inches(Rational.of(1, 720))),
        )
        val drawing = PlanDrawing(
            name = "Zones.pdf",
            sha256 = "7".repeat(64),
            zones = listOf(zone),
            marks = listOf(symbolMark(0, 100.0, 100.0, "Duplex")),
        )
        val exported = export(drawing, pdf)
        PDDocument.load(exported).use { doc ->
            val vp = doc.getPage(0).cosObject.getCOSArray(COSName.getPDFName("VP"))
            assertNotNull("expected /VP on the page", vp)
            assertEquals(1, vp.size())
            val viewport = (vp.get(0) as? COSDictionary)
                ?: (vp.get(0) as? com.tom_roush.pdfbox.cos.COSObject)?.getObject() as COSDictionary
            val bbox = viewport.getCOSArray(COSName.getPDFName("BBox")).toFloatArray()
            // The zone rect in user space (page is not rotated, crop is full page).
            assertEquals(50f, bbox[0], 0.5f)
            assertEquals(600f - 260f, bbox[1], 0.5f)
            assertEquals(350f, bbox[2], 0.5f)
            assertEquals(600f - 60f, bbox[3], 0.5f)
        }
    }

    // --- Robustness ───────────────────────────────────────────────────────────

    @Test
    fun `malformed annotations are skipped with a warning instead of crashing`() {
        val pdf = createSourcePdf("broken.pdf")
        PDDocument.load(pdf).use { doc ->
            val page = doc.getPage(0)
            val bad = COSDictionary().apply {
                setName(COSName.getPDFName("Subtype"), "Polygon")
                setItem(COSName.getPDFName("Type"), COSName.getPDFName("Annot"))
                setName(COSName.getPDFName("IT"), "PolygonCount")
                setString(COSName.getPDFName("NM"), "BROKEN000000000")
                setInt(COSName.getPDFName("F"), 4)
                setItem(COSName.getPDFName("Vertices"), com.tom_roush.pdfbox.cos.COSArray().apply {
                    listOf(1f, 2f, 3f).forEach { add(com.tom_roush.pdfbox.cos.COSFloat(it)) } // odd count
                })
            }
            page.annotations = page.annotations + PDAnnotationUnknown(bad)
            doc.save(pdf)
        }
        val result = BluebeamPdfReader.read(pdf)
        // The pin falls back to the /Rect center... but there is no /Rect either; it must not crash.
        assertTrue(result.marks.size <= 1)
    }

    @Test
    fun `reading only the requested page skips the rest`() {
        val pdf = createSourcePdf("twopage.pdf", pageCount = 2)
        val drawing = PlanDrawing(
            name = "TwoPage.pdf",
            sha256 = "8".repeat(64),
            marks = listOf(
                symbolMark(0, 60.0, 60.0, "PageOne"),
                symbolMark(1, 160.0, 160.0, "PageTwo"),
            ),
        )
        val exported = export(drawing, pdf)
        val onlySecond = BluebeamPdfReader.read(exported, page = 1)
        assertEquals(listOf("PageTwo"), onlySecond.marks.map { it.text })
        val everything = BluebeamPdfReader.read(exported)
        assertEquals(2, everything.marks.size)
    }

    @Test
    fun `import merges into an empty drawing without losing existing marks`() {
        val pdf = createSourcePdf("merge.pdf")
        val drawing = PlanDrawing(
            name = "Merge.pdf",
            sha256 = "9".repeat(64),
            marks = listOf(symbolMark(0, 60.0, 60.0, "Duplex", PlanMarkStatus.VERIFIED)),
        )
        val exported = export(drawing, pdf)
        val result = BluebeamPdfReader.read(exported)
        val merged = drawing.copy(marks = drawing.marks + result.marks)
        assertEquals(2, merged.marks.size)
        assertTrue(merged.marks.all { it.kind == Kind.SYMBOL })
    }

    // --- New ISO 32000 parity coverage ───────────────────────────────────────

    @Test
    fun `highlight writes ExtGState Multiply blend mode and round-trips`() {
        val pdf = createSourcePdf("highlight.pdf")
        val drawing = PlanDrawing(
            name = "Highlight.pdf",
            sha256 = "a".repeat(64),
            marks = listOf(
                PlanMark(
                    page = 0,
                    kind = PlanMarkKind.HIGHLIGHT,
                    points = listOf(PlanPoint(100.0, 150.0), PlanPoint(260.0, 150.0), PlanPoint(320.0, 180.0)),
                    width = 16.0,
                    color = 0xFFFFEB3B, // opaque yellow -> writer clamps to 0.35f translucent
                ),
                PlanMark(
                    page = 0,
                    kind = PlanMarkKind.INK,
                    points = listOf(PlanPoint(50.0, 50.0)), // single-point dot
                    width = 4.0,
                    color = 0xFF155CBD,
                ),
            ),
        )
        val exported = export(drawing, pdf)
        PDDocument.load(exported).use { doc ->
            val annots = doc.getPage(0).annotations.map { it.cosObject }
            assertEquals(2, annots.size)
            val hl = annots.single { it.getString(COSName.getPDFName("Subj")) == "Highlight" }
            assertEquals("Ink", hl.getNameAsString(COSName.SUBTYPE))
            assertEquals(0.35f, (hl.getDictionaryObject(COSName.getPDFName("CA")) as COSNumber).floatValue(), 0.01f)
            val ap = resolveDict(hl.getDictionaryObject(COSName.AP))!!
            val nStream = resolveDict(ap.getDictionaryObject(COSName.N)) as COSStream
            val res = resolveDict(nStream.getDictionaryObject(COSName.RESOURCES))!!
            val extGs = resolveDict(res.getDictionaryObject(COSName.EXT_G_STATE))!!
            val gs1 = resolveDict(extGs.getDictionaryObject(COSName.getPDFName("GS1")))!!
            assertEquals("Multiply", gs1.getNameAsString(COSName.getPDFName("BM")))
            assertEquals(0.35f, (gs1.getDictionaryObject(COSName.getPDFName("CA")) as COSNumber).floatValue(), 0.01f)
        }

        val imported = BluebeamPdfReader.read(exported)
        assertEquals(2, imported.marks.size)
        assertEquals(1, imported.highlights.size)
        assertEquals(1, imported.inks.size)
        assertEquals(0.35f, imported.highlights.single().opacity, 0.01f)
        assertEquals(1, imported.inks.single().points.size)
    }

    @Test
    fun `reader treats translucent Multiply Ink annotation as HIGHLIGHT even without Subj`() {
        val pdf = createSourcePdf("ext-highlight.pdf")
        PDDocument.load(pdf).use { doc ->
            val page = doc.getPage(0)
            val gs = COSDictionary().apply {
                setName(COSName.TYPE, "ExtGState")
                setFloat(COSName.CA, 0.4f)
                setFloat(COSName.CA_NS, 0.4f)
                setName(COSName.getPDFName("BM"), "Multiply")
            }
            val resources = COSDictionary().apply {
                setItem(COSName.EXT_G_STATE, COSDictionary().apply { setItem(COSName.getPDFName("GS1"), gs) })
            }
            val stream = com.tom_roush.pdfbox.pdmodel.common.PDStream(doc).apply {
                createOutputStream().use { it.write("/GS1 gs 0 0 m 100 0 l S".toByteArray()) }
            }
            val form = com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject(stream).apply {
                bBox = PDRectangle(0f, 0f, 100f, 20f)
                cosObject.setItem(COSName.RESOURCES, resources)
            }
            val ink = COSDictionary().apply {
                setItem(COSName.TYPE, COSName.ANNOT)
                setName(COSName.SUBTYPE, "Ink")
                setString(COSName.getPDFName("NM"), "EXTHIGHLIGHTAAAA")
                setInt(COSName.F, 4)
                setFloat(COSName.CA, 0.4f)
                setItem(COSName.RECT, COSArray().apply { listOf(90f, 90f, 210f, 120f).forEach { add(COSFloat(it)) } })
                setItem(COSName.getPDFName("InkList"), COSArray().apply {
                    add(COSArray().apply { listOf(100f, 100f, 200f, 100f).forEach { add(COSFloat(it)) } })
                })
                setItem(COSName.AP, COSDictionary().apply { setItem(COSName.N, form) })
            }
            page.annotations = listOf(PDAnnotationUnknown(ink))
            doc.save(pdf)
        }
        val result = BluebeamPdfReader.read(pdf)
        val mark = result.highlights.single()
        assertEquals(Kind.HIGHLIGHT, mark.kind)
        assertEquals(0.4f, mark.opacity, 0.01f)
    }

    @Test
    fun `line and arrow round-trip all arrow styles and dash patterns`() {
        val pdf = createSourcePdf("lines-arrows.pdf")
        val marks = listOf(
            PlanMark(
                page = 0, kind = Kind.LINE,
                points = listOf(PlanPoint(40.0, 40.0), PlanPoint(200.0, 40.0)),
                dash = PlanDashStyle.SOLID, arrowStyle = PlanArrowStyle.NONE,
            ),
            PlanMark(
                page = 0, kind = Kind.ARROW,
                points = listOf(PlanPoint(40.0, 80.0), PlanPoint(200.0, 80.0)),
                dash = PlanDashStyle.DASHED, arrowStyle = PlanArrowStyle.END,
            ),
            PlanMark(
                page = 0, kind = Kind.ARROW,
                points = listOf(PlanPoint(40.0, 120.0), PlanPoint(200.0, 120.0)),
                dash = PlanDashStyle.DOTTED, arrowStyle = PlanArrowStyle.BOTH,
            ),
            PlanMark(
                page = 0, kind = Kind.ARROW,
                points = listOf(PlanPoint(40.0, 160.0), PlanPoint(200.0, 160.0)),
                dash = PlanDashStyle.SOLID, arrowStyle = PlanArrowStyle.FILLED_END,
            ),
            PlanMark(
                page = 0, kind = Kind.ARROW,
                points = listOf(PlanPoint(40.0, 200.0), PlanPoint(200.0, 200.0)),
                dash = PlanDashStyle.DASHED, arrowStyle = PlanArrowStyle.FILLED_BOTH,
            ),
        )
        val exported = export(PlanDrawing(name = "Lines.pdf", sha256 = "b".repeat(64), marks = marks), pdf)
        PDDocument.load(exported).use { doc ->
            val dicts = doc.getPage(0).annotations.map { it.cosObject }
            assertEquals(5, dicts.size)
            assertTrue(dicts.all { it.getNameAsString(COSName.SUBTYPE) == "Line" })
            assertTrue(dicts.all { it.getNameAsString(COSName.getPDFName("IT")) == null })
            assertTrue(dicts.all { it.containsKey(COSName.AP) })
            val dashedBs = resolveDict(dicts[1].getDictionaryObject(COSName.getPDFName("BS")))!!
            assertEquals("D", dashedBs.getNameAsString(COSName.getPDFName("S")))
            assertTrue((dashedBs.getCOSArray(COSName.D)?.size() ?: 0) == 2)
        }
        val result = BluebeamPdfReader.read(exported)
        assertEquals(1, result.lines.size)
        assertEquals(4, result.arrows.size)
        assertEquals(PlanArrowStyle.NONE, result.lines.single().arrowStyle)
        assertEquals(PlanDashStyle.SOLID, result.lines.single().dash)
        assertEquals(
            listOf(PlanArrowStyle.END, PlanArrowStyle.BOTH, PlanArrowStyle.FILLED_END, PlanArrowStyle.FILLED_BOTH),
            result.arrows.map { it.arrowStyle },
        )
        assertEquals(
            listOf(PlanDashStyle.DASHED, PlanDashStyle.DOTTED, PlanDashStyle.SOLID, PlanDashStyle.DASHED),
            result.arrows.map { it.dash },
        )
    }

    @Test
    fun `all four PlanMarkStatus values round-trip including IN_PROGRESS`() {
        val pdf = createSourcePdf("statuses.pdf")
        val drawing = PlanDrawing(
            name = "Statuses.pdf",
            sha256 = "c".repeat(64),
            marks = listOf(
                symbolMark(0, 80.0, 80.0, "GroupOpen", PlanMarkStatus.OPEN),
                symbolMark(0, 140.0, 80.0, "GroupInProg", PlanMarkStatus.IN_PROGRESS),
                symbolMark(0, 200.0, 80.0, "GroupResolved", PlanMarkStatus.RESOLVED),
                symbolMark(0, 260.0, 80.0, "GroupVerified", PlanMarkStatus.VERIFIED),
                PlanMark(
                    page = 0, kind = Kind.TEXT,
                    points = listOf(PlanPoint(100.0, 200.0)),
                    text = "InProgNote", status = PlanMarkStatus.IN_PROGRESS,
                ),
            ),
        )
        val exported = export(drawing, pdf)
        PDDocument.load(exported).use { doc ->
            val dicts = doc.getPage(0).annotations.map { it.cosObject }
            val inProgressReplies = dicts.filter {
                it.getNameAsString(COSName.SUBTYPE) == "Text" &&
                    it.getInt(COSName.F) == 30 &&
                    it.getString(COSName.getPDFName("State")) == "InProgress"
            }
            assertEquals(2, inProgressReplies.size)
            for (reply in inProgressReplies) {
                assertEquals("Review", reply.getString(COSName.getPDFName("StateModel")))
                assertEquals("In progress set by Construction Calc", reply.getString(COSName.CONTENTS))
            }
        }
        val result = BluebeamPdfReader.read(exported)
        assertEquals(PlanMarkStatus.OPEN, result.countGroups.single { it.label == "GroupOpen" }.status)
        assertEquals(PlanMarkStatus.IN_PROGRESS, result.countGroups.single { it.label == "GroupInProg" }.status)
        assertEquals(PlanMarkStatus.RESOLVED, result.countGroups.single { it.label == "GroupResolved" }.status)
        assertEquals(PlanMarkStatus.VERIFIED, result.countGroups.single { it.label == "GroupVerified" }.status)
        assertEquals(PlanMarkStatus.IN_PROGRESS, result.textBoxes.single().status)
    }

    @Test
    fun `saved PlanPath polylines and polygons export as PolyLineDimension and PolygonDimension`() {
        val pdf = createSourcePdf("paths.pdf")
        // 1/720 in per pt -> 720 pt = 1 in (or let's use 1/6 in/pt -> 6 pt = 1 in, i.e. 72 pt = 12 in = 1 ft -> 1/864 ft/pt)
        val calibration = PlanCalibrationLayer(preset = StoredQuantity.of(Quantity.inches(Rational.of(1, 6))))
        val polyLine = PlanPath(
            page = 0,
            points = listOf(PlanPoint(100.0, 100.0), PlanPoint(220.0, 100.0), PlanPoint(220.0, 190.0)),
            closed = false,
        )
        val polygon = PlanPath(
            page = 0,
            points = listOf(
                PlanPoint(300.0, 100.0),
                PlanPoint(420.0, 100.0),
                PlanPoint(420.0, 220.0),
                PlanPoint(300.0, 220.0),
            ),
            closed = true,
        )
        val drawing = PlanDrawing(
            name = "Paths.pdf",
            sha256 = "d".repeat(64),
            calibration = calibration,
            paths = listOf(polyLine, polygon),
        )
        val exported = export(drawing, pdf)
        PDDocument.load(exported).use { doc ->
            val dicts = doc.getPage(0).annotations.map { it.cosObject }
            assertEquals(2, dicts.size)
            val pl = dicts.single { it.getNameAsString(COSName.SUBTYPE) == "PolyLine" }
            assertEquals("PolyLineDimension", pl.getNameAsString(COSName.getPDFName("IT")))
            assertTrue(pl.containsKey(COSName.AP))
            assertEquals("RL", resolveDict(pl.getDictionaryObject(COSName.getPDFName("Measure")))?.getNameAsString(COSName.SUBTYPE))
            assertEquals(6, pl.getCOSArray(COSName.getPDFName("Vertices"))?.size())

            val pg = dicts.single { it.getNameAsString(COSName.SUBTYPE) == "Polygon" }
            assertEquals("PolygonDimension", pg.getNameAsString(COSName.getPDFName("IT")))
            assertTrue(pg.containsKey(COSName.AP))
            assertEquals("RL", resolveDict(pg.getDictionaryObject(COSName.getPDFName("Measure")))?.getNameAsString(COSName.SUBTYPE))
            assertEquals(8, pg.getCOSArray(COSName.getPDFName("Vertices"))?.size())
            assertTrue(pg.getString(COSName.CONTENTS).contains("Area"))
            assertTrue(pg.getString(COSName.CONTENTS).contains("Perimeter"))
        }

        val result = BluebeamPdfReader.read(exported)
        assertEquals(2, result.dimensions.size)
        val lineDim = result.dimensions.single { !it.area }
        // (120 + 90) pt * (1/6 in/pt) = 35 in = 35/12 ft
        assertEquals(35.0 / 12.0, lineDim.measured!!, 1e-4)
        assertEquals("'", lineDim.unit)

        val areaDim = result.dimensions.single { it.area }
        // (120 * 1/6 in) * (120 * 1/6 in) = 20 in * 20 in = 400 sq in = 400/144 sq ft
        assertEquals(400.0 / 144.0, areaDim.measured!!, 1e-4)
        assertEquals("'²", areaDim.unit)
    }

    @Test
    fun `anisotropic Measure X and Y scales compute accurate lengths and areas`() {
        val pdf = createSourcePdf("anisotropic.pdf")
        PDDocument.load(pdf).use { doc ->
            val page = doc.getPage(0)
            fun nf(c: Float) = COSDictionary().apply {
                setName(COSName.TYPE, "NumberFormat")
                setString(COSName.U, "'")
                setFloat(COSName.C, c)
            }
            val measure = COSDictionary().apply {
                setName(COSName.TYPE, "Measure")
                setName(COSName.SUBTYPE, "RL")
                setItem(COSName.getPDFName("X"), COSArray().apply { add(nf(0.1f)) })
                setItem(COSName.getPDFName("Y"), COSArray().apply { add(nf(0.2f)) })
            }
            // Vertical LineDimension of 100 pt -> should use Y = 0.2 -> 20 ft (NOT X = 0.1 -> 10 ft)
            val vLine = COSDictionary().apply {
                setItem(COSName.TYPE, COSName.ANNOT)
                setName(COSName.SUBTYPE, "Line")
                setName(COSName.getPDFName("IT"), "LineDimension")
                setString(COSName.getPDFName("NM"), "ANISOLINEAAAAAAA")
                setInt(COSName.F, 4)
                setItem(COSName.L, COSArray().apply { listOf(100f, 100f, 100f, 200f).forEach { add(COSFloat(it)) } })
                setItem(COSName.RECT, COSArray().apply { listOf(95f, 95f, 105f, 205f).forEach { add(COSFloat(it)) } })
                setString(COSName.CONTENTS, "20'-0\"")
                setItem(COSName.getPDFName("Measure"), measure)
            }
            // Diagonal PolyLineDimension: (0,0)->(30,0)->(30,40): 30*0.1 + 40*0.2 = 3 + 8 = 11 ft
            val polyLine = COSDictionary().apply {
                setItem(COSName.TYPE, COSName.ANNOT)
                setName(COSName.SUBTYPE, "PolyLine")
                setName(COSName.getPDFName("IT"), "PolyLineDimension")
                setString(COSName.getPDFName("NM"), "ANISOPLINEAAAAAA")
                setInt(COSName.F, 4)
                setItem(COSName.getPDFName("Vertices"), COSArray().apply {
                    listOf(200f, 100f, 230f, 100f, 230f, 140f).forEach { add(COSFloat(it)) }
                })
                setItem(COSName.RECT, COSArray().apply { listOf(195f, 95f, 235f, 145f).forEach { add(COSFloat(it)) } })
                setString(COSName.CONTENTS, "11'-0\"")
                setItem(COSName.getPDFName("Measure"), measure)
            }
            // 100x50 PolygonDimension: 100*50 * 0.1 * 0.2 = 100 sq ft
            val polygon = COSDictionary().apply {
                setItem(COSName.TYPE, COSName.ANNOT)
                setName(COSName.SUBTYPE, "Polygon")
                setName(COSName.getPDFName("IT"), "PolygonDimension")
                setString(COSName.getPDFName("NM"), "ANISOPOLYAAAAAAA")
                setInt(COSName.F, 4)
                setItem(COSName.getPDFName("Vertices"), COSArray().apply {
                    listOf(300f, 100f, 400f, 100f, 400f, 150f, 300f, 150f).forEach { add(COSFloat(it)) }
                })
                setItem(COSName.RECT, COSArray().apply { listOf(295f, 95f, 405f, 155f).forEach { add(COSFloat(it)) } })
                setString(COSName.CONTENTS, "100 sf")
                setItem(COSName.getPDFName("Measure"), measure)
            }
            page.annotations = listOf(
                PDAnnotationUnknown(vLine),
                PDAnnotationUnknown(polyLine),
                PDAnnotationUnknown(polygon),
            )
            doc.save(pdf)
        }
        val result = BluebeamPdfReader.read(pdf)
        assertEquals(3, result.dimensions.size)
        assertEquals(20.0, result.dimensions[0].measured!!, 1e-4)
        assertEquals(11.0, result.dimensions[1].measured!!, 1e-4)
        assertEquals(100.0, result.dimensions[2].measured!!, 1e-3)
    }

    @Test
    fun `repeated Bluebeam exports deduplicate VP entries by Name and BBox`() {
        val pdf = createSourcePdf("vp-dedupe.pdf")
        // Pre-seed an unrelated AutoCAD viewport so we verify it is preserved.
        PDDocument.load(pdf).use { doc ->
            val externalVp = COSDictionary().apply {
                setName(COSName.TYPE, "Viewport")
                setString(COSName.NAME, "ExternalCAD")
                setItem(COSName.getPDFName("BBox"), COSArray().apply { listOf(0f, 0f, 800f, 600f).forEach { add(COSFloat(it)) } })
            }
            doc.getPage(0).cosObject.setItem(COSName.getPDFName("VP"), COSArray().apply { add(externalVp) })
            doc.save(pdf)
        }
        val zone = PlanZone(
            name = "Detail A",
            page = 0,
            first = PlanPoint(50.0, 60.0),
            second = PlanPoint(350.0, 260.0),
            preset = StoredQuantity.of(Quantity.inches(Rational.of(1, 720))),
        )
        val drawing = PlanDrawing(
            name = "Dedupe.pdf",
            sha256 = "e".repeat(64),
            zones = listOf(zone),
        )
        val firstExport = export(drawing, pdf)
        val secondExport = export(drawing, firstExport)

        PDDocument.load(secondExport).use { doc ->
            val vp = doc.getPage(0).cosObject.getCOSArray(COSName.getPDFName("VP"))
            assertNotNull(vp)
            assertEquals("ExternalCAD + Detail A should not accumulate duplicates", 2, vp.size())
            val names = (0 until vp.size()).map { resolveDict(vp.get(it))?.getString(COSName.NAME) }
            assertEquals(listOf("ExternalCAD", "Detail A"), names)
        }
    }

    @Test
    fun `single-page writeBluebeamPdf exports only that page as a 1-page PDF`() {
        val pdf = createSourcePdf("multipage.pdf", pageCount = 3)
        val drawing = PlanDrawing(
            name = "Multi.pdf",
            sha256 = "f".repeat(64),
            zones = listOf(
                PlanZone(
                    name = "Sheet2Zone",
                    page = 1,
                    first = PlanPoint(20.0, 20.0),
                    second = PlanPoint(220.0, 220.0),
                    preset = StoredQuantity.of(Quantity.inches(Rational.of(1, 720))),
                ),
            ),
            marks = listOf(
                symbolMark(0, 100.0, 100.0, "Sheet1Only"),
                symbolMark(1, 150.0, 150.0, "Sheet2Pin"),
                PlanMark(
                    page = 1, kind = Kind.CALLOUT,
                    points = listOf(PlanPoint(80.0, 200.0), PlanPoint(200.0, 250.0)),
                    text = "Sheet 2 Note", status = PlanMarkStatus.IN_PROGRESS,
                ),
                symbolMark(2, 200.0, 200.0, "Sheet3Only"),
            ),
            paths = listOf(
                PlanPath(page = 1, points = listOf(PlanPoint(40.0, 40.0), PlanPoint(140.0, 40.0)), closed = false),
            ),
        )
        val singlePage = export(drawing, pdf, pageIndex = 1)
        PDDocument.load(singlePage).use { doc ->
            assertEquals(1, doc.numberOfPages)
            assertNotNull(doc.getPage(0).cosObject.getCOSArray(COSName.getPDFName("VP")))
        }
        val result = BluebeamPdfReader.read(singlePage)
        assertEquals(3, result.marks.size)
        assertTrue(result.marks.all { it.page == 0 })
        assertEquals("Sheet2Pin", result.countGroups.single().label)
        assertEquals("Sheet 2 Note", result.callouts.single().text)
        assertEquals(PlanMarkStatus.IN_PROGRESS, result.callouts.single().status)
        assertEquals(1, result.dimensions.size)
        assertTrue(result.warnings.isEmpty())

        assertThrows(IOException::class.java) {
            export(drawing, pdf, pageIndex = 5)
        }
    }

    @Test
    fun `new annotation kinds and paths round-trip across rotations and crop box`() {
        val rotations = listOf(0, 90, 180, 270)
        val crop = PDRectangle(40f, 50f, 660f, 470f)
        val calibration = PlanCalibrationLayer(preset = StoredQuantity.of(Quantity.inches(Rational.of(1, 12))))
        for (rotation in rotations) {
            val pdf = createSourcePdf(
                "rot-new-$rotation.pdf",
                pageCount = 1,
                mediaBox = PDRectangle(0f, 0f, 720f, 540f),
                cropBox = crop,
                rotations = listOf(rotation),
            )
            val dispW = if (rotation == 90 || rotation == 270) crop.height else crop.width
            val dispH = if (rotation == 90 || rotation == 270) crop.width else crop.height
            val inkPts = listOf(PlanPoint(dispW * 0.1, dispH * 0.2), PlanPoint(dispW * 0.3, dispH * 0.25))
            val hlPts = listOf(PlanPoint(dispW * 0.2, dispH * 0.4), PlanPoint(dispW * 0.5, dispH * 0.4))
            val arrowPts = listOf(PlanPoint(dispW * 0.15, dispH * 0.6), PlanPoint(dispW * 0.45, dispH * 0.7))
            val ccA = PlanPoint(dispW * 0.55, dispH * 0.2)
            val ccB = PlanPoint(dispW * 0.85, dispH * 0.45)
            val pathPts = listOf(
                PlanPoint(dispW * 0.6, dispH * 0.6),
                PlanPoint(dispW * 0.8, dispH * 0.6),
                PlanPoint(dispW * 0.8, dispH * 0.8),
            )
            val drawing = PlanDrawing(
                name = "rot-new.pdf",
                sha256 = "0".repeat(64),
                calibration = calibration,
                marks = listOf(
                    PlanMark(page = 0, kind = Kind.INK, points = inkPts, width = 2.0, color = 0xFF155CBD),
                    PlanMark(page = 0, kind = Kind.HIGHLIGHT, points = hlPts, width = 10.0, color = 0xFFFFE43C, opacity = 0.35f),
                    PlanMark(page = 0, kind = Kind.ARROW, points = arrowPts, arrowStyle = PlanArrowStyle.BOTH, dash = PlanDashStyle.DASHED),
                    PlanMark(page = 0, kind = Kind.CLOUD_CALLOUT, points = listOf(ccA, ccB), text = "RFI 7"),
                ),
                paths = listOf(PlanPath(page = 0, points = pathPts, closed = true)),
            )
            val exported = export(drawing, pdf)
            val result = BluebeamPdfReader.read(exported)

            val ink = result.inks.single()
            assertEquals("rot=$rotation ink x0", inkPts[0].x, ink.points[0].x, 0.75)
            assertEquals("rot=$rotation ink y0", inkPts[0].y, ink.points[0].y, 0.75)
            assertEquals("rot=$rotation ink x1", inkPts[1].x, ink.points[1].x, 0.75)
            assertEquals("rot=$rotation ink y1", inkPts[1].y, ink.points[1].y, 0.75)

            val hl = result.highlights.single()
            assertEquals("rot=$rotation hl x0", hlPts[0].x, hl.points[0].x, 0.75)
            assertEquals("rot=$rotation hl y0", hlPts[0].y, hl.points[0].y, 0.75)

            val arrow = result.arrows.single()
            assertEquals("rot=$rotation arrow x0", arrowPts[0].x, arrow.points[0].x, 0.75)
            assertEquals("rot=$rotation arrow y0", arrowPts[0].y, arrow.points[0].y, 0.75)
            assertEquals("rot=$rotation arrow x1", arrowPts[1].x, arrow.points[1].x, 0.75)
            assertEquals("rot=$rotation arrow y1", arrowPts[1].y, arrow.points[1].y, 0.75)
            assertEquals(PlanArrowStyle.BOTH, arrow.arrowStyle)

            val cc = result.cloudCallouts.single()
            assertEquals("RFI 7", cc.text)
            assertEquals(minOf(ccA.x, ccB.x), cc.points[0].x, 0.75)
            assertEquals(minOf(ccA.y, ccB.y), cc.points[0].y, 0.75)
            assertEquals(maxOf(ccA.x, ccB.x), cc.points[1].x, 0.75)
            assertEquals(maxOf(ccA.y, ccB.y), cc.points[1].y, 0.75)

            val areaDim = result.dimensions.single { it.area }
            val scaleInPerPt = 1.0 / 12.0
            val expectedAreaSqFt = (0.5 * (dispW * 0.2 * scaleInPerPt) * (dispH * 0.2 * scaleInPerPt)) / 144.0
            assertEquals("rot=$rotation polygon area", expectedAreaSqFt, areaDim.measured!!, 1e-3)
        }
    }

    @Test
    fun `writer embeds standard fields appearance resources and page references`() {
        val pdf = createSourcePdf("standard-fields.pdf")
        val drawing = PlanDrawing(
            name = "Standard.pdf",
            sha256 = "1".repeat(64),
            marks = listOf(
                PlanMark(
                    page = 0, kind = Kind.CALLOUT,
                    points = listOf(PlanPoint(90.0, 320.0), PlanPoint(200.0, 380.0)),
                    text = "Panel note", width = 12.0, color = 0xFFFF0000,
                ),
                PlanMark(
                    page = 0, kind = Kind.TEXT,
                    points = listOf(PlanPoint(420.0, 120.0)),
                    text = "Verify torque", width = 14.0, color = 0xFF0000FF,
                ),
                PlanMark(
                    page = 0, kind = Kind.CLOUD_CALLOUT,
                    points = listOf(PlanPoint(300.0, 200.0), PlanPoint(450.0, 280.0)),
                    text = "Rev 2", width = 12.0, color = 0xFFCC3300,
                ),
                PlanMark(
                    page = 0, kind = Kind.DIMENSION,
                    points = listOf(PlanPoint(100.0, 500.0), PlanPoint(400.0, 500.0)),
                    text = "25'-0\"", color = 0xFF08765D,
                ),
            ),
        )
        val exported = export(drawing, pdf)
        PDDocument.load(exported).use { doc ->
            val page = doc.getPage(0)
            val n = { key: String -> COSName.getPDFName(key) }
            val annots = page.annotations.map { it.cosObject }
            assertTrue("export should create annotation objects", annots.isNotEmpty())
            for (dict in annots) {
                val pageRef = resolveDict(dict.getDictionaryObject(n("P")))
                assertNotNull("/P should be serialized on every annotation", pageRef)
                assertTrue("/P must point at the owning page", pageRef === page.cosObject)
            }

            val callout = annots.single { it.getNameAsString(n("IT")) == "FreeTextCallout" }
            val calloutDs = callout.getString(n("DS"))!!
            assertTrue(calloutDs.startsWith("font: Helvetica 12pt; text-align:left; margin:0pt; line-height:13.8pt;"))
            assertTrue(calloutDs.endsWith("color:#FF0000"))
            assertTrue(callout.getString(n("RC"))!!.contains("<p>Panel note</p>"))
            assertTrue(callout.getString(n("DA"))!!.contains("/Helv 12 Tf"))
            assertEquals(4, callout.getCOSArray(n("RD"))!!.size())

            val textBox = annots.single { it.getNameAsString(n("Subj")) == "Text Box" }
            assertTrue(textBox.getString(n("DS"))!!.contains("font: Helvetica 14pt; text-align:left; margin:0pt;"))
            assertTrue(textBox.getString(n("DS"))!!.endsWith("color:#0000FF"))
            assertTrue(textBox.getString(n("RC"))!!.contains("Verify torque"))

            val cloud = annots.single { it.getNameAsString(n("Subj")) == "Cloud+" }
            assertTrue(cloud.getString(n("DS"))!!.contains("text-align:center"))
            assertTrue(cloud.getString(n("DA"))!!.contains("/Helv 12 Tf"))
            assertTrue(cloud.getString(n("RC"))!!.contains("Rev 2"))

            val dimension = annots.single { it.getNameAsString(n("IT")) == "LineDimension" }
            assertTrue(dimension.getString(n("DS"))!!.contains("color:#08765D"))
            assertTrue(dimension.getString(n("RC"))!!.contains("25"))
            assertEquals(12, (dimension.getDictionaryObject(n("PitchRun")) as COSNumber).intValue())
            assertEquals(0, (dimension.getDictionaryObject(n("SlopeType")) as COSNumber).intValue())
            assertNotNull(dimension.getDictionaryObject(n("Label")))
            assertNotNull(dimension.getCOSArray(n("IC")))
            assertTrue(dimension.getString(n("Contents"))!!.contains("25"))

            for (dict in listOf(callout, textBox, cloud)) {
                val ap = resolveDict(dict.getDictionaryObject(n("AP")))!!
                val form = resolveDict(ap.getDictionaryObject(n("N")))!!
                val resources = resolveDict(form.getDictionaryObject(n("Resources")))!!
                val procSet = resources.getCOSArray(n("ProcSet"))
                assertNotNull(procSet)
                val procNames = (0 until procSet!!.size()).map { (procSet.getObject(it) as COSName).name }
                assertTrue(procNames.contains("PDF"))
                assertTrue(procNames.contains("Text"))
                val fonts = resolveDict(resources.getDictionaryObject(n("Font")))!!
                val helv = resolveDict(fonts.getDictionaryObject("Helv"))!!
                assertEquals("Font", helv.getNameAsString(n("Type")))
                assertEquals("WinAnsiEncoding", helv.getNameAsString(n("Encoding")))
                val content = (form as COSStream).createInputStream().use { it.readBytes().toString(Charsets.US_ASCII) }
                assertTrue(content.contains("/Helv 12 Tf") || content.contains("/Helv 14 Tf"))
            }
        }
    }

    @Test
    fun `embedded jpeg photo stamp round trips through writer and reader`() {
        val jpeg = Base64.getDecoder().decode(
            "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAUDBAQEAwUEBAQFBQUGBwwIBwcHBw8LCwkMEQ8SEhEPERETFhwXExQaFRERGCEYGh0dHx8fExciJCIeJBweHx7/2wBDAQUFBQcGBw4ICA4eFBEUHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh7/wAARCAAIAAwDASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwDyyiiivzo/ss//2Q==",
        )
        val hash = sha256(jpeg)
        val pdf = createSourcePdf("photo.pdf")
        val drawing = PlanDrawing(
            name = "Photo.pdf",
            sha256 = "2".repeat(64),
            marks = listOf(
                PlanMark(
                    page = 0, kind = Kind.PHOTO,
                    points = listOf(PlanPoint(300.0, 240.0)),
                    text = "Panel photo", width = 24.0, color = 0xFFFF0000,
                    photoSha256 = hash,
                ),
            ),
        )
        val exported = export(drawing, pdf, loadPhoto = { sha -> if (sha == hash) jpeg else null })
        PDDocument.load(exported).use { doc ->
            val n = { key: String -> COSName.getPDFName(key) }
            val annot = doc.getPage(0).annotations.single().cosObject
            assertEquals("Square", annot.getNameAsString(COSName.SUBTYPE))
            assertEquals("SquareImage", annot.getNameAsString(n("IT")))
            assertEquals("Image", annot.getNameAsString(n("Subj")))
            assertEquals(4, (annot.getDictionaryObject(n("F")) as COSNumber).intValue())
            val image = resolveDict(annot.getDictionaryObject(n("Image"))) as COSStream
            assertEquals("DCTDecode", image.getNameAsString(COSName.FILTER))
            assertEquals(12, (image.getDictionaryObject(COSName.WIDTH) as COSNumber).intValue())
            assertEquals(8, (image.getDictionaryObject(COSName.HEIGHT) as COSNumber).intValue())
            assertArrayEquals(jpeg, image.createRawInputStream().use { it.readBytes() })

            val ap = resolveDict(annot.getDictionaryObject(n("AP")))!!
            val form = resolveDict(ap.getDictionaryObject(COSName.N)) as COSStream
            val content = form.createInputStream().use { it.readBytes().toString(Charsets.US_ASCII) }
            assertTrue(content.contains("/Image Do"))
            val resources = resolveDict(form.getDictionaryObject(n("Resources")))!!
            val xObjects = resolveDict(resources.getDictionaryObject(n("XObject")))!!
            assertNotNull(xObjects.getDictionaryObject("Image"))
            val rect = (annot.getDictionaryObject(n("Rect")) as COSArray).toFloatArray()
            assertEquals(12f / 8f, (rect[2] - rect[0]) / (rect[3] - rect[1]), 0.05f)
            assertTrue(annot.getString(n("Contents"))!!.contains("Panel photo"))
            assertTrue(annot.getString(n("DS"))!!.contains("color:#FF0000"))
        }
        val result = BluebeamPdfReader.read(exported)
        assertTrue("unexpected warnings: ${result.warnings}", result.warnings.isEmpty())
        val mark = result.marks.single()
        assertEquals(Kind.PHOTO, mark.kind)
        assertEquals("Panel photo", mark.text)
        assertEquals(hash, mark.photoSha256)
        assertEquals(300.0, mark.points.single().x, 1.0)
        assertEquals(240.0, mark.points.single().y, 1.0)
        assertEquals(0xFFFF0000, mark.color)
        val photo = result.photos.single()
        assertEquals(hash, photo.sha256)
        assertArrayEquals(jpeg, photo.data)
    }

    @Test
    fun `flate images with soft masks import as png and survive a write read cycle`() {
        val file = temp.newFile("flate-photo.pdf")
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle(0f, 0f, 400f, 300f))
            doc.addPage(page)
            val rgbRaw = byteArrayOf(255.toByte(), 0, 0, 0, 255.toByte(), 0)
            val image = PDImageXObject(
                doc,
                ByteArrayInputStream(deflate(rgbRaw)),
                COSName.FLATE_DECODE,
                2, 1, 8, PDDeviceRGB.INSTANCE,
            )
            val mask = PDImageXObject(
                doc,
                ByteArrayInputStream(deflate(byteArrayOf(255.toByte(), 64))),
                COSName.FLATE_DECODE,
                2, 1, 8, PDDeviceGray.INSTANCE,
            )
            image.cosObject.setItem(COSName.getPDFName("SMask"), mask)
            val annot = COSDictionary().apply {
                setName(COSName.TYPE, "Annot")
                setName(COSName.SUBTYPE, "Square")
                setName(COSName.getPDFName("IT"), "SquareImage")
                setItem(COSName.RECT, floatArray(100f, 100f, 180f, 140f))
                setString(COSName.getPDFName("Contents"), "Flate photo")
                setInt(COSName.getPDFName("F"), 4)
                setItem(COSName.getPDFName("Image"), image)
            }
            page.annotations = listOf(PDAnnotationUnknown(annot))
            doc.save(file)
        }
        val imported = BluebeamPdfReader.read(file)
        val mark = imported.marks.single()
        assertEquals(Kind.PHOTO, mark.kind)
        val payload = imported.photos.single()
        assertEquals(sha256(payload.data), mark.photoSha256)
        assertArrayEquals(
            byteArrayOf(0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte()),
            payload.data.copyOfRange(0, 4),
        )

        val source = createSourcePdf("flate-target.pdf")
        val drawing = PlanDrawing(
            name = "Flate.pdf",
            sha256 = "3".repeat(64),
            marks = listOf(mark),
        )
        val exported = export(drawing, source, loadPhoto = { sha -> if (sha == payload.sha256) payload.data else null })
        PDDocument.load(exported).use { doc ->
            val n = { key: String -> COSName.getPDFName(key) }
            val annot = doc.getPage(0).annotations.single().cosObject
            val image = resolveDict(annot.getDictionaryObject(n("Image"))) as COSStream
            assertEquals("FlateDecode", image.getNameAsString(COSName.FILTER))
            assertNotNull(resolveDict(image.getDictionaryObject(n("SMask"))))
        }
        val roundTripped = BluebeamPdfReader.read(exported)
        assertTrue("unexpected warnings: ${roundTripped.warnings}", roundTripped.warnings.isEmpty())
        val roundMark = roundTripped.marks.single()
        assertEquals(Kind.PHOTO, roundMark.kind)
        assertEquals("Flate photo", roundMark.text)
        val roundPayload = roundTripped.photos.single()
        assertEquals(payload.sha256, roundMark.photoSha256)
        assertArrayEquals(payload.data, roundPayload.data)
    }

    @Test
    fun `standard highlight and link annotations import and detail links export as GoTo links`() {
        val file = temp.newFile("standard-subtypes.pdf")
        PDDocument().use { doc ->
            doc.addPage(PDPage(PDRectangle(0f, 0f, 400f, 300f)))
            doc.addPage(PDPage(PDRectangle(0f, 0f, 400f, 300f)))
            doc.save(file)
        }
        PDDocument.load(file).use { doc ->
            val p1 = doc.getPage(0)
            val p2 = doc.getPage(1)
            val highlight = COSDictionary().apply {
                setName(COSName.TYPE, "Annot")
                setName(COSName.SUBTYPE, "Highlight")
                setItem(COSName.RECT, floatArray(50f, 180f, 150f, 200f))
                setItem(COSName.getPDFName("QuadPoints"), floatArray(50f, 200f, 150f, 200f, 50f, 180f, 150f, 180f))
                setItem(COSName.getPDFName("C"), floatArray(1f, 1f, 0f))
                setFloat(COSName.getPDFName("CA"), 0.5f)
                setString(COSName.getPDFName("Contents"), "Highlight note")
            }
            val p2Key = doc.document.getKey(p2.cosObject)!!
            val p2Ref = doc.document.getObjectFromPool(p2Key)
            val link = COSDictionary().apply {
                setName(COSName.TYPE, "Annot")
                setName(COSName.SUBTYPE, "Link")
                setItem(COSName.RECT, floatArray(200f, 100f, 260f, 130f))
                setString(COSName.getPDFName("Contents"), "Go to sheet 2")
                setItem(COSName.getPDFName("A"), COSDictionary().apply {
                    setName(COSName.getPDFName("S"), "GoTo")
                    setItem(COSName.getPDFName("D"), COSArray().apply {
                        add(p2Ref)
                        add(COSName.getPDFName("Fit"))
                    })
                })
            }
            p1.annotations = listOf(PDAnnotationUnknown(highlight), PDAnnotationUnknown(link))
            doc.save(file)
        }
        val result = BluebeamPdfReader.read(file)
        val highlight = result.highlights.single()
        assertEquals("Highlight note", highlight.text)
        assertEquals(50.0, highlight.points.first().x, 0.1)
        assertEquals(110.0, highlight.points.first().y, 0.1)
        assertEquals(150.0, highlight.points.last().x, 0.1)
        assertEquals(20.0, highlight.width, 0.1)
        assertEquals(0.5f, highlight.opacity, 0.001f)
        assertEquals(0xFFFFFF00, highlight.color)
        val linkMark = result.marks.single { it.kind == Kind.DETAIL_LINK }
        assertEquals(1, linkMark.targetPage)
        assertEquals("Go to sheet 2", linkMark.text)

        val source = createSourcePdf("link-export.pdf", pageCount = 2)
        val drawing = PlanDrawing(
            name = "Links.pdf",
            sha256 = "4".repeat(64),
            marks = listOf(
                PlanMark(
                    page = 0, kind = Kind.DETAIL_LINK,
                    points = listOf(PlanPoint(120.0, 120.0)),
                    text = "Detail sheet", width = 24.0, targetPage = 1,
                ),
            ),
        )
        val exported = export(drawing, source)
        PDDocument.load(exported).use { doc ->
            val n = { key: String -> COSName.getPDFName(key) }
            val annot = doc.getPage(0).annotations.single().cosObject
            assertEquals("Link", annot.getNameAsString(COSName.SUBTYPE))
            val action = resolveDict(annot.getDictionaryObject(n("A")))!!
            assertEquals("GoTo", action.getNameAsString(n("S")))
            val dest = action.getDictionaryObject(n("D")) as COSArray
            val destPage = resolveDict(dest.getObject(0))
            assertTrue(destPage === doc.getPage(1).cosObject)
            assertNotNull(resolveDict(annot.getDictionaryObject(n("P"))))
        }
        val roundTripped = BluebeamPdfReader.read(exported)
        val roundLink = roundTripped.marks.single { it.kind == Kind.DETAIL_LINK }
        assertEquals(1, roundLink.targetPage)
        assertEquals("Detail sheet", roundLink.text)
    }

    // --- Catalog named destinations and /Named actions ──────────────────────

    private fun pageRef(doc: PDDocument, index: Int) =
        doc.document.getObjectFromPool(doc.document.getKey(doc.getPage(index).cosObject))

    private fun linkFixture(name: String, pageCount: Int, nested: Boolean = false, legacy: Boolean = false): File {
        val file = createSourcePdf(name, pageCount = pageCount)
        PDDocument.load(file).use { doc ->
            val targetIndex = pageCount - 1
            val dest = COSArray().apply { add(pageRef(doc, targetIndex)); add(COSName.getPDFName("Fit")) }
            val catalog = doc.documentCatalog.cosObject
            if (legacy) {
                catalog.setItem(
                    COSName.getPDFName("Dests"),
                    COSDictionary().apply { setItem(name("Sheet-2"), dest) },
                )
            } else if (nested) {
                val leaf = COSDictionary().apply {
                    setItem(name("Limits"), COSArray().apply {
                        add(COSString("Sheet-2"))
                        add(COSString("Sheet-2"))
                    })
                    setItem(name("Names"), COSArray().apply {
                        add(COSString("Sheet-2"))
                        add(dest)
                    })
                }
                val tree = COSDictionary().apply {
                    setItem(name("Kids"), COSArray().apply { add(leaf) })
                }
                catalog.setItem(name("Names"), COSDictionary().apply { setItem(name("Dests"), tree) })
            } else {
                val names = COSDictionary().apply {
                    setItem(name("Names"), COSArray().apply {
                        add(COSString("Sheet-2"))
                        add(dest)
                    })
                }
                catalog.setItem(name("Names"), COSDictionary().apply { setItem(name("Dests"), names) })
            }
            val link = COSDictionary().apply {
                setName(COSName.TYPE, "Annot")
                setName(COSName.SUBTYPE, "Link")
                setItem(COSName.RECT, floatArray(200f, 100f, 280f, 130f))
                setString(COSName.getPDFName("Contents"), "Go to sheet")
                setInt(COSName.getPDFName("F"), 4)
                setItem(name("A"), COSDictionary().apply {
                    setName(name("Type"), "Action")
                    setName(name("S"), "GoTo")
                    setString(name("D"), "Sheet-2")
                })
            }
            doc.getPage(0).annotations = listOf(PDAnnotationUnknown(link))
            doc.save(file)
        }
        return file
    }

    @Test
    fun `named GoTo action resolves through the catalog name tree`() {
        val file = linkFixture("named-tree.pdf", pageCount = 2)
        val result = BluebeamPdfReader.read(file)
        val link = result.marks.single { it.kind == Kind.DETAIL_LINK }
        assertEquals(1, link.targetPage)
        assertEquals("Go to sheet", link.text)
    }

    @Test
    fun `named GoTo action resolves through a nested name tree`() {
        val file = linkFixture("named-tree-nested.pdf", pageCount = 3, nested = true)
        val result = BluebeamPdfReader.read(file)
        val link = result.marks.single { it.kind == Kind.DETAIL_LINK }
        assertEquals(2, link.targetPage)
    }

    @Test
    fun `named GoTo action resolves through the legacy Dests dictionary`() {
        val file = linkFixture("legacy-dests.pdf", pageCount = 2, legacy = true)
        val result = BluebeamPdfReader.read(file)
        val link = result.marks.single { it.kind == Kind.DETAIL_LINK }
        assertEquals(1, link.targetPage)
    }

    @Test
    fun `named navigation actions resolve to adjacent pages`() {
        val file = temp.newFile("named-nav.pdf")
        PDDocument().use { doc ->
            doc.addPage(PDPage(PDRectangle(0f, 0f, 400f, 300f)))
            doc.addPage(PDPage(PDRectangle(0f, 0f, 400f, 300f)))
            fun navLink(action: String, rect: COSArray) = COSDictionary().apply {
                setName(COSName.TYPE, "Annot")
                setName(COSName.SUBTYPE, "Link")
                setItem(COSName.RECT, rect)
                setInt(COSName.getPDFName("F"), 4)
                setItem(name("A"), COSDictionary().apply {
                    setName(name("Type"), "Action")
                    setName(name("S"), "Named")
                    setName(name("N"), action)
                })
            }
            doc.getPage(0).annotations = listOf(
                PDAnnotationUnknown(navLink("NextPage", floatArray(200f, 100f, 280f, 130f))),
            )
            doc.getPage(1).annotations = listOf(
                PDAnnotationUnknown(navLink("FirstPage", floatArray(200f, 100f, 280f, 130f))),
            )
            doc.save(file)
        }
        val result = BluebeamPdfReader.read(file)
        val byPage = result.marks.filter { it.kind == Kind.DETAIL_LINK }.associateBy { it.page }
        assertEquals(1, byPage[0]!!.targetPage)
        assertEquals(0, byPage[1]!!.targetPage)
    }

    @Test
    fun `exported detail link registers a named destination in the catalog name tree`() {
        val pdf = createSourcePdf("link-names.pdf", pageCount = 2)
        val drawing = PlanDrawing(
            name = "Links.pdf",
            sha256 = "d".repeat(64),
            marks = listOf(
                PlanMark(
                    page = 0, kind = Kind.DETAIL_LINK,
                    points = listOf(PlanPoint(100.0, 100.0)),
                    text = "Detail sheet", width = 24.0, targetPage = 1,
                ),
            ),
        )
        val exported = export(drawing, pdf)
        PDDocument.load(exported).use { doc ->
            val catalog = doc.documentCatalog.cosObject
            val dests = resolveDict(resolveDict(catalog.getDictionaryObject(COSName.getPDFName("Names")))
                ?.getDictionaryObject(COSName.getPDFName("Dests")))
            assertNotNull("expected /Root/Names/Dests", dests)
            val array = dests!!.getCOSArray(COSName.getPDFName("Names"))
            assertNotNull(array)
            assertEquals(2, array.size())
            assertEquals("Detail to page 2", (array.getObject(0) as COSString).string)
            val dest = when (val value = array.get(1)) {
                is COSArray -> value
                is COSObject -> (value.getObject() as? COSArray)!!
                else -> error("expected a destination array")
            }
            val pageRef = dest.getObject(0)
            val pageDict = when (pageRef) {
                is COSDictionary -> pageRef
                is COSObject -> pageRef.getObject() as COSDictionary
                else -> error("expected a page reference")
            }
            assertTrue(pageDict === doc.getPage(1).cosObject)
        }
        // Rewriting the action to the named form resolves through the name tree on import.
        val rewritten = temp.newFile("link-names-rewritten.pdf")
        PDDocument.load(exported).use { doc ->
            val annot = doc.getPage(0).annotations.single()
            val action = resolveDict(annot.cosObject.getDictionaryObject(COSName.getPDFName("A")))!!
            action.setItem(COSName.getPDFName("D"), COSString("Detail to page 2"))
            doc.save(rewritten)
        }
        val result = BluebeamPdfReader.read(rewritten)
        assertEquals(1, result.marks.single { it.kind == Kind.DETAIL_LINK }.targetPage)
    }

    // --- Embedded images: filters, color spaces, bi-level ────────────────────

    private fun imageFixture(
        name: String,
        width: Int,
        height: Int,
        bpc: Int,
        filters: List<String>,
        body: ByteArray,
        colorSpace: com.tom_roush.pdfbox.cos.COSBase?,
        decode: FloatArray? = null,
    ): File {
        val file = temp.newFile(name)
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle(0f, 0f, 400f, 300f))
            doc.addPage(page)
            val image = COSStream()
            image.createRawOutputStream().use { it.write(body) }
            image.setItem(COSName.TYPE, COSName.getPDFName("XObject"))
            image.setItem(COSName.SUBTYPE, COSName.getPDFName("Image"))
            image.setInt(COSName.WIDTH, width)
            image.setInt(COSName.HEIGHT, height)
            image.setInt(COSName.getPDFName("BitsPerComponent"), bpc)
            if (colorSpace != null) image.setItem(COSName.getPDFName("ColorSpace"), colorSpace)
            if (filters.size == 1) {
                image.setItem(COSName.getPDFName("Filter"), COSName.getPDFName(filters[0]))
            } else {
                image.setItem(COSName.getPDFName("Filter"), COSArray().apply {
                    filters.forEach { add(COSName.getPDFName(it)) }
                })
            }
            if (decode != null) {
                image.setItem(COSName.getPDFName("Decode"), COSArray().apply { decode.forEach { add(COSFloat(it)) } })
            }
            val annot = COSDictionary().apply {
                setName(COSName.TYPE, "Annot")
                setName(COSName.SUBTYPE, "Square")
                setName(COSName.getPDFName("IT"), "SquareImage")
                setItem(COSName.RECT, floatArray(20f, 20f, 120f, 120f))
                setString(COSName.getPDFName("Contents"), "image")
                setInt(COSName.getPDFName("F"), 4)
                setItem(COSName.getPDFName("Image"), image)
            }
            page.annotations = listOf(PDAnnotationUnknown(annot))
            doc.save(file)
        }
        return file
    }

    private val testJpeg: ByteArray = Base64.getDecoder().decode(
        "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAUDBAQEAwUEBAQFBQUGBwwIBwcHBw8LCwkMEQ8SEhEPERETFhwXExQaFRERGCEYGh0dHx8fExciJCIeJBweHx7/2wBDAQUFBQcGBw4ICA4eFBEUHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh7/wAARCAAIAAwDASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwDyyiiivzo/ss//2Q==",
    )

    private fun asciiHex(data: ByteArray): ByteArray {
        val out = StringBuilder(data.size * 2 + 1)
        for (b in data) out.append(String.format(java.util.Locale.US, "%02X", b.toInt() and 0xFF))
        return (out.append('>').toString()).toByteArray(Charsets.US_ASCII)
    }

    private fun runLength(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < data.size) {
            val n = minOf(128, data.size - i)
            out.write(n - 1) // literal run of n bytes
            out.write(data, i, n)
            i += n
        }
        out.write(128) // EOD
        return out.toByteArray()
    }

    @Test
    fun `jpeg prefixed with an ASCIIHex filter imports`() {
        val file = imageFixture(
            "asciihex-jpeg.pdf", 12, 8, 8,
            listOf("ASCIIHexDecode", "DCTDecode"), asciiHex(testJpeg), COSName.getPDFName("DeviceRGB"),
        )
        val result = BluebeamPdfReader.read(file)
        val photo = result.photos.single()
        assertArrayEquals(testJpeg, photo.data)
    }

    @Test
    fun `jpeg prefixed with a RunLength filter imports`() {
        val file = imageFixture(
            "runlength-jpeg.pdf", 12, 8, 8,
            listOf("RunLengthDecode", "DCTDecode"), runLength(testJpeg), COSName.getPDFName("DeviceRGB"),
        )
        val result = BluebeamPdfReader.read(file)
        assertArrayEquals(testJpeg, result.photos.single().data)
    }

    private fun decodePng(png: ByteArray): Triple<Int, Int, IntArray> {
        fun u32(o: Int) = ((png[o].toInt() and 0xFF) shl 24) or ((png[o + 1].toInt() and 0xFF) shl 16) or
            ((png[o + 2].toInt() and 0xFF) shl 8) or (png[o + 3].toInt() and 0xFF)
        assertTrue("PNG signature", png.copyOfRange(0, 8).contentEquals(
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
        ))
        var offset = 8
        var width = 0
        var height = 0
        var colorType = 2
        val idat = ByteArrayOutputStream()
        while (offset + 8 <= png.size) {
            val length = u32(offset)
            val type = String(png, offset + 4, 4, Charsets.US_ASCII)
            val start = offset + 8
            when (type) {
                "IHDR" -> {
                    width = u32(start)
                    height = u32(start + 4)
                    colorType = png[start + 9].toInt() and 0xFF
                }
                "IDAT" -> idat.write(png, start, length)
                "IEND" -> break
            }
            offset = start + length + 4
        }
        val channels = when (colorType) { 0 -> 1; 2 -> 3; 4 -> 2; 6 -> 4; else -> error("unexpected color type $colorType") }
        val inflater = java.util.zip.Inflater()
        inflater.setInput(idat.toByteArray())
        val raw = ByteArray(height * (width * channels + 1))
        var filled = 0
        val scratch = ByteArray(8192)
        while (!inflater.finished() && filled < raw.size) {
            val n = inflater.inflate(scratch)
            if (n <= 0) break
            System.arraycopy(scratch, 0, raw, filled, n)
            filled += n
        }
        inflater.end()
        val stride = width * channels
        val pixels = IntArray(width * height * channels)
        for (y in 0 until height) {
            val src = y * (stride + 1)
            assertEquals("filter type must be 0", 0, raw[src].toInt())
            for (i in 0 until stride) pixels[y * stride + i] = raw[src + 1 + i].toInt() and 0xFF
        }
        return Triple(width, height, pixels)
    }

    @Test
    fun `indexed color space expands through the palette into rgb`() {
        val palette = byteArrayOf(
            255.toByte(), 0, 0,       // 0: red
            0, 255.toByte(), 0,       // 1: green
            0, 0, 255.toByte(),       // 2: blue
            255.toByte(), 255.toByte(), 0, // 3: yellow
        )
        val colorSpace = COSArray().apply {
            add(COSName.getPDFName("Indexed"))
            add(COSName.getPDFName("DeviceRGB"))
            add(COSInteger.get(3)) // hival
            add(COSString(palette))
        }
        val file = imageFixture(
            "indexed.pdf", 2, 2, 8, listOf("FlateDecode"),
            deflate(byteArrayOf(0, 1, 2, 3)),
            colorSpace,
        )
        val result = BluebeamPdfReader.read(file)
        val photo = result.photos.single()
        val (width, height, pixels) = decodePng(photo.data)
        assertEquals(2, width)
        assertEquals(2, height)
        assertArrayEquals(
            intArrayOf(
                255, 0, 0, 0, 255, 0,
                0, 0, 255, 255, 255, 0,
            ),
            pixels,
        )
    }

    @Test
    fun `bi-level one bit image honors an inverted Decode array`() {
        val file = imageFixture(
            "bilevel.pdf", 8, 2, 1, listOf("FlateDecode"),
            deflate(byteArrayOf(0x80.toByte(), 0x02)),
            COSName.getPDFName("DeviceGray"),
            decode = floatArrayOf(1f, 0f),
        )
        val result = BluebeamPdfReader.read(file)
        val photo = result.photos.single()
        val (width, height, pixels) = decodePng(photo.data)
        assertEquals(8, width)
        assertEquals(2, height)
        // /Decode [1 0] inverts: set bits become black (0), clear bits white (255)
        assertArrayEquals(
            intArrayOf(
                0, 255, 255, 255, 255, 255, 255, 255,
                255, 255, 255, 255, 255, 255, 0, 255,
            ),
            pixels,
        )
    }

    @Test
    fun `eight-bit grayscale image honors an inverted Decode array`() {
        val file = imageFixture(
            "gray-decode.pdf", 2, 1, 8, listOf("FlateDecode"),
            deflate(byteArrayOf(0, 255.toByte())),
            COSName.getPDFName("DeviceGray"),
            decode = floatArrayOf(1f, 0f),
        )
        val result = BluebeamPdfReader.read(file)
        val photo = result.photos.single()
        val (_, _, pixels) = decodePng(photo.data)
        assertArrayEquals(intArrayOf(255, 0), pixels)
    }
}
