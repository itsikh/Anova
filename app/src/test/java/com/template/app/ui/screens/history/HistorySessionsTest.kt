package com.template.app.ui.screens.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HistorySessionsTest {
    private val min = 60_000L
    private fun p(id: Long, minute: Long, status: String) =
        HistoryPoint(id, minute * min, 60f, 60f, status)

    @Test fun `returns the last contiguous running run`() {
        val pts = listOf(
            p(1, 0, "running"), p(2, 1, "running"),          // earlier cook
            p(3, 2, "stopped"),
            p(4, 3, "running"), p(5, 4, "running"),          // last cook
            p(6, 5, "stopped")
        )
        assertEquals(listOf(4L, 5L), HistorySessions.lastCook(pts, 10 * min).map { it.id })
    }

    @Test fun `a recording gap splits sessions`() {
        val pts = listOf(p(1, 0, "running"), p(2, 100, "running"), p(3, 101, "running"))
        assertEquals(listOf(2L, 3L), HistorySessions.lastCook(pts, 10 * min).map { it.id })
    }

    @Test fun `no running samples means no session`() {
        assertTrue(HistorySessions.lastCook(listOf(p(1, 0, "stopped")), 10 * min).isEmpty())
        assertTrue(HistorySessions.lastCook(emptyList(), 10 * min).isEmpty())
    }

    @Test fun `gap threshold scales with sample interval`() {
        assertEquals(10 * min, maxGapMs(1 * min))
        assertEquals(150 * min, maxGapMs(60 * min))
    }
}
