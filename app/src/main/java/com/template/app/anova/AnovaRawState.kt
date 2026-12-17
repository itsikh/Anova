package com.template.app.anova

/** Parsed device state returned by every transport's poll(). */
data class AnovaRawState(
    val currentTemp: Float?,
    val targetTemp: Float? = null,
    val unit: TempUnit = TempUnit.CELSIUS,
    val timerMinutes: Int?,
    val status: AnovaStatus = AnovaStatus.UNKNOWN,
    /** Cloud only: whether the cooker itself is online. Null when unknown. */
    val deviceOnline: Boolean? = null,
    /** When this data was actually received from the device/cloud (not when it was re-polled). */
    val observedAtMs: Long = System.currentTimeMillis()
)
