package io.pickwick.plus.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.pickwick.plus.data.DownloadStore
import io.pickwick.plus.data.Http
import io.pickwick.plus.data.StreamChunker
import io.pickwick.plus.data.Video
import io.pickwick.plus.data.YouTubeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.Request
import java.io.File
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Downloads videos to local storage for offline playback, one at a time, as a
 * dataSync foreground service — the download must survive the app leaving the
 * screen, and targetSdk 34 requires the typed service for that.
 *
 * Streams are resolved fresh at download time (extractor URLs expire in
 * hours) and fetched in 2 MB `range=` chunks via [StreamChunker] — the same
 * throttle-defeating trick playback uses; without it googlevideo caps a single
 * long request near realtime speed. HD arrives as separate video+audio files;
 * they are not muxed — [PlayerActivity] re-merges them with MergingMediaSource
 * exactly as it does for network streams.
 */
class DownloadService : Service() {

    companion object {
        private const val TAG = "PickwickPlus"
        private const val NOTIFICATION_ID = 42
        private const val CHANNEL_ID = "downloads"
        /** Same ceiling as playback: what you save is what you would have streamed. */
        private const val MAX_HEIGHT = 1080
        /**
         * Attempts per download, each with a fresh resolve and a resume from
         * the kept .part. Generous because the common failure here is a flaky
         * link (packet loss stalling a read until the timeout), not a video
         * that cannot be downloaded — and a resumed attempt costs only the
         * bytes still missing.
         */
        private const val ATTEMPTS = 4
        /**
         * Downloads running at once. Three because that is what the extractor
         * already allows concurrently (YouTubeRepository.interactiveFetches),
         * so a fourth worker would queue on the resolve anyway — and because
         * each download is itself a chain of 2 MB chunk requests, so a handful
         * in parallel fills a link that one alone leaves idle between chunks.
         */
        private const val MAX_CONCURRENT = 3
        /** First backoff; doubles per attempt (5s, 10s, 20s). */
        private const val RETRY_BASE_MS = 5_000L
        /**
         * Connectivity-return auto-retries per download before it waits for a
         * manual Resume — each already carries [ATTEMPTS] resolve attempts, so
         * this is a cap on sweeps, not requests.
         */
        private const val MAX_AUTO_RETRIES = 3

        private val queue = ConcurrentLinkedQueue<Video>()
        private val cancelled: MutableSet<String> =
            Collections.synchronizedSet(mutableSetOf<String>())

        /**
         * videoId → what a download is doing when no percent says it:
         * queued, contacting YouTube, or waiting to retry. Cleared once bytes
         * flow, so the row shows the percent from then on.
         */
        val phase = MutableStateFlow<Map<String, String>>(emptyMap())

        /** videoId → percent (0–100), for catalog rows and the shelf menu. */
        val progress = MutableStateFlow<Map<String, Int>>(emptyMap())

        /** Bumped on every catalog write so the downloads screen re-reads the store. */
        val catalogVersion = MutableStateFlow(0L)

        /**
         * Ids in flight right now (queue.poll() removed them). A set, not one
         * id: [MAX_CONCURRENT] downloads run at once.
         */
        private val active: MutableSet<String> =
            Collections.synchronizedSet(mutableSetOf<String>())

        /**
         * Ids this process is actually working on — queued or in flight. A
         * store entry reading DOWNLOADING but absent here is *stranded*: the
         * process was killed (or the service torn down) mid-download, and
         * nothing will ever advance it. The catalog needs that distinction, or
         * a dead entry looks identical to a live one and offers no way out.
         */
        val pending = MutableStateFlow<Set<String>>(emptySet())

        /**
         * Failed videos waiting out a backoff before going back on the queue
         * (see deferRetry). Still pending — the row reads "retrying", not
         * stranded — but holding no worker.
         */
        private val deferred: MutableSet<String> =
            Collections.synchronizedSet(mutableSetOf<String>())

        /** Failed tries so far per video, across deferred retries. */
        private val attempts = java.util.concurrent.ConcurrentHashMap<String, Int>()

        private fun refreshPending() {
            // Synchronized as a whole: with several workers finishing at once,
            // an unguarded recompute-then-assign can land a stale set last and
            // leave a finished download looking pending forever.
            synchronized(active) {
                pending.value = (queue.map { it.id } + active.toList() + deferred.toList()).toSet()
            }
        }

        /**
         * Store writes (and the recursive file delete in [cancel]) happen off
         * the main thread — both entry points are Compose click handlers.
         * Single-width: the auto-retry sweep and a manual tap can target the
         * same video at once, and serializing makes enqueue's already-queued
         * check atomic against other enqueues. Process-wide like the rest of
         * the companion state.
         */
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        private val storeScope =
            CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

        /**
         * Queues a download. A video already downloading or downloaded is a
         * no-op — re-tapping Download must not truncate files a playback may
         * be reading. A FAILED entry re-queues (this is Retry), as does a
         * DOWNLOADING entry that is neither queued nor active — that state is
         * a stranded write from a killed process, not a live download.
         *
         * [audioOnly] null keeps whatever the existing entry asked for (the
         * auto-retry sweep and Resume); a fresh download defaults to full.
         */
        fun enqueue(
            context: Context,
            video: Video,
            auto: Boolean = false,
            audioOnly: Boolean? = null
        ) {
            if (video.id in active || queue.any { it.id == video.id }) return
            val appContext = context.applicationContext
            storeScope.launch {
                // Re-checked on the single-width lane: two racing calls (a
                // manual tap and the auto-retry sweep) both pass the cheap
                // check above; only the first through here may queue.
                if (video.id in active || queue.any { it.id == video.id }) return@launch
                val store = DownloadStore(appContext)
                val existing = store.get(video.id)
                if (existing?.status == DownloadStore.STATUS_DONE) return@launch
                cancelled.remove(video.id)
                // A manual Resume/Retry on a row waiting out its backoff runs
                // it now, with a fresh retry budget; the timer then no-ops.
                deferred.remove(video.id)
                if (!auto) attempts.remove(video.id)
                val wantAudioOnly = audioOnly ?: existing?.audioOnly ?: false
                // Switching to audio-only mid-download: the kept video .part
                // will never be finished — drop it rather than strand bytes.
                if (wantAudioOnly && existing?.audioOnly == false) {
                    File(store.dirFor(video.id), "video.part").delete()
                }
                // A resume/retry keeps the existing entry — notably its
                // videoClen/audioClen encode pins, which are what let the kept
                // .part files resume instead of restarting from zero. A manual
                // tap resets the auto-retry budget; an automatic one spends it.
                store.save(
                    existing?.copy(
                        status = DownloadStore.STATUS_DOWNLOADING,
                        error = null,
                        autoRetries = if (auto) existing.autoRetries + 1 else 0,
                        audioOnly = wantAudioOnly
                    ) ?: DownloadStore.Entry(
                        video = video,
                        status = DownloadStore.STATUS_DOWNLOADING,
                        savedAtMs = System.currentTimeMillis(),
                        totalBytes = 0,
                        hasAudio = false,
                        audioOnly = wantAudioOnly
                    )
                )
                catalogVersion.update { it + 1 }
                phase.update { it + (video.id to "Queued") }
                queue.add(video)
                refreshPending()
                runCatching {
                    ContextCompat.startForegroundService(
                        appContext, Intent(appContext, DownloadService::class.java)
                    )
                }.onFailure { e ->
                    // A dataSync FGS may not start from the deep background
                    // (an auto-retry firing there). Roll the queue back so the
                    // row reads stranded/failed — resumable — instead of
                    // looking live with nothing behind it.
                    android.util.Log.w(TAG, "cannot start download service now", e)
                    queue.removeAll { it.id == video.id }
                    phase.update { it - video.id }
                    refreshPending()
                }
            }
        }

        /**
         * Re-queues every download nothing is working on: FAILED entries with
         * transient errors and auto-retry budget left, and stranded
         * DOWNLOADING entries (process killed mid-download). Called by
         * [DownloadRetryWorker] when connectivity returns and on app open.
         */
        fun resumeInterrupted(context: Context) {
            val appContext = context.applicationContext
            storeScope.launch { resumeInterruptedBlocking(appContext) }
        }

        private fun resumeInterruptedBlocking(context: Context) {
            val store = DownloadStore(context)
            val live = pending.value
            store.all().forEach { entry ->
                val worthRetrying = when {
                    entry.video.id in live -> false
                    entry.status == DownloadStore.STATUS_DOWNLOADING -> true
                    entry.status == DownloadStore.STATUS_FAILED ->
                        isTransientDownloadError(entry.error) &&
                            entry.autoRetries < MAX_AUTO_RETRIES
                    else -> false
                }
                if (worthRetrying) {
                    android.util.Log.i(TAG, "auto-resuming download ${entry.video.id}")
                    enqueue(context, entry.video, auto = true)
                }
            }
        }

        /**
         * Aborts an in-flight (or queued) download. The store entry and any
         * partial files go with it — cancel *is* delete for an unfinished
         * download; there is no paused state to resume.
         */
        fun cancel(context: Context, videoId: String) {
            // The in-memory flags flip synchronously so an in-flight worker
            // stops promptly; the store delete (which unlinks possibly huge
            // partial files) goes to the IO lane.
            cancelled.add(videoId)
            queue.removeAll { it.id == videoId }
            deferred.remove(videoId)
            attempts.remove(videoId)
            phase.update { it - videoId }
            refreshPending()
            val appContext = context.applicationContext
            storeScope.launch {
                DownloadStore(appContext).delete(videoId)
                progress.update { it - videoId }
                catalogVersion.update { it + 1 }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Guards [liveWorkers] and the spawn/stop decisions around it. */
    private val poolLock = Any()
    /** Workers currently alive; 0 means nothing is draining the queue. */
    private var liveWorkers = 0
    /** Newest start id, so stopSelf can't kill a start that just arrived. */
    @Volatile
    private var lastStartId = 0
    /** Titles of in-flight downloads, for the aggregate notification. */
    private val activeTitles = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * Doze cuts CPU and network for foreground services too — "background run
     * enabled" exempts the app from app-standby, not from Doze's radio cuts.
     * Playback survives because ExoPlayer holds WAKE_MODE_NETWORK; a download
     * has no player, so it must hold the equivalent locks itself or die with
     * the screen off. Timed as a backstop against a leak; released in
     * onDestroy and when the queue drains.
     */
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    private fun acquireLocks() {
        if (wakeLock == null) {
            wakeLock = getSystemService(android.os.PowerManager::class.java)
                .newWakeLock(
                    android.os.PowerManager.PARTIAL_WAKE_LOCK, "PickwickPlus:download"
                )
                .apply { acquire(3 * 60 * 60 * 1000L) }
        }
        if (wifiLock == null) {
            wifiLock = applicationContext
                .getSystemService(android.net.wifi.WifiManager::class.java)
                .createWifiLock(
                    android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                    "PickwickPlus:download"
                )
                .apply { acquire() }
        }
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(
            CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW
        ).apply { description = "Saving videos for offline viewing" }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Foreground immediately — same reasoning as ListenService.
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, buildNotification("Downloading…", null),
            if (Build.VERSION.SDK_INT >= 29)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        )
        acquireLocks()
        lastStartId = startId
        ensureWorkers()
        return START_NOT_STICKY
    }

    private fun buildNotification(title: String, percent: Int?) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setOnlyAlertOnce(true)
            .apply {
                if (percent != null) setProgress(100, percent, false)
                else setProgress(0, 0, true)
            }
            .build()

    private fun notify(title: String, percent: Int?) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(title, percent))
    }

