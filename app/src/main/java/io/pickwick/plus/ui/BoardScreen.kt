package io.pickwick.plus.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalOverscrollConfiguration
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import coil.compose.AsyncImage
import io.pickwick.plus.data.Card
import io.pickwick.plus.data.Video
import io.pickwick.plus.data.WatchProgress
import io.pickwick.plus.data.YouTubeRepository
import kotlinx.coroutines.launch

/**
 * Vertical breathing room inside every shelf row. A LazyRow clips to its own
 * bounds, and the focused cell grows 5% about its centre, so without this the
 * grown card lost its foot (the channel line) — by an amount proportional to
 * the card's height, so a shelf of short cards could look fine while the rest
 * of the board didn't. Applies to every shelf, card-backed or derived.
 */
private val SHELF_FOCUS_PAD = 12.dp

/**
 * The board: a vertical list of user-composed cards, each a horizontal shelf.
 * Deliberately not a feed — every video on screen traces to a card the user added.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BoardScreen(
    state: BoardState,
    onPlay: (Video) -> Unit,
    /** A play originating from a card shelf — the card rides along so
     *  per-card playback choices (SponsorBlock off) reach the player. */
    onPlayFromCard: (Card, Video) -> Unit,
    onRefresh: (Card) -> Unit,
    onLoadMore: (Card) -> Unit,
    onLoadCatalogArtwork: (String) -> Unit,
    onRediscover: (Card) -> Unit,
    onBlockChannel: (Video) -> Unit,
    onHideVideo: (Video) -> Unit,
    onDownload: (Video) -> Unit,
    onToggleWatchLater: (Video) -> Unit,
    onToggleFavorite: (Video) -> Unit,
    onAddToList: (Video) -> Unit,
    onRemoveFromList: (Card, Video) -> Unit,
    onToggleCardFavorite: (Card) -> Unit,
    onToggleCardSponsorBlock: (Card) -> Unit,
    onToggleCardShowWatched: (Card) -> Unit,
    onToggleCardExcludeContinueWatching: (Card) -> Unit,
    onRemoveContinue: (Video) -> Unit,
    onRemove: (Card) -> Unit,
    onRename: (Card, String) -> Unit,
    onMoveCard: (Int, Int) -> Unit,
    onAddCard: () -> Unit,
    onSearch: () -> Unit,
    onDownloads: () -> Unit,
    /** Opens profile management — every form factor gets it. */
    onProfiles: (() -> Unit)? = null,
    /** Opens lock management. Null on phones — the lock is TV-only, and a
     *  null keeps the phone top bar byte-for-byte what it was. */
    onAppLock: (() -> Unit)? = null,
    /** Board sync entry points, mutually exclusive by form factor: the phone
     *  gets Send, the TV gets Import, and one icon serves both. */
    onSendToTv: (() -> Unit)? = null,
    onImportFromPhone: (() -> Unit)? = null,
    /** Music Discover for a list/playlist card or Favorites. Null on TV. */
    onDiscover: ((DiscoverSource) -> Unit)? = null,
    /** App-wide Settings screen. Null on TV (no settings there yet). */
    onSettings: (() -> Unit)? = null
) {
    // Phone-first, but a tablet (and the head unit, which is a tablet) gets
    // wider cells rather than the same phone shelf stretched out — and a TV,
    // watched from meters away, wider still.
    val isTv = isTelevision(androidx.compose.ui.platform.LocalContext.current)
    val screenWidthDp = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp
    val cellWidth = when {
        isTv -> 280.dp
        screenWidthDp < 600 -> 176.dp
        else -> 240.dp
    }

    // Card management dialogs are hosted here rather than inside the card so
    // they survive the card's own recompositions (and a shelf landing mid-edit).
    // Held as IDs, not Card snapshots: a dialog re-reads the live card from
    // state.cards every recomposition (and dismisses itself if the card is
    // gone), rather than acting on a stale copy from when it was opened.
    var renamingId by remember { mutableStateOf<String?>(null) }
    var removingId by remember { mutableStateOf<String?>(null) }

    // One stable lambda for every cell, recomputed only when the progress map
    // itself changes — an inline `{ state.progress[it.id] }` captures the whole
    // BoardState, so any shelf write would hand every card a new lambda and
    // recompose all of their rows.
    val progressFor = remember(state.progress) {
        { video: Video -> state.progress[video.id] }
    }

    // Membership drives the menu label ("Watch later" vs "Remove from Watch
    // later"); a set, so every cell isn't scanning the list.
    val watchLaterIds = remember(state.watchLater) {
        state.watchLater.mapTo(mutableSetOf()) { it.id }
    }
    val favoriteIds = remember(state.favorites) {
        state.favorites.mapTo(mutableSetOf()) { it.id }
    }

    // The heart filter: board shows only favorited catalogs while on. Pure
    // view state (survives rotation, not process death — it's one tap to
    // restore). Mirrored into a holder like baseIds: the drag callbacks below
    // are captured once by the reorder state, and while filtered the visible
    // indices don't map to board indices, so dragging must be inert.
    var favoritesOnly by rememberSaveable { mutableStateOf(false) }
    val favoritesOnlyRef = remember { mutableStateOf(false) }
    favoritesOnlyRef.value = favoritesOnly

    // While a finger is down the board is reordered *in memory only* (a list of
    // ids); the ViewModel — and therefore the persisted board — is told once, on
    // drop. `baseIds` is mirrored into a state holder so the drag callbacks
    // always read the latest board rather than the one captured at pick-up.
    val baseIds = state.cards.map { it.id }
    val baseRef = remember { mutableStateOf(baseIds) }
    baseRef.value = baseIds
    val dragIds = remember { mutableStateOf<List<String>?>(null) }
    // Id-set comparison, not size: one card removed + another added between
    // recompositions is an equal-size change that still invalidates the
    // in-flight permutation (its indices would move the wrong card on drop).
    val dragSizeMismatch = dragIds.value != null &&
        dragIds.value?.toSet() != baseIds.toSet()
    val cards = dragIds.value
        ?.mapNotNull { id -> state.cards.firstOrNull { it.id == id } }
        // A card added or removed mid-drag invalidates the in-flight order;
        // fall back to the real board rather than rendering a partial one.
        ?.takeIf { it.size == state.cards.size }
        ?: state.cards
    val moveInMemory: (Int, Int) -> Unit = { from, to ->
        // Inert while filtered: visible indices aren't board indices then.
        if (!favoritesOnlyRef.value) {
            val ids = (dragIds.value ?: baseRef.value).toMutableList()
            if (from in ids.indices && to in ids.indices) {
                ids.add(to, ids.removeAt(from))
                dragIds.value = ids
            }
        }
    }
    // The derived shelves render as plain (non-draggable) items above the
    // cards in the same LazyColumn; the reorder layer subtracts them so card
    // indices stay card indices. Mirrored through a state holder like baseIds:
    // the drag callbacks must see the count as of *now*, not pick-up.
    // Zero while the heart filter is on: the shelves aren't rendered then.
    val leadingCount = if (favoritesOnly) 0
    else (if (state.continueWatching.isEmpty()) 0 else 1) +
        (if (state.favorites.isEmpty()) 0 else 1) +
        (if (state.watchLater.isEmpty()) 0 else 1)
    val leadingRef = remember { mutableStateOf(leadingCount) }
    leadingRef.value = leadingCount
    val reorder = rememberReorderState(
        itemCount = { cards.size },
        onMove = moveInMemory,
        onDrop = { from, to ->
            dragIds.value = null
            if (!favoritesOnlyRef.value) onMoveCard(from, to)
        },
        leadingItems = { leadingRef.value },
        // No pick-up at all while filtered — the float-then-discard the
        // onMove/onDrop guards produce reads as a broken drag. The guards
        // stay for the multitouch edge of the filter flipping mid-drag.
        enabled = { !favoritesOnlyRef.value }
    )
    // The size check above can only fall back for *this* composition; if it
    // trips, the drag itself must be torn down too, or further onMove calls
    // keep accumulating into a dragIds list that no longer matches the board,
    // and the eventual drop moves the wrong card.
    LaunchedEffect(dragSizeMismatch) {
        if (dragSizeMismatch) {
            dragIds.value = null
            reorder.cancelDrag()
        }
    }

    val pickerButtonFocus = remember { FocusRequester() }
    var pickerOpen by remember { mutableStateOf(false) }
    var phoneMenuOpen by remember { mutableStateOf(false) }
    var pickerFromCatalog by remember { mutableStateOf(false) }
    val toolbarFocus = remember { FocusRequester() }
    val entryFocus = remember { FocusRequester() }
    val entryRowState = rememberLazyListState()
    val focusScope = rememberCoroutineScope()
    val visibleCards = if (favoritesOnly) cards.filter { it.favorite } else cards
    val entryCard = visibleCards.firstOrNull { card ->
        state.shelves[card.id]?.videos.orEmpty().any { video ->
            card.type != Card.TYPE_CHANNEL || card.showWatched || progressFor(video)?.isFinished != true
        }
    }
    val entryKey = when {
        !favoritesOnly && state.continueWatching.isNotEmpty() -> "shelf:continue"
        !favoritesOnly && state.favorites.isNotEmpty() -> "shelf:favorites"
        !favoritesOnly && state.watchLater.isNotEmpty() -> "shelf:later"
        else -> entryCard?.id
    }
    val navigation = remember(focusScope) { TvCatalogNavigation(focusScope) }
    val shelfKeys = buildList {
        if (!favoritesOnly && state.continueWatching.isNotEmpty()) add("shelf:continue")
        if (!favoritesOnly && state.favorites.isNotEmpty()) add("shelf:favorites")
        if (!favoritesOnly && state.watchLater.isNotEmpty()) add("shelf:later")
    }
    navigation.rows = shelfKeys + visibleCards.filter { card ->
        state.shelves[card.id]?.videos.orEmpty().any { video ->
            card.type != Card.TYPE_CHANNEL || card.showWatched || progressFor(video)?.isFinished != true
        }
    }.map { it.id }
    navigation.openPicker = {
        pickerFromCatalog = true
        pickerOpen = true
    }
    if (pickerOpen) {
        val choices = buildList {
            if (state.continueWatching.isNotEmpty()) add(TvChannelChoice("shelf:continue", "Continue watching", "Saved list"))
            if (state.favorites.isNotEmpty()) add(TvChannelChoice("shelf:favorites", "Favorites", "Saved list"))
            if (state.watchLater.isNotEmpty()) add(TvChannelChoice("shelf:later", "Watch later", "Saved list"))
            cards.filter { card ->
                !isTv || state.shelves[card.id]?.videos.orEmpty().any { video ->
                    card.type != Card.TYPE_CHANNEL || card.showWatched || progressFor(video)?.isFinished != true
                }
            }.forEach { card ->
                add(TvChannelChoice(card.id, card.title.ifBlank { card.query.ifBlank { card.channelId } },
                    when { card.isTopic -> "Topic"; card.isPlaylist -> "Playlist"; card.isList -> "Saved list"; else -> "Channel" },
                    card.favorite,
                    card.artworkUrl ?: if (card.type != Card.TYPE_CHANNEL) state.shelves[card.id]?.videos?.firstOrNull()?.thumbnailUrl else null))
            }
        }
        TvChannelPicker(
            choices = choices,
            onRequestArtwork = onLoadCatalogArtwork,
            currentKey = if (isTv) navigation.currentKey else reorder.listState.layoutInfo.visibleItemsInfo.firstOrNull()?.key as? String,
            onSelect = { key ->
                pickerOpen = false
                if (key !in navigation.rows) favoritesOnly = false
                focusScope.launch {
                    withFrameNanos { }
                    if (isTv) navigation.jumpTo(key)
                    else {
                        val keys = buildList {
                            if (!favoritesOnly) {
                                if (state.continueWatching.isNotEmpty()) add("shelf:continue")
                                if (state.favorites.isNotEmpty()) add("shelf:favorites")
                                if (state.watchLater.isNotEmpty()) add("shelf:later")
                            }
                            addAll(cards.filter { !favoritesOnly || it.favorite }.map { it.id })
                        }
                        val index = keys.indexOf(key)
                        if (index >= 0) reorder.listState.scrollToItem(index)
                    }
                }
            },
            onDismiss = {
                pickerOpen = false
                if (isTv) focusScope.launch {
                    if (pickerFromCatalog) navigation.restoreFocus()
                    else {
                        withFrameNanos { }
                        withFrameNanos { }
                        pickerButtonFocus.requestFocus()
                    }
                }
            }
        )
    }
    BackHandler(enabled = isTv && navigation.hasCatalogFocus && !pickerOpen) {
        navigation.cancelMovement()
        toolbarFocus.requestFocus()
    }
    val renderShelf: @Composable (String) -> Unit = { key ->
        when (key) {
            "shelf:continue" -> FixedShelf(
                                catalogKey = "shelf:continue",
                                title = "Continue watching",
                                entryFocus = entryFocus.takeIf { entryKey == "shelf:continue" },
                                entryRowState = entryRowState.takeIf { entryKey == "shelf:continue" },
                                videos = state.continueWatching,
                                progressFor = progressFor,
                                cellWidth = cellWidth,
                                onPlay = onPlay,
                                onBlockChannel = onBlockChannel,
                                onHideVideo = onHideVideo,
                                onDownload = onDownload,
                                extraItemsFor = { video, dismiss ->
                                    FavoriteMenuItem(
                                        saved = video.id in favoriteIds,
                                        onClick = {
                                            dismiss()
                                            onToggleFavorite(video)
                                        }
                                    )
                                    WatchLaterMenuItem(
                                        saved = video.id in watchLaterIds,
                                        onClick = {
                                            dismiss()
                                            onToggleWatchLater(video)
                                        }
                                    )
                                    AddToListMenuItem {
                                        dismiss()
                                        onAddToList(video)
                                    }
                                    DropdownMenuItem(
                                        text = { Text("Remove from Continue watching") },
                                        onClick = {
                                            dismiss()
                                            onRemoveContinue(video)
                                        }
                                    )
                                }
                            )
            "shelf:favorites" -> FixedShelf(
                                catalogKey = "shelf:favorites",
                                title = "Favorites",
                                onDiscover = onDiscover?.let { { it(DiscoverSource.favorites()) } },
                                entryFocus = entryFocus.takeIf { entryKey == "shelf:favorites" },
                                entryRowState = entryRowState.takeIf { entryKey == "shelf:favorites" },
                                videos = state.favorites,
                                progressFor = progressFor,
                                cellWidth = cellWidth,
                                onPlay = onPlay,
                                onBlockChannel = onBlockChannel,
                                onHideVideo = onHideVideo,
                                onDownload = onDownload,
                                extraItemsFor = { video, dismiss ->
                                    WatchLaterMenuItem(
                                        saved = video.id in watchLaterIds,
                                        onClick = {
                                            dismiss()
                                            onToggleWatchLater(video)
                                        }
                                    )
                                    AddToListMenuItem {
                                        dismiss()
                                        onAddToList(video)
                                    }
                                    DropdownMenuItem(
                                        text = { Text("Remove from Favorites") },
                                        onClick = {
                                            dismiss()
                                            onToggleFavorite(video)
                                        }
                                    )
                                }
                            )
            "shelf:later" -> FixedShelf(
                                catalogKey = "shelf:later",
                                title = "Watch later",
                                entryFocus = entryFocus.takeIf { entryKey == "shelf:later" },
                                entryRowState = entryRowState.takeIf { entryKey == "shelf:later" },
                                videos = state.watchLater,
                                progressFor = progressFor,
                                cellWidth = cellWidth,
                                onPlay = onPlay,
                                onBlockChannel = onBlockChannel,
                                onHideVideo = onHideVideo,
                                onDownload = onDownload,
                                extraItemsFor = { video, dismiss ->
                                    FavoriteMenuItem(
                                        saved = video.id in favoriteIds,
                                        onClick = {
                                            dismiss()
                                            onToggleFavorite(video)
                                        }
                                    )
                                    AddToListMenuItem {
                                        dismiss()
                                        onAddToList(video)
                                    }
                                    DropdownMenuItem(
                                        text = { Text("Remove from Watch later") },
                                        onClick = {
                                            dismiss()
                                            onToggleWatchLater(video)
                                        }
                                    )
                                }
                            )
        }
    }
    val renderCard: @Composable (Card, Boolean) -> Unit = { card, dragging ->
                            CardSection(
                                entryFocus = entryFocus.takeIf { entryKey == card.id },
                                entryRowState = entryRowState.takeIf { entryKey == card.id },
                                card = card,
                                shelf = state.shelves[card.id] ?: ShelfState(),
                                progressFor = progressFor,
                                cellWidth = cellWidth,
                                dragging = dragging,
                                reorder = reorder,
                                onPlay = { video -> onPlayFromCard(card, video) },
                                onRefresh = { onRefresh(card) },
                                onLoadMore = { onLoadMore(card) },
                                onRediscover = { onRediscover(card) },
                                onRemove = { removingId = card.id },
                                onRename = { renamingId = card.id },
                                onDiscover = onDiscover?.takeIf { card.isList || card.isPlaylist }
                                    ?.let { { it(DiscoverSource.of(card)) } },
                                onBlockChannel = onBlockChannel,
                                onHideVideo = onHideVideo,
                                onDownload = onDownload,
                                watchLaterIds = watchLaterIds,
                                onToggleWatchLater = onToggleWatchLater,
                                favoriteIds = favoriteIds,
                                onToggleFavorite = onToggleFavorite,
                                onAddToList = onAddToList,
                                onRemoveFromList = onRemoveFromList,
                                onToggleCardFavorite = onToggleCardFavorite,
                                onToggleCardSponsorBlock = onToggleCardSponsorBlock,
                                onToggleCardShowWatched = onToggleCardShowWatched,
                                onToggleCardExcludeContinueWatching =
                                    onToggleCardExcludeContinueWatching
                            )
    }
    CompositionLocalProvider(
        LocalTvCatalogNavigation provides navigation.takeIf { isTv },
        LocalBringIntoViewSpec provides if (isTv) TvManualVerticalScroll else LocalBringIntoViewSpec.current,
        LocalOverscrollConfiguration provides if (isTv) null else LocalOverscrollConfiguration.current
    ) {
    Column(Modifier.fillMaxSize().tvSafeArea(isTv)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = if (isTv) 8.dp else 0.dp)
                .onPreviewKeyEvent { event ->
                    val key = event.nativeKeyEvent
                    if (!isTv || entryKey == null || key.keyCode != android.view.KeyEvent.KEYCODE_DPAD_DOWN) false
                    else {
                        if (key.action == android.view.KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                            focusScope.launch {
                                navigation.enter(entryKey, entryFocus)
                            }
                        }
                        true
                    }
                },
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!isTv) Box {
                IconButton(onClick = { phoneMenuOpen = true }) {
                    Icon(Icons.Default.Menu, contentDescription = "Open menu")
                }
                DropdownMenu(expanded = phoneMenuOpen, onDismissRequest = { phoneMenuOpen = false }) {
                    DropdownMenuItem(text = { Text("Catalogs") }, leadingIcon = { Icon(TvPickerIcons.Catalogs, null) },
                        onClick = { phoneMenuOpen = false; pickerOpen = true })
                    DropdownMenuItem(text = { Text(if (favoritesOnly) "Show all catalogs" else "Favorites") },
                        leadingIcon = { Icon(Icons.Default.Favorite, null) },
                        onClick = { phoneMenuOpen = false; favoritesOnly = !favoritesOnly })
                    DropdownMenuItem(text = { Text("Downloads") },
                        leadingIcon = { Icon(androidx.compose.ui.res.painterResource(io.pickwick.plus.R.drawable.ic_download), null) },
                        onClick = { phoneMenuOpen = false; onDownloads() })
                    DropdownMenuItem(text = { Text("Add channel or catalog") }, leadingIcon = { Icon(Icons.Default.Add, null) },
                        onClick = { phoneMenuOpen = false; onAddCard() })
                    onProfiles?.let { action -> DropdownMenuItem(text = { Text("Profiles") },
                        leadingIcon = { Icon(Icons.Default.Person, null) }, onClick = { phoneMenuOpen = false; action() }) }
                    (onSendToTv ?: onImportFromPhone)?.let { action -> DropdownMenuItem(
                        text = { Text(if (onSendToTv != null) "Send to TV" else "Import from phone") },
                        leadingIcon = { Icon(Icons.Default.Share, null) }, onClick = { phoneMenuOpen = false; action() }) }
                    onAppLock?.let { action -> DropdownMenuItem(text = { Text("App lock") },
                        onClick = { phoneMenuOpen = false; action() }) }
                    onSettings?.let { action -> DropdownMenuItem(text = { Text("Settings") },
                        leadingIcon = { Icon(Icons.Default.Settings, null) },
                        onClick = { phoneMenuOpen = false; action() }) }
                }
            }
            Text(
                "Pickwick+",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            if (isTv) IconButton(
                onClick = { pickerFromCatalog = false; pickerOpen = true },
                modifier = Modifier.focusRequester(pickerButtonFocus).dpadFocusHighlight(CircleShape)
            ) { Icon(TvPickerIcons.Catalogs, contentDescription = "Catalogs") }
            if (isTv) {
            if (onProfiles != null) {
                IconButton(
                    onClick = onProfiles,
                    modifier = Modifier.dpadFocusHighlight(CircleShape)
                ) {
                    Icon(
                        Icons.Default.Person,
                        contentDescription = "Profiles"
                    )
                }
            }
            if (onAppLock != null) {
                IconButton(
                    onClick = onAppLock,
                    modifier = Modifier.dpadFocusHighlight(CircleShape)
                ) {
                    Icon(
                        Icons.Default.Lock,
                        contentDescription = "App lock"
                    )
                }
            }
            if (onSendToTv != null || onImportFromPhone != null) {
                IconButton(
                    onClick = { (onSendToTv ?: onImportFromPhone)?.invoke() },
                    modifier = Modifier.dpadFocusHighlight(CircleShape)
                ) {
                    Icon(
                        Icons.Default.Share,
                        contentDescription =
                            if (onSendToTv != null) "Send to TV" else "Import from phone"
                    )
                }
            }
            // The heart narrows the board to favorited catalogs; then the
            // offline catalog and search — the two routes off the board.
            IconButton(
                onClick = { favoritesOnly = !favoritesOnly },
                modifier = Modifier.dpadFocusHighlight(CircleShape)
            ) {
                Icon(
                    if (favoritesOnly) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                    contentDescription =
                        if (favoritesOnly) "Show all catalogs" else "Show favorite catalogs",
                    tint = if (favoritesOnly) MaterialTheme.colorScheme.primary
                    else androidx.compose.material3.LocalContentColor.current
                )
            }
            IconButton(
                onClick = onDownloads,
                modifier = Modifier.dpadFocusHighlight(CircleShape)
            ) {
                Icon(
                    androidx.compose.ui.res.painterResource(
                        io.pickwick.plus.R.drawable.ic_download
                    ),
                    contentDescription = "Downloads"
                )
            }
            }
            IconButton(
                onClick = onSearch,
                modifier = Modifier.focusRequester(toolbarFocus).dpadFocusHighlight(CircleShape)
            ) {
                Icon(
                    Icons.Default.Search,
                    contentDescription = "Search"
                )
            }
        }
        BoxWithConstraints(Modifier.weight(1f)) {
            when {
                !state.loaded -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                    CircularProgressIndicator()
                }
                state.cards.isEmpty() -> EmptyBoard(onAddCard, onSearch)
                isTv -> TvCatalogDeck(
                    navigation = navigation,
                    titleFor = { key -> when (key) {
                        "shelf:continue" -> "Continue watching"
                        "shelf:favorites" -> "Favorites"
                        "shelf:later" -> "Watch later"
                        else -> visibleCards.firstOrNull { it.id == key }?.let {
                            it.title.ifBlank { it.query.ifBlank { it.channelId } }
                        }.orEmpty()
                    } }
                ) { key ->
                    if (key in shelfKeys) renderShelf(key)
                    else visibleCards.firstOrNull { it.id == key }?.let { renderCard(it, false) }
                }
                else -> LazyColumn(
                    state = reorder.listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 16.dp),
                    // Fixed space plus each row's focus-growth gutter.
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // The derived shelves lead the board: what you're in the
                    // middle of, then what you set aside, then the cards.
                    // Neither is draggable — leadingItems above keeps them out
                    // of the reorder math. Keys are prefixed so they can never
                    // collide with a card id. The heart filter hides them all:
                    // that view is purely the favorited catalogs.
                    if (!favoritesOnly && state.continueWatching.isNotEmpty()) {
                        item(key = "shelf:continue") {
                            renderShelf("shelf:continue")
                        }
                    }
                    if (!favoritesOnly && state.favorites.isNotEmpty()) {
                        item(key = "shelf:favorites") {
                            renderShelf("shelf:favorites")
                        }
                    }
                    if (!favoritesOnly && state.watchLater.isNotEmpty()) {
                        item(key = "shelf:later") {
                            renderShelf("shelf:later")
                        }
                    }
                    val shownCards = if (favoritesOnly) cards.filter { it.favorite } else cards
                    if (favoritesOnly && shownCards.isEmpty()) {
                        item(key = "hint:no-favorites") {
                            Text(
                                "No favorite catalogs yet — open a card's ⋮ menu " +
                                    "and pick Favorite.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp)
                            )
                        }
                    }
                    itemsIndexed(shownCards, key = { _, card -> card.id }) { _, card ->
                        val dragging = reorder.draggingKey == card.id
                        // If this item leaves composition mid-drag (the size
                        // check above swapped the list back to state.cards, a
                        // card got removed from under the drag, etc.) the
                        // gesture detector's onDragEnd never fires — so the
                        // pump job and the picked-up state would otherwise
                        // wedge open forever.
                        DisposableEffect(card.id) {
                            onDispose {
                                if (reorder.draggingKey == card.id) reorder.cancelDrag()
                            }
                        }
                        // The picked-up card floats: translated by the gesture,
                        // lifted with a shadow, and above its neighbours. The
                        // others are animated into their new slots by the lazy
                        // list itself (stable keys make that free).
                        Surface(
                            color = if (dragging) {
                                MaterialTheme.colorScheme.surfaceVariant
                            } else {
                                Color.Transparent
                            },
                            shape = RoundedCornerShape(12.dp),
                            shadowElevation = if (dragging) 12.dp else 0.dp,
                            modifier = if (dragging) {
                                Modifier
                                    .zIndex(1f)
                                    .graphicsLayer {
                                        translationY = reorder.offsetFor(card.id)
                                        scaleX = 1.02f
                                        scaleY = 1.02f
                                    }
                            } else if (isTv) {
                                // Catalog fade/placement animations otherwise compete
                                // with D-pad scrolling as lazy rows enter the viewport.
                                Modifier
                            } else {
                                Modifier.animateItem()
                            }
                        ) {
                            renderCard(card, dragging)
                        }
                    }
                }
            }
        }
    }

    }
    // Re-resolved from state.cards every recomposition rather than held as a
    // Card snapshot: a rename/remove elsewhere (or the card vanishing outright)
    // must be reflected here instead of the dialog acting on stale data. If
    // the card is gone, the dialog just closes.
    renamingId?.let { id ->
        val card = state.cards.firstOrNull { it.id == id }
        if (card == null) {
            LaunchedEffect(id) { renamingId = null }
        } else {
            RenameCardDialog(
                card = card,
                onConfirm = { title ->
                    onRename(card, title)
                    renamingId = null
                },
                onDismiss = { renamingId = null }
            )
        }
    }
    removingId?.let { id ->
        val card = state.cards.firstOrNull { it.id == id }
        if (card == null) {
            LaunchedEffect(id) { removingId = null }
        } else {
            RemoveCardDialog(
                card = card,
                onConfirm = {
                    onRemove(card)
                    removingId = null
                },
                onDismiss = { removingId = null }
            )
        }
    }
}

