package io.pickwick.plus.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.compose.AsyncImage
import io.pickwick.plus.R
import io.pickwick.plus.data.Card
import io.pickwick.plus.data.Video

/**
 * Where Discover's Add button puts a song. A YouTube playlist can't be
 * written without a YouTube login, so a playlist source adds to a saved list
 * instead — "<playlist> · Discover", created on the first add.
 */
sealed interface AddTarget {
    val label: String

    data object Favorites : AddTarget {
        override val label = "Favorites"
    }

    data class ListCard(val cardId: String, override val label: String) : AddTarget

    /** A list that doesn't exist yet; the first add creates it. */
    data class NewList(override val label: String) : AddTarget

    companion object {
        /** The source itself when it can be written to, else its companion list. */
        fun defaultFor(source: DiscoverSource, cards: List<Card>): AddTarget {
            val card = source.card ?: return Favorites
            if (card.isList) return ListCard(card.id, card.title)
            val name = "${card.title} · Discover"
            return cards.firstOrNull { it.isList && it.title.equals(name, ignoreCase = true) }
                ?.let { ListCard(it.id, it.title) }
                ?: NewList(name)
        }
    }
}

/**
 * Discover wired to the board: adds go through [BoardViewModel] (the board's
 * single writer), the rest through [DiscoverViewModel]. Hosted as a
 * destination inside MainActivity, like search.
 */
@Composable
fun DiscoverHost(
    source: DiscoverSource,
    board: BoardViewModel,
    discover: DiscoverViewModel,
    onPlay: (Video) -> Unit,
    /** The app's Settings screen (key + model); Discover re-opens on return. */
    onOpenSettings: () -> Unit,
    onBack: () -> Unit
) {
    val boardState by board.state.collectAsState()
    val state by discover.state.collectAsState()
    val preview by discover.preview.collectAsState()
    val notice by board.cardNotice.collectAsState()
    LaunchedEffect(source) { discover.open(source, board.blocklist.value) }

    // Session-scoped choice; a list removed meanwhile falls back to the default.
    var target by remember(source.key) {
        mutableStateOf(AddTarget.defaultFor(source, boardState.cards))
    }
    val liveTarget = target.let { t ->
        if (t is AddTarget.ListCard && boardState.cards.none { it.id == t.cardId }) {
            AddTarget.defaultFor(source, boardState.cards)
        } else t
    }
    val targets = buildList {
        add(AddTarget.Favorites)
        boardState.cards.filter { it.isList }.forEach { add(AddTarget.ListCard(it.id, it.title)) }
        val fallback = AddTarget.defaultFor(source, boardState.cards)
        if (fallback is AddTarget.NewList) add(fallback)
    }

    // The preview is a screen-local thing: it stops when Discover closes and
    // pauses when the app goes to the background.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) discover.pausePreview()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            discover.stopPreview()
        }
    }

    DiscoverScreen(
        state = state,
        preview = preview,
        model = discover.settings.model,
        target = liveTarget,
        targets = targets,
        notice = notice,
        onTargetChange = { target = it },
        onBack = onBack,
        onRegenerate = discover::regenerate,
        onOpenSettings = onOpenSettings,
        onTogglePreview = discover::togglePreview,
        onSeek = discover::seekPreview,
        onPlay = { video ->
            discover.pausePreview()
            onPlay(video)
        },
        onAdd = { row ->
            val video = row.video ?: return@DiscoverScreen
            when (val t = liveTarget) {
                AddTarget.Favorites -> board.addFavorite(video)
                is AddTarget.ListCard -> {
                    val card = boardState.cards.firstOrNull { it.id == t.cardId } ?: return@DiscoverScreen
                    board.addToList(card, video)
                }
                is AddTarget.NewList -> {
                    board.addListCard(t.label, withVideo = video)
                    // The board state updates synchronously; later adds go to
                    // the list just made rather than trying to make it again.
                    board.state.value.cards
                        .firstOrNull { it.isList && it.title.equals(t.label, ignoreCase = true) }
                        ?.let { target = AddTarget.ListCard(it.id, it.title) }
                }
            }
            discover.markAdded(row)
        },
        onDismissNotice = board::clearCardNotice
    )
}

@Composable
fun DiscoverScreen(
    state: DiscoverState,
    preview: PreviewState,
    model: String,
    target: AddTarget,
    targets: List<AddTarget>,
    notice: CardNotice?,
    onTargetChange: (AddTarget) -> Unit,
    onBack: () -> Unit,
    onRegenerate: () -> Unit,
    onOpenSettings: () -> Unit,
    onTogglePreview: (Video) -> Unit,
    onSeek: (Long) -> Unit,
    onPlay: (Video) -> Unit,
    onAdd: (DiscoverRow) -> Unit,
    onDismissNotice: () -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.Default.ArrowBack, contentDescription = "Back")
            }
            Column(Modifier.weight(1f)) {
                Text(
                    "Discover",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    "Like \"${state.source?.title.orEmpty()}\"",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            val busy = state.phase == DiscoverPhase.READING || state.phase == DiscoverPhase.ASKING
            IconButton(onClick = onRegenerate, enabled = !busy && state.phase != DiscoverPhase.NEEDS_KEY) {
                Icon(Icons.Default.Refresh, contentDescription = "Regenerate")
            }
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Default.Settings, contentDescription = "Settings")
            }
        }
        TargetPicker(target, targets, onTargetChange)
        notice?.let {
            // Same auto-dismissing confirmation as search.
            LaunchedEffect(it) {
                kotlinx.coroutines.delay(2_500)
                onDismissNotice()
            }
            Text(
                it.text,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
            )
        }
        when (state.phase) {
            DiscoverPhase.IDLE, DiscoverPhase.READING -> Waiting(
                "Reading \"${state.source?.title.orEmpty()}\"…"
            )
            DiscoverPhase.ASKING -> Waiting(
                "Asking $model about ${state.songCount} songs…\nThis can take up to a minute."
            )
            DiscoverPhase.NEEDS_KEY -> Message(
                "Discover asks an AI model (via OpenRouter) to read your list's taste " +
                    "and suggest similar music. Add your OpenRouter API key in Settings.",
                action = "Open Settings" to onOpenSettings
            )
            DiscoverPhase.ERROR -> Message(
                state.error ?: "Something went wrong",
                action = "Try again" to onRegenerate,
                secondary = "Settings" to onOpenSettings,
                isError = true
            )
            DiscoverPhase.READY -> Results(state, preview, onTogglePreview, onSeek, onPlay, onAdd, onRegenerate)
        }
    }
}