    /**
     * One notification for the whole queue: with several downloads at once a
     * per-video title would just flicker between them. Shows the single title
     * when only one is running, a count otherwise, and averages the known
     * percentages so the bar still means something.
     */
    private fun notifyAggregate() {
        val titles = activeTitles.values.toList()
        val queued = queue.size
        val title = when {
            titles.isEmpty() -> "Downloading…"
            titles.size == 1 && queued == 0 -> "Downloading: ${titles.first()}"
            else -> {
                val n = titles.size + queued
                "Downloading $n videos"
            }
        }
        val percents = activeTitles.keys.mapNotNull { progress.value[it] }
        val percent = if (percents.isEmpty() || titles.isEmpty()) null
            else percents.sum() / titles.size
        notify(title, percent)
    }

    /**
     * Tops the worker pool back up to [MAX_CONCURRENT] whenever there is
     * queued work. Called on every start — i.e. every enqueue — because a
     * pool spawned once does not stay a pool: workers exit as soon as the
     * queue runs dry, so after a single download only one worker is left
     * alive and everything queued later runs behind it, one at a time.
     * Topping up on each enqueue is what actually makes downloads concurrent.
     *
     * Synchronized with [onWorkerDone] so the spawn decision and the
     * "everything is finished, stop the service" decision can never
     * interleave and strand a worker in a service that is shutting down.
     */
    private fun ensureWorkers() {
        synchronized(poolLock) { spawnLocked() }
    }

