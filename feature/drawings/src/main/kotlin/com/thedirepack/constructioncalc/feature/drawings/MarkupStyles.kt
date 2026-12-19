package com.thedirepack.constructioncalc.feature.drawings

import android.content.SharedPreferences
import com.thedirepack.constructioncalc.core.model.PlanArrowStyle
import com.thedirepack.constructioncalc.core.model.PlanDashStyle
import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.thedirepack.constructioncalc.core.model.PlanMarkStatus
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal data class MarkupColorOption(val name: String, val argb: Long)

internal val markupColorPalette = listOf(
    MarkupColorOption("Blue", 0xFF155CBDL),
    MarkupColorOption("Red", 0xFFC62828L),
    MarkupColorOption("Orange", 0xFFE65100L),
    MarkupColorOption("Green", 0xFF2E7D32L),
    MarkupColorOption("Purple", 0xFF6A1B9AL),
    MarkupColorOption("Teal", 0xFF00796BL),
    MarkupColorOption("Black", 0xFF111111L),
    MarkupColorOption("Yellow", 0xFFFFE43CL),
)

@Serializable
internal data class MarkupToolStyle(
    val color: Long,
    val width: Double,
    val opacity: Float = 1f,
    val dash: PlanDashStyle = PlanDashStyle.SOLID,
    val arrowStyle: PlanArrowStyle? = null,
    val fillColor: Long? = null,
    val fillOpacity: Float = 0f,
) {
    fun applyTo(mark: PlanMark): PlanMark = mark.copy(
        width = width.coerceIn(0.5, 1_000.0),
        color = color and 0xffff_ffffL,
        opacity = opacity.coerceIn(0.05f, 1f),
        dash = dash,
        arrowStyle = arrowStyle,
        fillColor = fillColor?.let { it and 0xffff_ffffL },
        fillOpacity = fillOpacity.coerceIn(0f, 1f),
    )

    companion object {
        fun defaultFor(mode: DrawingMode): MarkupToolStyle = when (mode) {
            DrawingMode.Highlight -> MarkupToolStyle(color = 0xFFFFE43CL, width = 12.0, opacity = 0.40f)
            DrawingMode.Pen -> MarkupToolStyle(color = 0xFF155CBDL, width = 2.0, opacity = 1f)
            DrawingMode.Arrow -> MarkupToolStyle(color = 0xFFC62828L, width = 2.2, opacity = 1f, arrowStyle = PlanArrowStyle.END)
            DrawingMode.Line -> MarkupToolStyle(color = 0xFF155CBDL, width = 2.0, opacity = 1f, arrowStyle = PlanArrowStyle.NONE)
            DrawingMode.Rectangle -> MarkupToolStyle(color = 0xFF155CBDL, width = 2.0, opacity = 1f)
            DrawingMode.Text -> MarkupToolStyle(color = 0xFF111111L, width = 13.0, opacity = 1f)
            DrawingMode.Callout -> MarkupToolStyle(color = 0xFFC62828L, width = 13.0, opacity = 1f)
            DrawingMode.Dimension -> MarkupToolStyle(color = 0xFF00796BL, width = 2.0, opacity = 1f, arrowStyle = PlanArrowStyle.BOTH)
            DrawingMode.Cloud -> MarkupToolStyle(color = 0xFFC62828L, width = 2.2, opacity = 1f)
            DrawingMode.CloudCallout -> MarkupToolStyle(color = 0xFFC62828L, width = 13.0, opacity = 1f)
            DrawingMode.Photo, DrawingMode.DetailLink -> MarkupToolStyle(color = 0xFF155CBDL, width = 24.0, opacity = 1f)
            else -> MarkupToolStyle(color = 0xFF155CBDL, width = 2.0, opacity = 1f)
        }

        fun fromMark(mark: PlanMark): MarkupToolStyle {
            val defaultMode = mark.kind.toDrawingMode()
            val fallback = defaultFor(defaultMode)
            val rawColor = mark.color
            val (baseColor, effOpacity) = if (rawColor == null) {
                fallback.color to (if (mark.kind == PlanMarkKind.HIGHLIGHT) 0.40f * mark.opacity else mark.opacity)
            } else {
                val alphaByte = ((rawColor ushr 24) and 0xFFL).toInt()
                if (alphaByte in 1..254) {
                    (rawColor or 0xFF000000L) to ((alphaByte / 255f) * mark.opacity).coerceIn(0.05f, 1f)
                } else {
                    rawColor to mark.opacity
                }
            }
            return MarkupToolStyle(
                color = baseColor,
                width = mark.width,
                opacity = effOpacity.coerceIn(0.05f, 1f),
                dash = mark.dash,
                arrowStyle = mark.arrowStyle ?: fallback.arrowStyle,
                fillColor = mark.fillColor,
                fillOpacity = if (mark.fillColor != null) mark.fillOpacity else 0f,
            )
        }
    }
}

