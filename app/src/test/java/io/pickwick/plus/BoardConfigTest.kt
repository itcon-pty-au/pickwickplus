package io.pickwick.plus

import io.pickwick.plus.data.AppLockSettings
import io.pickwick.plus.data.Blocklist
import io.pickwick.plus.data.BoardConfig
import io.pickwick.plus.data.Card
import io.pickwick.plus.data.KeyValueStore
import io.pickwick.plus.data.PinKind
import io.pickwick.plus.data.PlayerSettings
import io.pickwick.plus.data.Profile
import io.pickwick.plus.data.ProfileStore
import io.pickwick.plus.data.Video
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The envelope codec is what actually crosses the network, so skew tolerance
 * and loud rejection of what can't be understood are the point of most of
 * these. Store round-trips through real prefs are Android-bound; the codec
 * and the player-apply seam are pure and tested here.
 */
class BoardConfigTest {

    private fun video(id: String) = Video(
        id = id,
        url = "https://www.youtube.com/watch?v=$id",
        title = "t-$id",
        channelName = "c",
        channelId = "UCx",
        durationSeconds = 100,
        publishedMs = 0,
        thumbnailUrl = null
    )

    private val fullSnapshot = BoardConfig.Snapshot(
        board = listOf(
            Card("id-1", Card.TYPE_CHANNEL, "UCaaa", "Veritasium", 0),
            Card.list("Road Trip", position = 1).copy(id = "id-2")
        ),
        lists = mapOf("id-2" to listOf(video("a"), video("b"))),
        blocklist = Blocklist(
            channelIds = setOf("UCbad"),
            channelNames = setOf("spam channel"),
            videoIds = setOf("v-bad")
        ),
        watchLater = listOf(video("w")),
        favorites = listOf(video("f")),
        player = BoardConfig.PlayerSection(
            captionsLanguage = "en",
            speed = 1.5f,
            qualityWifi = 1440,
            qualityMetered = 360
        )
    )

    private val fullEnvelope = BoardConfig.Envelope(
        profiles = listOf(
            BoardConfig.ProfileEntry(
                profile = Profile("default", "Main", 0),
                pin = ProfileStore.PinTransfer(
                    export = AppLockSettings.SequenceExport(
                        salt = "aa11", hash = "deadbeef", length = 4
                    ),
                    kind = PinKind.DPAD
                ),
                sections = fullSnapshot
            ),
            BoardConfig.ProfileEntry(
                profile = Profile("kid-1", "Kids", 3),
                pin = null,
                sections = BoardConfig.Snapshot(board = emptyList())
            )
        ),
        activeId = "default"
    )

    // --- envelope ------------------------------------------------------------

    @Test
    fun roundTripsAFullEnvelope() {
        assertEquals(fullEnvelope, BoardConfig.decode(BoardConfig.encode(fullEnvelope)))
    }

    @Test
    fun pinTravelsAsSaltHashKindNeverPlaintext() {
        val json = BoardConfig.encode(fullEnvelope)
        val pin = JSONObject(json).getJSONArray("profiles").getJSONObject(0)
            .getJSONObject("pin")
        assertEquals("deadbeef", pin.getString("hash"))
        assertEquals("dpad", pin.getString("kind"))
        val decoded = BoardConfig.decode(json).profiles[0].pin!!
        assertEquals(PinKind.DPAD, decoded.kind)
        assertEquals(4, decoded.export.length)
    }

    @Test
    fun absentPinDecodesAsNull() {
        val decoded = BoardConfig.decode(BoardConfig.encode(fullEnvelope))
        assertNull(decoded.profiles[1].pin)
    }

