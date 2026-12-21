package com.thedirepack.constructioncalc.feature.conduitbending

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.thedirepack.constructioncalc.core.electrical.ConduitTable
import com.thedirepack.constructioncalc.feature.conduitbending.domain.Pipe3DPath
import com.thedirepack.constructioncalc.feature.conduitbending.domain.StickPlan
import com.thedirepack.constructioncalc.feature.conduitbending.domain.Vec3
import com.thedirepack.constructioncalc.feature.conduitbending.domain.fmt
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

internal enum class PreviewViewPreset(val label: String, val yawDeg: Float, val pitchDeg: Float) {
    ISO("Iso", -35f, 24f),
    TOP("Top", 0f, 89.9f),
    SIDE("Side", 0f, 0f),
}

private data class ProjectedVec3(val sx: Double, val sy: Double, val depth: Double)

private data class PipeSegment3D(
    val a: Offset,
    val b: Offset,
    val depth: Double,
    val remaining: Boolean,
)

internal fun pipe3DDescription(plan: StickPlan): String {
    if (!plan.hasResults) {
        return "3D preview of an unbent ${plan.stickLengthDouble.fmt()} inch conduit stick. Enter bend measurements to preview the bent pipe."
    }
    return "3D preview of ${plan.bendResults.count { it.hasResults }} bend group(s), " +
        "total ${plan.totalDegrees.fmt()} degrees, bend radius ${plan.centerlineRadiusIn.fmt()} inches, " +
        "cut length ${plan.cutLengthDouble.fmt()} inches."
}

private fun approximateOuterDiameterIn(plan: StickPlan): Double {
    val id = ConduitTable.find(plan.conduit, plan.conduitSize)?.internalDiameterIn
    return if (id != null) id + 0.14 else (plan.conduitSize.inches + 0.22).coerceAtLeast(0.65)
}

/**
 * Interactive 3D CAD conduit preview showing true circular bend radii, scaled conduit diameter,
 * floor grid, dimension lines (run, rise, bend radius, mark spacing), and a Full-Screen viewer.
 */