/** Prefilled with the current title; blank input is rejected up front. */
@Composable
private fun RenameCardDialog(card: Card, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var title by remember(card.id) { mutableStateOf(card.title) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename card") },
        text = {
            Column {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    singleLine = true,
                    label = { Text("Title") },
                    modifier = Modifier.fillMaxWidth()
                )
                if (card.isTopic) {
                    Text(
                        "The topic searched for stays \"${card.query}\" — this is " +
                            "just what the card is called.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(title) }, enabled = title.isNotBlank()) {
                Text("Rename")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

/**
 * Removal is confirmed because it is destructive beyond the card itself: a topic
 * card's discovered channel set costs several requests to rebuild, and it is
 * gone with the card.
 */
@Composable
private fun RemoveCardDialog(card: Card, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Remove \"${card.title.ifBlank { card.query }}\"?") },
        text = {
            Text(
                if (card.isTopic) {
                    "The ${card.channelIds.size} channels found for this topic go with it. " +
                        "Adding it again re-runs discovery."
                } else {
                    "The card comes off your board. Nothing else is affected."
                }
            )
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Remove") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun EmptyBoard(onAddCard: () -> Unit, onSearch: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("Your board is empty", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Add a channel and its latest uploads appear here. Nothing else does.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp, bottom = 24.dp)
        )
        OutlinedButton(
            onClick = onAddCard,
            modifier = Modifier.dpadFocusHighlight(CircleShape)
        ) { Text("+ Add channel card") }
        TextButton(
            onClick = onSearch,
            modifier = Modifier.dpadFocusHighlight(CircleShape)
        ) { Text("or search YouTube") }
    }
}

@Composable
private fun CardSection(
    entryFocus: FocusRequester? = null,
    entryRowState: LazyListState? = null,
    card: Card,
    shelf: ShelfState,
    progressFor: (Video) -> WatchProgress?,
    cellWidth: androidx.compose.ui.unit.Dp,
    dragging: Boolean,
    reorder: ReorderState,
    onPlay: (Video) -> Unit,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    onRediscover: () -> Unit,
    onRemove: () -> Unit,
    onRename: () -> Unit,
    onDiscover: (() -> Unit)?,
    onBlockChannel: (Video) -> Unit,
    onHideVideo: (Video) -> Unit,
    onDownload: (Video) -> Unit,
    watchLaterIds: Set<String>,
    onToggleWatchLater: (Video) -> Unit,
    favoriteIds: Set<String>,
    onToggleFavorite: (Video) -> Unit,
    onAddToList: (Video) -> Unit,
    onRemoveFromList: (Card, Video) -> Unit,
    onToggleCardFavorite: (Card) -> Unit,
    onToggleCardSponsorBlock: (Card) -> Unit,
    onToggleCardShowWatched: (Card) -> Unit,
    onToggleCardExcludeContinueWatching: (Card) -> Unit
) {
    val haptics = LocalHapticFeedback.current
    val tv = LocalTvCatalogNavigation.current != null
    var downloadAllOpen by rememberSaveable(card.id) { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
        val hideWatched = card.type == Card.TYPE_CHANNEL && !card.showWatched
        val visibleVideos = if (!hideWatched) shelf.videos
        else shelf.videos.filterNot { progressFor(it)?.isFinished == true }
    val rowState = LocalTvCatalogNavigation.current?.rowState(card.id) ?: entryRowState ?: rememberLazyListState()
    // Touch devices also extend the row as its end enters the viewport.
    if (!tv) LaunchedEffect(rowState, visibleVideos.size, shelf.loading) {
        snapshotFlow { rowState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }.collect { lastVisible ->
            if (visibleVideos.isNotEmpty() && lastVisible >= visibleVideos.lastIndex - 3) onLoadMore()
        }
    }
    TvHorizontalScrolling {
    Column {
        if (tv) TvCatalogHeader(
            card.title.ifBlank { card.query.ifBlank { card.channelId } }, visibleVideos.size,
            status = if (shelf.loadingMore) "Loading more..." else shelf.moreError
        ) else Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                Modifier
                    .weight(1f)
                    // The drag gesture lives on the title column *only* — not
                    // the whole header Row, which also hosts the overflow
                    // IconButton. On the Row, a long-press anywhere (including
                    // on the button) picked up the card and swallowed the
                    // subsequent menu tap. The shelf below keeps its horizontal
                    // scroll and its cells keep their own gestures — a
                    // long-press there must never pick up the card either.
                    .pointerInput(card.id) {
                        detectDragGesturesAfterLongPress(
                            onDragStart = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                reorder.onDragStart(card.id)
                            },
                            onDrag = { _, amount -> reorder.onDrag(amount.y) },
                            onDragEnd = { reorder.onDragEnd() },
                            onDragCancel = { reorder.onDragEnd() }
                        )
                    }
            ) {
                Text(
                    card.title.ifBlank { card.query.ifBlank { card.channelId } },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                // A topic card's shelf is only as good as the channels behind
                // it, so the count (and the discovery state) is part of the
                // header rather than hidden in a detail screen.
                if (dragging) {
                    Text(
                        "moving — release to drop",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1
                    )
                } else if (card.isTopic) {
                    Text(
                        when {
                            shelf.discovering -> "finding channels…"
                            card.channelIds.isEmpty() -> "no channels yet"
                            else -> "${card.channelIds.size} channels"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
            }
            // A spinner only while the shelf is still empty; the RSS→extractor
            // upgrade happens silently, so the header doesn't flicker.
            if (shelf.loading && shelf.videos.isEmpty()) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            }
            if (!isTelevision(androidx.compose.ui.platform.LocalContext.current)) CardMenu(
                isTopic = card.isTopic,
                isChannel = card.type == Card.TYPE_CHANNEL,
                isFavorite = card.favorite,
                sponsorBlockDisabled = card.sponsorBlockDisabled,
                showWatched = card.showWatched,
                excludedFromContinueWatching = card.excludeFromContinueWatching,
                onRename = onRename,
                onRefresh = onRefresh,
                onRediscover = onRediscover,
                onDiscover = onDiscover,
                onToggleFavorite = { onToggleCardFavorite(card) },
                onToggleSponsorBlock = { onToggleCardSponsorBlock(card) },
                onToggleShowWatched = { onToggleCardShowWatched(card) },
                onToggleExcludeContinueWatching = {
                    onToggleCardExcludeContinueWatching(card)
                },
                onDownloadAll = { downloadAllOpen = true },
                onRemove = onRemove
            )
        }
        if (downloadAllOpen) CatalogDownloadDialog(
            title = card.title.ifBlank { card.query.ifBlank { card.channelId } },
            videos = shelf.videos,
            hasMore = shelf.hasMore && !card.isList,
            loadingMore = shelf.loading || shelf.loadingMore,
            loadError = shelf.moreError,
            onLoadMore = onLoadMore,
            onDownload = { picked, audioOnly ->
                picked.forEach { DownloadService.enqueue(context, it, audioOnly = audioOnly) }
            },
            onDismiss = { downloadAllOpen = false }
        )
        // Channel shelves hide finished videos unless the card opts out.
        // Filtered at render time (not shelf-build time) so a video finished
        // minutes ago disappears on the next progress refresh, no refetch.
        when {
            shelf.error != null && shelf.videos.isEmpty() -> Row(
                Modifier.padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Couldn't load: ${shelf.error}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                AssistChip(onClick = onRefresh, label = { Text("Retry") })
            }
            visibleVideos.isEmpty() && !shelf.loading -> Text(
                // Distinguish "nothing here" from "everything's been seen" —
                // the second also points at the way to bring them back.
                if (shelf.videos.isEmpty()) "No videos"
                else if (isTelevision(androidx.compose.ui.platform.LocalContext.current)) "All watched"
                else "All watched — ⋮ menu shows them again",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp)
            )
            else -> LazyRow(
                state = rowState,
                // Vertical padding is the room the focus grow needs: a
                // LazyRow clips to its bounds, so without it the 5% scale on
                // the focused cell shaved the channel line off the bottom.
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = SHELF_FOCUS_PAD),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(visibleVideos, key = { it.id }) { video ->
                    VideoCell(
                        catalogKey = card.id,
                        first = video.id == visibleVideos.firstOrNull()?.id,
                        last = video.id == visibleVideos.lastOrNull()?.id,
                        catalogSize = visibleVideos.size,
                        onNearEnd = { if (shelf.hasMore && visibleVideos.takeLast(5).any { it.id == video.id }) onLoadMore() },
                        onRightEdge = onLoadMore,
                        entryFocus = entryFocus.takeIf { video.id == visibleVideos.firstOrNull()?.id },
                        video = video,
                        progress = progressFor(video),
                        width = cellWidth,
                        onClick = { onPlay(video) },
                        onBlockChannel = onBlockChannel,
                        onHideVideo = onHideVideo,
                        onDownload = onDownload,
                        extraMenuItems = { dismiss ->
                            FavoriteMenuItem(
                                saved = video.id in favoriteIds,
                                onClick = {
                                    dismiss()
                                    onToggleFavorite(video)
                                }
                            )
                            WatchLaterMenuItem(
                                saved = video.id in watchLaterIds,
                                onClick = {
                                    dismiss()
                                    onToggleWatchLater(video)
                                }
                            )
                            AddToListMenuItem {
                                dismiss()
                                onAddToList(video)
                            }
                            // On a list card, the cell's own remove — curated
                            // lists shrink here, not via the blocklist.
                            if (card.isList) {
                                DropdownMenuItem(
                                    text = { Text("Remove from list") },
                                    onClick = {
                                        dismiss()
                                        onRemoveFromList(card, video)
                                    }
                                )
                            }
                        }
                    )
                }
            }
        }
    }
}
}

/**
 * One overflow per card header instead of a row of text buttons: management
 * actions are occasional, and the header's width belongs to the title.
 */
@Composable
private fun CardMenu(
    isTopic: Boolean,
    isChannel: Boolean,
    isFavorite: Boolean,
    sponsorBlockDisabled: Boolean,
    showWatched: Boolean,
    excludedFromContinueWatching: Boolean,
    onRename: () -> Unit,
    onRefresh: () -> Unit,
    onRediscover: () -> Unit,
    onDiscover: (() -> Unit)?,
    onToggleFavorite: () -> Unit,
    onToggleSponsorBlock: () -> Unit,
    onToggleShowWatched: () -> Unit,
    onToggleExcludeContinueWatching: () -> Unit,
    onDownloadAll: () -> Unit,
    onRemove: () -> Unit
) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { open = true },
            modifier = Modifier.dpadFocusHighlight(CircleShape)
        ) {
            Icon(Icons.Default.MoreVert, contentDescription = "Card options")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            onDiscover?.let { discover ->
                DropdownMenuItem(
                    text = { Text("Discover similar music") },
                    onClick = {
                        open = false
                        discover()
                    }
                )
            }
            DropdownMenuItem(
                text = { Text("Refresh") },
                onClick = {
                    open = false
                    onRefresh()
                }
            )
            DropdownMenuItem(
                text = { Text("Rename") },
                onClick = {
                    open = false
                    onRename()
                }
            )
            DropdownMenuItem(
                text = { Text("Download for offline…") },
                onClick = {
                    open = false
                    onDownloadAll()
                }
            )
            DropdownMenuItem(
                text = { Text(if (isFavorite) "Remove favorite" else "Favorite") },
                onClick = {
                    open = false
                    onToggleFavorite()
                }
            )
            DropdownMenuItem(
                text = {
                    Text(
                        if (sponsorBlockDisabled) "Enable SponsorBlock"
                        else "Disable SponsorBlock"
                    )
                },
                onClick = {
                    open = false
                    onToggleSponsorBlock()
                }
            )
            DropdownMenuItem(
                text = {
                    Text(
                        if (excludedFromContinueWatching) {
                            "Include in Continue Watching"
                        } else "Exclude from Continue Watching"
                    )
                },
                onClick = {
                    open = false
                    onToggleExcludeContinueWatching()
                }
            )
            if (isChannel) {
                DropdownMenuItem(
                    text = {
                        Text(if (showWatched) "Hide watched" else "Don't hide watched")
                    },
                    onClick = {
                        open = false
                        onToggleShowWatched()
                    }
                )
            }
            if (isTopic) {
                DropdownMenuItem(
                    text = { Text("Rediscover") },
                    onClick = {
                        open = false
                        onRediscover()
                    }
                )
            }
            DropdownMenuItem(
                text = { Text("Remove") },
                onClick = {
                    open = false
                    onRemove()
                }
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun VideoCell(
    catalogKey: String,
    first: Boolean,
    last: Boolean,
    catalogSize: Int,
    onNearEnd: () -> Unit = {},
    onRightEdge: () -> Unit = {},
    entryFocus: FocusRequester? = null,
    video: Video,
    progress: WatchProgress?,
    width: androidx.compose.ui.unit.Dp,
    onClick: () -> Unit,
    onBlockChannel: (Video) -> Unit,
    onHideVideo: (Video) -> Unit,
    onDownload: (Video) -> Unit,
    /** Surface-specific menu entries (Watch later, a shelf's own remove);
     *  handed the menu's dismiss so a tap can close it like the built-ins. */
    extraMenuItems: @Composable (dismiss: () -> Unit) -> Unit = {}
) {
    val tv = LocalTvCatalogNavigation.current != null
    val finished = progress?.isFinished == true
    // Long-press opens the suppression menu; a held OK on the remote maps to
    // the same `menu = true` (the TV pass the original comment promised).
    var menu by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val navigation = LocalTvCatalogNavigation.current
    val ownFocus = remember { FocusRequester() }
    val focus = entryFocus ?: ownFocus
    LaunchedEffect(focused, catalogSize) { if (focused) onNearEnd() }
    DisposableEffect(navigation, catalogKey, video.id, focus) {
        navigation?.register(catalogKey, video.id, focus)
        onDispose { navigation?.unregister(catalogKey, video.id, focus) }
    }
    Box(
        Modifier
            .width(width)
            .focusRequester(focus)
            .focusProperties {
                // Preserve the source focus target until the destination receives focus.
                // Disabling it during handoff makes Android fall back to the toolbar.
                canFocus = navigation == null || navigation.currentKey == catalogKey || navigation.moving
                if (tv && first) left = FocusRequester.Cancel
                if (tv && last) right = FocusRequester.Cancel
            }
            .onPreviewKeyEvent { event ->
                val key = event.nativeKeyEvent
                when {
                    !tv -> false
                    last && key.keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (key.action == android.view.KeyEvent.ACTION_DOWN && key.repeatCount == 0) onRightEdge()
                        true
                    }
                    first && key.keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (key.action == android.view.KeyEvent.ACTION_DOWN && key.repeatCount == 0) navigation?.openPicker?.invoke()
                        true
                    }
                    else -> false
                }
            }
            // Keep the focus/bring-into-view bounds fixed. Only the artwork
            // inside this box grows, so horizontal moves cannot nudge a shelf.
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) navigation?.focused(catalogKey, video.id)
            }
            .dpadLongPress(onClick = onClick) { menu = true }
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = if (tv) null else LocalIndication.current,
                onClick = onClick,
                onLongClick = { menu = true }
            )
    ) {
      Column(
        Modifier.fillMaxWidth()
            .dpadFocusHighlight(RoundedCornerShape(10.dp), scaleOnFocus = true,
                focusedOverride = focused)
            .clip(RoundedCornerShape(10.dp))
            // Watched videos are deprioritized, not hidden: still reachable,
            // but they stop competing with the unwatched ones for attention.
            .alpha(if (finished && !tv) 0.45f else 1f)
    ) {
        VideoSuppressMenu(
            expanded = menu,
            video = video,
            onDismiss = { menu = false },
            onBlockChannel = onBlockChannel,
            onHideVideo = onHideVideo,
            onDownload = onDownload,
            extraItems = { extraMenuItems { menu = false } }
        )
        Box {
            AsyncImage(
                model = video.thumbnailUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .alpha(if (finished && tv) 0.55f else 1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
            )
            // Badge layout (TODO B.5): views top-left, upload date bottom-left,
            // duration bottom-right; the "new channel" tag takes top-right.
            if (video.durationSeconds > 0) {
                ThumbBadge(formatDuration(video.durationSeconds), Modifier.align(Alignment.BottomEnd))
            }
            formatViews(video.viewCount).takeIf { it.isNotEmpty() }?.let {
                ThumbBadge(it, Modifier.align(Alignment.TopStart))
            }
            formatBadgeDate(video.publishedMs).takeIf { it.isNotEmpty() }?.let {
                ThumbBadge(it, Modifier.align(Alignment.BottomStart).padding(bottom = 4.dp))
            }
            // A fresh-pass hit: not from a channel the user's card actually
            // covers, so it says so instead of passing itself off as one.
            if (video.fromNewChannel) {
                Text(
                    "new channel",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.85f))
                        .padding(horizontal = 4.dp, vertical = 1.dp)
                )
            }
            // The watched marker, in YouTube's idiom: a red bar across the foot
            // of the thumbnail showing how far in you got. A finished video
            // keeps a full bar rather than losing the marker entirely — the
            // dimming above says "seen", the bar says "seen all of it", and
            // between them there is no state that reads as unwatched.
            if (progress != null && progress.fraction > 0.01f) {
                WatchedBar(progress.fraction, Modifier.align(Alignment.BottomStart))
            }
        }
        Text(
            video.title,
            style = if (tv) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall,
            // Always two lines, even for a short title: every cell in a shelf
            // must be the same height. Compose's Down search accepts any
            // focusable whose top and bottom both sit below the focused
            // rect, and the focused cell is scaled 5% (its top rises), so a
            // taller neighbour in the SAME row qualified — and won whenever
            // the next shelf was still off-screen and uncomposed. Down then
            // went sideways on TV. Equal heights make siblings never qualify.
            minLines = 2,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = if (tv) 12.dp else 6.dp, start = 4.dp, end = 4.dp)
        )
        Text(
            video.channelName,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp, start = 2.dp, end = 2.dp)
        )
    }
    }
}

