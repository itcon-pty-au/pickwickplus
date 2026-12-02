package io.pickwick.plus.ui

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.view.KeyEvent
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.Spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** UiModeManager, not Configuration.uiMode: the manager answers for the
 *  device, not for whatever configuration override is currently applied. */
fun isTelevision(context: Context): Boolean {
    val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
    return uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
}

/** How long the focus ring takes to fade in/out. Short and linear-out: the
 *  ring must feel like it *is* the cursor, not an effect trailing it. */
private const val FOCUS_ANIM_MS = 110

/** Matches Pickwick's proven TV scroll: preserve velocity across held-key steps. */
@OptIn(ExperimentalFoundationApi::class)
internal object TvBoardBringIntoViewSpec : BringIntoViewSpec {
    override val scrollAnimationSpec = spring<Float>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow
    )

    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val target = containerSize * 0.25f
        val leadingEdge = if (size <= containerSize && containerSize - target < size)
            containerSize - size else target
        return offset - leadingEdge
    }
}

/**
 * D-pad focus ring for TV: there is no touch at 3 meters and Compose's default
 * indication is invisible there — without a visible ring the app cannot be
 * driven by remote at all. Inert on phones, where items only gain focus from
 * D-pad/keyboard, so it costs nothing on the primary form factor. Placed
 * *before* the element's clickable so onFocusChanged observes that clickable's
 * own focus target.
 *
 * TV uses Pickwick's static ring: no scale or focus animation. Other devices
 * retain the animated keyboard focus treatment; when [scaleOnFocus] is used,
 * place this before clip so the growing content is not cropped.
 *
 * Everything animated is read in the draw phase (and the graphicsLayer
 * lambda), never in composition: the earlier version read the fraction while
 * composing and swapped border/background/layer modifiers in and out of the
 * chain as it crossed zero, so every focus move recomposed two cells on each
 * animation frame and re-laid them out with a freshly allocated render layer
 * — visible as a hitch per D-pad press on a Chromecast-class TV. Now a focus
 * move invalidates draw only; the modifier chain never changes shape.
 */
fun Modifier.dpadFocusHighlight(
    shape: Shape = RoundedCornerShape(8.dp),
    scaleOnFocus: Boolean = false,
    focusedOverride: Boolean? = null
): Modifier = composed {
    val tv = isTelevision(androidx.compose.ui.platform.LocalContext.current)
    var focused by remember { mutableStateOf(false) }
    val fraction = if (tv) null else animateFloatAsState(
        targetValue = if (focusedOverride ?: focused) 1f else 0f,
        animationSpec = tween(FOCUS_ANIM_MS, easing = LinearOutSlowInEasing),
        label = "dpadFocus"
    )
    // White, not the theme accent: at 3 meters a teal ring reads as part of
    // the artwork, while white reads as "the remote is pointing here" against
    // every thumbnail. (User decision 2026-08-30.)
    val ringColor = Color.White
    this
        .onFocusChanged { focused = it.isFocused }
        .then(
            if (scaleOnFocus && !tv) {
                Modifier.graphicsLayer {
                    val scale = 1f + 0.05f * fraction!!.value
                    scaleX = scale
                    scaleY = scale
                }
            } else Modifier
        )
        .drawWithContent {
            // Pickwick's fixed TV ring: no scale, shadow or focus animation
            // competing with the movement of the shelf itself.
            val f = if (tv) { if (focusedOverride ?: focused) 1f else 0f } else fraction!!.value
            // Same stacking as the old border+background pair: tint behind
            // the content, ring on top of it. Skipped entirely at rest, so a
            // phone never draws (or even builds) the outline.
            if (f > 0.01f) {
                val outline = shape.createOutline(size, layoutDirection, this)
                if (!tv) drawOutline(outline, ringColor.copy(alpha = 0.10f * f))
                drawContent()
                drawOutline(outline, ringColor.copy(alpha = f),
                    style = Stroke((if (tv) 5.dp else 2.dp).toPx()))
            } else {
                drawContent()
            }
        }
}