@Composable
fun Pipe3DPreview(
    path: Pipe3DPath,
    plan: StickPlan,
    modifier: Modifier = Modifier,
    canvasHeight: Dp = 160.dp,
) {
    var yawDeg by rememberSaveable { mutableFloatStateOf(PreviewViewPreset.ISO.yawDeg) }
    var pitchDeg by rememberSaveable { mutableFloatStateOf(PreviewViewPreset.ISO.pitchDeg) }
    var fullScreen by rememberSaveable { mutableStateOf(false) }

    val primaryColor = MaterialTheme.colorScheme.primary
    val onSurface = MaterialTheme.colorScheme.onSurface
    val surfaceColor = MaterialTheme.colorScheme.surface
    val variantBg = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.50f)
    val softInk = MaterialTheme.colorScheme.onSurfaceVariant
    val markColor = MaterialTheme.colorScheme.tertiary
    val dimColor = MaterialTheme.colorScheme.secondary
    val errorColor = MaterialTheme.colorScheme.error
    val measurer = rememberTextMeasurer()

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = variantBg,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(canvasHeight),
        ) {
            Canvas(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            yawDeg += dragAmount.x * 0.45f
                            pitchDeg = (pitchDeg + dragAmount.y * 0.45f).coerceIn(-89.5f, 89.5f)
                        }
                    }
                    .semantics { contentDescription = pipe3DDescription(plan) },
            ) {
                drawConduitCad3D(
                    path = path,
                    plan = plan,
                    yawDeg = yawDeg,
                    pitchDeg = pitchDeg,
                    zoom = 1f,
                    focusBends = plan.hasResults,
                    showDims = true,
                    fullDetail = false,
                    primaryColor = primaryColor,
                    onSurface = onSurface,
                    surfaceColor = surfaceColor,
                    softInk = softInk,
                    markColor = markColor,
                    dimColor = dimColor,
                    errorColor = errorColor,
                    measurer = measurer,
                )
            }

            // Top-left Full Screen button
            FilterChip(
                selected = false,
                onClick = { fullScreen = true },
                label = {
                    Text(
                        "⤢ Full",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.90f),
                ),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .height(26.dp),
            )

            Text(
                if (!plan.hasResults) {
                    "Enter bend below"
                } else {
                    "R ${plan.centerlineRadiusIn.fmt()}\" · Drag"
                },
                style = MaterialTheme.typography.labelSmall,
                color = softInk.copy(alpha = 0.85f),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )

            // Iso / Top / Side preset chips
            Row(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                PreviewViewPreset.entries.forEach { preset ->
                    val normYaw = ((yawDeg - preset.yawDeg + 540f) % 360f) - 180f
                    val selected = abs(normYaw) < 2f && abs(pitchDeg - preset.pitchDeg) < 2f
                    FilterChip(
                        selected = selected,
                        onClick = {
                            yawDeg = preset.yawDeg
                            pitchDeg = preset.pitchDeg
                        },
                        label = {
                            Text(
                                preset.label,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                        ),
                        modifier = Modifier.height(26.dp),
                    )
                }
            }
        }
    }

    if (fullScreen) {
        Pipe3DFullScreenDialog(
            path = path,
            plan = plan,
            yawDeg = yawDeg,
            pitchDeg = pitchDeg,
            onOrbitDelta = { dYaw, dPitch ->
                yawDeg += dYaw
                pitchDeg = (pitchDeg + dPitch).coerceIn(-89.5f, 89.5f)
            },
            onSetView = { newYaw, newPitch ->
                yawDeg = newYaw
                pitchDeg = newPitch
            },
            onDismiss = { fullScreen = false },
        )
    }
}

