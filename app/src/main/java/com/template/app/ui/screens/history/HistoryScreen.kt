package com.template.app.ui.screens.history

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.template.app.anova.GuardRules
import com.template.app.ui.theme.Night
import com.template.app.ui.theme.NightSectionLabel
import com.template.app.ui.theme.NightSystemBars
import com.template.app.ui.theme.NightTopBar
import com.template.app.ui.theme.VSpace
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

@Composable
fun HistoryScreen(
    onBack: () -> Unit,
    vm: HistoryViewModel = hiltViewModel()
) {
    val cooks by vm.cooks.collectAsState()
    val selectedKey by vm.selected.collectAsState()
    val message by vm.message.collectAsState()
    val sampleMs by vm.sampleMs.collectAsState()

    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it)
            vm.clearMessage()
        }
    }
    NightSystemBars()
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    Box(Modifier.fillMaxSize().background(Night.Bg)) {
        Column(Modifier.fillMaxSize()) {
            NightTopBar("History", onBack) {
                // Export covers all recorded readings, not just these cooks.
                IconButton(onClick = { vm.exportCsv() }) {
                    Icon(Icons.Default.Share, "Export all readings as CSV", tint = Night.TextDim)
                }
            }
            if (cooks.isEmpty()) {
                Text(
                    "No cooks recorded yet. Readings are recorded while the app is connected to the cooker.",
                    fontSize = 18.sp, lineHeight = 26.sp, color = Night.TextDim,
                    modifier = Modifier.padding(horizontal = 28.dp, vertical = 24.dp)
                )
                return@Column
            }
            val selected = cooks.firstOrNull { it.startMs == selectedKey } ?: cooks.first()
            val others = cooks.filter { it !== selected }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().navigationBarsPadding(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 24.dp, end = 24.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item(key = "selected-${selected.startMs}") {
                    Column {
                        Text(cookTitle(selected), fontSize = 15.sp, color = Night.TextFaint, fontWeight = FontWeight.Medium)
                        VSpace(6.dp)
                        Text(cookSentence(selected), fontSize = 22.sp, lineHeight = 30.sp, color = Night.Text)
                        VSpace(18.dp)
                        CookChart(selected, maxGapMs(sampleMs))
                        VSpace(20.dp)
                    }
                }
                if (others.isNotEmpty()) {
                    item(key = "earlier") { NightSectionLabel(if (selected === cooks.first()) "Earlier" else "Other cooks") }
                }
                items(others, key = { it.startMs }) { c ->
                    CookRow(c, onClick = {
                        vm.select(c.startMs)
                        scope.launch { listState.animateScrollToItem(0) }
                    })
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
    }
}

@Composable
private fun CookRow(c: CookSummary, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Night.Panel)
            .clickable(onClick = onClick).padding(horizontal = 18.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(c.target?.let { "%.1f° cook".format(it) } ?: "Cook", fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold, color = Night.Text)
            Text("${dayLabel(c.startMs)} · ${GuardRules.formatDuration(c.durationMs)}",
                fontSize = 14.sp, color = Night.TextDim, modifier = Modifier.padding(top = 2.dp))
        }
        val (label, color) = verdictChip(c)
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = color)
    }
}

/**
 * Temperature over real time, with the safe line dashed in blue and the target faint. Gaps in
 * recording (longer than [gapMs]) break the line instead of drawing a guess across them.
 */
