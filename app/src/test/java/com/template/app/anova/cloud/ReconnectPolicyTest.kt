package com.template.app.anova.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectPolicyTest {

    @Test fun `quick retries precede the configured schedule`() {
        assertEquals(
            listOf(5_000L, 15_000L, 60_000L, 180_000L, 360_000L),
            ReconnectPolicy.scheduleMs(listOf(1, 3, 6))
        )
    }

    @Test fun `empty or invalid configuration still retries`() {
        assertEquals(ReconnectPolicy.QUICK_RETRIES_MS, ReconnectPolicy.scheduleMs(emptyList()))
        assertEquals(ReconnectPolicy.QUICK_RETRIES_MS, ReconnectPolicy.scheduleMs(listOf(0, -2)))
    }

    @Test fun `total schedule is capped at one hour`() {
        val total = ReconnectPolicy.scheduleMs(listOf(30, 30, 30)).sum()
        assertTrue(total <= 60 * 60_000L)
    }

    @Test fun `auth-like close codes are recognised`() {
        assertTrue(ReconnectPolicy.looksLikeAuthRejection(401))
        assertTrue(ReconnectPolicy.looksLikeAuthRejection(403))
        assertTrue(ReconnectPolicy.looksLikeAuthRejection(1008))
        // Anova closes with an empty close frame (reported as 1005) when it rejects the token.
        assertTrue(ReconnectPolicy.looksLikeAuthRejection(1005))
        assertTrue(ReconnectPolicy.looksLikeAuthRejection(4001))
        assertFalse(ReconnectPolicy.looksLikeAuthRejection(1000))
        assertFalse(ReconnectPolicy.looksLikeAuthRejection(1006))
        assertFalse(ReconnectPolicy.looksLikeAuthRejection(500))
    }
}
