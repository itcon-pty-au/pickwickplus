package io.pickwick.plus.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The "Send to TV" config envelope: everything that makes this install *this
 * user's* setup, snapshotted as one JSON document the phone pushes to the TV
 * over [ConfigTransfer].
 *
 * Format 2 carries the whole profile world: the registry (names, colors,
 * active pointer), each profile's PIN (as its stored salt+hash — never a
 * plaintext sequence), and each profile's sections. Each section reuses its
 * store's own persisted representation ([BoardStore]'s card array,
 * [VideoJson] for every video list, [ProfileStore]'s registry entry) — the
 * envelope is a container, not a second serialization, so a new Card/Video/
 * Profile field still lands in exactly one codec.
 *
 * Deliberately excluded from the envelope:
 *  - app-lock: per-device by design (the TV has its own, or none),
 *  - watch history / continue watching: viewing state, not setup,
 *  - downloads: device storage, meaningless on the other end.
 */
object BoardConfig {

    /** Bumped only when a change is one an older reader must not misapply.
     *  2: multi-profile envelope (profiles + PINs); format-1 flat sections
     *  are refused, both ends of this personal app update together. */
    const val FORMAT = 2

    /** The whole document: every profile, plus who was active on the phone. */
    internal data class Envelope(
        val profiles: List<ProfileEntry>,
        val activeId: String
    )

    internal data class ProfileEntry(
        val profile: Profile,
        val pin: ProfileStore.PinTransfer?,
        val sections: Snapshot
    )

    /**
     * One profile's decoded sections. Nullable because a config from an older
     * sender may simply not have them — absent means "leave that store
     * alone", never "clear it".
     */
    internal data class Snapshot(
        val board: List<Card>? = null,
        val lists: Map<String, List<Video>>? = null,
        val blocklist: Blocklist? = null,
        val watchLater: List<Video>? = null,
        val favorites: List<Video>? = null,
        val player: PlayerSection? = null
    )

    /**
     * Player values travel field-by-field (not as a prefs dump) because
     * [PlayerSettings] sanitizes on write — applying through its setters means
     * an absurd value from a skewed sender still snaps to something the
     * menus can show. Null fields were absent from the envelope.
     */
    internal data class PlayerSection(
        val captionsLanguage: String? = null,
        val speed: Float? = null,
        val qualityWifi: Int? = null,
        val qualityMetered: Int? = null
    )

    /** Snapshot every profile's syncable stores into one envelope string. */
    fun collect(context: Context): String {
        val store = ProfileStore(context)
        return encode(
            Envelope(
                profiles = store.profiles().map { profile ->
                    ProfileEntry(
                        profile = profile,
                        pin = store.exportPin(profile.id),
                        sections = collectSections(context, profile.id)
                    )
                },
                activeId = store.activeId
            )
        )
    }

    private fun collectSections(context: Context, profileId: String): Snapshot {
        val player = PlayerSettings(PrefsStore(context, profileId = profileId))
        return Snapshot(
            board = BoardStore(context, profileId).load(),
            lists = CustomListStore(context, profileId).exportAll(),
            blocklist = BlockStore(context, profileId).load(),
            watchLater = WatchLaterStore(context, profileId).load(),
            favorites = FavoritesStore(context, profileId).load(),
            player = PlayerSection(
                captionsLanguage = player.captionsLanguage,
                speed = player.speed,
                qualityWifi = player.qualityWifi,
                qualityMetered = player.qualityMetered
            )
        )
    }

    /**
     * Full REPLACE of the profile world — the phone is the source of truth.
     * TV-only profiles are wiped ([ProfileStore.replaceAll]), every carried
     * profile's sections and PIN land verbatim, and the TV wakes up as the
     * phone's active profile. Merging is a rabbit hole this personal app
     * doesn't need: the TV after import should look exactly like the phone.
     *
     * Sections absent from an entry (older sender → newer TV) are left
     * untouched. An unrecognized [FORMAT] throws before anything is written.
     */
    fun apply(context: Context, json: String) {
        val envelope = decode(json)
        val store = ProfileStore(context)
        store.replaceAll(envelope.profiles.map { it.profile }, envelope.activeId)
        envelope.profiles.forEach { entry ->
            store.importPin(entry.profile.id, entry.pin)
            applySections(context, entry.profile.id, entry.sections)
        }
    }

    private fun applySections(context: Context, profileId: String, snapshot: Snapshot) {
        // update {} rather than save(): the replace must not interleave with
        // any concurrent board writer (CarService's find-or-create).
        snapshot.board?.let { cards -> BoardStore(context, profileId).update { cards } }
        snapshot.lists?.let { CustomListStore(context, profileId).importAll(it) }
        snapshot.blocklist?.let { BlockStore(context, profileId).save(it) }
        snapshot.watchLater?.let { WatchLaterStore(context, profileId).save(it) }
        snapshot.favorites?.let { FavoritesStore(context, profileId).save(it) }
        snapshot.player?.let {
            applyPlayer(PlayerSettings(PrefsStore(context, profileId = profileId)), it)
        }
    }

    internal fun encode(envelope: Envelope): String {
        val profiles = JSONArray()
        envelope.profiles.forEach { entry ->
            val o = JSONObject()
                // Through the registry's own codec — one Profile serialization.
                .put(
                    "profile",
                    JSONArray(ProfileStore.encode(listOf(entry.profile))).getJSONObject(0)
                )
                .put("sections", encodeSections(entry.sections))
            entry.pin?.let { pin ->
                o.put(
                    "pin",
                    JSONObject()
                        .put("salt", pin.export.salt)
                        .put("hash", pin.export.hash)
                        .put("length", pin.export.length)
                        .put("kind", if (pin.kind == PinKind.DPAD) "dpad" else "digits")
                )
            }
            profiles.put(o)
        }
        return JSONObject()
            .put("format", FORMAT)
            .put("active", envelope.activeId)
            .put("profiles", profiles)
            .toString()
    }

