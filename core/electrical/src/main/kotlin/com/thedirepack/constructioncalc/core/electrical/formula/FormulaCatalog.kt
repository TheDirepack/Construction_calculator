package com.thedirepack.constructioncalc.core.electrical.formula

import com.thedirepack.constructioncalc.core.electrical.code.Code
import com.thedirepack.constructioncalc.core.electrical.code.CodeRule
import com.thedirepack.constructioncalc.core.electrical.formula.FormulaQuantity.*
import com.thedirepack.constructioncalc.core.measure.Decimals
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Every formula in the Electrical Formulas tool and on the Reference formula sheet (one list, so the
 * sheet and the calculator never disagree). Relations are written in base units: V, A, W, VA, VAR,
 * Ω, H, F, Hz, hours, kWh.
 *
 * To add a formula: give it a new stable [Formula.id], list its variables and relations (a solver
 * for each variable that can be isolated), and add a test in FormulaCatalogTest that solves it
 * every way round.
 */
object FormulaCatalog {
    private val SQRT3 = sqrt(3.0)
    private const val WATTS_PER_HP = 746.0

    // ---- Units and variable shorthands -------------------------------------------------------
    private val volts = listOf(FormulaUnit("V"), FormulaUnit("kV", 1e3))
    private val amps = listOf(FormulaUnit("A"), FormulaUnit("mA", 1e-3), FormulaUnit("kA", 1e3))
    private val watts = listOf(FormulaUnit("W"), FormulaUnit("kW", 1e3), FormulaUnit("MW", 1e6))
    private val voltAmps = listOf(FormulaUnit("VA"), FormulaUnit("kVA", 1e3), FormulaUnit("MVA", 1e6))
    private val vars = listOf(FormulaUnit("VAR"), FormulaUnit("kVAR", 1e3))
    private val ohms = listOf(FormulaUnit("Ω"), FormulaUnit("mΩ", 1e-3), FormulaUnit("kΩ", 1e3), FormulaUnit("MΩ", 1e6))

    private fun v(id: String = "V", symbol: String = id, name: String = "Voltage", hint: String? = null) =
        Variable(id, symbol, name, VOLTAGE, volts, hint = hint)

    private fun i(id: String = "I", symbol: String = id, name: String = "Current", zeroOk: Boolean = false) =
        Variable(id, symbol, name, CURRENT, amps, minExclusive = !zeroOk)

    private fun p(id: String = "P", name: String = "Real power", unit: Int = 0) = Variable(id, id, name, POWER, watts, defaultUnit = unit)
    private fun s(unit: Int = 0) = Variable("S", "S", "Apparent power", APPARENT_POWER, voltAmps, defaultUnit = unit)
    private fun q(unit: Int = 0) = Variable("Q", "Q", "Reactive power", REACTIVE_POWER, vars, defaultUnit = unit, minExclusive = false)
    private fun r(id: String = "R", symbol: String = id, name: String = "Resistance", zeroOk: Boolean = false) =
        Variable(id, symbol, name, RESISTANCE, ohms, minExclusive = !zeroOk)

    private fun pf(id: String = "PF", name: String = "Power factor") =
        Variable(id, id, name, RATIO, listOf(FormulaUnit("")), max = 1.0, hint = "0 to 1, e.g. 0.85")

    private fun percent(id: String, symbol: String, name: String, hint: String? = null) =
        Variable(id, symbol, name, PERCENT, listOf(FormulaUnit("%")), max = 100.0, hint = hint)

    private fun hp() = Variable("HP", "HP", "Motor output", HORSEPOWER, listOf(FormulaUnit("hp")))

    // ---- Shared relations --------------------------------------------------------------------
    private fun realPower() = relation("P = S × PF", "P", "S", "PF") {
        solve("P") { it["S"] * it["PF"] }
        solve("S") { it["P"] / it["PF"] }
        solve("PF") { it["P"] / it["S"] }
    }

    private fun powerTriangle() = relation("S² = P² + Q²", "S", "P", "Q") {
        solve("S") { sqrt(it["P"] * it["P"] + it["Q"] * it["Q"]) }
        solve("P") { (it["S"] * it["S"] - it["Q"] * it["Q"]).takeIf { d -> d >= 0 }?.let(::sqrt) }
        solve("Q") { (it["S"] * it["S"] - it["P"] * it["P"]).takeIf { d -> d >= 0 }?.let(::sqrt) }
    }

    /** `S = k × V × I`, k = 1 for single-phase, √3 for three-phase (V line-to-line). */
    private fun apparentPower(threePhase: Boolean): Relation {
        val k = if (threePhase) SQRT3 else 1.0
        return relation(if (threePhase) "S = √3 × V × I" else "S = V × I", "S", "V", "I") {
            solve("S") { k * it["V"] * it["I"] }
            solve("V") { it["S"] / (k * it["I"]) }
            solve("I") { it["S"] / (k * it["V"]) }
        }
    }

    // ---- The formulas ------------------------------------------------------------------------
    private val ohmsLaw = Formula(
        id = "ohms-law",
        title = "Ohm's law and power",
        group = FormulaGroup.BASICS,
        summary = "Voltage, current, resistance and power: enter any two.",
        variables = listOf(v(), i(), r(), p()),
        relations = listOf(
            relation("V = I × R", "V", "I", "R") {
                solve("V") { it["I"] * it["R"] }
                solve("I") { it["V"] / it["R"] }
                solve("R") { it["V"] / it["I"] }
            },
            relation("P = V × I", "P", "V", "I") {
                solve("P") { it["V"] * it["I"] }
                solve("V") { it["P"] / it["I"] }
                solve("I") { it["P"] / it["V"] }
            },
            relation("P = I² × R", "P", "I", "R") {
                solve("P") { it["I"] * it["I"] * it["R"] }
                solve("I") { sqrt(it["P"] / it["R"]) }
                solve("R") { it["P"] / (it["I"] * it["I"]) }
            },
            relation("P = V² ÷ R", "P", "V", "R") {
                solve("P") { it["V"] * it["V"] / it["R"] }
                solve("V") { sqrt(it["P"] * it["R"]) }
                solve("R") { it["V"] * it["V"] / it["P"] }
            },
        ),
        notes = listOf("DC, or AC with a purely resistive load (heaters, incandescent lamps). Other AC loads need a power factor: use single- or three-phase power."),
        keywords = listOf("ohm", "watts", "amps", "volts", "resistance", "power wheel", "dc"),
    )

