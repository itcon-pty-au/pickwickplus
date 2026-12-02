package io.pickwick.plus.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.pickwick.plus.data.AppLockSettings
import io.pickwick.plus.data.PinKind
import io.pickwick.plus.data.Profile
import io.pickwick.plus.data.ProfileStore
import kotlinx.coroutines.delay

/**
 * Profiles UI: the launch gate ("Who's watching?" → PIN), the numeric PIN
 * screens, and management (add/rename/PIN/delete/switch). The PIN engine is
 * [AppLockSettings] with a digit alphabet, so attempt budgets and lockouts
 * behave exactly like the TV lock's.
 */

/** Avatar palette; [Profile.colorIndex] indexes it (see ProfileStore.COLOR_COUNT). */
private val AVATAR_COLORS = listOf(
    Color(0xFF0F5E6E), // house teal-blue
    Color(0xFF7B4FA6),
    Color(0xFFB3573A),
    Color(0xFF3A7D44),
    Color(0xFFA6406E),
    Color(0xFF5A6AA8),
    Color(0xFF8A7A2E),
    Color(0xFF546E7A)
)

@Composable
fun ProfileAvatar(profile: Profile, size: androidx.compose.ui.unit.Dp, modifier: Modifier = Modifier) {
    val color = AVATAR_COLORS[profile.colorIndex % AVATAR_COLORS.size]
    Box(
        modifier
            .size(size)
            .background(color, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Text(
            profile.name.trim().take(1).uppercase().ifBlank { "?" },
            style = if (size >= 72.dp) MaterialTheme.typography.headlineMedium
            else MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = Color.White
        )
    }
}

private fun formatCountdown(millis: Long): String {
    val totalSeconds = (millis + 999) / 1000
    return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}

/** One dot per entered digit — length varies, so dots grow rather than
 *  pre-render the target count (which would leak the PIN's length on setup). */
@Composable
private fun PinDots(count: Int, total: Int?, error: Boolean) {
    val color = if (error) MaterialTheme.colorScheme.error
    else MaterialTheme.colorScheme.onSurface
    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.height(16.dp)
    ) {
        repeat(total ?: count) { index ->
            Box(
                Modifier
                    .size(16.dp)
                    .then(
                        if (index < count) Modifier.background(color, CircleShape)
                        else Modifier.border(2.dp, color.copy(alpha = 0.6f), CircleShape)
                    )
            )
        }
    }
}

/** Setup-time feedback glyph for a D-pad pattern step (the TV lock's idiom). */
private fun dpadGlyph(c: Char): Char = when (c) {
    'U' -> '↑'; 'D' -> '↓'; 'L' -> '←'; 'R' -> '→'; 'C' -> '•'; else -> c
}

/** One 72dp cell of either pad — shared so the two pads line up visually. */
@Composable
private fun PadKey(label: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .size(72.dp)
            .dpadFocusHighlight(CircleShape)
    ) {
        Text(label, style = MaterialTheme.typography.headlineSmall)
    }
}

/**
 * Arrow-cross pad for D-pad pattern entry on touch screens. Center OK is a
 * pattern step like on the TV (the alphabet's 'C'), never a submit — setup
 * confirms with its explicit button, the gate evaluates at length.
 */
@Composable
private fun DpadPad(enabled: Boolean, onStep: (Char) -> Unit, onBackspace: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Row {
            Spacer(Modifier.size(72.dp))
            PadKey("↑", enabled) { onStep('U') }
            Spacer(Modifier.size(72.dp))
        }
        Row {
            PadKey("←", enabled) { onStep('L') }
            PadKey("OK", enabled) { onStep('C') }
            PadKey("→", enabled) { onStep('R') }
        }
        Row {
            Spacer(Modifier.size(72.dp))
            PadKey("↓", enabled) { onStep('D') }
            PadKey("⌫", enabled, onBackspace)
        }
    }
}

/** The pad matching a PIN's stored kind. */
@Composable
private fun PinPad(
    kind: PinKind,
    enabled: Boolean,
    onStep: (Char) -> Unit,
    onBackspace: () -> Unit
) {
    when (kind) {
        PinKind.DIGITS -> PinKeypad(enabled, onStep, onBackspace)
        PinKind.DPAD -> DpadPad(enabled, onStep, onBackspace)
    }
}

