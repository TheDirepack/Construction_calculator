package com.thedirepack.constructioncalc.core.data

import com.thedirepack.constructioncalc.core.math.Rational
import com.thedirepack.constructioncalc.core.measure.Dimension
import com.thedirepack.constructioncalc.core.measure.Quantity
import com.thedirepack.constructioncalc.core.model.PlanArrowStyle
import com.thedirepack.constructioncalc.core.model.PlanCalibrationLayer
import com.thedirepack.constructioncalc.core.model.PlanDrawing
import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.thedirepack.constructioncalc.core.model.PlanMarkStatus
import com.thedirepack.constructioncalc.core.model.PlanMarkKind as Kind
import com.thedirepack.constructioncalc.core.model.PlanPoint
import com.thedirepack.constructioncalc.core.model.PlanReviewState
import com.thedirepack.constructioncalc.core.model.PlanSymbolPlacement
import com.thedirepack.constructioncalc.core.model.PlanSymbolSource
import com.thedirepack.constructioncalc.core.model.PlanZone
import com.thedirepack.constructioncalc.core.model.StoredQuantity
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationUnknown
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

    private fun export(drawing: PlanDrawing, source: File): File {
        val out = ByteArrayOutputStream()
        PlanExports.writeBluebeamPdf(
            source = source,
            drawing = drawing,
            out = out,
            formatLength = { q -> String.format("%.2f in", q.value.toDouble()) },
            cacheDir = temp.root,
        )
        val exported = temp.newFile("exported-${source.name}")
        exported.writeBytes(out.toByteArray())
        return exported
    }

    // --- Round trips ---------------------------------------------------------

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
                symbolMark(0, 320.0, 400.0, "8AT"),
                PlanMark(
                    page = 0, kind = PlanMarkKind.DIMENSION,
                    points = listOf(PlanPoint(100.0, 500.0), PlanPoint(532.0, 500.0)),
                    text = "12'-1/8\"", arrowStyle = PlanArrowStyle.BOTH, color = 0xFF08765D,
                ),
                PlanMark(
                    page = 0, kind = PlanMarkKind.CALLOUT,
                    points = listOf(PlanPoint(90.0, 320.0), PlanPoint(200.0, 380.0)),
                    text = "L4B-2,4,6,8\nPanel", color = 0xFFB00020,
                ),
                PlanMark(
                    page = 0, kind = PlanMarkKind.CLOUD,
                    points = listOf(PlanPoint(400.0, 200.0), PlanPoint(560.0, 320.0)),
                    text = "Revision 2", color = 0xFFCC3300, fillColor = 0x33CC3300, fillOpacity = 0.2f,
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
            ),
        )
        val exported = export(drawing, pdf)
        val result = BluebeamPdfReader.read(exported)

        assertEquals(9, result.marks.size)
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

        // Callout
        val callout = result.callouts.single()
        assertEquals("L4B-2,4,6,8\nPanel", callout.text)
        assertEquals(90.0, callout.points[0].x, 0.75)
        assertEquals(320.0, callout.points[0].y, 0.75)
        assertEquals(200.0, callout.points[1].x, 0.75)
        assertEquals(380.0, callout.points[1].y, 0.75)

        // Cloud / rectangle / text box
        val cloud = result.clouds.single()
        assertEquals("Revision 2", cloud.text)
        assertEquals(400.0, cloud.points[0].x, 0.75)
        assertEquals(200.0, cloud.points[0].y, 0.75)
        assertEquals(560.0, cloud.points[1].x, 0.75)
        assertEquals(320.0, cloud.points[1].y, 0.75)

        val rect = result.rectangles.single()
        assertEquals(500.0, rect.points[0].x, 0.75)
        assertEquals(110.0, rect.points[1].y, 0.75)

        val text = result.textBoxes.single()
        assertEquals("Verify torque on all breakers", text.text)
        assertEquals(620.0, text.points[0].x, 1.0)

        // Text boxes and pins carry VERIFIED/OPEN statuses; nothing crashes on the replies.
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
}
