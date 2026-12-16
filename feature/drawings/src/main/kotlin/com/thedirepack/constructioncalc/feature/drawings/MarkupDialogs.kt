package com.thedirepack.constructioncalc.feature.drawings

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import com.thedirepack.constructioncalc.core.ui.R as CoreR
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.thedirepack.constructioncalc.core.data.PlanFiles
import com.thedirepack.constructioncalc.core.data.PlanPhotos
import com.thedirepack.constructioncalc.core.data.StorageMaintenance
import com.thedirepack.constructioncalc.core.model.PlanArrowStyle
import com.thedirepack.constructioncalc.core.model.PlanDashStyle
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.thedirepack.constructioncalc.core.model.Project
import com.thedirepack.constructioncalc.core.ui.tool.LocalAppServices
import com.thedirepack.constructioncalc.feature.drawings.domain.label
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

private fun dashLabel(style: PlanDashStyle): String = when (style) {
    PlanDashStyle.SOLID -> "Solid"
    PlanDashStyle.DASHED -> "Dashed"
    PlanDashStyle.DOTTED -> "Dotted"
}

private fun arrowLabel(style: PlanArrowStyle): String = when (style) {
    PlanArrowStyle.NONE -> "None"
    PlanArrowStyle.END -> "End"
    PlanArrowStyle.BOTH -> "Both"
    PlanArrowStyle.FILLED_END -> "Filled end"
    PlanArrowStyle.FILLED_BOTH -> "Filled both"
}

/** Where the photo viewer's decode stands: still reading, off this device, undecodable, or ready. */
private enum class PhotoLoadState { LOADING, MISSING, FAILED, READY }