/** 3×4 keypad; plain buttons so D-pad focus travel works on TV via the
 *  house focus highlight. */
@Composable
private fun PinKeypad(enabled: Boolean, onDigit: (Char) -> Unit, onBackspace: () -> Unit) {
    val rows = listOf("123", "456", "789")
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        rows.forEach { row ->
            Row {
                row.forEach { digit ->
                    PadKey(digit.toString(), enabled) { onDigit(digit) }
                }
            }
        }
        Row {
            Spacer(Modifier.size(72.dp))
            PadKey("0", enabled) { onDigit('0') }
            PadKey("⌫", enabled, onBackspace)
        }
    }
}

/**
 * Centering frame for the PIN screens: a plain Box where a pad is on screen,
 * or the parental lock's full-screen key trap when the pattern comes off the
 * remote — the same [DirectionCapture], so both gates read identical keys.
 */
@Composable
private fun PinEntryFrame(
    blind: Boolean,
    onDirection: (Char) -> Unit,
    onConfirm: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    if (blind) {
        DirectionCapture(onDirection = onDirection, onConfirm = onConfirm, content = content)
    } else {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center, content = content)
    }
}

/**
 * PIN check for one profile. Evaluates automatically at the stored length —
 * same no-submit idiom as the TV gate — with the shared attempt/lockout
 * policy underneath.
 */
@Composable
fun PinGateScreen(
    settings: AppLockSettings,
    kind: PinKind,
    title: String,
    onSuccess: () -> Unit,
    onBack: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val isTv = remember(context) { isTelevision(context) }
    // A pattern on TV is entered on the remote itself. The arrow cross is the
    // phone's affordance: at three meters it would mean D-pad-travelling to
    // the very keys it mirrors. Digits keep their keypad even on TV — no
    // remote has number keys, so there the on-screen pad IS the input device.
    val blind = isTv && kind == PinKind.DPAD
    val length = settings.sequenceLength
    var entered by remember { mutableStateOf("") }
    var errorText by remember { mutableStateOf<String?>(null) }
    var errorFlash by remember { mutableStateOf(false) }
    // Read at first composition: a relaunch mid-lockout shows the countdown
    // immediately, not five free guesses.
    var lockoutMillis by remember { mutableStateOf(settings.lockoutRemainingMillis()) }

    LaunchedEffect(lockoutMillis > 0) {
        while (lockoutMillis > 0) {
            delay(1000)
            lockoutMillis = settings.lockoutRemainingMillis()
        }
    }
    LaunchedEffect(errorFlash) {
        if (errorFlash) {
            delay(1500)
            errorFlash = false
        }
    }
    if (onBack != null) BackHandler { onBack() }

    // One handler for both input routes: a pad tap and a remote press are the
    // same step, so neither can drift from the other's attempt policy.
    fun step(c: Char) {
        if (lockoutMillis > 0) return
        errorText = null
        errorFlash = false
        val next = entered + c
        if (next.length < length) {
            entered = next
            return
        }
        entered = ""
        when (val result = settings.verify(next)) {
            is AppLockSettings.VerifyResult.Success -> onSuccess()
            is AppLockSettings.VerifyResult.Failure -> {
                errorText = "Wrong " +
                    (if (kind == PinKind.DPAD) "pattern" else "PIN") +
                    " — ${result.remainingAttempts} " +
                    if (result.remainingAttempts == 1) "attempt left"
                    else "attempts left"
                errorFlash = true
            }
            is AppLockSettings.VerifyResult.LockedOut ->
                lockoutMillis = result.remainingMillis
        }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        PinEntryFrame(blind = blind, onDirection = ::step) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    Icons.Default.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(32.dp),
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    title,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    when {
                        blind -> "Enter your pattern on the remote"
                        kind == PinKind.DPAD -> "Enter pattern"
                        else -> "Enter PIN"
                    },
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(Modifier.height(24.dp))
                if (lockoutMillis > 0) {
                    Text(
                        "Locked — try again in ${formatCountdown(lockoutMillis)}",
                        color = MaterialTheme.colorScheme.error
                    )
                } else {
                    PinDots(count = entered.length, total = length, error = errorFlash)
                    Spacer(Modifier.height(8.dp))
                    // Reserved height so the error line doesn't shift the pad.
                    Text(
                        errorText ?: "",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                if (!blind) {
                    Spacer(Modifier.height(16.dp))
                    PinPad(
                        kind = kind,
                        enabled = lockoutMillis <= 0,
                        onStep = ::step,
                        onBackspace = { entered = entered.dropLast(1) }
                    )
                }
                if (onBack != null) {
                    Spacer(Modifier.height(16.dp))
                    if (blind) {
                        // Every direction is pattern input, so focus can never
                        // travel to a button — Back is the remote's way out.
                        Text(
                            "Press Back to pick someone else",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                        )
                    } else {
                        TextButton(
                            onClick = onBack,
                            modifier = Modifier.dpadFocusHighlight(CircleShape)
                        ) { Text("Back") }
                    }
                }
            }
        }
    }
}

