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

@Singleton
class AnovaCloudTransport @Inject constructor(
    private val auth: AnovaFirebaseAuth,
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

    /** Pending RESPONSE waiters keyed by requestId. */
    private val pendingCommands = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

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
    @Volatile private var cachedRawState: AnovaRawState? = null
    @Volatile private var connectionTimeoutJob: Job? = null
    @Volatile private var connectJob: Job? = null
    @Volatile private var reconnectJob: Job? = null

    /** Timer node from the last state push, so [poll] can tick the remaining time down. */
    @Volatile private var lastTimerInitialSec: Int? = null
    @Volatile private var lastTimerStartedAtMs: Long? = null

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

        connectJob?.cancel()
        connectJob = scope.launch {
            try {
                // Authenticate if needed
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

                // The WebSocket requires the Firebase ID token (1-hour lifetime),
                // NOT the Anova JWT. The Anova JWT causes a 1005 close.
                when (val result = auth.obtainIdToken()) {
                    is TokenResult.Ok -> openWebSocket(result.idToken)
                    is TokenResult.Unavailable -> {
                        // Network / server hiccup: keep trying in the background.
                        AppLogger.w(TAG, "Token unavailable at connect — ${result.message}")
                        _lastError.value = result.message
                        startReconnectBackoff()
                    }
                    is TokenResult.SessionExpired -> failAuth(auth.lastSignInError ?: result.message)
                    is TokenResult.NotSignedIn    -> failAuth(auth.lastSignInError ?: result.message)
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

    /** Authentication can't succeed without the user — stop and explain, don't retry. */
    private fun failAuth(reason: String) {
        AppLogger.e(TAG, "No Firebase token — $reason")
        reconnectJob?.cancel()
        reconnectJob = null
        closeSocket("Auth failed")
        _lastError.value = reason
        _connectionState.value = ConnectionState.DISCONNECTED
    }

    override fun disconnect() {
        wanted = false
        unregisterNetworkCallback()
        connectJob?.cancel()
        connectJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        stopRetryJob?.cancel()
        stopRetryJob = null
        closeSocket("User disconnected")
        cookerId = null
        deviceType = null
        cachedRawState = null
        lastTimerInitialSec = null
        lastTimerStartedAtMs = null
        _connectionState.value = ConnectionState.DISCONNECTED
        _deviceName.value = null
    }

    /** Detach and close the current socket; its late callbacks will be ignored. */
    private fun closeSocket(reason: String) {
        connectionTimeoutJob?.cancel()
        connectionTimeoutJob = null
        val ws = webSocket
        webSocket = null
        ws?.close(1000, reason)
        // Fail any commands still waiting on this socket rather than letting them time out.
        pendingCommands.values.forEach { it.complete(false) }
        pendingCommands.clear()
    }

    // ── Reconnect with backoff ─────────────────────────────────────────────────

    /** Fires when the device gets a usable network, so a waiting retry can go immediately. */
    private val networkAvailable = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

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
        reconnectJob = scope.launch {
            val intervalsMin = try { settings.reconnectIntervalsMin.first() } catch (e: Exception) { listOf(1, 3, 6) }
            val schedule = ReconnectPolicy.scheduleMs(intervalsMin).toMutableList()
            if (immediateFirstAttempt) schedule.add(0, 500L)
            AppLogger.i(TAG, "Reconnect schedule (s): ${schedule.joinToString(",") { (it / 1000).toString() }}")

            for ((i, delayMs) in schedule.withIndex()) {
                AppLogger.i(TAG, "Reconnect attempt ${i + 1}/${schedule.size} in ${delayMs / 1000}s…")
                // Wait for the backoff delay, but wake early if the network comes back.
                val woke = withTimeoutOrNull(delayMs) {
                    delay(minOf(delayMs, MIN_NETWORK_WAKE_DELAY_MS))
                    networkAvailable.first()
                }
                if (woke != null) AppLogger.i(TAG, "Network available — retrying now")
                if (!isActive || !wanted) return@launch

                when (val result = auth.obtainIdToken()) {
                    is TokenResult.Ok -> openWebSocket(result.idToken)
                    is TokenResult.Unavailable -> {
                        AppLogger.w(TAG, "Attempt ${i + 1}: token unavailable — ${result.message}")
                        _lastError.value = result.message
                        continue
                    }
                    is TokenResult.SessionExpired, is TokenResult.NotSignedIn -> {
                        val msg = (result as? TokenResult.SessionExpired)?.message
                            ?: (result as TokenResult.NotSignedIn).message
                        // Don't hold the user in "Reconnecting…" for 10 minutes on a dead session.
                        reconnectJob = null
                        failAuth(msg)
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
                            AppLogger.i(TAG, "Reconnected successfully on attempt ${i + 1}")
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
            AppLogger.e(TAG, "All ${schedule.size} reconnect attempts failed — giving up")
            if (_lastError.value == null) _lastError.value = "Lost connection to Anova cloud."
            _connectionState.value = ConnectionState.DISCONNECTED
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
                networkAvailable.tryEmit(Unit)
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
        val cached = cachedRawState ?: return null
        return cached.copy(timerMinutes = remainingTimerMinutes() ?: cached.timerMinutes)
    }

    private fun remainingTimerMinutes(): Int? {
        val initial = lastTimerInitialSec ?: return null
        val startMs = lastTimerStartedAtMs ?: return null
        val elapsedSec = ((System.currentTimeMillis() - startMs) / 1000).toInt()
        return (initial - elapsedSec).coerceAtLeast(0) / 60
    }

    override suspend fun startCook(): Boolean {
        stopRetryJob?.cancel()   // user deliberately starting — don't let a pending stop retry fire
        stopRetryJob = null
        val id = cookerId ?: return false
        val type = deviceType ?: return false
        // Use the last known target temp; fall back to 60°C if no state yet.
        val target = cachedRawState?.targetTemp?.toDouble() ?: 60.0
        val unit = if (cachedRawState?.unit == TempUnit.FAHRENHEIT) "F" else "C"
        return sendCommand("CMD_APC_START", mapOf(
            "cookerId" to id, "type" to type,
            "targetTemperature" to target, "unit" to unit
        ))
    }

    override suspend fun stopCook(): Boolean {
        val id = cookerId ?: return false
        val type = deviceType ?: return false
        val payload = mapOf("cookerId" to id, "type" to type)
        val result = sendCommand("CMD_APC_STOP", payload)

        if (result) {
            // The Anova cloud updates its shadow state to "idle" immediately, but the actual
            // stop command reaches the physical device asynchronously and is unreliable —
            // confirmed by protocol testing: first stop often doesn't stop the heating element.
            // Re-send at +5 s and +10 s to guarantee delivery. The UI is unaffected because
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

    override suspend fun updateCook(targetTemp: Float?, timerSeconds: Int?): Boolean {
        val id = cookerId ?: return false
        val type = deviceType ?: return false
        var ok = true
        if (targetTemp != null) {
            val unit = if (cachedRawState?.unit == TempUnit.FAHRENHEIT) "F" else "C"
            ok = sendCommand("CMD_APC_SET_TARGET_TEMP", mapOf(
                "cookerId" to id, "type" to type,
                "targetTemperature" to targetTemp.toDouble(), "unit" to unit
            )) && ok
        }
        if (timerSeconds != null) {
            ok = sendCommand("CMD_APC_SET_TIMER", mapOf(
                "cookerId" to id, "type" to type, "timer" to timerSeconds
            )) && ok
        }
        return ok
    }

    // ── WebSocket ─────────────────────────────────────────────────────────────

    private fun openWebSocket(firebaseToken: String) {
        if (!wanted) return
        // Never keep two sockets alive: the old one's callbacks would fight over state.
        closeSocket("Replaced by new connection")

        // IMPORTANT: Use Firebase ID token (not Anova JWT) — Anova JWT causes 1005 close.
        val url = "${AnovaCloudConfig.ANOVA_WS_BASE}?token=$firebaseToken&supportedAccessories=APC,APO&platform=android"
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $firebaseToken")
            .build()
        AppLogger.i(TAG, "Opening WebSocket…")
        socketNetwork = defaultNetwork
        val ws = client.newWebSocket(request, SocketListener())
        webSocket = ws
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

    /**
     * Retry once with a freshly refreshed ID token when the server seems to have rejected
     * the one we sent. Returns true if a retry was started.
     */
    private fun retryWithFreshToken(): Boolean {
        if (authRetryUsed || !wanted) return false
        authRetryUsed = true
        AppLogger.i(TAG, "Server rejected the connection — retrying once with a refreshed token")
        auth.clearToken()
        scope.launch {
            when (val result = auth.obtainIdToken()) {
                is TokenResult.Ok -> openWebSocket(result.idToken)
                is TokenResult.SessionExpired -> failAuth(result.message)
                is TokenResult.NotSignedIn -> failAuth(result.message)
                is TokenResult.Unavailable -> startReconnectBackoff()
            }
        }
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
            handleMessage(text)
        }

        override fun onClosing(ws: WebSocket, code: Int, reason: String) {
            ws.close(1000, "")
            if (!isCurrent(ws)) return
            AppLogger.i(TAG, "WebSocket closing (server): $code $reason")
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
                // Unexpected close while connected (or mid-retry) — retry silently.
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
            AppLogger.d(TAG, "WS msg [${cmdOnly.command}]: ${text.take(200)}")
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
            _connectionState.value = ConnectionState.CONNECTED
            AppLogger.i(TAG, "Connected — cookerId=${device.cookerId} name=${device.name}")
        } else if (_connectionState.value != ConnectionState.CONNECTED) {
            // Only meaningful during the handshake. An empty list mid-session is a transient
            // server push and shouldn't tear down a working connection.
            AppLogger.w(TAG, "EVENT_APC_WIFI_LIST had no devices")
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

        val unitStr = modeState?.temperatureUnit?.trim()
        val unit = if (unitStr.equals("F", ignoreCase = true)) TempUnit.FAHRENHEIT else TempUnit.CELSIUS

        val tempSensor = nodes?.waterTemperatureSensor
        val currentTemp = if (unit == TempUnit.FAHRENHEIT)
            tempSensor?.current?.fahrenheit
        else
            tempSensor?.current?.celsius

        val targetTemp = if (unit == TempUnit.FAHRENHEIT)
            tempSensor?.setpoint?.fahrenheit
        else
            tempSensor?.setpoint?.celsius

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
            deviceOnline = stateData.systemInfo?.online
        )
        cachedRawState = raw
        _rawStateFlow.tryEmit(raw)
        AppLogger.d(TAG, "State: ${currentTemp}° → ${targetTemp}° status=${modeState?.mode} timer=${raw.timerMinutes}m online=${raw.deviceOnline}")
    }

    private suspend fun sendCommand(command: String, payload: Map<String, Any?>): Boolean {
        val ws = webSocket ?: return false
        val requestId = UUID.randomUUID().toString()
        val cmd = WsCommand(command = command, requestId = requestId, payload = payload)
        val json = gson.toJson(cmd)
        AppLogger.d(TAG, "Sending: ${json.take(120)}")

        val deferred = CompletableDeferred<Boolean>()
        pendingCommands[requestId] = deferred

        if (!ws.send(json)) {
            pendingCommands.remove(requestId)
            AppLogger.w(TAG, "ws.send() failed (WebSocket buffer full or closed)")
            return false
        }

        // Wait up to 5 s for the server to acknowledge with a RESPONSE message.
        val ok = withTimeoutOrNull(5_000) { deferred.await() }
        pendingCommands.remove(requestId)
        if (ok == null) AppLogger.w(TAG, "Timeout waiting for RESPONSE to $command ($requestId)")
        return ok == true
    }

    private fun handleResponse(text: String) {
        val response = gson.fromJson(text, WsResponse::class.java)
        val requestId = response.requestId ?: return
        val ok = response.payload?.status?.equals("ok", ignoreCase = true) == true
        AppLogger.d(TAG, "RESPONSE [$requestId] status=${response.payload?.status}")
        pendingCommands[requestId]?.complete(ok)
    }
}
