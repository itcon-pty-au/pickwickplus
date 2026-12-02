package io.pickwick.plus.ui

import android.app.Application
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.pickwick.plus.data.Blocklist
import io.pickwick.plus.data.BlockStore
import io.pickwick.plus.data.BoardStore
import io.pickwick.plus.data.Card
import io.pickwick.plus.data.InnerTubeSearch
import io.pickwick.plus.data.JunkFilter
import io.pickwick.plus.data.ShortsProbe
import io.pickwick.plus.data.TopicRanking
import io.pickwick.plus.data.TopicRelevance
import io.pickwick.plus.data.Video
import io.pickwick.plus.data.WatchHistoryStore
import io.pickwick.plus.data.WatchProgress
import io.pickwick.plus.data.YouTubeRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One card's shelf. */
@Immutable
data class ShelfState(
    val videos: List<Video> = emptyList(),
    val loading: Boolean = true,
    /** Topic cards only: channel discovery is running, which is the slow part. */
    val discovering: Boolean = false,
    /** Set only when the shelf has nothing to show: a card with stale RSS videos
     *  is not an error, it just never got its upgrade. */
    val error: String? = null,
    val loadingMore: Boolean = false,
    val hasMore: Boolean = true,
    val moreError: String? = null
)

@Immutable
data class BoardState(
    val cards: List<Card> = emptyList(),
    /** Keyed by card id. */
    val shelves: Map<String, ShelfState> = emptyMap(),
    /** Keyed by video id (WatchHistoryStore.watchKey) — matches Video.id. */
    val progress: Map<String, WatchProgress> = emptyMap(),
    /** Mid-watch videos, most recently watched first — the resume shelf. */
    val continueWatching: List<Video> = emptyList(),
    /** The user's saved-for-later list, newest saved first. */
    val watchLater: List<Video> = emptyList(),
    /** The user's favorites, newest first — permanent, unlike Watch Later. */
    val favorites: List<Video> = emptyList(),
    val loaded: Boolean = false
)

/**
 * One notice emission. Deliberately a plain class (identity equals): posting
 * the same text twice in a row must still count as a new notice, so the
 * search banner's auto-dismiss timer restarts instead of inheriting a
 * nearly-expired one.
 */
class CardNotice(val text: String)

data class AddCardState(
    val query: String = "",
    /** True while the dialog is in "add a topic card" mode (no channel picking). */
    val topicMode: Boolean = false,
    /** True while the dialog is in "create a list" mode (name only, no search). */
    val listMode: Boolean = false,
    val searching: Boolean = false,
    val results: List<YouTubeRepository.ChannelResult> = emptyList(),
    val error: String? = null,
    /** Non-error feedback, e.g. picking a channel already on the board. */
    val notice: String? = null
)

/**
 * Owns the board and one shelf per card. Survives rotation, so a card's videos
 * are fetched once per process rather than once per configuration change.
 */
class BoardViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = YouTubeRepository()
    private val store = BoardStore(app)
    private val history = WatchHistoryStore(app)
    private val shelfCache = io.pickwick.plus.data.ShelfCacheStore(app)
    private val blockStore = BlockStore(app)
    private val watchLaterStore = io.pickwick.plus.data.WatchLaterStore(app)
    private val favoritesStore = io.pickwick.plus.data.FavoritesStore(app)
    private val customListStore = io.pickwick.plus.data.CustomListStore(app)
    private val continueStore = io.pickwick.plus.data.ContinueWatchingStore(app)

    /**
     * The blocklist, exposed so other surfaces (open search) can apply the
     * same suppression without a second store reader.
     */
    private val _blocklist = MutableStateFlow(Blocklist())
    val blocklist: StateFlow<Blocklist> = _blocklist.asStateFlow()

    /** The one filter every shelf write goes through — a block holds everywhere. */
    private fun visible(videos: List<Video>): List<Video> {
        val blocks = _blocklist.value
        return if (blocks.isEmpty()) videos else videos.filterNot { blocks.blocks(it) }
    }

    /**
     * Block a channel everywhere: shelves, topic discovery, search passes and
     * open search. By id and name both — see [Blocklist] for why.
     */
    fun blockChannel(video: Video) = updateBlocklist {
        it.withBlockedChannel(video.channelId, video.channelName)
    }

    /** Hide one video everywhere, by id. */
    fun hideVideo(video: Video) = updateBlocklist { it.withHiddenVideo(video.id) }

    private fun updateBlocklist(transform: (Blocklist) -> Blocklist) {
        val updated = transform(_blocklist.value)
        _blocklist.value = updated
        viewModelScope.launch(Dispatchers.IO) { blockStore.save(updated) }
        // Scrub what's already on screen — the block must land on the shelf
        // the user is looking at, not on the next refetch. The derived
        // shelves too: Continue Watching and Watch Later are video surfaces
        // like any other.
        _state.update { s ->
            s.copy(
                shelves = s.shelves.mapValues { (_, shelf) ->
                    shelf.copy(videos = shelf.videos.filterNot { updated.blocks(it) })
                },
                continueWatching = s.continueWatching.filterNot { updated.blocks(it) },
                watchLater = s.watchLater.filterNot { updated.blocks(it) },
                favorites = s.favorites.filterNot { updated.blocks(it) }
            )
        }
    }

    /** Serializes all board saves to one lane: concurrent writers must not race
     *  and silently drop each other's changes (last-writer-wins on a snapshot). */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val persistDispatcher = Dispatchers.IO.limitedParallelism(1)

    private val _state = MutableStateFlow(BoardState())
    val state: StateFlow<BoardState> = _state.asStateFlow()

    private val _addCard = MutableStateFlow(AddCardState())
    val addCard: StateFlow<AddCardState> = _addCard.asStateFlow()

    /**
     * Outcome of the last add-a-card attempt, for surfaces that aren't the
     * dialog (open search). The dialog has [AddCardState.notice] in its own
     * state because it stays open and inline; the search screen shows it as an
     * auto-dismissing banner ([clearCardNotice] fires on a timer there, and as
     * a safety net when leaving search).
     */
    private val _cardNotice = MutableStateFlow<CardNotice?>(null)
    val cardNotice: StateFlow<CardNotice?> = _cardNotice.asStateFlow()

    fun clearCardNotice() {
        _cardNotice.value = null
    }

    /** One load per card, cancelled and replaced when that card is refreshed. */
    private val loads = mutableMapOf<String, Job>()
    private var searchJob: Job? = null

    companion object {
        /** Partial network results paint only a shelf that has no cached content. */
        internal fun refreshPreview(existing: List<Video>, incoming: List<Video>): List<Video> =
            existing.ifEmpty { incoming }

        /**
         * Stale-then-fresh swap keyed by video id: the extractor record wins
         * (it has a duration), but an RSS entry the uploads tab hasn't caught
         * up with yet is kept rather than made to disappear. Newest first.
         * A pure function (no instance state) so it's directly testable
         * without an Application context.
         */
        internal fun merge(quick: List<Video>, full: List<Video>): List<Video> {
            val byId = LinkedHashMap<String, Video>()
            quick.forEach { byId[it.id] = it }
            full.forEach { byId[it.id] = it }
            return byId.values.sortedByDescending { it.publishedMs }
        }

        /**
         * Moves one card and renumbers every [Card.position] to its new index.
         * Out-of-range indices are clamped rather than rejected: the caller is a
         * gesture (and later a D-pad slide), and a fling past the end of the
         * board should mean "last", not "crash".
         *
         * Pure, and the single definition of what a reorder *is* — the touch
         * gesture, the eventual TV gesture and the tests all go through it.
         */
        internal fun reorder(cards: List<Card>, from: Int, to: Int): List<Card> {
            if (cards.size < 2) return cards
            val f = from.coerceIn(0, cards.lastIndex)
            val t = to.coerceIn(0, cards.lastIndex)
            val moved = cards.toMutableList()
            moved.add(t, moved.removeAt(f))
            return moved.mapIndexed { index, card ->
                if (card.position == index) card else card.copy(position = index)
            }
        }

        /**
         * Renames one card. A blank (or whitespace-only) title keeps the old
         * one: an empty header would leave the card unidentifiable, and the
         * fallback chain in the UI would silently show the query or the UC… id
         * instead — which reads as data loss.
         */
        internal fun renamed(cards: List<Card>, cardId: String, title: String): List<Card> {
            val trimmed = title.trim()
            if (trimmed.isBlank()) return cards
            // A topic card's query is untouched: the title is display-only, so
            // renaming must not change which channels the shelf is built from.
            return cards.map { if (it.id == cardId) it.copy(title = trimmed) else it }
        }

        /**
         * What a snapshot save writes when the disk may hold cards this
         * ViewModel never created: the snapshot, plus any disk *list* card
         * (the only kind an external writer — CarService — creates) that the
         * ViewModel has never seen. Known-but-absent cards are ones the user
         * removed here; they stay removed. Pure for the tests.
         */
        internal fun reconciled(
            snapshot: List<Card>,
            disk: List<Card>,
            knownIds: Set<String>
        ): List<Card> = snapshot + disk.filter { d ->
            d.isList && d.id !in knownIds && snapshot.none { it.id == d.id }
        }
    }

    init {
        viewModelScope.launch {
            val (cards, blocks) = withContext(Dispatchers.IO) { store.load() to blockStore.load() }
            _blocklist.value = blocks
            knownCardIds.addAll(cards.map { it.id })
            // Cache-first warm-up (TODO B.2): a shelf younger than the TTL is
            // served as-is with no network at all — card content churns slowly
            // and every card has a manual Refresh. A stale one still paints
            // instantly, then revalidates on the background lane; only a card
            // with no cache at all starts from a spinner. The network passes
            // themselves stay background-lane: a user's tap must never queue
            // behind warm-up.
            val cached = withContext(Dispatchers.IO) {
                cards.associate { it.id to shelfCache.load(it.id) }
            }
            val now = System.currentTimeMillis()
            // Publish the board and cached shelves together. Showing empty
            // cards before the cache read completes makes a warm start flicker.
            val warmShelves = cached.mapNotNull { (id, hit) ->
                hit?.takeIf { it.videos.isNotEmpty() }?.let {
                    id to ShelfState(videos = visible(it.videos), loading = false)
                }
            }.toMap()
            _state.update { it.copy(cards = cards, shelves = warmShelves, loaded = true) }
            refreshProgress()
            cards.forEach { card ->
                val hit = cached[card.id]
                if (hit != null && hit.videos.isNotEmpty()) {
                    if (!hit.isFresh(now)) load(card, background = true)
                } else {
                    load(card, background = true)
                }
            }
        }
    }

    /**
     * Re-read watch history and rebuild the derived shelves. Called when the
     * board comes back to the front: the player wrote progress into prefs
     * while this screen was stopped, which is exactly what moves a video
     * into (or out of) Continue Watching.
     */
    /**
     * Bumped (main thread only) by every user edit of the derived shelves.
     * [refreshProgress] snapshots it before its store read and refuses to
     * overwrite the shelf lists if an edit landed in between — otherwise a
     * slow read could revert a toggle the user just made, and the *next*
     * toggle, computed from the reverted state, would persist the loss.
     */
    private var shelfEdits = 0

    fun refreshProgress() {
        val editsAtStart = shelfEdits
        viewModelScope.launch {
            // persistDispatcher, not IO: the single write lane means every
            // queued toggle save has landed before this read sees the stores.
            val (all, resumable, saved) = withContext(persistDispatcher) {
                val progress = history.all()
                Triple(
                    progress,
                    io.pickwick.plus.data.ContinueWatchingStore.shelf(
                        continueStore.all(), progress
                    ),
                    watchLaterStore.load() to favoritesStore.load()
                )
            }
            _state.update {
                if (shelfEdits == editsAtStart) it.copy(
                    progress = all,
                    continueWatching = visible(resumable),
                    watchLater = visible(saved.first),
                    favorites = visible(saved.second)
                ) else it.copy(progress = all)
            }
        }
    }

    /**
     * A play is starting: snapshot the video so Continue Watching can render
     * it later without any network. The shelf itself only updates on the next
     * [refreshProgress] — by then the player has written actual progress.
     */
    fun recordPlayed(video: Video) {
        viewModelScope.launch(persistDispatcher) { continueStore.record(video) }
    }

    /** The Continue Watching cell's "remove": drop the snapshot, now and later. */
    fun removeContinueWatching(video: Video) {
        shelfEdits++
        _state.update { s ->
            s.copy(continueWatching = s.continueWatching.filterNot { it.id == video.id })
        }
        viewModelScope.launch(persistDispatcher) { continueStore.remove(video.id) }
    }

    /** The menu's Watch later action: saved if absent, removed if present. */
    fun toggleWatchLater(video: Video) {
        shelfEdits++
        val updated = io.pickwick.plus.data.WatchLaterStore.toggled(
            _state.value.watchLater, video
        )
        _state.update { it.copy(watchLater = updated) }
        viewModelScope.launch(persistDispatcher) { watchLaterStore.save(updated) }
    }

    /** The menu's Favorite action — same toggle semantics as Watch later. */
    fun toggleFavorite(video: Video) {
        shelfEdits++
        val updated = io.pickwick.plus.data.FavoritesStore.toggled(
            _state.value.favorites, video
        )
        _state.update { it.copy(favorites = updated) }
        viewModelScope.launch(persistDispatcher) { favoritesStore.save(updated) }
    }

    /** Add-only (Discover's Add button): never toggles an existing favorite off. */
    fun addFavorite(video: Video) {
        if (_state.value.favorites.none { it.id == video.id }) toggleFavorite(video)
        _cardNotice.value = CardNotice("Added to Favorites")
    }

    private val artworkRequested = mutableSetOf<String>()

    /** Load only visible picker logos, using the existing metadata and image caches. */
    fun loadCatalogArtwork(cardId: String) {
        val card = _state.value.cards.firstOrNull { it.id == cardId } ?: return
        if (card.type != Card.TYPE_CHANNEL || card.artworkUrl != null || !artworkRequested.add(cardId)) return
        viewModelScope.launch {
            val url = try { repo.channelArtwork(card.channelId) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
            if (url != null && _state.value.cards.any { it.id == cardId }) {
                updateCard(cardId) { it.copy(artworkUrl = url) }
            }
        }
    }

    private val pageJobs = mutableMapOf<String, Job>()
    private val pageCursors = mutableMapOf<String, org.schabi.newpipe.extractor.Page?>()
    private val consumedPages = mutableMapOf<String, MutableSet<String>>()

    /** Existing videos keep their indices while a source continuation is appended. */
    fun loadMore(card: Card) {
        val shelf = _state.value.shelves[card.id] ?: return
        if (card.isList || shelf.loading || shelf.loadingMore || !shelf.hasMore ||
            pageJobs[card.id]?.isActive == true || _state.value.cards.none { it.id == card.id }) return
        put(card.id) { it.copy(loadingMore = true, moreError = null) }
        pageJobs[card.id] = viewModelScope.launch {
            try {
                // A cached shelf may already contain the initial pages. Walk
                // past duplicates/filtered pages, with a bounded request burst.
                for (attempt in 0 until 6) {
                    val cursor = pageCursors[card.id]
                    val page = repo.catalogPage(card, cursor)
                    val eligible = when {
                        card.isPlaylist -> page.videos
                        card.isTopic -> TopicRanking.rank(JunkFilter.topicSearchPass(
                            candidates = visible(page.videos),
                            knownChannelIds = card.channelIds.toSet(),
                            knownChannelNames = shelf.videos.map { it.channelName }.toSet(),
                            watchedIds = _state.value.progress.filterValues { it.isFinished }.keys
                        ), emptyList())
                        else -> ShortsProbe.withoutUnknownShorts(page.videos.filter(JunkFilter::keepSettledVideo))
                    }
                    val next = page.nextPage
                    val signature = next?.let { "${it.url}|${it.id}|${it.ids}|${it.body?.contentHashCode()}" }
                    val canContinue = signature != null && consumedPages.getOrPut(card.id) { mutableSetOf() }.add(signature)
                    pageCursors[card.id] = next
                    val before = _state.value.shelves[card.id]?.videos.orEmpty()
                    val expanded = appendCatalogPage(before, visible(eligible))
                    put(card.id) { it.copy(videos = expanded, hasMore = canContinue) }
                    if (expanded.size > before.size) saveShelfCache(card.id, expanded)
                    if (expanded.size > before.size || !canContinue) break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                put(card.id) { it.copy(moreError = "Couldn't load more. Press Right to retry") }
            } finally {
                if (_state.value.cards.any { it.id == card.id }) {
                    put(card.id) { it.copy(loadingMore = false) }
                }
            }
        }
    }

    private fun resetPaging(cardId: String) {
        pageJobs.remove(cardId)?.cancel()
        pageCursors.remove(cardId)
        consumedPages.remove(cardId)
    }

    /**
     * Every card's Refresh menu item (and the error-state Retry chip): a plain
     * refetch on the interactive lane, always past the shelf cache.
     */
    fun refresh(card: Card) = load(card)

    /**
     * Topic cards' Rediscover: a refetch that also re-runs channel discovery —
     * the seed set is the thing most likely to be wrong, so the card offers a
     * way to rebuild it.
     */
    fun rediscover(card: Card) {
        if (!card.isTopic) return load(card)
        // Do not clear channelIds up front: if rediscovery fails or the device
        // is offline, the card must fall back to its existing channel set
        // rather than permanently losing it.
        load(card, forceDiscovery = true)
    }

    /**
     * RSS paints first (one small request), then the extractor's uploads tab
     * replaces it. Both write into the same shelf, so a slow extractor never
     * blocks the first paint and a failed one leaves the RSS videos standing.
     */
    private fun load(card: Card, background: Boolean = false, forceDiscovery: Boolean = false) {
        resetPaging(card.id)
        if (card.isTopic) return loadTopic(card, background, forceDiscovery)
        if (card.isPlaylist) return loadPlaylist(card, background)
        if (card.isList) return loadList(card)
        loads.remove(card.id)?.cancel()
        put(card.id) { ShelfState(videos = it.videos, loading = true, error = null) }
        loads[card.id] = viewModelScope.launch {
            val quick = runCatching { repo.quickFeed(card.channelId).filter(JunkFilter::keepFeedVideo) }
                .getOrElse { e ->
                    if (e is CancellationException) throw e
                    emptyList()
                }
            if (quick.isNotEmpty()) {
                put(card.id) { existing ->
                    existing.copy(videos = refreshPreview(existing.videos, visible(quick)), loading = true)
                }
            }
            // Deliberately unfiltered: the merge below needs the extractor's
            // record of a video (which carries the duration) to win over the
            // RSS one, and filtering here would remove exactly the records that
            // let a Short be recognised. See JunkFilter.keepSettledVideo.
            val full = runCatching {
                repo.channelUploadPage(card.channelId, background = background)
            }
                .getOrElse { e ->
                    if (e is CancellationException) throw e
                    // Per-card failure: the rest of the board is unaffected, and
                    // this card shows a retry chip (or keeps its RSS videos).
                    put(card.id) { shelf ->
                        shelf.copy(
                            loading = false,
                            error = if (shelf.videos.isEmpty()) {
                                e.message ?: e.javaClass.simpleName
                            } else null
                        )
                    }
                    return@launch
                }
            // Merge first, then filter: only now does every video the uploads
            // tab knows about carry its duration, which is what makes a Short
            // identifiable at all. Whatever is still duration-less goes to the
            // probe, which asks YouTube directly.
            val shelf = visible(
                ShortsProbe.withoutUnknownShorts(
                    merge(quick, full.videos).filter(JunkFilter::keepSettledVideo)
                )
            )
            pageCursors[card.id] = full.nextPage
            val expanded = visible(retainCatalogDepth(
                _state.value.shelves[card.id]?.videos.orEmpty(), shelf, full.nextPage != null
            ))
            put(card.id) { ShelfState(videos = expanded, loading = false, hasMore = full.nextPage != null) }
            saveShelfCache(card.id, expanded)
        }
    }

    /** A complete load is the one thing worth caching — partial paints are not.
     *  On [persistDispatcher] so a save can never land after [removeCard]'s
     *  cache removal and orphan an entry for a card that no longer exists. */
    private fun saveShelfCache(cardId: String, videos: List<Video>) {
        if (videos.isEmpty()) return
        viewModelScope.launch(persistDispatcher) { shelfCache.save(cardId, videos) }
    }

    /**
     * A list card's shelf: a pure store read — no network, no cache, no
     * filters except the blocklist. Add order is the shelf order.
     */
    private fun loadList(card: Card) {
        loads.remove(card.id)?.cancel()
        loads[card.id] = viewModelScope.launch {
            val videos = withContext(Dispatchers.IO) { customListStore.load(card.id) }
            // Empty is a normal state here (a just-created list), not an error
            // — the cell's plain "No videos" text covers it. The whole list is
            // local and loaded at once, so there is never a next page.
            put(card.id) { ShelfState(videos = visible(videos), loading = false, hasMore = false) }
        }
    }

    /**
     * A playlist card's shelf: the playlist's videos in the playlist's own
     * order. Deliberately no JunkFilter and no ranking — the user (or the
     * playlist's author) hand-picked these, and a music playlist's short
     * tracks must not be dropped as Shorts. Blocklist still applies:
     * suppression is user intent too, and it holds everywhere.
     */
    private fun loadPlaylist(card: Card, background: Boolean) {
        loads.remove(card.id)?.cancel()
        put(card.id) { ShelfState(videos = it.videos, loading = true, error = null) }
        loads[card.id] = viewModelScope.launch {
            val videos = runCatching { repo.catalogPage(card, null) }
                .getOrElse { e ->
                    if (e is CancellationException) throw e
                    put(card.id) { shelf ->
                        shelf.copy(
                            loading = false,
                            error = if (shelf.videos.isEmpty()) {
                                e.message ?: e.javaClass.simpleName
                            } else null
                        )
                    }
                    return@launch
                }
            val shown = visible(retainCatalogDepth(
                _state.value.shelves[card.id]?.videos.orEmpty(), videos.videos, videos.nextPage != null
            ))
            pageCursors[card.id] = videos.nextPage
            put(card.id) {
                ShelfState(
                    videos = shown,
                    hasMore = videos.nextPage != null,
                    loading = false,
                    error = if (shown.isEmpty()) "No videos" else null
                )
            }
            saveShelfCache(card.id, shown)
        }
    }

    /**
     * A topic card's shelf. Search-primary (user decision 2026-08-17): every
     * load runs the keyword search (relevance + InnerTube date-sorted) as the
     * main source, with the known channels' RSS merge as enrichment, all
     * ordered by [TopicRanking]. Discovery still seeds the channel set on a
     * new card (or retry); afterwards the set grows from on-topic search hits.
     * A failure at any stage leaves the earlier stages' videos standing —
     * a search pass that breaks must never cost the user their shelf.
     */
    private fun loadTopic(card: Card, background: Boolean, forceDiscovery: Boolean = false) {
        loads.remove(card.id)?.cancel()
        loads[card.id] = viewModelScope.launch {
            val rediscover = card.channelIds.isEmpty() || forceDiscovery
            put(card.id) {
                it.copy(loading = true, error = null, discovering = rediscover)
            }
            // Only overwrite channelIds on a successful rediscovery — a failed
            // rediscovery (offline, extractor error) must never erase the
            // card's known-good channel set. null here means "discovery ran
            // and failed"; fall back to the card's existing channelIds.
            val discovered = if (rediscover) {
                runCatching { repo.discoverTopicChannels(card.query, background = background) }
                    .onFailure { e -> if (e is CancellationException) throw e }
                    .getOrNull()
                    ?.filterNot { it in _blocklist.value.channelIds }
                    ?.also { found ->
                        // Persist immediately: discovery is the expensive part, and a
                        // process death right after it should not throw the result away.
                        updateCard(card.id) { it.copy(channelIds = found) }
                    }
            } else {
                null
            }
            // An empty channel set is no longer fatal: search is the primary
            // source now, so a failed discovery only costs the RSS enrichment.
            // Blocked channels drop out even when persisted before the block.
            val channelIds = (discovered ?: card.channelIds)
                .filterNot { it in _blocklist.value.channelIds }
            put(card.id) { it.copy(discovering = false) }

            // Search primary, RSS enrichment — all three fetches in flight at
            // once (the repository's fetch lanes bound the actual concurrency).
            // The relevance search is what makes the card "top content on the
            // topic"; the InnerTube date-sorted pass keeps this week's uploads
            // in the running; the known channels' feeds fill in depth from
            // sources search underranks. Each arm swallows its own failure:
            // one broken path must never cost the card the other two.
            val terms = TopicRelevance.terms(card.query)
            val (shelf, relevance, freshPair) = coroutineScope {
                val shelfD = async {
                    runCatching {
                        repo.topicFeeds(channelIds, background = background)
                            // Per-video topic check, not just per-channel: see
                            // JunkFilter.keepTopicFeedVideo for the device-
                            // measured failure this prevents.
                            .filter { JunkFilter.keepTopicFeedVideo(it, terms) }
                    }
                        .getOrElse { e ->
                            if (e is CancellationException) throw e
                            emptyList()
                        }
                }
                val relevanceD = async {
                    runCatching { repo.searchVideos(card.query, background = background) }
                        .getOrElse { e ->
                            if (e is CancellationException) throw e
                            emptyList()
                        }
                }
                val freshD = async {
                    runCatching { repo.freshTopicVideos(card.query, background = background) }
                        .getOrElse { e ->
                            if (e is CancellationException) throw e
                            emptyList<Video>() to InnerTubeSearch.Source.EXTRACTOR
                        }
                }
                // First paint from whatever the feeds returned while search is
                // still out — better a ranked partial shelf than a spinner.
                shelfD.await().let { early ->
                    if (early.isNotEmpty()) {
                        put(card.id) { existing ->
                            ShelfState(
                                videos = refreshPreview(existing.videos,
                                    visible(TopicRanking.rank(early, emptyList()))),
                                loading = true
                            )
                        }
                    }
                    Triple(early, relevanceD.await(), freshD.await())
                }
            }
            val (freshCandidates, source) = freshPair
            val searchHits = JunkFilter.topicSearchPass(
                // visible() before the pass: a blocked hit must not count as
                // channel-set evidence for evolveChannels either.
                candidates = visible(relevance + freshCandidates),
                knownChannelIds = channelIds.toSet(),
                knownChannelNames = shelf.map { it.channelName }.toSet(),
                watchedIds = _state.value.progress.filterValues { it.isFinished }.keys
            )
            // The channel set is an evolving cache: on-topic search hits admit
            // their channels so future loads' RSS enrichment covers them too.
            val evolved = TopicRelevance.evolveChannels(channelIds, searchHits, terms)
            if (evolved != channelIds) {
                updateCard(card.id) { it.copy(channelIds = evolved) }
            }
            android.util.Log.d(
                "PickwickPlus",
                "topic '${card.query}' — ${shelf.size} feed videos, " +
                    "${searchHits.size} search hits (${relevance.size} relevance + " +
                    "${freshCandidates.size} $source fresh), " +
                    "${evolved.size - channelIds.size} channels admitted"
            )
            // Ranked by views-with-recency-decay, not date: a topic card
            // shows the topic's top content. Search hits lead the dedupe
            // because their metadata (duration, views) is the richer.
            // Probe after ranking, so the bounded number of probes is spent on
            // the videos that actually reach the top of the shelf. Search hits
            // already carry durations; it is the RSS enrichment that needs it.
            val ranked = visible(
                ShortsProbe.withoutUnknownShorts(TopicRanking.rank(searchHits, shelf))
            )
            val expanded = visible(retainCatalogDepth(
                _state.value.shelves[card.id]?.videos.orEmpty(), ranked, hasMore = true
            ))
            put(card.id) {
                ShelfState(
                    videos = expanded,
                    loading = false,
                    error = if (ranked.isEmpty()) "No videos" else null
                )
            }
            saveShelfCache(card.id, expanded)
        }
    }

    /** Mutates one card in state and rewrites the board. */
    private fun updateCard(cardId: String, transform: (Card) -> Card) {
        val cards = _state.value.cards.map { if (it.id == cardId) transform(it) else it }
        _state.update { it.copy(cards = cards) }
        persist()
    }

    /**
     * Saves the current board on a single-width IO lane, reading [_state] fresh
     * inside the dispatched block. Concurrent callers each queue a save of
     * whatever is current at the time they run, rather than racing a captured
     * snapshot — the last write in program order always wins, not whichever
     * coroutine's IO dispatch happened to land last.
     */
    /**
     * Every card id this ViewModel has seen — loaded at init or written by a
     * persist. A disk card whose id is NOT here was created outside the
     * ViewModel (CarService's "Car" list); [reconciled] preserves it instead
     * of letting the snapshot save silently delete it. Ids are never removed:
     * a card the user removed stays known, so reconcile can tell "VM removed
     * this" apart from "VM never saw this" and won't resurrect it.
     */
    private val knownCardIds =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun persist() {
        viewModelScope.launch(persistDispatcher) {
            val snapshot = _state.value.cards
            knownCardIds.addAll(snapshot.map { it.id })
            val merged = store.update { disk -> reconciled(snapshot, disk, knownCardIds) }
            // Adopt externally created cards into state so they show on the
            // board without waiting for the next cold load. (Their shelf
            // loads on Refresh/next open — `loads` is main-confined.)
            val adopted = merged.filter { m -> snapshot.none { it.id == m.id } }
            if (adopted.isNotEmpty()) {
                knownCardIds.addAll(adopted.map { it.id })
                _state.update { s ->
                    val missing = adopted.filter { a -> s.cards.none { it.id == a.id } }
                    if (missing.isEmpty()) s else s.copy(cards = s.cards + missing)
                }
            }
        }
    }

    private fun put(cardId: String, transform: (ShelfState) -> ShelfState) {
        _state.update { s ->
            s.copy(shelves = s.shelves + (cardId to transform(s.shelves[cardId] ?: ShelfState())))
        }
    }

    // --- add-channel flow (minimal; full open search is a later step) ---

    /**
     * Topic mode types a keyword instead of picking a channel, so the live
     * channel search is pointless there — cancel it and drop its results.
     */
    fun setTopicMode(topic: Boolean) = setAddMode(topic = topic, list = false)

    /** List mode types a name for a hand-curated list — no search either. */
    fun setListMode(list: Boolean) = setAddMode(topic = false, list = list)

    private fun setAddMode(topic: Boolean, list: Boolean) {
        searchJob?.cancel()
        val query = _addCard.value.query
        _addCard.update {
            it.copy(
                topicMode = topic,
                listMode = list,
                results = emptyList(),
                searching = false,
                error = null,
                notice = null
            )
        }
        // Switching back to channel mode with something already typed: rerun
        // the channel search rather than leaving the results list empty.
        if (!topic && !list && query.isNotBlank()) onAddQuery(query)
    }

    fun onAddQuery(query: String) {
        _addCard.update { it.copy(query = query, notice = null) }
        searchJob?.cancel()
        // Topic and list modes take the text as-is — nothing to search for.
        if (_addCard.value.topicMode || _addCard.value.listMode) {
            _addCard.update { it.copy(searching = false, error = null) }
            return
        }
        if (query.isBlank()) {
            _addCard.update { it.copy(searching = false, results = emptyList(), error = null) }
            return
        }
        // Flip the spinner on immediately: the debounce below is a typing
        // pause before the fetch, not a reason to keep showing stale results.
        _addCard.update { it.copy(searching = true, error = null) }
        searchJob = viewModelScope.launch {
            // Typing pause, not a keystroke-per-request: channel search is a
            // full extractor page fetch.
            kotlinx.coroutines.delay(400)
            val results = runCatching { repo.searchChannels(query) }
                .getOrElse { e ->
                    if (e is CancellationException) throw e
                    _addCard.update {
                        it.copy(searching = false, error = e.message ?: e.javaClass.simpleName)
                    }
                    return@launch
                }
            _addCard.update { it.copy(searching = false, results = results) }
        }
    }

    fun resetAddCard() {
        searchJob?.cancel()
        _addCard.value = AddCardState()
    }

    /**
     * [onAdded] fires only once the card actually lands on the board — a
     * channel already present, or a channelId resolution error, both leave
     * the dialog open so the user sees why nothing happened.
     */
    fun addChannelCard(channel: YouTubeRepository.ChannelResult, onAdded: () -> Unit = {}) {
        if (channel.channelId != null &&
            _state.value.cards.any { it.channelId == channel.channelId }
        ) {
            notice("\"${channel.name}\" is already on your board")
            return
        }
        viewModelScope.launch {
            // Handle URLs (e.g. /@veritasium) carry no UC… id from search —
            // resolve it lazily rather than silently dropping the result.
            val resolvedId = channel.channelId ?: runCatching { repo.resolveChannelId(channel) }
                .getOrElse { e ->
                    if (e is CancellationException) throw e
                    val message = e.message ?: e.javaClass.simpleName
                    _addCard.update { it.copy(error = message) }
                    _cardNotice.value = CardNotice("Couldn't add \"${channel.name}\": $message")
                    return@launch
                }
            val existing = _state.value.cards
            if (existing.any { it.channelId == resolvedId }) {
                notice("\"${channel.name}\" is already on your board")
                return@launch
            }
            val card = Card.channel(resolvedId, channel.name, existing.size).copy(artworkUrl = channel.avatarUrl)
            val cards = existing + card
            _state.update { it.copy(cards = cards) }
            persist()
            load(card)
            _cardNotice.value = CardNotice("Added \"${channel.name}\" to your board")
            onAdded()
        }
    }

    /**
     * Search's "make this a card" for a channel known only by the metadata a
     * video or playlist result carries. Goes through [addChannelCard] so the
     * already-on-board check, the lazy handle→UC resolution and the persist path
     * are all the single implementation.
     */
    fun addChannelCardFor(channelId: String?, url: String, name: String) {
        if (channelId == null && url.isBlank()) {
            _cardNotice.value = CardNotice("No channel information on that result")
            return
        }
        addChannelCard(
            YouTubeRepository.ChannelResult(
                channelId = channelId,
                url = url,
                name = name,
                avatarUrl = null,
                subscriberCount = -1
            )
        )
    }

    private fun notice(message: String) {
        _addCard.update { it.copy(notice = message) }
        _cardNotice.value = CardNotice(message)
    }

    /**
     * Creates the topic card immediately and lets discovery run on the card
     * itself: it takes a search plus one RSS fetch per candidate, and watching a
     * dialog spinner for that is worse than watching the card fill in.
     */
    /**
     * Search's "Add playlist card": the playlist itself becomes a card, shelf
     * in playlist order. Dedupe by URL — the one stable identity a playlist has.
     */
    fun addPlaylistCard(playlist: YouTubeRepository.PlaylistResult) {
        val existing = _state.value.cards
        if (existing.any { it.isPlaylist && it.playlistUrl == playlist.url }) {
            notice("\"${playlist.name}\" is already on your board")
            return
        }
        val card = Card.playlist(playlist.url, playlist.name, existing.size)
        _state.update { it.copy(cards = existing + card) }
        persist()
        load(card)
        _cardNotice.value = CardNotice("Added playlist card \"${playlist.name}\"")
    }

    /**
     * Creates a named, empty list card. [withVideo] seeds it in the same step
     * — the "Add to list → New list" path, where making the list and putting
     * the video in it are one gesture.
     */
    fun addListCard(name: String, withVideo: Video? = null, onAdded: () -> Unit = {}) {
        val title = name.trim()
        if (title.isBlank()) return
        val existing = _state.value.cards
        val duplicate = existing.firstOrNull {
            it.isList && it.title.equals(title, ignoreCase = true)
        }
        if (duplicate != null) {
            // "Create + add" typed a name that already exists (maybe scrolled
            // out of view in the picker): the user's intent is the video in
            // that list, not an error — silently dropping the video while the
            // dialog closes was a data-losing dead end.
            if (withVideo != null) {
                addToList(duplicate, withVideo)
            } else {
                notice("\"$title\" is already on your board")
            }
            return
        }
        val card = Card.list(title, existing.size)
        _state.update { it.copy(cards = existing + card) }
        persist()
        if (withVideo != null) addToList(card, withVideo) else load(card)
        _cardNotice.value = CardNotice("Added list \"$title\"")
        onAdded()
    }

    /** "Add to list" from any video menu. Append order = list order. */
    fun addToList(card: Card, video: Video) {
        // Guard against a pick from a stale dialog: the card can be removed
        // while the picker is open, and writing then would resurrect an
        // orphaned list:<id> prefs entry (and a shelf for a card that's gone).
        if (_state.value.cards.none { it.id == card.id }) {
            notice("\"${card.title}\" was removed")
            return
        }
        viewModelScope.launch {
            val videos = withContext(Dispatchers.IO) { customListStore.add(card.id, video) }
            put(card.id) { ShelfState(videos = visible(videos), loading = false) }
            _cardNotice.value = CardNotice("Added to \"${card.title}\"")
        }
    }

    /** A list card cell's "Remove from list". */
    fun removeFromList(card: Card, video: Video) {
        viewModelScope.launch {
            val videos = withContext(Dispatchers.IO) { customListStore.remove(card.id, video.id) }
            put(card.id) { ShelfState(videos = visible(videos), loading = false) }
        }
    }

    fun addTopicCard(query: String, onAdded: () -> Unit = {}) {
        val topic = query.trim()
        if (topic.isBlank()) return
        val existing = _state.value.cards
        if (existing.any { it.isTopic && it.query.equals(topic, ignoreCase = true) }) {
            notice("\"$topic\" is already on your board")
            return
        }
        val card = Card.topic(topic, existing.size)
        val cards = existing + card
        _state.update { it.copy(cards = cards) }
        persist()
        load(card)
        _cardNotice.value = CardNotice("Added topic card \"$topic\"")
        onAdded()
    }

    /**
     * Commits a reorder. Gesture-agnostic on purpose: the drag layer reorders
     * its own in-memory copy while the finger is down and calls this once on
     * drop, so the board is persisted once per gesture rather than once per
     * intermediate swap.
     */
    fun moveCard(fromIndex: Int, toIndex: Int) {
        val cards = reorder(_state.value.cards, fromIndex, toIndex)
        if (cards == _state.value.cards) return
        _state.update { it.copy(cards = cards) }
        persist()
    }

    /** The card menu's Favorite toggle — surfaces the whole catalog in the
     *  car's Favorites tab. Board order and shelf are untouched. */
    fun toggleCardFavorite(card: Card) {
        val cards = _state.value.cards.map {
            if (it.id == card.id) it.copy(favorite = !it.favorite) else it
        }
        _state.update { it.copy(cards = cards) }
        persist()
    }

    /** The card menu's SponsorBlock toggle — plays from this card (phone and
     *  car) stop auto-skipping community segments. Default is enabled. */
    fun toggleCardSponsorBlock(card: Card) {
        val cards = _state.value.cards.map {
            if (it.id == card.id) it.copy(sponsorBlockDisabled = !it.sponsorBlockDisabled)
            else it
        }
        _state.update { it.copy(cards = cards) }
        persist()
    }

    /**
     * The card menu's "Exclude from Continue Watching" toggle. Plays from an
     * excluded card are never snapshotted (phone and car alike), and turning
     * exclusion on also sweeps the card's current shelf videos off the CW
     * shelf now — the point of excluding a music list is that its half-played
     * tracks stop crowding the shelf, including the ones already there.
     */
    fun toggleCardExcludeContinueWatching(card: Card) {
        val excluding = !card.excludeFromContinueWatching
        val cards = _state.value.cards.map {
            if (it.id == card.id) {
                it.copy(excludeFromContinueWatching = excluding)
            } else it
        }
        _state.update { it.copy(cards = cards) }
        persist()
        if (!excluding) return
        val shelfIds = _state.value.shelves[card.id]?.videos
            ?.map { it.id }?.toSet().orEmpty()
        if (shelfIds.isEmpty()) return
        shelfEdits++
        _state.update { s ->
            s.copy(continueWatching = s.continueWatching.filterNot { it.id in shelfIds })
        }
        viewModelScope.launch(persistDispatcher) {
            shelfIds.forEach { continueStore.remove(it) }
        }
    }

    /** The channel-card menu's "Don't hide watched" toggle — the shelf shows
     *  finished videos again. Default is hidden. */
    fun toggleCardShowWatched(card: Card) {
        val cards = _state.value.cards.map {
            if (it.id == card.id) it.copy(showWatched = !it.showWatched) else it
        }
        _state.update { it.copy(cards = cards) }
        persist()
    }

    /** Display title only — a topic card keeps its query, and its shelf. */
    fun renameCard(cardId: String, title: String) {
        val cards = renamed(_state.value.cards, cardId, title)
        if (cards == _state.value.cards) return
        _state.update { it.copy(cards = cards) }
        persist()
    }

    fun removeCard(card: Card) {
        resetPaging(card.id)
        loads.remove(card.id)?.cancel()
        viewModelScope.launch(persistDispatcher) {
            shelfCache.remove(card.id)
            // A list card's videos live in their own store; removing the card
            // is the delete gesture for them too.
            if (card.isList) customListStore.delete(card.id)
        }
        val cards = _state.value.cards.filterNot { it.id == card.id }
            .mapIndexed { index, c -> c.copy(position = index) }
        _state.update { it.copy(cards = cards, shelves = it.shelves - card.id) }
        persist()
    }
}

/** Append-only deduplication preserves focus indices and the order already browsed. */
internal fun appendCatalogPage(existing: List<Video>, incoming: List<Video>): List<Video> =
    (existing + incoming).distinctBy { it.id }

/** A refreshed first page is not evidence that previously paged videos were deleted. */
internal fun retainCatalogDepth(previous: List<Video>, fresh: List<Video>, hasMore: Boolean): List<Video> =
    if (hasMore) appendCatalogPage(fresh, previous) else fresh.distinctBy { it.id }
