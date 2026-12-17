package com.template.app.schedule

import com.template.app.schedule.ScheduleRules.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

class ScheduleRulesTest {
    private val now = 1_000_000_000L

    @Test fun `future entry is not due`() =
        assertEquals(Decision.NOT_DUE, ScheduleRules.decide(now + 1, now))

    @Test fun `entry at or slightly past its time runs`() {
        assertEquals(Decision.RUN, ScheduleRules.decide(now, now))
        assertEquals(Decision.RUN, ScheduleRules.decide(now - ScheduleRules.MISSED_GRACE_MS, now))
    }

    @Test fun `entry beyond the grace period is missed`() =
        assertEquals(Decision.MISSED, ScheduleRules.decide(now - ScheduleRules.MISSED_GRACE_MS - 1, now))
}
