package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.LayersClear
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.core.model.CompatibilityStatus
import com.example.core.model.Hero
import com.example.core.model.Skin
import com.example.core.model.SkinPackageStatus
import com.example.core.model.StorageAccessState
import com.example.data.local.InstalledSkinEntity
import com.example.ui.components.CircularHeroPortrait
import com.example.ui.components.CrimsonPrimaryButton
import com.example.ui.components.EmptyStatePanel
import com.example.ui.components.GlassCard
import com.example.ui.components.StatusBadge
import com.example.ui.components.formatFileSize
import com.example.ui.components.rarityColor
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.CharcoalBase
import com.example.ui.theme.CrimsonAccent
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.ErrorRed
import com.example.ui.theme.GraphiteElevated
import com.example.ui.theme.HairlineBorderStrong
import com.example.ui.theme.ObsidianBlack
import com.example.ui.theme.TextPureWhite
import com.example.ui.theme.TextSilver

@Composable
fun HeroDetailScreen(
    hero: Hero?,
    skins: List<Skin>,
    installedMap: Map<String, InstalledSkinEntity>,
    storageState: StorageAccessState,
    onBack: () -> Unit,
    onInjectSkin: (Hero, Skin) -> Unit,
    onRestoreSkin: (InstalledSkinEntity) -> Unit,
    onGrantStorageAccess: () -> Unit,
    bannerSlotTop: (@Composable () -> Unit)? = null,
    bannerSlotMid: (@Composable () -> Unit)? = null,
    bannerSlotBottom: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    androidx.compose.runtime.LaunchedEffect(hero?.id) {
        hero?.let {
            com.example.core.analytics.AnalyticsManager.trackSkinListViewed(it.id)
            com.example.core.analytics.AnalyticsManager.trackHeroSelected(it.id, it.name)
        }
    }
    if (hero == null) {
        Column(
            modifier = modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(16.dp)
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back",
                    tint = TextPureWhite
                )
            }
            Spacer(modifier = Modifier.height(16.dp))
            bannerSlotTop?.invoke()
            Spacer(modifier = Modifier.height(16.dp))
            EmptyStatePanel(
                icon = Icons.Rounded.LayersClear,
                title = "Hero Unavailable",
                message = "This hero is no longer published in the catalogue."
            )
            Spacer(modifier = Modifier.height(16.dp))
            bannerSlotMid?.invoke()
            Spacer(modifier = Modifier.height(16.dp))
            bannerSlotBottom?.invoke()
        }
        return
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 110.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Hero Splash Artwork Header with Circular Portrait
        item {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(228.dp)
                    .background(GraphiteElevated)
            ) {
                if (!hero.splashUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = hero.splashUrl,
                        contentDescription = "${hero.name} splash artwork",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    ObsidianBlack.copy(alpha = 0.35f),
                                    CharcoalBase.copy(alpha = 0.72f),
                                    ObsidianBlack.copy(alpha = 0.96f)
                                )
                            )
                        )
                )

                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .statusBarsPadding()
                        .padding(14.dp)
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(CharcoalBase.copy(alpha = 0.72f))
                        .border(1.dp, HairlineBorderStrong, CircleShape)
                        .testTag("hero_detail_back")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        tint = TextPureWhite
                    )
                }

                Row(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    CircularHeroPortrait(
                        imageUrl = hero.portraitUrl,
                        heroName = hero.name,
                        size = 76.dp,
                        borderWidth = 2.dp,
                        borderColor = CrimsonAccent.copy(alpha = 0.65f)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            hero.roles.forEach { role ->
                                StatusBadge(
                                    text = role.label.uppercase(),
                                    containerColor = CrimsonAccent,
                                    contentColor = TextPureWhite
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = hero.name,
                            style = MaterialTheme.typography.headlineLarge,
                            color = TextPureWhite,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (!hero.title.isNullOrBlank()) {
                            Text(
                                text = hero.title,
                                style = MaterialTheme.typography.bodyMedium,
                                color = TextSilver,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        // Banner placement 1 (below hero splash)
        if (bannerSlotTop != null) {
            item(key = "ad_banner_injection_1") {
                Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                    bannerSlotTop()
                }
            }
        }

        // Storage permission inline reminder if needed
        if (storageState !is StorageAccessState.Granted) {
            item {
                GlassCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    accentGlow = true
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.WarningAmber,
                            contentDescription = null,
                            tint = AmberWarning
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            val bannerTitle = when (storageState.activeMode) {
                                com.example.core.model.StorageMode.SHIZUKU -> "Shizuku Access Needed Before Injection"
                                com.example.core.model.StorageMode.SAF -> "Folder Access Needed Before Injection"
                            }
                            Text(
                                text = bannerTitle,
                                style = MaterialTheme.typography.titleSmall,
                                color = TextPureWhite
                            )
                            Text(
                                text = when (storageState) {
                                    is StorageAccessState.Error -> storageState.message
                                    is StorageAccessState.NeedsPermission -> storageState.reason
                                    is StorageAccessState.Granted -> ""
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSilver
                            )
                        }
                        OutlinedButton(
                            onClick = onGrantStorageAccess,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, CrimsonAccent),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPureWhite),
                            modifier = Modifier.testTag("hero_detail_grant_storage")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.FolderOpen,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                if (storageState.activeMode == com.example.core.model.StorageMode.SAF) {
                                    "Grant"
                                } else {
                                    "Setup"
                                }
                            )
                        }
                    }
                }
            }
        }

        item {
            Text(
                text = "Available Skins (${skins.size})",
                style = MaterialTheme.typography.titleLarge,
                color = TextPureWhite,
                modifier = Modifier.padding(horizontal = 16.dp)
            )
        }

        // Banner placement 2 (between header and skin cards)
        if (bannerSlotMid != null) {
            item(key = "ad_banner_injection_2") {
                Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                    bannerSlotMid()
                }
            }
        }

        if (skins.isEmpty()) {
            item {
                Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                    EmptyStatePanel(
                        icon = Icons.Rounded.LayersClear,
                        title = "No Published Skins",
                        message = "No published skins are available for ${hero.name} right now."
                    )
                }
            }
        } else {
            items(skins, key = { it.id }) { skin ->
                val installedEntity = installedMap[skin.id]
                SkinGalleryCard(
                    hero = hero,
                    skin = skin,
                    installedEntity = installedEntity,
                    onInject = { onInjectSkin(hero, skin) },
                    onRestore = { installedEntity?.let(onRestoreSkin) },
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            }
        }

        if (bannerSlotBottom != null) {
            item(key = "ad_banner_injection_3") {
                Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                    bannerSlotBottom()
                }
            }
        }
    }
}

