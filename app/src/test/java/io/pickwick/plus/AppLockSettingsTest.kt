package io.pickwick.plus

import io.pickwick.plus.data.AppLockSettings
import io.pickwick.plus.data.AppLockSettings.VerifyResult
import io.pickwick.plus.data.KeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The D-pad app lock: sequence storage, verification, and the lockout policy. */
class AppLockSettingsTest {

    private class MemoryStore : KeyValueStore {
        val values = mutableMapOf<String, String>()
        override fun read(key: String): String? = values[key]
        override fun write(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }
    }

    private val store = MemoryStore()
    private var nowMillis = 1_000_000L
    private val lock = AppLockSettings(store) { nowMillis }

    // --- configuration -------------------------------------------------------

    @Test
    fun `unconfigured until a sequence is set, then length is exposed`() {
        assertFalse(lock.isConfigured)
        assertEquals(0, lock.sequenceLength)
        lock.setSequence("UDLR")
        assertTrue(lock.isConfigured)
        assertEquals(4, lock.sequenceLength)
    }

    @Test
    fun `the right sequence verifies, a wrong one does not`() {
        lock.setSequence("UDLRUD")
        assertEquals(VerifyResult.Success, lock.verify("UDLRUD"))
        assertTrue(lock.verify("DDDDDD") is VerifyResult.Failure)
    }

    @Test
    fun `clearSequence returns to unconfigured but keeps the declined flag`() {
        lock.setupDeclined = true
        lock.setSequence("UDLR")
        lock.clearSequence()
        assertFalse(lock.isConfigured)
        assertEquals(0, lock.sequenceLength)
        assertTrue(lock.setupDeclined)
    }

    @Test(expected = IllegalStateException::class)
    fun `verifying while unconfigured is a programming error`() {
        lock.verify("UDLR")
    }

    // --- sequence validation -------------------------------------------------

    @Test
    fun `only 4-8 chars drawn from UDLR are valid`() {
        assertTrue(AppLockSettings.isValidSequence("UDLR"))
        assertTrue(AppLockSettings.isValidSequence("UDLRC"))     // center is a value too
        assertTrue(AppLockSettings.isValidSequence("UUUUUUUU"))
        assertFalse(AppLockSettings.isValidSequence("UDL"))          // too short
        assertFalse(AppLockSettings.isValidSequence("UDLRUDLRU"))    // too long
        assertFalse(AppLockSettings.isValidSequence("UDLX"))         // bad char
        assertFalse(AppLockSettings.isValidSequence("udlr"))         // wrong case
        assertFalse(AppLockSettings.isValidSequence(""))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `setSequence refuses an invalid sequence`() {
        lock.setSequence("UDX")
    }

    // --- lockout policy ------------------------------------------------------

    @Test
    fun `failures count down the remaining attempts`() {
        lock.setSequence("UDLR")
        assertEquals(VerifyResult.Failure(4), lock.verify("DDDD"))
        assertEquals(VerifyResult.Failure(3), lock.verify("DDDD"))
        assertEquals(VerifyResult.Failure(2), lock.verify("DDDD"))
        assertEquals(VerifyResult.Failure(1), lock.verify("DDDD"))
    }

    @Test
    fun `the fifth consecutive failure locks out for five minutes`() {
        lock.setSequence("UDLR")
        repeat(4) { lock.verify("DDDD") }
        assertEquals(
            VerifyResult.LockedOut(AppLockSettings.LOCKOUT_MILLIS),
            lock.verify("DDDD")
        )
        assertEquals(AppLockSettings.LOCKOUT_MILLIS, lock.lockoutRemainingMillis())
    }

    @Test
    fun `attempts during lockout are refused without counting or extending`() {
        lock.setSequence("UDLR")
        repeat(5) { lock.verify("DDDD") }
        nowMillis += 60_000L
        // Even the correct sequence is refused, and the deadline stands.
        assertEquals(
            VerifyResult.LockedOut(AppLockSettings.LOCKOUT_MILLIS - 60_000L),
            lock.verify("UDLR")
        )
        assertEquals(
            VerifyResult.LockedOut(AppLockSettings.LOCKOUT_MILLIS - 60_000L),
            lock.verify("DDDD")
        )
    }

    @Test
    fun `after the lockout expires the attempt budget is fresh`() {
        lock.setSequence("UDLR")
        repeat(5) { lock.verify("DDDD") }
        nowMillis += AppLockSettings.LOCKOUT_MILLIS
        assertEquals(0L, lock.lockoutRemainingMillis())
        // Five brand-new attempts, not a carried-over count.
        assertEquals(VerifyResult.Failure(4), lock.verify("DDDD"))
        assertEquals(VerifyResult.Failure(3), lock.verify("DDDD"))
    }

    @Test
    fun `a correct sequence after the lockout expires unlocks`() {
        lock.setSequence("UDLR")
        repeat(5) { lock.verify("DDDD") }
        nowMillis += AppLockSettings.LOCKOUT_MILLIS + 1
        assertEquals(VerifyResult.Success, lock.verify("UDLR"))
    }

    @Test
    fun `success resets the failure count`() {
        lock.setSequence("UDLR")
        repeat(4) { lock.verify("DDDD") }
        assertEquals(VerifyResult.Success, lock.verify("UDLR"))
        // The next miss is failure 1 of 5 again, not the lockout trigger.
        assertEquals(VerifyResult.Failure(4), lock.verify("DDDD"))
    }

    @Test
    fun `lockoutRemainingMillis is zero when not locked out`() {
        lock.setSequence("UDLR")
        assertEquals(0L, lock.lockoutRemainingMillis())
    }

    // --- persistence ---------------------------------------------------------

    @Test
    fun `a second instance over the same store still verifies`() {
        lock.setSequence("LRLRUD")
        val reread = AppLockSettings(store) { nowMillis }
        assertTrue(reread.isConfigured)
        assertEquals(6, reread.sequenceLength)
        assertEquals(VerifyResult.Success, reread.verify("LRLRUD"))
    }

    @Test
    fun `re-setting rotates the salt so the old sequence no longer verifies`() {
        lock.setSequence("UDLR")
        val oldSalt = store.values["salt"]
        lock.setSequence("LRUD")
        assertTrue(oldSalt != store.values["salt"])
        assertTrue(lock.verify("UDLR") is VerifyResult.Failure)
        assertEquals(VerifyResult.Success, lock.verify("LRUD"))
    }

    @Test
    fun `re-setting clears an active lockout`() {
        lock.setSequence("UDLR")
        repeat(5) { lock.verify("DDDD") }
        lock.setSequence("LRUD")
        assertEquals(0L, lock.lockoutRemainingMillis())
        assertEquals(VerifyResult.Success, lock.verify("LRUD"))
    }
}
