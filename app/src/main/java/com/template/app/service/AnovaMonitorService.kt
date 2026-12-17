package com.template.app.service

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.template.app.anova.AnovaRepository
import com.template.app.anova.AnovaSettings
import com.template.app.anova.AnovaStatus
import com.template.app.anova.ConnectionState
import com.template.app.logging.AppLogger
import com.template.app.notifications.AnovaAlertManager
import com.template.app.schedule.AnovaScheduler
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Keeps the app process alive in the background while connected, and while scheduled
 * commands run.
 *
 * Notification policy:
 * - RUNNING + connected → foreground with the live cook status notification
 * - Otherwise → foreground with a minimal "monitoring" banner
 * - Disconnected and no scheduled work running → service stops itself
 *
 * Staying foreground whenever connected (not just when cooking) prevents Android battery
 * optimization from killing the process mid-cook, especially on aggressive OEMs.
 */
@AndroidEntryPoint
class AnovaMonitorService : Service() {

    companion object {
        const val EXTRA_AUTO_CONNECT = "extra_auto_connect"
        const val ACTION_RUN_SCHEDULES = "com.template.app.ACTION_RUN_SCHEDULES"
        private const val TAG = "AnovaMonitorService"
        /** How long to wait for a connection attempt to get going before giving up. */
        private const val STARTUP_GRACE_MS = 30_000L
    }

    @Inject lateinit var alertManager: AnovaAlertManager
    @Inject lateinit var repository: AnovaRepository
    @Inject lateinit var scheduler: AnovaScheduler
    @Inject lateinit var settings: AnovaSettings
    @Inject lateinit var guard: com.template.app.anova.CookGuard

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var stateJob: Job? = null
    private var isForeground = false
    /** Which notification the foreground slot currently shows. */
    private var shownId = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android requires startForeground within 5 s of startForegroundService.
        val state = repository.deviceState.value
        val started = if (state.status == AnovaStatus.RUNNING && state.connectionState == ConnectionState.CONNECTED) {
            show(AnovaAlertManager.NOTIFICATION_ID_COOK_STATUS, repository.buildCookNotification(state))
        } else {
            show(AnovaAlertManager.NOTIFICATION_ID_SERVICE, alertManager.buildServiceNotification())
        }
        if (!started) {
            // Couldn't go foreground. Still try due schedules (best effort — the process
            // may be killed sooner without a foreground service) rather than dropping them.
            if (intent?.action == ACTION_RUN_SCHEDULES) scheduler.runDue()
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.getBooleanExtra(EXTRA_AUTO_CONNECT, false) == true) {
            repository.connect()
        } else if (intent == null) {
            // START_STICKY restart after the system killed the process (often mid-cook): the
            // new process has no connection. Reconnect if the user wanted to stay connected.
            serviceScope.launch {
                if (settings.autoReconnectOnBoot.first() &&
                    repository.deviceState.value.connectionState == ConnectionState.DISCONNECTED) {
                    AppLogger.i(TAG, "Service restarted by the system — reconnecting")
                    repository.connect()
                }
            }
        }
        if (intent?.action == ACTION_RUN_SCHEDULES) {
            AppLogger.i(TAG, "Running due schedules")
            scheduler.runDue()
        }

        observeState()
        return START_STICKY
    }

    private fun observeState() {
        stateJob?.cancel()
        stateJob = serviceScope.launch {
            // The repository updates its state asynchronously, so the service can start while
            // the state still reads DISCONNECTED. Only stop on DISCONNECTED once a connection
            // attempt has actually been seen, or if none appears within the grace period.
            var sawActive = false
            launch {
                delay(STARTUP_GRACE_MS)
                if (!sawActive && !scheduler.busy.value && !guard.status.value.active &&
                    repository.deviceState.value.connectionState == ConnectionState.DISCONNECTED) {
                    AppLogger.i(TAG, "No connection attempt within grace period — stopping")
                    stopSelf()
                }
            }
            // A guarded cook (running, or stopped and alarming) keeps the service — and so the
            // process, its alarms and its reconnects — alive even while disconnected.
            val guarding = guard.status.map { it.active || it.alarms.isNotEmpty() }.distinctUntilChanged()
            combine(repository.deviceState, scheduler.busy, guarding) { s, busy, g -> s to (busy || g) }.collect { (state, busy) ->
                if (state.connectionState != ConnectionState.DISCONNECTED) sawActive = true
                val cooking = state.status == AnovaStatus.RUNNING &&
                    state.connectionState == ConnectionState.CONNECTED

                when {
                    cooking -> {
                        // Show (or update) the live cook notification.
                        if (!show(AnovaAlertManager.NOTIFICATION_ID_COOK_STATUS, repository.buildCookNotification(state))) stopSelf()
                    }
                    state.connectionState == ConnectionState.DISCONNECTED && sawActive && !busy -> {
                        // Device went offline and no scheduled work is pending — nothing left to do.
                        stopSelf()
                    }
                    shownId != AnovaAlertManager.NOTIFICATION_ID_SERVICE -> {
                        // Cook ended (or not cooking yet): swap the cook notification for the
                        // monitoring banner so it doesn't keep showing "running" with stale values.
                        if (!show(AnovaAlertManager.NOTIFICATION_ID_SERVICE, alertManager.buildServiceNotification())) stopSelf()
                    }
                }
            }
        }
    }

    /** Enter/update the foreground state with [notification]. Returns false if not allowed. */
    private fun show(id: Int, notification: Notification): Boolean {
        return try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
            ServiceCompat.startForeground(this, id, notification, type)
            // Switching IDs leaves the previous notification behind — remove it.
            if (shownId != 0 && shownId != id) alertManager.cancel(shownId)
            shownId = id
            isForeground = true
            true
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (e.g. time limit / background start).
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