    private fun acPower(threePhase: Boolean) = Formula(
        id = if (threePhase) "power-three-phase" else "power-single-phase",
        title = if (threePhase) "Three-phase power" else "Single-phase power",
        group = FormulaGroup.AC_POWER,
        summary = if (threePhase) "Amps, kW, kVA, kVAR and power factor for a balanced three-phase load." else "Amps, kW, kVA, kVAR and power factor for a single-phase load.",
        variables = listOf(
            v(name = if (threePhase) "Line-to-line voltage" else "Voltage"),
            i(name = if (threePhase) "Line current" else "Current"),
            pf(), p(unit = 1), s(unit = 1), q(unit = 1),
        ),
        relations = listOf(apparentPower(threePhase), realPower(), powerTriangle()),
        notes = listOf(
            if (threePhase) "Balanced load; V is line-to-line (208, 480…)." else "V is the voltage across the load (120, 240…).",
            "A power factor of 1 makes kW equal kVA (resistive loads).",
        ),
        keywords = listOf("kva", "kw", "kvar", "amps", "power factor", "watts", if (threePhase) "3 phase" else "1 phase", "load"),
    )

    private fun motorCurrent(threePhase: Boolean) = Formula(
        id = if (threePhase) "motor-current-three-phase" else "motor-current-single-phase",
        title = if (threePhase) "Three-phase motor current from horsepower" else "Single-phase motor current from horsepower",
        group = FormulaGroup.MOTORS_TRANSFORMERS,
        summary = "Running current from output horsepower, efficiency and power factor.",
        variables = listOf(
            hp(),
            v(name = if (threePhase) "Line-to-line voltage" else "Voltage"),
            percent("EFF", "η", "Efficiency", hint = "From the nameplate, e.g. 90"),
            pf(),
            i(),
            p("POUT", "Output power", unit = 1),
            p("PIN", "Input power", unit = 1),
        ),
        relations = listOf(
            relation("Pout = HP × 746", "POUT", "HP") {
                solve("POUT") { it["HP"] * WATTS_PER_HP }
                solve("HP") { it["POUT"] / WATTS_PER_HP }
            },
            relation("Pin = Pout ÷ η", "PIN", "POUT", "EFF") {
                solve("PIN") { it["POUT"] / (it["EFF"] / 100) }
                solve("POUT") { it["PIN"] * it["EFF"] / 100 }
                solve("EFF") { it["POUT"] / it["PIN"] * 100 }
            },
            if (threePhase) {
                relation("Pin = √3 × V × I × PF", "PIN", "V", "I", "PF") {
                    solve("PIN") { SQRT3 * it["V"] * it["I"] * it["PF"] }
                    solve("V") { it["PIN"] / (SQRT3 * it["I"] * it["PF"]) }
                    solve("I") { it["PIN"] / (SQRT3 * it["V"] * it["PF"]) }
                    solve("PF") { it["PIN"] / (SQRT3 * it["V"] * it["I"]) }
                }
            } else {
                relation("Pin = V × I × PF", "PIN", "V", "I", "PF") {
                    solve("PIN") { it["V"] * it["I"] * it["PF"] }
                    solve("V") { it["PIN"] / (it["I"] * it["PF"]) }
                    solve("I") { it["PIN"] / (it["V"] * it["PF"]) }
                    solve("PF") { it["PIN"] / (it["V"] * it["I"]) }
                }
            },
        ),
        notes = listOf(
            "Estimates running current. Conductors and short-circuit protection are sized from the NEC table full-load current, not this (${CodeRule.MOTOR_TABLE_FLC.cite}).",
        ),
        toolId = if (threePhase) "vfd-sizing" else null,
        keywords = listOf("motor", "hp", "horsepower", "fla", "efficiency", "amps"),
    )

    private fun transformer(threePhase: Boolean) = Formula(
        id = if (threePhase) "transformer-three-phase" else "transformer-single-phase",
        title = if (threePhase) "Three-phase transformer current and fault current" else "Single-phase transformer current and fault current",
        group = FormulaGroup.MOTORS_TRANSFORMERS,
        summary = "Full-load current from kVA, and the most fault current the transformer can deliver.",
        variables = listOf(
            s(unit = 1),
            v(name = if (threePhase) "Line-to-line voltage" else "Voltage", hint = "Secondary voltage for secondary current"),
            i(name = "Full-load current"),
            percent("Z", "%Z", "Impedance", hint = "Nameplate percent impedance"),
            Variable("ISC", "Isc", "Available fault current", CURRENT, amps, defaultUnit = 2),
        ),
        relations = listOf(
            apparentPower(threePhase),
            relation("Isc = I × 100 ÷ %Z", "ISC", "I", "Z") {
                solve("ISC") { it["I"] * 100 / it["Z"] }
                solve("I") { it["ISC"] * it["Z"] / 100 }
                solve("Z") { it["I"] * 100 / it["ISC"] }
            },
        ),
        notes = listOf("Fault current assumes an unlimited (infinite) source and no conductor impedance, so it's the most the transformer can deliver at its terminals."),
        keywords = listOf("transformer", "kva", "fla", "short circuit", "fault current", "impedance", "aic"),
    )

    private val transformerRatio = Formula(
        id = "transformer-ratio",
        title = "Transformer ratio",
        group = FormulaGroup.MOTORS_TRANSFORMERS,
        summary = "Primary and secondary voltage and current of an ideal transformer.",
        variables = listOf(
            v("VP", "Vp", "Primary voltage"),
            v("VS", "Vs", "Secondary voltage"),
            i("IP", "Ip", "Primary current"),
            i("IS", "Is", "Secondary current"),
            Variable("A", "a", "Turns ratio", RATIO, listOf(FormulaUnit(""))),
        ),
        relations = listOf(
            relation("a = Vp ÷ Vs", "A", "VP", "VS") {
                solve("A") { it["VP"] / it["VS"] }
                solve("VP") { it["A"] * it["VS"] }
                solve("VS") { it["VP"] / it["A"] }
            },
            relation("Is = Ip × a", "IS", "IP", "A") {
                solve("IS") { it["IP"] * it["A"] }
                solve("IP") { it["IS"] / it["A"] }
                solve("A") { it["IS"] / it["IP"] }
            },
        ),
        notes = listOf("Ideal transformer: no losses or magnetizing current. Use line-to-line voltages and line currents on both sides."),
        keywords = listOf("transformer", "turns ratio", "primary", "secondary", "step down"),
    )

    private val wyeDelta = Formula(
        id = "wye-delta",
        title = "Wye and delta relationships",
        group = FormulaGroup.AC_POWER,
        summary = "Line-to-line and line-to-neutral voltage (wye), line and phase current (delta).",
        variables = listOf(
            v("VLL", "VLL", "Line-to-line voltage"),
            v("VLN", "VLN", "Line-to-neutral voltage"),
            i("IL", "IL", "Line current (delta)"),
            i("IPH", "Iph", "Phase (winding) current (delta)"),
        ),
        relations = listOf(
            relation("VLL = √3 × VLN", "VLL", "VLN") {
                solve("VLL") { SQRT3 * it["VLN"] }
                solve("VLN") { it["VLL"] / SQRT3 }
            },
            relation("IL = √3 × Iph", "IL", "IPH") {
                solve("IL") { SQRT3 * it["IPH"] }
                solve("IPH") { it["IL"] / SQRT3 }
            },
        ),
        notes = listOf("In a wye, line current equals phase current. In a delta, line voltage equals phase voltage."),
        keywords = listOf("wye", "delta", "star", "line to neutral", "208", "120", "480", "277", "phase voltage"),
    )

