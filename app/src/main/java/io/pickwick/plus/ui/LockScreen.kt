package io.pickwick.plus.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.pickwick.plus.data.AppLockSettings
import kotlinx.coroutines.delay

/**
 * The parental lock's screens. The unlock screen is deliberately blind: a
 * parent unlocks in front of the kids, so nothing on screen may map to the
 * input — no keypad, no focus, no arrows, only neutral dots counting steps.
 * Setup is the one place feedback is wanted (the parent does it without an
 * audience), so there the steps render as arrow glyphs.
 */

/** Renders one entered step during setup, where feedback is wanted. */
private fun glyphOf(c: Char): Char = when (c) {
    'U' -> '↑'; 'D' -> '↓'; 'L' -> '←'; 'R' -> '→'; 'C' -> '•'; else -> c
}

private fun formatCountdown(millis: Long): String {
    val totalSeconds = (millis + 999) / 1000
    return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}

/**
 * Full-screen key trap: a focused Box is the only "input widget", so the
 * screen itself never shows anything focus-related. Directions become UDLR
 * steps and a short center/OK press is the fifth step, 'C'. A *held* OK
 * fires [onConfirm] where one is wanted (setup) — detected via the system's
 * key auto-repeat, and decided on KeyUp so a tap and a hold never both fire.
 * Everything center-shaped is consumed either way: a mashed OK must not
 * activate anything underneath. Shared with the profile PIN screens, which
 * need the same trap for the same reason.
 */
@Composable
internal fun DirectionCapture(
    onDirection: (Char) -> Unit,
    onConfirm: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    // Plain remember, not state: consulted only inside the key handler, and a
    // recomposition mid-press must not reset it.
    val centerHeld = remember { booleanArrayOf(false) }
    Box(
        Modifier
            .fillMaxSize()
            .focusRequester(focusRequester)
            .focusable()
            .onKeyEvent { event ->
                val isCenter = event.key == Key.DirectionCenter ||
                    event.key == Key.Enter || event.key == Key.NumPadEnter
                if (isCenter) {
                    when {
                        event.type == KeyEventType.KeyDown &&
                            event.nativeKeyEvent.repeatCount == 0 ->
                            centerHeld[0] = false
                        event.type == KeyEventType.KeyDown -> {
                            // First auto-repeat = the press became a hold.
                            if (!centerHeld[0]) {
                                centerHeld[0] = true
                                onConfirm?.invoke()
                            }
                        }
                        event.type == KeyEventType.KeyUp ->
                            if (!centerHeld[0]) onDirection('C')
                    }
                    return@onKeyEvent true
                }
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                when (event.key) {
                    Key.DirectionUp -> { onDirection('U'); true }
                    Key.DirectionDown -> { onDirection('D'); true }
                    Key.DirectionLeft -> { onDirection('L'); true }
                    Key.DirectionRight -> { onDirection('R'); true }
                    else -> false
                }
            },
        contentAlignment = Alignment.Center,
        content = content
    )
}

/** One hollow dot per expected step, filling as steps land. Neutral by
 *  design: the dots reveal the count, never the directions. */
@Composable
private fun EntryDots(total: Int, filled: Int, error: Boolean) {
    val color = if (error) MaterialTheme.colorScheme.error
    else MaterialTheme.colorScheme.onSurface
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        repeat(total) { index ->
            Box(
                Modifier
                    .size(16.dp)
                    .then(
                        if (index < filled) Modifier.background(color, CircleShape)
                        else Modifier.border(2.dp, color.copy(alpha = 0.6f), CircleShape)
                    )
            )
        }
    }
}

/**
 * The blind unlock gate. Back is deliberately not intercepted: a locked app
 * should let the kid leave, not trap them in front of it.
 */
