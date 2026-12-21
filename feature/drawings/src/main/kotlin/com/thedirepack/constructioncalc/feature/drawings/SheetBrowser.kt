package com.thedirepack.constructioncalc.feature.drawings

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.thedirepack.constructioncalc.core.data.PdfOutlineEntry
import com.thedirepack.constructioncalc.core.data.PdfOutlines
import com.thedirepack.constructioncalc.core.ui.R as CoreR
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@Composable
internal fun SheetBrowser(
    file: File,
    drawingSha256: String,
    drawingName: String,
    projectName: String,
    page: Int,
    count: Int,
    labels: Map<Int, SheetLabel>,
    customLabels: Map<Int, SheetLabel>,
    indexing: Boolean,
    visits: SheetVisits,
    onFavorite: (Int) -> Unit,
    onLabel: (Int, SheetLabel?) -> Unit,
    onDismiss: () -> Unit,
    onPage: (Int, String?) -> Unit,
) {
    var search by rememberSaveable { mutableStateOf("") }
    var includePdfText by rememberSaveable { mutableStateOf(false) }
    var scope by rememberSaveable { mutableStateOf(SheetScope.ALL) }
    var discipline by rememberSaveable { mutableStateOf<SheetDiscipline?>(null) }
    var disciplinesOpen by remember { mutableStateOf(false) }
    var labelPage by rememberSaveable { mutableStateOf<Int?>(null) }
    val query = normalizeSheetText(search)
    val context = LocalContext.current
    var outlines by remember(file) { mutableStateOf<List<PdfOutlineEntry>>(emptyList()) }
    var outlinesLoaded by remember(file) { mutableStateOf(false) }
    LaunchedEffect(file) {
        outlinesLoaded = false
        outlines = try {
            withContext(Dispatchers.IO) {
                PDFBoxResourceLoader.init(context.applicationContext)
                PdfOutlines.read(file, context.cacheDir)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: OutOfMemoryError) {
            emptyList()
        } catch (_: Exception) {
            emptyList()
        } finally {
            outlinesLoaded = true
        }
    }
    LaunchedEffect(outlinesLoaded, outlines) {
        if (outlinesLoaded && outlines.isEmpty() && scope == SheetScope.BOOKMARKS) {
            scope = SheetScope.ALL
        }
    }
    var textMatches by remember(file, query, includePdfText) { mutableStateOf<PdfTextMatches?>(null) }
    var textPages by remember(file, query, includePdfText) { mutableStateOf<Set<Int>>(emptySet()) }
    var ocrRequested by rememberSaveable { mutableStateOf(false) }
    var ocrMatches by remember(file, query) { mutableStateOf<Set<Int>>(emptySet()) }
    var ocrLabels by remember(file) { mutableStateOf<Map<Int, SheetLabel>>(emptyMap()) }
    var documentOcrComplete by remember(file) { mutableStateOf(false) }
    var ocrScanning by remember(file, query, includePdfText) { mutableStateOf(false) }
    var ocrProgress by remember(file, query, includePdfText) { mutableStateOf(0 to 0) }
    var ocrStatus by remember(file, query, includePdfText) { mutableStateOf<String?>(null) }
    LaunchedEffect(file, drawingSha256, query, includePdfText, ocrRequested, count) {
        if (!includePdfText || query.isEmpty()) {
            textPages = emptySet()
            ocrMatches = emptySet()
            ocrScanning = false
            ocrProgress = 0 to 0
            ocrStatus = null
            return@LaunchedEffect
        }
        delay(300)
        val detailed = try {
            withContext(Dispatchers.IO) {
                searchPdfTextDetailed(context.applicationContext, drawingSha256, file, query)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: OutOfMemoryError) {
            PdfTextSearchResult(PdfTextMatches(status = "Not enough memory to search text in this PDF."))
        } catch (_: Exception) {
            PdfTextSearchResult(PdfTextMatches(status = "PDF text could not be read."))
        }
        textMatches = detailed.matches
        textPages = detailed.textPages
        val alreadyOcrComplete = try {
            withContext(Dispatchers.IO) {
                PDFBoxResourceLoader.init(context.applicationContext)
                inspectPdfOcrState(file, context.applicationContext.cacheDir)?.ocrComplete == true
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            false
        }
        documentOcrComplete = alreadyOcrComplete
        if (!ocrRequested || alreadyOcrComplete) {
            ocrMatches = emptySet()
            ocrScanning = false
            ocrProgress = 0 to 0
            ocrStatus = null
            return@LaunchedEffect
        }
        // OCR runs only on pages that have no embedded text layer, so integrated PDF text wins.
        ocrScanning = true
        ocrMatches = emptySet()
        ocrStatus = null
        val found = linkedSetOf<Int>()
        var scanned = 0
        var failed = 0
        var outOfMemory = false
        try {
            for (index in 0 until count) {
                if (index in detailed.textPages) continue
                currentCoroutineContext().ensureActive()
                ocrProgress = (index + 1) to count
                try {
                    val page = withContext(Dispatchers.IO) {
                        ocrSheetPage(
                            context.applicationContext,
                            drawingSha256,
                            file,
                            index,
                            context.applicationContext.cacheDir,
                        )
                    }
                    scanned++
                    extractOcrTitleBlockLabel(page)?.let { inferred ->
                        if (index !in ocrLabels) ocrLabels = ocrLabels + (index to inferred)
                    }
                    if (findOcrTextHits(page, query).isNotEmpty()) {
                        found.add(index)
                        ocrMatches = found.toSet()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: OutOfMemoryError) {
                    outOfMemory = true
                    failed++
                } catch (_: Exception) {
                    failed++
                }
            }
        } finally {
            ocrScanning = false
        }
        ocrMatches = found.toSet()
        ocrStatus = when {
            outOfMemory -> "Not enough memory to scan every sheet."
            failed > 0 -> "Scanned $scanned sheet(s); $failed could not be read."
            else -> null
        }
    }
    val sheetLabels = remember(ocrLabels, labels, customLabels) { ocrLabels + labels + customLabels }
    val disciplines = remember(sheetLabels) { sheetLabels.mapValues { sheetDiscipline(it.value) } }
    val pages = remember(count, scope, visits, disciplines, discipline, query, sheetLabels, textMatches, ocrMatches) {
        visits.pages(count, scope).filter { index ->
            (discipline == null || (disciplines[index] ?: SheetDiscipline.UNCLASSIFIED) == discipline) &&
                (query.isEmpty() || (index + 1).toString() == query || sheetLabels[index]?.matches(query) == true ||
                    textMatches?.pages?.contains(index) == true || ocrMatches.contains(index))
        }.toList()
    }
    val filteredOutlines = remember(outlines, query) {
        filterOutlineEntries(outlines, query)
    }
    val listState = rememberLazyListState(page)
    val bookmarksListState = rememberLazyListState()
    val searching = includePdfText && query.isNotEmpty() && textMatches == null
    EditorDialogScaffold(
        onDismiss = onDismiss,
        title = "Sheets",
        dismissButton = { TextButton(onClick = { labelPage = page }) { Text("Label current sheet") } },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        // The sheet list is lazy, so the body scrolls itself inside the leftover height.
        scrollBody = false,
    ) {
        Text(projectName, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(drawingName, maxLines = 1, overflow = TextOverflow.Ellipsis)
        OutlinedTextField(
            value = search,
            onValueChange = {
                search = it
                listState.requestScrollToItem(0)
                bookmarksListState.requestScrollToItem(0)
            },
            label = {
                Text(
                    when {
                        scope == SheetScope.BOOKMARKS -> "Search bookmarks"
                        includePdfText -> "Sheets and PDF text"
                        else -> "Sheet number or title"
                    },
                )
            },
            trailingIcon = if (search.isNotEmpty()) {
                {
                    IconButton(onClick = {
                        search = ""
                        listState.requestScrollToItem(0)
                        bookmarksListState.requestScrollToItem(0)
                    }) {
                        Icon(painterResource(CoreR.drawable.ic_close), contentDescription = "Clear search")
                    }
                }
            } else null,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SheetScope.entries.forEach { option ->
                if (option == SheetScope.BOOKMARKS && outlines.isEmpty()) return@forEach
                FilterChip(selected = scope == option, onClick = {
                    scope = option
                    listState.requestScrollToItem(0)
                    bookmarksListState.requestScrollToItem(0)
                }, label = { Text(option.label) })
            }
        }
        if (scope == SheetScope.BOOKMARKS) {
            if (outlinesLoaded && filteredOutlines.isEmpty()) {
                Text("No matching bookmarks")
            }
            LazyColumn(state = bookmarksListState, modifier = Modifier.weight(1f)) {
                items(filteredOutlines, key = { it.index }) { (_, entry) ->
                    BookmarkRow(
                        entry = entry,
                        current = entry.page == page,
                        onOpen = { onPage(entry.page, null) },
                    )
                }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(Modifier.weight(1f, fill = false)) {
                    FilterChip(selected = discipline != null, onClick = { disciplinesOpen = true }, label = {
                        Text(discipline?.label ?: "Discipline", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    })
                    DropdownMenu(expanded = disciplinesOpen, onDismissRequest = { disciplinesOpen = false }) {
                        val available = SheetDiscipline.entries.filter {
                            it in disciplines.values || it == discipline ||
                                it == SheetDiscipline.UNCLASSIFIED && disciplines.size < count
                        }
                        (listOf(null) + available).forEach { option ->
                            DropdownMenuItem(text = { Text(option?.label ?: "All disciplines") }, onClick = {
                                discipline = option
                                disciplinesOpen = false
                                listState.requestScrollToItem(0)
                            })
                        }
                    }
                }
                FilterChip(selected = includePdfText, onClick = {
                    includePdfText = !includePdfText
                    if (!includePdfText) ocrRequested = false
                    listState.requestScrollToItem(0)
                }, label = { Text("PDF text") })
            }
            if (searching) Text("Searching PDF text…", style = MaterialTheme.typography.labelSmall)
            textMatches?.status?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
            val scannedSheets = (count - textPages.size).coerceAtLeast(0)
            if (includePdfText && query.isNotEmpty() && !searching && textMatches != null &&
                !documentOcrComplete && !ocrRequested && scannedSheets > 0) {
                TextButton(onClick = {
                    ocrRequested = true
                    listState.requestScrollToItem(0)
                }) {
                    Text("OCR $scannedSheets scanned sheet(s)")
                }
            }
            if (ocrRequested && ocrScanning) {
                Text(
                    if (ocrProgress.second > 0) {
                        "Scanning page ${ocrProgress.first} of ${ocrProgress.second} with OCR…"
                    } else {
                        "Scanning scanned sheets with OCR…"
                    },
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            ocrStatus?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
            if (pages.isEmpty() && !searching) {
                Text(when {
                    indexing && (query.isNotEmpty() || discipline != null) -> "Looking for sheet labels…"
                    scope == SheetScope.FAVORITES && visits.favorites.isEmpty() -> "Star sheets to find them here."
                    else -> "No matching sheets"
                })
            }
            LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
                items(pages, key = { it }) { index ->
                    SheetRow(
                        file = file,
                        index = index,
                        label = sheetLabels[index],
                        current = index == page,
                        favorite = index in visits.favorites,
                        onOpen = { onPage(index, query.takeIf { includePdfText && it.isNotEmpty() }) },
                        onFavorite = { onFavorite(index) },
                    )
                }
            }
        }
    }
    labelPage?.let { index ->
        SheetLabelDialog(index, sheetLabels[index], index in customLabels, onDismiss = { labelPage = null }) {
            onLabel(index, it)
            labelPage = null
        }
    }
}

@Composable
private fun SheetRow(
    file: File,
    index: Int,
    label: SheetLabel?,
    current: Boolean,
    favorite: Boolean,
    onOpen: () -> Unit,
    onFavorite: () -> Unit,
) {
    val page = "Page ${index + 1}"
    val sheetNumber = label?.number?.takeIf(String::isNotBlank)
    val name = sheetNumber ?: page
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).clickable(onClick = onOpen).padding(vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SheetThumbnail(file, index)
            Column {
                Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                label?.title?.takeIf(String::isNotBlank)?.let {
                    Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                val detail = listOfNotNull(page.takeIf { sheetNumber != null }, "Current".takeIf { current })
                if (detail.isNotEmpty()) {
                    Text(detail.joinToString(" · "), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        IconButton(onClick = onFavorite) {
            Icon(
                painterResource(if (favorite) R.drawable.ic_plan_star else R.drawable.ic_plan_star_outline),
                contentDescription = if (favorite) "Remove $name from favorites" else "Favorite $name",
            )
        }
    }
}

@Composable
private fun SheetLabelDialog(
    page: Int,
    label: SheetLabel?,
    hasOverride: Boolean,
    onDismiss: () -> Unit,
    onSave: (SheetLabel?) -> Unit,
) {
    var number by rememberSaveable(page) { mutableStateOf(label?.number.orEmpty()) }
    var title by rememberSaveable(page) { mutableStateOf(label?.title.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Label page ${page + 1}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(number, { number = it.take(80) }, label = { Text("Sheet number") }, singleLine = true)
                OutlinedTextField(title, { title = it.take(120) }, label = { Text("Sheet title") }, singleLine = true)
                if (hasOverride) TextButton(onClick = { onSave(null) }) { Text("Clear custom label") }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(SheetLabel(normalizeSheetText(number), normalizeSheetText(title))) },
                enabled = number.isNotBlank() || title.isNotBlank()) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun SheetThumbnail(file: File, page: Int) {
    val key = thumbnailCacheKey(file, page, 144)
    val image by produceState(cachedThumbnail(key), key) {
        if (value != null) return@produceState
        value = try {
            PdfWork.render { loadPage(file, page, 144f).image.asImageBitmap() }
                .also { cacheThumbnail(key, it) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: OutOfMemoryError) {
            clearThumbnailCache()
            null
        } catch (_: Exception) {
            null
        }
    }
    Box(Modifier.size(width = 88.dp, height = 62.dp)) {
        image?.let { Image(it, null, modifier = Modifier.matchParentSize()) }
    }
}

internal fun filterOutlineEntries(
    outlines: List<PdfOutlineEntry>,
    normalizedQuery: String,
): List<IndexedValue<PdfOutlineEntry>> {
    val indexed = outlines.withIndex()
    if (normalizedQuery.isEmpty()) return indexed.toList()
    return indexed.filter { (_, entry) ->
        normalizeSheetText(entry.title).contains(normalizedQuery, ignoreCase = true) ||
            (entry.page + 1).toString() == normalizedQuery
    }
}

@Composable
private fun BookmarkRow(
    entry: PdfOutlineEntry,
    current: Boolean,
    onOpen: () -> Unit,
) {
    val indent = (entry.depth.coerceAtMost(4) * 14).dp
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(start = indent, top = 8.dp, bottom = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = entry.title,
            style = MaterialTheme.typography.bodyMedium,
            color = if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "p. ${entry.page + 1}",
            style = MaterialTheme.typography.labelSmall,
            color = if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
