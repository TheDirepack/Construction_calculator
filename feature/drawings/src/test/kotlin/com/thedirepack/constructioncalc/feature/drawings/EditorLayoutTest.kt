package com.thedirepack.constructioncalc.feature.drawings

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorLayoutTest {
    @Test fun compactChromeRequiresLandscapeAndShortHeight() {
        assertTrue(useCompactLandscapeChrome(maxWidth = 800.dp, maxHeight = 360.dp))
        assertTrue(useCompactLandscapeChrome(maxWidth = 640.dp, maxHeight = 499.dp))
        assertFalse(useCompactLandscapeChrome(maxWidth = 360.dp, maxHeight = 800.dp))
        assertFalse(useCompactLandscapeChrome(maxWidth = 800.dp, maxHeight = 500.dp))
        assertFalse(useCompactLandscapeChrome(maxWidth = 500.dp, maxHeight = 500.dp))
    }

    @Test fun compactChromeCoversSmallFoldablesAndTallTablets() {
        // A short landscape foldable is compact; a tall tablet in either orientation is not.
        assertTrue(useCompactLandscapeChrome(maxWidth = 673.dp, maxHeight = 360.dp))
        assertFalse(useCompactLandscapeChrome(maxWidth = 673.dp, maxHeight = 841.dp))
        assertFalse(useCompactLandscapeChrome(maxWidth = 841.dp, maxHeight = 1126.dp))
        // Split-screen: the editor's half of a landscape screen is short, so it compacts.
        assertTrue(useCompactLandscapeChrome(maxWidth = 600.dp, maxHeight = 420.dp))
    }

    @Test fun dockedInspectorRequiresAtLeast600dpWidth() {
        assertFalse(useDockedInspector(maxWidth = 360.dp))
        assertFalse(useDockedInspector(maxWidth = 599.dp))
        assertTrue(useDockedInspector(maxWidth = 600.dp))
        assertTrue(useDockedInspector(maxWidth = 841.dp))
    }

    @Test fun loupeDefaultsToTopLeftWhenNothingBlocksIt() {
        val placement = chooseLoupePlacement(
            viewport = Size(400f, 300f),
            finger = Offset(360f, 260f),
            desiredRadius = 40f,
            margin = 10f,
        )
        assertEquals(LoupeCorner.TOP_LEFT, placement?.corner)
        assertEquals(Offset(50f, 50f), placement?.center)
        assertEquals(40f, placement?.radius ?: 0f, 1e-4f)
    }

    @Test fun loupeMovesOffTheFingerToTheNextFreeCorner() {
        // The finger sits on the top-left corner, so the loupe moves to the top-right.
        val placement = chooseLoupePlacement(
            viewport = Size(400f, 300f),
            finger = Offset(50f, 50f),
            desiredRadius = 40f,
            margin = 10f,
            fingerClearance = 24f,
        )
        assertEquals(LoupeCorner.TOP_RIGHT, placement?.corner)
        assertEquals(Offset(350f, 50f), placement?.center)
    }

    @Test fun loupeAvoidsTheEndSideToolRail() {
        // A vertical tool rail covers the right edge, so the top-right corner is out.
        val placement = chooseLoupePlacement(
            viewport = Size(400f, 300f),
            finger = Offset(50f, 50f),
            desiredRadius = 40f,
            margin = 10f,
            fingerClearance = 24f,
            occlusions = listOf(Rect(300f, 0f, 400f, 300f)),
        )
        assertEquals(LoupeCorner.BOTTOM_LEFT, placement?.corner)
        assertEquals(Offset(50f, 250f), placement?.center)
        // Nothing had to shrink: the bottom-left corner is fully clear.
        assertEquals(40f, placement?.radius ?: 0f, 1e-4f)
    }

    @Test fun loupeShrinksToStayBelowTheContextualCard() {
        // A contextual card covers the bottom strip; the bottom-left corner still fits at a
        // smaller radius, and a shrunken disc is better than one lying under the card.
        val placement = chooseLoupePlacement(
            viewport = Size(400f, 300f),
            finger = Offset(50f, 50f),
            desiredRadius = 40f,
            margin = 10f,
            fingerClearance = 24f,
            occlusions = listOf(
                Rect(300f, 0f, 400f, 180f),
                Rect(0f, 220f, 260f, 250f),
            ),
        )
        assertEquals(LoupeCorner.BOTTOM_LEFT, placement?.corner)
        assertTrue("loupe radius ${placement?.radius} should shrink below the desired 40", (placement?.radius ?: 40f) < 40f)
    }

    @Test fun loupeIsHiddenWhenEveryCornerIsCovered() {
        // The contextual chrome covers the whole canvas: no honest place to draw it.
        val nowhere = chooseLoupePlacement(
            viewport = Size(220f, 180f),
            finger = Offset(110f, 90f),
            desiredRadius = 50f,
            margin = 8f,
            fingerClearance = 24f,
            occlusions = listOf(Rect(0f, 0f, 220f, 180f)),
        )
        assertNull(nowhere)
    }

    @Test fun loupePlacementHandlesADegenerateViewport() {
        assertNull(
            chooseLoupePlacement(
                viewport = Size(0f, 0f),
                finger = Offset.Zero,
                desiredRadius = 40f,
                margin = 10f,
            ),
        )
        assertNotNull(
            chooseLoupePlacement(
                viewport = Size(120f, 90f),
                finger = Offset(110f, 10f),
                desiredRadius = 40f,
                margin = 6f,
            ),
        )
    }
}