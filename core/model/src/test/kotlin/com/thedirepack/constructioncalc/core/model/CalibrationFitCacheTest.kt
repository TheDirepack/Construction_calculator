package com.thedirepack.constructioncalc.core.model

import com.thedirepack.constructioncalc.core.measure.Dimension
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Calibration fits are solved once per distinct layer (or zone): editing a dimension produces a
 * different value and therefore a different cache key, so nothing can go stale, while a length
 * readout for every measurement on the page shares one solve instead of repeating it.
 */
class CalibrationFitCacheTest {
    @After fun clearBetweenTests() = CalibrationFitCache.clear()

    private fun ref(x1: Double, y1: Double, x2: Double, y2: Double, inches: Long, page: Int = 0) =
        PlanReference(PlanPoint(x1, y1), PlanPoint(x2, y2), StoredQuantity(inches.toString(), Dimension.LENGTH), page = page)

    private fun layer(references: List<PlanReference>, mode: PlanScaleMode = PlanScaleMode.UNIFORM) =
        PlanCalibrationLayer(references = references, mode = mode)

    @Test fun theSameLayerAndPageSolveOnce() {
        val layer = layer(listOf(ref(0.0, 0.0, 10.0, 0.0, 10), ref(0.0, 0.0, 0.0, 20.0, 20)), PlanScaleMode.AXES)
        val first = layer.fit(0)
        assertTrue("Two perpendicular references fit an X/Y scale", first != null)
        assertSame("The second ask is the memoized solve", first, layer.fit(0))
    }

    @Test fun theFourModeProbesShareOneSolvePerProbe() {
        val layer = layer(listOf(ref(0.0, 0.0, 10.0, 0.0, 10), ref(0.0, 0.0, 0.0, 20.0, 20)), PlanScaleMode.DISTORTED)
        val first = layer.fit(0)
        assertSame(first, layer.fit(0))
        // CalibrationDiagnostics probes each mode by copying the layer: each probe solves once, then
        // repeats are memoized.
        val probe = layer.copy(mode = PlanScaleMode.AFFINE)
        assertNotSame(first, probe.fit(0))
        assertSame(probe.fit(0), probe.fit(0))
    }

    @Test fun aChangedReferenceSolvesAgain() {
        val base = layer(listOf(ref(0.0, 0.0, 10.0, 0.0, 10), ref(0.0, 0.0, 0.0, 20.0, 20)), PlanScaleMode.AXES)
        val first = base.fit(0)
        val edited = layer(listOf(ref(0.0, 0.0, 10.0, 0.0, 11), ref(0.0, 0.0, 0.0, 20.0, 20)), PlanScaleMode.AXES)
        val second = edited.fit(0)
        assertNotSame("A different dimension is a different key", first, second)
        assertSame(second, edited.fit(0))
        assertSame("The old layer still answers", first, base.fit(0))
    }

    @Test fun pagesFitSeparately() {
        val layer = PlanCalibrationLayer(
            references = listOf(ref(0.0, 0.0, 10.0, 0.0, 10, page = 0), ref(0.0, 0.0, 0.0, 20.0, 20, page = 1)),
            pageModes = mapOf(1 to PlanScaleMode.AXES),
        )
        val page0 = layer.fit(0)
        val page1 = layer.fit(1)
        assertSame(page0, layer.fit(0))
        assertSame(page1, layer.fit(1))
        assertNotSame("Page 0 and page 1 are separate fits", page0, page1)
    }

    @Test fun zonesFitOnceEach() {
        val zone = PlanZone(
            id = "z", name = "Detail", page = 0,
            first = PlanPoint(200.0, 200.0), second = PlanPoint(300.0, 300.0),
            references = listOf(ref(200.0, 200.0, 300.0, 200.0, 10)),
        )
        val first = zone.fit()
        assertTrue(first != null)
        assertSame(first, zone.fit())
        val edited = zone.copy(references = listOf(ref(200.0, 200.0, 300.0, 200.0, 12)))
        assertNotSame(first, edited.fit())
    }

    @Test fun unfittableCalibrationsAnswerNullEveryTime() {
        val empty = PlanCalibrationLayer()
        assertNull(empty.fit(0))
        assertNull(empty.fit(0))
        val zone = PlanZone(id = "z", name = "D", page = 0, first = PlanPoint(0.0, 0.0), second = PlanPoint(10.0, 10.0))
        assertNull(zone.fit())
        assertNull(zone.fit())
    }

    @Test fun theCacheStaysBoundedAndClearReleasesIt() {
        // Walk through many edited layers: only the most recent are kept, and each still answers.
        var current = PlanCalibrationLayer(preset = StoredQuantity("1", Dimension.LENGTH))
        val fits = mutableListOf<PlanCalibration?>()
        repeat(CalibrationFitCacheTestEntries) { index ->
            current = current.copy(references = current.references + ref(index * 10.0, 0.0, index * 10.0 + 10.0, 0.0, 10))
            fits += current.fit(0)
        }
        fits.forEach { assertTrue("A long editing walk never loses a fit", it != null) }

        CalibrationFitCache.clear()
        assertNotSame("A cleared cache re-solves", fits.last(), current.fit(0))
    }

    private companion object {
        /** Comfortably past the cache's bound, so entries are evicted while the test runs. */
        const val CalibrationFitCacheTestEntries = 48
    }
}