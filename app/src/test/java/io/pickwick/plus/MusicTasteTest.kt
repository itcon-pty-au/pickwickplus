package io.pickwick.plus

import io.pickwick.plus.data.AiSettings
import io.pickwick.plus.data.DiscoverCacheStore
import io.pickwick.plus.data.KeyValueStore
import io.pickwick.plus.data.MusicTaste
import io.pickwick.plus.data.OpenRouterClient
import io.pickwick.plus.data.TastePick
import io.pickwick.plus.data.TasteProfile
import io.pickwick.plus.data.TasteStyle
import io.pickwick.plus.data.Video
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Music Discover's contracts: what reaches the model, how its answer is read,
 * and — the part that decides whether a row is the right song — which search
 * hit a named recording matches.
 */
class MusicTasteTest {

    private fun video(
        id: String,
        title: String,
        channel: String = "Someone",
        duration: Long = 240
    ) = Video(
        id = id,
        url = "https://www.youtube.com/watch?v=$id",
        title = title,
        channelName = channel,
        channelId = "",
        durationSeconds = duration,
        publishedMs = 0,
        thumbnailUrl = null
    )

    // ---- prompt input ----

    @Test
    fun cleanTitleStripsPresentationNoiseButKeepsMusicalInfo() {
        assertEquals("Massive Attack - Teardrop", MusicTaste.cleanTitle("Massive Attack - Teardrop (Official Music Video)"))
        assertEquals("Portishead - Roads", MusicTaste.cleanTitle("Portishead - Roads [4K Remastered]"))
        assertEquals("Song (feat. Someone)", MusicTaste.cleanTitle("Song (feat. Someone) (Lyrics)"))
        assertEquals("Roads (Live at Roseland)", MusicTaste.cleanTitle("Roads (Live at Roseland) [HD]"))
    }

    @Test
    fun cleanTitleNeverReturnsBlank() {
        assertEquals("(Official Video)", MusicTaste.cleanTitle("(Official Video)"))
    }

    @Test
    fun cleanChannelDropsTopicAndVevo() {
        assertEquals("Portishead", MusicTaste.cleanChannel("Portishead - Topic"))
        assertEquals("Portishead", MusicTaste.cleanChannel("PortisheadVEVO"))
        assertEquals("Björk", MusicTaste.cleanChannel("Björk"))
    }

    @Test
    fun sampleSpreadsOverTheWholeListAndDedupes() {
        val videos = (0 until 300).map { video("v$it", "t$it") }
        val sample = MusicTaste.sample(videos + videos.take(10), max = 100)
        assertEquals(100, sample.size)
        assertEquals("v0", sample.first().id)
        assertTrue("reaches the end of the list", sample.last().id.removePrefix("v").toInt() >= 290)
        assertEquals(sample.size, sample.map { it.id }.toSet().size)
    }

    @Test
    fun userPromptListsSongsAndAvoids() {
        val prompt = MusicTaste.userPrompt(
            "Night drive",
            listOf(video("a", "Teardrop (Official Video)", "Massive Attack - Topic")),
            listOf(TastePick("Morcheeba", "The Sea"))
        )
        assertTrue(prompt.contains("Playlist: Night drive"))
        assertTrue(prompt.contains("1. Teardrop — Massive Attack"))
        assertTrue(prompt.contains("- Morcheeba — The Sea"))
    }

    @Test
    fun schemaIsStrictAtEveryLevel() {
        val schema = MusicTaste.schema()
        assertEquals(false, schema.getBoolean("additionalProperties"))
        val style = schema.getJSONObject("properties").getJSONObject("styles").getJSONObject("items")
        assertEquals(3, style.getJSONArray("required").length())
        val pick = style.getJSONObject("properties").getJSONObject("picks").getJSONObject("items")
        assertEquals(false, pick.getBoolean("additionalProperties"))
    }

    // ---- answer ----

    private val answer = """
        {"summary":"You like it moody.","styles":[
          {"name":"Trip-hop","why":"Massive Attack and Portishead.","picks":[
            {"artist":"Morcheeba","track":"The Sea"},
            {"artist":"Morcheeba","track":"Trigger Hippie"},
            {"artist":"Morcheeba","track":"Rome Wasn't Built in a Day"},
            {"artist":"","track":"Nameless"},
            {"artist":"Tricky","track":"Hell Is Round the Corner"}]},
          {"name":"Downtempo","why":"","picks":[
            {"artist":"morcheeba","track":"the sea"},
            {"artist":"Bonobo","track":"Kiara"}]},
          {"name":"Empty","why":"x","picks":[]}
        ]}
    """.trimIndent()

    @Test
    fun parseCleansTheAnswer() {
        val profile = MusicTaste.parse(answer)!!
        assertEquals("You like it moody.", profile.summary)
        assertEquals(listOf("Trip-hop", "Downtempo"), profile.styles.map { it.name })
        val trip = profile.styles[0].picks
        // Blank artist dropped; third Morcheeba over the per-artist cap dropped.
        assertEquals(listOf("The Sea", "Trigger Hippie", "Hell Is Round the Corner"), trip.map { it.track })
        // The repeat of "The Sea" (different case) keeps only its first place.
        assertEquals(listOf("Kiara"), profile.styles[1].picks.map { it.track })
    }

    @Test
    fun parseToleratesAFencedAnswer() {
        assertNotNull(MusicTaste.parse("Here you go:\n```json\n$answer\n```"))
    }

    @Test
    fun parseRejectsNonAnswers() {
        assertNull(MusicTaste.parse("I can't help with that."))
        assertNull(MusicTaste.parse("{\"summary\":\"x\",\"styles\":[]}"))
        assertNull(MusicTaste.parse("{broken"))
    }

