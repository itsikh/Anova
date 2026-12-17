package com.template.app.ui.screens.monitor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.template.app.anova.ActiveTransport
import com.template.app.anova.AnovaDeviceState
import com.template.app.anova.AnovaRepository
import com.template.app.anova.AnovaSettings
import com.template.app.anova.AnovaStatus
import com.template.app.anova.ConnectionMode
import com.template.app.anova.ThresholdSettings
import com.template.app.anova.TemperatureAlarms
import com.template.app.anova.Temperatures
import com.template.app.anova.ConnectionState
import com.template.app.anova.cloud.AccessTokenStatus
import com.template.app.anova.cloud.AnovaFirebaseAuth
import com.template.app.anova.cloud.CloudAuthMode
import com.template.app.anova.cloud.AuthState
import com.template.app.notifications.AnovaAlertManager
import com.template.app.security.SecureKeyManager
import dagger.hilt.android.lifecycle.HiltViewModel
import com.template.app.anova.TempUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

// Alarm types now live in the anova package (TemperatureAlarms runs app-wide).
typealias AlertType = com.template.app.anova.AlertType
typealias ActiveAlert = com.template.app.anova.ActiveAlert

/** Longest the Start/Stop buttons stay busy waiting for the cooker to confirm. */
private const val COMMAND_PENDING_TIMEOUT_MS = 20_000L

