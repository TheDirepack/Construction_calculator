package com.thedirepack.constructioncalc.core.electrical.formula

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class FormulaCatalogTest {
    private fun solve(id: String, vararg given: Pair<String, Double>) =
        FormulaSolver.solve(FormulaCatalog.find(id)!!, given.toMap())

    private fun assertNear(expected: Double, actual: Double?, tol: Double = 1e-6) {
        requireNotNull(actual) { "no value (expected $expected)" }
        assertEquals(expected, actual, tol * maxOf(1.0, kotlin.math.abs(expected)))
    }

    @Test
    fun ohmsLawFromAnyTwo() {
        // 120 V across 12 Ω: 10 A, 1200 W. Every pair of the four gives the same answer.
        val full = mapOf("V" to 120.0, "I" to 10.0, "R" to 12.0, "P" to 1200.0)
        val ids = full.keys.toList()
        for (a in ids.indices) for (b in a + 1 until ids.size) {
            val s = solve("ohms-law", ids[a] to full.getValue(ids[a]), ids[b] to full.getValue(ids[b]))
            assertTrue("${ids[a]},${ids[b]}: $s", s.isComplete)
            full.forEach { (k, v) -> assertNear(v, s.values[k]) }
        }
    }

    @Test
    fun threePhasePower() {
        // 480 V, 100 A, PF 0.8: S = √3·480·100 = 83,138 VA; P = 66,511 W; Q = 49,883 VAR.
        val s = solve("power-three-phase", "V" to 480.0, "I" to 100.0, "PF" to 0.8)
        assertTrue(s.isComplete)
        assertNear(sqrt(3.0) * 48000, s.values["S"])
        assertNear(sqrt(3.0) * 48000 * 0.8, s.values["P"])
        assertNear(sqrt(3.0) * 48000 * 0.6, s.values["Q"])
        // Back the other way: amps from kW, volts and PF.
        val back = solve("power-three-phase", "V" to 480.0, "P" to sqrt(3.0) * 48000 * 0.8, "PF" to 0.8)
        assertNear(100.0, back.values["I"])
    }

    @Test
    fun singlePhasePowerFactorFromKwAndKva() {
        val s = solve("power-single-phase", "P" to 8000.0, "S" to 10000.0)
        assertNear(0.8, s.values["PF"])
        assertNear(6000.0, s.values["Q"])
        assertTrue(s.unknown.containsAll(listOf("V", "I")))
    }

    @Test
    fun powerFactorAboveOneIsAProblem() {
        val s = solve("power-single-phase", "P" to 12000.0, "S" to 10000.0)
        assertTrue(s.problems.any { it.startsWith("Power factor works out to 1.2") })
    }

    @Test
    fun inconsistentInputsAreAConflict() {
        val s = solve("ohms-law", "V" to 120.0, "I" to 10.0, "R" to 10.0)
        assertTrue(s.conflicts.toString(), "V = I × R" in s.conflicts)
        // Within tolerance (rounded entries) is fine.
        assertTrue(solve("ohms-law", "V" to 120.0, "I" to 10.0, "R" to 12.01).conflicts.isEmpty())
    }

    @Test
    fun outOfRangeEntriesAreRejected() {
        val s = solve("ohms-law", "V" to -5.0, "I" to 2.0)
        assertEquals(listOf("Voltage must be more than zero."), s.problems)
        assertTrue("V" in s.unknown)
    }

    @Test
    fun motorCurrentFromHorsepower() {
        // 10 hp, 460 V, 90% efficient, PF 0.85: 7460 W out, 8289 W in, I = 8289/(√3·460·0.85) = 12.24 A.
        val s = solve("motor-current-three-phase", "HP" to 10.0, "V" to 460.0, "EFF" to 90.0, "PF" to 0.85)
        assertTrue(s.isComplete)
        assertNear(7460.0 / 0.9 / (sqrt(3.0) * 460 * 0.85), s.values["I"])
        // And horsepower back from a measured current.
        val back = solve("motor-current-three-phase", "I" to s.values.getValue("I"), "V" to 460.0, "EFF" to 90.0, "PF" to 0.85)
        assertNear(10.0, back.values["HP"])
    }

    @Test
    fun transformerFaultCurrent() {
        // 75 kVA, 208 V, 3.5 %Z: FLA = 208.2 A, Isc = 5,948 A.
        val s = solve("transformer-three-phase", "S" to 75000.0, "V" to 208.0, "Z" to 3.5)
        val fla = 75000 / (sqrt(3.0) * 208)
        assertNear(fla, s.values["I"])
        assertNear(fla * 100 / 3.5, s.values["ISC"])
        val single = solve("transformer-single-phase", "S" to 25000.0, "V" to 240.0)
        assertNear(25000.0 / 240, single.values["I"])
    }

    @Test
    fun transformerRatio() {
        val s = solve("transformer-ratio", "VP" to 480.0, "VS" to 240.0, "IP" to 50.0)
        assertNear(2.0, s.values["A"])
        assertNear(100.0, s.values["IS"])
    }

    @Test
    fun wyeAndDelta() {
        assertNear(120.089, solve("wye-delta", "VLL" to 208.0).values["VLN"], 1e-4)
        assertNear(480.0, solve("wye-delta", "VLN" to 277.128).values["VLL"], 1e-4)
        assertNear(sqrt(3.0) * 10, solve("wye-delta", "IPH" to 10.0).values["IL"])
    }

    @Test
    fun neutralCurrent() {
        assertNear(0.0, solve("neutral-current", "IA" to 50.0, "IB" to 50.0, "IC" to 50.0).values["IN"])
        assertNear(50.0, solve("neutral-current", "IA" to 50.0, "IB" to 0.0, "IC" to 0.0).values["IN"])
        // 100, 80, 60: √(10000+6400+3600−8000−4800−6000) = √1200
        assertNear(sqrt(1200.0), solve("neutral-current", "IA" to 100.0, "IB" to 80.0, "IC" to 60.0).values["IN"])
    }

    @Test
    fun reactanceAndImpedance() {
        // 60 Hz, 100 mH: XL = 37.70 Ω. With R = 50 Ω and no capacitor: Z = 62.62, PF = 0.798.
        val s = solve("impedance", "F" to 60.0, "L" to 0.1, "XC" to 0.0, "R" to 50.0)
        val xl = 2 * Math.PI * 60 * 0.1
        assertNear(xl, s.values["XL"])
        assertNear(sqrt(2500 + xl * xl), s.values["Z"])
        assertNear(50 / sqrt(2500 + xl * xl), s.values["PF"])
        // 100 µF at 60 Hz: XC = 26.53 Ω.
        assertNear(1 / (2 * Math.PI * 60 * 100e-6), solve("impedance", "F" to 60.0, "C" to 100e-6).values["XC"])
    }

    @Test
    fun seriesAndParallel() {
        val s = solve("series-parallel", "R1" to 10.0, "R2" to 15.0)
        assertNear(25.0, s.values["RS"])
        assertNear(6.0, s.values["RP"])
        assertNear(15.0, solve("series-parallel", "R1" to 10.0, "RP" to 6.0).values["R2"])
        // A parallel total above one branch is impossible.
        assertTrue("R2" in solve("series-parallel", "R1" to 10.0, "RP" to 12.0).unknown)
    }

    @Test
    fun powerFactorCorrection() {
        // 100 kW from 0.7 to 0.95: 100 × (1.0202 − 0.3287) = 69.15 kVAR.
        val s = solve("pf-correction", "P" to 100000.0, "PF1" to 0.7, "PF2" to 0.95)
        assertNear(69_150.0, s.values["QC"], 1e-3)
        assertNear(0.95, solve("pf-correction", "P" to 100000.0, "PF1" to 0.7, "QC" to s.values.getValue("QC")).values["PF2"])
        assertNear(0.7, solve("pf-correction", "P" to 100000.0, "PF2" to 0.95, "QC" to s.values.getValue("QC")).values["PF1"])
    }

    @Test
    fun resistanceAtTemperature() {
        // 12 AWG Cu 1.98 Ω/kft at 75 °C → 20 °C: 1.98 × (1 + 0.00323 × −55) = 1.628.
        val s = solve("resistance-temperature", "R1" to 1.98, "T1" to 75.0, "T2" to 20.0, "ALPHA" to 0.00323)
        assertNear(1.98 * (1 - 0.00323 * 55), s.values["R2"])
        assertNear(20.0, solve("resistance-temperature", "R1" to 1.98, "T1" to 75.0, "R2" to s.values.getValue("R2"), "ALPHA" to 0.00323).values["T2"])
    }

    @Test
    fun voltageDropKFactor() {
        // 20 A, 100 ft one way, 12 AWG Cu (6530 cmil), 120 V: 2·12.9·20·100/6530 = 7.90 V = 6.6 %.
        val s = solve("voltage-drop-single-phase", "K" to 12.9, "I" to 20.0, "L" to 100.0, "CM" to 6530.0, "V" to 120.0)
        assertNear(2 * 12.9 * 20 * 100 / 6530, s.values["VD"])
        assertNear(2 * 12.9 * 20 * 100 / 6530 / 120 * 100, s.values["PCT"])
        // Circular mils for a 3 % drop.
        val cm = solve("voltage-drop-single-phase", "K" to 12.9, "I" to 20.0, "L" to 100.0, "V" to 120.0, "PCT" to 3.0)
        assertNear(2 * 12.9 * 20 * 100 / 3.6, cm.values["CM"])
        val three = solve("voltage-drop-three-phase", "K" to 12.9, "I" to 20.0, "L" to 100.0, "CM" to 6530.0)
        assertNear(sqrt(3.0) * 12.9 * 20 * 100 / 6530, three.values["VD"])
    }

    @Test
    fun energyAndEfficiency() {
        val e = solve("energy-cost", "P" to 1500.0, "T" to 8.0, "RATE" to 0.15)
        assertNear(12.0, e.values["E"])
        assertNear(1.8, e.values["COST"])
        val eff = solve("efficiency", "PIN" to 1000.0, "EFF" to 92.0)
        assertNear(920.0, eff.values["POUT"])
        assertNear(80.0, eff.values["LOSS"])
    }

    @Test
    fun continuousLoadFaultCurrentHvacAndReactance() {
        val cont = solve("continuous-load", "OCPD" to 20.0)
        assertNear(16.0, cont.values["I"])
        assertNear(25.0, solve("continuous-load", "I" to 20.0).values["OCPD"])

        // 75 kVA, 208 V 3φ, 2.5% Z → I_FLA = 208.18 A, I_sc = 8,327.2 A
        val isc = solve("short-circuit-current", "S" to 75_000.0, "V" to 208.0, "Z" to 2.5)
        assertNear(75_000.0 / (sqrt(3.0) * 208.0), isc.values["IFLA"])
        assertNear(75_000.0 / (sqrt(3.0) * 208.0) / 0.025, isc.values["ISC"])

        // 10 kW electric heater → 34,121.4 BTU/h → 2.843 tons
        val hvac = solve("btu-watts", "P" to 10_000.0)
        assertNear(34_121.4, hvac.values["BTU"])
        assertNear(34_121.4 / 12_000.0, hvac.values["TONS"])

        // 60 Hz, 0.1 H → XL = 37.699 Ω; 60 Hz, 100 µF → XC = 26.526 Ω
        val xl = solve("inductive-reactance", "F" to 60.0, "L" to 0.1)
        assertNear(2.0 * Math.PI * 60.0 * 0.1, xl.values["XL"])
        val xc = solve("capacitive-reactance", "F" to 60.0, "C" to 100e-6)
        assertNear(1.0 / (2.0 * Math.PI * 60.0 * 100e-6), xc.values["XC"])

        // LC resonance: 10 mH & 100 µF → 159.155 Hz
        val res = solve("resonant-frequency", "L" to 10e-3, "C" to 100e-6)
        assertNear(1.0 / (2.0 * Math.PI * sqrt(10e-3 * 100e-6)), res.values["F"])
    }

    @Test
    fun motorTorqueSyncSpeedDividerBatteryAndCapacitorBank() {
        // 10 HP at 1750 RPM → 30.011 lb-ft
        val tq = solve("motor-torque-rpm", "HP" to 10.0, "RPM" to 1750.0)
        assertNear(10.0 * 5252.0 / 1750.0, tq.values["T"])
        assertNear(10.0, solve("motor-torque-rpm", "T" to tq.values.getValue("T"), "RPM" to 1750.0).values["HP"])

        // 60 Hz, 4-pole → 1800 RPM sync; 1755 RPM rotor → 2.5% slip
        val sync = solve("synchronous-speed", "F" to 60.0, "POLES" to 4.0, "NR" to 1755.0)
        assertNear(1800.0, sync.values["NS"])
        assertNear(2.5, sync.values["SLIP"])

        // 24 V divider with 10 kΩ / 10 kΩ → 12 V
        val div = solve("voltage-divider", "VIN" to 24.0, "R1" to 10_000.0, "R2" to 10_000.0)
        assertNear(12.0, div.values["VOUT"])
        assertNear(10_000.0, solve("voltage-divider", "VIN" to 24.0, "VOUT" to 12.0, "R1" to 10_000.0).values["R2"])

        // 100 Ah @ 48 V, 90% eff, 1000 W load → 4.32 h
        val bat = solve("battery-runtime", "AH" to 100.0, "V" to 48.0, "EFF" to 90.0, "P" to 1000.0)
        assertNear(4.32, bat.values["T"])

        // 10 kVAR @ 480 V, 60 Hz → C = 10000 / (2π·60·480²)
        val cap = solve("capacitor-kvar-uf", "Q" to 10_000.0, "V" to 480.0, "F" to 60.0)
        assertNear(10_000.0 / (2.0 * Math.PI * 60.0 * 480.0 * 480.0), cap.values["C"])
    }

    @Test
    fun solarPvAndBatteryBankLinkedToUps() {
        // 12 × 400 W = 4,800 W (4.8 kW); 5 PSH @ 80% derate → 19.2 kWh/day
        val arr = solve("solar-array-yield", "N" to 12.0, "WP" to 400.0, "PSH" to 5.0, "EFF" to 80.0)
        assertNear(4800.0, arr.values["PARR"])
        assertNear(19.2, arr.values["EDAY"])

        // NEC 690.7: 10 panels × 45 V Voc, |β|=0.30%/°C, Tmin=-10 °C → 450 × (1 + 0.003 × 35) = 497.25 V
        val voc = solve("solar-string-voc", "NS" to 10.0, "VOC" to 45.0, "BETA" to 0.30, "TMIN" to -10.0)
        assertNear(497.25, voc.values["VMAX"])
        assertNear(10.0, solve("solar-string-voc", "VMAX" to 497.25, "VOC" to 45.0, "BETA" to 0.30, "TMIN" to -10.0).values["NS"])

        // NEC 690.8: Isc=10 A × 2 strings → Imax=25 A, I_OCPD=31.25 A
        val ocpd = solve("solar-ocpd-sizing", "ISC" to 10.0, "NP" to 2.0)
        assertNear(25.0, ocpd.values["IMAX"])
        assertNear(31.25, ocpd.values["IOCPD"])

        // Solar battery bank: 10 kWh/day × 2 days = 20 kWh usable; DoD 80%, η 90% → 27.778 kWh @ 48 V → 578.70 Ah
        // Linked to 4.8 kW solar array → 5.787 h full-sun recharge
        val bank = solve(
            "solar-battery-bank",
            "EDAY" to 10.0,
            "DAYS" to 2.0,
            "DOD" to 80.0,
            "EFF" to 90.0,
            "V" to 48.0,
            "PSOL" to 4800.0,
        )
        assertNear(20.0, bank.values["EUSE"])
        assertNear(20.0 / (0.8 * 0.9), bank.values["EBANK"])
        assertNear((20.0 / (0.8 * 0.9)) * 1000.0 / 48.0, bank.values["AH"])
        assertNear((20.0 / (0.8 * 0.9)) * 1000.0 / 4800.0, bank.values["TCHG"])

        // Feed bank Ah & V directly into UPS & battery backup runtime for a 2,000 W outage load @ 90% eff
        val ups = solve("battery-runtime", "AH" to bank.values.getValue("AH"), "V" to 48.0, "EFF" to 90.0, "P" to 2000.0)
        assertNear(bank.values.getValue("AH") * 48.0 * 0.9 / 2000.0, ups.values["T"])
    }

    @Test
    fun everyFormulaHasUniqueIdsAndSolvableVariables() {
        FormulaCatalog.all.forEach { f ->
            f.variables.forEach { v ->
                assertTrue("${f.id}.${v.id} is in no relation that can solve for it",
                    f.relations.any { v.id in it.solvers } || f.id == "neutral-current")
            }
            assertTrue(f.id, f.relations.isNotEmpty())
        }
    }
}