@Composable
private fun SkinGalleryCard(
    hero: Hero,
    skin: Skin,
    installedEntity: InstalledSkinEntity?,
    onInject: () -> Unit,
    onRestore: () -> Unit,
    modifier: Modifier = Modifier
) {
    val pkg = skin.activePackage
    val isInstalled = installedEntity != null && installedEntity.status == "ACTIVE"

    GlassCard(
        modifier = modifier.fillMaxWidth(),
        accentGlow = isInstalled
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 112.dp, height = 84.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(GraphiteElevated)
                ) {
                    if (!skin.artworkUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = skin.artworkUrl,
                            contentDescription = skin.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = skin.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPureWhite,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StatusBadge(
                            text = skin.rarity.uppercase(),
                            containerColor = rarityColor(skin.rarity),
                            contentColor = TextPureWhite
                        )
                        if (isInstalled) {
                            StatusBadge(
                                text = "INSTALLED",
                                containerColor = EmeraldSuccess,
                                contentColor = EmeraldSuccess
                            )
                        } else if (skin.isAvailableToInstall) {
                            StatusBadge(
                                text = "AVAILABLE",
                                containerColor = CrimsonAccent,
                                contentColor = TextPureWhite
                            )
                        } else {
                            val badgeText = when (skin.packageStatus) {
                                SkinPackageStatus.PENDING_SYNC -> "PENDING SYNC"
                                SkinPackageStatus.VERIFICATION_FAILED -> "CHECK FAILED"
                                else -> "UNAVAILABLE"
                            }
                            val badgeColor = when (skin.packageStatus) {
                                SkinPackageStatus.PENDING_SYNC -> AmberWarning
                                SkinPackageStatus.VERIFICATION_FAILED -> ErrorRed
                                else -> ErrorRed
                            }
                            StatusBadge(
                                text = badgeText,
                                containerColor = badgeColor,
                                contentColor = badgeColor
                            )
                        }
                    }

                    if (pkg != null) {
                        Text(
                            text = "v${pkg.version} • ${formatFileSize(pkg.fileSize)}" +
                                (pkg.gameVersion?.let { " • Game $it" } ?: ""),
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSilver
                        )
                    } else if (!skin.hasPackage || skin.packageStatus == SkinPackageStatus.NO_PACKAGE) {
                        Text(
                            text = "No published package available",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSilver
                        )
                    } else {
                        Text(
                            text = skin.packageStatus.label,
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSilver
                        )
                    }
                }
            }

            if (pkg != null && !skin.isAvailableToInstall) {
                val reason = when (skin.packageStatus) {
                    SkinPackageStatus.PENDING_SYNC ->
                        "Package sync is in progress. It will be installable once verified in storage."
                    SkinPackageStatus.VERIFICATION_FAILED ->
                        pkg.lastError?.takeIf { it.isNotBlank() }
                            ?: "Package verification failed and cannot be installed yet."
                    else -> when {
                        pkg.compatibilityStatus != CompatibilityStatus.COMPATIBLE ->
                            "Package marked ${pkg.compatibilityStatus.label.lowercase()} for current game version."
                        else -> "Package is not currently downloadable for installation."
                    }
                }
                Text(
                    text = reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = AmberWarning
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isInstalled) {
                    OutlinedButton(
                        onClick = onRestore,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("restore_skin_${skin.id}"),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, HairlineBorderStrong),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPureWhite)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Restore,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Restore")
                    }
                }

                CrimsonPrimaryButton(
                    text = "INJECT",
                    icon = if (isInstalled) Icons.Rounded.CheckCircle else Icons.Rounded.Bolt,
                    enabled = skin.isAvailableToInstall,
                    onClick = onInject,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("inject_button_${skin.id}")
                )
            }
        }
    }
}
