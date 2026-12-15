package com.thedirepack.constructioncalc.feature.drawings

import com.thedirepack.constructioncalc.core.data.PlanSymbol
import com.thedirepack.constructioncalc.core.model.PlanDrawing
import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.thedirepack.constructioncalc.core.model.PlanMarkStatus
import com.thedirepack.constructioncalc.core.model.PlanPoint
import com.thedirepack.constructioncalc.core.model.Project
import com.thedirepack.constructioncalc.core.model.newId
import com.thedirepack.constructioncalc.feature.drawings.recognition.DetectorConfig
import com.thedirepack.constructioncalc.feature.drawings.recognition.DetectorStatus
import com.thedirepack.constructioncalc.feature.drawings.recognition.NotInstalledDetector
import com.thedirepack.constructioncalc.feature.drawings.recognition.PageRasterSource
import com.thedirepack.constructioncalc.feature.drawings.recognition.PixelBox
import com.thedirepack.constructioncalc.feature.drawings.recognition.RawDetection
import com.thedirepack.constructioncalc.feature.drawings.recognition.SymbolDetector
import com.thedirepack.constructioncalc.feature.drawings.recognition.TileGrid
import com.thedirepack.constructioncalc.feature.drawings.recognition.TileImage
import com.thedirepack.constructioncalc.feature.drawings.recognition.TileSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The editor's retained state: what must survive a rotation, what must be dropped when the editor
 * is truly gone, and where an undo snapshot is taken from.
 */
class DrawingEditorViewModelTest {
    private val sha = "a".repeat(64)
    private val photoSha = "b".repeat(64)

    private fun drawing(marks: List<PlanMark> = emptyList(), id: String = "d1") =
        PlanDrawing(id = id, name = "E1.pdf", sha256 = sha, marks = marks)

    private fun mark(photoSha256: String? = null) =
        PlanMark(id = newId(), page = 0, kind = PlanMarkKind.PHOTO, points = listOf(PlanPoint(1.0, 2.0)), photoSha256 = photoSha256)

    /** What Composition does on every recomposition (a rotation included): re-bind the live drawing. */
    private fun bind(vm: DrawingEditorViewModel, drawing: PlanDrawing) {
        vm.bindDrawing(drawing)
    }

    /** Lets a test say "the editor is really gone" the way the framework says it. */
    private class TestableEditorViewModel : DrawingEditorViewModel() {
        fun die() = onCleared()
    }

    @Test fun historySurvivesBeingReAskedAfterARotation() {
        val vm = DrawingEditorViewModel()
        val first = drawing()
        bind(vm, first)
        vm.editDrawing(first, { it.copy(name = "edited") }, onChange = { _ -> })

        // A rotation re-creates the composable and re-binds the same drawing: history is still there.
        val edited = drawing().copy(name = "edited")
        bind(vm, edited)
        assertTrue(vm.history.value.canUndo)
        val (restored, _) = vm.undo(edited)!!
        assertEquals("E1.pdf", restored.name)
        bind(vm, restored)
        assertFalse(vm.history.value.canUndo)
        assertTrue(vm.history.value.canRedo)

        val (redone, _) = vm.redo(restored)!!
        assertEquals("edited", redone.name)
    }

    @Test fun anEditSnapshotsTheLiveDrawingSoARunsMarksAreNeverWiped() {
        // A run lands a mark while the editor is open; the user then edits something else. The
        // snapshot for that edit is the live drawing, mark included, so undoing it brings the run's
        // mark back instead of resurrecting a drawing without it.
        val vm = DrawingEditorViewModel()
        val started = drawing()
        var current = started
        val onChange: ((PlanDrawing) -> PlanDrawing) -> Unit = { change ->
            val next = change(current)
            current = next
            bind(vm, next)
        }

        onChange { it.copy(marks = it.marks + mark()) }
        val withRunMark = current
        assertTrue("The run's mark is live", withRunMark.marks.isNotEmpty())

        vm.editDrawing(withRunMark, { it.copy(name = "edited") }, onChange)
        val (restored, _) = vm.undo(current)!!
        assertEquals("Undo returns to the drawing with the run's mark", withRunMark.marks, restored.marks)
        assertEquals("E1.pdf", restored.name)
    }

