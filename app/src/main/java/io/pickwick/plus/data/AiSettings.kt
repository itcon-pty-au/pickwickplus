package io.pickwick.plus.data

/**
 * OpenRouter credentials for music Discover. Device-level, not per-profile:
 * the key is the owner's billing account, not part of anyone's board — and it
 * is deliberately NOT part of [BoardConfig]'s "Send to TV" envelope, and the
 * prefs file is excluded from cloud backup (see backup rules). Entered in the
 * app, never built in: the APK is a public release asset.
 */
class AiSettings(private val store: KeyValueStore) {

    companion object {
        /** The unscoped prefs file name — referenced by the backup exclusions. */
        const val PREFS_NAME = "ai"

        private const val KEY_API_KEY = "openrouter_api_key"
        private const val KEY_MODEL = "openrouter_model"

        /**
         * Fast, cheap, broad world knowledge, and supports structured output
         * on OpenRouter (verified against the live catalog 2026-10-09). Any
         * slug that supports `response_format: json_schema` works.
         */
        const val DEFAULT_MODEL = "google/gemini-3.8-flash"
    }

    var apiKey: String
        get() = store.read(KEY_API_KEY).orEmpty()
        set(value) = store.write(KEY_API_KEY, value.trim().ifBlank { null })

    var model: String
        get() = store.read(KEY_MODEL)?.takeIf { it.isNotBlank() } ?: DEFAULT_MODEL
        // Blank means "back to the default", not "no model".
        set(value) = store.write(KEY_MODEL, value.trim().ifBlank { null })

    val isConfigured: Boolean get() = apiKey.isNotBlank()
}
