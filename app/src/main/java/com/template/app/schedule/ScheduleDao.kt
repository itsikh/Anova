package com.template.app.schedule

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ScheduleDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: ScheduleEntry): Long

    @Delete
    suspend fun delete(entry: ScheduleEntry)

    @Update
    suspend fun update(entry: ScheduleEntry)

    @Query("SELECT * FROM schedules WHERE id = :id")
    suspend fun getById(id: Long): ScheduleEntry?

    @Query("SELECT * FROM schedules WHERE isPending = 1 ORDER BY scheduledAtMs ASC")
    fun getPendingSchedules(): Flow<List<ScheduleEntry>>

    @Query("SELECT * FROM schedules WHERE isPending = 1 ORDER BY scheduledAtMs ASC")
    suspend fun getPendingList(): List<ScheduleEntry>

    /** Upcoming first (soonest at top), then history (most recent first). */
    @Query("SELECT * FROM schedules ORDER BY isPending DESC, CASE WHEN isPending = 1 THEN scheduledAtMs ELSE -scheduledAtMs END ASC")
    fun getAllSchedules(): Flow<List<ScheduleEntry>>

    @Query("SELECT * FROM schedules WHERE isPending = 1 AND scheduledAtMs <= :nowMs ORDER BY scheduledAtMs ASC")
    suspend fun getDueSchedules(nowMs: Long): List<ScheduleEntry>

    /**
     * Finish a pending run. Only matches the row as it was when the run began: if the user
     * edited (re-timed) or deleted it meanwhile, nothing is overwritten. Returns rows changed.
     */
    @Query("UPDATE schedules SET isPending = 0, status = :status, resultMessage = :message WHERE id = :id AND isPending = 1 AND scheduledAtMs = :scheduledAtMs")
    suspend fun markFinished(id: Long, scheduledAtMs: Long, status: String, message: String?): Int

    @Query("DELETE FROM schedules WHERE scheduledAtMs < :beforeMs AND isPending = 0")
    suspend fun purgeOld(beforeMs: Long)
}
