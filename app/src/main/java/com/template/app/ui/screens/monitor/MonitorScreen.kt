package com.template.app.ui.screens.monitor

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import androidx.hilt.navigation.compose.hiltViewModel
import com.template.app.anova.AnovaDeviceState
import com.template.app.anova.AnovaStatus
import com.template.app.anova.ConnectionMode
import com.template.app.anova.ConnectionState
import com.template.app.anova.CookGuard
import com.template.app.anova.GuardRules
import com.template.app.anova.TempUnit
import com.template.app.anova.Temperatures
import com.template.app.anova.cloud.AccessTokenStatus
import com.template.app.anova.cloud.AuthStatus
import com.template.app.anova.cloud.CloudAuthMode
import com.template.app.presets.Preset
import com.template.app.presets.PresetsSheet
import com.template.app.presets.PresetsViewModel
import com.template.app.security.BiometricHelper
import com.template.app.ui.theme.Night
import com.template.app.ui.theme.NightPanel
import com.template.app.ui.theme.NightPrimaryButton
import com.template.app.ui.theme.NightSecondaryButton
import com.template.app.ui.theme.NightStatus
import com.template.app.ui.theme.NightSystemBars
import com.template.app.ui.theme.NightTile
import com.template.app.ui.theme.VSpace
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** What the main screen is showing — one at a time, so it never gets crowded. */
private enum class Phase { SIGN_IN, DISCONNECTED, CONNECTING, RECONNECTING, COOKER_OFFLINE, COOKING, READY }

