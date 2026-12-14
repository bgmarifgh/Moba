package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.PrivacyTip
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.core.model.AppBackendConfig
import com.example.core.model.SafBackendStatus
import com.example.core.model.ShizukuStatus
import com.example.core.model.StorageAccessState
import com.example.core.model.StorageMode
import com.example.core.model.ThemePreference
import com.example.core.model.WirelessAdbStatus
import com.example.ui.components.GlassCard
import com.example.ui.components.RoleFilterPill
import com.example.ui.components.SafSettingsCard
import com.example.ui.components.ShizukuSettingsCard
import com.example.ui.components.StatusBadge
import com.example.ui.components.WirelessAdbSettingsCard
import com.example.ui.components.formatFileSize
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.CharcoalBase
import com.example.ui.theme.CrimsonAccent
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.ErrorRed
import com.example.ui.theme.GraphiteElevated
import com.example.ui.theme.HairlineBorderStrong
import com.example.ui.theme.TextPureWhite
import com.example.ui.theme.TextSilver

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    storageState: StorageAccessState,
    storageMode: StorageMode,
    shizukuStatus: ShizukuStatus,
    wirelessAdbStatus: WirelessAdbStatus,
    safStatus: SafBackendStatus,
    savedAdbHost: String?,
    savedAdbPort: Int?,
    suggestedAdbHost: String,
    backupCount: Int,
    backupSizeBytes: Long,
    cacheSizeBytes: Long,
    autoBackupEnabled: Boolean,
    wifiOnlyDownloads: Boolean,
    themePreference: ThemePreference,
    isSupabaseConfigured: Boolean,
    onSelectStorageMode: (StorageMode) -> Unit,
    onGrantFolderAccess: () -> Unit,
    onTestSafAccess: () -> Unit,
    onConnectShizuku: () -> Unit,
    onAuthorizeShizuku: () -> Unit,
    onRecheckShizukuAccess: () -> Unit,
    onDisconnectShizuku: () -> Unit,
    onStartAdbDiscovery: () -> Unit,
    onPairWirelessAdb: (host: String, pairingPort: Int, code: String) -> Unit,
    onConnectWirelessAdb: (host: String, connectPort: Int) -> Unit,
    onReconnectWirelessAdb: () -> Unit,
    onTestWirelessAdbAccess: () -> Unit,
    onDisconnectWirelessAdb: () -> Unit,
    onToggleAutoBackup: (Boolean) -> Unit,
    onToggleWifiOnly: (Boolean) -> Unit,
    onRestoreAllBackups: () -> Unit,
    onClearDownloadCache: () -> Unit,
    onThemeSelected: (ThemePreference) -> Unit,
    modifier: Modifier = Modifier
) {
    var confirmRestoreAll by remember { mutableStateOf(false) }

    if (confirmRestoreAll) {
        AlertDialog(
            onDismissRequest = { confirmRestoreAll = false },
            containerColor = CharcoalBase,
            titleContentColor = TextPureWhite,
            textContentColor = TextSilver,
            title = { Text("Restore All Original Assets?") },
            text = {
                Text("This restores every backed-up original file in com.mobiin.gp/files/dragon2017/assets/ and clears all active skin records.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRestoreAll = false
                        onRestoreAllBackups()
                    }
                ) {
                    Text("Restore All", color = CrimsonAccent)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRestoreAll = false }) {
                    Text("Cancel", color = TextSilver)
                }
            }
        )
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 110.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Column {
                Text(
                    text = "Settings",
                    style = MaterialTheme.typography.headlineMedium,
                    color = TextPureWhite
                )
                Text(
                    text = "Storage backends, real verification diagnostics, backups, and appearance",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSilver
                )
            }
        }

        // Preferred Storage Method & Active Summary
        item {
            GlassCard(accentGlow = storageState !is StorageAccessState.Granted) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Rounded.FolderOpen,
                                contentDescription = null,
                                tint = CrimsonAccent
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Storage Access",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPureWhite
                            )
                        }
                        val (badgeText, badgeColor) = when (storageState) {
                            is StorageAccessState.Granted -> "READY" to EmeraldSuccess
                            is StorageAccessState.NeedsPermission -> "REQUIRED" to AmberWarning
                            is StorageAccessState.Error -> "ERROR" to ErrorRed
                        }
                        StatusBadge(
                            text = badgeText,
                            containerColor = badgeColor,
                            contentColor = badgeColor
                        )
                    }

                    val localAdbSupported = wirelessAdbStatus.androidVersionSupported
                    val availableModes = if (localAdbSupported) {
                        listOf(StorageMode.SHIZUKU, StorageMode.LOCAL_ADB, StorageMode.SAF)
                    } else {
                        listOf(StorageMode.SHIZUKU, StorageMode.SAF)
                    }

                    Text(
                        text = "Storage Method (Independent)",
                        style = MaterialTheme.typography.labelMedium,
                        color = TextPureWhite
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        availableModes.forEach { mode ->
                            RoleFilterPill(
                                label = mode.label,
                                selected = storageMode == mode,
                                onClick = { onSelectStorageMode(mode) },
                                modifier = Modifier.testTag("settings_storage_mode_${mode.raw}")
                            )
                        }
                    }

                    Text(
                        text = when (storageState) {
                            is StorageAccessState.Granted -> {
                                val resolvedLabel = (storageState.resolvedConcreteMode ?: storageState.activeMode).label
                                "Active ($resolvedLabel): ${storageState.locationLabel}\nTarget game detected: ${if (storageState.isGameInstalled) "Yes" else "Not detected"}"
                            }
                            is StorageAccessState.NeedsPermission -> storageState.reason
                            is StorageAccessState.Error -> storageState.message
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (storageState is StorageAccessState.Error) AmberWarning else TextSilver
                    )

                    Text(
                        text = "Each storage method operates independently and is never switched automatically if another method fails.\nTarget: ${AppBackendConfig.TARGET_ASSETS_RELATIVE_DISPLAY}",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSilver
                    )
                }
            }
        }

        // Backend 1: Shizuku Card
        item {
            ShizukuSettingsCard(
                status = shizukuStatus,
                isActiveMode = storageMode == StorageMode.SHIZUKU,
                onConnect = onConnectShizuku,
                onAuthorize = onAuthorizeShizuku,
                onRecheckAccess = onRecheckShizukuAccess,
                onDisconnect = onDisconnectShizuku
            )
        }

        // Backend 2: Local ADB Card (shown only on Android 11+ / API 30+)
        if (wirelessAdbStatus.androidVersionSupported) {
            item {
                WirelessAdbSettingsCard(
                    status = wirelessAdbStatus,
                    savedHost = savedAdbHost,
                    savedPort = savedAdbPort,
                    suggestedHost = suggestedAdbHost,
                    isActiveMode = storageMode == StorageMode.LOCAL_ADB,
                    onStartDiscovery = onStartAdbDiscovery,
                    onPair = onPairWirelessAdb,
                    onConnect = onConnectWirelessAdb,
                    onReconnect = onReconnectWirelessAdb,
                    onTestAccess = onTestWirelessAdbAccess,
                    onDisconnect = onDisconnectWirelessAdb
                )
            }
        }

        // Backend 3: SAF / Direct Access Card
        item {
            SafSettingsCard(
                status = safStatus,
                isActiveMode = storageMode == StorageMode.SAF,
                onGrantFolderAccess = onGrantFolderAccess,
                onTestAccess = onTestSafAccess
            )
        }

        // Backup Management
        item {
            GlassCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Backup,
                            contentDescription = null,
                            tint = CrimsonAccent
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Backup Management",
                            style = MaterialTheme.typography.titleMedium,
                            color = TextPureWhite
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Auto-backup before replacing",
                                style = MaterialTheme.typography.bodyMedium,
                                color = TextPureWhite
                            )
                            Text(
                                text = "$backupCount files saved (${formatFileSize(backupSizeBytes)})",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSilver
                            )
                        }
                        Switch(
                            checked = autoBackupEnabled,
                            onCheckedChange = onToggleAutoBackup,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = TextPureWhite,
                                checkedTrackColor = CrimsonAccent,
                                uncheckedTrackColor = GraphiteElevated
                            )
                        )
                    }

                    OutlinedButton(
                        onClick = { confirmRestoreAll = true },
                        enabled = backupCount > 0,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("settings_restore_all_button"),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, HairlineBorderStrong),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPureWhite)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Restore,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Restore All Originals")
                    }
                }
            }
        }

        // Downloads & Cache
        item {
            GlassCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.CleaningServices,
                            contentDescription = null,
                            tint = CrimsonAccent
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Downloads & Cache",
                            style = MaterialTheme.typography.titleMedium,
                            color = TextPureWhite
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Wi-Fi only package downloads",
                                style = MaterialTheme.typography.bodyMedium,
                                color = TextPureWhite
                            )
                            Text(
                                text = "Avoid mobile data usage for large skin ZIPs",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSilver
                            )
                        }
                        Switch(
                            checked = wifiOnlyDownloads,
                            onCheckedChange = onToggleWifiOnly,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = TextPureWhite,
                                checkedTrackColor = CrimsonAccent,
                                uncheckedTrackColor = GraphiteElevated
                            )
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Temporary downloads: ${formatFileSize(cacheSizeBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSilver
                        )
                        OutlinedButton(
                            onClick = onClearDownloadCache,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, HairlineBorderStrong),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPureWhite),
                            modifier = Modifier.testTag("settings_clear_cache_button")
                        ) {
                            Text("Clear Temp")
                        }
                    }
                }
            }
        }

        // Theme Preferences
        item {
            GlassCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Palette,
                            contentDescription = null,
                            tint = CrimsonAccent
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Surface Theme",
                            style = MaterialTheme.typography.titleMedium,
                            color = TextPureWhite
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ThemePreference.entries.forEach { pref ->
                            RoleFilterPill(
                                label = pref.label,
                                selected = themePreference == pref,
                                onClick = { onThemeSelected(pref) }
                            )
                        }
                    }
                }
            }
        }

        // App Info & Privacy
        item {
            GlassCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Info,
                            contentDescription = null,
                            tint = CrimsonAccent
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "App & Backend Info",
                            style = MaterialTheme.typography.titleMedium,
                            color = TextPureWhite
                        )
                    }
                    Text(
                        text = "bgminject v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n" +
                            "Package: ${BuildConfig.APPLICATION_ID}\n" +
                            "Target Game: ${AppBackendConfig.TARGET_GAME_PACKAGE}\n" +
                            "Supabase Connected: ${if (isSupabaseConfigured) "Configured" else "Missing Credentials"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSilver
                    )

                    Spacer(modifier = Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.Top) {
                        Icon(
                            imageVector = Icons.Rounded.PrivacyTip,
                            contentDescription = null,
                            tint = TextSilver,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Cosmetic replacement only. bgminject modifies only local UI, Audio, and Art asset files via user-authorized Shizuku, Local ADB, or SAF permissions, verifies SHA-256 package checksums, backs up originals before replacing, and stores only an anonymous random device UUID for installation history sync.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSilver
                        )
                    }
                }
            }
        }
    }
}
