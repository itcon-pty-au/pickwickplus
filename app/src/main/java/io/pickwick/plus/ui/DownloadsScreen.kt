package io.pickwick.plus.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.composed
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import io.pickwick.plus.data.DownloadStore
import io.pickwick.plus.data.Video
import io.pickwick.plus.data.WatchProgress

/**
 * The download catalog: everything saved for offline viewing, newest first.
 * Reads only local state (the store, local thumbnails, the service's progress
 * flow) — this screen must work in flight mode, that being its entire reason
 * to exist. Tap plays (locally).
 *
 * Touch: Google Photos-style multi-select — long-press starts selecting and
 * dragging (without lifting) sweeps a range, auto-scrolling at the edges; in
 * selection mode a tap toggles. The top bar then offers Select all, Resume
 * and Delete. A tap on an unfinished row opens its Resume/Cancel menu.
 * TV keeps the long-press menu: a D-pad has no drag.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DownloadsScreen(
    store: DownloadStore,
    progressFor: (Video) -> WatchProgress?,
    onPlay: (Video) -> Unit,
    onBack: () -> Unit
) {
    // The store is re-read whenever the service reports a catalog change; a
    // deletion made here bumps the same counter so this list refreshes too.
    val version by DownloadService.catalogVersion.collectAsState()
    val downloadProgress by DownloadService.progress.collectAsState()
    val pending by DownloadService.pending.collectAsState()
    val phases by DownloadService.phase.collectAsState()
    // The prefs read (a synchronous file load on first access) and the
    // per-entry thumbnail stat both belong off the main thread; each row's
    // thumb path is resolved here once instead of stat-ing the disk on every
    // progress-tick recomposition. null only before the first load lands.
    var entries by remember {
        androidx.compose.runtime.mutableStateOf<List<Pair<DownloadStore.Entry, String?>>?>(null)
    }
    /** (bytes used by downloads, free device bytes); null until first load. */
    var usage by remember {
        androidx.compose.runtime.mutableStateOf<Pair<Long, Long>?>(null)
    }
    androidx.compose.runtime.LaunchedEffect(version) {
        val (loaded, disk) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            store.all().map { entry ->
                entry to store.thumbFile(entry.video.id)
                    .takeIf { it.exists() }?.absolutePath
            } to store.diskUsage()
        }
        entries = loaded
        usage = disk
    }
    val context = androidx.compose.ui.platform.LocalContext.current

    var deletingId by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var bulkDeleting by remember { mutableStateOf(false) }
    // Rows can vanish under a selection (a cancel landing, a delete elsewhere);
    // keep the selection to ids that still exist.
    LaunchedEffect(entries) {
        val ids = entries.orEmpty().map { it.first.video.id }.toSet()
        if (!ids.containsAll(selected)) selected = selected intersect ids
    }
    val selecting = selected.isNotEmpty()
    BackHandler(enabled = selecting) { selected = emptySet() }
    val listState = rememberLazyListState()
    val resumable: (DownloadStore.Entry) -> Boolean = { e ->
        !e.isDone && e.video.id !in pending
    }

    val isTv = isTelevision(context)
    Column(Modifier.fillMaxSize().tvSafeArea(isTv)) {
        if (selecting) SelectionBar(
            count = selected.size,
            allSelected = selected.size == entries.orEmpty().size,
            canResume = entries.orEmpty().any { (e, _) -> e.video.id in selected && resumable(e) },
            onClear = { selected = emptySet() },
            onToggleAll = {
                selected = if (selected.size == entries.orEmpty().size) emptySet()
                else entries.orEmpty().map { it.first.video.id }.toSet()
            },
            onResume = {
                entries.orEmpty().forEach { (e, _) ->
                    if (e.video.id in selected && resumable(e)) DownloadService.enqueue(context, e.video)
                }
                selected = emptySet()
            },
            onDelete = { bulkDeleting = true }
        ) else Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.dpadFocusHighlight(
                    androidx.compose.foundation.shape.CircleShape
                )
            ) {
                Icon(Icons.Default.ArrowBack, contentDescription = "Back")
            }
            Text(
                "Downloads",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            // The cost of the catalog, where the decision to prune it is made.
            usage?.let { (used, free) ->
                if (used > 0) {
                    Text(
                        "${formatBytes(used)} used · ${formatBytes(free)} free",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        if (entries == null) {
            // First load is in flight (milliseconds) — paint nothing rather
            // than flashing the empty-state copy at a non-empty catalog.
        } else if (entries.orEmpty().isEmpty()) {
            Column(
                Modifier.fillMaxSize().padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Nothing downloaded", style = MaterialTheme.typography.headlineSmall)
                Text(
                    "Long-press any video and choose Download. It will play " +
                        "here with no connection at all.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        } else {
            val ids = entries.orEmpty().map { it.first.video.id }
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = if (isTv) Modifier else Modifier.dragToSelect(
                    listState = listState,
                    ids = ids,
                    selected = { selected },
                    onSelectedChange = { selected = it }
                )
            ) {
                items(entries.orEmpty(), key = { it.first.video.id }) { (entry, thumbPath) ->
                    val id = entry.video.id
                    DownloadRow(
                        entry = entry,
                        touch = !isTv,
                        selecting = selecting,
                        isSelected = id in selected,
                        onToggleSelect = {
                            selected = if (id in selected) selected - id else selected + id
                        },
                        percent = downloadProgress[entry.video.id],
                        phase = phases[entry.video.id],
                        stalled = entry.status == DownloadStore.STATUS_DOWNLOADING &&
                            entry.video.id !in pending,
                        thumbPath = thumbPath,
                        progress = progressFor(entry.video),
                        onPlay = { if (entry.isDone) onPlay(entry.video) },
                        onRetry = { DownloadService.enqueue(context, entry.video) },
                        onDelete = { deletingId = entry.video.id }
                    )
                }
            }
        }
    }

    if (bulkDeleting) {
        val doomed = entries.orEmpty().map { it.first }.filter { it.video.id in selected }
        val freed = doomed.filter { it.isDone }.sumOf { it.totalBytes }
        AlertDialog(
            onDismissRequest = { bulkDeleting = false },
            title = {
                Text(if (doomed.size == 1) "Delete 1 download?" else "Delete ${doomed.size} downloads?")
            },
            text = {
                Text(
                    (if (freed > 0) "Frees ${formatBytes(freed)}. " else "") +
                        "Unfinished ones stop downloading. The videos stay on " +
                        "YouTube — you can download them again."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    // cancel() also deletes; on a finished download the
                    // cancel flag is inert (same path as the single delete).
                    doomed.forEach { DownloadService.cancel(context, it.video.id) }
                    selected = emptySet()
                    bulkDeleting = false
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { bulkDeleting = false }) { Text("Cancel") }
            }
        )
    }

    // Same live-lookup pattern as the board's dialogs: acts on the current
    // entry, closes itself if the entry is gone.
    deletingId?.let { id ->
        val entry = entries.orEmpty().firstOrNull { it.first.video.id == id }?.first
        if (entry == null) {
            // LaunchedEffect, not a direct write: state writes during
            // composition force an extra recomposition pass (same pattern as
            // the board's dialogs).
            androidx.compose.runtime.LaunchedEffect(id) { deletingId = null }
        } else {
            AlertDialog(
                onDismissRequest = { deletingId = null },
                title = { Text("Delete \"${entry.video.title}\"?") },
                text = {
                    Text(
                        if (entry.isDone) {
                            "Frees ${formatBytes(entry.totalBytes)}. The video stays " +
                                "on YouTube — you can download it again."
                        } else {
                            "Stops the download and removes what's been saved so far."
                        }
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        // One path for both states: cancel() also deletes, and
                        // on a finished download the cancel flag is inert.
                        DownloadService.cancel(context, id)
                        deletingId = null
                    }) { Text("Delete") }
                },
                dismissButton = {
                    TextButton(onClick = { deletingId = null }) { Text("Cancel") }
                }
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DownloadRow(
    entry: DownloadStore.Entry,
    /** Touch device: selection gestures live on the list, not the row. */
    touch: Boolean,
    selecting: Boolean,
    isSelected: Boolean,
    onToggleSelect: () -> Unit,
    percent: Int?,
    /** DownloadService.phase for this row — queued / contacting / retrying. */
    phase: String?,
    /** DOWNLOADING in the store, but nothing is working on it — see pending. */
    stalled: Boolean,
    thumbPath: String?,
    progress: WatchProgress?,
    onPlay: () -> Unit,
    onRetry: () -> Unit,
    onDelete: () -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    val finished = progress?.isFinished == true
    val hint = if (touch) "tap" else "long-press"
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .then(
                    if (touch) Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.secondaryContainer
                            else Color.Transparent
                        )
                        // Long-press belongs to the list (drag-to-select);
                        // the row only takes taps.
                        .clickable {
                            when {
                                selecting -> onToggleSelect()
                                entry.isDone -> onPlay()
                                else -> menu = true
                            }
                        }
                    else Modifier
                        .dpadFocusHighlight(RoundedCornerShape(12.dp))
                        .dpadLongPress(onClick = onPlay) { menu = true }
                        .combinedClickable(onClick = onPlay, onLongClick = { menu = true })
                )
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .alpha(if (finished && !isSelected) 0.45f else 1f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.width(150.dp)) {
                AsyncImage(
                    // Local file first: the remote URL is useless offline.
                    model = thumbPath ?: entry.video.thumbnailUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                )
                if (entry.video.durationSeconds > 0) {
                    Text(
                        formatDuration(entry.video.durationSeconds),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(4.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color.Black.copy(alpha = 0.7f))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                }
                if (progress != null && progress.fraction > 0.01f) {
                    WatchedBar(progress.fraction, Modifier.align(Alignment.BottomStart))
                }
                if (selecting) {
                    Box(
                        Modifier
                            .align(Alignment.TopStart)
                            .padding(4.dp)
                            .clip(androidx.compose.foundation.shape.CircleShape)
                            .background(
                                if (isSelected) Color.White else Color.Black.copy(alpha = 0.35f)
                            )
                    ) {
                        Icon(
                            Icons.Default.CheckCircle,
                            contentDescription = if (isSelected) "Selected" else "Not selected",
                            tint = if (isSelected) MaterialTheme.colorScheme.primary
                            else Color.White.copy(alpha = 0.8f)
                        )
                    }
                }
            }
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(
                    entry.video.title,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    entry.video.channelName,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                when (entry.status) {
                    DownloadStore.STATUS_DONE -> Text(
                        formatBytes(entry.totalBytes) +
                            if (entry.audioOnly) " · Audio only" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    DownloadStore.STATUS_FAILED -> Text(
                        entry.error?.let { "Failed: $it — $hint to retry" }
                            ?: "Download failed — $hint to retry",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    // Interrupted: the app was killed (or the service torn
                    // down) mid-download. Nothing will advance this on its
                    // own, so it says so and the menu offers Resume.
                    else -> if (stalled) {
                        Text(
                            percent?.let { "Interrupted at $it% — $hint to resume" }
                                ?: "Interrupted — $hint to resume",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    } else Column(Modifier.padding(top = 4.dp)) {
                        LinearProgressIndicator(
                            progress = { (percent ?: 0) / 100f },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            phase ?: percent?.let { "$it%" } ?: "Starting…",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false },
            modifier = Modifier.consumeOpeningDpadGesture()) {
            if (entry.status == DownloadStore.STATUS_FAILED || stalled) {
                // Resumes from the kept .part file rather than starting over —
                // see DownloadService.downloadUrl.
                DropdownMenuItem(
                    text = { Text(if (stalled) "Resume download" else "Retry download") },
                    onClick = {
                        menu = false
                        onRetry()
                    }
                )
            }
            DropdownMenuItem(
                text = {
                    Text(
                        if (entry.status == DownloadStore.STATUS_DOWNLOADING && !stalled) {
                            "Cancel download"
                        } else "Delete download"
                    )
                },
                onClick = {
                    menu = false
                    onDelete()
                }
            )
        }
    }
}

/** The top bar while selecting: count, Select all, Resume, Delete. */
@Composable
private fun SelectionBar(
    count: Int,
    allSelected: Boolean,
    canResume: Boolean,
    onClear: () -> Unit,
    onToggleAll: () -> Unit,
    onResume: () -> Unit,
    onDelete: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onClear) {
            Icon(Icons.Default.Close, contentDescription = "Clear selection")
        }
        Text(
            "$count selected",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f)
        )
        TextButton(onClick = onToggleAll) {
            Text(if (allSelected) "Deselect all" else "Select all")
        }
        if (canResume) IconButton(onClick = onResume) {
            Icon(Icons.Default.Refresh, contentDescription = "Resume selected")
        }
        IconButton(onClick = onDelete) {
            Icon(Icons.Default.Delete, contentDescription = "Delete selected")
        }
    }
}

/**
 * Google Photos' gesture on a list: long-press a row to select it, keep the
 * finger down and drag to sweep every row between there and the finger.
 * Starting on an already-selected row deselects instead. Near the top or
 * bottom edge the list auto-scrolls, and the sweep follows the scroll.
 */
private fun Modifier.dragToSelect(
    listState: LazyListState,
    ids: List<String>,
    selected: () -> Set<String>,
    onSelectedChange: (Set<String>) -> Unit
): Modifier = composed {
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val edge = with(density) { 64.dp.toPx() }
    val maxSpeed = with(density) { 18.dp.toPx() }
    val currentIds by rememberUpdatedState(ids)
    val currentOnChange by rememberUpdatedState(onSelectedChange)
    var autoScroll by remember { mutableStateOf(0f) }
    // Plain holder, not state: gesture bookkeeping that never drives UI.
    val drag = remember { DragSweep() }

    fun indexAt(y: Float): Int? {
        val info = listState.layoutInfo
        // Item offsets are measured from viewportStartOffset (negative by the
        // top content padding), pointer y from the list's top edge.
        val pos = y.toInt() + info.viewportStartOffset
        return info.visibleItemsInfo
            .firstOrNull { pos >= it.offset && pos < it.offset + it.size }
            ?.index
    }

    fun sweepTo(y: Float) {
        if (drag.anchor < 0) return
        val at = indexAt(y) ?: return
        val range = (minOf(drag.anchor, at)..maxOf(drag.anchor, at))
            .mapNotNull { currentIds.getOrNull(it) }
            .toSet()
        currentOnChange(if (drag.adding) drag.base + range else drag.base - range)
    }

    LaunchedEffect(autoScroll) {
        while (autoScroll != 0f) {
            listState.scrollBy(autoScroll)
            sweepTo(drag.lastY)
            kotlinx.coroutines.delay(16)
        }
    }

    pointerInput(listState) {
        detectDragGesturesAfterLongPress(
            onDragStart = { offset ->
                val at = indexAt(offset.y) ?: return@detectDragGesturesAfterLongPress
                val id = currentIds.getOrNull(at) ?: return@detectDragGesturesAfterLongPress
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                drag.anchor = at
                drag.lastY = offset.y
                drag.base = selected()
                drag.adding = id !in drag.base
                currentOnChange(if (drag.adding) drag.base + id else drag.base - id)
            },
            onDrag = { change, _ ->
                change.consume()
                drag.lastY = change.position.y
                sweepTo(drag.lastY)
                val h = size.height.toFloat()
                autoScroll = when {
                    drag.anchor < 0 -> 0f
                    drag.lastY < edge -> -maxSpeed * ((edge - drag.lastY) / edge).coerceIn(0f, 1f)
                    drag.lastY > h - edge ->
                        maxSpeed * ((drag.lastY - (h - edge)) / edge).coerceIn(0f, 1f)
                    else -> 0f
                }
            },
            onDragEnd = { drag.anchor = -1; autoScroll = 0f },
            onDragCancel = { drag.anchor = -1; autoScroll = 0f }
        )
    }
}

private class DragSweep {
    /** List index the long-press landed on; -1 when no sweep is running. */
    var anchor = -1
    var lastY = 0f
    /** The selection when the sweep began — the sweep adds to or cuts from it. */
    var base = emptySet<String>()
    var adding = true
}

/** "812 MB" / "1.3 GB" — a download's cost is read as a magnitude. */
internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> String.format(
        java.util.Locale.ROOT, "%.1f GB", bytes / 1_000_000_000.0
    )
    bytes >= 1_000_000 -> "${bytes / 1_000_000} MB"
    bytes >= 1_000 -> "${bytes / 1_000} KB"
    else -> "$bytes B"
}
