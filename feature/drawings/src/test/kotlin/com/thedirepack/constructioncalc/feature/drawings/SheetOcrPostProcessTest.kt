package com.thedirepack.constructioncalc.feature.drawings

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SheetOcrPostProcessTest {

    @Test
    fun normalizesQuotesPrimesDashesFractionsAndDimensions() {
        assertEquals("12'-6\"", normalizeOcrText(" 12’  -  6″ "))
        assertEquals("12'-6\"", normalizeOcrText("12'–6''"))
        assertEquals("8'-6\"", normalizeOcrText("8 ' - 6 \""))
        assertEquals("12'-0\"", normalizeOcrText("12'-O\""))
        assertEquals("10'-6\"", normalizeOcrText("1O'-6\""))
        assertEquals("0'-6\"", normalizeOcrText("O'-6\""))
        assertEquals("1/2\"", normalizeOcrText("½\""))
        assertEquals("1-1/2\"C", normalizeOcrText("1½\"C"))
        assertEquals("3/4\"C", normalizeOcrText("3 / 4 \"C"))
        assertEquals("1/8\" = 1'-0\"", normalizeOcrText("1 / 8 \" = 1 ' - 0 \""))
        assertEquals("36\" MIN", normalizeOcrText("36 \" MIN"))
        assertEquals("8' HIGH", normalizeOcrText("8 ' HIGH"))
        assertEquals("PANEL LP-1A", normalizeOcrText("PANEL\u00A0LP\u20131A"))
        // Regular words and panel tags containing O must not be altered.
        assertEquals("OFFICE LP-O1", normalizeOcrText("OFFICE LP-O1"))
    }

    @Test
    fun deduplicatesOverlappingFullPageAndRoiLines() {
        val raw = listOf(
            OcrLine("E1.01", left = 2700.0, top = 2000.0, right = 2780.0, bottom = 2030.0),
            OcrLine("E1.01", left = 2702.0, top = 2001.0, right = 2779.0, bottom = 2029.0),
            OcrLine("FOURTH FLOOR PLAN", left = 2600.0, top = 1940.0, right = 2860.0, bottom = 1965.0),
            OcrLine("FLOOR", left = 2680.0, top = 1942.0, right = 2750.0, bottom = 1963.0),
            OcrLine("CAFE 477", left = 500.0, top = 800.0, right = 600.0, bottom = 820.0),
        )
        val deduped = deduplicateOcrLines(raw)
        assertEquals(setOf("E1.01", "FOURTH FLOOR PLAN", "CAFE 477"), deduped.map { it.text }.toSet())
    }

    @Test
    fun mergesSameRowFragmentsWithoutCrossingColumnGutters() {
        val raw = listOf(
            // Broken dimension on row 1.
            OcrLine("12'", left = 100.0, top = 100.0, right = 130.0, bottom = 120.0),
            OcrLine("-6\"", left = 134.0, top = 100.0, right = 162.0, bottom = 120.0),
            // Two-column panel schedule row: left circuit 1, right circuit 2 across a wide gutter.
            OcrLine("1 AIR DRYER", left = 100.0, top = 200.0, right = 220.0, bottom = 218.0),
            OcrLine("2 BAND SAW", left = 420.0, top = 200.0, right = 540.0, bottom = 218.0),
            // Broken conduit callout.
            OcrLine("3/", left = 100.0, top = 300.0, right = 118.0, bottom = 318.0),
            OcrLine("4\"C", left = 119.0, top = 300.0, right = 148.0, bottom = 318.0),
        )
        val merged = mergeSameRowOcrLines(raw)
        assertEquals(listOf("12'-6\"", "1 AIR DRYER", "2 BAND SAW", "3/4\"C"), merged.map { it.text })
        assertEquals(100.0, merged[0].left, 0.001)
        assertEquals(162.0, merged[0].right, 0.001)
    }

    @Test
    fun ordersMultiColumnLayoutInReadingOrder() {
        // Scrambled input: header above two columns (left notes col + right notes col).
        val scrambled = listOf(
            OcrLine("RIGHT LINE 2", left = 420.0, top = 160.0, right = 580.0, bottom = 176.0),
            OcrLine("LEFT LINE 2", left = 40.0, top = 160.0, right = 200.0, bottom = 176.0),
            OcrLine("GENERAL NOTES", left = 40.0, top = 20.0, right = 560.0, bottom = 44.0),
            OcrLine("RIGHT LINE 1", left = 420.0, top = 130.0, right = 580.0, bottom = 146.0),
            OcrLine("LEFT LINE 1", left = 40.0, top = 130.0, right = 200.0, bottom = 146.0),
            OcrLine("RIGHT LINE 3", left = 420.0, top = 190.0, right = 580.0, bottom = 206.0),
            OcrLine("LEFT LINE 3", left = 40.0, top = 190.0, right = 200.0, bottom = 206.0),
        )
        val ordered = orderOcrLines(scrambled)
        assertEquals(
            listOf(
                "GENERAL NOTES",
                "LEFT LINE 1",
                "LEFT LINE 2",
                "LEFT LINE 3",
                "RIGHT LINE 1",
                "RIGHT LINE 2",
                "RIGHT LINE 3",
            ),
            ordered.map { it.text },
        )
    }

    @Test
    fun dehyphenatesWrappedWordsButPreservesIdentifiers() {
        val lines = listOf(
            // Wrapped prose word with trailing text on the next line.
            OcrLine("PROVIDE CONDU-", left = 50.0, top = 100.0, right = 210.0, bottom = 116.0),
            OcrLine("IT TO PANEL", left = 50.0, top = 122.0, right = 180.0, bottom = 138.0),
            // Wrapped standalone word.
            OcrLine("RECEPTA-", left = 50.0, top = 200.0, right = 140.0, bottom = 216.0),
            OcrLine("CLES", left = 50.0, top = 222.0, right = 100.0, bottom = 238.0),
            // Circuit code with digits before hyphen must NOT be de-hyphenated.
            OcrLine("L4A-", left = 50.0, top = 300.0, right = 95.0, bottom = 316.0),
            OcrLine("36", left = 50.0, top = 322.0, right = 80.0, bottom = 338.0),
        )
        val result = dehyphenateOcrLines(lines)
        assertEquals(listOf("PROVIDE CONDUIT", "TO PANEL", "RECEPTACLES", "L4A-", "36"), result.map { it.text })
        // Trimmed remainder line's left edge moves right proportionally.
        assertTrue(result[1].left > 50.0)
        // Standalone absorbed continuation unions vertical bounds.
        assertEquals(200.0, result[2].top, 0.001)
        assertEquals(238.0, result[2].bottom, 0.001)
    }

    @Test
    fun searchMatchesNormalizedDimensionsFractionsAndWrappedLines() {
        val page = OcrPage(
            page = 1,
            lines = postProcessOcrLines(
                listOf(
                    OcrLine("HEIGHT 12’ - 6″ AFF", left = 10.0, top = 100.0, right = 210.0, bottom = 116.0),
                    OcrLine("CONDUIT 1½\"C AND ½\" EMT", left = 10.0, top = 140.0, right = 260.0, bottom = 156.0),
                    OcrLine("PANEL LP\u20131A", left = 10.0, top = 180.0, right = 150.0, bottom = 196.0),
                    OcrLine("Above counter", left = 10.0, top = 260.0, right = 140.0, bottom = 276.0),
                    OcrLine("receptacles L4A-16", left = 10.0, top = 282.0, right = 180.0, bottom = 298.0),
                    // Distant column should not be bridged for cross-line search.
                    OcrLine("Far column", left = 900.0, top = 282.0, right = 1020.0, bottom = 298.0),
                ),
            ),
        )

        assertEquals(1, findOcrTextHits(page, "12'-6\"").size)
        assertEquals(1, findOcrTextHits(page, "1 1/2\"").size)
        assertEquals(1, findOcrTextHits(page, "1-1/2\"").size)
        assertEquals(1, findOcrTextHits(page, "1/2\" EMT").size)
        assertEquals(1, findOcrTextHits(page, "LP-1A").size)

        val wrapped = findOcrTextHits(page, "Above counter receptacles")
        assertEquals(1, wrapped.size)
        assertEquals(260.0, wrapped.single().top, 0.001)
        assertEquals(298.0, wrapped.single().bottom, 0.001)

        // Distant column must not bridge with the left column.
        assertTrue(findOcrTextHits(page, "receptacles L4A-16 Far column").isEmpty())
    }

    @Test
    fun extractsTitleBlockSheetNumberAndTitleFromBottomRightRoi() {
        val page = OcrPage(
            page = 24,
            widthPoints = 3024.0,
            heightPoints = 2160.0,
            lines = postProcessOcrLines(
                listOf(
                    // Floor plan callouts outside the title block should be ignored.
                    OcrLine("L4A-36", left = 400.0, top = 500.0, right = 480.0, bottom = 520.0),
                    OcrLine("CAFE 477", left = 600.0, top = 1000.0, right = 720.0, bottom = 1020.0),
                    // Bottom-right title block.
                    OcrLine("FOURTH FLOOR PLAN -", left = 2400.0, top = 1620.0, right = 2900.0, bottom = 1650.0),
                    OcrLine("ELECTRICAL", left = 2400.0, top = 1660.0, right = 2680.0, bottom = 1690.0),
                    OcrLine("DRAWN BY", left = 2400.0, top = 1740.0, right = 2520.0, bottom = 1758.0),
                    OcrLine("TA", left = 2400.0, top = 1762.0, right = 2440.0, bottom = 1780.0),
                    OcrLine("08.28.26", left = 2400.0, top = 1800.0, right = 2520.0, bottom = 1818.0),
                    OcrLine("80479.32", left = 2400.0, top = 1830.0, right = 2520.0, bottom = 1848.0),
                    OcrLine("SHEET NO.: E1.01", left = 2400.0, top = 1920.0, right = 2800.0, bottom = 1960.0),
                ),
            ),
        )

        val label = extractOcrTitleBlockLabel(page)
        assertNotNull(label)
        assertEquals("E1.01", label!!.number)
        assertEquals("FOURTH FLOOR PLAN - ELECTRICAL", label.title)

        // Blank page returns null.
        assertNull(extractOcrTitleBlockLabel(OcrPage(0, emptyList(), 3024.0, 2160.0)))
    }

    @Test
    fun formatsStructuredPageTextWithSectionBreaks() {
        val page = OcrPage(
            page = 0,
            lines = listOf(
                OcrLine("GENERAL NOTES", left = 20.0, top = 20.0, right = 200.0, bottom = 40.0),
                OcrLine("1. ALL WORK PER NEC.", left = 20.0, top = 100.0, right = 220.0, bottom = 114.0),
                OcrLine("2. VERIFY DIMENSIONS.", left = 20.0, top = 120.0, right = 220.0, bottom = 134.0),
            ),
        )
        assertEquals(
            "GENERAL NOTES\n\n1. ALL WORK PER NEC.\n2. VERIFY DIMENSIONS.",
            formatOcrPageText(page),
        )
    }

    @Test
    fun coordinateTransformRoundTripsDeskewAndRoiOffset() {
        val pageW = 3024.0
        val pageH = 2160.0
        val roiLeft = pageW * 0.70
        val roiTop = pageH * 0.68
        val scale = 2.0
        val pivotX = 500.0
        val pivotY = 400.0

        for (angle in listOf(5.0, -7.0)) {
            val transform = OcrCoordinateTransform(
                scaleX = scale,
                scaleY = scale,
                pageWidthPoints = pageW,
                pageHeightPoints = pageH,
                originXPoints = roiLeft,
                originYPoints = roiTop,
                deskewDegrees = angle,
                pivotX = pivotX,
                pivotY = pivotY,
            )
            // Forward-rotate a known original bitmap point using OpenCV's getRotationMatrix2D convention.
            val origX = 620.0
            val origY = 460.0
            val rad = angle * PI / 180.0
            val dx = origX - pivotX
            val dy = origY - pivotY
            val rotX = pivotX + dx * cos(rad) + dy * sin(rad)
            val rotY = pivotY - dx * sin(rad) + dy * cos(rad)

            val mapped = transform.mapBitmapBoxToPage(rotX - 1.0, rotY - 1.0, rotX + 1.0, rotY + 1.0)
            assertNotNull(mapped)
            val expectedPageX = roiLeft + origX / scale
            val expectedPageY = roiTop + origY / scale
            val centerPageX = (mapped!!.left + mapped.right) * 0.5
            val centerPageY = (mapped.top + mapped.bottom) * 0.5
            assertEquals(expectedPageX, centerPageX, 0.2)
            assertEquals(expectedPageY, centerPageY, 0.2)
        }
    }

    @Test
    fun skewAngleConsensusFoldsVerticalLinesAndRejectsNoise() {
        // 4 horizontal lines near +4.2° and 4 vertical lines near +94.2° (folded to +4.2°).
        val skewed = listOf(4.1, 4.3, 4.2, 4.0, 94.2, 94.1, -85.7, -85.8, 30.0)
        assertEquals(4.2, computeDominantSkewAngle(skewed), 0.15)

        // Negligible skew (< 0.7°) returns 0.0 so crisp sheets are not unnecessarily resampled.
        val straight = listOf(0.1, -0.2, 0.0, 0.3, 89.9, -90.1, 0.2, -0.1)
        assertEquals(0.0, computeDominantSkewAngle(straight), 0.001)

        // Scattered non-consensus angles return 0.0.
        val noisy = listOf(-9.0, -4.0, 0.0, 3.0, 7.0, 11.0, -6.0, 5.0)
        assertEquals(0.0, computeDominantSkewAngle(noisy), 0.001)
    }
}
