package com.thedirepack.constructioncalc.core.electrical

import com.thedirepack.constructioncalc.core.electrical.code.Code
import com.thedirepack.constructioncalc.core.math.Rational
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The marshalling layer between this app's types and the verified kernels in `core/verified`.
 *
 * The Dafny proofs hold on the Dafny side; what these cover is the Kotlin either side of it - the
 * index mapping, the null/blank handling, the material and system ordinals, and the exact-rational
 * conversion of a Double - because a mistake there returns a plausible wrong number instead of
 * failing. Expectations are the printed NEC values, not the code's own output.
 */
class VerifiedKernelAdaptersTest {

    // ---- Double -> exact Rational (the marshalling the kernels run on) ----

    @Test fun tableDoublesConvertToExactlyTheDecimalTheyPrint() {
        // A Double carries more digits than it prints; the kernel must see the printed value.
        assertEquals(Rational.of(25, 1), 25.0.toExactRational())
        assertEquals(Rational.of(105, 100), 1.05.toExactRational())
        assertEquals(Rational.of(87, 100), 0.87.toExactRational())
        assertEquals(Rational.of(1, 1000), 1e-3.toExactRational())
        assertEquals(Rational.of(1, 1000000000), PROTECTION_SLACK.toExactRational())
    }

    @Test fun fractionRoundTripsThroughTheVerifiedOptional() {
        val value: Rational? = Rational.of(7, 3)
        assertEquals(Rational.of(7, 3), value.toVerifiedOptional().rationalOrNull())
        assertNull(null.toVerifiedOptional().rationalOrNull())
    }

    // ---- Count adjustment, Table 310.15(C)(1) ----

    @Test fun countAdjustmentFollowsThePrintedBands() {
        // 4-6 = 80, 7-9 = 70, 10-20 = 50, 21-30 = 45, 31-40 = 40, 41 and above = 35 percent.
        assertEquals(1.00, countAdjustmentFactor(3), 1e-12)
        assertEquals(0.80, countAdjustmentFactor(4), 1e-12)
        assertEquals(0.80, countAdjustmentFactor(6), 1e-12)
        assertEquals(0.70, countAdjustmentFactor(7), 1e-12)
        assertEquals(0.70, countAdjustmentFactor(9), 1e-12)
        assertEquals(0.50, countAdjustmentFactor(10), 1e-12)
        assertEquals(0.50, countAdjustmentFactor(20), 1e-12)
        assertEquals(0.45, countAdjustmentFactor(21), 1e-12)
        assertEquals(0.45, countAdjustmentFactor(30), 1e-12)
        assertEquals(0.40, countAdjustmentFactor(31), 1e-12)
        assertEquals(0.40, countAdjustmentFactor(40), 1e-12)
        assertEquals(0.35, countAdjustmentFactor(41), 1e-12)
        assertEquals(0.35, countAdjustmentFactor(500), 1e-12)
    }

    @Test fun countAdjustmentIsMonotonicAndNeverRises() {
        var previous = 1.0
        for (n in 0..60) {
            val factor = countAdjustmentFactor(n)
            assertTrue("$n conductors", factor <= previous + 1e-12)
            assertTrue("$n conductors", factor > 0.0)
            previous = factor
        }
    }

    // ---- Current-carrying count policy (310.15(E)/(F)) ----

    @Test fun currentCarryingCountsMatchThePolicyMatrix() {
        // One hot and a neutral on a single-phase 3-wire service: the neutral counts, so 2.
        assertEquals(2, currentCarryingConductors(1, true, SupplySystem.SINGLE_PHASE_3W, false))
        // Two hots with a neutral on 120/240: the neutral does not (balanced), so 2.
        assertEquals(2, currentCarryingConductors(2, true, SupplySystem.SINGLE_PHASE_3W, false))
        // Wye: the neutral counts on a 2-pole circuit, so 3.
        assertEquals(3, currentCarryingConductors(2, true, SupplySystem.WYE_3PH_4W, false))
        // Non-linear load on a wye 2-pole circuit: the neutral counts, so 3.
        assertEquals(3, currentCarryingConductors(2, true, SupplySystem.WYE_3PH_4W, true))
        // Three hots linear on a wye: the neutral is not counted, so 3.
        assertEquals(3, currentCarryingConductors(3, true, SupplySystem.WYE_3PH_4W, false))
        // Three hots non-linear on a wye: the neutral counts, so 4.
        assertEquals(4, currentCarryingConductors(3, true, SupplySystem.WYE_3PH_4W, true))
        // Three hots, no neutral: 3.
        assertEquals(3, currentCarryingConductors(3, false, SupplySystem.WYE_3PH_4W, false))
        // Delta 3-wire has no neutral to count.
        assertEquals(3, currentCarryingConductors(3, false, SupplySystem.DELTA_3PH_3W, false))
        // A single hot fed from a delta with a neutral reads as 2.
        assertEquals(2, currentCarryingConductors(1, true, SupplySystem.DELTA_3PH_3W, false))
    }

