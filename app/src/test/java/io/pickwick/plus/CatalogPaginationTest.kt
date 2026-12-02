package io.pickwick.plus

import io.pickwick.plus.data.Video
import io.pickwick.plus.ui.appendCatalogPage
import io.pickwick.plus.ui.retainCatalogDepth
import org.junit.Assert.assertEquals
import org.junit.Test

class CatalogPaginationTest {
    @Test fun refreshRetainsPreviouslyLoadedPagesBehindTheFreshHead() {
        val cached = (1..60).map { Video.minimal("video$it") }
        val fresh = listOf(Video.minimal("new")) + cached.take(30)
        val refreshed = retainCatalogDepth(cached, fresh, hasMore = true)
        assertEquals(61, refreshed.size)
        assertEquals("new", refreshed.first().id)
        assertEquals(cached.drop(30), refreshed.takeLast(30))
    }

    @Test fun completeSourceSnapshotCanRemoveDeletedItems() {
        val cached = listOf("a", "deleted", "b").map { Video.minimal(it) }
        val complete = listOf("b", "a").map { Video.minimal(it) }
        assertEquals(complete, retainCatalogDepth(cached, complete, hasMore = false))
    }

    @Test fun overlappingPageKeepsExistingOrderAndFocusIndex() {
        val existing = listOf("c", "a", "b").map { Video.minimal(it) }
        val next = listOf("b", "a", "d", "e", "d").map { Video.minimal(it) }
        val expanded = appendCatalogPage(existing, next)
        assertEquals(listOf("c", "a", "b", "d", "e"), expanded.map { it.id })
        assertEquals(existing[1], expanded[1])
    }

    @Test fun duplicateOrEmptyPageCannotInflateDisplayedCount() {
        val existing = listOf("a", "b").map { Video.minimal(it) }
        assertEquals(existing, appendCatalogPage(existing, existing))
        assertEquals(existing, appendCatalogPage(existing, emptyList()))
    }
}
