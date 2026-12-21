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
        "total ${plan.totalDegrees.fmt()} degrees, cut length ${plan.cutLengthDouble.fmt()} inches."
}

/**
 * Interactive 3D metallic conduit preview with floor reference grid, drop shadow, bend mark
 * bands, and a Full-Screen pinch-to-zoom viewer.
 */
@Composable
fun Pipe3DPreview(
    path: Pipe3DPath,
    plan: StickPlan,
    modifier: Modifier = Modifier,
    canvasHeight: Dp = 148.dp,
) {
    var yawDeg by rememberSaveable { mutableFloatStateOf(PreviewViewPreset.ISO.yawDeg) }
    var pitchDeg by rememberSaveable { mutableFloatStateOf(PreviewViewPreset.ISO.pitchDeg) }
    var fullScreen by rememberSaveable { mutableStateOf(false) }

    val primaryColor = MaterialTheme.colorScheme.primary
    val surfaceColor = MaterialTheme.colorScheme.surface
    val variantBg = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.55f)
    val softInk = MaterialTheme.colorScheme.onSurfaceVariant
    val markColor = MaterialTheme.colorScheme.tertiary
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
                            yawDeg = (yawDeg + dragAmount.x * 0.45f) % 360f
                            pitchDeg = (pitchDeg + dragAmount.y * 0.45f).coerceIn(-89.9f, 89.9f)
                        }
                    }
                    .semantics { contentDescription = pipe3DDescription(plan) },
            ) {
                drawRealisticConduit3D(
                    path = path,
                    plan = plan,
                    yawDeg = yawDeg,
                    pitchDeg = pitchDeg,
                    zoom = 1f,
                    focusBends = plan.hasResults,
                    showCallouts = false,
                    primaryColor = primaryColor,
                    surfaceColor = surfaceColor,
                    softInk = softInk,
                    markColor = markColor,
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
                if (!plan.hasResults) "Enter bend below" else "Drag to orbit",
                style = MaterialTheme.typography.labelSmall,
                color = softInk.copy(alpha = 0.8f),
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
                    val selected = abs(yawDeg - preset.yawDeg) < 2f && abs(pitchDeg - preset.pitchDeg) < 2f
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
            onOrbit = { newYaw, newPitch ->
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
    onOrbit: (Float, Float) -> Unit,
    onDismiss: () -> Unit,
) {
    var zoom by rememberSaveable { mutableFloatStateOf(1f) }
    var focusBends by rememberSaveable { mutableStateOf(true) }
    val primaryColor = MaterialTheme.colorScheme.primary
    val surfaceColor = MaterialTheme.colorScheme.surface
    val softInk = MaterialTheme.colorScheme.onSurfaceVariant
    val markColor = MaterialTheme.colorScheme.tertiary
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
                            "3D Conduit Preview",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val subtitle = if (plan.hasResults) {
                            "${path.bends.size} bend(s) · ${plan.totalDegrees.fmt()}° total · Cut ${plan.cutLengthDouble.fmt()}\""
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
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.45f)),
                ) {
                    Canvas(
                        Modifier
                            .fillMaxSize()
                            .pointerInput(Unit) {
                                detectTransformGestures { _, pan, gestureZoom, _ ->
                                    if (gestureZoom != 1f) {
                                        zoom = (zoom * gestureZoom).coerceIn(0.6f, 3.2f)
                                    }
                                    if (pan != Offset.Zero) {
                                        val nextYaw = (yawDeg + pan.x * 0.42f) % 360f
                                        val nextPitch = (pitchDeg + pan.y * 0.42f).coerceIn(-89.9f, 89.9f)
                                        onOrbit(nextYaw, nextPitch)
                                    }
                                }
                            }
                            .semantics { contentDescription = pipe3DDescription(plan) },
                    ) {
                        drawRealisticConduit3D(
                            path = path,
                            plan = plan,
                            yawDeg = yawDeg,
                            pitchDeg = pitchDeg,
                            zoom = zoom,
                            focusBends = focusBends && plan.hasResults,
                            showCallouts = true,
                            primaryColor = primaryColor,
                            surfaceColor = surfaceColor,
                            softInk = softInk,
                            markColor = markColor,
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
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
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
                            val selected = abs(yawDeg - preset.yawDeg) < 2f && abs(pitchDeg - preset.pitchDeg) < 2f
                            FilterChip(
                                selected = selected,
                                onClick = { onOrbit(preset.yawDeg, preset.pitchDeg) },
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

                // Bottom tape-measure bend marks legend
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
                                        "@ ${bend.positionOnStickIn.fmt()}\" · R ${bend.radiusIn.fmt()}\"",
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

private fun DrawScope.drawRealisticConduit3D(
    path: Pipe3DPath,
    plan: StickPlan,
    yawDeg: Float,
    pitchDeg: Float,
    zoom: Float,
    focusBends: Boolean,
    showCallouts: Boolean,
    primaryColor: Color,
    surfaceColor: Color,
    softInk: Color,
    markColor: Color,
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
    val floorZ = fMinZ - 2.0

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
        add(Vec3(fMinX, fMinY, floorZ))
        add(Vec3(fMaxX, fMaxY, floorZ))
        if (!focusBends) {
            add(Vec3.ZERO)
            add(Vec3(max(12.0, fMaxX), 0.0, 0.0))
        }
    }
    val rawProj = allPoints.map(::projectRaw)
    val minSX = rawProj.minOf { it.sx }
    val maxSX = rawProj.maxOf { it.sx }
    val minSY = rawProj.minOf { it.sy }
    val maxSY = rawProj.maxOf { it.sy }

    val padH = if (showCallouts) 44.dp.toPx() else 28.dp.toPx()
    val padTop = if (showCallouts) 42.dp.toPx() else 24.dp.toPx()
    val padBottom = if (showCallouts) 60.dp.toPx() else 34.dp.toPx()
    val availW = (size.width - padH * 2f).coerceAtLeast(24f)
    val availH = (size.height - padTop - padBottom).coerceAtLeast(24f)

    val spanX = max(8.0, maxSX - minSX)
    val spanY = max(8.0, maxSY - minSY)
    val scale = (min(availW / spanX, availH / spanY) * zoom).toFloat()
    val midSX = (minSX + maxSX) * 0.5
    val midSY = (minSY + maxSY) * 0.5
    val centerX = size.width * 0.5f
    val centerY = padTop + availH * 0.5f

    fun toOffset(p: Vec3): Pair<Offset, Double> {
        val pr = projectRaw(p)
        return Offset(
            centerX + ((pr.sx - midSX) * scale).toFloat(),
            centerY + ((pr.sy - midSY) * scale).toFloat(),
        ) to pr.depth
    }

    // 1. Floor reference grid (6" or 12" squares) for immediate 3D spatial grounding
    val gridStep = if (focusBends && (fMaxX - fMinX) < 36.0) 6.0 else 12.0
    val gx0 = floor((fMinX - gridStep) / gridStep) * gridStep
    val gx1 = ceil((max(fMinX + gridStep * 2, fMaxX) + gridStep) / gridStep) * gridStep
    val gy0 = floor((fMinY - gridStep) / gridStep) * gridStep
    val gy1 = ceil((fMaxY + gridStep) / gridStep) * gridStep
    val gridColor = softInk.copy(alpha = 0.14f)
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

    // 2. Soft drop shadow projected onto floorZ for true 3D elevation perception
    val tubeWidth = if (showCallouts) {
        (scale * 1.15f).coerceIn(7.dp.toPx(), 18.dp.toPx())
    } else {
        (scale * 0.95f).coerceIn(5.5.dp.toPx(), 11.dp.toPx())
    }
    val shadowColor = Color.Black.copy(alpha = 0.13f)
    for (i in 0 until path.points.size - 1) {
        val a = path.points[i]
        val b = path.points[i + 1]
        val (sa, _) = toOffset(Vec3(a.x, a.y, floorZ))
        val (sb, _) = toOffset(Vec3(b.x, b.y, floorZ))
        drawLine(shadowColor, sa, sb, strokeWidth = tubeWidth * 0.95f, cap = StrokeCap.Round)
    }

    // Subtle elevation drop-lines at bends & endpoints when lifted above floor
    val dropDash = PathEffect.dashPathEffect(floatArrayOf(5f, 5f))
    val dropColor = softInk.copy(alpha = 0.25f)
    val elevationPoints = buildList {
        path.points.firstOrNull()?.let(::add)
        path.points.lastOrNull()?.let(::add)
        path.bends.forEach { add(it.centerPoint) }
    }
    elevationPoints.forEach { pt ->
        if (pt.z - floorZ > 2.5) {
            val (topOff, _) = toOffset(pt)
            val (botOff, _) = toOffset(Vec3(pt.x, pt.y, floorZ))
            drawLine(dropColor, topOff, botOff, strokeWidth = 1.dp.toPx(), pathEffect = dropDash)
        }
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

    // Realistic galvanized EMT / metallic steel shading palette
    val rimColor = if (plan.overflowsStick) errorColor.copy(alpha = 0.95f) else Color(0xFF333D4B)
    val bodyColor = if (plan.overflowsStick) errorColor.copy(alpha = 0.85f) else Color(0xFF7D8B9B)
    val sheenColor = if (plan.overflowsStick) Color(0xFFFFB4AB) else Color(0xFFC2CDD9)
    val specularColor = Color.White.copy(alpha = 0.72f)
    val dashEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))

    for (seg in segments) {
        if (seg.remaining) {
            drawLine(
                color = softInk.copy(alpha = 0.45f),
                start = seg.a,
                end = seg.b,
                strokeWidth = tubeWidth * 0.72f,
                cap = StrokeCap.Round,
                pathEffect = dashEffect,
            )
        } else if (plan.hasResults) {
            // Compute perpendicular light-shift vector so specular highlight sits on top-left of cylinder
            val dx = seg.b.x - seg.a.x
            val dy = seg.b.y - seg.a.y
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
            // Normal pointing generally "up-left"
            var nx = -dy / len
            var ny = dx / len
            if (ny > 0f) {
                nx = -nx
                ny = -ny
            }
            val sheenShift = Offset(nx * tubeWidth * 0.14f, ny * tubeWidth * 0.14f)
            val specShift = Offset(nx * tubeWidth * 0.24f, ny * tubeWidth * 0.24f)

            drawLine(rimColor, seg.a, seg.b, strokeWidth = tubeWidth + 2.2.dp.toPx(), cap = StrokeCap.Round)
            drawLine(bodyColor, seg.a, seg.b, strokeWidth = tubeWidth, cap = StrokeCap.Round)
            drawLine(sheenColor, seg.a + sheenShift, seg.b + sheenShift, strokeWidth = tubeWidth * 0.48f, cap = StrokeCap.Round)
            drawLine(specularColor, seg.a + specShift, seg.b + specShift, strokeWidth = (tubeWidth * 0.17f).coerceAtLeast(1.4.dp.toPx()), cap = StrokeCap.Round)
        } else {
            drawLine(rimColor.copy(alpha = 0.7f), seg.a, seg.b, strokeWidth = tubeWidth + 1.5.dp.toPx(), cap = StrokeCap.Round)
            drawLine(bodyColor.copy(alpha = 0.75f), seg.a, seg.b, strokeWidth = tubeWidth * 0.9f, cap = StrokeCap.Round)
            drawLine(specularColor.copy(alpha = 0.45f), seg.a, seg.b, strokeWidth = 1.4.dp.toPx(), cap = StrokeCap.Round)
        }
    }

    val labelStyle = TextStyle(
        fontSize = if (showCallouts) 11.sp else 10.sp,
        fontWeight = FontWeight.SemiBold,
        color = softInk,
    )

    // 4. Tape-measure bend mark rings + callouts
    if (plan.hasResults) {
        path.bends.forEachIndexed { idx, bendArc ->
            val (pt, _) = toOffset(bendArc.centerPoint)
            val bandR = (tubeWidth * 0.56f).coerceIn(4.dp.toPx(), 9.dp.toPx())
            drawCircle(surfaceColor, radius = bandR + 1.4.dp.toPx(), center = pt)
            drawCircle(markColor, radius = bandR, center = pt)
            drawCircle(surfaceColor, radius = bandR * 0.36f, center = pt)

            if (showCallouts || path.bends.size <= 3) {
                val tag = if (showCallouts) {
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

    // 5. Metallic hollow conduit end caps (End A and End B)
    val startPoint = path.points.firstOrNull() ?: Vec3.ZERO
    val endPoint = path.remainingPoints.lastOrNull() ?: path.points.lastOrNull() ?: startPoint
    val (endAOff, _) = toOffset(startPoint)
    val (endBOff, _) = toOffset(endPoint)
    val capR = (tubeWidth * 0.52f).coerceIn(3.5.dp.toPx(), 8.dp.toPx())

    // End A (measurement zero)
    drawCircle(primaryColor, radius = capR + 1.5.dp.toPx(), center = endAOff)
    drawCircle(Color(0xFF1F2630), radius = capR * 0.62f, center = endAOff)
    val aLayout = measurer.measure("A (0\")", labelStyle.copy(color = primaryColor))
    drawText(
        aLayout,
        topLeft = Offset(
            (endAOff.x - aLayout.size.width / 2f).coerceIn(4f, size.width - aLayout.size.width - 4f),
            (endAOff.y + capR + 4.dp.toPx()).coerceIn(2f, size.height - aLayout.size.height - 2f),
        ),
    )

    // End B
    drawCircle(rimColor, radius = capR + 1.dp.toPx(), center = endBOff)
    drawCircle(Color(0xFF1F2630), radius = capR * 0.62f, center = endBOff)
    val bLayout = measurer.measure("B", labelStyle)
    drawText(
        bLayout,
        topLeft = Offset(
            (endBOff.x - bLayout.size.width / 2f).coerceIn(4f, size.width - bLayout.size.width - 4f),
            (endBOff.y + capR + 4.dp.toPx()).coerceIn(2f, size.height - bLayout.size.height - 2f),
        ),
    )

    // 6. Compact 3D orientation triad in bottom-left
    val triadOrigin = Offset(22.dp.toPx(), size.height - 18.dp.toPx())
    val triadLen = if (showCallouts) 16.dp.toPx() else 12.dp.toPx()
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
