package io.pickwick.plus

import io.pickwick.plus.data.KeyValueStore
import io.pickwick.plus.data.PlayerSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The sticky captions + speed choices: round-trip, and how they're applied. */
class PlayerSettingsTest {

    private class MemoryStore : KeyValueStore {
        val values = mutableMapOf<String, String>()
        override fun read(key: String): String? = values[key]
        override fun write(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }
    }

    // --- round-trip ----------------------------------------------------------

    @Test
    fun `an unset store reads as speed 1 and captions never chosen`() {
        val settings = PlayerSettings(MemoryStore())
        assertEquals(1.0f, settings.speed)
        assertNull(settings.captionsLanguage)
    }

    @Test
    fun `speed and captions survive a round-trip through the store`() {
        val store = MemoryStore()
        PlayerSettings(store).apply {
            speed = 1.5f
            captionsLanguage = "de"
        }
        // A second instance: what the next video (or the next app run) sees.
        val reread = PlayerSettings(store)
        assertEquals(1.5f, reread.speed)
        assertEquals("de", reread.captionsLanguage)
    }

    @Test
    fun `a corrupt or absurd stored speed is never handed to the player unsanitized`() {
        val store = MemoryStore()
        val settings = PlayerSettings(store)
        store.write("speed", "not-a-number")
        assertEquals(1.0f, settings.speed)
        // Absurdly high/low values snap to the nearest offered speed rather
        // than resetting to 1 — still a value the menu can show as selected.
        store.write("speed", "40")
        assertEquals(2.0f, settings.speed)
        store.write("speed", "0")
        assertEquals(0.5f, settings.speed)
    }

    @Test
    fun `NaN and infinite sanitize to the default speed`() {
        assertEquals(1.0f, PlayerSettings.sanitizeSpeed(Float.NaN))
        assertEquals(1.0f, PlayerSettings.sanitizeSpeed(Float.POSITIVE_INFINITY))
        assertEquals(1.0f, PlayerSettings.sanitizeSpeed(Float.NEGATIVE_INFINITY))
    }

    @Test
    fun `a negative speed snaps to the lowest offered speed, not the default`() {
        assertEquals(0.5f, PlayerSettings.sanitizeSpeed(-1.0f))
    }

    @Test
    fun `an off-menu value snaps to the nearest offered speed`() {
        assertEquals(1.25f, PlayerSettings.sanitizeSpeed(1.3f))
        assertEquals(1.75f, PlayerSettings.sanitizeSpeed(1.8f))
        assertEquals(2.0f, PlayerSettings.sanitizeSpeed(40f))
    }

    @Test
    fun `every offered speed stores and reads back exactly`() {
        val store = MemoryStore()
        val settings = PlayerSettings(store)
        PlayerSettings.SPEEDS.forEach { option ->
            settings.speed = option
            assertEquals(option, settings.speed)
        }
    }

    // --- language ranking ---------------------------------------------------

    @Test
    fun `no choice yet and an explicit off both mean disable the text track`() {
        assertNull(PlayerSettings.preferredLanguages(null, listOf("en"), "en"))
        assertNull(PlayerSettings.preferredLanguages(PlayerSettings.CAPTIONS_OFF, listOf("en"), "en"))
    }

    @Test
    fun `the chosen language leads, then the device language, then what the video has`() {
        assertEquals(
            listOf("de", "en", "fr"),
            PlayerSettings.preferredLanguages("de", listOf("en", "fr", "de"), "en")
        )
    }

    @Test
    fun `a video without the chosen language still gets captions via the fallbacks`() {
        // "de" is kept as the ask (it costs nothing) but "en" — the device
        // language — is what this video can actually satisfy.
        assertEquals(
            listOf("de", "en"),
            PlayerSettings.preferredLanguages("de", listOf("en"), "en")
        )
    }

    @Test
    fun `blank tags are dropped rather than offered to the track selector`() {
        assertEquals(
            listOf("en"),
            PlayerSettings.preferredLanguages("en", listOf("", "en"), "")
        )
    }

    // --- quality caps --------------------------------------------------------

    @Test
    fun `an unset store reads the wifi and data-saver defaults`() {
        val settings = PlayerSettings(MemoryStore())
        assertEquals(PlayerSettings.DEFAULT_QUALITY_WIFI, settings.qualityWifi)
        assertEquals(PlayerSettings.DEFAULT_QUALITY_METERED, settings.qualityMetered)
    }

    @Test
    fun `quality caps survive a round-trip and drive the network pick`() {
        val store = MemoryStore()
        PlayerSettings(store).apply {
            qualityWifi = 720
            qualityMetered = 360
        }
        val reread = PlayerSettings(store)
        assertEquals(720, reread.qualityCap(metered = false))
        assertEquals(360, reread.qualityCap(metered = true))
    }

    @Test
    fun `a corrupt stored quality snaps to an offered cap`() {
        val store = MemoryStore()
        val settings = PlayerSettings(store)
        store.values["quality_wifi"] = "999999"
        assertEquals(2160, settings.qualityWifi)
        store.values["quality_wifi"] = "-5"
        assertEquals(PlayerSettings.DEFAULT_QUALITY_WIFI, settings.qualityWifi)
        store.values["quality_wifi"] = "garbage"
        assertEquals(PlayerSettings.DEFAULT_QUALITY_WIFI, settings.qualityWifi)
    }
}
