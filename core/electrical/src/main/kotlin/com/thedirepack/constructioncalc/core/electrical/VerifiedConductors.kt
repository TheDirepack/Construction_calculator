package com.thedirepack.constructioncalc.core.electrical

import com.thedirepack.constructioncalc.core.electrical.code.ResistanceRow
import com.thedirepack.constructioncalc.core.math.Rational
import com.thedirepack.constructioncalc.verified.Conductors.__default as Conductors
import com.thedirepack.constructioncalc.verified.Conductors.Cell as VerifiedCell
import com.thedirepack.constructioncalc.verified.Conductors.Optional as VerifiedOptional
import com.thedirepack.constructioncalc.verified.Conductors.ResistanceRow as VerifiedResistanceRow
import com.thedirepack.constructioncalc.verified.Rationals.Fraction
import com.thedirepack.constructioncalc.verified.Rationals.__default as VerifiedRationals
import dafny.DafnySequence
import dafny.TypeDescriptor
import java.math.BigDecimal
import java.math.BigInteger

/**
 * The verified conductor-table kernel's input and output for this app's vocabulary, so table
 * lookups run on the app's ordered [ConductorSize] keys and preserve null cells and material
 * fallbacks. See docs/plans/dafny-port-audit.md §9.
 */

internal fun Int.toVerifiedInt(): BigInteger = BigInteger.valueOf(toLong())

internal val conductorSizeCount: Int get() = ConductorSize.entries.size

internal val verifiedSizeKeys: List<BigInteger> get() = ConductorSize.entries.map { it.circularMils.toVerifiedInt() }

/** The printed decimal a Double displays, kept exact for thresholds and table values. */
internal fun Double.toExactRational(): Rational =
    Rational.parse(BigDecimal.valueOf(this).toPlainString())

internal fun Rational.toVerifiedFraction(): Fraction =
    VerifiedRationals.Of(numerator, denominator)

internal fun fromVerifiedFraction(fraction: Fraction): Rational =
    Rational.of(fraction.dtor_num(), fraction.dtor_den())

internal fun ConductorMaterial.verifiedBasisMaterial(): ConductorMaterial =
    if (isVerifiedCopper()) ConductorMaterial.COPPER else ConductorMaterial.ALUMINUM

internal fun ConductorMaterial.isVerifiedCopper(): Boolean =
    Conductors.IsCopper(ordinal.toVerifiedInt())

internal fun ConductorMaterial.resistanceChannel(): Int =
    Conductors.ResistanceChannel(ordinal.toVerifiedInt()).toInt()

internal fun ampacityCell(amps: Int?): VerifiedCell =
    if (amps != null && amps > 0) VerifiedCell.create_Rated(amps.toVerifiedInt()) else VerifiedCell.create_Blank()

internal fun ampacityColumn(cells: List<Int?>): DafnySequence<VerifiedCell> =
    DafnySequence.fromList(
        VerifiedCell._typeDescriptor(),
        ConductorSize.entries.mapIndexed { index, _ -> ampacityCell(cells.getOrNull(index)) },
    )

internal fun presenceColumn(present: (ConductorSize) -> Boolean): DafnySequence<VerifiedCell> =
    DafnySequence.fromList(
        VerifiedCell._typeDescriptor(),
        ConductorSize.entries.map {
            if (present(it)) VerifiedCell.create_Rated(BigInteger.ZERO) else VerifiedCell.create_Blank()
        },
    )

internal fun ratedSizes(cells: DafnySequence<VerifiedCell>): List<ConductorSize> =
    Conductors.RatedSizes(cells, BigInteger.ZERO).map { ConductorSize.entries[it.toInt()] }

internal fun smallestRatedSize(
    cells: DafnySequence<VerifiedCell>,
    requiredAmps: Double,
    slackAmps: Double,
): ConductorSize? {
    val selected = Conductors.FirstPassing(
        cells,
        requiredAmps.toExactRational().toVerifiedFraction(),
        slackAmps.toExactRational().toVerifiedFraction(),
        BigInteger.ZERO,
    )
    return if (selected.is_None()) null else ConductorSize.entries[selected.dtor_value().toInt()]
}

internal fun Rational?.toVerifiedOptional(): VerifiedOptional<Fraction> {
    val none = VerifiedOptional.create_None(Fraction._typeDescriptor())
    return this?.let {
        VerifiedOptional.create_Some(Fraction._typeDescriptor(), toVerifiedFraction())
    } ?: none
}

internal fun VerifiedOptional<Fraction>.rationalOrNull(): Rational? =
    if (is_None()) null else fromVerifiedFraction(dtor_value())

internal fun ResistanceRow.toVerifiedResistance(): VerifiedResistanceRow =
    VerifiedResistanceRow.create(
        uncoated.toExactRational().toVerifiedFraction(),
        coated.toExactRational().toVerifiedFraction(),
        aluminum.toExactRational().toVerifiedFraction(),
        uncoatedSolid?.toExactRational().toVerifiedOptional(),
        coatedSolid?.toExactRational().toVerifiedOptional(),
        aluminumSolid?.toExactRational().toVerifiedOptional(),
    )

internal fun resistanceValue(row: ResistanceRow, material: ConductorMaterial, solid: Boolean): Rational? =
    Conductors
        .ResistanceValue(row.toVerifiedResistance(), material.resistanceChannel().toVerifiedInt(), solid)
        .rationalOrNull()

internal fun ResistanceRow.hasSolidResistanceOption(): Boolean =
    Conductors.HasSolidOption(toVerifiedResistance(), BigInteger.ZERO)

internal fun nearestConductorSize(available: List<ConductorSize>, size: ConductorSize): ConductorSize {
    val keys = DafnySequence.fromList(TypeDescriptor.BIG_INTEGER, verifiedSizeKeys)
    val availableIndices = DafnySequence.fromList(
        TypeDescriptor.BIG_INTEGER,
        available.map { it.ordinal.toVerifiedInt() },
    )
    val winner = Conductors.Nearest(keys, availableIndices, size.ordinal.toVerifiedInt())
    return available[winner.toInt()]
}