package com.thedirepack.constructioncalc.core.model

import com.thedirepack.constructioncalc.core.math.Rational
import com.thedirepack.constructioncalc.core.measure.Dimension
import com.thedirepack.constructioncalc.core.measure.Quantity
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end mathematical verification of every PDF scaling mode in [PlanDrawing]:
 * - UNIFORM (single known dimension -> all other labeled dimensions & areas)
 * - AFFINE (Skew: known affine shear + stretch -> arbitrary angles & polygon area)
 * - DISTORTED (2D Warp: spatially varying perspective/curl field -> held-out interior checks & area)
 */
class PlanScalingVerificationTest {

    private val dummySha = "a".repeat(64)

    private fun inches(value: Double): StoredQuantity =
        Quantity.inches(Rational.of(value)).stored()

    @Test
    fun uniformCalibrationFromSingleKnownDimensionMatchesAllOtherLabeledDimensions() {
        // 3/8" = 1'-0" architectural scale: 12 inches real per 3/8 inch on paper = 32 real inches per 72 PDF points.
        val inchesPerPoint = 32.0 / 72.0
        val pointsPerInch = 1.0 / inchesPerPoint

        fun pt(realXIn: Double, realYIn: Double) =
            PlanPoint(100.0 + realXIn * pointsPerInch, 100.0 + realYIn * pointsPerInch)

        // Calibrate from ONE known dimension: 13'-9" = 165".
        val calRef = PlanReference(
            first = pt(0.0, 0.0),
            second = pt(165.0, 0.0),
            length = inches(165.0),
            check = false,
            page = 0,
        )
        val drawing = PlanDrawing(
            name = "DimensionPlan.pdf",
            sha256 = dummySha,
            calibration = PlanCalibrationLayer(mode = PlanScaleMode.UNIFORM, references = listOf(calRef)),
        )
        val fit = drawing.calibration.fit(0)
        assertNotNull(fit)

        // Verify all other labeled dimensions on the page (horizontal, vertical, and diagonal).
        val checks = listOf(
            "2'-0\"" to (pt(0.0, 20.0) to pt(24.0, 20.0) to 24.0),
            "3'-2\"" to (pt(40.0, 0.0) to pt(40.0, 38.0) to 38.0),
            "6'-0\"" to (pt(10.0, 50.0) to pt(82.0, 50.0) to 72.0),
            "8'-0\"" to (pt(0.0, 0.0) to pt(0.0, 96.0) to 96.0),
            "2\"" to (pt(50.0, 50.0) to pt(52.0, 50.0) to 2.0),
            "diagonal" to (pt(0.0, 0.0) to pt(165.0, 96.0) to hypot(165.0, 96.0)),
        )
        for ((name, data) in checks) {
            val (endpoints, expectedInches) = data
            val measured = fit!!.distanceInches(endpoints.first, endpoints.second)
            assertEquals("$name mismatch", expectedInches, measured, 1e-4)
        }

        // Verify room area: 13'-9" x 8'-0" = 165" x 96" = 15,840 sq in (110 sq ft).
        val room = listOf(pt(0.0, 0.0), pt(165.0, 0.0), pt(165.0, 96.0), pt(0.0, 96.0))
        val area = fit!!.area(room)
        assertNotNull(area)
        assertEquals(Dimension.AREA, area!!.dimension)
        assertEquals(165.0 * 96.0, area.value.toDouble(), 1e-2)
    }

    @Test
    fun affineSkewCalibrationRecoversTrueLengthsAndAreaOnSkewedPdf() {
        // Construct a synthetic skewed PDF with known anisotropic stretch + ~14 deg shear:
        //   pdfX = 100 + 2.1 * realX + 0.55 * realY
        //   pdfY = 120 + 0.0 * realX + 1.85 * realY
        fun skewPoint(realX: Double, realY: Double): PlanPoint = PlanPoint(
            x = 100.0 + 2.1 * realX + 0.55 * realY,
            y = 120.0 + 1.85 * realY,
        )

        // 3 independent reference dimensions (horizontal, vertical, diagonal).
        val refs = listOf(
            PlanReference(skewPoint(0.0, 0.0), skewPoint(120.0, 0.0), inches(120.0), false, 0),
            PlanReference(skewPoint(0.0, 0.0), skewPoint(0.0, 96.0), inches(96.0), false, 0),
            PlanReference(skewPoint(0.0, 0.0), skewPoint(120.0, 96.0), inches(hypot(120.0, 96.0)), false, 0),
        )
        val drawing = PlanDrawing(
            name = "SkewedScan.pdf",
            sha256 = dummySha,
            calibration = PlanCalibrationLayer(mode = PlanScaleMode.AFFINE, references = refs),
        )
        val fit = drawing.calibration.fit(0)
        assertNotNull(fit)

        // Verify 8 held-out segments across all directions match exact unskewed lengths.
        val anglesDeg = listOf(0.0, 22.0, 45.0, 68.0, 90.0, 115.0, 135.0, 160.0)
        for (deg in anglesDeg) {
            val rad = Math.toRadians(deg)
            val trueLen = 72.0 // 6'-0"
            val p1 = skewPoint(30.0, 20.0)
            val p2 = skewPoint(30.0 + trueLen * cos(rad), 20.0 + trueLen * sin(rad))
            val measured = fit!!.distanceInches(p1, p2)
            assertEquals("Skewed angle $deg deg", trueLen, measured, 0.01)
        }

        // Verify skewed room area (10' x 8' = 120" x 96" = 11,520 sq in).
        val poly = listOf(
            skewPoint(0.0, 0.0),
            skewPoint(120.0, 0.0),
            skewPoint(120.0, 96.0),
            skewPoint(0.0, 96.0),
        )
        val area = fit!!.area(poly)
        assertNotNull(area)
        assertEquals(120.0 * 96.0, area!!.value.toDouble(), 1.0)
    }

