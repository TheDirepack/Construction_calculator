package com.thedirepack.constructioncalc.feature.drawings

import androidx.compose.ui.geometry.Offset
import com.thedirepack.constructioncalc.core.model.PlanOverlayAlignment
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class RevisionOverlayTest {
    @Test fun centerOffsetAndOverlayAlignmentRoundTripAcrossScaleAndRotation() {
        val initial = PlanOverlayAlignment(
            basePage = 2,
            otherDrawingId = "rev-b",
            otherPage = 1,
            offsetX = 48.5f,
            offsetY = -17.25f,
            scale = 1.35f,
            rotationDegrees = 27.5f,
            opacity = 0.6f,
        )
        val centerOffset = alignmentToCenterOffset(
            alignment = initial,
            baseWidth = 2592f,
            baseHeight = 1728f,
            overlayWidth = 2400f,
            overlayHeight = 1600f,
        )
        val roundTripped = centerOffsetToAlignment(
            basePage = initial.basePage,
            otherDrawingId = initial.otherDrawingId,
            otherPage = initial.otherPage,
            position = centerOffset,
            scale = initial.scale,
            rotationDegrees = initial.rotationDegrees,
            opacity = initial.opacity,
            baseWidth = 2592f,
            baseHeight = 1728f,
            overlayWidth = 2400f,
            overlayHeight = 1600f,
        )
        assertEquals(initial.basePage, roundTripped.basePage)
        assertEquals(initial.otherDrawingId, roundTripped.otherDrawingId)
        assertEquals(initial.otherPage, roundTripped.otherPage)
        assertEquals(initial.offsetX, roundTripped.offsetX, 1e-3f)
        assertEquals(initial.offsetY, roundTripped.offsetY, 1e-3f)
        assertEquals(initial.scale, roundTripped.scale, 1e-5f)
        assertEquals(initial.rotationDegrees, roundTripped.rotationDegrees, 1e-5f)
        assertEquals(initial.opacity, roundTripped.opacity, 1e-5f)
    }

    @Test fun defaultCenteredOverlayMapsOverlayCenterOntoBaseCenter() {
        val baseW = 800f
        val baseH = 600f
        val ovlW = 400f
        val ovlH = 300f
        val alignment = centerOffsetToAlignment(
            basePage = 0,
            otherDrawingId = "d2",
            otherPage = 0,
            position = Offset.Zero,
            scale = 1f,
            rotationDegrees = 90f,
            opacity = 0.75f,
            baseWidth = baseW,
            baseHeight = baseH,
            overlayWidth = ovlW,
            overlayHeight = ovlH,
        )
        val rad = Math.toRadians(alignment.rotationDegrees.toDouble())
        val a = alignment.scale * cos(rad)
        val b = alignment.scale * sin(rad)
        val cx = a * (ovlW / 2.0) - b * (ovlH / 2.0) + alignment.offsetX
        val cy = b * (ovlW / 2.0) + a * (ovlH / 2.0) + alignment.offsetY
        assertEquals(baseW / 2.0, cx, 1e-3)
        assertEquals(baseH / 2.0, cy, 1e-3)
    }
}