@Composable
fun MonitorScreen(
    onOpenSettings: () -> Unit = {},
    onOpenHistory: () -> Unit = {},
    onOpenSchedule: () -> Unit = {},
    vm: AnovaViewModel = hiltViewModel(),
    presetsVm: PresetsViewModel = hiltViewModel()
) {
    val state          by vm.displayDeviceState.collectAsState()
    val thresholds     by vm.thresholds.collectAsState()
    val useCelsius     by vm.useCelsius.collectAsState()
    val mode           by vm.connectionMode.collectAsState()
    val localIp        by vm.localWifiIp.collectAsState()
    val cloudEmail     by vm.cloudEmail.collectAsState()
    val localPollMs    by vm.localPollMs.collectAsState()
    val remotePollMs   by vm.remotePollMs.collectAsState()
    val isScanning     by vm.isScanning.collectAsState()
    val scannedIp      by vm.scannedIp.collectAsState()
    val controlError         by vm.controlError.collectAsState()
    val cookCommandPending   by vm.cookCommandPending.collectAsState()
    val activeAlerts         by vm.activeAlerts.collectAsState()
    val authState            by vm.authState.collectAsState()
    val accessTokenStatus    by vm.accessTokenStatus.collectAsState()
    val cloudAuthMode        by vm.cloudAuthMode.collectAsState()
    val guardStatus          by vm.guardStatus.collectAsState()
    val presets              by presetsVm.presets.collectAsState()
    val notReady             by vm.readiness.failing.collectAsState()
    val guardActive = guardStatus.active

    val coroutineScope = rememberCoroutineScope()

    var showThresholdDialog    by remember { mutableStateOf(false) }
    var showConnectionSettings by remember { mutableStateOf(false) }
    var showTempSheet          by remember { mutableStateOf(false) }
    var showTimerSheet         by remember { mutableStateOf(false) }
    var showStartSheet         by remember { mutableStateOf(false) }
    var showTempEditDialog     by remember { mutableStateOf(false) }
    var showTimerEditDialog    by remember { mutableStateOf(false) }
    var showDisconnectConfirm  by remember { mutableStateOf(false) }
    var showPresetsSheet       by remember { mutableStateOf(false) }
    var selectedPresetId       by remember { mutableStateOf<Long?>(null) }
    val context = LocalContext.current
    val is24h = android.text.format.DateFormat.is24HourFormat(context)
    var googleAuthSession      by remember { mutableStateOf<Pair<String, String>?>(null) }
    var isLoadingGoogleAuth    by remember { mutableStateOf(false) }
    var googleAuthError        by remember { mutableStateOf<String?>(null) }

    NightSystemBars()

    fun launchGoogleSignIn() {
        showConnectionSettings = false
        googleAuthError = null
        googleAuthSession = vm.createGoogleAuthSession()
    }

    fun onGoogleAuthRedirect(redirectUrl: String, sessionId: String) {
        googleAuthSession = null
        isLoadingGoogleAuth = true
        coroutineScope.launch {
            val result = vm.signInWithGoogleRedirect(redirectUrl, sessionId)
            isLoadingGoogleAuth = false
            if (result == null) googleAuthError = vm.lastSignInError
                ?: "Google Sign-In failed — could not exchange credentials."
        }
    }

    val blePermissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted -> if (granted.values.all { it }) vm.connect() }

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    fun onConnectClicked() {
        if (mode == ConnectionMode.BLUETOOTH) permissionLauncher.launch(blePermissions)
        else vm.connect()
    }

    val isConnected = state.connectionState == ConnectionState.CONNECTED
    val usesCloud = mode == ConnectionMode.CLOUD || mode == ConnectionMode.AUTO
    // Show the sign-in prompt when the cloud is needed and there is no usable session
    // (email/password users are re-signed-in automatically, so they don't need it).
    // A saved access token (official API) needs no sign-in at all.
    val hasUsableToken = accessTokenStatus == AccessTokenStatus.SAVED || accessTokenStatus == AccessTokenStatus.WORKING
    val needsSignIn = usesCloud && !isConnected && cloudEmail.isBlank() && !hasUsableToken &&
        authState.status != AuthStatus.SIGNED_IN
    val isRunning = state.status == AnovaStatus.RUNNING
    // The cooker itself is off the cloud (socket fine): commands would go nowhere.
    val cookerOffline = isConnected && state.deviceOnline == false

    val phase = when {
        needsSignIn -> Phase.SIGN_IN
        state.connectionState == ConnectionState.DISCONNECTED -> Phase.DISCONNECTED
        state.connectionState == ConnectionState.SCANNING ||
            state.connectionState == ConnectionState.CONNECTING -> Phase.CONNECTING
        state.connectionState == ConnectionState.RECONNECTING -> Phase.RECONNECTING
        cookerOffline -> Phase.COOKER_OFFLINE
        // Connected, but the cooker hasn't reported yet: don't offer Start on a guess.
        state.status == AnovaStatus.UNKNOWN && state.currentTemp == null -> Phase.CONNECTING
        isRunning -> Phase.COOKING
        else -> Phase.READY
    }
    val now = rememberNow(15_000L)
    val sym = state.unit.symbol
    fun deg(v: Float) = "%.1f°".format(v)
    fun degC(c: Float) = deg(Temperatures.fromCelsius(c, useCelsius))

    // Alarms are drawn above every screen by [AlarmHost] (MainActivity).
    Box(Modifier.fillMaxSize().background(Night.Bg)) {
        run {
            Column(Modifier.fillMaxSize()) {
                // ── Top row: status, menu ────────────────────────────────────
                val acknowledgedAlarm = PRIORITY_FOR_STATUS.firstOrNull { it in guardStatus.alarms }
                val (statusLabel, statusColor, hollow) = when {
                    acknowledgedAlarm != null -> Triple(alarmShortLabel(acknowledgedAlarm), Night.Danger, false)
                    else -> when (phase) {
                        Phase.SIGN_IN -> Triple("Not signed in", Night.TextFaint, true)
                        Phase.DISCONNECTED -> Triple("Not connected", Night.TextFaint, true)
                        Phase.CONNECTING -> Triple(when (state.connectionState) {
                            ConnectionState.SCANNING -> "Looking for your cooker"
                            ConnectionState.CONNECTED -> "Waiting for the cooker"
                            else -> "Connecting"
                        }, Night.TextDim, true)
                        Phase.RECONNECTING -> Triple("Reconnecting", Night.Warn, false)
                        Phase.COOKER_OFFLINE -> Triple("Cooker offline", Night.Danger, false)
                        Phase.COOKING -> Triple(cookingLabel(state), Night.Accent, false)
                        Phase.READY -> Triple("Ready", Night.TextDim, true)
                    }
                }
                Row(
                    Modifier.fillMaxWidth().statusBarsPadding().padding(start = 24.dp, end = 8.dp, top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.weight(1f)) { NightStatus(statusLabel, statusColor, hollow) }
                    MainMenu(
                        connected = state.connectionState != ConnectionState.DISCONNECTED,
                        onHistory = onOpenHistory, onSchedule = onOpenSchedule, onSettings = onOpenSettings,
                        onPresets = { showPresetsSheet = true },
                        onAlerts = { showThresholdDialog = true },
                        onConnection = { showConnectionSettings = true },
                        onDisconnect = { showDisconnectConfirm = true }
                    )
                }

                // ── The reading, and one plain sentence ──────────────────────
                Column(
                    Modifier.weight(1f).fillMaxWidth().padding(horizontal = 28.dp),
                    verticalArrangement = Arrangement.Center
                ) {
                    val live = phase == Phase.COOKING || phase == Phase.READY
                    BigReading(
                        text = state.currentTemp?.let { deg(it) } ?: "––",
                        dim = !live || phase == Phase.READY,
                        caption = "Water · $sym"
                    )
                    VSpace(14.dp)
                    val sentence = when {
                        acknowledgedAlarm == CookGuard.Alarm.STOPPED ->
                            "Your cook stopped unexpectedly. Resume it, or stop protecting it."
                        acknowledgedAlarm != null ->
                            "You've acknowledged the alarm. It will ring again if things get worse."
                        else -> when (phase) {
                            Phase.SIGN_IN -> "Connect to your Anova to see the water temperature."
                            Phase.DISCONNECTED -> state.connectionError ?: "Not connected to your cooker."
                            Phase.CONNECTING -> "One moment…"
                            Phase.RECONNECTING -> "Lost the link for a moment. Trying again — your cooker keeps cooking on its own."
                            Phase.COOKER_OFFLINE -> "Your cooker is off the network — check its power and Wi-Fi. Controls are paused until it's back."
                            Phase.COOKING -> cookingSentence(state, now, is24h)
                            Phase.READY -> state.targetTemp?.let { "Idle. Last set to ${deg(it)}." } ?: "Idle and ready."
                        }
                    }
                    Text(sentence, fontSize = 21.sp, lineHeight = 30.sp, color = Night.TextSoft)
                    staleNote(state, phase, now)?.let {
                        VSpace(6.dp)
                        Text(it, fontSize = 15.sp, color = Night.Warn)
                    }
                    protectionLine(guardStatus, useCelsius, now)?.let { (text, warn) ->
                        VSpace(16.dp)
                        Text(text, fontSize = 15.sp, color = if (warn) Night.Warn else Night.Safe,
                            fontWeight = FontWeight.Medium)
                    }
                    // A setting the guard needs is off (Android can reset one on an app update):
                    // say so where it's seen, one tap to the setting.
                    notReady.firstOrNull()?.takeIf { guardActive }?.let { check ->
                        VSpace(10.dp)
                        Text(
                            "Not fully protected: ${check.problem.replaceFirstChar { it.lowercase() }}" +
                                (if (notReady.size > 1) " (+${notReady.size - 1} more)" else "") + " — tap to fix",
                            fontSize = 15.sp, lineHeight = 21.sp, color = Night.Warn, fontWeight = FontWeight.Medium,
                            modifier = Modifier.clickable(onClickLabel = "Open the setting") {
                                vm.readiness.fixIntent(check)?.let { runCatching { context.startActivity(it) } }
                                    ?: onOpenSettings()
                            }
                        )
                    }
                    if (accessTokenStatus == AccessTokenStatus.REJECTED && usesCloud) {
                        VSpace(10.dp)
                        Text("Your access token was rejected — using the account sign-in instead.",
                            fontSize = 14.sp, color = Night.Warn)
                    }
                }

                // ── The one panel of actions ─────────────────────────────────
                NightPanel {
                    if (acknowledgedAlarm == CookGuard.Alarm.STOPPED) {
                        NightPrimaryButton("Resume cook", onClick = { vm.resumeGuardedCook() })
                    }
                    when (phase) {
                        Phase.SIGN_IN -> SignInPanel(
                            expired = authState.status == AuthStatus.EXPIRED,
                            email = authState.email,
                            onSignIn = ::launchGoogleSignIn,
                            onOtherOptions = { showConnectionSettings = true }
                        )
                        Phase.DISCONNECTED -> {
                            NightPrimaryButton("Connect", onClick = ::onConnectClicked)
                            NightSecondaryButton("Connection settings", { showConnectionSettings = true }, Modifier.fillMaxWidth())
                            accountLine(usesCloud, cloudAuthMode, hasUsableToken, accessTokenStatus, authState.status, authState.email, cloudEmail)
                                ?.let { Text(it, fontSize = 13.sp, color = Night.TextFaint, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center) }
                        }
                        Phase.CONNECTING -> NightSecondaryButton(
                            "Cancel",
                            // Cancelling is harmless — unless a cook is being guarded: that turns
                            // its protection off, so it's confirmed like a disconnect.
                            { if (guardActive) showDisconnectConfirm = true else vm.disconnect() },
                            Modifier.fillMaxWidth()
                        )
                        Phase.RECONNECTING, Phase.COOKER_OFFLINE -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            NightTile("Try now", { Icon(Icons.Default.Refresh, null) }, onClick = { vm.retryConnection() })
                            NightTile("Connection", { Icon(Icons.Default.Wifi, null) }, onClick = { showConnectionSettings = true })
                        }
                        Phase.COOKING -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            NightTile("Temp", { Icon(Icons.Default.Thermostat, null) }, onClick = { showTempSheet = true })
                            NightTile("Timer", { Icon(Icons.Default.Timer, null) }, onClick = { showTimerSheet = true })
                            HoldToStopButton(onStop = { vm.stopCook() }, modifier = Modifier.weight(1.4f), busy = cookCommandPending)
                        }
                        Phase.READY -> ReadyPanel(
                            presets = presets,
                            selectedId = selectedPresetId,
                            onSelect = { selectedPresetId = if (selectedPresetId == it) null else it },
                            onCustom = { showStartSheet = true },
                            currentTarget = state.targetTemp,
                            degC = ::degC,
                            deg = ::deg,
                            busy = cookCommandPending,
                            onStart = {
                                val p = presets.firstOrNull { it.id == selectedPresetId }
                                if (p != null) vm.startCookWith(p.targetTemp, p.timerMinutes.takeIf { it > 0 }?.times(60))
                                else vm.startCook()
                            },
                            onStartLater = onOpenSchedule
                        )
                    }
                }
            }
        }
    }

    // ── Bottom sheets & dialogs ───────────────────────────────────────────────

    if (showTempSheet) {
        TemperatureSheet(
            currentTarget = state.targetTemp, useCelsius = useCelsius,
            onSetC = { vm.updateTempC(it) },
            onTypeExact = { showTempSheet = false; showTempEditDialog = true },
            onDismiss = { showTempSheet = false }
        )
    }

    if (showTimerSheet) {
        TimerSheet(
            currentMinutes = state.timerMinutes,
            formatFinish = { finishPhrase(it, is24h) },
            onSet = { h, m -> vm.updateTimer(h, m) },
            onTypeExact = { showTimerSheet = false; showTimerEditDialog = true },
            onDismiss = { showTimerSheet = false }
        )
    }

    if (showStartSheet) {
        StartCookSheet(
            lastTarget = state.targetTemp, useCelsius = useCelsius,
            onStart = { c, secs -> vm.startCookWith(c, secs) },
            onDismiss = { showStartSheet = false }
        )
    }

    if (showPresetsSheet) {
        PresetsSheet(
            useCelsius = useCelsius,
            onDismiss = { showPresetsSheet = false }
        )
    }

    if (showThresholdDialog) {
        val autoPct by vm.thresholdAutoPct.collectAsState()
        ThresholdDialog(
            current = thresholds, unitSymbol = state.unit.symbol,
            // Auto min is defined in Celsius (as TemperatureAlarms computes it), then shown in
            // the display unit — 10 % of a °F value is a different temperature.
            autoMin = state.targetTemp?.let { t ->
                val c = Temperatures.toCelsius(t, state.unit) * (1f - autoPct)
                Temperatures.convert(c, TempUnit.CELSIUS, state.unit)
            },
            autoPct = autoPct,
            onConfirm = { vm.updateThresholds(it) }, onDismiss = { showThresholdDialog = false }
        )
    }

    if (showConnectionSettings) {
        ConnectionSettingsDialog(
            mode = mode, currentIp = localIp, currentEmail = cloudEmail,
            currentLocalPollMs = localPollMs, currentRemotePollMs = remotePollMs,
            isScanning = isScanning, scannedIp = scannedIp,
            onScanClick = { vm.scanForDevice() },
            onGoogleSignInClick = ::launchGoogleSignIn,
            authStatus = authState.status,
            signedInEmail = authState.email,
            accessTokenStatus = accessTokenStatus,
            onSaveAccessToken = { vm.saveAccessToken(it) },
            onRemoveAccessToken = { vm.removeAccessToken() },
            onSignOut = { vm.signOut() },
            onSeedRefreshToken = { token, email ->
                coroutineScope.launch {
                    val ok = vm.seedRefreshToken(token, email)
                    if (!ok) googleAuthError = vm.lastSignInError
                        ?: "Invalid refresh token — re-authenticate via the HTML page."
                }
            },
            onUseAutoMode = { vm.setConnectionMode(ConnectionMode.AUTO); showConnectionSettings = false },
            onSave = { ip, email, password, localMs, remoteMs ->
                vm.saveLocalSettings(ip, localMs)
                // Always save: the poll interval applies to the token too, and clearing the
                // email (to use Google sign-in instead) must stick.
                vm.saveCloudSettings(email, password, remoteMs)
            },
            onDismiss = { showConnectionSettings = false }
        )
    }

    if (showTempEditDialog) {
        TempEditDialog(
            currentTarget = state.targetTemp, useCelsius = useCelsius,
            onConfirmC = { vm.updateTempC(it) }, onDismiss = { showTempEditDialog = false }
        )
    }

    if (showTimerEditDialog) {
        TimerEditDialog(
            currentMinutes = state.timerMinutes,
            onConfirm = { h, m -> vm.updateTimer(h, m) },
            onDismiss = { showTimerEditDialog = false }
        )
    }

    if (isLoadingGoogleAuth) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Signing in…") },
            text = { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Night.Accent) } },
            confirmButton = {}
        )
    }

    googleAuthError?.let { err ->
        AlertDialog(
            onDismissRequest = { googleAuthError = null },
            title = { Text("Sign-in failed") }, text = { Text(err) },
            confirmButton = { TextButton(onClick = { googleAuthError = null }) { Text("OK") } }
        )
    }

    controlError?.let { err ->
        AlertDialog(
            onDismissRequest = { vm.dismissControlError() },
            title = { Text("Couldn't do that") }, text = { Text(err) },
            confirmButton = { TextButton(onClick = { vm.dismissControlError() }) { Text("OK") } }
        )
    }

    googleAuthSession?.let { (authUri, sessionId) ->
        GoogleSignInWebViewDialog(
            authUri = authUri, sessionId = sessionId,
            onAuthRedirectIntercepted = ::onGoogleAuthRedirect,
            onDismiss = { googleAuthSession = null }
        )
    }

    if (showDisconnectConfirm) {
        AlertDialog(
            onDismissRequest = { showDisconnectConfirm = false },
            title = { Text("Disconnect") },
            text = {
                Text(if (guardActive)
                    "Your cook is being guarded. Disconnecting turns off its protection and alarms — " +
                        "the cook itself keeps running on the cooker."
                else "Disconnect from the device?")
            },
            confirmButton = {
                TextButton(onClick = {
                    showDisconnectConfirm = false
                    BiometricHelper.authenticate(
                        activity = context as FragmentActivity,
                        title = "Confirm disconnect",
                        subtitle = "Authenticate to disconnect from the device",
                        onSuccess = { vm.disconnect() },
                        onError = {}
                    )
                }) { Text("Disconnect", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { showDisconnectConfirm = false }) { Text("Cancel") } }
        )
    }
}

