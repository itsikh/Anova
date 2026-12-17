package com.template.app.ui.screens.schedule

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.clickable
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

@OptIn(ExperimentalMaterial3Api::class)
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

    // Re-check the exact-alarm permission when returning from system settings.
    val lifecycleOwner = LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) vm.refreshPermissions() }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Schedule") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { editing = null; showEditor = true }, containerColor = AnovaOrange) {
                Icon(Icons.Default.Add, "Add schedule")
            }
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (!exactAllowed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                item {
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
            item {
                Text(
                    "The phone sends the command at the scheduled time — it must be on, but the app " +
                        "doesn't need to be open. It connects to the cooker automatically.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (schedules.isEmpty()) {
                item {
                    Box(Modifier.fillMaxWidth().padding(top = 48.dp), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("No scheduled commands", style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(8.dp))
                            Text("Tap + to schedule a start or stop", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            items(schedules, key = { it.id }) { entry ->
                val running = entry.id == runningId
                ScheduleCard(
                    entry = entry,
                    useCelsius = useCelsius,
                    running = running,
                    // Editing a command that is already being sent would race with it.
                    onEdit = if (entry.isPending && !running) ({ editing = entry; showEditor = true }) else null,
                    onDelete = { vm.delete(entry) }
                )
            }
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
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Warning, null, tint = MaterialTheme.colorScheme.onErrorContainer)
            Spacer(Modifier.width(8.dp))
            Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer)
            TextButton(onClick = onAction) { Text(action) }
        }
    }
}

/** Card date in the phone's 12/24-hour style. */
@Composable
private fun rememberCardDateFmt(): SimpleDateFormat {
    val is24 = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    return remember(is24) { SimpleDateFormat(if (is24) "EEE, MMM d  HH:mm" else "EEE, MMM d  h:mm a", Locale.getDefault()) }
}

@Composable
private fun ScheduleCard(
    entry: ScheduleEntry,
    useCelsius: Boolean,
    running: Boolean,
    onEdit: (() -> Unit)?,
    onDelete: () -> Unit
) {
    val isStart = entry.type == ScheduleEntry.TYPE_START
    val cardDateFmt = rememberCardDateFmt()
    val (statusLabel, statusColor) = when {
        running -> "Running…" to AnovaOrange
        else -> when (entry.status) {
        ScheduleEntry.STATUS_PENDING -> "Upcoming" to AnovaOrange
        ScheduleEntry.STATUS_DONE    -> "Done" to MaterialTheme.colorScheme.primary
        ScheduleEntry.STATUS_FAILED  -> "Failed" to MaterialTheme.colorScheme.error
        ScheduleEntry.STATUS_MISSED  -> "Missed" to MaterialTheme.colorScheme.error
        else                         -> entry.status to MaterialTheme.colorScheme.onSurfaceVariant
        }
    }
    Card(
        modifier = Modifier.fillMaxWidth().then(if (onEdit != null) Modifier.clickable(onClick = onEdit) else Modifier),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (entry.isPending) MaterialTheme.colorScheme.surface
                             else MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                if (isStart) Icons.Default.PlayArrow else Icons.Default.Stop,
                contentDescription = null,
                tint = if (isStart) AnovaOrange else MaterialTheme.colorScheme.error
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (isStart) "Start" else "Stop", style = MaterialTheme.typography.labelLarge)
                    Spacer(Modifier.width(8.dp))
                    Text(statusLabel, style = MaterialTheme.typography.labelSmall, color = statusColor)
                }
                Text(cardDateFmt.format(Date(entry.scheduledAtMs)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (isStart) {
                    val parts = buildList {
                        entry.targetTemp?.let {
                            add("%.1f%s".format(Temperatures.fromCelsius(it, useCelsius), if (useCelsius) "°C" else "°F"))
                        } ?: add("current setpoint")
                        entry.timerSeconds?.let { s -> add("timer ${s / 3600}h %02dm".format((s % 3600) / 60)) }
                    }
                    Text(parts.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                entry.resultMessage?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = statusColor)
                }
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, "Delete", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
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
