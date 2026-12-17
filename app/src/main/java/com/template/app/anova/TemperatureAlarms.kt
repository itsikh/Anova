package com.template.app.anova

import com.template.app.logging.AppLogger
import com.template.app.notifications.AnovaAlertManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "TemperatureAlarms"
private const val SNOOZE_MS = 5 * 60_000L

/**
 * Min/max temperature alarms. Lives for the whole process (driven by [AnovaRepository] on
 * every state update), so alarms fire with the app in the background — previously this
 * logic sat in a ViewModel and silently stopped whenever the screen was closed.
 *
 * Thresholds are stored and evaluated in Celsius; the UI converts for display.
 */
@Singleton
class TemperatureAlarms @Inject constructor(
    private val settings: AnovaSettings,
    private val alertManager: AnovaAlertManager
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val evaluator = ThresholdEvaluator()
    private val lock = Any()

    private val _thresholds = MutableStateFlow(ThresholdSettings())
    /** Current thresholds, in Celsius. */
    val thresholds: StateFlow<ThresholdSettings> = _thresholds.asStateFlow()

    private val _activeAlerts = MutableStateFlow<List<ActiveAlert>>(emptyList())
    val activeAlerts: StateFlow<List<ActiveAlert>> = _activeAlerts.asStateFlow()

    private val _minArmed = MutableStateFlow(false)
    /** The min alarm is live (cooking and up to temperature) — before that "below min" is just heat-up. */
    val minArmed: StateFlow<Boolean> = _minArmed.asStateFlow()

    @Volatile private var loaded = false
    /** Set when the user saves thresholds before the stored ones finished loading. */
    @Volatile private var userEdited = false
    /**
     * Latest thresholds to write. A single collector persists them, so writes can't land out
     * of order (separate coroutines per change could leave an older value stored).
     */
    private val toPersist = MutableStateFlow<ThresholdSettings?>(null)
    @Volatile private var preferCelsius = true
    @Volatile private var autoPct = AnovaSettings.DEFAULT_THRESHOLD_AUTO_PCT
    private var lastTarget: Float? = null

    init {
        scope.launch {
            preferCelsius = settings.tempUnitCelsius.first()
            var t = ThresholdSettings(
                minTempEnabled = settings.thresholdMinEnabled.first(),
                minTemp        = settings.thresholdMinTemp.first(),
                isAutoMin      = settings.thresholdMinAuto.first(),
                maxTempEnabled = settings.thresholdMaxEnabled.first(),
                maxTemp        = settings.thresholdMaxTemp.first()
            )
            // One-time migration: thresholds used to be saved in the display unit.
            if (!settings.thresholdsInCelsius.first()) {
                if (!preferCelsius) {
                    t = t.copy(
                        minTemp = if (t.minTemp > 0f) Temperatures.fToC(t.minTemp) else 0f,
                        maxTemp = Temperatures.fToC(t.maxTemp)
                    )
                    AppLogger.i(TAG, "Migrated thresholds from °F to °C")
                }
                persist(t)
                settings.setThresholdsInCelsius(true)
            }
            synchronized(lock) {
                if (!userEdited) _thresholds.value = t   // don't clobber an edit made meanwhile
                loaded = true
            }
        }
        scope.launch { toPersist.filterNotNull().collect { persist(it) } }
        scope.launch { settings.tempUnitCelsius.collect { preferCelsius = it } }
        scope.launch {
            settings.thresholdAutoPct.collect { pct ->
                autoPct = pct
                // Auto min follows the percentage too, not only the target.
                synchronized(lock) {
                    val target = lastTarget
                    if (loaded && target != null && _thresholds.value.isAutoMin) applyAuto(target, revertToAuto = false)
                }
            }
        }
    }

    /**
     * Feed every device state update here (temperatures in [state].unit). [cookExpected]: a
     * cook should be running — true while running, and after an unexpected stop (so the low
     * alarm keeps guarding the cooling water).
     */
    fun onState(state: AnovaDeviceState, cookExpected: Boolean = state.status == AnovaStatus.RUNNING) {
        if (!loaded) return
        val unit = state.unit
        val currentC = state.currentTemp?.let { Temperatures.toCelsius(it, unit) }
        val targetC = state.targetTemp?.let { Temperatures.toCelsius(it, unit) }
        val events = synchronized(lock) {
            if (targetC != null) trackTarget(targetC)
            evaluator.evaluate(currentC, targetC, cookExpected,
                _thresholds.value, System.currentTimeMillis())
                .also { _minArmed.value = evaluator.minArmed }
        }
        events.forEach { handle(it) }
    }

    /** The connection dropped (no readings until it is back). */
    fun onConnectionLost() {
        synchronized(lock) { evaluator.onConnectionLost(System.currentTimeMillis()) }
    }

    /** Called under [lock]. Keeps the auto min threshold tracking the target. */
    private fun trackTarget(targetC: Float) {
        val prev = lastTarget
        if (prev == null) {
            // First observation this process — not a user change. Refresh the auto value,
            // leave a manual override alone so it survives restarts.
            lastTarget = targetC
            if (_thresholds.value.isAutoMin) applyAuto(targetC, revertToAuto = false)
        } else if (kotlin.math.abs(targetC - prev) >= 0.05f) {
            // Target changed → a manual override lasts only until the target changes.
            lastTarget = targetC
            applyAuto(targetC, revertToAuto = true)
            evaluator.onTargetChanged()
        }
    }

    private fun applyAuto(targetC: Float, revertToAuto: Boolean) {
        val cur = _thresholds.value
        val updated = cur.copy(
            isAutoMin = if (revertToAuto) true else cur.isAutoMin,
            minTemp = if (revertToAuto || cur.isAutoMin) targetC * (1f - autoPct) else cur.minTemp
        )
        if (updated != cur) {
            _thresholds.value = updated
            toPersist.value = updated
        }
    }

    private fun handle(e: ThresholdEvaluator.Event) {
        when (e) {
            is ThresholdEvaluator.Event.Fire -> {
                val msg = "Temp ${fmt(e.tempC)} — ${if (e.type == AlertType.MIN) "below min" else "above max"} ${fmt(e.limitC)}"
                AppLogger.w(TAG, "Alarm ${e.type}: $msg")
                alertManager.postTempAlert(msg,
                    if (e.type == AlertType.MIN) AnovaAlertManager.NOTIFICATION_ID_TEMP_MIN
                    else AnovaAlertManager.NOTIFICATION_ID_TEMP_MAX)
                _activeAlerts.update { list -> list.filter { it.type != e.type } + ActiveAlert(msg, e.type) }
            }
            is ThresholdEvaluator.Event.Clear -> {
                _activeAlerts.update { list -> list.filter { it.type != e.type } }
                alertManager.cancel(
                    if (e.type == AlertType.MIN) AnovaAlertManager.NOTIFICATION_ID_TEMP_MIN
                    else AnovaAlertManager.NOTIFICATION_ID_TEMP_MAX)
                if (_activeAlerts.value.isEmpty()) alertManager.stopAlertSound()
            }
        }
    }

    fun acknowledge() {
        synchronized(lock) { evaluator.acknowledge() }
        _activeAlerts.value = emptyList()
        alertManager.cancelTempAlerts()
        alertManager.stopAlertSound()
    }

    fun snooze() {
        val types = _activeAlerts.value.map { it.type }
        synchronized(lock) { evaluator.snooze(types, System.currentTimeMillis() + SNOOZE_MS) }
        _activeAlerts.value = emptyList()
        alertManager.cancelTempAlerts()
        alertManager.stopAlertSound()
    }

    /** Save new thresholds (Celsius). An auto min is recomputed from the live target. */
    fun update(t: ThresholdSettings) {
        val saved = synchronized(lock) {
            val target = lastTarget
            val v = if (t.isAutoMin && target != null) t.copy(minTemp = target * (1f - autoPct)) else t
            _thresholds.value = v
            userEdited = true
            evaluator.reset()
            v
        }
        _activeAlerts.value = emptyList()
        alertManager.cancelTempAlerts()
        alertManager.stopAlertSound()
        toPersist.value = saved
    }

    private suspend fun persist(t: ThresholdSettings) = settings.saveThresholds(
        minEnabled = t.minTempEnabled, minTemp = t.minTemp, isAutoMin = t.isAutoMin,
        maxEnabled = t.maxTempEnabled, maxTemp = t.maxTemp
    )

    private fun fmt(c: Float): String {
        val v = Temperatures.fromCelsius(c, preferCelsius)
        return "%.1f%s".format(v, if (preferCelsius) "°C" else "°F")
    }
}