// ── Pieces of the main screen ────────────────────────────────────────────────

/** The water temperature, as large as the width allows: readable from across the room. */
@Composable
private fun BigReading(text: String, dim: Boolean, caption: String) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val size = (maxWidth.value / 2.9f).coerceIn(72f, 124f).sp
        Column {
            Text(
                text, fontSize = size, lineHeight = size, fontWeight = FontWeight.ExtraLight,
                letterSpacing = (-3).sp, color = if (dim) Night.TextFaint else Night.Text,
                modifier = Modifier.semantics { contentDescription = "Water temperature $text" }
            )
            Text(caption.uppercase(), fontSize = 13.sp, letterSpacing = 1.5.sp, color = Night.TextFaint,
                fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun MainMenu(
    connected: Boolean,
    onHistory: () -> Unit,
    onSchedule: () -> Unit,
    onSettings: () -> Unit,
    onPresets: () -> Unit,
    onAlerts: () -> Unit,
    onConnection: () -> Unit,
    onDisconnect: () -> Unit
) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.size(56.dp)) {
            Icon(Icons.Default.MoreVert, contentDescription = "Menu", tint = Night.TextDim)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = Night.Panel) {
            val colors = MenuDefaults.itemColors(textColor = Night.Text)
            @Composable fun item(label: String, action: () -> Unit) =
                DropdownMenuItem(text = { Text(label, fontSize = 16.sp) }, colors = colors,
                    onClick = { open = false; action() })
            item("History", onHistory)
            item("Schedule", onSchedule)
            item("Presets", onPresets)
            item("Temperature alerts", onAlerts)
            HorizontalDivider(color = Night.Divider)
            item("Connection", onConnection)
            item("Settings", onSettings)
            if (connected) {
                HorizontalDivider(color = Night.Divider)
                DropdownMenuItem(
                    text = { Text("Disconnect", fontSize = 16.sp, color = Night.Danger) },
                    onClick = { open = false; onDisconnect() }
                )
            }
        }
    }
}

