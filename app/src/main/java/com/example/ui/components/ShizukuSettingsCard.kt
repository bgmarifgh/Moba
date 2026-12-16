package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.core.model.ShizukuStatus
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.CrimsonAccent
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.ErrorRed
import com.example.ui.theme.GraphiteElevated
import com.example.ui.theme.HairlineBorder
import com.example.ui.theme.HairlineBorderStrong
import com.example.ui.theme.TextPureWhite
import com.example.ui.theme.TextSilver

@Composable
fun ShizukuSettingsCard(
    status: ShizukuStatus,
    isActiveMode: Boolean,
    onConnect: () -> Unit,
    onAuthorize: () -> Unit,
    onRecheckAccess: () -> Unit,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier
) {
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.AdminPanelSettings,
                        contentDescription = null,
                        tint = CrimsonAccent
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Shizuku Integration",
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPureWhite
                    )
                }
                val (badgeText, badgeColor) = when {
                    status.isFullyReady -> "READY" to EmeraldSuccess
                    status.isConnecting -> "CONNECTING" to AmberWarning
                    status.userServiceConnected -> "DIR NEEDED" to AmberWarning
                    status.shizukuRunning -> "ACTION NEEDED" to AmberWarning
                    else -> "OFFLINE" to ErrorRed
                }
                StatusBadge(
                    text = badgeText,
                    containerColor = badgeColor,
                    contentColor = badgeColor
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(GraphiteElevated.copy(alpha = 0.6f))
                    .border(1.dp, HairlineBorder, RoundedCornerShape(14.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ShizukuStatusRow(
                    label = "Shizuku installed",
                    ok = status.shizukuInstalled,
                    okText = "Installed",
                    failText = "Not Installed"
                )
                ShizukuStatusRow(
                    label = "Shizuku service running",
                    ok = status.shizukuRunning,
                    okText = "Running",
                    failText = "Stopped"
                )
                ShizukuStatusRow(
                    label = "bgminject permission",
                    ok = status.permissionGranted,
                    okText = "Authorized",
                    failText = "Unauthorized"
                )
                ShizukuStatusRow(
                    label = "File service connected",
                    ok = status.userServiceConnected,
                    okText = buildString {
                        append("Connected (")
                        if (status.connectionTransport.isNotBlank()) {
                            append(status.connectionTransport)
                            append(" • ")
                        }
                        append(
                            when (status.serviceUid) {
                                0 -> "Root UID 0"
                                2000 -> "Shell UID 2000"
                                else -> "UID ${status.serviceUid}"
                            }
                        )
                        append(")")
                    },
                    failText = when {
                        status.isConnecting -> "Connecting…"
                        status.failureCategory == com.example.core.model.ShizukuFailureCategory.CONNECTION_TIMEOUT ->
                            "Connection timeout"
                        status.failureCategory != null -> status.failureCategory.label
                        else -> "Disconnected"
                    }
                )
                ShizukuStatusRow(
                    label = "Android/data listable",
                    ok = status.androidDataListable,
                    okText = "Verified",
                    failText = if (!status.userServiceConnected) "Pending Connection" else "Inaccessible"
                )
                ShizukuStatusRow(
                    label = "Game directory accessible",
                    ok = status.gameDirectoryAccessible,
                    okText = "Verified",
                    failText = when {
                        !status.userServiceConnected -> "Pending Connection"
                        !status.directoryExists -> "Missing / Inaccessible"
                        else -> "Inaccessible"
                    }
                )
                ShizukuStatusRow(
                    label = "Write test passed",
                    ok = status.writeTestPassed,
                    okText = "Passed",
                    failText = when {
                        !status.userServiceConnected -> "Pending Connection"
                        !status.directoryExists -> "Waiting for Dir"
                        else -> "Blocked"
                    }
                )
                ShizukuStatusRow(
                    label = "Read-back verification",
                    ok = status.readBackVerified,
                    okText = "Matched",
                    failText = when {
                        !status.userServiceConnected -> "Pending Connection"
                        !status.directoryExists -> "Waiting for Dir"
                        !status.writeTestPassed -> "Skipped"
                        else -> "Failed"
                    }
                )
                ShizukuStatusRow(
                    label = "Delete verification",
                    ok = status.deleteTestPassed,
                    okText = "Cleaned Up",
                    failText = when {
                        !status.userServiceConnected -> "Pending Connection"
                        !status.directoryExists -> "Waiting for Dir"
                        !status.writeTestPassed -> "Skipped"
                        else -> "Blocked"
                    }
                )
            }

            Text(
                text = buildString {
                    status.failureCategory?.let { cat ->
                        if (!status.userServiceConnected) {
                            append("[${cat.label}] ")
                        }
                    }
                    append(status.diagnosticMessage)
                    append("\nTarget package: ${status.targetPackage}")
                    if (!status.resolvedAssetsPath.isNullOrBlank()) {
                        append("\nVerified path: ${status.resolvedAssetsPath}")
                    }
                    if (status.shizukuServerVersion > 0 && !status.userServiceConnected) {
                        append("\nShizuku server API: v${status.shizukuServerVersion}")
                    }
                    if (status.userServiceConnected && status.availableTargetBytes > 0L) {
                        append("\nTarget volume free: ${formatFileSize(status.availableTargetBytes)}")
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (!status.userServiceConnected && status.failureCategory != null) AmberWarning else TextSilver
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CrimsonPrimaryButton(
                    text = if (status.isConnecting) "Connecting…" else "Connect Shizuku",
                    icon = Icons.Rounded.Link,
                    enabled = !status.isConnecting,
                    onClick = onConnect,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("settings_connect_shizuku_button")
                )
                OutlinedButton(
                    onClick = onAuthorize,
                    enabled = !status.isConnecting,
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                        .testTag("settings_authorize_shizuku_button"),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, HairlineBorderStrong),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPureWhite)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Security,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Authorize Shizuku", maxLines = 1)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onRecheckAccess,
                    enabled = !status.isConnecting,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("settings_recheck_shizuku_button"),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, HairlineBorderStrong),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPureWhite)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Recheck Access", maxLines = 1)
                }
                OutlinedButton(
                    onClick = onDisconnect,
                    enabled = status.userServiceConnected || status.isConnecting,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("settings_disconnect_shizuku_button"),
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
        }
    }
}

@Composable
private fun ShizukuStatusRow(
    label: String,
    ok: Boolean,
    okText: String,
    failText: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f)
        ) {
            Box(
                modifier = Modifier
                    .size(18.dp)
                    .clip(CircleShape)
                    .background((if (ok) EmeraldSuccess else AmberWarning).copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (ok) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = if (ok) EmeraldSuccess else AmberWarning,
                    modifier = Modifier.size(12.dp)
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = TextPureWhite
            )
        }
        Text(
            text = if (ok) okText else failText,
            style = MaterialTheme.typography.labelSmall,
            color = if (ok) EmeraldSuccess else AmberWarning
        )
    }
}
