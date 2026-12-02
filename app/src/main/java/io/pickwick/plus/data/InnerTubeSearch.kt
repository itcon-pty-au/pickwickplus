package io.pickwick.plus.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper

/**
 * Date-sorted YouTube search, straight off the InnerTube endpoint.
 *
 * Why not the extractor: NewPipeExtractor's search exposes no upload-date sort,
 * and a topic card's fresh pass is *only* interesting sorted by date — relevance
 * order returns the same popular back catalogue every time. This is the one
 * place in the app that talks to YouTube's private API directly.
 *
 * Design rules, because this is the file most likely to be broken by YouTube:
 *  - **every** failure path returns null rather than throwing, so the caller can
 *    fall back to the extractor and the shelf still paints;
 *  - the response is read by the known path first and, if that yields nothing,
 *    by a generic scan for `videoRenderer` objects wherever they sit, so a layout
 *    reshuffle upstream degrades the ordering rather than breaking parsing;
 *  - the client version comes from [YoutubeParsingHelper] so a dependency bump
 *    maintains it for us, with a hardcoded fallback for the JVM-test path;
 *  - fixing a future breakage means patching this file only — compare against
 *    SmartTube/MediaServiceCore or NewPipe when that day comes.
 */
class InnerTubeSearch(private val client: OkHttpClient = Http.client) {

    /** Which path produced a fresh pass, for the log line the caller writes. */
    enum class Source { INNERTUBE, EXTRACTOR }

