package io.pickwick.plus

import io.pickwick.plus.data.WatchProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The stored form is a hand-rolled string, and the finished threshold decides
 * whether a video resumes or restarts — both worth pinning down.
 */
class WatchProgressTest {

    @Test
    fun encodeDecodeRoundTrip() {
        val p = WatchProgress(90_000, 600_000, 1_700_000_000_000)
        assertEquals(p, WatchProgress.decode(WatchProgress.encode(p)))
    }

    @Test
    fun legacyTwoFieldFormDecodesWithoutTimestamp() {
        val p = WatchProgress.decode("500|1000")
        assertEquals(WatchProgress(500, 1000, 0), p)
    }

    @Test
    fun garbageDecodesToNull() {
        assertNull(WatchProgress.decode(""))
        assertNull(WatchProgress.decode("500"))
        assertNull(WatchProgress.decode("abc|1000"))
        assertNull(WatchProgress.decode("500|abc"))
    }

    @Test
    fun finishedIsNinetyEightPercent() {
        assertTrue(WatchProgress(980, 1000).isFinished)
        assertFalse(WatchProgress(979, 1000).isFinished)
        // Cut off at 91% must stay resumable, not count as watched.
        assertFalse(WatchProgress(910, 1000).isFinished)
    }

    @Test
    fun unknownDurationIsNeitherProgressNorFinished() {
        val p = WatchProgress(5_000, 0)
        assertEquals(0f, p.fraction, 0f)
        assertFalse(p.isFinished)
    }
}
