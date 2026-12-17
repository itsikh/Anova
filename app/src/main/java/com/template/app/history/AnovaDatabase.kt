package com.template.app.history

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.template.app.presets.Preset
import com.template.app.presets.PresetDao
import com.template.app.schedule.ScheduleDao
import com.template.app.schedule.ScheduleEntry

@Database(
    entities = [TemperatureReading::class, ScheduleEntry::class, Preset::class],
    version = 4,
    exportSchema = false
)
abstract class AnovaDatabase : RoomDatabase() {
    abstract fun temperatureReadingDao(): TemperatureReadingDao
    abstract fun scheduleDao(): ScheduleDao
    abstract fun presetDao(): PresetDao

    companion object {
        @Volatile private var INSTANCE: AnovaDatabase? = null

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("""
                    CREATE TABLE IF NOT EXISTS schedules (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        type TEXT NOT NULL,
                        scheduledAtMs INTEGER NOT NULL,
                        targetTemp REAL,
                        timerSeconds INTEGER,
                        createdAtMs INTEGER NOT NULL,
                        isPending INTEGER NOT NULL DEFAULT 1
                    )
                """.trimIndent())
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("""
                    CREATE TABLE IF NOT EXISTS presets (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        name TEXT NOT NULL,
                        targetTemp REAL NOT NULL,
                        timerMinutes INTEGER NOT NULL,
                        notes TEXT NOT NULL DEFAULT '',
                        createdAtMs INTEGER NOT NULL
                    )
                """.trimIndent())
            }
        }

        /** Adds the target temp to history rows and an outcome status to schedules. */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE temperature_readings ADD COLUMN targetTemp REAL")
                database.execSQL("ALTER TABLE schedules ADD COLUMN status TEXT NOT NULL DEFAULT 'PENDING'")
                database.execSQL("ALTER TABLE schedules ADD COLUMN resultMessage TEXT")
                database.execSQL("UPDATE schedules SET status = 'DONE' WHERE isPending = 0")
                // targetTemp is Celsius from v4 on; v3 stored it in the display unit as typed.
                // No sous-vide setpoint is above 95 °C, so a pending value above that was
                // typed in °F — convert it rather than sending e.g. "140" as 140 °C.
                database.execSQL(
                    "UPDATE schedules SET targetTemp = (targetTemp - 32) * 5.0 / 9.0 " +
                    "WHERE isPending = 1 AND targetTemp IS NOT NULL AND targetTemp > 95"
                )
            }
        }

        fun getInstance(context: Context): AnovaDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AnovaDatabase::class.java,
                    "anova_db"
                )
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                .build().also { INSTANCE = it }
            }
    }
}
