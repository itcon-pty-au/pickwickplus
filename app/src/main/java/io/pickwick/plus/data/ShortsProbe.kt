package io.pickwick.plus.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap

/**
 * Decides whether a video is a Short when nothing else can.
 *
 * The gap this fills: RSS carries no duration, so a Short arriving through a
 * channel feed is indistinguishable from a normal upload by metadata alone —
 * which is exactly how Shorts kept reaching shelves. YouTube itself will answer
 * the question: ask for `/shorts/<id>` and a real Short serves that page, while
 * anything else is redirected to `/watch?v=<id>`. Measured live 2026-08-20
 * against a channel's recent uploads — two of six stayed on `/shorts/`, and
 * those were precisely the portrait, duration-less cells on the board.
 *
 * A browser User-Agent is load-bearing: without one YouTube answers every id
 * with a desktop→mobile redirect that carries no signal at all.
 *
 * Fails open. A probe that errors returns null and the caller keeps the video:
 * a network blip must not silently delete a legitimate new upload, and the next
 * load re-probes anyway. Results are cached for the process lifetime because a
 * video never stops being a Short.
 */
object ShortsProbe {

    private val verdicts = ConcurrentHashMap<String, Boolean>()

    /**
     * Wider than the extractor lanes on purpose: these are HEAD requests that
     * transfer no body, and at four-at-a-time a full board measured ~12s of
     * probing after the shelves had already painted. Eight halves that while
     * staying far below anything YouTube treats as a burst.
     */
    private val gate = Semaphore(8)

    /**
     * Cap per load. Probing is one tiny request per video, but an unbounded
     * fan-out across a whole board would still be a burst YouTube can rate
     * limit — and past the first screenful the answer stops mattering.
     */
    const val MAX_PROBES_PER_LOAD = 40

    private const val BROWSER_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    /** True/false when YouTube answered, null when the probe couldn't. */
    suspend fun isShort(videoId: String, client: OkHttpClient = Http.client): Boolean? {
        if (videoId.isBlank()) return null
        verdicts[videoId]?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder()
                    .url("https://www.youtube.com/shorts/$videoId")
                    .head()
                    .header("User-Agent", BROWSER_USER_AGENT)
                    .build()
                // OkHttp follows the redirect chain; the landing path is the
                // whole answer — still /shorts/ means YouTube served it as one.
                client.newCall(request).await().use { response ->
                    if (!response.isSuccessful) return@runCatching null
                    val landed = response.request.url.encodedPath.startsWith("/shorts/")
                    verdicts[videoId] = landed
                    landed
                }
            }.getOrElse { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                println("PickwickPlus: shorts probe for $videoId failed (${e.javaClass.simpleName})")
                null
            }
        }
    }

    /**
     * Drops the Shorts among [videos] whose duration is unknown, leaving
     * everything else — including videos the probe couldn't reach — untouched
     * and in order. Only the first [limit] unknown-duration entries are probed;
     * anything beyond that is kept, since it is already past the part of the
     * shelf anyone reads.
     */
    suspend fun withoutUnknownShorts(
        videos: List<Video>,
        limit: Int = MAX_PROBES_PER_LOAD
    ): List<Video> {
        val toProbe = videos.asSequence()
            .filter { it.durationSeconds <= 0 && it.id.isNotBlank() }
            .map { it.id }
            .distinct()
            .take(limit)
            .toList()
        if (toProbe.isEmpty()) return videos
        val shorts = coroutineScope {
            toProbe.map { id -> async { id to gate.withPermit { isShort(id) } } }
                .awaitAll()
                .filter { (_, verdict) -> verdict == true }
                .map { (id, _) -> id }
                .toSet()
        }
        if (shorts.isEmpty()) return videos
        println("PickwickPlus: shorts probe dropped ${shorts.size} of ${toProbe.size} probed")
        return videos.filterNot { it.id in shorts }
    }
}
