package io.pickwick.plus

import io.pickwick.plus.data.ModelCatalog
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The model picker shows only what Discover can actually use: major-provider,
 * text-out, structured-output models — the newest few of each, in provider
 * order — never routing variants or image generators.
 */
class ModelCatalogTest {

    private fun model(
        id: String,
        created: Long = 1,
        structured: Boolean = true,
        outputs: List<String> = listOf("text"),
        prompt: String = "0.000001",
        completion: String = "0.000002",
        name: String = "Provider: ${id.substringAfter('/')}"
    ) = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("created", created)
        .put("architecture", JSONObject().put("output_modalities", JSONArray(outputs)))
        .put("pricing", JSONObject().put("prompt", prompt).put("completion", completion))
        .put(
            "supported_parameters",
            JSONArray(if (structured) listOf("temperature", "structured_outputs") else listOf("temperature"))
        )

    private fun catalog(vararg models: JSONObject) =
        JSONObject().put("data", JSONArray(models.toList())).toString()

    @Test
    fun keepsOnlyUsableMajorProviderModels() {
        val ids = ModelCatalog.parse(
            catalog(
                model("google/gemini-good"),
                model("google/gemini-good:free"),
                model("google/gemini-good:batch"),
                model("~google/gemini-latest"),
                model("google/no-schema", structured = false),
                model("google/image-gen", outputs = listOf("image", "text")),
                model("someco/unknown-provider"),
                model("openai/router", prompt = "-1")
            )
        ).map { it.id }
        assertEquals(listOf("google/gemini-good"), ids)
    }

    @Test
    fun groupsInProviderOrderNewestFirstCapped() {
        val models = ModelCatalog.parse(
            catalog(
                model("google/g-old", created = 1),
                model("anthropic/a1", created = 5),
                *(1..6).map { model("openai/o$it", created = it.toLong()) }.toTypedArray(),
                model("google/g-new", created = 9)
            )
        )
        assertEquals(
            listOf("anthropic/a1", "openai/o6", "openai/o5", "openai/o4", "openai/o3", "google/g-new", "google/g-old"),
            models.map { it.id }
        )
        assertEquals(ModelCatalog.PROVIDERS.size, ModelCatalog.PROVIDERS.keys.toSet().size)
    }

    @Test
    fun nameDropsTheProviderPrefix() {
        val m = ModelCatalog.parse(catalog(model("google/gemini-3.8-flash", name = "Google: Gemini 3.8 Flash"))).single()
        assertEquals("Gemini 3.8 Flash", m.name)
    }

    @Test
    fun runCostUsesTypicalTokenCounts() {
        // 5000 × $0.75/M + 2500 × $3.75/M = $0.013125
        val m = ModelCatalog.parse(
            catalog(model("google/flash", prompt = "0.00000075", completion = "0.00000375"))
        ).single()
        assertEquals(0.013125, m.runCostUsd, 1e-9)
        assertEquals("≈1.3¢ per run", ModelCatalog.formatRunCost(m.runCostUsd))
    }

    @Test
    fun costFormatting() {
        assertEquals("free", ModelCatalog.formatRunCost(0.0))
        assertEquals("<0.1¢ per run", ModelCatalog.formatRunCost(0.0004))
        assertEquals("≈2¢ per run", ModelCatalog.formatRunCost(0.02))
        assertEquals("≈$0.18 per run", ModelCatalog.formatRunCost(0.18))
    }

    @Test
    fun malformedCatalogIsEmptyNotACrash() {
        assertTrue(ModelCatalog.parse("<html>").isEmpty())
        assertTrue(ModelCatalog.parse("{}").isEmpty())
    }

    @Test
    fun cacheRoundTrips() {
        val models = ModelCatalog.parse(catalog(model("anthropic/a", created = 3), model("qwen/q", created = 2)))
        assertEquals(models, ModelCatalog.decode(ModelCatalog.encode(models)))
        assertTrue(ModelCatalog.decode("garbage").isEmpty())
    }
}
