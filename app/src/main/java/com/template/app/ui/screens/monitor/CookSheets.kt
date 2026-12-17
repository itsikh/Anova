package com.template.app.ui.screens.monitor

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.template.app.anova.TempUnit
import com.template.app.anova.Temperatures
import com.template.app.ui.theme.Night
import com.template.app.ui.theme.NightChip
import com.template.app.ui.theme.NightPrimaryButton
import com.template.app.ui.theme.NightSecondaryButton
import kotlin.math.abs

/** Quick picks, in the display unit. */
private val QUICK_C = listOf(54.5f, 57f, 63f, 72f)
private val QUICK_F = listOf(130f, 135f, 145f, 162f)

private fun step(celsius: Boolean) = if (celsius) 0.5f else 1f
private fun clampDisplay(v: Float, celsius: Boolean): Float =
    v.coerceIn(Temperatures.fromCelsius(Temperatures.MIN_TARGET_C, celsius), Temperatures.fromCelsius(Temperatures.MAX_TARGET_C, celsius))
private fun deg(v: Float) = "%.1f°".format(v)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NightSheet(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Night.Panel,
        contentColor = Night.Text,
        scrimColor = Night.Bg.copy(alpha = 0.7f)
    ) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) { content() }
    }
}

@Composable
private fun SheetHeader(title: String, trailing: String?) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.Bottom) {
        Text(title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        if (trailing != null) Text(trailing, fontSize = 14.sp, color = Night.TextDim)
    }
}

/** − value + ; tapping the value calls [onValueClick] (type an exact value). */
@Composable
private fun Stepper(
    value: String,
    caption: String?,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
    minusLabel: String,
    plusLabel: String,
    onValueClick: (() -> Unit)? = null
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        RoundStep(Icons.Default.Remove, minusLabel, onMinus)
        Column(
            Modifier.weight(1f).then(if (onValueClick != null) Modifier.clickable(onClickLabel = "Type a value", onClick = onValueClick) else Modifier),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(value, fontSize = 64.sp, fontWeight = FontWeight.ExtraLight, color = Night.AccentSoft, letterSpacing = (-2).sp, maxLines = 1)
            if (caption != null) Text(caption, fontSize = 13.sp, color = Night.TextDim, textAlign = TextAlign.Center)
        }
        RoundStep(Icons.Default.Add, plusLabel, onPlus)
    }
}

@Composable
private fun RoundStep(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    FilledIconButton(
        onClick = onClick,
        modifier = Modifier.size(64.dp),
        shape = CircleShape,
        colors = IconButtonDefaults.filledIconButtonColors(containerColor = Night.Tile, contentColor = Night.Text)
    ) { Icon(icon, contentDescription = label, modifier = Modifier.size(26.dp)) }
}

// ── Temperature ───────────────────────────────────────────────────────────────

/**
 * Change the target while cooking. [currentTarget] is in the display unit; [onSetC] gets °C.
 * [onTypeExact] opens the keyboard dialog.
 */
@Composable
fun TemperatureSheet(
    currentTarget: Float?,
    useCelsius: Boolean,
    onSetC: (Float) -> Unit,
    onTypeExact: () -> Unit,
    onDismiss: () -> Unit
) {
    val start = currentTarget ?: if (useCelsius) 60f else 140f
    var value by remember { mutableFloatStateOf(start) }
    val st = step(useCelsius)
    NightSheet(onDismiss) {
        SheetHeader("Temperature", currentTarget?.let { "now ${deg(it)}" })
        val diff = value - start
        Stepper(
            value = deg(value),
            caption = when {
                currentTarget == null -> "Tap the number to type one"
                abs(diff) < 0.05f -> "Same as now · tap to type"
                else -> "%+.1f° from now".format(diff)
            },
            onMinus = { value = clampDisplay(value - st, useCelsius) },
            onPlus = { value = clampDisplay(value + st, useCelsius) },
            minusLabel = "Lower", plusLabel = "Raise",
            onValueClick = onTypeExact
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            (if (useCelsius) QUICK_C else QUICK_F).forEach { q ->
                NightChip(deg(q), selected = abs(q - value) < 0.05f) { value = q }
            }
        }
        Text(
            "The cook keeps running and keeps its finish time. Cook guard doesn't count the change as a stop.",
            fontSize = 13.sp, color = Night.TextDim, lineHeight = 19.sp, modifier = Modifier.padding(horizontal = 4.dp)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            NightSecondaryButton("Cancel", onDismiss, Modifier.weight(1f))
            NightPrimaryButton(
                text = "Set ${deg(value)}",
                onClick = { onSetC(Temperatures.toCelsius(value, if (useCelsius) TempUnit.CELSIUS else TempUnit.FAHRENHEIT)); onDismiss() },
                enabled = currentTarget == null || abs(diff) >= 0.05f,
                modifier = Modifier.weight(2f)
            )
        }
    }
}

// ── Timer ─────────────────────────────────────────────────────────────────────

