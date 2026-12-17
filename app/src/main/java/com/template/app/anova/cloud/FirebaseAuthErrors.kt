package com.template.app.anova.cloud

import com.google.gson.JsonParser

/**
 * Classifies error responses from Google's Firebase token endpoints.
 *
 * Pure JVM (no android.* / org.json) so it can be unit-tested.
 *
 * Error body shape:
 * `{"error":{"code":400,"message":"TOKEN_EXPIRED","status":"INVALID_ARGUMENT"}}`
 * The message can also carry a suffix, e.g. `"INVALID_ID_TOKEN : some detail"`.
 */
object FirebaseAuthErrors {

    /**
     * Error codes that mean the stored refresh token can never work again and the user
     * must sign in afresh. Retrying with the same token is pointless.
     */
    private val SESSION_DEAD_CODES = setOf(
        "TOKEN_EXPIRED",           // credential no longer valid (password change, revocation, etc.)
        "INVALID_REFRESH_TOKEN",
        "MISSING_REFRESH_TOKEN",
        "USER_DISABLED",
        "USER_NOT_FOUND",
        "PROJECT_NUMBER_MISMATCH", // token minted for a different Firebase project
    )

    /** Extracts the Firebase error code (e.g. `TOKEN_EXPIRED`) from a response body, or null. */
    fun errorCode(body: String?): String? {
        if (body.isNullOrBlank()) return null
        return try {
            val error = JsonParser.parseString(body).asJsonObject.getAsJsonObject("error") ?: return null
            val message = error.get("message")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
            message.substringBefore(":").trim().ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * True when a refresh-token failure means the session is permanently gone. Server errors
     * (5xx), rate limits (429) and unrecognised 4xx errors are treated as possibly transient,
     * so the token is kept.
     */
    fun isSessionDead(httpCode: Int, errorCode: String?): Boolean =
        httpCode in 400..499 && errorCode != null && errorCode in SESSION_DEAD_CODES

    /** User-facing explanation for a failed refresh. */
    fun describe(httpCode: Int, errorCode: String?): String = when {
        isSessionDead(httpCode, errorCode) ->
            "Your Anova sign-in has expired. Sign in again to reconnect."
        httpCode == 429 || errorCode == "TOO_MANY_ATTEMPTS_TRY_LATER" ->
            "Google sign-in is rate-limiting requests. Try again in a few minutes."
        httpCode >= 500 ->
            "Google sign-in servers are having problems (HTTP $httpCode). Try again shortly."
        else ->
            "Could not refresh your Anova session (HTTP $httpCode${errorCode?.let { ", $it" } ?: ""})."
    }
}
