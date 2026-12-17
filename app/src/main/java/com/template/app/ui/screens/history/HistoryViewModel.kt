package com.template.app.ui.screens.history

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.template.app.anova.AnovaSettings
import com.template.app.anova.TempUnit
import com.template.app.anova.Temperatures
import com.template.app.history.TemperatureReadingDao
import com.template.app.logging.AppLogger
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

enum class HistoryRange(val label: String, val ms: Long) {
    /** The most recent cook session (spec: "graph per cook session"). Searched within 30 days. */
    LAST_COOK("Last cook", 30 * 86_400_000L),
    H6("6h", 6 * 3_600_000L),
    H24("24h", 24 * 3_600_000L),
    D7("7d", 7 * 86_400_000L),
    D30("30d", 30 * 86_400_000L),
    ALL("All", Long.MAX_VALUE / 4)
}

/** A reading converted to the user's display unit. */
data class HistoryPoint(
    val id: Long,
    val timestamp: Long,
    val temp: Float,
    val target: Float?,
    val status: String
)

/** Gap between samples beyond which recording is treated as interrupted. */
fun maxGapMs(sampleMs: Long): Long = maxOf(10 * 60_000L, sampleMs * 5 / 2)

object HistorySessions {
    /**
     * The last contiguous run of "running" samples in [points] (oldest first), where no two
     * consecutive samples are more than [maxGapMs] apart. Empty if nothing was ever running.
     */
    fun lastCook(points: List<HistoryPoint>, maxGapMs: Long): List<HistoryPoint> {
        val end = points.indexOfLast { it.status == "running" }
        if (end < 0) return emptyList()
        var start = end
        while (start > 0 &&
            points[start - 1].status == "running" &&
            points[start].timestamp - points[start - 1].timestamp <= maxGapMs
        ) start--
        return points.subList(start, end + 1)
    }
}

@HiltViewModel
class HistoryViewModel @Inject constructor(
    private val readingDao: TemperatureReadingDao,
    private val settings: AnovaSettings,
    @ApplicationContext private val context: Context
) : ViewModel() {

    private val _range = MutableStateFlow(HistoryRange.LAST_COOK)
    val range: StateFlow<HistoryRange> = _range.asStateFlow()
    fun setRange(r: HistoryRange) { _range.value = r }

    val useCelsius: StateFlow<Boolean> = settings.tempUnitCelsius
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    /** Current history sample interval; the chart uses it to tell gaps from normal spacing. */
    val sampleMs: StateFlow<Long> = settings.historySampleMs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AnovaSettings.DEFAULT_HISTORY_SAMPLE_MS)

    /** Points in the selected range, oldest first, in the display unit. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val points: StateFlow<List<HistoryPoint>> = combine(
        _range.flatMapLatest { r -> readingDao.getReadingsSince(System.currentTimeMillis() - r.ms) },
        settings.tempUnitCelsius,
        settings.historySampleMs,
        _range
    ) { rows, celsius, sample, range ->
        val to = if (celsius) TempUnit.CELSIUS else TempUnit.FAHRENHEIT
        val converted = rows.map { r ->
            val from = Temperatures.unitFromStored(r.unit)
            HistoryPoint(
                id = r.id, timestamp = r.timestamp,
                temp = Temperatures.convert(r.temperature, from, to),
                target = r.targetTemp?.let { Temperatures.convert(it, from, to) },
                status = r.status
            )
        }
        if (range == HistoryRange.LAST_COOK) HistorySessions.lastCook(converted, maxGapMs(sample))
        else converted
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _message = MutableStateFlow<String?>(null)
    /** One-off feedback (e.g. export failed). */
    val message: StateFlow<String?> = _message.asStateFlow()
    fun clearMessage() { _message.value = null }

    /** Share all history as CSV: date, temp, target, unit, status, timer remaining. */
    fun exportCsv() {
        viewModelScope.launch {
            try {
                val celsius = settings.tempUnitCelsius.first()
                val to = if (celsius) TempUnit.CELSIUS else TempUnit.FAHRENHEIT
                val unitLabel = if (celsius) "C" else "F"
                val uri = withContext(Dispatchers.IO) {
                    val all = readingDao.getAllReadings()
                    if (all.isEmpty()) return@withContext null
                    val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    val sb = StringBuilder("timestamp,date,temperature,target,unit,status,timer_remaining_minutes\n")
                    all.forEach { r ->
                        val from = Temperatures.unitFromStored(r.unit)
                        val t = "%.2f".format(Locale.US, Temperatures.convert(r.temperature, from, to))
                        val target = r.targetTemp?.let { "%.2f".format(Locale.US, Temperatures.convert(it, from, to)) } ?: ""
                        sb.append("${r.timestamp},${dateFmt.format(Date(r.timestamp))},$t,$target,$unitLabel,${r.status},${r.timerMinutes ?: ""}\n")
                    }
                    // Must live under a path declared in res/xml/file_paths.xml ("exports/"),
                    // otherwise FileProvider throws. Keep only the latest export.
                    val dir = File(context.cacheDir, "exports").apply { mkdirs() }
                    dir.listFiles()?.forEach { it.delete() }
                    val file = File(dir, "anova_history_${System.currentTimeMillis()}.csv")
                    file.writeText(sb.toString())
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                }
                if (uri == null) { _message.value = "No history to export yet."; return@launch }
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/csv"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(Intent.createChooser(shareIntent, "Export History").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (e: Exception) {
                AppLogger.e("HistoryViewModel", "CSV export failed: ${e.message}")
                _message.value = "Export failed: ${e.message}"
            }
        }
    }
}
