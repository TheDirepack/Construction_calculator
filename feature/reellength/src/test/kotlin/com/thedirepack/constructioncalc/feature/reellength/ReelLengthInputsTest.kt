package com.thedirepack.constructioncalc.feature.reellength

import com.thedirepack.constructioncalc.core.data.AppSettings
import com.thedirepack.constructioncalc.core.measure.UnitSystem
import com.thedirepack.constructioncalc.core.model.ToolInputs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReelLengthInputsTest {
    private val inputs = ReelLengthInputs(wireSize = "12 AWG", resistanceOhms = "1.628253")

    @Test fun estimatesLengthFromTheMeasuredResistanceOfOneCopperConductor() {
        // 12 AWG stranded copper at 20 °C is 1.628253 Ω per 1000 ft.
        val result = requireNotNull(reelLengthOutput(inputs, AppSettings()).result)
        assertEquals(12000.0, result.rational!!.toDouble(), 1e-6)
        assertTrue(result.text.endsWith(" ft"))

        val shorter = requireNotNull(reelLengthOutput(inputs.copy(resistanceOhms = "0,8141265"), AppSettings()).result)
        assertEquals(6000.0, shorter.rational!!.toDouble(), 1e-6)

        val thicker = requireNotNull(reelLengthOutput(inputs.copy(wireSize = "10 AWG"), AppSettings()).result)
        assertTrue(thicker.rational!! > result.rational!!)
    }

    @Test fun displaysMetersAndKeepsTheTypedLength() {
        val metric = AppSettings(unitSystem = UnitSystem.METRIC)
        val result = requireNotNull(reelLengthOutput(inputs, metric).result)
        assertEquals("304.8 m", result.text)
        assertEquals(12000.0, result.rational!!.toDouble(), 1e-6)
    }

    @Test fun waitsForBothInputsAndRejectsInvalidResistance() {
        val settings = AppSettings()
        assertNull(reelLengthOutput(inputs.copy(wireSize = null), settings).result)
        assertNull(reelLengthOutput(inputs.copy(resistanceOhms = ""), settings).error)
        for (invalid in listOf("0", "-1", "1.2.3", "9".repeat(308))) {
            val output = reelLengthOutput(inputs.copy(resistanceOhms = invalid), settings)
            assertNull(output.result)
            assertNotNull(output.error)
        }
    }

    @Test fun savedEstimateReopensWithItsWireSizeAndReading() {
        val encoded = ToolInputs.encode(inputs)
        assertTrue("resistanceOhms" in encoded)
        val reopened = requireNotNull(ToolInputs.decode<ReelLengthInputs>(encoded))
        assertEquals(inputs, reopened)
        assertEquals(reelLengthOutput(inputs, AppSettings()), reelLengthOutput(reopened, AppSettings()))
    }
}
