package io.pickwick.plus.ui

/** Tracks a held select key independently of the window that receives its release. */
internal class DpadPress {
    enum class Action { NONE, CLICK, LONG_CLICK }
    private var key: Int? = null
    private var startedAt = 0L
    private var repeated = false
    private var fired = false

    fun down(keyCode: Int, eventTime: Long, repeatCount: Int) {
        if (repeatCount == 0) {
            key = keyCode
            startedAt = eventTime
            repeated = false
            fired = false
        } else if (key == keyCode) repeated = true
    }

    fun longPress(): Boolean {
        if (key == null || fired) return false
        fired = true
        return true
    }

    fun up(keyCode: Int, eventTime: Long, canceled: Boolean, longPressMs: Long): Action {
        val matches = key == keyCode
        val elapsed = eventTime - startedAt
        val held = repeated || elapsed >= longPressMs
        val alreadyFired = fired
        cancel()
        return when {
            !matches || canceled || alreadyFired -> Action.NONE
            held -> Action.LONG_CLICK
            else -> Action.CLICK
        }
    }

    fun cancel() { key = null; repeated = false; fired = false }
}

/** A popup consumes only the tail of the select gesture that opened it. */
internal class DpadOpeningGesture {
    private var key: Int? = null
    fun arm(keyCode: Int) { key = keyCode }
    fun consume(keyCode: Int, down: Boolean, repeatCount: Int): Boolean {
        if (key != keyCode) return false
        if (down && repeatCount == 0) {
            key = null // A fresh press must always be able to select a menu item.
            return false
        }
        if (!down) key = null
        return true
    }
}

/** Same 400 ms held-scroll pacing as Pickwick. Individual taps stay immediate. */
internal class DpadRepeatThrottle(private val intervalMs: Long = 400L) {
    private var lastStepAt = 0L
    fun consume(eventTime: Long, repeatCount: Int): Boolean {
        if (repeatCount == 0 || eventTime - lastStepAt >= intervalMs) {
            lastStepAt = eventTime
            return false
        }
        return true
    }
}
