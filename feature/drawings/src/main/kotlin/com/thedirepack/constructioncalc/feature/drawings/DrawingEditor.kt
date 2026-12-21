package com.thedirepack.constructioncalc.feature.drawings

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.ImeAction
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.thedirepack.constructioncalc.core.ui.R as CoreR
import com.thedirepack.constructioncalc.core.data.BluebeamPdfReader
import com.thedirepack.constructioncalc.core.data.PdfPageOrganizer
import com.thedirepack.constructioncalc.core.data.PlanSymbols
import com.thedirepack.constructioncalc.core.data.applyImportedPdfData
import com.thedirepack.constructioncalc.core.data.renderBasePdfForEditor
import com.thedirepack.constructioncalc.core.data.saveDrawingIntoPdf
import com.thedirepack.constructioncalc.core.model.DeviceCatalog
import com.thedirepack.constructioncalc.core.model.PlanDrawingPdfState
import com.thedirepack.constructioncalc.core.model.PlanSymbolSource
import com.thedirepack.constructioncalc.core.model.ProjectCodec
import com.thedirepack.constructioncalc.core.model.PlanReviewState
import com.thedirepack.constructioncalc.core.model.PlanSymbolPlacement
import kotlinx.coroutines.delay
import com.thedirepack.constructioncalc.feature.drawings.recognition.DetectionCorrection
import com.thedirepack.constructioncalc.feature.drawings.recognition.DetectionFeedbackExporter
import com.thedirepack.constructioncalc.feature.drawings.recognition.DetectionFeedbackStore
import com.thedirepack.constructioncalc.feature.drawings.recognition.NotInstalledDetector
import com.thedirepack.constructioncalc.feature.drawings.recognition.SymbolDetector
import com.thedirepack.constructioncalc.feature.drawings.recognition.detectionCorrectionFor
import com.thedirepack.constructioncalc.feature.drawings.recognition.SymbolDetectors
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.zIndex
import androidx.compose.ui.text.style.TextOverflow
import com.thedirepack.constructioncalc.core.model.newId
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.thedirepack.constructioncalc.core.data.PlanExportCrop
import com.thedirepack.constructioncalc.core.data.PlanExports
import com.thedirepack.constructioncalc.core.data.PlanFiles
import com.thedirepack.constructioncalc.core.data.PlanPhotos
import com.thedirepack.constructioncalc.core.data.PlanSheetExportMode
import com.thedirepack.constructioncalc.core.data.ProjectSharing
import com.thedirepack.constructioncalc.core.math.Rational
import com.thedirepack.constructioncalc.core.measure.Quantity
import com.thedirepack.constructioncalc.core.model.PathSegment
import com.thedirepack.constructioncalc.core.model.IssuedSheet
import com.thedirepack.constructioncalc.core.model.PlanDrawing
import com.thedirepack.constructioncalc.core.model.PlanOverlayAlignment
import com.thedirepack.constructioncalc.core.model.PlanSheetSource
import com.thedirepack.constructioncalc.core.model.issuedSheets
import com.thedirepack.constructioncalc.core.model.sheetRevisionStatus
import com.thedirepack.constructioncalc.core.model.sheetSource
import com.thedirepack.constructioncalc.core.model.PlanMark
import com.thedirepack.constructioncalc.core.model.PlanMarkKind
import com.thedirepack.constructioncalc.core.model.PlanMarkStatus
import com.thedirepack.constructioncalc.core.model.PlanCalibrationLayer
import com.thedirepack.constructioncalc.core.model.PlanMeasurement
import com.thedirepack.constructioncalc.core.model.PlanPath
import com.thedirepack.constructioncalc.core.model.PlanPathMeasurement
import com.thedirepack.constructioncalc.core.model.PlanPoint
import com.thedirepack.constructioncalc.core.model.PlanReference
import com.thedirepack.constructioncalc.core.model.PlanZone
import com.thedirepack.constructioncalc.core.model.measurePath
import com.thedirepack.constructioncalc.core.model.Project
import com.thedirepack.constructioncalc.core.plans.LineMap
import com.thedirepack.constructioncalc.core.plans.SnapTarget
import com.thedirepack.constructioncalc.core.ui.format
import com.thedirepack.constructioncalc.core.ui.rememberAppSettings
import com.thedirepack.constructioncalc.core.ui.tool.ToolHost
import com.thedirepack.constructioncalc.feature.drawings.domain.CalibrationDiagnostics
import com.thedirepack.constructioncalc.feature.drawings.domain.CalibrationStatus
import com.thedirepack.constructioncalc.feature.drawings.domain.CalibrationSummary
import com.thedirepack.constructioncalc.feature.drawings.domain.PlanRoute
import com.thedirepack.constructioncalc.feature.drawings.domain.MarkupListEntry
import com.thedirepack.constructioncalc.feature.drawings.domain.RouteSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlin.math.roundToInt

/** A route ready for a run: where it was traced and its plan length, for the run's link back. */
internal data class TracedRoute(val page: Int, val points: List<PlanPoint>, val horizontalInches: Double, val circuitTag: String)

/**
 * True when the editor is on a short landscape screen (a phone held sideways, a small foldable):
 * there the header and status bar merge into one row, the vertical tool rail is skipped and the
 * contextual actions move to a compact panel, so the canvas keeps its height.
 *
 * Pure and window-size driven, so it is testable and never uses the deprecated
 * `Configuration.screenHeightDp`.
 */
internal fun useCompactLandscapeChrome(maxWidth: Dp, maxHeight: Dp): Boolean =
    maxWidth > maxHeight && maxHeight < COMPACT_LANDSCAPE_MAX_HEIGHT

/** Landscape height below which the editor switches to its compact chrome. */
internal val COMPACT_LANDSCAPE_MAX_HEIGHT: Dp = 500.dp

/** Width at or above which Markups list and Takeoff totals dock beside the live canvas. */
internal fun useDockedInspector(maxWidth: Dp): Boolean = maxWidth >= 600.dp

private val StringSetSaver = listSaver<Set<String>, String>(
    save = { it.toList() },
    restore = { it.toSet() },
)

/** The page stepper / zoom row that sits over the bottom of the canvas. */
private val STEPPER_ROW_HEIGHT: Dp = 52.dp

/** How tall the contextual action card is allowed to get, for the loupe's occlusion estimate. */
private val CONTEXTUAL_CARD_HEIGHT: Dp = 64.dp

