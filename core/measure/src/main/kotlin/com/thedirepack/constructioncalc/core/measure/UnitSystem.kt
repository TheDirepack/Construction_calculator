package com.thedirepack.constructioncalc.core.measure

import com.thedirepack.constructioncalc.core.math.Rational
import com.thedirepack.constructioncalc.verified.Formats.__default as Formats
import java.math.BigInteger
import java.math.RoundingMode

/** Imperial or metric: what every tool shows and expects by default. Stored values never change. */
enum class UnitSystem(val label: String) {
    IMPERIAL("Imperial"),
    METRIC("Metric"),
}

/** How feet and inches are joined in imperial lengths. */
enum class FeetInchStyle(val label: String) {
    /** `10' 4 3/16"`, like most calculators. */
    SPACE("10' 4 3/16\""),

    /** `10'-4 3/16"`, as on drawings. */
    HYPHEN("10'-4 3/16\""),

    /** `10-04-03`, architectural feet-inches-sixteenths notation. */
    ARCHITECTURAL("10-04-03"),
}

/** How fractional inches are rounded to a [Precision] step. */
enum class FractionRounding {
    NEAREST,
    UP,
    DOWN,
}

/** A metric length unit, in whole millimeters. */
enum class MetricLengthUnit(val symbol: String, val millimeters: Int) {
    MILLIMETERS("mm", 1),
    CENTIMETERS("cm", 10),
    METERS("m", 1000);

    companion object {
        fun fromSymbol(symbol: String): MetricLengthUnit? = entries.firstOrNull { it.symbol == symbol }
    }
}

/** Which unit metric lengths are shown in. */
enum class MetricDisplay(val label: String) {
    AUTO("Auto"),
    MILLIMETERS("mm"),
    CENTIMETERS("cm"),
    METERS("m"),
}

/** What metric lengths are rounded to, in tenths of a millimeter. */
enum class MetricResolution(val label: String, val tenthsOfMm: Int) {
    MILLIMETER("1 mm", 10),
    HALF_MILLIMETER("0.5 mm", 5),
    TENTH_MILLIMETER("0.1 mm", 1),
}

/**
 * Everything needed to show a length the way the user chose, in either system. Imperial uses
 * [precision] and [style]; metric uses [metricDisplay] and [metricResolution].
 */
data class LengthFormat(
    val system: UnitSystem = UnitSystem.IMPERIAL,
    val precision: Precision = Precision.DEFAULT,
    val style: LengthStyle = LengthStyle.FEET_INCHES,
    val metricDisplay: MetricDisplay = MetricDisplay.AUTO,
    val metricResolution: MetricResolution = MetricResolution.MILLIMETER,
    val feetInchStyle: FeetInchStyle = FeetInchStyle.SPACE,
    val rounding: FractionRounding = FractionRounding.NEAREST,
) {
    val isMetric: Boolean get() = system == UnitSystem.METRIC

    companion object {
        fun imperial(precision: Precision, style: LengthStyle) = LengthFormat(UnitSystem.IMPERIAL, precision, style)
    }
}

/** Metric display of exact inch-based quantities (1 in = 25.4 mm exactly). */
object MetricFormat {
    fun millimeters(inches: Rational): Rational =
        Rational.fromVerified(Formats.ToMillimeters(inches.fraction, BigInteger.ONE))

    /** The unit [display] picks for a length of [mm]. */
    fun unitFor(mm: Rational, display: MetricDisplay): MetricLengthUnit =
        MetricLengthUnit.entries.first {
            it.millimeters == Formats.MetricUnit(mm.fraction, BigInteger.valueOf(display.code.toLong())).toInt()
        }

    /** [inches] rounded to [resolution] and shown in the unit [display] picks: `1250 mm`, `3.048 m`. */
    fun length(inches: Rational, display: MetricDisplay = MetricDisplay.AUTO, resolution: MetricResolution = MetricResolution.MILLIMETER): String {
        val shown = Formats.LengthDisplay(
            inches.fraction,
            BigInteger.valueOf(display.code.toLong()),
            BigInteger.valueOf(resolution.tenthsOfMm.toLong()),
        )
        val unit = MetricLengthUnit.entries.first { it.millimeters == shown.dtor_millimetersPerUnit().toInt() }
        val value = Rational.fromVerified(shown.dtor_amount())
        val mmDecimals = if (resolution == MetricResolution.MILLIMETER) 0 else 1
        val decimals = mmDecimals + when (unit) {
            MetricLengthUnit.MILLIMETERS -> 0
            MetricLengthUnit.CENTIMETERS -> 1
            MetricLengthUnit.METERS -> 3
        }
        val text = if (unit == MetricLengthUnit.METERS) fixed(value, decimals) else MeasureFormat.decimal(value, decimals)
        return "$text ${unit.symbol}"
    }

    /** m² from 0.01 m² up, mm² below (conduit and wire areas). */
    fun area(squareInches: Rational): String {
        val shown = Formats.AreaDisplay(squareInches.fraction)
        val amount = Rational.fromVerified(shown.dtor_amount())
        return if (shown.dtor_useMeters()) fixed(amount, 3) + " m²" else MeasureFormat.decimal(amount, 1) + " mm²"
    }

    /** m³ from 0.1 m³ up, liters below. */
    fun volume(cubicInches: Rational): String {
        val shown = Formats.VolumeDisplay(cubicInches.fraction)
        val amount = Rational.fromVerified(shown.dtor_amount())
        return if (shown.dtor_useMeters()) fixed(amount, 3) + " m³" else MeasureFormat.decimal(amount, 2) + " L"
    }

    /** Dafny side of [MetricDisplay]: 0 auto, otherwise whole millimeters per unit. */
    private val MetricDisplay.code: Int
        get() = when (this) {
            MetricDisplay.AUTO -> 0
            MetricDisplay.MILLIMETERS -> 1
            MetricDisplay.CENTIMETERS -> 10
            MetricDisplay.METERS -> 1000
        }

    private fun fixed(value: Rational, decimals: Int): String {
        val text = value.toBigDecimal(decimals + 2).setScale(decimals, RoundingMode.HALF_UP).toPlainString()
        return (if (text.trimStart('-').all { it == '0' || it == '.' }) text.trimStart('-') else text).replace('-', '−')
    }
}
