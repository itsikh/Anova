package com.template.app.presets

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.template.app.anova.AnovaRepository
import com.template.app.logging.AppLogger
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class PresetsViewModel @Inject constructor(
    private val presetDao: PresetDao,
    private val repository: AnovaRepository
) : ViewModel() {

    val presets: StateFlow<List<Preset>> = presetDao.getAllFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun save(preset: Preset) {
        viewModelScope.launch {
            presetDao.upsert(preset)
            AppLogger.i(TAG, "Preset saved: ${preset.name}")
        }
    }

    fun delete(preset: Preset) {
        viewModelScope.launch {
            presetDao.delete(preset)
            AppLogger.i(TAG, "Preset deleted: ${preset.name}")
        }
    }

    /**
     * Start a cook with the preset's temperature (stored in Celsius) and timer in a single
     * CMD_APC_START. Previously this set the temperature, then sent START with the *old*
     * cached setpoint — which could undo the preset — and converted to the display unit
     * rather than the unit the command was sent in.
     */
    fun startCookWithPreset(preset: Preset, onError: (String) -> Unit, onDone: () -> Unit) {
        // One start at a time: a double tap must not send two STARTs.
        if (_starting.value) return
        _starting.value = true
        viewModelScope.launch {
            try {
                val timerSecs = if (preset.timerMinutes > 0) preset.timerMinutes * 60 else null
                val started = repository.ensureConnected(timeoutMs = 20_000L) &&
                    repository.startCook(targetC = preset.targetTemp, timerSeconds = timerSecs)
                if (!started) {
                    onError(repository.lastCommandError ?: "Failed to start cook — check connection.")
                    return@launch
                }
                AppLogger.i(TAG, "Cook started with preset: ${preset.name}")
                onDone()
            } finally {
                _starting.value = false
            }
        }
    }

    private val _starting = MutableStateFlow(false)
    /** A preset start is in flight. */
    val starting: StateFlow<Boolean> = _starting.asStateFlow()

    companion object {
        private const val TAG = "PresetsViewModel"
    }
}
