package com.template.app.anova

import com.template.app.anova.ThresholdEvaluator.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThresholdEvaluatorTest {
    private val debounce = 45_000L
    private val repeat = 120_000L
    private fun evaluator() = ThresholdEvaluator(repeatMs = repeat, debounceMs = debounce)
    private val minOnly = ThresholdSettings(minTempEnabled = true, minTemp = 54f, maxTempEnabled = false)
    private val maxOnly = ThresholdSettings(minTempEnabled = false, maxTempEnabled = true, maxTemp = 70f)

    @Test fun `min alarm does not fire during heat-up`() {
        val e = evaluator()
        // Water is cold but has never reached the 60 °C target.
        assertTrue(e.evaluate(20f, 60f, true, minOnly, 0).isEmpty())
        assertTrue(e.evaluate(20f, 60f, true, minOnly, 10 * 60_000L).isEmpty())
    }

    @Test fun `min alarm fires after a sustained drop once target was reached`() {
        val e = evaluator()
        e.evaluate(60f, 60f, true, minOnly, 0)
        assertTrue(e.evaluate(50f, 60f, true, minOnly, 1_000).isEmpty())          // debounce starts
        assertTrue(e.evaluate(50f, 60f, true, minOnly, 1_000 + debounce - 1).isEmpty())
        val fired = e.evaluate(50f, 60f, true, minOnly, 1_000 + debounce)
        assertEquals(listOf(Event.Fire(AlertType.MIN, 50f, 54f)), fired)
    }

    @Test fun `brief dip is filtered by debounce`() {
        val e = evaluator()
        e.evaluate(60f, 60f, true, minOnly, 0)
        e.evaluate(50f, 60f, true, minOnly, 1_000)
        assertTrue(e.evaluate(59f, 60f, true, minOnly, 20_000).isEmpty())          // recovered, no Clear (never fired)
        assertTrue(e.evaluate(50f, 60f, true, minOnly, 30_000).isEmpty())          // debounce restarts
    }

    // Timestamps start at T0 (real clock values are never 0, which the evaluator uses as "unset").
    private val T0 = 1_000L

    @Test fun `alarm repeats then clears on recovery`() {
        val e = evaluator()
        e.evaluate(75f, 60f, true, maxOnly, T0)
        assertEquals(1, e.evaluate(75f, 60f, true, maxOnly, T0 + debounce).size)
        assertTrue(e.evaluate(75f, 60f, true, maxOnly, T0 + debounce + repeat - 1).isEmpty())
        assertEquals(1, e.evaluate(75f, 60f, true, maxOnly, T0 + debounce + repeat).size)
        assertEquals(listOf(Event.Clear(AlertType.MAX)), e.evaluate(65f, 60f, true, maxOnly, T0 + debounce + repeat + 1))
    }

    @Test fun `snooze silences until it expires`() {
        val e = evaluator()
        e.evaluate(75f, 60f, true, maxOnly, T0)
        assertEquals(1, e.evaluate(75f, 60f, true, maxOnly, T0 + debounce).size)
        e.snooze(listOf(AlertType.MAX), until = 300_000L)
        assertTrue(e.evaluate(75f, 60f, true, maxOnly, 100_000).isEmpty())
        assertTrue(e.evaluate(75f, 60f, true, maxOnly, 299_999).isEmpty())
        assertEquals(1, e.evaluate(75f, 60f, true, maxOnly, 300_000).size)
    }

    @Test fun `target change re-arms min alarm only after reaching new target`() {
        val e = evaluator()
        e.evaluate(60f, 60f, true, minOnly, 0)
        e.onTargetChanged()
        // Raised target to 80: water at 50 is below min (54) but we are heating up again.
        assertTrue(e.evaluate(50f, 80f, true, minOnly, 1_000).isEmpty())
        assertTrue(e.evaluate(50f, 80f, true, minOnly, 1_000 + debounce).isEmpty())
    }

    @Test fun `a new cook at the same setpoint does not alarm during heat-up`() {
        val e = evaluator()
        e.evaluate(60f, 60f, true, minOnly, T0)                  // cook 1 reached target
        e.evaluate(58f, 60f, false, minOnly, T0 + 1_000)          // cook ended
        // Cook 2, same setpoint, cold water.
        assertTrue(e.evaluate(20f, 60f, true, minOnly, T0 + 2_000).isEmpty())
        assertTrue(e.evaluate(20f, 60f, true, minOnly, T0 + 2_000 + debounce).isEmpty())
    }

    @Test fun `min alarm does not fire after the cook stopped`() {
        val e = evaluator()
        e.evaluate(60f, 60f, true, minOnly, T0)
        // Water cools after the cook ends: not an alarm.
        assertTrue(e.evaluate(40f, 60f, false, minOnly, T0 + 1_000).isEmpty())
        assertTrue(e.evaluate(40f, 60f, false, minOnly, T0 + 1_000 + debounce).isEmpty())
    }

    @Test fun `acknowledge silences until the breach clears`() {
        val e = evaluator()
        e.evaluate(75f, 60f, true, maxOnly, T0)
        assertEquals(1, e.evaluate(75f, 60f, true, maxOnly, T0 + debounce).size)
        e.acknowledge()
        assertTrue(e.evaluate(75f, 60f, true, maxOnly, T0 + 10 * repeat).isEmpty())
        // Recovers, then a new breach fires again.
        e.evaluate(65f, 60f, true, maxOnly, T0 + 11 * repeat)
        e.evaluate(75f, 60f, true, maxOnly, T0 + 12 * repeat)
        assertEquals(1, e.evaluate(75f, 60f, true, maxOnly, T0 + 12 * repeat + debounce).size)
    }

    @Test fun `breach must be seen again for the full debounce after a connection gap`() {
        val e = evaluator()
        e.evaluate(75f, 60f, true, maxOnly, T0)                        // breach starts
        e.onConnectionLost(T0 + 10_000)
        // Back 40 s later: without the gap rule this would fire at once (T0 + 50 s > debounce).
        assertTrue(e.evaluate(75f, 60f, true, maxOnly, T0 + 50_000).isEmpty())
        assertTrue(e.evaluate(75f, 60f, true, maxOnly, T0 + 50_000 + debounce - 1).isEmpty())
        assertEquals(1, e.evaluate(75f, 60f, true, maxOnly, T0 + 50_000 + debounce).size)
    }

    @Test fun `min alarm stays armed across a long gap in the same cook`() {
        val e = evaluator()
        e.evaluate(60f, 60f, true, minOnly, T0)                         // target reached
        e.onConnectionLost(T0 + 1_000)
        val back = T0 + 60 * 60_000L                                    // an hour offline
        // The water cooled during the gap: that is exactly what the min alarm is for.
        assertTrue(e.evaluate(50f, 60f, true, minOnly, back).isEmpty())  // debounce restarts
        assertEquals(1, e.evaluate(50f, 60f, true, minOnly, back + debounce).size)
        assertTrue(e.minArmed)
    }

    @Test fun `target change clears an active min alarm`() {
        val e = evaluator()
        e.evaluate(60f, 60f, true, minOnly, T0)
        e.evaluate(50f, 60f, true, minOnly, T0 + 1_000)
        assertEquals(1, e.evaluate(50f, 60f, true, minOnly, T0 + 1_000 + debounce).size)
        e.onTargetChanged()
        assertEquals(listOf(Event.Clear(AlertType.MIN)), e.evaluate(50f, 70f, true, minOnly, T0 + 2_000 + debounce))
    }

    @Test fun `after a short gap the min alarm stays armed`() {
        val e = evaluator()
        e.evaluate(60f, 60f, true, minOnly, T0)
        e.onConnectionLost(T0 + 1_000)
        val back = T0 + 61_000
        assertTrue(e.evaluate(50f, 60f, true, minOnly, back).isEmpty())   // debounce restarts
        assertEquals(1, e.evaluate(50f, 60f, true, minOnly, back + debounce).size)
    }
}
