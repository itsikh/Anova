package com.template.app.ui.screens.monitor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.template.app.anova.ThresholdSettings

@Composable
fun ThresholdDialog(
    current: ThresholdSettings,
    unitSymbol: String,
    /** The auto min value for the current target, in the display unit (null = no target yet). */
    autoMin: Float?,
    autoPct: Float,
    onConfirm: (ThresholdSettings) -> Unit,
    onDismiss: () -> Unit
) {
    var minEnabled by remember { mutableStateOf(current.minTempEnabled) }
    var minTemp    by remember { mutableStateOf("%.1f".format(current.minTemp)) }
    var isAuto     by remember { mutableStateOf(current.isAutoMin) }
    var maxEnabled by remember { mutableStateOf(current.maxTempEnabled) }
    var maxTemp    by remember { mutableStateOf("%.1f".format(current.maxTemp)) }
    var error      by remember { mutableStateOf<String?>(null) }
    // Water temperatures that make sense as alarm limits, in the display unit.
    val fahrenheit = unitSymbol.contains("F")
    val range = if (fahrenheit) 32f..212f else 0f..100f

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Temperature Alerts") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Get notified when the temperature crosses these thresholds.")

                Spacer(Modifier.height(4.dp))

                // Min threshold
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Minimum alert")
                    Switch(checked = minEnabled, onCheckedChange = { minEnabled = it })
                }
                if (minEnabled) {
                    val pctLabel = "%.0f%%".format(autoPct * 100)
                    OutlinedTextField(
                        value = minTemp,
                        onValueChange = { minTemp = it; isAuto = false; error = null },
                        label = {
                            Text(if (isAuto) "Min temp ($unitSymbol) — auto ($pctLabel below target)"
                                 else "Min temp ($unitSymbol)")
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (!isAuto) {
                        TextButton(
                            onClick = {
                                isAuto = true
                                if (autoMin != null) minTemp = "%.1f".format(autoMin)
                            },
                            modifier = Modifier.padding(top = 0.dp)
                        ) {
                            Text("↩ Reset to Auto ($pctLabel below target)")
                        }
                    }
                }

                Spacer(Modifier.height(4.dp))

                // Max threshold
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Maximum alert")
                    Switch(checked = maxEnabled, onCheckedChange = { maxEnabled = it })
                }
                if (maxEnabled) {
                    OutlinedTextField(
                        value = maxTemp,
                        onValueChange = { maxTemp = it; error = null },
                        label = { Text("Max temp ($unitSymbol)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                error?.let {
                    Text(it, color = androidx.compose.material3.MaterialTheme.colorScheme.error,
                        style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val parse = com.template.app.anova.Temperatures::parse
                val minV = if (isAuto) (autoMin ?: parse(minTemp) ?: current.minTemp) else parse(minTemp)
                val maxV = parse(maxTemp)
                val lo = range.start.toInt(); val hi = range.endInclusive.toInt()
                error = when {
                    minEnabled && !isAuto && minV == null -> "Enter a number for the minimum."
                    minEnabled && !isAuto && minV!! !in range -> "Minimum must be between $lo and $hi$unitSymbol."
                    maxEnabled && maxV == null -> "Enter a number for the maximum."
                    maxEnabled && maxV!! !in range -> "Maximum must be between $lo and $hi$unitSymbol."
                    minEnabled && maxEnabled && minV != null && maxV != null && minV >= maxV ->
                        "The minimum must be below the maximum."
                    else -> null
                }
                if (error != null) return@TextButton
                onConfirm(
                    ThresholdSettings(
                        minTempEnabled = minEnabled,
                        minTemp = minV ?: current.minTemp,
                        isAutoMin = isAuto,
                        maxTempEnabled = maxEnabled,
                        maxTemp = maxV ?: current.maxTemp
                    )
                )
                onDismiss()
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
