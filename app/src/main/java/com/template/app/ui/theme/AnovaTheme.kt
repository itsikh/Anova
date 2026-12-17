package com.template.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// ── Anova brand palette ──────────────────────────────────────────────────────
val AnovaOrange      = Color(0xFFFF8B01)   // Anova signature orange
val AnovaOrangeDim   = Color(0xFFED7200)   // accessible / pressed
val AnovaOrangeLight = Color(0xFFFFE0B2)   // container / tonal surface
val AnovaBlue        = Color(0xFF256BC1)
val AnovaNavy        = Color(0xFF07131C)   // dark background
val AnovaNavySurface = Color(0xFF0D1F2E)
val AnovaGray        = Color(0xFFECEEF0)
val AnovaText        = Color(0xFF2B2B2B)

// ── Color schemes ─────────────────────────────────────────────────────────────
private val LightScheme = lightColorScheme(
    primary               = AnovaOrange,
    onPrimary             = Color.White,
    primaryContainer      = AnovaOrangeLight,
    onPrimaryContainer    = Color(0xFF3E1000),
    secondary             = AnovaBlue,
    onSecondary           = Color.White,
    secondaryContainer    = Color(0xFFD6E4FF),
    onSecondaryContainer  = Color(0xFF001944),
    tertiary              = Color(0xFF4CAF50),  // running green
    tertiaryContainer     = Color(0xFFD4EDDA),
    background            = Color.White,
    onBackground          = AnovaText,
    surface               = Color(0xFFF7F8FA),
    onSurface             = AnovaText,
    surfaceVariant        = AnovaGray,
    onSurfaceVariant      = Color(0xFF5A5A5A),
    error                 = Color(0xFFD32F2F),
    onError               = Color.White,
    outline               = Color(0xFFDDDDDD),
)

/**
 * The "Bedside" scheme: true black, soft text, Anova orange for the one action that matters.
 * Material parts (dialogs, switches, chips, fields, sheets) take their colors from [Night].
 */
private val DarkScheme = darkColorScheme(
    primary                 = Night.Accent,
    onPrimary               = Night.OnAccent,
    primaryContainer        = Night.AccentBg,
    onPrimaryContainer      = Night.AccentSoft,
    secondary               = Night.Safe,
    onSecondary             = Color(0xFF0B1A2B),
    secondaryContainer      = Color(0xFF14243A),
    onSecondaryContainer    = Night.Safe,
    tertiary                = Night.Good,
    onTertiary              = Color(0xFF06140E),
    tertiaryContainer       = Night.GoodBg,
    onTertiaryContainer     = Night.Good,
    background              = Night.Bg,
    onBackground            = Night.Text,
    surface                 = Night.Bg,
    onSurface               = Night.Text,
    surfaceVariant          = Night.Tile,
    onSurfaceVariant        = Night.TextDim,
    surfaceContainerLowest  = Night.Bg,
    surfaceContainerLow     = Night.Panel,
    surfaceContainer        = Night.Panel,
    surfaceContainerHigh    = Color(0xFF1A1A1A),   // dialogs
    surfaceContainerHighest = Night.Panel,         // cards
    error                   = Night.Danger,
    onError                 = Night.AlarmButtonText,
    errorContainer          = Color(0xFF2A1210),
    onErrorContainer        = Night.AlarmText,
    outline                 = Color(0xFF5A5A5A),
    outlineVariant          = Night.Divider,
    scrim                   = Color(0xCC000000),
)

@Composable
fun AnovaTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkScheme else LightScheme,
        content = content
    )
}
