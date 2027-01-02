package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.History
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.example.data.local.InstallationHistoryEntity
import com.example.ui.components.EmptyStatePanel
import com.example.ui.components.GlassCard
import com.example.ui.components.StatusBadge
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.ErrorRed
import com.example.ui.theme.TextPureWhite
import com.example.ui.theme.TextSilver
import java.text.DateFormat
import java.util.Date

@Composable
fun HistoryScreen(
    historyItems: List<InstallationHistoryEntity>,
    bannerSlotTop: (@Composable () -> Unit)? = null,
    bannerSlotMid: (@Composable () -> Unit)? = null,
    bannerSlotBottom: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    androidx.compose.runtime.LaunchedEffect(Unit) {
        com.example.core.analytics.AnalyticsManager.trackHistoryViewed()
    }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 110.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column {
                Text(
                    text = "Installation History",
                    style = MaterialTheme.typography.headlineMedium,
                    color = TextPureWhite
                )
                Text(
                    text = "Verified installation, restore, and failure logs",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSilver
                )
            }
        }

        if (bannerSlotTop != null) {
            item(key = "ad_banner_history_1") {
                bannerSlotTop()
            }
        }

        if (historyItems.isEmpty()) {
            item {
                EmptyStatePanel(
                    icon = Icons.Rounded.History,
                    title = "No Installation Events Yet",
                    message = "All skin injections, cancellations, failures, and restores will appear here with timestamps and package versions."
                )
            }
            if (bannerSlotMid != null) {
                item(key = "ad_banner_history_2") {
                    bannerSlotMid()
                }
            }
        } else {
            val midIndex = (historyItems.size / 2).coerceAtLeast(1)
            historyItems.forEachIndexed { index, item ->
                if (index == midIndex && bannerSlotMid != null) {
                    item(key = "ad_banner_history_2") {
                        bannerSlotMid()
                    }
                }
                item(key = item.localId) {
                    val formattedDate = remember(item.installedAtMillis) {
                        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                            .format(Date(item.installedAtMillis))
                    }
                    val badgeColor = when (item.result.lowercase()) {
                        "success" -> EmeraldSuccess
                        "restored" -> TextSilver
                        "cancelled" -> AmberWarning
                        else -> ErrorRed
                    }

                    GlassCard(modifier = Modifier.fillMaxWidth()) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.skinName,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = TextPureWhite
                                    )
                                    val gameEdition = com.example.core.model.GameTarget.fromPackage(item.targetPackage)
                                    Text(
                                        text = "${item.heroName} • v${item.packageVersion} • ${gameEdition.shortLabel}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TextSilver
                                    )
                                }
                                StatusBadge(
                                    text = item.result.uppercase(),
                                    containerColor = badgeColor,
                                    contentColor = badgeColor
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = formattedDate,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextSilver
                                )
                                Text(
                                    text = if (item.syncedToSupabase) "Recorded" else "Saved on device",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (item.syncedToSupabase) EmeraldSuccess else TextSilver
                                )
                            }

                            if (!item.errorDetails.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(2.dp))
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(ErrorRed.copy(alpha = 0.1f))
                                        .border(1.dp, ErrorRed.copy(alpha = 0.25f), RoundedCornerShape(10.dp))
                                        .padding(10.dp)
                                ) {
                                    Text(
                                        text = item.errorDetails,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TextPureWhite
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (historyItems.size == 1 && bannerSlotMid != null) {
                item(key = "ad_banner_history_2") {
                    bannerSlotMid()
                }
            }
        }

        if (bannerSlotBottom != null) {
            item(key = "ad_banner_history_3") {
                bannerSlotBottom()
            }
        }
    }
}