    internal fun encodeSections(snapshot: Snapshot): JSONObject {
        val root = JSONObject()
        snapshot.board?.let { root.put("board", JSONArray(BoardStore.encode(it))) }
        snapshot.lists?.let { lists ->
            val section = JSONObject()
            lists.forEach { (cardId, videos) -> section.put(cardId, VideoJson.encodeList(videos)) }
            root.put("lists", section)
        }
        snapshot.blocklist?.let { root.put("blocklist", JSONObject(Blocklist.encode(it))) }
        snapshot.watchLater?.let { root.put("watchLater", VideoJson.encodeList(it)) }
        snapshot.favorites?.let { root.put("favorites", VideoJson.encodeList(it)) }
        snapshot.player?.let { player ->
            val section = JSONObject()
            // Absent (never chosen) and "off" are distinct — see PlayerSettings.
            player.captionsLanguage?.let { section.put("captionsLanguage", it) }
            player.speed?.let { section.put("speed", it.toDouble()) }
            player.qualityWifi?.let { section.put("qualityWifi", it) }
            player.qualityMetered?.let { section.put("qualityMetered", it) }
            root.put("player", section)
        }
        return root
    }

    /**
     * Unlike the stores' never-throw decoders (where junk means a broken home
     * screen), a config that can't be understood must FAIL loudly — a silent
     * partial import would look like success on the TV screen. The transfer
     * layer turns the throw into a visible "invalid" rejection on the phone.
     */
    internal fun decode(json: String): Envelope {
        val root = try {
            JSONObject(json)
        } catch (e: JSONException) {
            throw IllegalArgumentException("Not a board config: ${e.message}")
        }
        val format = root.optInt("format", -1)
        if (format != FORMAT) {
            // Version skew, either direction. Refusing outright beats guessing
            // at sections whose meaning may have changed.
            throw IllegalArgumentException(
                "Config format $format is not supported (this app understands " +
                    "$FORMAT) — update the app on this device and retry"
            )
        }
        val entries = root.optJSONArray("profiles") ?: JSONArray()
        val profiles = (0 until entries.length()).mapNotNull { i ->
            val o = entries.optJSONObject(i) ?: return@mapNotNull null
            val profile = o.optJSONObject("profile")
                ?.let { ProfileStore.decode(JSONArray().put(it).toString()).firstOrNull() }
                ?: return@mapNotNull null
            ProfileEntry(
                profile = profile,
                pin = o.optJSONObject("pin")?.let { pin ->
                    val hash = pin.optString("hash").takeIf { it.isNotBlank() }
                        ?: return@let null
                    ProfileStore.PinTransfer(
                        export = AppLockSettings.SequenceExport(
                            salt = pin.optString("salt"),
                            hash = hash,
                            length = pin.optInt("length", 0)
                        ),
                        kind = if (pin.optString("kind") == "dpad") PinKind.DPAD
                        else PinKind.DIGITS
                    )
                },
                sections = o.optJSONObject("sections")?.let { decodeSections(it) }
                    ?: Snapshot()
            )
        }
        if (profiles.isEmpty()) {
            throw IllegalArgumentException("Config carries no profiles")
        }
        return Envelope(
            profiles = profiles,
            activeId = root.optString("active").ifBlank { profiles.first().profile.id }
        )
    }

    internal fun decodeSections(root: JSONObject): Snapshot {
        // Unknown extra sections are simply never read — tolerance for the
        // reverse skew (older sender → newer TV) falls out of opt* lookups.
        return Snapshot(
            board = root.optJSONArray("board")?.let { BoardStore.decode(it.toString()) },
            lists = root.optJSONObject("lists")?.let { section ->
                section.keys().asSequence().associateWith { cardId ->
                    section.optJSONArray(cardId)?.let { VideoJson.decodeList(it) }.orEmpty()
                }
            },
            blocklist = root.optJSONObject("blocklist")?.let { Blocklist.decode(it.toString()) },
            watchLater = root.optJSONArray("watchLater")?.let { VideoJson.decodeList(it) },
            favorites = root.optJSONArray("favorites")?.let { VideoJson.decodeList(it) },
            player = root.optJSONObject("player")?.let { section ->
                PlayerSection(
                    captionsLanguage = if (section.has("captionsLanguage")) {
                        section.optString("captionsLanguage")
                    } else {
                        null
                    },
                    speed = if (section.has("speed")) {
                        section.optDouble("speed").toFloat()
                    } else {
                        null
                    },
                    qualityWifi = if (section.has("qualityWifi")) {
                        section.optInt("qualityWifi")
                    } else {
                        null
                    },
                    qualityMetered = if (section.has("qualityMetered")) {
                        section.optInt("qualityMetered")
                    } else {
                        null
                    }
                )
            }
        )
    }

    /** Seam for the JVM tests: [PlayerSettings] is constructible without Android. */
    internal fun applyPlayer(settings: PlayerSettings, section: PlayerSection) {
        // captionsLanguage is replaced unconditionally: the sender omits the
        // key only when its own value is "never chosen", and replace semantics
        // mean the TV should read the same way afterwards.
        settings.captionsLanguage = section.captionsLanguage
        section.speed?.let { settings.speed = it }
        section.qualityWifi?.let { settings.qualityWifi = it }
        section.qualityMetered?.let { settings.qualityMetered = it }
    }
}
