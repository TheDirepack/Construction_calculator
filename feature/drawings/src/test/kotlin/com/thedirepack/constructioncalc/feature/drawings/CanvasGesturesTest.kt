package com.thedirepack.constructioncalc.feature.drawings

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerType
import com.thedirepack.constructioncalc.core.model.PlanPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasGesturesTest {

    @Test fun viewportMovePreservesFocalPointAcrossZoomAndAllRotations() {
        val initial = ViewportState(zoom = 1.5f, scroll = Offset(30f, -20f))
        val centroid = Offset(420f, 310f)
        val pan = Offset(18f, -12f)
        val factor = 1.8f

        for (turns in 0..3) {
            val before = computePageTransform(initial, pageWidth = 800f, pageHeight = 600f, quarterTurns = turns, viewportWidth = 1080f, viewportHeight = 900f)
            val pagePointBefore = before.toPage(centroid)

            val moved = computeViewportMove(
                current = initial,
                pageWidth = 800f,
                pageHeight = 600f,
                quarterTurns = turns,
                viewportWidth = 1080f,
                viewportHeight = 900f,
                centroid = centroid,
                pan = pan,
                zoomFactor = factor,
            )
            assertEquals(initial.zoom * factor, moved.zoom, 1e-4f)

            val after = computePageTransform(moved, pageWidth = 800f, pageHeight = 600f, quarterTurns = turns, viewportWidth = 1080f, viewportHeight = 900f)
            val screenAfter = after.toScreen(pagePointBefore)
            assertEquals("rotation $turns x", (centroid + pan).x, screenAfter.x, 1e-2f)
            assertEquals("rotation $turns y", (centroid + pan).y, screenAfter.y, 1e-2f)
        }
    }

    @Test fun viewportMoveClampsZoomBoundsAndScrollBoundsAndInvalidFactors() {
        val base = ViewportState(zoom = 1f, scroll = Offset.Zero)
        val tooSmall = computeViewportMove(base, 800f, 600f, 0, 1000f, 800f, Offset(500f, 400f), Offset.Zero, 0.1f)
        assertEquals(MIN_CANVAS_ZOOM, tooSmall.zoom, 1e-5f)

        val tooLarge = computeViewportMove(base, 800f, 600f, 0, 1000f, 800f, Offset(500f, 400f), Offset.Zero, 100f)
        assertEquals(MAX_CANVAS_ZOOM, tooLarge.zoom, 1e-5f)

        val nanZoom = computeViewportMove(base, 800f, 600f, 0, 1000f, 800f, Offset(500f, 400f), Offset(20f, 10f), Float.NaN)
        assertEquals(1f, nanZoom.zoom, 1e-5f)

        val hugePan = computeViewportMove(base, 800f, 600f, 0, 1000f, 800f, Offset(500f, 400f), Offset(50_000f, -50_000f), 1f)
        assertTrue(hugePan.scroll.x <= 500f && hugePan.scroll.x >= -500f)
        assertTrue(hugePan.scroll.y <= 500f && hugePan.scroll.y >= -500f)
    }

    @Test fun doubleTapTogglesZoomAndMatchesTimingAndDistance() {
        val fit = ViewportState(zoom = FIT_CANVAS_ZOOM, scroll = Offset.Zero)
        val zoomedIn = computeDoubleTapTarget(fit, Offset(650f, 250f), 800f, 600f, 0, 1000f, 800f)
        assertEquals(DOUBLE_TAP_ZOOM, zoomedIn.zoom, 1e-4f)

        val reset = computeDoubleTapTarget(zoomedIn, Offset(500f, 400f), 800f, 600f, 0, 1000f, 800f)
        assertEquals(FIT_CANVAS_ZOOM, reset.zoom, 1e-4f)
        assertEquals(Offset.Zero, reset.scroll)

        assertTrue(isDoubleTap(1000L, Offset(100f, 100f), 1200L, Offset(115f, 108f), 48f))
        assertTrue(isDoubleTap(1000L, Offset(100f, 100f), 1350L, Offset(110f, 105f), 48f))
        assertFalse(isDoubleTap(1000L, Offset(100f, 100f), 1450L, Offset(105f, 105f), 48f))
        assertFalse(isDoubleTap(1000L, Offset(100f, 100f), 1150L, Offset(250f, 100f), 48f))
        assertFalse(isDoubleTap(0L, Offset.Zero, 100L, Offset.Zero, 48f))
    }

    @Test fun pointerIntentHandlesStylusEraserBarrelModesAndPalmRejection() {
        // Stylus tail eraser temporarily erases in any drawing mode when editable.
        assertEquals(
            PointerIntent.TEMP_ERASE,
            resolvePointerIntent(PointerType.Eraser, barrelPressed = false, DrawingMode.Pen, editable = true, stylusOnlyDraw = false, StylusBarrelAction.OFF, false, 1000L, 900L),
        )
        // Barrel actions on Stylus
        assertEquals(
            PointerIntent.TEMP_ERASE,
            resolvePointerIntent(PointerType.Stylus, barrelPressed = true, DrawingMode.Pen, editable = true, stylusOnlyDraw = true, StylusBarrelAction.ERASER, true, 1000L, 950L),
        )
        assertEquals(
            PointerIntent.PAN_ONLY,
            resolvePointerIntent(PointerType.Stylus, barrelPressed = true, DrawingMode.Pen, editable = true, stylusOnlyDraw = true, StylusBarrelAction.PAN, true, 1000L, 950L),
        )
        assertEquals(
            PointerIntent.ACTIVE_TOOL,
            resolvePointerIntent(PointerType.Stylus, barrelPressed = true, DrawingMode.Pen, editable = true, stylusOnlyDraw = true, StylusBarrelAction.OFF, true, 1000L, 950L),
        )
        // Palm rejection blocks touch while hovering or within cooldown.
        assertEquals(
            PointerIntent.IGNORE,
            resolvePointerIntent(PointerType.Touch, barrelPressed = false, DrawingMode.Pen, editable = true, stylusOnlyDraw = false, StylusBarrelAction.ERASER, stylusHovering = true, nowMs = 2000L, lastStylusActivityMs = 1000L),
        )
        assertEquals(
            PointerIntent.IGNORE,
            resolvePointerIntent(PointerType.Touch, barrelPressed = false, DrawingMode.Pen, editable = true, stylusOnlyDraw = false, StylusBarrelAction.ERASER, stylusHovering = false, nowMs = 1150L, lastStylusActivityMs = 1000L),
        )
        // After cooldown with Pencil mode ON: finger pans in Pen/Measure, but can still select in Adjust.
        assertEquals(
            PointerIntent.PAN_ONLY,
            resolvePointerIntent(PointerType.Touch, barrelPressed = false, DrawingMode.Pen, editable = true, stylusOnlyDraw = true, StylusBarrelAction.ERASER, stylusHovering = false, nowMs = 1500L, lastStylusActivityMs = 1000L),
        )
        assertEquals(
            PointerIntent.ACTIVE_TOOL,
            resolvePointerIntent(PointerType.Touch, barrelPressed = false, DrawingMode.Adjust, editable = true, stylusOnlyDraw = true, StylusBarrelAction.ERASER, stylusHovering = false, nowMs = 1500L, lastStylusActivityMs = 1000L),
        )
        // With Pencil mode OFF after cooldown: finger draws normally.
        assertEquals(
            PointerIntent.ACTIVE_TOOL,
            resolvePointerIntent(PointerType.Touch, barrelPressed = false, DrawingMode.Pen, editable = true, stylusOnlyDraw = false, StylusBarrelAction.ERASER, stylusHovering = false, nowMs = 1500L, lastStylusActivityMs = 1000L),
        )
        // Non-editable sheets always pan (unless palm-blocked).
        assertEquals(
            PointerIntent.PAN_ONLY,
            resolvePointerIntent(PointerType.Touch, barrelPressed = false, DrawingMode.Pen, editable = false, stylusOnlyDraw = false, StylusBarrelAction.ERASER, stylusHovering = false, nowMs = 1500L, lastStylusActivityMs = 0L),
        )
    }

    @Test fun multiFingerTapRecognizesUndoAndRedoWithoutFalselyTriggeringOnPinch() {
        assertEquals(MultiTapAction.UNDO, evaluateMultiFingerTap(true, peakTouchCount = 2, durationMs = 140L, maxPointerTravelPx = 4f, touchSlopPx = 12f, cumulativeZoom = 1.0f))
        assertEquals(MultiTapAction.REDO, evaluateMultiFingerTap(true, peakTouchCount = 3, durationMs = 180L, maxPointerTravelPx = 6f, touchSlopPx = 12f, cumulativeZoom = 1.01f))
        // Disabled
        assertEquals(MultiTapAction.NONE, evaluateMultiFingerTap(false, 2, 120L, 2f, 12f, 1.0f))
        // Pinch zoom or pan travel disqualifies tap gesture
        assertEquals(MultiTapAction.NONE, evaluateMultiFingerTap(true, 2, 120L, 2f, 12f, 1.15f))
        assertEquals(MultiTapAction.NONE, evaluateMultiFingerTap(true, 2, 120L, 25f, 12f, 1.0f))
        assertEquals(MultiTapAction.NONE, evaluateMultiFingerTap(true, 2, 400L, 2f, 12f, 1.0f))
    }

    @Test fun inkStrokeFilterDecimatesSmoothsPressureAndCapsLength() {
        val smooth = InkStrokeFilter(pressureSensitive = true, maxPoints = 5)
        val first = smooth.append(PlanPoint(0.0, 0.0), rawPressure = 0.0f, isStylus = true, minSpacingPt = 2.0)
        assertNotNull(first)
        assertEquals(0.20f, first!!.pressure, 1e-4f)
        val snapshotAfterFirst = smooth.points
        assertEquals(1, snapshotAfterFirst.size)

        // Closer than minSpacingPt -> decimated
        assertNull(smooth.append(PlanPoint(1.0, 1.0), rawPressure = 1.0f, isStylus = true, minSpacingPt = 2.0))

        // Far enough -> accepted and EMA-smoothed toward 1.0 (0.20 + 0.35 * 0.80 = 0.48)
        val second = smooth.append(PlanPoint(5.0, 0.0), rawPressure = 1.0f, isStylus = true, minSpacingPt = 2.0)
        assertNotNull(second)
        assertEquals(0.48f, second!!.pressure, 1e-4f)
        val snapshotAfterSecond = smooth.points
        // Returned point lists must be independent snapshots so Compose redraws on every point appended.
        assertEquals(1, snapshotAfterFirst.size)
        assertEquals(2, snapshotAfterSecond.size)

        // Cap at maxPoints
        assertNotNull(smooth.append(PlanPoint(10.0, 0.0), 1f, true, 2.0))
        assertNotNull(smooth.append(PlanPoint(15.0, 0.0), 1f, true, 2.0))
        assertNotNull(smooth.append(PlanPoint(20.0, 0.0), 1f, true, 2.0))
        assertNull(smooth.append(PlanPoint(25.0, 0.0), 1f, true, 2.0))

        // Touch or disabled pressure stays constant 1.0
        val uniform = InkStrokeFilter(pressureSensitive = false)
        assertEquals(1.0f, uniform.append(PlanPoint(0.0, 0.0), 0.1f, isStylus = true, minSpacingPt = 1.0)!!.pressure, 1e-6f)
        val touch = InkStrokeFilter(pressureSensitive = true)
        assertEquals(1.0f, touch.append(PlanPoint(0.0, 0.0), 0.3f, isStylus = false, minSpacingPt = 1.0)!!.pressure, 1e-6f)
    }

    @Test fun everyDrawingModeHasAUniqueDrawableIcon() {
        val icons = DrawingMode.entries.map { it.iconRes() }
        assertEquals(DrawingMode.entries.size, icons.toSet().size)
        assertTrue(icons.all { it != 0 })
    }

    @Test fun viewportResizeKeepsTheCentredPagePointCentredOnRotation() {
        // Portrait -> landscape, at fit and zoomed, for every rotation: the page point that sat at
        // the viewport centre is still at the centre afterwards, so the reader keeps their place.
        for (turns in 0..3) {
            for (current in listOf(
                ViewportState(zoom = FIT_CANVAS_ZOOM, scroll = Offset.Zero),
                ViewportState(zoom = 2.5f, scroll = Offset(37f, -18f)),
            )) {
                val before = computePageTransform(current, pageWidth = 600f, pageHeight = 900f, quarterTurns = turns, viewportWidth = 900f, viewportHeight = 1600f)
                val focal = before.toPage(Offset(450f, 800f))

                val resized = computeViewportResize(
                    current = current,
                    pageWidth = 600f,
                    pageHeight = 900f,
                    quarterTurns = turns,
                    viewportWidth = 900f,
                    viewportHeight = 1600f,
                    newViewportWidth = 1600f,
                    newViewportHeight = 900f,
                )

                val after = computePageTransform(resized, pageWidth = 600f, pageHeight = 900f, quarterTurns = turns, viewportWidth = 1600f, viewportHeight = 900f)
                val screen = after.toScreen(focal)
                assertEquals("rotation $turns keeps the focal x centred", 800f, screen.x, 0.5f)
                assertEquals("rotation $turns keeps the focal y centred", 450f, screen.y, 0.5f)
                assertEquals("rotation $turns keeps the zoom", current.zoom, resized.zoom, 1e-4f)
            }
        }
    }

    @Test fun viewportResizeKeepsThePagePointUnderTheOldCentreAtTheNewCentre() {
        // Panned and zoomed, both directions and every rotation: the page point that was under the
        // old viewport centre is under the new viewport centre afterwards, so what the reader was
        // looking at stays put when the sheet is re-fitted to the rotated viewport.
        for (turns in 0..3) {
            for (current in listOf(
                ViewportState(zoom = FIT_CANVAS_ZOOM, scroll = Offset.Zero),
                ViewportState(zoom = 2.6f, scroll = Offset(-140f, 88f)),
            )) {
                val before = computePageTransform(current, pageWidth = 800f, pageHeight = 600f, quarterTurns = turns, viewportWidth = 1000f, viewportHeight = 900f)
                val focal = before.toPage(Offset(500f, 450f))

                val resized = computeViewportResize(
                    current = current,
                    pageWidth = 800f,
                    pageHeight = 600f,
                    quarterTurns = turns,
                    viewportWidth = 1000f,
                    viewportHeight = 900f,
                    newViewportWidth = 1400f,
                    newViewportHeight = 700f,
                )

                val after = computePageTransform(resized, pageWidth = 800f, pageHeight = 600f, quarterTurns = turns, viewportWidth = 1400f, viewportHeight = 700f)
                assertEquals("rotation $turns focal x", 700f, after.toScreen(focal).x, 0.5f)
                assertEquals("rotation $turns focal y", 350f, after.toScreen(focal).y, 0.5f)
            }
        }
    }

    @Test fun viewportResizeLeavesACentredViewportCentred() {
        // Zoomed in but centred: the page centre stays centred through any resize.
        for (turns in 0..3) {
            val current = ViewportState(zoom = 3f, scroll = Offset.Zero)
            val before = computePageTransform(current, 800f, 600f, turns, 1000f, 900f)
            val focal = before.toPage(Offset(500f, 450f))
            val resized = computeViewportResize(current, 800f, 600f, turns, 1000f, 900f, 1400f, 700f)
            val after = computePageTransform(resized, 800f, 600f, turns, 1400f, 700f)
            assertEquals("rotation $turns x", 700f, after.toScreen(focal).x, 0.5f)
            assertEquals("rotation $turns y", 350f, after.toScreen(focal).y, 0.5f)
        }
    }

    @Test fun viewportResizeClampsTheScrollAndToleratesFirstLayout() {
        val current = ViewportState(zoom = 6f, scroll = Offset(900f, -900f))
        val clamped = computeViewportResize(
            current = current,
            pageWidth = 400f,
            pageHeight = 300f,
            quarterTurns = 1,
            viewportWidth = 1000f,
            viewportHeight = 900f,
            newViewportWidth = 1200f,
            newViewportHeight = 500f,
        )
        assertTrue(clamped.scroll.x.isFinite() && clamped.scroll.y.isFinite())
        val maxX = ((300f * minOf(1200f / 300f, 500f / 400f) * 6f - 1200f) / 2f + 1200f * 0.25f)
        assertTrue("scroll x ${clamped.scroll.x} clamped to $maxX", clamped.scroll.x <= maxX + 0.01f)

        // First layout (no previous size): the restored zoom and scroll pass through, clamped.
        val firstLayout = computeViewportResize(
            current = ViewportState(2f, Offset(50f, 50f)),
            pageWidth = 800f,
            pageHeight = 600f,
            quarterTurns = 0,
            viewportWidth = 0f,
            viewportHeight = 0f,
            newViewportWidth = 1000f,
            newViewportHeight = 800f,
        )
        assertEquals(2f, firstLayout.zoom, 1e-5f)
        assertEquals(50f, firstLayout.scroll.x, 1e-5f)

        // A zero or invalid page/viewport degrades to a zero scroll rather than NaN.
        val degenerate = computeViewportResize(
            current = ViewportState(2f, Offset(50f, 50f)),
            pageWidth = 0f,
            pageHeight = 0f,
            quarterTurns = 0,
            viewportWidth = 100f,
            viewportHeight = 100f,
            newViewportWidth = 100f,
            newViewportHeight = 100f,
        )
        assertEquals(Offset.Zero, degenerate.scroll)
    }

    @Test fun orthoLockSnapsToEveryCardinalAndDiagonalAngle() {
        val origin = PlanPoint(10.0, 20.0)
        val targets = listOf(
            PlanPoint(110.0, 20.0),
            PlanPoint(110.0, 120.0),
            PlanPoint(10.0, 120.0),
            PlanPoint(-90.0, 120.0),
            PlanPoint(-90.0, 20.0),
            PlanPoint(-90.0, -80.0),
            PlanPoint(10.0, -80.0),
            PlanPoint(110.0, -80.0),
        )
        targets.forEach { target ->
            val actual = constrainOrtho(origin, target)
            assertEquals(target.x, actual.x, 1e-6)
            assertEquals(target.y, actual.y, 1e-6)
        }
    }

    @Test fun orthoLockChoosesTheNearest45DegreeIncrementAndPreservesLength() {
        val horizontal = constrainOrtho(PlanPoint(0.0, 0.0), PlanPoint(100.0, 10.0))
        assertEquals(100.498756, horizontal.x, 1e-5)
        assertEquals(0.0, horizontal.y, 1e-6)

        val vertical = constrainOrtho(PlanPoint(4.0, -3.0), PlanPoint(5.0, 97.0))
        assertEquals(4.0, vertical.x, 1e-6)
        assertEquals(97.005, vertical.y, 1e-3)

        val negative = constrainOrtho(PlanPoint(0.0, 0.0), PlanPoint(-100.0, -10.0))
        assertEquals(-100.498756, negative.x, 1e-5)
        assertEquals(0.0, negative.y, 1e-6)
    }

    @Test fun orthoLockReturnsTheOriginForAZeroLengthSpan() {
        val origin = PlanPoint(-12.0, 42.0)
        assertEquals(origin, constrainOrtho(origin, origin))
    }

    @Test fun loupePrefersTopLeftThenAvoidsTheFingerAndOccludingChrome() {
        val viewport = Size(400f, 300f)
        val clear = chooseLoupePlacement(
            viewport = viewport,
            finger = Offset(360f, 260f),
            desiredRadius = 40f,
            margin = 10f,
        )
        assertEquals(LoupeCorner.TOP_LEFT, clear?.corner)
        assertEquals(Offset(50f, 50f), clear?.center)

        val topRight = chooseLoupePlacement(
            viewport = viewport,
            finger = Offset(50f, 50f),
            desiredRadius = 40f,
            margin = 10f,
            fingerClearance = 24f,
        )
        assertEquals(LoupeCorner.TOP_RIGHT, topRight?.corner)
        assertEquals(Offset(350f, 50f), topRight?.center)

        val bottomLeft = chooseLoupePlacement(
            viewport = viewport,
            finger = Offset(50f, 50f),
            desiredRadius = 40f,
            margin = 10f,
            fingerClearance = 24f,
            occlusions = listOf(Rect(300f, 0f, 400f, 300f)),
        )
        assertEquals(LoupeCorner.BOTTOM_LEFT, bottomLeft?.corner)
        assertEquals(Offset(50f, 250f), bottomLeft?.center)
    }

    @Test fun loupeAvoidsContextualCardsAndReturnsNullWhenNoSafeCornerExists() {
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
        // Shrinking keeps the disc below the floating contextual card.
        assertTrue((placement?.radius ?: 40f) < 40f)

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

    @Test fun prefsDefaultToPointAimingForPrecisionToolsAndDragForMarkup() {
        val prefs = DrawingsPrefs()
        assertEquals(16, prefs.eraserSizeDp)
        assertEquals(SpanInputMode.POINTS_ON_RELEASE, prefs.spanInputModeFor(DrawingMode.Measure))
        assertEquals(SpanInputMode.POINTS_ON_RELEASE, prefs.spanInputModeFor(DrawingMode.Dimension))
        assertEquals(SpanInputMode.POINTS_ON_RELEASE, prefs.spanInputModeFor(DrawingMode.Reference))
        assertEquals(SpanInputMode.DRAG_ACROSS, prefs.spanInputModeFor(DrawingMode.Arrow))
        assertEquals(SpanInputMode.DRAG_ACROSS, prefs.spanInputModeFor(DrawingMode.Callout))
        assertEquals(SpanInputMode.DRAG_ACROSS, prefs.spanInputModeFor(DrawingMode.CloudCallout))
        val customized = prefs.copy(
            spanInputModes = mapOf(
                DrawingMode.Measure to SpanInputMode.DRAG_ACROSS,
                DrawingMode.Rectangle to SpanInputMode.POINTS_ON_RELEASE,
            ),
        )
        assertEquals(SpanInputMode.DRAG_ACROSS, customized.spanInputModeFor(DrawingMode.Measure))
        assertEquals(SpanInputMode.POINTS_ON_RELEASE, customized.spanInputModeFor(DrawingMode.Rectangle))
    }
}
