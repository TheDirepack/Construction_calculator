package com.thedirepack.constructioncalc.feature.drawings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.thedirepack.constructioncalc.core.data.StorageMaintenance
import com.thedirepack.constructioncalc.core.model.DeviceCatalog
import com.thedirepack.constructioncalc.core.model.PlanDrawing
import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.Project
import com.thedirepack.constructioncalc.feature.drawings.domain.DrawingHistory
import com.thedirepack.constructioncalc.feature.drawings.recognition.DetectorStatus
import com.thedirepack.constructioncalc.feature.drawings.recognition.PageRasterSource
import com.thedirepack.constructioncalc.feature.drawings.recognition.PdfTileSource
import com.thedirepack.constructioncalc.feature.drawings.recognition.RecognitionProgress
import com.thedirepack.constructioncalc.feature.drawings.recognition.RecognitionStats
import com.thedirepack.constructioncalc.feature.drawings.recognition.RecognitionTarget
import com.thedirepack.constructioncalc.feature.drawings.recognition.SymbolDetector
import com.thedirepack.constructioncalc.feature.drawings.recognition.SymbolRecognizer
import com.thedirepack.constructioncalc.feature.drawings.recognition.runRecognition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Editor state that has to outlive the composable. Rotation used to destroy all of it: the
 * undo history, the photo leases protecting history snapshots from garbage collection, and an
 * in-flight symbol recognition run (which then reappeared as a cancelled job with its pre-run
 * snapshot lost). All three now live here, keyed per drawing so switching drawings starts fresh.
 *
 * The editor's drawing is pushed in with [bindDrawing] on every composition, and undo snapshots
 * are taken from that live value rather than from a captured one, so a run adding marks cannot be
 * wiped by undoing an edit made while it runs.
 */
internal open class DrawingEditorViewModel : ViewModel() {

    private val _history = MutableStateFlow(DrawingHistory<PlanDrawing>())
    val history: StateFlow<DrawingHistory<PlanDrawing>> = _history.asStateFlow()

    private val _recognition = MutableStateFlow<RecognitionProgress?>(null)
    val recognition: StateFlow<RecognitionProgress?> = _recognition.asStateFlow()

    private val _recognizing = MutableStateFlow(false)
    val recognizing: StateFlow<Boolean> = _recognizing.asStateFlow()

    /** Leases protecting the photos reachable through undo/redo from media garbage collection. */
    private val photoLeases = PhotoLeaseTracker()
    private val _leasedPhotoHashes = MutableStateFlow<Set<String>>(emptySet())
    val leasedPhotoHashes: StateFlow<Set<String>> = _leasedPhotoHashes.asStateFlow()

    private var recognitionJob: Job? = null

    /** The drawing as last composed; the source of truth for undo snapshots. */
    private var latestDrawing: PlanDrawing? = null

    /** Kept current by the editor's composition. */
    fun bindDrawing(drawing: PlanDrawing) {
        latestDrawing = drawing
    }

    /**
     * Snapshots the live drawing for undo and applies [change] through the project store. The
     * snapshot comes from [latestDrawing], so a concurrent run's marks are part of the snapshot
     * rather than being wiped by the undo that follows it.
     */
    fun editDrawing(
        current: PlanDrawing,
        change: (PlanDrawing) -> PlanDrawing,
        onChange: ((PlanDrawing) -> PlanDrawing) -> Unit,
    ) {
        setHistory(snapshotHistory(current))
        onChange(change)
    }

    private val _symbol = MutableStateFlow<SymbolChoice?>(null)

    /** The chosen count symbol; restored per drawing from the saved preference. */
    val symbol: StateFlow<SymbolChoice?> = _symbol.asStateFlow()

    fun selectSymbol(choice: SymbolChoice) {
        _symbol.value = choice
    }

