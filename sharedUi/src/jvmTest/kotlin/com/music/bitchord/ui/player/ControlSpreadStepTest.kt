package com.music.bitchord.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlSpreadStepTest {

    @Test
    fun alwaysReturnsEvenPixelsAndSnapsWithinTwoPx() {
        assertEquals(20, stepControlSpreadPx(currentPx = 19, targetPx = 20))
        assertEquals(20, stepControlSpreadPx(currentPx = 21, targetPx = 20))
        assertEquals(20, stepControlSpreadPx(currentPx = 18, targetPx = 20))
        assertEquals(20, stepControlSpreadPx(currentPx = 22, targetPx = 20))
        // Odd targets round down to even pixels so spread never overshoots slack.
        assertEquals(20, stepControlSpreadPx(currentPx = 20, targetPx = 21))
        assertEquals(20, stepControlSpreadPx(currentPx = 18, targetPx = 21))
        assertEquals(0, stepControlSpreadPx(currentPx = 1, targetPx = 0))
    }

    @Test
    fun convergesMonotonicallyWithoutOscillating() {
        var current = 0
        val target = 48
        var steps = 0
        while (current != target && steps < 30) {
            val next = stepControlSpreadPx(current, target)
            assertEquals("every step must be even: $next", 0, next % 2)
            assertTrue("must move monotonically toward target ($current -> $next)", next > current)
            current = next
            steps++
        }
        assertEquals(target, current)
        assertTrue("expected fast convergence, took $steps steps", steps < 20)
    }

    @Test
    fun neverReturnsNegativeValues() {
        assertEquals(0, stepControlSpreadPx(currentPx = 0, targetPx = -10))
        assertEquals(0, stepControlSpreadPx(currentPx = 2, targetPx = -4))
    }
}