internal fun DrawingMode.supportsStyle(): Boolean =
    group == ToolGroup.MARKUP && this != DrawingMode.Symbol && this != DrawingMode.Eraser

internal fun PlanMarkKind.supportsStyle(): Boolean =
    this != PlanMarkKind.SYMBOL

internal fun PlanMarkKind.toDrawingMode(): DrawingMode = when (this) {
    PlanMarkKind.INK -> DrawingMode.Pen
    PlanMarkKind.HIGHLIGHT -> DrawingMode.Highlight
    PlanMarkKind.ARROW -> DrawingMode.Arrow
    PlanMarkKind.LINE -> DrawingMode.Line
    PlanMarkKind.RECTANGLE -> DrawingMode.Rectangle
    PlanMarkKind.TEXT -> DrawingMode.Text
    PlanMarkKind.SYMBOL -> DrawingMode.Symbol
    PlanMarkKind.CALLOUT -> DrawingMode.Callout
    PlanMarkKind.DIMENSION -> DrawingMode.Dimension
    PlanMarkKind.CLOUD -> DrawingMode.Cloud
    PlanMarkKind.CLOUD_CALLOUT -> DrawingMode.CloudCallout
    PlanMarkKind.PHOTO -> DrawingMode.Photo
    PlanMarkKind.DETAIL_LINK -> DrawingMode.DetailLink
}

internal fun PlanMarkKind.supportsDash(): Boolean =
    this == PlanMarkKind.LINE || this == PlanMarkKind.ARROW || this == PlanMarkKind.RECTANGLE ||
        this == PlanMarkKind.DIMENSION || this == PlanMarkKind.CLOUD || this == PlanMarkKind.CLOUD_CALLOUT

internal fun PlanMarkKind.supportsArrowStyle(): Boolean =
    this == PlanMarkKind.LINE || this == PlanMarkKind.ARROW || this == PlanMarkKind.DIMENSION

internal fun PlanMarkKind.supportsFill(): Boolean =
    this == PlanMarkKind.RECTANGLE || this == PlanMarkKind.TEXT || this == PlanMarkKind.CALLOUT ||
        this == PlanMarkKind.CLOUD || this == PlanMarkKind.CLOUD_CALLOUT || this == PlanMarkKind.DIMENSION

internal fun PlanMarkKind.isTextSized(): Boolean =
    this == PlanMarkKind.TEXT || this == PlanMarkKind.CALLOUT || this == PlanMarkKind.CLOUD_CALLOUT

/** The stroke widths offered first for this kind, coarse to fine. */
internal fun PlanMarkKind.widthPresets(): List<Double> = when {
    isTextSized() -> listOf(9.0, 11.0, 13.0, 16.0, 20.0, 26.0)
    this == PlanMarkKind.HIGHLIGHT -> listOf(6.0, 10.0, 12.0, 18.0, 24.0)
    this == PlanMarkKind.PHOTO || this == PlanMarkKind.DETAIL_LINK -> listOf(18.0, 24.0, 32.0, 42.0)
    else -> listOf(1.0, 2.0, 3.5, 5.0, 8.0)
}

/** The slider range for this kind's stroke width. */
internal fun PlanMarkKind.widthRange(): ClosedFloatingPointRange<Float> = when {
    isTextSized() -> 8f..32f
    this == PlanMarkKind.HIGHLIGHT -> 4f..32f
    this == PlanMarkKind.PHOTO || this == PlanMarkKind.DETAIL_LINK -> 14f..48f
    else -> 0.8f..12f
}

/** The next stroke width up this kind's presets, wrapping to the thinnest. One tap in the dock. */
internal fun PlanMark.nextStrokeWidth(): Double {
    val presets = kind.widthPresets()
    return presets.firstOrNull { it > width + 0.2 } ?: presets.first()
}

