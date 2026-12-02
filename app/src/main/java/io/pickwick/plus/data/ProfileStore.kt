package io.pickwick.plus.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * A local profile — a person's whole board world. Everything user-shaped
 * (board, lists, history, favorites, blocklist, player settings) is stored
 * per profile; device-shaped stores (downloads on disk, the TV parental
 * lock, car state) stay shared. No accounts, no cloud: a profile is a name,
 * a color, and a set of namespaced prefs files.
 */
@androidx.compose.runtime.Immutable
data class Profile(
    val id: String,
    val name: String,
    /** Index into the UI's avatar palette — stored, so the color is stable. */
    val colorIndex: Int
)

/**
 * How a profile's PIN is entered: digits on a keypad, or a D-pad arrow
 * pattern (the TV lock's alphabet) — pickable at setup so a profile that
 * lives on a TV can be unlocked comfortably with the remote.
 */
enum class PinKind { DIGITS, DPAD }

/**
 * The profile registry plus the active-profile pointer, in one GLOBAL prefs
 * file — this store is the one thing that must never itself be per-profile.
 *
 * Namespacing: the default profile keeps the historical bare prefs names
 * ("board", "watch_history", …) so an existing install's data simply becomes
 * the first profile's data with no migration; additional profiles get
 * "<base>.<id>" files.
 */
class ProfileStore(context: Context) {

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Never empty: an install that predates profiles reads as one default. */
    fun profiles(): List<Profile> =
        decode(prefs.getString(KEY_LIST, null).orEmpty()).ifEmpty { listOf(defaultProfile()) }

    var activeId: String
        get() = prefs.getString(KEY_ACTIVE, null)?.takeIf { id ->
            profiles().any { it.id == id }
        } ?: profiles().first().id
        // commit(): the active pointer decides whose data every store opens;
        // losing the write to a force-kill would silently swap people.
        set(value) {
            synchronized(WRITE_LOCK) { prefs.edit().putString(KEY_ACTIVE, value).commit() }
        }

    fun activeProfile(): Profile =
        profiles().let { list -> list.firstOrNull { it.id == activeId } ?: list.first() }

    /**
     * The profile Android Auto serves, independent of who is signed in on the
     * phone. Null (the default) means "follow the active profile" — today's
     * behavior. A pointer at a deleted profile reads as null rather than
     * silently serving someone else's data. Note the car never asks for a
     * PIN: a media service has no gate surface, and blocking playback while
     * driving would be worse than the exposure.
     */
    var carProfileId: String?
        get() = prefs.getString(KEY_CAR, null)?.takeIf { id ->
            profiles().any { it.id == id }
        }
        set(value) {
            synchronized(WRITE_LOCK) {
                prefs.edit().apply {
                    if (value == null) remove(KEY_CAR) else putString(KEY_CAR, value)
                }.commit()
            }
        }

    fun create(name: String): Profile {
        synchronized(WRITE_LOCK) {
            val existing = profiles()
            val used = existing.mapTo(mutableSetOf()) { it.colorIndex }
            val color = (0 until COLOR_COUNT).firstOrNull { it !in used }
                ?: (existing.size % COLOR_COUNT)
            val profile = Profile(UUID.randomUUID().toString(), name.trim(), color)
            save(existing + profile)
            return profile
        }
    }

    fun rename(id: String, name: String) {
        synchronized(WRITE_LOCK) {
            save(profiles().map { if (it.id == id) it.copy(name = name.trim()) else it })
        }
    }

    /**
     * Removes the profile and wipes its data. The last profile is not
     * deletable — the app always has someone to be. Wiping clears the prefs
     * contents rather than deleting the files: live SharedPreferences
     * instances (the active profile's own stores, right before the restart
     * that follows deleting the active profile) stay valid, just empty.
     */
    fun delete(id: String) {
        synchronized(WRITE_LOCK) {
            val remaining = profiles().filterNot { it.id == id }
            if (remaining.isEmpty()) return
            save(remaining)
            if (prefs.getString(KEY_ACTIVE, null) == id) {
                prefs.edit().putString(KEY_ACTIVE, remaining.first().id).commit()
            }
        }
        PER_PROFILE_PREFS.forEach { base ->
            app.getSharedPreferences(nameFor(base, id), Context.MODE_PRIVATE)
                .edit().clear().commit()
        }
        clearPin(id)
    }

    /** The PIN's own KeyValueStore — global-scoped on purpose: the PIN
     *  guards *entry* to the profile, so it can't live behind the door it
     *  locks. Holds the engine's keys plus [KEY_PIN_KIND]. */
    private fun pinStore(id: String): PrefsStore =
        PrefsStore(app, "profile_pin_$id", scoped = false)

    /** Absent key (every pre-existing PIN) reads as digits. */
    fun pinKind(id: String): PinKind =
        if (pinStore(id).read(KEY_PIN_KIND) == "dpad") PinKind.DPAD else PinKind.DIGITS

    /**
     * The profile's PIN, riding the app-lock engine (salted hash, attempt
     * budget, lockout) with the alphabet the stored kind dictates.
     */
    fun pinSettings(id: String): AppLockSettings = AppLockSettings(
        pinStore(id),
        alphabet = alphabetFor(pinKind(id))
    )

