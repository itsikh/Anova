package com.template.app.ui.screens.schedule

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.template.app.ui.theme.Night
import com.template.app.ui.theme.NightPrimaryButton
import com.template.app.ui.theme.NightSectionLabel
import com.template.app.ui.theme.NightSystemBars
import com.template.app.ui.theme.NightTopBar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.template.app.anova.Temperatures
import com.template.app.schedule.ScheduleEntry
import com.template.app.ui.theme.AnovaOrange
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

@Composable
fun ScheduleScreen(
    onBack: () -> Unit,
    vm: ScheduleViewModel = hiltViewModel()
) {
    val schedules by vm.schedules.collectAsState()
    val useCelsius by vm.useCelsius.collectAsState()
    val exactAllowed by vm.exactAlarmsAllowed.collectAsState()
    val runningId by vm.runningId.collectAsState()
    var editing by remember { mutableStateOf<ScheduleEntry?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val is24 = android.text.format.DateFormat.is24HourFormat(context)
    NightSystemBars()

    // Re-check the exact-alarm permission when returning from system settings.
    val lifecycleOwner = LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) vm.refreshPermissions() }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    val upcoming = remember(schedules) { schedules.filter { it.isPending }.sortedBy { it.scheduledAtMs } }
    val past = remember(schedules) { schedules.filterNot { it.isPending }.sortedByDescending { it.scheduledAtMs } }
    fun deg(c: Float) = "%.1f°".format(Temperatures.fromCelsius(c, useCelsius))

    Column(Modifier.fillMaxSize().background(Night.Bg)) {
        NightTopBar("Schedule", onBack)
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item(key = "headline") {
                val next = upcoming.firstOrNull()
                Text(
                    when {
                        next == null -> "Nothing scheduled."
                        next.type == ScheduleEntry.TYPE_START ->
                            "Next: start" + (next.targetTemp?.let { " at ${deg(it)}" } ?: "") + " ${whenPhrase(next.scheduledAtMs, is24)}."
                        else -> "Next: stop ${whenPhrase(next.scheduledAtMs, is24)}."
                    },
                    fontSize = 22.sp, lineHeight = 30.sp, color = Night.Text,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
            }
            if (!exactAllowed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                item(key = "exact") {
                    WarningCard(
                        "Exact alarms are off for this app, so schedules may run several minutes late.",
                        action = "Allow"
                    ) {
                        context.startActivity(
                            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))
                        )
                    }
                }
            }
            items(upcoming, key = { it.id }) { entry ->
                val running = entry.id == runningId
                ScheduleCard(
                    entry = entry, deg = ::deg, is24 = is24, running = running,
                    // Editing a command that is already being sent would race with it.
                    onEdit = if (!running) ({ editing = entry; showEditor = true }) else null,
                    onDelete = { vm.delete(entry) }
                )
            }
            item(key = "note") {
                Text(
                    "The phone wakes up to send these, even overnight — the app doesn't need to be open. " +
                        "Keep the cooker in water.",
                    fontSize = 14.sp, lineHeight = 20.sp, color = Night.TextFaint,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp)
                )
            }
            if (past.isNotEmpty()) {
                item(key = "past") { NightSectionLabel("Past", Modifier.padding(top = 8.dp)) }
                items(past, key = { it.id }) { entry ->
                    ScheduleCard(entry = entry, deg = ::deg, is24 = is24, running = false,
                        onEdit = null, onDelete = { vm.delete(entry) })
                }
            }
        }
        Column(Modifier.navigationBarsPadding().padding(horizontal = 24.dp, vertical = 12.dp)) {
            NightPrimaryButton("Add a start or stop", onClick = { editing = null; showEditor = true })
        }
    }

    if (showEditor) {
        ScheduleEditorDialog(
            initial = editing,
            useCelsius = useCelsius,
            onConfirm = { vm.save(it); showEditor = false },
            onDismiss = { showEditor = false }
        )
    }
}

@Composable
private fun WarningCard(text: String, action: String, onAction: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Night.Panel)
            .border(1.dp, Night.Warn.copy(alpha = 0.4f), RoundedCornerShape(20.dp)).padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Default.Warning, null, tint = Night.Warn, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text(text, Modifier.weight(1f), fontSize = 14.sp, lineHeight = 20.sp, color = Night.TextSoft)
        TextButton(onClick = onAction) { Text(action, color = Night.Warn, fontWeight = FontWeight.SemiBold) }
    }
}

/** "today at 07:00", "tomorrow at 7:00 AM", "on Sat 19 Dec at 07:00". */
private fun whenPhrase(atMs: Long, is24: Boolean): String {
    val day = dayWord(atMs)
    val time = SimpleDateFormat(if (is24) "HH:mm" else "h:mm a", Locale.getDefault()).format(Date(atMs))
    return when (day) { "Today" -> "today"; "Tomorrow" -> "tomorrow"; else -> "on $day" } + " at $time"
}

