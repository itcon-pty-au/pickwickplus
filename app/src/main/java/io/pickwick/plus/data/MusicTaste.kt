package io.pickwick.plus.data

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer

/** One recommended recording, as the model names it — never a video id. */
data class TastePick(val artist: String, val track: String) {
    /** Identity for dedupe and the resolution cache: case/accent/punctuation-blind. */
    val key: String get() = MusicTaste.normalize("$artist $track").joinToString(" ")
}

/** A style the model heard in the playlist, with its recommendations. */
data class TasteStyle(val name: String, val why: String, val picks: List<TastePick>)

data class TasteProfile(val summary: String, val styles: List<TasteStyle>)

/**
 * Music Discover's pure half: what goes to the model (cleaned titles, a
 * bounded sample, the prompt and schema), how its answer is read back, and how
 * a named recording is matched against YouTube search results.
 *
 * The model is never asked for video ids or URLs — it would invent them. It
 * names artist + track; [bestMatch] decides which search hit (if any) is that
 * recording.
 */
object MusicTaste {

    /** Enough songs to read a taste; past this the prompt only gets longer. */
    const val MAX_PROMPT_SONGS = 150

    internal const val MAX_STYLES = 6
    internal const val MAX_PICKS_PER_STYLE = 10

    /** Variety guard: one artist must not fill the screen. */
    internal const val MAX_PICKS_PER_ARTIST = 2

    /** Search results examined per pick — past this it's rarely the song. */
    internal const val CANDIDATES_EXAMINED = 6

    // ------------------------------------------------------------------
    // Prompt input
    // ------------------------------------------------------------------

    /**
     * Bracketed/parenthesised segments that carry no musical information:
     * "(Official Music Video)", "[4K Remaster]", "(Lyrics)". A segment that
     * mentions none of these ("(feat. X)", "(Live at Brixton)") is kept.
     */
    private val NOISE_SEGMENT = Regex(
        "[(\\[【]([^)\\]】]*)[)\\]】]"
    )
    private val NOISE_WORDS = Regex(
        "\\b(official|video|audio|lyrics?|visuali[sz]er|hd|hq|4k|1080p|720p|" +
            "remaster(ed)?|mv|m/v|clip officiel|music video)\\b",
        RegexOption.IGNORE_CASE
    )
    private val WHITESPACE = Regex("\\s+")

    /** A video title with the presentation noise stripped. */
    fun cleanTitle(title: String): String =
        NOISE_SEGMENT.replace(title) { m ->
            if (NOISE_WORDS.containsMatchIn(m.groupValues[1])) " " else m.value
        }
            .replace(WHITESPACE, " ")
            .trim()
            .trim('-', '|', ' ')
            .ifBlank { title.trim() }

    private val CHANNEL_SUFFIX = Regex("(\\s*-\\s*topic|vevo|\\s+official)$", RegexOption.IGNORE_CASE)

    /** "Portishead - Topic" / "PortisheadVEVO" → "Portishead". */
    fun cleanChannel(name: String): String =
        CHANNEL_SUFFIX.replace(name.trim(), "").trim().ifBlank { name.trim() }

    /**
     * At most [max] videos, spread evenly over the playlist rather than its
     * first [max] — a long playlist's taste often drifts from top to bottom.
     */
    fun sample(videos: List<Video>, max: Int = MAX_PROMPT_SONGS): List<Video> {
        val distinct = videos.distinctBy { it.id }
        if (distinct.size <= max) return distinct
        return (0 until max).map { i -> distinct[(i.toLong() * distinct.size / max).toInt()] }
    }

    val systemPrompt: String = """
        You are a knowledgeable music curator. You receive the songs in a listener's
        playlist as YouTube video titles with their channel names (noisy: they may
        include extra words or be non-English). Work out the listener's taste and
        recommend songs they probably don't have yet but would love.

        Rules:
        - Recommend only real, existing recordings that are findable on YouTube.
        - Give the exact artist name and the exact track title only: no album names,
          no version notes, no years, no "feat." unless it is part of the title.
        - Never recommend a song that is already in the playlist or in the "avoid" list.
        - At most $MAX_PICKS_PER_ARTIST songs by the same artist across all styles.
        - Mix artists adjacent to the playlist with a few deeper cuts.
        - Group the recommendations into 3 to 5 styles that genuinely appear in the
          playlist. Each style: a short name (2 to 4 words), one sentence "why" that
          names artists from the playlist, and 6 to 8 picks.
        - "summary": 2 to 3 sentences describing the listener's taste, addressed to
          them in the second person.
    """.trimIndent()

