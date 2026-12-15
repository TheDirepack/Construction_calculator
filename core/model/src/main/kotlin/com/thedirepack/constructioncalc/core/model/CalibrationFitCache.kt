package com.thedirepack.constructioncalc.core.model

/**
 * Memoizes calibration fits so a length readout, a live drag label or a status chip never re-solves
 * Levenberg-Marquardt for a calibration that has not changed. Layers and zones are immutable, so a
 * structural key is exact: editing a reference produces a different value and therefore a different
 * key, and nothing can go stale. Entries are computed outside the lock (a long distance fit must not
 * block another thread's read) and re-checked on insert, so a race only duplicates work.
 *
 * Bounded, because dragging a calibration endpoint walks through many intermediate layers.
 */
internal object CalibrationFitCache {
    private const val MAX_ENTRIES = 24

    private val documentFits = object : LinkedHashMap<Pair<PlanCalibrationLayer, Int>, PlanCalibration?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<PlanCalibrationLayer, Int>, PlanCalibration?>): Boolean =
            size > MAX_ENTRIES
    }

    private val zoneFits = object : LinkedHashMap<PlanZone, PlanCalibration?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PlanZone, PlanCalibration?>): Boolean =
            size > MAX_ENTRIES
    }

    /** [PlanCalibrationLayer.fit] for [page], computed once per distinct layer and page. */
    fun documentFit(calibration: PlanCalibrationLayer, page: Int): PlanCalibration? {
        val key = calibration to page
        synchronized(documentFits) {
            if (documentFits.containsKey(key)) return documentFits[key]
        }
        val fit = calibration.fitUncached(page)
        synchronized(documentFits) {
            documentFits[key] = fit
        }
        return fit
    }

    /** [PlanZone.fit], computed once per distinct zone. */
    fun zoneFit(zone: PlanZone): PlanCalibration? {
        synchronized(zoneFits) {
            if (zoneFits.containsKey(zone)) return zoneFits[zone]
        }
        val fit = zone.fitUncached()
        synchronized(zoneFits) {
            zoneFits[zone] = fit
        }
        return fit
    }

    /** Drops every memoized fit; used after memory pressure, where a stale device-wide field is cheap to rebuild. */
    fun clear() {
        synchronized(documentFits) { documentFits.clear() }
        synchronized(zoneFits) { zoneFits.clear() }
    }
}