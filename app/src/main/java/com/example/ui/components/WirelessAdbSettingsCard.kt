package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.PhonelinkLock
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.core.model.WirelessAdbStatus
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.CrimsonAccent
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.ErrorRed
import com.example.ui.theme.GraphiteCard
import com.example.ui.theme.GraphiteElevated
import com.example.ui.theme.HairlineBorder
import com.example.ui.theme.HairlineBorderStrong
import com.example.ui.theme.TextPureWhite
import com.example.ui.theme.TextSilver

@Composable
fun WirelessAdbSettingsCard(
    status: WirelessAdbStatus,
    savedHost: String?,
    savedPort: Int?,
    suggestedHost: String,
    isActiveMode: Boolean,
    onStartDiscovery: () -> Unit,
    onPair: (host: String, pairingPort: Int, code: String) -> Unit,
    onConnect: (host: String, connectPort: Int) -> Unit,
    onReconnect: () -> Unit,
    onTestAccess: () -> Unit,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier
) {
    var hostInput by rememberSaveable { mutableStateOf(savedHost ?: suggestedHost) }
    var pairPortInput by rememberSaveable { mutableStateOf("") }
    var pairCodeInput by rememberSaveable { mutableStateOf("") }
    var connectPortInput by rememberSaveable { mutableStateOf(savedPort?.toString() ?: "") }
    var showInstructions by remember { mutableStateOf(false) }

    LaunchedEffect(status.discoveredPairHost, status.discoveredPairPort) {
        val discHost = status.discoveredPairHost
        val discPort = status.discoveredPairPort
        if (!discHost.isNullOrBlank() && (hostInput.isBlank() || hostInput == "127.0.0.1")) {
            hostInput = discHost
        }
        if (discPort != null && discPort in 1..65535 && pairPortInput.isBlank()) {
            pairPortInput = discPort.toString()
        }
    }

    LaunchedEffect(status.discoveredConnectHost, status.discoveredConnectPort) {
        val discHost = status.discoveredConnectHost
        val discPort = status.discoveredConnectPort
        if (!discHost.isNullOrBlank() && (hostInput.isBlank() || hostInput == "127.0.0.1")) {
            hostInput = discHost
        }
        if (discPort != null && discPort in 1..65535) {
            connectPortInput = discPort.toString()
        }
    }

    GlassCard(
        modifier = modifier,
        accentGlow = isActiveMode && !status.isFullyReady
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Icon(
                        imageVector = Icons.Rounded.WifiTethering,
                        contentDescription = null,
                        tint = CrimsonAccent
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Local ADB",
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPureWhite
                    )
                }
                val (badgeText, badgeColor) = when {
                    !status.androidVersionSupported -> "ANDROID 11+" to ErrorRed
                    status.isFullyReady -> "READY" to EmeraldSuccess
                    status.isPairing -> "PAIRING" to AmberWarning
                    status.isConnecting -> "CONNECTING" to AmberWarning
                    status.isConnected && !status.shellConnected -> "NO SHELL" to AmberWarning
                    status.isConnected -> "CHECK FAILED" to AmberWarning
                    status.isPaired -> "PAIRED" to AmberWarning
                    else -> "OFFLINE" to ErrorRed
                }
                StatusBadge(
                    text = badgeText,
                    containerColor = badgeColor,
                    contentColor = badgeColor
                )
            }

            Text(
                text = "Built directly into bgminject for Android 11+ Wireless Debugging. Pair, connect, and verify ADB shell + asset access without a PC or separate ADB app.",
                style = MaterialTheme.typography.bodySmall,
                color = TextSilver
            )

            // mDNS auto-discovery summary bar
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(GraphiteElevated.copy(alpha = 0.65f))
                    .border(1.dp, HairlineBorder, RoundedCornerShape(12.dp))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (status.isDiscovering) "mDNS Discovery Active" else "Local mDNS Auto-Discovery",
                        style = MaterialTheme.typography.labelMedium,
                        color = TextPureWhite
                    )
                    OutlinedButton(
                        onClick = onStartDiscovery,
                        enabled = status.androidVersionSupported,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, HairlineBorderStrong),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPureWhite),
                        modifier = Modifier
                            .height(36.dp)
                            .testTag("settings_adb_scan_mdns")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Radar,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Scan Ports", style = MaterialTheme.typography.labelSmall)
                    }
                }
                val pairDisc = if (status.discoveredPairHost != null && status.discoveredPairPort != null) {
                    "${status.discoveredPairHost}:${status.discoveredPairPort}"
                } else "Not broadcasting (open Pairing popup)"
                val connDisc = if (status.discoveredConnectHost != null && status.discoveredConnectPort != null) {
                    "${status.discoveredConnectHost}:${status.discoveredConnectPort}"
                } else "Not detected yet"
                Text(
                    text = "Pairing port: $pairDisc\nConnection port: $connDisc",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSilver
                )
            }

            // Host field shared for pairing & connection
            OutlinedTextField(
                value = hostInput,
                onValueChange = { hostInput = it },
                label = { Text("Device IP Address") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                colors = adbTextFieldColors(),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("settings_adb_host_input")
            )

            // Pairing inputs (separate pairing port != connection port)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = pairPortInput,
                    onValueChange = { pairPortInput = it.filter { ch -> ch.isDigit() }.take(5) },
                    label = { Text("Pairing Port") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = adbTextFieldColors(),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("settings_adb_pair_port_input")
                )
                OutlinedTextField(
                    value = pairCodeInput,
                    onValueChange = { pairCodeInput = it.filter { ch -> ch.isDigit() }.take(6) },
                    label = { Text("6-Digit Code") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = adbTextFieldColors(),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("settings_adb_pair_code_input")
                )
            }

            OutlinedButton(
                onClick = {
                    val port = pairPortInput.toIntOrNull() ?: -1
                    onPair(hostInput, port, pairCodeInput)
                },
                enabled = status.androidVersionSupported && !status.isPairing && !status.isConnecting,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("settings_adb_pair_button"),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, CrimsonAccent.copy(alpha = 0.7f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPureWhite)
            ) {
                Icon(
                    imageVector = Icons.Rounded.PhonelinkLock,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(if (status.isPairing) "Pairing…" else "Pair Device")
            }

            // Connection input (separate connection port)
            OutlinedTextField(
                value = connectPortInput,
                onValueChange = { connectPortInput = it.filter { ch -> ch.isDigit() }.take(5) },
                label = { Text("Connection Port (main Wireless debugging screen)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                colors = adbTextFieldColors(),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("settings_adb_connect_port_input")
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CrimsonPrimaryButton(
                    text = if (status.isConnecting) "Connecting…" else "Connect",
                    icon = Icons.Rounded.Link,
                    enabled = status.androidVersionSupported && !status.isConnecting && !status.isPairing,
                    onClick = {
                        val port = connectPortInput.toIntOrNull() ?: status.discoveredConnectPort ?: -1
                        onConnect(hostInput, port)
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("settings_adb_connect_button")
                )
                OutlinedButton(
                    onClick = onReconnect,
                    enabled = status.androidVersionSupported && !status.isConnecting && !status.isPairing,
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                        .testTag("settings_adb_reconnect_button"),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, HairlineBorderStrong),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPureWhite)
                ) {
                    Text("Reconnect", maxLines = 1)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onTestAccess,
                    enabled = !status.isConnecting && !status.isPairing,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("settings_adb_test_access_button"),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, HairlineBorderStrong),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPureWhite)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.BugReport,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Test Access", maxLines = 1)
                }
                OutlinedButton(
                    onClick = onDisconnect,
                    enabled = status.isConnected || status.isConnecting,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("settings_adb_disconnect_button"),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, HairlineBorderStrong),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPureWhite)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.LinkOff,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Disconnect", maxLines = 1)
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(GraphiteElevated.copy(alpha = 0.6f))
                    .border(1.dp, HairlineBorder, RoundedCornerShape(12.dp))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                StorageCheckRow(
                    label = "ADB TLS connection",
                    ok = status.isConnected,
                    okText = if (status.activeHost != null && status.activePort != null) {
                        "${status.activeHost}:${status.activePort}"
                    } else "Connected",
                    failText = "Disconnected"
                )
                StorageCheckRow(
                    label = "ADB shell session",
                    ok = status.shellConnected,
                    okText = if (status.adbUid >= 0) "Active (uid ${status.adbUid})" else "Active",
                    failText = "Not connected"
                )
            }

            val report = status.diagnosticReport
            if (report != null) {
                DiagnosticsChecklistPanel(report = report)
            }

            Text(
                text = status.diagnosticMessage,
                style = MaterialTheme.typography.bodySmall,
                color = if (status.lastErrorCode != null && !status.isFullyReady) AmberWarning else TextSilver
            )

            TextButton(
                onClick = { showInstructions = !showInstructions },
                modifier = Modifier.testTag("settings_adb_toggle_guide")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Info,
                    contentDescription = null,
                    tint = CrimsonAccent,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (showInstructions) "Hide Pairing Guide" else "How Local ADB Pairing Works",
                    color = CrimsonAccent
                )
            }

            AnimatedVisibility(visible = showInstructions) {
                Text(
                    text = "1. Connect to Wi-Fi and open Android Settings -> Developer options -> Wireless debugging.\n" +
                        "2. Tap 'Pair device with pairing code' and enter the IP, Pairing Port, and 6-digit code above, then tap Pair Device.\n" +
                        "3. Return to the main Wireless debugging screen (the port changes after pairing) and tap Connect or Scan Ports.\n" +
                        "4. Tap Test Access to verify ADB shell, read/write access, and free space for dragon2017/assets/.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSilver
                )
            }
        }
    }
}

@Composable
private fun adbTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedContainerColor = GraphiteCard,
    unfocusedContainerColor = GraphiteCard,
    focusedBorderColor = CrimsonAccent,
    unfocusedBorderColor = HairlineBorderStrong,
    focusedTextColor = TextPureWhite,
    unfocusedTextColor = TextPureWhite,
    focusedLabelColor = CrimsonAccent,
    unfocusedLabelColor = TextSilver
)
