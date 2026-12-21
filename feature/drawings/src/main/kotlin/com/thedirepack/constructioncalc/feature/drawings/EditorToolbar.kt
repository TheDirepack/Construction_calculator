package com.thedirepack.constructioncalc.feature.drawings

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.thedirepack.constructioncalc.core.plans.SnapTarget
import com.thedirepack.constructioncalc.feature.drawings.domain.CalibrationStatus
import com.thedirepack.constructioncalc.core.ui.R as CoreR

internal fun DrawingMode.iconRes(): Int = when (this) {
    DrawingMode.Navigate -> R.drawable.ic_plan_tool_pan
    DrawingMode.Measure -> R.drawable.ic_plan_tool_measure
    DrawingMode.Area -> R.drawable.ic_plan_tool_area
    DrawingMode.Route -> R.drawable.ic_plan_tool_route
    DrawingMode.Adjust -> R.drawable.ic_plan_tool_select
    DrawingMode.Reference -> R.drawable.ic_plan_tool_calibrate
    DrawingMode.Zone -> R.drawable.ic_plan_tool_zone
    DrawingMode.Pen -> R.drawable.ic_plan_tool_pen
    DrawingMode.Highlight -> R.drawable.ic_plan_tool_highlight
    DrawingMode.Eraser -> R.drawable.ic_plan_tool_eraser
    DrawingMode.Arrow -> R.drawable.ic_plan_tool_arrow
    DrawingMode.Line -> R.drawable.ic_plan_tool_line
    DrawingMode.Rectangle -> R.drawable.ic_plan_tool_rect
    DrawingMode.Text -> R.drawable.ic_plan_tool_text
    DrawingMode.Symbol -> R.drawable.ic_plan_tool_symbol
    DrawingMode.Callout -> R.drawable.ic_plan_tool_callout
    DrawingMode.Dimension -> R.drawable.ic_plan_tool_dimension
    DrawingMode.Cloud -> R.drawable.ic_plan_tool_cloud
    DrawingMode.CloudCallout -> R.drawable.ic_plan_tool_cloud_callout
    DrawingMode.Photo -> R.drawable.ic_plan_tool_photo
    DrawingMode.DetailLink -> R.drawable.ic_plan_tool_detail_link
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ToolTooltipIconButton(
    label: String,
    iconRes: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selected: Boolean = false,
    badgeDotColor: Long? = null,
    expandBadge: Boolean = false,
    tint: Color? = null,
    buttonSize: Dp = 48.dp,
) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        val defaultTint = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
        val effectiveTint = (tint ?: defaultTint).let { if (enabled) it else it.copy(alpha = 0.38f) }
        Surface(
            onClick = onClick,
            enabled = enabled,
            shape = RoundedCornerShape(12.dp),
            color = Color.Transparent,
            contentColor = effectiveTint,
            // The hit target is never smaller than 48dp, even where the drawn button stays compact.
            modifier = modifier
                .size(maxOf(buttonSize, MIN_TOUCH_TARGET))
                .semantics { this.selected = selected },
        ) {
            Box(
                Modifier
                    .size(buttonSize)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = label,
                    modifier = Modifier.size(22.dp),
                )
                if (badgeDotColor != null) {
                    Box(
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(7.dp)
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(Color((badgeDotColor and 0xFFFFFFL) or 0xFF000000L)),
                    )
                }
                if (expandBadge) {
                    Icon(
                        painterResource(R.drawable.ic_plan_expand),
                        contentDescription = null,
                        modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp).size(10.dp),
                    )
                }
            }
        }
    }
}

/** Every interactive control in the editor offers at least this touch target. */
internal val MIN_TOUCH_TARGET = 48.dp

/**
 * The 45°/90° ortho-lock toggle: spans, routes, lines, arrows, dimensions and measures snap to
 * the nearest 45° increment off their anchor point while it is on.
 */
