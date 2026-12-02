package io.pickwick.plus

import io.pickwick.plus.data.Blocklist
import io.pickwick.plus.data.Video
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlocklistTest {

    private fun video(id: String, channelId: String = "UC1", channelName: String = "Channel") =
        Video(
            id = id, url = "u", title = "t", channelName = channelName,
            channelId = channelId, durationSeconds = 600,
            publishedMs = 0, thumbnailUrl = null
        )

    @Test
    fun blocksByChannelIdNameCaseInsensitiveAndVideoId() {
        val list = Blocklist()
            .withBlockedChannel("UCbad000000000000000000000", "Bad Channel")
            .withHiddenVideo("hidden00000")
        assertTrue(list.blocks(video("a", channelId = "UCbad000000000000000000000")))
        // Name catches the blank-channelId (handle-form) path, case-insensitively.
        assertTrue(list.blocks(video("b", channelId = "", channelName = "BAD CHANNEL")))
        assertTrue(list.blocks(video("hidden00000", channelId = "UCok0000000000000000000000")))
        assertFalse(list.blocks(video("c", channelId = "UCok0000000000000000000000", channelName = "Fine")))
    }

    @Test
    fun blankIdentityIsNeverBlockedAndNeverBlocksEverything() {
        val list = Blocklist().withBlockedChannel("", "").withHiddenVideo("")
        assertTrue(list.isEmpty())
        assertFalse(list.blocks(video("a", channelId = "", channelName = "")))
    }

    @Test
    fun roundTripsThroughJson() {
        val list = Blocklist()
            .withBlockedChannel("UCbad000000000000000000000", "Bad \"Channel\"")
            .withHiddenVideo("hidden00000")
        assertEquals(list, Blocklist.decode(Blocklist.encode(list)))
    }

    @Test
    fun malformedJsonDecodesToEmptyNotACrash() {
        assertEquals(Blocklist(), Blocklist.decode(""))
        assertEquals(Blocklist(), Blocklist.decode("not json"))
        assertEquals(Blocklist(), Blocklist.decode("{}"))
    }
}