    /**
     * The markup copied with "Copy" in the selected-markup dock. It lives here, not in the
     * composable, so a page switch or a rotation does not lose what was copied: pasting it makes a
     * fresh mark on the current page.
     */
    private val _copiedMark = MutableStateFlow<PlanMark?>(null)
    val copiedMark: StateFlow<PlanMark?> = _copiedMark.asStateFlow()

    fun copyMarkToClipboard(mark: PlanMark) {
        _copiedMark.value = mark
    }

    fun clearMarkClipboard() {
        _copiedMark.value = null
    }

    /** Which kinds, statuses and tags stay on the canvas; a rotation keeps the layers as set. */
    private val _visibilityFilter = MutableStateFlow(MarkupVisibilityFilter())
    val visibilityFilter: StateFlow<MarkupVisibilityFilter> = _visibilityFilter.asStateFlow()

    fun setVisibilityFilter(filter: MarkupVisibilityFilter) {
        _visibilityFilter.value = filter
    }

    /** Fills in the saved symbol only while none is selected, so a pick is never overwritten. */
    fun restoreSymbol(choice: SymbolChoice?) {
        if (choice != null && _symbol.value == null) _symbol.value = choice
    }

    /**
     * Records [next] as the editor's history, taking photo leases for the snapshots it can still
     * reach and releasing the ones it cannot.
     */
    fun setHistory(next: DrawingHistory<PlanDrawing>) {
        photoLeases.update(next.retainedPhotoHashes())
        _leasedPhotoHashes.value = next.retainedPhotoHashes()
        _history.value = next
    }

    /** Snapshots the live drawing for undo, returning the history to store. */
    fun snapshotHistory(fallback: PlanDrawing): DrawingHistory<PlanDrawing> =
        _history.value.push(latestDrawing ?: fallback)

    /** Steps back one edit; [current] is the drawing being undone, as composed. */
    fun undo(current: PlanDrawing): Pair<PlanDrawing, DrawingHistory<PlanDrawing>>? {
        val (restored, next) = _history.value.undo(current) ?: return null
        setHistory(next)
        return restored to next
    }

    /** Re-applies one undone edit; [current] is the drawing being redone, as composed. */
    fun redo(current: PlanDrawing): Pair<PlanDrawing, DrawingHistory<PlanDrawing>>? {
        val (restored, next) = _history.value.redo(current) ?: return null
        setHistory(next)
        return restored to next
    }

