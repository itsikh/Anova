package com.template.app.anova

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * A connection to the cooker. All temperatures passed to control methods are **Celsius**.
 * Control methods return true only when the command was accepted; transports that don't
 * support control (local BLE/Wi-Fi, read-only) keep the defaults.
 */
interface AnovaTransport {
    val connectionState: StateFlow<ConnectionState>
    val deviceName: StateFlow<String?>

    /**
     * Push-based transports (WebSocket) expose a Flow that emits on every state update.
     * Poll-based transports (BLE, WiFi) return null here.
     */
    val rawStateFlow: Flow<AnovaRawState>? get() = null

    suspend fun poll(): AnovaRawState?
    fun connect(address: String? = null)
    fun disconnect()

    /** Start a cook at [targetC] (null = current setpoint) with an optional timer. */
    suspend fun startCook(targetC: Float? = null, timerSeconds: Int? = null): Boolean = false

    suspend fun stopCook(): Boolean = false

    /** Change the setpoint without starting/stopping. */
    suspend fun setTargetTemp(targetC: Float): Boolean = false

    /** Set the timer so that [seconds] remain from now. */
    suspend fun setTimer(seconds: Int): Boolean = false
}
