package com.template.app.anova

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.template.app.logging.AppLogger
import com.template.app.notifications.AnovaAlertManager
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "CookGuard"

/**
 * Protects a running cook overnight. While a cook runs (and after it stops unexpectedly) it
 * raises **critical alarms** — loud, through Silent/DND, repeating every 2 min until
 * acknowledged — when the cook stops, the cooker goes offline, the connection is lost, the data
 * goes stale, the water stays below the food-safety line, or the cooker reports low water or a
 * fault. Optionally it restarts a cook that stopped unexpectedly.
 *
 * Design rules:
 * - **Every deadline is wall-clock**, measured from persisted timestamps (last fresh reading,
 *   when the cooker went offline, when it went idle) and re-checked on every event and every
 *   wake-up. In-process timers (`delay`) freeze in deep sleep, so no deadline depends on one.
 * - The set of alarms is **recomputed** from the session each time ([evaluate]), so alarms come
 *   back after a process restart instead of being lost with memory.
 * - A system alarm ([GuardHeartbeatReceiver]) wakes the app every few minutes during a cook.
 * - All state changes run one at a time on a single event queue.
 */
@Singleton
class CookGuard @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: AnovaSettings,
    private val alertManager: AnovaAlertManager
) {
    /** What the guard needs from the repository (set via [attach]). */
    interface Controller {
        val deviceState: StateFlow<AnovaDeviceState>
        val lastCommandError: String?
        /** When this app last asked the cooker to stop (0 = never). */
        val userStopAtMs: Long
        /** A temperature/timer change from this app may be restarting the cook right now. */
        val changeInFlight: Boolean
        /** Restart the cook; [stillWanted] is checked right before the command is sent. */
        suspend fun resumeCook(targetC: Float, timerSeconds: Int?, stillWanted: () -> Boolean): Boolean
        /** Get a waiting reconnect going now, or replace a connection that went quiet. */
        fun forceReconnect()
        /** Make sure monitoring is running (after the process was restarted). */
        fun ensureMonitoring()
    }

    enum class Alarm(val notificationId: Int) {
        STOPPED(1020), COOKER_OFFLINE(1021), CONNECTION_LOST(1022), NO_READINGS(1023), LOW_TEMP(1024),
        LOW_WATER(1025), HEATER_FAULT(1026)
    }

    /** The cook being protected. Persisted as JSON (names fixed for the minified build). */
    data class Session(
        @SerializedName("targetC") val targetC: Float,
        @SerializedName("timerEndsAtMs") val timerEndsAtMs: Long?,
        @SerializedName("startedAtMs") val startedAtMs: Long,
        @SerializedName("reachedTarget") val reachedTarget: Boolean = false,
        /** Phone time of the last fresh reading — the dead-man timer for every outage. */
        @SerializedName("lastFreshAtMs") val lastFreshAtMs: Long = 0L,
        /** The cloud's own time of that reading (0 = none) — a replayed older state isn't fresh. */
        @SerializedName("lastCloudAtMs") val lastCloudAtMs: Long = 0L,
        /** Last time the cook was seen running (bounds "finished" after the timer's end). */
        @SerializedName("lastRunningAtMs") val lastRunningAtMs: Long = 0L,
        /** First time the cooker was seen not cooking (stop not yet confirmed). */
        @SerializedName("idleSinceMs") val idleSinceMs: Long? = null,
        /** Set once an unexpected stop is confirmed (= when it went idle). */
        @SerializedName("stoppedAtMs") val stoppedAtMs: Long? = null,
        /** The cooker has reported itself offline since this time. */
        @SerializedName("offlineSinceMs") val offlineSinceMs: Long? = null,
        /** When evidence of a power cut / cooker restart was last seen. */
        @SerializedName("powerCutAtMs") val powerCutAtMs: Long? = null,
        /** Automatic restarts used for this cook (not reset when it runs again). */
        @SerializedName("resumeAttempts") val resumeAttempts: Int = 0,
        @SerializedName("acknowledged") val acknowledged: List<String> = emptyList(),
        @SerializedName("exposure") val exposure: GuardRules.Exposure = GuardRules.Exposure()
    ) {
        /** Gson bypasses Kotlin defaults: reject or repair what a damaged/old save left out. */
        @Suppress("SENSELESS_COMPARISON", "USELESS_ELVIS")
        fun sane(): Session? {
            if (targetC.isNaN() || targetC < 1f || startedAtMs <= 0L) return null
            return copy(
                acknowledged = (acknowledged ?: emptyList()).filter { n -> Alarm.entries.any { it.name == n } },
                exposure = exposure ?: GuardRules.Exposure()
            )
        }
    }

    data class Status(
        val session: Session? = null,
        val safeLineC: Float = AnovaSettings.DEFAULT_GUARD_SAFE_TEMP_C,
        /** Alarms currently true, and which of them the user has acknowledged. */
        val alarms: Set<Alarm> = emptySet(),
        val acknowledged: Set<Alarm> = emptySet()
    ) {
        val active: Boolean get() = session != null
        val ringing: Set<Alarm> get() = alarms - acknowledged
    }

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private sealed interface Event {
        data class State(val s: AnovaDeviceState) : Event
        data class Connection(val state: ConnectionState, val outage: Boolean) : Event
        data object UserStop : Event
        data object UserDisconnect : Event
        data class Acknowledge(val alarm: Alarm?, val done: CompletableDeferred<Unit>? = null) : Event
        data class ResumeNow(val done: CompletableDeferred<Unit>? = null) : Event
        data class ResumeResult(val ok: Boolean, val error: String?, val generation: Long) : Event
        data class Tick(val done: CompletableDeferred<Unit>? = null) : Event
        data object Loaded : Event
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val events = Channel<Event>(Channel.UNLIMITED)
    private val gson = Gson()

    @Volatile private var controller: Controller? = null
    @Volatile private var autoResume = false
    @Volatile private var safeTempC = AnovaSettings.DEFAULT_GUARD_SAFE_TEMP_C
    @Volatile private var cookFinishedAlertOn = true
    @Volatile private var offlineAlertOn = true
    @Volatile private var preferCelsius = true
    /** Bumped whenever a pending restart must no longer happen (user stop, ack, end). */
    @Volatile private var resumeGeneration = 0L

    // Event-loop state (touched only inside the loop). Nothing deadline-relevant lives only here.
    private var lastHealth: CookerHealth? = null
    private var lastSeenStatus: AnovaStatus? = null
    /** When a cooker-fault alarm last cleared: a flag that flickers mustn't re-ring each time. */
    private val healthClearedAtMs = mutableMapOf<Alarm, Long>()
    /** When the heartbeat is set to fire next, and whether as an alarm clock (0 = not set). */
    private var heartbeatAtMs = 0L
    private var heartbeatUrgent = false
    /** A wake-up may still be armed from before this process started: cancel it once for sure. */
    private var heartbeatArmedUnknown = true
    private val lastRingAtMs = mutableMapOf<Alarm, Long>()
    private val lastTextAtMs = mutableMapOf<Alarm, Long>()
    private var lastPersistAtMs = 0L
    private var lastKickAtMs = 0L
    private var resumeInFlight = false
    private var nextResumeAtMs = 0L
    private var manualResumeWanted = false
    private var resumeNote: String? = null
    private var outageNotifiedNoSession = false
    /** When a guarded cook was restored after a restart (connection alarms wait a moment). */
    private var loadedAtMs = 0L
    private var wakeLock: PowerManager.WakeLock? = null
    private var kickWakeLock: PowerManager.WakeLock? = null

    init {
        scope.launch { settings.guardAutoResume.collect { autoResume = it } }
        scope.launch {
            settings.guardSafeTempC.collect { c ->
                safeTempC = c
                _status.update { it.copy(safeLineC = lineFor(it.session)) }
            }
        }
        scope.launch { settings.alertCookFinished.collect { cookFinishedAlertOn = it } }
        scope.launch { settings.alertDeviceOffline.collect { offlineAlertOn = it } }
        scope.launch { settings.tempUnitCelsius.collect { preferCelsius = it } }
        scope.launch {
            // Restore a cook that was being guarded when the process died.
            val saved = runCatching { settings.guardSession.first() }.getOrNull()
            val session = saved?.let { runCatching { gson.fromJson(it, Session::class.java)?.sane() }.getOrNull() }
            if (session != null) {
                AppLogger.i(TAG, "Restored guarded cook (target ${session.targetC}°C)")
                _status.update { it.copy(session = session, safeLineC = lineFor(session)) }
            } else if (saved != null) {
                AppLogger.w(TAG, "Discarded an unreadable saved guard state")
                runCatching { settings.setGuardSession(null) }
            }
            events.send(Event.Loaded)
            for (e in events) {
                try { handle(e) } catch (t: Throwable) { AppLogger.e(TAG, "Event ${e::class.simpleName} failed: $t") }
            }
        }
        // While the CPU is awake, re-check every 30 s (the system heartbeat covers deep sleep).
        scope.launch {
            while (true) {
                delay(30_000L)
                if (_status.value.active || _status.value.alarms.isNotEmpty()) events.trySend(Event.Tick())
            }
        }
    }

    // ── Inputs ────────────────────────────────────────────────────────────────

    fun attach(c: Controller) { controller = c }
    fun onState(s: AnovaDeviceState) { events.trySend(Event.State(s)) }
    fun onConnection(state: ConnectionState, outage: Boolean) { events.trySend(Event.Connection(state, outage)) }
    /** The user stopped the cook from this app: nothing to guard any more. */
    fun onUserStop() { resumeGeneration++; events.trySend(Event.UserStop) }
    /** The user disconnected on purpose: stop guarding (and alarming). */
    fun onUserDisconnect() { resumeGeneration++; events.trySend(Event.UserDisconnect) }

    /** Acknowledge [alarm] (null = all of them). Acknowledging a stopped cook ends the guard. */
    fun acknowledge(alarm: Alarm? = null) {
        if (alarm == null || alarm == Alarm.STOPPED) resumeGeneration++
        events.trySend(Event.Acknowledge(alarm))
    }
    /** Restart the stopped cook with its settings (alarm action / button). */
    fun resumeNow() { events.trySend(Event.ResumeNow()) }

    /** For receivers: deliver, then wait (bounded) until processed — the process may be fresh. */
    suspend fun acknowledgeAndWait(alarm: Alarm?) {
        if (alarm == null || alarm == Alarm.STOPPED) resumeGeneration++
        val done = CompletableDeferred<Unit>()
        events.trySend(Event.Acknowledge(alarm, done))
        withTimeoutOrNull(WAIT_MS) { done.await() }
    }
    suspend fun resumeNowAndWait() {
        val done = CompletableDeferred<Unit>()
        events.trySend(Event.ResumeNow(done))
        withTimeoutOrNull(WAIT_MS) { done.await() }
    }
    suspend fun tickAndWait() {
        val done = CompletableDeferred<Unit>()
        events.trySend(Event.Tick(done))
        withTimeoutOrNull(WAIT_MS) { done.await() }
    }

    // ── Event handling ────────────────────────────────────────────────────────

    private suspend fun handle(e: Event) {
        val now = System.currentTimeMillis()
        try {
            dispatch(e, now)
        } finally {
            // Re-arm after every event — even a failed one — so the wake-up chain never breaks.
            val st = _status.value
            if (st.active || st.alarms.isNotEmpty()) scheduleHeartbeat(System.currentTimeMillis()) else cancelHeartbeat()
        }
    }

    private suspend fun dispatch(e: Event, now: Long) {
        when (e) {
            Event.Loaded -> if (_status.value.active) {
                loadedAtMs = now
                controller?.ensureMonitoring()
                evaluate(now)   // a confirmed stop rings again after a restart
            }
            is Event.State -> { onStateInternal(e.s, now); evaluate(now) }
            is Event.Connection -> onConnectionInternal(e, now)
            Event.UserStop -> endSession("stopped by you")
            Event.UserDisconnect -> endSession("monitoring turned off")
            is Event.Acknowledge -> try { acknowledgeInternal(e.alarm) } finally { e.done?.complete(Unit) }
            is Event.ResumeNow -> try {
                if (_status.value.session?.stoppedAtMs != null) {
                    alertManager.stopAlertSound()
                    manualResumeWanted = true
                    nextResumeAtMs = 0L
                    evaluate(now)
                }
            } finally { e.done?.complete(Unit) }
            is Event.ResumeResult -> onResumeResult(e, now)
            is Event.Tick -> try { tickInternal(now) } finally { e.done?.complete(Unit) }
        }
    }

    private suspend fun onStateInternal(state: AnovaDeviceState, now: Long) {
        if (state.connectionState != ConnectionState.CONNECTED) return
        val running = state.status == AnovaStatus.RUNNING
        var session = _status.value.session

        if (session == null) {
            if (!running || state.currentTemp == null) return
            // Just after a Stop from this app, a RUNNING state may still be the old cook.
            val userStop = controller?.userStopAtMs ?: 0L
            if (userStop > 0 && now - userStop < OWN_STOP_WINDOW_MS) return
            val targetC = state.targetTemp?.let { Temperatures.toCelsius(it, state.unit) } ?: return
            session = Session(targetC, timerEndFrom(state, null, now), startedAtMs = now)
            AppLogger.i(TAG, "Guarding cook at ${targetC}°C" + (state.timerMinutes?.let { ", $it min left" } ?: ""))
        }

        // Is this news? Between pushes the repository re-applies the last one (to tick the
        // timer down), and on every reconnect the cloud replays its last state — neither is a
        // new reading, and counting them would reset the dead-man timer and hide a cooling
        // bath. A status that differs from the last one seen is still acted on (e.g. the real
        // state published when a restart hold ends carries the same timestamps).
        val observedAt = state.lastUpdated.takeIf { it > 0 } ?: now
        val cloudAt = state.cloudUpdatedAtMs
        val newData = observedAt > session.lastFreshAtMs && (cloudAt == null || cloudAt > session.lastCloudAtMs)
        val statusNews = lastSeenStatus != null && state.status != lastSeenStatus
        lastSeenStatus = state.status
        if (!newData && !statusNews && session === _status.value.session) return

        val curC = state.currentTemp?.let { Temperatures.toCelsius(it, state.unit) }
        val targetC = state.targetTemp?.let { Temperatures.toCelsius(it, state.unit) }

        if (newData) {
            session = session.copy(lastFreshAtMs = observedAt, lastCloudAtMs = cloudAt ?: session.lastCloudAtMs)
            lastHealth = state.health
            // Cooker online/offline. Being offline for a while is evidence of a power cut.
            session = when (state.deviceOnline) {
                false -> session.copy(offlineSinceMs = session.offlineSinceMs ?: now)
                true -> {
                    val since = session.offlineSinceMs
                    if (since != null && now - since >= POWER_CUT_EVIDENCE_MS) session.copy(offlineSinceMs = null, powerCutAtMs = now)
                    else session.copy(offlineSinceMs = null)
                }
                null -> session
            }
            // An unusual mode (e.g. a cooker starting up after power returns) is evidence too —
            // but not a fault (low water, heater failure): restarting into that is no fix.
            val h = state.health
            val mode = h?.mode?.lowercase()
            val faulty = h != null && (h.lowWaterEmpty || h.lowWaterWarning || h.heaterFailed) ||
                (mode != null && FAULT_WORDS.any { it in mode })
            if (mode != null && mode != "cook" && mode != "idle" && !faulty) session = session.copy(powerCutAtMs = now)
        }

        if (running) {
            val stoppedAt = session.stoppedAtMs
            if (stoppedAt != null) {
                AppLogger.i(TAG, "Cook is running again")
                postInfo("Cook running again",
                    "Your cook is running again at ${fmt(targetC ?: session.targetC)} — it was stopped for " +
                        GuardRules.formatDuration(now - stoppedAt) + ".",
                    AnovaAlertManager.NOTIFICATION_ID_GUARD_INFO)
                session = session.copy(stoppedAtMs = null, acknowledged = session.acknowledged - Alarm.STOPPED.name)
                resumeNote = null
                manualResumeWanted = false
            }
            val newTarget = targetC ?: session.targetC
            // A higher target has to be heated up to before the low-temperature check applies.
            val reheating = newTarget > session.targetC + 0.5f
            session = session.copy(
                targetC = newTarget,
                timerEndsAtMs = timerEndFrom(state, session.timerEndsAtMs, now),
                idleSinceMs = null,
                lastRunningAtMs = now,
                reachedTarget = session.reachedTarget && !reheating
            )
            if (!session.reachedTarget && curC != null && curC >= session.targetC - 0.5f) session = session.copy(reachedTarget = true)
        } else if (session.stoppedAtMs == null && session.idleSinceMs == null) {
            // Idle, or any other mode: a stop candidate, confirmed (or not) in evaluate().
            session = session.copy(idleSinceMs = now)
        }

        // Food-safety exposure once the water had reached the target. Readings sent while the
        // cooker is offline are stale copies — they'd hide a cooling bath.
        if (newData && curC != null && session.reachedTarget && state.deviceOnline != false) {
            session = session.copy(exposure = session.exposure.onReading(observedAt, curC, lineFor(session), GuardRules.NO_READINGS_MS))
        }
        setSession(session)
    }

    /**
     * When the cook's timer ends. A reading without a timer, or with 0 left, keeps the known end:
     * losing it would make the final stop look unexpected (a false alarm, or auto-resume
     * restarting a finished cook with no timer).
     */
    private fun timerEndFrom(state: AnovaDeviceState, known: Long?, now: Long): Long? = when (val m = state.timerMinutes) {
        null -> known
        0 -> known ?: now
        else -> now + m * 60_000L
    }

    /**
     * Confirm pending stops, recompute which alarms should be on from the session and the
     * latest state, and recover (reconnect, restart). Runs on every event and every wake-up.
     */
    private suspend fun evaluate(now: Long) {
        var session = _status.value.session ?: return
        val c = controller
        val ds = c?.deviceState?.value

        // Confirm a stop that has lasted long enough (classified by when it was first seen).
        val idleSince = session.idleSinceMs
        if (idleSince != null && session.stoppedAtMs == null && now - idleSince >= GuardRules.STOP_CONFIRM_MS) {
            // A change from this app may still be restarting the cook — give it more time.
            val waitForChange = c?.changeInFlight == true && now - idleSince < 3 * GuardRules.STOP_CONFIRM_MS
            if (!waitForChange) {
                when (GuardRules.classifyStop(idleSince, c?.userStopAtMs ?: 0L, OWN_STOP_WINDOW_MS, session.timerEndsAtMs, session.lastRunningAtMs)) {
                    GuardRules.StopKind.BY_USER -> { endSession("stopped by you"); return }
                    GuardRules.StopKind.FINISHED -> {
                        if (cookFinishedAlertOn) postInfo("Cook finished",
                            "The timer has run out — your Anova cook is done${exposureSuffix(session.exposure)}.",
                            AnovaAlertManager.NOTIFICATION_ID_COOK_DONE)
                        endSession("finished"); return
                    }
                    GuardRules.StopKind.UNEXPECTED -> {
                        AppLogger.w(TAG, "Cook stopped unexpectedly (mode=${lastHealth?.mode})")
                        session = session.copy(stoppedAtMs = idleSince)
                        setSession(session)
                    }
                }
            }
        }

        val connected = ds?.connectionState == ConnectionState.CONNECTED
        // Just restored after the app was restarted: let it reconnect before calling it lost.
        val settling = now - loadedAtMs < STARTUP_GRACE_MS
        val sinceFresh = now - maxOf(session.lastFreshAtMs, session.startedAtMs)
        val offlineFor = session.offlineSinceMs?.let { now - it }
        val line = lineFor(session)
        val desired = linkedMapOf<Alarm, Pair<String, String>>()

        session.stoppedAtMs?.let { stoppedAt ->
            desired[Alarm.STOPPED] = "Your cook has stopped" to stoppedText(session, now, stoppedAt)
        }
        if (offlineFor != null && offlineFor >= GuardRules.COOKER_OFFLINE_MS && Alarm.STOPPED !in desired) {
            desired[Alarm.COOKER_OFFLINE] = "Cooker offline" to
                "Your Anova has been offline for ${GuardRules.formatDuration(offlineFor)} — check its power and Wi-Fi. " +
                "You'll be told when it's back."
        }
        if (!connected && !settling && sinceFresh >= GuardRules.CONNECTION_LOST_MS) {
            desired[Alarm.CONNECTION_LOST] = "Lost connection to your cooker" to
                "No data from your Anova for ${GuardRules.formatDuration(sinceFresh)}" +
                (ds?.connectionError?.let { " (${it.trimEnd('.')})" } ?: "") +
                ". The app keeps trying — check the cooker in person if you can."
        }
        if (connected && !settling && sinceFresh >= GuardRules.NO_READINGS_MS && Alarm.COOKER_OFFLINE !in desired) {
            desired[Alarm.NO_READINGS] = "No readings from your cooker" to
                "Nothing new from your Anova for ${GuardRules.formatDuration(sinceFresh)} — reconnecting. " +
                "Check the cooker if this continues."
        }
        if (session.reachedTarget && session.exposure.belowFor(now, GuardRules.LOW_TEMP_CONFIRM_MS)) {
            val belowFor = now - (session.exposure.belowSinceMs ?: now)
            desired[Alarm.LOW_TEMP] = "Water below ${fmt(line)}" to
                "The water has been below ${fmt(line)} for ${GuardRules.formatDuration(belowFor)}" +
                (session.exposure.lowestC?.let { " (lowest ${fmt(it)})" } ?: "") + exposureSuffix(session.exposure) + "."
        }
        lastHealth?.let { h ->
            when {
                h.lowWaterEmpty || h.mode.equals("low_water", ignoreCase = true) -> desired[Alarm.LOW_WATER] =
                    "Water too low — cooker not heating" to "Your Anova reports the water is too low. Top up the water now."
                h.lowWaterWarning -> desired[Alarm.LOW_WATER] =
                    "Water level low" to "Your Anova reports the water level is getting low. Top it up before it stops heating."
            }
            if (h.heaterFailed || h.mode.equals("device_failure", ignoreCase = true)) desired[Alarm.HEATER_FAULT] =
                "Cooker fault" to "Your Anova reports a heater/device failure — it may not keep the water hot. Check it now."
        }

        // Recover: a retry's wait can stall in deep sleep, and a quiet socket may be dead.
        // (Also while the cooker is reported offline: a half-open socket would miss its return.)
        if ((!connected && sinceFresh >= KICK_AFTER_MS) || (connected && !settling && sinceFresh >= GuardRules.NO_READINGS_MS)) {
            if (now - lastKickAtMs >= KICK_EVERY_MS) {
                lastKickAtMs = now
                // A heartbeat in deep sleep only keeps the CPU up for a moment; hold it long
                // enough for the reconnect to go through.
                holdAwake(KICK_AWAKE_MS)
                c?.ensureMonitoring()
                c?.forceReconnect()
            }
        }
        // Don't restart into an empty bath or a failed heater (the user still can, by hand).
        val faulted = Alarm.LOW_WATER in desired || Alarm.HEATER_FAULT in desired
        maybeResume(session, now, reachable = connected && ds?.deviceOnline != false, faulted = faulted)

        // Alarms whose condition can't be judged right now keep their acknowledgement.
        val undecided = buildSet {
            if (settling) { add(Alarm.CONNECTION_LOST); add(Alarm.NO_READINGS) }
            if (lastHealth == null) { add(Alarm.LOW_WATER); add(Alarm.HEATER_FAULT) }
            healthClearedAtMs.forEach { (a, at) -> if (now - at < HEALTH_FLICKER_MS) add(a) }
        }
        applyAlarms(desired, undecided, now)
    }

    private fun stoppedText(s: Session, now: Long, stoppedAt: Long): String = buildString {
        append("Your Anova stopped cooking ${GuardRules.formatDuration(now - stoppedAt)} ago, not from this app")
        lastHealth?.mode?.takeIf { it != "idle" && it != "cook" }?.let { append(" (cooker reports \"$it\")") }
        append(". Target was ${fmt(s.targetC)}.")
        append(' ').append(resumeNote ?: if (autoResume) "It will be restarted automatically if nobody answers." else "Tap Resume cook to restart it.")
        append(exposureSuffix(s.exposure))
    }

    /** Restart a stopped cook: automatically when allowed, or because the user asked. */
    private fun maybeResume(s: Session, now: Long, reachable: Boolean, faulted: Boolean) {
        val stoppedAt = s.stoppedAtMs ?: return
        if (resumeInFlight || now < nextResumeAtMs) return
        val powerCutSeen = s.offlineSinceMs != null ||
            (s.powerCutAtMs != null && s.powerCutAtMs >= stoppedAt - POWER_CUT_RELEVANT_MS)
        val auto = autoResume && !faulted && GuardRules.mayAutoResume(now, stoppedAt, s.resumeAttempts, powerCutSeen,
            acknowledged = Alarm.STOPPED.name in s.acknowledged)
        val manual = manualResumeWanted
        if (!manual && !auto) return
        val timer = GuardRules.resumeTimerSeconds(now, s.timerEndsAtMs)
        if (timer == -1) {
            resumeNote = "Not restarting it: its timer has run out by now."
            manualResumeWanted = false
            return
        }
        if (!reachable) {
            resumeNote = "It will be restarted once the cooker is reachable."
            return
        }
        val c = controller ?: return
        val gen = resumeGeneration
        resumeInFlight = true
        nextResumeAtMs = now + GuardRules.RESUME_RETRY_MS
        manualResumeWanted = false
        if (!manual) _status.update { st -> st.copy(session = st.session?.copy(resumeAttempts = s.resumeAttempts + 1)) }
        resumeNote = "Restarting it…"
        AppLogger.i(TAG, "Resuming cook (${if (manual) "requested" else "auto, attempt ${s.resumeAttempts + 1}"}): " +
            "${s.targetC}°C, timer=${timer ?: "none"}")
        scope.launch {
            val ok = runCatching { c.resumeCook(s.targetC, timer) { resumeGeneration == gen } }.getOrDefault(false)
            events.trySend(Event.ResumeResult(ok, if (ok) null else c.lastCommandError, gen))
        }
    }

    private suspend fun onResumeResult(e: Event.ResumeResult, now: Long) {
        resumeInFlight = false
        if (e.generation != resumeGeneration || _status.value.session?.stoppedAtMs == null) return
        if (e.ok) {
            resumeNote = "Restart sent — waiting for the cooker to confirm."
        } else {
            val err = (e.error ?: "the cooker didn't accept the command").trimEnd('.')
            AppLogger.w(TAG, "Resume failed: $err")
            val attempts = _status.value.session?.resumeAttempts ?: 0
            resumeNote = if (autoResume && attempts < GuardRules.MAX_RESUME_ATTEMPTS) "Restart failed ($err) — trying again."
                         else "Restart failed: $err. Tap Resume cook to try again."
        }
        // Success shows up as a RUNNING state, which clears the alarm.
        persist()
        evaluate(now)
    }

    private suspend fun onConnectionInternal(e: Event.Connection, now: Long) {
        if (e.state == ConnectionState.CONNECTED) {
            outageNotifiedNoSession = false
            alertManager.cancel(AnovaAlertManager.NOTIFICATION_ID_OFFLINE)
        } else if (e.outage && !_status.value.active && !outageNotifiedNoSession && offlineAlertOn) {
            // No cook running: a plain one-time notice (during a cook the dead-man alarm rings).
            outageNotifiedNoSession = true
            alertManager.postEventAlert("Anova offline",
                "Lost connection to your device. The app keeps trying in the background.",
                AnovaAlertManager.NOTIFICATION_ID_OFFLINE)
        }
        evaluate(now)
    }

    private suspend fun tickInternal(now: Long) {
        try {
            evaluate(now)
            if (_status.value.active && now - lastPersistAtMs > PERSIST_EVERY_MS) persist()
        } finally {
            updateWakeLock()   // (the heartbeat is re-armed by handle())
        }
    }

    private suspend fun acknowledgeInternal(alarm: Alarm?) {
        val st = _status.value
        val session = st.session ?: return
        alertManager.stopAlertSound()
        if (alarm == Alarm.STOPPED || (alarm == null && Alarm.STOPPED in st.alarms)) {
            // The user knows the cook has stopped — nothing left to guard for it.
            endSession("stop acknowledged")
            return
        }
        // A named alarm (from its notification) counts even if this process hasn't raised it yet
        // — the tap may have started the app fresh.
        val acked = if (alarm == null) st.alarms else setOf(alarm)
        if (acked.isEmpty()) return
        AppLogger.i(TAG, "Acknowledged: $acked")
        acked.forEach { alertManager.cancel(it.notificationId) }
        _status.update { it.copy(acknowledged = it.acknowledged + acked) }
        setSession(session.copy(acknowledged = (session.acknowledged + acked.map { it.name }).distinct()))
        evaluate(System.currentTimeMillis())
        updateWakeLock()
    }

    private suspend fun endSession(reason: String) {
        val st = _status.value
        if (st.session == null && st.alarms.isEmpty()) return
        AppLogger.i(TAG, "Guard ended: $reason")
        resumeGeneration++
        manualResumeWanted = false
        resumeNote = null
        nextResumeAtMs = 0L
        lastHealth = null
        st.alarms.forEach { alertManager.cancel(it.notificationId) }
        alertManager.stopAlertSound()
        lastRingAtMs.clear()
        lastTextAtMs.clear()
        healthClearedAtMs.clear()
        _status.value = Status(safeLineC = safeTempC)
        persist()
        updateWakeLock()
        cancelHeartbeat()
    }

    // ── Alarms ────────────────────────────────────────────────────────────────

    /**
     * Bring the shown alarms in line with [desired]: ring new ones, repeat, update, clear.
     * [undecided] alarms can't be judged right now (just restarted, no data yet, a flickering
     * flag): their acknowledgement is kept.
     */
    private suspend fun applyAlarms(desired: Map<Alarm, Pair<String, String>>, undecided: Set<Alarm>, now: Long) {
        val before = _status.value
        val session = before.session ?: return
        val cleared = before.alarms - desired.keys
        var acks = session.acknowledged
        cleared.forEach { a ->
            AppLogger.i(TAG, "Cleared $a")
            alertManager.cancel(a.notificationId)
            val twin = NO_DATA_TWIN[a]
            if (twin != null && twin in desired) {
                // "No readings" became "Lost connection" (the forced reconnect) or back: the
                // same outage — carry its ring timing and acknowledgement, and say nothing.
                lastRingAtMs.remove(a)?.let { lastRingAtMs[twin] = it }
                lastTextAtMs.remove(a)
                if (a.name in acks) acks = acks + twin.name
                return@forEach
            }
            lastRingAtMs.remove(a)
            lastTextAtMs.remove(a)
            when (a) {
                Alarm.CONNECTION_LOST, Alarm.NO_READINGS ->
                    postInfo("Connection restored", "Receiving data from your Anova again.", AnovaAlertManager.NOTIFICATION_ID_GUARD_INFO)
                Alarm.COOKER_OFFLINE ->
                    postInfo("Cooker back online", "Your Anova is reporting again.", AnovaAlertManager.NOTIFICATION_ID_GUARD_INFO)
                Alarm.LOW_WATER, Alarm.HEATER_FAULT -> healthClearedAtMs[a] = now
                else -> Unit
            }
        }
        // An acknowledgement lasts while its alarm does: a new breach later rings again.
        val keptAcks = acks.distinct().filter { n -> (desired.keys + undecided).any { it.name == n } }
        if (keptAcks != session.acknowledged) setSession(session.copy(acknowledged = keptAcks))
        val acknowledged = desired.keys.filter { it.name in keptAcks }.toSet()
        _status.update { it.copy(alarms = desired.keys.toSet(), acknowledged = acknowledged) }

        desired.forEach { (a, text) ->
            if (a in acknowledged) return@forEach
            val lastRing = lastRingAtMs[a]
            when {
                lastRing == null -> {
                    // New — or first evaluation after a process restart: ring.
                    AppLogger.w(TAG, "ALARM $a: ${text.second}")
                    ring(a, text, now)
                }
                now - lastRing >= GuardRules.REPEAT_MS - 5_000L -> ring(a, text, now)
                now - (lastTextAtMs[a] ?: 0L) >= 60_000L -> {
                    // Keep the shown text current (durations grow) without sounding.
                    lastTextAtMs[a] = now
                    alertManager.postCriticalAlarm(a.notificationId, text.first, text.second,
                        withResume = a == Alarm.STOPPED, silent = true, alarmName = a.name)
                }
            }
        }
        if (cleared.isNotEmpty() && _status.value.ringing.isEmpty()) alertManager.stopAlertSound()
        updateWakeLock()
    }

    private fun ring(a: Alarm, text: Pair<String, String>, now: Long) {
        lastRingAtMs[a] = now
        lastTextAtMs[a] = now
        alertManager.postCriticalAlarm(a.notificationId, text.first, text.second,
            withResume = a == Alarm.STOPPED, silent = false, alarmName = a.name)
    }

    /**
     * While an alarm is ringing, keep the CPU awake so the 2-minute repeats happen on time
     * (bounded, renewed on every check). Released as soon as nothing is ringing.
     */
    private fun updateWakeLock() {
        val needed = _status.value.ringing.isNotEmpty()
        try {
            if (needed) {
                val wl = wakeLock ?: (context.getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Anova:cookGuard")?.also {
                        it.setReferenceCounted(false); wakeLock = it
                    }) ?: return
                wl.acquire(15 * 60_000L)
            } else {
                wakeLock?.takeIf { it.isHeld }?.release()
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Wake lock: ${e.message}")
        }
    }

    private fun holdAwake(ms: Long) {
        try {
            val wl = kickWakeLock ?: (context.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Anova:guardReconnect")?.also {
                    it.setReferenceCounted(false); kickWakeLock = it
                }) ?: return
            wl.acquire(ms)   // released by its timeout
        } catch (e: Exception) {
            AppLogger.w(TAG, "Wake lock: ${e.message}")
        }
    }

    private fun postInfo(title: String, text: String, id: Int) = alertManager.postEventAlert(title, text, id)

    // ── Persistence / heartbeat ───────────────────────────────────────────────

    /** Update the session; save at once when something that matters after a restart changed. */
    private suspend fun setSession(s: Session) {
        val prev = _status.value.session
        _status.update { it.copy(session = s, safeLineC = lineFor(s)) }
        val structural = prev == null || prev.stoppedAtMs != s.stoppedAtMs || prev.idleSinceMs != s.idleSinceMs ||
            prev.reachedTarget != s.reachedTarget || prev.offlineSinceMs != s.offlineSinceMs ||
            prev.acknowledged != s.acknowledged || prev.resumeAttempts != s.resumeAttempts ||
            prev.targetC != s.targetC
        if (structural || System.currentTimeMillis() - lastPersistAtMs > PERSIST_EVERY_MS) persist()
    }

    private suspend fun persist() {
        lastPersistAtMs = System.currentTimeMillis()
        val s = _status.value.session
        runCatching { settings.setGuardSession(s?.let { gson.toJson(it) }) }
            .onFailure { AppLogger.w(TAG, "Couldn't save guard state: ${it.message}") }
    }

    private fun lineFor(s: Session?): Float = s?.let { GuardRules.safeLineC(safeTempC, it.targetC) } ?: safeTempC

    private fun heartbeatIntent(): PendingIntent = PendingIntent.getBroadcast(
        context, HEARTBEAT_REQUEST,
        Intent(context, GuardHeartbeatReceiver::class.java).setAction(ACTION_HEARTBEAT),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    /**
     * The earliest moment a check is due because something is already off: a stop to confirm,
     * the cooker offline, data going stale, water below the line, an alarm repeat, a restart.
     * Null when all is well.
     */
    private fun nextDeadlineMs(now: Long): Long? {
        val st = _status.value
        val s = st.session ?: return st.alarms.takeIf { it.isNotEmpty() }?.let { now + GuardRules.REPEAT_MS }
        val fresh = maxOf(s.lastFreshAtMs, s.startedAtMs)
        // Passed deadlines of alarms have rung already (repeats are listed separately); only a
        // stop still being confirmed and a pending restart are worth a quick re-check.
        val retry = mutableListOf<Long>()
        val ahead = mutableListOf<Long>()
        if (s.stoppedAtMs == null) s.idleSinceMs?.let { retry += it + GuardRules.STOP_CONFIRM_MS }
        s.stoppedAtMs?.let {
            val autoPending = autoResume && s.resumeAttempts < GuardRules.MAX_RESUME_ATTEMPTS
            if (autoPending || manualResumeWanted) retry += maxOf(it + if (autoPending) GuardRules.RESUME_GRACE_MS else 0L, nextResumeAtMs)
        }
        s.offlineSinceMs?.let { ahead += it + GuardRules.COOKER_OFFLINE_MS }
        ahead += fresh + GuardRules.CONNECTION_LOST_MS
        ahead += fresh + GuardRules.NO_READINGS_MS
        s.exposure.belowSinceMs?.let { if (s.reachedTarget) ahead += it + GuardRules.LOW_TEMP_CONFIRM_MS }
        st.ringing.forEach { a -> ahead += (lastRingAtMs[a] ?: now) + GuardRules.REPEAT_MS }
        return (retry.map { if (it <= now) now + DEADLINE_RECHECK_MS else it } + ahead.filter { it > now }).minOrNull()
    }

    /**
     * Arm the wake-up. Normally a low-cost one every [HEARTBEAT_MS]; when a deadline falls
     * before that, an alarm-clock alarm at the deadline — the only kind Android delivers on
     * time in deep sleep (allow-while-idle alarms can be ~9 min apart there). Only ever moves
     * an armed wake-up earlier, so the frequent calls are cheap.
     */
    private fun scheduleHeartbeat(now: Long) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val regular = now + HEARTBEAT_MS
        val deadline = nextDeadlineMs(now)?.let { maxOf(it + 2_000L, now + MIN_WAKE_GAP_MS) }
        val urgent = deadline != null && deadline < regular
        val at = if (urgent) deadline!! else regular
        val armed = heartbeatAtMs > now
        if (armed && at >= heartbeatAtMs - 5_000L && (heartbeatUrgent || !urgent)) return
        try {
            val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            when {
                exact && urgent -> {
                    val show = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                        PendingIntent.getActivity(context, HEARTBEAT_REQUEST, it,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                    }
                    am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), heartbeatIntent())
                }
                exact -> am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, heartbeatIntent())
                else -> am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, heartbeatIntent())
            }
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, heartbeatIntent())
        }
        heartbeatAtMs = at
        heartbeatUrgent = urgent
    }

    private fun cancelHeartbeat() {
        if (heartbeatAtMs == 0L && !heartbeatArmedUnknown) return
        heartbeatArmedUnknown = false
        heartbeatAtMs = 0L
        heartbeatUrgent = false
        context.getSystemService(AlarmManager::class.java)?.cancel(heartbeatIntent())
    }

    // ── Formatting ────────────────────────────────────────────────────────────

    private fun fmt(c: Float): String =
        if (preferCelsius) "%.1f°C".format(c) else "%.1f°F".format(Temperatures.cToF(c))

    private fun exposureSuffix(x: GuardRules.Exposure): String = buildString {
        if (x.belowMs >= 60_000L) append(". Below the safe line for ${GuardRules.formatDuration(x.belowMs)} in total")
        if (x.unknownMs >= 60_000L) append(if (isEmpty()) ". " else "; ").append("no data for ${GuardRules.formatDuration(x.unknownMs)}")
    }

    companion object {
        /** A stop from this app within this window of the idle state is the user's own. */
        const val OWN_STOP_WINDOW_MS = 2 * 60_000L
        /** Offline at least this long counts as evidence of a power cut (short blips are normal). */
        const val POWER_CUT_EVIDENCE_MS = 60_000L
        /** Power-cut evidence counts for a stop seen up to this long after it. */
        const val POWER_CUT_RELEVANT_MS = 15 * 60_000L
        /** Without data this long while disconnected, nudge the reconnect (its wait may be frozen). */
        const val KICK_AFTER_MS = 2 * 60_000L
        const val KICK_EVERY_MS = 2 * 60_000L
        const val KICK_AWAKE_MS = 45_000L
        const val PERSIST_EVERY_MS = 60_000L
        const val STARTUP_GRACE_MS = 60_000L
        /** A cooker-fault alarm that cleared this recently keeps its acknowledgement. */
        const val HEALTH_FLICKER_MS = 10 * 60_000L
        /** A deadline already passed is looked at again this much later. */
        const val DEADLINE_RECHECK_MS = 60_000L
        /** Never wake more often than this for a deadline. */
        const val MIN_WAKE_GAP_MS = 20_000L
        /** Mode words that mean a cooker fault, not a restart after a power cut. */
        val FAULT_WORDS = listOf("water", "fail", "error", "fault")
        /** The two faces of "no data": connected but silent, and not connected. */
        val NO_DATA_TWIN = mapOf(Alarm.CONNECTION_LOST to Alarm.NO_READINGS, Alarm.NO_READINGS to Alarm.CONNECTION_LOST)
        const val HEARTBEAT_MS = 5 * 60_000L
        const val ACTION_HEARTBEAT = "com.template.app.ACTION_GUARD_HEARTBEAT"
        /** Intent extra on alarm actions: the [Alarm] name. */
        const val EXTRA_ALARM = "com.template.app.extra.GUARD_ALARM"
        private const val HEARTBEAT_REQUEST = 4000
        private const val WAIT_MS = 8_000L
    }
}

/**
 * Wakes the app every few minutes while a cook is guarded, even in deep sleep: runs the
 * guard's checks (stale data, outage, alarm repeats, auto-resume) and re-arms itself.
 */
@AndroidEntryPoint
class GuardHeartbeatReceiver : BroadcastReceiver() {
    @Inject lateinit var guard: CookGuard
    // Injected so the repository exists (it attaches itself to the guard) after a process restart.
    @Inject lateinit var repository: AnovaRepository
    @Inject lateinit var readiness: PhoneReadiness

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != CookGuard.ACTION_HEARTBEAT) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                guard.tickAndWait()
                // A permission taken away mid-cook (phone put the app to sleep, …) is told now.
                readiness.checkForLost("cook guard check", notify = true)
            } finally { pending.finish() }
        }
    }
}
