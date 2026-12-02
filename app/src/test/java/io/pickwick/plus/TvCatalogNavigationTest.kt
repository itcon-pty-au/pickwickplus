package io.pickwick.plus

import io.pickwick.plus.ui.TvCatalogStepQueue
import org.junit.Assert.assertEquals
import org.junit.Test

class TvCatalogNavigationTest {
    @Test fun heldRemoteCannotCreateAnUnboundedBacklog() {
        val queue = TvCatalogStepQueue()
        repeat(100) { queue.offer(1) }
        assertEquals(1, queue.take())
        assertEquals(0, queue.take())
    }
    @Test fun reversingDirectionReplacesPendingIntent() {
        val queue = TvCatalogStepQueue()
        queue.offer(1)
        queue.offer(-1)
        assertEquals(-1, queue.take())
        assertEquals(0, queue.take())
    }
    @Test fun leavingTheBoardClearsPendingInput() {
        val queue = TvCatalogStepQueue()
        queue.offer(1)
        queue.clear()
        assertEquals(0, queue.take())
    }
}