/** Idle: pick a favorite (or set one up), then one big Start. */
@Composable
private fun ReadyPanel(
    presets: List<Preset>,
    selectedId: Long?,
    onSelect: (Long) -> Unit,
    onCustom: () -> Unit,
    currentTarget: Float?,
    degC: (Float) -> String,
    deg: (Float) -> String,
    busy: Boolean,
    onStart: () -> Unit,
    onStartLater: () -> Unit
) {
    Text("Start a cook", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Night.TextDim,
        modifier = Modifier.padding(horizontal = 4.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        presets.take(3).forEach { p ->
            val selected = p.id == selectedId
            PresetTile(
                title = degC(p.targetTemp),
                subtitle = p.name,
                selected = selected,
                onClick = { onSelect(p.id) }
            )
        }
        NightTile("Custom", { Icon(Icons.Default.Add, null) }, onClick = onCustom)
    }
    val selected = presets.firstOrNull { it.id == selectedId }
    val label = when {
        selected != null -> "Start · ${degC(selected.targetTemp)}" +
            (selected.timerMinutes.takeIf { it > 0 }?.let { " for ${formatHm(it)}" } ?: "")
        currentTarget != null -> "Start · ${deg(currentTarget)}"
        else -> "Start"
    }
    NightPrimaryButton(label, onClick = onStart, busy = busy)
    TextButton(onClick = onStartLater, modifier = Modifier.fillMaxWidth()) {
        Text("Start later…", fontSize = 15.sp, color = Night.TextDim)
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.PresetTile(
    title: String, subtitle: String, selected: Boolean, onClick: () -> Unit
) {
    androidx.compose.material3.OutlinedButton(
        onClick = onClick,
        modifier = Modifier.weight(1f).height(76.dp),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp),
        border = if (selected) BorderStroke(1.5.dp, Night.Accent) else BorderStroke(1.dp, Night.Edge),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(6.dp),
        colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
            containerColor = if (selected) Night.AccentBg else Night.Tile, contentColor = Night.Text
        )
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                color = if (selected) Night.AccentSoft else Night.Text, maxLines = 1)
            Text(subtitle, fontSize = 12.sp, color = Night.TextDim, maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun SignInPanel(
    expired: Boolean,
    email: String?,
    onSignIn: () -> Unit,
    onOtherOptions: () -> Unit
) {
    Text(
        if (expired) "Your Anova sign-in has expired" else "Connect to your Anova",
        fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Night.Text,
        modifier = Modifier.padding(horizontal = 4.dp)
    )
    Text(
        if (expired)
            "Anova ended the saved session${email?.let { " for $it" } ?: ""}. Paste an access token from the Anova Oven app (official API), or sign in again — your settings and history are kept."
        else
            "Paste a Personal Access Token from the Anova Oven app (More → Developer) — the official API, recommended. Or sign in with your Anova account.",
        fontSize = 14.sp, lineHeight = 20.sp, color = Night.TextDim,
        modifier = Modifier.padding(horizontal = 4.dp)
    )
    NightPrimaryButton("Use access token", onClick = onOtherOptions)
    TextButton(onClick = onSignIn, modifier = Modifier.fillMaxWidth()) {
        Text(if (expired) "Sign in again with Google" else "Sign in with Google", fontSize = 15.sp, color = Night.TextDim)
    }
}

// ── Words ────────────────────────────────────────────────────────────────────

private val PRIORITY_FOR_STATUS = listOf(
    CookGuard.Alarm.STOPPED, CookGuard.Alarm.LOW_TEMP, CookGuard.Alarm.HEATER_FAULT, CookGuard.Alarm.LOW_WATER,
    CookGuard.Alarm.COOKER_OFFLINE, CookGuard.Alarm.CONNECTION_LOST, CookGuard.Alarm.NO_READINGS
)

private fun alarmShortLabel(a: CookGuard.Alarm) = when (a) {
    CookGuard.Alarm.STOPPED -> "Cook stopped"
    CookGuard.Alarm.COOKER_OFFLINE -> "Cooker offline"
    CookGuard.Alarm.CONNECTION_LOST -> "No connection"
    CookGuard.Alarm.NO_READINGS -> "No readings"
    CookGuard.Alarm.LOW_TEMP -> "Water too cool"
    CookGuard.Alarm.LOW_WATER -> "Water level low"
    CookGuard.Alarm.HEATER_FAULT -> "Cooker fault"
}

/** Within this of the target counts as "holding". */
private const val HOLD_BAND = 0.5f

private fun cookingLabel(s: AnovaDeviceState): String {
    val cur = s.currentTemp; val t = s.targetTemp
    return when {
        cur == null || t == null -> "Cooking"
        cur < t - HOLD_BAND -> "Heating up"
        else -> "Cooking"
    }
}

private fun cookingSentence(s: AnovaDeviceState, now: Long, is24h: Boolean): String {
    val cur = s.currentTemp; val t = s.targetTemp
    val first = when {
        t == null -> "Cooking."
        cur == null -> "Cooking at %.1f°.".format(t)
        abs(cur - t) <= HOLD_BAND -> "Holding steady at %.1f°.".format(t)
        cur < t -> "Heating up to %.1f°.".format(t)
        else -> "Cooling down to %.1f°.".format(t)
    }
    val finish = s.timerMinutes?.takeIf { it > 0 }?.let { "Done ${finishPhrase(now + it * 60_000L, is24h)}." }
        ?: "No timer set."
    return "$first $finish"
}

/** "today at 11:58", "tomorrow at 7:30 AM", "Sat at 11:58". */
private fun finishPhrase(atMs: Long, is24h: Boolean): String {
    val cal = Calendar.getInstance()
    val today = cal.get(Calendar.DAY_OF_YEAR) to cal.get(Calendar.YEAR)
    cal.add(Calendar.DAY_OF_YEAR, 1)
    val tomorrow = cal.get(Calendar.DAY_OF_YEAR) to cal.get(Calendar.YEAR)
    cal.timeInMillis = atMs
    val day = cal.get(Calendar.DAY_OF_YEAR) to cal.get(Calendar.YEAR)
    val time = SimpleDateFormat(if (is24h) "HH:mm" else "h:mm a", Locale.getDefault()).format(Date(atMs))
    val dayWord = when (day) {
        today -> "today"
        tomorrow -> "tomorrow"
        else -> SimpleDateFormat("EEE d MMM", Locale.getDefault()).format(Date(atMs))
    }
    return "$dayWord at $time"
}

/** Readings older than this are called out (the cloud pushes every few seconds while cooking). */
private const val STALE_MS = 3 * 60_000L

private fun staleNote(s: AnovaDeviceState, phase: Phase, now: Long): String? {
    if (phase != Phase.COOKING && phase != Phase.RECONNECTING && phase != Phase.COOKER_OFFLINE) return null
    if (s.lastUpdated <= 0L || s.currentTemp == null) return null
    val age = now - s.lastUpdated
    return if (age >= STALE_MS) "Last reading ${GuardRules.formatDuration(age)} ago." else null
}

/** The calm blue line that says the cook is being watched — or how long it was too cool. */
private fun protectionLine(status: CookGuard.Status, useCelsius: Boolean, now: Long): Pair<String, Boolean>? {
    val s = status.session ?: return null
    if (status.alarms.isNotEmpty()) return null
    val line = "%.1f°".format(Temperatures.fromCelsius(status.safeLineC, useCelsius))
    val below = s.exposure.belowMs
    val noData = s.exposure.unknownMs
    return when {
        below >= 60_000L -> "Protected · below $line for ${GuardRules.formatDuration(below)} so far" to true
        noData >= 5 * 60_000L -> "Protected · no readings for ${GuardRules.formatDuration(noData)} so far" to true
        else -> "Protected overnight · alarms armed" to false
    }
}

private fun accountLine(
    usesCloud: Boolean,
    cloudAuthMode: CloudAuthMode?,
    hasUsableToken: Boolean,
    tokenStatus: AccessTokenStatus,
    authStatus: AuthStatus,
    authEmail: String?,
    cloudEmail: String
): String? {
    if (!usesCloud) return null
    val viaToken = cloudAuthMode == CloudAuthMode.TOKEN || (cloudAuthMode == null && hasUsableToken)
    if (viaToken) return "Official Anova API (access token)"
    val account = when (authStatus) {
        AuthStatus.SIGNED_IN  -> "Signed in as ${authEmail ?: "Anova account"}"
        AuthStatus.EXPIRED    -> "Sign-in expired"
        AuthStatus.SIGNED_OUT -> if (cloudEmail.isNotBlank()) "Account: $cloudEmail" else "Not signed in"
    }
    return if (tokenStatus != AccessTokenStatus.NOT_SET) "$account (fallback)" else account
}

// ── Exact-value dialogs (from "type exact" in the sheets) ─────────────────────

/** Returns an error message, or null if [h]/[m] form a valid, non-zero duration. */
private fun validateTimer(h: String, m: String): String? {
    val hours = h.trim().ifEmpty { "0" }.toIntOrNull()
    val mins = m.trim().ifEmpty { "0" }.toIntOrNull()
    return when {
        hours == null || mins == null -> "Enter whole numbers"
        hours < 0 || mins < 0 -> "Time can't be negative"
        mins > 59 -> "Minutes must be 0–59"
        hours > 99 -> "Maximum is 99 hours"
        hours == 0 && mins == 0 -> "Enter a time greater than zero"
        else -> null
    }
}

// ── Temperature edit dialog ───────────────────────────────────────────────────

@Composable
private fun TempEditDialog(currentTarget: Float?, useCelsius: Boolean, onConfirmC: (Float) -> Unit, onDismiss: () -> Unit) {
    val sym = if (useCelsius) "°C" else "°F"
    var text by remember { mutableStateOf(currentTarget?.let { "%.1f".format(it) } ?: "") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Set Target Temperature") },
        text = {
            OutlinedTextField(
                value = text, onValueChange = { text = it; error = null },
                label = { Text("Temperature ($sym)") },
                singleLine = true,
                isError = error != null,
                supportingText = error?.let { { Text(it) } },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(onClick = {
                when (val r = Temperatures.parseTarget(text, useCelsius)) {
                    is Temperatures.Parsed.Ok -> { onConfirmC(r.celsius); onDismiss() }
                    is Temperatures.Parsed.Error -> error = r.message
                }
            }) { Text("Set") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

// ── Timer edit dialog ─────────────────────────────────────────────────────────

@Composable
private fun TimerEditDialog(currentMinutes: Int?, onConfirm: (hours: Int, minutes: Int) -> Unit, onDismiss: () -> Unit) {
    var hours   by remember { mutableStateOf(currentMinutes?.div(60)?.toString() ?: "0") }
    var minutes by remember { mutableStateOf(currentMinutes?.rem(60)?.toString() ?: "0") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Set Time Remaining") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = hours, onValueChange = { hours = it; error = null },
                        label = { Text("Hours") }, singleLine = true, isError = error != null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = minutes, onValueChange = { minutes = it; error = null },
                        label = { Text("Minutes") }, singleLine = true, isError = error != null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val err = validateTimer(hours, minutes)
                if (err != null) error = err
                else { onConfirm(hours.trim().ifEmpty { "0" }.toInt(), minutes.trim().ifEmpty { "0" }.toInt()); onDismiss() }
            }) { Text("Set") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
