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
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import com.example.core.model.GameDestinationStatus
import com.example.core.model.GameTarget
import com.example.core.model.RewardedAdUiState
import com.example.core.model.SafBackendStatus
import com.example.core.model.ShizukuStatus
import com.example.core.model.StorageAccessState
import com.example.core.model.StorageMode
import com.example.core.model.ThemePreference
import com.example.ui.components.AdFreeStatusCard
import com.example.ui.components.GameDestinationOptionCard
import com.example.ui.components.GlassCard
import com.example.ui.components.RoleFilterPill
import com.example.ui.components.SafSettingsCard
import com.example.ui.components.ShizukuSettingsCard
import com.example.ui.components.StatusBadge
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
    selectedGameTarget: GameTarget,
    gameDestinations: Map<GameTarget, GameDestinationStatus>,
    shizukuStatus: ShizukuStatus,
    safStatus: SafBackendStatus,
    backupCount: Int,
    backupSizeBytes: Long,
    cacheSizeBytes: Long,
    autoBackupEnabled: Boolean,
    wifiOnlyDownloads: Boolean,
    themePreference: ThemePreference,
    onSelectGameTarget: (GameTarget) -> Unit,
    onRefreshGameDestinations: () -> Unit,
    onSelectStorageMode: (StorageMode) -> Unit,
    onGrantFolderAccess: () -> Unit,
    onTestSafAccess: () -> Unit,
    onConnectShizuku: () -> Unit,
    onAuthorizeShizuku: () -> Unit,
    onRecheckShizukuAccess: () -> Unit,
    onDisconnectShizuku: () -> Unit,
    onToggleAutoBackup: (Boolean) -> Unit,
    onToggleWifiOnly: (Boolean) -> Unit,
    onRestoreAllBackups: () -> Unit,
    onClearDownloadCache: () -> Unit,
    onThemeSelected: (ThemePreference) -> Unit,
    rewardedAdUiState: RewardedAdUiState? = null,
    bannerSlotTop: (@Composable () -> Unit)? = null,
    bannerSlotMid: (@Composable () -> Unit)? = null,
    bannerSlotBottom: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    androidx.compose.runtime.LaunchedEffect(Unit) {
        com.example.core.analytics.AnalyticsManager.trackSettingsViewed()
    }
    var confirmRestoreAll by remember { mutableStateOf(false) }

    if (confirmRestoreAll) {
        AlertDialog(
            onDismissRequest = { confirmRestoreAll = false },
            containerColor = CharcoalBase,
            titleContentColor = TextPureWhite,
            textContentColor = TextSilver,
            title = { Text("Restore All Original Assets?") },
            text = {
                Text("This restores every backed-up original asset file to its target game directory and clears all active skin records.")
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
                    text = "Target game edition, Shizuku access, backups, and appearance",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSilver
                )
            }
        }

        if (bannerSlotTop != null) {
            item(key = "ad_banner_settings_1") {
                bannerSlotTop()
            }
        }

        // Target Game Destination Selection
        item {
            GlassCard(accentGlow = false) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Rounded.SportsEsports,
                                contentDescription = null,
                                tint = CrimsonAccent
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Target Game Edition",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPureWhite
                            )
                        }
                        IconButton(
                            onClick = onRefreshGameDestinations,
                            modifier = Modifier.testTag("settings_refresh_games_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "Refresh game destinations",
                                tint = TextSilver
                            )
                        }
                    }

                    Text(
                        text = "Choose which Mobile Legends: Bang Bang installation receives skin packages. You will also confirm the destination before each injection.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSilver
                    )

                    GameTarget.entries.forEach { target ->
                        val destStatus = gameDestinations[target] ?: GameDestinationStatus(target = target)
                        GameDestinationOptionCard(
                            status = destStatus,
                            isSelected = selectedGameTarget == target,
                            onClick = { onSelectGameTarget(target) }
                        )
                    }
                }
            }
        }

        // Storage Access Summary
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

                    Text(
                        text = "Access Method",
                        style = MaterialTheme.typography.labelMedium,
                        color = TextPureWhite
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(StorageMode.SHIZUKU, StorageMode.SAF).forEach { mode ->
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
                                "Active ($resolvedLabel): ${storageState.locationLabel}\nDestination: ${storageState.verifiedDestinationPath}\nGame detected: ${if (storageState.isGameInstalled) "Yes" else "Not detected"}"
                            }
                            is StorageAccessState.NeedsPermission -> storageState.reason
                            is StorageAccessState.Error -> storageState.message
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (storageState is StorageAccessState.Error) AmberWarning else TextSilver
                    )
                }
            }
        }

        // Shizuku Card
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

        // Folder Access Card
        item {
            SafSettingsCard(
                status = safStatus,
                targetGame = selectedGameTarget,
                isActiveMode = storageMode == StorageMode.SAF,
                onGrantFolderAccess = onGrantFolderAccess,
                onTestAccess = onTestSafAccess
            )
        }

        if (bannerSlotMid != null) {
            item(key = "ad_banner_settings_2") {
                bannerSlotMid()
            }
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

        // App Info & Safety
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
                            text = "App Info",
                            style = MaterialTheme.typography.titleMedium,
                            color = TextPureWhite
                        )
                    }
                    Text(
                        text = "bgminject v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n" +
                            "App ID: ${BuildConfig.APPLICATION_ID}\n" +
                            "Selected Target: ${selectedGameTarget.displayName} (${selectedGameTarget.packageName})",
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
                            text = "Cosmetic asset replacement only. bgminject extracts and injects verified skin package folders into the selected Mobile Legends: Bang Bang edition using user-authorized Shizuku or Folder Access permissions, verifies package integrity, and backs up original assets before modifying files.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSilver
                        )
                    }
                }
            }
        }
        if (rewardedAdUiState != null) {
            item(key = "ad_free_status_settings") {
                AdFreeStatusCard(uiState = rewardedAdUiState)
            }
        }

        if (bannerSlotBottom != null) {
            item(key = "ad_banner_settings_3") {
                bannerSlotBottom()
            }
        }
    }
}
