package io.pickwick.plus.data

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The parental lock's storage and policy. The "PIN" is a blind sequence of
 * D-pad presses — the screen shows nothing while it's entered, so a child
 * watching the remote learns at most the length. Center/OK is a value like
 * the four directions; setup confirms with a *held* OK instead, which keeps
 * a short press unambiguous. A short lockout after repeated misses is the
 * whole defense: it only has to outlast a bored kid.
 */
class AppLockSettings(
    private val store: KeyValueStore,
    /** The permitted step values. The TV lock's D-pad directions by default;
     *  profile PINs reuse this whole engine with digits. Declared before
     *  [now] so existing trailing-lambda call sites keep binding to it. */
    private val alphabet: String = ALPHABET,
    private val now: () -> Long = System::currentTimeMillis
) {

    companion object {
        private const val KEY_SALT = "salt"
        private const val KEY_HASH = "hash"
        private const val KEY_LENGTH = "length"
        private const val KEY_FAILURES = "failures"
        private const val KEY_LOCKOUT_UNTIL = "lockout_until"
        private const val KEY_SETUP_DECLINED = "setup_declined"

        const val ALPHABET = "UDLRC"
        const val MIN_LENGTH = 4
        const val MAX_LENGTH = 8
        const val MAX_ATTEMPTS = 5
        const val LOCKOUT_MILLIS = 5 * 60_000L

        fun isValidSequence(seq: String, alphabet: String = ALPHABET): Boolean =
            seq.length in MIN_LENGTH..MAX_LENGTH && seq.all { it in alphabet }

        private fun sha256Hex(input: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        /** Salted hash rather than plaintext — the salt only has to stop a
         *  reused sequence being recognizable across resets, nothing fancier
         *  (local single-user device; a plain hash compare is fine). */
        private fun hashOf(saltHex: String, seq: String): String = sha256Hex(saltHex + seq)
    }

    sealed interface VerifyResult {
        data object Success : VerifyResult
        data class Failure(val remainingAttempts: Int) : VerifyResult
        data class LockedOut(val remainingMillis: Long) : VerifyResult
    }

    val isConfigured: Boolean
        get() = store.read(KEY_HASH) != null

    /**
     * Stored in plaintext deliberately: the blind entry screen has no submit
     * button, so it must know when to evaluate. Leaking the length is the
     * accepted price.
     */
    val sequenceLength: Int
        get() = store.read(KEY_LENGTH)?.toIntOrNull() ?: 0

    /** Validity against THIS lock's alphabet (the companion overload keeps
     *  the TV default for existing call sites). */
    fun isValid(seq: String): Boolean = isValidSequence(seq, alphabet)

    fun setSequence(seq: String) {
        require(isValid(seq)) { "invalid sequence" }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        store.write(KEY_SALT, salt)
        store.write(KEY_HASH, hashOf(salt, seq))
        store.write(KEY_LENGTH, seq.length.toString())
        store.write(KEY_FAILURES, null)
        store.write(KEY_LOCKOUT_UNTIL, null)
    }

    /** The stored credential as it may travel to another device — salt and
     *  hash, never plaintext (the sequence itself is unrecoverable). */
    data class SequenceExport(val salt: String, val hash: String, val length: Int)

    fun exportSequence(): SequenceExport? {
        val hash = store.read(KEY_HASH) ?: return null
        return SequenceExport(
            salt = store.read(KEY_SALT).orEmpty(),
            hash = hash,
            length = sequenceLength
        )
    }

    /** Adopts a sender's salt+hash verbatim; the attempt budget starts fresh
     *  — the receiver owes no memory of the sender's failed guesses. */
    fun importSequence(export: SequenceExport) {
        store.write(KEY_SALT, export.salt)
        store.write(KEY_HASH, export.hash)
        store.write(KEY_LENGTH, export.length.toString())
        store.write(KEY_FAILURES, null)
        store.write(KEY_LOCKOUT_UNTIL, null)
    }

    /** Removes the lock but keeps [setupDeclined] — clearing the lock isn't
     *  an invitation to start nagging about setup again. */
    fun clearSequence() {
        store.write(KEY_SALT, null)
        store.write(KEY_HASH, null)
        store.write(KEY_LENGTH, null)
        store.write(KEY_FAILURES, null)
        store.write(KEY_LOCKOUT_UNTIL, null)
    }

    /** The user skipped first-run setup; the offer shouldn't repeat. */
    var setupDeclined: Boolean
        get() = store.read(KEY_SETUP_DECLINED) == "true"
        set(value) = store.write(KEY_SETUP_DECLINED, if (value) "true" else null)

    private val failures: Int
        get() = store.read(KEY_FAILURES)?.toIntOrNull() ?: 0

    private val lockoutUntil: Long
        get() = store.read(KEY_LOCKOUT_UNTIL)?.toLongOrNull() ?: 0L

    fun lockoutRemainingMillis(): Long = (lockoutUntil - now()).coerceAtLeast(0L)

    fun verify(seq: String): VerifyResult {
        check(isConfigured) { "verify() before setSequence()" }

        // A locked-out attempt is refused without being counted — extending
        // the lockout on every press would let a mashed remote lock the
        // parent out indefinitely.
        val remaining = lockoutRemainingMillis()
        if (remaining > 0) return VerifyResult.LockedOut(remaining)

        // An expired lockout was served in full; the attempt budget is fresh.
        if (lockoutUntil != 0L) {
            store.write(KEY_FAILURES, null)
            store.write(KEY_LOCKOUT_UNTIL, null)
        }

        val salt = store.read(KEY_SALT) ?: ""
        if (hashOf(salt, seq) == store.read(KEY_HASH)) {
            store.write(KEY_FAILURES, null)
            store.write(KEY_LOCKOUT_UNTIL, null)
            return VerifyResult.Success
        }

        val failed = failures + 1
        store.write(KEY_FAILURES, failed.toString())
        if (failed >= MAX_ATTEMPTS) {
            store.write(KEY_LOCKOUT_UNTIL, (now() + LOCKOUT_MILLIS).toString())
            return VerifyResult.LockedOut(LOCKOUT_MILLIS)
        }
        return VerifyResult.Failure(MAX_ATTEMPTS - failed)
    }
}