private data class PhotoLoad(val state: PhotoLoadState, val bitmap: Bitmap?)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MarkupStyleDialog(
    title: String,
    kind: PlanMarkKind,
    initial: MarkupToolStyle,
    onDismiss: () -> Unit,
    onConfirm: (MarkupToolStyle) -> Unit,
    /** When given, the style being built can be named and kept as a reusable preset. */
    presetStore: MarkupPresetStore? = null,
    onPresetSaved: (String) -> Unit = {},
    onPresetDeleted: (String) -> Unit = {},
) {
    var style by remember(initial) { mutableStateOf(initial) }
    var presetNameOpen by remember(initial) { mutableStateOf(false) }
    var presetRefresh by remember(presetStore) { mutableStateOf(0) }
    val defaultPresetIds = remember { MarkupPresetStore.defaults().mapTo(HashSet()) { it.id } }
    val customPresets = remember(presetStore, presetRefresh) {
        presetStore?.list()?.filter { it.id !in defaultPresetIds }.orEmpty()
    }
    val widthPresets = kind.widthPresets()
    val widthRange = kind.widthRange()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Color", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (option in markupColorPalette) {
                        val selected = (style.color and 0xFFFFFFL) == (option.argb and 0xFFFFFFL)
                        val ringColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                        // 48dp hit target around a compact dot.
                        Box(
                            Modifier
                                .size(MIN_TOUCH_TARGET)
                                .clip(CircleShape)
                                .clickable { style = style.copy(color = option.argb) }
                                .semantics {
                                    contentDescription = option.name
                                    this.selected = selected
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(Color(option.argb.toInt()))
                                    .border(if (selected) 3.dp else 1.dp, ringColor, CircleShape),
                            )
                        }
                    }
                }

                val sizeLabel = when {
                    kind.isTextSized() -> "Text size · ${style.width.roundToInt()} pt"
                    kind == PlanMarkKind.HIGHLIGHT -> "Highlight width · ${style.width.roundToInt()} pt"
                    kind == PlanMarkKind.PHOTO || kind == PlanMarkKind.DETAIL_LINK -> "Badge size · ${style.width.roundToInt()} pt"
                    else -> "Line width · ${String.format(Locale.US, "%.1f", style.width)} pt"
                }
                Text(sizeLabel, style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (preset in widthPresets) {
                        val selected = kotlin.math.abs(style.width - preset) < 0.2
                        FilterChip(
                            selected = selected,
                            onClick = { style = style.copy(width = preset) },
                            label = { Text(if (preset == preset.toInt().toDouble()) "${preset.toInt()}" else "$preset") },
                        )
                    }
                }
                Slider(
                    value = style.width.toFloat().coerceIn(widthRange.start, widthRange.endInclusive),
                    onValueChange = { style = style.copy(width = it.toDouble()) },
                    valueRange = widthRange,
                )

                Text("Opacity · ${(style.opacity * 100).roundToInt()}%", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (pct in listOf(0.25f, 0.40f, 0.70f, 1.0f)) {
                        FilterChip(
                            selected = kotlin.math.abs(style.opacity - pct) < 0.04f,
                            onClick = { style = style.copy(opacity = pct) },
                            label = { Text("${(pct * 100).roundToInt()}%") },
                        )
                    }
                }
                Slider(
                    value = style.opacity.coerceIn(0.10f, 1f),
                    onValueChange = { style = style.copy(opacity = it) },
                    valueRange = 0.10f..1f,
                )

                if (kind.supportsDash()) {
                    Text("Line pattern", style = MaterialTheme.typography.labelLarge)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (dash in PlanDashStyle.entries) {
                            FilterChip(
                                selected = style.dash == dash,
                                onClick = { style = style.copy(dash = dash) },
                                label = { Text(dashLabel(dash)) },
                            )
                        }
                    }
                }

                if (kind.supportsArrowStyle()) {
                    Text("Arrowheads", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        val currentArrow = style.arrowStyle ?: if (kind == PlanMarkKind.LINE) PlanArrowStyle.NONE else PlanArrowStyle.END
                        for (arrow in PlanArrowStyle.entries) {
                            FilterChip(
                                selected = currentArrow == arrow,
                                onClick = { style = style.copy(arrowStyle = arrow) },
                                label = { Text(arrowLabel(arrow)) },
                            )
                        }
                    }
                }

                if (kind.supportsFill()) {
                    HorizontalDivider()
                    Text("Background / fill", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val hasFill = style.fillColor != null && style.fillOpacity > 0f
                        FilterChip(
                            selected = !hasFill,
                            onClick = { style = style.copy(fillColor = null, fillOpacity = 0f) },
                            label = { Text("None") },
                        )
                        val fillChoices = listOf(MarkupColorOption("White", 0xFFFFFFFFL)) + markupColorPalette
                        for (option in fillChoices) {
                            val selected = hasFill && (style.fillColor?.and(0xFFFFFFL) == (option.argb and 0xFFFFFFL))
                            val ringColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                            // 48dp hit target around a compact dot.
                            Box(
                                Modifier
                                    .size(MIN_TOUCH_TARGET)
                                    .clip(CircleShape)
                                    .clickable {
                                        val defaultFillOpacity = if (kind == PlanMarkKind.CALLOUT || kind == PlanMarkKind.CLOUD_CALLOUT || kind == PlanMarkKind.TEXT) 0.90f else 0.25f
                                        style = style.copy(
                                            fillColor = option.argb,
                                            fillOpacity = if (style.fillOpacity > 0f) style.fillOpacity else defaultFillOpacity,
                                        )
                                    }
                                    .semantics {
                                        contentDescription = "Fill ${option.name}"
                                        this.selected = selected
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    Modifier
                                        .size(30.dp)
                                        .clip(CircleShape)
                                        .background(Color(option.argb.toInt()))
                                        .border(if (selected) 3.dp else 1.dp, ringColor, CircleShape),
                                )
                            }
                        }
                    }
                    if (style.fillColor != null && style.fillOpacity > 0f) {
                        Text("Fill opacity · ${(style.fillOpacity * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (pct in listOf(0.15f, 0.35f, 0.70f, 0.95f)) {
                                FilterChip(
                                    selected = kotlin.math.abs(style.fillOpacity - pct) < 0.05f,
                                    onClick = { style = style.copy(fillOpacity = pct) },
                                    label = { Text("${(pct * 100).roundToInt()}%") },
                                )
                            }
                        }
                    }
                }

                if (presetStore != null && customPresets.isNotEmpty()) {
                    HorizontalDivider()
                    Text("Saved custom presets", style = MaterialTheme.typography.labelLarge)
                    for (preset in customPresets) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                Modifier
                                    .size(14.dp)
                                    .clip(CircleShape)
                                    .background(Color(preset.style.color.toInt())),
                            )
                            Text(
                                "${preset.name} · ${preset.mode.title}",
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = {
                                    presetStore.delete(preset.id)
                                    presetRefresh++
                                    onPresetDeleted("Deleted preset “${preset.name}”")
                                },
                            ) {
                                Icon(
                                    painterResource(CoreR.drawable.ic_close),
                                    contentDescription = "Delete preset ${preset.name}",
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (presetStore != null && kind.supportsStyle()) {
                    TextButton(onClick = { presetNameOpen = true }) { Text("Save as preset") }
                }
                TextButton(onClick = { onConfirm(style) }) { Text("Apply") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
    if (presetNameOpen && presetStore != null) {
        var name by rememberSaveable(presetNameOpen) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { presetNameOpen = false },
            title = { Text("Save preset") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it.take(60) },
                        singleLine = true,
                        label = { Text("Preset name") },
                        placeholder = { Text("e.g. Red Punch Cloud") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "The preset keeps this style for ${kind.label().lowercase()} and appears in the tool dock.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = name.isNotBlank(),
                    onClick = {
                        presetNameOpen = false
                        presetStore.save(
                            MarkupPreset(
                                id = MarkupPresetStore.newPresetId(),
                                name = name.trim(),
                                mode = kind.toDrawingMode(),
                                style = style,
                            ),
                        )
                        presetRefresh++
                        onPresetSaved("Saved preset “${name.trim()}”")
                    },
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { presetNameOpen = false }) { Text("Cancel") } },
        )
    }
}

