package com.template.app.anova.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FirebaseAuthErrorsTest {

    @Test fun `parses plain error code`() {
        val body = """{"error":{"code":400,"message":"TOKEN_EXPIRED","status":"INVALID_ARGUMENT"}}"""
        assertEquals("TOKEN_EXPIRED", FirebaseAuthErrors.errorCode(body))
    }

    @Test fun `parses error code with detail suffix`() {
        val body = """{"error":{"code":400,"message":"INVALID_ID_TOKEN : The user's credential is no longer valid."}}"""
        assertEquals("INVALID_ID_TOKEN", FirebaseAuthErrors.errorCode(body))
    }

    @Test fun `returns null for missing or garbage bodies`() {
        assertNull(FirebaseAuthErrors.errorCode(null))
        assertNull(FirebaseAuthErrors.errorCode(""))
        assertNull(FirebaseAuthErrors.errorCode("<html>Bad gateway</html>"))
        assertNull(FirebaseAuthErrors.errorCode("""{"foo":1}"""))
    }

    @Test fun `revoked or expired tokens are permanent`() {
        assertTrue(FirebaseAuthErrors.isSessionDead(400, "TOKEN_EXPIRED"))
        assertTrue(FirebaseAuthErrors.isSessionDead(400, "INVALID_REFRESH_TOKEN"))
        assertTrue(FirebaseAuthErrors.isSessionDead(400, "USER_DISABLED"))
        assertTrue(FirebaseAuthErrors.isSessionDead(400, "USER_NOT_FOUND"))
    }

    @Test fun `server errors and unknown codes keep the session`() {
        assertFalse(FirebaseAuthErrors.isSessionDead(500, "TOKEN_EXPIRED"))
        assertFalse(FirebaseAuthErrors.isSessionDead(503, null))
        assertFalse(FirebaseAuthErrors.isSessionDead(429, "TOO_MANY_ATTEMPTS_TRY_LATER"))
        assertFalse(FirebaseAuthErrors.isSessionDead(400, null))
        assertFalse(FirebaseAuthErrors.isSessionDead(400, "API_KEY_INVALID"))
    }

    @Test fun `expired session message asks the user to sign in again`() {
        assertTrue(FirebaseAuthErrors.describe(400, "TOKEN_EXPIRED").contains("Sign in again"))
    }
}
