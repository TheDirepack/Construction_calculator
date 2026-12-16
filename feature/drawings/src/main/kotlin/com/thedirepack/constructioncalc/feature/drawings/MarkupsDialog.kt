package com.thedirepack.constructioncalc.feature.drawings

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import com.thedirepack.constructioncalc.core.ui.R as CoreR
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.thedirepack.constructioncalc.core.model.PlanMarkStatus
import com.thedirepack.constructioncalc.core.model.Project
import com.thedirepack.constructioncalc.feature.drawings.domain.MarkupListEntry
import com.thedirepack.constructioncalc.feature.drawings.domain.MarkupListFilter
import com.thedirepack.constructioncalc.feature.drawings.domain.MarkupListSort
import com.thedirepack.constructioncalc.feature.drawings.domain.exportMarkupsCsv
import com.thedirepack.constructioncalc.feature.drawings.domain.label
import com.thedirepack.constructioncalc.feature.drawings.domain.queryMarkups

/**
 * The project-wide markups list: every markup of every drawing, filterable and sortable, with a
 * one-tap status cycle, a jump that switches sheet and page and centers the mark, and a CSV export
 * of whatever is filtered.
 *
 * Pure querying lives in `domain/MarkupQuery.kt`; this only holds the filter state and renders.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MarkupsListDialog(
    project: Project,
    currentDrawingId: String,
    currentPage: Int,
    currentLabels: Map<Int, SheetLabel>,
    formatMeasure: (PlanMark) -> String?,
    editable: Boolean,
    onJump: (MarkupListEntry) -> Unit,
    onStatusChange: (drawingId: String, markId: String, PlanMarkStatus, now: Long) -> Unit,
    onStatusNoteChange: (drawingId: String, markId: String, PlanMarkStatus, note: String, now: Long) -> Unit = { _, _, _, _, _ -> },
    onSetFilteredStatus: (status: PlanMarkStatus, entries: List<MarkupListEntry>) -> Unit,
    onExportCsv: (String) -> Unit,
    onDismiss: () -> Unit,
    docked: Boolean = false,
) {
    var search by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableStateOf<PlanMarkKind?>(null) }
    var status by rememberSaveable { mutableStateOf<PlanMarkStatus?>(null) }
    var currentPageOnly by rememberSaveable { mutableStateOf(false) }
    var sort by rememberSaveable { mutableStateOf(MarkupListSort.PAGE_ASC) }
    var bulkStatusOpen by rememberSaveable { mutableStateOf(false) }
    var kindMenuOpen by remember { mutableStateOf(false) }
    var editingNoteEntry by remember { mutableStateOf<MarkupListEntry?>(null) }

    val filter = MarkupListFilter(search = search, kind = kind, status = status, currentPageOnly = currentPageOnly)
    val entries = remember(project.drawings, filter, sort, currentPage, currentDrawingId, formatMeasure) {
        queryMarkups(
            drawings = project.drawings,
            filter = filter,
            sort = sort,
            currentPage = currentPage,
            currentDrawingId = currentDrawingId,
            formatMeasure = formatMeasure,
        )
    }
    // The kinds actually present, so the kind filter never offers an empty choice.
    val kindsPresent = remember(project.drawings) {
        project.drawings.flatMap { it.marks }.map { it.kind }.distinct().sortedBy { it.ordinal }
    }
    val title = "Markups · ${entries.size} of ${project.drawings.sumOf { it.marks.size }}"

    val body: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit = {
        OutlinedTextField(
            value = search,
            onValueChange = { search = it.take(120) },
            singleLine = true,
            label = { Text("Search text, tag, sheet") },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChip(
                selected = currentPageOnly,
                onClick = { currentPageOnly = !currentPageOnly },
                label = { Text(if (currentPageOnly) "This page" else "All pages") },
            )
            // One chip per status: one tap filters the next step of a walk, and tapping the selected chip
            // clears back to every status.
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (option in PlanMarkStatus.entries) {
                    FilterChip(
                        selected = status == option,
                        onClick = { status = if (status == option) null else option },
                        label = { Text(option.label) },
                    )
                }
            }
            Box {
                FilterChip(
                    selected = kind != null,
                    onClick = { kindMenuOpen = true },
                    label = { Text(kind?.label() ?: "Kind") },
                )
                DropdownMenu(kindMenuOpen, onDismissRequest = { kindMenuOpen = false }) {
                    for (option in kindsPresent) {
                        DropdownMenuItem(
                            text = { Text(option.label()) },
                            onClick = { kind = option; kindMenuOpen = false },
                        )
                    }
                }
            }
            FilterChip(
                selected = sort == MarkupListSort.PAGE_ASC,
                onClick = { sort = nextSort(sort) },
                label = { Text("Sort · ${sortLabel(sort)}") },
            )
        }
        if (entries.isEmpty()) {
            Text(
                "No markups match this filter.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            items(entries, key = { "${it.drawingId}/${it.mark.id}" }) { entry ->
                MarkupListRow(
                    entry = entry,
                    pageBadge = pageBadge(entry.drawingId == currentDrawingId, entry.mark.page, currentLabels),
                    editable = editable,
                    compact = docked,
                    onStatusChange = { onStatusChange(entry.drawingId, entry.mark.id, it, System.currentTimeMillis()) },
                    onEditStatusNote = { editingNoteEntry = entry },
                    onJump = { onJump(entry) },
                )
                HorizontalDivider()
            }
        }
    }

    if (docked) {
        DockedInspectorPanel(
            title = title,
            onDismiss = onDismiss,
            footer = {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (editable && entries.isNotEmpty()) {
                        TextButton(onClick = { bulkStatusOpen = true }) { Text("Set filtered status…", maxLines = 1) }
                    }
                    TextButton(onClick = { onExportCsv(exportMarkupsCsv(entries)) }) { Text("Export CSV", maxLines = 1) }
                }
            },
            content = body,
        )
    } else {
        EditorDialogScaffold(
            onDismiss = onDismiss,
            title = title,
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (editable && entries.isNotEmpty()) {
                        TextButton(onClick = { bulkStatusOpen = true }) { Text("Set filtered status…") }
                    }
                    TextButton(onClick = { onExportCsv(exportMarkupsCsv(entries)) }) { Text("Export CSV") }
                    TextButton(onClick = onDismiss) { Text("Done") }
                }
            },
            dismissButton = null,
            // The list is lazy, so the body gives it the leftover height instead of scrolling it.
            scrollBody = false,
            content = body,
        )
    }

    if (bulkStatusOpen) {
        BulkStatusDialog(
            count = entries.size,
            onDismiss = { bulkStatusOpen = false },
            onPick = { picked ->
                bulkStatusOpen = false
                onSetFilteredStatus(picked, entries)
            },
        )
    }
    editingNoteEntry?.let { entry ->
        StatusNoteDialog(
            initialStatus = entry.mark.status,
            initialNote = entry.mark.statusNote,
            onDismiss = { editingNoteEntry = null },
            onSave = { nextStatus, nextNote ->
                editingNoteEntry = null
                onStatusNoteChange(entry.drawingId, entry.mark.id, nextStatus, nextNote, System.currentTimeMillis())
            },
        )
    }
}

/** One markup row: kind, text, page badge, tags, an inline status chip and Jump. */
@Composable
private fun MarkupListRow(
    entry: MarkupListEntry,
    pageBadge: String,
    editable: Boolean,
    compact: Boolean,
    onStatusChange: (PlanMarkStatus) -> Unit,
    onEditStatusNote: () -> Unit,
    onJump: () -> Unit,
) {
    val mark = entry.mark
    val details = buildList {
        if (entry.formattedMeasure != null) add(entry.formattedMeasure)
        if (mark.circuitTag.isNotBlank()) add("Circuit ${mark.circuitTag}")
        if (mark.areaTag.isNotBlank()) add("Area ${mark.areaTag}")
        if (entry.hasPhoto) add("Photo attached")
        if (mark.statusNote.isNotBlank()) add(mark.statusNote)
    }
    if (compact) {
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    painterResource(mark.kind.toDrawingMode().iconRes()),
                    contentDescription = mark.kind.label(),
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            mark.text.trim().ifBlank { mark.kind.label() },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = MaterialTheme.shapes.small,
                        ) {
                            Text(
                                pageBadge,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    if (details.isNotEmpty()) {
                        Text(
                            details.joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                TextButton(onClick = onJump, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)) {
                    Text("Jump")
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(start = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FilterChip(
                    selected = mark.status != PlanMarkStatus.OPEN,
                    onClick = { if (editable) onStatusChange(mark.status.next()) },
                    enabled = editable,
                    label = { Text(mark.status.label, maxLines = 1) },
                )
                if (editable) {
                    IconButton(onClick = onEditStatusNote) {
                        Icon(
                            painterResource(CoreR.drawable.ic_edit),
                            contentDescription = if (mark.statusNote.isBlank()) "Add status note" else "Edit status note",
                            tint = if (mark.statusNote.isNotBlank()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    } else {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                painterResource(mark.kind.toDrawingMode().iconRes()),
                contentDescription = mark.kind.label(),
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        mark.text.trim().ifBlank { mark.kind.label() },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Text(
                            pageBadge,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    if (entry.hasPhoto) {
                        Text("photo", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
                if (details.isNotEmpty()) {
                    Text(
                        details.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            FilterChip(
                selected = mark.status != PlanMarkStatus.OPEN,
                onClick = { if (editable) onStatusChange(mark.status.next()) },
                enabled = editable,
                label = { Text(mark.status.label, maxLines = 1) },
            )
            if (editable) {
                IconButton(onClick = onEditStatusNote) {
                    Icon(
                        painterResource(CoreR.drawable.ic_edit),
                        contentDescription = if (mark.statusNote.isBlank()) "Add status note" else "Edit status note",
                        tint = if (mark.statusNote.isNotBlank()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            TextButton(onClick = onJump, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)) {
                Text("Jump")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StatusNoteDialog(
    initialStatus: PlanMarkStatus,
    initialNote: String,
    onDismiss: () -> Unit,
    onSave: (PlanMarkStatus, String) -> Unit,
) {
    var status by rememberSaveable(initialStatus) { mutableStateOf(initialStatus) }
    var note by rememberSaveable(initialNote) { mutableStateOf(initialNote) }
    EditorDialogScaffold(
        onDismiss = onDismiss,
        title = "Status & note",
        confirmButton = {
            TextButton(onClick = { onSave(status, note.trim().take(2_000)) }) { Text("Save") }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (note.isNotBlank()) {
                    TextButton(onClick = { note = "" }) { Text("Clear note") }
                }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    ) {
        Text("Status", style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (option in PlanMarkStatus.entries) {
                FilterChip(
                    selected = status == option,
                    onClick = { status = option },
                    label = { Text(option.label) },
                )
            }
        }
        OutlinedTextField(
            value = note,
            onValueChange = { note = it.take(2_000) },
            label = { Text("Status note (optional)") },
            placeholder = { Text("e.g. Poured 10/14, verified with super") },
            maxLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** "Set filtered status…": pick the status every filtered markup moves to. */
@Composable
private fun BulkStatusDialog(
    count: Int,
    onDismiss: () -> Unit,
    onPick: (PlanMarkStatus) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Set filtered status") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "All $count filtered markup(s) move to:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (option in PlanMarkStatus.entries) {
                        FilterChip(
                            selected = false,
                            onClick = { onPick(option) },
                            label = { Text(option.label) },
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** The sheet label (or page number) a row shows, so a jump lands on a recognizable sheet. */
private fun pageBadge(isCurrentDrawing: Boolean, page: Int, labels: Map<Int, SheetLabel>): String =
    labels[page]?.number?.takeIf { it.isNotBlank() && isCurrentDrawing } ?: "P${page + 1}"

private fun sortLabel(sort: MarkupListSort): String = when (sort) {
    MarkupListSort.PAGE_ASC -> "Page"
    MarkupListSort.STATUS -> "Status"
    MarkupListSort.KIND -> "Kind"
    MarkupListSort.UPDATED_DESC -> "Changed"
}

private fun nextSort(sort: MarkupListSort): MarkupListSort =
    MarkupListSort.entries[(sort.ordinal + 1) % MarkupListSort.entries.size]

/**
 * Markup layers: which kinds, statuses and tags stay on the canvas. Reached from the overflow
 * menu's "Layers / visibility"; anything hidden shows in that menu as a badge.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VisibilityFilterDialog(
    filter: MarkupVisibilityFilter,
    marks: List<PlanMark>,
    editable: Boolean,
    onChange: (MarkupVisibilityFilter) -> Unit,
    onDismiss: () -> Unit,
) {
    val kindsPresent = remember(marks) { marks.map { it.kind }.distinct().sortedBy { it.ordinal } }
    val statusesPresent = remember(marks) { PlanMarkStatus.entries.filter { status -> marks.any { it.status == status } } }
    val tagsPresent = remember(marks) {
        (marks.map { it.circuitTag } + marks.map { it.areaTag }).filter { it.isNotBlank() }.distinct().sorted()
    }
    EditorDialogScaffold(
        onDismiss = onDismiss,
        title = "Layers / visibility",
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (filter.isActive) {
                    TextButton(onClick = { onChange(MarkupVisibilityFilter()) }) { Text("Show all") }
                }
                TextButton(onClick = onDismiss) { Text("Done") }
            }
        },
        dismissButton = null,
    ) {
        Text("Hide a layer by tapping it.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Switch(
                checked = filter.dimNonMatching,
                onCheckedChange = { onChange(filter.withDimNonMatching(it)) },
                enabled = editable,
            )
            Column(Modifier.weight(1f)) {
                Text("Dim non-matching instead of hiding", style = MaterialTheme.typography.bodyMedium)
                Text(
                    if (filter.dimNonMatching) "Excluded markups stay faintly visible for sheet context."
                    else "Excluded markups are hidden from the canvas.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text("Kinds", style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (kind in kindsPresent) {
                val hidden = kind in filter.hiddenKinds
                val hiddenCount = marks.count { it.kind == kind }
                FilterChip(
                    selected = !hidden,
                    enabled = editable,
                    onClick = { onChange(filter.toggleKind(kind)) },
                    label = { Text("${kind.label()} ($hiddenCount)") },
                )
            }
        }
        if (statusesPresent.isNotEmpty()) {
            Text("Statuses", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (status in statusesPresent) {
                    val hidden = status in filter.hiddenStatuses
                    val hiddenCount = marks.count { it.status == status }
                    FilterChip(
                        selected = !hidden,
                        enabled = editable,
                        onClick = { onChange(filter.toggleStatus(status)) },
                        label = { Text("${status.label} ($hiddenCount)") },
                    )
                }
            }
        }
        if (tagsPresent.isNotEmpty()) {
            Text("Tag filter", style = MaterialTheme.typography.labelLarge)
            Text(
                "When set, only markups tagged with that circuit or area are shown.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (tag in tagsPresent.take(12)) {
                    FilterChip(
                        selected = filter.tagFilter.equals(tag, ignoreCase = true),
                        enabled = editable,
                        onClick = { onChange(filter.withTagFilter(if (filter.tagFilter.equals(tag, ignoreCase = true)) "" else tag)) },
                        label = { Text(tag) },
                    )
                }
            }
        }
    }
}

/** A compact chip that opens the markups list; the count is every markup in the project. */
@Composable
internal fun MarkupsQuickAccessChip(
    markupCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AssistChip(
        onClick = onClick,
        modifier = modifier,
        leadingIcon = {
            Icon(
                painterResource(R.drawable.ic_plan_layers),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
        },
        label = { Text("Markups ($markupCount)", maxLines = 1) },
    )
}