    /** The user message: the sampled playlist, plus picks already shown before. */
    fun userPrompt(playlistTitle: String, videos: List<Video>, avoid: List<TastePick>): String =
        buildString {
            append("Playlist: ").append(playlistTitle.ifBlank { "Untitled" }).append('\n')
            append("Songs (title — channel):\n")
            sample(videos).forEachIndexed { i, v ->
                append(i + 1).append(". ").append(cleanTitle(v.title).take(140))
                val channel = cleanChannel(v.channelName)
                if (channel.isNotBlank()) append(" — ").append(channel.take(60))
                append('\n')
            }
            if (avoid.isNotEmpty()) {
                append("\nAvoid (already suggested before):\n")
                avoid.take(80).forEach { append("- ").append(it.artist).append(" — ").append(it.track).append('\n') }
            }
        }

    /**
     * Strict JSON schema for the answer. Strict mode (OpenAI-style) wants every
     * property required and no extras; count limits are left to the prompt
     * because not every provider accepts minItems/maxItems.
     */
    fun schema(): JSONObject {
        fun obj(vararg props: Pair<String, JSONObject>) = JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().apply { props.forEach { (k, v) -> put(k, v) } })
            .put("required", JSONArray(props.map { it.first }))
            .put("additionalProperties", false)
        fun str() = JSONObject().put("type", "string")
        fun arr(items: JSONObject) = JSONObject().put("type", "array").put("items", items)
        return obj(
            "summary" to str(),
            "styles" to arr(
                obj(
                    "name" to str(),
                    "why" to str(),
                    "picks" to arr(obj("artist" to str(), "track" to str()))
                )
            )
        )
    }

    // ------------------------------------------------------------------
    // Answer
    // ------------------------------------------------------------------

    /**
     * The model's answer → a cleaned [TasteProfile], or null when it isn't
     * one. Lenient on the envelope (a model that ignores the schema may wrap
     * the JSON in a ``` fence or prose); strict on content: blank picks are
     * dropped, a pick repeated across styles keeps its first place, and an
     * artist past [MAX_PICKS_PER_ARTIST] is dropped. Styles left empty go.
     */
    fun parse(content: String): TasteProfile? {
        val start = content.indexOf('{')
        val end = content.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val root = runCatching { JSONObject(content.substring(start, end + 1)) }.getOrNull()
            ?: return null
        val seen = mutableSetOf<String>()
        val perArtist = mutableMapOf<String, Int>()
        val stylesJson = root.optJSONArray("styles") ?: return null
        val styles = (0 until stylesJson.length()).mapNotNull { i ->
            val s = stylesJson.optJSONObject(i) ?: return@mapNotNull null
            val picksJson = s.optJSONArray("picks") ?: JSONArray()
            val picks = (0 until picksJson.length()).mapNotNull { j ->
                val p = picksJson.optJSONObject(j) ?: return@mapNotNull null
                val pick = TastePick(p.optString("artist").trim(), p.optString("track").trim())
                if (pick.artist.isBlank() || pick.track.isBlank()) return@mapNotNull null
                if (!seen.add(pick.key)) return@mapNotNull null
                val artistKey = normalize(pick.artist).joinToString(" ")
                val count = perArtist.getOrDefault(artistKey, 0)
                if (count >= MAX_PICKS_PER_ARTIST) return@mapNotNull null
                perArtist[artistKey] = count + 1
                pick
            }.take(MAX_PICKS_PER_STYLE)
            val name = s.optString("name").trim()
            if (picks.isEmpty() || name.isBlank()) null
            else TasteStyle(name, s.optString("why").trim(), picks)
        }.take(MAX_STYLES)
        if (styles.isEmpty()) return null
        return TasteProfile(root.optString("summary").trim(), styles)
    }

    // ------------------------------------------------------------------
    // Matching a pick to YouTube
    // ------------------------------------------------------------------

    private val COMBINING = Regex("\\p{Mn}+")

    /** Lowercase, accent-free word tokens; "&" reads as "and". */
    fun normalize(s: String): List<String> =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
            .replace(COMBINING, "")
            .replace("&", " and ")
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.isNotEmpty() }

    /** Words too common to prove a title is this song. */
    private val STOP = setOf(
        "the", "a", "an", "and", "of", "feat", "ft", "featuring", "with", "x", "vs"
    )

    /** Titles that are about a song rather than the song. */
    private val REJECT = listOf(
        "karaoke", "reaction", "nightcore", "8d", "slowed", "sped up", "tutorial",
        "lesson", "how to play", "drum cover", "guitar cover", "piano cover", "bass cover"
    )

    /** Versions that are legitimate but not what was recommended. */
    private val SOFT_PENALTY = listOf(
        "cover", "live", "remix", "instrumental", "acoustic", "hour", "loop", "edit", "mix"
    )

    private fun significant(tokens: List<String>) = tokens.filterNot { it in STOP }.ifEmpty { tokens }

    /** Fraction of [needles] present in [haystack] (short tokens must be whole words). */
    private fun coverage(needles: List<String>, haystack: List<String>): Double {
        if (needles.isEmpty()) return 0.0
        val joined = haystack.joinToString(" ", prefix = " ", postfix = " ")
        val hits = needles.count { t ->
            if (t.length <= 2) " $t " in joined else joined.contains(t)
        }
        return hits.toDouble() / needles.size
    }

    private fun containsPhrase(tokens: List<String>, phrase: String): Boolean =
        tokens.joinToString(" ", prefix = " ", postfix = " ").contains(" $phrase ")

    /**
     * Whether [title]/[channel] plausibly name [pick]: the track's words (at
     * least 60%, all of them for one- and two-word titles) appear in the
     * title, and half the artist's words appear in the title or channel.
     */
    internal fun names(pick: TastePick, title: String, channel: String): Boolean {
        val titleTokens = normalize(title)
        val track = significant(normalize(pick.track))
        val artist = significant(normalize(pick.artist))
        val needed = if (track.size <= 2) 1.0 else 0.6
        if (coverage(track, titleTokens) < needed) return false
        return coverage(artist, titleTokens + normalize(channel)) >= 0.5
    }

    /**
     * How well [video] (the [rank]th search hit) answers [pick]; null when it
     * isn't the song at all. Higher is better.
     */
    internal fun score(pick: TastePick, video: Video, rank: Int): Int? {
        // Live streams report a negative duration; Shorts and hour-long mixes
        // are not "a song". 0 = unknown, allowed.
        val d = video.durationSeconds
        if (d < 0 || (d in 1 until 60) || d > 15 * 60) return null
        if (!names(pick, video.title, video.channelName)) return null
        val titleTokens = normalize(video.title)
        val pickTokens = normalize("${pick.artist} ${pick.track}")
        if (REJECT.any { containsPhrase(titleTokens, it) && !containsPhrase(pickTokens, it) }) return null
        var score = CANDIDATES_EXAMINED - rank
        SOFT_PENALTY.forEach {
            if (containsPhrase(titleTokens, it) && !containsPhrase(pickTokens, it)) score -= 3
        }
        val channel = video.channelName
        // The artist's own channel / auto-generated "- Topic" / VEVO upload is
        // the canonical recording.
        val channelTokens = normalize(cleanChannel(channel))
        val artistTokens = significant(normalize(pick.artist))
        if (channelTokens.isNotEmpty() && coverage(artistTokens, channelTokens) >= 0.99) score += 3
        if (channel.endsWith("- Topic", ignoreCase = true) || channel.contains("vevo", ignoreCase = true)) score += 2
        return score
    }

    /** The search hit that is [pick], or null when none of the top results is. */
    fun bestMatch(pick: TastePick, results: List<Video>): Video? =
        results.take(CANDIDATES_EXAMINED)
            .mapIndexedNotNull { i, v -> score(pick, v, i)?.let { v to it } }
            .maxByOrNull { it.second }?.first

    /** True when [videos] already holds [pick] — judged by title, before any search. */
    fun alreadyIn(pick: TastePick, videos: List<Video>): Boolean =
        videos.any { names(pick, it.title, it.channelName) }

    /** The search that finds [pick]. */
    fun searchQuery(pick: TastePick): String = "${pick.artist} ${pick.track}"
}