    @Test
    fun distorted2DWarpRecoversSpatiallyVaryingPerspectiveScaleBetterThanUniform() {
        // Synthetic perspective-tilted photographed plan:
        // As realY increases (toward the far edge of the tilted photo), the page foreshortens.
        fun warpPoint(realX: Double, realY: Double): PlanPoint {
            val u = (realX - 120.0) / 120.0 // -1..1
            val v = (realY - 90.0) / 90.0   // -1..1
            val perspective = 1.0 / (1.0 + 0.14 * v + 0.05 * u)
            val px = 400.0 + (realX - 120.0) * 2.0 * perspective
            val py = 300.0 + (realY - 90.0) * 2.0 * perspective
            return PlanPoint(px, py)
        }

        val refs = listOf(
            PlanReference(warpPoint(0.0, 0.0), warpPoint(120.0, 0.0), inches(120.0), false, 0),
            PlanReference(warpPoint(120.0, 0.0), warpPoint(240.0, 0.0), inches(120.0), false, 0),
            PlanReference(warpPoint(0.0, 180.0), warpPoint(120.0, 180.0), inches(120.0), false, 0),
            PlanReference(warpPoint(120.0, 180.0), warpPoint(240.0, 180.0), inches(120.0), false, 0),
            PlanReference(warpPoint(0.0, 0.0), warpPoint(0.0, 90.0), inches(90.0), false, 0),
            PlanReference(warpPoint(0.0, 90.0), warpPoint(0.0, 180.0), inches(90.0), false, 0),
            PlanReference(warpPoint(240.0, 0.0), warpPoint(240.0, 90.0), inches(90.0), false, 0),
            PlanReference(warpPoint(240.0, 90.0), warpPoint(240.0, 180.0), inches(90.0), false, 0),
            PlanReference(warpPoint(0.0, 90.0), warpPoint(240.0, 90.0), inches(240.0), false, 0),
            PlanReference(warpPoint(120.0, 0.0), warpPoint(120.0, 180.0), inches(180.0), false, 0),
            PlanReference(warpPoint(0.0, 0.0), warpPoint(240.0, 180.0), inches(hypot(240.0, 180.0)), false, 0),
        )

        val uniformFit = PlanDrawing(name = "Warp.pdf", sha256 = dummySha, calibration = PlanCalibrationLayer(mode = PlanScaleMode.UNIFORM, references = refs)).calibration.fit(0)!!
        val distortedFit = PlanDrawing(name = "Warp.pdf", sha256 = dummySha, calibration = PlanCalibrationLayer(mode = PlanScaleMode.DISTORTED, references = refs)).calibration.fit(0)!!

        val heldOut = listOf(
            Triple(warpPoint(30.0, 20.0), warpPoint(150.0, 20.0), 120.0),
            Triple(warpPoint(30.0, 160.0), warpPoint(150.0, 160.0), 120.0),
            Triple(warpPoint(40.0, 30.0), warpPoint(40.0, 150.0), 120.0),
            Triple(warpPoint(200.0, 30.0), warpPoint(200.0, 150.0), 120.0),
            Triple(warpPoint(60.0, 40.0), warpPoint(180.0, 130.0), hypot(120.0, 90.0)),
        )

        var maxUniformPct = 0.0
        var maxDistortedPct = 0.0
        for ((a, b, expected) in heldOut) {
            val uErrPct = abs(uniformFit.distanceInches(a, b) - expected) / expected * 100.0
            val dErrPct = abs(distortedFit.distanceInches(a, b) - expected) / expected * 100.0
            if (uErrPct > maxUniformPct) maxUniformPct = uErrPct
            if (dErrPct > maxDistortedPct) maxDistortedPct = dErrPct
        }

        // Uniform has >8% perspective error; 2D Warp should be < 1.5% everywhere.
        assertTrue("Expected significant perspective error in uniform ($maxUniformPct%)", maxUniformPct > 8.0)
        assertTrue("Expected 2D Warp max error < 1.5%, got $maxDistortedPct%", maxDistortedPct < 1.5)

        // Verify warped room polygon area (100" x 80" = 8,000 sq in) in the foreshortened upper half.
        val upperRoom = listOf(
            warpPoint(60.0, 90.0),
            warpPoint(160.0, 90.0),
            warpPoint(160.0, 170.0),
            warpPoint(60.0, 170.0),
        )
        val warpedArea = distortedFit.area(upperRoom)!!.value.toDouble()
        val areaErrPct = abs(warpedArea - 8000.0) / 8000.0 * 100.0
        assertTrue("Expected 2D Warp area error < 2.0%, got $areaErrPct%", areaErrPct < 2.0)
    }
}
