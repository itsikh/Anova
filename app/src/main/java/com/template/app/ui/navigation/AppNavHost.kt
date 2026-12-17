package com.template.app.ui.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.template.app.bugreport.ScreenshotHolder
import com.template.app.ui.components.DebugOverlayViewModel
import com.template.app.ui.components.FloatingBugButton
import com.template.app.ui.screens.bugreport.BugReportScreen
import com.template.app.ui.screens.bugreport.ReportMode
import com.template.app.ui.screens.history.HistoryScreen
import com.template.app.ui.screens.monitor.MonitorScreen
import com.template.app.ui.screens.schedule.ScheduleScreen
import com.template.app.ui.screens.settings.SettingsScreen

/** Navigate without stacking a second copy of a screen on a double tap. */
private fun NavHostController.go(route: String) = navigate(route) { launchSingleTop = true }

/**
 * Go back one screen. A double tap on Back used to pop twice and remove the start screen too,
 * leaving a blank window: never pop the last entry.
 */
private fun NavHostController.back() {
    if (previousBackStackEntry != null) popBackStack()
}

@Composable
fun AppNavHost() {
    val navController = rememberNavController()
    val overlayVm: DebugOverlayViewModel = hiltViewModel()
    val showBugButton by overlayVm.showBugButton.collectAsState()

    Box(modifier = Modifier.fillMaxSize()) {
        NavHost(navController = navController, startDestination = "monitor") {
            composable("monitor") {
                MonitorScreen(
                    onOpenSettings  = { navController.go("settings") },
                    onOpenHistory   = { navController.go("history") },
                    onOpenSchedule  = { navController.go("schedule") }
                )
            }
            composable("history") {
                HistoryScreen(onBack = { navController.back() })
            }
            composable("schedule") {
                ScheduleScreen(onBack = { navController.back() })
            }
            composable("settings") {
                SettingsScreen(
                    onBack = { navController.back() },
                    onOpenBugReport = { mode -> navController.go("bug_report/${mode.name}") }
                )
            }
            composable("bug_report/{mode}") { backStackEntry ->
                val mode = backStackEntry.arguments?.getString("mode")
                    ?.let { runCatching { ReportMode.valueOf(it) }.getOrNull() }
                    ?: ReportMode.BUG_REPORT
                BugReportScreen(mode = mode, onBack = { navController.back() })
            }
        }
        FloatingBugButton(
            visible = showBugButton,
            onScreenshotCaptured = { bitmap ->
                ScreenshotHolder.store(bitmap)
                navController.go("bug_report/BUG_REPORT")
            }
        )
    }
}
