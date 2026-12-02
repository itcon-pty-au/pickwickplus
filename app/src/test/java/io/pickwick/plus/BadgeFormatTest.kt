package io.pickwick.plus

import io.pickwick.plus.ui.formatBadgeDate
import io.pickwick.plus.ui.formatViews
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BadgeFormatTest {

    @Test
    fun viewsCollapseToShortMagnitudes() {
        assertEquals("", formatViews(-1))
        assertEquals("0", formatViews(0))
        assertEquals("999", formatViews(999))
        assertEquals("1K", formatViews(1_000))
        assertEquals("1.2K", formatViews(1_234))
        assertEquals("45K", formatViews(45_678))
        assertEquals("999K", formatViews(999_999))
        assertEquals("1M", formatViews(1_000_000))
        assertEquals("1.2M", formatViews(1_234_567))
        assertEquals("12M", formatViews(12_345_678))
    }

    @Test
    fun badgeDateIsDayMonthOrEmptyWhenUnknown() {
        assertEquals("", formatBadgeDate(0))
        assertEquals("", formatBadgeDate(-5))
        // Locale-dependent month name; the shape (day + short month) is what
        // matters, so assert on the parts rather than one locale's spelling.
        val text = formatBadgeDate(1_700_000_000_000L)
        assertTrue(text.isNotBlank())
        assertTrue(text.split(" ").size == 2)
    }
}
