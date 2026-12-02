package io.pickwick.plus.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.pickwick.plus.data.DownloadStore
import io.pickwick.plus.data.Video
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * "Download for offline" on a catalog: every item with a checkbox, a
 * select-all toggle, and one Download button that queues the checked ones.
 * Phone/tablet only — the TV board never renders the card menu that opens it.
 *
 * Saved items are what the car plays first ([CarService]'s resolver prefers a
 * finished download over a fresh stream), so a downloaded music catalog keeps
 * playing through dead zones and expired stream URLs.
 *
 * The shelf is paged; while the dialog is open it keeps asking for the next
 * page up to [AUTO_LOAD_LIMIT] items, so "select all" really means the whole
 * catalog for any realistically sized playlist or list. A channel with a
 * thousand uploads stops there and offers "Load more" instead of silently
 * walking its whole back catalogue.
 *
 * "Audio only" (on by default — this is the car-music path) saves just the
 * audio stream: a fraction of the size, and all the car ever plays anyway.
 */
@Composable
internal fun CatalogDownloadDialog(
    title: String,
    videos: List<Video>,
    hasMore: Boolean,
    loadingMore: Boolean,
    /** The last page fetch failed; auto-paging stops until Retry. */
    loadError: String?,
    onLoadMore: () -> Unit,
    onDownload: (videos: List<Video>, audioOnly: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val catalogVersion by DownloadService.catalogVersion.collectAsState()
    val pending by DownloadService.pending.collectAsState()
    val progress by DownloadService.progress.collectAsState()

    // Ids already saved on disk — re-read whenever the download catalog moves.
    var doneIds by remember { mutableStateOf<Set<String>?>(null) }
    LaunchedEffect(catalogVersion) {
        doneIds = withContext(Dispatchers.IO) {
            DownloadStore(context).all().filter { it.isDone }.map { it.video.id }.toSet()
        }
    }

    var autoLoadLimit by remember { mutableStateOf(AUTO_LOAD_LIMIT) }
    // A failed page must not re-fire on its own: loadingMore flipping back
    // to false would otherwise retry forever behind a "Loading" spinner.
    // Retry calls onLoadMore directly, which clears the error.
    LaunchedEffect(videos.size, hasMore, loadingMore, autoLoadLimit, loadError) {
        if (hasMore && !loadingMore && loadError == null && videos.size < autoLoadLimit) {
            onLoadMore()
        }
    }

    // Everything starts selected: "download this catalog" is the common case,
    // and unticking a few is cheaper than ticking dozens. Kept as an
    // *exclusion* set so pages that arrive later join the selection too.
    var excluded by remember { mutableStateOf(emptySet<String>()) }
    var audioOnly by remember { mutableStateOf(true) }
    val saved = doneIds.orEmpty()
    val downloadable = videos.filter { it.id !in saved && it.id !in pending }
    val selected = downloadable.filter { it.id !in excluded }
    val allSelected = downloadable.isNotEmpty() && selected.size == downloadable.size

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text("Download “$title”", maxLines = 2, overflow = TextOverflow.Ellipsis)
        },
        text = {
            Column {
                val savedCount = videos.count { it.id in saved }
                val queuedCount = videos.count { it.id in pending }
                Text(
                    buildString {
                        append("${videos.size} items")
                        if (hasMore) append(if (loadingMore) " (loading more…)" else "+")
                        if (savedCount > 0) append(" · $savedCount saved")
                        if (queuedCount > 0) append(" · $queuedCount downloading")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(enabled = downloadable.isNotEmpty()) {
                            excluded = if (allSelected) downloadable.map { it.id }.toSet()
                            else emptySet()
                        }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = allSelected,
                        enabled = downloadable.isNotEmpty(),
                        onCheckedChange = { check ->
                            excluded = if (check) emptySet()
                            else downloadable.map { it.id }.toSet()
                        }
                    )
                    Text("Select all", style = MaterialTheme.typography.titleSmall)
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { audioOnly = !audioOnly }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Audio only", style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (audioOnly) "Smaller files — for music and the car"
                            else "Full video, plays with picture on the phone",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = audioOnly, onCheckedChange = { audioOnly = it })
                }
                HorizontalDivider()
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(videos, key = { it.id }) { video ->
                        val isSaved = video.id in saved
                        val isPending = video.id in pending
                        val checked = !isSaved && !isPending && video.id !in excluded
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !isSaved && !isPending) {
                                    excluded = if (checked) excluded + video.id
                                    else excluded - video.id
                                }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = checked || isSaved || isPending,
                                enabled = !isSaved && !isPending,
                                onCheckedChange = { check ->
                                    excluded = if (check) excluded - video.id
                                    else excluded + video.id
                                }
                            )
                            Column(Modifier.weight(1f)) {
                                Text(
                                    video.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val status = when {
                                    isSaved -> "Saved on device"
                                    isPending -> progress[video.id]?.let { "Downloading $it%" }
                                        ?: "Queued"
                                    else -> null
                                }
                                if (status != null) Text(
                                    status,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                    if (hasMore) item(key = "more") {
                        Row(
                            Modifier.fillMaxWidth().padding(8.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (loadError != null && !loadingMore) {
                                Text(
                                    "Couldn't load the rest",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                                TextButton(onClick = onLoadMore) { Text("Retry") }
                            } else if (loadingMore || videos.size < autoLoadLimit) {
                                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                                Text("Loading the rest…", style = MaterialTheme.typography.bodySmall)
                            } else {
                                TextButton(onClick = {
                                    autoLoadLimit = videos.size + AUTO_LOAD_LIMIT
                                }) { Text("Load more") }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = selected.isNotEmpty(),
                onClick = {
                    onDownload(selected, audioOnly)
                    onDismiss()
                }
            ) {
                Text(if (selected.isEmpty()) "Download" else "Download (${selected.size})")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

/** Items the dialog pages in on its own before asking for "Load more". */
private const val AUTO_LOAD_LIMIT = 200