/**
 * A derived shelf — Continue Watching or Watch Later. Same cell chrome as a
 * card's shelf, but the header is just a title: nothing to rename, refresh,
 * or drag, and its contents are managed per-video through the long-press
 * menu ([extraItemsFor] supplies that shelf's own entries).
 */
@Composable
private fun FixedShelf(
    catalogKey: String,
    entryFocus: FocusRequester? = null,
    entryRowState: LazyListState? = null,
    title: String,
    /** A header "Discover" action (Favorites only); null = plain header. */
    onDiscover: (() -> Unit)? = null,
    videos: List<Video>,
    progressFor: (Video) -> WatchProgress?,
    cellWidth: androidx.compose.ui.unit.Dp,
    onPlay: (Video) -> Unit,
    onBlockChannel: (Video) -> Unit,
    onHideVideo: (Video) -> Unit,
    onDownload: (Video) -> Unit,
    extraItemsFor: @Composable (video: Video, dismiss: () -> Unit) -> Unit
) {
    val tv = LocalTvCatalogNavigation.current != null
    TvHorizontalScrolling {
    Column {
        if (tv) TvCatalogHeader(title, videos.size) else if (onDiscover != null) Row(
            // Same geometry as a card header with its overflow button.
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            androidx.compose.material3.TextButton(onClick = onDiscover) { Text("Discover") }
        } else Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // End padding matches the card headers' title edge; bottom matches
            // their header row so the shelves sit on the same rhythm.
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
        )
        LazyRow(
            state = LocalTvCatalogNavigation.current?.rowState(catalogKey) ?: entryRowState ?: rememberLazyListState(),
            // Same focus-grow room as a card's shelf, so both rows clip alike.
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = SHELF_FOCUS_PAD),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(videos, key = { it.id }) { video ->
                VideoCell(
                    catalogKey = catalogKey,
                    first = video.id == videos.firstOrNull()?.id,
                    last = video.id == videos.lastOrNull()?.id,
                    catalogSize = videos.size,
                    entryFocus = entryFocus.takeIf { video.id == videos.firstOrNull()?.id },
                    video = video,
                    progress = progressFor(video),
                    width = cellWidth,
                    onClick = { onPlay(video) },
                    onBlockChannel = onBlockChannel,
                    onHideVideo = onHideVideo,
                    onDownload = onDownload,
                    extraMenuItems = { dismiss -> extraItemsFor(video, dismiss) }
                )
            }
        }
    }
}
}

