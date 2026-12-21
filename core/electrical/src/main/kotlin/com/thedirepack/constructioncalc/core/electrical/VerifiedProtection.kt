package com.thedirepack.constructioncalc.core.electrical

import com.thedirepack.constructioncalc.core.electrical.code.AmbientBand
import com.thedirepack.constructioncalc.core.electrical.code.Code
import com.thedirepack.constructioncalc.core.electrical.code.CountAdjustmentBand
import com.thedirepack.constructioncalc.core.electrical.code.EgcRow
import com.thedirepack.constructioncalc.core.math.Rational
import com.thedirepack.constructioncalc.verified.Protection.__default as Protection
import com.thedirepack.constructioncalc.verified.Protection.AmbientBand as VerifiedAmbientBand
import com.thedirepack.constructioncalc.verified.Protection.CountBand as VerifiedCountBand
import com.thedirepack.constructioncalc.verified.Protection.EgcRow as VerifiedEgcRow
import com.thedirepack.constructioncalc.verified.Protection.Optional as VerifiedProtectionOptional
import com.thedirepack.constructioncalc.verified.Rationals.Fraction
import dafny.DafnySequence
import dafny.TypeDescriptor
import java.math.BigInteger

/**
 * The verified protection and derating kernel's input for this app's edition data. Selection,
 * ceiling bands, ordered-rating search, proportional EGC upsizing and the CCC policy come from
 * Protection.dfy; see docs/plans/dafny-port-audit.md §11.
 */

internal val PROTECTION_SLACK: Double = 1e-9

internal fun verifiedSlack(): Fraction = PROTECTION_SLACK.toExactRational().toVerifiedFraction()

internal fun ambientBands(): DafnySequence<VerifiedAmbientBand> =
    DafnySequence.fromList(
        VerifiedAmbientBand._typeDescriptor(),
        Code.book.ambientCorrection.map { it.toVerifiedAmbientBand() },
    )

private fun AmbientBand.toVerifiedAmbientBand(): VerifiedAmbientBand {
    val none = VerifiedProtectionOptional.create_None(Fraction._typeDescriptor())
    fun verified(value: Double?): VerifiedProtectionOptional<Fraction> =
        value?.let { it.toExactRational().toVerifiedFraction().toVerifiedOptional() } ?: none
    return VerifiedAmbientBand.create(
        BigInteger.valueOf(maxC.toLong()),
        verified(c60),
        verified(c75),
        verified(c90),
    )
}

internal fun Fraction.toVerifiedOptional(): VerifiedProtectionOptional<Fraction> =
    VerifiedProtectionOptional.create_Some(Fraction._typeDescriptor(), this)

internal fun VerifiedProtectionOptional<Fraction>.rationalOrNull(): Rational? =
    if (is_None()) null else fromVerifiedFraction(dtor_value())

internal fun ambientFactor(ambientC: Double, rating: TemperatureRating): Rational? =
    Protection.AmbientFactor(
        ambientBands(),
        ambientC.toExactRational().toVerifiedFraction(),
        verifiedSlack(),
        rating.ordinal.toVerifiedInt(),
    ).rationalOrNull()

internal fun verifiedEffectiveAmbient(ambientC: Double, rooftopUnder3_4In: Boolean, exempt: Boolean): Double =
    fromVerifiedFraction(
        Protection.EffectiveAmbient(
            ambientC.toExactRational().toVerifiedFraction(),
            Code.book.values.rooftopAdderC.toExactRational().toVerifiedFraction(),
            rooftopUnder3_4In,
            exempt,
        ),
    ).toDouble()

internal fun countBands(): DafnySequence<VerifiedCountBand> =
    DafnySequence.fromList(
        VerifiedCountBand._typeDescriptor(),
        Code.book.conductorCountAdjustment.map { it.toVerifiedCountBand() },
    )

private fun CountAdjustmentBand.toVerifiedCountBand(): VerifiedCountBand =
    VerifiedCountBand.create(
        BigInteger.valueOf(from.toLong()),
        BigInteger.valueOf((to ?: from).toLong()),
        to != null,
        factor.toExactRational().toVerifiedFraction(),
    )

internal fun countAdjustmentFactor(currentCarrying: Int): Double =
    fromVerifiedFraction(
        Protection.CountAdjustment(
            countBands(),
            BigInteger.valueOf(currentCarrying.coerceAtLeast(0).toLong()),
            Rational.ONE.toVerifiedFraction(),
        ),
    ).toDouble()

internal fun standardRatings(ratings: List<Int>): DafnySequence<BigInteger> =
    DafnySequence.fromList(
        TypeDescriptor.BIG_INTEGER,
        ratings.map { BigInteger.valueOf(it.toLong()) },
    )

internal fun nextUpIndex(ratings: List<Int>, amps: Double): Int? {
    val verified = Protection.NextUp(
        standardRatings(ratings),
        amps.toExactRational().toVerifiedFraction(),
        verifiedSlack(),
    )
    return if (verified.is_None()) null else ratings[verified.dtor_value().toInt()]
}

internal fun nextDownIndex(ratings: List<Int>, amps: Double): Int? {
    val verified = Protection.NextDown(
        standardRatings(ratings),
        amps.toExactRational().toVerifiedFraction(),
        verifiedSlack(),
    )
    return if (verified.is_None()) null else ratings[verified.dtor_value().toInt()]
}

internal fun egcRows(): DafnySequence<VerifiedEgcRow> =
    DafnySequence.fromList(
        VerifiedEgcRow._typeDescriptor(),
        Code.book.equipmentGroundingConductors.map {
            VerifiedEgcRow.create(
                BigInteger.valueOf(it.maxOcpdAmps.toLong()),
                BigInteger.valueOf(it.copper.circularMils.toLong()),
                BigInteger.valueOf(it.aluminum.circularMils.toLong()),
            )
        },
    )

internal fun conductorSizeFromCircularMils(cmil: Int): ConductorSize =
    ConductorSize.entries.first { it.circularMils == cmil }

internal fun egcSize(ocpdAmps: Int, material: ConductorMaterial): ConductorSize? {
    val selected = Protection.EgcSize(egcRows(), BigInteger.valueOf(ocpdAmps.coerceAtLeast(0).toLong()), material.isVerifiedCopper())
    return if (selected.is_None()) null else conductorSizeFromCircularMils(selected.dtor_value().toInt())
}

internal fun egcSizeWithUpsize(
    ocpdAmps: Int,
    material: ConductorMaterial,
    minimumUngrounded: ConductorSize,
    actualUngrounded: ConductorSize,
): ConductorSize? {
    val keys = DafnySequence.fromList(
        TypeDescriptor.BIG_INTEGER,
        ConductorSize.entries.map { BigInteger.valueOf(it.circularMils.toLong()) },
    )
    val selected = Protection.EgcSizeWithUpsize(
        egcRows(),
        BigInteger.valueOf(ocpdAmps.coerceAtLeast(0).toLong()),
        material.isVerifiedCopper(),
        keys,
        BigInteger.valueOf(minimumUngrounded.circularMils.toLong()),
        BigInteger.valueOf(actualUngrounded.circularMils.toLong()),
        verifiedSlack(),
    )
    return if (selected.is_None()) null else conductorSizeFromCircularMils(selected.dtor_value().toInt())
}

internal fun currentCarryingConductors(
    poles: Int,
    hasNeutral: Boolean,
    system: SupplySystem,
    nonlinear: Boolean,
): Int = Protection.CurrentCarrying(
    BigInteger.valueOf(poles.toLong()),
    hasNeutral,
    BigInteger.valueOf(system.ordinal.toLong()),
    nonlinear,
).toInt()