@Composable
private fun CookChart(cook: CookSummary, gapMs: Long) {
    val points = cook.points
    if (points.size < 2) return
    val spansDays = cook.durationMs > 24 * 3_600_000L
    val axisFmt = remember(spansDays) { SimpleDateFormat(if (spansDays) "EEE HH:mm" else "HH:mm", Locale.getDefault()) }
    val desc = "Chart: water temperature from ${axisFmt.format(Date(cook.startMs))} to ${axisFmt.format(Date(cook.endMs))}" +
        (cook.safeLine?.let { ", safe line %.1f°".format(it) } ?: "")

    Box(
        Modifier.fillMaxWidth().height(220.dp).clip(RoundedCornerShape(20.dp)).background(Night.Panel)
            .semantics { contentDescription = desc }
    ) {
        Canvas(Modifier.fillMaxSize().padding(start = 16.dp, end = 16.dp, top = 22.dp, bottom = 30.dp)) {
            val values = points.map { it.temp } + listOfNotNull(cook.target, cook.safeLine)
            val minV = values.min()
            val maxV = values.max()
            val span = (maxV - minV).coerceAtLeast(2f)
            val lo = minV - span * 0.08f
            val hi = maxV + span * 0.08f
            val t0 = points.first().timestamp
            val dt = (points.last().timestamp - t0).coerceAtLeast(1L).toFloat()
            val w = size.width
            val h = size.height
            fun x(ts: Long) = w * (ts - t0) / dt
            fun y(v: Float) = h * (1f - (v - lo) / (hi - lo))

            cook.target?.let { t ->
                drawLine(Night.Handle, Offset(0f, y(t)), Offset(w, y(t)), strokeWidth = 1.5f)
            }
            cook.safeLine?.let { s ->
                drawLine(Night.Safe, Offset(0f, y(s)), Offset(w, y(s)), strokeWidth = 2.5f,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f)))
            }
            val line = Path()
            points.forEachIndexed { i, p ->
                val px = x(p.timestamp)
                val py = y(p.temp)
                if (i == 0 || p.timestamp - points[i - 1].timestamp > gapMs) line.moveTo(px, py) else line.lineTo(px, py)
            }
            drawPath(line, color = Night.Accent, style = Stroke(width = 5f, cap = StrokeCap.Round))

            drawIntoCanvas { canvas ->
                val paint = android.graphics.Paint().apply { textSize = 30f; isAntiAlias = true }
                cook.target?.let { t ->
                    paint.color = Night.TextDim.toArgb()
                    canvas.nativeCanvas.drawText("%.0f°".format(t), 0f, y(t) - 10f, paint)
                }
                cook.safeLine?.let { s ->
                    paint.color = Night.Safe.toArgb()
                    val label = "safe line %.1f°".format(s)
                    canvas.nativeCanvas.drawText(label, w - paint.measureText(label), y(s) + 34f, paint)
                }
                paint.color = Night.TextFaint.toArgb()
                val start = axisFmt.format(Date(t0))
                val end = axisFmt.format(Date(points.last().timestamp))
                val mid = axisFmt.format(Date(t0 + (dt / 2).toLong()))
                canvas.nativeCanvas.drawText(start, 0f, h + 34f, paint)
                canvas.nativeCanvas.drawText(mid, (w - paint.measureText(mid)) / 2f, h + 34f, paint)
                canvas.nativeCanvas.drawText(end, w - paint.measureText(end), h + 34f, paint)
            }
        }
    }
}

// ── Words ────────────────────────────────────────────────────────────────────

private fun cookTitle(c: CookSummary): String {
    val endDay = dayLabel(c.endMs)
    val startDay = dayLabel(c.startMs)
    return (c.target?.let { "%.1f° · ".format(it) } ?: "") + if (startDay == endDay) startDay else "$startDay – $endDay"
}

private fun cookSentence(c: CookSummary): String {
    val head = GuardRules.formatDuration(c.durationMs) + (c.target?.let { " at %.1f°.".format(it) } ?: ".")
    val tail = when (c.verdict) {
        CookSummary.Verdict.BELOW_LINE ->
            "Below the safe line for ${GuardRules.formatDuration(c.belowMs)}" +
                (c.lowestAfterTarget?.let { " (lowest %.1f°).".format(it) } ?: ".")
        CookSummary.Verdict.STOPPED ->
            (if (c.stops == 1) "Stopped once and started again" else "Stopped ${c.stops} times and started again") +
                " — never below the safe line."
        CookSummary.Verdict.GAPS ->
            "No readings for ${GuardRules.formatDuration(c.unknownMs)} (the app wasn't connected); fine otherwise."
        CookSummary.Verdict.GOOD -> "Never below the safe line."
    }
    return "$head $tail"
}

private fun verdictChip(c: CookSummary) = when (c.verdict) {
    CookSummary.Verdict.BELOW_LINE -> "Below line" to Night.Danger
    CookSummary.Verdict.STOPPED -> (if (c.stops == 1) "Stopped once" else "Stopped ${c.stops}×") to Night.Warn
    CookSummary.Verdict.GAPS -> "Gaps in record" to Night.TextDim
    CookSummary.Verdict.GOOD -> "All good" to Night.Good
}

/** "Today", "Yesterday", "Sat 12 Dec". */
private fun dayLabel(ms: Long): String {
    val cal = Calendar.getInstance()
    fun key(c: Calendar) = c.get(Calendar.YEAR) * 1000 + c.get(Calendar.DAY_OF_YEAR)
    val today = key(cal)
    cal.add(Calendar.DAY_OF_YEAR, -1)
    val yesterday = key(cal)
    cal.timeInMillis = ms
    return when (key(cal)) {
        today -> "Today"
        yesterday -> "Yesterday"
        else -> SimpleDateFormat("EEE d MMM", Locale.getDefault()).format(Date(ms))
    }
}