    @Test fun photoLeasesFollowHistoryAndReleaseWhenTheEditorDies() {
        val vm = TestableEditorViewModel()
        val marked = drawing(marks = listOf(mark(photoSha)))
        bind(vm, marked)
        vm.editDrawing(marked, { it.copy(marks = it.marks + mark(photoSha)) }, onChange = { _ -> })

        assertTrue("The lease protects the photo still reachable through undo", vm.leasedPhotoHashes.value.contains(photoSha))

        vm.die()
        assertTrue("The editor is gone for good, so nothing is leased", vm.leasedPhotoHashes.value.isEmpty())
    }

    @Test fun symbolSelectionSurvivesAndTheSavedSymbolOnlyFillsAnEmptySlot() {
        val vm = DrawingEditorViewModel()
        assertNull(vm.symbol.value)
        vm.restoreSymbol(null)
        assertNull(vm.symbol.value)

        val imported = SymbolChoice.Imported(PlanSymbol(id = "s1", name = "Fixture", svg = "<svg/>"))
        vm.selectSymbol(imported)
        vm.restoreSymbol(null)
        assertEquals(imported, vm.symbol.value)
    }

    @Test fun theCopiedMarkupSurvivesRotationAndCanBeCleared() {
        // Rotation keeps the ViewModel, so the copy lives across it: pasting after a page switch
        // is the whole point of holding it here rather than in the composable.
        val vm = DrawingEditorViewModel()
        assertNull(vm.copiedMark.value)
        val copied = mark(photoSha)
        vm.copyMarkToClipboard(copied)
        assertEquals(copied, vm.copiedMark.value)
        vm.clearMarkClipboard()
        assertNull(vm.copiedMark.value)
    }

    @Test fun visibilityLayersSurviveRotationUntilTheUserChangesThem() {
        val vm = DrawingEditorViewModel()
        assertEquals(MarkupVisibilityFilter(), vm.visibilityFilter.value)
        vm.setVisibilityFilter(MarkupVisibilityFilter(hiddenKinds = setOf(PlanMarkKind.PHOTO)))
        // The same instance is what a re-created composable reads after a rotation.
        assertTrue(PlanMarkKind.PHOTO in vm.visibilityFilter.value.hiddenKinds)
        vm.setVisibilityFilter(MarkupVisibilityFilter())
        assertFalse(vm.visibilityFilter.value.isActive)
    }