    // ---- matching ----

    private val sea = TastePick("Morcheeba", "The Sea")

    @Test
    fun matchesTheArtistsOwnUploadOverACover() {
        val results = listOf(
            video("cover", "The Sea - Morcheeba (acoustic cover)", "Random Singer"),
            video("topic", "The Sea", "Morcheeba - Topic"),
            video("other", "Sea Shanty Medley", "Somebody")
        )
        assertEquals("topic", MusicTaste.bestMatch(sea, results)?.id)
    }

    @Test
    fun rejectsKaraokeReactionsAndWrongLengths() {
        assertNull(MusicTaste.bestMatch(sea, listOf(video("k", "Morcheeba - The Sea (Karaoke Version)"))))
        assertNull(MusicTaste.bestMatch(sea, listOf(video("r", "REACTION: Morcheeba The Sea"))))
        assertNull(MusicTaste.bestMatch(sea, listOf(video("s", "Morcheeba - The Sea", duration = 30))))
        assertNull(MusicTaste.bestMatch(sea, listOf(video("m", "Morcheeba - The Sea", duration = 3600))))
        assertNull(MusicTaste.bestMatch(sea, listOf(video("live", "Morcheeba - The Sea", duration = -1))))
    }

    @Test
    fun rejectsADifferentSongByTheSameArtist() {
        assertNull(MusicTaste.bestMatch(sea, listOf(video("x", "Morcheeba - Blindfold"))))
    }

    @Test
    fun rejectsTheSameTitleBySomeoneElse() {
        assertNull(MusicTaste.bestMatch(sea, listOf(video("x", "The Sea", "Corinne Bailey Rae - Topic"))))
    }

    @Test
    fun aRequestedVersionIsNotPenalised() {
        val pick = TastePick("Massive Attack", "Teardrop (Live)")
        val results = listOf(video("live", "Massive Attack - Teardrop (Live)", "Massive Attack"))
        assertEquals("live", MusicTaste.bestMatch(pick, results)?.id)
    }

    @Test
    fun accentsAndAmpersandsMatch() {
        val pick = TastePick("Sigur Rós", "Hoppípolla")
        assertNotNull(MusicTaste.bestMatch(pick, listOf(video("h", "Sigur Ros - Hoppipolla"))))
        val amp = TastePick("Simon & Garfunkel", "The Boxer")
        assertNotNull(MusicTaste.bestMatch(amp, listOf(video("b", "Simon and Garfunkel - The Boxer (Audio)"))))
    }

    @Test
    fun onlyTheTopResultsAreExamined() {
        val results = (0 until 10).map { video("n$it", "Unrelated $it") } + video("late", "Morcheeba - The Sea")
        assertNull(MusicTaste.bestMatch(sea, results))
    }

    @Test
    fun alreadyInRecognisesTheSongByTitleAndChannel() {
        val list = listOf(video("a", "The Sea (Official Video)", "MorcheebaVEVO"))
        assertTrue(MusicTaste.alreadyIn(sea, list))
        assertFalse(MusicTaste.alreadyIn(TastePick("Morcheeba", "Blindfold"), list))
    }

    // ---- cache ----

    @Test
    fun cacheRoundTripsIncludingMisses() {
        val profile = TasteProfile("s", listOf(TasteStyle("Trip-hop", "why", listOf(sea))))
        val entry = DiscoverCacheStore.Entry(
            profile = profile,
            resolved = mapOf(sea.key to video("id1", "The Sea"), "missing key" to null),
            history = listOf(TastePick("Bonobo", "Kiara")),
            createdMs = 42
        )
        val decoded = DiscoverCacheStore.decode(DiscoverCacheStore.encode(entry).toString())!!
        assertEquals(profile, decoded.profile)
        assertEquals("id1", decoded.resolved[sea.key]?.id)
        assertTrue(decoded.resolved.containsKey("missing key"))
        assertNull(decoded.resolved["missing key"])
        assertEquals(entry.history, decoded.history)
        assertEquals(42, decoded.createdMs)
    }

    @Test
    fun malformedCacheDecodesToNull() {
        assertNull(DiscoverCacheStore.decode("not json"))
    }

    // ---- settings / errors ----

    private class MemoryStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun read(key: String) = map[key]
        override fun write(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    @Test
    fun settingsTrimAndBlankModelMeansDefault() {
        val settings = AiSettings(MemoryStore())
        assertFalse(settings.isConfigured)
        settings.apiKey = "  sk-or-test  "
        assertEquals("sk-or-test", settings.apiKey)
        assertTrue(settings.isConfigured)
        assertEquals(AiSettings.DEFAULT_MODEL, settings.model)
        settings.model = "anthropic/claude-haiku-5.5"
        assertEquals("anthropic/claude-haiku-5.5", settings.model)
        settings.model = " "
        assertEquals(AiSettings.DEFAULT_MODEL, settings.model)
        settings.apiKey = ""
        assertFalse(settings.isConfigured)
    }

    @Test
    fun errorMessagesAreUserFacing() {
        assertTrue(OpenRouterClient.errorMessage(401, "").contains("API key"))
        assertTrue(OpenRouterClient.errorMessage(402, "").contains("credits"))
        assertEquals(
            "Upstream exploded",
            OpenRouterClient.errorMessage(502, """{"error":{"message":"Upstream exploded"}}""")
        )
        assertEquals("OpenRouter error 500", OpenRouterClient.errorMessage(500, "<html>"))
    }
}