@Composable
internal fun DrawingEditor(
    project: Project,
    drawing: PlanDrawing,
    file: File,
    editable: Boolean,
    /** A saved route to open on (from a run's "View on plan"). */
    focusRouteId: String?,
    onChange: ((PlanDrawing) -> PlanDrawing) -> Unit,
    onSendRouteToRun: (runId: String?, newRunName: String?, segments: List<PathSegment>, route: TracedRoute) -> Unit,
    onPublish: (PlanMeasurement, Quantity, PlanSheetSource) -> Unit,
    host: ToolHost,
    modifier: Modifier = Modifier,
    jumpPageRequest: Pair<Int, Int>? = null,
    returnLabel: String? = null,
    onReturnToSheet: (() -> Unit)? = null,
    onJumpToSheet: (targetDrawingId: String, targetPage: Int, fromPage: Int) -> Unit = { _, _, _ -> },
    /** Changes another drawing of the project (symbol recognition over all drawings). */
    onChangeDrawing: (drawingId: String, (PlanDrawing) -> PlanDrawing) -> Unit = { _, _ -> },
    fileFor: (PlanDrawing) -> File = { file },
) {
    val context = LocalContext.current
    val settings = rememberAppSettings()
    val (prefs, prefsStore) = rememberDrawingsPrefs()
    val lineStore = remember(context) { PlanLineStore(context.applicationContext) }
    val scope = rememberCoroutineScope()
    // Undo history, photo leases and a running recognition survive rotation because they are held
    // per drawing by this ViewModel, not by this composable.
    val editorViewModel: DrawingEditorViewModel = viewModel(key = "drawing-editor-${drawing.id}")
    editorViewModel.bindDrawing(drawing)
    val history by editorViewModel.history.collectAsStateWithLifecycle()
    val recognition by editorViewModel.recognition.collectAsStateWithLifecycle()
    val recognizing by editorViewModel.recognizing.collectAsStateWithLifecycle()
    val symbol by editorViewModel.symbol.collectAsStateWithLifecycle()
    // Markup layers and the mark clipboard live in the ViewModel, so a rotation keeps them.
    val visibilityFilter by editorViewModel.visibilityFilter.collectAsStateWithLifecycle()
    val copiedMark by editorViewModel.copiedMark.collectAsStateWithLifecycle()
    var pageCountRetry by remember(file) { mutableStateOf(0) }
    val pageCountResult by produceState<PageCountResult?>(null, file, pageCountRetry) {
        value = null
        value = probePdfPageCount(file)
    }
    val pageCount = (pageCountResult as? PageCountResult.Loaded)?.count
    val renderFile by produceState(file, file, drawing.sha256) {
        value = withContext(Dispatchers.IO) {
            renderBasePdfForEditor(context.cacheDir, file, drawing.sha256)
        }
    }
    val focusRoute = drawing.routes.firstOrNull { it.id == focusRouteId }
    val views = remember(context) { context.getSharedPreferences("drawing-views", 0) }
    var rotation by rememberSaveable(drawing.id) { mutableStateOf(views.getInt("${drawing.id}/rotation", 0)) }
    var selectedMarkId by rememberSaveable(drawing.id) { mutableStateOf<String?>(null) }
    var selectedMarkIds by rememberSaveable(drawing.id, stateSaver = StringSetSaver) { mutableStateOf(emptySet()) }
    var multiSelectMode by rememberSaveable(drawing.id) { mutableStateOf(false) }
    var focusPulseSerial by remember { mutableStateOf(0) }
    var selectedPathId by rememberSaveable(drawing.id) { mutableStateOf<String?>(null) }
    var selectedVertex by rememberSaveable(drawing.id) { mutableStateOf<Int?>(null) }
    var selectedEdge by rememberSaveable(drawing.id) { mutableStateOf<Int?>(null) }
    var selectedMeasurementId by rememberSaveable(drawing.id) { mutableStateOf<String?>(null) }
    var symbolSize by remember(drawing.id) {
        mutableStateOf(views.getFloat("${drawing.id}/symbolSize", PlanSymbolPlacement.DEFAULT_SIZE.toFloat()).toDouble())
    }
    var symbolRotation by rememberSaveable(drawing.id) { mutableStateOf(0.0) }
    var reclassifying by rememberSaveable(drawing.id) { mutableStateOf<String?>(null) }
    var longPressPoint by remember { mutableStateOf<PlanPoint?>(null) }
    var organizePagesOpen by rememberSaveable(drawing.id) { mutableStateOf(false) }
    var incorrectMarkId by rememberSaveable(drawing.id) { mutableStateOf<String?>(null) }
    val feedbackStore = remember(context) { DetectionFeedbackStore(context.applicationContext) }
    var detectionCorrections by remember(context) { mutableStateOf<List<DetectionCorrection>>(emptyList()) }
    LaunchedEffect(context) {
        detectionCorrections = withContext(Dispatchers.IO) { feedbackStore.all() }
    }
    var recognizeOpen by rememberSaveable(drawing.id) { mutableStateOf(false) }
    var reviewOpen by rememberSaveable(drawing.id) { mutableStateOf(false) }
    val detector by produceState<SymbolDetector>(NotInstalledDetector, context) {
        value = withContext(Dispatchers.IO) { SymbolDetectors.installed(context.applicationContext) }
    }
    // Correcting a detection records what the model got wrong, so it needs the model that
    // proposed it to still be loadable.
    val openCorrection: (String) -> Unit = { markId ->
        if (detector.manifest == null) {
            host.showMessage("Load a recognition model before recording a correction.")
        } else {
            incorrectMarkId = markId
        }
    }
    LaunchedEffect(drawing.id) {
        // Read the catalog off the main thread before anything draws or counts symbols.
        val catalog = withContext(Dispatchers.IO) { runCatching { DeviceCatalog.bundled }.getOrNull() } ?: return@LaunchedEffect
        val id = views.getString("${drawing.id}/symbol", null) ?: return@LaunchedEffect
        val saved = catalog.find(id)?.let(SymbolChoice::Device) ?: withContext(Dispatchers.IO) {
            resolveSymbolChoice(id, catalog, PlanSymbols(context.applicationContext).list())
        }
        editorViewModel.restoreSymbol(saved)
    }
    var circuitTag by rememberSaveable(drawing.id) { mutableStateOf(views.getString("${drawing.id}/circuit", "").orEmpty()) }
    var areaTag by rememberSaveable(drawing.id) { mutableStateOf(views.getString("${drawing.id}/area", "").orEmpty()) }
    var editCircuit by remember(drawing.id) { mutableStateOf(false) }
    var editArea by remember(drawing.id) { mutableStateOf(false) }
    var editMarkCircuit by remember(drawing.id) { mutableStateOf(false) }
    var editMarkArea by remember(drawing.id) { mutableStateOf(false) }
    var eraserMode by rememberSaveable(drawing.id) { mutableStateOf(EraserMode.PARTIAL) }
    var eraserSizeOpen by remember(drawing.id) { mutableStateOf(false) }
    var countGrouping by rememberSaveable(drawing.id) { mutableStateOf(CountGrouping.DEVICE) }
    val styleStore = remember(views) { MarkupStyleStore(views) }
    var styleVersion by remember { mutableStateOf(0) }
    // Named presets: saved from the style dialog, applied from the tool dock.
    var presetVersion by remember { mutableStateOf(0) }
    val presetStore = remember(views) { MarkupPresetStore(SharedPreferencesMarkupPresetPrefs(views)) }
    val presets = remember(presetStore, presetVersion) { presetStore.list() }
    var settingsOpen by rememberSaveable(drawing.id) { mutableStateOf(false) }
    var customizeToolbarOpen by rememberSaveable(drawing.id) { mutableStateOf(false) }
    var toolbarCollapsed by rememberSaveable(drawing.id) { mutableStateOf(false) }
    var sheetsOpen by rememberSaveable(drawing.id) { mutableStateOf(false) }
    val sheetBrowserState = rememberSaveableStateHolder()
    var routeFinished by remember(drawing.id) { mutableStateOf(false) }
    // "Hide highlights" is the highlight layer of the visibility filter: one canonical state, so
    // the dock toggle and the Layers dialog can never disagree.
    val highlightsVisible = PlanMarkKind.HIGHLIGHT !in visibilityFilter.hiddenKinds
    var editText by rememberSaveable(drawing.id) { mutableStateOf(false) }
    var calibrationDraft by rememberSaveable(drawing.id, stateSaver = CalibrationDraftSaver) {
        mutableStateOf<List<StagedCalibrationRef>?>(null)
    }
    val sheetStore = remember(views, drawing.id, drawing.sha256) {
        SheetNavigationStore(views, "${drawing.id}/${drawing.sha256}")
    }
    var visits by remember(sheetStore) { mutableStateOf(sheetStore.visits()) }
    var customLabels by remember(sheetStore) { mutableStateOf(sheetStore.labels()) }
    val labels = remember(file) { mutableStateMapOf<Int, SheetLabel>() }
    var indexing by remember(file) { mutableStateOf(true) }
    LaunchedEffect(file, drawing.sha256) {
        try {
            indexSheets(context.applicationContext, drawing.sha256, file) { index, label -> labels[index] = label }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Page numbers and thumbnails are available when PDF text extraction fails.
        } finally {
            indexing = false
        }
    }
    var session by rememberSaveable(drawing.id, focusRouteId, stateSaver = SessionSaver) {
        mutableStateOf(
            if (focusRoute != null) EditorSession(page = focusRoute.page, focusedRouteId = focusRoute.id)
            else EditorSession(page = views.getInt("${drawing.id}/page", 0).coerceAtLeast(0)),
        )
    }
    var pageSize by remember(drawing.id, session.page) { mutableStateOf<PageSize?>(null) }
    var busy by remember { mutableStateOf(false) }
    var revisionOpen by remember(drawing.id, session.page) { mutableStateOf(false) }
    var comparison by remember(drawing.id, session.page) { mutableStateOf<IssuedSheet?>(null) }
    var exportingRevisionDiff by remember(drawing.id, session.page) { mutableStateOf(false) }
    var revisionDiffError by remember(drawing.id, session.page, comparison) { mutableStateOf<String?>(null) }
    var sheetExportOpen by remember(drawing.id, session.page) { mutableStateOf(false) }
    var cropProvider by remember(drawing.id) { mutableStateOf<(() -> PlanExportCrop?)?>(null) }
    val files = remember(context) { PlanFiles(context.applicationContext) }
    // Snap spans and routes to 45° increments; per drawing, so rotating keeps the setting.
    var orthoLock by rememberSaveable(drawing.id) { mutableStateOf(false) }
    // Measurements published from this editor, so the HUD can say what happened last time.
    var publishedMeasurements by rememberSaveable(drawing.id) { mutableStateOf(emptyList<String>()) }
    // Fades the contextual chrome while a point is being placed, traced or dragged on the canvas.
    var canvasInteraction by remember { mutableStateOf(false) }
    var fullScreen by rememberSaveable(drawing.id) { mutableStateOf(false) }
    var sheetSearchOpen by rememberSaveable(drawing.id) { mutableStateOf(false) }
    var sheetSearchQuery by rememberSaveable(drawing.id) { mutableStateOf("") }
    var sheetSearchIndex by rememberSaveable(drawing.id) { mutableStateOf(0) }
    var sheetSearchHits by remember(file, session.page, sheetSearchQuery, sheetSearchOpen) {
        mutableStateOf<List<PdfTextHit>>(emptyList())
    }
    var sheetSearching by remember(file, session.page, sheetSearchQuery, sheetSearchOpen) {
        mutableStateOf(false)
    }
    var sheetSearchStatus by remember(file, session.page, sheetSearchQuery, sheetSearchOpen) {
        mutableStateOf<String?>(null)
    }
    var editStatusNote by rememberSaveable(drawing.id) { mutableStateOf(false) }

    fun publish(measurement: PlanMeasurement, quantity: Quantity) {
        val source = drawing.sheetSource(measurement.page, labels[measurement.page]?.number ?: "Page ${measurement.page + 1}")
        // Remembered per drawing, so the HUD can say "Published ✓ · Publish again" instead of a
        // bare "Use" the next time the same measurement is tapped.
        publishedMeasurements = publishedMeasurements + measurement.id
        onPublish(measurement, quantity, source)
    }
    val page = session.page
    val mode = if (editable) session.mode else DrawingMode.Navigate
    LaunchedEffect(drawing.id, page, rotation, pageCount) {
        if (pageCount?.let { page < it } == true) {
            views.edit().putInt("${drawing.id}/page", page).putInt("${drawing.id}/rotation", rotation).apply()
        }
    }

    LaunchedEffect(sheetStore, page, pageCount) {
        if (pageCount?.let { page in 0 until it } == true && visits.recent.firstOrNull() != page) {
            visits = visits.visit(page)
            sheetStore.saveRecent(visits)
        }
    }

    fun clearSelection() {
        selectedMarkId = null
        selectedMarkIds = emptySet()
        selectedPathId = null
        selectedVertex = null
        selectedEdge = null
        selectedMeasurementId = null
        editText = false
        editStatusNote = false
        // The jump halo belongs to the mark that was jumped to; any new selection retires it.
        session = session.copy(focusedMarkId = null)
    }

    LaunchedEffect(file, page, sheetSearchQuery, sheetSearchOpen) {
        if (!sheetSearchOpen || sheetSearchQuery.isBlank()) {
            sheetSearchHits = emptyList()
            sheetSearchStatus = null
            sheetSearching = false
            return@LaunchedEffect
        }
        sheetSearching = true
        sheetSearchStatus = null
        delay(200)
        val result = try {
            withContext(Dispatchers.IO) {
                searchSheetPageText(context.applicationContext, drawing.sha256, file, page, sheetSearchQuery)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: OutOfMemoryError) {
            trimDrawingsMemory(aggressive = true)
            host.showMessage("Not enough memory to search text on this sheet.")
            PageTextSearch()
        } catch (_: Exception) {
            PageTextSearch()
        }
        sheetSearchHits = result.hits
        sheetSearchStatus = result.status ?: when {
            result.usedOcr && result.hasEmbeddedText && result.hits.isNotEmpty() ->
                "OCR content (embedded) · ${result.hits.size} match${if (result.hits.size == 1) "" else "es"}"
            result.usedOcr && result.hasEmbeddedText -> "No match in OCR content"
            result.usedOcr && result.hits.isNotEmpty() ->
                "Scanned text (OCR) · ${result.hits.size} match${if (result.hits.size == 1) "" else "es"}"
            result.usedOcr -> "No match in scanned text (OCR)"
            else -> null
        }
        sheetSearchIndex = if (result.hits.isEmpty()) 0 else sheetSearchIndex.coerceIn(0, result.hits.lastIndex)
        sheetSearching = false
    }

    // One-time background OCR: runs only when the editor is idle, embeds the recognized text into
    // a new PDF copy labeled as OCR content, and swaps the drawing's sha256 so OCR never repeats.
    val ocrIdle by rememberUpdatedState(
        !indexing && !busy && !recognizing && !sheetSearching && !canvasInteraction &&
            !exportingRevisionDiff && !sheetsOpen,
    )
    LaunchedEffect(file, drawing.sha256, pageCount, editable) {
        if (!editable || pageCount == null || pageCount <= 0 || !file.isFile) return@LaunchedEffect
        val originalSha = drawing.sha256
        val updatedSha = try {
            runIdleDocumentOcr(
                context = context.applicationContext,
                sha256 = originalSha,
                file = file,
                files = files,
                isIdle = { ocrIdle },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }
        if (updatedSha != null && updatedSha != originalSha) {
            SheetNavigationStore(views, "${drawing.id}/$originalSha")
                .copyTo("${drawing.id}/$updatedSha")
            onChange { current ->
                if (current.sha256 == originalSha) current.copy(sha256 = updatedSha) else current
            }
        }
    }

    // Automatically persist edits (ISO 32000 annotations, /VP page & zone scales, /Names /Dests,
    // and /PieceInfo /ConstructionCalc) directly into the PDF itself once the editor goes idle.
    // On any error (OOM, low disk, I/O), the previous PDF stays untouched and we back off until
    // the next edit rather than retrying in a loop.
    val pdfContentState = remember(drawing) { PlanDrawingPdfState.from(drawing) }
    var lastSavedPdfState by remember(drawing.id) { mutableStateOf(pdfContentState) }
    var lastAttemptedPdfState by remember(drawing.id) { mutableStateOf(pdfContentState) }
    LaunchedEffect(pdfContentState, editable, pageCount) {
        if (!editable || pageCount == null || pageCount <= 0 || !file.isFile) return@LaunchedEffect
        if (pdfContentState == lastSavedPdfState || pdfContentState == lastAttemptedPdfState) return@LaunchedEffect
        delay(2_000L)
        while (!ocrIdle) {
            delay(400L)
        }
        val snapshot = drawing
        val originalSha = snapshot.sha256
        val sourceFile = files.file(originalSha)
        if (!sourceFile.isFile) return@LaunchedEffect
        lastAttemptedPdfState = pdfContentState
        val savedSha = try {
            PdfWork.render {
                saveDrawingIntoPdf(
                    context = context.applicationContext,
                    source = sourceFile,
                    drawing = snapshot,
                    formatLength = { settings.format(it) },
                )
            }
        } catch (cancelled: CancellationException) {
            // Cancelled before completion (e.g. user started another edit); allow retry when settled.
            lastAttemptedPdfState = lastSavedPdfState
            throw cancelled
        } catch (_: OutOfMemoryError) {
            trimDrawingsMemory(aggressive = true)
            null
        } catch (_: Throwable) {
            null
        }
        if (savedSha != null) {
            lastSavedPdfState = pdfContentState
            if (savedSha != originalSha) {
                SheetNavigationStore(views, "${drawing.id}/$originalSha")
                    .copyTo("${drawing.id}/$savedSha")
                onChange { current ->
                    if (current.sha256 == originalSha) current.copy(sha256 = savedSha) else current
                }
            }
        }
    }

    var handledJumpSerial by rememberSaveable(drawing.id) { mutableStateOf(0) }
    LaunchedEffect(jumpPageRequest?.second, pageCount) {
        val total = pageCount ?: return@LaunchedEffect
        val req = jumpPageRequest ?: return@LaunchedEffect
        if (total > 0 && req.second > handledJumpSerial) {
            handledJumpSerial = req.second
            clearSelection()
            routeFinished = false
            session = session.goToPage(req.first.coerceIn(0, total - 1))
            sheetsOpen = false
        }
    }

    fun seedCalibrationDraft(): List<StagedCalibrationRef> = buildList {
        drawing.calibration.references.forEach { add(StagedCalibrationRef(zoneId = null, ref = it)) }
        drawing.zones.forEach { z -> z.references.forEach { add(StagedCalibrationRef(zoneId = z.id, ref = it)) } }
    }

    fun applyDraftToDrawing(draft: List<StagedCalibrationRef>): PlanDrawing {
        val docRefs = draft.filter { it.zoneId == null }.map { it.ref }
        return drawing.copy(
            calibration = drawing.calibration.copy(references = docRefs),
            zones = drawing.zones.map { z -> z.copy(references = draft.filter { it.zoneId == z.id }.map { it.ref }) },
        )
    }

    LaunchedEffect(mode, drawing.scaleLocked) {
        if (drawing.scaleLocked && (mode == DrawingMode.Reference || mode == DrawingMode.Zone)) {
            calibrationDraft = null
            session = session.withMode(DrawingMode.Adjust)
        } else if (mode == DrawingMode.Reference && calibrationDraft == null) {
            calibrationDraft = seedCalibrationDraft()
            DrawingsSettings.setShowCalibrationLayer(prefsStore, true)
        } else if (mode != DrawingMode.Reference && calibrationDraft != null) {
            calibrationDraft = null
        }
    }

    fun switchMode(next: DrawingMode) {
        EditorActions.validateModeSwitch(drawing, next)?.let { msg ->
            host.showMessage(msg)
            return
        }
        if (next != mode) {
            clearSelection()
            if (next != DrawingMode.Adjust) multiSelectMode = false
            routeFinished = false
            if (next == DrawingMode.Reference) {
                if (calibrationDraft == null) calibrationDraft = seedCalibrationDraft()
                DrawingsSettings.setShowCalibrationLayer(prefsStore, true)
            } else if (mode == DrawingMode.Reference) {
                calibrationDraft = null
            }
        }
        session = session.withMode(next)
        if (next == DrawingMode.Symbol && symbol == null) session = session.open(EditorDialog.PickSymbol)
    }

    fun toggleScaleLock() {
        if (!editable) return
        val nextLocked = !drawing.scaleLocked
        onChange { it.copy(scaleLocked = nextLocked) }
        if (nextLocked && (mode == DrawingMode.Reference || mode == DrawingMode.Zone)) {
            calibrationDraft = null
            session = session.withMode(DrawingMode.Adjust)
        }
        host.showMessage(if (nextLocked) "Scale locked." else "Scale unlocked.")
    }

    BackHandler(enabled = session.dialog == null && !settingsOpen && !customizeToolbarOpen && !sheetsOpen &&
        (sheetSearchOpen || fullScreen || selectedMarkId != null || selectedMarkIds.isNotEmpty() || selectedPathId != null || selectedMeasurementId != null || session.op != EditOp.Idle || mode != DrawingMode.Adjust && editable)
    ) {
        when {
            sheetSearchOpen -> sheetSearchOpen = false
            fullScreen -> fullScreen = false
            selectedMarkId != null || selectedMarkIds.isNotEmpty() || selectedPathId != null || selectedMeasurementId != null -> clearSelection()
            session.op != EditOp.Idle -> {
                session = session.copy(op = EditOp.Idle)
                routeFinished = false
            }
            else -> switchMode(DrawingMode.Adjust)
        }
    }

    val snapEnabled = when {
        !mode.snaps -> false
        mode == DrawingMode.Reference -> prefs.snapCalibration
        else -> prefs.snapMeasurements
    }
    // Wait for page navigation to settle before starting the native line extraction. A failed or empty
    // build is reported as UNAVAILABLE (with a retry) instead of quietly disabling snapping.
    var lineMapRetry by remember(drawing.sha256, file, page, snapEnabled) { mutableStateOf(0) }
    var lineMapStatus by remember(drawing.sha256, file, page, snapEnabled) {
        mutableStateOf(if (snapEnabled) LineMapLoadStatus.LOADING else LineMapLoadStatus.OFF)
    }
    var lineMap by remember(drawing.sha256, file, page, snapEnabled) { mutableStateOf<LineMap?>(null) }
    LaunchedEffect(drawing.sha256, file, page, snapEnabled, lineMapRetry) {
        if (!snapEnabled) {
            lineMap = null
            lineMapStatus = LineMapLoadStatus.OFF
            return@LaunchedEffect
        }
        lineMapStatus = LineMapLoadStatus.LOADING
        lineMap = null
        delay(LINE_MAP_DELAY_MS)
        val built = try {
            lineStore.getOrBuild(drawing.sha256, file, page, forceRebuild = lineMapRetry > 0)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        lineMap = built
        lineMapStatus = when {
            built == null || built.lines.isEmpty() -> LineMapLoadStatus.UNAVAILABLE
            else -> LineMapLoadStatus.READY
        }
    }
    val activeToolStyle = remember(mode, styleVersion, styleStore) {
        if (mode.supportsStyle()) styleStore.read(mode) else null
    }
    val snapTarget = when (mode) {
        DrawingMode.Reference -> prefs.calibrationTarget
        DrawingMode.Measure, DrawingMode.Route, DrawingMode.Area, DrawingMode.Adjust, DrawingMode.Dimension -> prefs.measurementTarget
        else -> SnapTarget.CENTER
    }
    val formatDimension: (PlanMark) -> String? = remember(drawing, settings) {
        { mark ->
            val measured = drawing.dimensionLength(mark)?.let { "≈ ${settings.format(it)}" } ?: "Uncalibrated"
            if (mark.text.isBlank()) measured else "${mark.text}: $measured"
        }
    }

    val pageZones = remember(drawing.zones, page) { drawing.zones.filter { it.page == page } }
    val zone = pageZones.firstOrNull { it.id == session.selectedZoneId } ?: pageZones.firstOrNull()
    val marks = remember(drawing.marks, page) { drawing.marks.filter { it.page == page } }
    // Layers apply to the page's marks: hidden kinds, hidden statuses and the tag filter, plus the
    // quick "hide highlights" layer (already part of the filter's hidden kinds). When dimNonMatching
    // is enabled, excluded marks stay on the canvas at 0.18f alpha and are non-hittable.
    val (visibleMarks, dimmedMarkIds) = remember(marks, visibilityFilter) { visibilityFilter.partition(marks) }
    val canvasMarks = remember(marks, visibleMarks, dimmedMarkIds) {
        if (dimmedMarkIds.isEmpty()) visibleMarks
        else marks.filter { it.id in dimmedMarkIds } + visibleMarks
    }
    val pagePaths = remember(drawing.paths, drawing.calibration, pageZones, page, settings) {
        drawing.paths.filter { it.page == page }.map { path ->
            CanvasPath(path, drawing.measurePath(path).label { settings.format(it) })
        }
    }
    val selectedPath = pagePaths.firstOrNull { it.path.id == selectedPathId }.takeIf { mode == DrawingMode.Adjust }
    val selectedMarks = remember(visibleMarks, selectedMarkIds) {
        if (selectedMarkIds.isEmpty()) emptyList()
        else visibleMarks.filter { it.id in selectedMarkIds }
    }
    val activeSelectedMarkIds = remember(selectedMarks) {
        selectedMarks.mapTo(LinkedHashSet()) { it.id }
    }
    val selectedMark = if (selectedMarks.size > 1) null else visibleMarks.firstOrNull { it.id == selectedMarkId }
    val pagePending = remember(marks) { marks.count { it.symbol?.reviewState == PlanReviewState.PENDING } }
    val activeCalibrationDraft = calibrationDraft.takeIf { mode == DrawingMode.Reference }
    val draftDrawing = remember(drawing, activeCalibrationDraft) {
        activeCalibrationDraft?.let(::applyDraftToDrawing) ?: drawing
    }
    val docSummary = rememberCalibrationSummary(drawing.calibration, page)
    val fittedMeasurements = rememberFittedMeasurements(drawing, page)
    val calibrationLines = remember(drawing.calibration, pageZones, page, prefs.showCalibrationLayer, activeCalibrationDraft, settings) {
        if (activeCalibrationDraft != null) {
            activeCalibrationDraft.mapIndexedNotNull { idx, item ->
                if (item.ref.page != page) null
                else {
                    val tag = if (item.ref.check) " (Check)" else ""
                    CanvasLine(item.ref.first, item.ref.second, "#${idx + 1} · ${settings.format(item.ref.length.toQuantity())}$tag", isReference = true)
                }
            }
        } else if (!prefs.showCalibrationLayer) {
            emptyList()
        } else {
            val refs = drawing.calibration.references.filter { it.page == page } + pageZones.flatMap { it.references }
            refs.map { ref -> CanvasLine(ref.first, ref.second, settings.format(ref.length.toQuantity()), isReference = true) }
        }
    }
    val zoneStatus = rememberZoneStatuses(pageZones)
    fun scaleFor(first: PlanPoint, second: PlanPoint): String {
        val region = drawing.zoneContaining(page, first, second)
        return if (region == null) "Sheet · ${docSummary.status.label}"
        else "${region.name} · ${zoneStatus[region.id]?.label}"
    }
    val displayedLines = remember(fittedMeasurements, calibrationLines, settings) {
        fittedMeasurements.map { (measurement, length) ->
            val value = length?.let { "≈ ${settings.format(it)}" } ?: "Uncalibrated"
            CanvasLine(measurement.first, measurement.second, if (measurement.label.isBlank()) value else "${measurement.label}\n$value")
        } + calibrationLines
    }
    val savedRoutes = remember(drawing.routes, project.runs, page, session.focusedRouteId) {
        drawing.routes.filter { it.page == page }.map { route ->
            val runName = project.drawingRunName(route.runId)
            CanvasRoute(
                points = route.points,
                label = if (route.circuitTag.isBlank()) runName else "$runName · ${route.circuitTag}",
                focused = route.id == session.focusedRouteId,
            )
        }
    }
    val handles = remember(drawing, page, mode, prefs.showCalibrationLayer, activeCalibrationDraft, selectedMeasurementId, selectedMark, selectedPath) {
        if (selectedPath != null) {
            val path = selectedPath.path
            val target = EndpointTarget.Path(path.id)
            path.points.mapIndexed { i, point -> EndpointHandle(target, i, point) }
        } else if (mode == DrawingMode.Reference && activeCalibrationDraft != null) {
            activeCalibrationDraft.filter { it.ref.page == page }.flatMap { item ->
                val target = EndpointTarget.StagedReference(item.id)
                listOf(
                    EndpointHandle(target, 0, item.ref.first),
                    EndpointHandle(target, 1, item.ref.second),
                )
            }
        } else if (mode == DrawingMode.Adjust && selectedMark == null) {
            EditorActions.handles(drawing, page, includeReferences = prefs.showCalibrationLayer).filter {
                when (val target = it.target) {
                    is EndpointTarget.Measurement -> target.id == selectedMeasurementId
                    else -> selectedMeasurementId == null
                }
            }
        }
        else emptyList()
    }

    val routePoints = session.routePoints
    val routeSummary = remember(drawing, page, routePoints) { PlanRoute.measure(drawing, page, routePoints) }
    val routeLegLabels = remember(routeSummary, settings) {
        routeSummary?.legs?.map { leg -> "≈ " + settings.format(Quantity.inches(Rational.of(leg.lengthInches))) }.orEmpty()
    }
    val routeCornerLabels = remember(routeSummary) {
        routeSummary?.corners?.map { corner -> corner.point to "${corner.bendDegrees.roundToInt()}°" }.orEmpty()
    }

    fun editDrawing(change: (PlanDrawing) -> PlanDrawing) {
        editorViewModel.editDrawing(drawing, change, onChange)
    }

    // Markup undo preserves run links, sheet identity, and scale lock.
    fun undo() {
        val (restored, _) = editorViewModel.undo(drawing) ?: return
        onChange { current -> restored.copy(routes = current.routes, sheetRevisions = current.sheetRevisions, scaleLocked = current.scaleLocked) }
    }

    fun redo() {
        val (restored, _) = editorViewModel.redo(drawing) ?: return
        onChange { current -> restored.copy(routes = current.routes, sheetRevisions = current.sheetRevisions, scaleLocked = current.scaleLocked) }
    }

    fun apply(outcome: EditorOutcome) {
        session = outcome.session
        outcome.change?.let(::editDrawing)
        outcome.message?.let(host::showMessage)
        outcome.published?.let { (measurement, value) -> publish(measurement, value) }
    }

    fun addMark(mark: PlanMark) = editDrawing { it.copy(marks = it.marks + mark) }

    fun replaceMark(mark: PlanMark) = editDrawing { d -> d.copy(marks = d.marks.map { if (it.id == mark.id) mark else it }) }
    fun deleteMark(mark: PlanMark) {
        editDrawing { d -> d.copy(marks = d.marks.filterNot { it.id == mark.id }) }
        clearSelection()
    }

    /** Steps a mark's status one along the cycle, stamping when it changed. */
    fun cycleMarkStatus(mark: PlanMark) {
        replaceMark(mark.withStatus(mark.status.next(), System.currentTimeMillis()))
    }

    /** Cycles the status of every multi-selected mark in one undo step. */
    fun cycleSelectedMarksStatus() {
        if (activeSelectedMarkIds.isEmpty()) return
        val now = System.currentTimeMillis()
        editDrawing { d -> d.copy(marks = cycleMarksStatus(d.marks, activeSelectedMarkIds, now)) }
    }

    /** Deletes every multi-selected mark in one undo step. */
    fun deleteSelectedMarks() {
        if (activeSelectedMarkIds.isEmpty()) return
        val countDeleted = activeSelectedMarkIds.size
        editDrawing { d -> d.copy(marks = deleteMarksByIds(d.marks, activeSelectedMarkIds)) }
        clearSelection()
        host.showMessage("Deleted $countDeleted markup(s).")
    }

    /** One-tap restyle of a selected mark, straight from the quick properties bar. */
    fun restyleMark(mark: PlanMark, change: (MarkupToolStyle) -> MarkupToolStyle) {
        replaceMark(change(MarkupToolStyle.fromMark(mark)).applyTo(mark))
    }

    /**
     * Pastes the copied markup as a new mark here: fresh id, current page, nudged a little so a
     * paste onto its own page lands beside the original. Style, tags, symbol and photo come along.
     */
    fun pasteCopiedMark() {
        val copied = copiedMark ?: return
        val nudge = if (copied.page == page) 12.0 else 0.0
        val pasted = copied.copy(id = newId(), page = page).move(nudge, nudge)
        addMark(pasted)
        if (mode != DrawingMode.Adjust) session = session.withMode(DrawingMode.Adjust)
        selectedMarkId = pasted.id
    }

    /** Pastes [copiedMark] centered directly on [target] (used by long-press blank canvas menu). */
    fun pasteCopiedMarkAt(target: PlanPoint) {
        val copied = copiedMark ?: return
        val cx = copied.points.map { it.x }.average()
        val cy = copied.points.map { it.y }.average()
        val pasted = copied.copy(id = newId(), page = page).move(target.x - cx, target.y - cy)
        addMark(pasted)
        if (mode != DrawingMode.Adjust) session = session.withMode(DrawingMode.Adjust)
        selectedMarkId = pasted.id
    }

    /** Batch-highlights every active in-sheet search hit in one undoable edit. */
    fun highlightAllSearchHits() {
        val hits = sheetSearchHits
        if (!editable || hits.isEmpty()) return
        val newMarks = hits.map { hit ->
            val midY = (hit.top + hit.bottom) / 2.0
            val strokeWidth = (hit.bottom - hit.top).coerceIn(6.0, 48.0)
            PlanMark(
                page = page,
                kind = PlanMarkKind.HIGHLIGHT,
                points = listOf(PlanPoint(hit.left, midY), PlanPoint(hit.right, midY)),
                text = sheetSearchQuery.trim().take(120),
                color = 0xFFFFEB3BL,
                opacity = 0.45f,
                width = strokeWidth,
            )
        }
        editDrawing { it.copy(marks = it.marks + newMarks) }
        host.showMessage("Highlighted ${newMarks.size} match${if (newMarks.size == 1) "" else "es"}.")
    }

    /** Drops a count symbol pin on every active in-sheet search hit in one undoable edit. */
    fun countAllSearchHits() {
        val hits = sheetSearchHits
        if (!editable || hits.isEmpty()) return
        val deviceId = symbol?.deviceId ?: "receptacle_duplex"
        val label = sheetSearchQuery.trim().take(120)
        val newMarks = hits.map { hit ->
            val cx = (hit.left + hit.right) / 2.0
            val cy = (hit.top + hit.bottom) / 2.0
            PlanMark(
                page = page,
                kind = PlanMarkKind.SYMBOL,
                points = listOf(PlanPoint(cx, cy)),
                text = label,
                symbol = PlanSymbolPlacement(
                    deviceId = deviceId,
                    size = symbolSize,
                    rotationDegrees = 0.0,
                    source = PlanSymbolSource.MANUAL,
                ),
            )
        }
        editDrawing { it.copy(marks = it.marks + newMarks) }
        host.showMessage("Counted ${newMarks.size} match${if (newMarks.size == 1) "" else "es"} for “$label”.")
    }

    /** Shares generated CSV text through the system share sheet (the same path as PDF exports). */
    fun shareCsv(fileName: String, subject: String, csv: String) {
        val intent = try {
            ProjectSharing.shareFileIntent(
                context = context,
                fileName = fileName,
                mimeType = "text/csv",
                subject = subject,
                body = "${drawing.name} · $subject",
            ) { output -> output.write(csv.toByteArray()) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: OutOfMemoryError) {
            trimDrawingsMemory(aggressive = true)
            host.showMessage("Not enough memory to export CSV.")
            return
        } catch (error: Exception) {
            host.showMessage(error.message ?: "Couldn't export CSV.")
            return
        }
        scope.launch {
            runCatching { context.startActivity(intent) }
                .onFailure { host.showMessage(it.message ?: "Couldn't open the share sheet.") }
        }
    }

    /** Moves every markup in [entries] to [status] in one step, one undo for the whole set. */
    fun setFilteredStatus(entries: List<MarkupListEntry>, status: PlanMarkStatus) {
        if (entries.isEmpty()) return
        val now = System.currentTimeMillis()
        entries.groupBy { it.drawingId }.forEach { (drawingId, group) ->
            val ids = group.mapTo(HashSet()) { it.mark.id }
            val change: (PlanDrawing) -> PlanDrawing = { d ->
                d.copy(marks = d.marks.map { mark -> if (mark.id in ids) mark.withStatus(status, now) else mark })
            }
            if (drawingId == drawing.id) editDrawing(change) else onChangeDrawing(drawingId, change)
        }
        host.showMessage("Set ${entries.size} markup(s) to ${status.label}.")
    }

    /** Jumps to a markup from the list: its sheet, its page, centered and haloed. */
    fun jumpToMark(entry: MarkupListEntry, keepInspectorOpen: Boolean = false) {
        if (entry.drawingId == drawing.id) {
            val currentDialog = session.dialog
            clearSelection()
            selectedMarkId = entry.mark.id
            val nextDialog = if (keepInspectorOpen) currentDialog else null
            session = session.goToPage(entry.mark.page)
                .copy(dialog = nextDialog, focusedMarkId = entry.mark.id)
            focusPulseSerial++
        } else {
            onJumpToSheet(entry.drawingId, entry.mark.page, page)
        }
    }

    /** Changes one markup's status wherever it lives (the current drawing, or another one). */
    fun setMarkStatus(drawingId: String, markId: String, status: PlanMarkStatus, now: Long) {
        val change: (PlanDrawing) -> PlanDrawing = { d ->
            d.copy(marks = d.marks.map { mark -> if (mark.id == markId) mark.withStatus(status, now) else mark })
        }
        if (drawingId == drawing.id) editDrawing(change) else onChangeDrawing(drawingId, change)
    }

    /** Changes one markup's status and note wherever it lives (the current drawing, or another one). */
    fun setMarkStatusNote(drawingId: String, markId: String, status: PlanMarkStatus, note: String, now: Long) {
        val change: (PlanDrawing) -> PlanDrawing = { d ->
            d.copy(marks = d.marks.map { mark ->
                if (mark.id == markId) mark.copy(status = status, statusNote = note, statusUpdatedAtEpochMs = now) else mark
            })
        }
        if (drawingId == drawing.id) editDrawing(change) else onChangeDrawing(drawingId, change)
    }

    /** The quick "hide highlights" layer and the Layers dialog write the same filter. */
    fun toggleHighlights() {
        editorViewModel.setVisibilityFilter(visibilityFilter.toggleKind(PlanMarkKind.HIGHLIGHT))
        clearSelection()
    }

    fun applyPreset(preset: MarkupPreset) {
        styleStore.save(preset.mode, preset.style)
        styleVersion++
        // A preset is a tool plus its style, so one tap is ready to draw with.
        if (preset.mode != mode) switchMode(preset.mode) else clearSelection()
    }

    val latestDrawing by rememberUpdatedState(drawing)
    val latestProject by rememberUpdatedState(project)

    /**
     * Recognizes symbols off the main thread. Each finished page's detections are added as pending
     * marks right away, so Stop keeps what was found; one undo removes this drawing's results.
     * The run belongs to the editor's ViewModel, so rotating mid-run keeps the job, its progress
     * and its pre-run undo snapshot.
     */
    fun startRecognition(request: RecognitionRequest) {
        recognizeOpen = false
        editorViewModel.startRecognition(
            request = request,
            page = page,
            detector = detector,
            drawing = { latestDrawing },
            project = { latestProject },
            fileFor = fileFor,
            onChange = onChange,
            onChangeDrawing = onChangeDrawing,
            onMessage = host::showMessage,
            onFound = { reviewOpen = true },
        )
    }

    fun saveTrace(closed: Boolean) {
        val (outcome, path) = EditorActions.saveTrace(session, closed)
        apply(outcome)
        if (path != null) {
            clearSelection()
            routeFinished = false
            selectedPathId = path.id
        }
    }

    fun replacePath(path: PlanPath, replacement: PlanPath?) {
        if (replacement == null) {
            host.showMessage("That edit would make the path invalid.")
            return
        }
        editDrawing { d -> d.copy(paths = d.paths.map { if (it == path) replacement else it }) }
    }

    /**
     * The ortho-lock's fixed end: the pending first point of a span, or the last traced route
     * point while tracing. Null when there is nothing to measure an angle from.
     */
    fun orthoAnchor(): PlanPoint? = when (mode) {
        DrawingMode.Route, DrawingMode.Area -> routePoints.lastOrNull()
        else -> session.firstPoint
    }

    /** Snaps a placed point to a 45° increment off its anchor when the ortho-lock is on. */
    fun orthoLocked(point: PlanPoint): PlanPoint {
        if (!orthoLock || !mode.supportsOrtho) return point
        val anchor = orthoAnchor() ?: return point
        return constrainOrtho(anchor, point)
    }

    fun place(point: PlanPoint, radius: Double) {
        // Ortho-lock applies to the point being placed, never to a tap that only selects.
        val target = orthoLocked(point)
        when (mode) {
            DrawingMode.Adjust -> {
                val tolerance = radius * .55
                val currentPath = selectedPath?.path
                val vertex = currentPath?.nearestVertex(point, tolerance)
                if (vertex != null) {
                    selectedVertex = vertex
                    selectedEdge = null
                    return
                }
                if (multiSelectMode) {
                    val hitMark = markAt(visibleMarks, point, tolerance)
                    if (hitMark != null) {
                        val currentIds = buildSet {
                            selectedMarkId?.let(::add)
                            addAll(activeSelectedMarkIds)
                        }
                        val nextIds = if (hitMark.id in currentIds) currentIds - hitMark.id else currentIds + hitMark.id
                        clearSelection()
                        when (nextIds.size) {
                            0 -> Unit
                            1 -> selectedMarkId = nextIds.first()
                            else -> selectedMarkIds = nextIds
                        }
                        return
                    }
                }
                val hadSelection = selectedMarkId != null || activeSelectedMarkIds.isNotEmpty() ||
                    selectedPathId != null || selectedMeasurementId != null
                clearSelection()
                selectedMarkId = markAt(visibleMarks, point, tolerance)?.id
                if (selectedMarkId == null) {
                    for (item in pagePaths.asReversed()) {
                        val edge = item.path.nearestEdge(point, tolerance) ?: continue
                        selectedPathId = item.path.id
                        selectedVertex = item.path.nearestVertex(point, tolerance)
                        selectedEdge = edge.takeIf { selectedVertex == null }
                        return
                    }
                    selectedMeasurementId = EditorActions.measurementAt(fittedMeasurements.map { it.first }, point, tolerance)?.id
                }
                // Single tap on blank canvas (when nothing was selected) toggles full screen,
                // matching Xodo/Foxit/Drive ergonomics for 100%-canvas blueprint inspection.
                if (!hadSelection && selectedMarkId == null && selectedPathId == null &&
                    selectedMeasurementId == null && !multiSelectMode && !sheetSearchOpen
                ) {
                    fullScreen = !fullScreen
                }
            }
            DrawingMode.Eraser -> {
                val strokes = visibleMarks.filter { it.kind == PlanMarkKind.INK || it.kind == PlanMarkKind.HIGHLIGHT }
                markAt(strokes, point, radius)?.let(::deleteMark)
            }
            DrawingMode.Text -> {
                val editableTextMarks = visibleMarks.filter {
                    it.kind == PlanMarkKind.TEXT || it.kind == PlanMarkKind.CALLOUT ||
                        it.kind == PlanMarkKind.CLOUD || it.kind == PlanMarkKind.CLOUD_CALLOUT
                }
                val hit = markAt(editableTextMarks, point, radius * .65)
                if (hit != null) {
                    clearSelection()
                    selectedMarkId = hit.id
                    editText = true
                } else {
                    apply(EditorActions.tap(session, drawing, target, radius, activeToolStyle))
                }
            }
            DrawingMode.Photo -> {
                val hit = markAt(visibleMarks.filter { it.kind == PlanMarkKind.PHOTO }, point, radius * .85)
                if (hit != null) session = session.open(EditorDialog.ViewPhoto(hit.id))
                else apply(EditorActions.tap(session, drawing, target, radius, activeToolStyle))
            }
            DrawingMode.DetailLink -> {
                val hit = markAt(visibleMarks.filter { it.kind == PlanMarkKind.DETAIL_LINK }, point, radius * .85)
                if (hit != null) {
                    val targetDrawingId = hit.targetDrawingId ?: drawing.id
                    val targetPage = hit.targetPage ?: page
                    clearSelection()
                    onJumpToSheet(targetDrawingId, targetPage, page)
                } else {
                    apply(EditorActions.tap(session, drawing, target, radius, activeToolStyle))
                }
            }
            DrawingMode.Symbol -> {
                val current = symbol
                // The tap is the symbol's center, so it lands where the finger or pen was.
                if (current == null) session = session.open(EditorDialog.PickSymbol)
                else editDrawing { d -> placeSymbol(d, current, page, target, symbolSize, symbolRotation, circuitTag, areaTag).first }
            }
            DrawingMode.Route, DrawingMode.Area -> if (!routeFinished) apply(EditorActions.tap(session, drawing, target, radius, activeToolStyle))
            else -> apply(EditorActions.tap(session, drawing, target, radius, activeToolStyle))
        }
    }

    val routeLabel = project::drawingRunName
    fun finalizeStagedSave(file: File?, uri: Uri?, successMessage: String, errorFallback: String) {
        if (file == null) return
        busy = true
        scope.launch {
            try {
                if (uri != null) {
                    withContext(Dispatchers.IO) {
                        ProjectSharing.copyFileToUri(context, file, uri)
                    }
                    host.showMessage(successMessage)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OutOfMemoryError) {
                trimDrawingsMemory(aggressive = true)
                host.showMessage("Not enough memory to save the drawing.")
            } catch (error: Exception) {
                host.showMessage(error.message ?: errorFallback)
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    file.delete()
                }
                busy = false
            }
        }
    }

    var pendingPdf by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingPdfMessage by rememberSaveable { mutableStateOf("Annotated PDF saved.") }
    val appendPdfLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || busy) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            try {
                val originalSha = drawing.sha256
                val sourceFile = files.file(originalSha)
                val newSha = PdfWork.render {
                    val tempAddendum = File.createTempFile("cc-addendum-", ".pdf", context.cacheDir)
                    try {
                        val stream = context.contentResolver.openInputStream(uri)
                            ?: throw java.io.IOException("Couldn't open the selected PDF.")
                        stream.use { input ->
                            tempAddendum.outputStream().use { out -> input.copyTo(out) }
                        }
                        PdfPageOrganizer.appendPdf(context.applicationContext, sourceFile, tempAddendum)
                    } finally {
                        runCatching { tempAddendum.delete() }
                    }
                }
                if (newSha != originalSha) {
                    SheetNavigationStore(views, "${drawing.id}/$originalSha").copyTo("${drawing.id}/$newSha")
                    onChange { cur -> if (cur.sha256 == originalSha) cur.copy(sha256 = newSha) else cur }
                }
                host.showMessage("Appended PDF pages.")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OutOfMemoryError) {
                trimDrawingsMemory(aggressive = true)
                host.showMessage("Not enough memory to append that PDF.")
            } catch (error: Exception) {
                host.showMessage(error.message ?: "Could not append the selected PDF.")
            } finally {
                busy = false
            }
        }
    }

    fun runPageOrganize(label: String, targetPageAfter: Int, work: () -> Pair<String, PlanDrawing>) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val originalSha = drawing.sha256
                val (newSha, updated) = PdfWork.render(work)
                if (newSha != originalSha) {
                    SheetNavigationStore(views, "${drawing.id}/$originalSha").copyTo("${drawing.id}/$newSha")
                }
                onChange { cur -> if (cur.sha256 == originalSha) updated else cur }
                clearSelection()
                session = session.goToPage(targetPageAfter.coerceAtLeast(0))
                host.showMessage(label)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OutOfMemoryError) {
                trimDrawingsMemory(aggressive = true)
                host.showMessage("Not enough memory to organize pages.")
            } catch (error: Exception) {
                host.showMessage(error.message ?: "Could not update PDF pages.")
            } finally {
                busy = false
            }
        }
    }

    val pdf = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        val file = pendingPdf?.let { File(context.cacheDir, it) }
        pendingPdf = null
        finalizeStagedSave(file, uri, pendingPdfMessage, "Could not save the drawing.")
    }
    val baseName = drawing.name.substringBeforeLast('.').ifBlank { "Drawing" }

    fun preparePdfExport() {
        if (pendingPdf != null || busy) return
        busy = true
        val file = File(context.cacheDir, "plan-export-${UUID.randomUUID()}.pdf")
        scope.launch {
            try {
                PdfWork.render {
                    file.outputStream().use { stream ->
                        PlanExports.writePdf(context, drawing, stream, { settings.format(it) }, routeLabel)
                        stream.flush()
                        runCatching { stream.fd.sync() }
                    }
                }
                pendingPdf = file.name
                pendingPdfMessage = "Annotated PDF saved."
                pdf.launch("$baseName annotated.pdf")
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable + Dispatchers.IO) { file.delete() }
                throw cancelled
            } catch (_: OutOfMemoryError) {
                pendingPdf = null
                withContext(NonCancellable + Dispatchers.IO) { file.delete() }
                trimDrawingsMemory(aggressive = true)
                host.showMessage("Not enough memory to export the drawing.")
            } catch (error: Exception) {
                pendingPdf = null
                withContext(NonCancellable + Dispatchers.IO) { file.delete() }
                host.showMessage(error.message ?: "Could not export the drawing.")
            } finally {
                busy = false
            }
        }
    }

    fun prepareBluebeamExport(pageIndex: Int? = null, fileName: String = "$baseName Annotated.pdf") {
        if (pendingPdf != null || busy) return
        busy = true
        val exportFile = File(context.cacheDir, "plan-export-${UUID.randomUUID()}.pdf")
        scope.launch {
            try {
                PdfWork.render {
                    exportFile.outputStream().use { stream ->
                        PlanExports.writeBluebeamPdf(
                            source = file,
                            drawing = drawing,
                            out = stream,
                            formatLength = { settings.format(it) },
                            cacheDir = context.cacheDir,
                            initPdfBox = { PDFBoxResourceLoader.init(context.applicationContext) },
                            pageIndex = pageIndex,
                            loadPhoto = { sha -> runCatching { PlanPhotos(context).file(sha).takeIf(File::isFile)?.readBytes() }.getOrNull() },
                        )
                        stream.flush()
                        runCatching { stream.fd.sync() }
                    }
                }
                pendingPdf = exportFile.name
                pendingPdfMessage = if (pageIndex != null) "Annotated sheet PDF saved." else "Annotated PDF saved."
                pdf.launch(fileName)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable + Dispatchers.IO) { exportFile.delete() }
                throw cancelled
            } catch (_: OutOfMemoryError) {
                pendingPdf = null
                withContext(NonCancellable + Dispatchers.IO) { exportFile.delete() }
                trimDrawingsMemory(aggressive = true)
                host.showMessage("Not enough memory to export the drawing.")
            } catch (error: Exception) {
                pendingPdf = null
                withContext(NonCancellable + Dispatchers.IO) { exportFile.delete() }
                host.showMessage(error.message ?: "Could not export the drawing.")
            } finally {
                busy = false
            }
        }
    }

    fun shareBluebeamSheet(pageIndex: Int, sheetSource: PlanSheetSource, fileName: String) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val chooser = PdfWork.render {
                    ProjectSharing.shareFileIntent(
                        context,
                        fileName,
                        "application/pdf",
                        sheetSource.label,
                        drawing.name,
                    ) { stream ->
                        PlanExports.writeBluebeamPdf(
                            source = file,
                            drawing = drawing,
                            out = stream,
                            formatLength = { settings.format(it) },
                            cacheDir = context.cacheDir,
                            initPdfBox = { PDFBoxResourceLoader.init(context.applicationContext) },
                            pageIndex = pageIndex,
                            loadPhoto = { sha -> runCatching { PlanPhotos(context).file(sha).takeIf(File::isFile)?.readBytes() }.getOrNull() },
                        )
                    }
                }
                context.startActivity(chooser)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OutOfMemoryError) {
                trimDrawingsMemory(aggressive = true)
                host.showMessage("Not enough memory to share this sheet.")
            } catch (error: Exception) {
                host.showMessage(error.message ?: "Could not export this sheet.")
            } finally {
                busy = false
            }
        }
    }

    /**
     * Reads Bluebeam/ISO-32000 annotations embedded in this drawing's source PDF and merges them
     * into the drawing as marks. Runs off the main thread; a single undo removes everything that
     * was imported.
     */
    fun importBluebeamMarkups() {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    BluebeamPdfReader.read(file, skipManagedWhenPieceInfoPresent = true)
                }
                if (result.isEmpty) {
                    host.showMessage("No embedded PDF markups or scales were found in this PDF.")
                    return@launch
                }
                if (result.photos.isNotEmpty()) {
                    val photos = PlanPhotos(context)
                    withContext(Dispatchers.IO) {
                        result.photos.forEach { photo -> photos.importBytes(photo.data, expectedHash = photo.sha256) }
                    }
                }
                editDrawing { d -> applyImportedPdfData(d, result) }
                val counts = mutableListOf<String>()
                if (result.countGroups.isNotEmpty()) {
                    val pins = result.countGroups.sumOf { it.pinMarkIds.size }
                    counts += "$pins pins in ${result.countGroups.size} count group(s)"
                }
                if (result.dimensions.isNotEmpty()) counts += "${result.dimensions.size} measurement(s)"
                if (result.callouts.isNotEmpty()) counts += "${result.callouts.size} callout(s)"
                if (result.clouds.isNotEmpty()) counts += "${result.clouds.size} cloud(s)"
                if (result.textBoxes.isNotEmpty()) counts += "${result.textBoxes.size} text box(es)"
                if (result.rectangles.isNotEmpty()) counts += "${result.rectangles.size} rectangle(s)"
                if (result.photos.isNotEmpty()) counts += "${result.photos.size} embedded photo(s)"
                if (result.viewports.isNotEmpty()) counts += "${result.viewports.size} scale viewport(s)"
                val summary = counts.joinToString(", ")
                val warningSuffix = if (result.warnings.isEmpty()) "" else " (${result.warnings.size} warning(s) logged)"
                val headline = if (result.marks.isNotEmpty()) {
                    "Imported ${result.marks.size} markups${if (summary.isNotEmpty()) " ($summary)" else ""}$warningSuffix."
                } else {
                    "Imported embedded PDF data${if (summary.isNotEmpty()) " ($summary)" else ""}$warningSuffix."
                }
                host.showMessage(headline)
                result.warnings.take(5).forEach { android.util.Log.w("BluebeamImport", it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                host.showMessage(error.message ?: "Could not read the embedded markups in this PDF.")
            } finally {
                busy = false
            }
        }
    }

    val json = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            busy = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val out = context.contentResolver.openOutputStream(uri, "wt")
                            ?: throw IOException("Could not open the export destination.")
                        out.use {
                            PlanExports.writeJson(drawing, it)
                            it.flush()
                            if (it is FileOutputStream) runCatching { it.fd.sync() }
                        }
                    }
                    host.showMessage("Drawing JSON saved.")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: OutOfMemoryError) {
                    trimDrawingsMemory(aggressive = true)
                    host.showMessage("Not enough memory to save the drawing JSON.")
                } catch (error: Exception) {
                    host.showMessage(error.message ?: "Could not save the drawing.")
                } finally {
                    busy = false
                }
            }
        }
    }

    var pendingSheetFile by rememberSaveable { mutableStateOf<String?>(null) }
    val saveSheet = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        val file = pendingSheetFile?.let { File(context.cacheDir, it) }
        pendingSheetFile = null
        finalizeStagedSave(file, uri, "Sheet PDF saved.", "Could not save this sheet.")
    }

    fun prepareSheetSave(request: SheetExportRequest) {
        if (pendingSheetFile != null || busy) return
        busy = true
        val file = File(context.cacheDir, "plan-sheet-${UUID.randomUUID()}.pdf")
        scope.launch {
            try {
                PdfWork.render {
                    file.outputStream().use { stream ->
                        PlanExports.writeSheetPdf(
                            context,
                            drawing,
                            request.source,
                            request.crop,
                            stream,
                            { quantity -> settings.format(quantity) },
                            routeLabel,
                            vector = request.vector,
                        )
                        stream.flush()
                        runCatching { stream.fd.sync() }
                    }
                }
                pendingSheetFile = file.name
                saveSheet.launch(request.fileName)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable + Dispatchers.IO) { file.delete() }
                throw cancelled
            } catch (_: OutOfMemoryError) {
                pendingSheetFile = null
                withContext(NonCancellable + Dispatchers.IO) { file.delete() }
                trimDrawingsMemory(aggressive = true)
                host.showMessage("Not enough memory to export this sheet.")
            } catch (error: Exception) {
                pendingSheetFile = null
                withContext(NonCancellable + Dispatchers.IO) { file.delete() }
                host.showMessage(error.message ?: "Could not export this sheet.")
            } finally {
                busy = false
            }
        }
    }

    fun shareSheet(request: SheetExportRequest) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val chooser = PdfWork.render {
                    ProjectSharing.shareFileIntent(
                        context,
                        request.fileName,
                        "application/pdf",
                        request.source.label,
                        drawing.name,
                    ) { stream ->
                        PlanExports.writeSheetPdf(
                            context,
                            drawing,
                            request.source,
                            request.crop,
                            stream,
                            { quantity -> settings.format(quantity) },
                            routeLabel,
                            vector = request.vector,
                        )
                    }
                }
                context.startActivity(chooser)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OutOfMemoryError) {
                trimDrawingsMemory(aggressive = true)
                host.showMessage("Not enough memory to share this sheet.")
            } catch (error: Exception) {
                host.showMessage(error.message ?: "Could not export this sheet.")
            } finally {
                busy = false
            }
        }
    }

    fun shareRevisionDiff(
        basePageIndex: Int,
        baseSource: PlanSheetSource,
        other: IssuedSheet,
        alignment: PlanOverlayAlignment,
    ) {
        if (busy || exportingRevisionDiff) return
        busy = true
        exportingRevisionDiff = true
        revisionDiffError = null
        scope.launch {
            try {
                val overlayFile = files.file(other.drawing.sha256)
                val safeSheetId = baseSource.sheetId
                    .replace(Regex("""[^A-Za-z0-9._-]+"""), "_")
                    .trim('_')
                    .ifBlank { "sheet" }
                val fileName = "$safeSheetId-rev-diff.pdf"
                val headerLabel = "${baseSource.label} vs ${other.source.label}"
                val chooser = withContext(Dispatchers.IO) {
                    ProjectSharing.shareFileIntent(
                        context = context,
                        fileName = fileName,
                        mimeType = "application/pdf",
                        subject = headerLabel,
                        body = drawing.name,
                    ) { stream ->
                        PlanExports.writeRevisionOverlayPdf(
                            baseFile = file,
                            basePage = basePageIndex,
                            overlayFile = overlayFile,
                            overlayPage = other.page,
                            alignment = alignment,
                            out = stream,
                            headerLabel = headerLabel,
                        )
                    }
                }
                context.startActivity(chooser)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OutOfMemoryError) {
                trimDrawingsMemory(aggressive = true)
                val message = "Not enough memory to export this revision diff PDF."
                revisionDiffError = message
                host.showMessage(message)
            } catch (error: Exception) {
                val message = error.message?.takeIf { it.isNotBlank() } ?: "Could not export revision diff PDF."
                revisionDiffError = message
                host.showMessage(message)
            } finally {
                exportingRevisionDiff = false
                busy = false
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Window-size driven, so it survives rotation, foldable unfolding and split-screen.
        val compactLandscape = useCompactLandscapeChrome(maxWidth, maxHeight)
        val dockedInspector = useDockedInspector(maxWidth)
        BackHandler(
            enabled = dockedInspector &&
                (session.dialog == EditorDialog.MarkupsList || session.dialog == EditorDialog.Takeoff) &&
                !settingsOpen && !customizeToolbarOpen && !sheetsOpen && !sheetExportOpen &&
                !revisionOpen && comparison == null && !recognizeOpen && !reviewOpen &&
                reclassifying == null && incorrectMarkId == null &&
                !editMarkCircuit && !editMarkArea && !editCircuit && !editArea &&
                !editText && !editStatusNote,
        ) {
            session = session.closeDialog()
        }
        Column(modifier.fillMaxSize()) {
        val count = when (val result = pageCountResult) {
            null -> {
                CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally).padding(12.dp))
                return@Column
            }
            PageCountResult.OutOfMemory -> {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Not enough memory to open this drawing. Close other apps or try again.",
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(onClick = { pageCountRetry++ }) { Text("Try again") }
                }
                return@Column
            }
            PageCountResult.Failed -> {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("This drawing could not be opened. Check that its source PDF is available.")
                    TextButton(onClick = { pageCountRetry++ }) { Text("Try again") }
                }
                return@Column
            }
            is PageCountResult.Loaded -> result.count
        }
        if (page >= count) {
            // A revised PDF with fewer pages: fall back to the last one.
            LaunchedEffect(count) { session = session.goToPage(count - 1) }
            return@Column
        }
        fun goToPage(target: Int) {
            clearSelection()
            routeFinished = false
            session = session.goToPage(target.coerceIn(0, count - 1))
            sheetsOpen = false
        }
        val fallbackId = (customLabels[page] ?: labels[page])?.number?.takeIf(String::isNotBlank) ?: "Page ${page + 1}"
        val source = drawing.sheetSource(page, fallbackId)
        val identity = drawing.sheetRevisions[page]
        val revisionStatus = remember(project.drawings, drawing, page) { project.sheetRevisionStatus(drawing, page) }
        // Every markup in the project, for the "Markups list (n)" menu item and the quick-access chip.
    val projectMarkupCount = remember(project.drawings) { project.drawings.sumOf { it.marks.size } }
    val overflow: @Composable () -> Unit = {
            EditorOptions(
                editable = editable,
                busy = busy,
                showCalibration = prefs.showCalibrationLayer,
                scale = docSummary.status,
                scaleLocked = drawing.scaleLocked,
                onMode = { switchMode(it) },
                onScale = { session = session.open(EditorDialog.Calibration) },
                onRotate = { rotation = (rotation + 1) % 4 },
                onToggleCalibration = { DrawingsSettings.setShowCalibrationLayer(prefsStore, !prefs.showCalibrationLayer) },
                onTakeoff = { session = session.open(EditorDialog.Takeoff) },
                onPageItems = { session = session.open(EditorDialog.PageItems) },
                markupCount = projectMarkupCount,
                onMarkupsList = if (compactLandscape) ({ session = session.open(EditorDialog.MarkupsList) }) else null,
                visibilityFilterActive = visibilityFilter.isActive,
                onVisibilityFilter = { session = session.open(EditorDialog.VisibilityFilter) },
                multiSelectMode = multiSelectMode,
                onToggleMultiSelect = if (editable) ({
                    if (mode != DrawingMode.Adjust) switchMode(DrawingMode.Adjust)
                    multiSelectMode = !multiSelectMode
                }) else null,
                onOrganizePages = if (editable && pageCount != null && pageCount > 0) ({ organizePagesOpen = true }) else null,
                onExportSheet = { sheetExportOpen = true },
                onExportPdf = { prepareBluebeamExport() },
                onExportJson = { json.launch("$baseName.drawing.json") },
                onImportMarkups = if (editable) ({ importBluebeamMarkups() }) else null,
                onRecognize = if (editable) ({ recognizeOpen = true }) else null,
                pendingSymbols = pagePending,
                onReview = { reviewOpen = true },
                highlightsVisible = highlightsVisible,
                onToggleHighlights = ::toggleHighlights,
                onSearch = null,
                fullScreen = fullScreen,
                onToggleFullScreen = { fullScreen = !fullScreen },
            )
        }
        val statusZone = zone?.takeIf { session.selectedZoneId == it.id }
        val activeScaleStatus = statusZone?.let { zoneStatus[it.id] } ?: docSummary.status
        val activeScaleLabel = if (statusZone != null) {
            "${statusZone.name} · ${activeScaleStatus.label}"
        } else {
            docSummary.status.label
        }
        // Ortho-lock is only offered where there is an angle to lock; otherwise the slot stays empty.
        val onOrthoLock: ((Boolean) -> Unit)? = if (editable && mode.supportsOrtho) {
            { value -> orthoLock = value }
        } else {
            null
        }
        val statusBar: @Composable () -> Unit = {
            EditorStatusBar(
                mode = mode,
                revisionLabel = identity?.let { "Rev ${it.revision} · ${revisionStatus?.label.orEmpty()}" } ?: "Rev unassigned",
                superseded = revisionStatus == com.thedirepack.constructioncalc.core.model.SheetRevisionStatus.SUPERSEDED,
                onRevision = { revisionOpen = true },
                scaleLabel = activeScaleLabel,
                scaleStatus = activeScaleStatus,
                onScale = { session = session.open(EditorDialog.Calibration) },
                scaleLocked = drawing.scaleLocked,
                editable = editable,
                onToggleScaleLock = ::toggleScaleLock,
                snapEnabled = if (mode == DrawingMode.Reference) prefs.snapCalibration else prefs.snapMeasurements,
                snapTarget = if (mode == DrawingMode.Reference) prefs.calibrationTarget else prefs.measurementTarget,
                snapMapStatus = lineMapStatus,
                onRetrySnapMap = { lineMapRetry++ },
                onSnapSelect = { enabled, target ->
                    if (mode == DrawingMode.Reference) {
                        DrawingsSettings.setSnapCalibration(prefsStore, enabled)
                        DrawingsSettings.setCalibrationTarget(prefsStore, target)
                    } else {
                        DrawingsSettings.setSnapMeasurements(prefsStore, enabled)
                        DrawingsSettings.setMeasurementTarget(prefsStore, target)
                    }
                },
                stylusOnlyDraw = prefs.stylusOnlyDraw,
                stylusPressure = prefs.stylusPressure,
                stylusBarrelAction = prefs.stylusBarrelAction,
                twoFingerUndo = prefs.twoFingerUndo,
                onToggleStylusOnly = { DrawingsSettings.setStylusOnlyDraw(prefsStore, it) },
                onToggleStylusPressure = { DrawingsSettings.setStylusPressure(prefsStore, it) },
                onStylusBarrelAction = { DrawingsSettings.setStylusBarrelAction(prefsStore, it) },
                onToggleTwoFingerUndo = { DrawingsSettings.setTwoFingerUndo(prefsStore, it) },
                // Compact landscape has no room for chips: it reaches these through the overflow menu.
                quickAccess = if (compactLandscape) null else {
                    {
                        MarkupsQuickAccessChip(projectMarkupCount, onClick = { session = session.open(EditorDialog.MarkupsList) })
                    }
                },
                returnLabel = returnLabel,
                onReturn = onReturnToSheet,
                orthoLock = orthoLock,
                onOrthoLockChange = onOrthoLock,
                compact = compactLandscape,
            )
        }
        if (!fullScreen) {
            if (compactLandscape) {
                // Short landscape: header and status bar are one row, so the canvas keeps ~40dp of height.
                EditorCompactTopBar(
                    sheetTitle = source.sheetId,
                    pageCounter = "${page + 1}/$count",
                    onSheets = { sheetsOpen = true },
                    canUndo = editable && history.canUndo,
                    canRedo = editable && history.canRedo,
                    onUndo = { clearSelection(); undo() },
                    onRedo = { clearSelection(); redo() },
                    onSettings = { settingsOpen = true },
                    onSearch = { sheetSearchOpen = true },
                    overflow = overflow,
                    status = statusBar,
                )
            } else {
                EditorHeader(
                    sheetTitle = source.sheetId,
                    pageCounter = "${page + 1}/$count",
                    onSheets = { sheetsOpen = true },
                    canUndo = editable && history.canUndo,
                    canRedo = editable && history.canRedo,
                    onUndo = { clearSelection(); undo() },
                    onRedo = { clearSelection(); redo() },
                    onSettings = { settingsOpen = true },
                    onSearch = { sheetSearchOpen = true },
                    overflow = overflow,
                )
                statusBar()
            }
        }
        if (revisionOpen) {
            SheetRevisionDialog(
                fallbackId = fallbackId,
                current = identity,
                status = revisionStatus,
                editable = editable,
                candidates = { id -> project.issuedSheets(id).filter { it.drawing.id != drawing.id || it.page != page } },
                onSave = { updated ->
                    onChange { current -> current.copy(sheetRevisions = current.sheetRevisions + (page to updated)) }
                    revisionOpen = false
                },
                onCompare = { selected -> revisionOpen = false; comparison = selected },
                onDismiss = { revisionOpen = false },
            )
        }
        comparison?.let { selected ->
            val savedAlignment = remember(drawing.overlayAlignments, page, selected) {
                drawing.overlayAlignments.firstOrNull {
                    it.basePage == page &&
                        it.otherDrawingId == selected.drawing.id &&
                        it.otherPage == selected.page
                }
            }
            RevisionOverlayDialog(
                file = file,
                page = page,
                currentLabel = source.label,
                comparison = selected,
                files = files,
                initialAlignment = savedAlignment,
                onSaveAlignment = if (editable) {
                    { alignment ->
                        editDrawing { current ->
                            val remaining = current.overlayAlignments.filterNot {
                                it.basePage == alignment.basePage &&
                                    it.otherDrawingId == alignment.otherDrawingId &&
                                    it.otherPage == alignment.otherPage
                            }
                            current.copy(overlayAlignments = remaining + alignment)
                        }
                        host.showMessage("Overlay alignment saved.")
                    }
                } else {
                    null
                },
                onExportDiffPdf = { alignment ->
                    shareRevisionDiff(
                        basePageIndex = page,
                        baseSource = source,
                        other = selected,
                        alignment = alignment,
                    )
                },
                exportingDiff = exportingRevisionDiff,
                diffError = revisionDiffError,
                onDismiss = { comparison = null },
            )
        }
            val quickPoint = longPressPoint
            if (quickPoint != null && editable) {
                AlertDialog(
                    onDismissRequest = { longPressPoint = null },
                    title = { Text("Quick actions") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            if (copiedMark != null) {
                                TextButton(onClick = {
                                    longPressPoint = null
                                    pasteCopiedMarkAt(quickPoint)
                                }) {
                                    Text("Paste copied markup here")
                                }
                            }
                            TextButton(onClick = {
                                longPressPoint = null
                                val raw = PlanMark(page = page, kind = PlanMarkKind.TEXT, points = listOf(quickPoint))
                                val created = styleStore.read(DrawingMode.Text).applyTo(raw)
                                addMark(created)
                                selectedMarkId = created.id
                                editText = true
                            }) {
                                Text("Add text note here")
                            }
                            TextButton(onClick = {
                                longPressPoint = null
                                val deviceId = symbol?.deviceId ?: "receptacle_duplex"
                                val created = PlanMark(
                                    page = page,
                                    kind = PlanMarkKind.SYMBOL,
                                    points = listOf(quickPoint),
                                    symbol = PlanSymbolPlacement(
                                        deviceId = deviceId,
                                        size = symbolSize,
                                        rotationDegrees = 0.0,
                                        source = PlanSymbolSource.MANUAL,
                                    ),
                                )
                                addMark(created)
                                selectedMarkId = created.id
                            }) {
                                Text("Drop count pin here")
                            }
                            TextButton(onClick = {
                                longPressPoint = null
                                switchMode(DrawingMode.Measure)
                            }) {
                                Text("Switch to Measure")
                            }
                            TextButton(onClick = {
                                longPressPoint = null
                                switchMode(DrawingMode.Callout)
                            }) {
                                Text("Switch to Callout")
                            }
                            TextButton(onClick = {
                                longPressPoint = null
                                switchMode(DrawingMode.Cloud)
                            }) {
                                Text("Switch to Cloud")
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { longPressPoint = null }) { Text("Close") }
                    },
                )
            }
            if (organizePagesOpen && editable && pageCount != null && pageCount > 0) {
                AlertDialog(
                    onDismissRequest = { organizePagesOpen = false },
                    title = { Text("Organize page ${page + 1} of $pageCount") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            TextButton(onClick = {
                                organizePagesOpen = false
                                val snap = drawing
                                val src = files.file(snap.sha256)
                                runPageOrganize("Rotated page ${page + 1} permanently (90° CW).", page) {
                                    val newSha = PdfPageOrganizer.rotatePage(context.applicationContext, src, page, 90)
                                    newSha to snap.copy(sha256 = newSha)
                                }
                            }) {
                                Text("Rotate page 90° CW permanently")
                            }
                            if (page > 0) {
                                TextButton(onClick = {
                                    organizePagesOpen = false
                                    val snap = drawing
                                    val src = files.file(snap.sha256)
                                    runPageOrganize("Moved page ${page + 1} to page $page.", page - 1) {
                                        PdfPageOrganizer.movePage(context.applicationContext, src, snap, page, page - 1)
                                    }
                                }) {
                                    Text("Move page earlier (to ${page})")
                                }
                            }
                            if (page < pageCount - 1) {
                                TextButton(onClick = {
                                    organizePagesOpen = false
                                    val snap = drawing
                                    val src = files.file(snap.sha256)
                                    runPageOrganize("Moved page ${page + 1} to page ${page + 2}.", page + 1) {
                                        PdfPageOrganizer.movePage(context.applicationContext, src, snap, page, page + 1)
                                    }
                                }) {
                                    Text("Move page later (to ${page + 2})")
                                }
                            }
                            TextButton(onClick = {
                                organizePagesOpen = false
                                appendPdfLauncher.launch(arrayOf("application/pdf"))
                            }) {
                                Text("Append addendum PDF…")
                            }
                            if (pageCount > 1) {
                                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                                TextButton(onClick = {
                                    organizePagesOpen = false
                                    val snap = drawing
                                    val src = files.file(snap.sha256)
                                    val nextPage = (page).coerceAtMost(pageCount - 2)
                                    runPageOrganize("Deleted page ${page + 1}.", nextPage) {
                                        PdfPageOrganizer.deletePage(context.applicationContext, src, snap, page)
                                    }
                                }) {
                                    Text("Delete page ${page + 1}", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { organizePagesOpen = false }) { Text("Close") }
                    },
                )
            }
            if (sheetExportOpen) {
            val crop = remember { cropProvider?.invoke() }
            val sheetPdfFileName = remember(source) {
                SheetExportRequest(source, null).fileName
            }
            fun request(region: PlanExportCrop?, mode: PlanSheetExportMode, share: Boolean) {
                sheetExportOpen = false
                val req = SheetExportRequest(source, region, mode)
                if (share) shareSheet(req) else prepareSheetSave(req)
            }
            AlertDialog(
                onDismissRequest = { sheetExportOpen = false },
                title = { Text(source.label) },
                text = {
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            "PDF (searchable & editable markups)",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                        )
                        TextButton(onClick = {
                            sheetExportOpen = false
                            prepareBluebeamExport(pageIndex = page, fileName = sheetPdfFileName)
                        }) {
                            Text("Save sheet PDF")
                        }
                        TextButton(onClick = {
                            sheetExportOpen = false
                            shareBluebeamSheet(pageIndex = page, sheetSource = source, fileName = sheetPdfFileName)
                        }) {
                            Text("Share sheet PDF")
                        }
                        if (crop != null) {
                            TextButton(onClick = { request(crop, PlanSheetExportMode.VECTOR, false) }) {
                                Text("Save current crop PDF")
                            }
                            TextButton(onClick = { request(crop, PlanSheetExportMode.VECTOR, true) }) {
                                Text("Share current crop PDF")
                            }
                        }
                        HorizontalDivider(Modifier.padding(vertical = 6.dp))
                        Text(
                            "Raster snapshot (flattened image)",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 2.dp),
                        )
                        TextButton(onClick = { request(null, PlanSheetExportMode.RASTER, false) }) {
                            Text("Save sheet snapshot")
                        }
                        TextButton(onClick = { request(null, PlanSheetExportMode.RASTER, true) }) {
                            Text("Share sheet snapshot")
                        }
                        if (crop != null) {
                            TextButton(onClick = { request(crop, PlanSheetExportMode.RASTER, false) }) {
                                Text("Save current crop snapshot")
                            }
                            TextButton(onClick = { request(crop, PlanSheetExportMode.RASTER, true) }) {
                                Text("Share current crop snapshot")
                            }
                        }
                        HorizontalDivider(Modifier.padding(vertical = 6.dp))
                        TextButton(onClick = {
                            sheetExportOpen = false
                            preparePdfExport()
                        }) {
                            Text("Export whole document (searchable PDF)")
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { sheetExportOpen = false }) { Text("Close") } },
            )
        }
        if (sheetsOpen) {
            sheetBrowserState.SaveableStateProvider("${drawing.id}/${drawing.sha256}") {
                SheetBrowser(
                    file = file,
                    drawingSha256 = drawing.sha256,
                    drawingName = drawing.name,
                    projectName = project.name,
                    page = page,
                    count = count,
                    labels = labels.toMap(),
                    customLabels = customLabels,
                    indexing = indexing,
                    visits = visits,
                    onFavorite = { target ->
                        visits = visits.toggleFavorite(target)
                        sheetStore.saveFavorites(visits)
                    },
                    onLabel = { target, label ->
                        customLabels = if (label == null) customLabels - target else customLabels + (target to label)
                        sheetStore.saveLabel(target, label)
                    },
                    onDismiss = { sheetsOpen = false },
                    onPage = { target, pdfQuery ->
                        goToPage(target)
                        if (!pdfQuery.isNullOrBlank()) {
                            sheetSearchQuery = pdfQuery
                            sheetSearchIndex = 0
                            sheetSearchOpen = true
                        }
                    },
                )
            }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val verticalToolbar = maxWidth >= 600.dp || (maxWidth > maxHeight && maxWidth >= 560.dp)
            val landscape = maxWidth > maxHeight
            val hudBottomPadding = if (fullScreen) {
                6.dp
            } else if (editable && !verticalToolbar) {
                if (toolbarCollapsed) 52.dp else 64.dp
            } else {
                6.dp
            }
            val toolColors = remember(styleVersion, mode) {
                buildMap {
                    put(DrawingMode.Pen, styleStore.read(DrawingMode.Pen).color)
                    put(DrawingMode.Highlight, styleStore.read(DrawingMode.Highlight).color)
                    if (mode.supportsStyle()) put(mode, styleStore.read(mode).color)
                }
            }
            // Fades the contextual card out while a point is placed, traced or dragged, so nothing
            // non-essential covers the canvas or the finger.
            val contextualAlpha by animateFloatAsState(
                targetValue = if (canvasInteraction) 0f else 1f,
                animationSpec = tween(durationMillis = 120),
                label = "contextual-chrome",
            )
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    // The contextual card's content, computed up front so the canvas can be told which
                    // chrome will cover it (for loupe placement).
                    val selectedMeasurement = fittedMeasurements.firstOrNull { it.first.id == selectedMeasurementId }
                    val latest = fittedMeasurements.lastOrNull().takeIf { mode == DrawingMode.Measure }
                    val result = selectedMeasurement ?: latest
                    val hasPasteAction = selectedMark == null && selectedMarks.size <= 1 && copiedMark != null && editable
                    val hasActions = selectedMark != null || selectedMarks.size > 1 || selectedPath != null || result != null ||
                        routePoints.isNotEmpty() || session.firstPoint != null ||
                        (mode == DrawingMode.Adjust && multiSelectMode) ||
                        mode == DrawingMode.Reference || mode == DrawingMode.Zone || mode == DrawingMode.Measure ||
                        hasPasteAction
                    val contextualVisible = !fullScreen && !sheetSearchOpen && (hasActions || mode == DrawingMode.Route || mode == DrawingMode.Area ||
                        mode == DrawingMode.Eraser || (mode == DrawingMode.Symbol && symbol != null) || activeToolStyle != null)
                    // Chrome drawn over this canvas box, so the precision loupe can pick a free corner:
                    // the tool dock and page stepper below, the contextual card above them, the
                    // vertical tool rail on the end side.
                    val chromeBottom = (if (verticalToolbar) 6.dp else hudBottomPadding) +
                        STEPPER_ROW_HEIGHT + if (contextualVisible) CONTEXTUAL_CARD_HEIGHT else 0.dp
                    val overlayOcclusion = OverlayOcclusionInsetsDp(
                        top = if (sheetSearchOpen) 68.dp else 8.dp,
                        end = if (!fullScreen && verticalToolbar) 72.dp else 8.dp,
                        bottom = if (fullScreen) 8.dp else chromeBottom,
                        start = 8.dp,
                    )
                    PlanCanvas(
                        file = renderFile,
                        pageIndex = page,
                        drawingId = drawing.id,
                        quarterTurns = rotation,
                        mode = mode,
                        zones = pageZones,
                        selectedZone = zone?.id,
                        lines = displayedLines,
                        marks = canvasMarks,
                        customSymbols = drawing.customSymbols,
                        pending = session.firstPoint,
                        lineMap = lineMap,
                        snapEnabled = snapEnabled,
                        snapTarget = snapTarget,
                        onPageSize = { pageSize = it },
                        onCropProvider = { cropProvider = it },
                        onPlace = { p, r -> place(p, r) },
                        onLine = { first, second ->
                            // A drag-across span anchors on its own down point when ortho-locked.
                            val target = if (orthoLock && mode.supportsOrtho) constrainOrtho(first, second) else second
                            apply(EditorActions.span(session, drawing, first, target, activeToolStyle))
                        },
                        onInk = { points ->
                            val raw = PlanMark(
                                page = page,
                                kind = if (mode == DrawingMode.Highlight) PlanMarkKind.HIGHLIGHT else PlanMarkKind.INK,
                                points = points.map { it.point },
                                pressures = points.map { it.pressure },
                            )
                            addMark(activeToolStyle?.applyTo(raw) ?: raw)
                        },
                        routePoints = routePoints,
                        routeLegLabels = routeLegLabels,
                        routeCornerLabels = routeCornerLabels,
                        savedRoutes = savedRoutes,
                        savedPaths = pagePaths,
                        selectedPathId = selectedPath?.path?.id,
                        selectedPathVertex = selectedVertex,
                        selectedPathEdge = selectedEdge,
                        handles = handles,
                        selectedMark = selectedMark,
                        selectedMarkIds = activeSelectedMarkIds,
                        dimmedMarkIds = dimmedMarkIds,
                        multiSelectMode = mode == DrawingMode.Adjust && multiSelectMode,
                        onBoxSelect = { first, second ->
                            val hits = marksInSelectionRect(visibleMarks, first, second, page = page)
                            clearSelection()
                            when (hits.size) {
                                0 -> Unit
                                1 -> selectedMarkId = hits.first()
                                else -> selectedMarkIds = hits
                            }
                        },
                        focusedMarkId = session.focusedMarkId,
                        focusSerial = focusPulseSerial,
                        onMoveMark = { replaceMark(it) },
                        onMoveEndpoint = { handle, point ->
                            val target = handle.target
                            if (target is EndpointTarget.StagedReference) {
                                val draft = calibrationDraft ?: return@PlanCanvas
                                val item = draft.firstOrNull { it.id == target.id } ?: return@PlanCanvas
                                val first = if (handle.end == 0) point else item.ref.first
                                val second = if (handle.end == 1) point else item.ref.second
                                if (first == second) return@PlanCanvas
                                val targetZone = item.zoneId?.let { id -> drawing.zones.firstOrNull { it.id == id } }
                                if (targetZone != null && (!targetZone.contains(first) || !targetZone.contains(second))) {
                                    host.showMessage("Keep the dimension inside “${targetZone.name}”.")
                                    return@PlanCanvas
                                }
                                if (targetZone == null && drawing.zones.any { it.page == page && (it.contains(first) || it.contains(second)) }) {
                                    host.showMessage("A document dimension can't reach into an override zone.")
                                    return@PlanCanvas
                                }
                                val updatedRef = item.ref.copy(first = first, second = second)
                                calibrationDraft = draft.map { if (it.id == target.id) it.copy(ref = updatedRef) else it }
                            } else {
                                if (target is EndpointTarget.Path) {
                                    selectedVertex = handle.end
                                    selectedEdge = null
                                }
                                apply(EditorActions.moveEndpoint(session, drawing, handle, point))
                            }
                        },
                        activeStyle = activeToolStyle,
                        eraserMode = eraserMode,
                        onPartialErase = { eraserPoints, radiusPt ->
                            val updated = drawing.marks.flatMap { m ->
                                if (m.page == page && (m.kind == PlanMarkKind.INK || m.kind == PlanMarkKind.HIGHLIGHT) &&
                                    (highlightsVisible || m.kind != PlanMarkKind.HIGHLIGHT)
                                ) {
                                    eraseStrokePartially(m, eraserPoints, radiusPt)
                                } else {
                                    listOf(m)
                                }
                            }
                            if (updated != drawing.marks) {
                                editDrawing { it.copy(marks = updated) }
                            }
                        },
                        dimensionLabel = formatDimension,
                        pageCount = count,
                        onPageStep = { goToPage(it) },
                        onOpenSheets = { sheetsOpen = true },
                        editable = editable,
                        stylusOnlyDraw = prefs.stylusOnlyDraw,
                        stylusPressure = prefs.stylusPressure,
                        stylusBarrelAction = prefs.stylusBarrelAction,
                        stylusHoverPreview = prefs.stylusHoverPreview,
                        twoFingerUndo = prefs.twoFingerUndo,
                        canUndo = editable && history.canUndo,
                        canRedo = editable && history.canRedo,
                        onUndo = { clearSelection(); undo() },
                        onRedo = { clearSelection(); redo() },
                        onWholeEraseTap = { point, radius ->
                            val strokes = visibleMarks.filter { it.kind == PlanMarkKind.INK || it.kind == PlanMarkKind.HIGHLIGHT }
                            markAt(strokes, point, radius)?.let(::deleteMark)
                        },
                        onDoubleTapMark = { mark ->
                            when (mark.kind) {
                                PlanMarkKind.DETAIL_LINK -> {
                                    val targetDrawingId = mark.targetDrawingId ?: drawing.id
                                    val targetPage = mark.targetPage ?: page
                                    clearSelection()
                                    onJumpToSheet(targetDrawingId, targetPage, page)
                                }
                                PlanMarkKind.PHOTO -> session = session.open(EditorDialog.ViewPhoto(mark.id))
                                PlanMarkKind.TEXT, PlanMarkKind.CALLOUT, PlanMarkKind.CLOUD, PlanMarkKind.CLOUD_CALLOUT, PlanMarkKind.DIMENSION -> {
                                    clearSelection()
                                    selectedMarkId = mark.id
                                    editText = true
                                }
                                else -> Unit
                            }
                        },
                        spanInputMode = prefs.spanInputModeFor(mode),
                        eraserSizeDp = prefs.eraserSizeDp,
                        liveMeasureLabel = { a, b ->
                            if (draftDrawing.crossesZoneBoundary(page, a, b)) null
                            else draftDrawing.calibrationFor(page, a, b)?.let { fit -> "≈ ${settings.format(fit.distance(a, b))}" }
                        },
                        onTapStagedRef = { stagedId -> session = session.open(EditorDialog.EditStagedReference(stagedId)) },
                        hudBottomPadding = hudBottomPadding,
                        orthoLock = orthoLock,
                        overlayOcclusion = overlayOcclusion,
                        onCanvasInteraction = { canvasInteraction = it },
                        searchHits = if (sheetSearchOpen) sheetSearchHits else emptyList(),
                        activeSearchHitIndex = if (sheetSearchOpen) sheetSearchIndex else -1,
                        showViewportHud = !fullScreen && !sheetSearchOpen,
                        onBlankPanTap = { fullScreen = !fullScreen },
                        onLongPressBlank = if (editable) ({ longPressPoint = it }) else null,
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (sheetSearchOpen) {
                        SheetSearchBar(
                            query = sheetSearchQuery,
                            onQueryChange = {
                                sheetSearchQuery = it
                                sheetSearchIndex = 0
                            },
                            activeIndex = sheetSearchIndex,
                            total = sheetSearchHits.size,
                            searching = sheetSearching,
                            status = sheetSearchStatus,
                            onPrev = {
                                if (sheetSearchHits.isNotEmpty()) {
                                    sheetSearchIndex = (sheetSearchIndex - 1 + sheetSearchHits.size) % sheetSearchHits.size
                                }
                            },
                            onNext = {
                                if (sheetSearchHits.isNotEmpty()) {
                                    sheetSearchIndex = (sheetSearchIndex + 1) % sheetSearchHits.size
                                }
                            },
                            onHighlightAll = if (editable && sheetSearchHits.isNotEmpty()) ::highlightAllSearchHits else null,
                            onCountAll = if (editable && sheetSearchHits.isNotEmpty()) ::countAllSearchHits else null,
                            onClose = { sheetSearchOpen = false },
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(
                                    start = 8.dp,
                                    end = if (!fullScreen && verticalToolbar) 72.dp else 8.dp,
                                    top = 6.dp,
                                )
                                .widthIn(max = 520.dp),
                        )
                    }
                    if (fullScreen) {
                        Surface(
                            tonalElevation = 6.dp,
                            shadowElevation = 4.dp,
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .zIndex(20f)
                                .padding(bottom = 24.dp),
                        ) {
                            Row(
                                Modifier.padding(horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextButton(
                                    onClick = { fullScreen = false },
                                    modifier = Modifier.heightIn(min = MIN_TOUCH_TARGET),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                ) {
                                    Icon(
                                        painterResource(R.drawable.ic_plan_fullscreen_exit),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text("Exit full screen", maxLines = 1)
                                }
                                if (editable && history.canUndo) {
                                    IconButton(onClick = { clearSelection(); undo() }) {
                                        Icon(painterResource(R.drawable.ic_plan_undo), contentDescription = "Undo")
                                    }
                                }
                            }
                        }
                    }
                    // (selectedMeasurement / latest / result are computed above, before the canvas.)
                    if (contextualVisible) {
                        Surface(
                            tonalElevation = 4.dp,
                            shape = MaterialTheme.shapes.medium,
                            // Portrait keeps it centred above the tool dock for thumb reach; in
                            // landscape it hugs the start edge, clear of the top-left loupe and the
                            // end-side tool rail. It fades while a point is being placed.
                            modifier = Modifier
                                .align(
                                    when {
                                        verticalToolbar -> Alignment.BottomStart
                                        landscape -> Alignment.BottomStart
                                        else -> Alignment.BottomCenter
                                    },
                                )
                                .padding(
                                    start = if (verticalToolbar || landscape) 6.dp else 8.dp,
                                    end = if (verticalToolbar) 68.dp else 8.dp,
                                    // Sits above the page stepper row as well as the tool dock.
                                    bottom = (if (verticalToolbar) 6.dp else hudBottomPadding) +
                                        if (count > 1) STEPPER_ROW_HEIGHT else 0.dp,
                                )
                                .alpha(contextualAlpha)
                                .sizeIn(maxWidth = 370.dp),
                        ) {
                            Column(Modifier.padding(horizontal = 6.dp)) {
                                when {
                                    selectedMarks.size > 1 -> Row(
                                        Modifier.horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        if (mode == DrawingMode.Adjust) {
                                            FilterChip(
                                                selected = multiSelectMode,
                                                onClick = { multiSelectMode = !multiSelectMode },
                                                label = { Text("Multi-select", maxLines = 1) },
                                            )
                                        }
                                        Text(
                                            "${selectedMarks.size} selected",
                                            style = MaterialTheme.typography.labelLarge,
                                            maxLines = 1,
                                            modifier = Modifier.padding(horizontal = 6.dp),
                                        )
                                        TextButton(
                                            onClick = ::cycleSelectedMarksStatus,
                                            enabled = editable,
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        ) { Text("Cycle status", maxLines = 1) }
                                        TextButton(
                                            onClick = ::deleteSelectedMarks,
                                            enabled = editable,
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        ) { Text("Delete all", color = MaterialTheme.colorScheme.error, maxLines = 1) }
                                        TextButton(
                                            onClick = ::clearSelection,
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        ) { Text("Clear", maxLines = 1) }
                                    }
                                    selectedMark != null -> Row(
                                        Modifier.horizontalScroll(rememberScrollState()),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        if (selectedMark.kind == PlanMarkKind.DETAIL_LINK) {
                                            TextButton(
                                                onClick = {
                                                    val targetDrawingId = selectedMark.targetDrawingId ?: drawing.id
                                                    val targetPage = selectedMark.targetPage ?: page
                                                    clearSelection()
                                                    onJumpToSheet(targetDrawingId, targetPage, page)
                                                },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                            ) {
                                                Icon(painterResource(R.drawable.ic_plan_open_sheet), contentDescription = null, Modifier.size(16.dp))
                                                Spacer(Modifier.width(4.dp))
                                                Text("Open sheet")
                                            }
                                            ToolTooltipIconButton(
                                                label = "Edit link",
                                                iconRes = CoreR.drawable.ic_edit,
                                                onClick = { session = session.open(EditorDialog.EditDetailLink(selectedMark.id)) },
                                            )
                                        }
                                        if (selectedMark.kind == PlanMarkKind.PHOTO) {
                                            TextButton(
                                                onClick = { session = session.open(EditorDialog.ViewPhoto(selectedMark.id)) },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                            ) {
                                                Icon(painterResource(R.drawable.ic_plan_tool_photo), contentDescription = null, Modifier.size(16.dp))
                                                Spacer(Modifier.width(4.dp))
                                                Text("View photo")
                                            }
                                            ToolTooltipIconButton(
                                                label = "Edit caption",
                                                iconRes = CoreR.drawable.ic_edit,
                                                onClick = { editText = true },
                                            )
                                        }
                                        if (selectedMark.kind in listOf(PlanMarkKind.TEXT, PlanMarkKind.CALLOUT, PlanMarkKind.CLOUD, PlanMarkKind.CLOUD_CALLOUT, PlanMarkKind.DIMENSION)) {
                                            ToolTooltipIconButton(
                                                label = if (selectedMark.kind == PlanMarkKind.DIMENSION) "Edit label" else "Edit text",
                                                iconRes = CoreR.drawable.ic_edit,
                                                onClick = { editText = true },
                                            )
                                        }
                                        // Quick properties bar: status, color, stroke and clipboard,
                                        // without opening the style dialog.
                                        MarkStatusChip(
                                            status = selectedMark.status,
                                            enabled = editable,
                                            onClick = { cycleMarkStatus(selectedMark) },
                                        )
                                        if (editable) {
                                            TextButton(
                                                onClick = { editStatusNote = true },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                            ) {
                                                Text(if (selectedMark.statusNote.isBlank()) "Note" else "Note ✓", maxLines = 1)
                                            }
                                        }
                                        if (selectedMark.kind.supportsStyle()) {
                                            QuickColorSwatches(
                                                color = selectedMark.color,
                                                onPick = { argb -> restyleMark(selectedMark) { it.copy(color = argb) } },
                                            )
                                            TextButton(
                                                onClick = { restyleMark(selectedMark) { style -> style.copy(width = selectedMark.nextStrokeWidth()) } },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                            ) {
                                                Text("${selectedMark.width.roundToInt()}pt")
                                            }
                                        }
                                        if (editable) {
                                            ToolTooltipIconButton(
                                                label = "Copy",
                                                iconRes = R.drawable.ic_plan_duplicate,
                                                onClick = { editorViewModel.copyMarkToClipboard(selectedMark) },
                                            )
                                            if (copiedMark != null) {
                                                TextButton(
                                                    onClick = ::pasteCopiedMark,
                                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                                ) { Text("Paste here") }
                                            }
                                        }
                                        val placed = selectedMark.symbol
                                        if (placed != null) {
                                            SelectedSymbolControls(
                                                drawing = drawing,
                                                mark = selectedMark,
                                                placement = placed,
                                                onReplace = { replaceMark(it) },
                                                onChangeClass = { reclassifying = selectedMark.id },
                                                onReject = { openCorrection(selectedMark.id) },
                                                onNext = {
                                                    SymbolReview.nextPending(drawing, page, selectedMark.id)?.let { next ->
                                                        clearSelection()
                                                        selectedMarkId = next.id
                                                    }
                                                },
                                                onCircuit = { editMarkCircuit = true },
                                                onArea = { editMarkArea = true },
                                            )
                                        }
                                        if (selectedMark.kind.supportsStyle()) {
                                            val markStyle = MarkupToolStyle.fromMark(selectedMark)
                                            ToolTooltipIconButton(
                                                label = "Markup style",
                                                iconRes = R.drawable.ic_plan_palette,
                                                badgeDotColor = markStyle.color,
                                                onClick = { session = session.open(EditorDialog.EditMarkStyle(selectedMark.id)) },
                                            )
                                        }
                                        ToolTooltipIconButton(
                                            label = "Duplicate mark",
                                            iconRes = R.drawable.ic_plan_duplicate,
                                            onClick = {
                                                val duplicate = selectedMark.copy(id = newId()).move(12.0, 12.0)
                                                addMark(duplicate)
                                                selectedMarkId = duplicate.id
                                            },
                                        )
                                        ToolTooltipIconButton(
                                            label = "Delete mark",
                                            iconRes = CoreR.drawable.ic_delete,
                                            tint = MaterialTheme.colorScheme.error,
                                            onClick = { deleteMark(selectedMark) },
                                        )
                                        if (mode == DrawingMode.Adjust) {
                                            FilterChip(
                                                selected = multiSelectMode,
                                                onClick = { multiSelectMode = !multiSelectMode },
                                                label = { Text("Multi-select", maxLines = 1) },
                                                modifier = Modifier.padding(start = 4.dp),
                                            )
                                        }
                                    }
                                    selectedPath != null -> {
                                        val path = selectedPath.path
                                        val edge = selectedEdge
                                        val vertex = selectedVertex
                                        Text(selectedPath.label, Modifier.padding(8.dp), style = MaterialTheme.typography.labelLarge)
                                        Text("Tap an edge or vertex to edit. Drag a vertex to move it.",
                                            Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.labelSmall)
                                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                                            TextButton(enabled = edge != null && path.points.size < PlanPath.MAX_VERTICES, onClick = {
                                                if (edge != null) {
                                                    val a = path.points[edge]
                                                    val b = path.edgeEnd(edge)
                                                    val next = path.insertVertex(edge, PlanPoint((a.x + b.x) / 2, (a.y + b.y) / 2))
                                                    replacePath(path, next)
                                                    if (next != null) {
                                                        selectedVertex = edge + 1
                                                        selectedEdge = null
                                                    }
                                                }
                                            }) { Text("Add vertex") }
                                            TextButton(enabled = vertex != null && path.points.size > (if (path.closed) 3 else 2), onClick = {
                                                if (vertex != null) {
                                                    val next = path.removeVertex(vertex)
                                                    replacePath(path, next)
                                                    if (next != null) selectedVertex = null
                                                }
                                            }) { Text("Remove vertex") }
                                            TextButton(onClick = {
                                                editDrawing { d -> d.copy(paths = d.paths.filterNot { it.id == path.id }) }
                                                clearSelection()
                                            }) { Text("Delete") }
                                        }
                                    }
                                    mode == DrawingMode.Symbol && symbol != null -> {
                                        val active = checkNotNull(symbol)
                                        val symbolMarks = marks.filter { it.symbol?.deviceId == active.deviceId && it.symbol?.counts == true }
                                        val groupTotal = when (countGrouping) {
                                            CountGrouping.DEVICE -> symbolMarks.size
                                            CountGrouping.CIRCUIT -> symbolMarks.count { it.circuitTag == circuitTag }
                                            CountGrouping.AREA -> symbolMarks.count { it.areaTag == areaTag }
                                        }
                                        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                                            TextButton(onClick = { session = session.open(EditorDialog.PickSymbol) }) {
                                                SymbolPreview(active, 20.dp)
                                                Spacer(Modifier.width(6.dp))
                                                Text("${active.name} · $groupTotal  ▾", maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.sizeIn(maxWidth = 200.dp))
                                            }
                                            SymbolSizeButtons(
                                                size = symbolSize,
                                                onSize = {
                                                    symbolSize = it
                                                    views.edit().putFloat("${drawing.id}/symbolSize", it.toFloat()).apply()
                                                },
                                            )
                                            TextButton(onClick = { symbolRotation = PlanSymbolPlacement.normalizeDegrees(symbolRotation + 90.0) }) {
                                                Text("${symbolRotation.roundToInt()}°")
                                            }
                                            TextButton(onClick = { recognizeOpen = true }) { Text("Recognize") }
                                            if (pagePending > 0) TextButton(onClick = { reviewOpen = true }) { Text("Review $pagePending") }
                                            if (detectionCorrections.isNotEmpty()) {
                                                val items = detectionCorrections
                                                TextButton(onClick = {
                                                    val now = System.currentTimeMillis()
                                                    val text = DetectionFeedbackExporter.encode(items, now)
                                                    val intent = ProjectSharing.shareFileIntent(
                                                        context = context,
                                                        fileName = "Construction Calc detection corrections $now.json",
                                                        mimeType = ProjectCodec.MIME_TYPE,
                                                        subject = "Construction Calc detection corrections",
                                                        body = "${items.size} correction(s) exported for retraining.",
                                                    ) { output -> output.write(text.toByteArray()) }
                                                    scope.launch {
                                                        runCatching { context.startActivity(intent) }
                                                            .onFailure { host.showMessage(it.message ?: "Couldn't export corrections.") }
                                                    }
                                                }) { Text("Corrections (${items.size})") }
                                            }
                                            TextButton(onClick = {
                                                val nextIndex = (CountGrouping.entries.indexOf(countGrouping) + 1) % CountGrouping.entries.size
                                                countGrouping = CountGrouping.entries[nextIndex]
                                            }) { Text("By: ${countGrouping.label}") }
                                            TextButton(onClick = { editCircuit = true }) { Text(circuitTag.ifBlank { "Circuit" }) }
                                            TextButton(onClick = { editArea = true }) { Text(areaTag.ifBlank { "Area" }) }
                                            TextButton(onClick = { session = session.open(EditorDialog.Takeoff) }) { Text("Totals") }
                                        }
                                    }
                                    mode == DrawingMode.Eraser -> Row(
                                        Modifier.horizontalScroll(rememberScrollState()),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        for (option in EraserMode.entries) {
                                            TextButton(onClick = { eraserMode = option }) {
                                                Text(if (eraserMode == option) "• ${option.label}" else option.label)
                                            }
                                        }
                                        TextButton(onClick = { eraserSizeOpen = true }) {
                                            Text("Size ${prefs.eraserSizeDp}dp")
                                        }
                                        ToolTooltipIconButton(
                                            label = if (highlightsVisible) "Hide highlights" else "Show highlights",
                                            iconRes = if (highlightsVisible) R.drawable.ic_plan_visibility else R.drawable.ic_plan_visibility_off,
                                            selected = !highlightsVisible,
                                            onClick = ::toggleHighlights,
                                        )
                                    }
                                    mode == DrawingMode.Reference -> {
                                        val draft = calibrationDraft.orEmpty()
                                        val previewSummary = rememberCalibrationSummary(draftDrawing.calibration, page)
                                        val statusText = when {
                                            session.firstPoint != null -> "Calibrate · Point 2 (or drag handles)"
                                            draft.isEmpty() -> "Calibrate · Place a known dimension"
                                            else -> "Calibrate · ${draft.size} dim(s) · ${previewSummary.status.label}"
                                        }
                                        Text(
                                            statusText,
                                            Modifier.padding(start = 8.dp, top = 6.dp, end = 8.dp),
                                            style = MaterialTheme.typography.labelLarge,
                                        )
                                        Row(
                                            Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            if (session.firstPoint != null) {
                                                TextButton(onClick = { session = session.copy(op = EditOp.Idle) }) { Text("Clear pt") }
                                            }
                                            TextButton(
                                                onClick = { session = session.open(EditorDialog.StagedCalibrationList) },
                                                enabled = draft.isNotEmpty(),
                                            ) { Text("Dims (${draft.size})") }
                                            val refSpanMode = prefs.spanInputModeFor(DrawingMode.Reference)
                                            TextButton(onClick = {
                                                val next = if (refSpanMode == SpanInputMode.POINTS_ON_RELEASE) SpanInputMode.DRAG_ACROSS else SpanInputMode.POINTS_ON_RELEASE
                                                DrawingsSettings.setSpanInputMode(prefsStore, DrawingMode.Reference, next)
                                            }) { Text(refSpanMode.shortLabel) }
                                            FilledTonalButton(
                                                onClick = {
                                                    val committed = applyDraftToDrawing(draft)
                                                    editDrawing {
                                                        it.copy(calibration = committed.calibration, zones = committed.zones)
                                                    }
                                                    DrawingsSettings.setShowCalibrationLayer(prefsStore, true)
                                                    val finalStatus = CalibrationDiagnostics.evaluate(committed.calibration, page).status.label
                                                    host.showMessage("Calibration applied · $finalStatus (${draft.size} dim(s))")
                                                    calibrationDraft = null
                                                    switchMode(DrawingMode.Adjust)
                                                },
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                            ) { Text("Submit") }
                                            TextButton(onClick = {
                                                calibrationDraft = null
                                                switchMode(DrawingMode.Adjust)
                                            }) { Text("Cancel") }
                                        }
                                    }
                                    mode == DrawingMode.Zone -> Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            if (session.firstPoint != null) "Tap the opposite zone corner."
                                            else "Tap or drag opposite zone corners.",
                                            Modifier.padding(8.dp),
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                        TextButton(onClick = { switchMode(DrawingMode.Adjust) }) { Text("Cancel") }
                                    }
                                    mode == DrawingMode.Area && routePoints.isEmpty() -> {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                "Tap corners of an area",
                                                Modifier.padding(8.dp),
                                                style = MaterialTheme.typography.labelMedium,
                                            )
                                            OrthoToggleChip(locked = orthoLock, onLockedChange = { orthoLock = it })
                                        }
                                    }
                                    mode == DrawingMode.Area && routePoints.isNotEmpty() -> {
                                        val areaPath = remember(page, routePoints) {
                                            if (routePoints.size >= 3) PlanPath.fromTrace(page, routePoints, closed = true) else null
                                        }
                                        val areaMeasured = remember(drawing, areaPath) {
                                            areaPath?.let { drawing.measurePath(it) as? PlanPathMeasurement.Measured }
                                        }
                                        AreaControls(
                                            vertexCount = routePoints.size,
                                            areaPathValid = areaPath != null,
                                            areaMeasured = areaMeasured,
                                            routeSummary = routeSummary,
                                            scale = routePoints.getOrNull(1)?.let { scaleFor(routePoints.first(), it) },
                                            onUndoPoint = { session = session.withRoute(routePoints.dropLast(1)) },
                                            onSaveArea = { saveTrace(closed = true) },
                                            onClear = { session = session.withRoute(emptyList()) },
                                        )
                                    }
                                    mode == DrawingMode.Route && routePoints.isEmpty() -> {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            TextButton(onClick = { editCircuit = true }) { Text(circuitTag.ifBlank { "Circuit" }) }
                                            OrthoToggleChip(locked = orthoLock, onLockedChange = { orthoLock = it })
                                        }
                                    }
                                    routePoints.isNotEmpty() -> RouteControls(
                                        routeSummary = routeSummary,
                                        scale = routePoints.getOrNull(1)?.let { scaleFor(routePoints.first(), it) },
                                        finished = routeFinished,
                                        onUndoPoint = { session = session.withRoute(routePoints.dropLast(1)); routeFinished = false },
                                        onFinish = { routeFinished = true },
                                        onContinue = { routeFinished = false },
                                        onSaveLegs = { summary ->
                                            val legs = summary.legs.map { leg ->
                                                PlanMeasurement(page = page, zoneId = leg.zoneId, first = leg.from, second = leg.to)
                                            }
                                            editDrawing { it.copy(measurements = it.measurements + legs) }
                                            session = session.withRoute(emptyList())
                                            routeFinished = false
                                            host.showMessage("Saved ${legs.size} leg(s) as measurements.")
                                        },
                                        onSavePath = { saveTrace(it) },
                                        vertexCount = routePoints.size,
                                        onSendRoute = { session = session.open(EditorDialog.SendRoute) },
                                    )
                                    session.firstPoint != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                                        val isTwoPt = prefs.spanInputModeFor(mode) == SpanInputMode.POINTS_ON_RELEASE
                                        Text(
                                            when (mode) {
                                                DrawingMode.Callout -> "Place the text box."
                                                DrawingMode.CloudCallout -> "Tap the opposite cloud corner."
                                                else -> if (isTwoPt) "Aim & release point 2." else "Tap the second point."
                                            },
                                            Modifier.padding(8.dp),
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                        if (mode.supportsOrtho) {
                                            OrthoToggleChip(
                                                locked = orthoLock,
                                                onLockedChange = { orthoLock = it },
                                            )
                                        }
                                        TextButton(onClick = { session = session.copy(op = EditOp.Idle) }) { Text("Clear") }
                                        if (activeToolStyle != null) {
                                            TextButton(onClick = { session = session.open(EditorDialog.EditMarkStyle(null)) }) {
                                                Text("Style")
                                            }
                                        }
                                    }
                                    result != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                                        val (measurement, length) = result
                                        val alreadyPublished = measurement.id in publishedMeasurements
                                        TextButton(
                                            onClick = {
                                                if (selectedMeasurement != null || length == null) {
                                                    session = session.open(EditorDialog.EditMeasurement(measurement.id))
                                                } else publish(measurement, length)
                                            },
                                            modifier = Modifier.weight(1f, fill = false),
                                        ) {
                                            val value = length?.let { "≈ ${settings.format(it)}" } ?: "Uncalibrated"
                                            Column {
                                                // After publishing, the control says so and offers a re-publish,
                                                // instead of the bare "Use" that read like a one-shot switch.
                                                val action = when {
                                                    selectedMeasurement != null || length == null -> "Edit"
                                                    alreadyPublished -> "Publish again"
                                                    else -> "Publish"
                                                }
                                                val prefix = if (alreadyPublished && length != null) "Published ✓ · " else ""
                                                Text(
                                                    "$prefix$value · $action",
                                                    style = MaterialTheme.typography.labelLarge,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                if (length != null) {
                                                    Text(
                                                        scaleFor(measurement.first, measurement.second),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                        }
                                        if (mode == DrawingMode.Measure) {
                                            val mSpan = prefs.spanInputModeFor(DrawingMode.Measure)
                                            TextButton(onClick = {
                                                val next = if (mSpan == SpanInputMode.POINTS_ON_RELEASE) SpanInputMode.DRAG_ACROSS else SpanInputMode.POINTS_ON_RELEASE
                                                DrawingsSettings.setSpanInputMode(prefsStore, DrawingMode.Measure, next)
                                            }) { Text(mSpan.shortLabel, maxLines = 1) }
                                        }
                                    }
                                    mode == DrawingMode.Measure -> Row(verticalAlignment = Alignment.CenterVertically) {
                                        val mSpan = prefs.spanInputModeFor(DrawingMode.Measure)
                                        TextButton(onClick = { session = session.open(EditorDialog.Calibration) }) {
                                            Text("Scale · ${docSummary.status.label}")
                                        }
                                        TextButton(onClick = {
                                            val next = if (mSpan == SpanInputMode.POINTS_ON_RELEASE) SpanInputMode.DRAG_ACROSS else SpanInputMode.POINTS_ON_RELEASE
                                            DrawingsSettings.setSpanInputMode(prefsStore, DrawingMode.Measure, next)
                                        }) { Text(mSpan.shortLabel) }
                                    }
                                    activeToolStyle != null -> Row(
                                        Modifier.horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        val quickSwatches = if (mode == DrawingMode.Highlight) {
                                            listOf(
                                                MarkupColorOption("Yellow", 0xFFFFE43CL),
                                                MarkupColorOption("Green", 0xFF2E7D32L),
                                                MarkupColorOption("Blue", 0xFF155CBDL),
                                                MarkupColorOption("Red", 0xFFC62828L),
                                                MarkupColorOption("Orange", 0xFFE65100L),
                                            )
                                        } else {
                                            listOf(
                                                MarkupColorOption("Blue", 0xFF155CBDL),
                                                MarkupColorOption("Red", 0xFFC62828L),
                                                MarkupColorOption("Green", 0xFF2E7D32L),
                                                MarkupColorOption("Orange", 0xFFE65100L),
                                                MarkupColorOption("Black", 0xFF111111L),
                                            )
                                        }
                                        for (swatch in quickSwatches) {
                                            val isSelectedColor = (activeToolStyle.color and 0xFFFFFFL) == (swatch.argb and 0xFFFFFFL)
                                            val ringColor = if (isSelectedColor) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                                            // 48dp hit target around a compact dot.
                                            Box(
                                                Modifier
                                                    .size(MIN_TOUCH_TARGET)
                                                    .clip(CircleShape)
                                                    .clickable {
                                                        styleStore.save(mode, activeToolStyle.copy(color = swatch.argb))
                                                        styleVersion++
                                                    }
                                                    .semantics {
                                                        contentDescription = "Color ${swatch.name}"
                                                        selected = isSelectedColor
                                                    },
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Box(
                                                    Modifier
                                                        .size(26.dp)
                                                        .clip(CircleShape)
                                                        .background(Color(swatch.argb.toInt()))
                                                        .border(if (isSelectedColor) 2.5.dp else 1.dp, ringColor, CircleShape),
                                                )
                                            }
                                        }
                                        TextButton(
                                            onClick = { session = session.open(EditorDialog.EditMarkStyle(null)) },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        ) {
                                            Icon(painterResource(R.drawable.ic_plan_palette), contentDescription = "More style options", Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("${activeToolStyle.width.roundToInt()}pt")
                                        }
                                        if (mode == DrawingMode.Highlight) {
                                            ToolTooltipIconButton(
                                                label = if (highlightsVisible) "Hide highlights" else "Show highlights",
                                                iconRes = if (highlightsVisible) R.drawable.ic_plan_visibility else R.drawable.ic_plan_visibility_off,
                                                selected = !highlightsVisible,
                                                onClick = ::toggleHighlights,
                                            )
                                        }
                                        // Named presets: one tap restyles (and where needed re-tools).
                                        PresetChipsRow(presets = presets, activeMode = mode, onApply = ::applyPreset)
                                    }
                                    mode == DrawingMode.Adjust -> Row(
                                        Modifier.horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        FilterChip(
                                            selected = multiSelectMode,
                                            onClick = { multiSelectMode = !multiSelectMode },
                                            label = { Text("Multi-select", maxLines = 1) },
                                        )
                                        Text(
                                            if (multiSelectMode) "Drag a box to select markups" else "Tap to select · drag to pan",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                        )
                                    }
                                }
                                if (hasPasteAction) {
                                    Row(
                                        Modifier.padding(vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        FilledTonalButton(
                                            onClick = ::pasteCopiedMark,
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                        ) {
                                            Icon(painterResource(R.drawable.ic_plan_duplicate), contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Paste here")
                                        }
                                        IconButton(onClick = { editorViewModel.clearMarkClipboard() }) {
                                            Icon(painterResource(CoreR.drawable.ic_close), contentDescription = "Clear copied markup", modifier = Modifier.size(18.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (selectedMark != null && editText) {
                        key(selectedMark.id) {
                            val isOptionalText = selectedMark.kind == PlanMarkKind.DIMENSION || selectedMark.kind == PlanMarkKind.PHOTO || selectedMark.kind == PlanMarkKind.CLOUD
                            val textDialogTitle = when (selectedMark.kind) {
                                PlanMarkKind.DIMENSION -> "Dimension label"
                                PlanMarkKind.PHOTO -> "Photo caption"
                                PlanMarkKind.CLOUD, PlanMarkKind.CLOUD_CALLOUT -> "Cloud note"
                                PlanMarkKind.CALLOUT -> "Arrow callout text"
                                else -> "Edit text"
                            }
                            TextMarkupDialog(
                                onDismiss = { editText = false },
                                initial = selectedMark.text,
                                title = textDialogTitle,
                                label = if (selectedMark.kind == PlanMarkKind.DIMENSION || selectedMark.kind == PlanMarkKind.PHOTO) "Label" else "Text",
                                helperText = if (selectedMark.kind == PlanMarkKind.DIMENSION) {
                                    "Measured: ${formatDimension(selectedMark)}. Enter an optional prefix label:"
                                } else null,
                                allowEmpty = isOptionalText,
                            ) { text ->
                                replaceMark(selectedMark.copy(text = text))
                                editText = false
                            }
                        }
                    }
                    if (selectedMark != null && editStatusNote) {
                        key(selectedMark.id) {
                            StatusNoteDialog(
                                initialStatus = selectedMark.status,
                                initialNote = selectedMark.statusNote,
                                onDismiss = { editStatusNote = false },
                                onSave = { nextStatus, nextNote ->
                                    val changed = nextStatus != selectedMark.status || nextNote != selectedMark.statusNote
                                    replaceMark(
                                        selectedMark.copy(
                                            status = nextStatus,
                                            statusNote = nextNote,
                                            statusUpdatedAtEpochMs = if (changed) System.currentTimeMillis() else selectedMark.statusUpdatedAtEpochMs,
                                        ),
                                    )
                                    editStatusNote = false
                                },
                            )
                        }
                    }
                    if (editable && !fullScreen && !sheetSearchOpen) {
                        EditorTools(
                            mode = mode,
                            vertical = verticalToolbar,
                            pinnedTools = prefs.pinnedTools,
                            collapsed = toolbarCollapsed,
                            onCollapsedChange = { toolbarCollapsed = it },
                            scaleLocked = drawing.scaleLocked,
                            toolColors = toolColors,
                            onMode = { switchMode(it) },
                            onCustomizeToolbar = { customizeToolbarOpen = true },
                            modifier = if (verticalToolbar) {
                                Modifier.align(Alignment.CenterEnd).padding(end = 8.dp, top = 8.dp, bottom = 64.dp)
                            } else {
                                Modifier.align(Alignment.BottomCenter).padding(horizontal = 8.dp, vertical = 8.dp)
                            },
                        )
                    }
                }
                if (dockedInspector && !fullScreen) {
                    when (session.dialog) {
                        EditorDialog.MarkupsList -> MarkupsListDialog(
                            project = project,
                            currentDrawingId = drawing.id,
                            currentPage = page,
                            currentLabels = labels.toMap(),
                            formatMeasure = formatDimension,
                            editable = editable,
                            onJump = { entry -> jumpToMark(entry, keepInspectorOpen = true) },
                            onStatusChange = { drawingId, markId, status, now -> setMarkStatus(drawingId, markId, status, now) },
                            onStatusNoteChange = { drawingId, markId, status, note, now -> setMarkStatusNote(drawingId, markId, status, note, now) },
                            onSetFilteredStatus = { status, entries -> setFilteredStatus(entries, status) },
                            onExportCsv = { csv -> shareCsv("$baseName markups.csv", "Markups", csv) },
                            onDismiss = { session = session.closeDialog() },
                            docked = true,
                        )
                        EditorDialog.Takeoff -> TakeoffDialog(
                            project = project,
                            drawing = drawing,
                            onShowRoute = { route ->
                                session = session.goToPage(route.page)
                                    .withMode(DrawingMode.Adjust)
                                    .copy(dialog = EditorDialog.Takeoff, focusedRouteId = route.id)
                                focusPulseSerial++
                            },
                            onExportCsv = { csv -> shareCsv("$baseName takeoff.csv", "Takeoff totals", csv) },
                            onDismiss = { session = session.closeDialog() },
                            docked = true,
                        )
                        else -> Unit
                    }
                }
            }
        }
    }
    EditorDialogs(
        circuitTag = circuitTag,
        baseName = baseName,
        session = session,
        project = project,
        drawing = drawing,
        previewDrawing = draftDrawing,
        calibrationDraft = calibrationDraft,
        page = page,
        pageCount = pageCount ?: 1,
        labels = labels.toMap(),
        pageSize = pageSize,
        pageZones = pageZones,
        zone = zone,
        fittedMeasurements = fittedMeasurements,
        pagePaths = pagePaths,
        marks = marks,
        routeSummary = routeSummary,
        editable = editable,
        styleStore = styleStore,
        onStyleUpdated = { styleVersion++ },
        onSession = {
            if (it.page != page) clearSelection()
            if (it.op == EditOp.Idle) routeFinished = false
            session = it
        },
        onCalibrationDraftChange = { calibrationDraft = it },
        onStartCalibrating = { switchMode(DrawingMode.Reference) },
        onStartZone = { switchMode(DrawingMode.Zone) },
        onToggleScaleLock = ::toggleScaleLock,
        onSubmitCalibrationDraft = { draft ->
            val committed = applyDraftToDrawing(draft)
            editDrawing { it.copy(calibration = committed.calibration, zones = committed.zones) }
            DrawingsSettings.setShowCalibrationLayer(prefsStore, true)
            val finalStatus = CalibrationDiagnostics.evaluate(committed.calibration, page).status.label
            host.showMessage("Calibration applied · $finalStatus (${draft.size} dim(s))")
            calibrationDraft = null
            switchMode(DrawingMode.Adjust)
        },
        editDrawing = { editDrawing(it) },
        addMark = { addMark(it) },
        replaceMark = { replaceMark(it) },
        deleteMark = { deleteMark(it) },
        onPickSymbol = {
            editorViewModel.selectSymbol(it)
            views.edit().putString("${drawing.id}/symbol", it.id).apply()
        },
        onOpenSettings = { settingsOpen = true },
        onOpenMark = { mark ->
            when (mark.kind) {
                PlanMarkKind.PHOTO -> session = session.open(EditorDialog.ViewPhoto(mark.id))
                PlanMarkKind.DETAIL_LINK -> {
                    clearSelection()
                    onJumpToSheet(mark.targetDrawingId ?: drawing.id, mark.targetPage ?: page, page)
                }
                else -> Unit
            }
        },
        publish = { m, q -> publish(m, q) },
        onSendRouteToRun = onSendRouteToRun,
        onJumpToMark = { entry -> jumpToMark(entry) },
        visibilityFilter = visibilityFilter,
        formatMeasure = formatDimension,
        onMarkStatusChange = { drawingId, markId, status, now -> setMarkStatus(drawingId, markId, status, now) },
        onMarkStatusNoteChange = { drawingId, markId, status, note, now -> setMarkStatusNote(drawingId, markId, status, note, now) },
        onSetFilteredStatus = { status, entries -> setFilteredStatus(entries, status) },
        onShareCsv = { name, subject, csv -> shareCsv(name, subject, csv) },
        onChangeVisibilityFilter = { editorViewModel.setVisibilityFilter(it) },
        presetStore = presetStore,
        onPresetSaved = { message -> host.showMessage(message); presetVersion++; styleVersion++ },
        onPresetDeleted = { message -> host.showMessage(message); presetVersion++; styleVersion++ },
        suppressInspectorDialogs = dockedInspector,
    )
}

    if (recognizeOpen) {
        RecognizeDialog(
            status = detector.status,
            file = file,
            page = page,
            pageCount = pageCount ?: 1,
            drawingCount = project.drawings.size,
            labels = labels.toMap(),
            onRun = ::startRecognition,
            onDismiss = { recognizeOpen = false },
        )
    }
    if (recognizing) {
        RecognitionProgressDialog(recognition) { editorViewModel.cancelRecognition() }
    }
    if (reviewOpen) {
        SymbolReviewDialog(
            drawing = drawing,
            page = page,
            editable = editable,
            onEdit = { editDrawing(it) },
            onChangeClass = { from -> reclassifying = "class:$from" },
            onNext = {
                reviewOpen = false
                if (mode != DrawingMode.Adjust) switchMode(DrawingMode.Adjust)
                SymbolReview.nextPending(drawing, page, null)?.let { selectedMarkId = it.id }
            },
            onDismiss = { reviewOpen = false },
        )
    }
    reclassifying?.let { target ->
        val classFrom = target.removePrefix("class:").takeIf { target.startsWith("class:") }
        val mark = if (classFrom == null) drawing.marks.firstOrNull { it.id == target } else null
        if (classFrom == null && mark?.symbol == null) {
            reclassifying = null
        } else {
            SymbolDialog(
                onDismiss = { reclassifying = null },
                title = if (classFrom != null) "Change all to…" else "Change symbol to…",
                currentDeviceId = classFrom ?: mark?.symbol?.deviceId,
            ) { choice ->
                reclassifying = null
                if (classFrom != null) editDrawing { SymbolReview.reclassifyClass(it, page, classFrom, choice) }
                else if (mark != null) editDrawing { reclassifySymbol(it, mark, choice) }
            }
        }
    }

    incorrectMarkId?.let { markId ->
        val incorrectMark = drawing.marks.firstOrNull { it.id == markId }
        val manifest = detector.manifest
        val predicted = incorrectMark?.symbol
        if (incorrectMark == null || predicted == null || manifest == null ||
            predicted.source != PlanSymbolSource.DETECTED
        ) {
            incorrectMarkId = null
        } else {
            DetectionFeedbackDialog(
                mark = incorrectMark,
                drawing = drawing,
                catalog = DeviceCatalog.bundled,
                manifest = manifest,
                onDismiss = { incorrectMarkId = null },
                onSubmit = { kind, correctedDeviceId, note ->
                    val width = pageSize?.width?.toDouble() ?: incorrectMark.points.first().let { it.x * 2.0 }
                    val height = pageSize?.height?.toDouble() ?: incorrectMark.points.first().let { it.y * 2.0 }
                    val item = detectionCorrectionFor(
                        mark = incorrectMark,
                        drawingId = drawing.id,
                        drawingName = drawing.name,
                        drawingSha256 = drawing.sha256,
                        pageWidth = width,
                        pageHeight = height,
                        kind = kind,
                        model = manifest,
                        correctedDeviceId = correctedDeviceId,
                        note = note,
                        now = System.currentTimeMillis(),
                    )
                    detectionCorrections = feedbackStore.add(item)
                    editDrawing { SymbolReview.setState(it, setOf(incorrectMark.id), PlanReviewState.REJECTED) }
                    incorrectMarkId = null
                    host.showMessage("Saved correction for retraining")
                    SymbolReview.nextPending(drawing, page, incorrectMark.id)?.let { selectedMarkId = it.id }
                },
            )
        }
    }

    if (settingsOpen) DrawingSettingsDialog { settingsOpen = false }
    if (customizeToolbarOpen) CustomizeToolbarDialog { customizeToolbarOpen = false }
    if (eraserSizeOpen) {
        EraserSizeDialog(
            initialDp = prefs.eraserSizeDp,
            onDismiss = { eraserSizeOpen = false },
            onConfirm = { dp ->
                DrawingsSettings.setEraserSizeDp(prefsStore, dp)
                eraserSizeOpen = false
            },
        )
    }

    if (editMarkCircuit && selectedMark != null) {
        CircuitTagDialog(selectedMark.circuitTag, onDismiss = { editMarkCircuit = false }) { tag ->
            replaceMark(selectedMark.copy(circuitTag = tag))
            editMarkCircuit = false
        }
    }

    if (editMarkArea && selectedMark != null) {
        AreaTagDialog(selectedMark.areaTag, onDismiss = { editMarkArea = false }) { tag ->
            replaceMark(selectedMark.copy(areaTag = tag))
            editMarkArea = false
        }
    }

    if (editCircuit) {
        CircuitTagDialog(circuitTag, onDismiss = { editCircuit = false }) { tag ->
            circuitTag = tag
            views.edit().putString("${drawing.id}/circuit", tag).apply()
            editCircuit = false
        }
    }

    if (editArea) {
        AreaTagDialog(areaTag, onDismiss = { editArea = false }) { tag ->
            areaTag = tag
            views.edit().putString("${drawing.id}/area", tag).apply()
            editArea = false
        }
    }
}

@Composable
private fun SheetSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    activeIndex: Int,
    total: Int,
    searching: Boolean,
    status: String?,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
    onHighlightAll: (() -> Unit)? = null,
    onCountAll: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Surface(
        tonalElevation = 6.dp,
        shadowElevation = 4.dp,
        shape = MaterialTheme.shapes.medium,
        modifier = modifier.fillMaxWidth(),
    ) {
        val hasBatchActions = onHighlightAll != null || onCountAll != null
        Column(Modifier.padding(bottom = if (status != null || hasBatchActions) 6.dp else 0.dp)) {
            Row(
                Modifier.padding(start = 10.dp, end = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painterResource(R.drawable.ic_plan_search),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = MIN_TOUCH_TARGET)
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (query.isEmpty()) {
                        Text(
                            "Find in sheet…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    val focusRequester = remember { FocusRequester() }
                    LaunchedEffect(Unit) {
                        focusRequester.requestFocus()
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = { onQueryChange(it.take(120)) },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { onNext() }),
                        modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                    )
                }
                val countText = when {
                    searching -> "…"
                    query.isBlank() -> ""
                    total == 0 -> "0 / 0"
                    else -> "${activeIndex + 1} / $total"
                }
                if (countText.isNotEmpty()) {
                    Text(
                        countText,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (total == 0 && !searching) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
                IconButton(onClick = onPrev, enabled = total > 0) {
                    Icon(painterResource(R.drawable.ic_plan_prev), contentDescription = "Previous match")
                }
                IconButton(onClick = onNext, enabled = total > 0) {
                    Icon(painterResource(R.drawable.ic_plan_next), contentDescription = "Next match")
                }
                IconButton(onClick = onClose) {
                    Icon(painterResource(CoreR.drawable.ic_close), contentDescription = "Close search")
                }
            }
            if (status != null) {
                Text(
                    status,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp),
                )
            }
            if (hasBatchActions) {
                Row(
                    Modifier.padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onHighlightAll != null) {
                        TextButton(
                            onClick = onHighlightAll,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("Highlight all ($total)", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    if (onCountAll != null) {
                        TextButton(
                            onClick = onCountAll,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("Count all ($total)", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AreaControls(
    vertexCount: Int,
    areaPathValid: Boolean,
    areaMeasured: PlanPathMeasurement.Measured?,
    routeSummary: RouteSummary?,
    scale: String?,
    onUndoPoint: () -> Unit,
    onSaveArea: () -> Unit,
    onClear: () -> Unit,
) {
    val settings = rememberAppSettings()
    val readout = when {
        areaMeasured?.area != null ->
            "Area ≈ ${settings.format(areaMeasured.area!!)} · Perim ≈ ${settings.format(areaMeasured.length)}"
        vertexCount >= 3 && !areaPathValid -> "Polygon edges cross · undo point"
        routeSummary != null ->
            "Length ≈ ${settings.format(routeSummary.totalHorizontalQuantity)} · ${3 - vertexCount} more corner(s)"
        else -> "Tap corners of an area"
    }
    Text(
        readout,
        style = MaterialTheme.typography.labelLarge,
        modifier = Modifier.padding(start = 8.dp, top = 6.dp, end = 8.dp),
    )
    if (scale != null) Text(scale, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelSmall)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        TextButton(onClick = onUndoPoint) { Text("Undo point") }
        FilledTonalButton(
            onClick = onSaveArea,
            enabled = areaPathValid,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        ) { Text("Save area") }
        TextButton(onClick = onClear) { Text("Clear") }
    }
}

@Composable
private fun RouteControls(
    routeSummary: RouteSummary?,
    scale: String?,
    finished: Boolean,
    onUndoPoint: () -> Unit,
    onFinish: () -> Unit,
    onContinue: () -> Unit,
    onSaveLegs: (RouteSummary) -> Unit,
    onSavePath: (closed: Boolean) -> Unit,
    vertexCount: Int,
    onSendRoute: () -> Unit,
) {
    val settings = rememberAppSettings()
    Text(
        routeSummary?.let { "≈ ${settings.format(it.totalHorizontalQuantity)} · ${it.corners.size} bends · ${it.totalBendDegrees.roundToInt()}°" }
            ?: "Tap the next route point",
        style = MaterialTheme.typography.labelLarge,
        modifier = Modifier.padding(start = 8.dp, top = 6.dp),
    )
    if (scale != null) Text(scale, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelSmall)
    if (finished) {
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton(onClick = { onSavePath(false) }) { Text("Save polyline") }
            TextButton(onClick = { onSavePath(true) }, enabled = vertexCount >= 3) { Text("Save polygon") }
        }
    }
    Row {
        if (finished && routeSummary != null) {
            TextButton(onClick = onSendRoute) { Text("Send to run") }
            TextButton(onClick = { onSaveLegs(routeSummary) }) { Text("Save legs") }
            TextButton(onClick = onContinue) { Text("Continue") }
        } else {
            TextButton(onClick = onUndoPoint) { Text("Undo point") }
            TextButton(onClick = onFinish, enabled = routeSummary != null) { Text("Finish") }
        }
    }
}

@Composable
private fun EditorDialogs(
    circuitTag: String,
    baseName: String,
    session: EditorSession,
    project: Project,
    drawing: PlanDrawing,
    previewDrawing: PlanDrawing,
    calibrationDraft: List<StagedCalibrationRef>?,
    page: Int,
    pageCount: Int,
    labels: Map<Int, SheetLabel>,
    pageSize: PageSize?,
    pageZones: List<PlanZone>,
    zone: PlanZone?,
    fittedMeasurements: List<Pair<PlanMeasurement, Quantity?>>,
    pagePaths: List<CanvasPath>,
    marks: List<PlanMark>,
    routeSummary: RouteSummary?,
    editable: Boolean,
    styleStore: MarkupStyleStore,
    onStyleUpdated: () -> Unit,
    /** Markup layers as the user left them, so the Layers dialog shows the live filter. */
    visibilityFilter: MarkupVisibilityFilter,
    /** Formats a dimension mark's measured value, the way the markups list column shows it. */
    formatMeasure: (PlanMark) -> String?,
    onJumpToMark: (MarkupListEntry) -> Unit,
    onMarkStatusChange: (drawingId: String, markId: String, status: PlanMarkStatus, now: Long) -> Unit,
    onMarkStatusNoteChange: (drawingId: String, markId: String, status: PlanMarkStatus, note: String, now: Long) -> Unit,
    onSetFilteredStatus: (status: PlanMarkStatus, entries: List<MarkupListEntry>) -> Unit,
    onShareCsv: (fileName: String, subject: String, csv: String) -> Unit,
    onChangeVisibilityFilter: (MarkupVisibilityFilter) -> Unit,
    /** Named presets, saved from the style dialog and applied from the tool dock. */
    presetStore: MarkupPresetStore,
    onPresetSaved: (String) -> Unit,
    onPresetDeleted: (String) -> Unit,
    onSession: (EditorSession) -> Unit,
    onCalibrationDraftChange: (List<StagedCalibrationRef>) -> Unit,
    onStartCalibrating: () -> Unit,
    onStartZone: () -> Unit,
    onToggleScaleLock: () -> Unit,
    onSubmitCalibrationDraft: (List<StagedCalibrationRef>) -> Unit,
    editDrawing: ((PlanDrawing) -> PlanDrawing) -> Unit,
    addMark: (PlanMark) -> Unit,
    replaceMark: (PlanMark) -> Unit,
    deleteMark: (PlanMark) -> Unit,
    onPickSymbol: (SymbolChoice) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenMark: (PlanMark) -> Unit,
    publish: (PlanMeasurement, Quantity) -> Unit,
    onSendRouteToRun: (runId: String?, newRunName: String?, segments: List<PathSegment>, route: TracedRoute) -> Unit,
    suppressInspectorDialogs: Boolean = false,
) {
    val close = { onSession(session.closeDialog()) }
    fun updateZone(updated: PlanZone) = editDrawing { d -> d.copy(zones = d.zones.map { if (it.id == updated.id) updated else it }) }
    fun deleteZone(id: String) = editDrawing { d -> d.copy(zones = d.zones.filterNot { it.id == id }) }

    when (val dialog = session.dialog) {
        null -> Unit
        is EditorDialog.NewZone -> ZoneDialog(defaultName = "Zone ${drawing.zones.size + 1}", pageSize = pageSize, onDismiss = close) { name, preset ->
            val saved = PlanZone(name = name, page = page, first = dialog.first, second = dialog.second, preset = preset)
            editDrawing { it.copy(zones = it.zones + saved) }
            onSession(
                session.withMode(if (preset == null) DrawingMode.Reference else DrawingMode.Measure)
                    .copy(selectedZoneId = saved.id),
            )
        }
        is EditorDialog.Reference -> {
            val target = previewDrawing.zones.firstOrNull { it.id == dialog.zoneId }
            val title = target?.name ?: "Document calibration (page ${page + 1})"
            val hasFit = target?.let { it.fit() != null } ?: (previewDrawing.calibration.fit(page) != null)
            ReferenceDialog(title, hasFit = hasFit, onDismiss = close) { length, check ->
                val ref = PlanReference(dialog.first, dialog.second, length, check, page = page)
                val currentDraft = calibrationDraft ?: buildList {
                    drawing.calibration.references.forEach { add(StagedCalibrationRef(zoneId = null, ref = it)) }
                    drawing.zones.forEach { z -> z.references.forEach { add(StagedCalibrationRef(zoneId = z.id, ref = it)) } }
                }
                onCalibrationDraftChange(currentDraft + StagedCalibrationRef(zoneId = dialog.zoneId, ref = ref))
                close()
            }
        }
        is EditorDialog.EditStagedReference -> {
            val currentDraft = calibrationDraft.orEmpty()
            val item = currentDraft.firstOrNull { it.id == dialog.stagedId }
            if (item == null) close()
            else {
                val target = item.zoneId?.let { id -> drawing.zones.firstOrNull { it.id == id } }
                val title = target?.name ?: "Document calibration (page ${item.ref.page + 1})"
                val hasFit = currentDraft.any { it.id != item.id && it.zoneId == item.zoneId && !it.ref.check } ||
                    (target?.preset != null || (item.zoneId == null && drawing.calibration.preset != null))
                ReferenceDialog(
                    targetName = title,
                    hasFit = hasFit,
                    initialLength = item.ref.length.toQuantity(),
                    initialCheck = item.ref.check,
                    title = "Edit calibration dimension",
                    confirmLabel = "Update",
                    onDelete = {
                        onCalibrationDraftChange(currentDraft.filterNot { it.id == item.id })
                        close()
                    },
                    onDismiss = close,
                ) { length, check ->
                    val updated = item.copy(ref = item.ref.copy(length = length, check = check))
                    onCalibrationDraftChange(currentDraft.map { if (it.id == item.id) updated else it })
                    close()
                }
            }
        }
        EditorDialog.StagedCalibrationList -> {
            val currentDraft = calibrationDraft.orEmpty()
            StagedCalibrationListDialog(
                previewDrawing = previewDrawing,
                draft = currentDraft,
                page = page,
                editable = editable,
                onEdit = { id -> onSession(session.open(EditorDialog.EditStagedReference(id))) },
                onDelete = { id -> onCalibrationDraftChange(currentDraft.filterNot { it.id == id }) },
                onSubmit = { onSubmitCalibrationDraft(currentDraft) },
                onDismiss = close,
            )
        }
        is EditorDialog.PlaceText -> TextMarkupDialog(onDismiss = close) { text ->
            val raw = PlanMark(page = page, kind = PlanMarkKind.TEXT, points = listOf(dialog.point), text = text)
            addMark(styleStore.read(DrawingMode.Text).applyTo(raw))
            close()
        }
        EditorDialog.PickSymbol -> SymbolDialog(onDismiss = close) { symbol ->
            onPickSymbol(symbol)
            close()
        }
        is EditorDialog.PlaceCallout -> TextMarkupDialog(onDismiss = close, title = "Arrow callout text") { text ->
            val raw = PlanMark(page = page, kind = PlanMarkKind.CALLOUT, points = listOf(dialog.first, dialog.second), text = text)
            addMark(styleStore.read(DrawingMode.Callout).applyTo(raw))
            close()
        }
        is EditorDialog.PlaceCloudCallout -> TextMarkupDialog(onDismiss = close, title = "Cloud note (inside cloud)") { text ->
            val raw = PlanMark(page = page, kind = PlanMarkKind.CLOUD_CALLOUT, points = listOf(dialog.first, dialog.second), text = text)
            addMark(styleStore.read(DrawingMode.CloudCallout).applyTo(raw))
            close()
        }
        is EditorDialog.PlacePhoto -> PhotoPinDialog(onDismiss = close) { sha, caption ->
            val raw = PlanMark(page = page, kind = PlanMarkKind.PHOTO, points = listOf(dialog.point), text = caption, photoSha256 = sha)
            addMark(styleStore.read(DrawingMode.Photo).applyTo(raw))
            close()
        }
        is EditorDialog.ViewPhoto -> {
            val mark = marks.firstOrNull { it.id == dialog.markId }
            if (mark == null) close()
            else PhotoViewerDialog(
                photoSha256 = mark.photoSha256,
                initialCaption = mark.text,
                editable = editable,
                onReplacePhoto = { newSha -> replaceMark(mark.copy(photoSha256 = newSha)) },
                onUpdateCaption = { caption -> replaceMark(mark.copy(text = caption)) },
                onDeletePhoto = if (editable) ({ deleteMark(mark); close() }) else null,
                onDismiss = close,
            )
        }
        is EditorDialog.PlaceDetailLink -> DetailLinkDialog(
            project = project,
            currentDrawingId = drawing.id,
            currentPage = page,
            currentPageCount = pageCount,
            currentLabels = labels,
            onDismiss = close,
        ) { targetDrawingId, targetPage, label ->
            val raw = PlanMark(
                page = page,
                kind = PlanMarkKind.DETAIL_LINK,
                points = listOf(dialog.point),
                text = label,
                targetPage = targetPage,
                targetDrawingId = targetDrawingId,
            )
            addMark(styleStore.read(DrawingMode.DetailLink).applyTo(raw))
            close()
        }
        is EditorDialog.EditDetailLink -> {
            val mark = marks.firstOrNull { it.id == dialog.markId }
            if (mark == null) close()
            else DetailLinkDialog(
                project = project,
                currentDrawingId = drawing.id,
                currentPage = page,
                currentPageCount = pageCount,
                currentLabels = labels,
                initialTargetDrawingId = mark.targetDrawingId,
                initialTargetPage = mark.targetPage,
                initialLabel = mark.text,
                onDismiss = close,
            ) { targetDrawingId, targetPage, label ->
                replaceMark(mark.copy(text = label, targetPage = targetPage, targetDrawingId = targetDrawingId))
                close()
            }
        }
        is EditorDialog.EditMarkStyle -> {
            val targetMark = dialog.markId?.let { id -> marks.firstOrNull { it.id == id } }
            if (dialog.markId != null && targetMark == null) {
                close()
            } else {
                val styleKind = targetMark?.kind ?: when (session.mode) {
                    DrawingMode.Pen -> PlanMarkKind.INK
                    DrawingMode.Highlight -> PlanMarkKind.HIGHLIGHT
                    DrawingMode.Arrow -> PlanMarkKind.ARROW
                    DrawingMode.Line -> PlanMarkKind.LINE
                    DrawingMode.Rectangle -> PlanMarkKind.RECTANGLE
                    DrawingMode.Text -> PlanMarkKind.TEXT
                    DrawingMode.Callout -> PlanMarkKind.CALLOUT
                    DrawingMode.Dimension -> PlanMarkKind.DIMENSION
                    DrawingMode.Cloud -> PlanMarkKind.CLOUD
                    DrawingMode.CloudCallout -> PlanMarkKind.CLOUD_CALLOUT
                    DrawingMode.Photo -> PlanMarkKind.PHOTO
                    DrawingMode.DetailLink -> PlanMarkKind.DETAIL_LINK
                    else -> PlanMarkKind.LINE
                }
                val initial = targetMark?.let { MarkupToolStyle.fromMark(it) } ?: styleStore.read(session.mode)
                val dialogTitle = if (targetMark != null) "Markup style" else "${session.mode.title} style"
                MarkupStyleDialog(
                    title = dialogTitle,
                    kind = styleKind,
                    initial = initial,
                    onDismiss = close,
                    presetStore = presetStore,
                    onPresetSaved = { message -> onPresetSaved(message) },
                    onPresetDeleted = { message -> onPresetDeleted(message) },
                    onConfirm = { updated ->
                        if (targetMark != null) {
                            replaceMark(updated.applyTo(targetMark))
                        } else {
                            styleStore.save(session.mode, updated)
                            onStyleUpdated()
                        }
                        close()
                    },
                )
            }
        }
        is EditorDialog.EditMeasurement -> {
            val entry = fittedMeasurements.firstOrNull { it.first.id == dialog.id }
            if (entry == null) close()
            else MeasurementDialog(
                measurement = entry.first,
                length = entry.second,
                editable = editable,
                onDismiss = close,
                onRename = { label ->
                    editDrawing { d -> d.copy(measurements = d.measurements.map { if (it.id == dialog.id) it.copy(label = label) else it }) }
                    close()
                },
                onDelete = {
                    editDrawing { d -> d.copy(measurements = d.measurements.filterNot { it.id == dialog.id }) }
                    close()
                },
                onUse = { value ->
                    publish(entry.first, value)
                    close()
                },
            )
        }
        EditorDialog.Calibration -> CalibrationDialog(
            calibration = drawing.calibration,
            page = page,
            pageSize = pageSize,
            pageZones = pageZones,
            editable = editable,
            scaleLocked = drawing.scaleLocked,
            onToggleScaleLock = onToggleScaleLock,
            onCalibrationChange = { updated -> editDrawing { it.copy(calibration = updated) } },
            onZoneChange = { updateZone(it) },
            onZoneDelete = { deleteZone(it) },
            onCalibrateFromLine = {
                close()
                onStartCalibrating()
            },
            onDrawScaleZone = {
                close()
                onStartZone()
            },
            onDismiss = close,
        )
        EditorDialog.PageItems -> PageItemsDialog(
            zone = zone,
            measurements = fittedMeasurements,
            paths = pagePaths,
            marks = marks,
            editable = editable,
            scaleLocked = drawing.scaleLocked,
            publish = publish,
            onZoneChange = { updateZone(it) },
            onZoneDelete = { deleteZone(it) },
            onMeasureEdit = { id -> onSession(session.open(EditorDialog.EditMeasurement(id))) },
            onMeasureDelete = { id -> editDrawing { it.copy(measurements = it.measurements.filterNot { m -> m.id == id }) } },
            onPathDelete = { id -> editDrawing { it.copy(paths = it.paths.filterNot { p -> p.id == id }) } },
            onMarkOpen = onOpenMark,
            onMarkDelete = { id -> editDrawing { it.copy(marks = it.marks.filterNot { m -> m.id == id }) } },
            onDismiss = close,
        )
        EditorDialog.Takeoff -> if (!suppressInspectorDialogs) TakeoffDialog(
            project = project,
            drawing = drawing,
            onShowRoute = { route ->
                onSession(session.goToPage(route.page).withMode(DrawingMode.Adjust).copy(dialog = null, focusedRouteId = route.id))
            },
            onExportCsv = { csv -> onShareCsv("$baseName takeoff.csv", "Takeoff totals", csv) },
            onDismiss = close,
        )
        EditorDialog.MarkupsList -> if (!suppressInspectorDialogs) MarkupsListDialog(
            project = project,
            currentDrawingId = drawing.id,
            currentPage = page,
            currentLabels = labels,
            formatMeasure = formatMeasure,
            editable = editable,
            onJump = onJumpToMark,
            onStatusChange = onMarkStatusChange,
            onStatusNoteChange = onMarkStatusNoteChange,
            onSetFilteredStatus = { status, entries -> onSetFilteredStatus(status, entries) },
            onExportCsv = { csv -> onShareCsv("$baseName markups.csv", "Markups", csv) },
            onDismiss = close,
        )
        EditorDialog.VisibilityFilter -> VisibilityFilterDialog(
            filter = visibilityFilter,
            marks = remember(project.drawings) { project.drawings.flatMap { it.marks } },
            editable = editable,
            onChange = onChangeVisibilityFilter,
            onDismiss = close,
        )
        EditorDialog.SendRoute -> if (routeSummary == null) close() else SendRouteToRunDialog(
            project = project,
            summary = routeSummary,
            onDismiss = close,
            onSend = { runId, newRunName, segments ->
                onSendRouteToRun(runId, newRunName, segments, TracedRoute(page, routeSummary.points, routeSummary.totalHorizontalInches, circuitTag))
                onSession(session.closeDialog().withRoute(emptyList()))
            },
        )
    }
}

private const val LINE_MAP_DELAY_MS = 400L

/**
 * Solves calibration diagnostics off the main thread and keeps the settled result on screen while a
 * new one is computed, so dragging an endpoint on a DISTORTED sheet doesn't run
 * Levenberg-Marquardt inside the frame. The work behind the solve is memoized per calibration
 * (see `CalibrationFitCache`), so this runs once per changed calibration, not per measurement.
 */
@Composable
private fun rememberCalibrationSummary(calibration: PlanCalibrationLayer, page: Int): CalibrationSummary {
    var summary by remember { mutableStateOf(CalibrationDiagnostics.evaluate(calibration, page)) }
    LaunchedEffect(calibration, page) {
        val computed = withContext(Dispatchers.Default) { CalibrationDiagnostics.evaluate(calibration, page) }
        summary = computed
    }
    return summary
}

/** [rememberCalibrationSummary] for every override zone on the page, by zone id. */
@Composable
private fun rememberZoneStatuses(zones: List<PlanZone>): Map<String, CalibrationStatus> {
    var statuses by remember {
        mutableStateOf(zones.associate { it.id to CalibrationDiagnostics.evaluateZone(it).status })
    }
    LaunchedEffect(zones) {
        val computed = withContext(Dispatchers.Default) {
            zones.associate { it.id to CalibrationDiagnostics.evaluateZone(it).status }
        }
        statuses = computed
    }
    return statuses
}

/** [rememberCalibrationSummary] for each measurement on the page, paired with its fitted length. */
@Composable
private fun rememberFittedMeasurements(drawing: PlanDrawing, page: Int): List<Pair<PlanMeasurement, Quantity?>> {
    val first = drawing.measurements.filter { it.page == page }
    var fitted by remember { mutableStateOf(first.map { it to drawing.length(it) }) }
    LaunchedEffect(drawing, page) {
        val computed = withContext(Dispatchers.Default) {
            drawing.measurements.filter { it.page == page }.map { it to drawing.length(it) }
        }
        fitted = computed
    }
    return fitted
}

/**
 * The selected markup's status, one tap along the cycle
 * Open → In progress → Resolved → Verified → Open. Reads as selected while it is not Open, the
 * same way the markups list's chip does.
 */
@Composable
private fun MarkStatusChip(
    status: PlanMarkStatus,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    FilterChip(
        selected = status != PlanMarkStatus.OPEN,
        enabled = enabled,
        onClick = onClick,
        label = { Text(status.label, maxLines = 1) },
        modifier = Modifier.semantics {
            contentDescription = "Status: ${status.label}. Tap to move to ${status.next().label}."
        },
    )
}

/** Compact color swatches for restyling the selected markup in one tap; 48dp touch targets. */
@Composable
private fun QuickColorSwatches(
    color: Long?,
    onPick: (Long) -> Unit,
) {
    val swatches = markupColorPalette.filter { it.name != "White" }
    for (option in swatches) {
        val selected = color != null && (color and 0xFFFFFFL) == (option.argb and 0xFFFFFFL)
        val ringColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        Box(
            Modifier
                .size(MIN_TOUCH_TARGET)
                .clip(CircleShape)
                .clickable { onPick(option.argb) }
                .semantics {
                    contentDescription = "Color ${option.name}"
                    this.selected = selected
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(Color(option.argb.toInt()))
                    .border(if (selected) 2.5.dp else 1.dp, ringColor, CircleShape),
            )
        }
    }
}

/** Named presets, one tap to apply; applying a preset also selects the tool it was made for. */
@Composable
private fun PresetChipsRow(
    presets: List<MarkupPreset>,
    activeMode: DrawingMode,
    onApply: (MarkupPreset) -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (preset in presets) {
            val active = preset.mode == activeMode
            val currentColor = MaterialTheme.colorScheme.primary
            AssistChip(
                onClick = { onApply(preset) },
                label = { Text(preset.name, maxLines = 1) },
                leadingIcon = {
                    Box(
                        Modifier
                            .size(14.dp)
                            .clip(CircleShape)
                            .background(Color(preset.style.color.toInt())),
                    )
                },
                border = if (active) BorderStroke(1.dp, currentColor) else null,
            )
        }
    }
}


internal fun Project.drawingRunName(runId: String): String = run(runId)?.name ?: "Run (deleted)"
