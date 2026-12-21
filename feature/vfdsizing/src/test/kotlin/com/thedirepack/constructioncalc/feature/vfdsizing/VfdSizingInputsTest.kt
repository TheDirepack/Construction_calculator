package com.thedirepack.constructioncalc.feature.vfdsizing

import com.thedirepack.constructioncalc.core.electrical.AcPhases
import com.thedirepack.constructioncalc.core.electrical.ConductorMaterial
import com.thedirepack.constructioncalc.core.model.ToolInputs
import com.thedirepack.constructioncalc.core.model.ValueKind
import com.thedirepack.constructioncalc.core.ui.components.NoticeLevel
import com.thedirepack.constructioncalc.feature.vfdsizing.domain.LoadType
import com.thedirepack.constructioncalc.feature.vfdsizing.domain.RatingUnit
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.thedirepack.constructioncalc.core.measure.UnitSystem
import com.thedirepack.constructioncalc.core.data.AppSettings

class VfdSizingInputsTest {
    @Test fun savedInputsRoundTripAndDefaultsDecode() {
        val custom = VfdSizingInputs(
            unit = RatingUnit.KW, hp = 7.5, kw = "5.5", volts = 230, supplyPhase = AcPhases.SINGLE,
            nameplateFla = "18.4", driveInputAmps = "22", loadType = LoadType.CONSTANT_TORQUE,
            material = "ALUMINUM", termination = 60,
        )
        assertEquals(custom, ToolInputs.decode<VfdSizingInputs>(ToolInputs.encode(custom)))
        assertEquals(VfdSizingInputs(), ToolInputs.decode<VfdSizingInputs>(JsonObject(emptyMap())))
        assertEquals(ConductorMaterial.ALUMINUM, custom.conductorMaterial)
    }

    @Test fun kilowattEntryConvertsAndNeedsAValue() {
        assertTrue(VfdSizingInputs(unit = RatingUnit.KW).parse().missing.isNotEmpty())
        val parsed = VfdSizingInputs(unit = RatingUnit.KW, kw = "7,5", volts = 460).parse()
        assertEquals(10.0, parsed.request!!.hp, 0.0)
        assertEquals(10.0, parsed.convertedHp!!, 0.0)
    }

    @Test fun badNumbersAreProblems() {
        assertTrue(VfdSizingInputs(nameplateFla = "abc").parse().problems.isNotEmpty())
        assertNull(VfdSizingInputs(unit = RatingUnit.KW, kw = "-3").parse().request)
    }

    @Test fun blankDriveInputHintIdentifiesTheEstimateAndConductorFactor() {
        val singlePhase = driveInputCurrentHint(AcPhases.SINGLE)
        val threePhase = driveInputCurrentHint(AcPhases.THREE)
        assertTrue(singlePhase.contains("2 × table motor FLC"))
        assertFalse(threePhase.contains("2 ×"))
        for (hint in listOf(singlePhase, threePhase)) {
            assertTrue(hint.contains("drive nameplate"))
            assertTrue(hint.contains("125 % of that estimate for conductor ampacity"))
        }
    }

    @Test fun outputPublishesTypedResults() {
        val out = vfdSizingOutput(VfdSizingInputs(hp = 10.0, volts = 460, nameplateFla = "13"))
        val byKey = out.results.associateBy { it.key }
        assertEquals(ValueKind.CURRENT, byKey.getValue("min_drive_output").kind)
        assertEquals("13 A", byKey.getValue("min_drive_output").text)
        assertEquals(ValueKind.CURRENT, byKey.getValue("table_flc").kind)
        assertEquals("14 A", byKey.getValue("table_flc").text)
        assertEquals(ValueKind.TEXT, byKey.getValue("input_conductor").kind)
        assertEquals("14 AWG Cu", byKey.getValue("input_conductor").text)
        assertEquals("35 A", byKey.getValue("breaker_max").text)
        assertEquals("25 A", byKey.getValue("fuse_max").text)
        assertEquals(ValueKind.PERCENT, byKey.getValue("nameplate_pct_of_table").kind)
        assertNull(byKey["single_phase_derate"])
        assertTrue(out.results.all { it.kind == ValueKind.TEXT || it.exact != null })
        assertTrue(out.summary.contains("10 HP"))
        assertTrue(out.notices.any { it.text.contains("approximation") })
    }

