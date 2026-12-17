package com.template.app.service

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.template.app.anova.AnovaRepository
import com.template.app.anova.AnovaStatus
import com.template.app.anova.ConnectionState
import com.template.app.logging.AppLogger
import com.template.app.notifications.AnovaAlertManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Keeps the app process alive in the background while connected.
 *
 * Notification policy:
 * - RUNNING + connected → foreground with the live cook status notification
 * - Connected but not running → foreground with a minimal "monitoring" banner
 * - Disconnected → service stops itself
 *
 * Staying foreground whenever connected (not just when cooking) prevents Android battery
 * optimization from killing the process mid-cook, especially on aggressive OEMs.
 */
@AndroidEntryPoint
class AnovaMonitorService : Service() {

    companion object {
        const val EXTRA_AUTO_CONNECT = "extra_auto_connect"
        private const val TAG = "AnovaMonitorService"
    }

    @Inject lateinit var alertManager: AnovaAlertManager
    @Inject lateinit var repository: AnovaRepository

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var stateJob: Job? = null
    private var isForeground = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android requires startForeground within 5 s of startForegroundService.
        val state = repository.deviceState.value
        val started = if (state.status == AnovaStatus.RUNNING &&
            state.connectionState == ConnectionState.CONNECTED) {
            tryStartForeground(
                AnovaAlertManager.NOTIFICATION_ID_COOK_STATUS,
                alertManager.buildCookNotification(state.currentTemp, state.targetTemp, state.timerMinutes, state.unit.symbol)
            )
        } else {
            // Connected but not cooking — show a minimal monitoring notification.
            // We stay foreground to prevent battery optimization from killing us mid-cook.
            tryStartForeground(AnovaAlertManager.NOTIFICATION_ID_SERVICE, alertManager.buildServiceNotification())
        }
        if (!started) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.getBooleanExtra(EXTRA_AUTO_CONNECT, false) == true) {
            repository.connect()
        }

        observeState()
        return START_STICKY
    }

    private fun observeState() {
        stateJob?.cancel()
        stateJob = serviceScope.launch {
            repository.deviceState.collect { state ->
                val cooking = state.status == AnovaStatus.RUNNING &&
                              state.connectionState == ConnectionState.CONNECTED

                when {
                    cooking -> {
                        // Show (or update) the live cook notification.
                        val started = tryStartForeground(
                            AnovaAlertManager.NOTIFICATION_ID_COOK_STATUS,
                            alertManager.buildCookNotification(
                                state.currentTemp, state.targetTemp,
                                state.timerMinutes, state.unit.symbol
                            )
                        )
                        if (!started) stopSelf()
                    }
                    state.connectionState == ConnectionState.DISCONNECTED -> {
                        // Device went offline — nothing left to monitor.
                        stopSelf()
                    }
                    !isForeground -> {
                        // Connected but not cooking — stay foreground with minimal banner
                        // to prevent the OS from killing us before a cook starts.
                        if (!tryStartForeground(AnovaAlertManager.NOTIFICATION_ID_SERVICE, alertManager.buildServiceNotification())) {
                            stopSelf()
                        }
                    }
                }
            }
        }
    }

    private fun tryStartForeground(id: Int, notification: Notification): Boolean {
        return try {
            startForeground(id, notification)
            isForeground = true
            true
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (e.g. dataSync time limit exhausted).
            AppLogger.w(TAG, "Could not enter foreground: ${e.message}")
            false
        } catch (e: SecurityException) {
            AppLogger.w(TAG, "Could not enter foreground: ${e.message}")
            false
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        AppLogger.w(TAG, "Foreground service time limit reached; stopping")
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        stateJob?.cancel()
        serviceScope.cancel()
        if (isForeground) stopForeground(STOP_FOREGROUND_REMOVE)
    }
}
