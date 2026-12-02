package io.pickwick.plus.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.channel.ChannelInfo
import org.schabi.newpipe.extractor.channel.ChannelInfoItem
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabs
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem

/**
 * One video on a card's shelf. [id] is the 11-character YouTube id — the swap
 * key when an extractor result replaces the RSS first paint, so it must be
 * derived identically on both paths.
 */
@androidx.compose.runtime.Immutable
data class Video(
    val id: String,
    val url: String,
    val title: String,
    val channelName: String,
    /** The card's channel, not the extractor's: RSS and search agree on it, item metadata doesn't. */
    val channelId: String,
    /**
     * The item's own uploader URL, kept even when [channelId] couldn't be
     * parsed from it (handle-form uploaders, e.g. /@veritasium) — the
     * "Add channel card" action resolves it lazily rather than having
     * nothing to resolve at all.
     */
    val channelUrl: String? = null,
    /** 0 when unknown — RSS carries no durations, so the badge is simply omitted. */
    val durationSeconds: Long,
    /** Upload time in epoch millis, 0 when unknown. Shelf ordering depends on it. */
    val publishedMs: Long,
    val thumbnailUrl: String?,
    /**
     * -1 when unknown. RSS carries it (`<media:statistics views>`), extractor
     * items carry it natively, InnerTube results parse it from viewCountText.
     * Topic shelf ordering depends on it — see [TopicRanking].
     */
    val viewCount: Long = -1,
    /**
     * True only for a topic card's fresh-pass hits: videos from channels not in
     * the card's set. The cell tags them, so a shelf never silently mixes
     * "channels you accepted" with "something search turned up".
     */
    val fromNewChannel: Boolean = false
) {
    companion object {
        /**
         * The thinnest valid snapshot, for paths that only know an id (an
         * external link, a bare car play request): everything derivable is
         * derived, everything else empty. One definition — this construction
         * was hand-rolled at three sites with drifting defaults.
         */
        fun minimal(id: String, title: String = "", channelName: String = "") = Video(
            id = id,
            url = "https://www.youtube.com/watch?v=$id",
            title = title,
            channelName = channelName,
            channelId = "",
            durationSeconds = 0,
            publishedMs = 0,
            thumbnailUrl = YouTubeRepository.thumbnailFor(id)
        )
    }
}

/** All YouTube access goes through NewPipeExtractor — no API key, no quota, no ads. */
class YouTubeRepository {

    private val youtube = ServiceList.YouTube

    /** The one direct-InnerTube path in the app; see [InnerTubeSearch]. */
    private val innerTube = InnerTubeSearch()