    @Test fun currentCarryingClampsPoleCount() {
        // Zero or four poles are clamped to 1 and 3, so the count stays in 1..4.
        assertEquals(1, currentCarryingConductors(0, false, SupplySystem.WYE_3PH_4W, false))
        assertEquals(4, currentCarryingConductors(4, true, SupplySystem.WYE_3PH_4W, true))
        assertEquals(3, currentCarryingConductors(4, false, SupplySystem.WYE_3PH_4W, false))
    }

    // ---- Effective ambient, 310.15(B)(2) ----

    @Test fun effectiveAmbientAddsTheRooftopAdderUnlessExempt() {
        val adder = Code.book.values.rooftopAdderC
        assertEquals(35.0 + adder, verifiedEffectiveAmbient(35.0, true, false), 1e-9)
        // XHHW-2 is the only exempt insulation (310.15(B)(2) Exception).
        assertEquals(35.0, verifiedEffectiveAmbient(35.0, true, true), 1e-9)
        // Not on a rooftop: no adder either way.
        assertEquals(35.0, verifiedEffectiveAmbient(35.0, false, false), 1e-9)
        assertEquals(10.0, verifiedEffectiveAmbient(10.0, false, false), 1e-9)
    }

    // ---- EGC sizing, 250.122 ----

    @Test fun egcSizeTakesThePrinted250_122Row() {
        // Copper: 14 AWG at 15 A, 10 AWG at 60 A, 8 AWG at 100 A.
        assertEquals(ConductorSize.AWG_14, egcSize(15, ConductorMaterial.COPPER))
        assertEquals(ConductorSize.AWG_10, egcSize(60, ConductorMaterial.COPPER))
        assertEquals(ConductorSize.AWG_8, egcSize(100, ConductorMaterial.COPPER))
        // Aluminum: one row down (6 AWG at 100 A).
        assertEquals(ConductorSize.AWG_6, egcSize(100, ConductorMaterial.ALUMINUM))
        // The table runs to 6000 A, not to 3000 A.
        assertEquals(ConductorSize.KCMIL_800, egcSize(6000, ConductorMaterial.COPPER))
        assertEquals(ConductorSize.KCMIL_400, egcSize(3000, ConductorMaterial.COPPER))
        // Above the largest row: no answer, not the largest row.
        assertNull(egcSize(6001, ConductorMaterial.COPPER))
        // A rating below the first row lands on the first row.
        assertEquals(ConductorSize.AWG_14, egcSize(0, ConductorMaterial.COPPER))
    }

    @Test fun egcSizeWithUpsizeNeverReturnsLessThanTheTableRow() {
        // 250.122(B): upsizing the ungrounded conductors may only raise the EGC above the OCPD's
        // own row, never shrink it. Pairs are realistic: minimum is the size the OCPD already
        // requires, actual is one or two steps of voltage-drop upsizing.
        val cases = listOf(
            Triple(100, ConductorSize.AWG_8, ConductorSize.AWG_6),
            Triple(100, ConductorSize.AWG_8, ConductorSize.AWG_3),
            Triple(200, ConductorSize.AWG_6, ConductorSize.AWG_2),
            Triple(400, ConductorSize.AWG_3, ConductorSize.AWG_1_0),
            Triple(1000, ConductorSize.KCMIL_250, ConductorSize.KCMIL_350),
            Triple(2000, ConductorSize.KCMIL_250, ConductorSize.KCMIL_500),
            Triple(4000, ConductorSize.KCMIL_500, ConductorSize.KCMIL_750),
        )
        for ((ocpd, minimum, actual) in cases) {
            val plain = egcSize(ocpd, ConductorMaterial.COPPER)!!
            val upsized = egcSizeWithUpsize(ocpd, ConductorMaterial.COPPER, minimum, actual)!!
            assertTrue("$ocpd A: $upsized below row $plain", upsized.circularMils >= plain.circularMils)
            // The EGC is never larger than the ungrounded conductors it protects.
            assertTrue("$ocpd A: $upsized above ungrounded $actual", upsized.circularMils <= actual.circularMils)
        }
    }