    /** Fills the pool from the queue. Caller must hold [poolLock]. */
    private fun spawnLocked() {
        // Spawning more workers than there are queued videos is harmless: the
        // surplus finds the queue empty and exits at once.
        while (liveWorkers < MAX_CONCURRENT && queue.isNotEmpty()) {
            liveWorkers++
            val store = DownloadStore(this)
            val repo = YouTubeRepository()
            scope.launch {
                try {
                    worker(store, repo)
                } finally {
                    onWorkerDone()
                }
            }
        }
    }

    /** Last worker out turns off the lights. */
    private fun onWorkerDone() {
        synchronized(poolLock) {
            liveWorkers--
            if (liveWorkers > 0) return
            // A video enqueued while the last worker was winding down: pick it
            // up here rather than stopping and waiting for the next start.
            if (queue.isNotEmpty()) {
                spawnLocked()
                return
            }
            // Videos waiting out a retry backoff come back via deferRetry,
            // which stops the service itself if they are the last work.
            if (deferred.isNotEmpty()) return
            refreshPending()
            releaseLocks()
            // By id: a start that arrived after this one makes it a no-op, so
            // a download queued during shutdown is not killed with the service.
            stopSelf(lastStartId)
        }
    }

    /** One worker: takes videos off the shared queue until it runs dry. */
    private suspend fun worker(store: DownloadStore, repo: YouTubeRepository) {
        while (true) {
            val video = queue.poll() ?: break
            if (video.id in cancelled) continue
            active.add(video.id)
            activeTitles[video.id] = video.title
            refreshPending()
            notifyAggregate()
            var retryLater = false
            try {
                downloadAttempt(store, repo, video)
                attempts.remove(video.id)
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Service teardown, not a download failure: the entry stays
                // DOWNLOADING in the store, and onDestroy's queue/active drain
                // is what demotes it to "Interrupted — long-press to resume".
                // Swallowing this here used to mark every in-flight download
                // FAILED and keep the loop polling inside a cancelled scope.
                throw e
            } catch (e: Exception) {
                val error = e.message ?: e.javaClass.simpleName
                val attempt = (attempts[video.id] ?: 0) + 1
                android.util.Log.w(TAG, "attempt $attempt failed: ${video.id}", e)
                // A cancel mid-flight deleted the entry on purpose; only a
                // real failure is worth recording (the catalog offers Retry
                // by re-tapping Download — enqueue accepts FAILED entries).
                if (video.id !in cancelled && attempt < ATTEMPTS &&
                    isTransientDownloadError(error)
                ) {
                    // Retry *later*, not in place: this slot goes to the next
                    // video now. Retrying in place held a slot through every
                    // backoff and stalled resolve — on a link where lookups
                    // time out, three bad videos froze the whole queue while
                    // the ones behind them would have downloaded fine.
                    attempts[video.id] = attempt
                    retryLater = true
                    deferRetry(video, attempt)
                } else if (video.id !in cancelled) {
                    attempts.remove(video.id)
                    android.util.Log.w(TAG, "download failed: ${video.id}", e)
                    store.get(video.id)?.let {
                        store.save(
                            it.copy(
                                status = DownloadStore.STATUS_FAILED,
                                error = error
                            )
                        )
                    }
                    // A transient failure retries by itself once the network
                    // is back (TODO D.1's missing piece); permanent ones wait
                    // for the user.
                    if (isTransientDownloadError(error)) {
                        DownloadRetryWorker.schedule(this)
                    }
                } else {
                    store.dirFor(video.id).deleteRecursively()
                }
            }
            active.remove(video.id)
            activeTitles.remove(video.id)
            refreshPending()
            // A deferred retry keeps its progress and "retrying" phase on the
            // row; everything else leaves the row to the store's state.
            if (!retryLater) {
                progress.update { it - video.id }
                phase.update { it - video.id }
            }
            catalogVersion.update { it + 1 }
            notifyAggregate()
        }
    }

