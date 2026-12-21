package com.thedirepack.constructioncalc.core.model

import kotlinx.serialization.Serializable

/**
 * Lossless Construction Calc drawing state embedded in a PDF's ISO 32000-1 §14.5
 * `/Root /PieceInfo /ConstructionCalc` dictionary.
 *
 * Standard PDF viewers (Foxit, Acrobat, Bluebeam, Chrome, Preview) read the standard ISO 32000
 * `/Annots`, `/VP`, and `/Measure` objects written alongside this payload; Construction Calc
 * reads this payload to restore app-unique capabilities (Skew / 2D Warp calibration fields,
 * calibration reference & check lines, routes, custom SVG symbol libraries, revisions, overlay
 * alignments, pressure-sensitive ink, and circuit/area tags) without loss.
 */
@Serializable
data class PlanDrawingPdfState(
    val version: Int = VERSION,
    val calibration: PlanCalibrationLayer = PlanCalibrationLayer(),
    val zones: List<PlanZone> = emptyList(),
    val measurements: List<PlanMeasurement> = emptyList(),
    val marks: List<PlanMark> = emptyList(),
    val routes: List<PlanRunRoute> = emptyList(),
    val paths: List<PlanPath> = emptyList(),
    val sheetRevisions: Map<Int, SheetRevision> = emptyMap(),
    val overlayAlignments: List<PlanOverlayAlignment> = emptyList(),
    val scaleLocked: Boolean = false,
    val customSymbols: List<PlanCustomSymbol> = emptyList(),
) {
    fun encode(): String = ProjectCodec.json.encodeToString(serializer(), this)

    companion object {
        const val VERSION = 1

        fun from(drawing: PlanDrawing): PlanDrawingPdfState = PlanDrawingPdfState(
            version = VERSION,
            calibration = drawing.calibration,
            zones = drawing.zones,
            measurements = drawing.measurements,
            marks = drawing.marks,
            routes = drawing.routes,
            paths = drawing.paths,
            sheetRevisions = drawing.sheetRevisions,
            overlayAlignments = drawing.overlayAlignments,
            scaleLocked = drawing.scaleLocked,
            customSymbols = drawing.customSymbols,
        )

        fun decode(json: String): PlanDrawingPdfState? =
            runCatching { ProjectCodec.json.decodeFromString(serializer(), json) }.getOrNull()
    }
}

fun PlanDrawing.applyPdfState(state: PlanDrawingPdfState): PlanDrawing = copy(
    calibration = state.calibration,
    zones = state.zones,
    measurements = state.measurements,
    marks = state.marks,
    routes = state.routes,
    paths = state.paths,
    sheetRevisions = state.sheetRevisions,
    overlayAlignments = state.overlayAlignments,
    scaleLocked = state.scaleLocked,
    customSymbols = state.customSymbols,
)
