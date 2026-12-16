package com.thedirepack.constructioncalc.core.measure

import com.thedirepack.constructioncalc.core.math.Rational
import com.thedirepack.constructioncalc.verified.Layouts.Layout as VerifiedLayout
import com.thedirepack.constructioncalc.verified.Layouts.Optional
import com.thedirepack.constructioncalc.verified.Layouts.__default as Layouts
import java.math.BigInteger

/**
 * Repeating layout mark calculator for studs, conduit hangers, strut supports, and balusters.
 *
 * All cumulative marks are measured from zero using exact [Rational] arithmetic so marks never
 * accumulate floating-point drift across a long run.
 */
object Spacing {

    /** Safety cap on generated marks to avoid excessive allocations for tiny spacings on huge spans. */
    const val MAX_MARKS = 500

    data class Layout(
        val totalSpan: Quantity,
        val usableSpan: Quantity,
        val spacing: Quantity,
        val startOffset: Quantity,
        val endOffset: Quantity,
        /** Cumulative layout marks measured from zero (exact [Quantity] lengths). */
        val marks: List<Quantity>,
        /** Distance left between the last regular mark and `totalSpan - endOffset`. */
        val remainder: Quantity,
        /** True if the result was capped at [MAX_MARKS]. */
        val truncated: Boolean = false,
    ) {
        val markCount: Int get() = marks.size
        val spaceCount: Int get() = (marks.size - 1).coerceAtLeast(0)
    }

    /**
     * Generates cumulative marks starting at [startOffset], stepping by [onCenter], up to
     * `totalSpan - endOffset`. If [includeEnd] is true and the last mark falls short of the usable
     * end, a final mark at `totalSpan - endOffset` is appended.
     *
     * Returns null if inputs are not [Dimension.LENGTH], [totalSpan] or [onCenter] is non-positive,
     * offsets are negative, or `startOffset + endOffset > totalSpan`.
     */
    fun bySpacing(
        totalSpan: Quantity,
        onCenter: Quantity,
        startOffset: Quantity = ZERO_LENGTH,
        endOffset: Quantity = ZERO_LENGTH,
        includeEnd: Boolean = false,
    ): Layout? {
        if (!validLength(totalSpan, positive = true)) return null
        if (!validLength(onCenter, positive = true)) return null
        if (!validLength(startOffset, positive = false)) return null
        if (!validLength(endOffset, positive = false)) return null

        val layout = Layouts.Regular(
            totalSpan.value.fraction, onCenter.value.fraction, startOffset.value.fraction, endOffset.value.fraction,
            MARK_LIMIT,
        ).toLayout(totalSpan, startOffset, endOffset) ?: return null

        // Keep the endpoint-append behavior at the adapter boundary when the regular marks fill the cap.
        return if (includeEnd && !layout.truncated && layout.remainder.value.signum > 0 && layout.markCount < MAX_MARKS) {
            layout.copy(marks = layout.marks + Quantity.inches(totalSpan.value - endOffset.value))
        } else {
            layout
        }
    }

    /**
     * Divides the usable span (`totalSpan - startOffset - endOffset`) into [spaces] equal intervals,
     * returning `spaces + 1` cumulative marks from `startOffset` to `totalSpan - endOffset`.
     */
    fun equalSpaces(
        totalSpan: Quantity,
        spaces: Int,
        startOffset: Quantity = ZERO_LENGTH,
        endOffset: Quantity = ZERO_LENGTH,
    ): Layout? {
        if (spaces <= 0) return null
        val result = equalLayout(totalSpan, spaces, startOffset, endOffset) ?: return null
        // Preserve the public API's overflow failure for this legacy input.
        if (spaces == Int.MAX_VALUE) throw IllegalArgumentException("Illegal Capacity: ${Int.MIN_VALUE}")
        return result
    }

    /**
     * Places [count] evenly spaced marks across the usable span (`totalSpan - startOffset - endOffset`).
     * For `count == 1`, places a single centered mark; for `count >= 2`, divides into `count - 1` equal spaces.
     */
    fun equalCount(
        totalSpan: Quantity,
        count: Int,
        startOffset: Quantity = ZERO_LENGTH,
        endOffset: Quantity = ZERO_LENGTH,
    ): Layout? {
        if (count <= 0) return null
        return equalLayout(totalSpan, count - 1, startOffset, endOffset)
    }

    private fun equalLayout(totalSpan: Quantity, spaces: Int, startOffset: Quantity, endOffset: Quantity): Layout? {
        if (!validLength(totalSpan, positive = true)) return null
        if (!validLength(startOffset, positive = false)) return null
        if (!validLength(endOffset, positive = false)) return null

        return Layouts.Equal(
            totalSpan.value.fraction, BigInteger.valueOf(spaces.toLong()), startOffset.value.fraction,
            endOffset.value.fraction, MARK_LIMIT,
        ).toLayout(totalSpan, startOffset, endOffset)
    }

    private fun Optional<VerifiedLayout>.toLayout(totalSpan: Quantity, startOffset: Quantity, endOffset: Quantity): Layout? {
        if (is_None()) return null
        val layout = dtor_value()
        return Layout(
            totalSpan = totalSpan,
            usableSpan = Quantity.inches(Rational.fromVerified(layout.dtor_usable())),
            spacing = Quantity.inches(Rational.fromVerified(layout.dtor_spacing())),
            startOffset = startOffset,
            endOffset = endOffset,
            marks = layout.dtor_marks().map { Quantity.inches(Rational.fromVerified(it)) },
            remainder = Quantity.inches(Rational.fromVerified(layout.dtor_remainder())),
            truncated = layout.dtor_truncated(),
        )
    }

    private val ZERO_LENGTH = Quantity.inches(Rational.ZERO)
    private val MARK_LIMIT = BigInteger.valueOf(MAX_MARKS.toLong())

    private fun validLength(q: Quantity, positive: Boolean): Boolean =
        q.dimension == Dimension.LENGTH && if (positive) q.value.signum > 0 else q.value.signum >= 0
}
