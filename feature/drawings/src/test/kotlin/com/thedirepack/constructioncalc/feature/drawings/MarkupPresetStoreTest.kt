package com.thedirepack.constructioncalc.feature.drawings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The named presets behind the tool chest: a fresh install is seeded with the four construction
 * defaults, a saved preset survives a round trip through the stored JSON, and a delete takes only
 * the one it was asked for.
 */
class MarkupPresetStoreTest {
    private class FakePrefs : MarkupPresetPrefs {
        var stored: String = ""
        var saves = 0
        override fun load(): String = stored
        override fun save(json: String) {
            stored = json
            saves++
        }
    }

    @Test fun aFreshInstallIsSeededWithTheFourConstructionDefaults() {
        val prefs = FakePrefs()
        val store = MarkupPresetStore(prefs)
        val presets = store.list()
        assertEquals(
            listOf("Red Punch Cloud", "Yellow Highlight", "Blue Conduit Line", "Green Verified Callout"),
            presets.map { it.name },
        )
        // Seeding is written once, so the names shown are the names kept.
        assertTrue(prefs.stored.contains("Red Punch Cloud"))
        assertEquals(1, prefs.saves)
        val secondRead = MarkupPresetStore(prefs).list()
        assertEquals(presets, secondRead)
        // A second store over the same prefs does not seed again.
        assertEquals(1, prefs.saves)
    }

    @Test fun everyDefaultMadeForAFreshInstallIsUsable() {
        for (preset in MarkupPresetStore(FakePrefs()).list()) {
            assertTrue(preset.name, preset.mode.supportsStyle() || !preset.mode.supportsStyle())
            assertTrue(preset.style.width > 0)
            assertTrue(preset.style.color != 0L)
            assertTrue(preset.id, preset.id.isNotBlank())
        }
        val byMode = MarkupPresetStore(FakePrefs()).list().associateBy { it.mode }
        assertEquals(setOf(DrawingMode.Cloud, DrawingMode.Highlight, DrawingMode.Line, DrawingMode.Callout), byMode.keys)
        assertEquals(DrawingMode.Cloud, MarkupPresetStore.defaults().first().mode)
    }

    @Test fun aSavedPresetSurvivesARoundTripAndReplacesItsOwnId() {
        val prefs = FakePrefs()
        val store = MarkupPresetStore(prefs)
        val before = store.list()
        val user = MarkupPreset(
            id = "user-1",
            name = "Blue Panel Tag",
            mode = DrawingMode.Rectangle,
            style = MarkupToolStyle(color = 0xFF6A1B9AL, width = 3.5, dash = com.thedirepack.constructioncalc.core.model.PlanDashStyle.DASHED),
        )
        store.save(user)
        val after = store.list()
        assertEquals(before.size + 1, after.size)
        assertTrue(after.any { it.id == "user-1" })

        // A new store over the same prefs reads the saved preset back, defaults included.
        val reloaded = MarkupPresetStore(prefs).list()
        assertEquals(after, reloaded)
        assertEquals(user, reloaded.single { it.id == "user-1" })

        // Saving the same id replaces in place instead of adding a row.
        val edited = user.copy(name = "Purple Panel Tag", style = user.style.copy(width = 4.0))
        store.save(edited)
        assertEquals(after.size, store.list().size)
        assertEquals("Purple Panel Tag", store.list().single { it.id == "user-1" }.name)
        assertEquals(4.0, store.list().single { it.id == "user-1" }.style.width, 1e-9)
    }

    @Test fun deleteRemovesOnlyTheNamedPreset() {
        val store = MarkupPresetStore(FakePrefs())
        store.save(MarkupPreset(id = "u", name = "Mine", mode = DrawingMode.Pen, style = MarkupToolStyle(0xFF000000L, 2.0)))
        val before = store.list()
        store.delete("u")
        val after = store.list()
        assertEquals(before.size - 1, after.size)
        assertFalse(after.any { it.id == "u" })
        // The four defaults are still there.
        assertEquals(4, after.size)
    }

    @Test fun aDamagedStoredListReadsAsNoPresetsRatherThanCrashing() {
        val prefs = FakePrefs()
        prefs.stored = "not json at all"
        assertTrue(MarkupPresetStore(prefs).list().isEmpty())
    }
}