    private val neutralCurrent = Formula(
        id = "neutral-current",
        title = "Neutral current, unbalanced wye",
        group = FormulaGroup.AC_POWER,
        summary = "Neutral current of a three-phase, four-wire wye from the three phase currents.",
        variables = listOf(i("IA", "Ia", "Phase A current", zeroOk = true), i("IB", "Ib", "Phase B current", zeroOk = true), i("IC", "Ic", "Phase C current", zeroOk = true), i("IN", "In", "Neutral current", zeroOk = true)),
        relations = listOf(
            relation("In = √(Ia² + Ib² + Ic² − Ia·Ib − Ib·Ic − Ic·Ia)", "IN", "IA", "IB", "IC") {
                solve("IN") {
                    val a = it["IA"]; val b = it["IB"]; val c = it["IC"]
                    sqrt(maxOf(0.0, a * a + b * b + c * c - a * b - b * c - c * a))
                }
            },
        ),
        notes = listOf("Linear loads at the same power factor. Harmonic (nonlinear) loads can add neutral current this doesn't show."),
        keywords = listOf("neutral", "unbalanced", "imbalance", "wye", "panel balance"),
    )

    private val impedance = Formula(
        id = "impedance",
        title = "Reactance and impedance",
        group = FormulaGroup.CIRCUITS,
        summary = "Inductive and capacitive reactance, and the impedance and power factor of a series R-L-C circuit.",
        variables = listOf(
            Variable("F", "f", "Frequency", FREQUENCY, listOf(FormulaUnit("Hz")), default = 60.0),
            Variable("L", "L", "Inductance", INDUCTANCE, listOf(FormulaUnit("H"), FormulaUnit("mH", 1e-3), FormulaUnit("µH", 1e-6)), defaultUnit = 1),
            Variable("C", "C", "Capacitance", CAPACITANCE, listOf(FormulaUnit("F"), FormulaUnit("µF", 1e-6), FormulaUnit("nF", 1e-9)), defaultUnit = 1),
            r("XL", "XL", "Inductive reactance", zeroOk = true).copy(hint = "0 if there's no inductance"),
            r("XC", "XC", "Capacitive reactance", zeroOk = true).copy(hint = "0 if there's no capacitance"),
            r(zeroOk = true),
            r("Z", "Z", "Impedance"),
            pf(),
        ),
        relations = listOf(
            relation("XL = 2π × f × L", "XL", "F", "L") {
                solve("XL") { 2 * PI * it["F"] * it["L"] }
                solve("F") { it["XL"] / (2 * PI * it["L"]) }
                solve("L") { it["XL"] / (2 * PI * it["F"]) }
            },
            relation("XC = 1 ÷ (2π × f × C)", "XC", "F", "C") {
                solve("XC") { 1 / (2 * PI * it["F"] * it["C"]) }
                solve("F") { 1 / (2 * PI * it["C"] * it["XC"]) }
                solve("C") { 1 / (2 * PI * it["F"] * it["XC"]) }
            },
            relation("Z = √(R² + (XL − XC)²)", "Z", "R", "XL", "XC") {
                solve("Z") { val x = it["XL"] - it["XC"]; sqrt(it["R"] * it["R"] + x * x) }
                solve("R") { val x = it["XL"] - it["XC"]; (it["Z"] * it["Z"] - x * x).takeIf { d -> d >= 0 }?.let(::sqrt) }
            },
            relation("PF = R ÷ Z", "PF", "R", "Z") {
                solve("PF") { it["R"] / it["Z"] }
                solve("R") { it["PF"] * it["Z"] }
                solve("Z") { it["R"] / it["PF"] }
            },
        ),
        keywords = listOf("reactance", "impedance", "inductance", "capacitance", "xl", "xc", "rlc"),
    )

    private val resistors = Formula(
        id = "series-parallel",
        title = "Two resistances in series and parallel",
        group = FormulaGroup.CIRCUITS,
        summary = "Combined resistance of two resistances, or the second one needed for a total.",
        variables = listOf(r("R1", "R1", "First resistance"), r("R2", "R2", "Second resistance"), r("RS", "Rs", "In series"), r("RP", "Rp", "In parallel")),
        relations = listOf(
            relation("Rs = R1 + R2", "RS", "R1", "R2") {
                solve("RS") { it["R1"] + it["R2"] }
                solve("R1") { it["RS"] - it["R2"] }
                solve("R2") { it["RS"] - it["R1"] }
            },
            relation("Rp = R1 × R2 ÷ (R1 + R2)", "RP", "R1", "R2") {
                solve("RP") { it["R1"] * it["R2"] / (it["R1"] + it["R2"]) }
                solve("R1") { (it["R2"] - it["RP"]).takeIf { d -> d > 0 }?.let { d -> it["RP"] * it["R2"] / d } }
                solve("R2") { (it["R1"] - it["RP"]).takeIf { d -> d > 0 }?.let { d -> it["RP"] * it["R1"] / d } }
            },
        ),
        notes = listOf("Works the same for reactances of one kind (all inductive or all capacitive)."),
        keywords = listOf("series", "parallel", "resistor", "combined", "equivalent"),
    )

    private val pfCorrection = Formula(
        id = "pf-correction",
        title = "Power factor correction",
        group = FormulaGroup.AC_POWER,
        summary = "Capacitor kVAR to raise a load's power factor.",
        variables = listOf(p(unit = 1), pf("PF1", "Present power factor"), pf("PF2", "Target power factor"), Variable("QC", "Qc", "Capacitor rating", REACTIVE_POWER, vars, defaultUnit = 1, minExclusive = false)),
        relations = listOf(
            relation("Qc = P × (tan(acos PF1) − tan(acos PF2))", "QC", "P", "PF1", "PF2") {
                fun t(pf: Double) = tan(acos(pf))
                solve("QC") { it["P"] * (t(it["PF1"]) - t(it["PF2"])) }
                solve("P") { (t(it["PF1"]) - t(it["PF2"])).takeIf { d -> d > 0 }?.let { d -> it["QC"] / d } }
                solve("PF1") { cos(atan(it["QC"] / it["P"] + t(it["PF2"]))) }
                solve("PF2") { (t(it["PF1"]) - it["QC"] / it["P"]).takeIf { d -> d >= 0 }?.let { d -> cos(atan(d)) } }
            },
        ),
        notes = listOf("A target above the present power factor gives a positive kVAR. Don't overcorrect past 1 (leading)."),
        keywords = listOf("power factor", "capacitor", "kvar", "correction"),
    )

    // The table temperature and coefficients come from the code edition (Table 8 and its notes).
    private val table8 get() = Code.book.values
    private fun alpha(value: Double) = String.format(java.util.Locale.US, "%.5f", value)

