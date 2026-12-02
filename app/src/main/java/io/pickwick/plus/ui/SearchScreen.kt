package io.pickwick.plus.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import io.pickwick.plus.data.Video
import io.pickwick.plus.data.WatchProgress
import io.pickwick.plus.data.YouTubeRepository
import io.pickwick.plus.data.YouTubeRepository.SearchFilter

/**
 * Open search: the one screen in the app that shows YouTube results the user
 * didn't already curate. Two jobs at once — watch something now, or turn what
 * you found into a card — so every result type carries a "make this a card"
 * affordance next to its play action, never buried in a detail screen.
 */
@Composable
fun SearchScreen(
    state: SearchState,
    notice: CardNotice?,
    progressFor: (Video) -> WatchProgress?,
    onQueryChange: (String) -> Unit,
    onFilterChange: (SearchFilter) -> Unit,
    onRetry: () -> Unit,
    onLoadMore: () -> Unit,
    onBack: () -> Unit,
    onPlay: (Video) -> Unit,
    onOpenPlaylist: (YouTubeRepository.PlaylistResult) -> Unit,
    onAddChannelCard: (channelId: String?, url: String, name: String) -> Unit,
    onAddTopicCard: (String) -> Unit,
    onAddPlaylistCard: (YouTubeRepository.PlaylistResult) -> Unit,
    onBlockChannel: (Video) -> Unit,
    onHideVideo: (Video) -> Unit,
    onDownload: (Video) -> Unit,
    watchLaterIds: Set<String>,
    onToggleWatchLater: (Video) -> Unit,
    favoriteIds: Set<String>,
    onToggleFavorite: (Video) -> Unit,
    onAddToList: (Video) -> Unit,
    onDismissNotice: () -> Unit
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    // The screen exists only to be typed into, so it opens with the caret in
    // the field rather than costing an extra tap.
    androidx.compose.runtime.LaunchedEffect(Unit) { focus.requestFocus() }
    // Tapping a channel result asks before it changes the board: a card is a
    // deliberate act, and search is a place where taps are exploratory.
    var confirming by remember { mutableStateOf<YouTubeRepository.ChannelResult?>(null) }

    // Any of these leaves the results list behind (a play, an open, or search
    // itself) — the keyboard has nothing left to type into.
    val hideKeyboardThenPlay: (Video) -> Unit = { video ->
        keyboard?.hide()
        onPlay(video)
    }
    val hideKeyboardThenOpen: (YouTubeRepository.PlaylistResult) -> Unit = { playlist ->
        keyboard?.hide()
        onOpenPlaylist(playlist)
    }
    val hideKeyboardThenBack: () -> Unit = {
        keyboard?.hide()
        onBack()
    }

    val isTv = isTelevision(androidx.compose.ui.platform.LocalContext.current)
    Column(Modifier.fillMaxSize().tvSafeArea(isTv)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!isTv) IconButton(
                onClick = hideKeyboardThenBack,
                modifier = Modifier.dpadFocusHighlight(
                    androidx.compose.foundation.shape.CircleShape
                )
            ) {
                Icon(
                    Icons.Default.ArrowBack,
                    contentDescription = "Back"
                )
            }
            OutlinedTextField(
                value = state.query,
                onValueChange = onQueryChange,
                singleLine = true,
                placeholder = { Text("Search YouTube") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {
                    keyboard?.hide()
                    onRetry()
                }),
                // Clearing restarts the search, so focus stays and the
                // keyboard stays up — the next query is about to be typed.
                trailingIcon = if (state.query.isNotEmpty()) {
                    {
                        IconButton(onClick = { onQueryChange("") }) {
                            Icon(Icons.Default.Close, contentDescription = "Clear search")
                        }
                    }
                } else null,
                modifier = Modifier.weight(1f).focusRequester(focus)
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SearchFilter.entries.forEach { filter ->
                FilterChip(
                    selected = state.filter == filter,
                    onClick = { onFilterChange(filter) },
                    label = { Text(filter.label) }
                )
            }
        }
        notice?.let {
            // Auto-dismissing: an "Added …" confirmation is not a decision, so
            // it must not cost a tap. Keyed on the emission (CardNotice has
            // identity equality) — a new notice while one is showing restarts
            // the clock rather than inheriting a nearly-expired one, even when
            // its text is identical.
            androidx.compose.runtime.LaunchedEffect(it) {
                kotlinx.coroutines.delay(2_500)
                onDismissNotice()
            }
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    it.text,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        // A playlist-open failure with results still on screen (i.e. not the
        // full-screen error state below) surfaces here instead — replacing the
        // whole list over one bad playlist would cost the user everything else
        // they already found.
        if (state.error != null && !state.isEmpty) {
            Text(
                state.error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 4.dp)
            )
        }
        // "The query itself is a card" — the cheapest path from a search that
        // looks promising to a shelf that keeps producing results for it.
        if (state.query.isNotBlank()) {
            OutlinedButton(
                onClick = { onAddTopicCard(state.query) },
                modifier = Modifier.padding(start = 16.dp, bottom = 4.dp)
            ) { Text("Make \"${state.query.trim()}\" a topic card") }
        }

        // weight, not fillMaxSize: inside a Column the latter claims the whole
        // parent height and pushes the results below the fold.
        Box(Modifier.weight(1f)) {
            when {
                state.loading -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                    CircularProgressIndicator()
                }
                state.error != null && state.isEmpty -> Column(
                    Modifier.fillMaxSize().padding(32.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        "Search failed: ${state.error}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                    OutlinedButton(
                        onClick = onRetry,
                        modifier = Modifier.padding(top = 12.dp)
                    ) { Text("Retry") }
                }
                // Pre-search the surface stays blank: the field with the
                // keyboard up is self-explanatory (help text removed by
                // user request).
                !state.searched -> {}
                state.isEmpty -> Hint("Nothing matched \"${state.query.trim()}\".")
                else -> LazyColumn(
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    when (state.filter) {
                        SearchFilter.VIDEOS -> items(state.videos, key = { it.id }) { video ->
                            VideoRow(
                                video = video,
                                progress = progressFor(video),
                                onPlay = { hideKeyboardThenPlay(video) },
                                onBlockChannel = onBlockChannel,
                                onHideVideo = onHideVideo,
                                onDownload = onDownload,
                                watchLaterSaved = video.id in watchLaterIds,
                                onToggleWatchLater = { onToggleWatchLater(video) },
                                favoriteSaved = video.id in favoriteIds,
                                onToggleFavorite = { onToggleFavorite(video) },
                                onAddToList = { onAddToList(video) },
                                onAddChannel = {
                                    onAddChannelCard(
                                        video.channelId.takeIf { it.isNotBlank() },
                                        // The item's own uploader URL — carries a
                                        // handle URL (e.g. /@veritasium) even when
                                        // no UC… id could be parsed out of it, so
                                        // the lazy resolveChannelId path has
                                        // something to work with.
                                        video.channelUrl.orEmpty(),
                                        video.channelName
                                    )
                                }
                            )
                        }
                        SearchFilter.CHANNELS -> items(state.channels, key = { it.url }) { channel ->
                            ChannelRow(channel = channel, onClick = { confirming = channel })
                        }
                        SearchFilter.PLAYLISTS ->
                            items(state.playlists, key = { it.url }) { playlist ->
                                PlaylistRow(
                                    playlist = playlist,
                                    opening = state.openingPlaylist == playlist.url,
                                    onOpen = { hideKeyboardThenOpen(playlist) },
                                    onAddPlaylist = { onAddPlaylistCard(playlist) },
                                    onAddChannel = {
                                        onAddChannelCard(
                                            null,
                                            playlist.uploaderUrl.orEmpty(),
                                            playlist.uploaderName.orEmpty()
                                        )
                                    }
                                )
                            }
                    }
                    // A failed "More" reports here rather than replacing the
                    // results the user is already reading.
                    state.moreError?.let { message ->
                        item {
                            Text(
                                "Couldn't load more: $message",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(16.dp)
                            )
                        }
                    }
                    if (state.hasMore) {
                        item {
                            Box(Modifier.fillMaxWidth().padding(16.dp), Alignment.Center) {
                                if (state.loadingMore) {
                                    CircularProgressIndicator(
                                        Modifier.size(20.dp),
                                        strokeWidth = 2.dp
                                    )
                                } else {
                                    OutlinedButton(onClick = onLoadMore) { Text("More") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    confirming?.let { channel ->
        AlertDialog(
            onDismissRequest = { confirming = null },
            title = { Text("Add as card?") },
            text = {
                Text(
                    "\"${channel.name}\" gets its own card — its latest uploads, " +
                        "nothing else."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onAddChannelCard(channel.channelId, channel.url, channel.name)
                    confirming = null
                }) { Text("Add card") }
            },
            dismissButton = {
                TextButton(onClick = { confirming = null }) { Text("Cancel") }
            }
        )
    }
}

/** True when the list for the active filter has nothing in it. */
private val SearchState.isEmpty: Boolean
    get() = when (filter) {
        SearchFilter.VIDEOS -> videos.isEmpty()
        SearchFilter.CHANNELS -> channels.isEmpty()
        SearchFilter.PLAYLISTS -> playlists.isEmpty()
    }

@Composable
private fun Hint(text: String) {
    Box(Modifier.fillMaxSize().padding(32.dp), Alignment.Center) {
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * A video result. Tap plays; long-press or the overflow opens the card
 * affordance — the same two-gesture pattern card management will use for
 * reordering, so the long-press is not a one-off here.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VideoRow(
    video: Video,
    progress: WatchProgress?,
    onPlay: () -> Unit,
    onAddChannel: () -> Unit,
    onBlockChannel: (Video) -> Unit,
    onHideVideo: (Video) -> Unit,
    onDownload: (Video) -> Unit,
    watchLaterSaved: Boolean,
    onToggleWatchLater: () -> Unit,
    favoriteSaved: Boolean,
    onToggleFavorite: () -> Unit,
    onAddToList: () -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    val finished = progress?.isFinished == true
    Row(
        Modifier
            .fillMaxWidth()
            .dpadFocusHighlight()
            .dpadLongPress(onClick = onPlay) { menu = true }
            .combinedClickable(onClick = onPlay, onLongClick = { menu = true })
            .padding(horizontal = 12.dp, vertical = 6.dp)
            // Same treatment as a shelf tile: watched results are deprioritized,
            // not hidden.
            .alpha(if (finished) 0.45f else 1f),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.width(150.dp)) {
            AsyncImage(
                model = video.thumbnailUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
            )
            if (video.durationSeconds > 0) {
                Text(
                    formatDuration(video.durationSeconds),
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
            // Same watched marker as the board's cells — one visual language
            // for "you've seen this", wherever a video appears.
            if (progress != null && progress.fraction > 0.01f) {
                WatchedBar(progress.fraction, Modifier.align(Alignment.BottomStart))
            }
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                video.title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                video.channelName,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            formatAge(video.publishedMs).takeIf { it.isNotEmpty() }?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Box {
            IconButton(onClick = { menu = true }) {
                Icon(
                    Icons.Default.MoreVert,
                    contentDescription = "More"
                )
            }
            // The shared Download/Block/Hide menu (one implementation for every
            // video surface), plus search's own "Add channel card" entry.
            VideoSuppressMenu(
                expanded = menu,
                video = video,
                onDismiss = { menu = false },
                onBlockChannel = onBlockChannel,
                onHideVideo = onHideVideo,
                onDownload = onDownload,
                extraItems = {
                    FavoriteMenuItem(
                        saved = favoriteSaved,
                        onClick = {
                            menu = false
                            onToggleFavorite()
                        }
                    )
                    WatchLaterMenuItem(
                        saved = watchLaterSaved,
                        onClick = {
                            menu = false
                            onToggleWatchLater()
                        }
                    )
                    AddToListMenuItem {
                        menu = false
                        onAddToList()
                    }
                    DropdownMenuItem(
                        text = { Text("Add channel card") },
                        onClick = {
                            menu = false
                            onAddChannel()
                        }
                    )
                }
            )
        }
    }
}

@Composable
private fun ChannelRow(
    channel: YouTubeRepository.ChannelResult,
    onClick: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .dpadFocusHighlight()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AsyncImage(
            model = channel.avatarUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
        )
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                channel.name,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (channel.subscriberCount >= 0) {
                Text(
                    "${formatCount(channel.subscriberCount)} subscribers",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Text(
            "Add as card",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary
        )
    }
}

/**
 * A playlist result. Tapping plays the first video; the menu offers the
 * playlist itself as a card (shelf in playlist order — the music/queue use
 * case) and the uploader's channel as a card.
 */
@Composable
private fun PlaylistRow(
    playlist: YouTubeRepository.PlaylistResult,
    opening: Boolean,
    onOpen: () -> Unit,
    onAddPlaylist: () -> Unit,
    onAddChannel: () -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .dpadFocusHighlight()
            .clickable(onClick = onOpen)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.width(150.dp)) {
            AsyncImage(
                model = playlist.thumbnailUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
            )
            if (playlist.videoCount >= 0) {
                Text(
                    "${formatCount(playlist.videoCount)} videos",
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
            if (opening) {
                Box(
                    Modifier.fillMaxWidth().aspectRatio(16f / 9f),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                }
            }
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                playlist.name,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            playlist.uploaderName?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                "Plays the first video",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Box {
            IconButton(onClick = { menu = true }) {
                Icon(
                    Icons.Default.MoreVert,
                    contentDescription = "More"
                )
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text("Add playlist card") },
                    onClick = {
                        menu = false
                        onAddPlaylist()
                    }
                )
                DropdownMenuItem(
                    text = {
                        Text("Add channel card" + playlist.uploaderName?.let { " ($it)" }.orEmpty())
                    },
                    enabled = !playlist.uploaderUrl.isNullOrBlank(),
                    onClick = {
                        menu = false
                        onAddChannel()
                    }
                )
            }
        }
    }
}

/**
 * Coarse relative age ("3 days ago"). Deliberately imprecise — on a search
 * result the only question is "is this recent or old" — and pure, so the
 * rounding is pinned by a test rather than eyeballed on the phone.
 * Empty string when the upload time is unknown (0), so the caller omits the line.
 */
internal fun formatAge(publishedMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    if (publishedMs <= 0) return ""
    val seconds = (nowMs - publishedMs) / 1000
    // A clock skew (or a scheduled premiere) must not read "-3 days ago".
    if (seconds < 60) return "just now"
    val units = listOf(
        60L to "minute",
        3_600L to "hour",
        86_400L to "day",
        7 * 86_400L to "week",
        30 * 86_400L to "month",
        365 * 86_400L to "year"
    )
    // Largest unit with at least one whole count; the list is ascending, so the
    // last match wins.
    val (size, name) = units.last { seconds >= it.first }
    val count = seconds / size
    return "$count $name${if (count == 1L) "" else "s"} ago"
}