@Composable
internal fun OrthoToggleChip(
    locked: Boolean,
    onLockedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    FilterChip(
        selected = locked,
        onClick = { onLockedChange(!locked) },
        modifier = modifier.semantics {
            contentDescription = if (locked) {
                "Ortho-lock on: 45 degree steps. Tap to turn off."
            } else {
                "Ortho-lock off. Tap to snap to 45 degree steps."
            }
        },
        leadingIcon = {
            Icon(
                painterResource(R.drawable.ic_plan_tool_line),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
        },
        label = { Text("Ortho", maxLines = 1) },
    )
}

/**
 * The compact landscape title bar: sheet title and page counter on the left, the collapsed status
 * popover and the editor actions on the right, in one row. It replaces the separate header and
 * status bar rows, which cost the canvas about 40dp of height on a short screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EditorCompactTopBar(
    sheetTitle: String,
    pageCounter: String,
    onSheets: () -> Unit,
    canUndo: Boolean,
    canRedo: Boolean,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onSettings: () -> Unit,
    onSearch: (() -> Unit)? = null,
    status: @Composable () -> Unit,
    overflow: @Composable () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surface, contentColor = MaterialTheme.colorScheme.onSurface) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = onSheets,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            modifier = Modifier.weight(1f),
        ) {
            Text(
                sheetTitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Text(" · $pageCounter", maxLines = 1)
            Icon(
                painterResource(R.drawable.ic_plan_expand),
                contentDescription = "Browse sheets",
                modifier = Modifier.size(18.dp),
            )
        }
        status()
        if (onSearch != null) {
            TooltipBox(
                positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
                tooltip = { PlainTooltip { Text("Find in sheet") } },
                state = rememberTooltipState(),
            ) {
                IconButton(onClick = onSearch) {
                    Icon(painterResource(R.drawable.ic_plan_search), "Find in sheet")
                }
            }
        }
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
            tooltip = { PlainTooltip { Text("Undo") } },
            state = rememberTooltipState(),
        ) {
            IconButton(onClick = onUndo, enabled = canUndo) {
                Icon(painterResource(R.drawable.ic_plan_undo), "Undo")
            }
        }
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
            tooltip = { PlainTooltip { Text("Redo") } },
            state = rememberTooltipState(),
        ) {
            IconButton(onClick = onRedo, enabled = canRedo) {
                Icon(painterResource(R.drawable.ic_plan_redo), "Redo")
            }
        }
        overflow()
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
            tooltip = { PlainTooltip { Text("Drawing settings") } },
            state = rememberTooltipState(),
        ) {
            IconButton(onClick = onSettings) {
                Icon(painterResource(R.drawable.ic_plan_settings), "Drawing settings")
            }
        }
    }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EditorHeader(
    sheetTitle: String,
    pageCounter: String,
    onSheets: () -> Unit,
    canUndo: Boolean,
    canRedo: Boolean,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onSettings: () -> Unit,
    onSearch: (() -> Unit)? = null,
    overflow: @Composable () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surface, contentColor = MaterialTheme.colorScheme.onSurface) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onSheets, modifier = Modifier.weight(1f)) {
            Text(
                sheetTitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Text(" · $pageCounter", maxLines = 1)
            Icon(painterResource(R.drawable.ic_plan_expand), "Browse sheets", Modifier.size(18.dp))
        }
        if (onSearch != null) {
            TooltipBox(
                positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
                tooltip = { PlainTooltip { Text("Find in sheet") } },
                state = rememberTooltipState(),
            ) {
                IconButton(onClick = onSearch) {
                    Icon(painterResource(R.drawable.ic_plan_search), "Find in sheet")
                }
            }
        }
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
            tooltip = { PlainTooltip { Text("Undo") } },
            state = rememberTooltipState(),
        ) {
            IconButton(onClick = onUndo, enabled = canUndo) {
                Icon(painterResource(R.drawable.ic_plan_undo), "Undo")
            }
        }
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
            tooltip = { PlainTooltip { Text("Redo") } },
            state = rememberTooltipState(),
        ) {
            IconButton(onClick = onRedo, enabled = canRedo) {
                Icon(painterResource(R.drawable.ic_plan_redo), "Redo")
            }
        }
        overflow()
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
            tooltip = { PlainTooltip { Text("Drawing settings") } },
            state = rememberTooltipState(),
        ) {
            IconButton(onClick = onSettings) {
                Icon(painterResource(R.drawable.ic_plan_settings), "Drawing settings")
            }
        }
    }
    }
}

@Composable
internal fun EditorStatusBar(
    mode: DrawingMode,
    revisionLabel: String,
    superseded: Boolean,
    onRevision: () -> Unit,
    scaleLabel: String,
    scaleStatus: CalibrationStatus,
    onScale: () -> Unit,
    scaleLocked: Boolean,
    editable: Boolean,
    onToggleScaleLock: () -> Unit,
    snapEnabled: Boolean,
    snapTarget: SnapTarget,
    snapMapStatus: LineMapLoadStatus = LineMapLoadStatus.READY,
    onRetrySnapMap: (() -> Unit)? = null,
    onSnapSelect: (enabled: Boolean, target: SnapTarget) -> Unit,
    stylusOnlyDraw: Boolean,
    stylusPressure: Boolean,
    stylusBarrelAction: StylusBarrelAction,
    twoFingerUndo: Boolean,
    onToggleStylusOnly: (Boolean) -> Unit,
    onToggleStylusPressure: (Boolean) -> Unit,
    onStylusBarrelAction: (StylusBarrelAction) -> Unit,
    onToggleTwoFingerUndo: (Boolean) -> Unit,
    returnLabel: String? = null,
    onReturn: (() -> Unit)? = null,
    /** Ortho-lock state; when null the active tool has no angle to lock, so no control is offered. */
    orthoLock: Boolean = false,
    onOrthoLockChange: ((Boolean) -> Unit)? = null,
    /**
     * Quick-access chips (the markups list) rendered at the start of the status row. Compact
     * landscape has no room for them: there the same actions live in the overflow menu, which the
     * compact top bar also carries.
     */
    quickAccess: (@Composable () -> Unit)? = null,
    /** Compact-height landscape: the chips collapse into one status popover beside the title. */
    compact: Boolean = false,
) {
    var snapMenu by remember { mutableStateOf(false) }
    var stylusMenu by remember { mutableStateOf(false) }
    var statusMenu by remember { mutableStateOf(false) }
    // Snap is only claimed when the tool in use actually snaps; otherwise say so plainly.
    val snapEffective = snapEnabled && mode.snaps
    val snapShort = when {
        !snapEffective -> "Off"
        snapTarget == SnapTarget.CENTER -> "Center"
        else -> "Edge"
    }
    // When snapping is on but this sheet has no line map, say so instead of silently not snapping.
    val snapUnavailable = snapEffective && snapMapStatus == LineMapLoadStatus.UNAVAILABLE
    val snapNote = when {
        snapUnavailable -> " · none"
        snapEffective && snapMapStatus == LineMapLoadStatus.LOADING -> " · …"
        else -> ""
    }
    if (compact) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 0.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (returnLabel != null && onReturn != null) {
                AssistChip(
                    onClick = onReturn,
                    leadingIcon = {
                        Icon(painterResource(R.drawable.ic_plan_prev), contentDescription = "Return", Modifier.size(16.dp))
                    },
                    label = { Text(returnLabel, maxLines = 1) },
                )
            }
            Box {
                FilterChip(
                    selected = statusMenu || snapUnavailable,
                    onClick = { statusMenu = true },
                    leadingIcon = {
                        Icon(
                            painterResource(R.drawable.ic_plan_layers),
                            contentDescription = null,
                            tint = if (snapUnavailable) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    label = { Text("Status", maxLines = 1) },
                    modifier = Modifier.semantics {
                        contentDescription = "Editor status: revision $revisionLabel, scale $scaleLabel, " +
                            "snap $snapShort$snapNote, ortho ${if (orthoLock) "on" else "off"}"
                    },
                )
                DropdownMenu(statusMenu, onDismissRequest = { statusMenu = false }) {
                    val close = { statusMenu = false }
                    MenuItem("Sheet revision · $revisionLabel", close, R.drawable.ic_plan_revision) { onRevision() }
                    MenuItem("Scale · $scaleLabel", close, R.drawable.ic_plan_tool_calibrate) { onScale() }
                    MenuItem(
                        label = if (scaleLocked) "Scale locked · tap to unlock" else "Scale unlocked · tap to lock",
                        close = close,
                        iconRes = if (scaleLocked) R.drawable.ic_plan_lock else R.drawable.ic_plan_lock_open,
                        enabled = editable,
                    ) { onToggleScaleLock() }
                    HorizontalDivider()
                    MenuItem("Snap · $snapShort$snapNote", close, R.drawable.ic_plan_snap, enabled = false) {}
                    MenuItem("Snap to line center", close) { onSnapSelect(true, SnapTarget.CENTER) }
                    MenuItem("Snap to nearest edge", close) { onSnapSelect(true, SnapTarget.EDGE) }
                    MenuItem(if (snapEffective) "Snap off" else "Snap is off", close) { onSnapSelect(false, snapTarget) }
                    if (snapUnavailable && onRetrySnapMap != null) {
                        MenuItem("Retry line detection", close) { onRetrySnapMap() }
                    }
                    if (onOrthoLockChange != null) {
                        HorizontalDivider()
                        MenuItem(
                            label = if (orthoLock) "Ortho-lock on (45° steps)" else "Ortho-lock off",
                            close = close,
                            iconRes = R.drawable.ic_plan_tool_line,
                            trailingRes = if (orthoLock) R.drawable.ic_plan_lock else null,
                        ) { onOrthoLockChange(!orthoLock) }
                    }
                    HorizontalDivider()
                    MenuItem(
                        label = if (stylusOnlyDraw) "Pencil mode (finger pans)" else "Stylus and touch input",
                        close = close,
                        iconRes = R.drawable.ic_plan_stylus,
                    ) { onToggleStylusOnly(!stylusOnlyDraw) }
                    DropdownMenuItem(
                        text = { Text("Pressure sensitivity") },
                        trailingIcon = { Checkbox(stylusPressure, onCheckedChange = null) },
                        onClick = { close(); onToggleStylusPressure(!stylusPressure) },
                    )
                    DropdownMenuItem(
                        text = { Text("Two-finger tap undo") },
                        trailingIcon = { Checkbox(twoFingerUndo, onCheckedChange = null) },
                        onClick = { close(); onToggleTwoFingerUndo(!twoFingerUndo) },
                    )
                    for (action in StylusBarrelAction.entries) {
                        DropdownMenuItem(
                            text = { Text(if (stylusBarrelAction == action) "• Barrel: ${action.label}" else "Barrel: ${action.label}") },
                            onClick = { close(); onStylusBarrelAction(action) },
                        )
                    }
                }
            }
        }
        return
    }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp, vertical = 0.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        quickAccess?.invoke()
        if (returnLabel != null && onReturn != null) {
            AssistChip(
                onClick = onReturn,
                leadingIcon = {
                    Icon(painterResource(R.drawable.ic_plan_prev), contentDescription = "Return", Modifier.size(16.dp))
                },
                label = { Text(returnLabel, maxLines = 1) },
            )
        }
        AssistChip(
            onClick = onRevision,
            leadingIcon = {
                Icon(
                    painterResource(R.drawable.ic_plan_revision),
                    contentDescription = "Sheet revision",
                    tint = if (superseded) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            },
            label = {
                Text(
                    revisionLabel,
                    maxLines = 1,
                    color = if (superseded) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
            },
        )
        AssistChip(
            onClick = onScale,
            leadingIcon = {
                val color = when (scaleStatus) {
                    CalibrationStatus.VERIFIED -> MaterialTheme.colorScheme.primary
                    CalibrationStatus.NEEDS_REVIEW -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Icon(
                    painterResource(R.drawable.ic_plan_tool_calibrate),
                    contentDescription = "Scale status",
                    tint = color,
                    modifier = Modifier.size(16.dp),
                )
            },
            label = {
                Text(
                    scaleLabel,
                    maxLines = 1,
                    color = when (scaleStatus) {
                        CalibrationStatus.VERIFIED -> MaterialTheme.colorScheme.primary
                        CalibrationStatus.NEEDS_REVIEW -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                )
            },
        )
        FilterChip(
            selected = scaleLocked,
            onClick = onToggleScaleLock,
            enabled = editable,
            leadingIcon = {
                Icon(
                    painterResource(if (scaleLocked) R.drawable.ic_plan_lock else R.drawable.ic_plan_lock_open),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            },
            label = { Text(if (scaleLocked) "Locked" else "Unlocked", maxLines = 1) },
            modifier = Modifier.semantics {
                contentDescription = if (scaleLocked) "Scale locked. Tap to unlock" else "Scale unlocked. Tap to lock"
            },
        )
        Box {
            FilterChip(
                selected = snapEffective,
                onClick = { snapMenu = true },
                leadingIcon = {
                    Icon(
                        painterResource(R.drawable.ic_plan_snap),
                        contentDescription = null,
                        tint = when {
                            snapUnavailable -> MaterialTheme.colorScheme.error
                            !snapEffective -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(16.dp),
                    )
                },
                label = {
                    Text(
                        if (snapEffective) snapShort + snapNote else "Snap (off)",
                        maxLines = 1,
                        // Muted when the active tool never snaps, so the chip never claims otherwise.
                        color = when {
                            snapUnavailable -> MaterialTheme.colorScheme.error
                            !snapEffective -> MaterialTheme.colorScheme.onSurfaceVariant
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                    )
                },
                modifier = Modifier.semantics {
                    contentDescription = when {
                        snapUnavailable -> "Snap mode: $snapShort. No lines found on this sheet yet."
                        !snapEffective -> "Snap off for this tool. Tap to turn it on."
                        else -> "Snap mode: $snapShort"
                    }
                },
            )
            DropdownMenu(snapMenu, onDismissRequest = { snapMenu = false }) {
                MenuItem("Snap to line center", { snapMenu = false }) { onSnapSelect(true, SnapTarget.CENTER) }
                MenuItem("Snap to nearest edge", { snapMenu = false }) { onSnapSelect(true, SnapTarget.EDGE) }
                MenuItem("Snap off", { snapMenu = false }) { onSnapSelect(false, snapTarget) }
                if (snapUnavailable && onRetrySnapMap != null) {
                    MenuItem("Retry line detection", { snapMenu = false }) { onRetrySnapMap() }
                }
            }
        }
        if (onOrthoLockChange != null) {
            OrthoToggleChip(locked = orthoLock, onLockedChange = onOrthoLockChange)
        }
        Box {
            val pencilLabel = if (stylusOnlyDraw) "Pencil" else "Stylus"
            FilterChip(
                selected = stylusOnlyDraw,
                onClick = { stylusMenu = true },
                leadingIcon = {
                    Icon(painterResource(R.drawable.ic_plan_stylus), contentDescription = null, Modifier.size(16.dp))
                },
                label = { Text(pencilLabel, maxLines = 1) },
                modifier = Modifier.semantics {
                    contentDescription = if (stylusOnlyDraw) "Pencil mode on (finger pans)" else "Stylus and touch input"
                },
            )
            DropdownMenu(stylusMenu, onDismissRequest = { stylusMenu = false }) {
                DropdownMenuItem(
                    text = { Text("Pencil mode (finger pans)") },
                    trailingIcon = { Checkbox(stylusOnlyDraw, onCheckedChange = null) },
                    onClick = {
                        stylusMenu = false
                        onToggleStylusOnly(!stylusOnlyDraw)
                    },
                )
                DropdownMenuItem(
                    text = { Text("Pressure sensitivity") },
                    trailingIcon = { Checkbox(stylusPressure, onCheckedChange = null) },
                    onClick = {
                        stylusMenu = false
                        onToggleStylusPressure(!stylusPressure)
                    },
                )
                DropdownMenuItem(
                    text = { Text("Two-finger tap undo") },
                    trailingIcon = { Checkbox(twoFingerUndo, onCheckedChange = null) },
                    onClick = {
                        stylusMenu = false
                        onToggleTwoFingerUndo(!twoFingerUndo)
                    },
                )
                HorizontalDivider()
                for (action in StylusBarrelAction.entries) {
                    DropdownMenuItem(
                        text = { Text(if (stylusBarrelAction == action) "• Barrel: ${action.label}" else "Barrel: ${action.label}") },
                        onClick = {
                            stylusMenu = false
                            onStylusBarrelAction(action)
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun EditorTools(
    mode: DrawingMode,
    vertical: Boolean,
    pinnedTools: List<DrawingMode>,
    collapsed: Boolean,
    onCollapsedChange: (Boolean) -> Unit,
    scaleLocked: Boolean = false,
    toolColors: Map<DrawingMode, Long> = emptyMap(),
    onMode: (DrawingMode) -> Unit,
    onCustomizeToolbar: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val effectivePinned = pinnedTools.ifEmpty { DrawingsSettings.DEFAULT_PINNED_TOOLS }
    val remainingTools = remember(effectivePinned) {
        DrawingMode.entries.filter { it !in effectivePinned }
    }
    val commonRemaining = remember(remainingTools) {
        remainingTools.filter { it != DrawingMode.Navigate && it != DrawingMode.Reference && it != DrawingMode.Zone }
    }
    val utilityRemaining = remember(remainingTools) {
        listOf(DrawingMode.Navigate, DrawingMode.Reference, DrawingMode.Zone).filter { it in remainingTools }
    }
    val overflowSelected = mode in remainingTools
    var showMore by remember { mutableStateOf(false) }

    if (collapsed) {
        Surface(
            onClick = { onCollapsedChange(false) },
            shape = RoundedCornerShape(24.dp),
            tonalElevation = 6.dp,
            shadowElevation = 6.dp,
            // Even collapsed, the rail stays a 48dp touch target.
            modifier = modifier.heightIn(min = MIN_TOUCH_TARGET)
                .semantics { contentDescription = "Expand toolbar (${mode.title})" },
        ) {
            if (vertical) {
                Column(
                    Modifier.padding(horizontal = 8.dp, vertical = 10.dp).widthIn(max = 56.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        painterResource(mode.iconRes()),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    // The active tool stays named even when the rail is collapsed.
                    Text(
                        mode.title,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Icon(
                        painterResource(R.drawable.ic_plan_prev),
                        contentDescription = "Expand toolbar",
                        modifier = Modifier.size(18.dp),
                    )
                }
            } else {
                Row(
                    Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painterResource(mode.iconRes()),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(mode.title, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                    Icon(
                        painterResource(R.drawable.ic_plan_collapse_up),
                        contentDescription = "Expand toolbar",
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        return
    }

    val buttonSize = if (vertical) 44.dp else 36.dp

    val pinnedButtons: @Composable () -> Unit = {
        for (tool in effectivePinned) {
            val locked = scaleLocked && (tool == DrawingMode.Reference || tool == DrawingMode.Zone)
            ToolTooltipIconButton(
                label = if (locked) "${tool.title} (locked)" else tool.title,
                iconRes = tool.iconRes(),
                selected = mode == tool,
                badgeDotColor = toolColors[tool],
                tint = if (locked) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f) else null,
                buttonSize = buttonSize,
                onClick = { onMode(tool) },
            )
        }
    }

    val moreButton: @Composable () -> Unit = {
        Box {
            val overflowTool = mode.takeIf { overflowSelected }
            ToolTooltipIconButton(
                label = overflowTool?.title ?: "More tools",
                iconRes = overflowTool?.iconRes() ?: R.drawable.ic_plan_more_markup,
                selected = overflowSelected,
                badgeDotColor = overflowTool?.let { toolColors[it] },
                expandBadge = true,
                buttonSize = buttonSize,
                onClick = { showMore = true },
            )
            DropdownMenu(showMore, onDismissRequest = { showMore = false }) {
                for (tool in commonRemaining) {
                    DropdownMenuItem(
                        text = { Text(if (mode == tool) "• ${tool.title}" else tool.title) },
                        leadingIcon = {
                            Icon(painterResource(tool.iconRes()), contentDescription = null, modifier = Modifier.size(20.dp))
                        },
                        onClick = {
                            showMore = false
                            onMode(tool)
                        },
                    )
                }
                if (commonRemaining.isNotEmpty() && utilityRemaining.isNotEmpty()) {
                    HorizontalDivider()
                }
                for (tool in utilityRemaining) {
                    val locked = scaleLocked && (tool == DrawingMode.Reference || tool == DrawingMode.Zone)
                    val titleText = if (tool == DrawingMode.Navigate) "${tool.title} only" else tool.title
                    DropdownMenuItem(
                        text = { Text(if (mode == tool) "• $titleText" else titleText) },
                        leadingIcon = {
                            Icon(painterResource(tool.iconRes()), contentDescription = null, modifier = Modifier.size(20.dp))
                        },
                        trailingIcon = if (locked) {
                            { Icon(painterResource(R.drawable.ic_plan_lock), contentDescription = "Scale locked", modifier = Modifier.size(16.dp)) }
                        } else null,
                        onClick = {
                            showMore = false
                            onMode(tool)
                        },
                    )
                }
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text("Customize toolbar…") },
                    leadingIcon = {
                        Icon(painterResource(R.drawable.ic_plan_settings), contentDescription = null, modifier = Modifier.size(20.dp))
                    },
                    onClick = {
                        showMore = false
                        onCustomizeToolbar()
                    },
                )
            }
        }
    }

    Surface(
        shape = RoundedCornerShape(28.dp),
        tonalElevation = 6.dp,
        shadowElevation = 6.dp,
        modifier = modifier,
    ) {
        if (vertical) {
            Column(
                Modifier.widthIn(max = 56.dp).padding(horizontal = 4.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    pinnedButtons()
                }
                moreButton()
                ToolTooltipIconButton(
                    label = "Collapse toolbar",
                    iconRes = R.drawable.ic_plan_next,
                    buttonSize = 36.dp,
                    onClick = { onCollapsedChange(true) },
                )
            }
        } else {
            Row(
                Modifier.padding(horizontal = 5.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(1.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.weight(1f, fill = false).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(1.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    pinnedButtons()
                }
                moreButton()
                ToolTooltipIconButton(
                    label = "Collapse toolbar",
                    iconRes = R.drawable.ic_plan_expand,
                    buttonSize = 34.dp,
                    onClick = { onCollapsedChange(true) },
                )
            }
        }
    }
}

@Composable
internal fun EditorOptions(
    editable: Boolean,
    busy: Boolean,
    showCalibration: Boolean,
    scale: CalibrationStatus,
    scaleLocked: Boolean = false,
    onScale: () -> Unit,
    onMode: (DrawingMode) -> Unit,
    onRotate: () -> Unit,
    onToggleCalibration: () -> Unit,
    highlightsVisible: Boolean,
    onToggleHighlights: () -> Unit,
    onTakeoff: () -> Unit,
    onPageItems: () -> Unit,
    /** Every markup in the project, filterable and sortable, with jumps and a CSV export. */
    markupCount: Int = 0,
    onMarkupsList: (() -> Unit)? = null,
    /** Markup layers: which kinds, statuses and tags stay on the canvas. */
    visibilityFilterActive: Boolean = false,
    onVisibilityFilter: (() -> Unit)? = null,
    onExportSheet: () -> Unit,
    onExportPdf: () -> Unit,
    onExportJson: () -> Unit,
    /** Import embedded ISO 32000 markups & scales from this drawing's PDF. Shown only when editable. */
    onImportMarkups: ( () -> Unit )? = null,
    onRecognize: (() -> Unit)? = null,
    pendingSymbols: Int = 0,
    onReview: (() -> Unit)? = null,
    onSearch: (() -> Unit)? = null,
    fullScreen: Boolean = false,
    onToggleFullScreen: (() -> Unit)? = null,
    multiSelectMode: Boolean = false,
    onToggleMultiSelect: (() -> Unit)? = null,
    onOrganizePages: (() -> Unit)? = null,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, enabled = !busy) {
            Icon(painterResource(CoreR.drawable.ic_more_vert), if (busy) "Saving…" else "More drawing options")
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            val close = { open = false }
            if (onSearch != null) {
                MenuItem("Find in sheet", close, R.drawable.ic_plan_search, action = onSearch)
            }
            if (onToggleFullScreen != null) {
                MenuItem(
                    label = if (fullScreen) "Exit full screen" else "Full screen",
                    close = close,
                    iconRes = if (fullScreen) R.drawable.ic_plan_fullscreen_exit else R.drawable.ic_plan_fullscreen,
                    action = onToggleFullScreen,
                )
            }
            if (onToggleMultiSelect != null) {
                DropdownMenuItem(
                    text = { Text("Multi-select") },
                    trailingIcon = { Checkbox(multiSelectMode, onCheckedChange = null) },
                    onClick = { close(); onToggleMultiSelect() },
                )
            }
            if (onSearch != null || onToggleFullScreen != null || onToggleMultiSelect != null) {
                HorizontalDivider()
            }
            MenuItem("Scale · ${scale.label}", close, R.drawable.ic_plan_tool_calibrate, action = onScale)
            if (editable) {
                // Offered with the lock badge, exactly like the pinned tools and the More menu:
                // tapping it lets switchMode explain why a locked scale blocks it, instead of the
                // menu item going dead with no explanation.
                MenuItem(
                    label = "Calibrate with known length",
                    close = close,
                    iconRes = R.drawable.ic_plan_tool_calibrate,
                    trailingRes = if (scaleLocked) R.drawable.ic_plan_lock else null,
                ) { onMode(DrawingMode.Reference) }
                MenuItem(
                    label = "Draw scale zone",
                    close = close,
                    iconRes = R.drawable.ic_plan_tool_zone,
                    trailingRes = if (scaleLocked) R.drawable.ic_plan_lock else null,
                ) { onMode(DrawingMode.Zone) }
            }
            DropdownMenuItem(
                text = { Text("Show calibration dimensions") },
                trailingIcon = { Checkbox(showCalibration, onCheckedChange = null) },
                onClick = { close(); onToggleCalibration() },
            )
            MenuItem(
                if (highlightsVisible) "Hide highlights" else "Show highlights",
                close,
                if (highlightsVisible) R.drawable.ic_plan_visibility_off else R.drawable.ic_plan_visibility,
                action = onToggleHighlights,
            )
            MenuItem("Rotate view", close, R.drawable.ic_plan_rotate, action = onRotate)
            if (onOrganizePages != null) {
                MenuItem("Organize pages…", close, R.drawable.ic_plan_layers, action = onOrganizePages)
            }
            if (onRecognize != null) MenuItem("Recognize symbols…", close, R.drawable.ic_plan_tool_symbol, action = onRecognize)
            if (onReview != null && pendingSymbols > 0) {
                MenuItem("Review recognized symbols ($pendingSymbols)", close, R.drawable.ic_plan_tool_symbol, action = onReview)
            }
            MenuItem("Takeoff totals", close, R.drawable.ic_plan_takeoff, action = onTakeoff)
            MenuItem("Page measurements and markups", close, R.drawable.ic_plan_layers, action = onPageItems)
            if (onMarkupsList != null) {
                MenuItem("Markups list ($markupCount)", close, R.drawable.ic_plan_layers, action = onMarkupsList)
            }
            if (onVisibilityFilter != null) {
                MenuItem(
                    if (visibilityFilterActive) "Layers / visibility · hiding" else "Layers / visibility",
                    close,
                    if (visibilityFilterActive) R.drawable.ic_plan_visibility_off else R.drawable.ic_plan_visibility,
                    action = onVisibilityFilter,
                )
            }
            if (onImportMarkups != null) {
                MenuItem("Import PDF markups…", close, CoreR.drawable.ic_file_open, action = onImportMarkups)
            }
            HorizontalDivider()
            MenuItem("Export or share this sheet…", close, CoreR.drawable.ic_share, action = onExportSheet)
            MenuItem("Export PDF", close, R.drawable.ic_plan_export, action = onExportPdf)
            MenuItem("Export drawing JSON", close, R.drawable.ic_plan_export, action = onExportJson)
        }
    }
}

@Composable
private fun MenuItem(
    label: String,
    close: () -> Unit,
    iconRes: Int? = null,
    enabled: Boolean = true,
    trailingRes: Int? = null,
    action: () -> Unit,
) {
    DropdownMenuItem(
        text = { Text(label) },
        enabled = enabled,
        leadingIcon = iconRes?.let { res ->
            { Icon(painterResource(res), contentDescription = null, modifier = Modifier.size(20.dp)) }
        },
        trailingIcon = trailingRes?.let { res ->
            { Icon(painterResource(res), contentDescription = null, modifier = Modifier.size(16.dp)) }
        },
        onClick = {
            close()
            action()
        },
    )
}
