package com.template.app.anova.cloud

import com.template.app.security.SecureKeyManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** How the Anova cloud connection is authenticated. */
enum class CloudAuthMode {
    /** Official developer API: a Personal Access Token from the Anova Oven app. Preferred. */
    TOKEN,
    /** Unofficial: the Anova app's Firebase login. Fallback. */
    ACCOUNT
}

enum class AccessTokenStatus { NOT_SET, SAVED, WORKING, REJECTED }

/**
 * The user's Anova Personal Access Token (official API, `anova-…`), kept in encrypted prefs.
 * Never logged.
 *
 * The official API only lets a token send CMD_APC_START / CMD_APC_STOP /
 * CMD_APC_SET_TEMPERATURE_UNIT (verified 2026-12-17: SET_TARGET_TEMP and SET_TIMER answer
 * `{"status":"error","error":"unauthorized"}`), so temperature and timer changes are done by
 * re-sending CMD_APC_START — see AnovaCloudTransport.
 */
@Singleton
class AnovaAccessToken @Inject constructor(
    private val secureKeyManager: SecureKeyManager
) {
    private val _status = MutableStateFlow(
        if (load() != null) AccessTokenStatus.SAVED else AccessTokenStatus.NOT_SET
    )
    val status: StateFlow<AccessTokenStatus> = _status.asStateFlow()

    /** The token, or null if none is saved or the server rejected it this session. */
    fun usable(): String? = load()?.takeIf { _status.value != AccessTokenStatus.REJECTED }

    fun isConfigured(): Boolean = load() != null

    /** Saves [raw] (trimmed). Returns an error message if it doesn't look like a token. */
    fun save(raw: String): String? {
        val token = raw.trim()
        if (!looksValid(token)) {
            return "That doesn't look like an access token — it should start with \"anova-\"."
        }
        if (looksTruncated(token)) {
            return "This token looks incomplete — copy the whole token from the Anova Oven app and paste it again."
        }
        secureKeyManager.saveKey(KEY, token)
        _status.value = AccessTokenStatus.SAVED
        return null
    }

    fun clear() {
        secureKeyManager.deleteKey(KEY)
        _status.value = AccessTokenStatus.NOT_SET
    }

    fun markWorking() { if (load() != null) _status.value = AccessTokenStatus.WORKING }
    fun markRejected() { if (load() != null) _status.value = AccessTokenStatus.REJECTED }

    /** Give a previously rejected token another chance (user explicitly reconnected). */
    fun retryRejected() {
        if (_status.value == AccessTokenStatus.REJECTED) _status.value = AccessTokenStatus.SAVED
    }

    private fun load(): String? = try {
        secureKeyManager.getKey(KEY)?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        null
    }

    companion object {
        private const val KEY = "anova_personal_access_token"

        /** First 8 hex chars of SHA-256 — identifies a token in logs without revealing it. */
        fun fingerprint(token: String): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
                .take(4).joinToString("") { "%02x".format(it) }

        /**
         * Tokens seen so far are "anova-" + a JWT (header.payload.signature). If it has dots but
         * not three non-empty parts, the paste was cut off.
         */
        fun looksTruncated(token: String): Boolean {
            val body = token.removePrefix("anova-")
            if ('.' !in body) return false
            val parts = body.split('.')
            return parts.size != 3 || parts.any { it.isEmpty() }
        }

        fun looksValid(token: String): Boolean =
            token.startsWith("anova-") && token.length > 20 && token.none { it.isWhitespace() }
    }
}
