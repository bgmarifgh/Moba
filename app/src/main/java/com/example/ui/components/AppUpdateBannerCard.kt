package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.core.model.AppUpdateBanner
import com.example.ui.theme.CrimsonAccent
import com.example.ui.theme.GraphiteElevated
import com.example.ui.theme.HairlineBorderStrong
import com.example.ui.theme.TextPureWhite
import com.example.ui.theme.TextSilver

@Composable
fun AppUpdateBannerCard(
    banner: AppUpdateBanner?,
    onOpenActionUrl: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    if (banner == null || !banner.shouldDisplay) return

    val imageUrl = banner.imageUrl?.trim().takeIf { !it.isNullOrEmpty() }
    var imageFailed by remember(imageUrl) { mutableStateOf(false) }
    val validActionUrl = banner.actionUrl?.takeIf { banner.hasValidHttpsActionUrl }

    GlassCard(
        modifier = modifier
            .fillMaxWidth()
            .testTag("app_update_banner"),
        accentGlow = true,
        onClick = validActionUrl?.let { url -> { onOpenActionUrl(url) } },
        contentPadding = PaddingValues(14.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (imageUrl != null && !imageFailed) {
                AsyncImage(
                    model = imageUrl,
                    contentDescription = banner.title.ifBlank { "App update banner" },
                    contentScale = ContentScale.Crop,
                    onError = { imageFailed = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(148.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(GraphiteElevated)
                        .border(1.dp, HairlineBorderStrong, RoundedCornerShape(14.dp))
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (imageUrl == null || imageFailed) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(CrimsonAccent.copy(alpha = 0.16f))
                            .border(1.dp, CrimsonAccent.copy(alpha = 0.4f), RoundedCornerShape(12.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SystemUpdate,
                            contentDescription = null,
                            tint = CrimsonAccent,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (banner.title.isNotBlank()) {
                        Text(
                            text = banner.title,
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                            color = TextPureWhite,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (banner.message.isNotBlank()) {
                        Text(
                            text = banner.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSilver,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            if (validActionUrl != null) {
                Row(
                    modifier = Modifier
                        .align(Alignment.End)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(CrimsonAccent)
                        .clickable { onOpenActionUrl(validActionUrl) }
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .testTag("app_update_banner_action"),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = banner.effectiveActionLabel,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = TextPureWhite,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                        contentDescription = null,
                        tint = TextPureWhite,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}
