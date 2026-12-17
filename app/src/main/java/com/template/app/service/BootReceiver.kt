package com.template.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.template.app.anova.AnovaSettings
import com.template.app.logging.AppLogger
import com.template.app.schedule.AnovaScheduler
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * After a reboot (or an app update): re-arm schedule alarms — Android drops all alarms on
 * reboot — and reconnect if the user was connected before.
 */
@AndroidEntryPoint
class BootReceiver : BroadcastReceiver() {

    @Inject lateinit var settings: AnovaSettings
    @Inject lateinit var scheduler: AnovaScheduler
    @Inject lateinit var readiness: com.template.app.anova.PhoneReadiness
    @Inject lateinit var updater: com.template.app.update.AutoUpdater

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                scheduler.rescheduleAll()
                updater.armPeriodicCheck()
                if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) updater.onUpdated()
                // Android can reset a permission on update (issue #31: full-screen alarms):
                // tell the user now rather than find out at 3 a.m.
                readiness.checkForLost(
                    if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) com.template.app.anova.PhoneReadiness.REASON_UPDATE
                    else "phone restarted",
                    notify = true
                )
                if (settings.autoReconnectOnBoot.first()) {
                    val serviceIntent = Intent(context, AnovaMonitorService::class.java)
                        .putExtra(AnovaMonitorService.EXTRA_AUTO_CONNECT, true)
                    context.startForegroundService(serviceIntent)
                }
            } catch (e: Exception) {
                AppLogger.w("BootReceiver", "Startup work failed: ${e.message}")
            } finally {
                pending.finish()
            }
        }
    }
}
