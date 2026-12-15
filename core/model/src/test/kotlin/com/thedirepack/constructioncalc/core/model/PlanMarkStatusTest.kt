package com.thedirepack.constructioncalc.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Markup statuses: a mark made before statuses existed decodes as Open, a status once set
 * survives a round trip, and the cycle walks Open → In progress → Resolved → Verified → Open.
 */
class PlanMarkStatusTest {
    private val sha = "a".repeat(64)

    @Test fun nextCyclesThroughEveryStatusAndWraps() {
        assertEquals(PlanMarkStatus.IN_PROGRESS, PlanMarkStatus.OPEN.next())
        assertEquals(PlanMarkStatus.RESOLVED, PlanMarkStatus.IN_PROGRESS.next())
        assertEquals(PlanMarkStatus.VERIFIED, PlanMarkStatus.RESOLVED.next())
        assertEquals(PlanMarkStatus.OPEN, PlanMarkStatus.VERIFIED.next())
    }

    @Test fun everyStatusHasALabel() {
        assertEquals(listOf("Open", "In progress", "Resolved", "Verified"), PlanMarkStatus.entries.map { it.label })
    }

    @Test fun oldJsonWithoutStatusFieldsDecodesAsOpen() {
        val legacyJson = """
            {
              "format": "construction-calc/project",
              "version": 1,
              "project": {
                "id": "p1",
                "name": "Job",
                "createdAt": 1,
                "drawings": [
                  {
                    "id": "d1",
                    "name": "E1.pdf",
                    "sha256": "$sha",
                    "marks": [
                      {
                        "id": "m1",
                        "page": 0,
                        "kind": "TEXT",
                        "points": [{"x": 0.0, "y": 0.0}],
                        "text": "Move this receptacle"
                      },
                      {
                        "id": "m2",
                        "page": 1,
                        "kind": "LINE",
                        "points": [{"x": 1.0, "y": 1.0}, {"x": 4.0, "y": 6.0}]
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()
        val decoded = ProjectCodec.decode(legacyJson)
        val marks = decoded.drawings.single().marks
        assertEquals(2, marks.size)
        for (mark in marks) {
            assertEquals("$mark lost its default status", PlanMarkStatus.OPEN, mark.status)
            assertEquals("$mark lost its default note", "", mark.statusNote)
            assertNull("$mark has no status timestamp until one is set", mark.statusUpdatedAtEpochMs)
        }
    }

    @Test fun statusFieldsRoundTripThroughProjectJson() {
        val resolved = PlanMark(
            id = "m1",
            page = 0,
            kind = PlanMarkKind.TEXT,
            points = listOf(PlanPoint(0.0, 0.0)),
            status = PlanMarkStatus.RESOLVED,
            statusNote = "Poured 10/14",
            statusUpdatedAtEpochMs = 1_700_000_000_000L,
        )
        val drawing = PlanDrawing(id = "d1", name = "E1.pdf", sha256 = sha, marks = listOf(resolved))
        val restored = ProjectCodec.decode(ProjectCodec.encode(Project.create("Job", 1L).copy(drawings = listOf(drawing)), 2L))
        val mark = restored.drawings.single().marks.single()
        assertEquals(PlanMarkStatus.RESOLVED, mark.status)
        assertEquals("Poured 10/14", mark.statusNote)
        assertEquals(1_700_000_000_000L, mark.statusUpdatedAtEpochMs)
    }

    @Test fun withStatusStampsTheChangeAndKeepsEverythingElse() {
        val mark = PlanMark(
            id = "m1",
            page = 2,
            kind = PlanMarkKind.PHOTO,
            points = listOf(PlanPoint(10.0, 20.0)),
            text = "Grounded bus",
            areaTag = "Mech 102",
            photoSha256 = "b".repeat(64),
        )
        val updated = mark.withStatus(PlanMarkStatus.VERIFIED, now = 3L)
        assertEquals(PlanMarkStatus.VERIFIED, updated.status)
        assertEquals(3L, updated.statusUpdatedAtEpochMs)
        assertEquals(mark.text, updated.text)
        assertEquals(mark.areaTag, updated.areaTag)
        assertEquals(mark.photoSha256, updated.photoSha256)
        // The original is untouched: status changes go through copy, as every other edit does.
        assertEquals(PlanMarkStatus.OPEN, mark.status)
    }

    @Test fun statusNotesAreBounded() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            PlanMark(page = 0, kind = PlanMarkKind.LINE, points = listOf(PlanPoint(0.0, 0.0)), statusNote = "n".repeat(2_001))
        }
        assertTrue(PlanMarkStatus.entries.isNotEmpty())
    }
}