@Composable
internal fun AreaTagDialog(initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var tag by rememberSaveable(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Area / room tag") },
        text = {
            OutlinedTextField(
                value = tag,
                onValueChange = { tag = it.take(80) },
                singleLine = true,
                label = { Text("Area or room (e.g. Kitchen, Mech 102)") },
            )
        },
        confirmButton = { TextButton(onClick = { onSave(tag.trim().take(80)) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DetailLinkDialog(
    project: Project,
    currentDrawingId: String,
    currentPage: Int,
    currentPageCount: Int,
    currentLabels: Map<Int, SheetLabel>,
    initialTargetDrawingId: String? = null,
    initialTargetPage: Int? = null,
    initialLabel: String = "",
    onDismiss: () -> Unit,
    onSave: (targetDrawingId: String?, targetPage: Int, label: String) -> Unit,
) {
    val context = LocalContext.current
    val files = remember(context) { PlanFiles(context.applicationContext) }
    var targetDrawingId by rememberSaveable(initialTargetDrawingId) { mutableStateOf(initialTargetDrawingId ?: currentDrawingId) }
    val targetDrawing = project.drawings.firstOrNull { it.id == targetDrawingId } ?: project.drawings.firstOrNull { it.id == currentDrawingId }
    val resolvedDrawingId = targetDrawing?.id ?: currentDrawingId
    var probeRetry by remember(resolvedDrawingId) { mutableStateOf(0) }
    val targetPageCountResult by produceState<PageCountResult?>(
        initialValue = if (resolvedDrawingId == currentDrawingId || targetDrawing == null) {
            PageCountResult.Loaded(currentPageCount.coerceAtLeast(1))
        } else {
            null
        },
        resolvedDrawingId,
        currentDrawingId,
        currentPageCount,
        targetDrawing?.sha256,
        probeRetry,
    ) {
        value = if (resolvedDrawingId == currentDrawingId || targetDrawing == null) {
            PageCountResult.Loaded(currentPageCount.coerceAtLeast(1))
        } else {
            value = null
            probePdfPageCount(files.file(targetDrawing.sha256))
        }
    }
    val resolvedPageCount = ((targetPageCountResult as? PageCountResult.Loaded)?.count ?: 1).coerceAtLeast(1)
    var targetPage by rememberSaveable(initialTargetPage) { mutableStateOf((initialTargetPage ?: currentPage).coerceAtLeast(0)) }
    if ((targetPageCountResult is PageCountResult.Loaded || targetPageCountResult is PageCountResult.Failed) && targetPage >= resolvedPageCount) {
        targetPage = (resolvedPageCount - 1).coerceAtLeast(0)
    }
    var pageInput by rememberSaveable(resolvedDrawingId, targetPage) { mutableStateOf((targetPage + 1).toString()) }
    val targetRevLabel = targetDrawing?.sheetRevisions?.get(targetPage)?.sheetId
        ?: if (resolvedDrawingId == currentDrawingId) currentLabels[targetPage]?.number else null
    val defaultCaption = targetRevLabel?.takeIf { it.isNotBlank() } ?: "Page ${targetPage + 1}"
    var label by rememberSaveable(initialLabel) { mutableStateOf(initialLabel.ifBlank { "" }) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Link to sheet or detail") },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (project.drawings.size > 1) {
                    Text("Target PDF", style = MaterialTheme.typography.labelLarge)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (d in project.drawings) {
                            FilterChip(
                                selected = d.id == resolvedDrawingId,
                                onClick = {
                                    targetDrawingId = d.id
                                    targetPage = 0
                                },
                                label = { Text(if (d.id == currentDrawingId) "${d.name} (this)" else d.name) },
                            )
                        }
                    }
                }
                when (targetPageCountResult) {
                    null -> Text("Reading pages…", style = MaterialTheme.typography.bodySmall)
                    PageCountResult.OutOfMemory -> Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "Not enough memory to read pages in this PDF. Close other apps and try again.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { probeRetry++ }) { Text("Try again") }
                    }
                    PageCountResult.Failed -> Text(
                        "Could not read page count for this PDF.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    is PageCountResult.Loaded -> Unit
                }
                Text("Target page (1–$resolvedPageCount)", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = targetPage > 0, onClick = { targetPage -= 1 }) { Text("−") }
                    OutlinedTextField(
                        value = pageInput,
                        onValueChange = { raw ->
                            val digits = raw.filter { it in '0'..'9' }.take(4)
                            pageInput = digits
                            digits.toIntOrNull()?.let { n ->
                                if (n in 1..resolvedPageCount) targetPage = n - 1
                            }
                        },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        label = { Text("Page") },
                    )
                    TextButton(enabled = targetPage + 1 < resolvedPageCount, onClick = { targetPage += 1 }) { Text("+") }
                }
                val sheetChoices = buildList {
                    if (resolvedDrawingId == currentDrawingId) {
                        currentLabels.toSortedMap().entries.take(24).forEach { (idx, sl) ->
                            add(idx to listOfNotNull(sl.number.takeIf(String::isNotBlank), "P${idx + 1}").joinToString(" · "))
                        }
                    } else if (targetDrawing != null) {
                        targetDrawing.sheetRevisions.toSortedMap().entries.take(24).forEach { (idx, rev) ->
                            add(idx to "${rev.sheetId} · P${idx + 1}")
                        }
                    }
                }
                if (sheetChoices.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        sheetChoices.forEach { (idx, text) ->
                            FilterChip(
                                selected = targetPage == idx,
                                onClick = { targetPage = idx },
                                label = { Text(text) },
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it.take(120) },
                    label = { Text("Callout label") },
                    placeholder = { Text(defaultCaption) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = targetPageCountResult != null && targetPageCountResult != PageCountResult.OutOfMemory,
                onClick = {
                    val saveDrawingId = if (resolvedDrawingId == currentDrawingId && initialTargetDrawingId == null) null else resolvedDrawingId
                    val boundedPage = targetPage.coerceIn(0, (resolvedPageCount - 1).coerceAtLeast(0))
                    onSave(saveDrawingId, boundedPage, label.trim().ifBlank { defaultCaption })
                },
            ) { Text("Save link") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun PhotoPinDialog(
    onDismiss: () -> Unit,
    onSave: (photoSha256: String, caption: String) -> Unit,
) {
    val context = LocalContext.current
    val services = LocalAppServices.current
    val photos = remember(context) { PlanPhotos(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var sha256 by rememberSaveable { mutableStateOf<String?>(null) }
    var caption by rememberSaveable { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val photoReleased = remember(sha256) { AtomicBoolean(false) }

    DisposableEffect(sha256, photoReleased) {
        val staged = sha256
        val releaseGuard = photoReleased
        if (staged != null) StorageMaintenance.protectPhoto(staged)
        onDispose {
            if (staged != null && releaseGuard.compareAndSet(false, true)) {
                StorageMaintenance.unprotectPhoto(staged)
            }
        }
    }

    val dismissWithGc = {
        val app = context.applicationContext
        val hadStaged = sha256
        val releaseGuard = photoReleased
        if (hadStaged != null) {
            if (releaseGuard.compareAndSet(false, true)) {
                StorageMaintenance.unprotectPhoto(hadStaged)
            }
            services.backgroundScope.launch {
                StorageMaintenance.garbageCollectMedia(app, services.projects)
            }
        }
        onDismiss()
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            importing = true
            error = null
            scope.launch {
                try {
                    sha256 = photos.import(uri)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: OutOfMemoryError) {
                    error = "Not enough memory to import this photo."
                } catch (e: Exception) {
                    error = e.message ?: "Could not import this photo."
                } finally {
                    importing = false
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = dismissWithGc,
        title = { Text("Pin field photo") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { picker.launch(arrayOf("image/*")) }, enabled = !importing) {
                    Text(
                        when {
                            importing -> "Importing photo…"
                            sha256 != null -> "Choose a different photo"
                            else -> "Choose photo"
                        },
                    )
                }
                if (sha256 != null) {
                    Text("Photo stored offline (${sha256!!.take(8)}…).", style = MaterialTheme.typography.bodySmall)
                }
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                OutlinedTextField(
                    value = caption,
                    onValueChange = { caption = it.take(160) },
                    label = { Text("Caption (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = sha256 != null && !importing,
                onClick = { sha256?.let { onSave(it, caption.trim()) } },
            ) { Text("Pin photo") }
        },
        dismissButton = { TextButton(onClick = dismissWithGc) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EraserSizeDialog(
    initialDp: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var sizeDp by rememberSaveable(initialDp) { mutableStateOf(initialDp.coerceIn(6, 48)) }
    val presets = listOf(8 to "Small", 16 to "Medium", 28 to "Large", 40 to "XL")
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Eraser size") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 104.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(Modifier.size(96.dp)) {
                        val radiusPx = sizeDp.dp.toPx().coerceAtMost(size.minDimension / 2f)
                        drawCircle(Color(0x33D32F2F), radius = radiusPx)
                        drawCircle(Color(0xCCD32F2F), radius = radiusPx, style = Stroke(2.dp.toPx()))
                    }
                }
                Text("Radius: $sizeDp dp", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((value, label) in presets) {
                        FilterChip(
                            selected = sizeDp == value,
                            onClick = { sizeDp = value },
                            label = { Text("$label · $value") },
                        )
                    }
                }
                Slider(
                    value = sizeDp.toFloat(),
                    onValueChange = { sizeDp = it.roundToInt().coerceIn(6, 48) },
                    valueRange = 6f..48f,
                )
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(sizeDp) }) { Text("Apply") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun PhotoViewerDialog(
    photoSha256: String?,
    initialCaption: String,
    editable: Boolean,
    onReplacePhoto: (String) -> Unit,
    onUpdateCaption: (String) -> Unit,
    onDeletePhoto: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val photos = remember(context) { PlanPhotos(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var caption by rememberSaveable(photoSha256, initialCaption) { mutableStateOf(initialCaption) }
    var importing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // Zoom and pan survive rotation, so a photo inspected at 3x doesn't snap back on turning the device.
    var photoZoom by rememberSaveable(photoSha256) { mutableStateOf(1f) }
    var photoOffsetX by rememberSaveable(photoSha256) { mutableStateOf(0f) }
    var photoOffsetY by rememberSaveable(photoSha256) { mutableStateOf(0f) }
    val photoOffset = Offset(photoOffsetX, photoOffsetY)
    val resetPhotoView = {
        photoZoom = 1f
        photoOffsetX = 0f
        photoOffsetY = 0f
    }

    val load by produceState<PhotoLoad?>(null, photoSha256) {
        value = when (photoSha256) {
            null -> PhotoLoad(PhotoLoadState.MISSING, null)
            else -> {
                val decoded = try {
                    withContext(Dispatchers.IO) {
                        val file = photos.file(photoSha256)
                        if (!file.isFile) null else decodeSampledPhotoWithOomRetry(file)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: OutOfMemoryError) {
                    null
                } catch (_: Exception) {
                    null
                }
                if (decoded != null) PhotoLoad(PhotoLoadState.READY, decoded)
                else PhotoLoad(PhotoLoadState.FAILED, null)
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            importing = true
            error = null
            scope.launch {
                try {
                    val newSha = photos.import(uri)
                    StorageMaintenance.protectPhoto(newSha)
                    try {
                        onReplacePhoto(newSha)
                    } finally {
                        StorageMaintenance.unprotectPhoto(newSha)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: OutOfMemoryError) {
                    error = "Not enough memory to import this photo."
                } catch (e: Exception) {
                    error = e.message ?: "Could not import this photo."
                } finally {
                    importing = false
                }
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize().padding(10.dp),
            shape = MaterialTheme.shapes.large,
            tonalElevation = 4.dp,
        ) {
            Column(
                Modifier.fillMaxSize().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Pinned photo", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    if (photoZoom > 1.05f) {
                        TextButton(onClick = { resetPhotoView() }) {
                            Text("Reset (${(photoZoom * 100).roundToInt()}%)")
                        }
                    }
                    TextButton(onClick = onDismiss) { Text("Close") }
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainerLowest, MaterialTheme.shapes.medium)
                        .clipToBounds(),
                    contentAlignment = Alignment.Center,
                ) {
                    val loaded = load
                    when {
                        loaded == null || loaded.state == PhotoLoadState.LOADING -> Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator()
                            Text("Opening photo…", style = MaterialTheme.typography.bodyMedium)
                        }

                        loaded.state == PhotoLoadState.MISSING -> Text(
                            if (photoSha256 == null) "No photo attached."
                            else "This photo file isn't on this device yet.",
                            style = MaterialTheme.typography.bodyMedium,
                        )

                        loaded.state == PhotoLoadState.FAILED -> Text(
                            "This photo couldn't be decoded. It may be corrupted or too large for this device.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )

                        else -> {
                            val image = loaded.bitmap
                            if (image != null && !image.isRecycled) {
                                val doubleTapDist = with(LocalDensity.current) { 48.dp.toPx() }
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .pointerInput(photoSha256) {
                                            var lastTapMs = 0L
                                            var lastTapPos = Offset.Zero
                                            awaitEachGesture {
                                                val down = awaitFirstDown(requireUnconsumed = false)
                                                var lastPos = down.position
                                                var moved = false
                                                var multi = false
                                                do {
                                                    val event = awaitPointerEvent()
                                                    if (event.changes.count { it.pressed } > 1) {
                                                        multi = true
                                                        val nextZoom = (photoZoom * event.calculateZoom()).coerceIn(1f, 6f)
                                                        photoZoom = nextZoom
                                                        val pan = event.calculatePan()
                                                        if (nextZoom <= 1.02f) {
                                                            photoOffsetX = 0f
                                                            photoOffsetY = 0f
                                                        } else {
                                                            photoOffsetX += pan.x
                                                            photoOffsetY += pan.y
                                                        }
                                                        event.changes.forEach { it.consume() }
                                                    } else if (!multi && photoZoom > 1.02f) {
                                                        val change = event.changes.firstOrNull { it.id == down.id }
                                                        if (change != null) {
                                                            val delta = change.position - lastPos
                                                            moved = moved || (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                                                            lastPos = change.position
                                                            if (moved) {
                                                                photoOffsetX += delta.x
                                                                photoOffsetY += delta.y
                                                                change.consume()
                                                            }
                                                        }
                                                    } else if (!multi) {
                                                        val change = event.changes.firstOrNull { it.id == down.id }
                                                        if (change != null) {
                                                            moved = moved || (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                                                        }
                                                    }
                                                } while (event.changes.any { it.pressed })
                                                if (!multi && !moved) {
                                                    if (isDoubleTap(lastTapMs, lastTapPos, down.uptimeMillis, down.position, doubleTapDist)) {
                                                        lastTapMs = 0L
                                                        if (photoZoom > 1.25f) {
                                                            resetPhotoView()
                                                        } else {
                                                            photoZoom = 2.5f
                                                        }
                                                    } else {
                                                        lastTapMs = down.uptimeMillis
                                                        lastTapPos = down.position
                                                    }
                                                }
                                            }
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Image(
                                        bitmap = image.asImageBitmap(),
                                        contentDescription = caption.ifBlank { "Field photo" },
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .graphicsLayer {
                                                scaleX = photoZoom
                                                scaleY = photoZoom
                                                translationX = photoOffset.x
                                                translationY = photoOffset.y
                                            },
                                    )
                                }
                            }
                        }
                    }
                }
                if (editable) {
                    OutlinedTextField(
                        value = caption,
                        onValueChange = { caption = it.take(160) },
                        label = { Text("Caption") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { picker.launch(arrayOf("image/*")) }, enabled = !importing) {
                            Text(if (importing) "Replacing…" else "Replace photo")
                        }
                        if (onDeletePhoto != null) {
                            TextButton(onClick = onDeletePhoto) {
                                Text("Delete", color = MaterialTheme.colorScheme.error)
                            }
                        }
                        Box(Modifier.weight(1f))
                        TextButton(onClick = {
                            if (caption.trim() != initialCaption) onUpdateCaption(caption.trim())
                            onDismiss()
                        }) { Text("Save") }
                    }
                } else if (caption.isNotBlank()) {
                    Text(caption, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

private fun decodeSampledPhotoWithOomRetry(file: File, maxEdge: Int = 2048): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    val maxSide = max(bounds.outWidth, bounds.outHeight)
    var sampleSize = 1
    if (maxSide > 0) {
        while (maxSide / (sampleSize * 2) >= maxEdge) {
            sampleSize *= 2
        }
    }
    repeat(4) {
        try {
            val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            return BitmapFactory.decodeFile(file.absolutePath, opts)
        } catch (_: OutOfMemoryError) {
            sampleSize *= 2
        }
    }
    return null
}