/** The save/unsave toggle, labelled by current membership. */
@Composable
internal fun FavoriteMenuItem(saved: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(if (saved) "Remove from Favorites" else "Favorite") },
        onClick = onClick
    )
}

@Composable
internal fun AddToListMenuItem(onClick: () -> Unit) {
    DropdownMenuItem(text = { Text("Add to list…") }, onClick = onClick)
}

/**
 * The "Add to list…" picker: existing lists to tap, or a name to create one
 * with this video already in it. Hosted by MainActivity so the same dialog
 * serves the board and search.
 */
@Composable
internal fun AddToListDialog(
    video: Video,
    lists: List<Card>,
    onPick: (Card) -> Unit,
    onCreate: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add to list") },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    video.title,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(8.dp))
                if (lists.isEmpty()) {
                    Text(
                        "No lists yet — name one below.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    LazyColumn(Modifier.heightIn(max = 300.dp)) {
                        items(lists, key = { it.id }) { card ->
                            Text(
                                card.title,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onPick(card) }
                                    .padding(vertical = 10.dp, horizontal = 4.dp)
                            )
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    label = { Text("New list name") },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onCreate(name) },
                enabled = name.isNotBlank()
            ) { Text("Create + add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
internal fun WatchLaterMenuItem(saved: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(if (saved) "Remove from Watch later" else "Watch later") },
        onClick = onClick
    )
}

/**
 * The block/hide menu (TODO B.4), shared by every video surface. "Block
 * channel" suppresses the channel everywhere — shelves, topic discovery, the
 * search passes, open search; "Hide this video" suppresses just the one id.
 */
@Composable
internal fun VideoSuppressMenu(
    expanded: Boolean,
    video: Video,
    onDismiss: () -> Unit,
    onBlockChannel: (Video) -> Unit,
    onHideVideo: (Video) -> Unit,
    onDownload: (Video) -> Unit,
    /** Surface-specific items (e.g. search's "Add channel card"), rendered
     *  between Download and the suppression pair. */
    extraItems: @Composable () -> Unit = {}
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss,
        modifier = Modifier.consumeOpeningDpadGesture()) {
        // Download first: the other two make the video go away, and the
        // destructive pair should not sit under the finger's first landing.
        DropdownMenuItem(
            text = { Text("Download") },
            onClick = {
                onDismiss()
                onDownload(video)
            }
        )
        extraItems()
        DropdownMenuItem(
            text = {
                Text("Block " + video.channelName.ifBlank { "channel" })
            },
            enabled = video.channelId.isNotBlank() || video.channelName.isNotBlank(),
            onClick = {
                onDismiss()
                onBlockChannel(video)
            }
        )
        DropdownMenuItem(
            text = { Text("Hide this video") },
            onClick = {
                onDismiss()
                onHideVideo(video)
            }
        )
    }
}

