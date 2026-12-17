package com.template.app.anova

import com.google.gson.annotations.SerializedName

/**
 * Pure rules behind the cook guard (unit-tested). Times are epoch millis, temperatures °C.
 */
object GuardRules {

    /** An unexpected stop must last this long before it's treated as real (restart blips). */
    const val STOP_CONFIRM_MS = 30_000L
    /** The cooker may report itself offline this long before it counts. */
    const val COOKER_OFFLINE_MS = 90_000L
    /** Water must stay below the safe line this long before the alarm rings. */
    const val LOW_TEMP_CONFIRM_MS = 2 * 60_000L
    /** Critical alarms ring again this often until acknowledged. */
    const val REPEAT_MS = 2 * 60_000L
    /** Automatic restarts allowed per guarded cook (a cooker that keeps stopping isn't fought forever). */
    const val MAX_RESUME_ATTEMPTS = 3
    /**
     * Without evidence of a power cut, a stop is only restarted automatically after the alarm
     * has rung this long unanswered — a deliberate stop on the cooker can be acknowledged first.
     */
    const val RESUME_GRACE_MS = 5 * 60_000L
    /** No fresh reading for this long while disconnected = lost connection. */
    const val CONNECTION_LOST_MS = 10 * 60_000L
    /** No fresh reading for this long while connected = stale data. */
    const val NO_READINGS_MS = 15 * 60_000L
    /** Gap between automatic restart attempts. */
    const val RESUME_RETRY_MS = 60_000L
    /** A timer within this much of its end counts as finished, not stopped. */
    const val TIMER_END_SLACK_MS = 2 * 60_000L
    /**
     * A cook seen still running this long after its timer ended is holding temperature past
     * the end, so a later stop isn't "the timer finishing" (it may be a power cut).
     */
    const val FINISHED_WINDOW_MS = 10 * 60_000L

    /**
     * The line the water must stay above. Normally the food-safety temperature; for a cook set
     * below it (e.g. fish at 50 °C) that would ring all the time, so use 5 °C under the target.
     */
    fun safeLineC(safeTempC: Float, targetC: Float): Float =
        if (targetC >= safeTempC + 1f) safeTempC else targetC - 5f

    enum class StopKind { BY_USER, FINISHED, UNEXPECTED }

    /**
     * Why a guarded cook went idle at [stopSeenAtMs] (when the idle state was first seen — not
     * when it is evaluated, which can be minutes later in deep sleep). A stop from this app
     * shortly before wins (the user knows); a stop at (or after) the timer's end is "finished"
     * — unless the cook was still seen running well after the end ([lastRunningAtMs], 0 =
     * unknown); anything else is unexpected. The stop itself may be seen late (after an
     * outage), so it's the last *running* sighting that is bounded, not the stop.
     */
    fun classifyStop(
        stopSeenAtMs: Long, userStopAtMs: Long, userWindowMs: Long, timerEndsAtMs: Long?, lastRunningAtMs: Long = 0L
    ): StopKind = when {
        userStopAtMs > 0 && stopSeenAtMs - userStopAtMs in -userWindowMs..userWindowMs -> StopKind.BY_USER
        timerEndsAtMs != null && stopSeenAtMs >= timerEndsAtMs - TIMER_END_SLACK_MS &&
            lastRunningAtMs <= timerEndsAtMs + FINISHED_WINDOW_MS -> StopKind.FINISHED
        else -> StopKind.UNEXPECTED
    }

    /**
     * May a stopped cook be restarted automatically now? Only within the per-cook attempt
     * budget, and either the cooker lost power/connection just before (a power cut is the
     * classic case) or the alarm has gone unanswered for [RESUME_GRACE_MS].
     */
    fun mayAutoResume(now: Long, stoppedAtMs: Long, attempts: Int, powerCutSeen: Boolean, acknowledged: Boolean): Boolean =
        !acknowledged && attempts < MAX_RESUME_ATTEMPTS &&
            (powerCutSeen || now - stoppedAtMs >= RESUME_GRACE_MS)

    /**
     * Timer to restart with: what was left when it stopped (so the cook still ends when it
     * would have), null for a cook without a timer. Returns -1 if the timer has run out by now
     * (nothing to resume).
     */
    fun resumeTimerSeconds(now: Long, timerEndsAtMs: Long?): Int? {
        if (timerEndsAtMs == null) return null
        val left = ((timerEndsAtMs - now) / 1000).toInt()
        return if (left <= TIMER_END_SLACK_MS / 1000) -1 else left
    }

    /**
     * Time spent below the safe line, from a series of readings. A gap between readings longer
     * than [maxGapMs] is "unknown" (no data) rather than guessed either way.
     */
    data class Exposure(
        @SerializedName("belowMs") val belowMs: Long = 0L,
        @SerializedName("unknownMs") val unknownMs: Long = 0L,
        @SerializedName("lastAtMs") val lastAtMs: Long = 0L,
        @SerializedName("lastBelow") val lastBelow: Boolean = false,
        /** When the current stretch below the line began (null = above the line now). */
        @SerializedName("belowSinceMs") val belowSinceMs: Long? = null,
        @SerializedName("lowestC") val lowestC: Float? = null
    ) {
        fun onReading(atMs: Long, tempC: Float, lineC: Float, maxGapMs: Long): Exposure {
            if (atMs <= lastAtMs) return this                       // same reading again
            val below = tempC < lineC
            val lowest = if (lowestC == null || tempC < lowestC) tempC else lowestC
            if (lastAtMs == 0L) {
                return copy(lastAtMs = atMs, lastBelow = below, belowSinceMs = if (below) atMs else null, lowestC = lowest)
            }
            val dt = atMs - lastAtMs
            var b = belowMs
            var u = unknownMs
            when {
                dt > maxGapMs           -> u += dt
                lastBelow && below      -> b += dt
                lastBelow != below      -> b += dt / 2              // crossed somewhere in between
            }
            val since = when {
                !below -> null
                belowSinceMs != null && lastBelow -> belowSinceMs
                else -> atMs
            }
            return Exposure(b, u, atMs, below, since, lowest)
        }

        /** Below the line continuously for at least [ms] as of [now]. */
        fun belowFor(now: Long, ms: Long): Boolean = belowSinceMs != null && now - belowSinceMs >= ms
    }

    /** "1 h 05 min", "12 min", "<1 min". */
    fun formatDuration(ms: Long): String {
        val totalMin = ms / 60_000L
        return when {
            totalMin < 1 -> "<1 min"
            totalMin < 60 -> "$totalMin min"
            else -> "%d h %02d min".format(totalMin / 60, totalMin % 60)
        }
    }
}
