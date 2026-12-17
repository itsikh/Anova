package com.template.app.anova

enum class AlertType { MIN, MAX }

/** An alarm that is currently active (condition still met, not yet acknowledged). */
data class ActiveAlert(val message: String, val type: AlertType)

/**
 * Pure decision logic for min/max temperature alarms (no Android, no clock) so it can be
 * unit-tested. All temperatures are Celsius. Not thread-safe — callers serialise access.
 *
 * Rules:
 * - Min alarm only applies while a cook is running, and only once the water has reached the
 *   target during *this* cook (so heat-up doesn't trigger it). It re-arms on every new cook
 *   and whenever the target changes. (This object lives for the whole process, so without
 *   the per-cook reset a second cook at the same setpoint would alarm during heat-up, and
 *   water cooling after a cook would alarm forever.)
 * - A breach must persist for [debounceMs] before firing (filters sensor noise / stirring).
 * - While breached it re-fires every [repeatMs] unless snoozed.
 * - Acknowledging silences an alarm until its breach clears; recovering from a breach clears
 *   the alarm, its acknowledgement, snooze and repeat timer.
 */
class ThresholdEvaluator(
    private val repeatMs: Long = 2 * 60_000L,
    private val debounceMs: Long = 45_000L
) {
    sealed interface Event {
        data class Fire(val type: AlertType, val tempC: Float, val limitC: Float) : Event
        data class Clear(val type: AlertType) : Event
    }

    private var hasReachedTarget = false
    private var wasRunning = false
    private val acked = BooleanArray(2)
    private var lastFire = LongArray(2)
    private var breachSince = LongArray(2)
    private var snoozeUntil = LongArray(2)
    /** When the connection was lost (0 = connected). Readings stopped then, so did the evidence. */
    private var lostAtMs = 0L
    private var pendingClearMin = false

    /** The connection dropped: a breach must be seen afresh after reconnecting. */
    fun onConnectionLost(now: Long) {
        if (lostAtMs == 0L) lostAtMs = now
    }

    /** True while the min alarm can fire: cooking, and the water has reached the target. */
    val minArmed: Boolean get() = wasRunning && hasReachedTarget

    /** Target changed: the min alarm must wait for the water to reach the new target. */
    fun onTargetChanged() {
        // An active min alarm is about the old target: clear it (emitted by the next evaluate).
        if (lastFire[AlertType.MIN.ordinal] != 0L) pendingClearMin = true
        acked[AlertType.MIN.ordinal] = false
        hasReachedTarget = false
        lastFire[AlertType.MIN.ordinal] = 0L
        breachSince[AlertType.MIN.ordinal] = 0L
    }

    fun evaluate(
        currentC: Float?, targetC: Float?, running: Boolean,
        t: ThresholdSettings, now: Long
    ): List<Event> {
        val temp = currentC ?: return emptyList()
        if (lostAtMs != 0L) {
            // Back after a gap: the debounce must start over (nobody saw the breach persist).
            // The min alarm stays armed — a cook that cooled down during the gap is exactly
            // what it's for. A new cook is detected by a target change or an idle reading.
            breachSince.fill(0L)
            lostAtMs = 0L
        }
        if (running && !wasRunning) onTargetChanged()   // new cook: wait for heat-up again
        wasRunning = running
        if (running && targetC != null && temp >= targetC - 0.5f) hasReachedTarget = true

        val clear = if (pendingClearMin) { pendingClearMin = false; Event.Clear(AlertType.MIN) } else null

        val minLimit = t.minTemp
        val minCrossed = t.minTempEnabled && minLimit > 0f && running && hasReachedTarget && temp <= minLimit
        val maxCrossed = t.maxTempEnabled && temp >= t.maxTemp
        return listOfNotNull(
            clear,
            step(AlertType.MIN, minCrossed, temp, minLimit, now),
            step(AlertType.MAX, maxCrossed, temp, t.maxTemp, now)
        )
    }

    private fun step(type: AlertType, crossed: Boolean, temp: Float, limit: Float, now: Long): Event? {
        val i = type.ordinal
        if (!crossed) {
            val wasActive = lastFire[i] != 0L
            breachSince[i] = 0L; snoozeUntil[i] = 0L; lastFire[i] = 0L; acked[i] = false
            return if (wasActive) Event.Clear(type) else null
        }
        if (acked[i]) return null
        if (breachSince[i] == 0L) breachSince[i] = now
        val sustained = now - breachSince[i] >= debounceMs
        val snoozed = now < snoozeUntil[i]
        val due = lastFire[i] == 0L || now - lastFire[i] >= repeatMs
        if (sustained && !snoozed && due) {
            lastFire[i] = now
            return Event.Fire(type, temp, limit)
        }
        return null
    }

    /** User acknowledged: silent until the breach clears; a later, new breach fires again. */
    fun acknowledge() {
        AlertType.entries.forEach { if (breachSince[it.ordinal] != 0L) acked[it.ordinal] = true }
        snoozeUntil.fill(0L)
    }

    /** Silence [types] until [until]. */
    fun snooze(types: Collection<AlertType>, until: Long) {
        types.forEach { snoozeUntil[it.ordinal] = until }
        lastFire.fill(0L); breachSince.fill(0L)
    }

    /** Thresholds edited: restart debounce/repeat so the new limits apply cleanly. */
    fun reset() {
        lastFire.fill(0L); breachSince.fill(0L); acked.fill(false)
    }
}
