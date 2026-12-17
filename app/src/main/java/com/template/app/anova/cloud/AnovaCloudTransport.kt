package com.template.app.anova.cloud

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import com.google.gson.Gson
import com.template.app.anova.AnovaRawState
import com.template.app.anova.AnovaSettings
import com.template.app.anova.AnovaStatus
import com.template.app.anova.AnovaTransport
import com.template.app.anova.ConnectionState
import com.template.app.anova.TempUnit
import com.template.app.anova.Temperatures
import com.template.app.anova.AnovaStatus.RUNNING
import com.template.app.anova.AnovaStatus.STOPPED
import com.template.app.logging.AppLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "AnovaCloud"
private const val DEVICE_LIST_TIMEOUT_MS = 30_000L
private const val RECONNECT_ATTEMPT_WAIT_MS = 20_000L
private const val MIN_NETWORK_WAKE_DELAY_MS = 2_000L
/** How long a running cook's state is held steady while a re-sent START is applied. */
private const val RESTART_GUARD_MS = 25_000L
private const val RESTART_CONFIRM_MS = 10_000L
/**
 * No message at all for this long while "connected" means the socket is dead (half-open after
 * a NAT timeout, say). The server itself closes idle sockets after 30 min, so a live socket is
 * always either talking or closed well before this.
 */
private const val SILENT_SOCKET_MS = 35 * 60_000L
/** A rejected access token is tried again after this long (it may have been a server hiccup). */
private const val TOKEN_RETRY_AFTER_MS = 60 * 60_000L
private const val TOKEN_REJECTED_MSG =
    "Your Anova access token was rejected. Create a new one in the Anova Oven app " +
    "(More → Developer → Personal Access Tokens) and paste it in Connection settings."