    private val resistanceTemperature = Formula(
        id = "resistance-temperature",
        title = "Conductor resistance at temperature",
        group = FormulaGroup.CIRCUITS,
        summary = "Corrects a conductor's resistance from one temperature to another.",
        variables = listOf(
            r("R1", "R1", "Resistance at T1"),
            Variable(
                "T1", "T1", "Known temperature", TEMPERATURE, listOf(FormulaUnit("°C")), min = -273.15,
                default = table8.resistanceReferenceC,
                hint = "NEC Chapter 9 Table 8 values are at ${Decimals.trim(table8.resistanceReferenceC)} °C",
            ),
            Variable("T2", "T2", "New temperature", TEMPERATURE, listOf(FormulaUnit("°C")), min = -273.15),
            Variable(
                "ALPHA", "α", "Temperature coefficient", COEFFICIENT, listOf(FormulaUnit("/°C")),
                default = table8.resistanceCoefficientCopper,
                hint = "Copper ${alpha(table8.resistanceCoefficientCopper)}, aluminum ${alpha(table8.resistanceCoefficientAluminum)} " +
                    "(at ${Decimals.trim(table8.resistanceReferenceC)} °C)",
            ),
            r("R2", "R2", "Resistance at T2"),
        ),
        relations = listOf(
            relation("R2 = R1 × (1 + α × (T2 − T1))", "R2", "R1", "T1", "T2", "ALPHA") {
                solve("R2") { it["R1"] * (1 + it["ALPHA"] * (it["T2"] - it["T1"])) }
                solve("R1") { it["R2"] / (1 + it["ALPHA"] * (it["T2"] - it["T1"])) }
                solve("T2") { it["T1"] + (it["R2"] / it["R1"] - 1) / it["ALPHA"] }
                solve("T1") { it["T2"] - (it["R2"] / it["R1"] - 1) / it["ALPHA"] }
                solve("ALPHA") { (it["R2"] / it["R1"] - 1) / (it["T2"] - it["T1"]) }
            },
        ),
        notes = listOf("The coefficients are the ones in the notes to ${CodeRule.CONDUCTOR_PROPERTIES.cite}."),
        keywords = listOf("resistance", "temperature", "alpha", "correction", "table 8"),
    )

    private fun voltageDrop(threePhase: Boolean) = Formula(
        id = if (threePhase) "voltage-drop-three-phase" else "voltage-drop-single-phase",
        title = if (threePhase) "Voltage drop, three-phase (K factor)" else "Voltage drop, single-phase (K factor)",
        group = FormulaGroup.BASICS,
        summary = "Quick voltage drop, or the circular mils or length for a drop you choose.",
        variables = listOf(
            Variable("K", "K", "K factor", COEFFICIENT, listOf(FormulaUnit("Ω·cmil/ft")), default = 12.9, hint = "Copper 12.9, aluminum 21.2 (at 75 °C)"),
            i(),
            Variable("L", "L", "One-way length", LENGTH, listOf(FormulaUnit("ft"))),
            Variable("CM", "CM", "Conductor area", CONDUCTOR_AREA, listOf(FormulaUnit("cmil"), FormulaUnit("kcmil", 1e3)), hint = "12 AWG = 6,530; 10 AWG = 10,380"),
            v("VD", "VD", "Voltage drop"),
            v(name = "Supply voltage"),
            percent("PCT", "VD%", "Voltage drop percent"),
        ),
        relations = listOf(
            if (threePhase) {
                relation("VD = √3 × K × I × L ÷ CM", "VD", "K", "I", "L", "CM") {
                    solve("VD") { SQRT3 * it["K"] * it["I"] * it["L"] / it["CM"] }
                    solve("CM") { SQRT3 * it["K"] * it["I"] * it["L"] / it["VD"] }
                    solve("L") { it["VD"] * it["CM"] / (SQRT3 * it["K"] * it["I"]) }
                    solve("I") { it["VD"] * it["CM"] / (SQRT3 * it["K"] * it["L"]) }
                    solve("K") { it["VD"] * it["CM"] / (SQRT3 * it["I"] * it["L"]) }
                }
            } else {
                relation("VD = 2 × K × I × L ÷ CM", "VD", "K", "I", "L", "CM") {
                    solve("VD") { 2 * it["K"] * it["I"] * it["L"] / it["CM"] }
                    solve("CM") { 2 * it["K"] * it["I"] * it["L"] / it["VD"] }
                    solve("L") { it["VD"] * it["CM"] / (2 * it["K"] * it["I"]) }
                    solve("I") { it["VD"] * it["CM"] / (2 * it["K"] * it["L"]) }
                    solve("K") { it["VD"] * it["CM"] / (2 * it["I"] * it["L"]) }
                }
            },
            relation("VD% = VD ÷ V × 100", "PCT", "VD", "V") {
                solve("PCT") { it["VD"] / it["V"] * 100 }
                solve("VD") { it["PCT"] * it["V"] / 100 }
                solve("V") { it["VD"] / it["PCT"] * 100 }
            },
        ),
        notes = listOf("A DC estimate. The Voltage Drop tool uses the ${CodeRule.CONDUCTOR_PROPERTIES.cite} and ${CodeRule.AC_IMPEDANCE.cite} values for an exact wire, conduit and power factor."),
        toolId = "voltage-drop",
        keywords = listOf("voltage drop", "vd", "k factor", "circular mils", "length", "wire size"),
    )

    private val energy = Formula(
        id = "energy-cost",
        title = "Energy and cost",
        group = FormulaGroup.ENERGY,
        summary = "Energy used by a load over time, and what it costs.",
        variables = listOf(
            p(unit = 1),
            Variable("T", "t", "Time", TIME, listOf(FormulaUnit("h"))),
            Variable("E", "E", "Energy", ENERGY, listOf(FormulaUnit("kWh"), FormulaUnit("Wh", 1e-3), FormulaUnit("MWh", 1e3))),
            Variable("RATE", "Rate", "Price", MONEY, listOf(FormulaUnit("$/kWh")), minExclusive = false),
            Variable("COST", "Cost", "Cost", MONEY, listOf(FormulaUnit("$")), minExclusive = false),
        ),
        relations = listOf(
            relation("E = P × t", "E", "P", "T") {
                solve("E") { it["P"] * it["T"] / 1000 }
                solve("P") { it["E"] * 1000 / it["T"] }
                solve("T") { it["E"] * 1000 / it["P"] }
            },
            relation("Cost = E × rate", "COST", "E", "RATE") {
                solve("COST") { it["E"] * it["RATE"] }
                solve("RATE") { it["COST"] / it["E"] }
                solve("E") { it["RATE"].takeIf { r -> r > 0 }?.let { r -> it["COST"] / r } }
            },
        ),
        keywords = listOf("energy", "kwh", "cost", "bill", "hours", "running cost"),
    )

