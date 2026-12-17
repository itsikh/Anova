package com.template.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.lifecycleScope
import com.template.app.bugreport.CrashAutoReporter
import com.template.app.notifications.AnovaAlertManager
import com.template.app.ui.navigation.AppNavHost
import com.template.app.ui.screens.monitor.AlarmHost
import com.template.app.ui.theme.AnovaTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The single Activity for the app.
 *
 * This template uses a single-Activity architecture with Jetpack Compose and
 * Compose Navigation. All screens are composables mounted inside [AppNavHost].
 *
 * ## Why FragmentActivity (not ComponentActivity)?
 * [androidx.biometric.BiometricPrompt] requires a [FragmentActivity] as its host.
 * [security.BiometricHelper] and [security.ClearDataConfirmationDialog] both need it,
 * so this must stay as [FragmentActivity] for biometric auth to work.
 *
 * ## Hilt
 * [@AndroidEntryPoint] enables field injection into this Activity and into any
 * composable that uses `hiltViewModel()` within [setContent].
 *
 * ## Crash auto-reporting
 * On every launch, [CrashAutoReporter.checkAndReport] is called. It no-ops if there
 * is no pending crash log. If a crash log exists from a previous session, it automatically
 * files a GitHub issue with device info and log content, then clears the log.
 *
 * ## Edge-to-edge
 * [enableEdgeToEdge] is called before [setContent] so the app draws behind the system
 * bars. Each screen is responsible for consuming the window insets via [Scaffold] or
 * explicit padding modifiers.
 *
 * ## Replacing the UI
 * To change the navigation structure, edit [AppNavHost].
 * To change the entry screen, change `startDestination` in [AppNavHost].
 */
@AndroidEntryPoint
class MainActivity : FragmentActivity() {

    @Inject lateinit var crashAutoReporter: CrashAutoReporter
    @Inject lateinit var alertManager: com.template.app.notifications.AnovaAlertManager
    @Inject lateinit var guard: com.template.app.anova.CookGuard
    @Inject lateinit var readiness: com.template.app.anova.PhoneReadiness
    @Inject lateinit var updater: com.template.app.update.AutoUpdater

    override fun onResume() {
        super.onResume()
        val byAlarm = intent?.getBooleanExtra(AnovaAlertManager.EXTRA_ALARM_SCREEN, false) == true
        if (byAlarm) {
            // The alarm itself woke the screen: keep ringing until someone answers it.
            intent?.removeExtra(AnovaAlertManager.EXTRA_ALARM_SCREEN)
        } else {
            // The user opened the app (the alarm screen is on top): silence a ringing alert.
            alertManager.stopAlertSound()
        }
        // Back from system settings, or opened after a change: re-read what's allowed (the
        // screens show it, so no notification here).
        lifecycleScope.launch { readiness.checkForLost("app opened", notify = false) }
        if (intent?.getBooleanExtra(com.template.app.update.AutoUpdater.EXTRA_INSTALL_UPDATE, false) == true) {
            // "Install" on the update notification: go straight to installing.
            intent?.removeExtra(com.template.app.update.AutoUpdater.EXTRA_INSTALL_UPDATE)
            updater.installLatest()
        } else {
            updater.checkInBackground()   // throttled; respects the auto-check setting
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.BLACK)
        )
        setContent {
            val mainViewModel: MainViewModel = hiltViewModel()
            // One look everywhere: the black "Bedside" design reads best at night and in a
            // dark kitchen, and its alarm colors are tuned for it.
            AnovaTheme(darkTheme = true) {
                Box(Modifier.fillMaxSize()) {
                    AppNavHost()
                    AlarmHost()
                }
                UpdatePrompt(mainViewModel)
            }
        }
        updater.armPeriodicCheck()
        lifecycleScope.launch { crashAutoReporter.checkAndReport() }
        // While a guard alarm rings, show over the lock screen and wake the display; once it's
        // answered the app goes back behind the lock screen.
        lifecycleScope.launch {
            guard.status.map { it.ringing.isNotEmpty() }.distinctUntilChanged().collect { ringing ->
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
                    setShowWhenLocked(ringing)
                    setTurnScreenOn(ringing)
                } else {
                    @Suppress("DEPRECATION")
                    val flags = android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                    if (ringing) window.addFlags(flags) else window.clearFlags(flags)
                }
            }
        }
    }
}

/**
 * The update prompt: one tap installs (no system dialog where Android allows it). Hidden while
 * an alarm rings — the alarm screen comes first.
 */
@androidx.compose.runtime.Composable
private fun UpdatePrompt(vm: MainViewModel) {
    val state by vm.update.collectAsState()
    val dismissed by vm.dismissedVersion.collectAsState()
    val guard by vm.guardStatus.collectAsState()
    if (guard.ringing.isNotEmpty()) return
    when (val s = state) {
        is com.template.app.update.AutoUpdater.State.Available -> if (dismissed != s.info.version) {
            AlertDialog(
                onDismissRequest = { vm.later(s.info) },
                title = { Text("Update to v${s.info.version}") },
                text = {
                    Text("You have v${BuildConfig.VERSION_NAME}. Installing takes a few seconds: the app closes, " +
                        "then a notification lets you reopen it. Settings and history are kept." +
                        if (guard.active) " Your cook keeps running; its protection pauses for those seconds." else "")
                },
                confirmButton = { Button(onClick = { vm.install(s.info) }) { Text("Install now") } },
                dismissButton = { TextButton(onClick = { vm.later(s.info) }) { Text("Later") } }
            )
        }
        is com.template.app.update.AutoUpdater.State.Installing -> AlertDialog(
            onDismissRequest = {},
            title = { Text("Updating to v${s.info.version}") },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(20.dp))
                    Text(s.step)
                }
            },
            confirmButton = {}
        )
        is com.template.app.update.AutoUpdater.State.Failed -> AlertDialog(
            onDismissRequest = { vm.clearFailure() },
            title = { Text("Update didn't install") },
            text = { Text(s.message) },
            confirmButton = {
                val info = s.info
                if (info != null) Button(onClick = { vm.install(info) }) { Text("Try again") }
                else TextButton(onClick = { vm.clearFailure() }) { Text("OK") }
            },
            dismissButton = { if (s.info != null) TextButton(onClick = { vm.clearFailure() }) { Text("Later") } }
        )
        else -> {}
    }
}
