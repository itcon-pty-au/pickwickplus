package io.pickwick.plus.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * A card on the board — a channel's uploads, or a topic (a keyword whose shelf
 * is a date-merged view of channels discovery found for it). [type] decides
 * which of the two field groups is meaningful; the others stay at their
 * defaults, which is also what an older board decodes to.
 */
@androidx.compose.runtime.Immutable
data class Card(
    val id: String,
    val type: String,
    /** UC… id for a channel card. Unused by other types. */
    val channelId: String,
    /** The channel's name at add time — renameable later, so never re-derived. */
    val title: String,
    val position: Int,
    /** Topic cards: the keyword the user typed. Empty for channel cards. */
    val query: String = "",
    /**
     * Topic cards: the UC… ids discovery admitted for [query]. Persisted rather
     * than re-derived on every open — discovery is several requests, and the set
     * should only change when the user asks for it (the retry chip).
     */
    val channelIds: List<String> = emptyList(),
    /** Playlist cards: the playlist's page URL. Empty for other types. */
    val playlistUrl: String = "",
    /**
     * Favorited catalog: surfaces this card at the top of the car's Favorites
     * tab, so a whole catalog is one tap from the head unit's first screen.
     */
    val favorite: Boolean = false,
    /**
     * SponsorBlock opt-out for everything played from this card, phone and
     * car alike. Default on (enabled) everywhere; a music list is the case
     * for turning it off — community segments on songs cut into the track.
     */
    val sponsorBlockDisabled: Boolean = false,
    /**
     * Channel cards hide finished videos from the shelf by default — a
     * watched upload is noise between the unwatched ones. This opt-out
     * ("Don't hide watched" in the card menu) keeps them visible, dimmed
     * with their red bar as before.
     */
    val showWatched: Boolean = false,
    /**
     * Plays from this card never land on the Continue Watching shelf. A
     * music list is the case again — half-finished songs are not "resume
     * later" material, and they crowd out real viewing.
     */
    val excludeFromContinueWatching: Boolean = false,
    val artworkUrl: String? = null
) {
    val isTopic: Boolean get() = type == TYPE_TOPIC
    val isPlaylist: Boolean get() = type == TYPE_PLAYLIST
    val isList: Boolean get() = type == TYPE_LIST

    companion object {
        const val TYPE_CHANNEL = "channel"
        const val TYPE_TOPIC = "topic"
        const val TYPE_PLAYLIST = "playlist"
        /** A hand-curated local list — videos live in [CustomListStore]. */
        const val TYPE_LIST = "list"

        fun channel(channelId: String, title: String, position: Int) = Card(
            id = UUID.randomUUID().toString(),
            type = TYPE_CHANNEL,
            channelId = channelId,
            title = title,
            position = position
        )

        /** Title defaults to the query; renaming is a later build step. */
        fun topic(query: String, position: Int) = Card(
            id = UUID.randomUUID().toString(),
            type = TYPE_TOPIC,
            channelId = "",
            title = query,
            position = position,
            query = query
        )

        /** A named, empty, hand-curated list — filled via "Add to list". */
        fun list(title: String, position: Int) = Card(
            id = UUID.randomUUID().toString(),
            type = TYPE_LIST,
            channelId = "",
            title = title,
            position = position
        )

        /** A YouTube playlist as a card — shelf order is the playlist's own. */
        fun playlist(playlistUrl: String, title: String, position: Int) = Card(
            id = UUID.randomUUID().toString(),
            type = TYPE_PLAYLIST,
            channelId = "",
            title = title,
            position = position,
            playlistUrl = playlistUrl
        )
    }
}

/**
 * The board, persisted as a JSON array in SharedPreferences.
 *
 * JSON rather than a packed string or Room: config export/import (build-order
 * step 10) is then a file copy of exactly this text, and adding a field to
 * [Card] never needs a migration — an absent key just reads as its default.
 */
class BoardStore(context: Context, profileId: String? = null) {

    private val prefs = ProfileStore.prefsFor(context, "board", profileId)

