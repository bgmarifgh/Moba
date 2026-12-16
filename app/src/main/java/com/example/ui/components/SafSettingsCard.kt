package com.example.ui.components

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.WarningAmber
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
import com.example.core.model.GameTarget
import com.example.core.model.SafBackendStatus
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.CrimsonAccent
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.ErrorRed
import com.example.ui.theme.GraphiteElevated
import com.example.ui.theme.HairlineBorderStrong
import com.example.ui.theme.TextPureWhite
import com.example.ui.theme.TextSilver

@Composable
fun SafSettingsCard(
    status: SafBackendStatus,
    targetGame: GameTarget,
    isActiveMode: Boolean,
    onGrantFolderAccess: () -> Unit,
    onTestAccess: () -> Unit,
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
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Icon(
                        imageVector = Icons.Rounded.FolderOpen,
                        contentDescription = null,
                        tint = CrimsonAccent
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Folder Access (Alternative)",
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPureWhite
                    )
                }
                val (badgeText, badgeColor) = when {
                    status.isFullyReady -> "READY" to EmeraldSuccess
                    !status.persistedUri.isNullOrBlank() -> "BLOCKED" to ErrorRed
                    else -> "REQUIRED" to AmberWarning
                }
                StatusBadge(
                    text = badgeText,
                    containerColor = badgeColor,
                    contentColor = badgeColor
                )
            }

            if (status.scopedStorageRestricted && !status.isFullyReady) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(AmberWarning.copy(alpha = 0.12f))
                        .border(1.dp, AmberWarning.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                        .padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = AmberWarning,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "Android 11+ restricts folder selection inside Android/data/${targetGame.packageName}/ on many devices. Use Shizuku above if folder picking is blocked.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextPureWhite
                    )
                }
            }

            Text(
                text = "Current folder (${targetGame.shortLabel}): ${status.locationLabel ?: "None selected"}",
                style = MaterialTheme.typography.labelSmall,
                color = TextSilver
            )

            val report = status.diagnosticReport
            if (report != null) {
                DiagnosticsChecklistPanel(report = report)
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(GraphiteElevated.copy(alpha = 0.6f))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    StorageCheckRow(
                        label = "Persisted folder permission",
                        ok = !status.persistedUri.isNullOrBlank(),
                        okText = "Granted",
                        failText = "Not Granted"
                    )
                    StorageCheckRow(
                        label = "Direct folder access",
                        ok = status.directLegacyAvailable,
                        okText = "Detected",
                        failText = "Restricted / Missing"
                    )
                }
            }

            Text(
                text = status.diagnosticMessage,
                style = MaterialTheme.typography.bodySmall,
                color = TextSilver
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CrimsonPrimaryButton(
                    text = if (status.persistedUri.isNullOrBlank()) "Grant Folder" else "Change Folder",
                    icon = Icons.Rounded.FolderOpen,
                    onClick = onGrantFolderAccess,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("settings_grant_storage_button")
                )
                OutlinedButton(
                    onClick = onTestAccess,
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                        .testTag("settings_saf_test_access_button"),
                    shape = RoundedCornerShape(16.dp),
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
            }
        }
    }
}