/**
 * Two-phase enroll (choose, confirm) with an explicit Next/Set button —
 * variable length means the pad can't know when a phase is done; on TV, where
 * the steps come off the remote, a held OK is that button. The kind chooser
 * (digits vs D-pad pattern) shows only until the first phase is committed:
 * kind and sequence are one decision.
 *
 * Feedback differs by kind on purpose: digits show anonymous dots (a PIN is
 * muscle memory), a pattern echoes its arrow glyphs — the TV setup idiom,
 * because arrows are hard to keep in your head unseen.
 */
@Composable
fun PinSetupScreen(
    profileName: String,
    onSet: (String, PinKind) -> Unit,
    onCancel: () -> Unit
) {
    val context = LocalContext.current
    val isTv = remember(context) { isTelevision(context) }
    // TV enrolls a pattern, full stop — and so shows no kind chooser: the
    // remote can't type digits, so the numeric kind would enroll a PIN that
    // nobody sitting in front of this screen could enter again.
    var kind by remember { mutableStateOf(if (isTv) PinKind.DPAD else PinKind.DIGITS) }
    var first by remember { mutableStateOf<String?>(null) }
    var entered by remember { mutableStateOf("") }
    var hint by remember { mutableStateOf<String?>(null) }
    val noun = if (kind == PinKind.DPAD) "pattern" else "PIN"
    val steps = if (kind == PinKind.DPAD) "presses" else "digits"

    BackHandler { onCancel() }

    fun step(c: Char) {
        if (entered.length < AppLockSettings.MAX_LENGTH) {
            entered += c
            hint = null
        } else {
            hint = "At most ${AppLockSettings.MAX_LENGTH} $steps" +
                if (isTv) " — hold OK to finish" else ""
        }
    }

    /** Advance a phase: the button's action on touch, held OK on the remote.
     *  Guards the minimum itself — blind entry has no disabled button. */
    fun commit() {
        val confirming = first
        if (confirming == null) {
            if (entered.length < AppLockSettings.MIN_LENGTH) {
                hint = "Use ${AppLockSettings.MIN_LENGTH}–" +
                    "${AppLockSettings.MAX_LENGTH} $steps"
                return
            }
            first = entered
            entered = ""
            hint = null
        } else if (entered == confirming) {
            onSet(entered, kind)
        } else {
            first = null
            entered = ""
            hint = "Didn't match — start over"
        }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        PinEntryFrame(blind = isTv, onDirection = ::step, onConfirm = ::commit) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(32.dp)
            ) {
                Text(
                    if (first == null) "Lock $profileName" else "Confirm $noun",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    (if (first == null) {
                        "${AppLockSettings.MIN_LENGTH}–${AppLockSettings.MAX_LENGTH} $steps"
                    } else "Enter it again") + if (isTv) ", then hold OK" else "",
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )
                if (first == null && !isTv) {
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        FilterChip(
                            selected = kind == PinKind.DIGITS,
                            onClick = {
                                if (kind != PinKind.DIGITS) {
                                    kind = PinKind.DIGITS
                                    entered = ""
                                    hint = null
                                }
                            },
                            label = { Text("Numbers") },
                            modifier = Modifier.dpadFocusHighlight(CircleShape)
                        )
                        FilterChip(
                            selected = kind == PinKind.DPAD,
                            onClick = {
                                if (kind != PinKind.DPAD) {
                                    kind = PinKind.DPAD
                                    entered = ""
                                    hint = null
                                }
                            },
                            label = { Text("D-pad pattern") },
                            modifier = Modifier.dpadFocusHighlight(CircleShape)
                        )
                    }
                }
                Spacer(Modifier.height(24.dp))
                if (kind == PinKind.DPAD) {
                    Text(
                        // A visible placeholder keeps the line's height stable
                        // before the first press.
                        if (entered.isEmpty()) " "
                        else entered.map(::dpadGlyph).joinToString("  "),
                        style = MaterialTheme.typography.headlineMedium
                    )
                } else {
                    PinDots(count = entered.length, total = null, error = false)
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    hint ?: "",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
                Spacer(Modifier.height(16.dp))
                if (isTv) {
                    // Directions are pattern steps, so nothing here can take
                    // focus: hold OK commits the phase, Back backs out.
                    Text(
                        "Press Back to cancel",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                } else {
                    PinPad(
                        kind = kind,
                        enabled = true,
                        onStep = ::step,
                        onBackspace = { entered = entered.dropLast(1) }
                    )
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        TextButton(
                            onClick = onCancel,
                            modifier = Modifier.dpadFocusHighlight(CircleShape)
                        ) { Text("Cancel") }
                        OutlinedButton(
                            onClick = ::commit,
                            enabled = entered.length >= AppLockSettings.MIN_LENGTH,
                            modifier = Modifier.dpadFocusHighlight(CircleShape)
                        ) {
                            Text(if (first == null) "Next" else "Set $noun")
                        }
                    }
                }
            }
        }
    }
}

