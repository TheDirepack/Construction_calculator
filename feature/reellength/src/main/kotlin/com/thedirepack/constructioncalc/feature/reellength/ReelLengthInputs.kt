package com.thedirepack.constructioncalc.feature.reellength

import com.thedirepack.constructioncalc.core.electrical.ConductorSize
import kotlinx.serialization.Serializable

/** The inputs saved with a resistance-based reel length estimate. */
@Serializable
data class ReelLengthInputs(
    val wireSize: String? = null,
    val resistanceOhms: String = "",
) {
    val size: ConductorSize? get() = wireSize?.let(ConductorSize::fromLabel)
}