    private val efficiency = Formula(
        id = "efficiency",
        title = "Efficiency and losses",
        group = FormulaGroup.ENERGY,
        summary = "Input power, output power, efficiency and the power lost as heat.",
        variables = listOf(p("PIN", "Input power"), p("POUT", "Output power"), percent("EFF", "η", "Efficiency"), p("LOSS", "Losses").copy(minExclusive = false)),
        relations = listOf(
            relation("Pout = Pin × η", "POUT", "PIN", "EFF") {
                solve("POUT") { it["PIN"] * it["EFF"] / 100 }
                solve("PIN") { it["POUT"] / (it["EFF"] / 100) }
                solve("EFF") { it["POUT"] / it["PIN"] * 100 }
            },
            relation("Losses = Pin − Pout", "LOSS", "PIN", "POUT") {
                solve("LOSS") { it["PIN"] - it["POUT"] }
                solve("PIN") { it["POUT"] + it["LOSS"] }
                solve("POUT") { it["PIN"] - it["LOSS"] }
            },
        ),
        notes = listOf("Losses become heat: 1 W ≈ 3.412 BTU/h."),
        keywords = listOf("efficiency", "losses", "heat", "input", "output"),
    )

    private val continuousLoad = Formula(
        id = "continuous-load",
        title = "Continuous load & 80% breaker limit",
        group = FormulaGroup.BASICS,
        summary = "NEC 125% OCPD sizing and 80% max continuous current for standard breakers.",
        variables = listOf(
            i("I", "I", "Continuous load current"),
            i("OCPD", "OCPD", "Breaker / fuse rating"),
        ),
        relations = listOf(
            relation("OCPD = I × 1.25  (I = OCPD × 0.80)", "OCPD", "I") {
                solve("OCPD") { it["I"] * 1.25 }
                solve("I") { it["OCPD"] * 0.80 }
            },
        ),
        notes = listOf("Standard (non-100% rated) breakers may carry up to 80% of their rating continuously (${CodeRule.BRANCH_CONDUCTOR_CONTINUOUS.cite})."),
        keywords = listOf("continuous", "80%", "125%", "breaker", "ocpd", "nec 210.20", "max amps"),
    )

    private val shortCircuitCurrent = Formula(
        id = "short-circuit-current",
        title = "Transformer fault current (3φ Isc)",
        group = FormulaGroup.MOTORS_TRANSFORMERS,
        summary = "Point-to-point available symmetrical fault current at a 3-phase transformer secondary.",
        variables = listOf(
            s(unit = 1),
            v(name = "Secondary line-to-line voltage"),
            percent("Z", "%Z", "Transformer impedance", hint = "Nameplate %Z, e.g. 2.5 to 5.75"),
            i("IFLA", "I_FLA", "Secondary full-load amps"),
            Variable("ISC", "I_sc", "Available fault current", CURRENT, amps, defaultUnit = 2),
        ),
        relations = listOf(
            relation("I_FLA = S ÷ (√3 × V)", "IFLA", "S", "V") {
                solve("IFLA") { it["S"] / (SQRT3 * it["V"]) }
                solve("S") { SQRT3 * it["V"] * it["IFLA"] }
                solve("V") { it["S"] / (SQRT3 * it["IFLA"]) }
            },
            relation("I_sc = I_FLA ÷ (%Z ÷ 100)", "ISC", "IFLA", "Z") {
                solve("ISC") { it["IFLA"] / (it["Z"] / 100.0) }
                solve("IFLA") { it["ISC"] * (it["Z"] / 100.0) }
                solve("Z") { it["IFLA"] / it["ISC"] * 100.0 }
            },
        ),
        notes = listOf("Assumes an infinite primary utility bus (conservative upper bound at the transformer terminals). Use for quick AIC / SCCR checks."),
        keywords = listOf("fault current", "short circuit", "aic", "sccr", "isc", "kaic", "impedance", "transformer"),
    )

    private val btuWatts = Formula(
        id = "btu-watts",
        title = "HVAC & electric heat (BTU/h, tons, kW)",
        group = FormulaGroup.ENERGY,
        summary = "Convert between electric power (W/kW), heat output (BTU/h), and cooling tons.",
        variables = listOf(
            p(unit = 1),
            Variable("BTU", "BTU/h", "Heat rate", POWER, listOf(FormulaUnit("BTU/h"), FormulaUnit("kBTU/h", 1e3))),
            Variable("TONS", "Tons", "Refrigeration tons", RATIO, listOf(FormulaUnit("tons")), hint = "1 ton = 12,000 BTU/h"),
        ),
        relations = listOf(
            relation("BTU/h = W × 3.41214", "BTU", "P") {
                solve("BTU") { it["P"] * 3.41214 }
                solve("P") { it["BTU"] / 3.41214 }
            },
            relation("Tons = BTU/h ÷ 12,000", "TONS", "BTU") {
                solve("TONS") { it["BTU"] / 12_000.0 }
                solve("BTU") { it["TONS"] * 12_000.0 }
            },
        ),
        notes = listOf("For resistance heaters, 1 kW = 3,412 BTU/h. Heat pumps and AC units multiply electrical input by COP / EER."),
        keywords = listOf("btu", "hvac", "heat", "heater", "tons", "cooling", "strip heat", "kw"),
    )

    private val freqUnits = listOf(FormulaUnit("Hz"), FormulaUnit("kHz", 1e3))
    private val henryUnits = listOf(FormulaUnit("H"), FormulaUnit("mH", 1e-3), FormulaUnit("µH", 1e-6))
    private val faradUnits = listOf(FormulaUnit("F"), FormulaUnit("µF", 1e-6), FormulaUnit("nF", 1e-9))

    private val inductiveReactance = Formula(
        id = "inductive-reactance",
        title = "Inductive reactance (XL)",
        group = FormulaGroup.CIRCUITS,
        summary = "Reactance of an inductor or coil at a given frequency.",
        variables = listOf(
            Variable("F", "f", "Frequency", FREQUENCY, freqUnits, default = 60.0),
            Variable("L", "L", "Inductance", INDUCTANCE, henryUnits, defaultUnit = 1),
            r("XL", "XL", "Inductive reactance"),
        ),
        relations = listOf(
            relation("XL = 2π × f × L", "XL", "F", "L") {
                solve("XL") { 2.0 * PI * it["F"] * it["L"] }
                solve("L") { it["XL"] / (2.0 * PI * it["F"]) }
                solve("F") { it["XL"] / (2.0 * PI * it["L"]) }
            },
        ),
        keywords = listOf("reactance", "inductive", "xl", "inductor", "coil", "henry"),
    )

