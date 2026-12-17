package com.template.app.anova

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import com.template.app.logging.AppLogger
import com.template.app.notifications.AnovaAlertManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The phone settings an overnight cook depends on, checked against the phone's real state.
 *
 * Android can take a permission back on its own — an app update reset "full-screen
 * notifications" (issue #31), and phones put apps back to sleep. So the set that was fine is
 * remembered, and when one goes missing (after an update, at a cook-guard heartbeat) the user is
 * told at once, with a tap straight to the setting. The main screen also shows it during a cook.
 */
@Singleton
class PhoneReadiness @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: AnovaSettings,
    private val alertManager: AnovaAlertManager
) {
    /** [label]: the check as passed; [problem]: what's wrong when it fails; [lostMessage]: why it matters. */
    enum class Check(val label: String, val problem: String, val lostMessage: String) {
        BATTERY("Battery optimization off", "Battery optimization is back on",
            "Android may stop the app while you sleep."),
        BACKGROUND("Background activity allowed", "Background activity is restricted",
            "Battery is set to \"Restricted\" — the connection is cut in the background."),
        NOTIFICATIONS("Notifications on", "Notifications are off",
            "Alarms can't reach you."),
        LOCK_SCREEN("Alarm screen over the lock screen", "The lock-screen alarm is off",
            "An alarm won't wake the screen — it will only be a notification."),
        EXACT_ALARMS("Alarms & reminders allowed", "\"Alarms & reminders\" is off",
            "Cook-guard checks may run late while the phone sleeps."),
        VOLUME("Alarm volume on", "Alarm volume is 0",
            "Your alarm volume is 0 — alarms would be silent.")
    }

    private val _failing = MutableStateFlow(evaluate())
    /** Checks failing right now (as of the last [refresh]). */
    val failing: StateFlow<Set<Check>> = _failing.asStateFlow()

    private val mutex = Mutex()

    fun isOk(check: Check): Boolean = when (check) {
        Check.BATTERY -> context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
        // "Restricted" battery (Samsung: Settings → Apps → Anova → Battery) blocks background
        // work even when the app is otherwise exempt.
        Check.BACKGROUND -> isOk(Check.BATTERY) && !(Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true)
        // Notifications can be off with the permission granted, so ask the notification manager.
        Check.NOTIFICATIONS -> NotificationManagerCompat.from(context).areNotificationsEnabled()
        Check.LOCK_SCREEN -> Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true
        Check.EXACT_ALARMS -> Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
        Check.VOLUME -> (context.getSystemService(AudioManager::class.java)
            ?.getStreamVolume(AudioManager.STREAM_ALARM) ?: 1) > 0
    }

    fun evaluate(): Set<Check> = Check.entries.filterNot { isOk(it) }.toSet()

    /** Re-read the phone's state (cheap: a few system calls). */
    fun refresh(): Set<Check> = evaluate().also { _failing.value = it }

    /** The system screen that fixes [check] (null = nothing to open, e.g. volume). */
    fun fixIntent(check: Check): Intent? {
        val pkg = Uri.parse("package:${context.packageName}")
        return when (check) {
            Check.BATTERY -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).setData(pkg)
            Check.BACKGROUND -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(pkg)
            Check.NOTIFICATIONS -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            Check.LOCK_SCREEN -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).setData(pkg) else null
            Check.EXACT_ALARMS -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).setData(pkg) else null
            Check.VOLUME -> Intent(Settings.ACTION_SOUND_SETTINGS)
        }
    }

    /**
     * Compare with the last saved state. A permission that was fine and is now off was taken
     * away (by an update, the system or the user) — with [notify], say so with a notification
     * that opens the setting. Volume isn't saved: turning it down is a normal thing to do.
     * The first check ever only records.
     */
    suspend fun checkForLost(reason: String, notify: Boolean) = mutex.withLock {
        val failing = refresh()
        val permissions = Check.entries - Check.VOLUME
        val okNow = permissions.filterNot { it in failing }.map { it.name }.toSet()
        val before = settings.readinessOk()
        val lost = before?.let { prev -> permissions.filter { it.name in prev && it in failing } } ?: emptyList()
        if (failing.isNotEmpty()) AppLogger.i(TAG, "Readiness ($reason): not OK: ${failing.joinToString { it.name }}")
        if (lost.isNotEmpty()) {
            AppLogger.w(TAG, "Permission lost ($reason): ${lost.joinToString { it.name }}")
            if (notify) {
                val first = lost.first()
                alertManager.postReadinessLost(
                    title = if (lost.size == 1) first.problem
                            else "${lost.size} settings the cook guard needs were turned off",
                    message = (if (reason == REASON_UPDATE) "Android reset it when the app updated. " else "") +
                        lost.joinToString(" ") { it.lostMessage } + " Tap to turn it back on.",
                    fixIntent = fixIntent(first)
                )
            }
        }
        if (okNow != before) settings.setReadinessOk(okNow)
    }

    companion object {
        private const val TAG = "PhoneReadiness"
        const val REASON_UPDATE = "app updated"
    }
}
