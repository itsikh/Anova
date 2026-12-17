package com.template.app.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * "Bedside" night style: true black, one warm accent, a few large type sizes. Readable from
 * across the room at night without lighting it up. Every screen of the app uses these.
 */
object Night {
    val Bg          = Color(0xFF000000)
    val Panel       = Color(0xFF141414)   // bottom panel, cards
    val Tile        = Color(0xFF1E1E1E)   // buttons/tiles on a panel
    val Divider     = Color(0xFF1F1F1F)
    val Handle      = Color(0xFF3A3A3A)
    /** Outline of tiles, chips and buttons on a panel — keeps each one distinct. */
    val Edge        = Color(0xFF424242)
    /** Outline of the bottom panel against the black page. */
    val PanelEdge   = Color(0xFF333333)

    val Text        = Color(0xFFE6E6E6)
    val TextSoft    = Color(0xFFC9C9C9)
    val TextDim     = Color(0xFFA3A3A3)   // secondary (≥ 7:1 on black)
    val TextFaint   = Color(0xFF8A8A8A)   // labels (≥ 5:1 on black)

    val Accent      = Color(0xFFFF8B01)   // Anova orange
    val AccentSoft  = Color(0xFFFFC27A)
    val AccentBg    = Color(0xFF24180A)
    val OnAccent    = Color(0xFF1A0F00)

    val Safe        = Color(0xFF8FB8E6)   // protection / food-safety line
    val Warn        = Color(0xFFF2C86B)   // reconnecting, needs a look
    val Danger      = Color(0xFFFF8A78)
    val DangerLine  = Color(0xFF7A3B32)
    val Good        = Color(0xFF7FD9AE)
    val GoodBg      = Color(0xFF10201A)

    // Full-screen alarm
    val AlarmBg     = Color(0xFF240B09)
    val AlarmText   = Color(0xFFFFE5E0)
    val AlarmSoft   = Color(0xFFF2BDB4)
    val AlarmLabel  = Color(0xFFD99A90)
    val AlarmLine   = Color(0xFF6A2C25)
    val AlarmButtonText = Color(0xFF3A0E0A)

    val panelShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
}

/** The bottom panel with a grab handle (not a modal sheet: it is always there). */
@Composable
fun NightPanel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(Night.panelShape)
            .background(Night.Panel)
            .border(1.dp, Night.PanelEdge, Night.panelShape)
            .navigationBarsPadding()
            .padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Box(
            Modifier
                .align(Alignment.CenterHorizontally)
                .width(40.dp).height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(Night.Handle)
        )
        content()
    }
}

/** Big primary action (orange). */
@Composable
fun NightPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    busy: Boolean = false,
    height: Dp = 58.dp
) {
    Button(
        onClick = onClick,
        enabled = enabled && !busy,
        modifier = modifier.fillMaxWidth().height(height),
        shape = RoundedCornerShape(20.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Night.Accent, contentColor = Night.OnAccent,
            disabledContainerColor = Night.Tile, disabledContentColor = Night.TextFaint
        )
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Night.TextDim)
        else Text(text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
    }
}

/** Quiet secondary action (dark tile). */
@Composable
fun NightSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    height: Dp = 58.dp
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(height),
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, Night.Edge),
        colors = ButtonDefaults.buttonColors(
            containerColor = Night.Tile, contentColor = Night.Text,
            disabledContainerColor = Night.Tile, disabledContentColor = Night.TextFaint
        )
    ) { Text(text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
}

/** A square-ish tile: icon over a short label (Temp, Timer…). */
@Composable
fun RowScope.NightTile(
    label: String,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
    enabled: Boolean = true,
    contentColor: Color = Night.Text,
    border: BorderStroke? = null
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.weight(1f).height(76.dp),
        shape = RoundedCornerShape(20.dp),
        border = border ?: BorderStroke(1.dp, if (enabled) Night.Edge else Night.Divider),
        contentPadding = PaddingValues(4.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (border == null) Night.Tile else Color.Transparent,
            contentColor = contentColor,
            disabledContentColor = Night.TextFaint
        )
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            icon()
            Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
    }
}

/** A small pill button (quick picks such as 63.0° or +1 h). */
@Composable
fun RowScope.NightChip(text: String, selected: Boolean = false, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.weight(1f).height(46.dp),
        shape = RoundedCornerShape(14.dp),
        contentPadding = PaddingValues(horizontal = 2.dp),
        border = if (selected) BorderStroke(1.5.dp, Night.Accent) else BorderStroke(1.dp, Night.Edge),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (selected) Night.AccentBg else Night.Tile,
            contentColor = if (selected) Night.AccentSoft else Night.TextSoft
        )
    ) { Text(text, fontSize = 15.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1) }
}

/** Top bar of a sub-screen: back arrow and a title. */
@Composable
fun NightTopBar(title: String, onBack: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .height(64.dp)
            .padding(start = 4.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Night.TextSoft)
        }
        Text(title, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Night.Text, modifier = Modifier.weight(1f))
        actions()
    }
}

/** Status dot + label ("Cooking", "Reconnecting…"). A hollow dot means "in progress". */
@Composable
fun NightStatus(label: String, color: Color, hollow: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(
            Modifier.size(8.dp).clip(CircleShape)
                .then(if (hollow) Modifier.border(2.dp, color, CircleShape) else Modifier.background(color))
        )
        Text(label, fontSize = 14.sp, color = if (color == Night.TextFaint) Night.TextDim else color)
    }
}

/** Section label above a group of rows ("COOK GUARD"). */
@Composable
fun NightSectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(),
        fontSize = 13.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp,
        color = Night.TextFaint,
        modifier = modifier.padding(start = 8.dp, bottom = 8.dp)
    )
}

/** Vertical space helper. */
@Composable
fun VSpace(h: Dp) = Spacer(Modifier.height(h))

/** Light status-bar icons while a black screen is shown, whatever the app theme. */
@Composable
fun NightSystemBars() {
    val view = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.DisposableEffect(view) {
        val window = (view.context as? android.app.Activity)?.window
        val controller = window?.let { androidx.core.view.WindowCompat.getInsetsController(it, view) }
        val before = controller?.isAppearanceLightStatusBars
        controller?.isAppearanceLightStatusBars = false
        onDispose { if (before != null) controller.isAppearanceLightStatusBars = before }
    }
}
