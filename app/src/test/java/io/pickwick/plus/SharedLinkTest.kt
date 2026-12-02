package io.pickwick.plus

import io.pickwick.plus.data.YouTubeRepository
import io.pickwick.plus.ui.isTransientDownloadError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** External links (tapped or shared) → the canonical watch URL. */
class SharedLinkTest {

    private val canonical = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"

    @Test
    fun `every link shape YouTube hands out resolves to the watch URL`() {
        listOf(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://m.youtube.com/watch?v=dQw4w9WgXcQ&t=42s",
            "http://youtube.com/watch?feature=share&v=dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ?si=abc123",
            "https://www.youtube.com/shorts/dQw4w9WgXcQ",
            "https://www.youtube.com/live/dQw4w9WgXcQ?feature=share"
        ).forEach { url ->
            assertEquals(url, canonical, YouTubeRepository.watchUrlIn(url))
        }
    }

    @Test
    fun `a share-sheet message with words around the URL still resolves`() {
        assertEquals(
            canonical,
            YouTubeRepository.watchUrlIn("Check this out!\nhttps://youtu.be/dQw4w9WgXcQ\n")
        )
    }

    @Test
    fun `non-video and malformed links resolve to nothing`() {
        assertNull(YouTubeRepository.watchUrlIn("https://www.youtube.com/@veritasium"))
        assertNull(YouTubeRepository.watchUrlIn("https://example.com/watch?v=short"))
        assertNull(YouTubeRepository.watchUrlIn("just some text"))
        // 12+ chars after the marker is not an id — it must not be truncated
        // into a wrong-but-plausible one.
        assertNull(YouTubeRepository.watchUrlIn("https://youtu.be/dQw4w9WgXcQZoops"))
    }
}

/** Which download failures the connectivity-return sweep may retry. */
class TransientDownloadErrorTest {

    @Test
    fun `network-shaped failures are transient`() {
        assertTrue(isTransientDownloadError("timeout"))
        assertTrue(isTransientDownloadError("SocketTimeoutException"))
        assertTrue(isTransientDownloadError("Unable to resolve host"))
        assertTrue(isTransientDownloadError("HTTP 403"))
        assertTrue(isTransientDownloadError("empty chunk at 1048576"))
        // Stranded entries carry no error at all — still worth resuming.
        assertTrue(isTransientDownloadError(null))
    }

    @Test
    fun `permanent failures are not retried automatically`() {
        assertFalse(isTransientDownloadError("ReCaptchaException: reCaptcha challenge requested"))
        assertFalse(isTransientDownloadError("Content not available"))
        assertFalse(isTransientDownloadError("This video is unavailable"))
        assertFalse(isTransientDownloadError("Private video"))
    }
}
