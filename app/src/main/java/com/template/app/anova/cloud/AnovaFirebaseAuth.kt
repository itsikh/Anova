package com.template.app.anova.cloud

import android.util.Base64
import com.google.gson.Gson
import com.template.app.logging.AppLogger
import com.template.app.security.SecureKeyManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "AnovaFirebaseAuth"
private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

// SecureKeyManager keys
private const val KEY_REFRESH_TOKEN = "firebase_refresh_token"
private const val KEY_ANOVA_JWT      = "anova_jwt"
private const val KEY_AUTH_EMAIL     = "anova_auth_email"

data class CachedToken(
    val idToken: String,
    val refreshToken: String,
    val expiresAt: Long
)

enum class AuthStatus {
    /** No account configured. */
    SIGNED_OUT,
    /** A refresh token is stored; the session is presumed usable. */
    SIGNED_IN,
    /** The server permanently rejected the stored session — the user must sign in again. */
    EXPIRED
}

data class AuthState(val status: AuthStatus, val email: String? = null)

/** Outcome of asking for a Firebase ID token. */
sealed interface TokenResult {
    data class Ok(val idToken: String) : TokenResult
    /** Nothing stored — the user never signed in (or signed out). */
    data class NotSignedIn(val message: String) : TokenResult
    /** The stored session was rejected and has been cleared. Retrying will not help. */
    data class SessionExpired(val message: String) : TokenResult
    /** Network / server problem. The session is kept; retrying later may succeed. */
    data class Unavailable(val message: String) : TokenResult
}

private sealed interface RefreshOutcome {
    data class Ok(val token: CachedToken) : RefreshOutcome
    data class Rejected(val httpCode: Int, val errorCode: String?) : RefreshOutcome
    data class Failed(val message: String) : RefreshOutcome
}