/** One profile tile on the launch gate: the 88.dp avatar plus its name. */
private val TILE_WIDTH = 120.dp

/**
 * The launch gate: profile picker (skipped when only one profile exists),
 * then that profile's PIN if it has one. [onEnter] fires exactly once with
 * the chosen, verified profile.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProfileGateScreen(store: ProfileStore, onEnter: (Profile) -> Unit) {
    val profiles = remember { store.profiles() }
    val pinned = remember { profiles.associate { it.id to store.hasPin(it.id) } }
    var chosen by remember {
        mutableStateOf(if (profiles.size == 1) profiles.first() else null)
    }

    val target = chosen
    if (target != null) {
        if (pinned[target.id] != true) {
            // No PIN on the picked profile — straight in. LaunchedEffect, not
            // a plain call: onEnter navigates, which is a side effect.
            LaunchedEffect(target.id) { onEnter(target) }
        } else {
            PinGateScreen(
                settings = remember(target.id) { store.pinSettings(target.id) },
                kind = remember(target.id) { store.pinKind(target.id) },
                title = target.name,
                onSuccess = { onEnter(target) },
                onBack = if (profiles.size > 1) ({ chosen = null }) else null
            )
        }
        return
    }

    // The grid is the whole screen, so it takes focus on arrival — including
    // the arrival that is a Back out of a PIN, where the remote would
    // otherwise spend its first press just re-finding the tiles.
    val firstTile = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { firstTile.requestFocus() } }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                "Who's watching?",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(32.dp))
            // FlowRow, not a grid: an adaptive grid pins its columns to the
            // left edge, so two profiles on a TV sat in the far corner under a
            // centred heading. A flow row centres the tiles it actually has,
            // and wraps to a second line only when there are enough to need it.
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(24.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
            ) {
                profiles.forEach { profile ->
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            // A fixed tile width keeps the flow's columns even
                            // and long names truncating the same way.
                            .width(TILE_WIDTH)
                            .dpadFocusHighlight(MaterialTheme.shapes.medium)
                            .then(
                                if (profile.id == profiles.first().id) {
                                    Modifier.focusRequester(firstTile)
                                } else Modifier
                            )
                            .clickable { chosen = profile }
                            .padding(8.dp)
                    ) {
                        ProfileAvatar(profile, size = 88.dp)
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (pinned[profile.id] == true) {
                                Icon(
                                    Icons.Default.Lock,
                                    contentDescription = "PIN protected",
                                    modifier = Modifier.size(14.dp),
                                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                )
                                Spacer(Modifier.width(4.dp))
                            }
                            Text(
                                profile.name,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

/** What a verified PIN authorizes next, inside the manage screen. */
private enum class VerifiedAction { SWITCH, CHANGE_PIN, REMOVE_PIN, DELETE }