    companion object {
        internal const val INFO_TTL_MS = 10 * 60 * 1000L

        /** Playlist card fetch bound — see [playlistVideos]. */
        internal const val PLAYLIST_MAX_VIDEOS = 300

        /**
         * Shared across instances so the board and the player reuse fetches.
         * Channel info is needed only to find the Videos tab; the tab info is
         * what a shelf actually renders.
         */
        private val channelInfoCache = ConcurrentHashMap<String, Pair<Long, ChannelInfo>>()
        private val channelTabCache = ConcurrentHashMap<String, Pair<Long, ChannelTabInfo>>()
        private val playlistInfoCache = ConcurrentHashMap<String, Pair<Long, PlaylistInfo>>()

        /** Video id → thumbnail; hq is the largest size YouTube serves for every video. */
        internal fun thumbnailFor(videoId: String) =
            "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

        /**
         * Every URL shape a shared/tapped YouTube link arrives in: watch pages
         * (`?v=`), `youtu.be` short links, and `/shorts/` / `/live/` paths.
         * The negative lookahead pins the 11-char id's end — without it a
         * 12+-char path segment would silently truncate to a wrong id.
         */
        private val SHARED_VIDEO_ID =
            Regex("(?:youtu\\.be/|/shorts/|/live/|[?&]v=)([A-Za-z0-9_-]{11})(?![A-Za-z0-9_-])")

        /**
         * The canonical watch URL for the first YouTube video link found in
         * [text], or null. [text] may be a bare URL or a whole share message
         * ("Check this out\nhttps://youtu.be/…") — share sheets send both.
         */
        fun watchUrlIn(text: String): String? =
            SHARED_VIDEO_ID.find(text)?.groupValues?.get(1)
                ?.let { "https://www.youtube.com/watch?v=$it" }

        /**
         * Smallest image that's still sharp at display size — full-res thumbnails
         * (1280×720) are needlessly slow to fetch and decode. In the companion
         * (rather than an instance member) so [mapSearchItems] is a pure
         * function the JVM tests can call without an extractor session.
         */
        internal fun List<org.schabi.newpipe.extractor.Image>.pick(minWidth: Int): String? {
            val known = filter { it.width > 0 }.sortedBy { it.width }
            return known.firstOrNull { it.width >= minWidth }?.url
                ?: known.lastOrNull()?.url
                ?: lastOrNull()?.url
        }

        internal fun StreamInfoItem.toVideo(channelId: String, channelUrl: String? = null): Video {
            val id = WATCH_VIDEO_ID.find(url)?.groupValues?.get(1)
            return Video(
                // Fall back to the page URL as identity: an unparseable id must not
                // drop the video off the shelf, it just won't match an RSS entry.
                id = id ?: url.orEmpty(),
                url = url.orEmpty(),
                title = name.orEmpty(),
                channelName = uploaderName.orEmpty(),
                channelId = channelId,
                channelUrl = channelUrl,
                durationSeconds = duration,
                publishedMs = uploadDate?.offsetDateTime()?.toInstant()?.toEpochMilli() ?: 0L,
                // Prefer the derived URL when the id is known: it is stable and
                // cache-friendly, and matches what quickFeed synthesised.
                thumbnailUrl = id?.let { thumbnailFor(it) } ?: thumbnails.pick(480),
                viewCount = viewCount
            )
        }

        internal val CHANNEL_URL_ID = Regex("/channel/(UC[A-Za-z0-9_-]{22})")

        /**
         * Extractor items → the app's result types. Pulled out of [search] so the
         * mapping (channel-id extraction, blank-uploader handling, which item
         * classes are recognised at all) is testable on the JVM: every
         * InfoItem here can be constructed by hand, no network involved.
         *
         * Filtering is deliberately *not* done here — see [JunkFilter] use in the
         * ViewModels, which is where the board already decides what a given
         * surface shows.
         */
        internal fun mapSearchItems(items: List<InfoItem>, nextPage: Page?): SearchPage {
            // mapNotNull, not map: one malformed renderer (no url) must not fail
            // the whole page — it is simply dropped from its list.
            val videos = items.filterIsInstance<StreamInfoItem>().mapNotNull { item ->
                if (item.url.orEmpty().isBlank()) return@mapNotNull null
                // The channel here is the item's own uploader, not a card's.
                item.toVideo(
                    CHANNEL_URL_ID.find(item.uploaderUrl.orEmpty())?.groupValues?.get(1) ?: "",
                    channelUrl = item.uploaderUrl?.takeIf { it.isNotBlank() }
                )
            }
            val channels = items.filterIsInstance<ChannelInfoItem>().mapNotNull { item ->
                if (item.url.orEmpty().isBlank()) return@mapNotNull null
                ChannelResult(
                    channelId = CHANNEL_URL_ID.find(item.url.orEmpty())?.groupValues?.get(1),
                    url = item.url.orEmpty(),
                    name = item.name.orEmpty(),
                    avatarUrl = item.thumbnails.pick(160),
                    subscriberCount = item.subscriberCount
                )
            }
            val playlists = items.filterIsInstance<PlaylistInfoItem>().mapNotNull { item ->
                if (item.url.orEmpty().isBlank()) return@mapNotNull null
                PlaylistResult(
                    url = item.url.orEmpty(),
                    name = item.name.orEmpty(),
                    thumbnailUrl = item.thumbnails.pick(320),
                    uploaderName = item.uploaderName?.takeIf { it.isNotBlank() },
                    uploaderUrl = item.uploaderUrl?.takeIf { it.isNotBlank() },
                    videoCount = item.streamCount
                )
            }
            return SearchPage(videos, channels, playlists, nextPage)
        }

        private val ENTRY = Regex("<entry>(.*?)</entry>", RegexOption.DOT_MATCHES_ALL)
        private val FEED_VIDEO_ID = Regex("<yt:videoId>([A-Za-z0-9_-]{11})</yt:videoId>")
        private val FEED_TITLE = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)
        private val FEED_NAME = Regex("<name>(.*?)</name>", RegexOption.DOT_MATCHES_ALL)
        private val FEED_PUBLISHED = Regex("<published>(.*?)</published>")
        private val FEED_VIEWS = Regex("<media:statistics views=\"(\\d+)\"")
        private val WATCH_VIDEO_ID = Regex("[?&]v=([A-Za-z0-9_-]{11})")

        // `&amp;` last: unescaping it first turns a literal "&amp;lt;" in a
        // title into "&lt;" which the next replacement then wrongly unescapes
        // again.
        private fun String.unescapeXml(): String = this
            .replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
            .replace("&amp;", "&")

