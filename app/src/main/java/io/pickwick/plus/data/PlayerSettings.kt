package io.pickwick.plus.data

/**
 * The two sticky player choices — subtitle language and playback speed — kept
 * behind a tiny key/value seam instead of touching SharedPreferences directly.
 * The seam exists for one reason: the round-trip and the language-preference
 * ranking are the parts that can actually be wrong, and this way the JVM tests
 * exercise them without Robolectric.
 */
interface KeyValueStore {
    fun read(key: String): String?
    fun write(key: String, value: String?)
}

/** SharedPreferences-backed store; the only implementation the app ships.
 *  The file name is a parameter because the app lock keeps its own prefs file.
 *  [scoped] stores belong to the active profile (the default — player settings
 *  are personal); device-level files (the TV lock, profile PINs) pass false. */
class PrefsStore(
    context: android.content.Context,
    name: String = "player",
    scoped: Boolean = true,
    profileId: String? = null
) : KeyValueStore {
    private val prefs =
        if (scoped) ProfileStore.prefsFor(context, name, profileId)
        else context.applicationContext
            .getSharedPreferences(name, android.content.Context.MODE_PRIVATE)

    override fun read(key: String): String? = prefs.getString(key, null)

    override fun write(key: String, value: String?) {
        prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply()
    }
}

class PlayerSettings(private val store: KeyValueStore) {

    companion object {
        private const val KEY_CAPTIONS_LANGUAGE = "captions_language"
        private const val KEY_SPEED = "speed"
        private const val KEY_ASKED_NOTIFICATION_PERMISSION = "asked_notification_permission"
        private const val KEY_QUALITY_WIFI = "quality_wifi"
        private const val KEY_QUALITY_METERED = "quality_metered"

        /** The speeds [sanitizeSpeed] snaps to; 1.0 is the default. */
        val SPEEDS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)

        /** Height caps the quality settings offer, best first. */
        val QUALITIES = listOf(2160, 1440, 1080, 720, 480, 360)

        /** Wi-Fi default: the ceiling the app always used. */
        const val DEFAULT_QUALITY_WIFI = 1080

        /** Metered default: the data-saver half of the feature — a cellular
         *  stream at 480p is a fraction of 1080p's bytes and still legible on
         *  a phone. Raise it in the player's quality menu to opt out. */
        const val DEFAULT_QUALITY_METERED = 480

        /** Same snapping idea as [sanitizeSpeed], for stored height caps. */
        fun sanitizeQuality(value: Int, fallback: Int): Int {
            if (value <= 0) return fallback
            return QUALITIES.minByOrNull { kotlin.math.abs(it - value) } ?: fallback
        }

        /** "Off", the sentinel written for a deliberate no-subtitles choice. */
        const val CAPTIONS_OFF = "off"

        /**
         * Guard against a corrupt/absurd stored value ever reaching ExoPlayer.
         * Snaps to the nearest offered speed rather than merely range-checking,
         * so a value that drifted off an exact SPEEDS entry (rounding, a future
         * app version pruning an option) still lands on one the menu can show
         * as selected.
         */
        fun sanitizeSpeed(value: Float): Float {
            if (value.isNaN() || value.isInfinite()) return 1.0f
            return SPEEDS.minByOrNull { kotlin.math.abs(it - value) } ?: 1.0f
        }

        /**
         * Ranked preferred-text-languages for ExoPlayer, given the sticky
         * choice, what this video offers, and the device locale. Null means
         * "captions off" — the caller disables the text track instead.
         *
         * The chosen language leads; the device language is the fallback for a
         * video that doesn't carry it; the video's own tracks tail the list so
         * "on" never silently means "nothing" when neither is available.
         */
        fun preferredLanguages(
            chosen: String?,
            available: List<String>,
            deviceLanguage: String
        ): List<String>? {
            if (chosen.isNullOrBlank() || chosen == CAPTIONS_OFF) return null
            return (listOf(chosen, deviceLanguage) + available)
                .filter { it.isNotBlank() }
                .distinct()
        }
    }

    /**
     * Language tag of the wanted subtitle track, [CAPTIONS_OFF] for an
     * explicit off, or null when the user has never chosen (also off, but not
     * a decision — kept distinct in case a default-on setting arrives later).
     */
    var captionsLanguage: String?
        get() = store.read(KEY_CAPTIONS_LANGUAGE)
        set(value) = store.write(KEY_CAPTIONS_LANGUAGE, value)

    var speed: Float
        get() = sanitizeSpeed(store.read(KEY_SPEED)?.toFloatOrNull() ?: 1.0f)
        set(value) = store.write(KEY_SPEED, sanitizeSpeed(value).toString())

    /** Whether the POST_NOTIFICATIONS prompt has already been shown once. */
    var askedNotificationPermission: Boolean
        get() = store.read(KEY_ASKED_NOTIFICATION_PERMISSION) == "true"
        set(value) = store.write(KEY_ASKED_NOTIFICATION_PERMISSION, if (value) "true" else null)

    /** Height cap for streams fetched over Wi-Fi (unmetered networks). */
    var qualityWifi: Int
        get() = sanitizeQuality(
            store.read(KEY_QUALITY_WIFI)?.toIntOrNull() ?: DEFAULT_QUALITY_WIFI,
            DEFAULT_QUALITY_WIFI
        )
        set(value) = store.write(
            KEY_QUALITY_WIFI, sanitizeQuality(value, DEFAULT_QUALITY_WIFI).toString()
        )

    /** Height cap on metered networks — the data-saver control. */
    var qualityMetered: Int
        get() = sanitizeQuality(
            store.read(KEY_QUALITY_METERED)?.toIntOrNull() ?: DEFAULT_QUALITY_METERED,
            DEFAULT_QUALITY_METERED
        )
        set(value) = store.write(
            KEY_QUALITY_METERED, sanitizeQuality(value, DEFAULT_QUALITY_METERED).toString()
        )

    /** The cap that applies right now, given the active network's metering. */
    fun qualityCap(metered: Boolean): Int = if (metered) qualityMetered else qualityWifi
}
