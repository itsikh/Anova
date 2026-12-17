package com.template.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.template.app.anova.AnovaRepository
import com.template.app.logging.AppLogger
import com.template.app.notifications.AnovaAlertManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * Stop / +1 hour buttons on the cook notification.
 *
 * The command can take longer than a broadcast is allowed to run: "+1 hour" may need a
 * reconnect, then CMD_APC_SET_TIMER, its verification, and a CMD_APC_START fallback (~30 s
 * worst case). So the work runs in a process-level scope, and the receiver only holds the
 * broadcast open (goAsync) for a bounded time. The cook notification is the foreground
 * service's notification, so the process stays alive while the work finishes; the outcome is
 * reported by the work itself, never by a receiver timeout.
 */
@AndroidEntryPoint
class NotificationActionReceiver : BroadcastReceiver() {

    @Inject lateinit var repository: AnovaRepository
    @Inject lateinit var alertManager: AnovaAlertManager
    @Inject lateinit var guard: com.template.app.anova.CookGuard

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        when (action) {
            AnovaAlertManager.ACTION_STOP_SOUND -> { alertManager.stopAlertSound(); return }
            AnovaAlertManager.ACTION_GUARD_ACK, AnovaAlertManager.ACTION_GUARD_RESUME -> {
                // The process may have just been started for this tap: wait (bounded) until the
                // guard has handled it, so it isn't lost when the broadcast ends.
                alertManager.stopAlertSound()
                val alarm = intent.getStringExtra(com.template.app.anova.CookGuard.EXTRA_ALARM)
                    ?.let { n -> com.template.app.anova.CookGuard.Alarm.entries.firstOrNull { it.name == n } }
                val pending = goAsync()
                workScope.launch {
                    try {
                        if (action == AnovaAlertManager.ACTION_GUARD_ACK) guard.acknowledgeAndWait(alarm)
                        else guard.resumeNowAndWait()
                    } finally {
                        pending.finish()
                    }
                }
                return
            }
        }
        if (action != AnovaAlertManager.ACTION_STOP_COOK && action != AnovaAlertManager.ACTION_ADD_HOUR) return
        val pending = goAsync()
        val work = workScope.async {
            // The command runs detached in the transport (a timeout here can't cancel it), so a
            // timeout says nothing about the outcome: report failure only on a real "false".
            val ok = withTimeoutOrNull(WORK_TIMEOUT_MS) {
                if (!repository.ensureConnected(timeoutMs = 20_000L)) return@withTimeoutOrNull false
                if (action == AnovaAlertManager.ACTION_STOP_COOK) repository.stopCook() else repository.addHour()
            }
            if (ok == null) {
                AppLogger.w("NotificationAction", "$action still running after ${WORK_TIMEOUT_MS / 1000}s — not reporting")
            } else if (ok) {
                alertManager.cancel(AnovaAlertManager.NOTIFICATION_ID_ACTION_FAIL)
            } else {
                AppLogger.w("NotificationAction", "$action failed")
                alertManager.postEventAlert(
                    if (action == AnovaAlertManager.ACTION_STOP_COOK) "Couldn't stop the cook" else "Couldn't add an hour",
                    repository.lastCommandError ?: "The cooker didn't respond. Open the app to check the connection.",
                    AnovaAlertManager.NOTIFICATION_ID_ACTION_FAIL
                )
            }
        }
        workScope.launch {
            try {
                withTimeoutOrNull(RECEIVER_HOLD_MS) { work.await() }
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        /** Outlives any single broadcast; work here is bounded by [WORK_TIMEOUT_MS]. */
        val workScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        const val WORK_TIMEOUT_MS = 120_000L
        /** Stay well inside the shortest (foreground) broadcast window of ~10 s. */
        const val RECEIVER_HOLD_MS = 8_000L
    }
}