@Composable
private fun TargetPicker(
    target: AddTarget,
    targets: List<AddTarget>,
    onTargetChange: (AddTarget) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            "Add to",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.width(8.dp))
        Box {
            AssistChip(
                onClick = { open = true },
                label = {
                    Text(
                        target.label + if (target is AddTarget.NewList) " (new)" else "",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                trailingIcon = { Icon(Icons.Default.ArrowDropDown, null, Modifier.size(18.dp)) }
            )
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                targets.forEach { t ->
                    DropdownMenuItem(
                        text = { Text(t.label + if (t is AddTarget.NewList) " (new list)" else "") },
                        leadingIcon = if (t == AddTarget.Favorites) {
                            { Icon(Icons.Default.Favorite, null) }
                        } else {
                            { Icon(painterResource(R.drawable.ic_add_to_list), null) }
                        },
                        onClick = {
                            open = false
                            onTargetChange(t)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun Waiting(text: String) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        CircularProgressIndicator()
        Spacer(Modifier.height(16.dp))
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
    }
}

@Composable
private fun Message(
    text: String,
    action: Pair<String, () -> Unit>,
    secondary: Pair<String, () -> Unit>? = null,
    isError: Boolean = false
) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (isError) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = action.second) { Text(action.first) }
            secondary?.let { (label, onClick) -> OutlinedButton(onClick = onClick) { Text(label) } }
        }
    }
}

@Composable
private fun Results(
    state: DiscoverState,
    preview: PreviewState,
    onTogglePreview: (Video) -> Unit,
    onSeek: (Long) -> Unit,
    onPlay: (Video) -> Unit,
    onAdd: (DiscoverRow) -> Unit,
    onRegenerate: () -> Unit
) {
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 24.dp)
    ) {
        if (state.summary.isNotBlank()) {
            item(key = "summary") {
                Text(
                    state.summary,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(12.dp)
                )
            }
        }
        state.sections.forEachIndexed { index, section ->
            item(key = "h:$index:${section.name}") {
                Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)) {
                    Text(
                        section.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (section.why.isNotBlank()) Text(
                        section.why,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            // Pick keys are unique across sections (MusicTaste.parse dedupes).
            items(section.rows, key = { "r:${it.pick.key}" }) { row ->
                val video = row.video
                if (video == null) FindingRow(row)
                else DiscoverVideoRow(
                    video = video,
                    preview = preview.takeIf { it.videoId == video.id },
                    onTogglePreview = { onTogglePreview(video) },
                    onSeek = onSeek,
                    onPlay = { onPlay(video) },
                    onAdd = { onAdd(row) }
                )
            }
        }
        if (state.sections.isEmpty()) {
            item(key = "empty") {
                Message(
                    "That's everything from this round.",
                    action = "Suggest more" to onRegenerate
                )
            }
        }
    }
}

@Composable
private fun FindingRow(row: DiscoverRow) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .width(112.dp)
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
        )
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                "${row.pick.artist} — ${row.pick.track}",
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                "finding on YouTube…",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * One suggestion: thumbnail/title open the full player; the two buttons are
 * the row's real job — hear it here (preview), keep it (add).
 */
@Composable
private fun DiscoverVideoRow(
    video: Video,
    preview: PreviewState?,
    onTogglePreview: () -> Unit,
    onSeek: (Long) -> Unit,
    onPlay: () -> Unit,
    onAdd: () -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(112.dp).clickable(onClick = onPlay)) {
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
            }
            Column(
                Modifier.weight(1f).padding(start = 12.dp).clickable(onClick = onPlay)
            ) {
                Text(
                    video.title,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    preview?.error ?: video.channelName,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (preview?.error != null) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(onClick = onTogglePreview) {
                when {
                    preview?.loading == true ->
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    preview?.playing == true ->
                        Icon(painterResource(R.drawable.ic_pause), contentDescription = "Pause preview")
                    else -> Icon(Icons.Default.PlayArrow, contentDescription = "Preview")
                }
            }
            IconButton(onClick = onAdd) {
                Icon(painterResource(R.drawable.ic_add_to_list), contentDescription = "Add")
            }
        }
        // The scrubber appears under the row being previewed: intros are
        // long, and "check" usually means "skip to the chorus".
        if (preview != null && preview.error == null && preview.durationMs > 0) {
            var dragging by remember { mutableStateOf<Float?>(null) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Slider(
                    value = dragging ?: (preview.positionMs.toFloat() / preview.durationMs).coerceIn(0f, 1f),
                    onValueChange = { dragging = it },
                    onValueChangeFinished = {
                        dragging?.let { onSeek((it * preview.durationMs).toLong()) }
                        dragging = null
                    },
                    modifier = Modifier.weight(1f).height(32.dp)
                )
                Text(
                    "${formatDuration(preview.positionMs / 1000)} / ${formatDuration(preview.durationMs / 1000)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
        }
    }
}