    /**
     * Puts a failed video back at the *end* of the queue after a backoff,
     * without holding a worker meanwhile. Each retry is a fresh resolve: a
     * googlevideo URL that died mid-transfer is dead for good, but the video
     * isn't — new URLs serve the same bytes and [downloadUrl] resumes from
     * the kept `.part`, so the retry only fetches what's missing. Backoff,
     * not an immediate re-hammer: on a lossy link a retry a second later just
     * times out again.
     */
    private fun deferRetry(video: Video, attempt: Int) {
        val waitMs = RETRY_BASE_MS * (1L shl (attempt - 1))
        deferred.add(video.id)
        phase.update {
            it + (video.id to "Connection problem — retrying in ${waitMs / 1000}s " +
                "(try ${attempt + 1} of $ATTEMPTS)")
        }
        scope.launch {
            kotlinx.coroutines.delay(waitMs)
            // remove() false = a manual Resume/Retry already re-queued it, or
            // it was cancelled; either way this timer has nothing left to do.
            if (deferred.remove(video.id) && video.id !in cancelled) {
                phase.update { it + (video.id to "Queued") }
                queue.add(video)
                refreshPending()
                ensureWorkers()
            } else refreshPending()
            // The pool may have wound down to zero while this waited.
            synchronized(poolLock) {
                if (liveWorkers == 0 && queue.isEmpty() && deferred.isEmpty()) {
                    releaseLocks()
                    stopSelf(lastStartId)
                }
            }
        }
    }

