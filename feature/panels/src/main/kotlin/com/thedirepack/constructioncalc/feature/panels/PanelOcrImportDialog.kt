package com.thedirepack.constructioncalc.feature.panels

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.thedirepack.constructioncalc.core.model.CircuitKind
import com.thedirepack.constructioncalc.core.model.Panel
import com.thedirepack.constructioncalc.core.model.PanelSystem
import com.thedirepack.constructioncalc.core.ocr.OcrImageRecognizer
import com.thedirepack.constructioncalc.core.ui.components.ChoiceField
import com.thedirepack.constructioncalc.feature.panels.domain.PanelScheduleOcrParser
import com.thedirepack.constructioncalc.feature.panels.domain.ParsedPanelCircuit
import com.thedirepack.constructioncalc.feature.panels.domain.ParsedPanelSchedule
import kotlinx.coroutines.CancellationException

/**
 * Runs offline on-device OCR on a picked panel schedule photo and lets the user review and edit
 * the detected header fields and circuit rows before importing a new [Panel] or merging circuits
 * into [existingPanel].
 */
@Composable
internal fun PanelOcrImportDialog(
    imageUri: Uri,
    defaultPanelName: String,
    existingPanel: Panel? = null,
    onDismiss: () -> Unit,
    onConfirmNewPanel: (Panel) -> Unit = {},
    onConfirmMerge: (Panel) -> Unit = {},
) {
    val context = LocalContext.current
    var scanning by remember(imageUri) { mutableStateOf(true) }
    var error by remember(imageUri) { mutableStateOf<String?>(null) }
    var parsed by remember(imageUri) { mutableStateOf<ParsedPanelSchedule?>(null) }

    var name by remember(imageUri) { mutableStateOf(existingPanel?.name ?: defaultPanelName) }
    var location by remember(imageUri) { mutableStateOf(existingPanel?.location.orEmpty()) }
    var system by remember(imageUri) { mutableStateOf(existingPanel?.system ?: PanelSystem.WYE_208_120) }
    var spacesText by remember(imageUri) { mutableStateOf((existingPanel?.spaces ?: 42).toString()) }
    var busAmpsText by remember(imageUri) { mutableStateOf((existingPanel?.busAmps ?: 225).toString()) }
    var selectedSlots by remember(imageUri) { mutableStateOf<Set<Int>>(emptySet()) }

    LaunchedEffect(imageUri) {
        scanning = true
        error = null
        parsed = null
        try {
            val ocrResult = OcrImageRecognizer.recognizeImageUri(context.applicationContext, imageUri)
            val schedule = PanelScheduleOcrParser.parse(ocrResult)
            parsed = schedule
            if (existingPanel == null) {
                if (schedule.suggestedName.isNotBlank()) name = schedule.suggestedName
                if (schedule.location.isNotBlank()) location = schedule.location
                schedule.system?.let { system = it }
                spacesText = schedule.spaces.toString()
                schedule.busAmps?.let { busAmpsText = it.toString() }
            }
            selectedSlots = schedule.circuits.map { it.slot }.toSet()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: OutOfMemoryError) {
            error = "Not enough memory to scan this photo. Try a closer crop of the circuit directory."
        } catch (ex: Exception) {
            error = ex.message ?: "Could not read text from this photo."
        } finally {
            scanning = false
        }
    }

    val schedule = parsed
    val chosenCircuits = remember(schedule, selectedSlots) {
        schedule?.circuits?.filter { it.slot in selectedSlots }.orEmpty()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existingPanel == null) "Scan panel schedule" else "Scan circuits into ${existingPanel.name}") },
        text = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when {
                    scanning -> {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator()
                            Text("Reading panel schedule offline (OCR)…", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    error != null -> {
                        Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    }
                    schedule != null -> {
                        if (existingPanel == null) {
                            OutlinedTextField(
                                value = name,
                                onValueChange = { name = it },
                                label = { Text("Panel name") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            ChoiceField(
                                label = "System",
                                selected = system,
                                options = PanelSystem.entries,
                                optionLabel = { it.label },
                                onSelect = { system = it },
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = spacesText,
                                    onValueChange = { spacesText = it.filter(Char::isDigit).take(3) },
                                    label = { Text("Spaces") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedTextField(
                                    value = busAmpsText,
                                    onValueChange = { busAmpsText = it.filter(Char::isDigit).take(4) },
                                    label = { Text("Bus (A)") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            OutlinedTextField(
                                value = location,
                                onValueChange = { location = it },
                                label = { Text("Location (optional)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        HorizontalDivider()
                        if (schedule.circuits.isEmpty()) {
                            Text(
                                "No circuit rows were recognized. Try a closer, straighter photo of the circuit directory.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            Text(
                                "Detected ${schedule.circuits.size} circuit${if (schedule.circuits.size == 1) "" else "s"} (${chosenCircuits.size} selected)",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            schedule.circuits.forEach { entry ->
                                val checked = entry.slot in selectedSlots
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = { isChecked ->
                                            selectedSlots = if (isChecked) selectedSlots + entry.slot else selectedSlots - entry.slot
                                        },
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            formatParsedCircuitTitle(entry),
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                        Text(
                                            formatParsedCircuitSubtitle(entry),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                        if (schedule.unassignedLines.isNotEmpty()) {
                            HorizontalDivider()
                            Text(
                                "Unmatched OCR lines (${schedule.unassignedLines.size})",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                schedule.unassignedLines.take(10).joinToString("\n"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
        confirmButton = {
            val canConfirm = !scanning && error == null && schedule != null &&
                (existingPanel == null || chosenCircuits.isNotEmpty())
            TextButton(
                enabled = canConfirm,
                onClick = {
                    val s = schedule ?: return@TextButton
                    if (existingPanel == null) {
                        val panel = s.toPanel(
                            name = name.ifBlank { defaultPanelName },
                            system = system,
                            spaces = spacesText.toIntOrNull() ?: s.spaces,
                            busAmps = busAmpsText.toIntOrNull(),
                            location = location,
                            selectedCircuits = chosenCircuits,
                        )
                        onConfirmNewPanel(panel)
                    } else {
                        onConfirmMerge(s.mergeInto(existingPanel, chosenCircuits))
                    }
                },
            ) {
                Text(if (existingPanel == null) "Import panel" else "Add circuits")
            }
        },
    )
}

private fun formatParsedCircuitTitle(entry: ParsedPanelCircuit): String {
    val slots = (0 until entry.poles).joinToString(",") { (entry.slot + 2 * it).toString() }
    val label = when (entry.kind) {
        CircuitKind.SPARE -> "Spare"
        CircuitKind.SPACE -> "Space"
        CircuitKind.LOAD -> entry.description.ifBlank { "(unlabeled)" }
    }
    return "#$slots · $label"
}

private fun formatParsedCircuitSubtitle(entry: ParsedPanelCircuit): String {
    val breaker = when {
        entry.kind == CircuitKind.SPACE -> "Space"
        entry.breakerAmps != null -> "${entry.breakerAmps}A / ${entry.poles}P"
        else -> "${entry.poles}P"
    }
    return if (entry.inferred) "$breaker · inferred slot (verify)" else breaker
}