        /**
         * Pulled out of [quickFeed] so the regex parse is testable on the JVM
         * without a network round trip.
         */
        internal fun parseQuickFeed(xml: String, channelId: String): List<Video> =
            ENTRY.findAll(xml).mapNotNull { entry ->
                val body = entry.groupValues[1]
                val videoId = FEED_VIDEO_ID.find(body)?.groupValues?.get(1)
                    ?: return@mapNotNull null
                val title = FEED_TITLE.find(body)?.groupValues?.get(1)?.unescapeXml()
                    ?: return@mapNotNull null
                Video(
                    id = videoId,
                    url = "https://www.youtube.com/watch?v=$videoId",
                    title = title,
                    channelName = FEED_NAME.find(body)?.groupValues?.get(1)?.unescapeXml()
                        .orEmpty(),
                    channelId = channelId,
                    durationSeconds = 0,
                    publishedMs = FEED_PUBLISHED.find(body)?.groupValues?.get(1)
                        ?.let {
                            runCatching {
                                java.time.OffsetDateTime.parse(it).toInstant().toEpochMilli()
                            }.getOrNull()
                        } ?: 0L,
                    thumbnailUrl = thumbnailFor(videoId),
                    viewCount = FEED_VIEWS.find(body)?.groupValues?.get(1)?.toLongOrNull() ?: -1
                )
            }.toList()

        /**
         * Two priority lanes: user taps never queue behind background warming.
         * YouTube throttles bursts, so both lanes are narrow.
         */
        internal val interactiveFetches = Semaphore(3)
        internal val backgroundFetches = Semaphore(1)
        /**
         * Downloads' own resolve lane. On the interactive lane a bulk download
         * held every permit, so on a slow link browsing and playback queued
         * behind stalled download resolves.
         */
        internal val downloadFetches = Semaphore(3)

        /** Per-key locks so concurrent callers join one in-flight fetch, not duplicate it. */
        private val fetchLocks = ConcurrentHashMap<String, Mutex>()

        /**
         * Delay before each retry, chosen by failure class; empty = permanent, fail fast.
         * ContentNotAvailable covers geo-blocked, paid, private, age-restricted and
         * terminated-account errors — retrying those only wastes a fetch lane and delays
         * the player's skip-to-next. A ReCaptcha (429) gets one long pause: hammering a
         * rate limit makes it worse.
         */
        internal fun retryDelaysFor(e: Throwable): LongArray = when (e) {
            is ContentNotAvailableException -> longArrayOf()
            is ReCaptchaException -> longArrayOf(4_000)
            else -> longArrayOf(800, 2_500)
        }

        /** Escalating backoff with ±20% jitter: most extractor failures are transient. */
        internal suspend fun <T> retrying(
            what: String,
            sleep: suspend (Long) -> Unit = { delay(it) },
            block: () -> T
        ): T {
            var attempt = 1
            while (true) {
                try {
                    return block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val delays = retryDelaysFor(e)
                    if (attempt > delays.size) throw e
                    val backoff = (delays[attempt - 1] * (0.8 + Math.random() * 0.4)).toLong()
                    println(
                        "PickwickPlus: $what failed on attempt $attempt " +
                            "(${e.javaClass.simpleName}: ${e.message}) — retrying in ${backoff}ms"
                    )
                    sleep(backoff)
                    attempt++
                }
            }
        }

