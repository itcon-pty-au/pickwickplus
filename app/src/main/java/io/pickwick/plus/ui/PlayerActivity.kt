package io.pickwick.plus.ui

import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import io.pickwick.plus.data.YouTubeRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Phone playback. Trimmed from Pickwick's player: no TV overlay or remote
 * handling, no listen-mode gating, no queue — one video, resolved and played.
 * Everything that made playback *reliable* is kept: the buffer tuning, the
 * chunked data source, and video+audio merging for HD.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlayerActivity : ComponentActivity() {

    companion object {
        const val EXTRA_VIDEO_URL = "video_url"
        /**
         * Shelf title, passed along so the loading screen and the lock-screen
         * media metadata have something to show before StreamInfo resolves.
         */
        const val EXTRA_VIDEO_TITLE = "video_title"
        /**
         * Set by plays from a card whose SponsorBlock toggle is off (a music
         * list, typically): segments are never fetched, so nothing skips.
         */
        const val EXTRA_NO_SPONSORBLOCK = "no_sponsorblock"
        private const val KEY_PLAYBACK_POSITION = "playback_position"
        /** Progress save cadence — same 5s tick Pickwick uses. */
        private const val SAVE_INTERVAL_MS = 5_000L
        /**
         * Sponsor-skip poll cadence. At most half a second of a sponsor read
         * plays before the seek, and a position read this light is free next to
         * the 5s progress tick.
         */
        private const val SPONSOR_POLL_MS = 500L
        /** How long the "Skipped sponsor" overlay stays up. */
        private const val SKIP_NOTICE_MS = 2_000L
        private const val TAG = "PickwickPlus"
        private const val SEEK_INCREMENT_MS = 10_000L
        private const val OFF = io.pickwick.plus.data.PlayerSettings.CAPTIONS_OFF
    }

    private var player: ExoPlayer? = null
    private lateinit var playbackDataSourceFactory: androidx.media3.datasource.DataSource.Factory
    private lateinit var repo: YouTubeRepository
    private lateinit var history: io.pickwick.plus.data.WatchHistoryStore
    /** Page URL of what's playing — the watch-history key. */
    private var currentPageUrl: String? = null
    private var intentTitle: String? = null
    /** Position to seek to once the resolved streams are attached; 0 if none saved. */
    private var restoredPositionMs = 0L
    /**
     * The in-flight resolve/attach coroutine from [play], tracked so onStop can
     * tell "still resolving/buffering" apart from "nothing is happening" —
     * backgrounding mid-resolve must still start the foreground service once
     * playback is ready, not just once it's already playing.
     */
    private var resolveJob: kotlinx.coroutines.Job? = null

    /** True while ExoPlayer waits for data (initial buffer, seek, stall). */
    private val buffering = mutableStateOf(false)
    private val videoJoining = mutableStateOf(false)
    private var videoDisabledInBackground = false
    private val playbackState = mutableStateOf<YouTubeRepository.Playback?>(null)
    private val errorState = mutableStateOf<String?>(null)
    /**
     * Latches on the first resolved video: once a PlayerView exists it is never
     * swapped out again, so re-preparing the player can't destroy the
     * SurfaceView and cut to black.
     */
    private val everPlayed = mutableStateOf(false)

    private lateinit var settings: io.pickwick.plus.data.PlayerSettings

    /** Community-marked promo stretches for the current video (see SponsorBlock). */
    @Volatile
    private var sponsorSegments: List<io.pickwick.plus.data.SponsorBlock.Segment> = emptyList()

    /**
     * Set on each auto-skip; the overlay clears it after [SKIP_NOTICE_MS]. An
     * incrementing token, not a bare flag, so two skips in quick succession
     * restart the timer instead of the second one going unseen.
     */
    private val skipNotice = mutableStateOf(0)

    /** Subtitle tracks this video offers, for ranking the language preference.
     *  A plain var: read only by [applyCaptionsPreference], never in composition. */
    private var subtitleTracks: List<io.pickwick.plus.data.YouTubeRepository.Subtitle> =
        emptyList()

    /**
     * Per-video quality override from the player's quality menu; null means
     * "Auto" — the per-network cap ([io.pickwick.plus.data.PlayerSettings.qualityCap]).
     * Deliberately not persisted: a one-off "show me this in 1080p on data"
     * must not silently become the new default. The defaults are edited
     * explicitly, in the same menu.
     */
    private var overrideHeight: Int? = null

    /**
     * The one PlayerView (see [everPlayed]) and the two chrome chips that live
     * in its overlay frame. The chips are Views, not composables, on purpose:
     * on a TV the remote's keys only reach a PlayerView while a View *inside*
     * it holds focus, and media3's controller takes View focus for play/pause
     * every time it shows. Compose chips next to the AndroidView sat in a
     * second focus world the D-pad could not reliably cross into — the
     * quality chip was unreachable on Google TV — and the auto-hide dropped
     * them out of composition mid-navigation. Inside the overlay they share
     * the controller's focus traversal and its keys, and they hide with it.
     */
    private var playerView: PlayerView? = null
    private var qualityChip: TextView? = null
    private var chapterChip: TextView? = null
    private var controllerShown = false
    /** Chip taps open these; hoisted out of composition so a View can set them. */
    private val qualityOpen = mutableStateOf(false)
    private val chaptersOpen = mutableStateOf(false)
    private val isTv by lazy { isTelevision(this) }
    /** True between a BACK press that hid the controller and its key-up. */
    private var swallowBackUp = false

    /** Index into the current playback's chapters, -1 before the first. */
    private val currentChapter = mutableStateOf(-1)

    /**
     * Notification permission is only worth asking for once playback starts —
     * that is the first moment the answer matters, and the ask reads as being
     * about the media notification rather than about launching the app. A
     * denial costs the lock-screen controls; the service (and the audio) still
     * runs, so nothing here reacts to the result. Asked at most once per
     * install ([PlayerSettings.askedNotificationPermission]): re-prompting on
     * every launch while denied would just be noise the platform already
     * quietly limits, but a deliberate "asked" flag makes that once, not
     * merely improbable.
     */
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The launcher brings back the existing task, so after a relock the
        // top activity can be this one — MainActivity's gate never gets to
        // compose. Punt to MainActivity, which hosts the lock screen, before
        // any playback setup spends work a locked session can't use.
        if (relockedRedirect()) return
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Launched three ways: from our own board/search (the extra), from a
        // tapped YouTube link (ACTION_VIEW), or from a share sheet
        // (ACTION_SEND with the URL somewhere in the shared text).
        val pageUrl = intent.getStringExtra(EXTRA_VIDEO_URL)
            ?: watchUrlFromIntent(intent)
        if (pageUrl.isNullOrBlank()) {
            finish(); return
        }
        repo = YouTubeRepository()
        history = io.pickwick.plus.data.WatchHistoryStore(this)
        settings = io.pickwick.plus.data.PlayerSettings(
            io.pickwick.plus.data.PrefsStore(this)
        )
        if (!isTv && android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !settings.askedNotificationPermission
        ) {
            settings.askedNotificationPermission = true
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        currentPageUrl = pageUrl
        intentTitle = intent.getStringExtra(EXTRA_VIDEO_TITLE)?.takeIf { it.isNotBlank() }
        // A rotation's saved position is the most recent truth and wins; only a
        // cold start falls back to watch history (and only if not finished —
        // rewatching a finished video must start at the beginning).
        restoredPositionMs = savedInstanceState?.getLong(KEY_PLAYBACK_POSITION)?.takeIf { it > 0 }
            ?: history.progress(pageUrl)?.takeIf { !it.isFinished }?.positionMs
            ?: 0L

        // Read further ahead than the 50s default: with the chunked data source
        // the network can outrun playback, so minutes of buffer absorb Wi-Fi
        // dips instead of stalling. Back-buffer keeps 30s behind the playhead
        // so ±10s hops don't refetch.
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                50_000, 300_000,
                androidx.media3.exoplayer.DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
                androidx.media3.exoplayer.DefaultLoadControl
                    .DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
            )
            .setBackBuffer(30_000, true)
            // Hard byte ceiling, and not optional: the time-based window above
            // is only a request, and media3's default video target is 128 MB.
            // 48 MB is several minutes at the bitrates these streams run at.
            .setTargetBufferBytes(48 * 1024 * 1024)
            .build()

        // Joining uses the SAME renderer clock as audio: late video frames are
        // dropped until they catch up. Give network video time to rejoin without
        // making buffered audio wait. After two minutes, normal buffering wins.
        val renderers = androidx.media3.exoplayer.DefaultRenderersFactory(this)
            .setAllowedVideoJoiningTimeMs(if (isTv) 5_000L else 120_000L)
        player = ExoPlayer.Builder(this, renderers).setLoadControl(loadControl)
            .setSeekBackIncrementMs(SEEK_INCREMENT_MS)
            .setSeekForwardIncrementMs(SEEK_INCREMENT_MS)
            .apply {
                // The wake mode holds CPU + Wi-Fi while playing (without it,
                // doze starves the stream). Focus handling and becoming-noisy
                // make it behave like a music app around calls and unplugged
                // headphones — and are the groundwork for background audio.
                setWakeMode(androidx.media3.common.C.WAKE_MODE_NETWORK)
                setAudioAttributes(
                    androidx.media3.common.AudioAttributes.Builder()
                        .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                        .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE)
                        .build(),
                    /* handleAudioFocus = */ true
                )
                setHandleAudioBecomingNoisy(true)
            }
            .build().apply {
                addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() {
                        if (!videoDisabledInBackground) videoJoining.value = false
                        android.util.Log.d(TAG, "video joined position=${player?.currentPosition}")
                    }

                    override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                        android.util.Log.d(TAG, "selected audio=${tracks.isTypeSelected(androidx.media3.common.C.TRACK_TYPE_AUDIO)} video=${tracks.isTypeSelected(androidx.media3.common.C.TRACK_TYPE_VIDEO)}")
                    }

                    override fun onPlaybackStateChanged(state: Int) {
                        android.util.Log.d(TAG, "playback state=$state position=${player?.currentPosition}")
                        if (state == Player.STATE_ENDED) videoJoining.value = false
                        buffering.value = state == Player.STATE_BUFFERING
                        // Record 100% on reaching the end: that exact value is
                        // what makes isFinished true and dims the shelf tile.
                        if (state == Player.STATE_ENDED) {
                            val url = currentPageUrl
                            val dur = player?.duration ?: 0L
                            if (url != null && dur > 0) {
                                lifecycleScope.launch(Dispatchers.IO) {
                                    history.save(url, dur, dur)
                                }
                            }
                            // Ended while backgrounded: nothing left to play, so
                            // the foreground service must not stay pinned —
                            // otherwise it lingers (silent, notification up)
                            // until the activity is next brought forward.
                            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                                stopListenService()
                            }
                        }
                    }

                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        // Never leave a frozen screen: say why instead.
                        errorState.value = error.message ?: error.errorCodeName
                        // Errored while backgrounded (an expired googlevideo
                        // URL mid-listen, say): playback is dead, so the
                        // foreground service must not stay pinned with a stale
                        // "Playing" notification — same reasoning as the
                        // STATE_ENDED branch above.
                        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                            stopListenService()
                        }
                    }

                    // The built-in controller is the only speed/captions UI
                    // (TODO B.7): choices made through it persist by listener,
                    // so they stick across videos and launches. Both callbacks
                    // also fire for our own applySpeed/applyCaptionsPreference
                    // writes — the equality guards make those echoes no-ops.
                    override fun onPlaybackParametersChanged(
                        params: androidx.media3.common.PlaybackParameters
                    ) {
                        val snapped =
                            io.pickwick.plus.data.PlayerSettings.sanitizeSpeed(params.speed)
                        if (settings.speed != snapped) {
                            settings.speed = snapped
                            android.util.Log.i(TAG, "speed persisted: $snapped")
                        }
                    }

                    override fun onTrackSelectionParametersChanged(
                        params: androidx.media3.common.TrackSelectionParameters
                    ) {
                        val textType = androidx.media3.common.C.TRACK_TYPE_TEXT
                        val chosen = when {
                            textType in params.disabledTrackTypes -> OFF
                            else -> {
                                // The subtitle menu picks by track override; the
                                // toggle and our own preference use the ranked
                                // language list. Either way the language is what
                                // the sticky setting stores.
                                params.overrides.values
                                    .firstOrNull { it.type == textType }
                                    ?.mediaTrackGroup?.getFormat(0)?.language
                                    ?: params.preferredTextLanguages.firstOrNull()
                            }
                        } ?: return
                        if (settings.captionsLanguage != chosen) {
                            settings.captionsLanguage = chosen
                            android.util.Log.i(TAG, "captions persisted: $chosen")
                        }
                    }
                })
            }

        setContent {
            PickwickPlusTheme {
                val playback by playbackState
                val error by errorState
                val played by everPlayed
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    when {
                        error != null -> Text(
                            "Could not play video: $error",
                            color = Color.White,
                            modifier = Modifier.padding(24.dp)
                        )
                        // Before the first resolved video there is no frame to
                        // hold, so a spinner is honest — but the title the
                        // shelf already knew makes the wait legible.
                        !played -> Column(
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            CircularProgressIndicator()
                            intentTitle?.let {
                                Text(
                                    it,
                                    color = Color.White,
                                    style = MaterialTheme.typography.bodyMedium,
                                    textAlign = TextAlign.Center,
                                    maxLines = 2,
                                    modifier = Modifier.padding(top = 20.dp, start = 32.dp, end = 32.dp)
                                )
                            }
                        }
                        else -> AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { context ->
                                PlayerView(context).apply {
                                    this.player = this@PlayerActivity.player
                                    useController = true
                                    // Built-in subtitle button and settings
                                    // gear (speed, track selection) are the
                                    // whole control surface (TODO B.7): the
                                    // old Compose pills existed because this
                                    // button bypassed persistence — solved by
                                    // the track-selection listener instead of
                                    // a parallel UI.
                                    setShowSubtitleButton(true)
                                    // Without this the view drops its shutter
                                    // (opaque black) the moment the player is
                                    // re-prepared — a needless cut to black.
                                    setKeepContentOnPlayerReset(true)
                                    // The chips ride the controller's fades:
                                    // chrome shows as one unit or not at all.
                                    setControllerVisibilityListener(
                                        PlayerView.ControllerVisibilityListener { visibility ->
                                            controllerShown = visibility == View.VISIBLE
                                            syncChips(playbackState.value)
                                        }
                                    )
                                    playerView = this
                                    installChips(this)
                                    // Chapter marks ride the ad-marker channel
                                    // of the stock time bar; recolored from ad
                                    // yellow to neutral white so they read as
                                    // structure, not ads.
                                    (findViewById<android.view.View>(
                                        androidx.media3.ui.R.id.exo_progress
                                    ) as? androidx.media3.ui.DefaultTimeBar)?.apply {
                                        // Fixed steps: the default duration/20 jumps minutes
                                        // at a time on long videos. Held keys repeat the step.
                                        setKeyTimeIncrement(SEEK_INCREMENT_MS)
                                        setAdMarkerColor(0xCCFFFFFF.toInt())
                                        setPlayedAdMarkerColor(0x66FFFFFF.toInt())
                                    }
                                }
                            },
                            update = { view ->
                                // Both reads are tracked: a quality switch
                                // or a chapter boundary re-runs this block.
                                syncChips(playback, currentChapter.value)
                                val marks = playback?.chapters.orEmpty()
                                    // The 0:00 chapter is where playback starts
                                    // anyway; a dot there is just noise.
                                    .filter { it.startMs > 0 }
                                if (marks.isEmpty()) {
                                    view.setExtraAdGroupMarkers(null, null)
                                } else {
                                    view.setExtraAdGroupMarkers(
                                        LongArray(marks.size) { marks[it].startMs },
                                        BooleanArray(marks.size)
                                    )
                                }
                            }
                        )
                    }
                    if (error == null && played && (playback == null || buffering.value || videoJoining.value)) {
                        CircularProgressIndicator()
                    }
                    if (error == null && played) {
                        SkipNotice()
                        PlayerChrome(playback)
                    }
                }
            }
        }

        play(pageUrl)

        // Auto-skip the promo stretches SponsorBlock knows about. Unlike
        // Pickwick (silent by design for a kid), the plan asks for a small
        // acknowledgement here — an unexplained jump in an adult's video reads
        // as a playback glitch.
        lifecycleScope.launch {
            while (isActive) {
                delay(SPONSOR_POLL_MS)
                // Same tick keeps the chapter chip current — one timer, two
                // position consumers.
                playbackState.value?.chapters?.takeIf { it.isNotEmpty() }?.let { chapters ->
                    player?.let { exo ->
                        currentChapter.value = io.pickwick.plus.data.YouTubeRepository
                            .Chapter.indexAt(chapters, exo.currentPosition)
                    }
                }
                // The common case is no segments at all (fetch failed, or a
                // clean video) — don't touch the player twice a second for it.
                if (sponsorSegments.isEmpty()) continue
                val exo = player ?: continue
                if (!exo.isPlaying) continue
                val pos = exo.currentPosition
                io.pickwick.plus.data.SponsorBlock.segmentToSkip(pos, sponsorSegments)
                    ?.let {
                        exo.seekTo(it.endMs)
                        skipNotice.value = skipNotice.value + 1
                        android.util.Log.i(
                            TAG, "sponsorblock: skipped ${it.startMs}..${it.endMs}"
                        )
                    }
            }
        }

        // Persist progress every 5s for the activity's whole life, background
        // included: playback keeps running behind the lock screen (ListenService),
        // so a loop gated on STARTED would leave a long background listen
        // entirely unsaved — the process being reclaimed (or the user swiping
        // the app away) then rewound to wherever the screen turned off. Ticking
        // through the background bounds any loss to one interval; the redundant
        // tick over onStop's inline save is a harmless same-value write.
        lifecycleScope.launch {
            while (isActive) {
                delay(SAVE_INTERVAL_MS)
                saveProgress()
            }
        }
    }

    /** The "Skipped sponsor" flash — the only visible sign the skip happened. */
    @androidx.compose.runtime.Composable
    private fun androidx.compose.foundation.layout.BoxScope.SkipNotice() {
        val token by skipNotice
        if (token == 0) return
        // Keyed on the token: a second skip restarts the hide timer.
        LaunchedEffect(token) {
            delay(SKIP_NOTICE_MS)
            if (skipNotice.value == token) skipNotice.value = 0
        }
        Surface(
            color = Color(0xCC000000),
            contentColor = Color.White,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp)
        ) {
            Text(
                "Skipped sponsor",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
            )
        }
    }

    /** Height cap for the next resolve: the per-video override, else the
     *  sticky per-network default. */
    private fun currentCap(): Int = overrideHeight ?: settings.qualityCap(isMetered())

    private fun isMetered(): Boolean =
        (getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
            as android.net.ConnectivityManager).isActiveNetworkMetered

    /**
     * Switches quality mid-play: re-resolve under the new cap (stream URLs are
     * per-height, so this is necessarily a fetch), then swap the source at the
     * same position. [height] null returns to Auto.
     * A failed re-resolve keeps the current streams playing: changing quality
     * must never be able to kill a working playback.
     */
    private fun applyQuality(height: Int?) {
        overrideHeight = height
        val url = currentPageUrl ?: return
        val exo = player ?: return
        val pb = playbackState.value ?: return
        // Local downloads are one fixed file; nothing to pick.
        if (!pb.videoUrl.startsWith("http")) return
        val position = exo.currentPosition
        val wasPlaying = exo.playWhenReady
        resolveJob = lifecycleScope.launch {
            val newPb = runCatching { repo.resolvePlayback(url, currentCap()) }
                .getOrElse { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    android.util.Log.w(TAG, "quality re-resolve failed", e)
                    return@launch
                }
            if (newPb.videoUrl == pb.videoUrl) return@launch
            playbackState.value = newPb
            subtitleTracks = newPb.subtitles
            videoJoining.value = false
            updateBackgroundVideoSelection()
            exo.setMediaSource(buildMediaSource(newPb), position)
            exo.prepare()
            applySpeed()
            applyCaptionsPreference()
            exo.playWhenReady = wasPlaying && (!isTv || lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            android.util.Log.i(
                TAG, "quality: ${newPb.selectedHeight}p (override=$height)"
            )
        }
    }

    /**
     * The dialogs the chrome chips open. The chips themselves are Views in
     * the PlayerView's overlay (see [playerView]); only the dialogs are
     * Compose, and a dialog is its own window with its own focus, so the
     * View/Compose split costs nothing there.
     */
    @androidx.compose.runtime.Composable
    private fun PlayerChrome(playback: YouTubeRepository.Playback?) {
        val chapters = playback?.chapters.orEmpty()
        val chapterIndex by currentChapter
        val quality by qualityOpen
        val chaptersShown by chaptersOpen

        if (quality && playback != null) {
            QualityDialog(playback, onDismiss = { closeDialog(qualityOpen) })
        }
        if (chaptersShown && chapters.isNotEmpty()) {
            ChapterDialog(
                chapters = chapters,
                currentIndex = chapterIndex,
                onPick = { chapter ->
                    closeDialog(chaptersOpen)
                    player?.seekTo(chapter.startMs)
                },
                onDismiss = { closeDialog(chaptersOpen) }
            )
        }
    }

    /**
     * Closes a chip dialog and, on TV, brings the controller back: its hide
     * timer kept running under the dialog, so the chrome — and with it the
     * only focus the remote had — is usually gone by the time the dialog
     * closes. Re-showing it puts focus on play/pause instead of nowhere.
     */
    private fun closeDialog(flag: androidx.compose.runtime.MutableState<Boolean>) {
        flag.value = false
        if (isTv) playerView?.showController()
    }

    /**
     * Builds the two chrome chips into the PlayerView's controller: quality
     * at the top end, current chapter at the top start. Plain TextViews with a
     * focus-aware background — focusable and clickable so a D-pad lands on
     * them and OK opens the dialog, exactly like the controller's own buttons.
     */
    private fun installChips(view: PlayerView) {
        // Into the controller itself, not PlayerView's overlay frame: the
        // controller (with its 60% dim) is stacked above the overlay, so chips
        // there were dimmed and its background swallowed their taps.
        val overlay = view.findViewById<FrameLayout>(androidx.media3.ui.R.id.exo_controller)
            ?: return
        val density = resources.displayMetrics.density
        fun chip(gravity: Int, onClick: () -> Unit) = TextView(view.context).apply {
            setBackgroundResource(io.pickwick.plus.R.drawable.player_chip_bg)
            setTextColor(android.graphics.Color.WHITE)
            // labelLarge (14sp), with the same lift the Compose type scale
            // gets on TV.
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 15.7f else 14f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            val h = (12 * density).toInt()
            val v = (8 * density).toInt()
            setPadding(h, v, h, v)
            isFocusable = true
            isClickable = true
            visibility = View.GONE
            setOnClickListener { onClick() }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                gravity
            ).apply { setMargins(h, h, h, h) }
        }
        qualityChip = chip(Gravity.TOP or Gravity.END) { qualityOpen.value = true }
        chapterChip = chip(Gravity.TOP or Gravity.START) { chaptersOpen.value = true }
            .apply {
                // A chapter title is shown whole, wrapped over as many lines
                // as it takes, but never wider than the left half of the
                // frame: the quality chip owns the right corner.
                maxWidth = (resources.displayMetrics.widthPixels * 0.5f).toInt()
            }
        overlay.addView(chapterChip)
        overlay.addView(qualityChip)
    }

    /**
     * Text and visibility for both chips from the current playback: shown only
     * while the controller is, quality only for network streams with a
     * choice, chapter only when the video has chapters.
     */
    private fun syncChips(
        playback: YouTubeRepository.Playback?,
        chapterIndex: Int = currentChapter.value
    ) {
        val quality = qualityChip ?: return
        val chapter = chapterChip ?: return
        val showQuality = controllerShown && playback != null &&
            playback.videoUrl.startsWith("http") && playback.availableHeights.isNotEmpty()
        quality.text = when {
            playback == null -> ""
            playback.selectedHeight > 0 -> "${playback.selectedHeight}p"
            else -> "Auto"
        }
        quality.visibility = if (showQuality) View.VISIBLE else View.GONE
        val chapters = playback?.chapters.orEmpty()
        chapter.text = chapters.getOrNull(chapterIndex)?.title ?: "Chapters"
        chapter.visibility =
            if (controllerShown && chapters.isNotEmpty()) View.VISIBLE else View.GONE
    }

    /**
     * TV remote handling the stock PlayerView can't do for itself. media3
     * routes keys through PlayerView.dispatchKeyEvent only while a View
     * inside it has focus — and once the controller auto-hides, its focused
     * button goes GONE and nothing inside the player holds focus, so the next
     * D-pad press reached nobody: the remote went dead until something
     * happened to refocus the view. Two rules restore the TV idiom:
     * a navigation or media key with the controller hidden shows it (focus
     * lands on play/pause, as media3 does on show); BACK with the controller
     * showing hides it instead of leaving the video. Phones are untouched.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val view = playerView
        if (!isTv || view == null) return super.dispatchKeyEvent(event)
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                view.isControllerFullyVisible
            ) {
                view.hideController()
                swallowBackUp = true
                return true
            }
            if (event.action == KeyEvent.ACTION_UP && swallowBackUp) {
                swallowBackUp = false
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        if (view.isControllerFullyVisible) return super.dispatchKeyEvent(event)
        val isNav = when (code) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_MENU -> true
            else -> false
        }
        if (isNav) {
            // Consume both halves: the UP of the press that surfaced the
            // controller must not also "click" whatever just took focus.
            if (event.action == KeyEvent.ACTION_DOWN) view.showController()
            return true
        }
        // Play/pause, seek keys on the remote work with the chrome hidden,
        // the same way PlayerView would forward them if it had focus.
        if (event.action == KeyEvent.ACTION_DOWN && view.dispatchMediaKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * This video's quality (Auto + every height on offer) over the sticky
     * per-network defaults — one dialog for both, so the difference between
     * "this video" and "from now on" stays visible instead of a hidden mode.
     */
    @androidx.compose.runtime.Composable
    private fun QualityDialog(
        playback: YouTubeRepository.Playback,
        onDismiss: () -> Unit
    ) {
        val metered = isMetered()
        // Prefs aren't observable; mirrored into state so rows update in place.
        var wifiCap by androidx.compose.runtime.remember {
            mutableStateOf(settings.qualityWifi)
        }
        var meteredCap by androidx.compose.runtime.remember {
            mutableStateOf(settings.qualityMetered)
        }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Quality") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    QualityRow(
                        label = "Auto (${settings.qualityCap(metered)}p on " +
                            (if (metered) "mobile data" else "Wi-Fi") + ")",
                        selected = overrideHeight == null,
                        onClick = {
                            onDismiss()
                            if (overrideHeight != null) applyQuality(null)
                        }
                    )
                    playback.availableHeights.forEach { height ->
                        QualityRow(
                            label = "${height}p",
                            selected = overrideHeight == height,
                            onClick = {
                                onDismiss()
                                if (overrideHeight != height) applyQuality(height)
                            }
                        )
                    }
                    androidx.compose.material3.HorizontalDivider(
                        Modifier.padding(vertical = 12.dp)
                    )
                    Text(
                        "Defaults",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    QualityDefaultRow(
                        label = "Wi-Fi",
                        value = wifiCap,
                        onPick = {
                            wifiCap = it
                            settings.qualityWifi = it
                            // The default that currently applies changed and no
                            // override is pinned: take effect now, not next video.
                            if (overrideHeight == null && !metered) applyQuality(null)
                        }
                    )
                    QualityDefaultRow(
                        label = "Mobile data",
                        value = meteredCap,
                        onPick = {
                            meteredCap = it
                            settings.qualityMetered = it
                            if (overrideHeight == null && metered) applyQuality(null)
                        }
                    )
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = onDismiss) { Text("Close") }
            }
        )
    }

    @androidx.compose.runtime.Composable
    private fun QualityRow(label: String, selected: Boolean, onClick: () -> Unit) {
        Row(
            Modifier
                .fillMaxWidth()
                .dpadFocusHighlight()
                .clickable(onClick = onClick)
                .padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // onClick = null: the row is the one focus stop. A clickable radio
            // is a second focusable per row, so a D-pad needed two presses to
            // move down one line.
            androidx.compose.material3.RadioButton(selected = selected, onClick = null)
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(start = 8.dp)
            )
        }
    }

    /** One sticky default: the label, its current cap, and a picker menu. */
    @androidx.compose.runtime.Composable
    private fun QualityDefaultRow(label: String, value: Int, onPick: (Int) -> Unit) {
        var open by androidx.compose.runtime.remember { mutableStateOf(false) }
        Row(
            Modifier
                .fillMaxWidth()
                .dpadFocusHighlight()
                .clickable { open = true }
                .padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f)
            )
            Text(
                "${value}p",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary
            )
            androidx.compose.material3.DropdownMenu(
                expanded = open,
                onDismissRequest = { open = false }
            ) {
                io.pickwick.plus.data.PlayerSettings.QUALITIES.forEach { q ->
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text("${q}p") },
                        onClick = {
                            open = false
                            onPick(q)
                        }
                    )
                }
            }
        }
    }

    /** The chapter list; the current one is highlighted, a tap seeks to one. */
    @androidx.compose.runtime.Composable
    private fun ChapterDialog(
        chapters: List<YouTubeRepository.Chapter>,
        currentIndex: Int,
        onPick: (YouTubeRepository.Chapter) -> Unit,
        onDismiss: () -> Unit
    ) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Chapters") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    chapters.forEachIndexed { index, chapter ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .dpadFocusHighlight()
                                .clickable { onPick(chapter) }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                formatDuration(chapter.startMs / 1000),
                                style = MaterialTheme.typography.labelMedium,
                                color = if (index == currentIndex) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.widthIn(min = 56.dp)
                            )
                            Text(
                                chapter.title,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (index == currentIndex) {
                                    FontWeight.SemiBold
                                } else {
                                    FontWeight.Normal
                                }
                                // No line cap: a chapter title is the whole
                                // reason to open this list, so it wraps to
                                // however many lines it needs.
                            )
                        }
                    }
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = onDismiss) { Text("Close") }
            }
        )
    }

    /**
     * Applies the sticky captions choice to the player: text track enabled or
     * not, preferring the chosen language, then the device's, then whatever
     * this video offers.
     */
    private fun applyCaptionsPreference() {
        val exo = player ?: return
        val languages = io.pickwick.plus.data.PlayerSettings.preferredLanguages(
            settings.captionsLanguage,
            subtitleTracks.map { it.languageTag },
            java.util.Locale.getDefault().language
        )
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(
                androidx.media3.common.C.TRACK_TYPE_TEXT, languages == null
            )
            .apply { if (languages != null) setPreferredTextLanguages(*languages.toTypedArray()) }
            .build()
        android.util.Log.i(TAG, "captions: ${languages ?: "off"}")
    }

    private fun applySpeed() {
        val exo = player ?: return
        exo.playbackParameters = androidx.media3.common.PlaybackParameters(settings.speed)
        android.util.Log.i(TAG, "speed: ${settings.speed}")
    }

    /**
     * Position is read here (ExoPlayer is main-thread only) but written on IO:
     * WatchHistoryStore.save uses commit() on purpose (crash-safety), and its
     * fsync would otherwise stall the UI thread on every tick.
     */
    private fun saveProgress() {
        val exo = player ?: return
        val url = currentPageUrl ?: return
        val pos = exo.currentPosition
        val dur = exo.duration
        if (dur <= 0) return
        lifecycleScope.launch(Dispatchers.IO) { history.save(url, pos, dur) }
    }

    private fun play(pageUrl: String) {
        resolveJob = lifecycleScope.launch {
            playbackDataSourceFactory = kotlinx.coroutines.withContext(Dispatchers.IO) {
                io.pickwick.plus.data.PlaybackCache.factory(this@PlayerActivity)
            }
            playbackState.value = null
            errorState.value = null
            // A finished download plays from disk, unconditionally — not just
            // offline. Local is strictly better than the network when both are
            // available, and always preferring it means flight mode is not a
            // special code path. Files are existence-checked by localPlayback;
            // anything short of a complete download falls through to resolve.
            val videoId = io.pickwick.plus.data.SponsorBlock.videoIdOf(pageUrl)
            val local = videoId?.let {
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    io.pickwick.plus.data.DownloadStore(this@PlayerActivity).localPlayback(it)
                }
            }
            val pb = local ?: runCatching { repo.resolvePlayback(pageUrl, currentCap()) }
                .getOrElse { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    errorState.value = e.message ?: e.javaClass.simpleName
                    // A resolve that fails after onStop already started the
                    // service (resolveJob was active) leaves nothing to play:
                    // release the foreground service instead of pinning a
                    // stale notification forever.
                    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        stopListenService()
                    }
                    return@launch
                }
            playbackState.value = pb
            everPlayed.value = true
            // External launches (tapped link, share sheet) never pass through
            // the board's play path, so Continue Watching would not know the
            // video existed. Record a minimal snapshot — recordIfAbsent, so a
            // richer board/search snapshot of the same video is never
            // overwritten by this thinner one. The thumbnail is derivable
            // from the id alone.
            if (intent.getStringExtra(EXTRA_VIDEO_URL) == null) {
                videoId?.let { vid ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        io.pickwick.plus.data.ContinueWatchingStore(this@PlayerActivity)
                            .recordIfAbsent(
                                io.pickwick.plus.data.Video.minimal(
                                    vid, pb.title.ifBlank { intentTitle.orEmpty() }
                                ).copy(url = pageUrl)
                            )
                    }
                }
            }
            attachSources(pb)
        }
        // Off the playback critical path on purpose: a slow or down SponsorBlock
        // server costs nothing but unskipped sponsors, so this runs in its own
        // coroutine and swallows every failure.
        sponsorSegments = emptyList()
        if (intent.getBooleanExtra(EXTRA_NO_SPONSORBLOCK, false)) {
            android.util.Log.i(TAG, "sponsorblock: disabled for this card's plays")
            return
        }
        io.pickwick.plus.data.SponsorBlock.videoIdOf(pageUrl)?.let { videoId ->
            lifecycleScope.launch(Dispatchers.IO) {
                val segments = io.pickwick.plus.data.SponsorBlock.segmentsFor(videoId)
                if (isActive) {
                    sponsorSegments = segments
                    android.util.Log.i(TAG, "sponsorblock: ${segments.size} segment(s) for $videoId")
                }
            }
        }
    }

    /**
     * The media source for [pb]: merged video+audio, or a muxed stream.
     * Keep this source attached across screen-off/on so audio stays buffered.
     */
    private fun buildMediaSource(
        pb: YouTubeRepository.Playback
    ): androidx.media3.exoplayer.source.MediaSource {
        // Android 13+ builds the lock-screen/QS media controls from the
        // session's metadata, so the title must ride on the MediaItem itself.
        val mediaMetadata = androidx.media3.common.MediaMetadata.Builder()
            .setTitle(pb.title.ifBlank { intentTitle.orEmpty() })
            .build()
        // DefaultDataSource: http for streams, file/content for anything local
        // later. Wrapped so googlevideo streams fetch in range-parameter
        // chunks — see ChunkedStreamDataSource for why this is the single
        // biggest playback-reliability win.
        val factory = playbackDataSourceFactory
        fun progressive(url: String) =
            androidx.media3.exoplayer.source.ProgressiveMediaSource
                .Factory(factory).createMediaSource(
                    MediaItem.Builder().setUri(url)
                        .setMediaMetadata(mediaMetadata).build()
                )
        // Subtitles ride along as side-loaded tracks on the video item;
        // DefaultMediaSourceFactory parses them during extraction (the modern
        // pipeline — SingleSampleMediaSource is the legacy path media3 1.4+
        // refuses at play time).
        val subConfigs = pb.subtitles.map { sub ->
            MediaItem.SubtitleConfiguration
                .Builder(android.net.Uri.parse(sub.url))
                .setMimeType(sub.mimeType)
                .setLanguage(sub.languageTag.ifBlank { null })
                .setLabel(sub.name.ifBlank { null })
                .build()
        }
        val video = androidx.media3.exoplayer.source.DefaultMediaSourceFactory(factory)
            .createMediaSource(
                MediaItem.Builder()
                    .setUri(pb.videoUrl)
                    .setMediaMetadata(mediaMetadata)
                    .setSubtitleConfigurations(subConfigs)
                    .build()
            )
        // HD: separate video+audio merged in the player (NewPipe-style).
        return if (pb.audioUrl != null) {
            androidx.media3.exoplayer.source.MergingMediaSource(
                // Audio leads selection and discontinuities; adding video must
                // not replace the retained audio SampleStream or its buffer.
                progressive(pb.audioUrl), video
            )
        } else video
    }

    /** Change video selection without replacing or seeking the audio source. */
    private fun updateBackgroundVideoSelection() {
        val exo = player ?: return
        val disable = !isTv && !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        if (disable == videoDisabledInBackground) return
        videoJoining.value = !disable && exo.playbackState != Player.STATE_ENDED &&
            playbackState.value != null
        videoDisabledInBackground = disable
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, disable)
            .build()
        android.util.Log.i(TAG, "background video disabled=$disable position=${exo.currentPosition}")
    }

    /** Hands the resolved streams to the (single, reused) player. */
    private fun attachSources(pb: YouTubeRepository.Playback) {
        val exo = player ?: return
        videoJoining.value = false
        updateBackgroundVideoSelection()
        exo.setMediaSource(buildMediaSource(pb))
        subtitleTracks = pb.subtitles
        exo.prepare()
        // After prepare, before play: the sticky choices must be in force from
        // the first frame, not applied a beat later. Both are set on the player
        // (not the media item), so they survive a re-prepare — but a fresh
        // video's track list is new, so the language preference is re-ranked.
        applySpeed()
        applyCaptionsPreference()
        if (restoredPositionMs > 0) {
            exo.seekTo(restoredPositionMs)
            restoredPositionMs = 0L
        }
        // The foreground service starts here, while the activity is (almost
        // always) still in front — a foreground start is unconditionally
        // allowed and lands immediately. It used to start at onStop instead,
        // and that background start raced the Android 12+ grace window: the
        // watchdog killed the app with ForegroundServiceDidNotStartInTimeException
        // whenever onStartCommand didn't run in time after the screen went
        // off. Now screen-off has no service work to do at all; the session
        // and notification already exist. (A resolve that lands after
        // backgrounding still starts from back here — the one remaining
        // grace-window path, hence the runCatching.)
        runCatching { startListenService() }
            .onFailure { android.util.Log.w(TAG, "listen service start failed", it) }
        // A resolve may finish AFTER TV Home was pressed. Never let that
        // asynchronous completion restart playback behind the launcher.
        exo.playWhenReady = !isTv || lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    }

    /** The canonical watch URL carried by an external VIEW/SEND intent, or null. */
    private fun watchUrlFromIntent(intent: android.content.Intent): String? {
        val raw = when (intent.action) {
            android.content.Intent.ACTION_VIEW -> intent.dataString
            android.content.Intent.ACTION_SEND ->
                intent.getStringExtra(android.content.Intent.EXTRA_TEXT)
            else -> null
        } ?: return null
        return YouTubeRepository.watchUrlIn(raw)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        player?.currentPosition?.takeIf { it > 0 }?.let {
            outState.putLong(KEY_PLAYBACK_POSITION, it)
        }
    }

    /**
     * If the app relocked while backgrounded and this (still-alive) activity
     * is what the task resume puts back on screen, hand off to MainActivity —
     * the only host of the lock gate — and die. True when the redirect fired.
     */
    private fun relockedRedirect(): Boolean {
        val lockPending = isTelevision(this) && AppLock.locked.value
        // Same hole for the profile gate: a task resume on a fresh process
        // can land here with MainActivity's gate never composing. External
        // link/share plays are exempt — they carry their own video and
        // demanding a profile pick for a tapped link would be hostile.
        val external = intent?.action == android.content.Intent.ACTION_VIEW ||
            intent?.action == android.content.Intent.ACTION_SEND
        val gatePending = ProfileGate.pending.value && !external
        if (!lockPending && !gatePending) return false
        startActivity(android.content.Intent(this, MainActivity::class.java))
        finish()
        return true
    }

    override fun onStart() {
        super.onStart()
        // onCreate's guard misses task resume: this activity survived the
        // backgrounding that relocked the app, so onCreate never re-ran.
        // Runs on every foreground pass — two cheap reads that are a no-op on
        // phones and while unlocked, so the normal path is undisturbed.
        if (relockedRedirect()) return
    }

    override fun onResume() {
        super.onResume()
        // The service is NOT stopped here: it runs for the whole playback
        // session (started in attachSources, stopped in onDestroy), so
        // foreground/background flips never start a foreground service from
        // the background — the dance that kept tripping the FGS watchdog.
        // Restart it only if it's actually gone: the notification swiped away
        // while paused (its stopSelf), or a start that failed backgrounded.
        if (playbackState.value != null && !ListenService.running) {
            runCatching { startListenService() }
                .onFailure { android.util.Log.w(TAG, "listen service start failed", it) }
        }
        updateBackgroundVideoSelection()
    }

    override fun onPause() {
        if (isTv) {
            player?.pause()
            stopListenService()
            android.util.Log.i(TAG, "TV background: paused at ${player?.currentPosition}")
        }
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        // Leaving while playing (or about to play — still resolving/buffering)
        // keeps the sound going (screen off, or another app on top) — Pickwick
        // gated this behind a family setting; Pickwick+ always allows it.
        // Finishing (back pressed) is the user saying done. Gating on isPlaying
        // alone would miss the resolve/buffer window: leaving right after
        // launch, before the first frame of audio, would background with no
        // service and no way to recover — attachSources covers the case where
        // the resolve finishes after this point.
        val exo = player
        val exitPositionMs = exo?.currentPosition ?: 0L
        val exitDurationMs = exo?.duration ?: 0L
        // Also disable video when already paused: resuming from the lock-screen
        // notification must remain audio-only until the activity is visible.
        updateBackgroundVideoSelection()
        val stillGoing = !isTv && !isFinishing &&
            (exo?.isPlaying == true || exo?.playWhenReady == true || resolveJob?.isActive == true)
        if (stillGoing) {
            // The service normally already runs (started at attachSources
            // while foreground); this repair-start only fires if it died —
            // and that background start is the grace-window-dependent path,
            // hence the runCatching. A resolve still in flight starts it from
            // attachSources when it lands.
            if (!ListenService.running && resolveJob?.isActive != true) {
                runCatching { startListenService() }
                    .onFailure { android.util.Log.w(TAG, "listen service start failed", it) }
            }
        } else {
            player?.pause()
        }
        // Inline, not dispatched: lifecycleScope dies with the activity, and the
        // exit position is the one write that must not be dropped. Nothing is
        // animating by now, so the blocking commit is harmless.
        val url = currentPageUrl
        if (url != null && exitDurationMs > 0) {
            history.save(url, exitPositionMs, exitDurationMs)
        }
    }

    /**
     * Hands the (still activity-owned) player to the foreground service, which
     * wraps it in a MediaSession and a media notification and — once nothing
     * of ours is visible — is what keeps the process (and the audio) alive.
     * Started when playback attaches and kept for the whole session; the
     * player is not moved or copied.
     */
    private fun startListenService() {
        if (isTv) return
        val exo = player ?: return
        ListenService.title = playbackState.value?.title?.ifBlank { null }
            ?: intentTitle.orEmpty()
        ListenService.player = exo
        ListenService.start(this)
    }

    private fun stopListenService() {
        ListenService.stop(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        // Identity check first: a later PlayerActivity instance may already
        // have claimed the service for its own player by the time this
        // onDestroy runs, and detaching/stopping unconditionally would rip
        // that instance's session out from under it.
        if (ListenService.player === player) {
            // Order matters: the service must let go of the player before it
            // is released, or its notification updates touch a dead player.
            // stopService (inside stopListenService) is asynchronous — the
            // service's own onDestroy can run after player.release() below.
            // detachNow() does that detach synchronously, on the live instance
            // (if any) right now, so it is guaranteed to land before
            // release(). stopService still runs after, to actually tear the
            // service down.
            ListenService.detachNow()
            stopListenService()
            ListenService.player = null
        }
        player?.release()
        player = null
    }
}
