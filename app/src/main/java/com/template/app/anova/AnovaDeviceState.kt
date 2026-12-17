package com.template.app.anova

data class AnovaDeviceState(
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val cookerId: String? = null,
    val currentTemp: Float? = null,
    val targetTemp: Float? = null,
    val unit: TempUnit = TempUnit.CELSIUS,
    val timerMinutes: Int? = null,
    val status: AnovaStatus = AnovaStatus.UNKNOWN,
    val deviceName: String? = null,
    val lastUpdated: Long = 0L,
    val connectionError: String? = null,
    /**
     * Cloud only: false when the Anova cloud reports the cooker itself as offline (unplugged,
     * off its Wi-Fi). The app can be connected to the cloud while the cooker is unreachable.
     */
    val deviceOnline: Boolean? = null,
    /** Cloud only: the cooker's fault flags (low water, heater) — null when not reported. */
    val health: CookerHealth? = null,
    /** Cloud only: the cloud's own time for the current state (see [AnovaRawState.cloudUpdatedAtMs]). */
    val cloudUpdatedAtMs: Long? = null
)

/** Fault flags the cooker reports in its state (verified on a Precision Cooker 3.0). */
data class CookerHealth(
    /** Water level getting low. */
    val lowWaterWarning: Boolean = false,
    /** Water too low — the cooker stops heating. */
    val lowWaterEmpty: Boolean = false,
    /** Heater switching element failed (`systemInfo.triacsFailed`). */
    val heaterFailed: Boolean = false,
    /** The cooker's own "resume after power interruption" setting. */
    val resumesAfterPowerCut: Boolean? = null,
    /** The cooker's mode string as reported ("cook", "idle", or others such as "low_water"). */
    val mode: String? = null
)

enum class ConnectionState {
    DISCONNECTED, SCANNING, CONNECTING, CONNECTED,
    /** Lost connection — auto-retry in progress. Offline notification held until retries exhausted. */
    RECONNECTING
}

enum class TempUnit {
    CELSIUS, FAHRENHEIT;
    val symbol: String get() = if (this == CELSIUS) "°C" else "°F"
}

enum class AnovaStatus {
    RUNNING, STOPPED, UNKNOWN
}