        /**
         * TTL memo + in-flight dedup + rate limiting, shared by all info
         * fetches. Kept here (and generic) because the card shelves in the next
         * build step are the real consumers — the skeleton only resolves
         * playback, which is deliberately never memoized (stream URLs expire).
         */
        internal suspend fun <T> memoized(
            key: String,
            cache: ConcurrentHashMap<String, Pair<Long, T>>,
            limiter: Semaphore,
            what: String,
            fetch: () -> T
        ): T {
            // Stale entries are removed, not just skipped: these hold heavy
            // extractor object graphs, and TTL-checked-on-read-only means a
            // long-lived process (the eventual TV target) accumulates every
            // channel/playlist it ever touched. Same reasoning as the DNS
            // cache cap in Http.
            fun fresh(): T? = cache[key]?.let { (ts, v) ->
                if (System.currentTimeMillis() - ts < INFO_TTL_MS) v
                else null.also { cache.remove(key) }
            }

            fresh()?.let { return it }
            val lock = fetchLocks.computeIfAbsent(key) { Mutex() }
            lock.withLock {
                fresh()?.let { return it }
                val started = System.currentTimeMillis()
                return limiter.withPermit { retrying(what) { fetch() } }
                    .also {
                        val now = System.currentTimeMillis()
                        cache.entries.removeIf { (_, v) -> now - v.first >= INFO_TTL_MS }
                        cache[key] = now to it
                        println(
                            "PickwickPlus: $what fetched in " +
                                "${now - started}ms"
                        )
                    }
            }
        }
    }

    /**
     * Fast first paint for a channel card: YouTube's RSS feed is one tiny (~30KB)
     * request returning the latest 15 videos — seconds instead of the extractor's
     * heavyweight page chain. No durations; thumbnails derived from video IDs.
     * Never memoized: it is cheap, and the shelf wants it fresh on every open.
     */
    suspend fun quickFeed(channelId: String): List<Video> = withContext(Dispatchers.IO) {
        val request = okhttp3.Request.Builder()
            .url("https://www.youtube.com/feeds/videos.xml?channel_id=$channelId")
            .build()
        val xml = Http.client.newCall(request).await().use { resp ->
            if (!resp.isSuccessful) return@withContext emptyList()
            resp.body?.string().orEmpty()
        }
        parseQuickFeed(xml, channelId)
    }

    /**
     * The full-fidelity shelf: the channel's Videos tab through the extractor,
     * which unlike RSS carries durations and reaches past the newest 15.
     * [background] picks the narrow prefetch lane so a user's tap is never stuck
     * behind board-wide warming.
     */
    suspend fun channelArtwork(channelId: String): String? = withContext(Dispatchers.IO) {
        val info = memoized("c:$channelId", channelInfoCache, backgroundFetches, "channel artwork") {
            ChannelInfo.getInfo(youtube, "https://www.youtube.com/channel/$channelId")
        }
        info.avatars.pick(160)
    }

    data class VideoPage(val videos: List<Video>, val nextPage: Page?)

    suspend fun channelUploads(channelId: String, background: Boolean = false): List<Video> =
        channelUploadPage(channelId, background = background).videos

    suspend fun channelUploadPage(channelId: String, page: Page? = null, background: Boolean = false): VideoPage =
        withContext(Dispatchers.IO) {
            val limiter = if (background) backgroundFetches else interactiveFetches
            val url = "https://www.youtube.com/channel/$channelId"
            val info = memoized("c:$channelId", channelInfoCache, limiter, "channel $channelId") {
                ChannelInfo.getInfo(youtube, url)
            }
            val videosTab = info.tabs.firstOrNull { ChannelTabs.VIDEOS in it.contentFilters }
            if (videosTab == null) {
                // Auto-generated "Topic" channels have no Videos tab; their
                // content lives in the implicit uploads playlist (UC… → UU…).
                // Derived from the extractor-resolved id, not the raw caller
                // input: a handle URL wouldn't start with UC at all.
                val resolvedId = info.id.takeIf { it.startsWith("UC") } ?: channelId
                if (!resolvedId.startsWith("UC")) return@withContext VideoPage(emptyList(), null)
                val uploadsId = "UU" + resolvedId.removePrefix("UC")
                val playlistUrl = "https://www.youtube.com/playlist?list=$uploadsId"
                val pl = memoized(
                    "p:$uploadsId", playlistInfoCache, limiter, "uploads playlist $uploadsId"
                ) { PlaylistInfo.getInfo(youtube, playlistUrl) }
                val more = page?.let { cursor -> limiter.withPermit {
                    retrying("uploads playlist page") { PlaylistInfo.getMoreItems(youtube, playlistUrl, cursor) }
                } }
                return@withContext VideoPage(
                    (more?.items ?: pl.relatedItems).filterIsInstance<StreamInfoItem>().map { it.toVideo(channelId) },
                    (if (more != null) more.nextPage else pl.nextPage)?.takeIf { Page.isValid(it) }
                )
            }
            val tab = memoized(
                "t:$channelId", channelTabCache, limiter, "uploads of $channelId"
            ) { ChannelTabInfo.getInfo(youtube, videosTab) }
            val more = page?.let { cursor -> limiter.withPermit {
                retrying("uploads page $channelId") { ChannelTabInfo.getMoreItems(youtube, videosTab, cursor) }
            } }
            VideoPage(
                (more?.items ?: tab.relatedItems).filterIsInstance<StreamInfoItem>().map { it.toVideo(channelId) },
                (if (more != null) more.nextPage else tab.nextPage)?.takeIf { Page.isValid(it) }
            )
        }

    /** One continuation at a time; append order is owned by the board. */
    suspend fun catalogPage(card: Card, page: Page?): VideoPage = withContext(Dispatchers.IO) {
        when {
            card.isTopic -> {
                val result = if (page == null) search(card.query, SearchFilter.VIDEOS)
                    else searchMore(card.query, SearchFilter.VIDEOS, page)
                VideoPage(result.videos, result.nextPage?.takeIf { Page.isValid(it) })
            }
            card.isPlaylist -> {
                val info = memoized("p:${card.playlistUrl}", playlistInfoCache, interactiveFetches, "playlist") {
                    PlaylistInfo.getInfo(youtube, card.playlistUrl)
                }
                val more = page?.let { cursor -> interactiveFetches.withPermit {
                    retrying("playlist page") { PlaylistInfo.getMoreItems(youtube, card.playlistUrl, cursor) }
                } }
                VideoPage(
                    (more?.items ?: info.relatedItems).filterIsInstance<StreamInfoItem>().map { item ->
                        item.toVideo(CHANNEL_URL_ID.find(item.uploaderUrl.orEmpty())?.groupValues?.get(1).orEmpty())
                    },
                    (if (more != null) more.nextPage else info.nextPage)?.takeIf { Page.isValid(it) }
                )
            }
            else -> channelUploadPage(card.channelId, page)
        }
    }

    /**
     * A channel found by search, ready to become a card. [channelId] is the UC…
     * id when the search result URL carries one directly; null for handle URLs
     * (e.g. /@veritasium), which need a lazy [resolveChannelId] call before the
     * result can become a card — dropping them here would lose real channels.
     */
    data class ChannelResult(
        val channelId: String?,
        val url: String,
        val name: String,
        val avatarUrl: String?,
        /** -1 when YouTube doesn't publish it (the extractor's own sentinel). */
        val subscriberCount: Long
    )

    /**
     * A playlist found by search. [uploaderUrl] is what makes "add the channel
     * behind this playlist" possible without a second search — the playlist
     * itself is not a card type in v1.
     */
    data class PlaylistResult(
        val url: String,
        val name: String,
        val thumbnailUrl: String?,
        val uploaderName: String?,
        val uploaderUrl: String?,
        /** -1 when unknown (the extractor's own sentinel). */
        val videoCount: Long
    )

    /** Which of YouTube's three result kinds a search asks for. */
    enum class SearchFilter(val extractorFilter: String, val label: String) {
        VIDEOS("videos", "Videos"),
        CHANNELS("channels", "Channels"),
        PLAYLISTS("playlists", "Playlists")
    }

    /**
     * One page of results. Only the list matching the requested filter is ever
     * populated — one type per page keeps the UI's list homogeneous, which is
     * what the filter chips promise.
     *
     * [nextPage] is the extractor's opaque cursor for [searchMore]. It is held in
     * the search ViewModel and never persisted: it embeds continuation data only
     * the extractor version that produced it can read. (BuildConfig
     * .EXTRACTOR_VERSION exists to stamp such a cursor if one ever *is* stored —
     * open search deliberately does not.)
     */
    data class SearchPage(
        val videos: List<Video> = emptyList(),
        val channels: List<ChannelResult> = emptyList(),
        val playlists: List<PlaylistResult> = emptyList(),
        val nextPage: Page? = null
    )

    private fun queryHandler(query: String, filter: SearchFilter) =
        youtube.searchQHFactory.fromQuery(query, listOf(filter.extractorFilter), "")

    /**
     * Open search's first page. Interactive lane by default: this is always a
     * user typing, and it must not queue behind board warming.
     */
    suspend fun search(
        query: String,
        filter: SearchFilter,
        background: Boolean = false
    ): SearchPage = withContext(Dispatchers.IO) {
        val limiter = if (background) backgroundFetches else interactiveFetches
        val handler = queryHandler(query, filter)
        val info = limiter.withPermit {
            retrying("${filter.extractorFilter} search '$query'") {
                SearchInfo.getInfo(youtube, handler)
            }
        }
        mapSearchItems(info.relatedItems, info.nextPage)
    }

    /**
     * The next page for the same query+filter. The handler is rebuilt from
     * [query] and [filter] rather than carried around — it is pure derivation,
     * so the caller only has to keep the opaque [page].
     */
    suspend fun searchMore(
        query: String,
        filter: SearchFilter,
        page: Page,
        background: Boolean = false
    ): SearchPage = withContext(Dispatchers.IO) {
        val limiter = if (background) backgroundFetches else interactiveFetches
        val handler = queryHandler(query, filter)
        val more = limiter.withPermit {
            retrying("${filter.extractorFilter} search '$query' page") {
                SearchInfo.getMoreItems(youtube, handler, page)
            }
        }
        mapSearchItems(more.items, more.nextPage)
    }

    /**
     * Channel search — the add-a-card entry point, so the user never has to
     * paste a channel id or URL.
     */
    suspend fun searchChannels(query: String, background: Boolean = false): List<ChannelResult> =
        search(query, SearchFilter.CHANNELS, background).channels

    /**
     * A playlist's first video, so tapping a playlist result plays something
     * instead of nothing. One extractor fetch, memoized like every other
     * playlist read — v1 has no playlist queue (see the known gap in the plan).
     */
    suspend fun playlistFirstVideo(playlistUrl: String): Video? = withContext(Dispatchers.IO) {
        val info = memoized(
            "p:$playlistUrl", playlistInfoCache, interactiveFetches, "playlist $playlistUrl"
        ) { PlaylistInfo.getInfo(youtube, playlistUrl) }
        info.relatedItems.filterIsInstance<StreamInfoItem>().firstOrNull()?.let { item ->
            item.toVideo(
                CHANNEL_URL_ID.find(item.uploaderUrl.orEmpty())?.groupValues?.get(1) ?: ""
            )
        }
    }

    /**
     * A playlist card's shelf: the playlist's videos in the playlist's own
     * order (which is the point of a playlist — no ranking, no date merge).
     * First page through the shared memo (same cache as [playlistFirstVideo],
     * so a search-tap then add-card costs one fetch), continuations paged in
     * up to [PLAYLIST_MAX_VIDEOS] — a bound for the pathological 5000-video
     * playlist, far above any hand-curated music list.
     */
    suspend fun playlistVideos(playlistUrl: String, background: Boolean = false): List<Video> =
        withContext(Dispatchers.IO) {
            val limiter = if (background) backgroundFetches else interactiveFetches
            val info = memoized(
                "p:$playlistUrl", playlistInfoCache, limiter, "playlist $playlistUrl"
            ) { PlaylistInfo.getInfo(youtube, playlistUrl) }
            val items = info.relatedItems.filterIsInstance<StreamInfoItem>().toMutableList()
            var page = info.nextPage
            while (items.size < PLAYLIST_MAX_VIDEOS) {
                // Local val: the retrying closure can't smart-cast the loop var.
                val current = page ?: break
                val more = limiter.withPermit {
                    retrying("playlist $playlistUrl page") {
                        PlaylistInfo.getMoreItems(youtube, playlistUrl, current)
                    }
                }
                val added = more.items.filterIsInstance<StreamInfoItem>()
                // Progress guarantee: a continuation that contributes nothing
                // (all filtered out, or YouTube looping the same cursor) must
                // end the loop, not spin it forever.
                if (added.isEmpty()) break
                items += added
                page = more.nextPage
            }
            items.take(PLAYLIST_MAX_VIDEOS).map { item ->
                item.toVideo(
                    CHANNEL_URL_ID.find(item.uploaderUrl.orEmpty())?.groupValues?.get(1) ?: ""
                )
            }
        }

    /**
     * A topic card's shelf: the RSS feeds of its channels, date-merged.
     *
     * Per-channel error isolation — one dead channel must not empty a shelf that
     * seven others could fill — and the whole fan-out sits inside one permit of
     * the chosen lane, so eight small requests can't crowd out a user's tap.
     */
    suspend fun topicFeeds(channelIds: List<String>, background: Boolean = false): List<Video> =
        withContext(Dispatchers.IO) {
            if (channelIds.isEmpty()) return@withContext emptyList()
            val limiter = if (background) backgroundFetches else interactiveFetches
            limiter.withPermit {
                coroutineScope {
                    channelIds.map { id ->
                        async {
                            runCatching { quickFeed(id) }.getOrElse { e ->
                                if (e is CancellationException) throw e
                                println(
                                    "PickwickPlus: topic feed $id failed (${e.javaClass.simpleName})"
                                )
                                emptyList()
                            }
                        }
                    }.awaitAll()
                }.flatten()
            }
                .filter { JunkFilter.keepFeedVideo(it) }
                .distinctBy { it.id }
                .sortedByDescending { it.publishedMs }
        }

    /**
     * Discovery for a topic card: channel search, then [TopicRelevance] on each
     * candidate's actual recent titles. Name matching alone admitted obvious
     * impostors (the spike's "D20 Woodworking"), so every candidate costs one
     * small RSS fetch — bounded by [TopicRelevance.MAX_CANDIDATES_EXAMINED].
     *
     * Candidates whose search result carries no UC… id are skipped rather than
     * resolved: that would be an extractor page fetch each, and discovery has
     * plenty of other candidates to work with.
     */
    suspend fun discoverTopicChannels(
        query: String,
        background: Boolean = false
    ): List<String> = withContext(Dispatchers.IO) {
        val terms = TopicRelevance.terms(query)
        val candidates = searchChannels(query, background = background)
            .filter { it.channelId != null }
            .take(TopicRelevance.MAX_CANDIDATES_EXAMINED)
        // Judged in parallel but narrowly: these are tiny requests, and the
        // user is watching a spinner on a freshly created card.
        val gate = Semaphore(4)
        val verdicts = coroutineScope {
            candidates.map { candidate ->
                async {
                    val titles = gate.withPermit {
                        runCatching { quickFeed(candidate.channelId!!).map { it.title } }
                            .getOrElse { e ->
                                if (e is CancellationException) throw e
                                emptyList()
                            }
                    }
                    val admitted = TopicRelevance.admits(titles, terms, candidate.subscriberCount)
                    println(
                        "PickwickPlus: topic '$query' candidate '${candidate.name}' — " +
                            "${TopicRelevance.titleMatches(titles, terms)}/${titles.size} title " +
                            "matches, ${candidate.subscriberCount} subs → " +
                            if (admitted) "admitted" else "rejected"
                    )
                    candidate.channelId.takeIf { admitted }
                }
            }.map { it.await() }
        }
        verdicts.filterNotNull().distinct().take(TopicRelevance.MAX_TOPIC_CHANNELS)
    }

    /**
     * The fresh pass's fallback: the extractor's own video search. Relevance-
     * ordered (it has no date sort — the reason [InnerTubeSearch] exists), so
     * recency is applied client-side by the caller's sort.
     */
    suspend fun searchVideos(query: String, background: Boolean = false): List<Video> =
        search(query, SearchFilter.VIDEOS, background).videos

    /**
     * Videos matching [query] sorted newest-first: InnerTube if it answers,
     * the extractor otherwise. The pair's second element is the path that served
     * it, which the caller logs — when the fresh pass goes quiet, the first
     * question is always "which path was it on". [background] governs the
     * extractor fallback's lane; the InnerTube path itself is also gated by
     * the same limiter so N topic cards can't fire N simultaneous POSTs.
     */
    suspend fun freshTopicVideos(
        query: String,
        background: Boolean = false
    ): Pair<List<Video>, InnerTubeSearch.Source> {
        val limiter = if (background) backgroundFetches else interactiveFetches
        val fromInnerTube = limiter.withPermit { innerTube.dateSortedVideos(query) }
        fromInnerTube?.let { return it to InnerTubeSearch.Source.INNERTUBE }
        val fallback = runCatching { searchVideos(query, background = background) }.getOrElse { e ->
            if (e is CancellationException) throw e
            println("PickwickPlus: extractor fresh pass '$query' failed (${e.javaClass.simpleName})")
            emptyList()
        }
        return fallback.sortedByDescending { it.publishedMs } to InnerTubeSearch.Source.EXTRACTOR
    }

    /**
     * Lazily resolves a handle-only search result to its UC… id via the
     * extractor's channel page. Called only when [ChannelResult.channelId] is
     * null — most results already carry it and never need this round trip.
     */
    suspend fun resolveChannelId(result: ChannelResult): String = withContext(Dispatchers.IO) {
        result.channelId?.let { return@withContext it }
        val info = interactiveFetches.withPermit {
            retrying("resolve channel '${result.url}'") { ChannelInfo.getInfo(youtube, result.url) }
        }
        info.id.takeIf { it.startsWith("UC") }
            ?: error("Could not resolve a channel id for ${result.url}")
    }

    /** A side-loadable subtitle track (URL + enough metadata to select one). */
    data class Subtitle(
        val url: String,
        val mimeType: String,
        val languageTag: String,
        val name: String,
        val autoGenerated: Boolean
    )

    /** A chapter marker, from YouTube's own chapter data (see [chaptersOf]). */
    data class Chapter(val title: String, val startMs: Long) {
        companion object {
            /**
             * Index of the chapter the playhead is in, or -1 before the first
             * marker (chapters need not start at 0:00) or with none at all.
             * Assumes [chapters] sorted by start, which [chaptersOf] ensures.
             */
            fun indexAt(chapters: List<Chapter>, positionMs: Long): Int =
                chapters.indexOfLast { it.startMs <= positionMs }
        }
    }

    /** What the player should feed ExoPlayer. Separate audio → merge for HD. */
    data class Playback(
        val title: String,
        val videoUrl: String,
        val audioUrl: String?,
        val subtitles: List<Subtitle> = emptyList(),
        val chapters: List<Chapter> = emptyList(),
        /** Video-only heights this video offers (merged path), best first —
         *  what the quality menu can actually deliver. Empty for local files. */
        val availableHeights: List<Int> = emptyList(),
        /** Height of the chosen video stream; 0 when unknown (muxed/local). */
        val selectedHeight: Int = 0
    )

    /** YouTube's chapter markers (the timestamps creators put in descriptions,
     *  served structured by the player API), sorted, blanks dropped. */
    private fun chaptersOf(info: StreamInfo): List<Chapter> =
        runCatching {
            info.streamSegments.mapNotNull { seg ->
                seg.title?.takeIf { it.isNotBlank() }
                    ?.let { Chapter(it, seg.startTimeSeconds * 1000L) }
            }.sortedBy { it.startMs }
        }.getOrDefault(emptyList())

    /** Human-authored tracks first — auto-captions are a fallback, not a default. */
    private fun subtitlesOf(info: StreamInfo): List<Subtitle> =
        info.subtitles.mapNotNull { s ->
            val mime = when (s.format) {
                org.schabi.newpipe.extractor.MediaFormat.VTT -> "text/vtt"
                org.schabi.newpipe.extractor.MediaFormat.TTML -> "application/ttml+xml"
                org.schabi.newpipe.extractor.MediaFormat.SRT -> "application/x-subrip"
                else -> null
            } ?: return@mapNotNull null
            val url = s.content?.takeIf { s.isUrl } ?: return@mapNotNull null
            Subtitle(
                url = url,
                mimeType = mime,
                languageTag = s.languageTag.orEmpty(),
                name = s.displayLanguageName.orEmpty().ifEmpty { s.languageTag.orEmpty() },
                autoGenerated = s.isAutoGenerated
            )
        }.sortedBy { it.autoGenerated }

    /**
     * Resolve playback streams lazily (URLs expire). With [maxHeight] set, picks a
     * video-only stream up to that height plus the best audio (merged at playback —
     * this is how 720p+ is reached; muxed streams cap around 360p). Falls back to
     * muxed when separation isn't available.
     *
     * [preferredVideoClen]/[preferredAudioClen] pin a resume to the exact
     * streams a previous resolve chose (matched by `clen`, the encode
     * fingerprint): a re-resolve under flaky-network client fallbacks can
     * otherwise come back with a different encode, and a download's kept
     * `.part` bytes only line up against the same one. Ignored when no stream
     * matches — the caller detects the changed clen and restarts that file.
     */
    suspend fun resolvePlayback(
        videoPageUrl: String,
        maxHeight: Int?,
        preferredVideoClen: Long? = null,
        preferredAudioClen: Long? = null,
        limiter: Semaphore = interactiveFetches,
        /** False: one try, no backoff — for callers that retry on their own. */
        retry: Boolean = true
    ): Playback =
        withContext(Dispatchers.IO) {
            val info = limiter.withPermit {
                if (retry) {
                    retrying("stream $videoPageUrl") { StreamInfo.getInfo(youtube, videoPageUrl) }
                } else StreamInfo.getInfo(youtube, videoPageUrl)
            }

            // Every height on offer, not just those under the cap: the quality
            // menu shows what raising the cap would unlock.
            val heights = info.videoOnlyStreams
                .filter { it.content != null && it.height > 0 }
                .map { it.height }
                .distinct()
                .sortedDescending()

            if (maxHeight != null) {
                val videoOnly = info.videoOnlyStreams
                    .filter { it.content != null && it.height in 1..maxHeight }
                // Prefer mp4 at the best height; fall back to any container.
                val bestVideo = preferredVideoClen
                    ?.let { want -> videoOnly.firstOrNull { StreamChunker.clenOf(it.content) == want } }
                    ?: videoOnly
                        .filter { it.format == org.schabi.newpipe.extractor.MediaFormat.MPEG_4 }
                        .maxByOrNull { it.height }
                    ?: videoOnly.maxByOrNull { it.height }
                // Best single audio stream: ORIGINAL-flagged track first (some
                // multi-language videos dub every track and flag none — then
                // bitrate is the deterministic tiebreak), highest bitrate
                // within it. There is no track-picker UI, so one pick is all
                // playback needs.
                val bestAudio = preferredAudioClen
                    ?.let { want ->
                        info.audioStreams.firstOrNull {
                            it.content != null && StreamChunker.clenOf(it.content) == want
                        }
                    }
                    ?: info.audioStreams
                        .filter { it.content != null }
                        .maxWithOrNull(
                            compareBy<org.schabi.newpipe.extractor.stream.AudioStream> {
                                it.audioTrackType ==
                                    org.schabi.newpipe.extractor.stream.AudioTrackType.ORIGINAL
                            }.thenBy { it.averageBitrate }
                        )
                if (bestVideo != null && bestAudio != null) {
                    return@withContext Playback(
                        info.name, bestVideo.content, bestAudio.content, subtitlesOf(info),
                        chapters = chaptersOf(info),
                        availableHeights = heights,
                        selectedHeight = bestVideo.height
                    )
                }
            }
            val muxed = info.videoStreams
                .filter { !it.isVideoOnly }
                .maxByOrNull { it.height }
                ?: error("No playable stream found")
            Playback(
                info.name, muxed.content, null, subtitlesOf(info),
                chapters = chaptersOf(info),
                availableHeights = heights,
                selectedHeight = muxed.height
            )
        }
}
