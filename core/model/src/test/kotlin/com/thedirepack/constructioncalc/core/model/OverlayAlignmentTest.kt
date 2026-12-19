package com.thedirepack.constructioncalc.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class OverlayAlignmentTest {
    private val eps = 1e-4f

    private fun applyTransform(t: OverlayTransform, p: PlanPoint): PlanPoint {
        val rad = Math.toRadians(t.rotationDegrees.toDouble())
        val a = t.scale * cos(rad)
        val b = t.scale * sin(rad)
        return PlanPoint(
            x = a * p.x - b * p.y + t.offsetX,
            y = b * p.x + a * p.y + t.offsetY,
        )
    }

    @Test fun solveSimilarityIdentityTwoAndThreePoints() {
        val pts2 = listOf(PlanPoint(10.0, 20.0), PlanPoint(210.0, 120.0))
        val t2 = solveSimilarityAlignment(pts2, pts2)
        assertNotNull(t2)
        assertEquals(1f, t2!!.scale, eps)
        assertEquals(0f, t2.rotationDegrees, eps)
        assertEquals(0f, t2.offsetX, eps)
        assertEquals(0f, t2.offsetY, eps)

        val pts3 = listOf(PlanPoint(10.0, 20.0), PlanPoint(210.0, 20.0), PlanPoint(10.0, 170.0))
        val t3 = solveSimilarityAlignment(pts3, pts3)
        assertNotNull(t3)
        assertEquals(1f, t3!!.scale, eps)
        assertEquals(0f, t3.rotationDegrees, eps)
        assertEquals(0f, t3.offsetX, eps)
        assertEquals(0f, t3.offsetY, eps)
    }

    @Test fun solveSimilarityPureTranslation() {
        val overlay = listOf(PlanPoint(0.0, 0.0), PlanPoint(100.0, 0.0), PlanPoint(0.0, 80.0))
        val base = overlay.map { PlanPoint(it.x + 42.5, it.y - 17.25) }

        val t = solveSimilarityAlignment(base, overlay)
        assertNotNull(t)
        assertEquals(1f, t!!.scale, eps)
        assertEquals(0f, t.rotationDegrees, eps)
        assertEquals(42.5f, t.offsetX, eps)
        assertEquals(-17.25f, t.offsetY, eps)
    }

    @Test fun solveSimilarityNinetyDegreeRotationAndDoubleScale() {
        val overlay = listOf(PlanPoint(10.0, 20.0), PlanPoint(110.0, 20.0))
        // scale = 2, rotation = +90° CW (screen coords: (x, y) -> (-2y + ox, 2x + oy))
        val ox = 300.0
        val oy = -50.0
        val base = overlay.map { p -> PlanPoint(-2.0 * p.y + ox, 2.0 * p.x + oy) }

        val t = solveSimilarityAlignment(base, overlay)
        assertNotNull(t)
        assertEquals(2f, t!!.scale, eps)
        assertEquals(90f, t.rotationDegrees, eps)
        assertEquals(ox.toFloat(), t.offsetX, 1e-3f)
        assertEquals(oy.toFloat(), t.offsetY, 1e-3f)

        overlay.zip(base).forEach { (ovl, exp) ->
            val mapped = applyTransform(t, ovl)
            assertEquals(exp.x, mapped.x, 1e-3)
            assertEquals(exp.y, mapped.y, 1e-3)
        }
    }

    @Test fun solveSimilarityThreePointNoisyFit() {
        val overlay = listOf(
            PlanPoint(100.0, 100.0),
            PlanPoint(500.0, 100.0),
            PlanPoint(100.0, 400.0),
        )
        val truth = OverlayTransform(scale = 1.5f, rotationDegrees = -30f, offsetX = 75f, offsetY = 120f)
        val noise = listOf(
            PlanPoint(0.4, -0.3),
            PlanPoint(-0.5, 0.2),
            PlanPoint(0.1, 0.4),
        )
        val base = overlay.zip(noise).map { (p, n) ->
            val exact = applyTransform(truth, p)
            PlanPoint(exact.x + n.x, exact.y + n.y)
        }

        val solved = solveSimilarityAlignment(base, overlay)
        assertNotNull(solved)
        assertEquals(truth.scale, solved!!.scale, 0.01f)
        assertEquals(truth.rotationDegrees, solved.rotationDegrees, 0.2f)
        assertEquals(truth.offsetX, solved.offsetX, 1.0f)
        assertEquals(truth.offsetY, solved.offsetY, 1.0f)

        overlay.zip(base).forEach { (ovl, target) ->
            val mapped = applyTransform(solved, ovl)
            assertTrue(kotlin.math.hypot(mapped.x - target.x, mapped.y - target.y) < 1.0)
        }
    }

    @Test fun solveSimilarityRejectsDegenerateInputs() {
        // Empty and single-point
        assertNull(solveSimilarityAlignment(emptyList(), emptyList()))
        assertNull(solveSimilarityAlignment(listOf(PlanPoint(0.0, 0.0)), listOf(PlanPoint(0.0, 0.0))))

        // Mismatched sizes
        assertNull(
            solveSimilarityAlignment(
                listOf(PlanPoint(0.0, 0.0), PlanPoint(10.0, 0.0)),
                listOf(PlanPoint(0.0, 0.0), PlanPoint(10.0, 0.0), PlanPoint(0.0, 10.0)),
            ),
        )

        // Coincident 2-point inputs
        assertNull(
            solveSimilarityAlignment(
                listOf(PlanPoint(5.0, 5.0), PlanPoint(5.0, 5.0)),
                listOf(PlanPoint(0.0, 0.0), PlanPoint(10.0, 0.0)),
            ),
        )
        assertNull(
            solveSimilarityAlignment(
                listOf(PlanPoint(0.0, 0.0), PlanPoint(10.0, 0.0)),
                listOf(PlanPoint(3.0, 4.0), PlanPoint(3.0, 4.0)),
            ),
        )

        // 3 collinear overlay points
        assertNull(
            solveSimilarityAlignment(
                listOf(PlanPoint(0.0, 0.0), PlanPoint(10.0, 0.0), PlanPoint(0.0, 10.0)),
                listOf(PlanPoint(0.0, 0.0), PlanPoint(10.0, 0.0), PlanPoint(20.0, 0.0)),
            ),
        )

        // 3 collinear base points
        assertNull(
            solveSimilarityAlignment(
                listOf(PlanPoint(0.0, 0.0), PlanPoint(10.0, 10.0), PlanPoint(20.0, 20.0)),
                listOf(PlanPoint(0.0, 0.0), PlanPoint(10.0, 0.0), PlanPoint(0.0, 10.0)),
            ),
        )

        // 3 points with two coincident
        assertNull(
            solveSimilarityAlignment(
                listOf(PlanPoint(0.0, 0.0), PlanPoint(0.0, 0.0), PlanPoint(10.0, 10.0)),
                listOf(PlanPoint(0.0, 0.0), PlanPoint(10.0, 0.0), PlanPoint(0.0, 10.0)),
            ),
        )
    }

    @Test fun overlayAlignmentsDecodeCleanlyFromLegacyJsonAndRoundTrip() {
        val sha = "a".repeat(64)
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
                    "sha256": "$sha"
                  }
                ]
              }
            }
        """.trimIndent()
        val legacyProject = ProjectCodec.decode(legacyJson)
        assertEquals(emptyList<PlanOverlayAlignment>(), legacyProject.drawings.single().overlayAlignments)

        val alignment = PlanOverlayAlignment(
            basePage = 1,
            otherDrawingId = "d2",
            otherPage = 0,
            offsetX = 12.5f,
            offsetY = -8.25f,
            scale = 1.05f,
            rotationDegrees = 1.5f,
            opacity = 0.65f,
        )
        val drawing = PlanDrawing(
            id = "d1",
            name = "E1.pdf",
            sha256 = sha,
            overlayAlignments = listOf(alignment),
        )
        val stored = Project.create("Job", now = 1L).copy(drawings = listOf(drawing))
        val reopened = ProjectCodec.decode(ProjectCodec.encode(stored, exportedAt = 2L))
        assertEquals(listOf(alignment), reopened.drawings.single().overlayAlignments)
    }

    @Test fun overlayAlignmentValidatesInputs() {
        assertThrows(IllegalArgumentException::class.java) {
            PlanOverlayAlignment(basePage = -1, otherDrawingId = "d2", otherPage = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PlanOverlayAlignment(basePage = 0, otherDrawingId = "   ", otherPage = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PlanOverlayAlignment(basePage = 0, otherDrawingId = "d2", otherPage = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PlanOverlayAlignment(basePage = 0, otherDrawingId = "d2", otherPage = 0, scale = 0f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PlanOverlayAlignment(basePage = 0, otherDrawingId = "d2", otherPage = 0, opacity = 1.2f)
        }
    }
}