    /**
     * Recognizes symbols off the main thread, one page at a time. The run belongs to
     * [viewModelScope], so rotating the device leaves it running; progress lands on [recognition]
     * from the recognition dispatchers (a [androidx.compose.runtime.State] write from a worker
     * thread is what made the dialog freeze or drop frames mid-run).
     */
    fun startRecognition(
        request: RecognitionRequest,
        page: Int,
        detector: SymbolDetector,
        drawing: () -> PlanDrawing,
        project: () -> Project,
        fileFor: (PlanDrawing) -> java.io.File,
        onChange: ((PlanDrawing) -> PlanDrawing) -> Unit,
        onChangeDrawing: (String, (PlanDrawing) -> PlanDrawing) -> Unit,
        onMessage: (String) -> Unit,
        onFound: (Int) -> Unit,
        /** Overrides how a drawing's pages are read; defaults to rendering tiles from its PDF. */
        openSource: ((String) -> PageRasterSource)? = null,
    ) {
        val openSourceOverride = openSource
        if (detector.status !is DetectorStatus.Ready || recognitionJob != null) return
        val targets = when (request) {
            RecognitionRequest.ThisPage -> listOf(RecognitionTarget(drawing().id, drawing().name, listOf(page)))
            is RecognitionRequest.Pages -> listOf(RecognitionTarget(drawing().id, drawing().name, request.pages))
            RecognitionRequest.AllPages -> listOf(RecognitionTarget(drawing().id, drawing().name))
            RecognitionRequest.AllDrawings -> project().drawings.map { RecognitionTarget(it.id, it.name) }
        }
        // One undo removes this drawing's proposed marks, so snapshot before the first page lands.
        setHistory(snapshotHistory(drawing()))
        _recognizing.value = true
        _recognition.value = null
        recognitionJob = viewModelScope.launch {
            var found = RecognitionStats()
            try {
                val catalog = withContext(Dispatchers.IO) { DeviceCatalog.bundled }
                found = runRecognition(
                    targets = targets,
                    recognizer = SymbolRecognizer(detector, catalog),
                    openSource = { id ->
                        openSourceOverride?.invoke(id) ?: PdfTileSource(fileFor(project().drawings.first { it.id == id }))
                    },
                    existing = { id ->
                        if (id == drawing().id) drawing().marks
                        else project().drawings.firstOrNull { it.id == id }?.marks.orEmpty()
                    },
                    onProgress = { progress -> _recognition.value = progress },
                    onPage = { id, result ->
                        found += result.stats
                        if (result.marks.isNotEmpty()) {
                            val add: (PlanDrawing) -> PlanDrawing = { d -> d.copy(marks = d.marks + result.marks) }
                            if (id == drawing().id) onChange(add) else onChangeDrawing(id, add)
                        }
                    },
                )
                onMessage(recognitionSummary(found, cancelled = false))
                if (found.proposed > 0) onFound(found.proposed)
            } catch (_: CancellationException) {
                onMessage(recognitionSummary(found, cancelled = true))
                if (found.proposed > 0) onFound(found.proposed)
            } catch (_: OutOfMemoryError) {
                trimDrawingsMemory(aggressive = true)
                onMessage("Not enough memory for symbol recognition.")
                return@launch
            } catch (error: Exception) {
                onMessage(error.message ?: "Symbol recognition failed.")
                return@launch
            } finally {
                recognitionJob = null
                _recognition.value = null
                _recognizing.value = false
            }
        }
    }

    /** Stops a run, keeping what it has already found. */
    fun cancelRecognition() {
        recognitionJob?.cancel()
    }

    override fun onCleared() {
        recognitionJob?.cancel()
        recognitionJob = null
        // The editor is gone for good (not rotating): its snapshots can no longer be restored.
        photoLeases.releaseAll()
        _leasedPhotoHashes.value = emptySet()
        super.onCleared()
    }
}

/** Every photo hash reachable through undo/redo for this drawing's history. */
internal fun DrawingHistory<PlanDrawing>.retainedPhotoHashes(): Set<String> =
    retainedStates().flatMapTo(linkedSetOf()) { it.referencedPhotoHashes() }

/**
 * Maintains diffed photo GC-protection leases for undo/redo history snapshots.
 *
 * The editor holds these for the life of the editor (across rotation), releasing them when the
 * editor goes away for good. That is why they live in [DrawingEditorViewModel] and not in a
 * `DisposableEffect`: a composable's dispose runs on every rotation.
 */
internal class PhotoLeaseTracker(
    private val protect: (String) -> Unit = StorageMaintenance::protectPhoto,
    private val unprotect: (String) -> Unit = StorageMaintenance::unprotectPhoto,
) {
    private val leased = linkedSetOf<String>()

    /** Immediately acquires leases for any hashes not yet leased without releasing existing leases. */
    fun protect(hashes: Set<String>) {
        for (hash in hashes) {
            if (leased.add(hash)) protect(hash)
        }
    }

    /** Acquires leases for new hashes first, then releases leases for hashes no longer in [desired]. */
    fun update(desired: Set<String>) {
        protect(desired)
        val iterator = leased.iterator()
        while (iterator.hasNext()) {
            val hash = iterator.next()
            if (hash !in desired) {
                iterator.remove()
                unprotect(hash)
            }
        }
    }

    /** Releases every active lease held by this tracker. */
    fun releaseAll() {
        for (hash in leased) {
            unprotect(hash)
        }
        leased.clear()
    }
}