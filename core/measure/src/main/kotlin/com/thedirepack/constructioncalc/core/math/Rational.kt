package com.thedirepack.constructioncalc.core.math

import com.thedirepack.constructioncalc.verified.Rationals.Fraction
import java.math.BigDecimal
import java.math.BigInteger
import com.thedirepack.constructioncalc.verified.Rationals.__default as Rationals

/**
 * An exact fraction. All measurement math runs on these so that values like 3/16" never pick up
 * floating-point error; rounding only happens when a value is formatted for display.
 *
 * The arithmetic is proven in Rationals.dfy (:core:verified). This class checks the preconditions
 * those proofs rely on and converts to and from Java number types and text.
 */
class Rational private constructor(internal val fraction: Fraction) : Comparable<Rational> {

    val numerator: BigInteger get() = fraction.dtor_num()
    val denominator: BigInteger get() = fraction.dtor_den()

    val signum: Int get() = numerator.signum()
    val isZero: Boolean get() = signum == 0
    val isInteger: Boolean get() = denominator == BigInteger.ONE

    operator fun plus(other: Rational) = Rational(Rationals.Add(fraction, other.fraction))

    operator fun minus(other: Rational) = Rational(Rationals.Sub(fraction, other.fraction))

    operator fun times(other: Rational) = Rational(Rationals.Mul(fraction, other.fraction))

    operator fun div(other: Rational): Rational {
        if (other.isZero) throw ArithmeticException("Division by zero")
        return Rational(Rationals.Div(fraction, other.fraction))
    }

    operator fun unaryMinus() = Rational(Rationals.Neg(fraction))

    fun abs() = Rational(Rationals.AbsValue(fraction))

    /**
     * Rounds `this * step` to the nearest integer, halves rounding away from zero.
     * `roundToSteps(16)` gives the number of sixteenths closest to this value.
     */
    fun roundToSteps(step: Long): BigInteger = Rationals.RoundToSteps(fraction, BigInteger.valueOf(step))

    /** Rounds `this * step` down toward negative infinity (floor) to an integer number of steps. */
    fun floorToSteps(step: Long): BigInteger = Rationals.FloorToSteps(fraction, BigInteger.valueOf(step))

    /** Rounds `this * step` up toward positive infinity (ceiling) to an integer number of steps. */
    fun ceilToSteps(step: Long): BigInteger = Rationals.CeilToSteps(fraction, BigInteger.valueOf(step))

    /** Rounded to [scale] decimal places, halves away from zero. */
    fun toBigDecimal(scale: Int): BigDecimal {
        val unscaled = if (scale >= 0) {
            Rationals.RoundToSteps(fraction, BigInteger.TEN.pow(scale))
        } else if (isZero) {
            BigInteger.ZERO
        } else {
            val decimalStep = BigInteger.TEN.pow(Math.negateExact(scale))
            Rationals.RoundRatio(numerator, denominator * decimalStep)
        }
        return BigDecimal(unscaled, scale)
    }

    fun toDouble(): Double = toBigDecimal(17).toDouble()

    override fun compareTo(other: Rational): Int = Rationals.Compare(fraction, other.fraction).toInt()

    override fun equals(other: Any?) = other is Rational && fraction == other.fraction

    override fun hashCode() = 31 * numerator.hashCode() + denominator.hashCode()

    override fun toString() = if (isInteger) "$numerator" else "$numerator/$denominator"

    companion object {
        internal fun fromVerified(fraction: Fraction) = Rational(fraction)

        val ZERO = of(0)
        val ONE = of(1)

        fun of(numerator: BigInteger, denominator: BigInteger = BigInteger.ONE): Rational {
            if (denominator.signum() == 0) throw ArithmeticException("Division by zero")
            return Rational(Rationals.Of(numerator, denominator))
        }

        fun of(numerator: Long, denominator: Long = 1) =
            of(BigInteger.valueOf(numerator), BigInteger.valueOf(denominator))

        /** Exact value of a decimal. */
        fun of(value: BigDecimal): Rational = if (value.scale() <= 0) {
            of(value.toBigIntegerExact())
        } else {
            of(value.unscaledValue(), BigInteger.TEN.pow(value.scale()))
        }

        /**
         * The decimal a [Double] prints as (0.1 → 1/10, not the binary approximation). Use for
         * results of formulas that need floating point (roots, logs, trig).
         */
        fun of(value: Double): Rational {
            require(value.isFinite()) { "Not a finite number: $value" }
            return of(BigDecimal.valueOf(value))
        }

        /** Parses [toString] output: "12", "-3", "7/16", "-25/2". Also accepts decimals like "2.5". */
        fun parse(text: String): Rational {
            val slash = text.indexOf('/')
            if (slash < 0) {
                val decimal = BigDecimal(text)
                // A short exponent must not expand into an arbitrarily large numerator or denominator.
                val maxScale = text.length.toLong() + 10_000
                require(decimal.scale().toLong() in -maxScale..maxScale) { "Decimal exponent is too large" }
                return of(decimal)
            }
            return of(BigInteger(text.substring(0, slash)), BigInteger(text.substring(slash + 1)))
        }

        /** Parses an unsigned decimal such as "12", "12.375", ".5" or "5." exactly. */
        fun parseDecimal(text: String): Rational {
            require(text.isNotEmpty() && text != "." && text.count { it == '.' } <= 1 &&
                text.all { it.isDigit() || it == '.' }) { "Not a number: $text" }
            return of(BigDecimal(if (text.endsWith('.')) text.dropLast(1) else text))
        }
    }
}