    @Test fun recognitionRefusesToStartWithoutAReadyDetector() {
        val vm = DrawingEditorViewModel()
        val started = drawing()
        bind(vm, started)
        vm.startRecognition(
            request = RecognitionRequest.ThisPage,
            page = 0,
            detector = NotInstalledDetector,
            drawing = { started },
            project = { Project.create("Project", now = 1L).copy(drawings = listOf(started)) },
            fileFor = { File("missing.pdf") },
            onChange = {},
            onChangeDrawing = { _, _ -> },
            onMessage = {},
            onFound = {},
        )
        assertFalse(vm.recognizing.value)
        assertFalse("Nothing to undo: the run never started", vm.history.value.canUndo)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun recognitionKeepsRunningWhileTheEditorRecomposesAndOneUndoRemovesItsMarks() {
        val dispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
            runTest(dispatcher) {
                val vm = DrawingEditorViewModel()
                val current = AtomicReference(drawing())
                bind(vm, current.get())
                val messages = CopyOnWriteArrayList<String>()
                val foundProposed = AtomicInteger(0)

                val startedDetect = CountDownLatch(1)
                val releaseDetect = CountDownLatch(1)
                vm.startRecognition(
                    request = RecognitionRequest.ThisPage,
                    page = 0,
                    detector = GlyphDetector(onDetect = {
                        startedDetect.countDown()
                        releaseDetect.await(5, TimeUnit.SECONDS)
                    }),
                    drawing = { current.get() },
                    project = { Project.create("Project", now = 1L).copy(drawings = listOf(current.get())) },
                    fileFor = { File("missing.pdf") },
                    onChange = { change -> current.updateAndGet(change) },
                    onChangeDrawing = { _, _ -> },
                    onMessage = { messages += it },
                    onFound = { proposed -> foundProposed.set(proposed) },
                    openSource = { GlyphPages() },
                )
                assertTrue("Recognition entered detector", startedDetect.await(5, TimeUnit.SECONDS))
                // A rotation re-binds the drawing mid-run; the run, its progress and its snapshot stand.
                bind(vm, current.get())
                assertTrue(vm.recognizing.value)
                releaseDetect.countDown()
                awaitOnRealTime { vm.recognizing.first { !it } }

                assertEquals(1, current.get().marks.size)
                assertEquals(1, foundProposed.get())
                assertTrue(messages.isNotEmpty())
                assertTrue("The pre-run snapshot is still undoable", vm.history.value.canUndo)

                val (restored, _) = vm.undo(current.get())!!
                assertTrue("One undo removes this run's marks", restored.marks.isEmpty())
                assertFalse(vm.recognizing.value)
                assertNull(vm.recognition.value)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun stoppingARunKeepsItsStateTidy() {
        val dispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
            runTest(dispatcher) {
                val vm = DrawingEditorViewModel()
                val started = drawing()
                var current = started
                bind(vm, current)
                // Cancelled before any page finishes: the job, its progress and its snapshot all reset.
                vm.startRecognition(
                    request = RecognitionRequest.ThisPage,
                    page = 0,
                    detector = GlyphDetector(onDetect = { vm.cancelRecognition() }),
                    drawing = { current },
                    project = { Project.create("Project", now = 1L).copy(drawings = listOf(current)) },
                    fileFor = { File("missing.pdf") },
                    onChange = { change -> current = change(current) },
                    onChangeDrawing = { _, _ -> },
                    onMessage = {},
                    onFound = {},
                    openSource = { GlyphPages() },
                )
                awaitOnRealTime { vm.recognizing.first { !it } }

                assertFalse(vm.recognizing.value)
                assertNull(vm.recognition.value)
                assertTrue(vm.history.value.canUndo)
                val (restored, _) = vm.undo(current)!!
                assertTrue("Stopping keeps what was found; nothing was found yet", restored.marks.isEmpty())
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}

/** One solid duplex square on one page, rendered at the detector's native resolution. */
private class GlyphPages : PageRasterSource {
    override val pageCount: Int get() = 1
    override fun pageSize(page: Int): Pair<Double, Double> = 600.0 to 400.0

    override fun render(page: Int, grid: TileGrid, tile: TileSpec): TileImage {
        val pixels = IntArray(tile.width * tile.height) { 0xffffffff.toInt() }
        val x0 = ((40.0 - grid.region.left) * grid.scale).toInt() - tile.pxLeft
        val y0 = ((40.0 - grid.region.top) * grid.scale).toInt() - tile.pxTop
        val side = maxOf(4, (12.0 * grid.scale).toInt())
        for (y in y0 until y0 + side) {
            for (x in x0 until x0 + side) {
                if (x in 0 until tile.width && y in 0 until tile.height) pixels[y * tile.width + x] = 0xff800000.toInt()
            }
        }
        return TileImage(tile.width, tile.height, pixels)
    }
}

/** Finds solid blobs and names them; can pause or stop the run from inside the first inference. */
private class GlyphDetector(private val onDetect: () -> Unit = {}) : SymbolDetector {
    override val status = DetectorStatus.Ready("test")
    override val config = DetectorConfig(dpi = 144f, tileSizePx = 128, overlapPx = 32, minConfidence = 0.3f)
    override val manifest = null

    override fun detect(tile: TileImage): List<RawDetection> {
        onDetect()
        val seen = BooleanArray(tile.pixels.size)
        val out = mutableListOf<RawDetection>()
        for (start in tile.pixels.indices) {
            val color = tile.pixels[start] and 0xffffff
            if (seen[start] || color == 0xffffff) continue
            var minX = Int.MAX_VALUE; var minY = Int.MAX_VALUE; var maxX = -1; var maxY = -1
            val stack = ArrayDeque(listOf(start))
            seen[start] = true
            while (stack.isNotEmpty()) {
                val i = stack.removeLast()
                val x = i % tile.width
                val y = i / tile.width
                minX = minOf(minX, x); maxX = maxOf(maxX, x); minY = minOf(minY, y); maxY = maxOf(maxY, y)
                for ((nx, ny) in listOf(x - 1 to y, x + 1 to y, x to y - 1, x to y + 1)) {
                    if (nx !in 0 until tile.width || ny !in 0 until tile.height) continue
                    val j = ny * tile.width + nx
                    if (!seen[j] && tile.pixels[j] and 0xffffff == color) { seen[j] = true; stack += j }
                }
            }
            out += RawDetection("receptacle.duplex", 0.9f, PixelBox(minX.toFloat(), minY.toFloat(), maxX + 1f, maxY + 1f))
        }
        return out
    }
}
/**
 * Waits for a run to finish on real time: the recognition work happens on real dispatchers while
 * the test body runs on virtual ones, so a virtual-time timeout would expire before any progress.
 */
private suspend fun awaitOnRealTime(block: suspend () -> Unit) {
    withContext(Dispatchers.Default) { withTimeout(20_000) { block() } }
}
