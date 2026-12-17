package com.template.app.ui.screens.history

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.template.app.ui.theme.AnovaOrange
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(
    onBack: () -> Unit,
    vm: HistoryViewModel = hiltViewModel()
) {
    val points by vm.points.collectAsState()
    val range by vm.range.collectAsState()
    val useCelsius by vm.useCelsius.collectAsState()
    val message by vm.message.collectAsState()
    val sampleMs by vm.sampleMs.collectAsState()
    val unit = if (useCelsius) "°C" else "°F"

    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it)
            vm.clearMessage()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text("History") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                    }
                },
                actions = {
                    // Export covers all history, not just the selected range.
                    IconButton(onClick = { vm.exportCsv() }) {
                        Icon(Icons.Default.Share, "Export CSV")
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(innerPadding).padding(horizontal = 16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HistoryRange.entries.forEach { r ->
                    FilterChip(
                        selected = r == range,
                        onClick = { vm.setRange(r) },
                        label = { Text(r.label) }
                    )
                }
            }
            Spacer(Modifier.height(8.dp))

            if (points.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        if (range == HistoryRange.LAST_COOK)
                            "No cook recorded yet. Readings are recorded while the app is connected to the cooker."
                        else
                            "No readings in this period. Readings are recorded while the app is connected to the cooker.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                return@Scaffold
            }

            val temps = points.map { it.temp }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                StatChip("Min", "%.1f%s".format(temps.min(), unit))
                StatChip("Avg", "%.1f%s".format(temps.average().toFloat(), unit))
                StatChip("Max", "%.1f%s".format(temps.max(), unit))
                StatChip("Readings", points.size.toString())
            }

            Spacer(Modifier.height(12.dp))
            TemperatureChart(points = points, gapMs = maxGapMs(sampleMs))

            Spacer(Modifier.height(16.dp))
            Text("Readings", style = MaterialTheme.typography.titleSmall)
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            // Newest first in the list.
            val newestFirst = remember(points) { points.asReversed() }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(newestFirst, key = { it.id }) { p -> ReadingRow(p, unit) }
            }
        }
    }
}

@Composable
private fun StatChip(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleSmall, color = AnovaOrange)
        Text(label, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * Temperature over real time (x is proportional to timestamp, not sample index), with the
 * target temperature as a dashed line. Gaps in recording (longer than [gapMs]) break the line.
 */
@Composable
private fun TemperatureChart(points: List<HistoryPoint>, gapMs: Long) {
    if (points.size < 2) return

    val targetColor = MaterialTheme.colorScheme.tertiary
    val labelColor = android.graphics.Color.parseColor("#88888888")
    val spansDays = points.last().timestamp - points.first().timestamp > 24 * 3_600_000L
    val axisFmt = remember(spansDays) {
        SimpleDateFormat(if (spansDays) "MM/dd" else "HH:mm", Locale.getDefault())
    }

    ElevatedCard(
        modifier = Modifier.fillMaxWidth().height(200.dp),
        shape = RoundedCornerShape(16.dp),
        elevation = CardDefaults.elevatedCardElevation(defaultElevation = 1.dp),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Canvas(modifier = Modifier.fillMaxSize().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 20.dp)) {
            val values = points.map { it.temp } + points.mapNotNull { it.target }
            val minV = values.min()
            val maxV = values.max()
            val span = (maxV - minV).coerceAtLeast(1f)
            val lo = minV - span * 0.05f
            val hi = maxV + span * 0.05f
            val t0 = points.first().timestamp
            val t1 = points.last().timestamp
            val dt = (t1 - t0).coerceAtLeast(1L).toFloat()
            val w = size.width
            val h = size.height
            fun x(ts: Long) = w * (ts - t0) / dt
            fun y(v: Float) = h * (1f - (v - lo) / (hi - lo))

            for (i in 0..2) {
                val gy = h * i / 2f
                drawLine(Color(0x22888888), Offset(0f, gy), Offset(w, gy), strokeWidth = 1f)
            }

            // Target line (step-wise; segments only where a target is known).
            val target = Path()
            var prevTarget: HistoryPoint? = null
            points.forEach { p ->
                val tv = p.target
                val prev = prevTarget
                if (tv == null) { prevTarget = null; return@forEach }
                if (prev == null || p.timestamp - prev.timestamp > gapMs) {
                    target.moveTo(x(p.timestamp), y(tv))
                } else {
                    target.lineTo(x(p.timestamp), y(prev.target!!))
                    target.lineTo(x(p.timestamp), y(tv))
                }
                prevTarget = p
            }
            drawPath(
                target, color = targetColor,
                style = Stroke(width = 2f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f)))
            )

            // Temperature line.
            val line = Path()
            points.forEachIndexed { i, p ->
                val px = x(p.timestamp)
                val py = y(p.temp)
                if (i == 0 || p.timestamp - points[i - 1].timestamp > gapMs) line.moveTo(px, py)
                else line.lineTo(px, py)
            }
            drawPath(line, color = AnovaOrange, style = Stroke(width = 2.5f))

            drawIntoCanvas { canvas ->
                val paint = android.graphics.Paint().apply {
                    color = labelColor; textSize = 26f; isAntiAlias = true
                }
                canvas.nativeCanvas.drawText("%.1f".format(hi), 4f, 24f, paint)
                canvas.nativeCanvas.drawText("%.1f".format(lo), 4f, h - 4f, paint)
                canvas.nativeCanvas.drawText(axisFmt.format(Date(t0)), 0f, h + 18f, paint)
                val end = axisFmt.format(Date(t1))
                canvas.nativeCanvas.drawText(end, w - paint.measureText(end), h + 18f, paint)
            }
        }
    }
    Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("— temperature", color = AnovaOrange, style = MaterialTheme.typography.labelSmall)
        Spacer(Modifier.width(12.dp))
        Text("- - target", color = targetColor, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun ReadingRow(p: HistoryPoint, unit: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(formatTimestamp(p.timestamp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text("%.1f%s".format(p.temp, unit), style = MaterialTheme.typography.bodyMedium)
        p.target?.let {
            Text("→ %.1f".format(it), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp))
        }
        Text(p.status, style = MaterialTheme.typography.labelSmall,
            color = if (p.status == "running") Color(0xFF4CAF50)
                    else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 12.dp))
    }
}

private fun formatTimestamp(millis: Long): String =
    SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()).format(Date(millis))
