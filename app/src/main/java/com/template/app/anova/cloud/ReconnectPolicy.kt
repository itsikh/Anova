package com.template.app.anova.cloud

/** Pure helpers for the cloud reconnect schedule (unit-tested). */
object ReconnectPolicy {

    /**
     * Quick retries tried before the user-configured schedule. Most drops are brief
     * (Wi-Fi roaming, server deploy, lift/elevator), so retrying after a few seconds
     * recovers far faster than waiting a full minute.
     */
    val QUICK_RETRIES_MS = listOf(5_000L, 15_000L)

    /** Hard cap so a bad setting can't make the app give up immediately or wait forever. */
    private const val MAX_TOTAL_MS = 60 * 60_000L

    /**
     * Full backoff schedule: quick retries followed by [configuredMinutes] (each converted to
     * ms, non-positive entries dropped). An empty configuration still gets the quick retries.
     */
    fun scheduleMs(configuredMinutes: List<Int>): List<Long> {
        val configured = configuredMinutes.filter { it > 0 }.map { it * 60_000L }
        val out = mutableListOf<Long>()
        var total = 0L
        for (d in QUICK_RETRIES_MS + configured) {
            if (total + d > MAX_TOTAL_MS) break
            out += d
            total += d
        }
        return out
    }

    /**
     * WebSocket close codes (and HTTP upgrade statuses) that suggest the server rejected our
     * credentials rather than a network problem. Retrying once with a freshly refreshed
     * ID token is worthwhile for these.
     */
    fun looksLikeAuthRejection(code: Int): Boolean =
        code == 401 || code == 403 || code == 1005 || code == 1008 || code in 4000..4999
}
