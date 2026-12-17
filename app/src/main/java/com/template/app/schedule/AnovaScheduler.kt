package com.template.app.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.template.app.anova.AnovaRepository
import com.template.app.anova.AnovaSettings
import com.template.app.logging.AppLogger
import com.template.app.notifications.AnovaAlertManager
import com.template.app.service.AnovaMonitorService
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "AnovaScheduler"
const val ACTION_SCHEDULE_FIRE = "com.template.app.ACTION_SCHEDULE_FIRE"
private const val EXTRA_SCHEDULE_ID = "schedule_id"

/** Pure timing rules for a pending schedule (unit-tested). */
object ScheduleRules {
    /**
     * How late a schedule may still run. Beyond this (phone was off, app killed) it is marked
     * missed instead — starting a cook hours late, or stopping one the user has since
     * restarted, would be surprising and potentially unsafe.
     */
    const val MISSED_GRACE_MS = 15 * 60_000L

    enum class Decision { NOT_DUE, RUN, MISSED }

    fun decide(scheduledAtMs: Long, nowMs: Long, graceMs: Long = MISSED_GRACE_MS): Decision = when {
        scheduledAtMs > nowMs           -> Decision.NOT_DUE
        nowMs - scheduledAtMs > graceMs -> Decision.MISSED
        else                            -> Decision.RUN
    }
}

/**
 * One-time START/STOP schedules.
 *
 * Flow: an exact alarm fires [ScheduleAlarmReceiver] → it starts [AnovaMonitorService] (allowed
 * from an exact alarm) → the service calls [runDue]. Running inside the foreground service
 * keeps the process alive for the connect + retry loop, which can take minutes; the old
 * implementation ran it from a bare BroadcastReceiver and never connected first, so a
 * schedule only worked if the app happened to be connected already.
 */
