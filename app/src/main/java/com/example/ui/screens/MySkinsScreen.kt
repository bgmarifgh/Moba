package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.data.local.BackupFileEntity
import com.example.data.local.InstalledSkinEntity
import com.example.ui.components.EmptyStatePanel
import com.example.ui.components.GlassCard
import com.example.ui.components.StatusBadge
import com.example.ui.components.formatFileSize
import com.example.ui.theme.CharcoalBase
import com.example.ui.theme.CrimsonAccent
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.GraphiteElevated
import com.example.ui.theme.HairlineBorderStrong
import com.example.ui.theme.TextPureWhite
import com.example.ui.theme.TextSilver
import java.text.DateFormat
import java.util.Date

@Composable
fun MySkinsScreen(
    installedSkins: List<InstalledSkinEntity>,
    backups: List<BackupFileEntity>,
    backupSizeBytes: Long,
    onRestoreSkin: (InstalledSkinEntity) -> Unit,
    onOpenHero: (String) -> Unit,
    onBrowseHeroes: () -> Unit,
    bannerSlotTop: (@Composable () -> Unit)? = null,
    bannerSlotMid: (@Composable () -> Unit)? = null,
    bannerSlotBottom: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var pendingRestore by remember { mutableStateOf<InstalledSkinEntity?>(null) }

    if (pendingRestore != null) {
        val target = pendingRestore!!
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            containerColor = CharcoalBase,
            titleContentColor = TextPureWhite,
            textContentColor = TextSilver,
            title = { Text("Restore Original Assets?") },
            text = {
                Text(
                    "Remove ${target.skinName} (${target.heroName}) and restore the original backed-up files? Unrelated game files will not be touched."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingRestore = null
                        onRestoreSkin(target)
                    }
                ) {
                    Text("Restore", color = CrimsonAccent)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRestore = null }) {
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
                    text = "My Skins",
                    style = MaterialTheme.typography.headlineMedium,
                    color = TextPureWhite
                )
                Text(
                    text = "Active modifications and original asset backups",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSilver
                )
            }
        }

        if (bannerSlotTop != null) {
            item(key = "ad_banner_my_skins_1") {
                bannerSlotTop()
            }
        }

        // Backup & Active Summary Card
        item {
            GlassCard(accentGlow = installedSkins.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text(
                            text = "${installedSkins.size}",
                            style = MaterialTheme.typography.headlineSmall,
                            color = TextPureWhite
                        )
                        Text(
                            text = "Installed Skins",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSilver
                        )
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "${backups.size}",
                            style = MaterialTheme.typography.headlineSmall,
                            color = TextPureWhite
                        )
                        Text(
                            text = "Backed Up Files",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSilver
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = formatFileSize(backupSizeBytes),
                            style = MaterialTheme.typography.headlineSmall,
                            color = CrimsonAccent
                        )
                        Text(
                            text = "Backup Storage",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSilver
                        )
                    }
                }
            }
        }

        if (bannerSlotMid != null) {
            item(key = "ad_banner_my_skins_2") {
                bannerSlotMid()
            }
        }

        if (installedSkins.isEmpty()) {
            item {
                EmptyStatePanel(
                    icon = Icons.Rounded.Layers,
                    title = "No Skins Installed",
                    message = "Select a hero and tap INJECT on any compatible skin to install it cleanly with automatic original backups.",
                    actionLabel = "Browse Heroes",
                    onActionClick = onBrowseHeroes
                )
            }
        } else {
            items(installedSkins, key = { "${it.targetPackage}_${it.skinId}" }) { item ->
                val dateText = remember(item.installedAtMillis) {
                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                        .format(Date(item.installedAtMillis))
                }
                val gameEdition = com.example.core.model.GameTarget.fromPackage(item.targetPackage)
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onOpenHero(item.heroId) }
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(64.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(GraphiteElevated)
                            ) {
                                if (!item.skinArtworkUrl.isNullOrBlank()) {
                                    AsyncImage(
                                        model = item.skinArtworkUrl,
                                        contentDescription = item.skinName,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.skinName,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = TextPureWhite,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${item.heroName} • v${item.packageVersion} • ${gameEdition.shortLabel}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSilver
                                )
                                Text(
                                    text = "Installed $dateText",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextSilver
                                )
                            }
                            StatusBadge(
                                text = item.status,
                                containerColor = EmeraldSuccess,
                                contentColor = EmeraldSuccess
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${item.fileCount} files (${formatFileSize(item.totalInstalledBytes)}) • ${item.includedFolders}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSilver,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            OutlinedButton(
                                onClick = { pendingRestore = item },
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, HairlineBorderStrong),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPureWhite),
                                modifier = Modifier.testTag("my_skins_restore_${item.skinId}")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Restore,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Remove / Restore")
                            }
                        }
                    }
                }
            }
        }

        if (bannerSlotBottom != null) {
            item(key = "ad_banner_my_skins_3") {
                bannerSlotBottom()
            }
        }
    }
}
