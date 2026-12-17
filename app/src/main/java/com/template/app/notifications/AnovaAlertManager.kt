package com.template.app.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.template.app.AppConfig
import com.template.app.MainActivity
import com.template.app.R
import com.template.app.anova.AnovaSettings
import com.template.app.logging.AppLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AnovaAlertManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val anovaSettings: AnovaSettings
) {
    private val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Cached sound URI from user settings. Updated via a background collector. */
    @Volatile private var cachedSoundUri: String? = null
    @Volatile private var activeRingtone: Ringtone? = null
    @Volatile private var soundStopJob: kotlinx.coroutines.Job? = null
    /** Vibration preference — picks which of the two alert-channel variants is used. */
    @Volatile private var vibrate = true

    init {
        scope.launch {
            anovaSettings.alertSoundUri.collect { uri -> cachedSoundUri = uri }
        }
    }

    companion object {
        const val NOTIFICATION_ID_COOK_STATUS = 1000
        const val NOTIFICATION_ID_TEMP_MIN    = 1001
        const val NOTIFICATION_ID_TEMP_MAX    = 1002
        const val NOTIFICATION_ID_COOK_DONE   = 1003
        const val NOTIFICATION_ID_OFFLINE     = 1004
        const val NOTIFICATION_ID_TEMP_TARGET = 1005
        const val NOTIFICATION_ID_SERVICE     = 1006
        const val NOTIFICATION_ID_COOK_START  = 1008
        const val NOTIFICATION_ID_AUTH        = 1009
        const val NOTIFICATION_ID_ACTION_FAIL = 1010
        /** Cook-guard info ("resumed", "back online"). Guard alarms use 1020–1029. */
        const val NOTIFICATION_ID_GUARD_INFO  = 1011
        const val NOTIFICATION_ID_TEST_ALARM  = 1012
        /** A permission the cook guard needs was taken away (e.g. reset by an app update). */
        const val NOTIFICATION_ID_READINESS   = 1013
        /** Schedule failures use this base + (schedule id % 1000) so several don't overwrite each other. */
        const val NOTIFICATION_ID_SCHED_FAIL_BASE = 2000
        private const val STOP_SOUND_REQUEST = 3000
        /** On the full-screen alarm intent: the alarm, not the user, brought the app up. */
        const val EXTRA_ALARM_SCREEN = "com.template.app.extra.ALARM_SCREEN"
        private const val VIBRATE_SUFFIX = "_v2_vibrate"
        private const val QUIET_SUFFIX = "_v2_quiet"

        const val ACTION_STOP_COOK  = "com.template.app.ACTION_STOP_COOK"
        const val ACTION_ADD_HOUR   = "com.template.app.ACTION_ADD_HOUR"
        /** Sent when an alert is swiped away: stop its sound. */
        const val ACTION_STOP_SOUND = "com.template.app.ACTION_STOP_SOUND"
        /** Cook-guard alarm buttons. */
        const val ACTION_GUARD_ACK    = "com.template.app.ACTION_GUARD_ACK"
        const val ACTION_GUARD_RESUME = "com.template.app.ACTION_GUARD_RESUME"
        /** A critical alarm's sound loops this long per ring (then repeats with the alarm). */
        private const val CRITICAL_SOUND_MS = 60_000L

        /**
         * AudioAttributes used when playing alert sounds directly via RingtoneManager.
         * USAGE_ALARM bypasses silent mode and DND on all OEMs. We play sound outside
         * the notification channel to avoid OEM overrides of channel sounds.
         */
        private val ALARM_AUDIO = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }

    /**
     * Plays the user's chosen alert sound via RingtoneManager on STREAM_ALARM,
     * which bypasses silent mode, DND, and mute on all Android OEMs.
     */
    private fun playAlertSound(channelId: String, loopForMs: Long = 0L) {
        // The sound bypasses the notification system, so honour its switches here: if the
        // user turned off notifications, or this kind of alert, it must stay silent too.
        if (!canAlertOn(channelId)) {
            AppLogger.i("AnovaAlertManager", "Alert sound skipped — notifications or channel off")
            return
        }
        activeRingtone?.stop()
        val uri = cachedSoundUri?.let { Uri.parse(it) } ?: Settings.System.DEFAULT_ALARM_ALERT_URI
        val ringtone = RingtoneManager.getRingtone(context, uri) ?: return
        ringtone.audioAttributes = ALARM_AUDIO
        if (loopForMs > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) ringtone.isLooping = true
        activeRingtone = ringtone
        ringtone.play()
        if (loopForMs > 0) {
            soundStopJob?.cancel()
            soundStopJob = scope.launch {
                kotlinx.coroutines.delay(loopForMs)
                if (activeRingtone === ringtone) stopAlertSound()
            }
        }
    }

    /** True if notifications are allowed for the app and [channelId] is not turned off. */
    private fun canAlertOn(channelId: String): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        val ch = nm.getNotificationChannel(channelId) ?: return true
        return ch.importance != NotificationManager.IMPORTANCE_NONE
    }

    /** Stop an alarm sound that is still playing (alarm tones can run for a long time). */
    fun stopAlertSound() {
        soundStopJob?.cancel()
        activeRingtone?.stop()
        activeRingtone = null
    }

    private fun tapIntent(id: Int): PendingIntent = PendingIntent.getActivity(
        context, id,
        Intent(context, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    /** Opens the app on its alarm screen — over the lock screen, waking the display. */
    private fun fullScreenIntent(id: Int): PendingIntent = PendingIntent.getActivity(
        context, id + 300,
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            putExtra(EXTRA_ALARM_SCREEN, true)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun broadcastIntent(action: String, id: Int, alarmName: String? = null): PendingIntent = PendingIntent.getBroadcast(
        context, id,
        Intent(action).setPackage(context.packageName).apply {
            if (alarmName != null) putExtra(com.template.app.anova.CookGuard.EXTRA_ALARM, alarmName)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    // ── Cook-active persistent notification ────────────────────────────────────

    fun buildCookNotification(currentTemp: Float?, targetTemp: Float?, timerMinutes: Int?, unitSymbol: String): android.app.Notification {
        val tempStr   = if (currentTemp != null) "%.1f%s".format(currentTemp, unitSymbol) else "– –"
        val targetStr = if (targetTemp != null) " → %.1f%s".format(targetTemp, unitSymbol) else ""
        val timerStr  = if (timerMinutes != null) {
            val h = timerMinutes / 60; val m = timerMinutes % 60
            if (h > 0) "%dh %02dm remaining".format(h, m) else "%dm remaining".format(m)
        } else ""
        return NotificationCompat.Builder(context, AppConfig.NOTIFICATION_CHANNEL_COOK_STATUS)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Anova running  $tempStr$targetStr")
            .setContentText(timerStr.ifBlank { "Cook in progress" })
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(tapIntent(NOTIFICATION_ID_COOK_STATUS))
            .addAction(0, "Stop", broadcastIntent(ACTION_STOP_COOK, NOTIFICATION_ID_COOK_STATUS))
            .addAction(0, "+1 hour", broadcastIntent(ACTION_ADD_HOUR, NOTIFICATION_ID_COOK_STATUS + 1))
            .build()
    }

    fun updateCookNotification(currentTemp: Float?, targetTemp: Float?, timerMinutes: Int?, unitSymbol: String) {
        nm.notify(NOTIFICATION_ID_COOK_STATUS, buildCookNotification(currentTemp, targetTemp, timerMinutes, unitSymbol))
    }

    fun cancelCookNotification() = nm.cancel(NOTIFICATION_ID_COOK_STATUS)

    // ── Threshold alerts (alarm channel — bypasses DND + hardware silent) ──────

    fun postTempAlert(message: String, notificationId: Int) {
        val channel = alarmChannelId()
        val n = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Anova Temperature Alert")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(tapIntent(notificationId))
            .setDeleteIntent(broadcastIntent(ACTION_STOP_SOUND, STOP_SOUND_REQUEST))
            .setAutoCancel(true)
            .build()
        nm.notify(notificationId, n)
        playAlertSound(channel)
    }

    // ── Event alerts (cook finished, offline, started — also bypasses DND) ────

    fun postEventAlert(title: String, message: String, notificationId: Int) {
        val channel = alertsChannelId()
        val n = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(message)
            // Messages like "token rejected" are longer than one line.
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(tapIntent(notificationId))
            .setDeleteIntent(broadcastIntent(ACTION_STOP_SOUND, STOP_SOUND_REQUEST))
            .setAutoCancel(true)
            .build()
        nm.notify(notificationId, n)
        playAlertSound(channel)
    }

    fun cancel(notificationId: Int) = nm.cancel(notificationId)

    /**
     * A setting the cook guard needs was turned off. Tapping opens that system setting
     * directly ([fixIntent]; the app if there's none). A heads-up, not the alarm loop.
     */
    fun postReadinessLost(title: String, message: String, fixIntent: Intent?) {
        val channel = alertsChannelId()
        val tap = fixIntent?.let {
            PendingIntent.getActivity(
                context, NOTIFICATION_ID_READINESS,
                Intent(it).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } ?: tapIntent(NOTIFICATION_ID_READINESS)
        nm.notify(NOTIFICATION_ID_READINESS, NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build())
    }

    // ── Cook-guard critical alarms ────────────────────────────────────────────

    /**
     * A cook-protection alarm: alarm channel (through Silent/DND), sound looping for up to a
     * minute, an Acknowledge button (and Resume for a stopped cook). Swiping it away only
     * stops the sound — it rings again until acknowledged. [silent] updates the text only.
     */
    fun postCriticalAlarm(notificationId: Int, title: String, message: String, withResume: Boolean, silent: Boolean, alarmName: String) {
        val channel = alarmChannelId()
        val b = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(tapIntent(notificationId))
            .setDeleteIntent(broadcastIntent(ACTION_STOP_SOUND, STOP_SOUND_REQUEST))
            .setOnlyAlertOnce(silent)
            .addAction(0, "Acknowledge", broadcastIntent(ACTION_GUARD_ACK, notificationId + 100, alarmName))
        if (withResume) b.addAction(0, "Resume cook", broadcastIntent(ACTION_GUARD_RESUME, notificationId + 200, alarmName))
        // A new alarm wakes the screen and shows the red alarm screen, even when locked
        // (Android 14+ asks the user to allow this; Settings checks it).
        if (!silent) b.setFullScreenIntent(fullScreenIntent(notificationId), true)
        nm.notify(notificationId, b.build())
        if (!silent) playAlertSound(channel, loopForMs = CRITICAL_SOUND_MS)
    }

    /** Pre-night check: a short alarm exactly like a real one, to confirm it can be heard. */
    fun postTestAlarm() {
        val channel = alarmChannelId()
        nm.notify(NOTIFICATION_ID_TEST_ALARM, NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Test alarm")
            .setContentText("This is how a cook alarm sounds. It stops by itself in 5 seconds.")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setDeleteIntent(broadcastIntent(ACTION_STOP_SOUND, STOP_SOUND_REQUEST))
            .setAutoCancel(true)
            .build())
        playAlertSound(channel, loopForMs = 5_000L)
    }

    /** True if alarms can be heard: alarm volume above zero. */
    fun alarmVolumeOk(): Boolean {
        val am = context.getSystemService(android.media.AudioManager::class.java) ?: return true
        return am.getStreamVolume(android.media.AudioManager.STREAM_ALARM) > 0
    }

    fun cancelTempAlerts() {
        nm.cancel(NOTIFICATION_ID_TEMP_MIN)
        nm.cancel(NOTIFICATION_ID_TEMP_MAX)
    }

    // ── Channel management ────────────────────────────────────────────────────

    private fun alarmChannelId() = AppConfig.NOTIFICATION_CHANNEL_ALARM + if (vibrate) VIBRATE_SUFFIX else QUIET_SUFFIX
    private fun alertsChannelId() = AppConfig.NOTIFICATION_CHANNEL_ALERTS + if (vibrate) VIBRATE_SUFFIX else QUIET_SUFFIX

    /**
     * Make sure the alert channels for the [vibrate] preference exist.
     *
     * A channel's vibration can't be changed once created, and deleting + recreating the same
     * ID brings back its old settings (and wiped any change the user made in system settings
     * on every app start). So each preference gets its own channel ID: creating an existing
     * one is a no-op that keeps the user's tweaks, and only the unused variant is removed.
     * Sound is not in the channel — it's played directly via RingtoneManager (see
     * [playAlertSound]) so OEM channel-sound overrides cannot interfere.
     */
    fun ensureAlertChannels(vibrate: Boolean) {
        this.vibrate = vibrate
        createAlarmChannel(alarmChannelId(), vibrate)
        createAlertsChannel(alertsChannelId(), vibrate)
        val unused = if (vibrate) QUIET_SUFFIX else VIBRATE_SUFFIX
        listOf(
            AppConfig.NOTIFICATION_CHANNEL_ALARM, AppConfig.NOTIFICATION_CHANNEL_ALERTS,   // pre-versioned IDs
            AppConfig.NOTIFICATION_CHANNEL_ALARM + unused, AppConfig.NOTIFICATION_CHANNEL_ALERTS + unused
        ).forEach { id -> if (nm.getNotificationChannel(id) != null) nm.deleteNotificationChannel(id) }
    }

    private fun createAlarmChannel(id: String, vibrate: Boolean) {
        nm.createNotificationChannel(
            NotificationChannel(id, "Temperature Alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Critical temperature threshold alerts — sounds even in Silent, DND, and Mute modes"
                setBypassDnd(true)
                setSound(null, null)  // Sound played separately via RingtoneManager on STREAM_ALARM
                enableVibration(vibrate)
            }
        )
    }

    private fun createAlertsChannel(id: String, vibrate: Boolean) {
        nm.createNotificationChannel(
            NotificationChannel(id, "Anova Events", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Cook finished, target reached, offline, sign-in problems — sounds even in Silent, DND, and Mute modes"
                setBypassDnd(true)
                setSound(null, null)  // Sound played separately via RingtoneManager on STREAM_ALARM
                enableVibration(vibrate)
            }
        )
    }

    // ── Foreground service notification ───────────────────────────────────────

    fun buildServiceNotification() = NotificationCompat.Builder(context, AppConfig.NOTIFICATION_CHANNEL_SERVICE)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle("Anova Monitor")
        .setContentText("Monitoring your device in the background")
        .setSilent(true)
        .setOngoing(true)
        .setContentIntent(tapIntent(NOTIFICATION_ID_SERVICE))
        .build()
}