@Singleton
class AnovaScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val scheduleDao: ScheduleDao,
    private val repository: AnovaRepository,
    private val settings: AnovaSettings,
    private val alertManager: AnovaAlertManager
) {
    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val runMutex = Mutex()

    private val _busy = MutableStateFlow(false)
    /** True while due schedules are being executed (the service must stay alive). */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    // ── Public API ────────────────────────────────────────────────────────────

    /** Exact alarms allowed? If not, schedules may fire several minutes late. */
    fun canScheduleExact(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()

    fun schedule(entry: ScheduleEntry) {
        scope.launch {
            val id = scheduleDao.insert(entry.copy(id = 0, isPending = true, status = ScheduleEntry.STATUS_PENDING, resultMessage = null))
            setAlarm(id, entry.scheduledAtMs)
            AppLogger.i(TAG, "Scheduled ${entry.type} at ${Date(entry.scheduledAtMs)} id=$id")
        }
    }

    /** Replace a pending schedule's time/parameters. */
    fun update(entry: ScheduleEntry) {
        scope.launch {
            cancelAlarm(entry.id)
            scheduleDao.update(entry.copy(isPending = true, status = ScheduleEntry.STATUS_PENDING, resultMessage = null))
            setAlarm(entry.id, entry.scheduledAtMs)
            AppLogger.i(TAG, "Updated schedule id=${entry.id} → ${entry.type} at ${Date(entry.scheduledAtMs)}")
        }
    }

    fun delete(entry: ScheduleEntry) {
        scope.launch {
            cancelAlarm(entry.id)
            scheduleDao.delete(entry)
        }
    }

    /**
     * Re-arm alarms for all pending schedules (alarms are lost on reboot) and handle any that
     * came due while we couldn't run. Safe to call repeatedly.
     */
    fun rescheduleAll() {
        scope.launch {
            val now = System.currentTimeMillis()
            scheduleDao.purgeOld(now - 30L * 24 * 60 * 60_000L)
            val pending = scheduleDao.getPendingList()
            pending.filter { it.scheduledAtMs > now }.forEach { setAlarm(it.id, it.scheduledAtMs) }
            if (pending.any { it.scheduledAtMs <= now }) startServiceToRun()
            AppLogger.i(TAG, "Re-armed ${pending.count { it.scheduledAtMs > now }} schedule alarm(s)")
        }
    }

    /** Execute every due schedule. Serialised so overlapping alarms can't run one twice. */
    fun runDue(): Job = scope.launch {
        runMutex.withLock {
            _busy.value = true
            try {
                while (true) {
                    val next = scheduleDao.getDueSchedules(System.currentTimeMillis()).firstOrNull() ?: break
                    try {
                        execute(next)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Never leave the entry PENDING (it would be picked again forever, or
                        // later shown as "missed") and never crash the process.
                        AppLogger.e(TAG, "Schedule id=${next.id} crashed: ${e.message}")
                        val marked = runCatching {
                            scheduleDao.markFinished(next.id, ScheduleEntry.STATUS_FAILED, "Internal error: ${e.message}")
                        }
                        if (marked.isFailure) break
                    }
                }
            } finally {
                _busy.value = false
            }
        }
    }

    // ── Execution ─────────────────────────────────────────────────────────────

    private suspend fun execute(entry: ScheduleEntry) {
        val now = System.currentTimeMillis()
        val label = describe(entry)
        when (ScheduleRules.decide(entry.scheduledAtMs, now)) {
            ScheduleRules.Decision.NOT_DUE -> return
            ScheduleRules.Decision.MISSED -> {
                AppLogger.w(TAG, "Schedule id=${entry.id} missed (${(now - entry.scheduledAtMs) / 60_000} min late)")
                scheduleDao.markFinished(entry.id, ScheduleEntry.STATUS_MISSED, "Phone was off or the app couldn't run at the scheduled time")
                notifyFailure(entry.id, "Scheduled ${entry.type.lowercase()} missed", "$label didn't run — the phone was off or the app was stopped at that time.")
                return
            }
            ScheduleRules.Decision.RUN -> Unit
        }

        AppLogger.i(TAG, "Running schedule id=${entry.id}: $label")
        val maxRetries = settings.schedulerMaxRetries.first().coerceIn(0, 20)
        val retryMs    = settings.schedulerRetryMs.first().coerceIn(10_000L, 30 * 60_000L)
        var lastError = "Device unreachable"

        for (attempt in 0..maxRetries) {
            if (attempt > 0) {
                AppLogger.w(TAG, "Schedule id=${entry.id} retry $attempt/$maxRetries in ${retryMs / 1000}s")
                delay(retryMs)
            }
            if (!repository.ensureConnected(timeoutMs = 45_000L)) {
                lastError = repository.deviceState.value.connectionError ?: "Couldn't connect to the cooker"
                continue
            }
            val ok = when (entry.type) {
                ScheduleEntry.TYPE_START -> repository.startCook(entry.targetTemp, entry.timerSeconds)
                ScheduleEntry.TYPE_STOP  -> repository.stopCook()
                else -> { lastError = "Unknown schedule type ${entry.type}"; break }
            }
            if (ok) {
                AppLogger.i(TAG, "Schedule id=${entry.id} done on attempt ${attempt + 1}")
                scheduleDao.markFinished(entry.id, ScheduleEntry.STATUS_DONE, null)
                return
            }
            lastError = "The cooker didn't accept the command"
        }

        AppLogger.e(TAG, "Schedule id=${entry.id} failed: $lastError")
        scheduleDao.markFinished(entry.id, ScheduleEntry.STATUS_FAILED, lastError)
        notifyFailure(entry.id, "Schedule failed", "Could not ${entry.type.lowercase()} the cooker ($label): $lastError.")
    }

    private suspend fun notifyFailure(id: Long, title: String, message: String) {
        if (settings.alertScheduleFailed.first()) {
            alertManager.postEventAlert(title, message,
                AnovaAlertManager.NOTIFICATION_ID_SCHED_FAIL_BASE + (id % 1000).toInt())
        }
    }

    private fun describe(entry: ScheduleEntry): String =
        "${entry.type.lowercase()} at ${SimpleDateFormat("EEE HH:mm", Locale.getDefault()).format(Date(entry.scheduledAtMs))}"

    // ── Alarms ────────────────────────────────────────────────────────────────

    private fun startServiceToRun() {
        try {
            context.startForegroundService(
                Intent(context, AnovaMonitorService::class.java).setAction(AnovaMonitorService.ACTION_RUN_SCHEDULES)
            )
        } catch (e: Exception) {
            // Background-start restrictions: run directly; the process may still be alive.
            AppLogger.w(TAG, "Couldn't start service for schedules (${e.message}) — running inline")
            runDue()
        }
    }

    private fun setAlarm(id: Long, atMs: Long) {
        val pi = pendingIntent(id)
        try {
            if (canScheduleExact()) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
            } else {
                AppLogger.w(TAG, "Exact alarms not permitted — schedule id=$id may fire late")
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
            }
        } catch (e: SecurityException) {
            AppLogger.w(TAG, "Exact alarm permission denied, using inexact: ${e.message}")
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
        }
    }

    private fun cancelAlarm(id: Long) = alarmManager.cancel(pendingIntent(id))

    private fun pendingIntent(id: Long): PendingIntent {
        val intent = Intent(ACTION_SCHEDULE_FIRE).setPackage(context.packageName)
            .putExtra(EXTRA_SCHEDULE_ID, id)
        return PendingIntent.getBroadcast(context, id.toInt(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    /** Called by the receiver when an alarm fires. */
    internal fun onAlarm() = startServiceToRun()
}

@AndroidEntryPoint
class ScheduleAlarmReceiver : BroadcastReceiver() {
    @Inject lateinit var scheduler: AnovaScheduler

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_SCHEDULE_FIRE) {
            AppLogger.i(TAG, "Schedule alarm fired")
            scheduler.onAlarm()
        }
    }
}