/** "14 h 48 m", "45 m". */
fun formatHm(minutes: Int): String {
    val h = minutes / 60; val m = minutes % 60
    return if (h > 0) "%d h %02d m".format(h, m) else "$m m"
}

private const val MAX_TIMER_MIN = 99 * 60 + 59

/**
 * Change the time left while cooking. Quick chips add or remove time; [formatFinish] turns a
 * finish time into "Fri 13:58". [onTypeExact] opens the hours/minutes dialog.
 */
@Composable
fun TimerSheet(
    currentMinutes: Int?,
    formatFinish: (Long) -> String,
    onSet: (hours: Int, minutes: Int) -> Unit,
    onTypeExact: () -> Unit,
    onDismiss: () -> Unit
) {
    val base = currentMinutes?.takeIf { it > 0 } ?: 0
    var delta by remember { mutableIntStateOf(0) }
    val newMin = (base + delta).coerceIn(0, MAX_TIMER_MIN)
    val now = remember { System.currentTimeMillis() }
    NightSheet(onDismiss) {
        SheetHeader(if (base > 0) "Time left" else "Add a timer", if (base > 0) "now ${formatHm(base)}" else null)
        Column(Modifier.fillMaxWidth().clickable(onClickLabel = "Type an exact time", onClick = onTypeExact),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text(if (newMin > 0) formatHm(newMin) else "No timer", fontSize = 60.sp, fontWeight = FontWeight.ExtraLight,
                color = Night.AccentSoft, letterSpacing = (-2).sp, maxLines = 1)
            if (newMin > 0) {
                Text(
                    buildString {
                        append("Done ${formatFinish(now + newMin * 60_000L)}")
                        if (base > 0 && delta != 0) append("  (was ${formatFinish(now + base * 60_000L)})")
                    },
                    fontSize = 15.sp, color = Night.TextSoft, modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NightChip("−1 h") { delta -= 60 }
            NightChip("+30 m") { delta += 30 }
            NightChip("+1 h") { delta += 60 }
            NightChip("+2 h") { delta += 120 }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = onTypeExact) { Text("Set exact time…", color = Night.TextSoft, fontSize = 15.sp) }
            if (delta != 0) TextButton(onClick = { delta = 0 }) { Text("Reset", color = Night.TextSoft, fontSize = 15.sp) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            NightSecondaryButton("Cancel", onDismiss, Modifier.weight(1f))
            NightPrimaryButton(
                text = when {
                    delta > 0 && base > 0 -> "Add ${formatHm(delta)}"
                    delta < 0 -> "Set to ${formatHm(newMin)}"
                    else -> "Set ${formatHm(newMin)}"
                },
                onClick = { onSet(newMin / 60, newMin % 60); onDismiss() },
                enabled = delta != 0 && newMin > 0,
                modifier = Modifier.weight(2f)
            )
        }
    }
}

// ── Start a custom cook ───────────────────────────────────────────────────────

/** Pick a temperature and (optional) time, then start. [onStart] gets °C and seconds (null = no timer). */
@Composable
fun StartCookSheet(
    lastTarget: Float?,
    useCelsius: Boolean,
    onStart: (targetC: Float, timerSeconds: Int?) -> Unit,
    onDismiss: () -> Unit
) {
    var value by remember { mutableFloatStateOf(lastTarget ?: if (useCelsius) 60f else 140f) }
    var minutes by remember { mutableIntStateOf(0) }
    val st = step(useCelsius)
    NightSheet(onDismiss) {
        SheetHeader("Start a cook", null)
        Stepper(
            value = deg(value), caption = null,
            onMinus = { value = clampDisplay(value - st, useCelsius) },
            onPlus = { value = clampDisplay(value + st, useCelsius) },
            minusLabel = "Lower", plusLabel = "Raise"
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            (if (useCelsius) QUICK_C else QUICK_F).forEach { q ->
                NightChip(deg(q), selected = abs(q - value) < 0.05f) { value = q }
            }
        }
        Text(if (minutes > 0) "Timer: ${formatHm(minutes)}" else "No timer — runs until you stop it",
            fontSize = 15.sp, color = Night.TextSoft, modifier = Modifier.padding(horizontal = 4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NightChip("None", selected = minutes == 0) { minutes = 0 }
            NightChip("+30 m") { minutes = (minutes + 30).coerceAtMost(MAX_TIMER_MIN) }
            NightChip("+1 h") { minutes = (minutes + 60).coerceAtMost(MAX_TIMER_MIN) }
            NightChip("+4 h") { minutes = (minutes + 240).coerceAtMost(MAX_TIMER_MIN) }
        }
        NightPrimaryButton(
            text = "Start · ${deg(value)}" + if (minutes > 0) " for ${formatHm(minutes)}" else "",
            onClick = {
                val c = Temperatures.toCelsius(value, if (useCelsius) TempUnit.CELSIUS else TempUnit.FAHRENHEIT)
                onStart(c, if (minutes > 0) minutes * 60 else null)
                onDismiss()
            }
        )
    }
}
