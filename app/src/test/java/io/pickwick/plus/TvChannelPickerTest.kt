package io.pickwick.plus

import android.view.KeyEvent
import io.pickwick.plus.ui.TvChannelChoice
import io.pickwick.plus.ui.filterTvChannels
import io.pickwick.plus.ui.tvPickerNeighbor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TvChannelPickerTest {
    private val choices = listOf(
        TvChannelChoice("z", "Zebra Science", "Channel"),
        TvChannelChoice("a", "Alpha Science", "Channel", favorite = true),
        TvChannelChoice("b", "Beta Cooking", "Channel", favorite = true)
    )

    @Test fun searchMatchesAllWordsIgnoringCaseAndSpacing() {
        assertEquals(listOf("a"), filterTvChannels(choices, "  SCI alpha  ", false, false).map { it.key })
    }
    @Test fun sortingDoesNotChangeTheSavedBoardOrder() {
        assertEquals(listOf("a", "b", "z"), filterTvChannels(choices, "", true, false).map { it.key })
        assertEquals(listOf("z", "a", "b"), filterTvChannels(choices, "", false, false).map { it.key })
    }
    @Test fun favoritesAndSearchCanBeCombined() {
        assertEquals(listOf("a"), filterTvChannels(choices, "science", false, true).map { it.key })
        assertEquals(emptyList<TvChannelChoice>(), filterTvChannels(choices, "missing", true, true))
    }
    @Test fun typeFiltersDoNotMixChannelsTopicsAndPlaylists() {
        val mixed = choices + listOf(
            TvChannelChoice("topic", "Science", "Topic"),
            TvChannelChoice("playlist", "Science course", "Playlist")
        )
        assertEquals(listOf("topic"), filterTvChannels(mixed, "science", false, false, "Topic").map { it.key })
        assertEquals(listOf("playlist"), filterTvChannels(mixed, "", false, false, "Playlist").map { it.key })
        assertEquals(listOf("z", "a", "b"), filterTvChannels(mixed, "", false, false, "Channel").map { it.key })
    }
    @Test fun incompleteFinalRowStaysReachableAndDoesNotEscapeToToolbar() {
        assertEquals(42, tvPickerNeighbor(39, KeyEvent.KEYCODE_DPAD_DOWN, 43, 5))
        assertEquals(42, tvPickerNeighbor(42, KeyEvent.KEYCODE_DPAD_DOWN, 43, 5))
        assertEquals(42, tvPickerNeighbor(42, KeyEvent.KEYCODE_DPAD_RIGHT, 43, 5))
        assertEquals(40, tvPickerNeighbor(40, KeyEvent.KEYCODE_DPAD_LEFT, 43, 5))
        assertNull(tvPickerNeighbor(2, KeyEvent.KEYCODE_DPAD_UP, 43, 5))
    }
}