    private val capacitiveReactance = Formula(
        id = "capacitive-reactance",
        title = "Capacitive reactance (XC)",
        group = FormulaGroup.CIRCUITS,
        summary = "Reactance of a capacitor at a given frequency.",
        variables = listOf(
            Variable("F", "f", "Frequency", FREQUENCY, freqUnits, default = 60.0),
            Variable("C", "C", "Capacitance", CAPACITANCE, faradUnits, defaultUnit = 1),
            r("XC", "XC", "Capacitive reactance"),
        ),
        relations = listOf(
            relation("XC = 1 ÷ (2π × f × C)", "XC", "F", "C") {
                solve("XC") { 1.0 / (2.0 * PI * it["F"] * it["C"]) }
                solve("C") { 1.0 / (2.0 * PI * it["F"] * it["XC"]) }
                solve("F") { 1.0 / (2.0 * PI * it["C"] * it["XC"]) }
            },
        ),
        keywords = listOf("reactance", "capacitive", "xc", "capacitor", "farad", "microfarad"),
    )

    private val resonantFrequency = Formula(
        id = "resonant-frequency",
        title = "LC resonant frequency",
        group = FormulaGroup.CIRCUITS,
        summary = "Resonant frequency of an inductor-capacitor circuit or harmonic filter.",
        variables = listOf(
            Variable("F", "f", "Resonant frequency", FREQUENCY, freqUnits),
            Variable("L", "L", "Inductance", INDUCTANCE, henryUnits, defaultUnit = 1),
            Variable("C", "C", "Capacitance", CAPACITANCE, faradUnits, defaultUnit = 1),
        ),
        relations = listOf(
            relation("f = 1 ÷ (2π × √(L × C))", "F", "L", "C") {
                solve("F") { 1.0 / (2.0 * PI * sqrt(it["L"] * it["C"])) }
                solve("L") {
                    val w = 2.0 * PI * it["F"]
                    1.0 / (w * w * it["C"])
                }
                solve("C") {
                    val w = 2.0 * PI * it["F"]
                    1.0 / (w * w * it["L"])
                }
            },
        ),
        keywords = listOf("resonance", "resonant", "lc", "filter", "harmonics", "frequency"),
    )

    private val motorTorqueRpm = Formula(
        id = "motor-torque-rpm",
        title = "Motor torque, speed & horsepower",
        group = FormulaGroup.MOTORS_TRANSFORMERS,
        summary = "Shaft torque (lb-ft), rotational speed (RPM), and horsepower.",
        variables = listOf(
            hp(),
            Variable("T", "T", "Torque", RATIO, listOf(FormulaUnit("lb-ft"), FormulaUnit("lb-in", 1.0 / 12.0))),
            Variable("RPM", "RPM", "Speed", FREQUENCY, listOf(FormulaUnit("RPM"))),
        ),
        relations = listOf(
            relation("HP = (T × RPM) ÷ 5,252", "HP", "T", "RPM") {
                solve("HP") { it["T"] * it["RPM"] / 5252.0 }
                solve("T") { it["HP"] * 5252.0 / it["RPM"] }
                solve("RPM") { it["HP"] * 5252.0 / it["T"] }
            },
        ),
        notes = listOf("5,252 = 33,000 ÷ 2π. Useful for sizing VFD constant-torque vs. variable-torque drives."),
        keywords = listOf("torque", "rpm", "motor", "shaft", "hp", "horsepower", "vfd"),
    )

    private val synchronousSpeed = Formula(
        id = "synchronous-speed",
        title = "AC motor synchronous speed & slip",
        group = FormulaGroup.MOTORS_TRANSFORMERS,
        summary = "Synchronous speed from frequency and poles, plus induction motor slip.",
        variables = listOf(
            Variable("F", "f", "Frequency", FREQUENCY, freqUnits, default = 60.0),
            Variable("POLES", "P", "Motor poles", RATIO, listOf(FormulaUnit("poles")), hint = "Even integer: 2, 4, 6, 8"),
            Variable("NS", "Ns", "Synchronous speed", FREQUENCY, listOf(FormulaUnit("RPM"))),
            Variable("NR", "Nr", "Actual rotor speed", FREQUENCY, listOf(FormulaUnit("RPM"))),
            percent("SLIP", "s", "Slip"),
        ),
        relations = listOf(
            relation("Ns = 120 × f ÷ P", "NS", "F", "POLES") {
                solve("NS") { 120.0 * it["F"] / it["POLES"] }
                solve("F") { it["NS"] * it["POLES"] / 120.0 }
                solve("POLES") { 120.0 * it["F"] / it["NS"] }
            },
            relation("Slip% = (Ns − Nr) ÷ Ns × 100", "SLIP", "NS", "NR") {
                solve("SLIP") { (it["NS"] - it["NR"]) / it["NS"] * 100.0 }
                solve("NR") { it["NS"] * (1.0 - it["SLIP"] / 100.0) }
                solve("NS") { (1.0 - it["SLIP"] / 100.0).takeIf { d -> d > 0 }?.let { d -> it["NR"] / d } }
            },
        ),
        notes = listOf("At 60 Hz: 2-pole = 3,600 RPM, 4-pole = 1,800 RPM, 6-pole = 1,200 RPM."),
        keywords = listOf("synchronous", "speed", "slip", "poles", "rpm", "motor", "induction", "vfd"),
    )

    private val voltageDivider = Formula(
        id = "voltage-divider",
        title = "Voltage divider (controls & sensors)",
        group = FormulaGroup.CIRCUITS,
        summary = "Output voltage of a two-resistor divider for control and sensor circuits.",
        variables = listOf(
            v("VIN", "Vin", "Input voltage"),
            v("VOUT", "Vout", "Output voltage"),
            r("R1", "R1", "Top resistor"),
            r("R2", "R2", "Bottom resistor"),
        ),
        relations = listOf(
            relation("Vout = Vin × R2 ÷ (R1 + R2)", "VOUT", "VIN", "R1", "R2") {
                solve("VOUT") { it["VIN"] * it["R2"] / (it["R1"] + it["R2"]) }
                solve("VIN") { it["VOUT"] * (it["R1"] + it["R2"]) / it["R2"] }
                solve("R1") { (it["VIN"] - it["VOUT"]).takeIf { d -> d > 0 }?.let { d -> it["R2"] * d / it["VOUT"] } }
                solve("R2") { (it["VIN"] - it["VOUT"]).takeIf { d -> d > 0 }?.let { d -> it["R1"] * it["VOUT"] / d } }
            },
        ),
        keywords = listOf("voltage divider", "resistor", "sensor", "controls", "0-10v", "24v"),
    )

