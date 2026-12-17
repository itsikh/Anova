package com.template.app.ui.screens.monitor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.template.app.anova.ActiveAlert
import com.template.app.anova.AlertType
import com.template.app.anova.CookGuard
import com.template.app.anova.GuardRules
import com.template.app.anova.Temperatures
import com.template.app.ui.theme.Night
import com.template.app.ui.theme.NightSystemBars
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Which alarm is shown first when several ring at once. */
private val PRIORITY = listOf(
    CookGuard.Alarm.STOPPED, CookGuard.Alarm.LOW_TEMP, CookGuard.Alarm.HEATER_FAULT, CookGuard.Alarm.LOW_WATER,
    CookGuard.Alarm.COOKER_OFFLINE, CookGuard.Alarm.CONNECTION_LOST, CookGuard.Alarm.NO_READINGS
)

/** The alarm to show full-screen now: the most urgent one not yet acknowledged. */
fun CookGuard.Status.topRinging(): CookGuard.Alarm? = PRIORITY.firstOrNull { it in ringing }

/** A clock that ticks every [periodMs], for durations shown on screen. */
@Composable
fun rememberNow(periodMs: Long = 15_000L): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(periodMs) { while (true) { delay(periodMs); now = System.currentTimeMillis() } }
    return now
}

/** Alarm-screen clock in the current locale (looked up each time: the locale can change). */
private val clock get() = SimpleDateFormat("HH:mm", Locale.getDefault())

/**
 * Sits above every screen: while a cook-guard alarm or a temperature alert rings, it takes the
 * whole screen, whatever page was open — the full-screen notification brings the app up here,
 * even over the lock screen. Nothing else can be tapped until the alarm is answered.
 */
@Composable
fun AlarmHost(vm: AlarmViewModel = hiltViewModel()) {
    val guard by vm.guardStatus.collectAsState()
    val alerts by vm.activeAlerts.collectAsState()
    val currentTemp by vm.currentTemp.collectAsState()
    val useCelsius by vm.useCelsius.collectAsState()
    val top = guard.topRinging()
    if (top == null && alerts.isEmpty()) return

    BackHandler {}   // back mustn't slip past an alarm into the screen behind it
    NightSystemBars()
    androidx.compose.foundation.layout.Box(
        Modifier.fillMaxSize().pointerInput(Unit) {
            // Swallow every touch that misses the buttons, so it can't reach the screen below.
            awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
        }
    ) {
        if (top != null) {
            GuardAlarmTakeover(
                alarm = top, status = guard,
                currentTemp = currentTemp, useCelsius = useCelsius,
                onAcknowledge = { vm.acknowledgeGuard(it) },
                onResume = { vm.resumeGuardedCook() },
                onRetry = { vm.retryConnection() }
            )
        } else {
            TemperatureAlertTakeover(
                alerts = alerts,
                onAcknowledge = { vm.acknowledgeAlerts() },
                onSnooze = { vm.snoozeAlerts() }
            )
        }
    }
}

/** The words for one alarm: headline, explanation, and the facts below them. */
private data class AlarmCopy(val title: String, val body: String, val facts: List<Pair<String, String>>)

private fun copyFor(
    alarm: CookGuard.Alarm,
    status: CookGuard.Status,
    currentTemp: Float?,
    useCelsius: Boolean,
    now: Long
): AlarmCopy {
    val s = status.session
    fun t(c: Float) = "%.1f°".format(Temperatures.fromCelsius(c, useCelsius))
    fun ago(at: Long?) = at?.let { GuardRules.formatDuration(now - it) }
    val water = currentTemp?.let { "%.1f°".format(it) }
    val target = s?.let { listOf("Target" to t(it.targetC)) } ?: emptyList()
    return when (alarm) {
        CookGuard.Alarm.STOPPED -> AlarmCopy(
            "Your cook\nhas stopped",
            (ago(s?.stoppedAtMs)?.let { "$it ago" } ?: "Just now") + ", not from this app." + (water?.let { " Water $it and cooling." } ?: ""),
            target + listOfNotNull(s?.timerEndsAtMs?.let { end -> (end - now).takeIf { it > 0 }?.let { "Time left" to formatHm((it / 60_000L).toInt()) } })
        )
        CookGuard.Alarm.LOW_TEMP -> AlarmCopy(
            "Water below\n${t(status.safeLineC)}",
            "For ${ago(s?.exposure?.belowSinceMs) ?: "a few minutes"}. Check the cooker, the lid and the water level.",
            listOfNotNull(water?.let { "Water now" to it }, s?.exposure?.lowestC?.let { "Lowest" to t(it) })
        )
        CookGuard.Alarm.HEATER_FAULT -> AlarmCopy(
            "Cooker fault",
            "Your Anova reports a heater or device failure. It may not keep the water hot — check it now.",
            listOfNotNull(water?.let { "Water now" to it }) + target
        )
        CookGuard.Alarm.LOW_WATER -> AlarmCopy(
            "Water level\nlow",
            "Your Anova reports the water is getting low. Top it up before it stops heating.",
            listOfNotNull(water?.let { "Water now" to it }) + target
        )
        CookGuard.Alarm.COOKER_OFFLINE -> AlarmCopy(
            "Your cooker\nis offline",
            "For ${ago(s?.offlineSinceMs) ?: "a few minutes"}. Check its power and Wi-Fi. You'll be told when it's back.",
            listOfNotNull(water?.let { "Last reading" to it }) + target
        )
        CookGuard.Alarm.CONNECTION_LOST, CookGuard.Alarm.NO_READINGS -> AlarmCopy(
            "No word from\nyour cooker",
            "Nothing for ${ago(s?.lastFreshAtMs?.takeIf { it > 0 }) ?: "a while"}. The app keeps trying — check the cooker's power and Wi-Fi.",
            listOfNotNull(water?.let { w -> "Last reading" to (w + (s?.lastFreshAtMs?.takeIf { it > 0 }?.let { " at ${clock.format(Date(it))}" } ?: "")) })
        )
    }
}

