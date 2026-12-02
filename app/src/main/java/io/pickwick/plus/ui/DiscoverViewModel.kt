package io.pickwick.plus.ui

import android.app.Application
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import io.pickwick.plus.data.AiSettings
import io.pickwick.plus.data.Blocklist
import io.pickwick.plus.data.Card
import io.pickwick.plus.data.ChunkedStreamDataSource
import io.pickwick.plus.data.CustomListStore
import io.pickwick.plus.data.DiscoverCacheStore
import io.pickwick.plus.data.FavoritesStore
import io.pickwick.plus.data.MusicTaste
import io.pickwick.plus.data.OpenRouterClient
import io.pickwick.plus.data.PrefsStore
import io.pickwick.plus.data.TastePick
import io.pickwick.plus.data.TasteProfile
import io.pickwick.plus.data.Video
import io.pickwick.plus.data.YouTubeRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * What Discover reads a taste from. [card] null = the Favorites shelf;
 * otherwise a saved-list or YouTube-playlist card.
 */
@Immutable
data class DiscoverSource(val key: String, val title: String, val card: Card?) {
    companion object {
        fun favorites() = DiscoverSource("favorites", "Favorites", null)
        fun of(card: Card) = DiscoverSource("card:${card.id}", card.title, card)
    }
}

/** One recommendation. [video] null while [finding]; a miss is never shown. */
@Immutable
data class DiscoverRow(val pick: TastePick, val video: Video?, val finding: Boolean)

@Immutable
data class DiscoverSection(val name: String, val why: String, val rows: List<DiscoverRow>)

enum class DiscoverPhase { IDLE, NEEDS_KEY, READING, ASKING, READY, ERROR }

@Immutable
data class DiscoverState(
    val source: DiscoverSource? = null,
    val phase: DiscoverPhase = DiscoverPhase.IDLE,
    /** Songs sent to the model (after sampling) — shown while it thinks. */
    val songCount: Int = 0,
    val summary: String = "",
    /** Only sections with something to show. */
    val sections: List<DiscoverSection> = emptyList(),
    val error: String? = null,
    val createdMs: Long = 0
)

/** The inline preview player. Separate from [DiscoverState] so position ticks
 *  don't rebuild the whole list. */
@Immutable
data class PreviewState(
    val videoId: String? = null,
    val loading: Boolean = false,
    val playing: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val error: String? = null
)

