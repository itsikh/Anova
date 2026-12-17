package com.template.app

import androidx.lifecycle.ViewModel
import com.template.app.anova.CookGuard
import com.template.app.update.AutoUpdater
import com.template.app.update.UpdateInfo
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject

/**
 * Activity-level state: the update prompt. [AutoUpdater] does the work; this only remembers
 * which version the user said "Later" to, so reopening the app doesn't ask again.
 */
@HiltViewModel
class MainViewModel @Inject constructor(
    private val updater: AutoUpdater,
    guard: CookGuard
) : ViewModel() {

    val update: StateFlow<AutoUpdater.State> = updater.state
    /** A cook is being protected (the prompt says the app restarts for a moment). */
    val guardStatus: StateFlow<CookGuard.Status> = guard.status

    private val _dismissed = MutableStateFlow<String?>(null)
    /** The version the user postponed (no prompt for it again until the next app start). */
    val dismissedVersion: StateFlow<String?> = _dismissed.asStateFlow()

    /** The app came to the front: check (throttled; respects the auto-check setting). */
    fun onAppVisible() = updater.checkInBackground()

    fun install(info: UpdateInfo) = updater.install(info)
    fun installLatest() = updater.installLatest()
    fun later(info: UpdateInfo) { _dismissed.value = info.version }
    fun clearFailure() = updater.clearFailure()
}