/**
 * YouTube's red, matched deliberately: this marker means the same thing there,
 * and a familiar signal is worth more than palette consistency on a 4dp strip
 * that has to read at a glance against arbitrary thumbnail artwork.
 */
private val WatchedRed = Color(0xFFFF0000)

/**
 * The watched-progress bar under a thumbnail. Continuous rather than Material's
 * default segmented look — no end-cap dot and no gap before the track — because
 * the thing it should resemble is YouTube's bar, not a loading indicator.
 */
@Composable
internal fun WatchedBar(fraction: Float, modifier: Modifier = Modifier) {
    LinearProgressIndicator(
        progress = { fraction },
        color = WatchedRed,
        // A dark, semi-opaque track: the remaining stretch has to stay legible
        // over both bright and black thumbnails.
        trackColor = Color.Black.copy(alpha = 0.55f),
        gapSize = 0.dp,
        drawStopIndicator = {},
        modifier = modifier
            .fillMaxWidth()
            .height(4.dp)
    )
}

/** The shared thumbnail-overlay badge chrome: small text on a dark scrim. */
@Composable
private fun ThumbBadge(text: String, modifier: Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = Color.White,
        modifier = modifier
            .padding(6.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(Color.Black.copy(alpha = 0.7f))
            .padding(horizontal = 4.dp, vertical = 1.dp)
    )
}