private sealed interface ManagePending {
    data class Verify(val profile: Profile, val then: VerifiedAction) : ManagePending
    data class Setup(val profile: Profile) : ManagePending
    data class Rename(val profile: Profile) : ManagePending
    data class ConfirmDelete(val profile: Profile) : ManagePending
    data object Add : ManagePending
}

/**
 * Profile management, reached from the board. Entering, changing, or deleting
 * a PIN-protected profile demands that profile's PIN first — holding the
 * phone isn't authorization, knowing the PIN is.
 */
@Composable
fun ProfileManageScreen(
    store: ProfileStore,
    onSwitched: (Profile) -> Unit,
    onClose: () -> Unit
) {
    var profiles by remember { mutableStateOf(store.profiles()) }
    // Bumped after any PIN write so the lock glyphs re-derive.
    var pinVersion by remember { mutableStateOf(0) }
    val pinned = remember(profiles, pinVersion) {
        profiles.associate { it.id to store.hasPin(it.id) }
    }
    // Drives the menu wording ("Change PIN" vs "Change pattern").
    val pinKinds = remember(profiles, pinVersion) {
        profiles.associate { it.id to store.pinKind(it.id) }
    }
    var pending by remember { mutableStateOf<ManagePending?>(null) }
    var menuFor by remember { mutableStateOf<String?>(null) }
    // The car pointer, mirrored as state so the row updates on pick/delete.
    var carId by remember { mutableStateOf(store.carProfileId) }
    val activeId = store.activeId

    fun reload() {
        profiles = store.profiles()
    }

    when (val p = pending) {
        is ManagePending.Verify -> {
            PinGateScreen(
                settings = remember(p.profile.id) { store.pinSettings(p.profile.id) },
                kind = remember(p.profile.id) { store.pinKind(p.profile.id) },
                title = p.profile.name,
                onSuccess = {
                    when (p.then) {
                        VerifiedAction.SWITCH -> onSwitched(p.profile)
                        VerifiedAction.CHANGE_PIN -> pending = ManagePending.Setup(p.profile)
                        VerifiedAction.REMOVE_PIN -> {
                            store.clearPin(p.profile.id)
                            pinVersion++
                            pending = null
                        }
                        VerifiedAction.DELETE ->
                            pending = ManagePending.ConfirmDelete(p.profile)
                    }
                },
                onBack = { pending = null }
            )
            return
        }
        is ManagePending.Setup -> {
            PinSetupScreen(
                profileName = p.profile.name,
                onSet = { pin, kind ->
                    store.setPin(p.profile.id, pin, kind)
                    pinVersion++
                    pending = null
                },
                onCancel = { pending = null }
            )
            return
        }
        else -> {}
    }

    BackHandler { onClose() }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Profiles",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
            }
            Text(
                "Tap a profile to switch. Each profile has its own catalogs, " +
                    "history and settings; downloads are shared.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
            )
            Spacer(Modifier.height(16.dp))
            LazyColumn(Modifier.weight(1f)) {
                items(profiles.size, key = { profiles[it].id }) { index ->
                    val profile = profiles[index]
                    val isActive = profile.id == activeId
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .dpadFocusHighlight(MaterialTheme.shapes.medium)
                            .clickable(enabled = !isActive) {
                                // Entering someone's profile needs their PIN.
                                if (pinned[profile.id] == true) {
                                    pending = ManagePending.Verify(
                                        profile, VerifiedAction.SWITCH
                                    )
                                } else onSwitched(profile)
                            }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ProfileAvatar(profile, size = 44.dp)
                        Spacer(Modifier.width(16.dp))
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    profile.name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (pinned[profile.id] == true) {
                                    Spacer(Modifier.width(6.dp))
                                    Icon(
                                        Icons.Default.Lock,
                                        contentDescription = "PIN protected",
                                        modifier = Modifier.size(14.dp),
                                        tint = MaterialTheme.colorScheme.onSurface
                                            .copy(alpha = 0.6f)
                                    )
                                }
                            }
                            if (isActive) {
                                Text(
                                    "Current profile",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        Box {
                            IconButton(
                                onClick = { menuFor = profile.id },
                                modifier = Modifier.dpadFocusHighlight(CircleShape)
                            ) {
                                Icon(Icons.Default.MoreVert, contentDescription = "Profile options")
                            }
                            DropdownMenu(
                                expanded = menuFor == profile.id,
                                onDismissRequest = { menuFor = null }
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Rename") },
                                    onClick = {
                                        menuFor = null
                                        pending = ManagePending.Rename(profile)
                                    }
                                )
                                if (pinned[profile.id] == true) {
                                    val noun = if (pinKinds[profile.id] == PinKind.DPAD) {
                                        "pattern"
                                    } else "PIN"
                                    DropdownMenuItem(
                                        text = { Text("Change $noun") },
                                        onClick = {
                                            menuFor = null
                                            pending = ManagePending.Verify(
                                                profile, VerifiedAction.CHANGE_PIN
                                            )
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Remove $noun") },
                                        onClick = {
                                            menuFor = null
                                            pending = ManagePending.Verify(
                                                profile, VerifiedAction.REMOVE_PIN
                                            )
                                        }
                                    )
                                } else {
                                    DropdownMenuItem(
                                        text = { Text("Set PIN") },
                                        onClick = {
                                            menuFor = null
                                            pending = ManagePending.Setup(profile)
                                        }
                                    )
                                }
                                if (profiles.size > 1) {
                                    DropdownMenuItem(
                                        text = { Text("Delete profile") },
                                        onClick = {
                                            menuFor = null
                                            pending = if (pinned[profile.id] == true) {
                                                ManagePending.Verify(
                                                    profile, VerifiedAction.DELETE
                                                )
                                            } else {
                                                ManagePending.ConfirmDelete(profile)
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
            // Which profile the car serves, independent of who is signed in
            // here. Applies when Android Auto next connects.
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Android Auto", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "The car never asks for a PIN",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                }
                var carMenuOpen by remember { mutableStateOf(false) }
                Box {
                    TextButton(
                        onClick = { carMenuOpen = true },
                        modifier = Modifier.dpadFocusHighlight(CircleShape)
                    ) {
                        Text(
                            profiles.firstOrNull { it.id == carId }?.name
                                ?: "Follow active profile"
                        )
                    }
                    DropdownMenu(
                        expanded = carMenuOpen,
                        onDismissRequest = { carMenuOpen = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Follow active profile") },
                            onClick = {
                                carMenuOpen = false
                                store.carProfileId = null
                                carId = null
                            }
                        )
                        profiles.forEach { p ->
                            DropdownMenuItem(
                                text = { Text(p.name) },
                                onClick = {
                                    carMenuOpen = false
                                    store.carProfileId = p.id
                                    carId = p.id
                                }
                            )
                        }
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                OutlinedButton(
                    onClick = { pending = ManagePending.Add },
                    modifier = Modifier.dpadFocusHighlight(CircleShape)
                ) { Text("Add profile") }
                TextButton(
                    onClick = onClose,
                    modifier = Modifier.dpadFocusHighlight(CircleShape)
                ) { Text("Done") }
            }
        }
    }

    when (val p = pending) {
        is ManagePending.Rename -> NameDialog(
            title = "Rename profile",
            initial = p.profile.name,
            confirmLabel = "Rename",
            onConfirm = { name ->
                store.rename(p.profile.id, name)
                reload()
                pending = null
            },
            onDismiss = { pending = null }
        )
        is ManagePending.Add -> NameDialog(
            title = "Add profile",
            initial = "",
            confirmLabel = "Add",
            onConfirm = { name ->
                store.create(name)
                reload()
                pending = null
            },
            onDismiss = { pending = null }
        )
        is ManagePending.ConfirmDelete -> AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("Delete ${p.profile.name}?") },
            text = {
                Text(
                    "This removes the profile and all of its catalogs, lists, " +
                        "history and settings. Downloads are shared and stay."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val wasActive = p.profile.id == store.activeId
                    store.delete(p.profile.id)
                    pending = null
                    if (wasActive) {
                        // The live UI was built on the deleted profile's
                        // stores; hand over to the new active profile, which
                        // restarts the activity.
                        onSwitched(store.activeProfile())
                    } else {
                        reload()
                        // A car pointer at the deleted profile reads as null
                        // now; the row must say so too.
                        carId = store.carProfileId
                    }
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { pending = null }) { Text("Cancel") }
            }
        )
        else -> {}
    }
}

@Composable
private fun NameDialog(
    title: String,
    initial: String,
    confirmLabel: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                label = { Text("Name") }
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name.trim()) },
                enabled = name.isNotBlank()
            ) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