    private suspend fun downloadAttempt(
        store: DownloadStore,
        repo: YouTubeRepository,
        video: Video
    ) {
        phase.update { it + (video.id to "Contacting YouTube…") }
        notifyAggregate()
        // Pin the resume to the streams the first resolve chose (by clen):
        // without this, a re-resolve under flaky-network client fallbacks can
        // return a different encode, and the kept .part bytes don't line up —
        // which surfaced as resumes restarting from zero.
        val prior = store.get(video.id)
        val pb = repo.resolvePlayback(
            video.url, MAX_HEIGHT,
            preferredVideoClen = prior?.videoClen?.takeIf { it > 0 },
            preferredAudioClen = prior?.audioClen?.takeIf { it > 0 },
            limiter = YouTubeRepository.downloadFetches,
            // The queue does the retrying (deferRetry), so a stalled lookup
            // gives its worker back after one try instead of three.
            retry = false
        )
        checkNotCancelled(video.id)
        // Audio-only needs a separate audio stream; a muxed-only video falls
        // back to the full file (still playable in the car, just bigger).
        val audioOnly = prior?.audioOnly == true && pb.audioUrl != null

        val dir = store.dirFor(video.id).apply { mkdirs() }
        // Sizes known up front (googlevideo URLs carry clen) make the percent
        // honest across both files; unknown sizes degrade to indeterminate.
        val videoLen = if (audioOnly) null else StreamChunker.clenOf(pb.videoUrl)
        val audioLen = pb.audioUrl?.let { StreamChunker.clenOf(it) }
        // Encode changed (pin unmatched — genuine re-encode, or the pinned
        // stream gone): the .part holds bytes of a different file. Restart it
        // rather than appending garbage, and record the new fingerprint.
        if (prior != null) {
            if (!audioOnly && prior.videoClen > 0 && videoLen != prior.videoClen) {
                android.util.Log.i(TAG, "video encode changed for ${video.id} — restarting file")
                File(dir, "video.part").delete()
            }
            if (prior.audioClen > 0 && audioLen != prior.audioClen) {
                android.util.Log.i(TAG, "audio encode changed for ${video.id} — restarting file")
                File(dir, "audio.part").delete()
            }
            if (prior.videoClen != (videoLen ?: -1) || prior.audioClen != (audioLen ?: -1)) {
                store.save(prior.copy(
                    status = DownloadStore.STATUS_DOWNLOADING,
                    videoClen = videoLen ?: -1,
                    audioClen = audioLen ?: -1
                ))
            }
        }
        val totalKnown = when {
            audioOnly -> audioLen
            videoLen != null && (pb.audioUrl == null || audioLen != null) ->
                videoLen + (audioLen ?: 0)
            else -> null
        }
        var written = 0L
        val onBytes: (Long) -> Unit = { n ->
            if (written == 0L) phase.update { it - video.id }
            written += n
            if (totalKnown != null && totalKnown > 0) {
                val pct = ((written * 100) / totalKnown).toInt().coerceIn(0, 100)
                if (progress.value[video.id] != pct) {
                    progress.update { it + (video.id to pct) }
                    notifyAggregate()
                }
            }
        }

        // Partial files download under temp names; only a completed pair is
        // renamed into place, so localPlayback can trust any file it finds.
        val videoTmp = File(dir, "video.part")
        val audioTmp = File(dir, "audio.part")
        if (!audioOnly) downloadUrl(pb.videoUrl, videoTmp, video.id, onBytes)
        pb.audioUrl?.let { downloadUrl(it, audioTmp, video.id, onBytes) }
        // Thumbnail too — the catalog must render offline. Best-effort: a
        // missing thumb is a grey cell, not a failed download. Skipped when a
        // previous attempt already saved it — the retry loop must not refetch.
        video.thumbnailUrl?.takeIf { !store.thumbFile(video.id).exists() }?.let { url ->
            runCatching {
                Http.client.newCall(Request.Builder().url(url).build()).execute()
                    .use { resp ->
                        if (resp.isSuccessful) {
                            store.thumbFile(video.id).outputStream().use { out ->
                                resp.body?.byteStream()?.copyTo(out)
                            }
                        }
                    }
            }
        }
        checkNotCancelled(video.id)

        if (!audioOnly) check(videoTmp.renameTo(store.videoFile(video.id))) { "rename failed" }
        val hasAudio = pb.audioUrl != null
        if (hasAudio) check(audioTmp.renameTo(store.audioFile(video.id))) { "rename failed" }
        store.save(
            DownloadStore.Entry(
                video = video,
                status = DownloadStore.STATUS_DONE,
                savedAtMs = System.currentTimeMillis(),
                totalBytes = store.videoFile(video.id).length() +
                    store.audioFile(video.id).length(),
                hasAudio = hasAudio,
                audioOnly = audioOnly
            )
        )
        android.util.Log.i(TAG, "downloaded ${video.id} (${written / 1024 / 1024} MB)")
    }

