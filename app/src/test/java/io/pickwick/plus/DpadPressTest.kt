package io.pickwick.plus

import io.pickwick.plus.ui.DpadPress
import io.pickwick.plus.ui.DpadOpeningGesture
import io.pickwick.plus.ui.DpadRepeatThrottle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class DpadPressTest {
    @Test fun heldNavigationIsPacedButSeparateTapsStayImmediate() {
        val throttle = DpadRepeatThrottle()
        assertFalse(throttle.consume(1000, 0))
        assertTrue(throttle.consume(1050, 1))
        assertTrue(throttle.consume(1350, 7))
        assertFalse(throttle.consume(1400, 8))
        assertTrue(throttle.consume(1450, 9))
        assertFalse(throttle.consume(1460, 0))
        assertFalse(throttle.consume(1470, 0))
    }
    @Test fun thresholdOpensBeforeReleaseAndReleaseCannotClick() {
        val press = DpadPress()
        press.down(23, 100, 0)
        assertTrue(press.longPress())
        assertFalse(press.longPress())
        press.down(23, 700, 1)
        assertFalse(press.longPress())
        assertEquals(DpadPress.Action.NONE, press.up(23, 900, false, 500))
    }

    @Test fun popupConsumesOpeningHoldButAcceptsNextSelection() {
        val guard = DpadOpeningGesture()
        guard.arm(23)
        assertTrue(guard.consume(23, true, 1))
        assertTrue(guard.consume(23, true, 2))
        assertFalse(guard.consume(20, true, 0)) // Down still navigates.
        assertTrue(guard.consume(23, false, 0))
        assertFalse(guard.consume(23, true, 0))
        assertFalse(guard.consume(23, false, 0))
    }

    @Test fun missingOpeningReleaseDoesNotBlockANewPress() {
        val guard = DpadOpeningGesture()
        guard.arm(66)
        assertFalse(guard.consume(66, true, 0))
        assertFalse(guard.consume(66, false, 0))
    }
    @Test fun shortSelectPlaysOnceOnRelease() {
        val press = DpadPress()
        press.down(23, 100, 0)
        assertEquals(DpadPress.Action.CLICK, press.up(23, 180, false, 500))
        assertEquals(DpadPress.Action.NONE, press.up(23, 190, false, 500))
    }

    @Test fun heldSelectOpensOnlyOnReleaseDespiteRepeatedDowns() {
        val press = DpadPress()
        press.down(23, 100, 0)
        for (repeat in 1..20) press.down(23, 600L + repeat * 50, repeat)
        assertEquals(DpadPress.Action.LONG_CLICK, press.up(23, 1700, false, 500))
        assertEquals(DpadPress.Action.NONE, press.up(23, 1800, false, 500))
        press.down(23, 2000, 0)
        assertEquals(DpadPress.Action.CLICK, press.up(23, 2100, false, 500))
    }

    @Test fun remotesWithoutAutoRepeatStillRecognizeHold() {
        val press = DpadPress()
        press.down(66, 100, 0)
        assertEquals(DpadPress.Action.LONG_CLICK, press.up(66, 600, false, 500))
    }

    @Test fun repeatedSelectWithOriginalReleaseTimestampIsStillAHold() {
        val press = DpadPress()
        press.down(23, 100, 0)
        press.down(23, 600, 1)
        assertEquals(DpadPress.Action.LONG_CLICK, press.up(23, 100, false, 500))
    }

    @Test fun focusLossOrCanceledReleaseNeverOpensMenu() {
        val press = DpadPress()
        press.down(23, 100, 0)
        press.cancel()
        press.down(23, 650, 1)
        assertEquals(DpadPress.Action.NONE, press.up(23, 700, false, 500))
        press.down(23, 800, 0)
        assertEquals(DpadPress.Action.NONE, press.up(23, 1500, true, 500))
    }
}