/** Raw remote repeats can arrive faster than a TV can compose the next row. */
fun Modifier.dpadHeldScrollThrottle(): Modifier = composed {
    val throttle = remember { DpadRepeatThrottle() }
    this.onPreviewKeyEvent { event ->
        val key = event.nativeKeyEvent
        if (key.action != KeyEvent.ACTION_DOWN || key.keyCode !in setOf(
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)) false
        else throttle.consume(key.eventTime, key.repeatCount)
    }
}

/**
 * Maps a held OK/Enter on the remote to [onLongPress] — the D-pad synonym for
 * the touch long-press that opens every video's action menu. Own the entire
 * select gesture so combinedClickable cannot start its own long-press timer.
 * Open at the system long-press threshold, including remotes without repeat.
 * The popup consumes the remaining repeat/UP events through a shared guard.
 */
fun Modifier.dpadLongPress(onClick: () -> Unit, onLongPress: () -> Unit): Modifier = composed {
    val press = remember { DpadPress() }
    val scope = rememberCoroutineScope()
    val latestLongPress by rememberUpdatedState(onLongPress)
    val latestClick by rememberUpdatedState(onClick)
    var holdJob by remember { mutableStateOf<Job?>(null) }
    DisposableEffect(Unit) { onDispose { holdJob?.cancel(); press.cancel() } }
    this.onFocusChanged {
        if (!it.isFocused) { holdJob?.cancel(); press.cancel() }
    }.onPreviewKeyEvent { event ->
        val native = event.nativeKeyEvent
        val isSelect = native.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            native.keyCode == KeyEvent.KEYCODE_ENTER ||
            native.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (!isSelect) return@onPreviewKeyEvent false
        when (native.action) {
            KeyEvent.ACTION_DOWN -> {
                press.down(native.keyCode, native.eventTime, native.repeatCount)
                if (native.repeatCount == 0) {
                    holdJob?.cancel()
                    val key = native.keyCode
                    holdJob = scope.launch {
                        delay(android.view.ViewConfiguration.getLongPressTimeout().toLong())
                        if (press.longPress()) {
                            openingDpadGesture.arm(key)
                            latestLongPress()
                        }
                    }
                } else if (press.longPress()) {
                    holdJob?.cancel()
                    openingDpadGesture.arm(native.keyCode)
                    latestLongPress()
                }
                true
            }
            KeyEvent.ACTION_UP -> {
                holdJob?.cancel()
                when (press.up(native.keyCode, native.eventTime, native.isCanceled,
                    android.view.ViewConfiguration.getLongPressTimeout().toLong())) {
                    DpadPress.Action.CLICK -> latestClick()
                    DpadPress.Action.LONG_CLICK -> latestLongPress()
                    DpadPress.Action.NONE -> Unit
                }
                true
            }
            else -> false
        }
    }
}

// UI-thread only; survives the focus transfer from a tile to a popup window.
private val openingDpadGesture = DpadOpeningGesture()

fun Modifier.consumeOpeningDpadGesture(): Modifier = onPreviewKeyEvent { event ->
    val key = event.nativeKeyEvent
    if (key.action != KeyEvent.ACTION_DOWN && key.action != KeyEvent.ACTION_UP) false
    else openingDpadGesture.consume(key.keyCode, key.action == KeyEvent.ACTION_DOWN, key.repeatCount)
}

/**
 * Overscan-safe inset for TV: a TV panel may crop up to ~5% of each edge, so
 * top-level screens pull their content in. No-op off TV — phone layouts keep
 * their own edge-to-edge padding untouched.
 */
fun Modifier.tvSafeArea(isTv: Boolean): Modifier =
    if (isTv) this.padding(horizontal = 32.dp, vertical = 12.dp) else this
