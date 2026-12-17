package com.template.app.ui.screens.monitor

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.template.app.ui.theme.Night
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How long the button must be held to stop the cook. */
private const val HOLD_MS = 1_200

/**
 * Stop, but only on purpose: the cook stops after the button is held for [HOLD_MS] (a fill
 * shows the progress), so a pocket or sleepy tap can't end a 24-hour cook. A plain tap says
 * "Keep holding". Screen readers get an ordinary double-tap action ("Stop cook").
 */
@Composable
fun HoldToStopButton(
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    busy: Boolean = false
) {
    val progress = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    var hint by remember { mutableStateOf(false) }
    LaunchedEffect(hint) { if (hint) { delay(2_000); hint = false } }
    val shape = RoundedCornerShape(20.dp)
    val active = enabled && !busy

    Box(
        modifier = modifier
            .height(76.dp)
            .clip(shape)
            .border(1.5.dp, if (active) Night.DangerLine else Night.Divider, shape)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = "Stop cook"
                onClick(label = "Stop cook") { if (active) onStop(); active }
            }
            .pointerInput(active) {
                if (!active) return@pointerInput
                detectTapGestures(onPress = {
                    var done = false
                    val run = scope.launch {
                        progress.animateTo(1f, tween(HOLD_MS, easing = LinearEasing))
                        done = true
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onStop()
                        progress.snapTo(0f)
                    }
                    tryAwaitRelease()
                    if (!done) {
                        run.cancel()
                        hint = true
                        scope.launch { progress.animateTo(0f, tween(180)) }
                    }
                })
            },
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier.align(Alignment.CenterStart).fillMaxHeight().fillMaxWidth(progress.value)
                .background(Night.Danger.copy(alpha = 0.22f))
        )
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = Night.Danger)
            } else {
                Icon(Icons.Default.Stop, contentDescription = null, tint = if (active) Night.Danger else Night.TextFaint,
                    modifier = Modifier.size(22.dp))
            }
            Text(
                when {
                    busy -> "Stopping…"
                    hint -> "Keep holding"
                    else -> "Hold to stop"
                },
                fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                color = if (active) Night.Danger else Night.TextFaint
            )
        }
    }
}