    private val batteryRuntime = Formula(
        id = "battery-runtime",
        title = "UPS & battery backup runtime",
        group = FormulaGroup.SOLAR_STORAGE,
        summary = "Estimate UPS/battery runtime from capacity (Ah), bank voltage, load, and inverter efficiency.",
        variables = listOf(
            Variable("AH", "Ah", "Battery capacity", CURRENT, listOf(FormulaUnit("Ah"))),
            v("V", "V", "Battery bank voltage", hint = "e.g. 12, 24, 48 V"),
            p("P", "Load power"),
            percent("EFF", "η", "Inverter efficiency", hint = "Typically 85–92%"),
            Variable("T", "t", "Runtime", TIME, listOf(FormulaUnit("h"), FormulaUnit("min", 1.0 / 60.0))),
        ),
        relations = listOf(
            relation("t = (Ah × V × η) ÷ P", "T", "AH", "V", "EFF", "P") {
                solve("T") { (it["AH"] * it["V"] * (it["EFF"] / 100.0)) / it["P"] }
                solve("AH") { (it["T"] * it["P"]) / (it["V"] * (it["EFF"] / 100.0)) }
                solve("P") { (it["AH"] * it["V"] * (it["EFF"] / 100.0)) / it["T"] }
                solve("V") { (it["T"] * it["P"]) / (it["AH"] * (it["EFF"] / 100.0)) }
                solve("EFF") { (it["T"] * it["P"]) / (it["AH"] * it["V"]) * 100.0 }
            },
        ),
        notes = listOf("Pairs with Solar battery bank sizing and Solar PV array yield. Actual runtime is shorter at high discharge rates (Peukert effect) and should respect max depth-of-discharge."),
        keywords = listOf("battery", "ups", "runtime", "backup", "ah", "amp hours", "inverter", "emergency", "solar", "storage"),
    )

    private val solarArrayYield = Formula(
        id = "solar-array-yield",
        title = "Solar PV array & daily yield",
        group = FormulaGroup.SOLAR_STORAGE,
        summary = "Array DC wattage and daily energy yield (kWh/day) from panel count, Peak Sun Hours, and system derate.",
        variables = listOf(
            Variable("N", "N", "Panel count", RATIO, listOf(FormulaUnit("panels"))),
            p("WP", "Panel rating", unit = 0),
            p("PARR", "Array DC power", unit = 1),
            Variable("PSH", "PSH", "Peak sun hours", TIME, listOf(FormulaUnit("h/day")), default = 4.5, hint = "Typical US: 3.5–6.0 h/day"),
            percent("EFF", "η", "System derate / efficiency", hint = "Typically 78–85% (inverter, temp, wiring)"),
            Variable("EDAY", "E_day", "Daily energy yield", ENERGY, listOf(FormulaUnit("kWh"), FormulaUnit("Wh", 1e-3))),
        ),
        relations = listOf(
            relation("P_array = N × W_panel", "PARR", "N", "WP") {
                solve("PARR") { it["N"] * it["WP"] }
                solve("N") { it["PARR"] / it["WP"] }
                solve("WP") { it["PARR"] / it["N"] }
            },
            relation("E_day = P_array × PSH × η", "EDAY", "PARR", "PSH", "EFF") {
                solve("EDAY") { (it["PARR"] / 1000.0) * it["PSH"] * (it["EFF"] / 100.0) }
                solve("PARR") { (it["EDAY"] * 1000.0) / (it["PSH"] * (it["EFF"] / 100.0)) }
                solve("PSH") { (it["EDAY"] * 1000.0) / (it["PARR"] * (it["EFF"] / 100.0)) }
                solve("EFF") { (it["EDAY"] * 1000.0) / (it["PARR"] * it["PSH"]) * 100.0 }
            },
        ),
        notes = listOf("Feed E_day directly into Solar battery bank sizing to match array output with off-grid/UPS autonomy."),
        keywords = listOf("solar", "pv", "panel", "array", "yield", "kwh", "peak sun hours", "psh", "watts", "off-grid"),
    )

    private val solarStringVoc = Formula(
        id = "solar-string-voc",
        title = "Solar string max Voc (NEC 690.7)",
        group = FormulaGroup.SOLAR_STORAGE,
        summary = "Cold-weather maximum open-circuit string voltage to verify inverter/MPPT input limits.",
        variables = listOf(
            Variable("NS", "Ns", "Panels in series", RATIO, listOf(FormulaUnit("panels"))),
            v("VOC", "Voc", "Module Voc (at 25 °C)", hint = "From panel datasheet STC"),
            Variable("BETA", "|β|", "Voc temp coefficient", COEFFICIENT, listOf(FormulaUnit("%/°C")), default = 0.30, hint = "Magnitude, e.g. 0.28–0.35 %/°C"),
            Variable("TMIN", "Tmin", "Lowest ambient temp", TEMPERATURE, listOf(FormulaUnit("°C")), min = -60.0, minExclusive = false, max = 50.0, default = 0.0, hint = "Record low °C at site"),
            v("VMAX", "Vmax", "Max cold string voltage"),
        ),
        relations = listOf(
            relation("Vmax = Ns × Voc × (1 + |β|/100 × (25 − Tmin))", "VMAX", "NS", "VOC", "BETA", "TMIN") {
                solve("VMAX") {
                    val factor = 1.0 + (it["BETA"] / 100.0) * (25.0 - it["TMIN"])
                    factor.takeIf { f -> f > 0 }?.let { f -> it["NS"] * it["VOC"] * f }
                }
                solve("NS") {
                    val factor = 1.0 + (it["BETA"] / 100.0) * (25.0 - it["TMIN"])
                    factor.takeIf { f -> f > 0 }?.let { f -> it["VMAX"] / (it["VOC"] * f) }
                }
                solve("VOC") {
                    val factor = 1.0 + (it["BETA"] / 100.0) * (25.0 - it["TMIN"])
                    factor.takeIf { f -> f > 0 }?.let { f -> it["VMAX"] / (it["NS"] * f) }
                }
                solve("TMIN") {
                    val ratio = it["VMAX"] / (it["NS"] * it["VOC"])
                    25.0 - (ratio - 1.0) / (it["BETA"] / 100.0)
                }
                solve("BETA") {
                    val dt = 25.0 - it["TMIN"]
                    dt.takeIf { kotlin.math.abs(it) > 1e-9 }?.let { d -> (it["VMAX"] / (it["NS"] * it["VOC"]) - 1.0) / d * 100.0 }
                }
            },
        ),
        notes = listOf("NEC 690.7(A): Vmax must not exceed the inverter or MPPT charge controller maximum PV input voltage."),
        keywords = listOf("solar", "pv", "voc", "string", "nec 690.7", "cold", "temperature", "mppt", "inverter", "series"),
    )

    private val solarOcpdSizing = Formula(
        id = "solar-ocpd-sizing",
        title = "Solar PV current & OCPD (NEC 690.8)",
        group = FormulaGroup.SOLAR_STORAGE,
        summary = "NEC 690.8 maximum PV circuit current (125%) and conductor/OCPD sizing (156% of Isc).",
        variables = listOf(
            i("ISC", "Isc", "Module short-circuit current"),
            Variable("NP", "Np", "Parallel strings", RATIO, listOf(FormulaUnit("strings")), default = 1.0),
            i("IMAX", "Imax", "Max PV circuit current (125%)"),
            i("IOCPD", "I_OCPD", "Min OCPD / conductor ampacity (156%)"),
        ),
        relations = listOf(
            relation("Imax = Isc × Np × 1.25", "IMAX", "ISC", "NP") {
                solve("IMAX") { it["ISC"] * it["NP"] * 1.25 }
                solve("ISC") { it["IMAX"] / (it["NP"] * 1.25) }
                solve("NP") { it["IMAX"] / (it["ISC"] * 1.25) }
            },
            relation("I_OCPD = Imax × 1.25  (1.56 × Isc × Np)", "IOCPD", "IMAX") {
                solve("IOCPD") { it["IMAX"] * 1.25 }
                solve("IMAX") { it["IOCPD"] / 1.25 }
            },
        ),
        notes = listOf("NEC 690.8(A)(1) applies 125% for irradiance, and 690.8(B) applies another 125% for continuous duty (1.25 × 1.25 = 1.5625)."),
        keywords = listOf("solar", "pv", "isc", "ocpd", "fuse", "breaker", "nec 690.8", "125%", "156%", "mppt", "string"),
    )

