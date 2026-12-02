package io.pickwick.plus

import io.pickwick.plus.data.BoardStore
import io.pickwick.plus.data.Card
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The board's on-disk format doubles as the config export format (build-order
 * step 10), so round-tripping and tolerating junk both matter more than usual.
 */
class BoardStoreTest {

    private val cards = listOf(
        Card("id-1", Card.TYPE_CHANNEL, "UCaaa", "Veritasium", 0),
        Card("id-2", Card.TYPE_CHANNEL, "UCbbb", "Kurzgesagt", 1)
    )

    @Test
    fun roundTripsCards() {
        assertEquals(cards, BoardStore.decode(BoardStore.encode(cards)))
    }

    @Test
    fun encodesInPositionOrderAndDecodesSorted() {
        val reversed = listOf(cards[1].copy(position = 0), cards[0].copy(position = 1))
        val decoded = BoardStore.decode(BoardStore.encode(reversed))
        assertEquals(listOf("id-2", "id-1"), decoded.map { it.id })
    }

    @Test
    fun emptyOrCorruptJsonReadsAsEmptyBoard() {
        assertTrue(BoardStore.decode("").isEmpty())
        assertTrue(BoardStore.decode("not json").isEmpty())
        assertTrue(BoardStore.decode("{\"cards\":1}").isEmpty())
    }

    @Test
    fun entryWithoutAnIdIsSkippedNotFatal() {
        val json = "[{\"type\":\"channel\"},{\"id\":\"id-9\",\"channelId\":\"UCccc\"}]"
        val decoded = BoardStore.decode(json)
        assertEquals(listOf("id-9"), decoded.map { it.id })
        // Absent keys read as defaults — the point of storing JSON.
        assertEquals(Card.TYPE_CHANNEL, decoded.single().type)
        assertEquals("", decoded.single().title)
    }

    @Test
    fun missingPositionsFallBackToArrayOrder() {
        val json = "[{\"id\":\"a\"},{\"id\":\"b\"},{\"id\":\"c\"}]"
        assertEquals(listOf("a", "b", "c"), BoardStore.decode(json).map { it.id })
    }

    @Test
    fun roundTripsTheContinueWatchingExclusion() {
        val excluded = cards[0].copy(excludeFromContinueWatching = true)
        val decoded = BoardStore.decode(BoardStore.encode(listOf(excluded))).single()
        assertTrue(decoded.excludeFromContinueWatching)
        // And an older board without the key reads as included.
        val old = BoardStore.decode("[{\"id\":\"a\"}]").single()
        assertEquals(false, old.excludeFromContinueWatching)
    }

    @Test
    fun roundTripsATopicCardWithItsDiscoveredChannels() {
        val topic = Card.topic("woodworking", position = 0)
            .copy(channelIds = listOf("UCaaa", "UCbbb", "UCccc"))
        val decoded = BoardStore.decode(BoardStore.encode(listOf(topic))).single()
        assertEquals(topic, decoded)
        assertTrue(decoded.isTopic)
        assertEquals("woodworking", decoded.title)
    }

    @Test
    fun boardsWrittenBeforeTopicCardsStillDecode() {
        // Backward compat: no query, no channelIds — the fields that step 4 added.
        val json = "[{\"id\":\"a\",\"type\":\"channel\",\"channelId\":\"UCaaa\",\"title\":\"V\"}]"
        val decoded = BoardStore.decode(json).single()
        assertEquals("", decoded.query)
        assertTrue(decoded.channelIds.isEmpty())
        assertTrue(!decoded.isTopic)
    }

    @Test
    fun roundTripsAPlaylistCard() {
        val playlist = Card.playlist(
            "https://www.youtube.com/playlist?list=PLxyz", "Road Trip Mix", position = 0
        )
        val decoded = BoardStore.decode(BoardStore.encode(listOf(playlist))).single()
        assertEquals(playlist, decoded)
        assertTrue(decoded.isPlaylist)
        assertEquals("https://www.youtube.com/playlist?list=PLxyz", decoded.playlistUrl)
    }

    @Test
    fun boardsWrittenBeforePlaylistCardsStillDecode() {
        // Backward compat: no playlistUrl — the field playlist cards added.
        val json = "[{\"id\":\"a\",\"type\":\"channel\",\"channelId\":\"UCaaa\",\"title\":\"V\"}]"
        val decoded = BoardStore.decode(json).single()
        assertEquals("", decoded.playlistUrl)
        assertTrue(!decoded.isPlaylist)
    }

    @Test
    fun roundTripsTheFavoriteFlagAndOldBoardsDefaultToFalse() {
        val fav = cards[0].copy(favorite = true)
        assertEquals(fav, BoardStore.decode(BoardStore.encode(listOf(fav))).single())
        val old = "[{\"id\":\"a\",\"type\":\"channel\",\"channelId\":\"UCaaa\",\"title\":\"V\"}]"
        assertTrue(!BoardStore.decode(old).single().favorite)
    }

    @Test
    fun roundTripsTheSponsorBlockFlagAndOldBoardsDefaultToEnabled() {
        val muted = cards[0].copy(sponsorBlockDisabled = true)
        assertEquals(muted, BoardStore.decode(BoardStore.encode(listOf(muted))).single())
        val old = "[{\"id\":\"a\",\"type\":\"channel\",\"channelId\":\"UCaaa\",\"title\":\"V\"}]"
        assertTrue(!BoardStore.decode(old).single().sponsorBlockDisabled)
    }

    @Test
    fun roundTripsTheShowWatchedFlagAndOldBoardsDefaultToHidden() {
        val showing = cards[0].copy(showWatched = true)
        assertEquals(showing, BoardStore.decode(BoardStore.encode(listOf(showing))).single())
        val old = "[{\"id\":\"a\",\"type\":\"channel\",\"channelId\":\"UCaaa\",\"title\":\"V\"}]"
        assertTrue(!BoardStore.decode(old).single().showWatched)
    }

    @Test
    fun roundTripsAListCard() {
        val list = Card.list("Road Trip", position = 0)
        val decoded = BoardStore.decode(BoardStore.encode(listOf(list))).single()
        assertEquals(list, decoded)
        assertTrue(decoded.isList)
    }

    @Test
    fun roundTripsAwkwardTitleCharacters() {
        // A quote, a backslash, a newline, and an emoji — JSONObject/JSONArray
        // must escape and unescape all four without corrupting the title.
        val tricky = listOf(
            Card(
                id = "id-1",
                type = Card.TYPE_CHANNEL,
                channelId = "UCaaa",
                title = "Say \"hi\"\\ to\nnewlines 😀",
                position = 0
            )
        )
        val decoded = BoardStore.decode(BoardStore.encode(tricky))
        assertEquals(tricky, decoded)
        assertEquals(tricky.single().title, decoded.single().title)
    }
}
