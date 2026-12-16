package com.thedirepack.constructioncalc.core.model

import kotlinx.serialization.Serializable
import kotlin.math.atan2
import kotlin.math.hypot

@Serializable
data class SheetRevision(val sheetId: String, val revision: String, val issueOrder: Int) {
    init {
        require(sheetId.isNotBlank() && sheetId.length <= 80 && sheetId.none(Char::isISOControl))
        require(revision.isNotBlank() && revision.length <= 40 && revision.none(Char::isISOControl))
        require(issueOrder > 0)
    }
}

/** A snapshot of the source when a result leaves the editor. PDF bytes and page define its origin. */
@Serializable
data class PlanSheetSource(
    val drawingId: String,
    val sha256: String,
    val page: Int,
    val sheetId: String,
    val revision: String? = null,
) {
    val label: String get() = listOfNotNull(sheetId, revision?.let { "Rev $it" }).joinToString(" · ")
}

fun PlanDrawing.sheetSource(page: Int, fallbackSheetId: String = "Page ${page + 1}"): PlanSheetSource {
    val identity = sheetRevisions[page]
    return PlanSheetSource(id, sha256, page, identity?.sheetId ?: fallbackSheetId, identity?.revision)
}

data class IssuedSheet(val drawing: PlanDrawing, val page: Int, val identity: SheetRevision) {
    val source: PlanSheetSource get() = drawing.sheetSource(page)
}

enum class SheetRevisionStatus(val label: String) {
    LATEST("Latest"), SUPERSEDED("Superseded"), ISSUE_ORDER_TIED("Issue order tied"),
}

fun Project.issuedSheets(sheetId: String): List<IssuedSheet> = drawings.flatMap { drawing ->
    drawing.sheetRevisions.mapNotNull { (page, identity) ->
        if (identity.sheetId.trim().equals(sheetId.trim(), ignoreCase = true)) {
            IssuedSheet(drawing, page, identity)
        } else null
    }
}.sortedByDescending { it.identity.issueOrder }

fun Project.sheetRevisionStatus(drawing: PlanDrawing, page: Int): SheetRevisionStatus? {
    val identity = drawing.sheetRevisions[page] ?: return null
    val issued = issuedSheets(identity.sheetId)
    val latest = issued.firstOrNull()?.identity?.issueOrder ?: return null
    return when {
        identity.issueOrder < latest -> SheetRevisionStatus.SUPERSEDED
        issued.count { it.identity.issueOrder == latest } > 1 -> SheetRevisionStatus.ISSUE_ORDER_TIED
        else -> SheetRevisionStatus.LATEST
    }
}

/** Persisted alignment of an overlay revision sheet onto [basePage] of this drawing. */
@Serializable
data class PlanOverlayAlignment(
    val basePage: Int,
    val otherDrawingId: String,
    val otherPage: Int,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val scale: Float = 1f,
    val rotationDegrees: Float = 0f,
    val opacity: Float = 0.55f,
) {
    init {
        require(basePage >= 0)
        require(otherDrawingId.isNotBlank() && otherDrawingId.length <= 120 && otherDrawingId.none(Char::isISOControl))
        require(otherPage >= 0)
        require(offsetX.isFinite() && offsetY.isFinite())
        require(scale.isFinite() && scale > 0f)
        require(rotationDegrees.isFinite())
        require(opacity.isFinite() && opacity in 0f..1f)
    }
}

/** 2D similarity transform mapping overlay page coordinates into base page coordinates. */
data class OverlayTransform(
    val scale: Float,
    val rotationDegrees: Float,
    val offsetX: Float,
    val offsetY: Float,
)

/**
 * Solves a 2-point or 3-point (or larger) least-squares 2D similarity transform mapping
 * [overlayPoints] onto [basePoints]. Returns null for mismatched, undersized, coincident,
 * collinear (for 3+ points), or otherwise degenerate inputs.
 */
fun solveSimilarityAlignment(
    basePoints: List<PlanPoint>,
    overlayPoints: List<PlanPoint>,
): OverlayTransform? {
    val count = basePoints.size
    if (count != overlayPoints.size || count < 2) return null
    if (basePoints.any { !it.x.isFinite() || !it.y.isFinite() } ||
        overlayPoints.any { !it.x.isFinite() || !it.y.isFinite() }
    ) {
        return null
    }

    var meanBaseX = 0.0
    var meanBaseY = 0.0
    var meanOvlX = 0.0
    var meanOvlY = 0.0
    for (i in 0 until count) {
        meanBaseX += basePoints[i].x
        meanBaseY += basePoints[i].y
        meanOvlX += overlayPoints[i].x
        meanOvlY += overlayPoints[i].y
    }
    meanBaseX /= count
    meanBaseY /= count
    meanOvlX /= count
    meanOvlY /= count

    var sxxOvl = 0.0
    var syyOvl = 0.0
    var sxyOvl = 0.0
    var sxxBase = 0.0
    var syyBase = 0.0
    var sxyBase = 0.0
    var numA = 0.0
    var numB = 0.0

    for (i in 0 until count) {
        val dx = overlayPoints[i].x - meanOvlX
        val dy = overlayPoints[i].y - meanOvlY
        val dX = basePoints[i].x - meanBaseX
        val dY = basePoints[i].y - meanBaseY
        sxxOvl += dx * dx
        syyOvl += dy * dy
        sxyOvl += dx * dy
        sxxBase += dX * dX
        syyBase += dY * dY
        sxyBase += dX * dY
        numA += dx * dX + dy * dY
        numB += dx * dY - dy * dX
    }

    val denom = sxxOvl + syyOvl
    val baseSpread = sxxBase + syyBase
    if (!denom.isFinite() || denom <= 1e-9 || !baseSpread.isFinite() || baseSpread <= 1e-9) {
        return null
    }

    if (count >= 3) {
        val detOvl = sxxOvl * syyOvl - sxyOvl * sxyOvl
        val detBase = sxxBase * syyBase - sxyBase * sxyBase
        if (detOvl <= 1e-6 * denom * denom * 0.25 || detBase <= 1e-6 * baseSpread * baseSpread * 0.25) {
            return null
        }
    }

    val a = numA / denom
    val b = numB / denom
    val scale = hypot(a, b)
    if (!scale.isFinite() || scale <= 1e-6) return null

    val rotationDegrees = Math.toDegrees(atan2(b, a))
    val offsetX = meanBaseX - (a * meanOvlX - b * meanOvlY)
    val offsetY = meanBaseY - (b * meanOvlX + a * meanOvlY)

    val scaleF = scale.toFloat()
    val rotF = rotationDegrees.toFloat()
    val oxF = offsetX.toFloat()
    val oyF = offsetY.toFloat()
    if (!scaleF.isFinite() || scaleF <= 0f || !rotF.isFinite() || !oxF.isFinite() || !oyF.isFinite()) {
        return null
    }
    return OverlayTransform(
        scale = scaleF,
        rotationDegrees = rotF,
        offsetX = oxF,
        offsetY = oyF,
    )
}