    private val solarBatteryBank = Formula(
        id = "solar-battery-bank",
        title = "Solar battery bank & autonomy",
        group = FormulaGroup.SOLAR_STORAGE,
        summary = "Size a battery bank (kWh & Ah) for days of autonomy, DoD, inverter efficiency, and solar recharge time.",
        variables = listOf(
            Variable("EDAY", "E_day", "Daily load energy", ENERGY, listOf(FormulaUnit("kWh"), FormulaUnit("Wh", 1e-3))),
            Variable("DAYS", "Days", "Days of autonomy", TIME, listOf(FormulaUnit("days")), default = 2.0),
            Variable("EUSE", "E_use", "Usable bank energy", ENERGY, listOf(FormulaUnit("kWh"), FormulaUnit("Wh", 1e-3))),
            percent("DOD", "DoD", "Max depth of discharge", hint = "LiFePO4: 80–90%, Lead-acid: 50%"),
            percent("EFF", "η", "Inverter efficiency", hint = "Typically 88–94%"),
            Variable("EBANK", "E_bank", "Nominal bank energy", ENERGY, listOf(FormulaUnit("kWh"), FormulaUnit("Wh", 1e-3))),
            v("V", "V", "Battery bank voltage", hint = "12, 24, or 48 V"),
            Variable("AH", "Ah", "Nominal bank capacity", CURRENT, listOf(FormulaUnit("Ah"))),
            p("PSOL", "Solar array power", unit = 1),
            Variable("TCHG", "t_chg", "Full-sun recharge hours", TIME, listOf(FormulaUnit("h"))),
        ),
        relations = listOf(
            relation("E_use = E_day × Days", "EUSE", "EDAY", "DAYS") {
                solve("EUSE") { it["EDAY"] * it["DAYS"] }
                solve("EDAY") { it["EUSE"] / it["DAYS"] }
                solve("DAYS") { it["EUSE"] / it["EDAY"] }
            },
            relation("E_bank = E_use ÷ (DoD × η)", "EBANK", "EUSE", "DOD", "EFF") {
                solve("EBANK") { it["EUSE"] / ((it["DOD"] / 100.0) * (it["EFF"] / 100.0)) }
                solve("EUSE") { it["EBANK"] * (it["DOD"] / 100.0) * (it["EFF"] / 100.0) }
                solve("DOD") { it["EUSE"] / (it["EBANK"] * (it["EFF"] / 100.0)) * 100.0 }
                solve("EFF") { it["EUSE"] / (it["EBANK"] * (it["DOD"] / 100.0)) * 100.0 }
            },
            relation("Ah = E_bank × 1,000 ÷ V", "AH", "EBANK", "V") {
                solve("AH") { it["EBANK"] * 1000.0 / it["V"] }
                solve("EBANK") { it["AH"] * it["V"] / 1000.0 }
                solve("V") { it["EBANK"] * 1000.0 / it["AH"] }
            },
            relation("t_chg = E_bank × 1,000 ÷ P_solar", "TCHG", "EBANK", "PSOL") {
                solve("TCHG") { it["EBANK"] * 1000.0 / it["PSOL"] }
                solve("PSOL") { it["EBANK"] * 1000.0 / it["TCHG"] }
                solve("EBANK") { it["TCHG"] * it["PSOL"] / 1000.0 }
            },
        ),
        notes = listOf("Use Ah and V directly in UPS & battery backup runtime to check peak-load outage duration."),
        keywords = listOf("solar", "battery", "bank", "autonomy", "dod", "lifepo4", "ah", "ups", "backup", "storage", "off-grid", "recharge"),
    )

    private val capacitorKvarUf = Formula(
        id = "capacitor-kvar-uf",
        title = "Capacitor bank sizing (µF ↔ kVAR)",
        group = FormulaGroup.AC_POWER,
        summary = "Convert reactive power (kVAR) to capacitance (µF) at line voltage and frequency.",
        variables = listOf(
            q(unit = 1),
            Variable("C", "C", "Capacitance", CAPACITANCE, faradUnits, defaultUnit = 1),
            v(name = "Voltage across capacitor"),
            Variable("F", "f", "Frequency", FREQUENCY, freqUnits, default = 60.0),
        ),
        relations = listOf(
            relation("Q = 2π × f × C × V²", "Q", "F", "C", "V") {
                solve("Q") { 2.0 * PI * it["F"] * it["C"] * it["V"] * it["V"] }
                solve("C") { it["Q"] / (2.0 * PI * it["F"] * it["V"] * it["V"]) }
                solve("V") { sqrt(it["Q"] / (2.0 * PI * it["F"] * it["C"])) }
                solve("F") { it["Q"] / (2.0 * PI * it["C"] * it["V"] * it["V"]) }
            },
        ),
        notes = listOf("Per-phase capacitance. For a 3-phase delta bank, use line-to-line voltage and 1/3 of total kVAR per leg."),
        keywords = listOf("capacitor", "kvar", "uf", "microfarad", "power factor", "bank", "reactive"),
    )

    val all: List<Formula> = listOf(
        ohmsLaw,
        continuousLoad,
        voltageDrop(threePhase = false),
        voltageDrop(threePhase = true),
        acPower(threePhase = false),
        acPower(threePhase = true),
        wyeDelta,
        neutralCurrent,
        pfCorrection,
        capacitorKvarUf,
        motorCurrent(threePhase = true),
        motorCurrent(threePhase = false),
        motorTorqueRpm,
        synchronousSpeed,
        transformer(threePhase = true),
        transformer(threePhase = false),
        transformerRatio,
        shortCircuitCurrent,
        impedance,
        inductiveReactance,
        capacitiveReactance,
        resonantFrequency,
        voltageDivider,
        resistors,
        resistanceTemperature,
        btuWatts,
        solarArrayYield,
        solarStringVoc,
        solarOcpdSizing,
        solarBatteryBank,
        batteryRuntime,
        energy,
        efficiency,
    )

    fun find(id: String): Formula? = all.firstOrNull { it.id == id }

    val default: Formula get() = ohmsLaw

    init {
        val dupes = all.groupBy { it.id }.filterValues { it.size > 1 }.keys
        check(dupes.isEmpty()) { "Duplicate formula ids: $dupes" }
    }
}