/** "1.2K", "45K", "1.2M" — the views badge is a magnitude, not a number. */
internal fun formatViews(views: Long): String = when {
    views < 0 -> ""
    views < 1_000 -> views.toString()
    views < 10_000 -> trimmedTenth(views / 100) + "K"
    views < 1_000_000 -> "${views / 1_000}K"
    views < 10_000_000 -> trimmedTenth(views / 100_000) + "M"
    else -> "${views / 1_000_000}M"
}

/** 12 tenths → "1.2"; 10 → "1" — no trailing ".0" on a badge. */
private fun trimmedTenth(tenths: Long): String =
    if (tenths % 10 == 0L) "${tenths / 10}" else "${tenths / 10}.${tenths % 10}"

/** Main-thread only (composition); rebuilt if the locale changes. */
private var badgeDateFormat: Pair<java.util.Locale, java.text.SimpleDateFormat>? = null

/** "15 Aug" — the upload-date badge (dd MMM per TODO B.5); empty when unknown. */
internal fun formatBadgeDate(publishedMs: Long): String {
    if (publishedMs <= 0) return ""
    val locale = java.util.Locale.getDefault()
    val format = badgeDateFormat?.takeIf { it.first == locale }?.second
        ?: java.text.SimpleDateFormat("d MMM", locale)
            .also { badgeDateFormat = locale to it }
    return format.format(java.util.Date(publishedMs))
}

