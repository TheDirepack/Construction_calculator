package com.thedirepack.constructioncalc.core.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.thedirepack.constructioncalc.core.measure.Measure
import com.thedirepack.constructioncalc.core.measure.UnitSystem
import kotlin.math.abs

/** Whether thermal override applies to NEC ampacity derating (> 86°F / 30°C) or DC wire resistance (< 50°F or > 85°F). */
enum class ThermalOverrideMode {
    /** NEC Table 310.15(B)(1): normal indoor ≤ 86 °F (30 °C) needs no adjustment. */
    AMPACITY,

    /** DC conductor resistance: normal 50–85 °F (10–30 °C) stays within ~±3% of 68 °F (20 °C). */
    RESISTANCE,
}

private data class TempPreset(
    val labelImperial: String,
    val labelMetric: String,
    val celsiusValue: String,
)

private val AMPACITY_PRESETS = listOf(
    TempPreset("Indoor · 86 °F", "Indoor · 30 °C", "30"),
    TempPreset("Warm · 104 °F", "Warm · 40 °C", "40"),
    TempPreset("Hot attic · 122 °F", "Hot attic · 50 °C", "50"),
    TempPreset("Extreme · 140 °F", "Extreme · 60 °C", "60"),
)

private val RESISTANCE_PRESETS = listOf(
    TempPreset("Freezing · 32 °F", "Freezing · 0 °C", "0"),
    TempPreset("Cold · 45 °F", "Cold · 7 °C", "7"),
    TempPreset("Room · 68 °F", "Room · 20 °C", "20"),
    TempPreset("Hot truck · 104 °F", "Hot truck · 40 °C", "40"),
    TempPreset("Hot attic · 122 °F", "Hot attic · 50 °C", "50"),
)

/**
 * Clean opt-in thermal override control. Sticks to the safe normal default silently until the user
 * enables it for hot or cold environments, and explains the exact threshold in the user's chosen
 * unit system (°F for Imperial, °C for Metric).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ThermalOverrideControl(
    mode: ThermalOverrideMode,
    ambientCelsius: String,
    onAmbientCelsiusChange: (String) -> Unit,
    unitSystem: UnitSystem,
    modifier: Modifier = Modifier,
    extraContent: (@Composable () -> Unit)? = null,
) {
    val defaultC = if (mode == ThermalOverrideMode.AMPACITY) 30.0 else 20.0
    val currentC = ambientCelsius.trim().toDoubleOrNull()
    val isOverridden = currentC != null && abs(currentC - defaultC) > 0.5
    var expanded by remember { mutableStateOf(isOverridden) }
    val imperial = unitSystem == UnitSystem.IMPERIAL

    val subtitle = when (mode) {
        ThermalOverrideMode.AMPACITY ->
            if (imperial) "Normal default 86 °F · override above 86 °F"
            else "Normal default 30 °C · override above 30 °C"
        ThermalOverrideMode.RESISTANCE ->
            if (imperial) "Normal default 68 °F · override below 50 °F or above 85 °F"
            else "Normal default 20 °C · override below 10 °C or above 30 °C"
    }
    val presets = if (mode == ThermalOverrideMode.AMPACITY) AMPACITY_PRESETS else RESISTANCE_PRESETS

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ToggleRow(
            title = "Thermal override",
            checked = expanded,
            onCheckedChange = { checked ->
                expanded = checked
                if (!checked) {
                    onAmbientCelsiusChange(defaultC.toInt().toString())
                }
            },
            detail = subtitle,
        )
        AnimatedVisibility(visible = expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    presets.forEach { preset ->
                        val presetC = preset.celsiusValue.toDouble()
                        val selected = currentC != null && abs(currentC - presetC) < 0.6
                        FilterChip(
                            selected = selected,
                            onClick = { onAmbientCelsiusChange(preset.celsiusValue) },
                            label = { Text(if (imperial) preset.labelImperial else preset.labelMetric) },
                        )
                    }
                }
                UnitField(
                    label = if (mode == ThermalOverrideMode.AMPACITY) "Ambient temperature" else "Wire temperature",
                    measure = Measure.TEMPERATURE,
                    value = ambientCelsius,
                    onValueChange = onAmbientCelsiusChange,
                    supportingText = if (mode == ThermalOverrideMode.AMPACITY) {
                        if (imperial) "NEC Table 310.15(B)(1) derates above 86 °F"
                        else "NEC Table 310.15(B)(1) derates above 30 °C"
                    } else {
                        if (imperial) "Copper shifts ~2.2% per 10 °F"
                        else "Copper shifts ~3.9% per 10 °C"
                    },
                )
                extraContent?.invoke()
            }
        }
    }
}