    private fun checkNotCancelled(videoId: String) {
        if (videoId in cancelled) throw InterruptedException("cancelled")
    }

    /**
     * Fetches [url] into [dest]. googlevideo URLs with a known length download
     * as 2 MB `range=` chunks (full speed); anything else is one plain GET.
     *
     * Resumable: a failed attempt keeps its `.part` file, and with a known
     * length a retry appends from wherever it stopped rather than starting
     * over. The retry's URL is a fresh resolve, but for a given itag the bytes
     * are the same encode, so offsets carry across URLs. A `.part` *longer*
     * than the new clen means the encode actually changed (rare) — only then
     * does the download restart from zero.
     */
    private fun downloadUrl(url: String, dest: File, videoId: String, onBytes: (Long) -> Unit) {
        val clen = if (StreamChunker.isGoogleVideo(Uri.parse(url).host))
            StreamChunker.clenOf(url) else null
        if (clen == null) {
            // Unknown length: no way to trust a partial file, restart.
            dest.outputStream().use { out -> fetchInto(url, out, videoId, onBytes) }
            return
        }
        val have = dest.length().takeIf { it in 1..clen } ?: 0L
        if (have > 0) {
            android.util.Log.i(TAG, "resuming ${dest.name} for $videoId: $have/$clen bytes kept")
            onBytes(have) // already-saved bytes count toward the percent
        }
        if (have == clen) return
        java.io.FileOutputStream(dest, /* append = */ have > 0).use { out ->
            var pos = have
            var rn = 0L
            while (pos < clen) {
                checkNotCancelled(videoId)
                val end = (pos + StreamChunker.CHUNK_BYTES).coerceAtMost(clen) - 1
                val got = fetchInto(StreamChunker.chunkUrl(url, pos, end, rn++), out, videoId, onBytes)
                // An empty chunk means the URL died (expired), not throttled.
                check(got > 0) { "empty chunk at $pos" }
                pos += got
            }
        }
    }