    fun load(): List<Card> = decode(prefs.getString(KEY_CARDS, null).orEmpty())

    fun save(cards: List<Card>) {
        // Positions are renumbered on write so the stored order is always
        // canonical — nothing downstream has to cope with gaps or ties.
        val normalized = cards.mapIndexed { index, card -> card.copy(position = index) }
        // commit(), not apply(): the board is the valuable artifact here, and a
        // save is a rare, user-initiated write (add/remove a card) — not a hot
        // path — so the synchronous fsync is cheap insurance against a
        // force-kill dropping the pending async write.
        synchronized(WRITE_LOCK) {
            prefs.edit().putString(KEY_CARDS, encode(normalized)).commit()
        }
    }

    /**
     * Atomic read-modify-write, serialized process-wide. This is the write
     * API for any board writer that is not BoardViewModel's own snapshot
     * (CarService's find-or-create, and the ViewModel's reconcile itself):
     * two writers doing separate load()+save() interleave and the last one
     * silently drops the other's change; here the transform runs under one
     * lock spanning read and write. Returns what was written (normalized).
     */
    fun update(transform: (List<Card>) -> List<Card>): List<Card> =
        synchronized(WRITE_LOCK) {
            val updated = transform(load())
                .mapIndexed { index, card -> card.copy(position = index) }
            save(updated)
            updated
        }

    companion object {
        private const val KEY_CARDS = "cards"

        /** Process-global: BoardStore is instantiated per component (ViewModel,
         *  CarService), so an instance lock would serialize nothing. */
        private val WRITE_LOCK = Any()

        internal fun encode(cards: List<Card>): String {
            // No re-sort: save() has already renumbered positions to index
            // order (and decode sorts on read, which guards imports).
            val array = JSONArray()
            cards.forEach { card ->
                array.put(
                    JSONObject()
                        .put("id", card.id)
                        .put("type", card.type)
                        .put("channelId", card.channelId)
                        .put("title", card.title)
                        .put("position", card.position)
                        // Written unconditionally: a channel card's empty query
                        // and empty id array decode back to the same defaults,
                        // and one shape is easier to eyeball in an export.
                        .put("query", card.query)
                        .put("channelIds", JSONArray(card.channelIds))
                        .put("playlistUrl", card.playlistUrl)
                        .put("favorite", card.favorite)
                        .put("artworkUrl", card.artworkUrl)
                        .put("sponsorBlockDisabled", card.sponsorBlockDisabled)
                        .put("showWatched", card.showWatched)
                        .put(
                            "excludeFromContinueWatching",
                            card.excludeFromContinueWatching
                        )
                )
            }
            return array.toString()
        }

        /**
         * Never throws: a board that fails to parse would leave the app with no
         * home screen at all, and an empty board at least offers "add a card".
         */
        internal fun decode(json: String): List<Card> {
            if (json.isBlank()) return emptyList()
            val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
            return (0 until array.length()).mapNotNull { i ->
                val o = array.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                Card(
                    id = id,
                    type = o.optString("type", Card.TYPE_CHANNEL),
                    channelId = o.optString("channelId"),
                    title = o.optString("title"),
                    position = o.optInt("position", i),
                    query = o.optString("query"),
                    channelIds = o.optJSONArray("channelIds")?.let { ids ->
                        (0 until ids.length()).mapNotNull {
                            ids.optString(it).takeIf { s -> s.isNotBlank() }
                        }
                    }.orEmpty(),
                    playlistUrl = o.optString("playlistUrl"),
                    favorite = o.optBoolean("favorite", false),
                    artworkUrl = o.optString("artworkUrl").takeIf { it.isNotBlank() && it != "null" },
                    sponsorBlockDisabled = o.optBoolean("sponsorBlockDisabled", false),
                    showWatched = o.optBoolean("showWatched", false),
                    excludeFromContinueWatching =
                        o.optBoolean("excludeFromContinueWatching", false)
                )
            }.sortedBy { it.position }
        }
    }
}
