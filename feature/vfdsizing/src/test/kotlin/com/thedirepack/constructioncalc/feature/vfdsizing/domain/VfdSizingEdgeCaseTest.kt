package com.thedirepack.constructioncalc.feature.vfdsizing.domain

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VfdSizingEdgeCaseTest {
    private val base = VfdRequest(hp = 10.0, volts = 460)

    @Test fun rejectsInfiniteCurrentOverrides() {
        assertTrue(VfdSizing.problems(base.copy(nameplateFla = Double.POSITIVE_INFINITY)).isNotEmpty())
        assertTrue(VfdSizing.problems(base.copy(driveInputAmps = Double.POSITIVE_INFINITY)).isNotEmpty())
        assertNull(VfdSizing.calculate(base.copy(nameplateFla = Double.POSITIVE_INFINITY)))
    }

    @Test fun finiteExtremeInputsThatOverflowDerivedValuesAreRejected() {
        val hugeInput = base.copy(driveInputAmps = Double.MAX_VALUE)
        assertTrue(VfdSizing.problems(hugeInput).any { "too large" in it })
        assertNull(VfdSizing.calculate(hugeInput))
        val hugeFla = base.copy(nameplateFla = Double.MAX_VALUE)
        assertTrue(VfdSizing.problems(hugeFla).any { "too large" in it })
        assertNull(VfdSizing.calculate(hugeFla))
    }

    @Test fun rejectsCurrentCalculationsThatOverflowDouble() {
        assertNull(VfdSizing.calculate(base.copy(nameplateFla = Double.MAX_VALUE)))
        assertNull(VfdSizing.calculate(base.copy(driveInputAmps = Double.MAX_VALUE)))
    }
}
