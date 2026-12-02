package io.pickwick.plus

import io.pickwick.plus.data.YouTubeRepository.Chapter
import org.junit.Assert.assertEquals
import org.junit.Test

/** Which chapter the playhead is in — drives the chip and the list highlight. */
class ChapterTest {

    private val chapters = listOf(
        Chapter("Intro", 0),
        Chapter("Middle", 60_000),
        Chapter("End", 120_000)
    )

    @Test
    fun `position lands in the chapter whose start it passed`() {
        assertEquals(0, Chapter.indexAt(chapters, 0))
        assertEquals(0, Chapter.indexAt(chapters, 59_999))
        assertEquals(1, Chapter.indexAt(chapters, 60_000))
        assertEquals(2, Chapter.indexAt(chapters, 500_000))
    }

    @Test
    fun `before the first marker there is no current chapter`() {
        // Chapters need not start at 0:00.
        val late = listOf(Chapter("First", 30_000))
        assertEquals(-1, Chapter.indexAt(late, 10_000))
    }

    @Test
    fun `no chapters means no current chapter`() {
        assertEquals(-1, Chapter.indexAt(emptyList(), 10_000))
    }
}
