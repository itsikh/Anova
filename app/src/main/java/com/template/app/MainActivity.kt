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
                val updatePrompt by mainViewModel.updatePrompt.collectAsState()

                Box(Modifier.fillMaxSize()) {
                    AppNavHost()
                    AlarmHost()
                }

                when (val prompt = updatePrompt) {
                    is MainViewModel.UpdatePromptState.Available -> {
                        AlertDialog(
                            onDismissRequest = { mainViewModel.dismissUpdatePrompt() },
                            title = { Text("Update Available") },
                            text = { Text("Version ${prompt.info.version} is available. Would you like to download and install it now?") },
                            confirmButton = {
                                Button(onClick = { mainViewModel.downloadAndInstall(prompt.info) }) {
                                    Text("Update Now")
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { mainViewModel.dismissUpdatePrompt() }) {
                                    Text("Later")
                                }
                            }
                        )
                    }
                    is MainViewModel.UpdatePromptState.Downloading -> {
                        AlertDialog(
                            onDismissRequest = {},
                            title = { Text("Downloading Update") },
                            text = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    CircularProgressIndicator(Modifier.size(20.dp))
                                    Text("Downloading update, please wait…")
                                }
                            },
                            confirmButton = {}
                        )
                    }
                    else -> {}
                }
            }
        }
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