@Singleton
class AnovaCloudTransport @Inject constructor(
    private val auth: AnovaFirebaseAuth,
    private val accessToken: AnovaAccessToken,
    private val settings: AnovaSettings,
    @ApplicationContext private val context: Context
) : AnovaTransport {

    // No pingInterval — the Anova server does not respond to WebSocket pings,
    // causing OkHttp to close the connection after every ping timeout.
    // State is pushed automatically by the server after connection. Dead sockets after a
    // network switch are detected via the ConnectivityManager callback below instead.
    private val client = OkHttpClient.Builder().build()
    private val gson = Gson()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _deviceName = MutableStateFlow<String?>(null)
    override val deviceName: StateFlow<String?> = _deviceName.asStateFlow()

    private val _rawStateFlow = MutableSharedFlow<AnovaRawState>(
        replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val rawStateFlow: Flow<AnovaRawState> = _rawStateFlow.asSharedFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _authMode = MutableStateFlow<CloudAuthMode?>(null)
    /**
     * How the live connection is authenticated: the official API (access token) leads, the
     * unofficial account login is the fallback. Null while not connected.
     */
    val authMode: StateFlow<CloudAuthMode?> = _authMode.asStateFlow()

    /** User-facing reason the last control command failed, if known. */
    @Volatile var lastCommandError: String? = null
        private set

    private data class CmdResult(val ok: Boolean, val error: String? = null)

    /** Pending RESPONSE waiters keyed by requestId. */
    private val pendingCommands = ConcurrentHashMap<String, CompletableDeferred<CmdResult>>()

    /**
     * Delayed re-send of CMD_APC_STOP. The cloud relay sometimes doesn't forward the stop
     * to the physical device even though it responds "ok". We cancel this job when startCook()
     * is called so a user re-start isn't immediately overridden.
     */
    @Volatile private var stopRetryJob: Job? = null

    /** The one live socket. Callbacks from any other (older) socket are ignored. */
    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var cookerId: String? = null
    @Volatile private var deviceType: String? = null
    /** Last state given to consumers (may be held steady during a restart — see [restartGuardUntil]). */
    @Volatile private var cachedRawState: AnovaRawState? = null
    /** Last state exactly as the server reported it; command logic verifies against this. */
    @Volatile private var realState: AnovaRawState? = null
    /**
     * While a running cook is re-started with CMD_APC_START (how the official API changes
     * temperature/timer), the server may briefly report it idle or without a timer. Until
     * this time, such pushes are shown as the cook still running, so nothing downstream
     * fires "cook stopped/started/finished" alerts or flips the notification.
     */
    @Volatile private var restartGuardUntil = 0L
    /** Auth mode of the current socket. */
    @Volatile private var socketMode: CloudAuthMode? = null
    /** True once the current socket received the device list. */
    @Volatile private var handshakeDone = false
    /** Access-token handshake rejections in a row (one may be a server hiccup). */
    @Volatile private var tokenRejections = 0
    /** Serialises cook-changing commands so two changes can't undo each other. */
    private val controlMutex = Mutex()
    /** Bumped by every stop; a restart in progress must not undo a stop issued after it began. */
    @Volatile private var stopGeneration = 0L
    /** Time of the last message of any kind on the current socket (dead-socket watchdog). */
    @Volatile private var lastMessageAtMs = 0L
    @Volatile private var watchdogJob: Job? = null
    private val socketLock = Any()

    private val _outage = MutableStateFlow(false)
    /** The quick reconnect attempts all failed; still retrying (slowly) in the background. */
    val outage: StateFlow<Boolean> = _outage.asStateFlow()
    /** Delay between attempts once in an outage (shorter while a cook is being guarded). */
    @Volatile var persistentRetryMs: () -> Long = { 5 * 60_000L }
    /** True while a cook is being guarded: an empty device list then means "cooker off", not "no cooker". */
    @Volatile var keepTryingWithoutDevices: () -> Boolean = { false }
    /** Connected at least once since the user asked to connect. */
    @Volatile private var everConnected = false

    /** True while a running cook is being changed by re-sending START (state is held steady). */
    val restartInProgress: Boolean get() = System.currentTimeMillis() < restartGuardUntil
    @Volatile private var connectionTimeoutJob: Job? = null
    @Volatile private var connectJob: Job? = null
    @Volatile private var reconnectJob: Job? = null

    /** Timer node from the last state push, so [poll] can tick the remaining time down. */
    @Volatile private var lastTimerInitialSec: Int? = null
    @Volatile private var lastTimerStartedAtMs: Long? = null
    /** Incremented on every state push, so callers can wait for a fresh one. */
    @Volatile private var stateSeq = 0L

    /** True between connect() and disconnect(): the user wants to be connected. */
    @Volatile private var wanted = false

    /** One forced token refresh per connection attempt when the server looks like it rejected us. */
    @Volatile private var authRetryUsed = false

    // Credentials (email/password path)
    @Volatile private var email: String? = null
    @Volatile private var password: String? = null
    @Volatile private var pendingGoogleIdToken: String? = null

    // ── Credentials ───────────────────────────────────────────────────────────

    fun setCredentials(email: String, password: String) {
        this.email = email
        this.password = password
        pendingGoogleIdToken = null
        auth.clearToken()
    }

    fun setGoogleIdToken(token: String) {
        pendingGoogleIdToken = token
        auth.clearToken()
    }

    fun useGoogleSsoSession() {
        email = null
        password = null
        pendingGoogleIdToken = null
    }

    // ── AnovaTransport ────────────────────────────────────────────────────────

    override fun connect(address: String?) {
        wanted = true
        registerNetworkCallback()
        when (_connectionState.value) {
            ConnectionState.CONNECTING -> return
            ConnectionState.CONNECTED  -> if (webSocket != null) return
            else -> Unit
        }
        // A manual connect supersedes any background retry loop.
        reconnectJob?.cancel()
        reconnectJob = null
        _lastError.value = null
        _connectionState.value = ConnectionState.CONNECTING
        authRetryUsed = false
        tokenRejections = 0
        // A rejected token gets another try after a while (it may have been a server hiccup),
        // not on every connect — that would re-alert the user each time.
        accessToken.retryRejected(olderThanMs = TOKEN_RETRY_AFTER_MS)

        connectJob?.cancel()
        connectJob = scope.launch {
            try {
                // Keep the account login (the fallback) signed in when the user supplied
                // credentials. With an access token it must not block connecting.
                try {
                    prepareAccountSession()
                } catch (ex: kotlinx.coroutines.CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    if (accessToken.usable() == null) throw ex
                    AppLogger.w(TAG, "Account sign-in failed (${ex.message}) — continuing with access token")
                }

                when (val c = obtainCredential()) {
                    is Cred.Ok -> openWebSocket(c.token, c.mode)
                    is Cred.Unavailable -> {
                        // Network / server hiccup: keep trying in the background.
                        AppLogger.w(TAG, "Token unavailable at connect — ${c.message}")
                        _lastError.value = c.message
                        startReconnectBackoff()
                    }
                    is Cred.Dead -> failAuth(c.message)
                }
            } catch (ex: kotlinx.coroutines.CancellationException) {
                throw ex
            } catch (ex: Exception) {
                AppLogger.e(TAG, "connect() error: ${ex.message}")
                _lastError.value = "Connection error: ${ex.message}"
                _connectionState.value = ConnectionState.DISCONNECTED
            }
        }
    }

    private suspend fun prepareAccountSession() {
        val googleToken = pendingGoogleIdToken
        val e = email?.takeIf { it.isNotBlank() }
        val p = password?.takeIf { it.isNotBlank() }
        when {
            googleToken != null -> {
                auth.signInWithGoogleIdToken(googleToken)
                pendingGoogleIdToken = null
            }
            e != null && p != null -> auth.getValidToken(e, p)
            else -> { /* use stored session */ }
        }
    }

    private sealed interface Cred {
        data class Ok(val token: String, val mode: CloudAuthMode) : Cred
        data class Unavailable(val message: String) : Cred
        data class Dead(val message: String) : Cred
    }

    /**
     * The credential to connect with: the official access token if one is saved (and not
     * rejected), otherwise the account login's Firebase ID token (1-hour lifetime — not the
     * Anova JWT, which the server closes with 1005).
     */
    private suspend fun obtainCredential(): Cred {
        accessToken.usable()?.let { return Cred.Ok(it, CloudAuthMode.TOKEN) }
        val tokenRejected = accessToken.status.value == AccessTokenStatus.REJECTED
        return when (val r = auth.obtainIdToken()) {
            is TokenResult.Ok -> Cred.Ok(r.idToken, CloudAuthMode.ACCOUNT)
            is TokenResult.Unavailable -> Cred.Unavailable(r.message)
            is TokenResult.SessionExpired -> Cred.Dead(
                if (tokenRejected) "$TOKEN_REJECTED_MSG The account sign-in (fallback) has also expired."
                else (auth.lastSignInError ?: r.message))
            is TokenResult.NotSignedIn ->
                Cred.Dead(if (tokenRejected) TOKEN_REJECTED_MSG else (auth.lastSignInError ?: r.message))
        }
    }

    private suspend fun openWithCredential() {
        when (val c = obtainCredential()) {
            is Cred.Ok -> openWebSocket(c.token, c.mode)
            is Cred.Dead -> failAuth(c.message)
            is Cred.Unavailable -> { _lastError.value = c.message; startReconnectBackoff() }
        }
    }

    /** Authentication can't succeed without the user — stop and explain, don't retry. */
    private fun failAuth(reason: String) {
        AppLogger.e(TAG, "Not authenticated — $reason")
        reconnectJob?.cancel()
        reconnectJob = null
        closeSocket("Auth failed")
        _lastError.value = reason
        _connectionState.value = ConnectionState.DISCONNECTED
    }

    override fun disconnect() {
        wanted = false
        everConnected = false
        _outage.value = false
        unregisterNetworkCallback()
        connectJob?.cancel()
        connectJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        stopRetryJob?.cancel()
        stopRetryJob = null
        closeSocket("User disconnected")
        watchdogJob?.cancel()
        watchdogJob = null
        cookerId = null
        deviceType = null
        cachedRawState = null
        realState = null
        restartGuardUntil = 0L
        _authMode.value = null
        lastTimerInitialSec = null
        lastTimerStartedAtMs = null
        _connectionState.value = ConnectionState.DISCONNECTED
        _deviceName.value = null
    }

    /** Detach and close the current socket; its late callbacks will be ignored. */
    private fun closeSocket(reason: String) {
        connectionTimeoutJob?.cancel()
        connectionTimeoutJob = null
        val ws = synchronized(socketLock) { webSocket.also { webSocket = null } }
        ws?.close(1000, reason)
        // Fail any commands still waiting on this socket rather than letting them time out.
        pendingCommands.values.forEach { it.complete(CmdResult(false, "connection closed")) }
        pendingCommands.clear()
    }

    // ── Reconnect with backoff ─────────────────────────────────────────────────

    /**
     * Incremented when the device gets a usable network, so a waiting retry can go immediately.
     * A counter (not an event) so a signal that arrives before the waiter subscribes isn't lost.
     */
    private val networkAvailable = MutableStateFlow(0L)

    /**
     * Called on unexpected connection loss. Retries silently: a couple of quick attempts, then
     * the user-configurable schedule (default 1, 3, 6 min). Sets RECONNECTING so the repository
     * knows not to fire the offline notification yet. Only after all attempts fail does it
     * transition to DISCONNECTED, which triggers the offline alert. A brief drop that recovers
     * within the window never reaches DISCONNECTED, so no alert is raised.
     *
     * A permanently rejected sign-in stops the loop immediately (see [failAuth]).
     */
    private fun startReconnectBackoff(immediateFirstAttempt: Boolean = false) {
        if (!wanted) return
        if (reconnectJob?.isActive == true) return  // already running
        _connectionState.value = ConnectionState.RECONNECTING
        tokenRejections = 0
        accessToken.retryRejected(olderThanMs = TOKEN_RETRY_AFTER_MS)
        reconnectJob = scope.launch {
            val intervalsMin = try { settings.reconnectIntervalsMin.first() } catch (e: Exception) { listOf(1, 3, 6) }
            val schedule = ReconnectPolicy.scheduleMs(intervalsMin).toMutableList()
            if (immediateFirstAttempt) schedule.add(0, 500L)
            AppLogger.i(TAG, "Reconnect schedule (s): ${schedule.joinToString(",") { (it / 1000).toString() }}")

            var attempt = 0
            // The configured schedule first (silent), then — never giving up while the user
            // wants to be connected — every [persistentRetryMs], flagged as an outage so the
            // user is alerted. Giving up used to end monitoring for good after ~10 minutes.
            while (isActive && wanted) {
                val delayMs = if (attempt < schedule.size) schedule[attempt] else {
                    if (!_outage.value) {
                        AppLogger.e(TAG, "All ${schedule.size} reconnect attempts failed — alerting, and still trying")
                        if (_lastError.value == null) _lastError.value = "Lost connection to Anova cloud."
                        _outage.value = true
                    }
                    persistentRetryMs()
                }
                attempt++
                AppLogger.i(TAG, "Reconnect attempt $attempt in ${delayMs / 1000}s…")
                // Wait for the backoff delay, but wake early if the network comes back.
                val seen = networkAvailable.value
                val woke = withTimeoutOrNull(delayMs) {
                    delay(minOf(delayMs, MIN_NETWORK_WAKE_DELAY_MS))
                    networkAvailable.first { it != seen }
                }
                if (woke != null) AppLogger.i(TAG, "Woken early (network back, or a guarded cook needs data) — retrying now")
                if (!isActive || !wanted) return@launch

                when (val c = obtainCredential()) {
                    is Cred.Ok -> openWebSocket(c.token, c.mode)
                    is Cred.Unavailable -> {
                        AppLogger.w(TAG, "Attempt $attempt: token unavailable — ${c.message}")
                        _lastError.value = c.message
                        continue
                    }
                    is Cred.Dead -> {
                        // Don't hold the user in "Reconnecting…" on a dead session.
                        reconnectJob = null
                        failAuth(c.message)
                        return@launch
                    }
                }

                // Wait to see if the connection succeeds. The listener clears [webSocket] when
                // this attempt's socket fails, so we can move on without waiting the full time.
                var waited = 0L
                while (waited < RECONNECT_ATTEMPT_WAIT_MS && isActive) {
                    delay(500L); waited += 500L
                    when {
                        _connectionState.value == ConnectionState.CONNECTED -> {
                            AppLogger.i(TAG, "Reconnected successfully on attempt $attempt")
                            return@launch
                        }
                        // Auth failure, "no devices", or user disconnect ended the loop.
                        _connectionState.value == ConnectionState.DISCONNECTED -> return@launch
                        webSocket == null -> break
                    }
                }
                // Still not connected: drop this socket before the next attempt.
                closeSocket("Reconnect attempt failed")
            }
        }
    }

    /**
     * Drop the connection and reconnect now: a stale or silently dead socket, or a retry
     * waiting out a long delay while a cook needs watching.
     */
    fun forceReconnect() {
        if (!wanted) return
        if (_connectionState.value == ConnectionState.RECONNECTING && reconnectJob?.isActive == true) {
            // Only cut the current wait short. Restarting the loop would also restart its
            // schedule, so a long outage would never be reported as one.
            networkAvailable.value = networkAvailable.value + 1
        } else if (_connectionState.value == ConnectionState.CONNECTED) {
            AppLogger.w(TAG, "Forced reconnect (no fresh data)")
            reconnectNow()
        }
    }

    // ── Network awareness ─────────────────────────────────────────────────────

    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var defaultNetwork: Network? = null
    /** Default network at the moment the current socket was opened. */
    @Volatile private var socketNetwork: Network? = null

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        defaultNetwork = cm.activeNetwork
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                defaultNetwork = network
                networkAvailable.value = networkAvailable.value + 1
                val onNetwork = socketNetwork
                if (_connectionState.value == ConnectionState.CONNECTED && onNetwork != null && onNetwork != network) {
                    // e.g. Wi-Fi → mobile. The old socket is bound to a network we no longer
                    // use and, with no pings, could sit half-open for a long time.
                    AppLogger.i(TAG, "Default network changed — reconnecting")
                    reconnectNow()
                }
            }

            override fun onLost(network: Network) {
                if (network == defaultNetwork) defaultNetwork = null
                if (network == socketNetwork && _connectionState.value == ConnectionState.CONNECTED) {
                    AppLogger.i(TAG, "Network lost — reconnecting when it returns")
                    reconnectNow()
                }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (e: Exception) {
            AppLogger.w(TAG, "Could not register network callback: ${e.message}")
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        } catch (_: Exception) { }
    }

    /** If a background retry is waiting out its backoff, try right away (someone needs control now). */
    fun reconnectIfWaiting() {
        if (wanted && _connectionState.value == ConnectionState.RECONNECTING) reconnectNow()
    }

    /** Drop the current socket and retry straight away (network changed). */
    private fun reconnectNow() {
        if (!wanted) return
        closeSocket("Network changed")
        reconnectJob?.cancel()
        reconnectJob = null
        startReconnectBackoff(immediateFirstAttempt = true)
    }

    // ── Polling / commands ────────────────────────────────────────────────────

    override suspend fun poll(): AnovaRawState? {
        // Cloud transport is push-based; the server sends EVENT_APC_STATE automatically.
        // poll() returns the last pushed state with the timer recomputed, so the
        // remaining time keeps ticking down between pushes.
        // The copy keeps the push's observedAtMs, so "last updated" reflects real data.
        val cached = cachedRawState ?: return null
        return cached.copy(timerMinutes = remainingTimerMinutes() ?: cached.timerMinutes)
    }

    /**
     * Minutes left on the cook timer. A timer that is set but not started yet (the cooker
     * starts it once the water is up to temperature) counts as its full length — treating it
     * as "no timer" made "+1 hour" during heat-up replace a 3 h timer with a 1 h one.
     */
    private fun remainingTimerMinutes(): Int? {
        val initial = lastTimerInitialSec?.takeIf { it > 0 } ?: return null
        val startMs = lastTimerStartedAtMs ?: return initial / 60
        val elapsedSec = ((System.currentTimeMillis() - startMs) / 1000).toInt()
        return (initial - elapsedSec).coerceAtLeast(0) / 60
    }

    private val isRunning get() = realState?.status == RUNNING
    private val usingToken get() = socketMode == CloudAuthMode.TOKEN

    /**
     * Start a cook. All temperatures in this API are Celsius — the official client always
     * sends `unit: "C"`, which avoids any mismatch with the unit shown on the cooker.
     * [targetC] defaults to the current setpoint; [timerSeconds] null/0 = no timer.
     * If a cook is already running this changes it, without "stopped/started" side effects.
     */
    override suspend fun startCook(targetC: Float?, timerSeconds: Int?): Boolean = control {
        startCookLocked(targetC, timerSeconds)
    }

    private suspend fun startCookLocked(targetC: Float?, timerSeconds: Int?): Boolean {
        lastCommandError = null
        stopRetryJob?.cancel()   // user deliberately starting — don't let a pending stop retry fire
        stopRetryJob = null
        val id = cookerId ?: return false
        val type = deviceType ?: return false
        // "Keep current setpoint": CONNECTED is reported when the device list arrives, before
        // the first state push, so on a fresh connection (e.g. a scheduled start that just
        // woke the app) wait for the setpoint rather than guessing one.
        // Always know the cooker's state first: CONNECTED is reported when the device list
        // arrives, before the first state push, and whether a cook is running decides between
        // a plain START and changing the running cook.
        awaitFirstState()
        val target = targetC
            ?: realState?.targetTemp
            ?: run {
                AppLogger.w(TAG, "startCook: no target given and the cooker's setpoint is unknown")
                return false
            }
        val timer = timerSeconds?.takeIf { it > 0 }
        if (isRunning) return restartRunningCook(target, timer)
        val payload = mutableMapOf<String, Any?>(
            "cookerId" to id, "type" to type,
            "targetTemperature" to clampTarget(target), "unit" to "C"
        )
        if (timer != null) payload["timer"] = timer
        return sendCommand("CMD_APC_START", payload)
    }

    /** Not serialised behind [controlMutex]: a stop must never wait for a change in progress. */
    override suspend fun stopCook(): Boolean = detached { stopCookImpl() }

    private suspend fun stopCookImpl(): Boolean {
        lastCommandError = null
        stopGeneration++         // any change in progress must not restart the cook
        restartGuardUntil = 0L   // a deliberate stop must show immediately
        val id = cookerId ?: return false
        val type = deviceType ?: return false
        val payload = mapOf("cookerId" to id, "type" to type)
        val result = sendCommand("CMD_APC_STOP", payload)

        if (result) {
            // The Anova cloud updates its shadow state to "idle" immediately, but the actual
            // stop command reaches the physical device asynchronously and is unreliable —
            // confirmed by protocol testing: first stop often doesn't stop the heating element.
            // Re-send at +5 s and +15 s to guarantee delivery. The UI is unaffected because
            // the shadow state is already "idle" and these fire quietly in the background.
            stopRetryJob?.cancel()
            stopRetryJob = scope.launch {
                listOf(5_000L, 10_000L).forEachIndexed { i, delayMs ->
                    delay(delayMs)
                    val currentId = cookerId ?: return@launch
                    val currentType = deviceType ?: return@launch
                    AppLogger.d(TAG, "Stop retry #${i + 1}")
                    sendCommand("CMD_APC_STOP", mapOf("cookerId" to currentId, "type" to currentType))
                }
            }
        }
        return result
    }

    /**
     * Change the setpoint (Celsius).
     *
     * Official API (access token): CMD_APC_SET_TARGET_TEMP is "unauthorized", so a running
     * cook is re-started with the new setpoint and its remaining time. Without a running
     * timer, or while idle, the account login is used if available.
     * Account login: CMD_APC_SET_TARGET_TEMP (confirmed working with `type` + `unit: "C"`).
     */
    override suspend fun setTargetTemp(targetC: Float): Boolean = control {
        setTargetTempLocked(targetC)
    }

    private suspend fun setTargetTempLocked(targetC: Float): Boolean {
        lastCommandError = null
        awaitFirstState()
        val id = cookerId ?: return false
        val type = deviceType ?: return false
        val payload = mapOf("cookerId" to id, "type" to type,
            "targetTemperature" to clampTarget(targetC), "unit" to "C")
        if (!usingToken) return sendCommand("CMD_APC_SET_TARGET_TEMP", payload)

        if (!isRunning) {
            return sendViaAccount("CMD_APC_SET_TARGET_TEMP", payload,
                "With the official Anova API the temperature can only be changed during a cook, " +
                "or set when you start one.")
        }
        val remaining = remainingTimerSeconds()
        if (remaining != null) return restartRunningCook(targetC, remaining)
        // Cook without a timer: prefer the direct command via the account; otherwise
        // re-start without a timer (guarded, and resumed if the cooker goes idle).
        if (auth.authState.value.status == AuthStatus.SIGNED_IN &&
            sendViaAccount("CMD_APC_SET_TARGET_TEMP", payload, "")) return true
        lastCommandError = null
        return restartRunningCook(targetC, null)
    }

    /**
     * Set the timer so that [seconds] remain from now.
     *
     * Official API: CMD_APC_SET_TIMER is "unauthorized", so a running cook is re-started with
     * its setpoint and the new time. Account login: CMD_APC_SET_TIMER (undocumented; earlier
     * testing saw "ok" with no effect) verified against the next state pushes, falling back
     * to re-starting the cook the same way.
     */
    override suspend fun setTimer(seconds: Int): Boolean = control {
        setTimerLocked(seconds)
    }

    /** Add [deltaSeconds] to the time left (or start a timer of that length if there is none). */
    suspend fun addTime(deltaSeconds: Int): Boolean = control {
        awaitFirstState()
        setTimerLocked((remainingTimerSecondsExact() ?: 0) + deltaSeconds)
    }

    private suspend fun setTimerLocked(seconds: Int): Boolean {
        lastCommandError = null
        awaitFirstState()
        val id = cookerId ?: return false
        val type = deviceType ?: return false
        val target = realState?.targetTemp ?: cachedRawState?.targetTemp
        val payload = mapOf("cookerId" to id, "type" to type, "timer" to seconds)

        if (usingToken) {
            if (isRunning && target != null) return restartRunningCook(target, seconds)
            return sendViaAccount("CMD_APC_SET_TIMER", payload,
                "With the official Anova API the timer can only be changed during a cook, or set when you start one.")
        }

        val acked = sendCommand("CMD_APC_SET_TIMER", payload)
        if (acked && awaitTimer(seconds)) {
            AppLogger.i(TAG, "Timer set via CMD_APC_SET_TIMER")
            return true
        }
        if (!isRunning || target == null) {
            AppLogger.w(TAG, "SET_TIMER not confirmed and no cook running (acked=$acked)")
            return false
        }
        AppLogger.w(TAG, "SET_TIMER not confirmed (acked=$acked) — re-starting the cook with the new timer")
        return restartRunningCook(target, seconds)
    }

    /**
     * Run a cook-changing command: one at a time, and in the transport's own scope so the
     * caller going away (screen closed, notification-action timeout) can't cancel it halfway
     * through a restart and leave the cooker idle.
     */
    private suspend fun <T> control(block: suspend () -> T): T = detached { controlMutex.withLock { block() } }

    private suspend fun <T> detached(block: suspend () -> T): T = scope.async { block() }.await()

    /** Seconds left on the timer (full length if not started yet); null if there is no timer. */
    private fun remainingTimerSecondsExact(): Int? {
        val initial = lastTimerInitialSec?.takeIf { it > 0 } ?: return null
        val startMs = lastTimerStartedAtMs ?: return initial
        return (initial - ((System.currentTimeMillis() - startMs) / 1000).toInt()).coerceAtLeast(0)
    }

    /** Never send a setpoint outside the cooker's range, whatever the caller computed. */
    private fun clampTarget(c: Float): Double =
        c.coerceIn(Temperatures.MIN_TARGET_C, Temperatures.MAX_TARGET_C).roundTo1()

    /** Wait (bounded) until at least one state push has arrived on this connection. */
    private suspend fun awaitFirstState(timeoutMs: Long = 10_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (cachedRawState == null && cookerId != null && System.currentTimeMillis() < deadline) delay(250)
    }

    /** Wait for a state push showing [seconds] remaining (or a timer of that length not yet started). */
    private suspend fun awaitTimer(seconds: Int, timeoutMs: Long = 8_000L): Boolean {
        val startSeq = stateSeq
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (stateSeq != startSeq && timerMatches(seconds)) return true
            delay(250)
        }
        return false
    }

    private fun timerMatches(seconds: Int): Boolean {
        val remaining = remainingTimerMinutes()
        val initial = lastTimerInitialSec
        return when {
            remaining != null -> kotlin.math.abs(remaining - seconds / 60) <= 2
            initial != null   -> kotlin.math.abs(initial - seconds) <= 120   // timer not started yet
            else              -> false
        }
    }

    private fun Float.roundTo1(): Double = kotlin.math.round(this * 10.0) / 10.0

    // ── WebSocket ─────────────────────────────────────────────────────────────

    private fun buildRequest(token: String, mode: CloudAuthMode): Request {
        val url = "${AnovaCloudConfig.ANOVA_WS_BASE}?token=$token&supportedAccessories=APC,APO&platform=android"
        return Request.Builder().url(url).apply {
            // The official API takes the token only in the URL (as Anova's reference client).
            if (mode == CloudAuthMode.ACCOUNT) header("Authorization", "Bearer $token")
        }.build()
    }

    private fun openWebSocket(token: String, mode: CloudAuthMode) {
        if (!wanted) return
        // Never keep two sockets alive: the old one's callbacks would fight over state.
        closeSocket("Replaced by new connection")

        // Never log the token or the URL (it contains the token).
        AppLogger.i(TAG, "Opening WebSocket (${if (mode == CloudAuthMode.TOKEN) "official API, access token" else "account login (fallback)"})…")
        if (mode == CloudAuthMode.TOKEN) {
            // Length + hash fingerprint only (to diagnose a mangled paste); never the token itself.
            AppLogger.d(TAG, "Access token: length=${token.length} fp=${AnovaAccessToken.fingerprint(token)}")
        }
        socketNetwork = defaultNetwork
        socketMode = mode
        handshakeDone = false
        // Forget the previous connection's state: until the first push arrives, nothing may act
        // on old data (e.g. decide a cook is running when it ended while we were offline).
        cachedRawState = null
        realState = null
        lastTimerInitialSec = null
        lastTimerStartedAtMs = null
        lastMessageAtMs = System.currentTimeMillis()
        val ws = synchronized(socketLock) {
            webSocket?.close(1000, "Replaced by new connection")
            client.newWebSocket(buildRequest(token, mode), SocketListener()).also { webSocket = it }
        }
        startWatchdog()
        // If EVENT_APC_WIFI_LIST never arrives, stop waiting.
        connectionTimeoutJob = scope.launch {
            delay(DEVICE_LIST_TIMEOUT_MS)
            if (webSocket === ws && _connectionState.value != ConnectionState.CONNECTED) {
                AppLogger.e(TAG, "Timeout waiting for device list")
                _lastError.value = "Anova cloud didn't send your device list. Is the cooker registered to this account?"
                closeSocket("Timeout")
                if (_connectionState.value == ConnectionState.CONNECTING) {
                    _connectionState.value = ConnectionState.DISCONNECTED
                }
            }
        }
    }

    /** Reconnect if a "connected" socket has gone completely silent (half-open). */
    private fun startWatchdog() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = scope.launch {
            while (isActive && wanted) {
                delay(60_000L)
                if (_connectionState.value == ConnectionState.CONNECTED &&
                    System.currentTimeMillis() - lastMessageAtMs > SILENT_SOCKET_MS) {
                    AppLogger.w(TAG, "No message for ${SILENT_SOCKET_MS / 60_000} min — socket presumed dead, reconnecting")
                    reconnectNow()
                }
            }
        }
    }

    /**
     * Note a rejected handshake. For the access token: one rejection may be a server hiccup,
     * but if the account login is available, or it happens twice, stop using the token this
     * session and fall back to the account.
     */
    private fun noteTokenRejection() {
        if (socketMode != CloudAuthMode.TOKEN) return
        tokenRejections++
        val accountAvailable = auth.authState.value.status == AuthStatus.SIGNED_IN
        // Two in a row: a single early close can also be a server restart / overload.
        if (tokenRejections >= 2) {
            AppLogger.w(TAG, "Access token rejected — " +
                if (accountAvailable) "falling back to account login" else "no fallback available")
            accessToken.markRejected()
        } else {
            AppLogger.w(TAG, "Access token handshake rejected — retrying once")
        }
    }

    /**
     * The server rejected the handshake while connecting: retry once — with the account login
     * if the access token was rejected, or with a freshly refreshed ID token. Returns true if
     * a retry was started.
     */
    private fun retryWithFreshToken(): Boolean {
        if (!wanted) return false
        if (socketMode == CloudAuthMode.TOKEN) {
            // noteTokenRejection() already decided whether the token is still usable.
            scope.launch { openWithCredential() }
            return true
        }
        if (authRetryUsed) return false
        authRetryUsed = true
        AppLogger.i(TAG, "Server rejected the connection — retrying once with a refreshed token")
        auth.clearToken()
        scope.launch { openWithCredential() }
        return true
    }

    private inner class SocketListener : WebSocketListener() {
        private fun isCurrent(ws: WebSocket) = ws === webSocket

        override fun onOpen(ws: WebSocket, response: Response) {
            if (!isCurrent(ws)) return
            // Server pushes EVENT_APC_WIFI_LIST automatically — no explicit request needed.
            AppLogger.i(TAG, "WebSocket opened — waiting for device list…")
        }

        override fun onMessage(ws: WebSocket, text: String) {
            if (!isCurrent(ws)) return
            lastMessageAtMs = System.currentTimeMillis()
            handleMessage(text)
        }

        override fun onClosing(ws: WebSocket, code: Int, reason: String) {
            ws.close(1000, "")
            if (!isCurrent(ws)) return
            AppLogger.i(TAG, "WebSocket closing (server): $code $reason")
            if (!handshakeDone && ReconnectPolicy.looksLikeAuthRejection(code)) noteTokenRejection()
            if (_connectionState.value == ConnectionState.CONNECTING) {
                webSocket = null
                connectionTimeoutJob?.cancel()
                connectionTimeoutJob = null
                if (ReconnectPolicy.looksLikeAuthRejection(code)) {
                    auth.clearToken()
                    if (retryWithFreshToken()) return
                }
                _lastError.value = "Anova cloud closed the connection ($code${if (reason.isNotBlank()) " $reason" else ""}). " +
                    "Make sure the cooker is powered on and online."
                _connectionState.value = ConnectionState.DISCONNECTED
            }
        }

        override fun onClosed(ws: WebSocket, code: Int, reason: String) {
            if (!isCurrent(ws)) return
            AppLogger.i(TAG, "WebSocket closed: $code $reason")
            webSocket = null
            when (_connectionState.value) {
                ConnectionState.DISCONNECTED -> Unit
                ConnectionState.CONNECTING   -> _connectionState.value = ConnectionState.DISCONNECTED
                // Server closed a working connection (Anova closes idle sockets after 30 min) —
                // reconnect straight away, silently.
                ConnectionState.CONNECTED -> startReconnectBackoff(immediateFirstAttempt = true)
                else -> startReconnectBackoff()
            }
        }

        override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
            if (!isCurrent(ws)) return   // a socket we already replaced or closed on purpose
            val httpCode = response?.code
            AppLogger.e(TAG, "WebSocket failure: ${t.javaClass.simpleName}: ${t.message}" +
                (httpCode?.let { " (HTTP $it)" } ?: ""))
            webSocket = null
            connectionTimeoutJob?.cancel()
            connectionTimeoutJob = null
            if (httpCode != null && ReconnectPolicy.looksLikeAuthRejection(httpCode)) {
                noteTokenRejection()
                auth.clearToken()   // make the next attempt mint a fresh ID token
                if (_connectionState.value == ConnectionState.CONNECTING && retryWithFreshToken()) return
            }
            _lastError.value = if (httpCode != null)
                "Anova cloud refused the connection (HTTP $httpCode)."
            else
                "Connection lost: ${t.message ?: t.javaClass.simpleName}"
            startReconnectBackoff()
        }
    }

    private fun handleMessage(text: String) {
        try {
            // Server sends "command" field, NOT "type"
            val cmdOnly = gson.fromJson(text, WsCommandOnly::class.java)
            // EVENT_USER_STATE carries account details — log its name only.
            if (cmdOnly.command == "EVENT_USER_STATE") AppLogger.d(TAG, "WS msg [EVENT_USER_STATE]")
            else AppLogger.d(TAG, "WS msg [${cmdOnly.command}]: ${text.take(200)}")
            when (cmdOnly.command) {
                "EVENT_APC_WIFI_LIST"  -> handleWifiList(text)
                "EVENT_APC_STATE"      -> handleState(text)
                "RESPONSE"             -> handleResponse(text)
                else -> AppLogger.d(TAG, "Unhandled WS command: ${cmdOnly.command}")
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Message parse error: ${e.message} — ${text.take(120)}")
        }
    }

    private fun handleWifiList(text: String) {
        val event = gson.fromJson(text, WsApcWifiListEvent::class.java)
        val device = event.payload?.firstOrNull { it.cookerId != null }
        if (device?.cookerId != null) {
            cookerId = device.cookerId
            deviceType = device.type
            _deviceName.value = device.name ?: "Anova Precision Cooker"
            connectionTimeoutJob?.cancel()
            connectionTimeoutJob = null
            _lastError.value = null
            if (!handshakeDone) {
                handshakeDone = true
                tokenRejections = 0
                _authMode.value = socketMode
                if (socketMode == CloudAuthMode.TOKEN) accessToken.markWorking()
            }
            _connectionState.value = ConnectionState.CONNECTED
            everConnected = true
            _outage.value = false
            AppLogger.i(TAG, "Connected (${socketMode}) — cookerId=${device.cookerId} name=${device.name}")
        } else if (_connectionState.value != ConnectionState.CONNECTED) {
            // Only meaningful during the handshake. An empty list mid-session is a transient
            // server push and shouldn't tear down a working connection.
            AppLogger.w(TAG, "EVENT_APC_WIFI_LIST had no devices")
            if (everConnected || keepTryingWithoutDevices()) {
                // The cooker was here before (or a cook is being guarded): it's most likely
                // powered off or off Wi-Fi. Keep trying rather than giving up for good.
                _lastError.value = "Your Anova isn't reachable (powered off or off Wi-Fi?) — still trying."
                closeSocket("No devices yet")
                if (reconnectJob?.isActive != true) startReconnectBackoff()
                return
            }
            _lastError.value = "No Anova cooker is registered to this account. Add it in the official Anova app first."
            closeSocket("No devices")
            _connectionState.value = ConnectionState.DISCONNECTED
        } else {
            AppLogger.w(TAG, "Empty EVENT_APC_WIFI_LIST while connected — ignoring")
        }
    }

    private fun handleState(text: String) {
        val event = gson.fromJson(text, WsApcStateEvent::class.java)
        val payload = event.payload ?: return
        // Ignore pushes for other cookers on the same account.
        val id = cookerId
        if (id != null && payload.cookerId != null && payload.cookerId != id) return
        val stateData = payload.state ?: return
        val nodes = stateData.nodes
        val modeState = stateData.state

        // Always work in Celsius: pushes carry both units, commands are sent in C, and the
        // UI converts to the user's preference. The unit shown on the cooker is irrelevant.
        val tempSensor = nodes?.waterTemperatureSensor
        fun ApcTempValue?.toC(): Float? = this?.celsius ?: this?.fahrenheit?.let { (it - 32f) * 5f / 9f }
        val unit = TempUnit.CELSIUS
        val currentTemp = tempSensor?.current.toC()
        val targetTemp = tempSensor?.setpoint.toC()

        val status = when (modeState?.mode?.lowercase()) {
            "cook" -> AnovaStatus.RUNNING
            "idle" -> AnovaStatus.STOPPED
            else   -> AnovaStatus.UNKNOWN
        }

        // Timer remaining: calculate from startedAtTimestamp + initial duration
        val timerNode = nodes?.timer
        lastTimerInitialSec = timerNode?.initial
        lastTimerStartedAtMs = timerNode?.startedAtTimestamp?.let {
            try { Instant.parse(it).toEpochMilli() } catch (e: Exception) {
                AppLogger.w(TAG, "Timer parse error: ${e.message}")
                null
            }
        }

        val raw = AnovaRawState(
            currentTemp  = currentTemp,
            targetTemp   = targetTemp,
            unit         = unit,
            timerMinutes = remainingTimerMinutes(),
            status       = status,
            deviceOnline = stateData.systemInfo?.online,
            health       = com.template.app.anova.CookerHealth(
                lowWaterWarning = nodes?.lowWater?.warning == true,
                lowWaterEmpty = nodes?.lowWater?.empty == true,
                heaterFailed = stateData.systemInfo?.triacsFailed == true,
                resumesAfterPowerCut = modeState?.resumeAfterPowerInterruption,
                mode = modeState?.mode
            ),
            cloudUpdatedAtMs = stateData.updatedTimestamp?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() },
            observedAtMs = System.currentTimeMillis()
        )
        realState = raw
        val shown = holdSteadyDuringRestart(raw)
        cachedRawState = shown
        stateSeq++
        _rawStateFlow.tryEmit(shown)
        AppLogger.d(TAG, "State: ${currentTemp}° → ${targetTemp}° status=${modeState?.mode} unit=${modeState?.temperatureUnit} timer=${raw.timerMinutes}m online=${raw.deviceOnline}" +
            if (shown !== raw) " (shown as running: restart in progress)" else "")
    }

    /**
     * Send a command on the live socket. If the access token isn't allowed to use it
     * ("unauthorized"), retry it through the account login (the unofficial fallback).
     */
    private suspend fun sendCommand(command: String, payload: Map<String, Any?>): Boolean {
        val r = sendOnSocket(command, payload)
        if (r.ok) return true
        if (r.error.equals("unauthorized", ignoreCase = true) && socketMode == CloudAuthMode.TOKEN) {
            AppLogger.i(TAG, "$command isn't allowed for access tokens — trying the account login")
            return sendViaAccount(command, payload,
                "The official Anova API doesn't allow this command, and no Anova account is signed in as a fallback.")
        }
        return false
    }

    private suspend fun sendOnSocket(command: String, payload: Map<String, Any?>): CmdResult {
        val ws = webSocket ?: return CmdResult(false, "not connected")
        val requestId = UUID.randomUUID().toString()
        val cmd = WsCommand(command = command, requestId = requestId, payload = payload)
        val json = gson.toJson(cmd)
        AppLogger.d(TAG, "Sending: ${json.take(160)}")

        val deferred = CompletableDeferred<CmdResult>()
        pendingCommands[requestId] = deferred

        if (!ws.send(json)) {
            pendingCommands.remove(requestId)
            AppLogger.w(TAG, "ws.send() failed (WebSocket buffer full or closed)")
            return CmdResult(false, "send failed")
        }

        // Wait up to 5 s for the server to acknowledge with a RESPONSE message.
        val result = withTimeoutOrNull(5_000) { deferred.await() }
        pendingCommands.remove(requestId)
        if (result == null) AppLogger.w(TAG, "Timeout waiting for RESPONSE to $command ($requestId)")
        return result ?: CmdResult(false, "no response")
    }

    private fun handleResponse(text: String) {
        val response = gson.fromJson(text, WsResponse::class.java)
        val requestId = response.requestId ?: return
        val ok = response.payload?.status?.equals("ok", ignoreCase = true) == true
        AppLogger.d(TAG, "RESPONSE [$requestId] status=${response.payload?.status} error=${response.payload?.error}")
        pendingCommands[requestId]?.complete(CmdResult(ok, response.payload?.error))
    }

    /**
     * Send one command over a short-lived second connection authenticated with the account
     * login. Used when the access token isn't allowed to do something. The resulting state
     * change still arrives on the main connection. [unavailableMessage] is reported when no
     * account is signed in.
     */
    private suspend fun sendViaAccount(command: String, payload: Map<String, Any?>, unavailableMessage: String): Boolean {
        if (auth.authState.value.status != AuthStatus.SIGNED_IN) {
            lastCommandError = unavailableMessage
            return false
        }
        val idToken = (auth.obtainIdToken() as? TokenResult.Ok)?.idToken ?: run {
            lastCommandError = "The Anova account login (fallback) isn't available right now."
            return false
        }
        val requestId = UUID.randomUUID().toString()
        val json = gson.toJson(WsCommand(command = command, requestId = requestId, payload = payload))
        val done = CompletableDeferred<Boolean>()
        val listener = object : WebSocketListener() {
            @Volatile var sent = false
            @Volatile var wrongAccount = false
            override fun onMessage(ws: WebSocket, text: String) {
                val cmd = try { gson.fromJson(text, WsCommandOnly::class.java).command } catch (e: Exception) { null }
                when (cmd) {
                    "EVENT_APC_WIFI_LIST" -> if (!sent) {
                        // The fallback login must see the same cooker (token and login could
                        // belong to different Anova accounts).
                        val list = try { gson.fromJson(text, WsApcWifiListEvent::class.java).payload } catch (e: Exception) { null }
                        if (list?.any { it.cookerId == payload["cookerId"] } == true) {
                            sent = true; ws.send(json)
                        } else {
                            AppLogger.w(TAG, "Fallback login doesn't have this cooker")
                            wrongAccount = true
                            done.complete(false)
                        }
                    }
                    "RESPONSE" -> {
                        val r = try { gson.fromJson(text, WsResponse::class.java) } catch (e: Exception) { null }
                        if (r?.requestId == requestId) {
                            AppLogger.d(TAG, "Fallback RESPONSE to $command: ${r.payload?.status} ${r.payload?.error ?: ""}")
                            done.complete(r.payload?.status.equals("ok", ignoreCase = true))
                        }
                    }
                }
            }
            override fun onClosing(ws: WebSocket, code: Int, reason: String) { done.complete(false) }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) { done.complete(false) }
        }
        AppLogger.i(TAG, "Sending $command via account login (fallback connection)")
        val ws = client.newWebSocket(buildRequest(idToken, CloudAuthMode.ACCOUNT), listener)
        return try {
            val ok = withTimeoutOrNull(20_000L) { done.await() } == true
            if (!ok) lastCommandError = if (listener.wrongAccount)
                "The Anova account signed in as fallback doesn't have this cooker."
            else
                "The cooker didn't accept the change through the account login either."
            ok
        } finally {
            if (!ws.close(1000, "done")) ws.cancel()
        }
    }

    // ── Restart guard (official API: changes are made by re-sending START) ──────

    private fun holdSteadyDuringRestart(raw: AnovaRawState): AnovaRawState {
        if (System.currentTimeMillis() >= restartGuardUntil) return raw
        val prev = cachedRawState ?: return raw
        if (prev.status != RUNNING) return raw
        var shown = raw
        if (raw.status != RUNNING) shown = shown.copy(status = RUNNING)
        if (raw.timerMinutes == null && prev.timerMinutes != null) shown = shown.copy(timerMinutes = prev.timerMinutes)
        return shown
    }

    private fun beginRestartGuard() { restartGuardUntil = System.currentTimeMillis() + RESTART_GUARD_MS }

    /** End the guard; if what we've been showing differs from reality, publish reality now. */
    private fun endRestartGuard() {
        restartGuardUntil = 0L
        val real = realState ?: return
        val shown = cachedRawState
        if (shown != null && (shown.status != real.status || shown.timerMinutes != real.timerMinutes)) {
            cachedRawState = real
            _rawStateFlow.tryEmit(real)
        }
    }

    /** Wait for a fresh state push (as reported by the server) that satisfies [cond]. */
    private suspend fun awaitReal(timeoutMs: Long, cond: (AnovaRawState) -> Boolean): Boolean {
        val startSeq = stateSeq
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val r = realState
            if (stateSeq != startSeq && r != null && cond(r)) return true
            delay(250)
        }
        return false
    }

    /** Seconds left on the cook timer; the full length if set but not started; null if none. */
    private fun remainingTimerSeconds(): Int? {
        val initial = lastTimerInitialSec?.takeIf { it > 0 } ?: return null
        val startMs = lastTimerStartedAtMs ?: return initial
        val left = initial - ((System.currentTimeMillis() - startMs) / 1000).toInt()
        return left.coerceAtLeast(60)
    }

    /**
     * Change a running cook by re-sending CMD_APC_START with the new [targetC] and [timerSec].
     * Callers pass the remaining time whenever there is a timer: in testing, a START without
     * one during a cook left the cooker idle. Downstream
     * sees the cook as continuously running; if the cooker does end up idle, it is started
     * again once with the same settings.
     */
    private suspend fun restartRunningCook(targetC: Float, timerSec: Int?): Boolean {
        val target = clampTarget(targetC)
        fun applied(r: AnovaRawState) = r.status == RUNNING &&
            r.targetTemp != null && kotlin.math.abs(r.targetTemp - target) < 0.15 &&
            (timerSec == null || timerMatches(timerSec))
        val payload = mutableMapOf<String, Any?>("cookerId" to cookerId, "type" to deviceType,
            "targetTemperature" to target, "unit" to "C")
        if (timerSec != null) payload["timer"] = timerSec
        AppLogger.i(TAG, "Changing the running cook via CMD_APC_START: ${target}°C, timer=${timerSec ?: "none"}")

        val generation = stopGeneration
        // If the timer was about to run out, an idle state afterwards may simply be the cook
        // finishing — never restart that.
        // A timer being extended (+1 hour near the end) is clearly meant to keep going.
        val leftSec = remainingTimerSecondsExact()
        val extending = timerSec != null && leftSec != null && timerSec > leftSec + 60
        val timerWasEnding = (leftSec ?: Int.MAX_VALUE) < 120 && !extending
        beginRestartGuard()
        try {
            if (!sendCommand("CMD_APC_START", payload)) return false
            if (awaitReal(RESTART_CONFIRM_MS, ::applied)) return true
            if (stopGeneration != generation) {
                AppLogger.i(TAG, "Stop requested during the change — not restarting")
                return false
            }
            if (realState?.status == STOPPED && !timerWasEnding) {
                lastCommandError = null
                AppLogger.w(TAG, "Cooker went idle after re-sending START — starting it again")
                beginRestartGuard()
                if (stopGeneration == generation &&
                    sendCommand("CMD_APC_START", payload) && awaitReal(RESTART_CONFIRM_MS, ::applied)) return true
                lastCommandError = "The cooker stopped while applying the change. Start the cook again."
                return false
            }
            lastCommandError = "The cooker didn't confirm the change. Check it on the device."
            return false
        } finally {
            endRestartGuard()
        }
    }
}
