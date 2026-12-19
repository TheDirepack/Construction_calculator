package com.thedirepack.constructioncalc.feature.drawings

import androidx.compose.runtime.saveable.SaverScope
import com.thedirepack.constructioncalc.core.model.PlanPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The open dialog survives process death, and every dialog variant round-trips: they carry only
 * primitives, ids and page points, so the saved bundle stays small.
 */
class SessionSaverTest {
    private val allowAll = SaverScope { true }

    private fun save(session: EditorSession): String = with(SessionSaver) { allowAll.save(session) }!!

    private fun restore(raw: String): EditorSession? = SessionSaver.restore(raw)

    @Test fun everyDialogVariantSurvivesASaveRestore() {
        val zone = "zone-1"
        val first = PlanPoint(120.5, 88.25)
        val second = PlanPoint(410.75, 233.125)
        val point = PlanPoint(12.0, 34.5)
        val dialogs = listOf(
            EditorDialog.NewZone(first, second),
            EditorDialog.Reference(zoneId = null, first = first, second = second),
            EditorDialog.Reference(zoneId = zone, first = first, second = second),
            EditorDialog.EditStagedReference("staged-9"),
            EditorDialog.StagedCalibrationList,
            EditorDialog.PlaceText(point),
            EditorDialog.PickSymbol,
            EditorDialog.PlaceCallout(first, second),
            EditorDialog.PlaceCloudCallout(first, second),
            EditorDialog.PlacePhoto(point),
            EditorDialog.ViewPhoto("mark-3"),
            EditorDialog.PlaceDetailLink(point),
            EditorDialog.EditDetailLink("mark-4"),
            EditorDialog.EditMarkStyle(markId = null),
            EditorDialog.EditMarkStyle(markId = "mark-5"),
            EditorDialog.EditMeasurement("m-1"),
            EditorDialog.Calibration,
            EditorDialog.PageItems,
            EditorDialog.Takeoff,
            EditorDialog.SendRoute,
            EditorDialog.MarkupsList,
            EditorDialog.VisibilityFilter,
        )
        for (dialog in dialogs) {
            val restored = restore(save(EditorSession(page = 3, mode = DrawingMode.Reference, dialog = dialog)))!!
            assertEquals("$dialog lost its page", 3, restored.page)
            assertEquals("$dialog lost its mode", DrawingMode.Reference, restored.mode)
            assertEquals(dialog, restored.dialog)
        }
    }

    @Test fun aDialogSurvivesAlongsideTheWholeSession() {
        val session = EditorSession(
            page = 12,
            mode = DrawingMode.Route,
            op = EditOp.Tracing(listOf(PlanPoint(1.0, 2.0), PlanPoint(3.5, 4.25))),
            dialog = EditorDialog.EditMeasurement("m-7"),
            selectedZoneId = "zone-2",
            focusedRouteId = "route-5",
        )
        assertEquals(session, restore(save(session)))
    }

    @Test fun areaModeAndTracingRoundTripThroughSessionSaver() {
        val session = EditorSession(
            page = 2,
            mode = DrawingMode.Area,
            op = EditOp.Tracing(listOf(PlanPoint(0.0, 0.0), PlanPoint(10.0, 0.0), PlanPoint(10.0, 20.0))),
            selectedZoneId = "zone-area",
        )
        assertEquals(session, restore(save(session)))
    }

    @Test fun anOverlongRouteDropsItsOpAndKeepsItsDialog() {
        // Far more route points than the saveable cap: the op is dropped, the dialog is kept.
        val points = List(5000) { PlanPoint(it * 1.5, it * 0.25) }
        val restored = restore(save(EditorSession(
            page = 5,
            mode = DrawingMode.Route,
            op = EditOp.Tracing(points),
            dialog = EditorDialog.SendRoute,
        )))!!
        assertEquals(5, restored.page)
        assertEquals(DrawingMode.Route, restored.mode)
        assertEquals(EditorDialog.SendRoute, restored.dialog)
        assertEquals(EditOp.Idle, restored.op)
    }

    @Test fun aJumpedToMarkupKeepsItsFocusAndDialogAcrossProcessDeath() {
        val session = EditorSession(
            page = 7,
            mode = DrawingMode.Adjust,
            dialog = EditorDialog.MarkupsList,
            focusedRouteId = "route-9",
            focusedMarkId = "mark-4",
        )
        assertEquals(session, restore(save(session)))
    }

    @Test fun aSessionWithoutAFocusedMarkRestoresNull() {
        val restored = restore(save(EditorSession(page = 1, mode = DrawingMode.Text)))!!
        assertNull(restored.focusedMarkId)
    }

    @Test fun anOldSessionWithoutTheFocusFieldRestoresAsNoFocus() {
        val legacy = """{"page":2,"mode":"Pen","selectedZoneId":"z1","focusedRouteId":"route-2"}"""
        val restored = restore(legacy)!!
        assertEquals(2, restored.page)
        assertEquals(DrawingMode.Pen, restored.mode)
        assertEquals("z1", restored.selectedZoneId)
        assertEquals("route-2", restored.focusedRouteId)
        assertNull(restored.focusedMarkId)
        assertNull(restored.dialog)
    }

    @Test fun aDialogWithMissingFieldsRestoresAsNoDialog() {
        val restored = restore("""{"page":4,"mode":"Adjust","dialog":{"type":"placeText"}}""")!!
        assertEquals(4, restored.page)
        assertNull(restored.dialog)
    }

    @Test fun anUnknownDialogTypeRestoresAsNoDialog() {
        assertNull(restore("""{"page":4,"mode":"Adjust","dialog":{"type":"somethingFromAFutureVersion","id":"x"}}""")?.dialog)
    }

    @Test fun halfWrittenDialogPointsRestoreAsNoDialogNotACrash() {
        val raw = """{"page":1,"mode":"Navigate","dialog":{"type":"reference","zoneId":"z","first":[10.0],"second":[3.0,4.0]}}"""
        assertNull(restore(raw)?.dialog)
    }

    @Test fun damagedOrEmptySessionsFallBackToTheDefault() {
        assertEquals(EditorSession(), restore(""))
        assertEquals(EditorSession(), restore("not json at all"))
        assertEquals(EditorSession(), restore("{}"))
        assertEquals(EditorSession(), restore("""{"page":"bad","mode":"Nope","first":[1,2,3]}"""))
    }

    @Test fun aSavedSessionStaysInsideBinderBundleLimits() {
        // A dialog next to the largest op the saver will keep must still fit in one transaction.
        val points = List(500) { PlanPoint(1234.5678, 9876.54321) }
        val saved = save(EditorSession(
            page = 0,
            mode = DrawingMode.Route,
            op = EditOp.Tracing(points),
            dialog = EditorDialog.ViewPhoto("mark-with-a-long-id"),
        ))
        assertTrue("Saved bundle is ${saved.length} chars", saved.length <= 64 * 1024)
        assertEquals(EditorDialog.ViewPhoto("mark-with-a-long-id"), restore(saved)?.dialog)
    }
}