    companion object {
        /**
         * `params`: base64url of the search-options protobuf, decoding to
         *
         *   08 02             field 1 (sortBy)     = 2 → UPLOAD_DATE
         *   12 04             field 2 (filters), 4-byte submessage
         *      08 03          field 1 (uploadDate) = 3 → THIS_WEEK
         *                                    (1 hour, 2 today, 3 week, 4 month, 5 year)
         *      10 01          field 2 (type)       = 1 → VIDEO
         *
         * i.e. the URL-visible `&sp=CAISBAgDEAE`.
         *
         * The sort field alone (`CAISAhAB`, and `sp=CAI%3D` for sort with no
         * filters) is what the docs imply should be enough — but measured against
         * the live endpoint it is *not* honoured: that page came back visibly
         * relevance-ordered, with two-year-old evergreen videos above hours-old
         * ones. The upload-date *window* filter is honoured, on both an old and a
         * current clientVersion: with THIS_WEEK every result on the page was
         * within a week. So the window is what actually makes the fresh pass
         * fresh, and the sort field rides along.
         *
         * A week rather than the tighter `CAISBAgCEAE` (uploadDate = TODAY, which
         * also returns an all-fresh page): the fresh pass runs whenever a card is
         * opened, not on a schedule, so a day with nothing new must not read as
         * "this topic is dead". [JunkFilter.freshPass] sorts and caps anyway.
         */
        const val PARAMS_RECENT_VIDEOS_BY_DATE = "CAISBAgDEAE"

        /**
         * Only used if [YoutubeParsingHelper.getClientVersion] is unreachable
         * (no extractor Downloader configured — the JVM tests). InnerTube is
         * lenient about the exact value; being roughly current is enough.
         */
        const val FALLBACK_CLIENT_VERSION = "2.20240718.01.00"

        private val SEARCH_URL = YoutubeParsingHelper.YOUTUBEI_V1_URL + "search?" +
            YoutubeParsingHelper.DISABLE_PRETTY_PRINT_PARAMETER

        private val JSON = "application/json".toMediaType()

        /**
         * The WEB client, because it is the client whose `params` protobuf above
         * is documented by every other project and whose response shape
         * (`videoRenderer`) is the one parsed below. No API key: current
         * InnerTube accepts a keyless POST on the youtube.com host.
         */
        internal fun requestBody(query: String, clientVersion: String): String =
            JSONObject()
                .put(
                    "context",
                    JSONObject().put(
                        "client",
                        JSONObject()
                            .put("clientName", "WEB")
                            .put("clientVersion", clientVersion)
                            .put("hl", "en")
                            .put("gl", "US")
                            .put("originalUrl", "https://www.youtube.com")
                            .put("platform", "DESKTOP")
                    )
                )
                .put("query", query)
                .put("params", PARAMS_RECENT_VIDEOS_BY_DATE)
                .toString()

        private val UC_ID = Regex("UC[A-Za-z0-9_-]{22}")

        /**
         * The result list, in the order YouTube returned it.
         *
         * Two passes, because order is load-bearing here: the known path walks
         * JSON *arrays*, which preserve order, and skips `shelfRenderer` blocks —
         * "People also watched" and friends sit inside the date-sorted response
         * and are emphatically not date-sorted (a live run without this returned
         * two-year-old videos interleaved with hours-old ones). The generic scan
         * is a rescue for a reshuffled response: it finds renderers anywhere, at
         * the cost of ordering (`JSONObject` keys are unordered), which is
         * acceptable because the caller sorts by upload time regardless.
         */
        internal fun parseSearch(json: String, nowMs: Long = System.currentTimeMillis()): List<Video>? {
            val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
            orderedResults(root, nowMs).takeIf { it.isNotEmpty() }?.let { return it }
            val out = LinkedHashMap<String, Video>()
            collectRenderers(root, out, nowMs)
            return out.values.toList()
        }

        /** contents → twoColumnSearchResults → sectionList → itemSection → videoRenderer. */
        private fun orderedResults(root: JSONObject, nowMs: Long): List<Video> {
            val sections = root.optJSONObject("contents")
                ?.optJSONObject("twoColumnSearchResultsRenderer")
                ?.optJSONObject("primaryContents")
                ?.optJSONObject("sectionListRenderer")
                ?.optJSONArray("contents")
                ?: return emptyList()
            val out = LinkedHashMap<String, Video>()
            (0 until sections.length()).forEach { s ->
                val items = sections.optJSONObject(s)
                    ?.optJSONObject("itemSectionRenderer")
                    ?.optJSONArray("contents")
                    ?: return@forEach
                (0 until items.length()).forEach { i ->
                    // Direct children only — anything nested in a shelf is a
                    // recommendation, not a search result.
                    items.optJSONObject(i)?.optJSONObject("videoRenderer")
                        ?.let { toVideo(it, nowMs) }
                        ?.let { out.putIfAbsent(it.id, it) }
                }
            }
            return out.values.toList()
        }

        private fun collectRenderers(
            node: Any?,
            out: MutableMap<String, Video>,
            nowMs: Long
        ) {
            when (node) {
                is JSONObject -> {
                    node.optJSONObject("videoRenderer")?.let { renderer ->
                        toVideo(renderer, nowMs)?.let { out.putIfAbsent(it.id, it) }
                    }
                    node.keys().forEach { key ->
                        if (key != "videoRenderer") collectRenderers(node.opt(key), out, nowMs)
                    }
                }
                is JSONArray -> (0 until node.length()).forEach {
                    collectRenderers(node.opt(it), out, nowMs)
                }
            }
        }

        private fun toVideo(renderer: JSONObject, nowMs: Long): Video? {
            val id = renderer.optString("videoId").takeIf { it.length == 11 } ?: return null
            val title = text(renderer.optJSONObject("title")) ?: return null
            // ownerText on the web renderer; longBylineText is the shape the
            // response sometimes uses instead. Both carry the browseId.
            val owner = renderer.optJSONObject("ownerText")
                ?: renderer.optJSONObject("longBylineText")
                ?: renderer.optJSONObject("shortBylineText")
            return Video(
                id = id,
                url = "https://www.youtube.com/watch?v=$id",
                title = title,
                channelName = text(owner).orEmpty(),
                channelId = channelId(owner).orEmpty(),
                durationSeconds = parseDuration(text(renderer.optJSONObject("lengthText"))),
                publishedMs = parseRelativeTime(
                    text(renderer.optJSONObject("publishedTimeText")),
                    nowMs
                ),
                thumbnailUrl = thumbnail(renderer) ?: YouTubeRepository.thumbnailFor(id),
                viewCount = parseViewCount(text(renderer.optJSONObject("viewCountText")))
            )
        }

        /**
         * "1,234,567 views" → 1234567; "No views" → 0; null/unparsed → -1.
         * The web renderer spells the full number out — the "1.2M" short form
         * only appears in shortViewCountText, which is not read here.
         */
        internal fun parseViewCount(text: String?): Long {
            if (text.isNullOrBlank()) return -1
            if (text.contains("no views", ignoreCase = true)) return 0
            val digits = text.takeWhile { it.isDigit() || it == ',' || it == '.' || it == ' ' }
                .filter { it.isDigit() }
            return digits.toLongOrNull() ?: -1
        }

        /** InnerTube text nodes are either `simpleText` or a list of `runs`. */
        private fun text(node: JSONObject?): String? {
            if (node == null) return null
            node.optString("simpleText").takeIf { it.isNotBlank() }?.let { return it }
            val runs = node.optJSONArray("runs") ?: return null
            val joined = (0 until runs.length())
                .mapNotNull { runs.optJSONObject(it)?.optString("text") }
                .joinToString("")
            return joined.takeIf { it.isNotBlank() }
        }

        /** The UC… id from a byline's navigationEndpoint, by regex over its subtree. */
        private fun channelId(node: JSONObject?): String? =
            node?.let { UC_ID.find(it.toString())?.value }

        private fun thumbnail(renderer: JSONObject): String? {
            val thumbs = renderer.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                ?: return null
            // Largest available: cells are up to 240dp wide, and the small
            // variants YouTube lists first are visibly soft there.
            return (0 until thumbs.length()).mapNotNull { thumbs.optJSONObject(it) }
                .maxByOrNull { it.optInt("width") }
                ?.optString("url")?.takeIf { it.isNotBlank() }
        }

        /** "12:34" / "1:02:03" → seconds. 0 when absent (live, premiere, unparsed). */
        internal fun parseDuration(text: String?): Long {
            if (text.isNullOrBlank()) return 0
            val parts = text.trim().split(':').map { it.trim().toLongOrNull() ?: return 0 }
            return when (parts.size) {
                1 -> parts[0]
                2 -> parts[0] * 60 + parts[1]
                3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
                else -> 0
            }
        }

        private const val MINUTE = 60_000L
        private const val HOUR = 60 * MINUTE
        private const val DAY = 24 * HOUR

        /**
         * "2 hours ago" → epoch millis, approximately. Search publishes nothing
         * more precise, and approximate is enough: the value is only ever used
         * to sort a shelf and to render "3 days ago"-grade recency. Months and
         * years use average lengths for the same reason. 0 when unparseable, so
         * such an item sorts last rather than pretending to be from 1970.
         */
        internal fun parseRelativeTime(text: String?, nowMs: Long): Long {
            if (text.isNullOrBlank()) return 0
            val m = Regex("(\\d+)\\s+(second|minute|hour|day|week|month|year)")
                .find(text.lowercase()) ?: return 0
            val n = m.groupValues[1].toLongOrNull() ?: return 0
            val unit = when (m.groupValues[2]) {
                "second" -> 1_000L
                "minute" -> MINUTE
                "hour" -> HOUR
                "day" -> DAY
                "week" -> 7 * DAY
                "month" -> 30 * DAY
                else -> 365 * DAY
            }
            return (nowMs - n * unit).coerceAtLeast(0)
        }
    }

