package com.template.app.ui.screens.monitor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.template.app.anova.AnovaSettings
import com.template.app.anova.ConnectionMode
import com.template.app.anova.cloud.AccessTokenStatus
import com.template.app.anova.cloud.AuthStatus

@Composable
fun ConnectionSettingsDialog(
    mode: ConnectionMode,
    currentIp: String,
    currentEmail: String,
    currentLocalPollMs: Long,
    currentRemotePollMs: Long,
    isScanning: Boolean = false,
    scannedIp: String? = null,
    onScanClick: (() -> Unit)? = null,
    onGoogleSignInClick: (() -> Unit)? = null,
    authStatus: AuthStatus = AuthStatus.SIGNED_OUT,
    signedInEmail: String? = null,
    onSignOut: (() -> Unit)? = null,
    accessTokenStatus: AccessTokenStatus = AccessTokenStatus.NOT_SET,
    /** Returns an error message, or null when saved. */
    onSaveAccessToken: ((String) -> String?)? = null,
    onRemoveAccessToken: (() -> Unit)? = null,
    onSeedRefreshToken: ((token: String, email: String?) -> Unit)? = null,
    /** Switch the connection mode (shown when a local-only mode is set). */
    onUseAutoMode: (() -> Unit)? = null,
    onSave: (ip: String, email: String, password: String, localMs: Long, remoteMs: Long) -> Unit,
    onDismiss: () -> Unit
) {
    val needsCloud = mode == ConnectionMode.CLOUD || mode == ConnectionMode.AUTO

    var ip            by remember { mutableStateOf(currentIp) }
    var email         by remember { mutableStateOf(currentEmail) }
    var password      by remember { mutableStateOf("") }
    var showPassword  by remember { mutableStateOf(false) }
    var remotePollSec by remember { mutableStateOf((currentRemotePollMs / 1000).toString()) }

    // Refresh token paste section
    var showTokenSection  by remember { mutableStateOf(false) }
    var refreshTokenInput by remember { mutableStateOf("") }
    var tokenEmail        by remember { mutableStateOf("") }

    var accessTokenInput by remember { mutableStateOf("") }
    var accessTokenError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(scannedIp) { if (scannedIp != null) ip = scannedIp }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Connection Settings") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {

                if (needsCloud && onSaveAccessToken != null) {
                    SectionHeader("Official Anova API (recommended)")
                    val (statusText, isError) = when (accessTokenStatus) {
                        AccessTokenStatus.NOT_SET  -> "No access token saved." to false
                        AccessTokenStatus.SAVED    -> "Access token saved." to false
                        AccessTokenStatus.WORKING  -> "Connected with your access token." to false
                        AccessTokenStatus.REJECTED -> "Anova rejected this access token — create a new one." to true
                    }
                    Card(colors = CardDefaults.cardColors(containerColor =
                        if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer),
                        modifier = Modifier.fillMaxWidth()) {
                        Text(statusText, style = MaterialTheme.typography.bodySmall,
                            color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(10.dp))
                    }
                    Text(
                        "Create a Personal Access Token in the Anova Oven app: More → Developer → " +
                        "Personal Access Tokens. The token is used first; the account sign-in below " +
                        "is only a fallback.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(
                        value = accessTokenInput,
                        onValueChange = { accessTokenInput = it; accessTokenError = null },
                        label = { Text(if (accessTokenStatus == AccessTokenStatus.NOT_SET) "Access token (anova-…)" else "Replace access token") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        isError = accessTokenError != null,
                        supportingText = accessTokenError?.let { { Text(it) } },
                        modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = {
                                val err = onSaveAccessToken(accessTokenInput)
                                if (err == null) { accessTokenInput = ""; onDismiss() } else accessTokenError = err
                            },
                            enabled = accessTokenInput.isNotBlank(),
                            modifier = Modifier.weight(1f)
                        ) { Text("Save token") }
                        if (accessTokenStatus != AccessTokenStatus.NOT_SET && onRemoveAccessToken != null) {
                            OutlinedButton(onClick = onRemoveAccessToken, modifier = Modifier.weight(1f)) {
                                Text("Remove", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                    HorizontalDivider()
                }

                if (needsCloud) {
                    SectionHeader(if (onSaveAccessToken != null) "Anova account (fallback)" else "Cloud (remote access)")

                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                        modifier = Modifier.fillMaxWidth()) {
                        Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Default.Warning, null,
                                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(top = 2.dp))
                            Text("Unofficial login — may change without notice. Used when no access token is set, or for changes the official API doesn't allow.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer)
                        }
                    }

                    // Account status + Google Sign-In. Signing in again must always be possible:
                    // a stored session can be revoked server-side at any time.
                    if (onGoogleSignInClick != null) {
                        when (authStatus) {
                            AuthStatus.SIGNED_IN -> {
                                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                                    modifier = Modifier.fillMaxWidth()) {
                                    Text("Signed in: ${signedInEmail ?: "Anova account"}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.padding(10.dp))
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    OutlinedButton(onClick = onGoogleSignInClick, modifier = Modifier.weight(1f)) {
                                        Text("Switch account")
                                    }
                                    if (onSignOut != null) {
                                        OutlinedButton(onClick = { onSignOut(); onDismiss() }, modifier = Modifier.weight(1f)) {
                                            Text("Sign out", color = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                }
                            }
                            AuthStatus.EXPIRED -> {
                                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                                    modifier = Modifier.fillMaxWidth()) {
                                    Text("Sign-in expired${signedInEmail?.let { " for $it" } ?: ""}. Sign in again to reconnect.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.padding(10.dp))
                                }
                                OutlinedButton(onClick = onGoogleSignInClick, modifier = Modifier.fillMaxWidth()) {
                                    Text("Sign in again with Google")
                                }
                            }
                            AuthStatus.SIGNED_OUT -> {
                                OutlinedButton(onClick = onGoogleSignInClick, modifier = Modifier.fillMaxWidth()) {
                                    Text("Sign in with Google")
                                }
                            }
                        }
                    }

                    HorizontalDivider()

                    // Email / password
                    OutlinedTextField(value = email, onValueChange = { email = it },
                        label = { Text("Anova account email") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                        modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = password, onValueChange = { password = it },
                        label = { Text("Password") },
                        placeholder = { Text("Leave blank to keep existing") },
                        singleLine = true,
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        trailingIcon = {
                            IconButton(onClick = { showPassword = !showPassword }) {
                                Icon(if (showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = null)
                            }
                        }, modifier = Modifier.fillMaxWidth())

                    OutlinedTextField(value = remotePollSec, onValueChange = { remotePollSec = it },
                        label = { Text("Poll interval (seconds)") },
                        placeholder = { Text("Default: ${AnovaSettings.DEFAULT_REMOTE_POLL_MS / 1000}") },
                        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth())

                    HorizontalDivider()

                    // Paste refresh token section
                    TextButton(onClick = { showTokenSection = !showTokenSection },
                        modifier = Modifier.fillMaxWidth()) {
                        Text(if (showTokenSection) "▲ Hide manual token setup" else "▼ Manual token setup (advanced)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }

                    if (showTokenSection && onSeedRefreshToken != null) {
                        Text(
                            "If Google sign-in doesn't work, authenticate via the Mac HTML page " +
                            "(see docs/anova-token-management.md) and paste the Firebase refresh token here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        OutlinedTextField(value = refreshTokenInput, onValueChange = { refreshTokenInput = it },
                            label = { Text("Firebase Refresh Token") }, singleLine = false, maxLines = 3,
                            modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = tokenEmail, onValueChange = { tokenEmail = it },
                            label = { Text("Account email (optional)") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                            modifier = Modifier.fillMaxWidth())
                        OutlinedButton(
                            onClick = {
                                if (refreshTokenInput.isNotBlank()) {
                                    onSeedRefreshToken(refreshTokenInput.trim(), tokenEmail.trim().ifBlank { null })
                                    refreshTokenInput = ""
                                    tokenEmail = ""
                                    showTokenSection = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = refreshTokenInput.isNotBlank()
                        ) { Text("Save Token") }
                    }
                }

                if (!needsCloud) {
                    Text("This app is set to a local-only connection. Auto mode (cloud, with the official " +
                        "Anova API) is recommended for the Anova Precision Cooker 3.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (onUseAutoMode != null) {
                        OutlinedButton(onClick = onUseAutoMode, modifier = Modifier.fillMaxWidth()) {
                            Text("Use Auto mode")
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                // A token typed in but not saved with its own button: save it too, and stay
                // open to show the problem if it's invalid.
                if (accessTokenInput.isNotBlank() && onSaveAccessToken != null) {
                    val err = onSaveAccessToken(accessTokenInput)
                    if (err != null) { accessTokenError = err; return@TextButton }
                    accessTokenInput = ""
                }
                val remoteSec = remotePollSec.trim().toLongOrNull()?.coerceIn(10L, 300L)
                    ?: (currentRemotePollMs / 1000)
                onSave(ip.trim(), email.trim(), password, currentLocalPollMs, remoteSec * 1000)
                onDismiss()
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun SectionHeader(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}
