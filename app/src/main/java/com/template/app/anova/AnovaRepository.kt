package com.template.app.anova

import android.content.Context
import android.content.Intent
import com.template.app.anova.cloud.AccessTokenStatus
import com.template.app.anova.cloud.AnovaAccessToken
import com.template.app.anova.cloud.AnovaCloudTransport
import com.template.app.anova.cloud.AnovaFirebaseAuth
import com.template.app.anova.cloud.AuthStatus
import com.template.app.history.TemperatureReading
import com.template.app.history.TemperatureReadingDao
import com.template.app.logging.AppLogger
import com.template.app.notifications.AnovaAlertManager
import com.template.app.security.SecureKeyManager
import com.template.app.service.AnovaMonitorService
import com.template.app.widget.AnovaWidgetReceiver
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import androidx.glance.appwidget.updateAll
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "AnovaRepo"
private const val AUTO_WIFI_TIMEOUT_MS = 6_000L
/** A start/stop from this app within this window is the user's own, not news to report. */
private const val OWN_COMMAND_WINDOW_MS = 2 * 60_000L

enum class ActiveTransport { BLUETOOTH, LOCAL_WIFI, CLOUD, NONE }

@Singleton
class AnovaRepository @Inject constructor(
    val bleTransport: AnovaBluetoothManager,
    val wifiTransport: AnovaWifiTransport,
    val cloudTransport: AnovaCloudTransport,
    private val settings: AnovaSettings,
    private val readingDao: TemperatureReadingDao,
    private val secureKeyManager: SecureKeyManager,
    private val alertManager: AnovaAlertManager,
    private val firebaseAuth: AnovaFirebaseAuth,
    val accessToken: AnovaAccessToken,
    private val temperatureAlarms: TemperatureAlarms,
    private val guard: CookGuard,
    @ApplicationContext private val context: Context
) {
    companion object {
        const val KEY_CLOUD_PASSWORD = "anova_cloud_password"
    }

    private val _deviceState = MutableStateFlow(AnovaDeviceState())
    val deviceState: StateFlow<AnovaDeviceState> = _deviceState.asStateFlow()

    private val _activeTransport = MutableStateFlow(ActiveTransport.NONE)
    val activeTransport: StateFlow<ActiveTransport> = _activeTransport.asStateFlow()

    private var pollingJob: Job? = null
    /** The in-flight connect() (may include a Wi-Fi scan). Cancelled by disconnect(). */
    private var connectJob: Job? = null
    private var currentPollIntervalMs = AnovaSettings.DEFAULT_REMOTE_POLL_MS
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Event-alert state
    private var prevStatus = AnovaStatus.UNKNOWN
    @Volatile private var lastHistorySampleMs = 0L
    /** When this app last asked the cooker to stop — so a manual stop isn't reported as "finished". */
    @Volatile private var userStopAtMs = 0L
    /** When this app last started a cook — so its own start isn't reported as "started remotely". */
    @Volatile private var userStartAtMs = 0L
    /** When this app last changed a cook's temperature/timer (may restart it under the hood). */
    @Volatile private var userChangeAtMs = 0L
    /** Target (in °C) whose "reached" alert was already posted this cook; null = not yet. */
    @Volatile private var targetReachedForC: Float? = null
    /** Serialises state application: pushes and polls can arrive on different threads. */
    private val stateLock = Any()
    /** Display preference, cached for notifications/widget formatting. */
    /** User's display-unit preference (mirrors settings), for non-Compose consumers like the widget. */
    @Volatile var preferCelsius = true
        private set
    /** Last values pushed to the widget, to avoid redrawing it on every state push. */
    @Volatile private var lastWidgetKey: String? = null

    init {
        observeTransport(bleTransport, ActiveTransport.BLUETOOTH)
        observeTransport(wifiTransport, ActiveTransport.LOCAL_WIFI)
        observeTransport(cloudTransport, ActiveTransport.CLOUD)
        observeCloudErrors()
        observeCloudPushes()
        observeAuthExpiry()
        attachGuard()
        scope.launch { settings.tempUnitCelsius.collect { preferCelsius = it } }
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Connect with the saved settings. [remember] = the user asked to be connected, so the app
     * reconnects after a reboot or relaunch; background work (scheduled commands, notification
     * actions) connects without changing that choice.
     */
    fun connect(remember: Boolean = true) {
        // Repeated taps / service restarts must not start parallel scans or sockets.
        if (connectJob?.isActive == true) {
            AppLogger.d(TAG, "connect() ignored — already connecting")
            // A background connect may be in flight; the user's wish to stay connected counts.
            if (remember) scope.launch { settings.setAutoReconnectOnBoot(true) }
            return
        }
        // Go foreground first: a Wi-Fi scan or token refresh can take a while, and the
        // process must not be frozen or killed meanwhile.
        startService()
        connectJob = scope.launch {
            _deviceState.update { it.copy(connectionError = null) }
            val mode     = settings.connectionMode.first()
            val ip       = settings.localWifiIp.first()
            val email    = settings.cloudEmail.first()
            val password = secureKeyManager.getKey(KEY_CLOUD_PASSWORD) ?: ""
            val localMs  = settings.localPollMs.first()
            val remoteMs = settings.remotePollMs.first()

            if (remember) settings.setAutoReconnectOnBoot(true)
            when (mode) {
                ConnectionMode.BLUETOOTH  -> { currentPollIntervalMs = localMs; _activeTransport.value = ActiveTransport.BLUETOOTH; bleTransport.connect() }
                ConnectionMode.LOCAL_WIFI -> connectWifi(ip, localMs)
                ConnectionMode.CLOUD      -> connectCloud(email, password, remoteMs)
                ConnectionMode.AUTO       -> connectAuto(ip, email, password, localMs, remoteMs)
            }
        }
    }

    /**
     * "Try now" from the screen: connect if nothing is connected, otherwise cut the cloud
     * link's retry wait short (or reopen a silent socket). Doesn't change the saved choice.
     */
    fun retryNow() {
        when {
            _deviceState.value.connectionState == ConnectionState.DISCONNECTED -> connect(remember = false)
            _activeTransport.value == ActiveTransport.CLOUD -> cloudTransport.forceReconnect()
        }
    }

    /**
     * Drop every connection. [forget] = the user disconnected, so don't reconnect on the next
     * launch or reboot; a reconnect (new credentials) passes false.
     */
    fun disconnect(forget: Boolean = true) {
        connectJob?.cancel()
        connectJob = null
        if (forget) {
            scope.launch { settings.setAutoReconnectOnBoot(false) }
            guard.onUserDisconnect()   // the user turned monitoring off on purpose
        }
        stopPolling()
        _activeTransport.value = ActiveTransport.NONE   // first, so late pushes are ignored
        bleTransport.disconnect()
        wifiTransport.disconnect()
        cloudTransport.disconnect()
        clearCookTracking()
        temperatureAlarms.onConnectionLost()
        // Blank the readings: nothing on screen or in the widget should look live now.
        _deviceState.update {
            it.copy(connectionState = ConnectionState.DISCONNECTED, currentTemp = null, targetTemp = null,
                timerMinutes = null, status = AnovaStatus.UNKNOWN, deviceOnline = null)
        }
        prevStatus = AnovaStatus.UNKNOWN
        alertManager.cancelCookNotification()
        alertManager.cancel(AnovaAlertManager.NOTIFICATION_ID_OFFLINE)
        updateWidget()
        stopService()
    }

    /** Forget per-cook alert bookkeeping (connection gone: the next cook state starts fresh). */
    private fun clearCookTracking() {
        targetReachedForC = null
    }

    fun setGoogleToken(token: String) = cloudTransport.setGoogleIdToken(token)
    fun useGoogleSsoSession()          = cloudTransport.useGoogleSsoSession()
    suspend fun discoverDevice(): String? = wifiTransport.discoverDevice()

    // ── Control ───────────────────────────────────────────────────────────────
    // All temperatures are Celsius. Control always goes through the cloud transport — the
    // local BLE/Wi-Fi transports are read-only in this app.

    /** Why the last control command failed, in user terms (null = unknown / generic). */
    val lastCommandError: String? get() = cloudTransport.lastCommandError

    /** Start a cook at [targetC] (null = current setpoint), with an optional timer. */
    suspend fun startCook(targetC: Float? = null, timerSeconds: Int? = null): Boolean {
        userStartAtMs = System.currentTimeMillis()
        return cloudTransport.startCook(targetC, timerSeconds)
    }

    suspend fun stopCook(): Boolean {
        // Do NOT optimistically update status here — ws.send() only confirms the message
        // was enqueued in OkHttp's buffer, not that the device received or acted on it.
        // The real status change arrives via EVENT_APC_STATE push from the cloud.
        userStopAtMs = System.currentTimeMillis()
        guard.onUserStop()
        return cloudTransport.stopCook()
    }

    suspend fun setTargetTemp(targetC: Float): Boolean {
        userChangeAtMs = System.currentTimeMillis()
        return cloudTransport.setTargetTemp(targetC)
    }

    /** Set the timer so [seconds] remain from now. */
    suspend fun setTimer(seconds: Int): Boolean {
        userChangeAtMs = System.currentTimeMillis()
        return cloudTransport.setTimer(seconds)
    }

    /** Add 1 hour to the remaining time (or start a 1-hour timer if none is set). */
    suspend fun addHour(): Boolean {
        userChangeAtMs = System.currentTimeMillis()
        return cloudTransport.addTime(3600)
    }

    /**
     * Make sure there is a live connection, connecting if needed. Used by work that runs
     * without the UI (scheduled cooks, notification actions) when the process may have been
     * restarted and is not connected yet. Returns false if not connected within [timeoutMs].
     */
    suspend fun ensureConnected(timeoutMs: Long = 60_000L): Boolean = withTimeoutOrNull(timeoutMs) {
        // Commands always go through the cloud transport, so "connected" must mean the cloud
        // is connected — not just the aggregate state, which can be CONNECTED via local
        // Wi-Fi/BLE (AUTO mode with a saved IP, or BLE mode) while the cloud socket is down.
        if (cloudTransport.connectionState.value == ConnectionState.CONNECTED) return@withTimeoutOrNull true
        if (_deviceState.value.connectionState == ConnectionState.DISCONNECTED) connect(remember = false)
        // A background retry may be waiting out a long backoff — someone needs control now.
        cloudTransport.reconnectIfWaiting()
        _deviceState.first { it.connectionState == ConnectionState.CONNECTED }
        if (_activeTransport.value != ActiveTransport.CLOUD &&
            cloudTransport.connectionState.value == ConnectionState.DISCONNECTED) {
            openCloudForControl()
        }
        cloudTransport.connectionState.first { it == ConnectionState.CONNECTED }
        true
    } ?: false

    /**
     * Opens the cloud socket alongside an active local transport, for sending commands. Its
     * state pushes are ignored while the local transport is the active one (see
     * observeTransport), so the displayed state keeps coming from the local link.
     */
    private suspend fun openCloudForControl() {
        val email = settings.cloudEmail.first()
        AppLogger.i(TAG, "Local transport active — opening cloud connection for control")
        if (email.isBlank()) {
            cloudTransport.useGoogleSsoSession()
        } else {
            cloudTransport.setCredentials(email, secureKeyManager.getKey(KEY_CLOUD_PASSWORD) ?: "")
        }
        cloudTransport.connect()
    }

    // ── Cook guard ────────────────────────────────────────────────────────────

    private fun attachGuard() {
        val repo = this
        guard.attach(object : CookGuard.Controller {
            override val deviceState: StateFlow<AnovaDeviceState> get() = repo.deviceState
            override val lastCommandError: String? get() = repo.lastCommandError
            override val userStopAtMs: Long get() = repo.userStopAtMs
            override val changeInFlight: Boolean
                get() = cloudTransport.restartInProgress ||
                    System.currentTimeMillis() - userChangeAtMs < OWN_COMMAND_WINDOW_MS
            override suspend fun resumeCook(targetC: Float, timerSeconds: Int?, stillWanted: () -> Boolean): Boolean =
                ensureConnected(timeoutMs = 20_000L) && stillWanted() && startCook(targetC, timerSeconds)
            override fun forceReconnect() = cloudTransport.forceReconnect()
            override fun ensureMonitoring() {
                scope.launch {
                    if (_deviceState.value.connectionState == ConnectionState.DISCONNECTED &&
                        settings.autoReconnectOnBoot.first()) {
                        AppLogger.i(TAG, "Guarded cook but not connected — reconnecting")
                        connect(remember = false)
                    }
                }
            }
        })
        // Retry faster while a cook is being guarded; and an empty device list then means the
        // cooker is off, not that there's no cooker.
        cloudTransport.persistentRetryMs = { if (guard.status.value.active) 2 * 60_000L else 5 * 60_000L }
        cloudTransport.keepTryingWithoutDevices = { guard.status.value.active }
        scope.launch {
            cloudTransport.outage.collect { outage ->
                if (_activeTransport.value == ActiveTransport.CLOUD && outage) {
                    guard.onConnection(cloudTransport.connectionState.value, true)
                }
            }
        }
    }

    // ── Connection helpers ────────────────────────────────────────────────────

    private suspend fun connectWifi(ip: String, localMs: Long) {
        currentPollIntervalMs = localMs
        val resolvedIp = if (ip.isBlank()) {
            _deviceState.update { it.copy(connectionState = ConnectionState.SCANNING) }
            val found = wifiTransport.discoverDevice()
            if (found == null) {
                _deviceState.update { it.copy(connectionState = ConnectionState.DISCONNECTED, connectionError = "No Anova device found on this network.") }
                return
            }
            settings.setLocalWifiIp(found); found
        } else ip
        _activeTransport.value = ActiveTransport.LOCAL_WIFI
        wifiTransport.connect(resolvedIp)
    }

    private fun connectCloud(email: String, password: String, remoteMs: Long) {
        currentPollIntervalMs = remoteMs
        _activeTransport.value = ActiveTransport.CLOUD
        cloudTransport.setCredentials(email, password)
        cloudTransport.connect()
    }

    private suspend fun connectAuto(ip: String, email: String, password: String, localMs: Long, remoteMs: Long) {
        // No saved local IP but a cloud account is configured: go straight to the cloud.
        // Scanning the whole subnet on every connect is slow and pointless for cloud-only
        // cookers (e.g. Precision Cooker 3.0). The Scan button still finds a local device.
        val hasCloudAccount = accessToken.isConfigured() || email.isNotBlank() ||
            firebaseAuth.authState.value.status != AuthStatus.SIGNED_OUT
        if (ip.isBlank() && hasCloudAccount) {
            AppLogger.i(TAG, "AUTO: no saved local IP, cloud account present — connecting via cloud")
            switchToCloud(email, password, remoteMs)
            return
        }

        val resolvedIp = if (ip.isBlank()) {
            _deviceState.update { it.copy(connectionState = ConnectionState.SCANNING) }
            val found = wifiTransport.discoverDevice()
            if (found != null) settings.setLocalWifiIp(found)
            found
        } else ip

        if (resolvedIp.isNullOrBlank()) {
            AppLogger.i(TAG, "AUTO: no local device, falling back to cloud")
            switchToCloud(email, password, remoteMs)
            return
        }

        currentPollIntervalMs = localMs
        _activeTransport.value = ActiveTransport.LOCAL_WIFI
        wifiTransport.connect(resolvedIp)

        val connected = withTimeoutOrNull(AUTO_WIFI_TIMEOUT_MS) {
            wifiTransport.connectionState.first { it == ConnectionState.CONNECTED }
        }
        if (connected == null) {
            wifiTransport.disconnect()
            _activeTransport.value = ActiveTransport.NONE
            switchToCloud(email, password, remoteMs)
        }
    }

    private fun switchToCloud(email: String, password: String, remoteMs: Long) {
        if (email.isBlank()) {
            // Try stored session (Anova JWT / Google SSO)
            currentPollIntervalMs = remoteMs
            _activeTransport.value = ActiveTransport.CLOUD
            cloudTransport.useGoogleSsoSession()
            cloudTransport.connect()
            return
        }
        currentPollIntervalMs = remoteMs
        _activeTransport.value = ActiveTransport.CLOUD
        cloudTransport.setCredentials(email, password)
        cloudTransport.connect()
    }

    // ── Transport observation ─────────────────────────────────────────────────

    private fun observeTransport(transport: AnovaTransport, type: ActiveTransport) {
        scope.launch {
            transport.connectionState.collect { state ->
                if (_activeTransport.value != type) return@collect
                AppLogger.d(TAG, "$type → $state")
                _deviceState.update { it.copy(connectionState = state) }
                when (state) {
                    ConnectionState.CONNECTED    -> {
                        _deviceState.update { it.copy(connectionError = null) }
                        purgeOldHistory()
                        startPolling()
                    }
                    ConnectionState.RECONNECTING -> {
                        // Lost connection but auto-retry is in progress. Keep the last readings
                        // on screen (the UI marks them stale via lastUpdated) — most drops last
                        // seconds and blanking everything looks like a failure. No offline
                        // notification yet.
                        stopPolling()
                        temperatureAlarms.onConnectionLost()
                    }
                    ConnectionState.DISCONNECTED -> {
                        stopPolling()
                        synchronized(stateLock) {
                            _deviceState.update { it.copy(currentTemp = null, targetTemp = null, timerMinutes = null, status = AnovaStatus.UNKNOWN, deviceOnline = null) }
                            prevStatus = AnovaStatus.UNKNOWN
                            clearCookTracking()
                        }
                        temperatureAlarms.onConnectionLost()
                        alertManager.cancelCookNotification()
                    }
                    else -> Unit
                }
                // The cook guard decides what a lost connection means (alarm during a cook).
                if (type == ActiveTransport.CLOUD || state == ConnectionState.CONNECTED) {
                    guard.onConnection(state, cloudTransport.outage.value)
                }
                updateWidget()
            }
        }
        scope.launch {
            transport.deviceName.collect { name ->
                if (_activeTransport.value == type) _deviceState.update { it.copy(deviceName = name) }
            }
        }
    }

    private fun observeCloudErrors() {
        scope.launch {
            cloudTransport.lastError.collect { error ->
                if (_activeTransport.value == ActiveTransport.CLOUD && error != null) {
                    _deviceState.update { it.copy(connectionError = error) }
                }
            }
        }
    }

    /**
     * When the stored sign-in is rejected (e.g. in the background, mid-cook), tell the user
     * clearly — otherwise the app just silently stops updating.
     */
    private fun observeAuthExpiry() {
        // Official API access token rejected: the app falls back to the account login (if any),
        // but the user should replace the token.
        scope.launch {
            accessToken.status.collect { st ->
                when (st) {
                    // One alert per token: a periodic retry of the same rejected token must
                    // not re-alert every hour.
                    AccessTokenStatus.REJECTED -> if (accessToken.claimRejectionAlert()) {
                        alertManager.postEventAlert(
                        "Anova access token rejected",
                        if (firebaseAuth.authState.value.status == AuthStatus.SIGNED_IN)
                            "Using your Anova account login for now. Create a new token in the Anova Oven app and paste it in Connection settings."
                        else
                            "Create a new token in the Anova Oven app (More → Developer) and paste it in Connection settings.",
                        AnovaAlertManager.NOTIFICATION_ID_AUTH
                        )
                    }
                    AccessTokenStatus.WORKING -> alertManager.cancel(AnovaAlertManager.NOTIFICATION_ID_AUTH)
                    else -> Unit
                }
            }
        }
        scope.launch {
            var prev = firebaseAuth.authState.value.status
            firebaseAuth.authState.collect { auth ->
                // With a working access token the account login is only a fallback — its
                // expiry is shown in Connection settings, not worth an alert.
                if (auth.status == AuthStatus.EXPIRED && prev == AuthStatus.SIGNED_IN && accessToken.usable() == null) {
                    alertManager.postEventAlert(
                        "Anova sign-in expired",
                        "Open the app and sign in again to keep monitoring your cooker.",
                        AnovaAlertManager.NOTIFICATION_ID_AUTH
                    )
                }
                if (auth.status == AuthStatus.SIGNED_IN) alertManager.cancel(AnovaAlertManager.NOTIFICATION_ID_AUTH)
                prev = auth.status
            }
        }
    }

    /** Observe real-time WebSocket pushes from the cloud transport. */
    private fun observeCloudPushes() {
        scope.launch {
            cloudTransport.rawStateFlow?.collect { raw ->
                if (_activeTransport.value == ActiveTransport.CLOUD) {
                    applyRawState(raw)
                }
            }
        }
    }

    // ── Polling ───────────────────────────────────────────────────────────────

    private fun startPolling() {
        pollingJob?.cancel()
        pollingJob = scope.launch {
            while (isActive) {
                poll()
                delay(currentPollIntervalMs)
            }
        }
    }

    private fun stopPolling() { pollingJob?.cancel(); pollingJob = null }

    private suspend fun poll() {
        val transport: AnovaTransport = when (_activeTransport.value) {
            ActiveTransport.BLUETOOTH  -> bleTransport
            ActiveTransport.LOCAL_WIFI -> wifiTransport
            ActiveTransport.CLOUD      -> cloudTransport
            ActiveTransport.NONE       -> return
        }
        try {
            val raw = transport.poll() ?: return
            applyRawState(raw)
        } catch (e: Exception) {
            AppLogger.e(TAG, "Poll error: ${e.message}")
        }
    }

    private fun applyRawState(raw: AnovaRawState) {
        synchronized(stateLock) { applyRawStateLocked(raw) }
    }

    private fun applyRawStateLocked(raw: AnovaRawState) {
        val prev = _deviceState.value
        // A pushed/polled state that arrives after a disconnect must not resurrect readings.
        if (_activeTransport.value == ActiveTransport.NONE) return
        // The cloud is changing a running cook by re-sending START (official API). The cloud
        // transport hides the brief idle itself; a local Wi-Fi/BLE link sees it raw.
        if (_activeTransport.value != ActiveTransport.CLOUD && cloudTransport.restartInProgress &&
            prev.status == AnovaStatus.RUNNING && raw.status != AnovaStatus.RUNNING) {
            AppLogger.d(TAG, "Ignoring transient ${raw.status} while the cloud changes the cook")
            return
        }
        _deviceState.update {
            it.copy(
                currentTemp  = raw.currentTemp,
                targetTemp   = raw.targetTemp,
                unit         = raw.unit,
                timerMinutes = raw.timerMinutes,
                status       = raw.status,
                deviceOnline = raw.deviceOnline,
                health       = raw.health,
                cloudUpdatedAtMs = raw.cloudUpdatedAtMs,
                lastUpdated  = raw.observedAtMs
            )
        }
        try {
            // While a cook is guarded — including after it stopped unexpectedly, or while it is
            // stopped and not yet confirmed — keep the low-temperature alarm armed: that's
            // exactly when the water cools.
            temperatureAlarms.onState(_deviceState.value,
                cookExpected = raw.status == AnovaStatus.RUNNING || guard.status.value.active)
        } catch (e: Exception) {
            AppLogger.e(TAG, "Alarm evaluation error: ${e.message}")
        }
        checkAlerts(prev, raw)
        guard.onState(_deviceState.value)
        maybeLogHistory(raw)
        updateCookNotification(raw)
        updateWidget()
    }

    private fun updateWidget() {
        val s = _deviceState.value
        val key = "${s.connectionState}|${s.status}|${s.deviceOnline}|${s.currentTemp?.let { "%.1f".format(it) }}|" +
            "${s.targetTemp}|${s.timerMinutes}|${s.unit}|$preferCelsius"
        if (key == lastWidgetKey) return
        lastWidgetKey = key
        scope.launch {
            try { AnovaWidgetReceiver().glanceAppWidget.updateAll(context) }
            catch (e: Exception) { AppLogger.w(TAG, "Widget update failed: ${e.message}") }
        }
    }

    /** Format a temperature (in [unit]) in the user's preferred unit, e.g. "62.5°C". */
    private fun fmtTemp(value: Float, unit: TempUnit): String {
        val to = if (preferCelsius) TempUnit.CELSIUS else TempUnit.FAHRENHEIT
        return "%.1f%s".format(Temperatures.convert(value, unit, to), to.symbol)
    }

    // ── Alerts ────────────────────────────────────────────────────────────────

    private fun checkAlerts(prev: AnovaDeviceState, raw: AnovaRawState) {
        raw.currentTemp ?: return
        val now = System.currentTimeMillis()
        // A cook was being guarded: a RUNNING state now is that cook continuing (a blip, a
        // resume), not news. Stops, finishes, offline and lost-connection alarms are the
        // cook guard's job (see CookGuard).
        val guardedCook = guard.status.value.active

        // Min/max threshold alarms are handled by TemperatureAlarms. Here: event alerts.

        if (prev.status == AnovaStatus.RUNNING && raw.status == AnovaStatus.STOPPED) {
            alertManager.cancelCookNotification()
            targetReachedForC = null
        }

        // A new cook: earlier "finished"/"target reached" alerts are about the last one.
        if (prev.status != AnovaStatus.RUNNING && raw.status == AnovaStatus.RUNNING) {
            alertManager.cancel(AnovaAlertManager.NOTIFICATION_ID_COOK_DONE)
            alertManager.cancel(AnovaAlertManager.NOTIFICATION_ID_TEMP_TARGET)
            targetReachedForC = null
        }

        // Cook started remotely: a genuine idle → running transition. We require the last
        // *observed device* status to be STOPPED (not UNKNOWN/RUNNING) so this does not fire
        // on the first reading or when a still-running cook reappears after a reconnect.
        // Starts from this app (button, preset, schedule) are not news.
        if (prev.status != AnovaStatus.RUNNING && raw.status == AnovaStatus.RUNNING && prevStatus == AnovaStatus.STOPPED &&
            now - userStartAtMs > OWN_COMMAND_WINDOW_MS && now - userChangeAtMs > OWN_COMMAND_WINDOW_MS &&
            !guardedCook) {
            checkAlert(settings.alertCookStarted) {
                alertManager.postEventAlert("Cook started", "Your Anova device started a cook.", AnovaAlertManager.NOTIFICATION_ID_COOK_START)
            }
        }

        // Temperature reached target (while cooking) — once per cook and target, so water
        // hovering around the setpoint doesn't re-alert.
        val target = raw.targetTemp
        if (raw.status == AnovaStatus.RUNNING && target != null && prev.currentTemp != null) {
            val targetC = Temperatures.toCelsius(target, raw.unit)
            val latched = targetReachedForC
            if (latched != null && kotlin.math.abs(latched - targetC) >= 0.05f) targetReachedForC = null
            val reachedNow = raw.currentTemp >= target - 0.3f
            val wasBelow = Temperatures.convert(prev.currentTemp, prev.unit, raw.unit) < target - 0.3f
            if (wasBelow && reachedNow && targetReachedForC == null) {
                targetReachedForC = targetC
                checkAlert(settings.alertTempTarget) {
                    alertManager.postEventAlert(
                        "Target temp ${fmtTemp(target, raw.unit)} reached",
                        "Water is up to temperature.",
                        AnovaAlertManager.NOTIFICATION_ID_TEMP_TARGET
                    )
                }
            } else if (reachedNow && targetReachedForC == null && !wasBelow) {
                // Already at temperature when first seen (e.g. after a reconnect): nothing to
                // announce, but don't announce it later on a small dip and recovery either.
                targetReachedForC = targetC
            }
        }

        prevStatus = raw.status
    }

    private fun checkAlert(settingFlow: kotlinx.coroutines.flow.Flow<Boolean>, action: () -> Unit) {
        scope.launch {
            if (settingFlow.first()) action()
        }
    }

    /** The live cook notification for [state], in the user's preferred unit. */
    fun buildCookNotification(state: AnovaDeviceState = _deviceState.value): android.app.Notification {
        val to = if (preferCelsius) TempUnit.CELSIUS else TempUnit.FAHRENHEIT
        return alertManager.buildCookNotification(
            state.currentTemp?.let { Temperatures.convert(it, state.unit, to) },
            state.targetTemp?.let { Temperatures.convert(it, state.unit, to) },
            state.timerMinutes, to.symbol
        )
    }

    private fun updateCookNotification(raw: AnovaRawState) {
        if (raw.status == AnovaStatus.RUNNING) {
            val to = if (preferCelsius) TempUnit.CELSIUS else TempUnit.FAHRENHEIT
            alertManager.updateCookNotification(
                raw.currentTemp?.let { Temperatures.convert(it, raw.unit, to) },
                raw.targetTemp?.let { Temperatures.convert(it, raw.unit, to) },
                raw.timerMinutes, to.symbol
            )
        }
    }

    // ── History ───────────────────────────────────────────────────────────────

    @Volatile private var historySampleMs = AnovaSettings.DEFAULT_HISTORY_SAMPLE_MS
    init { scope.launch { settings.historySampleMs.collect { historySampleMs = it } } }

    private fun maybeLogHistory(raw: AnovaRawState) {
        val temp = raw.currentTemp ?: return
        val now = System.currentTimeMillis()
        // Decide synchronously: pushes can arrive back-to-back, and checking inside a
        // launched coroutine let several of them through, writing duplicate samples.
        synchronized(this) {
            if (now - lastHistorySampleMs < historySampleMs) return
            lastHistorySampleMs = now
        }
        scope.launch {
            try {
                readingDao.insert(
                    TemperatureReading(
                        timestamp    = now,
                        temperature  = temp,
                        unit         = if (raw.unit == TempUnit.FAHRENHEIT) "F" else "C",
                        status       = raw.status.name.lowercase(),
                        timerMinutes = raw.timerMinutes,
                        targetTemp   = raw.targetTemp
                    )
                )
            } catch (e: Exception) {
                AppLogger.e(TAG, "History write failed: ${e.message}")
            }
        }
    }

    private suspend fun purgeOldHistory() {
        try {
            val retentionDays = settings.historyRetentionDays.first()
            val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(retentionDays.toLong())
            readingDao.deleteOlderThan(cutoff)
        } catch (e: Exception) {
            AppLogger.e(TAG, "History purge error: ${e.message}")
        }
    }

    // ── Foreground service ────────────────────────────────────────────────────

    private fun startService() {
        try {
            val intent = Intent(context, AnovaMonitorService::class.java)
            context.startForegroundService(intent)
        } catch (e: Exception) {
            // Expected on Android 12+ when app is in background; connection still works without it.
            AppLogger.d(TAG, "Could not start foreground service: ${e.message}")
        }
    }

    private fun stopService() {
        try {
            context.stopService(Intent(context, AnovaMonitorService::class.java))
        } catch (e: Exception) {
            AppLogger.w(TAG, "Could not stop service: ${e.message}")
        }
    }
}
