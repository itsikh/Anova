package com.template.app.ui.screens.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CookHistoryTest {
    private val min = 60_000L
    private val gap = 10 * min
    private val line = { _: Float -> 54.5f }
    private var nextId = 1L
    private fun p(minute: Long, temp: Float, status: String = "running", target: Float? = 72f) =
        HistoryPoint(nextId++, minute * min, temp, target, status)

    /** Readings every minute from [from] to [to] (inclusive) at [temp]. */
    private fun run(from: Long, to: Long, temp: Float, status: String = "running") =
        (from..to).map { p(it, temp, status) }

    @Test fun `two cooks far apart are two cooks, newest first`() {
        val pts = run(0, 30, 72f) + run(31, 35, 40f, "stopped") + run(600, 620, 63f)
        val cooks = CookHistory.split(pts, gap, line)
        assertEquals(2, cooks.size)
        assertEquals(600 * min, cooks[0].startMs)
        assertEquals(0L, cooks[1].startMs)
        assertEquals(30 * min, cooks[1].durationMs)
    }

    @Test fun `a short stop and restart is one cook, stopped once`() {
        val pts = run(0, 60, 72f) + run(61, 80, 70f, "stopped") + run(81, 200, 72f)
        val cooks = CookHistory.split(pts, gap, line)
        assertEquals(1, cooks.size)
        assertEquals(1, cooks[0].stops)
        assertEquals(CookSummary.Verdict.STOPPED, cooks[0].verdict)
        assertEquals(200 * min, cooks[0].durationMs)
    }

    @Test fun `heat-up below the line is not counted, a dip after reaching target is`() {
        val pts = run(0, 20, 30f) + run(21, 60, 72f) + run(61, 75, 50f) + run(76, 120, 72f)
        val c = CookHistory.split(pts, gap, line).single()
        assertTrue("below ${c.belowMs}", c.belowMs in 14 * min..16 * min)
        assertEquals(CookSummary.Verdict.BELOW_LINE, c.verdict)
        assertEquals(50f, c.lowestAfterTarget)
    }

    @Test fun `a long recording gap inside a cook shows as gaps, not a split`() {
        val pts = run(0, 60, 72f) + run(120, 180, 72f)    // 60 min without readings
        val c = CookHistory.split(pts, gap, line).single()
        assertEquals(0, c.stops)
        assertEquals(60 * min, c.unknownMs)
        assertEquals(CookSummary.Verdict.GAPS, c.verdict)
    }

    @Test fun `a steady cook is all good`() {
        val c = CookHistory.split(run(0, 300, 72f), gap, line).single()
        assertEquals(CookSummary.Verdict.GOOD, c.verdict)
        assertEquals(72f, c.target)
        assertEquals(54.5f, c.safeLine)
    }

    @Test fun `nothing running means no cooks`() {
        assertTrue(CookHistory.split(run(0, 30, 20f, "stopped"), gap, line).isEmpty())
        assertTrue(CookHistory.split(emptyList(), gap, line).isEmpty())
    }

    @Test fun `trailing stopped readings are not part of the cook`() {
        val pts = run(0, 30, 72f) + run(31, 60, 60f, "stopped")
        assertEquals(30 * min, CookHistory.split(pts, gap, line).single().endMs)
    }
}
