package com.thedirepack.constructioncalc.feature.panels.domain

import com.thedirepack.constructioncalc.core.model.CircuitKind
import com.thedirepack.constructioncalc.core.model.PanelSystem
import com.thedirepack.constructioncalc.core.ocr.OcrTextLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelScheduleOcrParserTest {

    @Test
    fun parsesBreakerCenterCommercialScheduleLikeAlvisPhoto() {
        // Layout: ODD | DESC | AMPS | AMPS | DESC | EVEN (modeled on alvis_original.jpg).
        val lines = listOf(
            OcrTextLine("CIRCUIT DIRECTORY", 600.0, 20.0, 820.0, 40.0),
            OcrTextLine("PANELBOARD LTR", 600.0, 50.0, 780.0, 70.0),
            OcrTextLine("120/208 VOLT 3 PHASE", 600.0, 80.0, 840.0, 100.0),
            OcrTextLine("NAME: ORANSI - TOOL ROOM 101 400A", 200.0, 120.0, 760.0, 145.0),
            // Row 1 (slots 1 & 2)
            OcrTextLine("1 AIR DRYER", 60.0, 200.0, 260.0, 220.0),
            OcrTextLine("20", 420.0, 200.0, 450.0, 220.0),
            OcrTextLine("20", 520.0, 200.0, 550.0, 220.0),
            OcrTextLine("BAND SAW", 600.0, 200.0, 740.0, 220.0),
            OcrTextLine("2", 920.0, 200.0, 940.0, 220.0),
            // Row 2-4 (3-pole 45A BED MILL 1 on 13/15/17; 3-pole 20A BAND SAW on 4/6)
            OcrTextLine("13 BED MILL 1", 60.0, 320.0, 260.0, 340.0),
            OcrTextLine("45", 420.0, 320.0, 450.0, 340.0),
            OcrTextLine("15 BED MILL 1", 60.0, 350.0, 260.0, 370.0),
            OcrTextLine("17 BED MILL 1", 60.0, 380.0, 260.0, 400.0),
            // Right side: LIGHTING on 20, RECEPTACLES on 22 & 24 (separate 1P circuits!), SPARE on 30
            OcrTextLine("20", 520.0, 420.0, 550.0, 440.0),
            OcrTextLine("LIGHTING", 600.0, 420.0, 720.0, 440.0),
            OcrTextLine("20", 920.0, 420.0, 945.0, 440.0),
            OcrTextLine("20", 520.0, 450.0, 550.0, 470.0),
            OcrTextLine("RECEPTACLES", 600.0, 450.0, 760.0, 470.0),
            OcrTextLine("22", 920.0, 450.0, 945.0, 470.0),
            OcrTextLine("20", 520.0, 480.0, 550.0, 500.0),
            OcrTextLine("RECEPTACLES", 600.0, 480.0, 760.0, 500.0),
            OcrTextLine("24", 920.0, 480.0, 945.0, 500.0),
            OcrTextLine("SPARE", 600.0, 570.0, 680.0, 590.0),
            OcrTextLine("30", 920.0, 570.0, 945.0, 590.0),
        )

        val parsed = PanelScheduleOcrParser.parse(lines, imageWidth = 1000.0, imageHeight = 700.0)
        assertEquals("LTR", parsed.suggestedName)
        assertEquals("TOOL ROOM 101", parsed.location)
        assertEquals(PanelSystem.WYE_208_120, parsed.system)
        assertEquals(400, parsed.busAmps)

        val bySlot = parsed.circuits.associateBy { it.slot }
        assertEquals("AIR DRYER", bySlot[1]?.description)
        assertEquals(20, bySlot[1]?.breakerAmps)
        assertEquals("BAND SAW", bySlot[2]?.description)
        assertEquals(20, bySlot[2]?.breakerAmps)

        // 13/15/17 collapses into a 3-pole 45A breaker.
        assertEquals("BED MILL 1", bySlot[13]?.description)
        assertEquals(3, bySlot[13]?.poles)
        assertEquals(45, bySlot[13]?.breakerAmps)
        assertNull(bySlot[15])
        assertNull(bySlot[17])

        // Generic RECEPTACLES on 22 & 24 stay separate 1-pole circuits.
        assertEquals(1, bySlot[22]?.poles)
        assertEquals(1, bySlot[24]?.poles)

        // SPARE classified cleanly.
        assertEquals(CircuitKind.SPARE, bySlot[30]?.kind)
        assertEquals("", bySlot[30]?.description)

        // Builds a valid Panel without throwing.
        val panel = parsed.toPanel()
        assertEquals("LTR", panel.name)
        assertEquals(PanelSystem.WYE_208_120, panel.system)
        assertEquals(400, panel.busAmps)
        assertTrue(panel.circuits.any { it.slot == 13 && it.poles == 3 && it.breakerAmps == 45 })
    }

    @Test
    fun parsesStandardTwoColumnCardWithGluedNumbersAndDittosLikeEtccPhoto() {
        // Layout: CIR | DESC | CIR | DESC (modeled on etcc_p029_crop_directory.png).
        val lines = listOf(
            OcrTextLine("PANELBOARD / PANNEAU / TABLERO", 40.0, 20.0, 500.0, 40.0),
            OcrTextLine("1", 40.0, 100.0, 60.0, 118.0),
            OcrTextLine("BASEMENT LTS", 90.0, 100.0, 320.0, 118.0),
            OcrTextLine("2", 480.0, 100.0, 500.0, 118.0),
            OcrTextLine("STAIR LTS 1", 530.0, 100.0, 720.0, 118.0),
            // Glued circuit number + description ("14STORAGE RM PLUGS")
            OcrTextLine("13", 40.0, 280.0, 65.0, 298.0),
            OcrTextLine("CORRIDOR LTS 5", 90.0, 280.0, 340.0, 298.0),
            OcrTextLine("14STORAGE RM PLUGS", 480.0, 280.0, 820.0, 298.0),
            // Ditto marks on 20/22/24 -> 3-pole TRASH ROOM FAN
            OcrTextLine("20", 480.0, 370.0, 505.0, 388.0),
            OcrTextLine("TRASH ROOM FAN", 530.0, 370.0, 760.0, 388.0),
            OcrTextLine("22", 480.0, 400.0, 505.0, 418.0),
            OcrTextLine("\"", 600.0, 400.0, 620.0, 418.0),
            OcrTextLine("24", 480.0, 430.0, 505.0, 448.0),
            OcrTextLine("\"", 600.0, 430.0, 620.0, 448.0),
            // Footer boilerplate ignored
            OcrTextLine("SQUARE D", 350.0, 640.0, 520.0, 665.0),
            OcrTextLine("MADE IN U.S.A.", 40.0, 640.0, 180.0, 660.0),
        )

        val parsed = PanelScheduleOcrParser.parse(lines, imageWidth = 900.0, imageHeight = 700.0)
        val bySlot = parsed.circuits.associateBy { it.slot }
        assertEquals("BASEMENT LTS", bySlot[1]?.description)
        assertEquals("STAIR LTS 1", bySlot[2]?.description)
        assertEquals("CORRIDOR LTS 5", bySlot[13]?.description)
        assertEquals("STORAGE RM PLUGS", bySlot[14]?.description)
        assertEquals("TRASH ROOM FAN", bySlot[20]?.description)
        assertEquals(3, bySlot[20]?.poles)
        assertNull(bySlot[22])
        assertNull(bySlot[24])
        assertFalse(parsed.unassignedLines.any { it.contains("SQUARE D") })
    }

    @Test
    fun parsesCenterNumberedCardLikeDiy3Photo() {
        // Layout: DESC | ODD | EVEN | DESC (modeled on diy3_original.png).
        val lines = listOf(
            OcrTextLine("LISTE DES CIRCUITS", 120.0, 40.0, 320.0, 60.0),
            OcrTextLine("CIRCUIT DIRECTORY", 520.0, 40.0, 740.0, 60.0),
            OcrTextLine("APPLIANCE PLUGS", 120.0, 120.0, 360.0, 140.0),
            OcrTextLine("1", 420.0, 120.0, 440.0, 140.0),
            OcrTextLine("2", 470.0, 120.0, 490.0, 140.0),
            OcrTextLine("DISHWASHER", 520.0, 120.0, 700.0, 140.0),
            OcrTextLine("HEATING", 120.0, 200.0, 260.0, 220.0),
            OcrTextLine("17", 418.0, 200.0, 442.0, 220.0),
            OcrTextLine("18", 468.0, 200.0, 492.0, 220.0),
            OcrTextLine("DRYER", 520.0, 200.0, 620.0, 220.0),
            OcrTextLine("125 AMP. 120/208 V.A.C.", 260.0, 340.0, 620.0, 365.0),
        )

        val parsed = PanelScheduleOcrParser.parse(lines, imageWidth = 900.0, imageHeight = 400.0)
        assertEquals(PanelSystem.WYE_208_120, parsed.system)
        assertEquals(125, parsed.busAmps)
        val bySlot = parsed.circuits.associateBy { it.slot }
        assertEquals("APPLIANCE PLUGS", bySlot[1]?.description)
        assertEquals("DISHWASHER", bySlot[2]?.description)
        assertEquals("HEATING", bySlot[17]?.description)
        assertEquals("DRYER", bySlot[18]?.description)
    }

    @Test
    fun parsesBottomUpDirectoryAndOccludedSlotsLikeIotawattAndBargePhotos() {
        // Bottom-up 40..36 on left, 39..35 on right, plus an occluded slot number (38 missing).
        val lines = listOf(
            OcrTextLine("CIRCUIT DIRECTORY", 200.0, 20.0, 480.0, 40.0),
            OcrTextLine("DPA-14", 260.0, 48.0, 380.0, 68.0),
            OcrTextLine("ELECTRICAL ROOM 107", 200.0, 74.0, 460.0, 92.0),
            OcrTextLine("480/277 WYE, 3Ø, 4W", 200.0, 98.0, 460.0, 116.0),
            // Left side descending: 40 (y=200), 38 occluded (y=240), 36 (y=280)
            OcrTextLine("40", 40.0, 190.0, 70.0, 210.0),
            OcrTextLine("GFCI FENCE", 90.0, 190.0, 260.0, 210.0),
            OcrTextLine("BARN SUBPANEL", 90.0, 230.0, 280.0, 250.0), // slot 38 occluded!
            OcrTextLine("36", 40.0, 270.0, 70.0, 290.0),
            OcrTextLine("SPACE", 90.0, 270.0, 180.0, 290.0),
            // Right side descending: 39 (y=200), 37 (y=240), 35 (y=280)
            OcrTextLine("39", 400.0, 190.0, 430.0, 210.0),
            OcrTextLine("GARAGE OUTLET", 450.0, 190.0, 640.0, 210.0),
            OcrTextLine("37", 400.0, 230.0, 430.0, 250.0),
            OcrTextLine("15KW FURNACE", 450.0, 230.0, 640.0, 250.0),
            OcrTextLine("35", 400.0, 270.0, 430.0, 290.0),
            OcrTextLine("15KW FURNACE", 450.0, 270.0, 640.0, 290.0),
        )

        val parsed = PanelScheduleOcrParser.parse(lines, imageWidth = 700.0, imageHeight = 400.0)
        assertEquals("DPA-14", parsed.suggestedName)
        assertEquals("ELECTRICAL ROOM 107", parsed.location)
        assertEquals(PanelSystem.WYE_480_277, parsed.system)
        assertEquals(42, parsed.spaces)

        val bySlot = parsed.circuits.associateBy { it.slot }
        assertEquals("GFCI FENCE", bySlot[40]?.description)
        assertNotNull("Occluded slot 38 should be interpolated", bySlot[38])
        assertEquals("BARN SUBPANEL", bySlot[38]?.description)
        assertTrue(bySlot[38]!!.inferred)
        assertEquals(CircuitKind.SPACE, bySlot[36]?.kind)
        assertNull(bySlot[36]?.breakerAmps)
        assertEquals("GARAGE OUTLET", bySlot[39]?.description)
        // 35 & 37 share "15KW FURNACE" -> merged 2-pole starting at slot 35.
        assertEquals("15KW FURNACE", bySlot[35]?.description)
        assertEquals(2, bySlot[35]?.poles)
    }

    @Test
    fun mergesIntoExistingPanelWithoutOverwritingOccupiedSlots() {
        val existing = newPanel("LP-1").copy(
            circuits = listOf(
                com.thedirepack.constructioncalc.core.model.Circuit(slot = 1, breakerAmps = 20, description = "EXISTING LIGHTS"),
            ),
        )
        val parsed = ParsedPanelSchedule(
            circuits = listOf(
                ParsedPanelCircuit(slot = 1, description = "SCANNED OVERLAP"),
                ParsedPanelCircuit(slot = 3, description = "SCANNED NEW"),
            ),
        )
        val merged = parsed.mergeInto(existing)
        assertEquals(2, merged.circuits.size)
        assertEquals("EXISTING LIGHTS", merged.circuits.first { it.slot == 1 }.description)
        assertEquals("SCANNED NEW", merged.circuits.first { it.slot == 3 }.description)
    }
}