/** h:mm:ss over an hour, m:ss below — the badge is glanced at, not read. */
internal fun formatDuration(seconds: Long): String {
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) {
        String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(java.util.Locale.ROOT, "%d:%02d", m, s)
    }
}

/**
 * Minimal add-a-card flow, in two modes: type a channel name and tap a result,
 * or switch to topic mode where the typed text *is* the card. The full search
 * surface (videos, playlists, "make this a card") is a later build step.
 */
@Composable
fun AddChannelDialog(
    state: AddCardState,
    onQueryChange: (String) -> Unit,
    onTopicModeChange: (Boolean) -> Unit,
    onListModeChange: (Boolean) -> Unit,
    onPick: (YouTubeRepository.ChannelResult) -> Unit,
    onAddTopic: (String) -> Unit,
    onAddList: (String) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                when {
                    state.listMode -> "New list"
                    state.topicMode -> "Add topic card"
                    else -> "Add channel card"
                }
            )
        },
        text = {
            Column(Modifier.fillMaxWidth()) {
                // Chips rather than a switch: the modes are peers, and which
                // one is active has to be obvious before anything is typed.
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = !state.topicMode && !state.listMode,
                        onClick = { onTopicModeChange(false) },
                        label = { Text("Channel") }
                    )
                    FilterChip(
                        selected = state.topicMode,
                        onClick = { onTopicModeChange(true) },
                        label = { Text("Topic") }
                    )
                    FilterChip(
                        selected = state.listMode,
                        onClick = { onListModeChange(true) },
                        label = { Text("List") }
                    )
                }
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = state.query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    label = {
                        Text(
                            when {
                                state.listMode -> "List name"
                                state.topicMode -> "Topic"
                                else -> "Channel name"
                            }
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                if (state.topicMode) {
                    Text(
                        "Finds channels that keep publishing about this, then " +
                            "merges their latest uploads by date.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
                if (state.listMode) {
                    Text(
                        "A hand-curated list: long-press any video and pick " +
                            "\"Add to list\" to fill it. Plays in order in the car.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
                Spacer(Modifier.height(12.dp))
                if (state.searching) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                }
                // Errors and notices sit alongside whatever results are still
                // on screen — a failed refresh must not wipe out a prior
                // successful search the user could still act on.
                state.error?.let {
                    Text(
                        "Search failed: $it",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                }
                state.notice?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                }
                if (!state.topicMode && !state.listMode && state.results.isNotEmpty()) {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 400.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        items(state.results, key = { it.url }) { channel ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onPick(channel) }
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                AsyncImage(
                                    model = channel.avatarUrl,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.surfaceVariant)
                                )
                                Column(Modifier.padding(start = 12.dp)) {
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
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            when {
                state.listMode -> TextButton(
                    onClick = { onAddList(state.query) },
                    enabled = state.query.isNotBlank()
                ) { Text("Create list") }

                state.topicMode -> TextButton(
                    onClick = { onAddTopic(state.query) },
                    enabled = state.query.isNotBlank()
                ) { Text("Add topic card") }

                else -> TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
        dismissButton = if (state.topicMode || state.listMode) {
            { TextButton(onClick = onDismiss) { Text("Cancel") } }
        } else null
    )
}

/** 1.2M / 34K / 812 — subscriber counts are only ever read as an order of magnitude. */
internal fun formatCount(count: Long): String = when {
    count >= 1_000_000 -> String.format(java.util.Locale.ROOT, "%.1fM", count / 1_000_000.0)
    count >= 1_000 -> String.format(java.util.Locale.ROOT, "%.0fK", count / 1_000.0)
    else -> count.toString()
}
