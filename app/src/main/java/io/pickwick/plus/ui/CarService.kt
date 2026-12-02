package io.pickwick.plus.ui

import android.app.PendingIntent
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media.utils.MediaConstants
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import android.os.SystemClock
import io.pickwick.plus.data.BlockStore
import io.pickwick.plus.data.BoardStore
import io.pickwick.plus.data.Card
import io.pickwick.plus.data.CarStateStore
import io.pickwick.plus.data.CarShuffleCycle
import io.pickwick.plus.data.ChunkedStreamDataSource
import io.pickwick.plus.data.ContinueWatchingStore
import io.pickwick.plus.data.CustomListStore
import io.pickwick.plus.data.DownloadStore
import io.pickwick.plus.data.FavoritesStore
import io.pickwick.plus.data.JunkFilter
import io.pickwick.plus.data.ShelfCacheStore
import io.pickwick.plus.data.TopicRanking
import io.pickwick.plus.data.Video
import io.pickwick.plus.data.WatchHistoryStore
import io.pickwick.plus.data.WatchLaterStore
import io.pickwick.plus.data.YouTubeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Android Auto's entry point: a [MediaLibraryService] the car (and any other
 * MediaBrowser client) binds to for a browse tree — the board's catalogs,
 * Continue Watching, Watch Later, Downloads — and tap-to-play.
 *
 * Deliberately a *separate* playback stack from [PlayerActivity]/[ListenService].
 * The phone path is activity-owned (the service adopts the activity's player),
 * which cannot serve the car: an item tapped on the head unit with the phone
 * locked has no activity at all, so this service owns its own [ExoPlayer].
 * The two never share a player; if both play at once, audio focus arbitrates
 * exactly as it would between two unrelated media apps.
 *
 * Car playback is audio-only by policy (the user's call: no video bytes in the
 * car, ever) — the resolver below picks the bare audio stream and the video
 * track type is disabled outright.
 *
 * Media ids are two flat namespaces — "card:<boardCardId>" for browsable
 * folders and "video:<youtubeId>" for playables — so every id round-trips
 * through the car without any nesting to parse back.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class CarService : MediaLibraryService() {

    private var session: MediaLibrarySession? = null
    private lateinit var player: ExoPlayer

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val repo = YouTubeRepository()

    private lateinit var boardStore: BoardStore
    private lateinit var shelfCache: ShelfCacheStore
    private lateinit var blockStore: BlockStore
    private lateinit var history: WatchHistoryStore
    private lateinit var continueStore: ContinueWatchingStore
    private lateinit var watchLaterStore: WatchLaterStore
    private lateinit var favoritesStore: FavoritesStore
    private lateinit var customListStore: CustomListStore
    private lateinit var downloadStore: DownloadStore
    private lateinit var carState: CarStateStore
    private var activeQueue: CarStateStore.SavedQueue? = null
    private var applyingOrder = false
    private var reconcilingQueue = false

    /**
     * Every [Video] snapshot this session has served, by id — the metadata a
     * later play request needs (title/artist/artwork for the Now Playing
     * screen) without re-fetching anything.
     */
    private val videosById = ConcurrentHashMap<String, Video>()

    /**
     * The last list served under each browsable id, in served order. A tap on
     * one item queues the *rest of its folder* after it — in a car "play this,
     * then silence" is worse than useless, and this is where the queue order
     * comes from.
     */
    private val folders = ConcurrentHashMap<String, List<Video>>()

    /** Voice/browse search results by query, for onGetSearchResult. */
    private val searchResults = ConcurrentHashMap<String, List<Video>>()

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        session

    override fun onCreate() {
        super.onCreate()
        // The car's profile, resolved ONCE for the service's whole life so
        // every store below agrees on whose data this drive is. Null = follow
        // the phone's active profile (the default); a fixed choice from the
        // Profiles screen decouples the car from phone-side switching
        // entirely (e.g. a "Car" profile of music playlists). A change to the
        // setting lands when Auto next rebinds the service.
        val carProfile = io.pickwick.plus.data.ProfileStore(this).carProfileId
        boardStore = BoardStore(this, carProfile)
        shelfCache = ShelfCacheStore(this, carProfile)
        blockStore = BlockStore(this, carProfile)
        history = WatchHistoryStore(this, carProfile)
        continueStore = ContinueWatchingStore(this, carProfile)
        watchLaterStore = WatchLaterStore(this, carProfile)
        favoritesStore = FavoritesStore(this, carProfile)
        customListStore = CustomListStore(this, carProfile)
        downloadStore = DownloadStore(this)
        carState = CarStateStore(this)

        // Resolve → chunk → fetch: playable items carry a pickwick:// URI, and
        // the resolver swaps in the real (short-lived) googlevideo audio URL
        // only when the load actually opens — so a whole folder can be queued
        // instantly without resolving every stream up front, and an item that
        // starts hours into a drive still resolves fresh instead of replaying
        // an expired URL. The chunked wrapper then applies to the resolved URL,
        // same as phone playback.
        val dataSourceFactory = ResolvingDataSource.Factory(
            ChunkedStreamDataSource.Factory(DefaultDataSource.Factory(this)),
            StreamResolver()
        )
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(
                androidx.media3.exoplayer.source.DefaultMediaSourceFactory(dataSourceFactory)
            )
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        // Belt and braces with the audio-only resolver: even a muxed fallback
        // stream (no separate audio track available) must not spend battery
        // decoding frames nothing displays.
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .build()

        // Settings survive the service (car sessions are per-drive; shuffle
        // chosen yesterday is still wanted today). Set BEFORE the persistence
        // listener attaches, so the restore itself doesn't echo into prefs.
        player.shuffleModeEnabled = carState.shuffle
        player.repeatMode = carState.repeatMode
            .coerceIn(Player.REPEAT_MODE_OFF, Player.REPEAT_MODE_ALL)
        player.setPlaybackSpeed(sanitizedSpeed(carState.speed))

        player.addListener(object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (!applyingOrder) updateShuffleOrder()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (!reconcilingQueue) {
                    updateShuffleOrder()
                    saveCarSession(sync = true)
                }
                // Smooth music-list transitions: an automatic advance inside
                // the Car list starts the new track silent and fades it in
                // (the fade governor below); any other transition — a tap, a
                // seek-to-next, non-music content — starts at full volume.
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO &&
                    isMusicQueue(mediaItem)
                ) {
                    autoTransitionAt = SystemClock.elapsedRealtime()
                    player.volume = 0f
                } else {
                    autoTransitionAt = 0L
                    player.volume = 1f
                }
                // The Car-list button's state is per-track — re-evaluate (and
                // pick up any phone-side list edits) on every transition.
                refreshCarListState()
                loadSponsorSegments(mediaItem)
                val id = videoIdOf(mediaItem?.mediaId) ?: return
                // Same contract as the phone player: a play starting means
                // Continue Watching gets a snapshot. Rich (record) when the
                // browse tree served this video; thin (recordIfAbsent, so a
                // richer phone snapshot is never overwritten) otherwise.
                val known = videosById[id]
                val thin = Video.minimal(
                    id, mediaItem?.mediaMetadata?.title?.toString().orEmpty()
                )
                // A card can opt its plays out of Continue Watching — same
                // parent-id lookup the SponsorBlock opt-out uses.
                val cardId = parentIdOf(mediaItem?.mediaId)
                    ?.takeIf { it.startsWith(CARD_PREFIX) }
                    ?.removePrefix(CARD_PREFIX)
                scope.launch(Dispatchers.IO) {
                    val excluded = cardId != null && boardStore.load()
                        .firstOrNull { it.id == cardId }
                        ?.excludeFromContinueWatching == true
                    if (!excluded) {
                        if (known != null) continueStore.record(known)
                        else continueStore.recordIfAbsent(thin)
                    }
                    // Last-played track, durably: playback resumption and the
                    // Recent tile restore the queue at exactly this item.
                }
            }

            // Settings persist via the player callbacks, not the custom
            // commands: voice ("shuffle on"), Bluetooth controllers, and any
            // other session route land here too, so every change sticks.
            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                carState.shuffle = shuffleModeEnabled
                activeQueue = activeQueue?.let { queue ->
                    queue.copy(cycle = CarShuffleCycle.fresh(queue.videos.map { it.id },
                        videoIdOf(player.currentMediaItem?.mediaId)))
                }
                updateShuffleOrder()
                saveCarSession(sync = true)
                session?.setCustomLayout(controlLayout())
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                carState.repeatMode = repeatMode
                updateShuffleOrder()
                saveCarSession(sync = true)
                session?.setCustomLayout(controlLayout())
            }

            override fun onPlaybackParametersChanged(
                playbackParameters: androidx.media3.common.PlaybackParameters
            ) {
                scope.launch(Dispatchers.IO) { carState.speed = playbackParameters.speed }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                pollJob?.cancel()
                pollJob = null
                fadeJob?.cancel()
                fadeJob = null
                if (isPlaying) {
                    reconcileCarQueue()
                    // The fade governor: its own (finer) tick because volume
                    // stepping at the 500ms poll rate is audibly staircased.
                    // A no-op outside the music list, and self-correcting on
                    // seeks (volume is recomputed from position, not ramped
                    // blindly). Pausing mid-fade keeps the faded volume — the
                    // restart re-evaluates within one tick.
                    fadeJob = scope.launch {
                        while (isActive) {
                            delay(FADE_TICK_MS)
                            applyFadeVolume()
                        }
                    }
                    pollJob = scope.launch {
                        // Position flows into the same watch history the phone
                        // reads, so a drive advances Continue Watching
                        // everywhere; apply() on ticks, the synchronous save
                        // happens at the stop points below. Sponsor skip is
                        // the phone player's behavior verbatim.
                        var ticks = 0
                        while (isActive) {
                            delay(500)
                            if (++ticks % 10 == 0) {
                                reconcileCarQueue()
                                saveProgress(sync = false)
                                saveCarSession()
                            }
                            if (sponsorSegments.isEmpty()) continue
                            io.pickwick.plus.data.SponsorBlock
                                .segmentToSkip(player.currentPosition, sponsorSegments)
                                ?.let {
                                    player.seekTo(it.endMs)
                                    android.util.Log.i(
                                        TAG,
                                        "car sponsorblock: skipped ${it.startMs}..${it.endMs}"
                                    )
                                }
                        }
                    }
                } else {
                    // The pause moment gets the durable save: "parked the car"
                    // is exactly when the phone must know where to resume.
                    saveProgress(sync = true)
                    saveCarSession(sync = true)
                }
            }
        })

        // The progress ticker and SponsorBlock poll run ONLY while playing —
        // Auto (and the system's media-app scanners) keep this service bound
        // for hours with nothing playing, and an idle 500ms wakeup for that
        // whole lifetime is pure battery waste. Started/stopped from
        // onIsPlayingChanged below.

        val sessionActivity = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(
                this, 0, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        refreshCarListState()
        session = MediaLibrarySession.Builder(this, player, LibraryCallback())
            // Process-unique vs ListenService's "listen" — same ID ("" default
            // on both) is an IllegalStateException that killed phone playback
            // whenever the system bound this service mid-listen.
            .setId("car")
            .apply { sessionActivity?.let { setSessionActivity(it) } }
            .build()
    }

    override fun onDestroy() {
        saveCarSession(sync = true)
        // Last durable position write, inline: scope.cancel() below would
        // drop a launched save, and this is the loss-bounding stop point the
        // ticker's apply() writes rely on.
        videoIdOf(player.currentMediaItem?.mediaId)?.let { id ->
            val dur = player.duration
            if (dur > 0) history.save(watchUrlFor(id), player.currentPosition, dur)
        }
        scope.cancel()
        session?.release()
        session = null
        player.release()
        super.onDestroy()
    }

    /** Segments for the *current* track only; empty between fetches. */
    @Volatile
    private var sponsorSegments: List<io.pickwick.plus.data.SponsorBlock.Segment> = emptyList()

    /**
     * Off the playback critical path, like the phone player: a slow or down
     * SponsorBlock server costs nothing but unskipped sponsors. The id
     * re-check guards a fetch landing after the track already changed.
     * A track queued from a card whose SponsorBlock toggle is off (a music
     * list, typically) fetches nothing — the card is read fresh from the
     * board per transition, so a phone-side toggle applies mid-drive.
     */
    private fun loadSponsorSegments(mediaItem: MediaItem?) {
        sponsorSegments = emptyList()
        val videoId = videoIdOf(mediaItem?.mediaId) ?: return
        val cardId = parentIdOf(mediaItem?.mediaId)
            ?.takeIf { it.startsWith(CARD_PREFIX) }?.removePrefix(CARD_PREFIX)
        scope.launch(Dispatchers.IO) {
            if (cardId != null && boardStore.load()
                    .firstOrNull { it.id == cardId }?.sponsorBlockDisabled == true
            ) {
                android.util.Log.i(TAG, "car sponsorblock: disabled for card $cardId")
                return@launch
            }
            val segments = io.pickwick.plus.data.SponsorBlock.segmentsFor(videoId)
            withContext(Dispatchers.Main) {
                if (videoIdOf(player.currentMediaItem?.mediaId) == videoId) {
                    sponsorSegments = segments
                    android.util.Log.i(
                        TAG, "car sponsorblock: ${segments.size} segment(s) for $videoId"
                    )
                }
            }
        }
    }

    /** The playback-time poll (progress + sponsor skip); non-null iff playing. */
    private var pollJob: kotlinx.coroutines.Job? = null

    /** The volume fade governor for music-list transitions; non-null iff playing. */
    private var fadeJob: kotlinx.coroutines.Job? = null

    /**
     * elapsedRealtime of the last *automatic* transition inside the music
     * list — the moment a fade-in starts from. 0 = no fade-in in progress.
     */
    private var autoTransitionAt = 0L

    /**
     * Smooth transitions apply to the designated Car list only — it is the
     * music playlist; everywhere else (catalog videos, downloads, Watch
     * Later) a tapering tail would swallow spoken endings.
     */
    private fun isMusicQueue(item: MediaItem?): Boolean =
        parentIdOf(item?.mediaId) ==
            CARD_PREFIX + (carListCardId ?: CAR_LIST_CARD_ID)

    /**
     * One tick of the fade: volume is a pure function of where we are — the
     * last [FADE_OUT_MS] of a track ramp down (only when another track will
     * follow), the first [FADE_IN_MS] after an automatic advance ramp up.
     * A single player can't overlap two tracks (true crossfade needs a second
     * player — media3-upgrade territory), but the taper-out/taper-in turns
     * the hard cut plus resolve gap into a smooth handoff.
     */
    private fun applyFadeVolume() {
        if (!isMusicQueue(player.currentMediaItem)) {
            if (player.volume != 1f) player.volume = 1f
            return
        }
        var volume = 1f
        val duration = player.duration
        if (duration > 0 &&
            (player.hasNextMediaItem() || player.repeatMode != Player.REPEAT_MODE_OFF)
        ) {
            val remaining = duration - player.currentPosition
            if (remaining < FADE_OUT_MS) {
                volume = (remaining.toFloat() / FADE_OUT_MS).coerceIn(0f, 1f)
            }
        }
        if (autoTransitionAt > 0L) {
            val since = SystemClock.elapsedRealtime() - autoTransitionAt
            if (since < FADE_IN_MS) {
                volume = minOf(volume, (since.toFloat() / FADE_IN_MS).coerceIn(0f, 1f))
            } else {
                autoTransitionAt = 0L
            }
        }
        if (player.volume != volume) player.volume = volume
    }

    /** Reads position on the main thread, writes on IO — split on purpose. */
    private fun saveProgress(sync: Boolean) {
        val id = videoIdOf(player.currentMediaItem?.mediaId) ?: return
        val pos = player.currentPosition
        val dur = player.duration
        if (dur <= 0) return
        scope.launch(Dispatchers.IO) { history.save(watchUrlFor(id), pos, dur, sync) }
    }

    // ------------------------------------------------------------------
    // Browse tree
    // ------------------------------------------------------------------

    /**
     * Every async session callback funnels through here so its future ALWAYS
     * completes: an exception mid-resolve becomes setException (the controller
     * sees an error instead of hanging forever), and a scope teardown —
     * including a launch on an already-cancelled scope, where the block never
     * runs at all — cancels the future via invokeOnCompletion. Without this,
     * one throw in a resolver left the car's play request pending and the
     * uncaught exception could take the whole process down.
     */
    private fun <T> callbackFuture(block: suspend () -> T): ListenableFuture<T> {
        val future = SettableFuture.create<T>()
        val job = scope.launch {
            try {
                future.set(block())
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(TAG, "session callback failed", e)
                future.setException(e)
            }
        }
        job.invokeOnCompletion { if (!future.isDone) future.cancel(false) }
        return future
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {

        /**
         * Shuffle and repeat ride on custom session commands: Auto only shows
         * such controls on the Now Playing screen when the app puts them in
         * the custom layout — the player's built-in shuffle/repeat state has
         * no car UI of its own. Toggling re-sends the layout so the icon
         * reflects the new state.
         */
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult =
            MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(
                    MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                        .buildUpon()
                        .add(SessionCommand(CMD_TOGGLE_SHUFFLE, Bundle.EMPTY))
                        .add(SessionCommand(CMD_CYCLE_REPEAT, Bundle.EMPTY))
                        .add(SessionCommand(CMD_TOGGLE_CAR_LIST, Bundle.EMPTY))
                        .add(SessionCommand(CMD_CYCLE_SPEED, Bundle.EMPTY))
                        .build()
                )
                .setCustomLayout(controlLayout())
                .build()

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                CMD_TOGGLE_SHUFFLE ->
                    player.shuffleModeEnabled = !player.shuffleModeEnabled

                CMD_CYCLE_REPEAT -> player.repeatMode = when (player.repeatMode) {
                    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                    else -> Player.REPEAT_MODE_OFF
                }

                CMD_TOGGLE_CAR_LIST -> toggleCurrentInCarList()

                CMD_CYCLE_SPEED -> {
                    val current = player.playbackParameters.speed
                    val next = SPEEDS[(SPEEDS.indexOfFirst {
                        kotlin.math.abs(it - current) < 0.01f
                    } + 1).mod(SPEEDS.size)]
                    player.setPlaybackSpeed(next)
                }

                else -> return Futures.immediateFuture(
                    SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED)
                )
            }
            session.setCustomLayout(controlLayout())
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        /**
         * Cold resume (media button / resumption tile after the process died):
         * restore the exact queue the car last played — same folder, same
         * track, saved position. Only when nothing was ever saved (or every
         * saved video is now blocked) does the Resume shelf stand in.
         */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = callbackFuture {
            val saved = withContext(Dispatchers.IO) { carState.loadQueue() }
            val restored = saved?.let { reconcileSavedQueue(it) }
            val savedShown = restored?.videos.orEmpty()
            if (savedShown.isNotEmpty()) {
                activeQueue = restored
                val parent = restored!!.parentId ?: ROOT_RECENT
                register(parent, savedShown)
                val start = savedShown.indexOfFirst { it.id == restored.currentVideoId }
                    .coerceAtLeast(0)
                return@callbackFuture MediaSession.MediaItemsWithStartPosition(
                    savedShown.map { playableItem(it, parentId = parent) },
                    start,
                    restored.positionMs ?: resumePositionFor(savedShown[start].id, C.TIME_UNSET)
                )
            }
            val shelf = withContext(Dispatchers.IO) {
                ContinueWatchingStore.shelf(continueStore.all(), history.all())
            }.let(::visible)
            if (shelf.isEmpty()) throw UnsupportedOperationException("Nothing to resume")
            register(ROOT_RECENT, shelf)
            persistQueue(ROOT_RECENT, shelf, shelf.first().id)
            MediaSession.MediaItemsWithStartPosition(
                shelf.map { playableItem(it, parentId = ROOT_RECENT) },
                0,
                resumePositionFor(shelf.first().id, C.TIME_UNSET)
            )
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            // "Recent" root: the system's playback-resumption tile (and Auto's
            // resume affordance) asks for the last-played item, not a browse
            // tree — serve a dedicated root whose one child is the front of
            // the Resume shelf.
            if (params?.isRecent == true) {
                return Futures.immediateFuture(
                    LibraryResult.ofItem(
                        browsable(ROOT_RECENT, "Recent"),
                        LibraryParams.Builder().setRecent(true).build()
                    )
                )
            }
            // androidx.media's own constants — the artifact is already a
            // dependency, so hand-rolled key literals were just typo risk.
            val extras = Bundle().apply {
                putInt(
                    MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
                    MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
                )
                putInt(
                    MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                    MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
                )
                putBoolean(
                    MediaConstants.BROWSER_SERVICE_EXTRAS_KEY_SEARCH_SUPPORTED, true
                )
            }
            return Futures.immediateFuture(
                LibraryResult.ofItem(
                    browsable(ROOT_ID, "Pickwick+"),
                    LibraryParams.Builder().setExtras(extras).build()
                )
            )
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = callbackFuture {
            val items = runCatching { childrenOf(parentId) }
                .getOrElse { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    android.util.Log.w(TAG, "browse $parentId failed", e)
                    return@callbackFuture LibraryResult.ofError(LibraryResult.RESULT_ERROR_UNKNOWN)
                }
            val pageItems =
                if (pageSize > 0) items.drop(page.coerceAtLeast(0) * pageSize).take(pageSize)
                else items
            LibraryResult.ofItemList(ImmutableList.copyOf(pageItems), params)
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val id = videoIdOf(mediaId)
            val known = id?.let { videosById[it] }
            return Futures.immediateFuture(
                if (known != null) LibraryResult.ofItem(playableItem(known), null)
                else LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
            )
        }

        // --------------------------------------------------------------
        // Play requests
        // --------------------------------------------------------------

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> = callbackFuture {
            mediaItems.map { requested -> resolveRequested(requested) }.toMutableList()
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = callbackFuture {
            queueFor(mediaItems, startIndex, startPositionMs)
        }

        // --------------------------------------------------------------
        // Search (the head unit's magnifier + "play X on Pickwick+")
        // --------------------------------------------------------------

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<Void>> {
            // Logged because reaching here at all is the question: the dev
            // head unit routes its search box through Assistant, which never
            // delivers a browse-search — a real car does.
            android.util.Log.i(TAG, "car onSearch: '$query'")
            return callbackFuture {
                val videos = searchFor(query)
                android.util.Log.i(TAG, "car onSearch: '$query' -> ${videos.size} result(s)")
                session.notifySearchResultChanged(browser, query, videos.size, params)
                LibraryResult.ofVoid(params)
            }
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val videos = searchResults[query].orEmpty()
            val pageItems =
                if (pageSize > 0) videos.drop(page.coerceAtLeast(0) * pageSize).take(pageSize)
                else videos
            return Futures.immediateFuture(
                LibraryResult.ofItemList(
                    ImmutableList.copyOf(
                        pageItems.map { playableItem(it, parentId = SEARCH_PREFIX + query) }
                    ),
                    params
                )
            )
        }
    }

    /**
     * The Now Playing custom controls, rebuilt on every state change. Icons
     * carry the state (active = a dot under the glyph) because Auto renders
     * them monochrome — tint can't signal on/off.
     */
    private fun controlLayout(): List<CommandButton> = listOf(
        CommandButton.Builder()
            .setDisplayName(if (player.shuffleModeEnabled) "Shuffle off" else "Shuffle")
            .setIconResId(
                if (player.shuffleModeEnabled) io.pickwick.plus.R.drawable.ic_shuffle_on
                else io.pickwick.plus.R.drawable.ic_shuffle
            )
            .setSessionCommand(SessionCommand(CMD_TOGGLE_SHUFFLE, Bundle.EMPTY))
            .build(),
        CommandButton.Builder()
            .setDisplayName(
                when (player.repeatMode) {
                    Player.REPEAT_MODE_ALL -> "Repeat one"
                    Player.REPEAT_MODE_ONE -> "Repeat off"
                    else -> "Repeat all"
                }
            )
            .setIconResId(
                when (player.repeatMode) {
                    Player.REPEAT_MODE_ALL -> io.pickwick.plus.R.drawable.ic_repeat_all
                    Player.REPEAT_MODE_ONE -> io.pickwick.plus.R.drawable.ic_repeat_one
                    else -> io.pickwick.plus.R.drawable.ic_repeat
                }
            )
            .setSessionCommand(SessionCommand(CMD_CYCLE_REPEAT, Bundle.EMPTY))
            .build(),
        run {
            val currentId = videoIdOf(player.currentMediaItem?.mediaId)
            val inCar = currentId != null && currentId in carListIds
            CommandButton.Builder()
                .setDisplayName(if (inCar) "Remove from Car list" else "Add to Car list")
                .setIconResId(
                    if (inCar) io.pickwick.plus.R.drawable.ic_remove_from_list
                    else io.pickwick.plus.R.drawable.ic_add_to_list
                )
                .setSessionCommand(SessionCommand(CMD_TOGGLE_CAR_LIST, Bundle.EMPTY))
                .build()
        },
        CommandButton.Builder()
            .setDisplayName("Speed ${formatSpeed(player.playbackParameters.speed)}")
            .setIconResId(io.pickwick.plus.R.drawable.ic_speed)
            .setSessionCommand(SessionCommand(CMD_CYCLE_SPEED, Bundle.EMPTY))
            .build()
    )

    /**
     * What the Car list currently holds, mirrored into memory so the Now
     * Playing button can render its add/remove state synchronously on the
     * main thread. Refreshed at startup, on every track transition (which
     * also picks up phone-side edits mid-drive), and after each toggle.
     */
    @Volatile
    private var carListIds: Set<String> = emptySet()

    @Volatile
    private var carListCardId: String? = null

    private fun refreshCarListState() {
        scope.launch(Dispatchers.IO) {
            // Piggybacked: the blocklist cache rides the same refresh points.
            cachedBlocklist = blockStore.load()
            val card = findCarCard(boardStore.load())
            carListCardId = card?.id
            carListIds = card?.let { c ->
                customListStore.load(c.id).mapTo(mutableSetOf()) { it.id }
            }.orEmpty()
            withContext(Dispatchers.Main) { session?.setCustomLayout(controlLayout()) }
        }
    }

    /**
     * The Now Playing toggle: add the playing track to the designated "Car"
     * list card (created on first use), or remove it when it's already there
     * — the one-tap "keep/unkeep what I'm hearing" gesture (custom browse
     * actions on search rows need a media3 upgrade; see TODO). Card creation
     * is atomic via BoardStore.update, and the ViewModel's persist reconciles
     * list cards it has never seen — so the card survives phone-side saves.
     */
    private fun toggleCurrentInCarList() {
        val item = player.currentMediaItem ?: return
        val id = videoIdOf(item.mediaId) ?: return
        val video = videosById[id] ?: Video.minimal(
            id,
            item.mediaMetadata.title?.toString().orEmpty(),
            item.mediaMetadata.artist?.toString().orEmpty()
        )
        scope.launch(Dispatchers.IO) {
            // Decided from FRESH store state inside the write coroutine, not
            // the carListIds snapshot: right after connect the async mirror
            // can still be empty, and a snapshot decision then double-added
            // (or silently no-op-removed) the track.
            val existingCard = findCarCard(boardStore.load())
            val inList = existingCard != null &&
                customListStore.load(existingCard.id).any { it.id == id }
            if (inList) {
                customListStore.remove(existingCard!!.id, id)
                android.util.Log.i(TAG, "removed ${video.title} from $CAR_LIST_NAME list")
            } else {
                // Atomic find-or-create through BoardStore.update — the plain
                // load()+save() here used to race the phone's snapshot saves,
                // which could delete the fresh Car card (and its videos with
                // it, orphaned). The ViewModel side reconciles unknown list
                // cards for the same reason. The FIXED id is what survives a
                // rename: identity by title alone silently split the list in
                // two the moment the user renamed the card.
                val car = boardStore.update { cards ->
                    if (findCarCard(cards) != null) cards
                    else cards + Card.list(CAR_LIST_NAME, cards.size)
                        .copy(id = CAR_LIST_CARD_ID)
                }.let { findCarCard(it)!! }
                customListStore.add(car.id, video)
                android.util.Log.i(TAG, "added ${video.title} to ${car.title} list")
            }
            // After the write, from the same coroutine — a parallel refresh
            // could otherwise read the stores before the write lands. This
            // re-reads state and re-sends the layout, flipping the icon.
            refreshCarListState()
        }
    }

    /** One requested item → a playable one (id lookup, then voice query). */
    private suspend fun resolveRequested(requested: MediaItem): MediaItem {
        videoIdOf(requested.mediaId)?.let { return playableFor(it, requested) }
        val query = requested.requestMetadata.searchQuery
        if (!query.isNullOrBlank()) {
            android.util.Log.i(TAG, "car play-from-search: '$query'")
            searchFor(query).firstOrNull()?.let { return playableItem(it) }
        }
        return requested
    }

    /**
     * The queue for a play request. A single tapped browse item expands to its
     * whole folder (started at the tapped index) so playback continues down
     * the shelf; anything else passes through item-by-item. The start position
     * honors watch history — resuming mid-video is Continue Watching's entire
     * point — unless the controller asked for a position itself.
     */
    private suspend fun queueFor(
        requested: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long
    ): MediaSession.MediaItemsWithStartPosition {
        val single = requested.singleOrNull()
        val singleId = videoIdOf(single?.mediaId)
        if (singleId != null) {
            // The tapped item's own folder, carried in its media id — never a
            // guess: the same video can sit in several browsed lists, and a
            // scan across all of them queues whichever hash order yields.
            val parent = parentIdOf(single?.mediaId)
            val folder = parent?.let { folders[it] }?.takeIf { list ->
                list.any { it.id == singleId }
            }
            val queue = folder ?: listOfNotNull(videosById[singleId])
            if (queue.isNotEmpty()) {
                persistQueue(parent, queue, singleId)
                return MediaSession.MediaItemsWithStartPosition(
                    queue.map { playableItem(it, parentId = parent) },
                    queue.indexOfFirst { it.id == singleId }.coerceAtLeast(0),
                    if (startPositionMs == C.TIME_UNSET) activeQueue?.positionMs
                        ?: resumePositionFor(singleId, startPositionMs) else startPositionMs
                )
            }
            return MediaSession.MediaItemsWithStartPosition(
                listOf(playableFor(singleId, single!!)),
                0,
                resumePositionFor(singleId, startPositionMs)
            )
        }
        val items = requested.map { resolveRequested(it) }
        val videos = items.mapNotNull { item ->
            videoIdOf(item.mediaId)?.let { id -> videosById[id] ?: Video.minimal(id,
                item.mediaMetadata.title?.toString().orEmpty()) }
        }
        if (videos.size == items.size && videos.isNotEmpty()) {
            persistQueue(parentIdOf(items.first().mediaId), videos,
                videos.getOrNull(startIndex.coerceAtLeast(0))?.id)
        } else activeQueue = null
        return MediaSession.MediaItemsWithStartPosition(items, startIndex, startPositionMs)
    }

    /** Stage a request; the player's transition commits its actual order and cursor together. */
    private fun persistQueue(parentId: String?, videos: List<Video>, currentId: String?) {
        val saved = activeQueue ?: carState.loadQueue()
        activeQueue = if (saved != null && saved.parentId == parentId && saved.cycle.order.isNotEmpty()) {
            saved.copy(videos = videos, currentVideoId = currentId,
                cycle = saved.cycle.reconcile(videos.map { it.id }, currentId),
                positionMs = if (currentId == saved.currentVideoId) saved.positionMs else null)
        } else CarStateStore.SavedQueue(parentId, videos, currentId, null,
            CarShuffleCycle.fresh(videos.map { it.id }, currentId))
    }

    private fun updateShuffleOrder() {
        if (applyingOrder || reconcilingQueue) return
        var queue = activeQueue ?: return
        val ids = (0 until player.mediaItemCount).map { videoIdOf(player.getMediaItemAt(it).mediaId) }
        if (ids != queue.videos.map { it.id }) return
        val current = videoIdOf(player.currentMediaItem?.mediaId) ?: return
        var cycle = queue.cycle
        if (cycle.order.toSet() != ids.toSet() || cycle.order.size != ids.size) {
            cycle = CarShuffleCycle.fresh(ids.filterNotNull(), current)
        }
        if (cycle.next.isNotEmpty() && (cycle.next.toSet() != ids.toSet() || cycle.next.size != ids.size)) {
            cycle = cycle.copy(next = emptyList())
        }
        if (player.shuffleModeEnabled) {
            cycle = cycle.advance(current, player.repeatMode == Player.REPEAT_MODE_ALL)
        }
        queue = queue.copy(cycle = cycle)
        activeQueue = queue
        val order = cycle.playbackOrder(current).map { ids.indexOf(it) }.toIntArray()
        val timeline = player.currentTimeline
        val existing = mutableListOf<Int>()
        var index = timeline.getFirstWindowIndex(true)
        while (index != C.INDEX_UNSET && existing.size < ids.size) {
            existing.add(index)
            index = timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, true)
        }
        if (existing == order.toList()) return
        applyingOrder = true
        try {
            player.setShuffleOrder(DefaultShuffleOrder(order, kotlin.random.Random.nextLong()))
        } finally { applyingOrder = false }
    }

    private fun saveCarSession(sync: Boolean = false) {
        if (reconcilingQueue) return
        val queue = activeQueue ?: return
        val current = videoIdOf(player.currentMediaItem?.mediaId) ?: return
        if (queue.videos.none { it.id == current }) return
        val snapshot = queue.copy(currentVideoId = current, positionMs = player.currentPosition.coerceAtLeast(0))
        activeQueue = snapshot
        carState.saveSession(snapshot, player.shuffleModeEnabled, player.repeatMode, sync)
    }

    /** Local custom lists are authoritative, including edits made between drives. */
    private fun reconcileSavedQueue(saved: CarStateStore.SavedQueue): CarStateStore.SavedQueue {
        val cardId = saved.parentId?.takeIf { it.startsWith(CARD_PREFIX) }?.removePrefix(CARD_PREFIX)
        val card = cardId?.let { id -> boardStore.load().firstOrNull { it.id == id } }
        val videos = visible(if (card?.type == Card.TYPE_LIST) customListStore.load(card.id) else saved.videos)
        val ids = videos.map { it.id }
        var cycle = saved.cycle
        if (cycle.order.isEmpty()) cycle = CarShuffleCycle.fresh(saved.videos.map { it.id }, saved.currentVideoId)
        val oldCurrent = saved.currentVideoId
        val current = oldCurrent?.takeIf { it in ids } ?: (
            if (player.shuffleModeEnabled) cycle.order.drop((cycle.order.indexOf(oldCurrent) + 1).coerceAtLeast(0))
                .firstOrNull { it in ids } else saved.videos.drop((saved.videos.indexOfFirst { it.id == oldCurrent } + 1).coerceAtLeast(0))
                .firstOrNull { it.id in ids }?.id
            ) ?: ids.firstOrNull()
        cycle = cycle.reconcile(ids, current)
        return saved.copy(videos = videos, cycle = cycle, currentVideoId = current,
            positionMs = if (current == oldCurrent) saved.positionMs else 0)
    }

    private fun reconcileCarQueue() {
        if (reconcilingQueue) return
        val saved = activeQueue ?: return
        val current = videoIdOf(player.currentMediaItem?.mediaId)
        val updated = reconcileSavedQueue(saved.copy(currentVideoId = current, positionMs = player.currentPosition))
        if (updated.videos.map { it.id } == saved.videos.map { it.id }) return
        reconcilingQueue = true
        try {
            activeQueue = updated
            updated.parentId?.let { register(it, updated.videos) }
            player.setMediaItems(updated.videos.map { playableItem(it, parentId = updated.parentId) },
                updated.videos.indexOfFirst { it.id == updated.currentVideoId }.coerceAtLeast(0),
                updated.positionMs ?: 0)
        } finally { reconcilingQueue = false }
        updateShuffleOrder()
        if (updated.videos.isEmpty()) carState.saveQueue(updated.parentId, emptyList())
        else saveCarSession(sync = true)
    }

    private suspend fun resumePositionFor(videoId: String, requestedMs: Long): Long {
        if (requestedMs != C.TIME_UNSET) return requestedMs
        return withContext(Dispatchers.IO) {
            history.progress(watchUrlFor(videoId))
                ?.takeIf { !it.isFinished }
                ?.positionMs
        } ?: C.TIME_UNSET
    }

    private suspend fun searchFor(query: String): List<Video> {
        val videos = withContext(Dispatchers.IO) {
            runCatching { repo.searchVideos(query) }.getOrDefault(emptyList())
        }.filter(JunkFilter::keepSearchVideo).let(::visible)
        register(SEARCH_PREFIX + query, videos)
        // onGetSearchResult reads this map. clear() first: only the latest
        // query is ever re-requested, and without the clear the map keeps
        // every result list ever searched for the service's lifetime.
        searchResults.clear()
        searchResults[query] = videos
        return videos
    }

    /**
     * Tree contents per browsable id. Runs on Main; store/network hops inside.
     *
     * Exactly four roots on purpose: Auto renders at most four root tabs, and
     * more than four degrades the whole root. Favorites earned the tab (the
     * point of favorites is reach-without-digging); Downloads lives inside
     * Catalogs instead — still one tap away, and offline it is the folder
     * that always fills.
     */
    private suspend fun childrenOf(parentId: String): List<MediaItem> = when {
        // The resumption tile's single child: the track the car last played
        // (its saved queue registered behind it, so a tap resumes the whole
        // folder through the normal queue path). Falls back to the most
        // recently mid-watched video when no car queue was ever saved.
        parentId == ROOT_RECENT -> {
            val saved = withContext(Dispatchers.IO) { carState.loadQueue() }?.let { reconcileSavedQueue(it) }
            val savedShown = saved?.videos?.let(::visible).orEmpty()
            if (savedShown.isNotEmpty()) {
                val sourceParent = saved!!.parentId ?: parentId
                register(sourceParent, savedShown)
                val current = savedShown.firstOrNull { it.id == saved!!.currentVideoId }
                    ?: savedShown.first()
                playableItems(sourceParent, listOf(current))
            } else {
                // One history read serves both the shelf join and the badges.
                val (shelf, progress) = withContext(Dispatchers.IO) {
                    val all = history.all()
                    ContinueWatchingStore.shelf(continueStore.all(), all) to all
                }
                shelf.let(::visible).take(1).also { register(parentId, it) }
                    .let { playableItems(parentId, it, progress) }
            }
        }

        parentId == ROOT_ID -> listOf(
            browsable(TAB_FAVORITES, "Favorites"),
            browsable(TAB_BOARD, "Catalogs"),
            // "Resume", not the phone's "Continue watching": tab labels get
            // ~10 visible characters on many head units before truncating.
            browsable(TAB_CONTINUE, "Resume"),
            browsable(TAB_LATER, "Watch Later")
        )

        parentId == TAB_BOARD ->
            listOf(browsable(TAB_DOWNLOADS, "Downloads")) +
                withContext(Dispatchers.IO) { boardStore.load() }
                    .map { card -> browsable(CARD_PREFIX + card.id, card.title) }

        parentId == TAB_FAVORITES -> {
            // Favorited catalogs first (folders), then favorite videos — a
            // whole card can be pinned here from its phone-side ⋮ menu, so
            // the go-to catalog is one tap from the first screen.
            val (cards, videos) = withContext(Dispatchers.IO) {
                boardStore.load().filter { it.favorite } to favoritesStore.load()
            }
            val shown = visible(videos)
            register(parentId, shown)
            cards.map { browsable(CARD_PREFIX + it.id, it.title) } +
                playableItems(parentId, shown)
        }

        parentId == TAB_CONTINUE -> {
            val (shelf, progress) = withContext(Dispatchers.IO) {
                val all = history.all()
                ContinueWatchingStore.shelf(continueStore.all(), all) to all
            }
            shelf.let(::visible).also { register(parentId, it) }
                .let { playableItems(parentId, it, progress) }
        }

        parentId == TAB_LATER -> withContext(Dispatchers.IO) { watchLaterStore.load() }
            .let(::visible).also { register(parentId, it) }.let { playableItems(parentId, it) }

        parentId == TAB_DOWNLOADS -> withContext(Dispatchers.IO) {
            downloadStore.all().filter { it.isDone }.map { it.video }
        }.also { register(parentId, it) }.let { playableItems(parentId, it) }

        parentId.startsWith(CARD_PREFIX) -> {
            val cardId = parentId.removePrefix(CARD_PREFIX)
            val card = withContext(Dispatchers.IO) { boardStore.load() }
                .firstOrNull { it.id == cardId }
                ?: return emptyList()
            shelfFor(card).also { register(parentId, it) }.let { playableItems(parentId, it) }
        }

        else -> emptyList()
    }

    /**
     * A card's videos, cache-first: the car must browse instantly when the
     * phone showed this shelf recently. A fresh cache is served as-is; a stale
     * or missing one triggers a bounded fetch whose result also refreshes the
     * cache (so the drive warms the board, not just the other way around), and
     * a fetch failure falls back to whatever stale cache exists — old videos
     * beat an error row at 100 km/h.
     */
    private suspend fun shelfFor(card: Card): List<Video> {
        // Hand-curated lists are a plain store read — no network, no cache.
        if (card.isList) {
            return visible(withContext(Dispatchers.IO) { customListStore.load(card.id) })
        }
        val cached = withContext(Dispatchers.IO) { shelfCache.load(card.id) }
        if (cached != null && cached.videos.isNotEmpty() &&
            cached.isFresh(System.currentTimeMillis())
        ) {
            return visible(cached.videos)
        }
        val fetched = runCatching {
            withTimeout(FETCH_TIMEOUT_MS) { fetchShelf(card) }
        }.getOrElse { e ->
            if (e is kotlinx.coroutines.CancellationException &&
                e !is kotlinx.coroutines.TimeoutCancellationException
            ) throw e
            android.util.Log.w(TAG, "car shelf fetch failed for ${card.title}", e)
            emptyList()
        }
        if (fetched.isNotEmpty()) {
            // Deliberately NOT written into shelfCache: the board treats a
            // fresh cache as authoritative for 24h, and this fetch is the
            // simplified car variant (no search pass, no Shorts probe, no
            // ranking) — caching it would degrade the phone's shelf until the
            // TTL. Playlist cards are the exception (identical fetch to the
            // phone's), and caching them keeps the car instant next open.
            if (card.isPlaylist) {
                withContext(Dispatchers.IO) { shelfCache.save(card.id, fetched) }
            }
            return visible(fetched)
        }
        return visible(cached?.videos.orEmpty())
    }

    /**
     * The car's (deliberately simpler) shelf fetch: the RSS quick feed for a
     * channel card with the uploads tab as fallback, and the known channels'
     * feed merge for a topic card. The board's full pipeline (search-primary
     * topics, Shorts probing, discovery) stays a phone concern — in the car,
     * fast and recent wins over exhaustive.
     */
    private suspend fun fetchShelf(card: Card): List<Video> = withContext(Dispatchers.IO) {
        if (card.isPlaylist) {
            // Playlist order, unfiltered — same reasoning as the phone's
            // loadPlaylist: user-picked videos, and short music tracks must
            // not be dropped as Shorts.
            repo.playlistVideos(card.playlistUrl)
        } else if (card.isTopic) {
            val terms = io.pickwick.plus.data.TopicRelevance.terms(card.query)
            TopicRanking.rank(
                repo.topicFeeds(card.channelIds)
                    .filter { JunkFilter.keepTopicFeedVideo(it, terms) },
                emptyList()
            )
        } else {
            repo.quickFeed(card.channelId).filter(JunkFilter::keepFeedVideo)
                .ifEmpty {
                    repo.channelUploads(card.channelId)
                        .filter(JunkFilter::keepSettledVideo)
                }
        }
    }

    /**
     * The blocklist, decoded once off-main and cached — visible() runs on the
     * main thread per browse, and re-parsing prefs JSON there was measurable
     * jank on cold start. Refreshed wherever [refreshCarListState] runs
     * (startup, every track transition, every toggle), which also picks up
     * phone-side blocks mid-drive.
     */
    @Volatile
    private var cachedBlocklist: io.pickwick.plus.data.Blocklist =
        io.pickwick.plus.data.Blocklist()

    private fun visible(videos: List<Video>): List<Video> {
        val blocklist = cachedBlocklist
        return if (blocklist.isEmpty()) videos else videos.filterNot { blocklist.blocks(it) }
    }

    private fun register(parentId: String, videos: List<Video>) {
        folders[parentId] = videos
        videos.forEach { videosById[it.id] = it }
    }

    // ------------------------------------------------------------------
    // Items
    // ------------------------------------------------------------------

    private fun browsable(id: String, title: String): MediaItem = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                .build()
        )
        .build()

    /**
     * [playableItems] is the browse-list variant: one history read covers the
     * whole list, and each row carries the legacy completion extras Android
     * Auto renders as a progress bar / played checkmark on the row — the
     * same "how far am I into this" the phone's red bar answers.
     */
    private suspend fun playableItems(
        parentId: String?,
        videos: List<Video>,
        preloadedProgress: Map<String, io.pickwick.plus.data.WatchProgress>? = null
    ): List<MediaItem> {
        val progress = preloadedProgress ?: withContext(Dispatchers.IO) { history.all() }
        return videos.map { playableItem(it, progress[it.id], parentId) }
    }

    private fun playableItem(
        video: Video,
        progress: io.pickwick.plus.data.WatchProgress? = null,
        parentId: String? = null
    ): MediaItem = MediaItem.Builder()
        .setMediaId(VIDEO_PREFIX + video.id + (parentId?.let { "|$it" }.orEmpty()))
        .setUri(streamUriFor(video.id))
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(video.title)
                .setArtist(video.channelName.takeIf { it.isNotBlank() })
                .setArtworkUri(
                    Uri.parse(video.thumbnailUrl ?: YouTubeRepository.thumbnailFor(video.id))
                )
                .setDurationMs(video.durationSeconds.takeIf { it > 0 }?.times(1000))
                .setIsBrowsable(false)
                .setIsPlayable(true)
                .setMediaType(MediaMetadata.MEDIA_TYPE_VIDEO)
                .setExtras(
                    Bundle().apply {
                        // androidx.media's constants (the artifact is a real
                        // dependency); media3 copies metadata extras onto the
                        // browse item's description, where Auto reads them.
                        when {
                            progress == null || progress.fraction <= 0.01f -> putInt(
                                MediaConstants.DESCRIPTION_EXTRAS_KEY_COMPLETION_STATUS,
                                MediaConstants
                                    .DESCRIPTION_EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED
                            )

                            progress.isFinished -> putInt(
                                MediaConstants.DESCRIPTION_EXTRAS_KEY_COMPLETION_STATUS,
                                MediaConstants
                                    .DESCRIPTION_EXTRAS_VALUE_COMPLETION_STATUS_FULLY_PLAYED
                            )

                            else -> {
                                putInt(
                                    MediaConstants.DESCRIPTION_EXTRAS_KEY_COMPLETION_STATUS,
                                    MediaConstants
                                        .DESCRIPTION_EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED
                                )
                                putDouble(
                                    MediaConstants
                                        .DESCRIPTION_EXTRAS_KEY_COMPLETION_PERCENTAGE,
                                    progress.fraction.toDouble()
                                )
                            }
                        }
                    }
                )
                .build()
        )
        .build()

    /**
     * A playable for an id the browse tree may not have served (voice, or a
     * controller passing a bare id): known snapshot when we have one, else the
     * requester's own metadata with the derivable artwork filled in.
     */
    private fun playableFor(videoId: String, requested: MediaItem): MediaItem =
        videosById[videoId]?.let { playableItem(it) }
            ?: requested.buildUpon()
                .setMediaId(VIDEO_PREFIX + videoId)
                .setUri(streamUriFor(videoId))
                .setMediaMetadata(
                    requested.mediaMetadata.buildUpon()
                        .setArtworkUri(Uri.parse(YouTubeRepository.thumbnailFor(videoId)))
                        .setIsBrowsable(false)
                        .setIsPlayable(true)
                        .build()
                )
                .build()

    // ------------------------------------------------------------------
    // Stream resolution
    // ------------------------------------------------------------------

    /**
     * pickwick://watch/<id> → the real audio URL, at open time, on the
     * player's loading thread (blocking is this callback's contract). Local
     * downloads win unconditionally, same rule as [PlayerActivity.play]; the
     * TTL cache keeps seeks (every one reopens the source) from re-running a
     * multi-second resolve for a URL that is still perfectly good.
     */
    private inner class StreamResolver : ResolvingDataSource.Resolver {

        private val resolved = ConcurrentHashMap<String, Pair<Long, String>>()

        override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
            if (dataSpec.uri.scheme != SCHEME) return dataSpec
            val videoId = dataSpec.uri.lastPathSegment
                ?: throw IOException("No video id in ${dataSpec.uri}")
            return dataSpec.buildUpon().setUri(Uri.parse(audioUrlFor(videoId))).build()
        }

        private fun audioUrlFor(videoId: String): String {
            // Local first, ahead of the TTL cache: a track streamed earlier in
            // the drive whose download has since finished must switch to the
            // file, not keep replaying a cached (and expiring) stream URL.
            downloadStore.localPlayback(videoId)?.let { local ->
                resolved.remove(videoId)
                return local.audioUrl ?: local.videoUrl
            }
            resolved[videoId]?.let { (at, url) ->
                if (System.currentTimeMillis() - at < URL_TTL_MS) return url
            }
            val url = run {
                val pb = try {
                    // Bounded: resolve shares the phone's interactive fetch
                    // lane and inherits retrying()'s sleeps — without a cap a
                    // busy lane plus retries can pin the player's loading
                    // thread for half a minute of silence.
                    runBlocking {
                        withTimeout(RESOLVE_TIMEOUT_MS) {
                            repo.resolvePlayback(watchUrlFor(videoId), CAR_MAX_HEIGHT)
                        }
                    }
                } catch (e: Exception) {
                    // A loader interrupt (driver skipped tracks) must surface
                    // as the interruption it is, not as a source error the car
                    // screen reports.
                    var cause: Throwable? = e
                    while (cause != null) {
                        if (cause is InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw java.io.InterruptedIOException("resolve interrupted")
                        }
                        cause = cause.cause
                    }
                    throw IOException("Could not resolve $videoId", e)
                }
                // Bare audio when the split streams exist; the muxed fallback
                // still plays (video track disabled), it just costs more data.
                pb.audioUrl ?: pb.videoUrl
            }
            resolved[videoId] = System.currentTimeMillis() to url
            return url
        }
    }

    companion object {
        private const val TAG = "PickwickPlus"

        private const val ROOT_ID = "root"
        private const val ROOT_RECENT = "root_recent"
        private const val TAB_FAVORITES = "tab_favorites"
        private const val TAB_BOARD = "tab_board"
        private const val TAB_CONTINUE = "tab_continue"
        private const val TAB_LATER = "tab_later"
        private const val TAB_DOWNLOADS = "tab_downloads"
        private const val CARD_PREFIX = "card:"
        private const val VIDEO_PREFIX = "video:"
        private const val SEARCH_PREFIX = "search:"

        private const val SCHEME = "pickwick"


        private const val CMD_TOGGLE_SHUFFLE = "io.pickwick.plus.SHUFFLE"
        private const val CMD_CYCLE_REPEAT = "io.pickwick.plus.REPEAT"
        private const val CMD_TOGGLE_CAR_LIST = "io.pickwick.plus.TOGGLE_CAR_LIST"
        private const val CMD_CYCLE_SPEED = "io.pickwick.plus.SPEED"

        /** Car-scoped: persisted in [io.pickwick.plus.data.CarStateStore],
         *  restored per service start — deliberately not the phone's sticky
         *  speed preference (car and couch differ). */
        private val SPEEDS = floatArrayOf(1f, 1.25f, 1.5f, 2f)

        /** A restored speed must be one the cycle button can reach — a value
         *  outside [SPEEDS] (stale prefs, bad float) snaps to 1×. */
        internal fun sanitizedSpeed(speed: Float): Float =
            SPEEDS.firstOrNull { kotlin.math.abs(it - speed) < 0.01f } ?: 1f

        internal fun formatSpeed(speed: Float): String =
            if (speed == speed.toInt().toFloat()) "${speed.toInt()}×"
            else "${speed}×"

        /** The designated car list's name — created on first use. */
        internal const val CAR_LIST_NAME = "Car"

        /**
         * Fixed card id for the designated list: identity must survive a
         * rename (title is display-only everywhere else on the board). The
         * title match below is only a fallback for Car cards created before
         * the fixed id existed.
         */
        internal const val CAR_LIST_CARD_ID = "car-list"

        internal fun findCarCard(cards: List<Card>): Card? =
            cards.firstOrNull { it.isList && it.id == CAR_LIST_CARD_ID }
                ?: cards.firstOrNull {
                    it.isList && it.title.equals(CAR_LIST_NAME, ignoreCase = true)
                }

        /** Cold shelf fetch bound: past this the stale cache (or empty) wins. */
        private const val FETCH_TIMEOUT_MS = 20_000L

        /** Stream-resolve bound on the player's loading thread — long enough
         *  for one retry round, short enough that a dead lane errors the
         *  track instead of holding silence indefinitely. */
        private const val RESOLVE_TIMEOUT_MS = 25_000L

        /**
         * How long a resolved googlevideo URL is trusted before re-resolving.
         * YouTube URLs live ~6h; half an hour stays far inside that while
         * still covering every seek of a normal listen.
         */
        private const val URL_TTL_MS = 30 * 60 * 1000L

        /**
         * Music-list fade lengths. The tail ramp is longer than the head:
         * an ending fading under is barely noticed, a slow-arriving intro is.
         * The tick is fine enough that the ramp doesn't staircase audibly.
         */
        private const val FADE_OUT_MS = 2500L
        private const val FADE_IN_MS = 1200L
        private const val FADE_TICK_MS = 80L

        /**
         * Height cap handed to resolvePlayback purely to make it take the
         * split-streams path (whose audio pick is what the car plays); the
         * video half of that answer is never fetched.
         */
        private const val CAR_MAX_HEIGHT = 360

        /**
         * Playable ids are "video:<videoId>|<parentFolderId>" — the parent
         * rides along so a play request knows which browsed folder to queue
         * (the same video can sit in several). Both halves round-trip through
         * the car verbatim; ids without a parent half still parse.
         */
        internal fun videoIdOf(mediaId: String?): String? =
            mediaId?.takeIf { it.startsWith(VIDEO_PREFIX) }
                ?.removePrefix(VIDEO_PREFIX)?.substringBefore('|')
                ?.takeIf { it.isNotBlank() }

        internal fun parentIdOf(mediaId: String?): String? =
            mediaId?.takeIf { it.startsWith(VIDEO_PREFIX) && it.contains('|') }
                ?.substringAfter('|')?.takeIf { it.isNotBlank() }

        internal fun watchUrlFor(videoId: String) =
            "https://www.youtube.com/watch?v=$videoId"

        internal fun streamUriFor(videoId: String): Uri =
            Uri.parse("$SCHEME://watch/$videoId")
    }
}