    @Test
    fun unknownFormatIsRejectedWithAClearMessage() {
        val json = JSONObject().put("format", 99).toString()
        try {
            BoardConfig.decode(json)
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("format 99"))
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun formatOneFlatEnvelopeIsRejected() {
        // A pre-profiles sender: refusing beats silently importing only the
        // sections a format-1 document happens to share.
        BoardConfig.decode("""{"format":1,"board":[]}""")
    }

    @Test(expected = IllegalArgumentException::class)
    fun missingFormatIsRejected() {
        BoardConfig.decode("""{"board":[]}""")
    }

    @Test(expected = IllegalArgumentException::class)
    fun nonJsonIsRejected() {
        BoardConfig.decode("not json at all")
    }

    @Test(expected = IllegalArgumentException::class)
    fun envelopeWithoutProfilesIsRejected() {
        // A "successful" import of nothing would wipe the TV via replaceAll.
        BoardConfig.decode("""{"format":2,"profiles":[]}""")
    }

    @Test
    fun activeDefaultsToTheFirstProfileWhenAbsentOrUnknown() {
        val json = JSONObject(BoardConfig.encode(fullEnvelope))
        json.remove("active")
        assertEquals("default", BoardConfig.decode(json.toString()).activeId)
    }

    // --- sections ------------------------------------------------------------

    @Test
    fun sectionsRoundTrip() {
        assertEquals(
            fullSnapshot,
            BoardConfig.decodeSections(BoardConfig.encodeSections(fullSnapshot))
        )
    }

    @Test
    fun missingSectionsDecodeAsNullNotEmpty() {
        // Absent must stay distinguishable from empty: null means "leave that
        // store alone", an empty list means "clear it".
        val snapshot = BoardConfig.decodeSections(JSONObject("{}"))
        assertNull(snapshot.board)
        assertNull(snapshot.lists)
        assertNull(snapshot.blocklist)
        assertNull(snapshot.watchLater)
        assertNull(snapshot.favorites)
        assertNull(snapshot.player)
    }

    @Test
    fun unknownSectionsAreIgnored() {
        // A newer sender may add sections; the known ones must decode as usual.
        val json = BoardConfig.encodeSections(fullSnapshot)
            .put("holograms", JSONObject().put("enabled", true))
        assertEquals(fullSnapshot, BoardConfig.decodeSections(json))
    }

    @Test
    fun boardSectionRoundTripsThroughTheBoardStoreCodec() {
        val decoded = BoardConfig.decode(BoardConfig.encode(fullEnvelope))
            .profiles[0].sections.board!!
        assertEquals(fullSnapshot.board, decoded)
        assertTrue(decoded[1].isList)
    }

    @Test
    fun emptySectionsRoundTripAsEmpty() {
        val empty = BoardConfig.Snapshot(
            board = emptyList(),
            lists = emptyMap(),
            blocklist = Blocklist(),
            watchLater = emptyList(),
            favorites = emptyList(),
            player = BoardConfig.PlayerSection()
        )
        assertEquals(empty, BoardConfig.decodeSections(BoardConfig.encodeSections(empty)))
    }

    @Test
    fun partialPlayerSectionDecodesOnlyWhatIsPresent() {
        val json = JSONObject("""{"player":{"speed":1.25}}""")
        val player = BoardConfig.decodeSections(json).player!!
        assertEquals(1.25f, player.speed)
        assertNull(player.captionsLanguage)
        assertNull(player.qualityWifi)
        assertNull(player.qualityMetered)
    }

    // --- player apply --------------------------------------------------------

    private class FakeStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun read(key: String) = map[key]
        override fun write(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    @Test
    fun applyPlayerReplacesValuesThroughTheSanitizingSetters() {
        val settings = PlayerSettings(FakeStore())
        BoardConfig.applyPlayer(
            settings,
            BoardConfig.PlayerSection(
                captionsLanguage = "he",
                // Off-menu values must land on offered options, not raw.
                speed = 1.6f,
                qualityWifi = 1000,
                qualityMetered = 480
            )
        )
        assertEquals("he", settings.captionsLanguage)
        assertEquals(1.5f, settings.speed, 0f)
        assertEquals(1080, settings.qualityWifi)
        assertEquals(480, settings.qualityMetered)
    }

    @Test
    fun applyPlayerClearsCaptionsWhenTheSenderNeverChose() {
        val settings = PlayerSettings(FakeStore())
        settings.captionsLanguage = "en"
        BoardConfig.applyPlayer(settings, BoardConfig.PlayerSection(speed = 1.0f))
        // Replace semantics: after import the TV reads like the phone.
        assertNull(settings.captionsLanguage)
    }

    @Test
    fun applyPlayerLeavesAbsentNumericFieldsAlone() {
        val settings = PlayerSettings(FakeStore())
        settings.speed = 2.0f
        settings.qualityWifi = 720
        BoardConfig.applyPlayer(settings, BoardConfig.PlayerSection(captionsLanguage = "en"))
        assertEquals(2.0f, settings.speed, 0f)
        assertEquals(720, settings.qualityWifi)
    }

    @Test
    fun pinExportImportRoundTripsThroughTheEngine() {
        val sender = AppLockSettings(FakeStore(), alphabet = ProfileStore.PIN_ALPHABET)
        sender.setSequence("2468")
        val receiver = AppLockSettings(FakeStore(), alphabet = ProfileStore.PIN_ALPHABET)
        receiver.importSequence(sender.exportSequence()!!)
        assertEquals(4, receiver.sequenceLength)
        assertEquals(AppLockSettings.VerifyResult.Success, receiver.verify("2468"))
        assertTrue(receiver.verify("0000") is AppLockSettings.VerifyResult.Failure)
    }
}
