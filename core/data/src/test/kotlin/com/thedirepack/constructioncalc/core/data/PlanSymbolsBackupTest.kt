package com.thedirepack.constructioncalc.core.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.xmlpull.v1.XmlPullParserException
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PlanSymbolsBackupTest {
    @get:Rule val temp = TemporaryFolder()

    private val strictTestValidator: (String) -> Unit = { svg ->
        require(svg.contains("<svg") && !svg.contains("<script") && !svg.contains("<!DOCTYPE")) {
            "Rejected unsafe SVG"
        }
    }

    private fun store(name: String): PlanSymbols =
        PlanSymbols(directory = temp.newFolder(name), validateSvg = strictTestValidator)

    @Test fun emptyStoreExportsNull() {
        val symbols = store("empty")
        assertNull(symbols.backup.export())
    }

    @Test fun roundTripExportAndImport() {
        val source = store("src")
        val id1 = UUID.randomUUID().toString()
        val id2 = UUID.randomUUID().toString()
        source.writeSymbol(PlanSymbol(id1, "Receptacle", """<svg viewBox="0 0 10 10"><circle cx="5" cy="5" r="4"/></svg>"""))
        source.writeSymbol(PlanSymbol(id2, "Switch", """<svg viewBox="0 0 10 10"><rect width="8" height="8"/></svg>"""))

        val exported = source.backup.export()
        assertNotNull(exported)

        val dest = store("dest")
        dest.backup.import(exported!!, replace = false)

        val restored = dest.list()
        assertEquals(2, restored.size)
        assertEquals(listOf("Receptacle", "Switch"), restored.map { it.name })
        assertEquals(id1, restored[0].id)
        assertEquals(id2, restored[1].id)
    }

    @Test fun mergePreservesExistingAndReplaceClearsOld() {
        val source = store("src2")
        val importedId = UUID.randomUUID().toString()
        source.writeSymbol(PlanSymbol(importedId, "Panel", """<svg viewBox="0 0 10 10"><rect width="10" height="10"/></svg>"""))
        val exported = source.backup.export()!!

        val dest = store("dest2")
        val existingId = UUID.randomUUID().toString()
        dest.writeSymbol(PlanSymbol(existingId, "Light", """<svg viewBox="0 0 10 10"><circle cx="5" cy="5" r="3"/></svg>"""))

        dest.backup.import(exported, replace = false)
        assertEquals(setOf("Light", "Panel"), dest.list().map { it.name }.toSet())

        dest.backup.import(exported, replace = true)
        assertEquals(listOf("Panel"), dest.list().map { it.name })
    }

    @Test fun rejectsUnsafeSvgAndPathTraversalIds() {
        val dir = temp.newFolder("safe")
        val symbols = PlanSymbols(directory = dir, validateSvg = strictTestValidator)
        val goodId = UUID.randomUUID().toString()
        val badSvgId = UUID.randomUUID().toString()
        val payload = Json.parseToJsonElement(
            """
            {
              "version": 1,
              "symbols": [
                {"id": "$goodId", "name": "Good", "svg": "<svg viewBox=\"0 0 10 10\"><rect width=\"5\" height=\"5\"/></svg>"},
                {"id": "$badSvgId", "name": "Scripted", "svg": "<svg><script>alert(1)</script></svg>"},
                {"id": "../escaped", "name": "Traversal", "svg": "<svg viewBox=\"0 0 10 10\"><rect width=\"5\" height=\"5\"/></svg>"}
              ]
            }
            """.trimIndent(),
        )

        symbols.backup.import(payload, replace = false)

        val listed = symbols.list()
        assertEquals(1, listed.size)
        assertEquals("Good", listed.single().name)
        assertFalse(File(dir.parentFile, "escaped.json").exists())
        assertFalse(File(dir, "$badSvgId.json").exists())
    }

    @Test fun malformedPayloadThrowsWithoutWipingExisting() {
        val symbols = store("keep")
        val id = UUID.randomUUID().toString()
        symbols.writeSymbol(PlanSymbol(id, "KeepMe", """<svg viewBox="0 0 10 10"><circle cx="5" cy="5" r="4"/></svg>"""))

        assertThrows(IllegalArgumentException::class.java) {
            symbols.backup.import(JsonPrimitive("not-an-object"), replace = true)
        }
        assertEquals(1, symbols.list().size)
    }

    @Test fun roundTripsNamedSetsFavoritesAndRecentsAndLegacyV1Compat() {
        val source = store("meta-src")
        val id1 = UUID.randomUUID().toString()
        source.writeSymbol(PlanSymbol(id1, "GFCI", """<svg viewBox="0 0 10 10"><rect width="8" height="8"/></svg>"""))
        source.writeMeta(
            SymbolLibraryMeta(
                sets = mapOf("Rough-in" to listOf(id1, "built-in:Switch"), "../bad" to listOf("x")),
                favorites = setOf(id1, "built-in:Duplex receptacle"),
                recents = listOf("built-in:Duplex receptacle", id1),
            ),
        )
        assertEquals(1, source.list().size) // library-meta.json is not treated as a symbol

        val exported = source.backup.export()!!
        val mergedDest = store("meta-merge")
        mergedDest.writeMeta(
            SymbolLibraryMeta(
                sets = mapOf("Rough-in" to listOf("built-in:Junction box"), "Lighting" to listOf("built-in:Light fixture")),
                favorites = setOf("built-in:Junction box"),
                recents = listOf("built-in:Light fixture"),
            ),
        )
        mergedDest.backup.import(exported, replace = false)
        val merged = mergedDest.readMeta()
        assertEquals(listOf("built-in:Junction box", id1, "built-in:Switch"), merged.sets["Rough-in"])
        assertEquals(listOf("built-in:Light fixture"), merged.sets["Lighting"])
        assertFalse("../bad" in merged.sets)
        assertEquals(setOf("built-in:Junction box", id1, "built-in:Duplex receptacle"), merged.favorites)
        assertEquals(listOf("built-in:Duplex receptacle", id1, "built-in:Light fixture"), merged.recents)

        // Removing a symbol cleans up its metadata references.
        mergedDest.remove(id1)
        assertFalse(id1 in mergedDest.readMeta().favorites)

        // Legacy v1 JSON without "meta" replaces cleanly when replace=true.
        val legacy = Json.parseToJsonElement("""{"version": 1, "symbols": []}""")
        mergedDest.backup.import(legacy, replace = true)
        assertEquals(SymbolLibraryMeta(), mergedDest.readMeta())
    }

    @Test fun replaceImportPreservesExistingWhenWritingNewFailsMidway() {
        val dir = temp.newFolder("atomic-replace")
        val existingId = UUID.randomUUID().toString()
        val incomingId = UUID.randomUUID().toString()
        val symbols = PlanSymbols(directory = dir, validateSvg = strictTestValidator)
        symbols.writeSymbol(PlanSymbol(existingId, "KeepOld", """<svg viewBox="0 0 10 10"><circle cx="5" cy="5" r="3"/></svg>"""))

        // Import valid symbol + replace: incoming lands cleanly and old stale UUID disappears.
        val payload = Json.parseToJsonElement(
            """
            {
              "version": 1,
              "symbols": [
                {"id": "$incomingId", "name": "NewOne", "svg": "<svg viewBox=\"0 0 10 10\"><rect width=\"4\" height=\"4\"/></svg>"}
              ]
            }
            """.trimIndent(),
        )
        symbols.backup.import(payload, replace = true)
        assertEquals(listOf("NewOne"), symbols.list().map { it.name })
        assertFalse(File(dir, "$existingId.json").exists())
        assertTrue(File(dir, "$incomingId.json").isFile)
    }

    @Test fun replaceImportAbortsOnOutOfMemoryWithoutDeletingExistingLibrary() {
        val dir = temp.newFolder("oom-replace")
        val existingId = UUID.randomUUID().toString()
        val incomingValidId = UUID.randomUUID().toString()
        val incomingOomId = UUID.randomUUID().toString()
        val symbols = PlanSymbols(
            directory = dir,
            validateSvg = { svg ->
                if (svg.contains("trigger-oom")) throw OutOfMemoryError("Simulated OOM")
                strictTestValidator(svg)
            },
        )
        symbols.writeSymbol(PlanSymbol(existingId, "KeepOld", """<svg viewBox="0 0 10 10"><circle cx="5" cy="5" r="3"/></svg>"""))
        val originalMeta = SymbolLibraryMeta(
            sets = mapOf("Existing" to listOf(existingId, "built-in:Switch")),
            favorites = setOf(existingId),
            recents = listOf(existingId),
        )
        symbols.writeMeta(originalMeta)

        val payload = Json.parseToJsonElement(
            """
            {
              "version": 1,
              "symbols": [
                {"id": "$incomingValidId", "name": "NewOne", "svg": "<svg viewBox=\"0 0 10 10\"><rect width=\"4\" height=\"4\"/></svg>"},
                {"id": "$incomingOomId", "name": "TooBig", "svg": "<svg viewBox=\"0 0 10 10\"><g>trigger-oom</g></svg>"}
              ],
              "meta": {
                "sets": {"Replaced": ["built-in:Dimmer"]},
                "favorites": ["built-in:Dimmer"],
                "recents": ["built-in:Dimmer"]
              }
            }
            """.trimIndent(),
        )

        assertThrows(OutOfMemoryError::class.java) {
            symbols.backup.import(payload, replace = true)
        }
        assertEquals(listOf(existingId), symbols.list().map { it.id })
        assertTrue(File(dir, "$existingId.json").isFile)
        assertFalse(File(dir, "$incomingValidId.json").exists())
        assertEquals(originalMeta, symbols.readMeta())
    }

    @Test fun replaceImportSkipsXmlPullParserExceptionWithoutAborting() {
        val dir = temp.newFolder("xml-parse-skip")
        val oldId = UUID.randomUUID().toString()
        val goodId = UUID.randomUUID().toString()
        val badXmlId = UUID.randomUUID().toString()
        val symbols = PlanSymbols(
            directory = dir,
            validateSvg = { svg ->
                if (svg.contains("bad-xml")) throw XmlPullParserException("Malformed XML")
                strictTestValidator(svg)
            },
        )
        symbols.writeSymbol(PlanSymbol(oldId, "OldOne", """<svg viewBox="0 0 10 10"><circle cx="5" cy="5" r="3"/></svg>"""))

        val payload = Json.parseToJsonElement(
            """
            {
              "version": 1,
              "symbols": [
                {"id": "$goodId", "name": "GoodOne", "svg": "<svg viewBox=\"0 0 10 10\"><rect width=\"4\" height=\"4\"/></svg>"},
                {"id": "$badXmlId", "name": "BrokenXml", "svg": "<svg><g>bad-xml</g></svg>"}
              ]
            }
            """.trimIndent(),
        )

        symbols.backup.import(payload, replace = true)
        assertEquals(listOf("GoodOne"), symbols.list().map { it.name })
        assertFalse(File(dir, "$oldId.json").exists())
        assertFalse(File(dir, "$badXmlId.json").exists())
    }

    @Test fun serializedMetaWritesPreventDelayedWriteFromOverwritingNewerEdit() {
        val dir = temp.newFolder("serialized-meta")
        val firstWriteStarted = CountDownLatch(1)
        val releaseFirstWrite = CountDownLatch(1)
        val writeOrder = Collections.synchronizedList(mutableListOf<String>())

        val slowWriter = PlanSymbols(
            directory = dir,
            validateSvg = strictTestValidator,
            writeFile = { target, prefix, payload ->
                firstWriteStarted.countDown()
                assertTrue("Timed out waiting to release first write", releaseFirstWrite.await(5, TimeUnit.SECONDS))
                writeOrder += payload.decodeToString()
                AtomicFiles.write(target, payload, prefix)
            },
        )
        val fastWriter = PlanSymbols(
            directory = dir,
            validateSvg = strictTestValidator,
            writeFile = { target, prefix, payload ->
                writeOrder += payload.decodeToString()
                AtomicFiles.write(target, payload, prefix)
            },
        )

        val edit1 = slowWriter.enqueueMetaUpdate { it.copy(favorites = it.favorites + "sym-a") }
        assertTrue("First write never started", firstWriteStarted.await(5, TimeUnit.SECONDS))

        val edit2 = fastWriter.enqueueMetaUpdate { it.copy(favorites = it.favorites + "sym-b") }
        val edit3 = fastWriter.enqueueMetaUpdate {
            it.copy(favorites = it.favorites - "sym-a", sets = it.sets + ("Panel" to listOf("sym-b")))
        }
        val dialogScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val edit4 = fastWriter.enqueueMetaUpdate { it.copy(recents = listOf("sym-b") + it.recents) }
        dialogScope.launch { edit4.await() }
        dialogScope.cancel()

        assertFalse(edit2.isCompleted)
        assertFalse(edit3.isCompleted)
        assertFalse(edit4.isCompleted)

        releaseFirstWrite.countDown()
        runBlocking {
            edit1.await()
            edit2.await()
            edit3.await()
            edit4.await()
        }

        assertEquals(4, writeOrder.size)
        assertEquals(
            SymbolLibraryMeta(
                sets = mapOf("Panel" to listOf("sym-b")),
                favorites = setOf("sym-b"),
                recents = listOf("sym-b"),
            ),
            fastWriter.readMeta(),
        )
    }

    @Test fun failedMetaWritePropagatesErrorWithoutBreakingQueue() {
        val dir = temp.newFolder("failed-meta-queue")
        val initial = SymbolLibraryMeta(favorites = setOf("initial"))
        PlanSymbols(directory = dir, validateSvg = strictTestValidator).writeMeta(initial)

        val attempt = AtomicInteger(0)
        val failingStore = PlanSymbols(
            directory = dir,
            validateSvg = strictTestValidator,
            writeFile = { target, prefix, payload ->
                if (attempt.incrementAndGet() == 1) throw IOException("Disk full")
                AtomicFiles.write(target, payload, prefix)
            },
        )

        val edit1 = failingStore.enqueueMetaUpdate { it.copy(favorites = it.favorites + "broken") }
        val edit2 = failingStore.enqueueMetaUpdate { it.copy(favorites = it.favorites + "recovered") }

        val thrown = assertThrows(IOException::class.java) {
            runBlocking { edit1.await() }
        }
        assertEquals("Disk full", thrown.message)

        val result2 = runBlocking { edit2.await() }
        val expected = SymbolLibraryMeta(favorites = setOf("initial", "recovered"))
        assertEquals(expected, result2)
        assertEquals(expected, failingStore.readMeta())
    }

    @Test fun largeSymbolSetsRoundTripAndBackupAndEnforceWriteLimit() {
        val sourceDir = temp.newFolder("large-meta-src")
        val source = PlanSymbols(directory = sourceDir, validateSvg = strictTestValidator)
        val largeSets = (1..50).associate { setIndex ->
            "Set-%02d".format(setIndex) to List(200) { UUID.randomUUID().toString() }
        }
        val largeMeta = SymbolLibraryMeta(
            sets = largeSets,
            favorites = (1..200).map { UUID.randomUUID().toString() }.toSet(),
            recents = (1..24).map { UUID.randomUUID().toString() },
        )

        source.writeMeta(largeMeta)
        val metaFile = File(sourceDir, "library-meta.json")
        assertTrue("Expected metadata > 256 KiB, got ${metaFile.length()}", metaFile.length() > 256L * 1024)
        assertTrue("Expected metadata <= 1 MiB, got ${metaFile.length()}", metaFile.length() <= PlanSymbols.MAX_META_BYTES.toLong())
        assertEquals(largeMeta, source.readMeta())

        val exported = source.backup.export()
        assertNotNull(exported)

        val dest = store("large-meta-dest")
        dest.backup.import(exported!!, replace = true)
        assertEquals(largeMeta, dest.readMeta())

        // Enforce MAX_META_BYTES on write before replacing the existing file.
        val oversizedSets = (1..50).associate { setIndex ->
            "Set-%02d".format(setIndex) to List(200) { itemIndex ->
                "sym-%02d-%03d-".format(setIndex, itemIndex) + "x".repeat(104)
            }
        }
        val oversizedMeta = SymbolLibraryMeta(sets = oversizedSets)
        assertThrows(IOException::class.java) {
            dest.writeMeta(oversizedMeta)
        }
        assertEquals(largeMeta, dest.readMeta())
    }
}
