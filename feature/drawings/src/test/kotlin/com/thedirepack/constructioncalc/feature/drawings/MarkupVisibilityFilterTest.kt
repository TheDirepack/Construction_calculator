package com.thedirepack.constructioncalc.feature.drawings

import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.thedirepack.constructioncalc.core.model.PlanMarkStatus
import com.thedirepack.constructioncalc.core.model.PlanPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Markup layers: which kinds, statuses and tags stay on the canvas. The filter is a value, so the
 * dock's "hide highlights" layer and the Layers dialog can never disagree about state.
 */
class MarkupVisibilityFilterTest {
    private fun mark(
        kind: PlanMarkKind = PlanMarkKind.TEXT,
        circuitTag: String = "",
        areaTag: String = "",
        status: PlanMarkStatus = PlanMarkStatus.OPEN,
    ) = PlanMark(
        id = kind.name + status.name + circuitTag + areaTag,
        page = 0,
        kind = kind,
        points = listOf(PlanPoint(1.0, 2.0)),
        text = "",
        circuitTag = circuitTag,
        areaTag = areaTag,
        status = status,
    )

    private val cloud = mark(PlanMarkKind.CLOUD)
    private val note = mark(PlanMarkKind.TEXT, status = PlanMarkStatus.RESOLVED)
    private val photo = mark(PlanMarkKind.PHOTO)
    private val all = listOf(cloud, note, photo)

    @Test fun nothingIsHiddenUntilSomethingIs() {
        val filter = MarkupVisibilityFilter()
        assertFalse(filter.isActive)
        assertEquals(all, filter.apply(all))
    }

    @Test fun hidingAKindHidesOnlyThatKind() {
        val filter = MarkupVisibilityFilter(hiddenKinds = setOf(PlanMarkKind.CLOUD))
        assertTrue(filter.isActive)
        assertTrue(filter.hides(cloud))
        assertFalse(filter.hides(note))
        assertEquals(listOf(note, photo), filter.apply(all))
    }

    @Test fun hidingAStatusHidesOnlyThatStatus() {
        val filter = MarkupVisibilityFilter(hiddenStatuses = setOf(PlanMarkStatus.RESOLVED))
        assertTrue(filter.hides(note))
        assertFalse(filter.hides(photo))
        assertEquals(listOf(cloud, photo), filter.apply(all))
    }

    @Test fun theTagFilterKeepsOnlyMarkupsTaggedWithIt() {
        val tagged = listOf(
            mark(PlanMarkKind.TEXT, circuitTag = "5R4-B-36"),
            mark(PlanMarkKind.CLOUD, areaTag = "Kitchen"),
            mark(PlanMarkKind.PHOTO),
        )
        val filter = MarkupVisibilityFilter(tagFilter = "5R4-B-36")
        assertTrue(filter.isActive)
        assertEquals(tagged.first(), filter.apply(tagged).single())
        // Matching ignores case and works on the area tag too.
        assertEquals(tagged[1], MarkupVisibilityFilter(tagFilter = "kitchen").apply(tagged).single())
        // Untagged markups never survive a tag filter.
        assertTrue(MarkupVisibilityFilter(tagFilter = "5R4-B-36").apply(listOf(tagged.last())).isEmpty())
    }

    @Test fun togglingAddsAndRemovesOneLayerAtATime() {
        var filter = MarkupVisibilityFilter()
        filter = filter.toggleKind(PlanMarkKind.CLOUD)
        assertEquals(setOf(PlanMarkKind.CLOUD), filter.hiddenKinds)
        filter = filter.toggleKind(PlanMarkKind.PHOTO)
        assertEquals(setOf(PlanMarkKind.CLOUD, PlanMarkKind.PHOTO), filter.hiddenKinds)
        filter = filter.toggleKind(PlanMarkKind.CLOUD)
        assertEquals(setOf(PlanMarkKind.PHOTO), filter.hiddenKinds)

        filter = filter.toggleStatus(PlanMarkStatus.OPEN)
        assertTrue(PlanMarkStatus.OPEN in filter.hiddenStatuses)
        filter = filter.toggleStatus(PlanMarkStatus.OPEN)
        assertFalse(filter.hiddenStatuses.contains(PlanMarkStatus.OPEN))
    }

    @Test fun theTagFilterCanBeClearedAndTrims() {
        val filter = MarkupVisibilityFilter().withTagFilter("  Kitchen  ")
        assertEquals("Kitchen", filter.tagFilter)
        assertTrue(filter.isActive)
        assertFalse(MarkupVisibilityFilter().withTagFilter("").isActive)
    }

    @Test fun layersCombineWithoutChangingOrder() {
        val filter = MarkupVisibilityFilter(
            hiddenKinds = setOf(PlanMarkKind.PHOTO),
            hiddenStatuses = setOf(PlanMarkStatus.RESOLVED),
            tagFilter = "5R4",
        )
        val kept = listOf(mark(PlanMarkKind.TEXT, circuitTag = "5R4"))
        assertEquals(kept, filter.apply(all + kept))
    }

    @Test fun hidingHighlightsIsTheHighlightLayer() {
        val hidden = MarkupVisibilityFilter(hiddenKinds = setOf(PlanMarkKind.HIGHLIGHT))
        assertTrue(hidden.isActive)
        assertTrue(hidden.hides(mark(PlanMarkKind.HIGHLIGHT)))
        assertFalse(hidden.hides(cloud))
    }

    @Test fun dimNonMatchingPartitionsMatchingAndDimmedMarksOnlyWhenFilterActive() {
        val defaultFilter = MarkupVisibilityFilter(hiddenKinds = setOf(PlanMarkKind.CLOUD))
        assertFalse(defaultFilter.dimNonMatching)
        assertEquals(emptySet<String>(), defaultFilter.dimmedIds(all))

        // Inactive filter dims nothing even when dimNonMatching is true.
        val inactiveDim = MarkupVisibilityFilter().withDimNonMatching(true)
        assertFalse(inactiveDim.isActive)
        assertEquals(all to emptySet<String>(), inactiveDim.partition(all))

        // Active kind/status/tag filter with dimNonMatching = true puts excluded IDs in dimmedIds.
        val dimByKind = defaultFilter.withDimNonMatching(true)
        val (matchingKind, dimmedKind) = dimByKind.partition(all)
        assertEquals(listOf(note, photo), matchingKind)
        assertEquals(setOf(cloud.id), dimmedKind)

        val taggedOpen = mark(PlanMarkKind.TEXT, circuitTag = "C1", status = PlanMarkStatus.OPEN)
        val taggedResolved = mark(PlanMarkKind.TEXT, circuitTag = "C1", status = PlanMarkStatus.RESOLVED)
        val otherCircuit = mark(PlanMarkKind.CLOUD, circuitTag = "C2", status = PlanMarkStatus.OPEN)
        val mixed = listOf(taggedOpen, taggedResolved, otherCircuit)
        val activeDim = MarkupVisibilityFilter(
            hiddenStatuses = setOf(PlanMarkStatus.RESOLVED),
            tagFilter = "C1",
            dimNonMatching = true,
        )
        val (matchingMixed, dimmedMixed) = activeDim.partition(mixed)
        assertEquals(listOf(taggedOpen), matchingMixed)
        assertEquals(setOf(taggedResolved.id, otherCircuit.id), dimmedMixed)
    }
}