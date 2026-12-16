package com.thedirepack.constructioncalc.feature.drawings

import androidx.compose.runtime.saveable.SaverScope
import com.thedirepack.constructioncalc.core.math.Rational
import com.thedirepack.constructioncalc.core.measure.Quantity
import com.thedirepack.constructioncalc.core.model.PlanArrowStyle
import com.thedirepack.constructioncalc.core.model.PlanCalibrationLayer
import com.thedirepack.constructioncalc.core.model.PlanDashStyle
import com.thedirepack.constructioncalc.core.model.PlanDrawing
import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.thedirepack.constructioncalc.core.model.PlanMeasurement
import com.thedirepack.constructioncalc.core.model.PlanPathMeasurement
import com.thedirepack.constructioncalc.core.model.PlanPoint
import com.thedirepack.constructioncalc.core.model.PlanReference
import com.thedirepack.constructioncalc.core.model.PlanZone
import com.thedirepack.constructioncalc.core.model.Project
import com.thedirepack.constructioncalc.core.model.measurePath
import com.thedirepack.constructioncalc.core.model.stored
import com.thedirepack.constructioncalc.feature.drawings.domain.DrawingHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorActionsTest {
    private val sha = "a".repeat(64)
    private fun p(x: Double, y: Double) = PlanPoint(x, y)
    private fun inches(n: Long) = Quantity.inches(Rational.of(n)).stored()

    /** 1 pt = 1 in on the document; a detail zone at 1 pt = 2 in. */
    private val zone = PlanZone(id = "z", name = "Detail", page = 0, first = p(200.0, 200.0), second = p(300.0, 300.0), preset = inches(2))
    private val drawing = PlanDrawing(
        name = "E1.pdf",
        sha256 = sha,
        calibration = PlanCalibrationLayer(preset = inches(1)),
        zones = listOf(zone),
    )

    @Test fun planRoutesDisplayAndExportTheDeletedRunLabel() {
        val project = Project.create("Project", now = 1L)
        val run = project.runs.single()
        assertEquals(run.name, project.drawingRunName(run.id))
        assertEquals("Run (deleted)", project.removeRun(run.id, now = 2L).drawingRunName(run.id))
    }

    @Test fun pageAndToolChangesResetTheOperationAndDialogInOnePlace() {
        val busy = EditorSession(page = 0, mode = DrawingMode.Route, op = EditOp.Tracing(listOf(p(1.0, 1.0))), dialog = EditorDialog.Takeoff, selectedZoneId = "z")
        val nextPage = busy.goToPage(1)
        assertEquals(EditorSession(page = 1, mode = DrawingMode.Route), nextPage)
        assertEquals(busy, busy.goToPage(0))

        val nextTool = busy.withMode(DrawingMode.Measure)
        assertEquals(EditOp.Idle, nextTool.op)
        assertNull(nextTool.dialog)
        assertEquals("z", nextTool.selectedZoneId)
        assertEquals(busy, busy.withMode(DrawingMode.Route))
    }

    @Test fun twoTapsMeasureAndPublishTheExactLength() {
        val start = EditorSession(mode = DrawingMode.Measure)
        val first = EditorActions.tap(start, drawing, p(0.0, 0.0), 8.0)
        assertEquals(EditOp.FirstPoint(p(0.0, 0.0)), first.session.op)
        assertNull(first.change)

        val second = EditorActions.tap(first.session, drawing, p(30.0, 40.0), 8.0)
        assertEquals(EditOp.Idle, second.session.op)
        val updated = second.change!!(drawing)
        assertEquals(1, updated.measurements.size)
        val (published, length) = second.published!!
        assertEquals(updated.measurements.single(), published)
        assertEquals(Rational.of(50), length.value)
    }

    @Test fun measuringRespectsZonesAndMissingCalibration() {
        val session = EditorSession(mode = DrawingMode.Measure)
        val inside = EditorActions.span(session, drawing, p(210.0, 210.0), p(260.0, 210.0))
        assertEquals("z", inside.change!!(drawing).measurements.single().zoneId)
        assertEquals(Rational.of(100), inside.published!!.second.value)
        assertEquals("z", inside.session.selectedZoneId)

        val crossing = EditorActions.span(session, drawing, p(100.0, 250.0), p(250.0, 250.0))
        assertNull(crossing.change)
        assertEquals("Split measurements at override zone boundaries.", crossing.message)

        val uncalibrated = EditorActions.span(session, drawing.copy(calibration = PlanCalibrationLayer()), p(0.0, 0.0), p(10.0, 0.0))
        assertNull(uncalibrated.change)
        assertTrue(uncalibrated.message!!.startsWith("Calibrate the sheet"))
    }

    @Test fun calibrationAndZoneSpansOpenTheirDialogs() {
        val ref = EditorActions.span(EditorSession(mode = DrawingMode.Reference), drawing, p(210.0, 210.0), p(250.0, 210.0))
        assertEquals(EditorDialog.Reference("z", p(210.0, 210.0), p(250.0, 210.0)), ref.session.dialog)

        val docRef = EditorActions.span(EditorSession(mode = DrawingMode.Reference), drawing, p(0.0, 0.0), p(50.0, 0.0))
        assertEquals(EditorDialog.Reference(null, p(0.0, 0.0), p(50.0, 0.0)), docRef.session.dialog)

        val overlap = EditorActions.span(EditorSession(mode = DrawingMode.Zone), drawing, p(250.0, 250.0), p(400.0, 400.0))
        assertNull(overlap.session.dialog)
        assertEquals("Override scale zones cannot overlap.", overlap.message)

        val flat = EditorActions.span(EditorSession(mode = DrawingMode.Zone), drawing, p(0.0, 0.0), p(50.0, 0.0))
        assertEquals("An override zone needs a width and height.", flat.message)

        val ok = EditorActions.span(EditorSession(mode = DrawingMode.Zone), drawing, p(0.0, 0.0), p(50.0, 60.0))
        assertEquals(EditorDialog.NewZone(p(0.0, 0.0), p(50.0, 60.0)), ok.session.dialog)
    }

    @Test fun markupSpansAddMarksButNotFlatRectangles() {
        val line = EditorActions.span(EditorSession(mode = DrawingMode.Arrow), drawing, p(0.0, 0.0), p(5.0, 0.0))
        assertEquals(PlanMarkKind.ARROW, line.change!!(drawing).marks.single().kind)
        val flat = EditorActions.span(EditorSession(mode = DrawingMode.Rectangle), drawing, p(0.0, 0.0), p(5.0, 0.0))
        assertNull(flat.change)
    }

    @Test fun routeTapsBuildATraceAndStopAtZoneEdges() {
        var session = EditorSession(mode = DrawingMode.Route)
        session = EditorActions.tap(session, drawing, p(0.0, 0.0), 8.0).session
        session = EditorActions.tap(session, drawing, p(100.0, 0.0), 8.0).session
        assertEquals(listOf(p(0.0, 0.0), p(100.0, 0.0)), session.routePoints)
        // The same point twice adds nothing.
        assertEquals(session, EditorActions.tap(session, drawing, p(100.0, 0.0), 8.0).session)

        val intoZone = EditorActions.tap(session, drawing, p(250.0, 250.0), 8.0)
        assertEquals(session, intoZone.session)
        assertEquals("Split routes at override zone boundaries.", intoZone.message)
    }

    @Test fun areaModeTracesAndSavesClosedPolygonWithAreaAndPerimeter() {
        assertEquals(ToolGroup.TAKEOFF, DrawingMode.Area.group)
        assertTrue(DrawingMode.Area.snaps)
        assertTrue(DrawingMode.Area.usesLoupe)
        assertTrue(DrawingMode.Area.supportsOrtho)

        var session = EditorSession(mode = DrawingMode.Area)
        // Less than 3 points cannot be saved as a closed area polygon.
        session = EditorActions.tap(session, drawing, p(0.0, 0.0), 8.0).session
        session = EditorActions.tap(session, drawing, p(10.0, 0.0), 8.0).session
        val (tooFew, tooFewPath) = EditorActions.saveTrace(session, closed = true)
        assertNull(tooFewPath)
        assertNotNull(tooFew.message)
        assertNull(tooFew.change)

        // Zone boundary and missing calibration are rejected with area messages.
        val intoZone = EditorActions.tap(session, drawing, p(250.0, 250.0), 8.0)
        assertEquals("Split area boundaries at override zone boundaries.", intoZone.message)
        val uncalibrated = EditorActions.tap(session, drawing.copy(calibration = PlanCalibrationLayer()), p(10.0, 20.0), 8.0)
        assertEquals("Calibrate the sheet (or pick a preset scale) before measuring an area.", uncalibrated.message)

        // Complete a 10 x 20 rectangle (1 pt = 1 in -> perimeter 60 in, area 200 sq in).
        session = EditorActions.tap(session, drawing, p(10.0, 20.0), 8.0).session
        session = EditorActions.tap(session, drawing, p(0.0, 20.0), 8.0).session
        assertEquals(4, session.routePoints.size)

        val (savedOutcome, path) = EditorActions.saveTrace(session, closed = true)
        assertNotNull(path)
        assertTrue(path!!.closed)
        assertEquals(4, path.points.size)
        assertEquals(DrawingMode.Adjust, savedOutcome.session.mode)
        assertEquals(EditOp.Idle, savedOutcome.session.op)

        val updated = savedOutcome.change!!(drawing)
        assertEquals(1, updated.paths.size)
        val measured = updated.measurePath(updated.paths.single()) as PlanPathMeasurement.Measured
        assertEquals(Rational.of(60), measured.length.value)
        assertEquals(Rational.of(200), measured.area!!.value)
    }

    @Test fun textAndSymbolTapsOpenTheirDialogs() {
        assertEquals(EditorDialog.PlaceText(p(3.0, 4.0)), EditorActions.tap(EditorSession(mode = DrawingMode.Text), drawing, p(3.0, 4.0), 8.0).session.dialog)
        assertEquals(EditorDialog.PickSymbol, EditorActions.tap(EditorSession(mode = DrawingMode.Symbol), drawing, p(3.0, 4.0), 8.0).session.dialog)
    }

    @Test fun selectFindsTheNearestMeasurementWithinTouchRadius() {
        val m = PlanMeasurement(id = "m", page = 0, first = p(0.0, 0.0), second = p(100.0, 0.0))
        assertEquals(m, EditorActions.measurementAt(listOf(m), p(50.0, 5.0), 8.0))
        assertNull(EditorActions.measurementAt(listOf(m), p(50.0, 20.0), 8.0))
    }

    @Test fun movingAMeasurementEndRezonesItAndRejectsCrossingAZone() {
        val m = PlanMeasurement(id = "m", page = 0, first = p(210.0, 210.0), second = p(250.0, 210.0), zoneId = "z")
        val d = drawing.copy(measurements = listOf(m))
        val session = EditorSession(mode = DrawingMode.Adjust)
        val handles = EditorActions.handles(d, 0, includeReferences = false)
        assertEquals(2, handles.size)
        val second = EditorActions.handleAt(handles, p(249.0, 211.0), 4.0)!!
        assertEquals(1, second.end)

        val crossing = EditorActions.moveEndpoint(session, d, second, p(400.0, 210.0))
        assertNull(crossing.change)
        assertNotNull(crossing.message)

        // Both ends moved out of the zone: it's measured on the document scale again.
        val first = handles.first { it.end == 0 }
        val movedFirst = EditorActions.moveEndpoint(session, d, first, p(10.0, 10.0))
        assertNull(movedFirst.change) // one end still inside the zone → crosses
        val outside = d.copy(measurements = listOf(m.copy(first = p(10.0, 10.0), second = p(20.0, 10.0), zoneId = null)))
        val h = EditorActions.handles(outside, 0, includeReferences = false).first { it.end == 1 }
        val moved = EditorActions.moveEndpoint(session, outside, h, p(40.0, 10.0)).change!!(outside)
        assertEquals(p(40.0, 10.0), moved.measurements.single().second)
        assertEquals(Rational.of(30), moved.length(moved.measurements.single())!!.value)
    }

    @Test fun movingAZoneDimensionMustStayInsideTheZone() {
        val ref = PlanReference(p(210.0, 210.0), p(250.0, 210.0), inches(80))
        val d = drawing.copy(zones = listOf(zone.copy(references = listOf(ref))))
        val handles = EditorActions.handles(d, 0, includeReferences = true)
        assertEquals(2, handles.size)
        val end = handles.first { it.end == 1 }
        val session = EditorSession(mode = DrawingMode.Adjust)
        assertEquals("Keep the dimension inside “Detail”.", EditorActions.moveEndpoint(session, d, end, p(350.0, 210.0)).message)
        val moved = EditorActions.moveEndpoint(session, d, end, p(290.0, 210.0)).change!!(d)
        assertEquals(p(290.0, 210.0), moved.zones.single().references.single().second)
        // References are hidden: no handles for them.
        assertTrue(EditorActions.handles(d, 0, includeReferences = false).isEmpty())
    }

    @Test fun movingADocumentDimensionCantEnterAZone() {
        val ref = PlanReference(p(0.0, 0.0), p(100.0, 0.0), inches(100))
        val d = drawing.copy(calibration = drawing.calibration.copy(references = listOf(ref)))
        val end = EditorActions.handles(d, 0, includeReferences = true).first { it.end == 1 }
        val session = EditorSession(mode = DrawingMode.Adjust)
        assertNotNull(EditorActions.moveEndpoint(session, d, end, p(250.0, 250.0)).message)
        val moved = EditorActions.moveEndpoint(session, d, end, p(120.0, 0.0)).change!!(d)
        assertEquals(p(120.0, 0.0), moved.calibration.references.single().second)
    }

    @Test fun segmentDistanceClampsToTheEnds() {
        assertEquals(5.0, EditorActions.segmentDistance(p(50.0, 5.0), p(0.0, 0.0), p(100.0, 0.0)), 1e-9)
        assertEquals(5.0, EditorActions.segmentDistance(p(-3.0, 4.0), p(0.0, 0.0), p(100.0, 0.0)), 1e-9)
    }

    @Test fun dimensionCloudPhotoAndDetailLinkActionsAndStyles() {
        val style = MarkupToolStyle(
            color = 0xFFC62828L,
            width = 3.5,
            opacity = 0.8f,
            dash = PlanDashStyle.DASHED,
            arrowStyle = PlanArrowStyle.FILLED_BOTH,
            fillColor = 0xFFFFE43CL,
            fillOpacity = 0.25f,
        )

        val dimOutcome = EditorActions.span(EditorSession(mode = DrawingMode.Dimension), drawing, p(0.0, 0.0), p(40.0, 0.0), style)
        val dimMark = dimOutcome.change!!(drawing).marks.single()
        assertEquals(PlanMarkKind.DIMENSION, dimMark.kind)
        assertEquals(0xFFC62828L, dimMark.color)
        assertEquals(PlanArrowStyle.FILLED_BOTH, dimMark.arrowStyle)
        assertNull(dimOutcome.message)

        val crossingDim = EditorActions.span(EditorSession(mode = DrawingMode.Dimension), drawing, p(100.0, 250.0), p(250.0, 250.0), style)
        assertNull(crossingDim.change)
        assertEquals("Split dimensions at override zone boundaries.", crossingDim.message)

        val uncalibratedDim = EditorActions.span(
            EditorSession(mode = DrawingMode.Dimension),
            drawing.copy(calibration = PlanCalibrationLayer()),
            p(0.0, 0.0),
            p(10.0, 0.0),
        )
        assertNotNull(uncalibratedDim.change)
        assertEquals("Placed dimension. Calibrate the sheet to show real lengths.", uncalibratedDim.message)

        val flatCloud = EditorActions.span(EditorSession(mode = DrawingMode.Cloud), drawing, p(0.0, 0.0), p(10.0, 0.0), style)
        assertNull(flatCloud.change)
        val cloudMark = EditorActions.span(EditorSession(mode = DrawingMode.Cloud), drawing, p(0.0, 0.0), p(20.0, 30.0), style).change!!(drawing).marks.single()
        assertEquals(PlanMarkKind.CLOUD, cloudMark.kind)
        assertEquals(0.25f, cloudMark.fillOpacity, 1e-6f)

        val ccDialog = EditorActions.span(EditorSession(mode = DrawingMode.CloudCallout), drawing, p(10.0, 10.0), p(50.0, 40.0)).session.dialog
        assertEquals(EditorDialog.PlaceCloudCallout(p(10.0, 10.0), p(50.0, 40.0)), ccDialog)

        val photoDialog = EditorActions.tap(EditorSession(mode = DrawingMode.Photo), drawing, p(15.0, 25.0), 8.0).session.dialog
        assertEquals(EditorDialog.PlacePhoto(p(15.0, 25.0)), photoDialog)

        val detailDialog = EditorActions.tap(EditorSession(mode = DrawingMode.DetailLink), drawing, p(35.0, 45.0), 8.0).session.dialog
        assertEquals(EditorDialog.PlaceDetailLink(p(35.0, 45.0)), detailDialog)
        assertEquals("Arrow callout", DrawingMode.Callout.title)

        val stagedRef = StagedCalibrationRef(id = "s1", zoneId = null, ref = PlanReference(p(0.0, 0.0), p(100.0, 0.0), inches(100)))
        val handle = EndpointHandle(EndpointTarget.StagedReference(stagedRef.id), 0, stagedRef.ref.first)
        assertNull(EditorActions.moveEndpoint(EditorSession(mode = DrawingMode.Reference), drawing, handle, p(5.0, 0.0)).change)
    }

    @Test fun sessionSaverAndCalibrationDraftSaverRoundTripWithinBundleLimits() {
        val allowAll = SaverScope { true }
        val rich = EditorSession(
            page = 3,
            mode = DrawingMode.Route,
            op = EditOp.Tracing(listOf(p(1.0, 2.0), p(10.0, 20.0), p(30.0, 40.0))),
            selectedZoneId = "zone-7",
            focusedRouteId = "route-9",
        )
        val savedRich = with(SessionSaver) { allowAll.save(rich) }!!
        val restoredRich = SessionSaver.restore(savedRich)!!
        assertEquals(rich.page, restoredRich.page)
        assertEquals(rich.mode, restoredRich.mode)
        assertEquals(rich.selectedZoneId, restoredRich.selectedZoneId)
        assertEquals(rich.focusedRouteId, restoredRich.focusedRouteId)
        assertEquals(rich.op, restoredRich.op)

        // Huge tracing op (>500 points) is dropped so Binder bundles don't overflow, keeping page/mode.
        val oversized = rich.copy(op = EditOp.Tracing((0..600).map { p(it.toDouble(), it.toDouble()) }))
        val restoredOversized = SessionSaver.restore(with(SessionSaver) { allowAll.save(oversized) }!!)!!
        assertEquals(3, restoredOversized.page)
        assertEquals(DrawingMode.Route, restoredOversized.mode)
        assertEquals(EditOp.Idle, restoredOversized.op)

        val draft = listOf(StagedCalibrationRef(id = "r1", zoneId = "z1", ref = PlanReference(p(0.0, 0.0), p(50.0, 0.0), inches(120))))
        val savedDraft = with(CalibrationDraftSaver) { allowAll.save(draft) }!!
        assertEquals(draft, CalibrationDraftSaver.restore(savedDraft))
        assertNull(CalibrationDraftSaver.restore(with(CalibrationDraftSaver) { allowAll.save(null) }!!))

        // Draft exceeding 64 KB cap is dropped safely instead of throwing TransactionTooLargeException.
        val giantDraft = (1..400).map { i ->
            StagedCalibrationRef(id = "ref-$i-${"x".repeat(80)}", zoneId = null, ref = PlanReference(p(0.0, 0.0), p(i.toDouble(), 0.0), inches(10)))
        }
        val boundedSave = with(CalibrationDraftSaver) { allowAll.save(giantDraft) }!!
        assertEquals("", boundedSave)
        assertNull(CalibrationDraftSaver.restore(boundedSave))
    }

    @Test fun retainedPhotoHashesAndLeaseTrackerProtectUndoRedoAndEvictionWithoutGaps() {
        val hashA = "1".repeat(64)
        val hashB = "2".repeat(64)
        val hashC = "3".repeat(64)
        fun photoMark(id: String, hash: String) =
            PlanMark(id = id, page = 0, kind = PlanMarkKind.PHOTO, points = listOf(p(10.0, 10.0)), photoSha256 = hash)

        val empty = drawing
        val withA = drawing.copy(marks = listOf(photoMark("mA", hashA)))
        val withAB = drawing.copy(marks = listOf(photoMark("mA", hashA), photoMark("mB", hashB)))
        val withC = drawing.copy(marks = listOf(photoMark("mC", hashC)))

        val events = mutableListOf<String>()
        val activeLeases = mutableMapOf<String, Int>()
        val tracker = PhotoLeaseTracker(
            protect = { h ->
                activeLeases[h] = (activeLeases[h] ?: 0) + 1
                events.add("+$h")
            },
            unprotect = { h ->
                val count = (activeLeases[h] ?: 0) - 1
                if (count <= 0) activeLeases.remove(h) else activeLeases[h] = count
                events.add("-$h")
            },
        )

        // Pin A: previous empty state enters undo stack; no photo in history yet.
        var history = DrawingHistory<PlanDrawing>(maxEntries = 2).push(empty)
        var current = withA
        tracker.update(history.retainedPhotoHashes())
        assertEquals(emptyMap<String, Int>(), activeLeases)

        // Undo A: A moves into redo stack and must be leased once before GC runs.
        val (restoredEmpty, undoneA) = history.undo(current)!!
        history = undoneA
        current = restoredEmpty
        tracker.protect(history.retainedPhotoHashes())
        tracker.update(history.retainedPhotoHashes())
        assertEquals(setOf(hashA), history.retainedPhotoHashes())
        assertEquals(mapOf(hashA to 1), activeLeases)

        // Canceling another photo picker leaves history unchanged: no duplicate protect or release.
        val eventsBeforeIdleUpdate = events.size
        tracker.update(history.retainedPhotoHashes())
        assertEquals(eventsBeforeIdleUpdate, events.size)
        assertEquals(mapOf(hashA to 1), activeLeases)

        // Redo A: A returns to current drawing and leaves history; lease is released cleanly.
        val (restoredA, redoneA) = history.redo(current)!!
        history = redoneA
        current = restoredA
        tracker.protect(history.retainedPhotoHashes())
        tracker.update(history.retainedPhotoHashes())
        assertEquals(emptySet<String>(), history.retainedPhotoHashes())
        assertEquals(emptyMap<String, Int>(), activeLeases)

        // Delete A -> A enters undo stack; pin B -> undo B -> branch edit with C drops B while keeping A leased.
        history = history.push(current)
        current = empty
        tracker.update(history.retainedPhotoHashes())
        assertEquals(mapOf(hashA to 1), activeLeases)

        history = history.push(current)
        current = withAB
        tracker.update(history.retainedPhotoHashes())
        val (backToEmpty, undoneB) = history.undo(current)!!
        history = undoneB
        current = backToEmpty
        tracker.update(history.retainedPhotoHashes())
        assertEquals(setOf(hashA, hashB), history.retainedPhotoHashes())
        assertEquals(mapOf(hashA to 1, hashB to 1), activeLeases)

        // Branch edit drops B from redo, retains A (already protected) and pushes empty, then evicts A on maxEntries=2.
        history = history.push(current)
        current = withC
        tracker.update(history.retainedPhotoHashes())
        assertEquals(mapOf(hashA to 1), activeLeases)

        // Verify update protects new hashes before unprotecting dropped hashes.
        events.clear()
        tracker.update(setOf(hashB))
        assertEquals(listOf("+$hashB", "-$hashA"), events)
        assertEquals(mapOf(hashB to 1), activeLeases)

        // Pushing beyond maxEntries drops old snapshots; tracker releases evicted hashes.
        history = DrawingHistory<PlanDrawing>(maxEntries = 1).push(withA).push(withC)
        tracker.update(history.retainedPhotoHashes())
        assertEquals(setOf(hashC), history.retainedPhotoHashes())
        assertEquals(mapOf(hashC to 1), activeLeases)

        // releaseAll clears every remaining lease and is idempotent.
        tracker.releaseAll()
        tracker.releaseAll()
        assertEquals(emptyMap<String, Int>(), activeLeases)
    }
}