    @Test fun singlePhaseAddsGuidanceWithAWarning() {
        val out = vfdSizingOutput(VfdSizingInputs(hp = 3.0, volts = 230, supplyPhase = AcPhases.SINGLE))
        val byKey = out.results.associateBy { it.key }
        assertNotNull(byKey["single_phase_drive_guidance"])
        assertEquals(ValueKind.PERCENT, byKey.getValue("single_phase_derate").kind)
        assertTrue(out.notices.any { it.level == NoticeLevel.WARNING && it.text.contains("not a code requirement") })
    }

    @Test fun singlePhaseEstimateNoticeMatchesTheDoubledInputCurrent() {
        val out = vfdSizingOutput(VfdSizingInputs(hp = 10.0, volts = 460, supplyPhase = AcPhases.SINGLE))
        val byKey = out.results.associateBy { it.key }
        assertEquals("28 A", byKey.getValue("input_current_basis").text)
        assertEquals("35 A", byKey.getValue("input_ampacity_required").text)
        assertTrue(out.notices.any { it.text.contains("approximation of 2 × the motor's table FLC") })
        assertFalse(out.notices.any { it.text.contains("of the motor's table FLC is used") })
    }

    @Test fun extremeButFiniteInputsShowAnErrorInsteadOfAnUnencodableResult() {
        // 1.6e308 is finite, but 125 % of it is not.
        val out = vfdSizingOutput(VfdSizingInputs(hp = 10.0, volts = 460, driveInputAmps = "16" + "0".repeat(307)))
        assertTrue(out.results.isEmpty())
        assertEquals("", out.summary)
        assertTrue(out.notices.any { it.level == NoticeLevel.ERROR && "too large" in it.text })
    }

    @Test fun incompleteFormHasNoResults() {
        val out = vfdSizingOutput(VfdSizingInputs(unit = RatingUnit.KW))
        assertTrue(out.results.isEmpty())
        assertEquals("", out.summary)
    }

    @Test fun temperaturesFollowTheSystem() {
        val inputs = VfdSizingInputs(hp = 10.0, volts = 460, nameplateFla = "13")
        val imperial = vfdSizingOutput(inputs, AppSettings())
        val si = vfdSizingOutput(inputs, AppSettings(unitSystem = UnitSystem.METRIC))
        assertTrue(imperial.notices.any { it.text.contains("86 °F ambient") })
        assertTrue(imperial.notices.any { it.text.contains("rise of 72 °F") })
        assertTrue(si.notices.any { it.text.contains("30 °C ambient") })
        assertTrue(si.notices.any { it.text.contains("rise of 40 °C") })
        assertEquals(imperial.results.map { it.exact }, si.results.map { it.exact })
        assertEquals("212 °F", tempLabel(100, AppSettings()))
        assertEquals("40 °C", riseLabel(40, AppSettings(unitSystem = UnitSystem.METRIC)))
        assertEquals("72 °F", riseLabel(40, AppSettings()))
    }

    @Test fun constantTorqueOutputShowsHeavyDutyOverloadAndNormalDutyEquivalent() {
        val vt = vfdSizingOutput(VfdSizingInputs(hp = 10.0, volts = 460, nameplateFla = "13", loadType = LoadType.VARIABLE_TORQUE))
        val ct = vfdSizingOutput(VfdSizingInputs(hp = 10.0, volts = 460, nameplateFla = "13", loadType = LoadType.CONSTANT_TORQUE))
        val vtKeys = vt.results.associateBy { it.key }
        val ctKeys = ct.results.associateBy { it.key }
        assertEquals("14.3 A", vtKeys.getValue("drive_overload_output").text)
        assertEquals("19.5 A", ctKeys.getValue("drive_overload_output").text)
        assertNull(vtKeys["normal_duty_equivalent"])
        assertEquals("17.7 A", ctKeys.getValue("normal_duty_equivalent").text)
        assertTrue(ct.notices.any { it.text.contains("heavy-duty") && it.text.contains("150 %") && it.text.contains("not NEC") })
        assertTrue(vt.notices.any { it.text.contains("normal-duty") && it.text.contains("110 %") })
        assertTrue(ct.summary.contains("heavy duty"))
    }
}
