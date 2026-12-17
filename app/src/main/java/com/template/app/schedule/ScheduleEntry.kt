package com.template.app.schedule

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "schedules")
data class ScheduleEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val type: String,              // TYPE_START | TYPE_STOP
    val scheduledAtMs: Long,       // when to fire
    val targetTemp: Float? = null, // START only, Celsius
    val timerSeconds: Int? = null, // START only
    val createdAtMs: Long = System.currentTimeMillis(),
    val isPending: Boolean = true, // kept in sync with status == PENDING (used by queries)
    @ColumnInfo(defaultValue = "PENDING") val status: String = STATUS_PENDING,
    /** Human-readable outcome, e.g. why it failed. */
    val resultMessage: String? = null
) {
    companion object {
        const val TYPE_START = "START"
        const val TYPE_STOP  = "STOP"

        const val STATUS_PENDING = "PENDING"
        const val STATUS_DONE    = "DONE"
        const val STATUS_FAILED  = "FAILED"
        /** Due time passed while the phone was off / app couldn't run. Not executed (safety). */
        const val STATUS_MISSED  = "MISSED"
    }
}