internal class MarkupStyleStore(private val prefs: SharedPreferences) {
    fun read(mode: DrawingMode): MarkupToolStyle {
        val base = MarkupToolStyle.defaultFor(mode)
        if (!mode.supportsStyle()) return base
        val prefix = "style/${mode.name}"
        val color = if (prefs.contains("$prefix/color")) prefs.getLong("$prefix/color", base.color) else base.color
        val width = if (prefs.contains("$prefix/width")) prefs.getFloat("$prefix/width", base.width.toFloat()).toDouble() else base.width
        val opacity = if (prefs.contains("$prefix/opacity")) prefs.getFloat("$prefix/opacity", base.opacity) else base.opacity
        val dashName = prefs.getString("$prefix/dash", null)
        val dash = PlanDashStyle.entries.firstOrNull { it.name == dashName } ?: base.dash
        val arrowName = prefs.getString("$prefix/arrow", null)
        val arrow = if (arrowName == null) base.arrowStyle else PlanArrowStyle.entries.firstOrNull { it.name == arrowName }
        val savedFillColor = if (prefs.contains("$prefix/fillColor")) prefs.getLong("$prefix/fillColor", 0L) else base.fillColor
        val savedFillOpacity = if (prefs.contains("$prefix/fillOpacity")) prefs.getFloat("$prefix/fillOpacity", base.fillOpacity) else base.fillOpacity
        val hasExplicitFill = if (prefs.contains("$prefix/hasFill")) {
            prefs.getBoolean("$prefix/hasFill", false)
        } else {
            // Migrate legacy installs where Callout/CloudCallout auto-saved an opaque white fill.
            val legacyWhiteDefault = (mode == DrawingMode.Callout || mode == DrawingMode.CloudCallout) &&
                savedFillColor != null && (savedFillColor and 0xFFFFFFL) == 0xFFFFFFL && savedFillOpacity >= 0.94f
            !legacyWhiteDefault && savedFillColor != null && savedFillOpacity > 0f
        }
        val fillColor = if (hasExplicitFill) savedFillColor else null
        val fillOpacity = if (hasExplicitFill) savedFillOpacity else 0f
        return MarkupToolStyle(
            color = color and 0xffff_ffffL,
            width = width.coerceIn(0.5, 1_000.0),
            opacity = opacity.coerceIn(0.05f, 1f),
            dash = dash,
            arrowStyle = arrow,
            fillColor = fillColor?.let { it and 0xffff_ffffL },
            fillOpacity = fillOpacity.coerceIn(0f, 1f),
        )
    }

    fun save(mode: DrawingMode, style: MarkupToolStyle) {
        if (!mode.supportsStyle()) return
        val prefix = "style/${mode.name}"
        val hasFill = style.fillColor != null && style.fillOpacity > 0f
        prefs.edit().apply {
            putLong("$prefix/color", style.color and 0xffff_ffffL)
            putFloat("$prefix/width", style.width.toFloat())
            putFloat("$prefix/opacity", style.opacity.coerceIn(0.05f, 1f))
            putString("$prefix/dash", style.dash.name)
            if (style.arrowStyle == null) remove("$prefix/arrow") else putString("$prefix/arrow", style.arrowStyle.name)
            putBoolean("$prefix/hasFill", hasFill)
            if (!hasFill) {
                remove("$prefix/fillColor")
                putFloat("$prefix/fillOpacity", 0f)
            } else {
                putLong("$prefix/fillColor", style.fillColor and 0xffff_ffffL)
                putFloat("$prefix/fillOpacity", style.fillOpacity.coerceIn(0f, 1f))
            }
            apply()
        }
    }
}

/** A named markup style, one tap from the tool dock: "Red Punch Cloud", "Blue Conduit Line". */
@Serializable
internal data class MarkupPreset(
    val id: String,
    val name: String,
    /** The tool the preset was made for; it is what the preset applies back onto. */
    val mode: DrawingMode,
    val style: MarkupToolStyle,
)

/**
 * The key-value seam over [SharedPreferences] the preset store uses, so the store itself runs on
 * the JVM in tests (a device preference is Android's job, not the store's logic).
 */
internal interface MarkupPresetPrefs {
    /** The stored preset list as JSON, or "" when nothing has been saved yet. */
    fun load(): String

    /** Persists [json] (called only when the stored list actually changed). */
    fun save(json: String)
}

internal class SharedPreferencesMarkupPresetPrefs(private val prefs: SharedPreferences) : MarkupPresetPrefs {
    override fun load(): String = prefs.getString(KEY, "").orEmpty()

    override fun save(json: String) {
        prefs.edit().putString(KEY, json).apply()
    }

    private companion object {
        const val KEY = "markup-presets"
    }
}

/**
 * The named presets behind the tool chest, stored once per device as JSON. A fresh install is
 * seeded with the four construction defaults (see [MarkupPresetStore.defaults]), and saving the
 * first user preset keeps them.
 */
internal class MarkupPresetStore(private val prefs: MarkupPresetPrefs) {
    /** Every preset, defaults first, in the order they were added. */
    fun list(): List<MarkupPreset> {
        val raw = prefs.load()
        if (raw.isBlank()) {
            val seeded = defaults()
            persist(seeded)
            return seeded
        }
        return runCatching { PRESET_JSON.decodeFromString<List<MarkupPreset>>(raw) }
            .getOrElse { emptyList() }
            .filter { it.name.isNotBlank() }
    }