    /** One GET streamed into [out]; returns bytes copied. */
    private fun fetchInto(
        url: String,
        out: OutputStream,
        videoId: String,
        onBytes: (Long) -> Unit
    ): Long {
        Http.client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            check(resp.isSuccessful) { "HTTP ${resp.code}" }
            val body = resp.body ?: return 0
            val buffer = ByteArray(64 * 1024)
            var copied = 0L
            val input = body.byteStream()
            while (true) {
                checkNotCancelled(videoId)
                val read = input.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                copied += read
                onBytes(read.toLong())
            }
            return copied
        }
    }

    override fun onDestroy() {
        scope.cancel()
        // The flag sets are static and outlive this instance. Left populated,
        // the catalog would keep rendering dead downloads as live ones forever
        // (START_NOT_STICKY: nothing restarts the service); clearing demotes
        // those rows to "Interrupted — long-press to resume".
        active.clear()
        activeTitles.clear()
        // Their timers died with the scope; the rows demote to Interrupted
        // and resumeInterrupted picks them up on the next app open.
        deferred.clear()
        phase.update { it.filterKeys { id -> queue.any { q -> q.id == id } } }
        // The queue is trickier: an enqueue can land in it *during* this
        // shutdown (after the "queue empty → stopSelf" decision), and just
        // clearing would silently swallow that Download/Resume tap. Restart
        // the service to drain it; only if that's not allowed (backgrounded
        // by now) fall back to clearing so the rows read as stranded.
        if (queue.isNotEmpty()) {
            runCatching {
                ContextCompat.startForegroundService(
                    this, Intent(this, DownloadService::class.java)
                )
            }.onFailure { queue.clear() }
        }
        refreshPending()
        synchronized(poolLock) { liveWorkers = 0 }
        releaseLocks()
        super.onDestroy()
    }
}