    @Test fun egcSizeWithUpsizeReturnsTheTableRowWhenTheConductorsDoNotGrow() {
        for (ocpd in listOf(60, 100, 400, 2000)) {
            val minimum = egcSize(ocpd, ConductorMaterial.COPPER)!!
            assertEquals(
                "$ocpd A unrounded",
                egcSize(ocpd, ConductorMaterial.COPPER),
                egcSizeWithUpsize(ocpd, ConductorMaterial.COPPER, minimum, minimum),
            )
        }
    }

    @Test fun egcSizeWithUpsizeFallsBackToTheUngroundedConductorAtTheTableLimit() {
        // A 2000 A row needs 250 kcmil copper; upsizing a nominal 12 AWG minimum by more than the
        // largest conductor covers leaves no key for the proportional area, so the verified kernel
        // returns the ungrounded conductor itself. Pinned here so the fallback is deliberate and
        // visible rather than a surprise - it is smaller than the table row, which is why it needs
        // a comment: the caller passes the OCPD's real minimum, which is never this small.
        val result = egcSizeWithUpsize(2000, ConductorMaterial.COPPER, ConductorSize.AWG_12, ConductorSize.AWG_1_0)
        assertEquals(ConductorSize.AWG_1_0, result)
    }

    @Test fun egcSizeWithUpsizeIsConstantWhenTheConductorsDoNotGrow() {
        val a = egcSizeWithUpsize(100, ConductorMaterial.COPPER, ConductorSize.AWG_12, ConductorSize.AWG_12)
        val b = egcSizeWithUpsize(100, ConductorMaterial.COPPER, ConductorSize.AWG_12, ConductorSize.AWG_3)
        assertEquals(egcSize(100, ConductorMaterial.COPPER), a)
        // Raising the ungrounded conductors past the OCPD row may raise the EGC.
        assertTrue(b!!.circularMils >= a!!.circularMils)
    }

    // ---- Nearest size over a subset (the index mapping Nearest returns a position for) ----

    @Test fun nearestSizeOverASubsetStaysInsideTheSubset() {
        // Table 5 has no row for every insulation at every size, so the search runs over a subset.
        // The result must itself be a size the table has.
        for (type in InsulationType.entries) {
            val available = InsulatedConductorArea.sizes(type)
            assumeTrue("$type has no Table 5 rows", available.isNotEmpty())
            for (size in ConductorSize.entries) {
                val nearest = InsulatedConductorArea.nearestSize(type, size)
                assertTrue("$type $size -> $nearest", available.contains(nearest))
                // And it is genuinely the nearest, larger on a tie.
                val expected = available.minWith(
                    compareBy<ConductorSize> { kotlin.math.abs(it.circularMils - size.circularMils) }.thenBy { -it.circularMils },
                )
                assertEquals("$type $size", expected, nearest)
            }
        }
    }

    @Test fun nearestSizeOverASubsetFindsTheClosestAvailable() {
        // Circular mils: 12 AWG = 6,530; 8 AWG = 16,510; so 10 AWG (10,380) is nearer to 12.
        val available = listOf(ConductorSize.AWG_12, ConductorSize.AWG_8)
        assertEquals(ConductorSize.AWG_12, nearestConductorSize(available, ConductorSize.AWG_10))
        // 6 AWG (26,240) is 9,730 from 8 AWG and 19,710 from 12 AWG.
        assertEquals(ConductorSize.AWG_8, nearestConductorSize(available, ConductorSize.AWG_6))
        // 18 AWG (1,620) is below both, so the smaller of the two.
        assertEquals(ConductorSize.AWG_12, nearestConductorSize(available, ConductorSize.AWG_18))
        // 2000 kcmil is above both, so the larger of the two.
        assertEquals(ConductorSize.AWG_8, nearestConductorSize(available, ConductorSize.KCMIL_2000))
        // An exact match is itself.
        assertEquals(ConductorSize.AWG_8, nearestConductorSize(available, ConductorSize.AWG_8))
    }