@HiltViewModel
class AnovaViewModel @Inject constructor(
    private val repository: AnovaRepository,
    private val settings: AnovaSettings,
    private val secureKeyManager: SecureKeyManager,
    private val alertManager: AnovaAlertManager,
    private val firebaseAuth: AnovaFirebaseAuth,
    private val alarms: TemperatureAlarms,
    private val guard: com.template.app.anova.CookGuard,
    val readiness: com.template.app.anova.PhoneReadiness
) : ViewModel() {

    /** Cook guard: is a cook being protected, and which alarms are active. */
    val guardStatus: StateFlow<com.template.app.anova.CookGuard.Status> = guard.status
    fun acknowledgeGuard() = guard.acknowledge()
    fun acknowledgeGuard(alarm: com.template.app.anova.CookGuard.Alarm) = guard.acknowledge(alarm)
    fun retryConnection() = repository.retryNow()
    fun resumeGuardedCook() = guard.resumeNow()

    val deviceState: StateFlow<AnovaDeviceState> = repository.deviceState
    val activeTransport: StateFlow<ActiveTransport> = repository.activeTransport

    /** Device state with temperatures converted to the user's preferred unit. */
    val displayDeviceState: StateFlow<AnovaDeviceState> =
        combine(repository.deviceState, settings.tempUnitCelsius) { state, wantCelsius ->
            val preferredUnit = if (wantCelsius) TempUnit.CELSIUS else TempUnit.FAHRENHEIT
            if (state.unit == preferredUnit) return@combine state
            // Convert temperatures
            fun convert(t: Float?) = t?.let {
                if (preferredUnit == TempUnit.FAHRENHEIT) it * 9f / 5f + 32f
                else (it - 32f) * 5f / 9f
            }
            state.copy(
                currentTemp = convert(state.currentTemp),
                targetTemp  = convert(state.targetTemp),
                unit        = preferredUnit
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), repository.deviceState.value)

    val connectionMode: StateFlow<ConnectionMode> = settings.connectionMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ConnectionMode.AUTO)
    val localWifiIp:   StateFlow<String>  = settings.localWifiIp
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")
    val cloudEmail:    StateFlow<String>  = settings.cloudEmail
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")
    val localPollMs:   StateFlow<Long>    = settings.localPollMs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AnovaSettings.DEFAULT_LOCAL_POLL_MS)
    val remotePollMs:  StateFlow<Long>    = settings.remotePollMs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AnovaSettings.DEFAULT_REMOTE_POLL_MS)

    /** The user's explicit unit preference — used for display; independent of device unit. */
    val useCelsius: StateFlow<Boolean> = settings.tempUnitCelsius
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    val thresholdAutoPct: StateFlow<Float> = settings.thresholdAutoPct
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AnovaSettings.DEFAULT_THRESHOLD_AUTO_PCT)

    /** Thresholds in the user's display unit (stored in Celsius by [TemperatureAlarms]). */
    val thresholds: StateFlow<ThresholdSettings> =
        combine(alarms.thresholds, settings.tempUnitCelsius) { t, c -> t.toDisplay(c) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), alarms.thresholds.value)

    private fun ThresholdSettings.toDisplay(celsius: Boolean) = if (celsius) this else copy(
        minTemp = if (minTemp > 0f) Temperatures.cToF(minTemp) else 0f,
        maxTemp = Temperatures.cToF(maxTemp)
    )

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _scannedIp = MutableStateFlow<String?>(null)
    val scannedIp: StateFlow<String?> = _scannedIp.asStateFlow()

    private val _controlError = MutableStateFlow<String?>(null)
    val controlError: StateFlow<String?> = _controlError.asStateFlow()

    /** True while a start/stop command has been sent but device hasn't confirmed it yet. */
    private val _cookCommandPending = MutableStateFlow(false)
    val cookCommandPending: StateFlow<Boolean> = _cookCommandPending.asStateFlow()

    /** Live sign-in state (signed in / expired / signed out) for the account UI. */
    val authState: StateFlow<AuthState> = firebaseAuth.authState

    /** Human-readable reason for the most recent sign-in failure, if any. */
    val lastSignInError: String? get() = firebaseAuth.lastSignInError

    /** Alarms currently active (condition still met, not yet acknowledged by user). */
    val activeAlerts: StateFlow<List<ActiveAlert>> = alarms.activeAlerts
    /** Min alarm live (cooking and up to temperature). */
    val minAlarmArmed: StateFlow<Boolean> = alarms.minArmed

    init {
        // Device confirmed a status change → the start/stop command was delivered.
        viewModelScope.launch {
            var lastStatus: AnovaStatus? = null
            repository.deviceState.collect { state ->
                if (lastStatus != null && state.status != lastStatus) _cookCommandPending.value = false
                lastStatus = state.status
            }
        }
        // Reconnect on launch if the user was connected last time (same flag as boot).
        viewModelScope.launch {
            if (settings.autoReconnectOnBoot.first() &&
                repository.deviceState.value.connectionState == ConnectionState.DISCONNECTED) {
                repository.connect()
            }
        }
    }

    // ── Connection ────────────────────────────────────────────────────────────

    fun connect()    = repository.connect()
    fun disconnect() = repository.disconnect()

    fun setGoogleToken(token: String) = repository.setGoogleToken(token)
    fun createGoogleAuthSession(): Pair<String, String> = firebaseAuth.createGoogleAuthUri()

    suspend fun signInWithGoogleRedirect(redirectUrl: String, sessionId: String): String? =
        withContext(Dispatchers.IO) {
            val token = firebaseAuth.signInWithGoogleRedirectUrl(redirectUrl, sessionId)
                ?: return@withContext null
            repository.useGoogleSsoSession()
            reconnectAfterSignIn()
            token
        }

    /** Seed auth from a pasted Firebase refresh token (from the Mac HTML page). */
    suspend fun seedRefreshToken(refreshToken: String, email: String?): Boolean =
        withContext(Dispatchers.IO) {
            val ok = firebaseAuth.seedRefreshToken(refreshToken, email)
            if (ok) {
                repository.useGoogleSsoSession()
                reconnectAfterSignIn()
            }
            ok
        }

    /** Fresh credentials: connect straight away instead of making the user tap Connect. */
    private fun reconnectAfterSignIn() {
        // Already connected: the new session is picked up on the next reconnect.
        if (repository.deviceState.value.connectionState != ConnectionState.CONNECTED) {
            repository.connect()
        }
    }

    // ── Official API access token ────────────────────────────────────────────

    val accessTokenStatus: StateFlow<AccessTokenStatus> = repository.accessToken.status
    /** How the live cloud connection is authenticated (token = official API, account = fallback). */
    val cloudAuthMode: StateFlow<CloudAuthMode?> = repository.cloudTransport.authMode

    /** Save the token and reconnect so it takes over. Returns an error message if invalid. */
    fun saveAccessToken(raw: String): String? {
        val error = repository.accessToken.save(raw)
        if (error == null) reconnectNow()
        return error
    }

    fun removeAccessToken() {
        repository.accessToken.clear()
        if (repository.deviceState.value.connectionState != ConnectionState.DISCONNECTED) reconnectNow()
    }

    /** Drop the connection and connect again with the current credentials. */
    private fun reconnectNow() {
        repository.disconnect(forget = false)
        repository.connect()
    }

    /**
     * Sign out of the Anova account. A saved access token keeps working, so reconnect with
     * it; without one there is nothing left to connect with.
     */
    fun signOut() {
        val wasConnected = repository.deviceState.value.connectionState != ConnectionState.DISCONNECTED
        firebaseAuth.clearAll()
        if (repository.accessToken.usable() != null) {
            if (wasConnected) reconnectNow()
        } else {
            repository.disconnect()
        }
    }

    // ── Cook control ──────────────────────────────────────────────────────────

    fun startCook() = runCookCommand("Failed to start cook — check connection.") { repository.startCook() }

    /** Start with a chosen target (°C) and optional timer, e.g. from the start sheet. */
    fun startCookWith(targetC: Float, timerSeconds: Int?) =
        runCookCommand("Failed to start cook — check connection.") { repository.startCook(targetC, timerSeconds) }

    fun stopCook() = runCookCommand("Failed to stop cook — check connection.") { repository.stopCook() }

    /**
     * Start/stop: one at a time, connecting first if the link dropped. The buttons stay busy
     * until the cooker's state changes — or [COMMAND_PENDING_TIMEOUT_MS] passes, so a lost
     * state push can't leave them disabled forever.
     */
    private var commandSeq = 0

    private fun runCookCommand(failure: String, command: suspend () -> Boolean) {
        if (_cookCommandPending.value) return
        _cookCommandPending.value = true
        val seq = ++commandSeq
        viewModelScope.launch {
            val ok = repository.ensureConnected(timeoutMs = 20_000L) && command()
            if (!ok) {
                _cookCommandPending.value = false
                _controlError.value = repository.lastCommandError ?: failure
                return@launch
            }
            delay(COMMAND_PENDING_TIMEOUT_MS)
            if (seq == commandSeq) _cookCommandPending.value = false
        }
    }

    /** Set the target temperature, given in Celsius (dialogs validate and convert). */
    fun updateTempC(targetC: Float) {
        viewModelScope.launch {
            val ok = repository.ensureConnected(timeoutMs = 20_000L) && repository.setTargetTemp(targetC)
            if (!ok) _controlError.value = repository.lastCommandError ?: "Failed to update temperature — check connection."
        }
    }

    /** Set the remaining cook time. */
    fun updateTimer(hours: Int, minutes: Int) {
        val totalSeconds = (hours.coerceAtLeast(0) * 3600) + (minutes.coerceAtLeast(0) * 60)
        if (totalSeconds <= 0) { _controlError.value = "Enter a time greater than zero."; return }
        viewModelScope.launch {
            val ok = repository.ensureConnected(timeoutMs = 20_000L) && repository.setTimer(totalSeconds)
            if (!ok) _controlError.value = repository.lastCommandError ?: "The cooker didn't confirm the new timer. Check it on the device."
        }
    }

    fun dismissControlError() { _controlError.value = null }

    // ── Device scan ───────────────────────────────────────────────────────────

    fun scanForDevice() {
        viewModelScope.launch {
            _isScanning.value = true
            _scannedIp.value = null
            val ip = repository.discoverDevice()
            _isScanning.value = false
            if (ip != null) { settings.setLocalWifiIp(ip); _scannedIp.value = ip }
        }
    }

    fun setConnectionMode(mode: ConnectionMode) {
        viewModelScope.launch { settings.setConnectionMode(mode) }
    }

    // ── Settings ──────────────────────────────────────────────────────────────

    fun saveLocalSettings(ip: String, pollMs: Long) {
        viewModelScope.launch {
            settings.setLocalWifiIp(ip.trim())
            settings.setLocalPollMs(pollMs.coerceAtLeast(1_000L))
        }
    }

    fun saveCloudSettings(email: String, password: String, pollMs: Long) {
        viewModelScope.launch {
            settings.setCloudEmail(email.trim())
            if (password.isNotBlank()) secureKeyManager.saveKey(AnovaRepository.KEY_CLOUD_PASSWORD, password)
            settings.setRemotePollMs(pollMs.coerceAtLeast(10_000L))
        }
    }

    // ── Thresholds ────────────────────────────────────────────────────────────

    fun acknowledgeAlerts() = alarms.acknowledge()
    fun snoozeAlerts() = alarms.snooze()

    /** Save thresholds given in the display unit. */
    fun updateThresholds(t: ThresholdSettings) {
        val celsius = useCelsius.value
        alarms.update(if (celsius) t else t.copy(
            minTemp = if (t.minTemp > 0f) Temperatures.fToC(t.minTemp) else 0f,
            maxTemp = Temperatures.fToC(t.maxTemp)
        ))
    }

}
