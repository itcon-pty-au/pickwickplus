package io.pickwick.plus.data

/**
 * Every "is this video worth showing" and "is this channel actually about the
 * topic" rule lives here, as named constants with the reason attached. Tuning
 * the board's noise level should mean editing this file and nothing else.
 *
 * All functions are pure so the rules are testable without a network round trip.
 */
object JunkFilter {

    /**
     * Shorts are the single biggest source of junk on a topic shelf. YouTube's
     * own cut-off has moved (60s, then 180s), but a *hard* 180 would also throw
     * away legitimate short clips, so the exclusion stays at 90s and the
     * separate [FRESH_MIN_SECONDS] floor does the stricter filtering where the
     * source is untrusted (search, not a channel the user accepted).
     */
    const val SHORTS_MAX_SECONDS = 90L

    /**
     * Fresh-pass results only. A search hit under three minutes is nearly always
     * a clip, a teaser or a repost; a channel card's own uploads get no such
     * floor because the user asked for that channel specifically.
     */
    const val FRESH_MIN_SECONDS = 180L

    /**
     * Duration 0 means "unknown", and that means two different things:
     * RSS never carries durations (so 0 is normal and must be kept), while a
     * search result without one is a live stream, a premiere or an unparsed
     * renderer — none of which belong on a "latest videos" shelf.
     */
    fun isShort(video: Video): Boolean =
        video.url.contains("/shorts/") ||
            (video.durationSeconds > 0 && video.durationSeconds < SHORTS_MAX_SECONDS)

    /**
     * First-paint rule for the RSS quick feed only: drop what we can prove is a
     * Short, keep unknown durations. RSS carries no duration at all, so a strict
     * rule here would empty the first paint entirely — [keepSettledVideo] is
     * what actually enforces "no Shorts" a moment later.
     */
    fun keepFeedVideo(video: Video): Boolean = !isShort(video)

    /**
     * The rule for a *settled* shelf — one the extractor's uploads tab has been
     * merged into, so durations are known wherever that tab knew them.
     *
     * Ordering is the bug this exists to prevent: filtering the extractor list
     * *before* merging dropped a Short's extractor record (duration known)
     * while its RSS twin (duration 0) survived the union — so every Short came
     * straight back at the merge. Merge first, filter after.
     *
     * Whatever is still duration-less here is genuinely unknown rather than
     * junk (a brand-new upload the uploads tab has not indexed yet is the
     * common case), so it is kept and [ShortsProbe] adjudicates it instead of
     * a blanket rule deleting real videos.
     */
    fun keepSettledVideo(video: Video): Boolean = !isShort(video)

    /**
     * A *topic* card's feed enrichment, which is stricter than [keepFeedVideo]
     * because the channel's admission is not evidence about this video.
     *
     * Measured on device 2026-08-20: an "AI" card admitted a vlogger for one
     * on-topic upload, and their whole back catalogue then flooded the shelf —
     * an unrelated 942K-view video outranked every real AI result, because
     * [TopicRanking] sorts on popularity and nothing had checked the video was
     * about the topic. So on a topic card every video needs its own evidence:
     * either YouTube's own relevance ranking (the search pass) or an on-topic
     * title. Channel cards are untouched — there the user asked for that
     * channel, so everything it uploads belongs.
     */
    fun keepTopicFeedVideo(video: Video, terms: List<String>): Boolean =
        keepFeedVideo(video) && TopicRelevance.titleMatches(listOf(video.title), terms) >= 1

    /** Search rule: everything above, plus a real duration of at least the floor. */
    fun keepSearchVideo(video: Video): Boolean =
        !isShort(video) && video.durationSeconds >= FRESH_MIN_SECONDS

    /**
     * Open search's rule — looser than [keepSearchVideo] on purpose. The user
     * typed this query, so a legitimate four-minute video is exactly what they
     * asked for and the fresh pass's three-minute floor would be censorship.
     * What still goes: Shorts, and duration-0 results (a live stream, a premiere
     * or an unparsed renderer — none of which are a video you can sit down to).
     */
    fun keepOpenSearchVideo(video: Video): Boolean =
        !isShort(video) && video.durationSeconds > 0

    /**
     * The search side of a topic card, now the *primary* source (the RSS merge
     * of known channels is enrichment — see BoardViewModel.loadTopic). Search
     * hits are junk-filtered and deduped but deliberately not capped or
     * age-windowed: [TopicRanking] orders the shelf by views-with-recency, so
     * an evergreen hit competes on merit instead of being cut by a calendar
     * rule, and the shelf itself is the cap.
     *
     * [watchedIds] drops what has already been seen — a search pass keeps
     * resurfacing the same top content, and "top" must not mean "the thing you
     * finished yesterday". [knownChannelIds]/[knownChannelNames] only decide
     * the [Video.fromNewChannel] badge (names catch the extractor-fallback
     * path, where a handle-form uploader URL leaves [Video.channelId] blank):
     * a hit from an admitted channel is a normal shelf video, one from
     * anywhere else is tagged as search's discovery.
     */
    fun topicSearchPass(
        candidates: List<Video>,
        knownChannelIds: Set<String>,
        knownChannelNames: Set<String>,
        watchedIds: Set<String>
    ): List<Video> {
        val seen = HashSet<String>()
        val lowerNames = knownChannelNames.mapTo(HashSet()) { it.lowercase() }
        return candidates
            .asSequence()
            .filter { keepSearchVideo(it) }
            .filter { it.id !in watchedIds }
            .filter { seen.add(it.id) }
            .map { video ->
                val known = (video.channelId.isNotBlank() && video.channelId in knownChannelIds) ||
                    video.channelName.lowercase() in lowerNames
                // Only badge as "new channel" when the identity is actually
                // known: a blank channelId has no business being labeled a
                // discovery.
                video.copy(fromNewChannel = !known && video.channelId.isNotBlank())
            }
            .toList()
    }
}