private fun dayWord(ms: Long): String {
    val cal = Calendar.getInstance()
    fun key(c: Calendar) = c.get(Calendar.YEAR) * 1000 + c.get(Calendar.DAY_OF_YEAR)
    val today = key(cal)
    cal.add(Calendar.DAY_OF_YEAR, 1)
    val tomorrow = key(cal)
    cal.add(Calendar.DAY_OF_YEAR, -2)
    val yesterday = key(cal)
    cal.timeInMillis = ms
    return when (key(cal)) {
        today -> "Today"
        tomorrow -> "Tomorrow"
        yesterday -> "Yesterday"
        else -> SimpleDateFormat("EEE d MMM", Locale.getDefault()).format(Date(ms))
    }
}

@Composable
private fun ScheduleCard(
    entry: ScheduleEntry,
    deg: (Float) -> String,
    is24: Boolean,
    running: Boolean,
    onEdit: (() -> Unit)?,
    onDelete: () -> Unit
) {
    val isStart = entry.type == ScheduleEntry.TYPE_START
    val pending = entry.isPending
    val (statusLabel, statusColor) = when {
        running -> "Sending now…" to Night.Accent
        entry.status == ScheduleEntry.STATUS_PENDING -> null to Night.TextDim
        entry.status == ScheduleEntry.STATUS_DONE -> "Done" to Night.Good
        entry.status == ScheduleEntry.STATUS_FAILED -> "Failed" to Night.Danger
        entry.status == ScheduleEntry.STATUS_MISSED -> "Missed" to Night.Danger
        else -> entry.status to Night.TextDim
    }
    val timeFmt = SimpleDateFormat(if (is24) "HH:mm" else "h:mm a", Locale.getDefault())
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Night.Panel)
            .then(if (onEdit != null) Modifier.clickable(onClickLabel = "Edit", onClick = onEdit) else Modifier)
            .padding(start = 18.dp, top = 14.dp, bottom = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.width(76.dp)) {
            Text(timeFmt.format(Date(entry.scheduledAtMs)), fontSize = 22.sp, fontWeight = FontWeight.Light,
                color = if (pending) Night.Text else Night.TextDim, maxLines = 1)
            Text(dayWord(entry.scheduledAtMs), fontSize = 13.sp, color = Night.TextFaint, maxLines = 1)
        }
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Text(
                if (isStart) "Start" + (entry.targetTemp?.let { " · ${deg(it)}" } ?: " · current setting") else "Stop",
                fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                color = if (pending) (if (isStart) Night.Text else Night.Danger) else Night.TextDim
            )
            Text(
                if (isStart) entry.timerSeconds?.let { s -> "Timer ${s / 3600} h %02d m".format((s % 3600) / 60) } ?: "No timer"
                else "Ends whatever is cooking",
                fontSize = 14.sp, color = Night.TextDim, modifier = Modifier.padding(top = 2.dp)
            )
            statusLabel?.let {
                Text(it + (entry.resultMessage?.let { m -> " — $m" } ?: ""), fontSize = 13.sp, color = statusColor,
                    modifier = Modifier.padding(top = 4.dp))
            }
        }
        IconButton(onClick = onDelete, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Default.Delete, "Delete", tint = Night.TextFaint)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScheduleEditorDialog(
    initial: ScheduleEntry?,
    useCelsius: Boolean,
    onConfirm: (ScheduleEntry) -> Unit,
    onDismiss: () -> Unit
) {
    val sym = if (useCelsius) "°C" else "°F"
    // Default: next whole hour.
    val defaultAt = remember {
        Calendar.getInstance().apply {
            add(Calendar.HOUR_OF_DAY, 1); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }
    var type by remember { mutableStateOf(initial?.type ?: ScheduleEntry.TYPE_START) }
    var atMs by remember { mutableLongStateOf(initial?.scheduledAtMs ?: defaultAt) }
    var tempStr by remember {
        mutableStateOf(initial?.targetTemp?.let { "%.1f".format(Temperatures.fromCelsius(it, useCelsius)) } ?: "")
    }
    var hrsStr by remember { mutableStateOf(initial?.timerSeconds?.let { (it / 3600).toString() } ?: "") }
    var minStr by remember { mutableStateOf(initial?.timerSeconds?.let { ((it % 3600) / 60).toString() } ?: "") }
    var error by remember { mutableStateOf<String?>(null) }
    var showDate by remember { mutableStateOf(false) }
    var showTime by remember { mutableStateOf(false) }

    val dateFmt = remember { SimpleDateFormat("EEE, d MMM yyyy", Locale.getDefault()) }
    val is24 = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    val timeFmt = remember(is24) { SimpleDateFormat(if (is24) "HH:mm" else "h:mm a", Locale.getDefault()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "New schedule" else "Edit schedule") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    listOf(ScheduleEntry.TYPE_START to "Start", ScheduleEntry.TYPE_STOP to "Stop").forEachIndexed { index, (t, label) ->
                        SegmentedButton(
                            selected = type == t, onClick = { type = t; error = null },
                            shape = SegmentedButtonDefaults.itemShape(index, 2)
                        ) { Text(label) }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { showDate = true }, modifier = Modifier.weight(1.4f)) {
                        Text(dateFmt.format(Date(atMs)))
                    }
                    OutlinedButton(onClick = { showTime = true }, modifier = Modifier.weight(1f)) {
                        Text(timeFmt.format(Date(atMs)))
                    }
                }
                if (type == ScheduleEntry.TYPE_START) {
                    OutlinedTextField(value = tempStr, onValueChange = { tempStr = it; error = null },
                        label = { Text("Target temperature ($sym)") },
                        placeholder = { Text("Blank = current setpoint") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth())
                    Text("Timer (optional)", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = hrsStr, onValueChange = { hrsStr = it; error = null },
                            label = { Text("Hours") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f))
                        OutlinedTextField(value = minStr, onValueChange = { minStr = it; error = null },
                            label = { Text("Minutes") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f))
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (atMs <= System.currentTimeMillis() + 30_000L) { error = "Pick a time in the future"; return@TextButton }
                var targetC: Float? = null
                var timerSecs: Int? = null
                if (type == ScheduleEntry.TYPE_START) {
                    if (tempStr.isNotBlank()) {
                        when (val r = Temperatures.parseTarget(tempStr, useCelsius)) {
                            is Temperatures.Parsed.Ok -> targetC = r.celsius
                            is Temperatures.Parsed.Error -> { error = "Temperature: ${r.message}"; return@TextButton }
                        }
                    }
                    val h = hrsStr.trim().ifEmpty { "0" }.toIntOrNull()
                    val m = minStr.trim().ifEmpty { "0" }.toIntOrNull()
                    if (h == null || m == null || h < 0 || h > 99 || m !in 0..59) {
                        error = "Timer: 0–99 hours and 0–59 minutes"; return@TextButton
                    }
                    timerSecs = (h * 3600 + m * 60).takeIf { it > 0 }
                }
                onConfirm(
                    (initial ?: ScheduleEntry(type = type, scheduledAtMs = atMs)).copy(
                        type = type, scheduledAtMs = atMs, targetTemp = targetC, timerSeconds = timerSecs
                    )
                )
            }) { Text(if (initial == null) "Schedule" else "Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )

    if (showDate) {
        // DatePicker works in UTC midnight millis; keep the chosen time of day.
        val cal = Calendar.getInstance().apply { timeInMillis = atMs }
        val utcMidnight = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear(); set(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH))
        }.timeInMillis
        val todayUtc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            val now = Calendar.getInstance()
            clear(); set(now.get(Calendar.YEAR), now.get(Calendar.MONTH), now.get(Calendar.DAY_OF_MONTH))
        }.timeInMillis
        val state = rememberDatePickerState(
            initialSelectedDateMillis = utcMidnight,
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis >= todayUtc
            }
        )
        DatePickerDialog(
            onDismissRequest = { showDate = false },
            confirmButton = {
                TextButton(onClick = {
                    state.selectedDateMillis?.let { sel ->
                        val picked = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = sel }
                        atMs = Calendar.getInstance().apply {
                            timeInMillis = atMs
                            set(picked.get(Calendar.YEAR), picked.get(Calendar.MONTH), picked.get(Calendar.DAY_OF_MONTH))
                        }.timeInMillis
                        error = null
                    }
                    showDate = false
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { showDate = false }) { Text("Cancel") } }
        ) { DatePicker(state = state) }
    }

    if (showTime) {
        val cal = Calendar.getInstance().apply { timeInMillis = atMs }
        val state = rememberTimePickerState(
            initialHour = cal.get(Calendar.HOUR_OF_DAY),
            initialMinute = cal.get(Calendar.MINUTE),
            is24Hour = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
        )
        AlertDialog(
            onDismissRequest = { showTime = false },
            title = { Text("Time") },
            text = { TimePicker(state = state) },
            confirmButton = {
                TextButton(onClick = {
                    atMs = Calendar.getInstance().apply {
                        timeInMillis = atMs
                        set(Calendar.HOUR_OF_DAY, state.hour); set(Calendar.MINUTE, state.minute)
                        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                    }.timeInMillis
                    error = null
                    showTime = false
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { showTime = false }) { Text("Cancel") } }
        )
    }
}