    /** Adds [preset], replacing any earlier preset with the same id. */
    fun save(preset: MarkupPreset) {
        val next = list().filterNot { it.id == preset.id } + preset
        persist(next)
    }

    fun delete(id: String) {
        persist(list().filterNot { it.id == id })
    }

    private fun persist(presets: List<MarkupPreset>) {
        prefs.save(PRESET_JSON.encodeToString(presets))
    }

    companion object {
        private val PRESET_JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        /** A new id for a preset about to be saved. */
        fun newPresetId(): String = com.thedirepack.constructioncalc.core.model.newId()

        /** The four presets a new install starts with, in dock order. */
        fun defaults(): List<MarkupPreset> = listOf(
            MarkupPreset(
                id = "preset-red-punch-cloud",
                name = "Red Punch Cloud",
                mode = DrawingMode.Cloud,
                style = MarkupToolStyle(color = 0xFFC62828L, width = 2.2, opacity = 1f, dash = PlanDashStyle.SOLID),
            ),
            MarkupPreset(
                id = "preset-yellow-highlight",
                name = "Yellow Highlight",
                mode = DrawingMode.Highlight,
                style = MarkupToolStyle(color = 0xFFFFE43CL, width = 12.0, opacity = 0.40f),
            ),
            MarkupPreset(
                id = "preset-blue-conduit-line",
                name = "Blue Conduit Line",
                mode = DrawingMode.Line,
                style = MarkupToolStyle(color = 0xFF155CBDL, width = 2.0, opacity = 1f, arrowStyle = PlanArrowStyle.NONE),
            ),
            MarkupPreset(
                id = "preset-green-verified-callout",
                name = "Green Verified Callout",
                mode = DrawingMode.Callout,
                style = MarkupToolStyle(
                    color = 0xFF2E7D32L,
                    width = 13.0,
                    opacity = 1f,
                    fillColor = 0xFFFFFFFFL,
                    fillOpacity = 0.90f,
                ),
            ),
        )
    }
}

/**
 * Which markups stay on the canvas, as layers: kinds, statuses and a tag can be hidden, and
 * everything else still draws. Held by the editor's ViewModel so a rotation keeps the layers the
 * way the user left them.
 */
internal data class MarkupVisibilityFilter(
    val hiddenKinds: Set<PlanMarkKind> = emptySet(),
    val hiddenStatuses: Set<PlanMarkStatus> = emptySet(),
    /** When set, only markups tagged with this circuit or area (either tag, ignored case) draw. */
    val tagFilter: String = "",
    /** When true, marks excluded by an active filter render dimmed instead of hidden. */
    val dimNonMatching: Boolean = false,
) {
    val isActive: Boolean
        get() = hiddenKinds.isNotEmpty() || hiddenStatuses.isNotEmpty() || tagFilter.isNotBlank()

    /** True when [mark] is excluded by this filter. */
    fun hides(mark: PlanMark): Boolean =
        mark.kind in hiddenKinds || mark.status in hiddenStatuses ||
            (tagFilter.isNotBlank() && !tagged(mark, tagFilter))

    /** The marks of [marks] that match this filter, in their original order. */
    fun apply(marks: List<PlanMark>): List<PlanMark> = marks.filterNot(::hides)

    /**
     * IDs of marks in [marks] that should be rendered dimmed on the canvas: non-empty only when
     * [dimNonMatching] and [isActive] are both true.
     */
    fun dimmedIds(marks: List<PlanMark>): Set<String> =
        if (!dimNonMatching || !isActive) emptySet()
        else marks.asSequence().filter(::hides).map { it.id }.toCollection(LinkedHashSet())

    /** Partitions [marks] into matching marks and IDs of marks that should render dimmed. */
    fun partition(marks: List<PlanMark>): Pair<List<PlanMark>, Set<String>> =
        apply(marks) to dimmedIds(marks)

    fun toggleKind(kind: PlanMarkKind): MarkupVisibilityFilter =
        copy(hiddenKinds = hiddenKinds.toggle(kind))

    fun toggleStatus(status: PlanMarkStatus): MarkupVisibilityFilter =
        copy(hiddenStatuses = hiddenStatuses.toggle(status))

    fun withTagFilter(tag: String): MarkupVisibilityFilter = copy(tagFilter = tag.trim().take(80))

    fun withDimNonMatching(dim: Boolean): MarkupVisibilityFilter = copy(dimNonMatching = dim)

    private fun <T> Set<T>.toggle(value: T): Set<T> = if (value in this) this - value else this + value

    private fun tagged(mark: PlanMark, tag: String): Boolean =
        mark.circuitTag.contains(tag.trim(), ignoreCase = true) || mark.areaTag.contains(tag.trim(), ignoreCase = true)
}
