package com.thedirepack.constructioncalc.feature.reellength

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.thedirepack.constructioncalc.core.electrical.ConductorSize
import com.thedirepack.constructioncalc.core.model.ToolInputs
import com.thedirepack.constructioncalc.core.ui.components.ChoiceField
import com.thedirepack.constructioncalc.core.ui.components.Notice
import com.thedirepack.constructioncalc.core.ui.components.NoticeLevel
import com.thedirepack.constructioncalc.core.ui.components.NumberField
import com.thedirepack.constructioncalc.core.ui.components.ResultCard
import com.thedirepack.constructioncalc.core.ui.components.ToolScaffold
import com.thedirepack.constructioncalc.core.ui.conductorSizeLabel
import com.thedirepack.constructioncalc.core.ui.rememberAppSettings
import com.thedirepack.constructioncalc.core.ui.tool.ItemDraft
import com.thedirepack.constructioncalc.core.ui.tool.ToolHost
import com.thedirepack.constructioncalc.core.ui.tool.toolViewModel

@Composable
internal fun ReelLengthScreen(host: ToolHost) {
    val legacy = host.openedItem?.takeIf { it.toolId == ReelLengthTool.ID && "resistanceOhms" !in it.inputs }
    val vm: ReelLengthViewModel = toolViewModel(ReelLengthTool.ID, host)
    val inputs = vm.inputs
    val settings = rememberAppSettings()
    val output = remember(inputs, settings) { reelLengthOutput(inputs, settings) }
    val results = legacy?.results ?: listOfNotNull(output.result)
    val summary = legacy?.summary ?: output.summary

    LaunchedEffect(results, summary) {
        if (results.isNotEmpty()) host.publish(results, context = summary)
    }

    ToolScaffold(
        title = legacy?.title ?: ReelLengthTool.title,
        host = host,
        onSave = if (legacy != null || results.isEmpty()) null else ({
            host.saveToProject(
                ItemDraft(ReelLengthTool.ID, "Wire length estimate", ToolInputs.encode(inputs), results, summary),
            )
        }),
    ) { padding ->
        Column(
            Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (legacy != null) {
                if (summary.isNotBlank()) Text(summary)
                ResultCard(results, emptyText = "No results were saved for this reel calculation.")
            } else {
                ChoiceField<ConductorSize?>(
                    label = "Wire size",
                    options = ConductorSize.entries,
                    selected = inputs.size,
                    onSelect = { size -> vm.update { it.copy(wireSize = size?.label) } },
                    optionLabel = { size -> size?.let { settings.conductorSizeLabel(it).replace("/0", "∕0") } ?: "Select a size" },
                )
                NumberField(
                    label = "Measured DC resistance",
                    value = inputs.resistanceOhms,
                    onValueChange = { value -> vm.update { it.copy(resistanceOhms = value) } },
                    unit = "Ω",
                    supportingText = "Measure end to end on one disconnected conductor.",
                )
                Text(
                    "Assumes uncoated copper at room temperature (68 °F / 20 °C), using stranded values where listed.",
                    style = MaterialTheme.typography.bodySmall,
                )
                ResultCard(
                    results,
                    notices = listOfNotNull(output.error?.let { Notice(it, NoticeLevel.ERROR) }),
                    emptyText = "Select a wire size and enter its resistance.",
                )
            }
        }
    }
}
