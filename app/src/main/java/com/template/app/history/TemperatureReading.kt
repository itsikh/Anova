package com.template.app.history

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A single temperature reading persisted to the local Room database.
 * Recorded at the configured history sample interval while connected.
 */
@Entity(tableName = "temperature_readings")
data class TemperatureReading(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestamp: Long,          // System.currentTimeMillis()
    val temperature: Float,       // In [unit]
    val unit: String,             // "C" or "F" (rows before v0.0.43 may say "CELSIUS"/"FAHRENHEIT")
    val status: String,           // "running", "stopped", "unknown"
    val timerMinutes: Int?,       // null if timer is not active
    val targetTemp: Float? = null // In [unit]; null for rows recorded before v0.0.43
)
