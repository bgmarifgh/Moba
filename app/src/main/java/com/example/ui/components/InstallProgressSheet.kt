package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.model.InstallFailureDiagnostics
import com.example.core.model.InstallPhase
import com.example.core.model.InstallProgressState
import com.example.core.model.RecommendedBackendAction
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.CharcoalBase
import com.example.ui.theme.CrimsonAccent
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.ErrorRed
import com.example.ui.theme.GraphiteElevated
import com.example.ui.theme.HairlineBorderStrong
import com.example.ui.theme.TextPureWhite
import com.example.ui.theme.TextSilver

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun InstallProgressSheet(
    state: InstallProgressState,
    onDismiss: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onGrantFolderAccess: () -> Unit,
    onFailureAction: (RecommendedBackendAction) -> Unit = { onGrantFolderAccess() }
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val animatedProgress by animateFloatAsState(
        targetValue = state.installFraction,
        label = "installProgress"
    )

    ModalBottomSheet(
        onDismissRequest = {
            if (!state.isRunning) onDismiss()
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
                .padding(bottom = 24.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = state.skinName.ifBlank { "Package Installer" },
                        style = MaterialTheme.typography.titleLarge,
                        color = TextPureWhite,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val backendSuffix = state.activeBackend?.let { " • ${it.label}" } ?: ""
                    Text(
                        text = "${state.heroName} • v${state.packageVersion} • ${state.targetGame.shortLabel}$backendSuffix",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSilver
                    )
                }
                if (!state.isRunning) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("install_sheet_close")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Close",
                            tint = TextSilver
                        )
                    }
                }
            }

            if (state.targetAssetsPath.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Destination (${state.targetGame.packageName}): ${state.targetAssetsPath}",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSilver,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            GlassCard(
                modifier = Modifier.fillMaxWidth(),
                accentGlow = state.isRunning || state.phase == InstallPhase.COMPLETED
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        val (icon, tint) = when (state.phase) {
                            InstallPhase.COMPLETED -> Icons.Rounded.CheckCircle to EmeraldSuccess
                            InstallPhase.FAILED -> Icons.Rounded.ErrorOutline to ErrorRed
                            InstallPhase.CANCELLED -> Icons.Rounded.ErrorOutline to AmberWarning
                            else -> Icons.Rounded.Security to CrimsonAccent
                        }
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(tint.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = tint,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = phaseTitle(state.phase),
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPureWhite
                            )
                            Text(
                                text = state.statusDetail,
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSilver
                            )
                        }

                        if (state.isRunning) {
                            Text(
                                text = "${(animatedProgress * 100).toInt()}%",
                                style = MaterialTheme.typography.labelLarge,
                                color = CrimsonAccent
                            )
                        }
                    }

                    if (state.isRunning || state.phase == InstallPhase.COMPLETED) {
                        Spacer(modifier = Modifier.height(14.dp))
                        LinearProgressIndicator(
                            progress = { animatedProgress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(7.dp)
                                .clip(CircleShape),
                            color = if (state.phase == InstallPhase.COMPLETED) EmeraldSuccess else CrimsonAccent,
                            trackColor = GraphiteElevated
                        )
                    }

                    if (state.totalBytes > 0L && state.phase == InstallPhase.DOWNLOADING) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Downloaded: ${formatFileSize(state.downloadedBytes)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSilver
                            )
                            Text(
                                text = "Size: ${formatFileSize(state.totalBytes)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSilver
                            )
                        }
                    }

                    AnimatedVisibility(visible = state.detectedFolders.isNotEmpty()) {
                        Column(
                            modifier = Modifier.padding(top = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "Detected Archive Folders",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSilver
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                state.detectedFolders.sorted().forEach { folder ->
                                    StatusBadge(
                                        text = "$folder ✓",
                                        containerColor = EmeraldSuccess,
                                        contentColor = EmeraldSuccess
                                    )
                                }
                            }
                        }
                    }

                    if (state.phase == InstallPhase.COMPLETED) {
                        Spacer(modifier = Modifier.height(12.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            StatusBadge(
                                text = "Verified: ${state.verifiedCount}/${state.expectedTotalFiles.coerceAtLeast(state.copiedCount)}",
                                containerColor = EmeraldSuccess,
                                contentColor = EmeraldSuccess
                            )
                            StatusBadge(
                                text = "Copied: ${state.copiedCount}",
                                containerColor = EmeraldSuccess,
                                contentColor = EmeraldSuccess
                            )
                            StatusBadge(
                                text = "Skipped: ${state.skippedCount}",
                                containerColor = TextSilver,
                                contentColor = TextSilver
                            )
                            StatusBadge(
                                text = "Failed: ${state.failedCount}",
                                containerColor = if (state.failedCount > 0) ErrorRed else EmeraldSuccess,
                                contentColor = if (state.failedCount > 0) ErrorRed else EmeraldSuccess
                            )
                        }
                        state.phaseTimings?.let { timings ->
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = timings.toCompactSummary(),
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSilver
                            )
                        }
                    }

                    val failureDiag = state.failureDiagnostics
                    if (failureDiag != null && state.phase == InstallPhase.FAILED) {
                        Spacer(modifier = Modifier.height(12.dp))
                        FailureDiagnosticsBlock(diagnostics = failureDiag)
                    } else if (!state.errorMessage.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(ErrorRed.copy(alpha = 0.12f))
                                .border(1.dp, ErrorRed.copy(alpha = 0.3f), RoundedCornerShape(12.dp))
                                .padding(12.dp)
                        ) {
                            Text(
                                text = state.errorMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = TextPureWhite
                            )
                        }
                    }

                    if (state.phase == InstallPhase.FAILED && state.failedFiles.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(ErrorRed.copy(alpha = 0.08f))
                                .border(1.dp, ErrorRed.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "Failed files (${state.failedFiles.size})",
                                style = MaterialTheme.typography.labelSmall,
                                color = ErrorRed
                            )
                            state.failedFiles.take(8).forEach { ff ->
                                Text(
                                    text = "• ${ff.relativePath}: ${ff.reason}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSilver
                                )
                            }
                            if (state.failedFiles.size > 8) {
                                Text(
                                    text = "… and ${state.failedFiles.size - 8} more",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextSilver
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            when {
                state.isRunning -> {
                    OutlinedButton(
                        onClick = onCancel,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .testTag("cancel_install_button"),
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, HairlineBorderStrong),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPureWhite)
                    ) {
                        Text(
                            text = "Cancel Injection",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }

                state.phase == InstallPhase.FAILED || state.phase == InstallPhase.CANCELLED -> {
                    val diag = state.failureDiagnostics
                    val action = diag?.recommendedAction ?: RecommendedBackendAction.NONE
                    val actionLabel = when (action) {
                        RecommendedBackendAction.RECONNECT_SHIZUKU -> "Reconnect Shizuku"
                        RecommendedBackendAction.AUTHORIZE_SHIZUKU -> "Authorize Shizuku"
                        RecommendedBackendAction.GRANT_SAF -> "Grant Access"
                        RecommendedBackendAction.OPEN_SETTINGS -> "Storage Settings"
                        RecommendedBackendAction.NONE -> null
                    }
                    val canRetry = diag?.canRetry ?: true
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        if (actionLabel != null) {
                            OutlinedButton(
                                onClick = { onFailureAction(action) },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(50.dp)
                                    .testTag("grant_access_from_sheet"),
                                shape = RoundedCornerShape(16.dp),
                                border = BorderStroke(1.dp, CrimsonAccent),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPureWhite)
                            ) {
                                Icon(
                                    imageVector = if (action == RecommendedBackendAction.GRANT_SAF) {
                                        Icons.Rounded.FolderOpen
                                    } else {
                                        Icons.Rounded.Build
                                    },
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = actionLabel,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (canRetry) {
                            CrimsonPrimaryButton(
                                text = "Retry",
                                icon = Icons.Rounded.Refresh,
                                onClick = onRetry,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("retry_install_button")
                            )
                        } else {
                            CrimsonPrimaryButton(
                                text = "Close",
                                onClick = onDismiss,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("close_failed_install_button")
                            )
                        }
                    }
                }

                state.phase == InstallPhase.COMPLETED &&
                    state.failedCount == 0 &&
                    state.expectedTotalFiles > 0 &&
                    state.verifiedCount == state.expectedTotalFiles -> {
                    CrimsonPrimaryButton(
                        text = "Done",
                        onClick = onDismiss,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("done_install_button")
                    )
                }

                else -> {
                    CrimsonPrimaryButton(
                        text = "Close",
                        onClick = onDismiss,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("close_install_button")
                    )
                }
            }
        }
    }
}

@Composable
private fun FailureDiagnosticsBlock(diagnostics: InstallFailureDiagnostics) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(ErrorRed.copy(alpha = 0.11f))
            .border(1.dp, ErrorRed.copy(alpha = 0.32f), RoundedCornerShape(14.dp))
            .padding(12.dp)
            .testTag("install_failure_diagnostics"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = diagnostics.title,
            style = MaterialTheme.typography.titleSmall,
            color = TextPureWhite
        )
        Text(
            text = diagnostics.whatHappened,
            style = MaterialTheme.typography.bodySmall,
            color = TextPureWhite
        )
        Text(
            text = "Failed step: ${diagnostics.failedStep}\nGame files: ${diagnostics.gameFilesModified}\nDownloaded ZIP: ${if (diagnostics.zipPreservedInCache) "Preserved safely in cache for instant retry" else "Not cached yet"}",
            style = MaterialTheme.typography.labelSmall,
            color = AmberWarning
        )
        if (diagnostics.possibleCauses.isNotEmpty()) {
            Text(
                text = "Possible reasons:\n" + diagnostics.possibleCauses.joinToString("\n") { "• $it" },
                style = MaterialTheme.typography.bodySmall,
                color = TextSilver
            )
        }
        if (diagnostics.nextSteps.isNotEmpty()) {
            Text(
                text = "Next steps:\n" + diagnostics.nextSteps.joinToString("\n") { "→ $it" },
                style = MaterialTheme.typography.bodySmall,
                color = TextPureWhite
            )
        }
    }
}

private fun phaseTitle(phase: InstallPhase): String = when (phase) {
    InstallPhase.IDLE -> "Ready"
    InstallPhase.VERIFYING_PACKAGE -> "Checking Target & Package"
    InstallPhase.AUTHORIZING_DOWNLOAD -> "Preparing Package Download"
    InstallPhase.DOWNLOADING -> "Downloading Skin Package"
    InstallPhase.VERIFYING_CHECKSUM -> "Verifying Package Integrity"
    InstallPhase.VALIDATING_ZIP -> "Inspecting Archive Contents"
    InstallPhase.BACKING_UP -> "Backing Up Original Assets"
    InstallPhase.EXTRACTING -> "Injecting Skin Assets"
    InstallPhase.VERIFYING_FILES -> "Verifying Target Files"
    InstallPhase.COMPLETED -> "Skin Injected & Verified"
    InstallPhase.FAILED -> "Injection Failed"
    InstallPhase.CANCELLED -> "Injection Cancelled"
}
