/*
 * KeysScreen - paired developer machines and the add-key flow (paste or QR).
 */
package cz.slush.adbanywhere.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import cz.slush.adbanywhere.data.AndroidPubKey
import cz.slush.adbanywhere.data.DeveloperKey

@Composable
fun KeysScreen(
    keys: List<DeveloperKey>,
    onRemove: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onAdd: (String, String) -> String?,
    onRemoveAll: () -> Unit = {},
    onCopy: (String) -> Unit = {},
) {
    var addOpen by remember { mutableStateOf(false) }
    var removeAll by remember { mutableStateOf(false) }
    var removeTarget by remember { mutableStateOf<DeveloperKey?>(null) }
    var renameTarget by remember { mutableStateOf<DeveloperKey?>(null) }
    var qrTarget by remember { mutableStateOf<DeveloperKey?>(null) }

    Box(Modifier.fillMaxSize()) {
        if (keys.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(32.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    Icons.Outlined.QrCodeScanner,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    "No developer machines yet",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "Add the standard ADB public key of each machine that may connect. " +
                        "The next screen shows the command that prints it, as text or a QR code.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = { addOpen = true }) {
                    Icon(Icons.Rounded.Add, contentDescription = null)
                    Text("Add developer key", modifier = Modifier.padding(start = 8.dp))
                }
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(keys, key = { it.fingerprint }) { key ->
                    KeyCard(
                        key,
                        onShowQr = { qrTarget = key },
                        onRename = { renameTarget = key },
                        onRemove = { removeTarget = key },
                    )
                }
                item {
                    TextButton(
                        onClick = { removeAll = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Remove all developer keys") }
                }
            }
            ExtendedFloatingActionButton(
                onClick = { addOpen = true },
                modifier = Modifier.align(Alignment.BottomEnd).padding(20.dp),
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null)
                Text("Add key", modifier = Modifier.padding(start = 8.dp))
            }
        }
    }

    if (addOpen) {
        AddKeyDialog(
            onDismiss = { addOpen = false },
            onAdd = { text, label ->
                val error = onAdd(text, label)
                if (error == null) addOpen = false
                error
            },
            onCopy = onCopy,
        )
    }

    qrTarget?.let { target ->
        KeyQrDialog(key = target, onDismiss = { qrTarget = null })
    }

    renameTarget?.let { target ->
        RenameKeyDialog(
            current = target.label,
            onDismiss = { renameTarget = null },
            onSave = { label ->
                onRename(target.fingerprint, label)
                renameTarget = null
            },
        )
    }

    if (removeAll) {
        AlertDialog(
            onDismissRequest = { removeAll = false },
            title = { Text("Remove every developer key?") },
            text = {
                Text(
                    "Only the app's own key stays in the custom adb. Every machine must be " +
                        "paired again. The custom adb restarts, so open connections drop.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onRemoveAll()
                    removeAll = false
                }) { Text("Remove all") }
            },
            dismissButton = {
                TextButton(onClick = { removeAll = false }) { Text("Cancel") }
            },
        )
    }

    removeTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { removeTarget = null },
            title = { Text("Remove ${target.label}?") },
            text = {
                Text(
                    "The machine will no longer be able to connect until it is paired again. " +
                        "The custom adb restarts, so open connections drop.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onRemove(target.fingerprint)
                    removeTarget = null
                }) { Text("Remove") }
            },
            dismissButton = {
                TextButton(onClick = { removeTarget = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun RenameKeyDialog(
    current: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var label by remember { mutableStateOf(current) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename key") },
        text = {
            OutlinedTextField(
                value = label,
                onValueChange = { label = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Label") },
                singleLine = true,
                placeholder = { Text("My laptop") },
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(label.trim()) },
                enabled = label.isNotBlank(),
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun AddKeyDialog(
    onDismiss: () -> Unit,
    onAdd: (String, String) -> String?,
    onCopy: (String) -> Unit,
) {
    var tab by remember { mutableIntStateOf(0) }
    var text by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var scanned by remember { mutableStateOf(false) }
    val parsed = remember(text) { AndroidPubKey.parse(text) }

    LaunchedEffect(parsed?.fingerprint) {
        val detected = parsed?.label.orEmpty()
        if (label.isBlank() && detected.isNotBlank()) label = detected
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .padding(24.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    "Add developer key",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "Add a computer that may connect to this phone.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TabRow(selectedTabIndex = tab) {
                    Tab(
                        selected = tab == 0,
                        onClick = {
                            tab = 0
                            scanned = false
                            error = ""
                        },
                        text = { Text("Paste key") },
                    )
                    Tab(
                        selected = tab == 1,
                        onClick = {
                            tab = 1
                            scanned = false
                            error = ""
                        },
                        text = { Text("Scan QR") },
                    )
                }

                if (tab == 0) {
                    Text(
                        "On your computer",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    CommandRow("adb pubkey ~/.android/adbkey", onCopy)
                    Text(
                        "Linux or macOS. adb prints the public half of the private key, so no " +
                            ".pub file is needed. The output is public; never copy ~/.android/adbkey.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = text,
                        onValueChange = {
                            text = it
                            error = ""
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Public key") },
                        placeholder = { Text("Paste the command's output") },
                        minLines = 3,
                        maxLines = 5,
                        isError = text.isNotBlank() && parsed == null,
                        supportingText = {
                            Text(
                                if (text.isNotBlank() && parsed == null) {
                                    "Not a recognized public key. Paste the output of adb pubkey ~/.android/adbkey."
                                } else {
                                    "The command's output, an ssh-rsa line or a PEM public key."
                                },
                            )
                        },
                    )
                    if (parsed != null) ParsedKeyCard(parsed)
                } else if (scanned && parsed != null) {
                    ParsedKeyCard(
                        parsed,
                        title = "Scanned RSA-${parsed.bits} key",
                        onScanAgain = {
                            scanned = false
                            text = ""
                            label = ""
                            error = ""
                        },
                    )
                } else {
                    Text(
                        "On your computer",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    CommandRow("adb pubkey ~/.android/adbkey | qrencode -t ansiutf8", onCopy)
                    Text(
                        "Linux or macOS. macOS: brew install qrencode; Linux: install qrencode " +
                            "with your package manager.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    QrScanner(
                        validate = { AndroidPubKey.parse(it) != null },
                        onResult = {
                            text = it
                            error = ""
                            scanned = true
                        },
                        onInvalid = {
                            error = "That QR code does not contain an ADB public key. " +
                                "Make sure it holds the output of adb pubkey ~/.android/adbkey."
                        },
                        onError = { error = it },
                        onUsePaste = {
                            tab = 0
                            scanned = false
                            error = ""
                        },
                    )
                    Text(
                        "Point the camera at the QR code; tap to focus or pinch to zoom. The QR " +
                            "only contains the public key.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "If the terminal wraps the code, write a PNG and open it:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    CommandRow("adb pubkey ~/.android/adbkey | qrencode -o adbkey.png", onCopy)
                }

                if (parsed != null) {
                    OutlinedTextField(
                        value = label,
                        onValueChange = { label = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Label") },
                        singleLine = true,
                        placeholder = { Text("My laptop") },
                    )
                }

                if (error.isNotEmpty()) {
                    Text(
                        error,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    Button(
                        onClick = {
                            val failure = onAdd(text, label)
                            if (failure != null) error = failure
                        },
                        enabled = parsed != null,
                    ) { Text("Add key") }
                }
            }
        }
    }
}

@Composable
private fun CommandRow(command: String, onCopy: (String) -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                command,
                modifier = Modifier.weight(1f).padding(vertical = 8.dp),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
            )
            IconButton(onClick = { onCopy(command) }) {
                Icon(
                    Icons.Outlined.ContentCopy,
                    contentDescription = "Copy command",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ParsedKeyCard(
    parsed: AndroidPubKey.Key,
    title: String = "Valid RSA-${parsed.bits} key",
    onScanAgain: (() -> Unit)? = null,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    title,
                    modifier = Modifier.padding(start = 8.dp).weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                )
                if (onScanAgain != null) {
                    TextButton(onClick = onScanAgain) { Text("Scan another") }
                }
            }
            FingerprintText(parsed.fingerprint)
            if (parsed.label.isNotBlank()) {
                Text(
                    "From ${parsed.label}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
