package com.template.app.ui.screens.settings

import android.app.Activity
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.background
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import com.template.app.ui.theme.Night
import com.template.app.ui.theme.NightSystemBars
import com.template.app.ui.theme.NightTopBar
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Feedback
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestoreFromTrash
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.template.app.AppConfig
import com.template.app.BuildConfig
import com.template.app.ui.components.SectionHeader
import com.template.app.ui.components.SettingsScaffold
import com.template.app.ui.screens.bugreport.ReportMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Full-featured settings screen for the template app.
 *
 * ## Sections
 * | Section | Purpose |
 * |---------|---------|
 * | **Anova Device** | Temp unit, app theme, history settings, alert toggles |
 * | **GitHub Token** | Configure the PAT used for bug reports and update checks |
 * | **Auto-Update** | Check for and install a new release from GitHub Releases |
 * | **Backup** | Export all data to any storage (local / Google Drive / Dropbox) and restore |
 * | **Support** | Open the bug report screen, send feedback, clear logs |
 * | **Debug** | Admin-only: log level toggle, bug button visibility (via [SettingsScaffold]) |
 * | **About** | App name and version (tap 7× to unlock admin mode) |
 *
 * ## Backup
 * The Export and Restore buttons use [ActivityResultContracts.CreateDocument] and
 * [ActivityResultContracts.OpenDocument] respectively. Android's Storage Access Framework
 * automatically presents all available storage providers — including Google Drive, Dropbox,
 * and local filesystem — without any extra SDK integration.
 *
 * To wire in your actual data, edit [SettingsViewModel.exportBackupToUri] and
 * [SettingsViewModel.restoreFromBackup] to call your concrete [backup.BaseBackupManager].
 *
 * @param onBack Called when the user taps the back arrow.
 * @param onOpenBugReport Called when the user taps "Report a Bug" or "Send Feedback",
 *                        with the appropriate [ReportMode].
 * @param viewModel Injected by Hilt via `hiltViewModel()`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onOpenBugReport: (ReportMode) -> Unit,
    viewModel: SettingsViewModel = hiltViewModel()
) {
    val adminMode       by viewModel.adminMode.collectAsState()
    val logLevel        by viewModel.logLevel.collectAsState()
    val showBugButton   by viewModel.showBugButton.collectAsState()
    val autoUpdate      by viewModel.autoUpdateEnabled.collectAsState()
    val autoBackup      by viewModel.autoBackupEnabled.collectAsState()
    val updateState     by viewModel.updateState.collectAsState()
    val exportState     by viewModel.exportState.collectAsState()
    val restoreState    by viewModel.restoreState.collectAsState()

    // SAF launchers — CreateDocument shows all providers including Google Drive
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri: Uri? -> if (uri != null) viewModel.exportBackupToUri(uri) }

    val restoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? -> if (uri != null) viewModel.restoreFromBackup(uri) }

    // Local UI state
    var githubToken           by remember { mutableStateOf("") }
    var tokenVisible          by remember { mutableStateOf(false) }
    var hasToken              by remember { mutableStateOf(viewModel.hasGitHubToken) }
    var showRestoreDialog     by remember { mutableStateOf(false) }
    var showClearLogsDialog   by remember { mutableStateOf(false) }
    var logsCleared           by remember { mutableStateOf(false) }

    NightSystemBars()
    Column(Modifier.fillMaxSize().background(Night.Bg)) {
        NightTopBar("Settings", onBack)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SettingsScaffold(
                appName = AppConfig.APP_NAME,
                versionName = BuildConfig.VERSION_NAME,
                adminMode = adminMode,
                logLevel = logLevel,
                showBugButton = showBugButton,
                onAdminModeToggle = { viewModel.setAdminMode(it) },
                onDetailedLoggingToggle = { viewModel.setDetailedLogging(it) },
                onShowBugButtonToggle = { viewModel.setShowBugButton(it) }
            ) {

                // ── Ready for tonight? ────────────────────────────────────────
                BackgroundRunningCard(onTestAlarm = { viewModel.testAlarm() }, alarmVolumeOk = { viewModel.alarmVolumeOk() })

                Spacer(Modifier.height(16.dp))

                // ── Cook guard ────────────────────────────────────────────────
                SectionHeader("Cook guard")
                Spacer(Modifier.height(8.dp))
                CookGuardCard(viewModel)

                Spacer(Modifier.height(16.dp))

                SectionHeader("Alarm sound")
                Spacer(Modifier.height(8.dp))
                AlertSoundCard(viewModel = viewModel)

                Spacer(Modifier.height(16.dp))

                // ── Cooker ────────────────────────────────────────────────────
                SectionHeader("Cooker")
                Spacer(Modifier.height(8.dp))
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {

                        // Official API access token (used first), then the account login (fallback).
                        val tokenStatus by viewModel.anovaAccessTokenStatus.collectAsState()
                        Text(
                            when (tokenStatus) {
                                com.template.app.anova.cloud.AccessTokenStatus.NOT_SET  -> "Official API token: not set (Connection settings on the main screen)"
                                com.template.app.anova.cloud.AccessTokenStatus.SAVED    -> "Official API token: saved"
                                com.template.app.anova.cloud.AccessTokenStatus.WORKING  -> "Official API token: connected"
                                com.template.app.anova.cloud.AccessTokenStatus.REJECTED -> "Official API token: rejected — create a new one in the Anova Oven app"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (tokenStatus == com.template.app.anova.cloud.AccessTokenStatus.REJECTED)
                                MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                        )
                        // Account login (fallback): its Firebase session state decides whether
                        // the fallback can connect.
                        val auth by viewModel.anovaAuthState.collectAsState()
                        when (auth.status) {
                            com.template.app.anova.cloud.AuthStatus.SIGNED_IN -> Text(
                                "Anova account: ${auth.email ?: "signed in"}",
                                style = MaterialTheme.typography.bodySmall
                            )
                            com.template.app.anova.cloud.AuthStatus.EXPIRED -> Text(
                                "Anova sign-in expired${auth.email?.let { " ($it)" } ?: ""} — sign in again from the main screen",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                            com.template.app.anova.cloud.AuthStatus.SIGNED_OUT -> Text(
                                "Anova account: not signed in",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        // Temperature unit
                        val tempCelsius by viewModel.tempUnitCelsius.collectAsState()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Temperature Unit", style = MaterialTheme.typography.bodyLarge)
                                Text(if (tempCelsius) "Celsius (°C)" else "Fahrenheit (°F)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(checked = tempCelsius, onCheckedChange = { viewModel.setTempUnitCelsius(it) })
                        }


                        HorizontalDivider()

                        // Alert toggles
                        Text("Alert Events", style = MaterialTheme.typography.labelLarge)
                        val alertCookFinished   by viewModel.alertCookFinished.collectAsState()
                        val alertTempTarget     by viewModel.alertTempTarget.collectAsState()
                        val alertDeviceOffline  by viewModel.alertDeviceOffline.collectAsState()
                        val alertScheduleFailed by viewModel.alertScheduleFailed.collectAsState()
                        val alertCookStarted    by viewModel.alertCookStarted.collectAsState()

                        AlertToggleRow("Cook finished",           alertCookFinished,   { viewModel.setAlertCookFinished(it) })
                        AlertToggleRow("Temperature at target",   alertTempTarget,     { viewModel.setAlertTempTarget(it) })
                        AlertToggleRow("Device offline",          alertDeviceOffline,  { viewModel.setAlertDeviceOffline(it) })
                        AlertToggleRow("Scheduled command failed",alertScheduleFailed, { viewModel.setAlertScheduleFailed(it) })
                        AlertToggleRow("Cook started remotely",   alertCookStarted,    { viewModel.setAlertCookStarted(it) })

                    }
                }

                Spacer(Modifier.height(16.dp))

                // ── App ───────────────────────────────────────────────────────
                // ── GitHub Token ──────────────────────────────────────────────
                SectionHeader("Updates & bug reports (GitHub token)")
                Spacer(Modifier.height(8.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = if (!hasToken)
                        CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                    else
                        CardDefaults.cardColors()
                ) {
                    Column(
                        Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                if (hasToken) Icons.Default.CheckCircle else Icons.Default.Warning,
                                contentDescription = null,
                                tint = if (hasToken) MaterialTheme.colorScheme.tertiary
                                       else MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                if (hasToken) "Token configured — updates and bug reports enabled"
                                else "Token required for updates and bug reports",
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (hasToken) MaterialTheme.colorScheme.tertiary
                                        else MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                        Text(
                            "A GitHub Personal Access Token with the \"repo\" scope is required to check for updates and submit bug reports. Generate one at: github.com → Settings → Developer settings → Personal access tokens",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (hasToken) MaterialTheme.colorScheme.onSurfaceVariant
                                    else MaterialTheme.colorScheme.onErrorContainer
                        )
                        OutlinedTextField(
                            value = githubToken,
                            onValueChange = { githubToken = it },
                            label = { Text("Personal Access Token") },
                            placeholder = { Text("ghp_...") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            visualTransformation = if (tokenVisible) VisualTransformation.None
                                                   else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            trailingIcon = {
                                IconButton(onClick = { tokenVisible = !tokenVisible }) {
                                    Icon(
                                        if (tokenVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                        contentDescription = "Toggle visibility"
                                    )
                                }
                            }
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    viewModel.saveGitHubToken(githubToken)
                                    hasToken = viewModel.hasGitHubToken
                                    githubToken = ""
                                    tokenVisible = false
                                },
                                enabled = githubToken.isNotBlank(),
                                modifier = Modifier.weight(1f)
                            ) { Text("Save Token") }

                            if (hasToken) {
                                OutlinedButton(
                                    onClick = {
                                        viewModel.clearGitHubToken()
                                        hasToken = false
                                    },
                                    modifier = Modifier.weight(1f)
                                ) { Text("Clear") }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                // ── Auto-Update ───────────────────────────────────────────────
                SectionHeader("Auto-Update")
                Spacer(Modifier.height(8.dp))
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Check for Updates", style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    "Fetch latest release from GitHub on launch",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(checked = autoUpdate, onCheckedChange = { viewModel.setAutoUpdateEnabled(it) })
                        }

                        when (val state = updateState) {
                            is SettingsViewModel.UpdateState.Idle -> {
                                Button(
                                    onClick = { viewModel.checkForUpdate() },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Default.Refresh, null)
                                    Spacer(Modifier.width(8.dp))
                                    Text("Check Now")
                                }
                            }
                            is SettingsViewModel.UpdateState.Checking -> {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    CircularProgressIndicator(Modifier.size(20.dp))
                                    Text("Checking for updates…")
                                }
                            }
                            is SettingsViewModel.UpdateState.UpToDate -> {
                                Text("App is up to date", color = MaterialTheme.colorScheme.tertiary)
                                TextButton(
                                    onClick = { viewModel.resetUpdateState() },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Check Again") }
                            }
                            is SettingsViewModel.UpdateState.UpdateAvailable -> {
                                Text(
                                    "Update available: v${state.info.version}",
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Button(
                                    onClick = { viewModel.downloadAndInstall(state.info) },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Default.Download, null)
                                    Spacer(Modifier.width(8.dp))
                                    Text("Download & Install v${state.info.version}")
                                }
                            }
                            is SettingsViewModel.UpdateState.Downloading -> {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    CircularProgressIndicator(Modifier.size(20.dp))
                                    Text("Downloading update…")
                                }
                            }
                            is SettingsViewModel.UpdateState.ReadyToInstall ->
                                Text("Installation started…", color = MaterialTheme.colorScheme.tertiary)
                            is SettingsViewModel.UpdateState.Error -> {
                                Text(
                                    state.message,
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall
                                )
                                TextButton(onClick = { viewModel.resetUpdateState() }) { Text("Dismiss") }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                // ── Backup ────────────────────────────────────────────────────
                SectionHeader("Backup & Restore")
                Spacer(Modifier.height(8.dp))
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        // Auto-backup toggle
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Auto Backup", style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    "Automatically create a backup after key events. A notification lets you save it anywhere — Google Drive, Dropbox, or local storage.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Switch(checked = autoBackup, onCheckedChange = { viewModel.setAutoBackupEnabled(it) })
                        }

                        HorizontalDivider()

                        // Manual export
                        Text("Export to Any Location", style = MaterialTheme.typography.labelLarge)
                        Text(
                            "Save a backup ZIP to any location — Google Drive, Dropbox, USB, or local storage. Android's file picker handles all providers automatically.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        when (val state = exportState) {
                            is SettingsViewModel.ExportState.Exporting -> {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    CircularProgressIndicator(Modifier.size(20.dp))
                                    Text("Exporting…", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            is SettingsViewModel.ExportState.Done -> {
                                Text(
                                    "Backup exported (${state.itemCount} items)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.tertiary
                                )
                                TextButton(
                                    onClick = { viewModel.resetExportState() },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Export Again") }
                            }
                            is SettingsViewModel.ExportState.Error -> {
                                Text(
                                    "Export failed: ${state.message}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                                TextButton(
                                    onClick = { viewModel.resetExportState() },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Dismiss") }
                            }
                            else -> {
                                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                                Button(
                                    onClick = {
                                        exportLauncher.launch("${AppConfig.APP_NAME.lowercase()}_backup_$ts.zip")
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Default.CloudUpload, contentDescription = null)
                                    Spacer(Modifier.width(8.dp))
                                    Text("Export Backup Now")
                                }
                            }
                        }

                        HorizontalDivider()

                        // Restore
                        Text("Restore from Backup", style = MaterialTheme.typography.labelLarge)
                        Text(
                            "Restore from a previously exported backup ZIP. Existing data will be replaced.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        when (val state = restoreState) {
                            is SettingsViewModel.RestoreState.Restoring -> {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    CircularProgressIndicator(Modifier.size(20.dp))
                                    Text("Restoring…", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            is SettingsViewModel.RestoreState.Done -> {
                                Text(
                                    "Restored successfully (${state.itemCount} items)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.tertiary
                                )
                                TextButton(
                                    onClick = { viewModel.resetRestoreState() },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Dismiss") }
                            }
                            is SettingsViewModel.RestoreState.Error -> {
                                Text(
                                    "Restore failed: ${state.message}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                                TextButton(
                                    onClick = { viewModel.resetRestoreState() },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Dismiss") }
                            }
                            else -> {
                                OutlinedButton(
                                    onClick = { showRestoreDialog = true },
                                    modifier = Modifier.fillMaxWidth(),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        contentColor = MaterialTheme.colorScheme.error
                                    )
                                ) {
                                    Icon(Icons.Default.RestoreFromTrash, contentDescription = null)
                                    Spacer(Modifier.width(8.dp))
                                    Text("Restore from Backup…")
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                // ── Support ───────────────────────────────────────────────────
                SectionHeader("Support")
                Spacer(Modifier.height(8.dp))
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { onOpenBugReport(ReportMode.BUG_REPORT) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.BugReport, null)
                            Spacer(Modifier.width(8.dp))
                            Text("Report a Bug")
                        }
                        OutlinedButton(
                            onClick = { onOpenBugReport(ReportMode.USER_FEEDBACK) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Feedback, null)
                            Spacer(Modifier.width(8.dp))
                            Text("Send Feedback")
                        }
                        OutlinedButton(
                            onClick = { showClearLogsDialog = true },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error
                            )
                        ) {
                            Icon(Icons.Default.DeleteSweep, null)
                            Spacer(Modifier.width(8.dp))
                            Text("Clear Logs")
                        }
                        if (logsCleared) {
                            Text(
                                "Logs cleared. Future reports will only include new activity.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                // ── Advanced: tuning most people never need ───────────────────
                var showAdvanced by remember { mutableStateOf(false) }
                TextButton(onClick = { showAdvanced = !showAdvanced }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (showAdvanced) "Hide advanced settings" else "Advanced settings",
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (showAdvanced) {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        // History sample interval
                        val sampleMs by viewModel.historySampleMs.collectAsState()
                        Text("History Sample Interval", style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            listOf(60_000L to "1m", 300_000L to "5m", 1_800_000L to "30m", 3_600_000L to "1h", 86_400_000L to "24h").forEach { (ms, label) ->
                                FilterChip(selected = sampleMs == ms, onClick = { viewModel.setHistorySampleMs(ms) },
                                    label = { Text(label) })
                            }
                        }

                        // History retention
                        val retentionDays by viewModel.historyRetentionDays.collectAsState()
                        Text("History Retention", style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            listOf(7, 14, 30, 60, 90).forEach { d ->
                                FilterChip(selected = retentionDays == d, onClick = { viewModel.setHistoryRetentionDays(d) },
                                    label = { Text("${d}d") })
                            }
                        }


                        HorizontalDivider()

                        // Scheduled command retries (cooker unreachable at the scheduled time)
                        val schedRetryMs by viewModel.schedulerRetryMs.collectAsState()
                        val schedMaxRetries by viewModel.schedulerMaxRetries.collectAsState()
                        Text("Scheduled command retries", style = MaterialTheme.typography.labelLarge)
                        Text("If the cooker can't be reached at the scheduled time, try again this many times before alerting.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            listOf(0, 3, 5, 10).forEach { n ->
                                FilterChip(selected = schedMaxRetries == n, onClick = { viewModel.setSchedulerMaxRetries(n) },
                                    label = { Text(if (n == 0) "No retry" else "$n×") })
                            }
                        }
                        Text("Retry every", style = MaterialTheme.typography.bodyMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            listOf(30_000L to "30s", 60_000L to "1m", 120_000L to "2m", 300_000L to "5m").forEach { (ms, label) ->
                                FilterChip(selected = schedRetryMs == ms, onClick = { viewModel.setSchedulerRetryMs(ms) },
                                    label = { Text(label) })
                            }
                        }

                        HorizontalDivider()

                        // Auto min threshold PCT
                        val autoPct by viewModel.thresholdAutoPct.collectAsState()
                        val pctInt = (autoPct * 100).toInt()
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Auto min alert threshold", style = MaterialTheme.typography.bodyMedium)
                                    Text("$pctInt% below target temp",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text("$pctInt%",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.primary)
                            }
                            androidx.compose.material3.Slider(
                                value = autoPct,
                                onValueChange = { viewModel.setThresholdAutoPct(it) },
                                valueRange = 0.01f..0.30f,
                                steps = 28,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        HorizontalDivider()

                        // Reconnect backoff / offline alert delay
                        val reconnectCsv by viewModel.reconnectIntervalsCsv.collectAsState()
                        var reconnectText by remember { mutableStateOf(reconnectCsv) }
                        // Follow the stored value when it changes elsewhere (or finishes loading),
                        // unless it is just our own save coming back.
                        LaunchedEffect(reconnectCsv) {
                            val normalized = reconnectText.split(",").mapNotNull { it.trim().toIntOrNull() }.filter { it > 0 }.joinToString(",")
                            if (normalized != reconnectCsv) reconnectText = reconnectCsv
                        }
                        val parsedIntervals = remember(reconnectText) {
                            reconnectText.split(",").mapNotNull { it.trim().toIntOrNull() }.filter { it > 0 }
                        }
                        val totalOfflineMin = parsedIntervals.sum()
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Reconnect before offline alert", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "Silently retry after these minutes on a dropped connection. " +
                                    "Alert only if still offline after all retries.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            // Save once typing pauses: saving every keystroke stored half-typed
                            // values ("1,") and reset the field under the cursor.
                            LaunchedEffect(reconnectText) {
                                if (reconnectText == reconnectCsv) return@LaunchedEffect
                                kotlinx.coroutines.delay(1_000L)
                                viewModel.setReconnectIntervalsCsv(reconnectText)
                            }
                            OutlinedTextField(
                                value = reconnectText,
                                onValueChange = { reconnectText = it },
                                label = { Text("Retry intervals (minutes, comma-separated)") },
                                placeholder = { Text("1,3,6") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                if (parsedIntervals.isEmpty())
                                    "Using default 1,3,6 → alert after 10 min offline"
                                else
                                    "Alert after ~$totalOfflineMin min offline " +
                                        "(${parsedIntervals.joinToString(" + ") { "$it" }} min)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        }
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    // Restore confirmation dialog
    if (showRestoreDialog) {
        AlertDialog(
            onDismissRequest = { showRestoreDialog = false },
            title = { Text("Restore Backup") },
            text = {
                Text(
                    "This will permanently replace all current data with the contents of the selected backup. This cannot be undone."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRestoreDialog = false
                        restoreLauncher.launch(arrayOf("application/zip", "application/octet-stream"))
                    }
                ) {
                    Text("Choose Backup File", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showRestoreDialog = false }) { Text("Cancel") }
            }
        )
    }

    // Clear logs confirmation dialog
    if (showClearLogsDialog) {
        AlertDialog(
            onDismissRequest = { showClearLogsDialog = false },
            title = { Text("Clear Logs") },
            text = {
                Text("This removes all stored log history. Future bug reports will only include activity after this point.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.clearAllLogs()
                        showClearLogsDialog = false
                        logsCleared = true
                    }
                ) { Text("Clear", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showClearLogsDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun AlertSoundCard(viewModel: SettingsViewModel) {
    val context     = LocalContext.current
    val soundUri    by viewModel.alertSoundUri.collectAsState()
    val vibrate     by viewModel.alertVibrate.collectAsState()

    // Resolve a human-readable name for the currently saved URI
    val soundName = remember(soundUri) {
        when {
            soundUri == null -> "Default alarm"
            else -> runCatching {
                RingtoneManager.getRingtone(context, Uri.parse(soundUri)).getTitle(context)
            }.getOrDefault("Custom sound")
        }
    }

    // Ringtone picker
    val ringtoneLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            @Suppress("DEPRECATION")
            val picked = result.data?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            viewModel.setAlertSoundUri(picked?.toString())
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {

            // Sound picker row
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.MusicNote, null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Alert Sound", style = MaterialTheme.typography.bodyLarge)
                    Text(soundName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                OutlinedButton(
                    onClick = {
                        ringtoneLauncher.launch(
                            Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                                putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALL)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Alert Sound")
                                soundUri?.let {
                                    putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, Uri.parse(it))
                                }
                            }
                        )
                    }
                ) { Text("Pick") }
            }

            HorizontalDivider()

            // Vibration toggle
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Vibration, null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Vibration", style = MaterialTheme.typography.bodyLarge)
                    Text("Vibrate on all alert notifications",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = vibrate, onCheckedChange = { viewModel.setAlertVibrate(it) })
            }

            HorizontalDivider()

            // DND bypass note
            Text(
                "⚠ Alerts use alarm priority — they will sound even when your phone is on Silent, Do Not Disturb, or Mute.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun AlertToggleRow(label: String, checked: Boolean, onToggle: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onToggle)
    }
}

/** Cook guard options: what protects a long cook overnight. */
@Composable
private fun CookGuardCard(viewModel: SettingsViewModel) {
    val autoResume by viewModel.guardAutoResume.collectAsState()
    val safeC by viewModel.guardSafeTempC.collectAsState()
    val celsius by viewModel.tempUnitCelsius.collectAsState()
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "While a cook runs, the app alarms — loudly, through Silent and Do Not Disturb, every " +
                    "2 minutes until you acknowledge — if the cook stops, the cooker goes offline, the " +
                    "connection is lost, readings stop arriving, or the water drops below the safe line. " +
                    "It keeps reconnecting all night.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text("Restart a stopped cook automatically", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "After a power cut or fault, restart at the same temperature with the time it had left " +
                            "(the cook still ends when planned). You're alerted either way. Note: a stop pressed " +
                            "on the cooker itself is restarted too — stop from this app instead.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(checked = autoResume, onCheckedChange = { viewModel.setGuardAutoResume(it) })
            }
            HorizontalDivider()
            Text("Food-safety line", style = MaterialTheme.typography.bodyMedium)
            Text(
                "Time the water spends below this is tracked and alarmed. For a cook set below it, " +
                    "5° under the target is used instead.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                listOf(52f, 54.5f, 57f, 60f).forEach { c ->
                    FilterChip(
                        selected = kotlin.math.abs(safeC - c) < 0.05f,
                        onClick = { viewModel.setGuardSafeTempC(c) },
                        label = {
                            Text(if (celsius) "%.1f°C".format(c)
                                 else "%.0f°F".format(com.template.app.anova.Temperatures.cToF(c)))
                        }
                    )
                }
            }
        }
    }
}

/**
 * "Ready for tonight?" — every phone setting an overnight cook depends on, each showing the
 * phone's actual state (re-checked on return from system settings). All fine: one green line
 * and a Test alarm button; otherwise the items to fix are listed first.
 */
@Composable
private fun BackgroundRunningCard(onTestAlarm: () -> Unit, alarmVolumeOk: () -> Boolean) {
    val context = LocalContext.current
    val pm = context.getSystemService(android.os.PowerManager::class.java)
    val am = context.getSystemService(android.app.ActivityManager::class.java)
    val nm = context.getSystemService(android.app.NotificationManager::class.java)

    fun batteryExemptNow() = pm?.isIgnoringBatteryOptimizations(context.packageName) == true
    // Notifications can be off with the permission granted (app or system toggle), so ask
    // the notification manager, not just the permission.
    fun notificationsOnNow() = androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()
    // "Restricted" battery (Samsung: Settings → Apps → Anova → Battery) blocks background work
    // even when the app is otherwise exempt.
    fun backgroundRestrictedNow() = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P &&
        am?.isBackgroundRestricted == true
    fun exactAlarmsNow() = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S ||
        context.getSystemService(android.app.AlarmManager::class.java)?.canScheduleExactAlarms() == true
    // Android 14+: showing the alarm screen over the lock screen needs the user's OK.
    fun fullScreenNow() = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
        nm?.canUseFullScreenIntent() == true

    var batteryExempt by remember { mutableStateOf(batteryExemptNow()) }
    var notificationsOn by remember { mutableStateOf(notificationsOnNow()) }
    var backgroundRestricted by remember { mutableStateOf(backgroundRestrictedNow()) }
    var exactAlarms by remember { mutableStateOf(exactAlarmsNow()) }
    var fullScreen by remember { mutableStateOf(fullScreenNow()) }
    var volumeOk by remember { mutableStateOf(alarmVolumeOk()) }
    var showAll by remember { mutableStateOf(false) }

    // Re-check whenever the screen resumes — i.e. after returning from system settings.
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                batteryExempt = batteryExemptNow()
                notificationsOn = notificationsOnNow()
                backgroundRestricted = backgroundRestrictedNow()
                exactAlarms = exactAlarmsNow()
                fullScreen = fullScreenNow()
                volumeOk = alarmVolumeOk()
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    fun open(intent: Intent) { runCatching { context.startActivity(intent) } }
    val pkgUri = android.net.Uri.parse("package:${context.packageName}")
    val backgroundOk = batteryExempt && !backgroundRestricted

    data class Check(val label: String, val ok: Boolean, val description: String, val fix: String?, val onFix: () -> Unit)
    val checks = listOf(
        Check("Battery optimization off", batteryExempt,
            if (batteryExempt) "Android won't stop the app while you sleep" else "Android may stop the app while you sleep",
            "Fix") { open(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).setData(pkgUri)) },
        Check("Background activity allowed", backgroundOk,
            when {
                backgroundRestricted -> "Battery is set to \"Restricted\" — the connection is cut in the background. " +
                    "Open App settings → Battery → \"Unrestricted\"."
                backgroundOk -> "The connection stays alive in the background"
                else -> "Set Settings → Apps → Anova → Battery to \"Unrestricted\" (on some phones also enable \"Autostart\")."
            },
            "Open app settings") { open(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(pkgUri)) },
        Check("Notifications on", notificationsOn,
            if (notificationsOn) "Alarms reach you with the app closed" else "Turn notifications on so alarms can reach you",
            "Fix") {
            open(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName))
        },
        Check("Alarm screen over the lock screen", fullScreen,
            if (fullScreen) "An alarm wakes the screen and shows what happened"
            else "Allow \"full-screen notifications\" so an alarm wakes the screen — otherwise it's only a notification",
            "Fix") {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                open(Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).setData(pkgUri))
        },
        Check("Alarms & reminders allowed", exactAlarms,
            if (exactAlarms) "The cook guard wakes the app on time in deep sleep"
            else "Allow \"Alarms & reminders\" so checks run on time in deep sleep",
            "Fix") {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S)
                open(Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).setData(pkgUri))
        },
        Check("Alarm volume on", volumeOk,
            if (volumeOk) "Alarms sound through Silent and Do Not Disturb"
            else "Your alarm volume is 0 — cook alarms would be silent. Turn it up in Sound settings.",
            null) {}
    )
    val okCount = checks.count { it.ok }
    val allGood = okCount == checks.size

    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(if (allGood) Night.GoodBg else Night.Panel)
            .border(1.dp, if (allGood) Night.Good.copy(alpha = 0.35f) else Night.Warn.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(if (allGood) Icons.Default.CheckCircle else Icons.Default.Warning, null,
                tint = if (allGood) Night.Good else Night.Warn, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(if (allGood) "Ready for an overnight cook" else "Not ready for tonight",
                    fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Night.Text)
                Text(if (allGood) "$okCount of ${checks.size} OK" else "${checks.size - okCount} to fix · $okCount of ${checks.size} OK",
                    fontSize = 14.sp, color = if (allGood) Night.Good else Night.Warn)
            }
        }
        OutlinedButton(
            onClick = { onTestAlarm(); volumeOk = alarmVolumeOk() },
            modifier = Modifier.fillMaxWidth().height(48.dp)
        ) { Text("Test alarm (5 seconds)") }

        val shown = if (showAll) checks else checks.filter { !it.ok }
        shown.forEach { c ->
            HorizontalDivider()
            BackgroundCheckRow(
                label = c.label, description = c.description, checked = c.ok,
                buttonLabel = if (c.ok) null else c.fix, onButtonClick = c.onFix
            )
        }
        TextButton(onClick = { showAll = !showAll }, modifier = Modifier.fillMaxWidth()) {
            Text(if (showAll) "Hide checklist" else "Show all ${checks.size} checks", color = Night.TextDim)
        }
    }
}

@Composable
private fun BackgroundCheckRow(
    label: String,
    description: String,
    checked: Boolean,
    buttonLabel: String?,
    onButtonClick: () -> Unit
) {
    Row(verticalAlignment = Alignment.Top) {
        Icon(
            imageVector = if (checked) Icons.Default.CheckCircle else Icons.Default.Warning,
            contentDescription = null,
            modifier = Modifier.size(20.dp).padding(top = 2.dp),
            tint = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
        )
        Spacer(Modifier.width(10.dp))
        // Button under the text, not beside it: a long label next to a button squeezed the
        // description into a narrow column.
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (buttonLabel != null) {
                OutlinedButton(onClick = onButtonClick, modifier = Modifier.padding(top = 4.dp)) {
                    Text(buttonLabel, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}