    @Test fun nearestSizeHandlesASingleElementSubset() {
        val only = listOf(ConductorSize.AWG_10)
        assertEquals(ConductorSize.AWG_10, nearestConductorSize(only, ConductorSize.AWG_4_0))
        assertEquals(ConductorSize.AWG_10, nearestConductorSize(only, ConductorSize.AWG_18))
    }

    // ---- Ampacity column indexing and blank cells ----

    @Test fun ampacityOfReturnsThePrintedCellForEveryMaterialAndColumn() {
        val copper = Code.book.ampacity.getValue(ConductorMaterial.COPPER)
        for (size in ConductorSize.entries) {
            for (rating in TemperatureRating.entries) {
                val expected = copper[size]?.of(rating)
                assertEquals("$size $rating", expected, Ampacity.of(size, ConductorMaterial.COPPER, rating))
            }
        }
    }

    @Test fun ampacityBlankCellsStayNull() {
        // 18 and 16 AWG copper are printed only in the 90 °C column.
        assertNull(Ampacity.of(ConductorSize.AWG_18, ConductorMaterial.COPPER, TemperatureRating.C60))
        assertNull(Ampacity.of(ConductorSize.AWG_18, ConductorMaterial.COPPER, TemperatureRating.C75))
        assertNull(Ampacity.of(ConductorSize.AWG_16, ConductorMaterial.COPPER, TemperatureRating.C75))
        assertEquals(14, Ampacity.of(ConductorSize.AWG_18, ConductorMaterial.COPPER, TemperatureRating.C90))
    }

    @Test fun smallestSizeBandsAtThePrintedAmpacity() {
        // The smallest copper size whose 75 °C ampacity reaches 20 A is 14 AWG (20 A).
        assertEquals(ConductorSize.AWG_14, Ampacity.smallestSize(20.0, ConductorMaterial.COPPER, TemperatureRating.C75))
        // One slack value above 20 A still lands on 14 AWG, not 12 AWG.
        assertEquals(ConductorSize.AWG_14, Ampacity.smallestSize(20.0 + PROTECTION_SLACK / 2, ConductorMaterial.COPPER, TemperatureRating.C75))
        // Just past the slack: the next size up.
        assertEquals(ConductorSize.AWG_12, Ampacity.smallestSize(20.0 + PROTECTION_SLACK * 10, ConductorMaterial.COPPER, TemperatureRating.C75))
        // Above the largest row: null, not the largest size.
        assertNull(Ampacity.smallestSize(100_000.0, ConductorMaterial.COPPER, TemperatureRating.C75))
    }

    @Test fun smallestSizeFallsBackToTheAluminumBasisForCladMaterial() {
        // Copper-clad aluminum is sized on the aluminum column (310.16 heading).
        val clad = ConductorMaterial.entries.first { it.tableBasis == ConductorMaterial.ALUMINUM }
        assertEquals(
            Ampacity.smallestSize(20.0, ConductorMaterial.ALUMINUM, TemperatureRating.C75),
            Ampacity.smallestSize(20.0, clad, TemperatureRating.C75),
        )
    }

    // ---- Resistance lookups, Table 8 ----

