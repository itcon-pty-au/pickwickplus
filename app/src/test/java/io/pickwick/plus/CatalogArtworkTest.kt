package io.pickwick.plus

import io.pickwick.plus.data.BoardStore
import io.pickwick.plus.data.Card
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CatalogArtworkTest {
    @Test fun channelLogoSurvivesBoardPersistence() {
        val card = Card.channel("UCtest", "Test", 0).copy(artworkUrl = "https://example.com/logo.png")
        assertEquals(card, BoardStore.decode(BoardStore.encode(listOf(card))).single())
    }

    @Test fun olderCardsWithoutArtworkRemainReadable() {
        val card = BoardStore.decode("""[{"id":"legacy","channelId":"UCtest","title":"Test","position":0}]""").single()
        assertNull(card.artworkUrl)
        assertEquals("Test", card.title)
    }
}
