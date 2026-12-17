package com.template.app.update

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.template.app.BuildConfig
import com.template.app.MainActivity
import com.template.app.R
import com.template.app.logging.AppLogger
import com.template.app.logging.DebugSettings
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps the app up to date from GitHub Releases, without fuss:
 *
 * - **Checks by itself**: whenever the app is opened (at most every [MIN_CHECK_GAP_MS]) and
 *   every [PERIOD_MS] in the background. Before, it only checked when the activity was created
 *   from scratch — rare, since the monitoring service keeps the process alive.
 * - **Installs in one tap**: through a [PackageInstaller] session with
 *   `USER_ACTION_NOT_REQUIRED` (Android 12+), an app updating itself is installed with no
 *   system dialog. Android shows its confirmation only if it insists (older Android, or the
 *   app's first install wasn't its own) — then it's shown once and later updates are silent.
 * - A background find posts a notification with an **Install** button.
 *
 * The app closes while it's replaced; [onUpdated] (from the boot receiver) posts "Updated"
 * with a tap to reopen, and the monitoring service and cook guard come back by themselves.
 */
@Singleton
class AutoUpdater @Inject constructor(
    @ApplicationContext private val context: Context,
    private val updateManager: AppUpdateManager,
    private val debugSettings: DebugSettings
) {
    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Available(val info: UpdateInfo) : State
        data class Installing(val info: UpdateInfo, val step: String) : State
        data class Failed(val info: UpdateInfo?, val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val checkLock = Mutex()
    @Volatile private var lastCheckMs = 0L
    @Volatile private var notifiedVersion: String? = null

    /**
     * Look for a newer release. [force] = the user asked (ignores the setting and the gap);
     * [fromBackground] = no one is looking, so a find is posted as a notification.
     */
    suspend fun check(force: Boolean, fromBackground: Boolean = false): UpdateInfo? = checkLock.withLock {
        if (_state.value is State.Installing) return null
        if (!force) {
            if (!debugSettings.autoUpdateEnabled.first()) return null
            val since = SystemClock.elapsedRealtime() - lastCheckMs
            if (lastCheckMs != 0L && since < MIN_CHECK_GAP_MS) return (_state.value as? State.Available)?.info
        }
        if (force) _state.value = State.Checking
        val info = updateManager.checkForUpdate()
        lastCheckMs = SystemClock.elapsedRealtime()
        _state.value = when {
            info != null -> State.Available(info)
            force -> State.UpToDate
            else -> if (_state.value is State.Available) State.Idle else _state.value.takeUnless { it is State.Checking } ?: State.Idle
        }
        if (info != null && fromBackground && notifiedVersion != info.version) {
            notifiedVersion = info.version
            postAvailable(info)
        }
        info
    }

    fun checkInBackground(force: Boolean = false) {
        scope.launch { runCatching { check(force) }.onFailure { AppLogger.w(TAG, "Update check failed: ${it.message}") } }
    }

    /** Install the latest release (checking first if nothing is known yet). */
    fun installLatest() {
        scope.launch {
            val info = (_state.value as? State.Available)?.info ?: check(force = true)
            if (info != null) install(info) else if (_state.value !is State.UpToDate)
                _state.value = State.Failed(null, "Couldn't find the update. Check the GitHub token in Settings.")
        }
    }

    /** Download [info] and install it — no prompts where Android allows it. */
    fun install(info: UpdateInfo) {
        if (_state.value is State.Installing) return
        _state.value = State.Installing(info, "Downloading…")
        scope.launch {
            try {
                if (!context.packageManager.canRequestPackageInstalls()) {
                    // One-time system permission: without it Android refuses any install.
                    _state.value = State.Failed(info, "Allow \"Install unknown apps\" for Anova (opening it now), then tap Install again.")
                    context.startActivity(
                        Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            android.net.Uri.parse("package:${context.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                    return@launch
                }
                val apk = updateManager.downloadApk(info.downloadUrl)
                    ?: run { _state.value = State.Failed(info, "Download failed. Check the connection and the GitHub token."); return@launch }
                _state.value = State.Installing(info, "Installing…")
                AppLogger.i(TAG, "Installing v${info.version} (${apk.length()} bytes)")
                val installer = context.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(context.packageName)
                    setSize(apk.length())
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                    }
                }
                val sessionId = installer.createSession(params)
                installer.openSession(sessionId).use { session ->
                    session.openWrite("base.apk", 0, apk.length()).use { out ->
                        apk.inputStream().use { it.copyTo(out) }
                        session.fsync(out)
                    }
                    val status = PendingIntent.getBroadcast(
                        context, sessionId,
                        Intent(context, UpdateStatusReceiver::class.java).setAction(ACTION_INSTALL_STATUS),
                        // Mutable: the installer adds the result to it.
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                    )
                    session.commit(status.intentSender)
                }
                // If it installs silently this process is replaced moments from now.
            } catch (e: Exception) {
                AppLogger.e(TAG, "Install failed", e)
                _state.value = State.Failed(info, "Install failed: ${e.message}")
            }
        }
    }

    /** From [UpdateStatusReceiver]: the installer's answer. */
    internal fun onInstallStatus(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val info = (_state.value as? State.Installing)?.info
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Android wants a confirmation this time (see the class doc): show it.
                AppLogger.i(TAG, "Installer asks for confirmation")
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        .onFailure { _state.value = State.Failed(info, "Couldn't open the installer: ${it.message}") }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> AppLogger.i(TAG, "Update installed")
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                AppLogger.i(TAG, "Update cancelled")
                _state.value = info?.let { State.Available(it) } ?: State.Idle
            }
            else -> {
                AppLogger.w(TAG, "Update failed: status=$status $message")
                _state.value = State.Failed(info, "Update failed${message?.let { ": $it" } ?: ""}")
            }
        }
    }

    fun clearFailure() {
        val s = _state.value
        if (s is State.Failed) _state.value = s.info?.let { State.Available(it) } ?: State.Idle
        if (s is State.UpToDate) _state.value = State.Idle
    }

    /** Arm the background check (idempotent; re-armed on boot / update / app start). */
    fun armPeriodicCheck() {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        am.setInexactRepeating(
            AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + FIRST_BACKGROUND_CHECK_MS,
            PERIOD_MS, periodicIntent()
        )
    }

    private fun periodicIntent(): PendingIntent = PendingIntent.getBroadcast(
        context, REQUEST_PERIODIC,
        Intent(context, UpdateCheckReceiver::class.java).setAction(ACTION_PERIODIC_CHECK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun channel(): String {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "App updates", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = "A new version is available, or was just installed" })
        }
        return CHANNEL
    }

    /** Opens the app and installs ([MainActivity] reads [EXTRA_INSTALL_UPDATE]). */
    private fun installTapIntent(): PendingIntent = PendingIntent.getActivity(
        context, REQUEST_INSTALL_TAP,
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(EXTRA_INSTALL_UPDATE, true),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun postAvailable(info: UpdateInfo) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, NotificationCompat.Builder(context, channel())
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Anova v${info.version} is available")
            .setContentText("Tap Install — it updates in place, your cook and settings are kept.")
            .setContentIntent(installTapIntent())
            .addAction(0, "Install", installTapIntent())
            .setAutoCancel(true)
            .build())
    }

    /** After the app was replaced: say so, with a tap to reopen it. */
    fun onUpdated() {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancel(NOTIFICATION_ID)
        nm.notify(NOTIFICATION_ID, NotificationCompat.Builder(context, channel())
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Anova updated to v${BuildConfig.VERSION_NAME}")
            .setContentText("Tap to open.")
            .setContentIntent(PendingIntent.getActivity(
                context, REQUEST_OPEN,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            ))
            .setAutoCancel(true)
            .build())
    }

    companion object {
        private const val TAG = "AutoUpdater"
        const val EXTRA_INSTALL_UPDATE = "com.template.app.extra.INSTALL_UPDATE"
        const val ACTION_INSTALL_STATUS = "com.template.app.ACTION_UPDATE_INSTALL_STATUS"
        const val ACTION_PERIODIC_CHECK = "com.template.app.ACTION_UPDATE_CHECK"
        private const val CHANNEL = "channel_app_updates"
        private const val NOTIFICATION_ID = 1014
        private const val REQUEST_PERIODIC = 4000
        private const val REQUEST_INSTALL_TAP = 4001
        private const val REQUEST_OPEN = 4002
        /** Opening the app checks at most this often. */
        const val MIN_CHECK_GAP_MS = 30 * 60_000L
        /** Background check interval (inexact: Android batches it). */
        const val PERIOD_MS = 6 * 3_600_000L
        private const val FIRST_BACKGROUND_CHECK_MS = 15 * 60_000L
    }
}

/** The installer's result for a session started by [AutoUpdater.install]. */
@AndroidEntryPoint
class UpdateStatusReceiver : BroadcastReceiver() {
    @Inject lateinit var updater: AutoUpdater
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == AutoUpdater.ACTION_INSTALL_STATUS) updater.onInstallStatus(context, intent)
    }
}

/** The periodic background check. */
@AndroidEntryPoint
class UpdateCheckReceiver : BroadcastReceiver() {
    @Inject lateinit var updater: AutoUpdater
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AutoUpdater.ACTION_PERIODIC_CHECK) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try { updater.check(force = false, fromBackground = true) }
            catch (e: Exception) { AppLogger.w("AutoUpdater", "Background check failed: ${e.message}") }
            finally { pending.finish() }
        }
    }
}