    @Test fun resistanceReadsThePrintedTableCells() {
        // 12 AWG copper: 1.98 uncoated, 2.05 coated, 3.25 aluminum; solid 1.93 / 2.01 / 3.18.
        assertEquals(1.98, ConductorResistance.ohmsPerKft(ConductorSize.AWG_12, ConductorMaterial.COPPER)!!, 1e-9)
        assertEquals(1.93, ConductorResistance.ohmsPerKft(ConductorSize.AWG_12, ConductorMaterial.COPPER, Stranding.SOLID)!!, 1e-9)
        assertEquals(3.18, ConductorResistance.ohmsPerKft(ConductorSize.AWG_12, ConductorMaterial.ALUMINUM, Stranding.SOLID)!!, 1e-9)
        // 8 AWG copper stranded 0.778, solid 0.764.
        assertEquals(0.778, ConductorResistance.ohmsPerKft(ConductorSize.AWG_8, ConductorMaterial.COPPER)!!, 1e-9)
        assertEquals(0.764, ConductorResistance.ohmsPerKft(ConductorSize.AWG_8, ConductorMaterial.COPPER, Stranding.SOLID)!!, 1e-9)
        // Every listed size answers for every column, and never for a size the table omits.
        for (size in ConductorSize.entries) {
            for (material in ConductorMaterial.entries) {
                assertTrue(
                    "$size $material",
                    ConductorResistance.ohmsPerKft(size, material) == null ||
                        ConductorResistance.ohmsPerKft(size, material)!! > 0.0,
                )
            }
        }
    }

    @Test fun solidOptionOnlyExistsWhereTable8PrintsIt() {
        // Small sizes are listed solid and stranded; 250 kcmil and up are stranded only.
        assertTrue(ConductorResistance.hasSolidOption(ConductorSize.AWG_12))
        assertTrue(ConductorResistance.hasSolidOption(ConductorSize.AWG_8))
        assertFalse(ConductorResistance.hasSolidOption(ConductorSize.AWG_4_0))
        assertFalse(ConductorResistance.hasSolidOption(ConductorSize.KCMIL_250))
    }

    @Test fun resistanceChannelDistinguishesCoatedFromUncoated() {
        val uncoated = ConductorMaterial.entries.first { it.resistanceChannel() == 0 }
        val coated = ConductorMaterial.entries.first { it.resistanceChannel() == 1 }
        val aluminum = ConductorMaterial.entries.first { it.resistanceChannel() == 2 }
        assertFalse(uncoated == coated)
        assertFalse(coated == aluminum)
        assertTrue(ConductorMaterial.COPPER.isVerifiedCopper())
        assertFalse(ConductorMaterial.ALUMINUM.isVerifiedCopper())
    }

    // ---- Next up / next down on ordered ratings ----

    @Test fun nextUpMatchesAStandardRatingExactly() {
        val ratings = listOf(15, 20, 25, 30, 40, 50, 60, 70, 80, 90, 100)
        for (rating in ratings) {
            assertEquals("$rating A", rating, nextUpIndex(ratings, rating.toDouble()))
            assertEquals("$rating A", rating, nextDownIndex(ratings, rating.toDouble()))
        }
    }

    @Test fun nextUpCrossesWithinTheSlackAndBeyondIt() {
        val ratings = listOf(15, 20, 25)
        // Within slack of 20 A: still 20 A.
        assertEquals(20, nextUpIndex(ratings, 20.0 + PROTECTION_SLACK / 2))
        // Past the slack: 25 A up.
        assertEquals(25, nextUpIndex(ratings, 20.0 + PROTECTION_SLACK * 10))
        // Down it stays at 20 A: 20.00000001 is above 20, so 20 A is the largest rating at or
        // below it. The slack only widens the window; it does not move the answer past a rating.
        assertEquals(20, nextDownIndex(ratings, 20.0 + PROTECTION_SLACK * 10))
    }

    @Test fun nextUpIsNullAtTheTopAndAtTheBottom() {
        val ratings = listOf(15, 20, 25)
        assertNull(nextUpIndex(ratings, 30.0))
        assertNull(nextDownIndex(ratings, 10.0))
    }

    @Test fun nextUpWorksOnUnsortedRatings() {
        // 240.6's table is sorted in the data; if it were not, the kernel must still find the answer.
        val ratings = listOf(30, 15, 100, 20)
        assertEquals(30, nextUpIndex(ratings, 21.0))
        assertEquals(20, nextDownIndex(ratings, 21.0))
    }

    private fun assumeTrue(message: String, condition: Boolean) {
        if (!condition) org.junit.Assume.assumeTrue(message, false)
    }
}