/**
 * The whole screen, in red, while a cook-guard alarm rings: what happened, the facts, and one
 * big action. Readable half-asleep across the room.
 */
@Composable
fun GuardAlarmTakeover(
    alarm: CookGuard.Alarm,
    status: CookGuard.Status,
    currentTemp: Float?,
    useCelsius: Boolean,
    onAcknowledge: (CookGuard.Alarm) -> Unit,
    onResume: () -> Unit,
    onRetry: () -> Unit
) {
    val now = rememberNow()
    val c = copyFor(alarm, status, currentTemp, useCelsius, now)
    val more = status.ringing.size - 1
    AlarmScreen(
        time = clock.format(Date(now)),
        title = c.title,
        body = c.body,
        facts = c.facts,
        more = if (more > 0) "$more more alarm${if (more > 1) "s" else ""} after this one" else null,
        primary = when (alarm) {
            CookGuard.Alarm.STOPPED -> "Resume cook" to onResume
            CookGuard.Alarm.CONNECTION_LOST, CookGuard.Alarm.NO_READINGS -> "Try to reconnect now" to onRetry
            else -> null
        },
        onAcknowledge = { onAcknowledge(alarm) }
    )
}

/** The same screen for a min/max temperature alert (Settings → temperature alerts). */
@Composable
fun TemperatureAlertTakeover(alerts: List<ActiveAlert>, onAcknowledge: () -> Unit, onSnooze: () -> Unit) {
    val now = rememberNow()
    AlarmScreen(
        time = clock.format(Date(now)),
        title = if (alerts.all { it.type == AlertType.MIN }) "Water too cool" else if (alerts.all { it.type == AlertType.MAX }) "Water too hot" else "Temperature alert",
        body = alerts.joinToString("\n") { it.message },
        facts = emptyList(),
        more = null,
        primary = "Snooze 5 min" to onSnooze,
        onAcknowledge = onAcknowledge
    )
}

@Composable
private fun AlarmScreen(
    time: String,
    title: String,
    body: String,
    facts: List<Pair<String, String>>,
    more: String?,
    primary: Pair<String, () -> Unit>?,
    onAcknowledge: () -> Unit
) {
    Column(
        Modifier.fillMaxSize().background(Night.AlarmBg).statusBarsPadding().navigationBarsPadding()
            .padding(start = 28.dp, end = 28.dp, top = 40.dp, bottom = 24.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Default.Warning, contentDescription = null, tint = Night.Danger, modifier = Modifier.size(18.dp))
            Text("ALARM · $time", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.5.sp, color = Night.Danger)
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().semantics { liveRegion = LiveRegionMode.Assertive },
            verticalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterVertically)
        ) {
            Text(title, fontSize = 44.sp, lineHeight = 48.sp, fontWeight = FontWeight.Bold, color = Night.AlarmText,
                letterSpacing = (-1).sp, modifier = Modifier.semantics { heading() })
            Text(body, fontSize = 19.sp, lineHeight = 28.sp, color = Night.AlarmSoft)
            if (facts.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(28.dp), modifier = Modifier.padding(top = 8.dp)) {
                    facts.forEach { (label, value) ->
                        Column {
                            Text(label, fontSize = 13.sp, color = Night.AlarmLabel)
                            Text(value, fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = Night.AlarmText,
                                modifier = Modifier.padding(top = 4.dp))
                        }
                    }
                }
            }
            if (more != null) Text(more, fontSize = 14.sp, color = Night.AlarmLabel)
        }
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (primary != null) {
                Button(
                    onClick = primary.second,
                    modifier = Modifier.fillMaxWidth().height(64.dp),
                    shape = RoundedCornerShape(22.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Night.AlarmText, contentColor = Night.AlarmButtonText)
                ) { Text(primary.first, fontSize = 18.sp, fontWeight = FontWeight.Bold) }
            }
            OutlinedButton(
                onClick = onAcknowledge,
                modifier = Modifier.fillMaxWidth().height(64.dp),
                shape = RoundedCornerShape(22.dp),
                border = BorderStroke(1.5.dp, Night.AlarmLine),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Night.AlarmText)
            ) { Text("I'm on it — stop the alarm", fontSize = 18.sp, fontWeight = FontWeight.SemiBold) }
        }
    }
}
