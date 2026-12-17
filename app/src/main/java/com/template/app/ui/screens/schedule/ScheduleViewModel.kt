package com.template.app.ui.screens.schedule

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.template.app.anova.AnovaSettings
import com.template.app.schedule.AnovaScheduler
import com.template.app.schedule.ScheduleDao
import com.template.app.schedule.ScheduleEntry
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class ScheduleViewModel @Inject constructor(
    scheduleDao: ScheduleDao,
    settings: AnovaSettings,
    private val scheduler: AnovaScheduler
) : ViewModel() {

    val schedules: StateFlow<List<ScheduleEntry>> = scheduleDao.getAllSchedules()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val useCelsius: StateFlow<Boolean> = settings.tempUnitCelsius
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    private val _exactAlarmsAllowed = MutableStateFlow(scheduler.canScheduleExact())
    /** False when Android won't let us fire at the exact minute (schedules may be late). */
    val exactAlarmsAllowed: StateFlow<Boolean> = _exactAlarmsAllowed.asStateFlow()

    /** Re-check after returning from the system settings screen. */
    fun refreshPermissions() { _exactAlarmsAllowed.value = scheduler.canScheduleExact() }

    /** Saves a new schedule (id == 0) or updates an existing pending one. */
    fun save(entry: ScheduleEntry) {
        if (entry.id == 0L) scheduler.schedule(entry) else scheduler.update(entry)
    }

    fun delete(entry: ScheduleEntry) = scheduler.delete(entry)

    /** The schedule being executed right now (connecting / retrying), if any. */
    val runningId: StateFlow<Long?> = scheduler.runningId
}