    /** Kind and sequence are one decision — written together so the gate
     *  can never render the wrong pad for the stored hash. */
    fun setPin(id: String, sequence: String, kind: PinKind) {
        val store = pinStore(id)
        store.write(KEY_PIN_KIND, if (kind == PinKind.DPAD) "dpad" else null)
        AppLockSettings(store, alphabet = alphabetFor(kind)).setSequence(sequence)
    }

    fun clearPin(id: String) {
        pinSettings(id).clearSequence()
        pinStore(id).write(KEY_PIN_KIND, null)
    }

    fun hasPin(id: String): Boolean = pinSettings(id).isConfigured

    /** A PIN as it crosses to another device: the stored salt+hash, never a
     *  plaintext sequence — the receiver ends up verifying exactly like the
     *  sender did. */
    data class PinTransfer(
        val export: AppLockSettings.SequenceExport,
        val kind: PinKind
    )

    fun exportPin(id: String): PinTransfer? =
        pinSettings(id).exportSequence()?.let { PinTransfer(it, pinKind(id)) }

    /** Null clears — replace semantics: after import the profile locks (or
     *  doesn't) exactly like it does on the sender. */
    fun importPin(id: String, pin: PinTransfer?) {
        if (pin == null) {
            clearPin(id)
            return
        }
        pinStore(id).write(KEY_PIN_KIND, if (pin.kind == PinKind.DPAD) "dpad" else null)
        AppLockSettings(pinStore(id), alphabet = alphabetFor(pin.kind))
            .importSequence(pin.export)
    }

    /**
     * Full REPLACE of the registry for the Send-to-TV import: local profiles
     * absent from the new set have their data wiped first (they are gone,
     * not merged), then the new registry and active pointer land. Per-profile
     * section data is written by the caller afterwards.
     */
    fun replaceAll(newProfiles: List<Profile>, newActiveId: String) {
        if (newProfiles.isEmpty()) return
        synchronized(WRITE_LOCK) {
            val keep = newProfiles.mapTo(mutableSetOf()) { it.id }
            profiles().filterNot { it.id in keep }.forEach { gone ->
                PER_PROFILE_PREFS.forEach { base ->
                    app.getSharedPreferences(nameFor(base, gone.id), Context.MODE_PRIVATE)
                        .edit().clear().commit()
                }
                clearPin(gone.id)
            }
            save(newProfiles)
            val active = if (newProfiles.any { it.id == newActiveId }) newActiveId
            else newProfiles.first().id
            prefs.edit().putString(KEY_ACTIVE, active).commit()
        }
    }

    private fun save(list: List<Profile>) {
        prefs.edit().putString(KEY_LIST, encode(list)).commit()
    }

    companion object {
        private const val PREFS_NAME = "profiles"
        private const val KEY_LIST = "list"
        private const val KEY_ACTIVE = "active"
        private const val KEY_CAR = "car"
        private val WRITE_LOCK = Any()

        const val DEFAULT_ID = "default"
        const val PIN_ALPHABET = "0123456789"
        private const val KEY_PIN_KIND = "kind"

        fun alphabetFor(kind: PinKind): String =
            if (kind == PinKind.DPAD) AppLockSettings.ALPHABET else PIN_ALPHABET

        /** Size of the UI's avatar palette; kept here so color assignment
         *  and the palette can't drift apart silently. */
        const val COLOR_COUNT = 8

        /**
         * Every prefs base that is per-profile. A new user-shaped store MUST
         * be added here or a deleted profile leaks its data forward.
         */
        val PER_PROFILE_PREFS = listOf(
            "board", "blocklist", "continue_watching", "custom_lists",
            "favorites", "player", "shelf_cache", "watch_history", "watch_later"
        )

        internal fun defaultProfile() = Profile(DEFAULT_ID, "Main", 0)

        /** Bare name for the default profile — pre-profiles data adopts. */
        internal fun nameFor(base: String, profileId: String): String =
            if (profileId == DEFAULT_ID) base else "$base.$profileId"

        /**
         * The per-profile prefs resolver every user-shaped store goes
         * through. Reads the active pointer directly (no ProfileStore
         * instance) — SharedPreferences objects are framework-cached, so
         * this is two map lookups, not I/O. A non-null [profileId] pins the
         * resolution to that profile instead of the active one — the
         * Send-to-TV envelope walks every profile's stores this way.
         */
        fun prefsFor(
            context: Context,
            base: String,
            profileId: String? = null
        ): SharedPreferences {
            val app = context.applicationContext
            val id = profileId
                ?: app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_ACTIVE, null) ?: DEFAULT_ID
            return app.getSharedPreferences(nameFor(base, id), Context.MODE_PRIVATE)
        }

        internal fun encode(list: List<Profile>): String {
            val array = JSONArray()
            list.forEach { p ->
                array.put(
                    JSONObject()
                        .put("id", p.id)
                        .put("name", p.name)
                        .put("colorIndex", p.colorIndex)
                )
            }
            return array.toString()
        }

        /** Never throws — a corrupt registry degrades to the default profile
         *  (the caller's ifEmpty), not a crash before the first frame. */
        internal fun decode(json: String): List<Profile> {
            if (json.isBlank()) return emptyList()
            val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
            return (0 until array.length()).mapNotNull { i ->
                val o = array.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                Profile(
                    id = id,
                    name = o.optString("name").ifBlank { "Profile" },
                    colorIndex = o.optInt("colorIndex", 0).coerceIn(0, COLOR_COUNT - 1)
                )
            }
        }
    }
}