@Composable
private fun Pipe3DFullScreenDialog(
    path: Pipe3DPath,
    plan: StickPlan,
    yawDeg: Float,
    pitchDeg: Float,
    onOrbitDelta: (Float, Float) -> Unit,
    onSetView: (Float, Float) -> Unit,
    onDismiss: () -> Unit,
) {
    var zoom by rememberSaveable { mutableFloatStateOf(1f) }
    var focusBends by rememberSaveable { mutableStateOf(true) }
    var showDims by rememberSaveable { mutableStateOf(true) }
    val currentOrbitDelta by rememberUpdatedState(onOrbitDelta)

    val primaryColor = MaterialTheme.colorScheme.primary
    val onSurface = MaterialTheme.colorScheme.onSurface
    val surfaceColor = MaterialTheme.colorScheme.surface
    val softInk = MaterialTheme.colorScheme.onSurfaceVariant
    val markColor = MaterialTheme.colorScheme.tertiary
    val dimColor = MaterialTheme.colorScheme.secondary
    val errorColor = MaterialTheme.colorScheme.error
    val measurer = rememberTextMeasurer()

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(Modifier.fillMaxSize()) {
                // Header
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "${plan.conduitSize.label}\" ${plan.conduit.code} · 3D Dimensions",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val subtitle = if (plan.hasResults) {
                            "${path.bends.size} bend(s) · ${plan.totalDegrees.fmt()}° · R ${plan.centerlineRadiusIn.fmt()}\" · Cut ${plan.cutLengthDouble.fmt()}\""
                        } else {
                            "Unbent ${plan.stickLengthDouble.fmt()}\" stick · Drag to orbit, pinch to zoom"
                        }
                        Text(
                            subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = softInk,
                        )
                    }
                    FilledTonalButton(onClick = onDismiss) {
                        Text("Close")
                    }
                }

                // Interactive full-screen 3D viewport
                Box(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.40f)),
                ) {
                    Canvas(
                        Modifier
                            .fillMaxSize()
                            .pointerInput(Unit) {
                                detectTransformGestures { _, pan, gestureZoom, _ ->
                                    if (gestureZoom != 1f) {
                                        zoom = (zoom * gestureZoom).coerceIn(0.6f, 3.5f)
                                    }
                                    if (pan != Offset.Zero) {
                                        currentOrbitDelta(pan.x * 0.42f, pan.y * 0.42f)
                                    }
                                }
                            }
                            .semantics { contentDescription = pipe3DDescription(plan) },
                    ) {
                        drawConduitCad3D(
                            path = path,
                            plan = plan,
                            yawDeg = yawDeg,
                            pitchDeg = pitchDeg,
                            zoom = zoom,
                            focusBends = focusBends && plan.hasResults,
                            showDims = showDims,
                            fullDetail = true,
                            primaryColor = primaryColor,
                            onSurface = onSurface,
                            surfaceColor = surfaceColor,
                            softInk = softInk,
                            markColor = markColor,
                            dimColor = dimColor,
                            errorColor = errorColor,
                            measurer = measurer,
                        )
                    }

                    Text(
                        "Drag to orbit · Pinch to zoom (${String.format("%.1f", zoom)}×)",
                        style = MaterialTheme.typography.labelSmall,
                        color = softInk,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(12.dp),
                    )

                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .horizontalScroll(rememberScrollState())
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilterChip(
                            selected = showDims,
                            onClick = { showDims = !showDims },
                            label = { Text("Dims") },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                            ),
                        )
                        if (plan.hasResults && path.remainingPoints.size > 1) {
                            FilterChip(
                                selected = !focusBends,
                                onClick = { focusBends = !focusBends },
                                label = { Text(if (focusBends) "Full stick" else "Bends") },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                                ),
                            )
                        }
                        PreviewViewPreset.entries.forEach { preset ->
                            val normYaw = ((yawDeg - preset.yawDeg + 540f) % 360f) - 180f
                            val selected = abs(normYaw) < 2f && abs(pitchDeg - preset.pitchDeg) < 2f
                            FilterChip(
                                selected = selected,
                                onClick = { onSetView(preset.yawDeg, preset.pitchDeg) },
                                label = { Text(preset.label) },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                                ),
                            )
                        }
                        if (abs(zoom - 1f) > 0.05f) {
                            TextButton(onClick = { zoom = 1f }) { Text("1.0×") }
                        }
                    }
                }

                // Bottom bend marks & radius legend
                if (path.bends.isNotEmpty()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        path.bends.forEachIndexed { idx, bend ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surface,
                                tonalElevation = 1.dp,
                            ) {
                                Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                                    Text(
                                        "${bend.markLabel.ifBlank { "Bend ${idx + 1}" }} · ${bend.angleDeg.fmt()}°",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = markColor,
                                    )
                                    Text(
                                        "Mark ${bend.positionOnStickIn.fmt()}\" · R ${bend.radiusIn.fmt()}\"",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = softInk,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun DrawScope.drawConduitCad3D(
    path: Pipe3DPath,
    plan: StickPlan,
    yawDeg: Float,
    pitchDeg: Float,
    zoom: Float,
    focusBends: Boolean,
    showDims: Boolean,
    fullDetail: Boolean,
    primaryColor: Color,
    onSurface: Color,
    surfaceColor: Color,
    softInk: Color,
    markColor: Color,
    dimColor: Color,
    errorColor: Color,
    measurer: TextMeasurer,
) {
    val yaw = Math.toRadians(yawDeg.toDouble())
    val pitch = Math.toRadians(pitchDeg.toDouble())
    val cosY = cos(yaw)
    val sinY = sin(yaw)
    val cosP = cos(pitch)
    val sinP = sin(pitch)

    val framedPoints = if (focusBends && path.points.size >= 2) {
        path.points
    } else {
        path.points + path.remainingPoints
    }
    val fMinX = framedPoints.minOfOrNull { it.x } ?: path.minBounds.x
    val fMaxX = framedPoints.maxOfOrNull { it.x } ?: path.maxBounds.x
    val fMinY = framedPoints.minOfOrNull { it.y } ?: path.minBounds.y
    val fMaxY = framedPoints.maxOfOrNull { it.y } ?: path.maxBounds.y
    val fMinZ = framedPoints.minOfOrNull { it.z } ?: path.minBounds.z
    val fMaxZ = framedPoints.maxOfOrNull { it.z } ?: path.maxBounds.z

    val center = Vec3((fMinX + fMaxX) * 0.5, (fMinY + fMaxY) * 0.5, (fMinZ + fMaxZ) * 0.5)
    val floorZ = fMinZ - 1.5

    fun projectRaw(p: Vec3): ProjectedVec3 {
        val q = p - center
        val x1 = q.x * cosY - q.y * sinY
        val y1 = q.x * sinY + q.y * cosY
        val z1 = q.z
        val sx = x1
        val sy = -(y1 * sinP + z1 * cosP)
        val depth = y1 * cosP - z1 * sinP
        return ProjectedVec3(sx, sy, depth)
    }

    val allPoints = buildList {
        addAll(framedPoints)
        if (showDims) {
            if (fullDetail) path.bends.forEach { add(it.arcCenter) }
            // Keep right-side vertical rise dimension (fMaxX + 2.5) and front run dimension (fMinY - 2.5) inside viewport
            add(Vec3(fMaxX + 3.0, fMaxY, fMaxZ))
            add(Vec3(fMinX, fMinY - 2.8, floorZ))
        }
        add(Vec3(fMinX, fMinY, floorZ))
        add(Vec3(fMaxX, fMaxY, floorZ))
        if (!focusBends) {
            add(Vec3.ZERO)
            add(Vec3(max(12.0, fMaxX), 0.0, 0.0))
        }
    }
    // Rotation-invariant 3D bounding sphere so orbiting never pumps zoom or jumps sideways
    val boundingRadius = allPoints.maxOfOrNull { (it - center).length() }?.coerceAtLeast(6.0) ?: 12.0

    val padH = if (fullDetail) 44.dp.toPx() else 28.dp.toPx()
    val padTop = if (fullDetail) 44.dp.toPx() else 24.dp.toPx()
    val padBottom = if (fullDetail) 68.dp.toPx() else 34.dp.toPx()
    val availW = (size.width - padH * 2f).coerceAtLeast(24f)
    val availH = (size.height - padTop - padBottom).coerceAtLeast(24f)

    val fitSpan = min(availW, availH)
    val scale = ((fitSpan / (2.0 * boundingRadius)) * zoom).toFloat()
    val centerX = size.width * 0.5f
    val centerY = padTop + availH * 0.5f

    fun toOffset(p: Vec3): Pair<Offset, Double> {
        val pr = projectRaw(p)
        return Offset(
            centerX + (pr.sx * scale).toFloat(),
            centerY + (pr.sy * scale).toFloat(),
        ) to pr.depth
    }

    // Helper: draw a crisp CAD dimension line with extension ticks and centered text
    val dimStyle = TextStyle(
        fontSize = if (fullDetail) 11.sp else 9.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = dimColor,
    )
    fun drawDimLine(pA: Vec3, pB: Vec3, label: String, color: Color = dimColor, tickPx: Float = 5.dp.toPx()) {
        val (a, _) = toOffset(pA)
        val (b, _) = toOffset(pB)
        val dx = b.x - a.x
        val dy = b.y - a.y
        val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (len < 16f) return
        val nx = -dy / len
        val ny = dx / len
        val stroke = 1.25.dp.toPx()
        drawLine(color.copy(alpha = 0.85f), a, b, strokeWidth = stroke)
        drawLine(color.copy(alpha = 0.85f), Offset(a.x - nx * tickPx, a.y - ny * tickPx), Offset(a.x + nx * tickPx, a.y + ny * tickPx), strokeWidth = stroke)
        drawLine(color.copy(alpha = 0.85f), Offset(b.x - nx * tickPx, b.y - ny * tickPx), Offset(b.x + nx * tickPx, b.y + ny * tickPx), strokeWidth = stroke)

        val layout = measurer.measure(label, dimStyle.copy(color = color))
        val mid = Offset((a.x + b.x) * 0.5f, (a.y + b.y) * 0.5f)
        val tx = (mid.x - layout.size.width / 2f).coerceIn(4f, size.width - layout.size.width - 4f)
        val ty = (mid.y - layout.size.height - 3.dp.toPx()).coerceIn(4f, size.height - layout.size.height - 4f)
        drawText(layout, topLeft = Offset(tx, ty))
    }

    // 1. Floor reference grid (6" or 12" squares)
    val gridStep = if (focusBends && (fMaxX - fMinX) < 36.0) 6.0 else 12.0
    val gx0 = floor((fMinX - gridStep) / gridStep) * gridStep
    val gx1 = ceil((max(fMinX + gridStep * 2, fMaxX) + gridStep) / gridStep) * gridStep
    val gy0 = floor((fMinY - gridStep) / gridStep) * gridStep
    val gy1 = ceil((fMaxY + gridStep) / gridStep) * gridStep
    val gridColor = softInk.copy(alpha = 0.13f)
    val gridStroke = 1.dp.toPx()

    var xLine = gx0
    var guard = 0
    while (xLine <= gx1 + 0.01 && guard++ < 40) {
        val (p0, _) = toOffset(Vec3(xLine, gy0, floorZ))
        val (p1, _) = toOffset(Vec3(xLine, gy1, floorZ))
        drawLine(gridColor, p0, p1, strokeWidth = gridStroke)
        xLine += gridStep
    }
    var yLine = gy0
    guard = 0
    while (yLine <= gy1 + 0.01 && guard++ < 40) {
        val (p0, _) = toOffset(Vec3(gx0, yLine, floorZ))
        val (p1, _) = toOffset(Vec3(gx1, yLine, floorZ))
        drawLine(gridColor, p0, p1, strokeWidth = gridStroke)
        yLine += gridStep
    }

    // 2. True-to-scale conduit outer diameter
    val odIn = approximateOuterDiameterIn(plan)
    val tubeWidth = (odIn * scale).toFloat().coerceIn(
        if (fullDetail) 6.dp.toPx() else 5.dp.toPx(),
        if (fullDetail) 26.dp.toPx() else 14.dp.toPx(),
    )

    // Subtle floor shadow for 3D elevation depth
    val shadowColor = Color.Black.copy(alpha = 0.12f)
    for (i in 0 until path.points.size - 1) {
        val a = path.points[i]
        val b = path.points[i + 1]
        val (sa, _) = toOffset(Vec3(a.x, a.y, floorZ))
        val (sb, _) = toOffset(Vec3(b.x, b.y, floorZ))
        drawLine(shadowColor, sa, sb, strokeWidth = tubeWidth * 0.85f, cap = StrokeCap.Round)
    }

    // 3. Collect conduit segments and painter-sort back-to-front
    val segments = mutableListOf<PipeSegment3D>()
    for (i in 0 until path.points.size - 1) {
        val (aOff, aDep) = toOffset(path.points[i])
        val (bOff, bDep) = toOffset(path.points[i + 1])
        segments += PipeSegment3D(aOff, bOff, (aDep + bDep) * 0.5, remaining = false)
    }
    for (i in 0 until path.remainingPoints.size - 1) {
        val (aOff, aDep) = toOffset(path.remainingPoints[i])
        val (bOff, bDep) = toOffset(path.remainingPoints[i + 1])
        segments += PipeSegment3D(aOff, bOff, (aDep + bDep) * 0.5, remaining = true)
    }
    segments.sortBy { it.depth }

    // Clean technical CAD conduit shading (crisp contour + smooth cylindrical core + centerline)
    val edgeColor = if (plan.overflowsStick) errorColor else onSurface.copy(alpha = 0.78f)
    val coreColor = if (plan.overflowsStick) errorColor.copy(alpha = 0.72f) else primaryColor.copy(alpha = 0.86f)
    val highlightColor = surfaceColor.copy(alpha = 0.35f)
    val dashEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))

    // Three-pass seamless tubing (contours -> core -> highlight) so bend arcs have zero joint rings
    for (seg in segments) {
        if (seg.remaining) {
            drawLine(
                color = softInk.copy(alpha = 0.40f),
                start = seg.a,
                end = seg.b,
                strokeWidth = tubeWidth * 0.72f,
                cap = StrokeCap.Round,
                pathEffect = dashEffect,
            )
        } else if (plan.hasResults) {
            drawLine(edgeColor, seg.a, seg.b, strokeWidth = tubeWidth + 2.dp.toPx(), cap = StrokeCap.Round)
        } else {
            drawLine(edgeColor.copy(alpha = 0.55f), seg.a, seg.b, strokeWidth = tubeWidth + 1.5.dp.toPx(), cap = StrokeCap.Round)
        }
    }
    for (seg in segments) {
        if (!seg.remaining) {
            if (plan.hasResults) {
                drawLine(coreColor, seg.a, seg.b, strokeWidth = tubeWidth, cap = StrokeCap.Round)
            } else {
                drawLine(softInk.copy(alpha = 0.45f), seg.a, seg.b, strokeWidth = tubeWidth * 0.88f, cap = StrokeCap.Round)
            }
        }
    }
    if (plan.hasResults) {
        for (seg in segments) {
            if (!seg.remaining) {
                drawLine(highlightColor, seg.a, seg.b, strokeWidth = (tubeWidth * 0.24f).coerceAtLeast(1.4.dp.toPx()), cap = StrokeCap.Round)
            }
        }
    }

    val labelStyle = TextStyle(
        fontSize = if (fullDetail) 11.sp else 9.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = softInk,
    )

    // 4. Bend radius geometry (arc center + dashed radius lines + tangent points) & CAD Dimensions
    if (plan.hasResults && showDims) {
        val radiusDash = PathEffect.dashPathEffect(floatArrayOf(6f, 5f))
        val guideDash = PathEffect.dashPathEffect(floatArrayOf(3f, 5f))

        // Bend radius visualization (show for first bend in compact, all bends in full screen)
        val bendsForRadius = if (fullDetail) path.bends else path.bends.take(1)
        bendsForRadius.forEach { bend ->
            val (centerOff, _) = toOffset(bend.arcCenter)
            val (midOff, _) = toOffset(bend.centerPoint)
            val (startOff, _) = toOffset(bend.startPoint)
            val (endOff, _) = toOffset(bend.endPoint)

            // Tangent transition ticks at arc start/end
            drawCircle(surfaceColor, radius = 2.6.dp.toPx(), center = startOff)
            drawCircle(surfaceColor, radius = 2.6.dp.toPx(), center = endOff)

            if (fullDetail) {
                // Faint radial construction lines to arc start & end so the circular arc is unmistakable
                drawLine(markColor.copy(alpha = 0.24f), centerOff, startOff, strokeWidth = 1.dp.toPx(), pathEffect = guideDash)
                drawLine(markColor.copy(alpha = 0.24f), centerOff, endOff, strokeWidth = 1.dp.toPx(), pathEffect = guideDash)
            }

            // Radius line from true center of curvature to bend arc midpoint
            drawLine(markColor.copy(alpha = 0.78f), centerOff, midOff, strokeWidth = 1.3.dp.toPx(), pathEffect = radiusDash)
            // Center of curvature crosshair (+)
            val ch = 4.dp.toPx()
            drawLine(markColor, Offset(centerOff.x - ch, centerOff.y), Offset(centerOff.x + ch, centerOff.y), strokeWidth = 1.3.dp.toPx())
            drawLine(markColor, Offset(centerOff.x, centerOff.y - ch), Offset(centerOff.x, centerOff.y + ch), strokeWidth = 1.3.dp.toPx())

            // Radius dimension text
            val rLayout = measurer.measure("R ${bend.radiusIn.fmt()}\"", dimStyle.copy(color = markColor))
            val rMid = Offset((centerOff.x + midOff.x) * 0.5f, (centerOff.y + midOff.y) * 0.5f)
            drawText(
                rLayout,
                topLeft = Offset(
                    (rMid.x - rLayout.size.width / 2f).coerceIn(4f, size.width - rLayout.size.width - 4f),
                    (rMid.y - rLayout.size.height / 2f).coerceIn(4f, size.height - rLayout.size.height - 4f),
                ),
            )
        }

        // Consecutive bend mark-to-mark / center-to-center spacing (e.g. offset travel)
        if (fullDetail && path.bends.size >= 2) {
            for (i in 0 until path.bends.size - 1) {
                val b1 = path.bends[i]
                val b2 = path.bends[i + 1]
                val dist = (b2.centerPoint - b1.centerPoint).length()
                if (dist > 1.0) {
                    val lift = Vec3(0.0, 0.0, 2.2)
                    drawDimLine(b1.centerPoint + lift, b2.centerPoint + lift, "${dist.fmt()}\"", color = dimColor)
                }
            }
        }

        // Overall bounding dimensions of the bent section (Run ΔX, Rise ΔZ, Lateral ΔY)
        val dxSpan = fMaxX - fMinX
        val dySpan = fMaxY - fMinY
        val dzSpan = fMaxZ - fMinZ
        val extDash = PathEffect.dashPathEffect(floatArrayOf(4f, 4f))

        if (dxSpan > 0.5) {
            val dimY = fMinY - 2.2
            val p1 = Vec3(fMinX, dimY, floorZ)
            val p2 = Vec3(fMaxX, dimY, floorZ)
            drawDimLine(p1, p2, "Run ${dxSpan.fmt()}\"", color = dimColor)
        }
        if (dzSpan > 0.25) {
            val dimX = fMaxX + 2.0
            val pBot = Vec3(dimX, fMaxY, fMinZ)
            val pTop = Vec3(dimX, fMaxY, fMaxZ)
            // Extension lines from pipe min/max Z to vertical dimension line
            val (topPipe, _) = toOffset(Vec3(fMaxX, fMaxY, fMaxZ))
            val (topDim, _) = toOffset(pTop)
            drawLine(dimColor.copy(alpha = 0.4f), topPipe, topDim, strokeWidth = 1.dp.toPx(), pathEffect = extDash)
            drawDimLine(pBot, pTop, "↑ ${dzSpan.fmt()}\"", color = dimColor)
        }
        if (fullDetail && dySpan > 0.25) {
            val dimX = fMinX - 2.0
            drawDimLine(Vec3(dimX, fMinY, floorZ), Vec3(dimX, fMaxY, floorZ), "↔ ${dySpan.fmt()}\"", color = dimColor)
        }
    }

    // 5. Bend mark rings & angle/position callouts
    if (plan.hasResults) {
        path.bends.forEachIndexed { idx, bendArc ->
            val (pt, _) = toOffset(bendArc.centerPoint)
            val bandR = (tubeWidth * 0.45f).coerceIn(3.5.dp.toPx(), 7.dp.toPx())
            drawCircle(surfaceColor, radius = bandR + 1.4.dp.toPx(), center = pt)
            drawCircle(markColor, radius = bandR, center = pt)

            if (fullDetail || path.bends.size <= 3) {
                val tag = if (fullDetail) {
                    "${bendArc.markLabel.ifBlank { "B${idx + 1}" }} ${bendArc.angleDeg.fmt()}° @ ${bendArc.positionOnStickIn.fmt()}\""
                } else {
                    "${bendArc.angleDeg.fmt()}°"
                }
                val layout = measurer.measure(tag, labelStyle.copy(color = markColor))
                val tx = (pt.x - layout.size.width / 2f).coerceIn(6f, size.width - layout.size.width - 6f)
                val ty = if (idx % 2 == 0) {
                    (pt.y - bandR - layout.size.height - 6.dp.toPx()).coerceIn(4f, size.height - layout.size.height - 4f)
                } else {
                    (pt.y + bandR + 6.dp.toPx()).coerceIn(4f, size.height - layout.size.height - 4f)
                }
                drawText(layout, topLeft = Offset(tx, ty))
            }
        }
    }

    // 6. Conduit end caps (End A and End B)
    val startPoint = path.points.firstOrNull() ?: Vec3.ZERO
    val endPoint = if (focusBends) {
        path.points.lastOrNull() ?: startPoint
    } else {
        path.remainingPoints.lastOrNull() ?: path.points.lastOrNull() ?: startPoint
    }
    val (endAOff, _) = toOffset(startPoint)
    val (endBOff, _) = toOffset(endPoint)
    val capR = (tubeWidth * 0.46f).coerceIn(3.dp.toPx(), 7.dp.toPx())

    drawCircle(primaryColor, radius = capR + 1.2.dp.toPx(), center = endAOff)
    drawCircle(surfaceColor, radius = capR * 0.55f, center = endAOff)
    val aLayout = measurer.measure("A (0\")", labelStyle.copy(color = primaryColor))
    drawText(
        aLayout,
        topLeft = Offset(
            (endAOff.x - aLayout.size.width / 2f).coerceIn(4f, size.width - aLayout.size.width - 4f),
            (endAOff.y + capR + 4.dp.toPx()).coerceIn(2f, size.height - aLayout.size.height - 2f),
        ),
    )

    drawCircle(edgeColor, radius = capR + 1.dp.toPx(), center = endBOff)
    drawCircle(surfaceColor, radius = capR * 0.55f, center = endBOff)
    val bTag = if (focusBends && plan.hasResults) "Cut ${plan.cutLengthDouble.fmt()}\"" else "B"
    val bLayout = measurer.measure(bTag, labelStyle)
    drawText(
        bLayout,
        topLeft = Offset(
            (endBOff.x - bLayout.size.width / 2f).coerceIn(4f, size.width - bLayout.size.width - 4f),
            (endBOff.y - capR - bLayout.size.height - 6.dp.toPx()).coerceIn(2f, size.height - bLayout.size.height - 2f),
        ),
    )

    // 7. Compact 3D orientation triad in bottom-left
    val triadOrigin = Offset(22.dp.toPx(), size.height - 18.dp.toPx())
    val triadLen = if (fullDetail) 16.dp.toPx() else 12.dp.toPx()
    fun triadEnd(dir: Vec3): Offset {
        val x1 = dir.x * cosY - dir.y * sinY
        val y1 = dir.x * sinY + dir.y * cosY
        val z1 = dir.z
        return Offset(
            triadOrigin.x + (x1 * triadLen).toFloat(),
            triadOrigin.y - ((y1 * sinP + z1 * cosP) * triadLen).toFloat(),
        )
    }
    drawLine(primaryColor.copy(alpha = 0.75f), triadOrigin, triadEnd(Vec3.UNIT_X), strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)
    drawLine(markColor.copy(alpha = 0.75f), triadOrigin, triadEnd(Vec3.UNIT_Y), strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)
    drawLine(softInk.copy(alpha = 0.8f), triadOrigin, triadEnd(Vec3.UNIT_Z), strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)
}