@Singleton
class AnovaFirebaseAuth @Inject constructor(
    private val secureKeyManager: SecureKeyManager
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()
    private val gson = Gson()

    /** Serialises refreshes so concurrent callers (connect, reconnect, service) don't race. */
    private val refreshMutex = Mutex()

    @Volatile private var cached: CachedToken? = null
    @Volatile var lastSignInError: String? = null
        private set

    private val _authState = MutableStateFlow(computeStoredState())
    /** Observable sign-in state, for the UI and for deciding whether retrying is worthwhile. */
    val authState: StateFlow<AuthState> = _authState.asStateFlow()

    private fun computeStoredState(): AuthState {
        val email = secureKeyManager.getKey(KEY_AUTH_EMAIL)
        val hasToken = secureKeyManager.getKey(KEY_REFRESH_TOKEN) != null
        return when {
            hasToken      -> AuthState(AuthStatus.SIGNED_IN, email)
            email != null -> AuthState(AuthStatus.EXPIRED, email)   // had an account, token gone
            else          -> AuthState(AuthStatus.SIGNED_OUT)
        }
    }

    // ── Stored session info ──────────────────────────────────────────────────

    /** Expiry of the stored Anova JWT as epoch-millis, or 0 if not stored. */
    val anovaJwtExpiryMs: Long
        get() {
            val jwt = secureKeyManager.getKey(KEY_ANOVA_JWT) ?: return 0L
            return decodeJwtExpiry(jwt)
        }

    /** Email associated with the stored session, or null. */
    val storedEmail: String?
        get() = secureKeyManager.getKey(KEY_AUTH_EMAIL)

    // ── Tokens ───────────────────────────────────────────────────────────────

    /** Email/password path: refresh if possible, otherwise sign in with the credentials. */
    suspend fun getValidToken(email: String, password: String): String? {
        val result = obtainIdToken()
        if (result is TokenResult.Ok) return result.idToken
        if (result is TokenResult.Unavailable) return null   // network down — signing in won't help

        val signed = signIn(email, password) ?: return null
        onSignedIn(signed, email)
        exchangeForAnovaJwt(signed.idToken)
        return signed.idToken
    }

    /** Returns a valid Firebase ID token, or null. See [obtainIdToken] for the reason on failure. */
    suspend fun getValidTokenOrRefresh(): String? =
        (obtainIdToken() as? TokenResult.Ok)?.idToken

    /**
     * Returns a valid Firebase ID token using the memory cache or the persisted refresh token.
     * When the server rejects the refresh token permanently, the stored session is cleared and
     * [authState] becomes [AuthStatus.EXPIRED].
     */
    suspend fun obtainIdToken(): TokenResult = refreshMutex.withLock {
        cached?.let { c ->
            if (System.currentTimeMillis() < c.expiresAt - AnovaCloudConfig.TOKEN_EXPIRY_MARGIN_MS) {
                return@withLock TokenResult.Ok(c.idToken)
            }
        }

        val refreshToken = cached?.refreshToken ?: secureKeyManager.getKey(KEY_REFRESH_TOKEN)
        if (refreshToken == null) {
            AppLogger.w(TAG, "No stored refresh token — user must sign in")
            return@withLock if (_authState.value.status == AuthStatus.EXPIRED)
                TokenResult.SessionExpired("Your Anova sign-in has expired. Sign in again to reconnect.")
            else
                TokenResult.NotSignedIn("Not signed in. Sign in to your Anova account.")
        }

        when (val outcome = refresh(refreshToken)) {
            is RefreshOutcome.Ok -> {
                cached = outcome.token
                persistRefreshToken(outcome.token.refreshToken)
                if (_authState.value.status != AuthStatus.SIGNED_IN) {
                    _authState.value = AuthState(AuthStatus.SIGNED_IN, storedEmail)
                }
                TokenResult.Ok(outcome.token.idToken)
            }
            is RefreshOutcome.Rejected -> {
                val msg = FirebaseAuthErrors.describe(outcome.httpCode, outcome.errorCode)
                if (FirebaseAuthErrors.isSessionDead(outcome.httpCode, outcome.errorCode)) {
                    AppLogger.e(TAG, "Session rejected by server (${outcome.errorCode}) — clearing stored token")
                    expireSession()
                    TokenResult.SessionExpired(msg)
                } else {
                    TokenResult.Unavailable(msg)
                }
            }
            is RefreshOutcome.Failed -> TokenResult.Unavailable(outcome.message)
        }
    }

    /** Drop the in-memory ID token so the next call is forced to refresh. */
    fun clearToken() {
        cached = null
    }

    /** Remove all stored credentials (sign out). */
    fun clearAll() {
        cached = null
        secureKeyManager.deleteKey(KEY_REFRESH_TOKEN)
        secureKeyManager.deleteKey(KEY_ANOVA_JWT)
        secureKeyManager.deleteKey(KEY_AUTH_EMAIL)
        _authState.value = AuthState(AuthStatus.SIGNED_OUT)
    }

    /** Server rejected the session: wipe the tokens but remember the email for the UI. */
    private fun expireSession() {
        cached = null
        secureKeyManager.deleteKey(KEY_REFRESH_TOKEN)
        secureKeyManager.deleteKey(KEY_ANOVA_JWT)
        _authState.value = AuthState(AuthStatus.EXPIRED, storedEmail)
    }

    private fun onSignedIn(token: CachedToken, email: String?) {
        cached = token
        persistRefreshToken(token.refreshToken)
        if (email != null) secureKeyManager.saveKey(KEY_AUTH_EMAIL, email)
        _authState.value = AuthState(AuthStatus.SIGNED_IN, email ?: storedEmail)
        lastSignInError = null
    }

    /**
     * Store a Firebase refresh token from an external source (e.g. pasted by the user
     * from the Mac HTML auth page). This seeds the persistent session.
     */
    suspend fun seedRefreshToken(refreshToken: String, email: String? = null): Boolean {
        return when (val outcome = refreshMutex.withLock { refresh(refreshToken) }) {
            is RefreshOutcome.Ok -> {
                onSignedIn(outcome.token, email)
                exchangeForAnovaJwt(outcome.token.idToken)
                true
            }
            is RefreshOutcome.Rejected -> {
                lastSignInError = FirebaseAuthErrors.describe(outcome.httpCode, outcome.errorCode)
                false
            }
            is RefreshOutcome.Failed -> {
                lastSignInError = outcome.message
                false
            }
        }
    }

    // ── Google OAuth ──────────────────────────────────────────────────────────

    /**
     * Builds a Google OAuth URL using the OpenID Connect implicit flow
     * (response_type=id_token). Google returns the id_token directly in the
     * redirect URL fragment — no server-side code exchange needed, no client
     * secret required.
     *
     * Returns Pair(authUrl, nonce).
     */
    fun createGoogleAuthUri(): Pair<String, String> {
        val nonce = buildSessionId()
        val authUri = "https://accounts.google.com/o/oauth2/v2/auth" +
            "?client_id=${AnovaCloudConfig.FIREBASE_WEB_CLIENT_ID}" +
            "&response_type=id_token" +
            "&scope=openid%20email%20profile" +
            "&prompt=select_account" +
            "&redirect_uri=${AnovaCloudConfig.FIREBASE_AUTH_HANDLER_URL}" +
            "&nonce=$nonce"
        return Pair(authUri, nonce)
    }

    /**
     * Extracts the id_token from the redirect URL fragment (placed there by
     * the implicit flow) and delegates to [signInWithGoogleIdToken].
     */
    suspend fun signInWithGoogleRedirectUrl(redirectUrl: String, nonce: String): String? =
        withContext(Dispatchers.IO) {
            lastSignInError = null
            val fragment = redirectUrl.substringAfter('#', "")
            val idToken = fragment.split('&')
                .firstOrNull { it.startsWith("id_token=") }
                ?.removePrefix("id_token=")
            if (idToken.isNullOrBlank()) {
                AppLogger.e(TAG, "No id_token in redirect fragment")
                lastSignInError = "Google sign-in failed: no token in response."
                return@withContext null
            }
            AppLogger.i(TAG, "Extracted id_token from redirect fragment — signing in…")
            signInWithGoogleIdToken(idToken)
        }

    suspend fun signInWithGoogleIdToken(googleIdToken: String): String? = withContext(Dispatchers.IO) {
        lastSignInError = null
        try {
            val body = JSONObject()
                .put("requestUri", "http://localhost")
                .put("postBody", "id_token=$googleIdToken&providerId=google.com")
                .put("returnSecureToken", true)
                .put("returnIdpCredential", true)
                .toString()
            val request = Request.Builder()
                .url(AnovaCloudConfig.FIREBASE_SIGN_IN_WITH_IDP_URL)
                .post(body.toRequestBody(JSON_TYPE))
                .build()
            client.newCall(request).execute().use { resp ->
                val respBody = resp.body?.string()
                if (!resp.isSuccessful) {
                    val code = FirebaseAuthErrors.errorCode(respBody)
                    AppLogger.e(TAG, "signInWithIdp failed: HTTP ${resp.code} $code")
                    lastSignInError = "Google sign-in failed (HTTP ${resp.code}${code?.let { ", $it" } ?: ""})."
                    return@withContext null
                }
                val parsed = gson.fromJson(respBody, FirebaseIdpResponse::class.java)
                val expiresAt = System.currentTimeMillis() + (parsed.expiresIn?.toLongOrNull() ?: 3600L) * 1000
                onSignedIn(CachedToken(parsed.idToken, parsed.refreshToken, expiresAt), parsed.email)
                AppLogger.i(TAG, "Google sign-in succeeded")
                exchangeForAnovaJwt(parsed.idToken)
                parsed.idToken
            }
        } catch (e: Exception) {
            lastSignInError = "Google sign-in failed: ${e.message}"
            null
        }
    }

    // ── Internal ──────────────────────────────────────────────────────────────

    /**
     * Exchanges a Firebase ID token for an Anova JWT. The WebSocket does not use the JWT,
     * but the exchange registers the session with Anova and its expiry is shown in Settings.
     * Failure here is non-fatal.
     */
    private suspend fun exchangeForAnovaJwt(firebaseIdToken: String): String? =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(AnovaCloudConfig.ANOVA_AUTH_URL)
                    .post("{}".toRequestBody(JSON_TYPE))
                    .header("firebase-token", firebaseIdToken)
                    .build()
                client.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        AppLogger.w(TAG, "Anova JWT exchange failed: ${resp.code}")
                        return@withContext null
                    }
                    val body = resp.body?.string() ?: return@withContext null
                    val jwt = gson.fromJson(body, AnovaAuthResponse::class.java)?.jwt
                    if (jwt.isNullOrBlank()) {
                        AppLogger.w(TAG, "Anova JWT exchange succeeded but jwt field is empty")
                        return@withContext null
                    }
                    secureKeyManager.saveKey(KEY_ANOVA_JWT, jwt)
                    AppLogger.i(TAG, "Anova JWT stored — expires ${java.util.Date(decodeJwtExpiry(jwt))}")
                    jwt
                }
            } catch (e: Exception) {
                AppLogger.w(TAG, "Anova JWT exchange error: ${e.message}")
                null
            }
        }

    private fun persistRefreshToken(token: String) {
        secureKeyManager.saveKey(KEY_REFRESH_TOKEN, token)
    }

    private fun buildSessionId(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** Decode the `exp` claim from a JWT payload. Returns 0 on failure. */
    fun decodeJwtExpiry(jwt: String): Long {
        return try {
            val payload = jwt.split(".").getOrNull(1) ?: return 0L
            val padded = payload + "=".repeat((4 - payload.length % 4) % 4)
            val json = String(Base64.decode(padded, Base64.URL_SAFE or Base64.NO_WRAP))
            val exp = JSONObject(json).optLong("exp", 0L)
            exp * 1000L // convert seconds to millis
        } catch (e: Exception) {
            AppLogger.w(TAG, "JWT expiry decode failed: ${e.message}")
            0L
        }
    }

    private suspend fun signIn(email: String, password: String): CachedToken? = withContext(Dispatchers.IO) {
        lastSignInError = null
        try {
            // Built with JSONObject so quotes/backslashes in the password can't break the payload.
            val body = JSONObject()
                .put("email", email.trim())
                .put("password", password)
                .put("returnSecureToken", true)
                .toString()
            val request = Request.Builder()
                .url(AnovaCloudConfig.FIREBASE_SIGN_IN_URL)
                .post(body.toRequestBody(JSON_TYPE))
                .build()
            client.newCall(request).execute().use { resp ->
                val respBody = resp.body?.string()
                if (!resp.isSuccessful) {
                    val err = respBody ?: ""
                    lastSignInError = when {
                        "INVALID_PASSWORD" in err || "INVALID_LOGIN_CREDENTIALS" in err -> "Incorrect email or password."
                        "EMAIL_NOT_FOUND" in err || "INVALID_EMAIL" in err -> "Email not found."
                        "TOO_MANY_ATTEMPTS_TRY_LATER" in err -> "Too many attempts. Try later."
                        "USER_DISABLED" in err -> "Account disabled."
                        else -> "Authentication failed (${resp.code})."
                    }
                    return@withContext null
                }
                val parsed = gson.fromJson(respBody, FirebaseSignInResponse::class.java)
                val expiresAt = System.currentTimeMillis() + (parsed.expiresIn.toLongOrNull() ?: 3600L) * 1000
                CachedToken(parsed.idToken, parsed.refreshToken, expiresAt)
            }
        } catch (e: Exception) {
            lastSignInError = "Cannot reach servers: ${e.message}"
            null
        }
    }

    private suspend fun refresh(refreshToken: String): RefreshOutcome = withContext(Dispatchers.IO) {
        try {
            val body = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", refreshToken)
                .build()
            val request = Request.Builder()
                .url(AnovaCloudConfig.FIREBASE_REFRESH_URL)
                .post(body)
                .build()
            client.newCall(request).execute().use { resp ->
                val respBody = resp.body?.string()
                if (!resp.isSuccessful) {
                    val code = FirebaseAuthErrors.errorCode(respBody)
                    // Log the Firebase error code (never the token) so bug reports show the real cause.
                    AppLogger.w(TAG, "Token refresh failed: HTTP ${resp.code} ${code ?: "(no error code)"}")
                    return@withContext RefreshOutcome.Rejected(resp.code, code)
                }
                val parsed = gson.fromJson(respBody, FirebaseRefreshResponse::class.java)
                val expiresAt = System.currentTimeMillis() + (parsed.expiresIn.toLongOrNull() ?: 3600L) * 1000
                RefreshOutcome.Ok(CachedToken(parsed.idToken, parsed.refreshToken, expiresAt))
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Refresh error: ${e.javaClass.simpleName}: ${e.message}")
            RefreshOutcome.Failed("Can't reach Google sign-in servers — check your internet connection.")
        }
    }
}