    /**
     * Date-sorted video search, or null if anything at all went wrong (HTTP,
     * body, JSON, empty result). Never throws for a YouTube-side problem —
     * the caller's job is to fall back, not to handle an exception.
     */
    suspend fun dateSortedVideos(query: String): List<Video>? = withContext(Dispatchers.IO) {
        runCatching {
            val version = runCatching { YoutubeParsingHelper.getClientVersion() }
                .getOrNull()?.takeIf { it.isNotBlank() } ?: FALLBACK_CLIENT_VERSION
            val request = Request.Builder()
                .url(SEARCH_URL)
                .post(requestBody(query, version).toRequestBody(JSON))
                // Without a browser-ish UA and the client headers InnerTube
                // answers with a consent interstitial instead of results.
                .header("User-Agent", WEB_USER_AGENT)
                .header("X-YouTube-Client-Name", "1")
                .header("X-YouTube-Client-Version", version)
                .header("Origin", "https://www.youtube.com")
                .header("Referer", "https://www.youtube.com/")
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()
            val body = client.newCall(request).await().use { resp ->
                if (!resp.isSuccessful) {
                    println("PickwickPlus: InnerTube search '$query' HTTP ${resp.code}")
                    return@withContext null
                }
                resp.body?.string()
            } ?: return@withContext null
            parseSearch(body)?.takeIf { it.isNotEmpty() }
        }.getOrElse { e ->
            // Cancellation is not a YouTube-side failure to fall back from —
            // it must propagate so structured concurrency actually cancels.
            if (e is kotlinx.coroutines.CancellationException) throw e
            println(
                "PickwickPlus: InnerTube search '$query' failed " +
                    "(${e.javaClass.simpleName}: ${e.message}) — falling back to extractor"
            )
            null
        }
    }
}

private const val WEB_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
