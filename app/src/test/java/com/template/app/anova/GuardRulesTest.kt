package com.template.app.anova

import com.template.app.anova.GuardRules.StopKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardRulesTest {
    private val T0 = 1_000_000L
    private val MIN = 60_000L

    @Test fun `safe line is the food-safety temperature for a normal cook`() {
        assertEquals(54.5f, GuardRules.safeLineC(54.5f, 72f))
    }

    @Test fun `safe line drops below a cook set under it`() {
        // Fish at 50 °C would otherwise "violate" the line all night.
        assertEquals(45f, GuardRules.safeLineC(54.5f, 50f))
    }

    @Test fun `a stop from this app is the user's`() {
        assertEquals(StopKind.BY_USER, GuardRules.classifyStop(T0, T0 - 30_000, 2 * MIN, T0 - 60 * MIN))
    }

    @Test fun `a stop at the end of the timer is finished`() {
        assertEquals(StopKind.FINISHED, GuardRules.classifyStop(T0, 0L, 2 * MIN, T0 + MIN))
        assertEquals(StopKind.FINISHED, GuardRules.classifyStop(T0, 0L, 2 * MIN, T0 - 10 * MIN))
    }

    @Test fun `a stop mid-cook is unexpected`() {
        assertEquals(StopKind.UNEXPECTED, GuardRules.classifyStop(T0, 0L, 2 * MIN, T0 + 10 * 60 * MIN))
        assertEquals(StopKind.UNEXPECTED, GuardRules.classifyStop(T0, 0L, 2 * MIN, null))
        // An old stop from the app doesn't count.
        assertEquals(StopKind.UNEXPECTED, GuardRules.classifyStop(T0, T0 - 10 * MIN, 2 * MIN, null))
    }

    @Test fun `a stop is judged by when it was seen, not when it is checked`() {
        // Seen idle 3 h before the timer end; the phone slept and only checks at the end —
        // still unexpected, not "finished".
        val timerEnd = T0 + 3 * 60 * MIN
        assertEquals(StopKind.UNEXPECTED, GuardRules.classifyStop(T0, 0L, 2 * MIN, timerEnd))
        // The app's own Stop sent just after the idle state was seen still counts as the user's.
        assertEquals(StopKind.BY_USER, GuardRules.classifyStop(T0, T0 + 20_000, 2 * MIN, timerEnd))
    }

    @Test fun `a stop long after the timer ended, while still holding temperature, is unexpected`() {
        val end = T0
        // Seen running 3 h past the end (cooker holds temperature), then it stops: power cut?
        assertEquals(StopKind.UNEXPECTED,
            GuardRules.classifyStop(end + 3 * 60 * MIN, 0L, 2 * MIN, end, lastRunningAtMs = end + 3 * 60 * MIN - MIN))
        // Last seen running just before the end, stop only seen after a long outage: finished.
        assertEquals(StopKind.FINISHED,
            GuardRules.classifyStop(end + 2 * 60 * MIN, 0L, 2 * MIN, end, lastRunningAtMs = end - MIN))
    }

    @Test fun `auto-resume right away after a power cut`() {
        assertTrue(GuardRules.mayAutoResume(T0 + 30_000, T0, attempts = 0, powerCutSeen = true, acknowledged = false))
    }

    @Test fun `auto-resume waits out a stop that may be deliberate`() {
        // Someone pressed stop on the cooker: give them time to acknowledge the alarm first.
        assertFalse(GuardRules.mayAutoResume(T0 + MIN, T0, 0, powerCutSeen = false, acknowledged = false))
        assertTrue(GuardRules.mayAutoResume(T0 + GuardRules.RESUME_GRACE_MS, T0, 0, powerCutSeen = false, acknowledged = false))
    }

    @Test fun `auto-resume never after acknowledge or too many attempts`() {
        assertFalse(GuardRules.mayAutoResume(T0 + 60 * MIN, T0, 0, powerCutSeen = true, acknowledged = true))
        assertFalse(GuardRules.mayAutoResume(T0 + 60 * MIN, T0, GuardRules.MAX_RESUME_ATTEMPTS, powerCutSeen = true, acknowledged = false))
    }

    @Test fun `resume keeps the planned end time`() {
        assertEquals(3 * 3600, GuardRules.resumeTimerSeconds(T0, T0 + 3 * 3600_000L))
        assertNull(GuardRules.resumeTimerSeconds(T0, null))
        assertEquals(-1, GuardRules.resumeTimerSeconds(T0, T0 + 30_000L))   // practically over
    }

    @Test fun `exposure counts time below the line`() {
        var x = GuardRules.Exposure()
        val gap = 15 * MIN
        x = x.onReading(T0, 60f, 54.5f, gap)
        x = x.onReading(T0 + MIN, 53f, 54.5f, gap)              // crossed: half the interval
        x = x.onReading(T0 + 3 * MIN, 52f, 54.5f, gap)          // 2 more minutes below
        assertEquals(MIN / 2 + 2 * MIN, x.belowMs)
        assertEquals(T0 + MIN, x.belowSinceMs)
        assertTrue(x.belowFor(T0 + 3 * MIN, 2 * MIN))
        assertEquals(52f, x.lowestC)
        x = x.onReading(T0 + 4 * MIN, 60f, 54.5f, gap)          // recovered
        assertNull(x.belowSinceMs)
        assertFalse(x.belowFor(T0 + 4 * MIN, 0))
    }

    @Test fun `a long gap is unknown, not guessed`() {
        var x = GuardRules.Exposure()
        x = x.onReading(T0, 60f, 54.5f, 15 * MIN)
        x = x.onReading(T0 + 40 * MIN, 50f, 54.5f, 15 * MIN)
        assertEquals(0L, x.belowMs)
        assertEquals(40 * MIN, x.unknownMs)
        assertEquals(T0 + 40 * MIN, x.belowSinceMs)
    }

    @Test fun `the same reading twice is counted once`() {
        var x = GuardRules.Exposure()
        x = x.onReading(T0, 50f, 54.5f, 15 * MIN)
        x = x.onReading(T0 + MIN, 50f, 54.5f, 15 * MIN)
        val again = x.onReading(T0 + MIN, 50f, 54.5f, 15 * MIN)
        assertEquals(x, again)
    }

    @Test fun `durations read naturally`() {
        assertEquals("<1 min", GuardRules.formatDuration(30_000))
        assertEquals("47 min", GuardRules.formatDuration(47 * MIN))
        assertEquals("1 h 05 min", GuardRules.formatDuration(65 * MIN))
    }
}
