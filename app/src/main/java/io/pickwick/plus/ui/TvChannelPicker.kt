package io.pickwick.plus.ui

import android.view.KeyEvent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale

internal data class TvChannelChoice(
    val key: String,
    val title: String,
    val kind: String,
    val favorite: Boolean = false,
    val artworkUrl: String? = null
)

internal fun filterTvChannels(
    choices: List<TvChannelChoice>, query: String, alphabetical: Boolean, favoritesOnly: Boolean, kind: String? = null
): List<TvChannelChoice> {
    val terms = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    val matching = choices.filter { choice ->
        (!favoritesOnly || choice.favorite) && (kind == null || choice.kind == kind) && terms.all { choice.title.contains(it, ignoreCase = true) }
    }
    return if (alphabetical) matching.sortedBy { it.title.lowercase(Locale.ROOT) } else matching
}

/** Grid arrows stay in the grid at its edges; Up from its first row reaches the controls. */
internal fun tvPickerNeighbor(index: Int, direction: Int, size: Int, columns: Int): Int? = when (direction) {
    KeyEvent.KEYCODE_DPAD_LEFT -> if (index % columns > 0) index - 1 else index
    KeyEvent.KEYCODE_DPAD_RIGHT -> if (index % columns < columns - 1 && index + 1 < size) index + 1 else index
    KeyEvent.KEYCODE_DPAD_UP -> if (index >= columns) index - columns else null
    KeyEvent.KEYCODE_DPAD_DOWN -> if ((index / columns + 1) * columns < size) (index + columns).coerceAtMost(size - 1) else index
    else -> null
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TvChannelPicker(
    choices: List<TvChannelChoice>,
    currentKey: String?,
    onRequestArtwork: (String) -> Unit,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val isTv = isTelevision(androidx.compose.ui.platform.LocalContext.current)
    val width = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp
    var query by remember { mutableStateOf("") }
    var alphabetical by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("All") }
    var filterMenu by remember { mutableStateOf(false) }
    val favoritesOnly = filter == "Favorites"
    val kind = when (filter) { "Channels" -> "Channel"; "Topics" -> "Topic"; "Playlists" -> "Playlist"; "Saved lists" -> "Saved list"; else -> null }
    val filtered = remember(choices, query, alphabetical, filter) {
        filterTvChannels(choices, query, alphabetical, favoritesOnly, kind)
    }
    val grid = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    var focusJob by remember { mutableStateOf<Job?>(null) }
    val searchFocus = remember { FocusRequester() }
    val requesters = remember { mutableMapOf<String, FocusRequester>() }
    val columns = if (isTv) 5 else if (width >= 600) 3 else 2
    fun focusItem(index: Int) {
        val choice = filtered.getOrNull(index) ?: return
        focusJob?.cancel()
        focusJob = scope.launch {
            if (grid.layoutInfo.visibleItemsInfo.none { it.key == choice.key }) {
                grid.scrollToItem(index)
                withFrameNanos { }
                withFrameNanos { }
            }
            requesters[choice.key]?.requestFocus()
        }
    }

    // Filters keep focus in the controls; opening starts on the current catalog.
    LaunchedEffect(Unit) {
        val index = filtered.indexOfFirst { it.key == currentKey }.coerceAtLeast(0)
        if (filtered.isNotEmpty()) {
            grid.scrollToItem(index)
            withFrameNanos { }
            withFrameNanos { }
            if (isTv) requesters[filtered[index].key]?.requestFocus()
        } else {
            withFrameNanos { }
            withFrameNanos { }
            if (isTv) searchFocus.requestFocus()
        }
    }
    LaunchedEffect(query, alphabetical, filter) {
        if (query.isNotEmpty() || alphabetical || filter != "All") grid.scrollToItem(0)
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // The board's manual vertical-scroll policy must not leak into this grid.
        CompositionLocalProvider(LocalBringIntoViewSpec provides remember {
            object : BringIntoViewSpec {
                override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float = when {
                    offset < 0f -> offset
                    offset + size > containerSize -> offset + size - containerSize
                    else -> 0f
                }
            }
        }) {
            Surface(
                modifier = Modifier.fillMaxSize().padding(horizontal = if (isTv) 32.dp else 0.dp, vertical = if (isTv) 20.dp else 0.dp),
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.background
            ) {
                Column(Modifier.fillMaxSize().padding(if (isTv) 24.dp else 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Channels", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f))
                        Text("${filtered.size} of ${choices.size}", style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(end = 20.dp))
                        TextButton(onClick = onDismiss, modifier = Modifier.dpadFocusHighlight()) { Text("Close") }
                    }
                    Row(
                        Modifier.fillMaxWidth().onPreviewKeyEvent { event ->
                            val key = event.nativeKeyEvent
                            if (key.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && filtered.isNotEmpty()) {
                                if (key.action == KeyEvent.ACTION_DOWN) focusItem(0)
                                true
                            } else false
                        },
                        horizontalArrangement = Arrangement.spacedBy(if (isTv) 16.dp else 4.dp), verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = query, onValueChange = { query = it }, singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { keyboard?.hide(); focusItem(0) }),
                            placeholder = { Text("Find channel", style = MaterialTheme.typography.bodyMedium) },
                            modifier = Modifier.weight(1f).focusRequester(searchFocus).dpadFocusHighlight()
                        )
                        PickerIconAction(TvPickerIcons.Sort, if (alphabetical) "A-Z" else "Your order", compact = !isTv) {
                            alphabetical = !alphabetical
                        }
                        Box {
                            PickerIconAction(TvPickerIcons.Filter, filter, compact = !isTv) { filterMenu = true }
                            DropdownMenu(expanded = filterMenu, onDismissRequest = { filterMenu = false }) {
                                listOf("All", "Channels", "Topics", "Playlists", "Saved lists", "Favorites").forEach { option ->
                                    DropdownMenuItem(
                                        text = { Text(option, style = MaterialTheme.typography.labelMedium,
                                            color = if (filter == option) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface) },
                                        onClick = { filter = option; filterMenu = false },
                                        modifier = Modifier.dpadFocusHighlight()
                                    )
                                }
                            }
                        }
                    }
                    if (filtered.isEmpty()) {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Text(if (favoritesOnly && query.isBlank()) "No favorite channels yet" else "No matching channels",
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(columns), state = grid,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(6.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            itemsIndexed(filtered, key = { _, item -> item.key }) { index, item ->
                                val focus = remember(item.key) { requesters.getOrPut(item.key) { FocusRequester() } }
                                val selected = item.key == currentKey
                                var focused by remember { mutableStateOf(false) }
                                LaunchedEffect(item.key) { onRequestArtwork(item.key) }
                                Row(
                                    Modifier.height(72.dp).focusRequester(focus)
                                        .onFocusChanged { focused = it.isFocused }
                                        .onPreviewKeyEvent { event ->
                                            val key = event.nativeKeyEvent
                                            val next = tvPickerNeighbor(index, key.keyCode, filtered.size, columns)
                                            if (next != null) {
                                                if (key.action == KeyEvent.ACTION_DOWN && next != index) focusItem(next)
                                                true
                                            } else if (key.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                                                if (key.action == KeyEvent.ACTION_DOWN) searchFocus.requestFocus()
                                                true
                                            } else false
                                        }
                                        .dpadFocusHighlight(RoundedCornerShape(10.dp))
                                        .background(if (selected) MaterialTheme.colorScheme.surfaceVariant else Color(0xFF202027), RoundedCornerShape(10.dp))
                                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onSelect(item.key) }
                                        .padding(if (isTv) 12.dp else 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(if (isTv) 10.dp else 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(Modifier.size(if (isTv) 40.dp else 32.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                                        contentAlignment = Alignment.Center) {
                                        Text(item.title.take(1).uppercase(Locale.ROOT), style = MaterialTheme.typography.titleMedium,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer)
                                        if (item.artworkUrl != null) AsyncImage(
                                            model = item.artworkUrl, contentDescription = null,
                                            contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().clip(CircleShape)
                                        )
                                    }
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(item.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                                            maxLines = 1, overflow = if (isTv) TextOverflow.Clip else TextOverflow.Ellipsis,
                                            modifier = Modifier.fillMaxWidth().basicMarquee(
                                                iterations = if (focused) Int.MAX_VALUE else 0,
                                                initialDelayMillis = 450, repeatDelayMillis = 750, velocity = 80.dp
                                            ))
                                        Text(item.kind + if (selected) " | Current" else if (item.favorite) " | Favorite" else "",
                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                    if (isTv) Text("OK to open  |  Back to return", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** Fixed label space prevents layout movement when an icon receives focus. */
@Composable
private fun PickerIconAction(icon: ImageVector, label: String, compact: Boolean = false, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Column(Modifier.width(if (compact) 56.dp else 72.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        IconButton(onClick = onClick, modifier = Modifier.size(if (compact) 48.dp else 40.dp)
            .onFocusChanged { focused = it.isFocused }.dpadFocusHighlight(CircleShape)) {
            Icon(icon, contentDescription = label)
        }
        Text(if (focused || compact) label else "", style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
            maxLines = 1, modifier = Modifier.height(16.dp))
    }
}
