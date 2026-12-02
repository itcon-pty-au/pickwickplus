package io.pickwick.plus

import io.pickwick.plus.data.AppLockSettings
import io.pickwick.plus.data.AppLockSettings.VerifyResult
import io.pickwick.plus.data.KeyValueStore
import io.pickwick.plus.data.Profile
import io.pickwick.plus.data.ProfileStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Profile registry codec, prefs namespacing, and the digit-PIN alphabet. */
class ProfileStoreTest {

    // --- codec ---------------------------------------------------------------

    @Test
    fun `profiles round-trip through the codec`() {
        val list = listOf(
            Profile("default", "Main", 0),
            Profile("abc-123", "Kids", 3)
        )
        assertEquals(list, ProfileStore.decode(ProfileStore.encode(list)))
    }

    @Test
    fun `garbage and blank registries decode to empty, not a crash`() {
        assertEquals(emptyList<Profile>(), ProfileStore.decode(""))
        assertEquals(emptyList<Profile>(), ProfileStore.decode("not json"))
        assertEquals(emptyList<Profile>(), ProfileStore.decode("{\"cards\":1}"))
    }

    @Test
    fun `an entry without an id is dropped, the rest survive`() {
        val json = """[{"name":"ghost","colorIndex":1},
            {"id":"a","name":"Kept","colorIndex":2}]"""
        assertEquals(listOf(Profile("a", "Kept", 2)), ProfileStore.decode(json))
    }

    @Test
    fun `a color index outside the palette clamps instead of crashing the avatar`() {
        val json = """[{"id":"a","name":"X","colorIndex":99}]"""
        assertEquals(ProfileStore.COLOR_COUNT - 1, ProfileStore.decode(json).single().colorIndex)
    }

    // --- namespacing ---------------------------------------------------------

    @Test
    fun `default profile keeps the historical bare prefs names`() {
        assertEquals("board", ProfileStore.nameFor("board", ProfileStore.DEFAULT_ID))
        assertEquals("watch_history", ProfileStore.nameFor("watch_history", ProfileStore.DEFAULT_ID))
    }

    @Test
    fun `other profiles get suffixed prefs names`() {
        assertEquals("board.p2", ProfileStore.nameFor("board", "p2"))
    }

    // --- digit PIN via the app-lock engine -----------------------------------

    private class MemoryStore : KeyValueStore {
        val values = mutableMapOf<String, String>()
        override fun read(key: String): String? = values[key]
        override fun write(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }
    }

    @Test
    fun `digit alphabet accepts digits and rejects everything else`() {
        val pin = AppLockSettings(MemoryStore(), alphabet = ProfileStore.PIN_ALPHABET)
        assertTrue(pin.isValid("0413"))
        assertTrue(pin.isValid("00000000"))
        assertFalse(pin.isValid("12a4"))
        assertFalse(pin.isValid("UDLR"))
        assertFalse(pin.isValid("123")) // below minimum length
    }

    @Test
    fun `pin set and verify round-trips, wrong pin fails`() {
        val pin = AppLockSettings(MemoryStore(), alphabet = ProfileStore.PIN_ALPHABET)
        pin.setSequence("2468")
        assertEquals(4, pin.sequenceLength)
        assertEquals(VerifyResult.Success, pin.verify("2468"))
        assertTrue(pin.verify("2469") is VerifyResult.Failure)
    }

    @Test
    fun `pin kinds map to their alphabets`() {
        assertEquals(
            ProfileStore.PIN_ALPHABET,
            ProfileStore.alphabetFor(io.pickwick.plus.data.PinKind.DIGITS)
        )
        assertEquals(
            AppLockSettings.ALPHABET,
            ProfileStore.alphabetFor(io.pickwick.plus.data.PinKind.DPAD)
        )
    }

    @Test
    fun `a dpad pattern round-trips through the pin engine`() {
        val pin = AppLockSettings(
            MemoryStore(),
            alphabet = ProfileStore.alphabetFor(io.pickwick.plus.data.PinKind.DPAD)
        )
        pin.setSequence("UDLC")
        assertEquals(VerifyResult.Success, pin.verify("UDLC"))
        assertTrue(pin.verify("UDLR") is VerifyResult.Failure)
        assertFalse(pin.isValid("1234"))
    }

    @Test
    fun `the TV lock's default alphabet is unchanged`() {
        val lock = AppLockSettings(MemoryStore())
        assertTrue(lock.isValid("UDLRC"))
        assertFalse(lock.isValid("1234"))
    }
}
