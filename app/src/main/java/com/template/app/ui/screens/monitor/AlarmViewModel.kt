package com.template.app.ui.screens.monitor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.template.app.anova.AnovaRepository
import com.template.app.anova.AnovaSettings
import com.template.app.anova.CookGuard
import com.template.app.anova.Temperatures
import com.template.app.anova.TemperatureAlarms
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/**
 * What the app-wide alarm screen ([AlarmHost]) needs, and nothing else — it lives at the
 * activity level, so it must not repeat the main screen's start-up work (auto-reconnect).
 */
@HiltViewModel
class AlarmViewModel @Inject constructor(
    private val repository: AnovaRepository,
    settings: AnovaSettings,
    private val alarms: TemperatureAlarms,
    private val guard: CookGuard
) : ViewModel() {
    val guardStatus: StateFlow<CookGuard.Status> = guard.status
    val activeAlerts: StateFlow<List<ActiveAlert>> = alarms.activeAlerts
    val useCelsius: StateFlow<Boolean> = settings.tempUnitCelsius
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    /** The water temperature now, in the display unit (null = no reading). */
    val currentTemp: StateFlow<Float?> = combine(repository.deviceState, settings.tempUnitCelsius) { s, celsius ->
        s.currentTemp?.let { t -> Temperatures.fromCelsius(Temperatures.toCelsius(t, s.unit), celsius) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    fun acknowledgeGuard(alarm: CookGuard.Alarm) = guard.acknowledge(alarm)
    fun resumeGuardedCook() = guard.resumeNow()
    fun retryConnection() = repository.retryNow()
    fun acknowledgeAlerts() = alarms.acknowledge()
    fun snoozeAlerts() = alarms.snooze()
}
