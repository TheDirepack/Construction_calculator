package com.thedirepack.constructioncalc.core.electrical.code

import com.thedirepack.constructioncalc.verified.CodeBooks.Amendment as VerifiedAmendment
import com.thedirepack.constructioncalc.verified.CodeBooks.__default as CodeBooks
import com.thedirepack.constructioncalc.verified.CodeBooks.Optional as VerifiedOptional
import com.thedirepack.constructioncalc.verified.CodeBooks.Profile as VerifiedProfile
import com.thedirepack.constructioncalc.verified.CodeBooks.RegionalEntry
import dafny.DafnySequence
import java.math.BigInteger

/**
 * The verified code-book kernel's input and output for this app's typed vocabulary.
 *
 * The Kotlin enums stay the names, labels and citation registry. Here they become the kernel's
 * typed keys (enum indexes), and the amendment data keeps its own objects so a resolution can hand
 * back the exact [RegionalAmendment] that won for a rule. See
 * docs/plans/dafny-port-audit.md §8.
 */

/** Rule index used by the verified kernel, in edition-independent order. */
internal val CodeRule.key: Int get() = ordinal

internal val CodeEdition.key: Int get() = ordinal

internal val ruleKeyCount: Int get() = CodeRule.entries.size

internal fun BigInteger.asRuleKey(): Int = toInt()

private fun Int.toVerifiedInt(): BigInteger = BigInteger.valueOf(toLong())

/**
 * The citation and value rule masks for this amendment, over every [CodeRule]. The order is the
 * enum order, so a rule index is stable across calls and unique by construction.
 */
internal fun RegionalAmendment.toVerifiedAmendment(): VerifiedAmendment {
    val rules = CodeRule.entries
    val citations = DafnySequence.of(*rules.map { it in citationOverrides }.toBooleanArray())
    val values = DafnySequence.of(*rules.map { it in valueRules }.toBooleanArray())
    return VerifiedAmendment.create(
        rules.size.toVerifiedInt(),
        citations,
        values,
        notes.size.toVerifiedInt(),
        valuesOverride != null,
        valuesTransform != null,
        loadCalculationTransform != null,
    )
}

/** One row of a jurisdiction's amendment map, keeping the amendment object a verified row points at. */
internal class RegionalAmendmentRow(val edition: CodeEdition, val amendment: RegionalAmendment)

/** All amendments a jurisdiction has entered, in edition-key order. */
internal fun CodeRegion.regionalAmendmentRows(): List<RegionalAmendmentRow> =
    CodeEdition.entries.mapNotNull { edition ->
        amendments[edition]?.let { RegionalAmendmentRow(edition, it) }
    }

internal fun List<RegionalAmendmentRow>.toVerifiedEntries(): DafnySequence<RegionalEntry> =
    DafnySequence.fromList(
        RegionalEntry._typeDescriptor(),
        map { RegionalEntry.create(it.edition.key.toVerifiedInt(), it.amendment.toVerifiedAmendment()) },
    )

internal fun CodeProfile.toVerifiedProfile(
    selectedImplemented: Boolean,
    fallbackEdition: CodeEdition,
    region: CodeRegion,
    regionRows: List<RegionalAmendmentRow>,
): VerifiedProfile {
    val custom: VerifiedOptional<VerifiedAmendment> = customAmendment?.let {
        VerifiedOptional.create_Some(VerifiedAmendment._typeDescriptor(), it.toVerifiedAmendment())
    } ?: VerifiedOptional.create_None(VerifiedAmendment._typeDescriptor())
    return VerifiedProfile.create(
        edition.key.toVerifiedInt(),
        selectedImplemented,
        fallbackEdition.key.toVerifiedInt(),
        regionRows.toVerifiedEntries(),
        custom,
        ruleKeyCount.toVerifiedInt(),
        region.isNational,
        region.id == CodeRegions.CUSTOM_ID,
    )
}

/** `AmendmentFor` as a nullable row, without moving the selection decision back to Kotlin. */
internal fun CodeRegion.toVerifiedAmendmentFor(edition: CodeEdition): RegionalAmendment? {
    val rows = regionalAmendmentRows()
    if (rows.isEmpty()) return null
    val selected = CodeBooks.AmendmentFor(edition.key.toVerifiedInt(), rows.toVerifiedEntries())
    if (selected.is_None()) return null
    return rows[selected.dtor_value().asRuleKey()].amendment
}

internal val RegionalAmendment.isEmpty: Boolean
    get() = CodeBooks.IsEmptyAmendment(toVerifiedAmendment())

internal val RegionalAmendment.amendedRules: Set<CodeRule>
    get() = CodeRule.entries.filter { CodeBooks.AmendmentCovers(toVerifiedAmendment(), it.key.toVerifiedInt()) }.toSet()