/**
 * Music Discover: a source list's titles go to the model (OpenRouter), which
 * names a taste and recommends recordings; each is found on YouTube by search
 * ([MusicTaste.bestMatch]) — never by an id the model made up. The answer is
 * cached per source ([DiscoverCacheStore]), so the model runs again only on
 * Regenerate.
 *
 * Also owns the preview: an audio-only ExoPlayer of its own, so a song can be
 * heard without leaving the screen (or tearing down the list) for the player.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class DiscoverViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = YouTubeRepository()
    private val ai = OpenRouterClient()
    val settings = AiSettings(PrefsStore(app, AiSettings.PREFS_NAME, scoped = false))
    private val cache = DiscoverCacheStore(app)
    private val favoritesStore = FavoritesStore(app)
    private val customListStore = CustomListStore(app)

    private val _state = MutableStateFlow(DiscoverState())
    val state: StateFlow<DiscoverState> = _state.asStateFlow()

    private val _preview = MutableStateFlow(PreviewState())
    val preview: StateFlow<PreviewState> = _preview.asStateFlow()

    /** The live answer; [_state]'s sections are derived from it + [resolved]. */
    private var entry: DiscoverCacheStore.Entry? = null
    private val resolved = mutableMapOf<String, Video?>()
    private val finding = mutableSetOf<String>()
    private var sourceVideos: List<Video> = emptyList()
    private var blocklist = Blocklist()

    private var job: Job? = null

    /**
     * Opens Discover for [source]: the cached answer when there is one
     * (finishing any picks not yet searched), else a fresh model call.
     */
    fun open(source: DiscoverSource, blocks: Blocklist) {
        blocklist = blocks
        // Already showing (or working on) this source: coming back from the
        // player or Settings keeps the screen as it was. A screen that was
        // waiting on a key, or failed, tries again — the user may have just
        // fixed the key or model in Settings.
        val phase = _state.value.phase
        if (_state.value.source == source && phase in setOf(
                DiscoverPhase.READING, DiscoverPhase.ASKING, DiscoverPhase.READY
            )
        ) return
        stopPreview()
        job?.cancel()
        entry = null
        resolved.clear()
        finding.clear()
        sourceVideos = emptyList()
        _state.value = DiscoverState(source = source)
        val cached = cache.load(source.key)
        if (cached != null && cached.profile.styles.isNotEmpty()) {
            job = viewModelScope.launch {
                // Only used to keep songs already in the list off the screen;
                // a failed fetch shows the cached answer unfiltered rather
                // than nothing.
                sourceVideos = try {
                    loadSource(source)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emptyList()
                }
                show(cached)
                resolveMissing()
            }
        } else {
            generate()
        }
    }

    /** Ask the model again; earlier picks go along as "avoid". */
    fun regenerate() = generate()

    private fun generate() {
        val source = _state.value.source ?: return
        if (!settings.isConfigured) {
            _state.update { it.copy(phase = DiscoverPhase.NEEDS_KEY, error = null) }
            return
        }
        stopPreview()
        job?.cancel()
        job = viewModelScope.launch {
            _state.update { it.copy(phase = DiscoverPhase.READING, error = null) }
            try {
                val videos = loadSource(source)
                sourceVideos = videos
                if (videos.size < MIN_SONGS) {
                    fail("Discover needs at least $MIN_SONGS songs in \"${source.title}\"")
                    return@launch
                }
                val previous = entry ?: cache.load(source.key)
                val avoid = previous?.let { it.history + it.profile.styles.flatMap { s -> s.picks } }
                    .orEmpty().distinctBy { it.key }.takeLast(DiscoverCacheStore.MAX_HISTORY)
                _state.update {
                    it.copy(
                        phase = DiscoverPhase.ASKING,
                        songCount = MusicTaste.sample(videos).size
                    )
                }
                val content = ai.completeJson(
                    apiKey = settings.apiKey,
                    model = settings.model,
                    system = MusicTaste.systemPrompt,
                    user = MusicTaste.userPrompt(source.title, videos, avoid),
                    schemaName = "music_taste",
                    schema = MusicTaste.schema()
                )
                val parsed = MusicTaste.parse(content)
                    ?: run {
                        fail("The model's answer couldn't be read — try Regenerate")
                        return@launch
                    }
                // The prompt says "nothing already in the playlist"; this
                // makes it true.
                val profile = TasteProfile(
                    parsed.summary,
                    parsed.styles.map { s ->
                        s.copy(picks = s.picks.filterNot { MusicTaste.alreadyIn(it, videos) })
                    }.filter { it.picks.isNotEmpty() }
                )
                if (profile.styles.isEmpty()) {
                    fail("Every suggestion was already in your list — try Regenerate")
                    return@launch
                }
                val fresh = DiscoverCacheStore.Entry(
                    profile = profile,
                    resolved = emptyMap(),
                    history = avoid,
                    createdMs = System.currentTimeMillis()
                )
                resolved.clear()
                finding.clear()
                cache.save(source.key, fresh)
                show(fresh)
                resolveMissing()
            } catch (e: CancellationException) {
                throw e
            } catch (e: OpenRouterClient.AiException) {
                fail(e.message ?: "OpenRouter error")
            } catch (e: Exception) {
                println("PickwickPlus: discover failed (${e.javaClass.simpleName}: ${e.message})")
                fail(
                    if (e is java.io.IOException) "Couldn't reach the network — check your connection"
                    else e.message ?: e.javaClass.simpleName
                )
            }
        }
    }

    private fun fail(message: String) {
        _state.update { it.copy(phase = DiscoverPhase.ERROR, error = message) }
    }

    private suspend fun loadSource(source: DiscoverSource): List<Video> = withContext(Dispatchers.IO) {
        val card = source.card
        when {
            card == null -> favoritesStore.load()
            card.isList -> customListStore.load(card.id)
            card.isPlaylist -> repo.playlistVideos(card.playlistUrl)
            else -> emptyList()
        }
    }

    private fun show(e: DiscoverCacheStore.Entry) {
        entry = e
        resolved.putAll(e.resolved)
        _state.update {
            it.copy(
                phase = DiscoverPhase.READY,
                summary = e.profile.summary,
                createdMs = e.createdMs,
                error = null
            )
        }
        publish()
    }

    /** Rebuild the visible sections from [entry] + [resolved] + [finding]. */
    private fun publish() {
        val e = entry ?: return
        val sourceIds = sourceVideos.mapTo(HashSet()) { it.id }
        val used = HashSet<String>()
        val sections = e.profile.styles.map { style ->
            DiscoverSection(
                style.name,
                style.why,
                style.picks.mapNotNull { pick ->
                    val video = resolved[pick.key]
                    when {
                        video != null -> {
                            // Two picks can land on one upload; and a block made
                            // since the answer was cached still holds.
                            if (video.id in sourceIds || !used.add(video.id) ||
                                blocklist.blocks(video)
                            ) null
                            else DiscoverRow(pick, video, finding = false)
                        }
                        pick.key in finding || pick.key !in resolved ->
                            DiscoverRow(pick, null, finding = true)
                        else -> null
                    }
                }
            )
        }.filter { it.rows.isNotEmpty() }
        _state.update { it.copy(sections = sections) }
    }

    /** Search YouTube for every pick not yet resolved, a few at a time. */
    private suspend fun resolveMissing() {
        val e = entry ?: return
        val source = _state.value.source ?: return
        val pending = e.profile.styles.flatMap { it.picks }.filter { it.key !in resolved }
        if (pending.isEmpty()) return
        finding.addAll(pending.map { it.key })
        publish()
        val gate = Semaphore(SEARCH_PARALLELISM)
        val sourceIds = sourceVideos.mapTo(HashSet()) { it.id }
        kotlinx.coroutines.coroutineScope {
            pending.forEach { pick ->
                launch {
                    val match = gate.withPermit {
                        try {
                            val results = repo.searchVideos(MusicTaste.searchQuery(pick))
                                .filterNot { it.id in sourceIds || blocklist.blocks(it) }
                            Result.success(MusicTaste.bestMatch(pick, results))
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (ex: Exception) {
                            println("PickwickPlus: discover search '${pick.key}' failed (${ex.javaClass.simpleName})")
                            Result.failure(ex)
                        }
                    }
                    finding.remove(pick.key)
                    // A failed search is not a verdict: leave it unresolved
                    // (hidden now, retried on the next open).
                    match.onSuccess { resolved[pick.key] = it }
                    publish()
                }
            }
        }
        persist(source)
    }

    private fun persist(source: DiscoverSource) {
        val e = entry ?: return
        val updated = e.copy(resolved = resolved.toMap())
        entry = updated
        viewModelScope.launch(Dispatchers.IO) { cache.save(source.key, updated) }
    }

    /**
     * The row's video went into the list: it leaves Discover for good — out
     * of the answer (and the cache), into the avoid history so Regenerate
     * won't suggest it again.
     */
    fun markAdded(row: DiscoverRow) {
        val e = entry ?: return
        val source = _state.value.source ?: return
        if (_preview.value.videoId == row.video?.id) stopPreview()
        val profile = e.profile.copy(
            styles = e.profile.styles.map { s ->
                s.copy(picks = s.picks.filterNot { it.key == row.pick.key })
            }.filter { it.picks.isNotEmpty() }
        )
        resolved.remove(row.pick.key)
        row.video?.let { sourceVideos = sourceVideos + it }
        entry = e.copy(profile = profile, history = e.history + row.pick)
        publish()
        persist(source)
    }

    // ------------------------------------------------------------------
    // Preview
    // ------------------------------------------------------------------

    private var player: ExoPlayer? = null
    private var previewJob: Job? = null
    private var tickJob: Job? = null

    private fun player(): ExoPlayer = player ?: run {
        val app = getApplication<Application>()
        // Same chunked fetch as every other playback path — the unchunked
        // stream is throttled to about real time and stalls.
        val factory = ChunkedStreamDataSource.Factory(DefaultDataSource.Factory(app))
        ExoPlayer.Builder(app)
            .setMediaSourceFactory(DefaultMediaSourceFactory(factory))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
            .also { exo ->
                // Audio only, even when only a muxed stream exists.
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                    .build()
                exo.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        _preview.update { it.copy(playing = isPlaying) }
                        if (isPlaying) startTicking() else {
                            tickJob?.cancel()
                            tick()
                        }
                    }

                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_READY) {
                            _preview.update { it.copy(loading = false) }
                            tick()
                        }
                        if (state == Player.STATE_ENDED) {
                            _preview.update { it.copy(playing = false, positionMs = 0) }
                            exo.seekTo(0)
                            exo.pause()
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        println("PickwickPlus: preview error ${error.errorCodeName}")
                        _preview.update {
                            it.copy(loading = false, playing = false, error = "Couldn't play this one")
                        }
                    }
                })
                player = exo
            }
    }

    /**
     * Play/pause [video]'s audio inline. A different video replaces the
     * current one; the same one toggles.
     */
    fun togglePreview(video: Video) {
        val current = _preview.value
        val exo = player
        if (current.videoId == video.id && exo != null && current.error == null) {
            if (current.loading) return
            if (exo.isPlaying) exo.pause() else exo.play()
            return
        }
        previewJob?.cancel()
        player?.stop()
        _preview.value = PreviewState(videoId = video.id, loading = true)
        previewJob = viewModelScope.launch {
            val url = try {
                // A height cap makes resolvePlayback take the split-streams
                // path, whose audio pick is all a preview needs (the car's trick).
                val pb = repo.resolvePlayback(video.url, PREVIEW_MAX_HEIGHT)
                pb.audioUrl ?: pb.videoUrl
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("PickwickPlus: preview resolve failed (${e.javaClass.simpleName})")
                _preview.update {
                    if (it.videoId != video.id) it
                    else it.copy(loading = false, error = "Couldn't load this one")
                }
                return@launch
            }
            val p = player()
            p.setMediaItem(MediaItem.fromUri(url))
            p.prepare()
            p.play()
        }
    }

    fun seekPreview(positionMs: Long) {
        val exo = player ?: return
        exo.seekTo(positionMs.coerceAtLeast(0))
        _preview.update { it.copy(positionMs = positionMs) }
    }

    /** Leaving the screen, opening the full player, or the app backgrounding. */
    fun pausePreview() {
        player?.pause()
    }

    fun stopPreview() {
        previewJob?.cancel()
        tickJob?.cancel()
        player?.stop()
        player?.clearMediaItems()
        _preview.value = PreviewState()
    }

    private fun tick() {
        val exo = player ?: return
        _preview.update {
            it.copy(
                positionMs = exo.currentPosition.coerceAtLeast(0),
                durationMs = exo.duration.takeIf { d -> d != C.TIME_UNSET && d > 0 } ?: it.durationMs
            )
        }
    }

    private fun startTicking() {
        tickJob?.cancel()
        tickJob = viewModelScope.launch {
            while (isActive) {
                tick()
                delay(500)
            }
        }
    }

    override fun onCleared() {
        player?.release()
        player = null
        super.onCleared()
    }

    companion object {
        private const val MIN_SONGS = 3
        private const val SEARCH_PARALLELISM = 3
        private const val PREVIEW_MAX_HEIGHT = 360
    }
}
