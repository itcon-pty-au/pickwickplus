package io.pickwick.plus.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * The one LLM call in the app: OpenRouter's OpenAI-compatible chat endpoint,
 * asked for a JSON-schema-constrained answer. Plain OkHttp + org.json — no SDK
 * for a single POST.
 */
class OpenRouterClient {

    /** A failure worth showing as-is: the message is already user-facing. */
    class AiException(message: String) : Exception(message)

    /**
     * The shared client's DNS and dispatcher, but LLM-sized timeouts: a
     * long structured answer can take most of a minute to generate, and
     * the shared 20 s read timeout would cut it off.
     */
    private val client = Http.client.newBuilder()
        .readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(150, TimeUnit.SECONDS)
        .build()

    /**
     * Sends [system] + [user] and returns the model's message content, which
     * [schema] constrains to JSON. `require_parameters` keeps OpenRouter from
     * routing to a provider that would silently ignore the schema.
     */
    suspend fun completeJson(
        apiKey: String,
        model: String,
        system: String,
        user: String,
        schemaName: String,
        schema: JSONObject
    ): String = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("model", model)
            .put(
                "messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", user))
            )
            .put(
                "response_format", JSONObject()
                    .put("type", "json_schema")
                    .put(
                        "json_schema", JSONObject()
                            .put("name", schemaName)
                            .put("strict", true)
                            .put("schema", schema)
                    )
            )
            .put("provider", JSONObject().put("require_parameters", true))
            // Some variety between Regenerate presses, still mostly on-taste.
            .put("temperature", 0.8)
        val request = Request.Builder()
            .url(ENDPOINT)
            .header("Authorization", "Bearer $apiKey")
            // OpenRouter's optional app attribution.
            .header("X-Title", "Pickwick+")
            .post(body.toString().toRequestBody(JSON))
            .build()
        val (code, text) = client.newCall(request).await().use { it.code to it.body?.string().orEmpty() }
        if (code !in 200..299) throw AiException(errorMessage(code, text))
        val root = runCatching { JSONObject(text) }.getOrNull()
            ?: throw AiException("OpenRouter sent an unreadable response")
        // OpenRouter can report a provider failure inside a 200.
        root.optJSONObject("error")?.let { throw AiException(errorMessage(code, text)) }
        root.optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message")?.optString("content")
            ?.takeIf { it.isNotBlank() }
            ?: throw AiException("The model returned an empty answer — try Regenerate")
    }

    companion object {
        private const val ENDPOINT = "https://openrouter.ai/api/v1/chat/completions"
        private val JSON = "application/json".toMediaType()

        /** OpenRouter's error envelope → a sentence for the screen. */
        internal fun errorMessage(code: Int, body: String): String {
            val detail = runCatching {
                JSONObject(body).optJSONObject("error")?.optString("message")
            }.getOrNull()?.takeIf { it.isNotBlank() }
            return when (code) {
                401 -> "OpenRouter rejected the API key — check it in AI settings"
                402 -> "Your OpenRouter account is out of credits"
                429 -> "OpenRouter is rate-limiting — try again in a minute"
                // 404: usually "no endpoints support the requested parameters",
                // i.e. this model can't do structured output.
                404 -> "Model not available with structured output" +
                    (detail?.let { ": $it" } ?: "") + " — pick another in AI settings"
                else -> detail ?: "OpenRouter error $code"
            }
        }
    }
}
