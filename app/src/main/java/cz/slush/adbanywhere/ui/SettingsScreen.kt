/*
 * SettingsScreen - security, ports, battery and daemon controls.
 */
package cz.slush.adbanywhere.ui

import android.app.Activity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatterySaver
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import cz.slush.adbanywhere.data.AdbStatus
import cz.slush.adbanywhere.service.ControlState
import cz.slush.adbanywhere.service.SystemSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(
    state: ControlState,
    turnSystemAdbOffOnStop: Boolean,
    diagnosticLog: Boolean,
    keepScreenOn: Boolean,
    appKey: String,
    onToggleTurnSystemAdbOffOnStop: (Boolean) -> Unit,
    onToggleDiagnosticLog: (Boolean) -> Unit,
    onToggleKeepScreenOn: (Boolean) -> Unit,
    onSaveVpnPort: (Int) -> String?,
    onBatteryExemption: (Activity) -> Unit,
    onCopy: (String) -> Unit,
) {
    val context = LocalContext.current
    var editingVpn by rememberSaveable { mutableStateOf(false) }
    var status by remember { mutableStateOf<AdbStatus?>(null) }
    var reload by remember { mutableStateOf(0) }
    // Entering the tab composes this screen, so the effect below refreshes it
    // then; the observer covers a return from the background. The platform read
    // runs on IO, so the UI keeps the last value and never waits for it.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) reload++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(reload, state.phase) {
        status = withContext(Dispatchers.IO) { SystemSettings.status(context) }
    }

    LazyColumn(
        contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            SectionCard("Battery") {
                Text(
                    "Allow ADB Anywhere to run in the background so the watchdog can restart " +
                        "the custom adb after Doze.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = { (context as? Activity)?.let(onBatteryExemption) },
                ) {
                    Icon(Icons.Outlined.BatterySaver, contentDescription = null)
                    Text("Allow background", modifier = Modifier.padding(start = 8.dp))
                }
            }
        }

        item {
            SectionCard("Display") {
                SwitchRow(
                    checked = keepScreenOn,
                    onCheckedChange = onToggleKeepScreenOn,
                    title = "Keep the screen on",
                    description = "Holds the display awake while this screen is open, so the " +
                        "display timeout does not lock the phone and the firewall does not " +
                        "deny calls just because the screen went off. Off by default: it " +
                        "costs battery, and the power button still locks the phone.",
                )
            }
        }

        item {
            // One value, so the card is a row: the endpoint a developer types, with
            // the edit dialog behind the pencil. The app's own channel is fixed and
            // is not a setting, so it is not shown here at all.
            SectionCard(
                "VPN port",
                trailing = {
                    IconButton(onClick = { editingVpn = true }) {
                        Icon(Icons.Rounded.Edit, contentDescription = "Change the VPN port")
                    }
                },
            ) {
                Text(
                    "${state.vpnPort}",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(
                    "Where developer machines connect. The app's own channel is fixed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            SectionCard(
                "System adb",
                trailing = {
                    IconButton(onClick = { reload++ }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Refresh the ADB state")
                    }
                },
            ) {
                val current = status
                if (current == null) {
                    Text(
                        "Reading the settings…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    KeyValueRow(
                        "ADB enabled",
                        if (current.adbEnabled == 0) "off" else "on",
                        mono = true,
                    )
                    KeyValueRow(
                        "Wireless debugging",
                        if (current.adbWifiEnabled == 0) "off" else "on",
                        mono = true,
                    )
                    KeyValueRow(
                        "Wireless port",
                        if (current.wirelessPort == 0) "not listening" else "${current.wirelessPort}",
                        mono = true,
                    )
                    KeyValueRow(
                        "Port 5555",
                        if (current.port5555Open) "open" else "closed",
                        mono = true,
                    )
                    current.warnings().forEach { warning ->
                        Text(
                            warning,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                Text(
                    "The system adb uses its own random port, never the loopback port. " +
                        "Wireless debugging is always turned off after the custom adb is verified. " +
                        "The switch below also lets Stop turn ADB itself off; it is off by " +
                        "default so Android keeps the paired key and the USB recovery path.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SwitchRow(
                    checked = turnSystemAdbOffOnStop,
                    onCheckedChange = onToggleTurnSystemAdbOffOnStop,
                    title = "Turn system adb off on Stop",
                    description = "On: Stop turns ADB off and Start turns it back on. " +
                        "Android may drop the paired key, so pair again on the next Start.",
                )
            }
        }

        item {
            SectionCard("Diagnostic log") {
                SwitchRow(
                    checked = diagnosticLog,
                    onCheckedChange = onToggleDiagnosticLog,
                    description = "Records the app's events, actions and applied changes " +
                        "in a bounded on-device file, shown in Logs → App. Off by default.",
                )
            }
        }

        item {
            SectionCard("App key") {
                Text(
                    "This is the app's public key. It is the only key that can use the loopback channel.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FingerprintText(appKey.ifBlank { "generating…" }, Modifier.weight(1f))
                    IconButton(onClick = { if (appKey.isNotBlank()) onCopy(appKey) }) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = "Copy app key")
                    }
                }
            }
        }
    }

    if (editingVpn) {
        VpnPortDialog(
            current = state.vpnPort,
            onDismiss = { editingVpn = false },
            onSave = onSaveVpnPort,
        )
    }
}

/**
 * The one editable port. Validation is the shared policy, so the dialog shows the
 * service's own message and stays open until the value is accepted.
 */
@Composable
private fun VpnPortDialog(
    current: Int,
    onDismiss: () -> Unit,
    onSave: (Int) -> String?,
) {
    var value by remember(current) { mutableStateOf(current.toString()) }
    var failure by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("VPN port") },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = {
                    value = it.filter(Char::isDigit).take(5)
                    failure = ""
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Port") },
                singleLine = true,
                isError = failure.isNotEmpty(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                supportingText = if (failure.isEmpty()) {
                    { Text("Developer machines connect to this port.") }
                } else {
                    { Text(failure, color = MaterialTheme.colorScheme.error) }
                },
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val error = onSave(value.toIntOrNull() ?: 0)
                    if (error == null) onDismiss() else failure = error
                },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
