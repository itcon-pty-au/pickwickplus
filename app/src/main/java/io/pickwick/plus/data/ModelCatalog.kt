package io.pickwick.plus.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** One model the settings picker offers. Prices are USD per token. */
data class AiModel(
    val id: String,
    val name: String,
    val provider: String,
    val promptPrice: Double,
    val completionPrice: Double,
    val createdSec: Long
) {
    /** What one Discover run costs on this model, roughly. */
    val runCostUsd: Double
        get() = ModelCatalog.RUN_PROMPT_TOKENS * promptPrice +
            ModelCatalog.RUN_COMPLETION_TOKENS * completionPrice
}

/**
 * The model picker's list: OpenRouter's public catalog (no key needed),
 * narrowed to what Discover can use — text-out models that support
 * structured output — from the major providers, newest few of each. The
 * catalog has hundreds of entries; nobody wants to scroll them on a phone,
 * and a custom id remains possible for anything left out.
 */
object ModelCatalog {

    /** Provider slug → display name, in picker order. */
    val PROVIDERS: Map<String, String> = linkedMapOf(
        "anthropic" to "Anthropic",
        "openai" to "OpenAI",
        "google" to "Google",
        "x-ai" to "xAI",
        "deepseek" to "DeepSeek",
        "meta-llama" to "Meta",
        "mistralai" to "Mistral",
        "qwen" to "Qwen"
    )

    /** Newest models kept per provider. */
    internal const val PER_PROVIDER = 4

    /** A typical Discover run: ~150 titles in, ~30 picks with notes out. */
    internal const val RUN_PROMPT_TOKENS = 5_000
    internal const val RUN_COMPLETION_TOKENS = 2_500

    private const val URL = "https://openrouter.ai/api/v1/models"

    /**
     * OpenRouter's /models answer → the picker list, grouped in [PROVIDERS]
     * order, newest first within a provider. Skips routing variants
     * (`:free`, `:batch`, `:nitro` — same model, different terms), `~` alias
     * slugs, anything without structured output, and image/audio generators.
     */
    fun parse(json: String): List<AiModel> {
        val data = runCatching { JSONObject(json).optJSONArray("data") }.getOrNull() ?: return emptyList()
        val all = (0 until data.length()).mapNotNull { i -> data.optJSONObject(i)?.let(::model) }
        return PROVIDERS.keys.flatMap { provider ->
            all.filter { it.provider == provider }
                .sortedByDescending { it.createdSec }
                .take(PER_PROVIDER)
        }
    }

    private fun model(o: JSONObject): AiModel? {
        val id = o.optString("id")
        if (id.isBlank() || ':' in id || id.startsWith("~")) return null
        val provider = id.substringBefore('/')
        if (provider !in PROVIDERS) return null
        if (!o.optJSONArray("supported_parameters").contains("structured_outputs")) return null
        val outputs = o.optJSONObject("architecture")?.optJSONArray("output_modalities")
        if (outputs != null && (outputs.length() != 1 || outputs.optString(0) != "text")) return null
        val pricing = o.optJSONObject("pricing") ?: return null
        val prompt = pricing.optString("prompt").toDoubleOrNull() ?: return null
        val completion = pricing.optString("completion").toDoubleOrNull() ?: return null
        // OpenRouter marks a few router-style entries with negative prices.
        if (prompt < 0 || completion < 0) return null
        return AiModel(
            id = id,
            // "Google: Gemini 3.8 Flash" — the provider is already the group header.
            name = o.optString("name").substringAfter(": ").ifBlank { id },
            provider = provider,
            promptPrice = prompt,
            completionPrice = completion,
            createdSec = o.optLong("created", 0)
        )
    }

    private fun JSONArray?.contains(value: String): Boolean =
        this != null && (0 until length()).any { optString(it) == value }

    /** "≈1.3¢ per run", "≈$0.18 per run", "free". */
    fun formatRunCost(usd: Double): String = when {
        usd <= 0.0 -> "free"
        usd < 0.001 -> "<0.1¢ per run"
        usd < 0.10 -> "≈%.1f¢ per run".format(java.util.Locale.US, usd * 100).replace(".0¢", "¢")
        else -> "≈$%.2f per run".format(java.util.Locale.US, usd)
    }

    internal fun encode(models: List<AiModel>): String = JSONArray().apply {
        models.forEach { m ->
            put(JSONObject()
                .put("id", m.id).put("name", m.name).put("provider", m.provider)
                .put("prompt", m.promptPrice).put("completion", m.completionPrice)
                .put("created", m.createdSec))
        }
    }.toString()

    internal fun decode(json: String): List<AiModel> = runCatching {
        val a = JSONArray(json)
        (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            AiModel(
                id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null,
                name = o.optString("name"),
                provider = o.optString("provider"),
                promptPrice = o.optDouble("prompt", 0.0),
                completionPrice = o.optDouble("completion", 0.0),
                createdSec = o.optLong("created", 0)
            )
        }
    }.getOrElse { emptyList() }

    /** The live catalog. Public endpoint — no key, no cost. */
    suspend fun fetch(): List<AiModel> = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(URL).build()
        val body = Http.client.newCall(request).await().use { resp ->
            if (!resp.isSuccessful) throw java.io.IOException("models HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
        parse(body).ifEmpty { throw java.io.IOException("models list was empty") }
    }
}

/**
 * The last fetched picker list, so Settings opens with models on screen —
 * offline too — and the network refresh happens behind it. Device-level and
 * not secret (it's a public catalog), so it may be backed up.
 */
class ModelCatalogStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("ai_models", Context.MODE_PRIVATE)

    fun load(): List<AiModel> = ModelCatalog.decode(prefs.getString(KEY_MODELS, null).orEmpty())

    val fetchedMs: Long get() = prefs.getLong(KEY_FETCHED, 0)

    val isStale: Boolean
        get() = System.currentTimeMillis() - fetchedMs > TTL_MS

    fun save(models: List<AiModel>) {
        prefs.edit()
            .putString(KEY_MODELS, ModelCatalog.encode(models))
            .putLong(KEY_FETCHED, System.currentTimeMillis())
            .apply()
    }

    companion object {
        private const val KEY_MODELS = "models"
        private const val KEY_FETCHED = "fetched_ms"

        /** New models land weekly at most; once a day is plenty. */
        private const val TTL_MS = 24 * 60 * 60 * 1000L
    }
}
