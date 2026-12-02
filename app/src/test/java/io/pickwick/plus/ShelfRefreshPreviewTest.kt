package io.pickwick.plus

import io.pickwick.plus.data.Video
import io.pickwick.plus.ui.BoardViewModel
import org.junit.Assert.assertEquals
import org.junit.Test

class ShelfRefreshPreviewTest {
    @Test fun partialRefreshCannotShrinkOrReorderACachedShelf() {
        val cached = (1..30).map { Video.minimal("cached-$it", "Cached $it") }
        val partial = listOf(Video.minimal("new-upload", "New upload"))
        assertEquals(cached, BoardViewModel.refreshPreview(cached, partial))
    }

    @Test fun uncachedShelfStillPaintsItsQuickResult() {
        val partial = listOf(Video.minimal("new-upload", "New upload"))
        assertEquals(partial, BoardViewModel.refreshPreview(emptyList(), partial))
    }
}
