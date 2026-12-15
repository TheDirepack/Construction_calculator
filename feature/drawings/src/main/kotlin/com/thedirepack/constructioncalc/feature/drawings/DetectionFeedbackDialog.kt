package com.thedirepack.constructioncalc.feature.drawings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.thedirepack.constructioncalc.core.model.DeviceCatalog
import com.thedirepack.constructioncalc.core.model.PlanDrawing
import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanSymbolCounts
import com.thedirepack.constructioncalc.feature.drawings.recognition.DetectionCorrectionKind
import com.thedirepack.constructioncalc.feature.drawings.recognition.DetectorModelManifest

/** The incorrect-detection dialog: why is it wrong, correct tag if needed, and a note. */
@Composable
internal fun DetectionFeedbackDialog(
    mark: PlanMark,
    drawing: PlanDrawing,
    catalog: DeviceCatalog,
    manifest: DetectorModelManifest,
    onDismiss: () -> Unit,
    onSubmit: (DetectionCorrectionKind, String?, String) -> Unit,
) {
    var kind by rememberSaveable { mutableStateOf(DetectionCorrectionKind.NOT_A_DEVICE) }
    var correctedDeviceId by rememberSaveable { mutableStateOf<String?>(null) }
    var note by rememberSaveable { mutableStateOf("") }
    var choosingTag by rememberSaveable { mutableStateOf(false) }

    val prediction = requireNotNull(mark.symbol).deviceId
    val saveEnabled = kind != DetectionCorrectionKind.OTHER || note.isNotBlank()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Why is this detection wrong?") },
        text = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    "The box and page coordinates stay on the drawing, so this export can retrain the " +
                        "detector on this exact miss.",
                    style = MaterialTheme.typography.bodySmall,
                )
                DetectionCorrectionKind.entries.forEach { option ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .selectable(selected = kind == option, onClick = { kind = option }),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = kind == option, onClick = null)
                        Text(option.label, Modifier.padding(start = 4.dp))
                    }
                }

                if (kind == DetectionCorrectionKind.WRONG_DEVICE_TAG) {
                    HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DevicePreview(prediction, drawing.customSymbols, 20.dp)
                        Text(
                            "Predicted: ${PlanSymbolCounts.name(drawing, prediction)}",
                            Modifier
                                .weight(1f)
                                .padding(start = 8.dp),
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        correctedDeviceId?.let { DevicePreview(it, drawing.customSymbols, 20.dp) }
                        Text(
                            correctedDeviceId?.let {
                                "Correct: ${PlanSymbolCounts.name(drawing, it)}"
                            } ?: "No correct tag selected",
                            Modifier
                                .weight(1f)
                                .padding(start = 8.dp),
                        )
                    }
                    OutlinedButton(onClick = { choosingTag = true }) { Text("Set correct tag") }
                }

                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it.take(1_000) },
                    label = { Text("Note for training") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                    supportingText = {
                        Text("Required for Other. Optional for everything else.")
                    },
                )
                Text(
                    "Model: ${manifest.name} · ${manifest.imageSize} px",
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = saveEnabled,
                onClick = { onSubmit(kind, correctedDeviceId, note.trim()) },
            ) { Text("Save correction") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )

    if (choosingTag) {
        SymbolDialog(
            onDismiss = { choosingTag = false },
            title = "Correct device tag",
            currentDeviceId = correctedDeviceId ?: prediction,
        ) { choice ->
            correctedDeviceId = choice.deviceId
            choosingTag = false
        }
    }
}