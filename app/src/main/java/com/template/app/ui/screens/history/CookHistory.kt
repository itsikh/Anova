package com.template.app.ui.screens.history

import com.template.app.anova.GuardRules

/**
 * One cook, as recorded: from its first running reading to its last, including any stretch
 * where it was stopped and then resumed. Temperatures are in the display unit.
 */
data class CookSummary(
    val points: List<HistoryPoint>,
    val startMs: Long,
    val endMs: Long,
    /** The target it ended on (null = never reported). */
    val target: Float?,
    /** The safe line for that target, in the display unit. */
    val safeLine: Float?,
    /** Times it stopped and was started again within the same cook. */
    val stops: Int,
    /** Time below the safe line after first reaching the target. */
    val belowMs: Long,
    /** Time with no readings (app not connected), after first reaching the target. */
    val unknownMs: Long,
    /** Lowest water temperature after first reaching the target. */
    val lowestAfterTarget: Float?
) {
    val durationMs: Long get() = endMs - startMs

    enum class Verdict { GOOD, STOPPED, BELOW_LINE, GAPS }

    /** The one thing to say about this cook, worst first. */
    val verdict: Verdict get() = when {
        belowMs >= 60_000L -> Verdict.BELOW_LINE
        stops > 0 -> Verdict.STOPPED
        unknownMs >= GAP_WORTH_MENTIONING_MS -> Verdict.GAPS
        else -> Verdict.GOOD
    }

    companion object {
        const val GAP_WORTH_MENTIONING_MS = 10 * 60_000L
    }
}

object CookHistory {
    /** A stop followed by a restart within this is the same cook, "stopped once". */
    const val SAME_COOK_MS = 2 * 3_600_000L

    /** Within this of the target counts as having reached it. */
    private const val REACHED_BAND = 0.5f

    /**
     * Split [points] (oldest first) into cooks, newest first. Running readings separated by
     * stopped ones, or by no readings at all, for less than [sameCookMs] belong to one cook;
     * longer apart they are two. [safeLineFor] maps a target to its safe line (display unit).
     */
    fun split(
        points: List<HistoryPoint>,
        maxGapMs: Long,
        safeLineFor: (Float) -> Float,
        sameCookMs: Long = SAME_COOK_MS
    ): List<CookSummary> {
        // Runs of consecutive running readings: [first, last] indices.
        val runs = mutableListOf<IntRange>()
        var start = -1
        points.forEachIndexed { i, p ->
            val running = p.status == "running"
            if (running && start < 0) start = i
            val endsHere = start >= 0 && (!running || i == points.lastIndex ||
                points[i + 1].timestamp - p.timestamp > sameCookMs)
            if (endsHere) {
                runs += start..(if (running) i else i - 1)
                start = -1
            }
        }
        // Merge runs close enough together into one cook, counting the stops between them.
        val cooks = mutableListOf<Pair<IntRange, Int>>()
        runs.forEach { r ->
            val last = cooks.lastOrNull()
            if (last != null && points[r.first].timestamp - points[last.first.last].timestamp <= sameCookMs) {
                val stoppedBetween = (last.first.last + 1 until r.first).any { points[it].status != "running" }
                cooks[cooks.lastIndex] = (last.first.first..r.last) to (last.second + if (stoppedBetween) 1 else 0)
            } else {
                cooks += r to 0
            }
        }
        return cooks.map { (range, stops) -> summarize(points.subList(range.first, range.last + 1), stops, maxGapMs, safeLineFor) }
            .asReversed()
    }

    private fun summarize(
        pts: List<HistoryPoint>, stops: Int, maxGapMs: Long, safeLineFor: (Float) -> Float
    ): CookSummary {
        val target = pts.lastOrNull { it.status == "running" && it.target != null }?.target
            ?: pts.lastOrNull { it.target != null }?.target
        var reached = false
        var exposure = GuardRules.Exposure()
        pts.forEach { p ->
            val t = p.target ?: target ?: return@forEach
            if (!reached && p.temp >= t - REACHED_BAND) reached = true
            if (reached) exposure = exposure.onReading(p.timestamp, p.temp, safeLineFor(t), maxGapMs)
        }
        return CookSummary(
            points = pts,
            startMs = pts.first().timestamp,
            endMs = pts.last().timestamp,
            target = target,
            safeLine = target?.let(safeLineFor),
            stops = stops,
            belowMs = exposure.belowMs,
            unknownMs = exposure.unknownMs,
            lowestAfterTarget = exposure.lowestC
        )
    }
}