@Composable
fun LockGateScreen(settings: AppLockSettings, onUnlocked: () -> Unit) {
    val length = settings.sequenceLength
    var entered by remember { mutableStateOf("") }
    var errorText by remember { mutableStateOf<String?>(null) }
    var errorFlash by remember { mutableStateOf(false) }
    // Read at first composition, not only after a failed attempt: a relaunch
    // mid-lockout must show the countdown immediately, not five free guesses.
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

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        DirectionCapture(
            onDirection = step@{ c ->
                if (lockoutMillis > 0) return@step
                errorText = null
                errorFlash = false
                val next = entered + c
                if (next.length < length) {
                    entered = next
                    return@step
                }
                // The blind screen has no submit key; the stored length is
                // what tells us when to evaluate.
                entered = ""
                when (val result = settings.verify(next)) {
                    is AppLockSettings.VerifyResult.Success -> onUnlocked()
                    is AppLockSettings.VerifyResult.Failure -> {
                        errorText = "Try again — ${result.remainingAttempts} " +
                            if (result.remainingAttempts == 1) "attempt left" else "attempts left"
                        errorFlash = true
                    }
                    is AppLockSettings.VerifyResult.LockedOut ->
                        lockoutMillis = result.remainingMillis
                }
            }
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    Icons.Default.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(32.dp),
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    "Pickwick+",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(32.dp))
                if (lockoutMillis > 0) {
                    Text(
                        "Locked — try again in ${formatCountdown(lockoutMillis)}",
                        color = MaterialTheme.colorScheme.error
                    )
                } else {
                    EntryDots(total = length, filled = entered.length, error = errorFlash)
                    Spacer(Modifier.height(24.dp))
                    // Reserved height so the error line doesn't shift the dots.
                    Text(
                        errorText ?: "",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

/**
 * Two-phase enroll: choose, then confirm. Center/OK is the confirm key here —
 * which is exactly why it stays out of the sequence alphabet.
 */
@Composable
fun LockSetupScreen(
    settings: AppLockSettings,
    onDone: (Boolean) -> Unit,
    allowSkip: Boolean
) {
    // Phase 1 while null; holds the first entry during phase 2.
    var first by remember { mutableStateOf<String?>(null) }
    var entered by remember { mutableStateOf("") }
    var hint by remember { mutableStateOf<String?>(null) }

    BackHandler { onDone(false) }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        DirectionCapture(
            onDirection = { c ->
                if (entered.length < AppLockSettings.MAX_LENGTH) {
                    entered += c
                    hint = null
                } else {
                    hint = "At most ${AppLockSettings.MAX_LENGTH} presses — hold OK to finish"
                }
            },
            onConfirm = {
                val confirming = first
                if (confirming == null) {
                    if (AppLockSettings.isValidSequence(entered)) {
                        first = entered
                        entered = ""
                        hint = null
                    } else {
                        hint = "Use ${AppLockSettings.MIN_LENGTH}–${AppLockSettings.MAX_LENGTH} " +
                            "presses of Up/Down/Left/Right/OK"
                    }
                } else if (entered == confirming) {
                    settings.setSequence(entered)
                    onDone(true)
                } else {
                    first = null
                    entered = ""
                    hint = "Didn't match — start over"
                }
            }
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(32.dp)
            ) {
                Icon(
                    Icons.Default.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(32.dp),
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    if (first == null) "Lock Pickwick+" else "Confirm your pattern",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    if (first == null) {
                        "Choose an unlock pattern: ${AppLockSettings.MIN_LENGTH}–" +
                            "${AppLockSettings.MAX_LENGTH} presses of Up/Down/Left/Right/OK, " +
                            "then hold OK to finish"
                    } else {
                        "Enter it again to confirm, then hold OK"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(32.dp))
                Text(
                    // A visible placeholder keeps the line's height stable
                    // before the first press.
                    if (entered.isEmpty()) " "
                    else entered.map(::glyphOf).joinToString("  "),
                    style = MaterialTheme.typography.headlineMedium
                )
                Spacer(Modifier.height(24.dp))
                Text(
                    hint ?: "",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
                if (allowSkip) {
                    Spacer(Modifier.height(24.dp))
                    // D-pad directions are sequence input on this screen, so
                    // focus can never travel here by remote — Back is the
                    // remote's skip; the button serves touch and pointers.
                    OutlinedButton(
                        onClick = { onDone(false) },
                        modifier = Modifier.dpadFocusHighlight(CircleShape)
                    ) {
                        Text("Not now")
                    }
                }
            }
        }
    }
}

/**
 * Lock management, reached from the board. A configured lock demands the
 * current sequence first — the screen is reachable by anyone holding the
 * remote, so knowing the pattern is the authorization.
 */
@Composable
fun LockManageScreen(settings: AppLockSettings, onClose: () -> Unit) {
    var verified by remember { mutableStateOf(false) }
    // Straight to setup when nothing is configured. setupDeclined is left
    // as-is either way — it only gates first-run nagging.
    var changing by remember { mutableStateOf(!settings.isConfigured) }

    when {
        changing -> LockSetupScreen(
            settings = settings,
            onDone = { onClose() },
            allowSkip = false
        )
        !verified -> {
            // The gate itself never intercepts Back; here Back must return to
            // the board rather than exit the activity.
            BackHandler { onClose() }
            LockGateScreen(settings, onUnlocked = { verified = true })
        }
        else -> Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            BackHandler { onClose() }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        "App lock",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(32.dp))
                    OutlinedButton(
                        onClick = { changing = true },
                        modifier = Modifier.dpadFocusHighlight(CircleShape)
                    ) {
                        Text("Change pattern")
                    }
                    Spacer(Modifier.height(16.dp))
                    OutlinedButton(
                        onClick = {
                            settings.clearSequence()
                            AppLock.unlock()
                            onClose()
                        },
                        modifier = Modifier.dpadFocusHighlight(CircleShape)
                    ) {
                        Text("Remove lock")
                    }
                }
            }
        }
    }
}
