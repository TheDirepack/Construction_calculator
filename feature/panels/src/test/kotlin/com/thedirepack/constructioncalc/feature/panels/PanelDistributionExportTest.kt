package com.thedirepack.constructioncalc.feature.panels

import com.thedirepack.constructioncalc.core.electrical.ConduitType
import com.thedirepack.constructioncalc.core.electrical.TradeSize
import com.thedirepack.constructioncalc.core.math.Rational
import com.thedirepack.constructioncalc.core.measure.Quantity
import com.thedirepack.constructioncalc.core.measure.UnitSystem
import com.thedirepack.constructioncalc.core.model.Circuit
import com.thedirepack.constructioncalc.core.model.CircuitRef
import com.thedirepack.constructioncalc.core.model.Panel
import com.thedirepack.constructioncalc.core.model.PanelSystem
import com.thedirepack.constructioncalc.core.model.PathSegment
import com.thedirepack.constructioncalc.core.model.Project
import com.thedirepack.constructioncalc.core.model.Raceway
import com.thedirepack.constructioncalc.core.model.Run
import com.thedirepack.constructioncalc.core.model.design.DesignNote
import com.thedirepack.constructioncalc.core.model.design.NoteLevel
import com.thedirepack.constructioncalc.core.model.design.ProjectAnalysis
import com.thedirepack.constructioncalc.core.model.design.ProjectDesign
import com.thedirepack.constructioncalc.core.model.stored
import com.thedirepack.constructioncalc.core.model.withRunPath
import com.thedirepack.constructioncalc.feature.panels.domain.PanelExportLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelDistributionExportTest {

    private fun buildFilledPanel(
        name: String,
        spaces: Int,
        circuitCount: Int = spaces,
        location: String = "",
        note: String = "",
        fedFrom: CircuitRef? = null,
    ): Panel {
        val circuits = (1..circuitCount).map { slot ->
            Circuit(
                slot = slot,
                poles = 1,
                breakerAmps = 20,
                description = "Feeder / Branch Circuit $slot",
                loadVa = 1200.0 + (slot % 5) * 120.0,
            )
        }
        return Panel(
            name = name,
            location = location,
            system = PanelSystem.WYE_208_120,
            spaces = spaces,
            busAmps = 400,
            mainAmps = 400,
            fedFrom = fedFrom,
            note = note,
            circuits = circuits,
        )
    }

    private fun withPanelWarnings(design: ProjectDesign, panelId: String, warningCount: Int): ProjectDesign {
        val extraNotes = (1..warningCount).map { i -> DesignNote("Panel warning $i", NoteLevel.WARNING) }
        return design.copy(
            panels = design.panels.map { pd ->
                if (pd.panel.id == panelId) pd.copy(notes = pd.notes + extraNotes) else pd
            },
        )
    }

    private fun assertPlanFitsCleanly(plan: DistributionPdfPlan, expectedRowCount: Int) {
        assertEquals(expectedRowCount, plan.allRows.size)
        assertTrue(plan.rowHeight >= PanelExportMetrics.DIST_MIN_ROW_H)
        assertTrue(plan.rowHeight <= PanelExportMetrics.DIST_MAX_ROW_H)
        assertEquals(plan.allRows, plan.pages.flatMap { it.rows })

        val bodyTop = plan.headerBottomY + PanelExportMetrics.DIST_HEADER_ROW_H
        val wireLegendY = PanelExportMetrics.PAGE_H - PanelExportMetrics.MARGIN + 6f
        val pageFooterY = PanelExportMetrics.PAGE_H - PanelExportMetrics.MARGIN + 16f

        plan.pages.forEachIndexed { idx, slice ->
            assertEquals(idx + 1, slice.panelPageIndex)
            assertEquals(plan.pageCount, slice.panelPageCount)
            assertTrue("Page ${slice.panelPageIndex} must have at least one row", slice.rows.isNotEmpty())
            assertEquals(idx == plan.pages.lastIndex, slice.isLastPage)

            val tableBottom = bodyTop + plan.rowHeight * slice.rows.size
            if (slice.isLastPage) {
                val maxTableBottom = PanelExportMetrics.PAGE_H - PanelExportMetrics.MARGIN - plan.totalsHeight
                assertTrue(
                    "Final page table bottom $tableBottom exceeded $maxTableBottom",
                    tableBottom <= maxTableBottom + 1e-3f,
                )
                val totalsLines = 3 + plan.warnings.size // phase line + total line + extra summary + warnings
                val lastBaseline = tableBottom + 16f + 12f * (totalsLines - 1)
                assertTrue(
                    "Final totals/warning baseline $lastBaseline must stay above wire legend $wireLegendY",
                    lastBaseline < wireLegendY,
                )
                assertTrue(wireLegendY < pageFooterY)
                assertTrue(pageFooterY < PanelExportMetrics.PAGE_H.toFloat())
            } else {
                val maxTableBottom =
                    PanelExportMetrics.PAGE_H - PanelExportMetrics.MARGIN - PanelExportMetrics.DIST_CONTINUATION_FOOTER_RESERVE
                assertTrue(
                    "Continuation page ${slice.panelPageIndex} table bottom $tableBottom exceeded $maxTableBottom",
                    tableBottom <= maxTableBottom + 1e-3f,
                )
            }
        }
    }

    @Test fun eightyFourCircuitDistributionSinglePaginatesCleanlyWithoutClipping() {
        val upstreamCircuit = Circuit(slot = 1, poles = 3, breakerAmps = 400, description = "Main Distribution")
        val upstreamPanel = Panel(name = "MDP", spaces = 12, circuits = listOf(upstreamCircuit))
        val panel84 = buildFilledPanel(
            name = "DP-84",
            spaces = 84,
            location = "Electrical Room 2B",
            note = "Feeders and sub-distribution breakers",
            fedFrom = CircuitRef(upstreamPanel.id, upstreamCircuit.id),
        )
        val project = Project(name = "Tower 84", createdAt = 0L, panels = listOf(upstreamPanel, panel84))
        val baseDesign = ProjectAnalysis.analyze(project)
        val designWithWarnings = withPanelWarnings(baseDesign, panel84.id, warningCount = 6)

        val minimalPlan = planDistributionPdf(project, baseDesign, panel84, header = emptyList())
        assertTrue("84 circuits must paginate across >= 2 Letter pages", minimalPlan.pageCount >= 2)
        assertEquals((1..84).map { it.toString() }, minimalPlan.allRows.map { it.slots })
        assertPlanFitsCleanly(minimalPlan, expectedRowCount = 84)

        val fullHeader = listOf("DirePack Electrical LLC", "License #EC-12345", "(555) 010-2000")
        val fullPlan = planDistributionPdf(project, designWithWarnings, panel84, header = fullHeader)
        assertTrue("84 circuits with full header and warnings must paginate across >= 2 pages", fullPlan.pageCount >= 2)
        assertEquals(PanelExportMetrics.MAX_PAGE_WARNINGS, fullPlan.warnings.size)
        assertEquals((1..84).map { it.toString() }, fullPlan.allRows.map { it.slots })
        assertPlanFitsCleanly(fullPlan, expectedRowCount = 84)
    }

    @Test fun max120SpacePanelPaginatesAcrossMultiplePagesWithoutClipping() {
        val panel120 = buildFilledPanel(
            name = "DP-120",
            spaces = Panel.MAX_SPACES,
            location = "Main Gear Vault",
            note = "Maximum 120-space panelboard",
        )
        val project = Project(name = "Max Spaces", createdAt = 0L, panels = listOf(panel120))
        val design = withPanelWarnings(ProjectAnalysis.analyze(project), panel120.id, warningCount = 7)
        val header = listOf("Company Line 1", "Company Line 2", "Company Line 3")

        val plan = planDistributionPdf(project, design, panel120, header = header)
        assertTrue(plan.pageCount >= 2)
        assertEquals((1..120).map { it.toString() }, plan.allRows.map { it.slots })
        assertPlanFitsCleanly(plan, expectedRowCount = 120)
    }

    @Test fun boundaryRowCountsBetweenFinalAndContinuationCapacityNeverProduceEmptyPage() {
        val header = listOf("Contractor Co.", "555-0199")
        for (count in 55..84) {
            val panel = buildFilledPanel(name = "P-$count", spaces = count, circuitCount = count)
            val project = Project(name = "Boundary $count", createdAt = 0L, panels = listOf(panel))
            val design = withPanelWarnings(ProjectAnalysis.analyze(project), panel.id, warningCount = 4)

            val plan = planDistributionPdf(project, design, panel, header = header)
            assertPlanFitsCleanly(plan, expectedRowCount = count)
        }
    }

    @Test fun standard42SpaceAndSmallDistributionPanelsStayOnSinglePage() {
        val panel42 = buildFilledPanel(name = "LP-42", spaces = 42, circuitCount = 42)
        val smallPanel = buildFilledPanel(name = "LP-12", spaces = 12, circuitCount = 4)
        val project = Project(name = "Standard Panels", createdAt = 0L, panels = listOf(panel42, smallPanel))
        val design = ProjectAnalysis.analyze(project)

        val plan42 = planDistributionPdf(project, design, panel42, header = emptyList())
        assertEquals(1, plan42.pageCount)
        assertPlanFitsCleanly(plan42, expectedRowCount = 42)
        assertEquals(PanelExportMetrics.PAGE_H.toFloat(), planDistributionPng(project, design, panel42, emptyList()).canvasHeightPt, 1e-3f)

        val plan12 = planDistributionPdf(project, design, smallPanel, header = emptyList())
        assertEquals(1, plan12.pageCount)
        assertPlanFitsCleanly(plan12, expectedRowCount = 5) // 4 circuits + 1 open-spaces summary row
        assertEquals(PanelExportMetrics.PAGE_H.toFloat(), planDistributionPng(project, design, smallPanel, emptyList()).canvasHeightPt, 1e-3f)
    }

    @Test fun multiPanelAndSinglePanelDocumentPlansUpdatePageCountsAccurately() {
        val small = buildFilledPanel(name = "LP-1", spaces = 12, circuitCount = 12)
        val large84 = buildFilledPanel(name = "DP-84", spaces = 84, circuitCount = 84)
        val medium = buildFilledPanel(name = "LP-2", spaces = 24, circuitCount = 24)

        val run = Run(name = "Main Pull", raceway = Raceway(ConduitType.EMT, TradeSize.S_3_4))
        val wiredCircuit = Circuit(slot = 1, poles = 1, breakerAmps = 20, description = "Run Load", loadVa = 1440.0, runIds = listOf(run.id))
        val smallWithRun = small.copy(circuits = listOf(wiredCircuit) + small.circuits.drop(1))

        val baseProject = Project(
            name = "Multi-Panel Job",
            createdAt = 0L,
            runs = listOf(run),
            panels = listOf(smallWithRun, large84, medium),
        ).withRunPath(
            run.id,
            listOf(PathSegment.Straight(Quantity.feet(Rational.of(80)).stored()), PathSegment.Bend(90.0)),
            now = 1L,
        )
        val design = withPanelWarnings(ProjectAnalysis.analyze(baseProject), large84.id, warningCount = 6)

        val fullDistDoc = planPdfDocument(
            project = baseProject,
            design = design,
            panelIds = null,
            header = listOf("ACME Electric"),
            units = UnitSystem.IMPERIAL,
            layout = PanelExportLayout.DISTRIBUTION_SINGLE,
        )
        val largePlan = planDistributionPdf(baseProject, design, large84, listOf("ACME Electric"))
        val expectedPanelPages = 1 + largePlan.pageCount + 1
        val extraPages = fullDistDoc.pages.filterIsInstance<PanelPdfPageEntry.Extras>()
        assertTrue("Expected warnings/takeoff extra page(s)", extraPages.isNotEmpty())
        assertEquals(expectedPanelPages + extraPages.size, fullDistDoc.totalPages)
        assertEquals((1..fullDistDoc.totalPages).toList(), fullDistDoc.pages.map { it.pageNumber })

        val distSlices = fullDistDoc.pages.filterIsInstance<PanelPdfPageEntry.Distribution>()
        assertEquals(1 + largePlan.pageCount + 1, distSlices.size)
        val largeSlices = distSlices.filter { it.plan.panel.id == large84.id }
        assertEquals(largePlan.pageCount, largeSlices.size)
        assertEquals((1..largePlan.pageCount).toList(), largeSlices.map { it.slice.panelPageIndex })
        assertTrue(largeSlices.all { it.slice.panelPageCount == largePlan.pageCount })

        val singleDistDoc = planPdfDocument(
            project = baseProject,
            design = design,
            panelIds = listOf(large84.id),
            header = listOf("ACME Electric"),
            units = UnitSystem.IMPERIAL,
            layout = PanelExportLayout.DISTRIBUTION_SINGLE,
        )
        val singleExtraPages = singleDistDoc.pages.filterIsInstance<PanelPdfPageEntry.Extras>()
        assertEquals(largePlan.pageCount + singleExtraPages.size, singleDistDoc.totalPages)
        assertEquals((1..singleDistDoc.totalPages).toList(), singleDistDoc.pages.map { it.pageNumber })

        val branchDoc = planPdfDocument(
            project = baseProject,
            design = design,
            panelIds = null,
            header = listOf("ACME Electric"),
            units = UnitSystem.IMPERIAL,
            layout = PanelExportLayout.BRANCH_STANDARD,
        )
        val branchPanels = branchDoc.pages.filterIsInstance<PanelPdfPageEntry.BranchOrDoor>()
        assertEquals(3, branchPanels.size)
        assertEquals(3 + extraPages.size, branchDoc.totalPages)
        assertEquals((1..branchDoc.totalPages).toList(), branchDoc.pages.map { it.pageNumber })

        val emptyProject = Project(name = "Empty", createdAt = 0L)
        val emptyDoc = planPdfDocument(
            project = emptyProject,
            design = ProjectAnalysis.analyze(emptyProject),
            panelIds = null,
            header = emptyList(),
            layout = PanelExportLayout.DISTRIBUTION_SINGLE,
        )
        assertEquals(1, emptyDoc.totalPages)
        assertTrue(emptyDoc.pages.single() is PanelPdfPageEntry.EmptyPanels)
        assertEquals(1, emptyDoc.pages.single().pageNumber)
    }

    @Test fun eightyFourCircuitDistributionSinglePngGrowsCanvasHeightWithoutClipping() {
        val panel84 = buildFilledPanel(
            name = "DP-84",
            spaces = 84,
            location = "Basement Main",
            note = "84-circuit distribution board",
        )
        val project = Project(name = "PNG Height Test", createdAt = 0L, panels = listOf(panel84))
        val design = withPanelWarnings(ProjectAnalysis.analyze(project), panel84.id, warningCount = 6)

        listOf(emptyList(), listOf("ACME Electric", "555-0100", "CA #99999")).forEach { header ->
            val pngLayout = planDistributionPng(project, design, panel84, header)
            assertEquals(84, pngLayout.rows.size)
            assertTrue(
                "Expected dynamic PNG canvas height > ${PanelExportMetrics.PAGE_H} for 84 circuits, got ${pngLayout.canvasHeightPt}",
                pngLayout.canvasHeightPt > PanelExportMetrics.PAGE_H.toFloat(),
            )
            assertTrue(pngLayout.rowHeight >= PanelExportMetrics.DIST_MIN_ROW_H)
            assertTrue(pngLayout.rowHeight <= PanelExportMetrics.DIST_MAX_ROW_H)

            val maxTableBottom = pngLayout.canvasHeightPt - PanelExportMetrics.MARGIN - pngLayout.totalsHeight
            assertTrue(pngLayout.tableBottomY <= maxTableBottom + 1e-3f)

            val totalsLines = 3 + pngLayout.warnings.size
            val lastTotalsBaseline = pngLayout.totalsStartY + 12f * (totalsLines - 1)
            assertTrue(lastTotalsBaseline < pngLayout.wireLegendY)
            assertTrue(pngLayout.wireLegendY < pngLayout.pageFooterY)
            assertTrue(pngLayout.pageFooterY < pngLayout.canvasHeightPt)

            for (scale in PanelPngRetry.FALLBACK_SCALES) {
                val (wPx, hPx) = PanelPngRetry.pngDimensionsPx(
                    PanelExportMetrics.PAGE_W.toFloat(),
                    pngLayout.canvasHeightPt,
                    scale,
                )
                assertTrue(wPx >= PanelExportMetrics.PAGE_W)
                assertTrue(hPx > PanelExportMetrics.PAGE_H)
            }
        }

        assertEquals(
            PanelExportMetrics.PAGE_H.toFloat(),
            panelPngHeightPt(project, design, panel84, emptyList(), PanelExportLayout.BRANCH_STANDARD),
            1e-3f,
        )
        assertEquals(
            PanelExportMetrics.PAGE_H.toFloat(),
            panelPngHeightPt(project, design, panel84, emptyList(), PanelExportLayout.PANEL_DOOR),
            1e-3f,
        )
        assertFalse(
            panelPngHeightPt(project, design, panel84, emptyList(), PanelExportLayout.DISTRIBUTION_SINGLE) ==
                PanelExportMetrics.PAGE_H.toFloat(),
        )
    }
}
