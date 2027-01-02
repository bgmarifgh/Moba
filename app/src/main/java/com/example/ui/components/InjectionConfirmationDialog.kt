package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.model.GameDestinationStatus
import com.example.core.model.GameTarget
import com.example.core.model.Hero
import com.example.core.model.InjectionAdFlowState
import com.example.core.model.RewardedAdUiState
import com.example.core.model.Skin
import com.example.core.model.StorageAccessState
import com.example.core.model.StorageMode
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.CharcoalBase
import com.example.ui.theme.CrimsonAccent
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.ErrorRed
import com.example.ui.theme.GraphiteCard
import com.example.ui.theme.GraphiteElevated
import com.example.ui.theme.HairlineBorder
import com.example.ui.theme.HairlineBorderStrong
import com.example.ui.theme.TextPureWhite
import com.example.ui.theme.TextSilver

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun InjectionConfirmationDialog(
    hero: Hero,
    skin: Skin,
    selectedGame: GameTarget,
    gameDestinations: Map<GameTarget, GameDestinationStatus>,
    storageState: StorageAccessState,
    rewardedAdUiState: RewardedAdUiState? = null,
    bannerSlotTop: (@Composable () -> Unit)? = null,
    bannerSlotMid: (@Composable () -> Unit)? = null,
    bannerSlotBottom: (@Composable () -> Unit)? = null,
    onSelectGame: (GameTarget) -> Unit,
    onRefreshDestinations: () -> Unit,
    onSetupStorageAccess: () -> Unit,
    onConfirmInject: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val selectedDest = gameDestinations[selectedGame] ?: GameDestinationStatus(target = selectedGame)
    val adFlowState = rewardedAdUiState?.injectionAdFlowState ?: InjectionAdFlowState.Idle
    val isAdBusy = adFlowState is InjectionAdFlowState.Loading ||
        adFlowState is InjectionAdFlowState.Showing ||
        adFlowState is InjectionAdFlowState.Verified

    ModalBottomSheet(
        onDismissRequest = {
            if (!isAdBusy) onDismiss()
        },
        sheetState = sheetState,
        containerColor = CharcoalBase,
        contentColor = TextPureWhite,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularHeroPortrait(
                        imageUrl = hero.portraitUrl,
                        heroName = hero.name,
                        size = 44.dp
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Confirm Skin Injection",
                            style = MaterialTheme.typography.titleLarge,
                            color = TextPureWhite
                        )
                        Text(
                            text = "${skin.name} • ${hero.name}",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSilver,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                IconButton(
                    onClick = { if (!isAdBusy) onDismiss() },
                    modifier = Modifier.testTag("confirm_dialog_close")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close",
                        tint = TextSilver
                    )
                }
            }

            // Banner placement 1 (top of injection sheet)
            bannerSlotTop?.invoke()

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Select Target Game Edition",
                    style = MaterialTheme.typography.titleSmall,
                    color = TextPureWhite
                )
                IconButton(
                    onClick = onRefreshDestinations,
                    modifier = Modifier.testTag("refresh_destinations_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "Recheck game destinations",
                        tint = TextSilver
                    )
                }
            }

            GameTarget.entries.forEach { target ->
                val destStatus = gameDestinations[target] ?: GameDestinationStatus(target = target)
                val isSelected = selectedGame == target
                GameDestinationOptionCard(
                    status = destStatus,
                    isSelected = isSelected,
                    onClick = { if (!isAdBusy) onSelectGame(target) }
                )
            }

            // Selected Destination Summary & Verified Path
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(GraphiteElevated.copy(alpha = 0.72f))
                    .border(
                        width = 1.dp,
                        color = if (selectedDest.isAccessible) EmeraldSuccess.copy(alpha = 0.45f) else AmberWarning.copy(alpha = 0.45f),
                        shape = RoundedCornerShape(16.dp)
                    )
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = if (selectedDest.isAccessible) Icons.Rounded.CheckCircle else Icons.Rounded.FolderOpen,
                        contentDescription = null,
                        tint = if (selectedDest.isAccessible) EmeraldSuccess else AmberWarning,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = if (selectedDest.isAccessible) {
                            "Verified Destination Ready"
                        } else {
                            "Destination Not Ready"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        color = TextPureWhite
                    )
                }
                Text(
                    text = "Package: ${selectedGame.packageName}",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextPureWhite
                )
                Text(
                    text = "Path: ${selectedDest.verifiedAssetsPath ?: "Unavailable until game folder is detected"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSilver
                )
                if (!selectedDest.isAccessible) {
                    Text(
                        text = selectedDest.statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = AmberWarning
                    )
                }
            }

            // Banner placement 2 (middle of injection sheet)
            bannerSlotMid?.invoke()

            if (!selectedDest.isAccessible) {
                OutlinedButton(
                    onClick = {
                        onDismiss()
                        onSetupStorageAccess()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("confirm_setup_access_button"),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, CrimsonAccent),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPureWhite)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Security,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (storageState.activeMode == StorageMode.SHIZUKU) {
                            "Configure Shizuku Access"
                        } else {
                            "Grant Folder Access"
                        }
                    )
                }
            }

            if (rewardedAdUiState != null) {
                MandatoryRewardNoticeCard(
                    uiState = rewardedAdUiState,
                    onRetry = onConfirmInject
                )
            }

            // Banner placement 3 (above action buttons)
            bannerSlotBottom?.invoke()

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    enabled = !isAdBusy,
                    modifier = Modifier
                        .weight(0.85f)
                        .height(50.dp)
                        .testTag("cancel_confirm_inject_button"),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, HairlineBorderStrong),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPureWhite)
                ) {
                    Text("Cancel", maxLines = 1)
                }

                // Single primary injection action: INJECT (gates behind mandatory rewarded video when no exemption is active)
                if (isAdBusy) {
                    Button(
                        onClick = {},
                        enabled = false,
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            disabledContainerColor = CrimsonAccent.copy(alpha = 0.55f),
                            disabledContentColor = TextPureWhite
                        ),
                        modifier = Modifier
                            .weight(1.75f)
                            .height(50.dp)
                            .testTag("confirm_inject_button")
                    ) {
                        CircularProgressIndicator(
                            color = TextPureWhite,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (adFlowState is InjectionAdFlowState.Loading) "Loading Ad…" else "INJECT",
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                } else {
                    CrimsonPrimaryButton(
                        text = "INJECT",
                        icon = Icons.Rounded.Bolt,
                        enabled = selectedDest.isAccessible && skin.isAvailableToInstall,
                        onClick = onConfirmInject,
                        modifier = Modifier
                            .weight(1.75f)
                            .testTag("confirm_inject_button")
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GameDestinationOptionCard(
    status: GameDestinationStatus,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val target = status.target
    val borderColor = if (isSelected) CrimsonAccent else HairlineBorder
    val bgColor = if (isSelected) GraphiteCard else GraphiteElevated.copy(alpha = 0.45f)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(bgColor)
            .border(if (isSelected) 1.5.dp else 1.dp, borderColor, RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(14.dp)
            .testTag("game_target_option_${target.raw}"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = Icons.Rounded.SportsEsports,
                    contentDescription = null,
                    tint = if (isSelected) CrimsonAccent else TextSilver,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column {
                    Text(
                        text = target.displayName,
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                        ),
                        color = TextPureWhite
                    )
                    Text(
                        text = target.packageName,
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSilver
                    )
                }
            }
            if (isSelected) {
                StatusBadge(
                    text = "SELECTED",
                    containerColor = CrimsonAccent,
                    contentColor = TextPureWhite
                )
            }
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            StatusBadge(
                text = if (status.isInstalled) "Installed" else "Not Installed",
                containerColor = if (status.isInstalled) EmeraldSuccess else ErrorRed,
                contentColor = if (status.isInstalled) EmeraldSuccess else ErrorRed
            )
            StatusBadge(
                text = if (status.isAccessible) "Accessible" else "Inaccessible",
                containerColor = if (status.isAccessible) EmeraldSuccess else AmberWarning,
                contentColor = if (status.isAccessible) EmeraldSuccess else AmberWarning
            )
        }

        Text(
            text = status.verifiedAssetsPath ?: if (target == GameTarget.MOBILE) {
                "Detected dynamically once Shizuku verifies com.mobile.legends"
            } else {
                target.fixedAssetsPath.orEmpty()
            },
            style = MaterialTheme.typography.labelSmall,
            color = TextSilver,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}
