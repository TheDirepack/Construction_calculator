package com.thedirepack.constructioncalc.feature.reellength

import com.thedirepack.constructioncalc.core.data.AppSettings
import com.thedirepack.constructioncalc.core.electrical.ResistanceLength
import com.thedirepack.constructioncalc.core.math.Rational
import com.thedirepack.constructioncalc.core.measure.Decimals
import com.thedirepack.constructioncalc.core.measure.Measure
import com.thedirepack.constructioncalc.core.measure.Quantity
import com.thedirepack.constructioncalc.core.model.ResultValue
import com.thedirepack.constructioncalc.core.ui.show

internal data class ReelLengthOutput(
    val result: ResultValue? = null,
    val error: String? = null,
    val summary: String = "",
)

internal fun reelLengthOutput(inputs: ReelLengthInputs, settings: AppSettings): ReelLengthOutput {
    if (inputs.resistanceOhms.isBlank()) return ReelLengthOutput()
    val resistance = Decimals.parse(inputs.resistanceOhms)
    if (resistance == null || !resistance.isFinite() || resistance <= 0.0) {
        return ReelLengthOutput(error = "Enter a positive resistance.")
    }
    val size = inputs.size ?: return ReelLengthOutput()
    val estimate = ResistanceLength.calculate(measuredResistance = resistance, size = size)
    if (estimate == null || !estimate.lengthIn.isFinite() || estimate.lengthIn <= 0.0) {
        return ReelLengthOutput(error = "The estimated length is outside the supported range.")
    }

    val text = settings.show(Measure.RUN_LENGTH, estimate.lengthFt)
    return ReelLengthOutput(
        result = ResultValue.of("length", "Estimated wire length", Quantity.inches(Rational.of(estimate.lengthIn)), text),
        summary = "${size.label} copper · ${inputs.resistanceOhms.trim()} Ω · about $text",
    )
}