/**
 * Whether a channel search hit is really about the topic.
 *
 * The step-1 spike showed name matching alone is far too generous — a board-game
 * channel called "D20 Woodworking" landed on the woodworking shelf and filled it
 * with dice reviews. So a candidate is judged on what it actually publishes: its
 * RSS titles, which cost one small request per candidate.
 */
object TopicRelevance {

    /** RSS returns 15 entries; that is the whole window we ever judge on. */
    const val RECENT_TITLES = 15

    /** Two independent hits in fifteen titles ≈ a channel that keeps returning to the topic. */
    const val MIN_TITLE_MATCHES = 2

    /**
     * A large channel gets in on a single hit: at this size the topic is usually
     * a recurring series rather than the channel's whole identity, and its
     * production floor is high enough that one match is not a coincidence.
     */
    const val LARGE_CHANNEL_SUBSCRIBERS = 10_000L
    const val LARGE_CHANNEL_MIN_MATCHES = 1

    /** Discovery seeds this many channels; the set then grows from search hits. */
    const val MAX_TOPIC_CHANNELS = 8

    /**
     * Ceiling on the evolved channel set. It exists to bound the RSS fan-out a
     * topic load performs, not to curate: beyond this the enrichment fetch cost
     * grows for channels whose hits search would resurface anyway.
     */
    const val MAX_EVOLVED_CHANNELS = 24

    /**
     * Admissions per load. Without it one load admitted 16 channels off a
     * single search page (measured on device 2026-08-20) — the set is meant to
     * accrete from repeated evidence over days, not to swallow a page whole,
     * and a channel that keeps producing on-topic hits will be back next load.
     */
    const val MAX_ADMITTED_PER_LOAD = 4

    /** Candidates examined before giving up — discovery costs one RSS fetch each. */
    const val MAX_CANDIDATES_EXAMINED = 16

    /** Below this length a plain substring match is too loose ("ai" inside "rain"). */
    const val WORD_BOUNDARY_MAX_LENGTH = 2

    /**
     * Topic terms. Multi-word topics match on *any* term ("wood turning" should
     * admit a channel whose titles all say "turning"), and one- and two-letter
     * fragments are usually dropped — they match too much as plain substrings.
     * But a query that is *entirely* short ("F1", "AI", "3D") must not end up
     * with zero terms — that silently makes discovery impossible — so the
     * trimmed whole query survives as a single term instead; short terms are
     * matched on a word boundary (see [titleMatches]) rather than as substrings,
     * so they stay precise.
     */
    fun terms(query: String): List<String> {
        val words = query.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotBlank() }
        val long = words.filter { it.length > WORD_BOUNDARY_MAX_LENGTH }
        if (long.isNotEmpty()) return long
        val whole = query.trim().lowercase()
        return if (whole.isNotEmpty()) listOf(whole) else emptyList()
    }

    /** Compiled once per short term — this runs per title per video per load. */
    private val termRegexCache =
        java.util.concurrent.ConcurrentHashMap<String, Regex>()

    /** Word-boundary match for a short term, so "ai" doesn't hit inside "rain". */
    private fun matchesTerm(lowerTitle: String, term: String): Boolean =
        if (term.length > WORD_BOUNDARY_MAX_LENGTH) {
            term in lowerTitle
        } else {
            termRegexCache
                .computeIfAbsent(term) { Regex("\\b" + Regex.escape(it) + "\\b") }
                .containsMatchIn(lowerTitle)
        }

    /** How many of [titles] contain at least one of [terms]. */
    fun titleMatches(titles: List<String>, terms: List<String>): Int {
        if (terms.isEmpty()) return 0
        return titles.take(RECENT_TITLES).count { title ->
            val lower = title.lowercase()
            terms.any { matchesTerm(lower, it) }
        }
    }

    /**
     * The admission rule: enough title hits, or one hit from a channel big
     * enough to be doing it deliberately.
     */
    fun admits(titles: List<String>, terms: List<String>, subscriberCount: Long): Boolean {
        val matches = titleMatches(titles, terms)
        if (matches >= MIN_TITLE_MATCHES) return true
        return subscriberCount >= LARGE_CHANNEL_SUBSCRIBERS && matches >= LARGE_CHANNEL_MIN_MATCHES
    }

    /**
     * Grows a topic card's channel set from this load's search hits — the set
     * is an evolving cache feeding the RSS enrichment, not a cap on the shelf.
     * A hit's channel is admitted on one on-topic title: unlike discovery this
     * costs no extra fetch (the evidence is the hit itself), and a mistaken
     * admission only adds one channel's feed to the enrichment, which the
     * ranking and junk filters still judge video by video. Existing entries
     * keep their order (discovery's seed stays first); the ceiling drops the
     * newest, not the seed.
     */
    fun evolveChannels(
        current: List<String>,
        hits: List<Video>,
        terms: List<String>
    ): List<String> {
        if (current.size >= MAX_EVOLVED_CHANNELS) return current
        val out = current.toMutableList()
        var admitted = 0
        for (hit in hits) {
            if (out.size >= MAX_EVOLVED_CHANNELS || admitted >= MAX_ADMITTED_PER_LOAD) break
            val id = hit.channelId
            if (id.isBlank() || id in out) continue
            if (titleMatches(listOf(hit.title), terms) >= 1) {
                out += id
                admitted++
            }
        }
        return out
    }
}
