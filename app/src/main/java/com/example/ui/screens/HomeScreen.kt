package com.example.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.core.model.GameTarget
import com.example.core.model.Hero
import com.example.core.model.HeroRole
import com.example.core.model.PromoBanner
import com.example.core.model.Skin
import com.example.core.model.SkinPackageStatus
import com.example.core.model.StorageAccessState
import com.example.core.model.StorageMode
import com.example.ui.CatalogueStatus
import com.example.ui.CatalogueUiState
import com.example.ui.components.AppUpdateBannerCard
import com.example.ui.components.CircularHeroPortrait
import com.example.ui.components.EmptyStatePanel
import com.example.ui.components.GlassCard
import com.example.ui.components.RoleFilterPill
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusBadge
import com.example.ui.components.formatFileSize
import com.example.ui.components.rarityColor
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.CharcoalBase
import com.example.ui.theme.CrimsonAccent
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.GraphiteCard
import com.example.ui.theme.GraphiteElevated
import com.example.ui.theme.HairlineBorder
import com.example.ui.theme.HairlineBorderStrong
import com.example.ui.theme.ObsidianBlack
import com.example.ui.theme.TextPureWhite
import com.example.ui.theme.TextSilver

@Composable
fun HomeScreen(
    catalogueState: CatalogueUiState,
    storageState: StorageAccessState,
    selectedGameTarget: GameTarget = GameTarget.MOBA,
    installedSkinIds: Set<String>,
    onRefresh: () -> Unit,
    onRoleSelected: (HeroRole) -> Unit,
    onHeroSelected: (String) -> Unit,
    onSkinInject: (Hero, Skin) -> Unit,
    onGrantStorageAccess: () -> Unit,
    onBrowseAllHeroes: () -> Unit,
    onOpenUpdateUrl: (String) -> Unit = {},
    bannerSlotTop: (@Composable () -> Unit)? = null,
    bannerSlotMid: (@Composable () -> Unit)? = null,
    bannerSlotBottom: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    androidx.compose.runtime.LaunchedEffect(Unit) {
        com.example.core.analytics.AnalyticsManager.trackHomeViewed()
    }
    var searchQuery by remember { mutableStateOf("") }
    val matchingHeroes = remember(searchQuery, catalogueState.heroes) {
        val q = searchQuery.trim()
        if (q.isEmpty()) emptyList()
        else catalogueState.heroes.filter {
            it.name.contains(q, ignoreCase = true) ||
                (it.title?.contains(q, ignoreCase = true) == true)
        }.take(6)
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 110.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        // Brand & Storage Status Hero Card
        item {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(26.dp))
                    .border(1.dp, HairlineBorderStrong, RoundedCornerShape(26.dp))
            ) {
                Image(
                    painter = painterResource(id = R.drawable.img_vault_emblem),
                    contentDescription = "bgminject vault header",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize()
                )
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    ObsidianBlack.copy(alpha = 0.45f),
                                    CharcoalBase.copy(alpha = 0.92f)
                                )
                            )
                        )
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = "bgminject",
                                style = MaterialTheme.typography.displaySmall,
                                color = TextPureWhite
                            )
                            Text(
                                text = "Mobile Legends Skin Vault • ${selectedGameTarget.shortLabel}",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSilver
                            )
                        }
                        IconButton(
                            onClick = onRefresh,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(GraphiteElevated.copy(alpha = 0.75f))
                                .testTag("home_refresh_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "Refresh catalogue",
                                tint = TextPureWhite
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    val isGranted = storageState is StorageAccessState.Granted
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(GraphiteCard.copy(alpha = 0.8f))
                            .border(
                                1.dp,
                                if (isGranted) EmeraldSuccess.copy(alpha = 0.4f) else AmberWarning.copy(alpha = 0.45f),
                                RoundedCornerShape(14.dp)
                            )
                            .clickable(enabled = !isGranted, onClick = onGrantStorageAccess)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = if (isGranted) Icons.Rounded.VerifiedUser else Icons.Rounded.FolderOpen,
                                contentDescription = null,
                                tint = if (isGranted) EmeraldSuccess else AmberWarning,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = when (storageState) {
                                    is StorageAccessState.Granted -> {
                                        val modeLabel = (storageState.resolvedConcreteMode ?: storageState.activeMode).label
                                        "${selectedGameTarget.shortLabel} Ready • $modeLabel"
                                    }
                                    is StorageAccessState.NeedsPermission -> when (storageState.activeMode) {
                                        StorageMode.SHIZUKU ->
                                            "Tap to authorize or connect Shizuku"
                                        StorageMode.SAF ->
                                            "Tap to grant game folder access"
                                    }
                                    is StorageAccessState.Error -> storageState.message
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = TextPureWhite,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (!isGranted) {
                            StatusBadge(
                                text = if (storageState is StorageAccessState.Error) "FIX" else "SETUP",
                                containerColor = AmberWarning,
                                contentColor = AmberWarning
                            )
                        }
                    }
                }
            }
        }

        // Banner placement 1 (top of Home)
        if (bannerSlotTop != null) {
            item(key = "ad_banner_home_1") {
                bannerSlotTop()
            }
        }

        // App Update Announcement Banner (configured via Express /api/settings)
        catalogueState.appConfig.updateBanner?.takeIf { it.shouldDisplay }?.let { updateBanner ->
            item {
                AppUpdateBannerCard(
                    banner = updateBanner,
                    onOpenActionUrl = onOpenUpdateUrl
                )
            }
        }

        // Maintenance Banner
        if (catalogueState.appConfig.maintenanceEnabled) {
            item {
                GlassCard(accentGlow = true) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.WarningAmber,
                            contentDescription = null,
                            tint = AmberWarning
                        )
                        Column {
                            Text(
                                text = "Catalogue Maintenance Notice",
                                style = MaterialTheme.typography.titleSmall,
                                color = TextPureWhite
                            )
                            Text(
                                text = catalogueState.appConfig.maintenanceMessage
                                    ?: "Catalogue updates are temporarily paused.",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSilver
                            )
                        }
                    }
                }
            }
        }

        // Hero Search Bar
        item {
            Column {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = {
                        Text(
                            text = "Search heroes by name…",
                            color = TextSilver
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = "Search heroes",
                            tint = CrimsonAccent
                        )
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(18.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(
                        onSearch = {
                            matchingHeroes.firstOrNull()?.let { onHeroSelected(it.id) }
                                ?: onBrowseAllHeroes()
                        }
                    ),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = GraphiteCard,
                        unfocusedContainerColor = GraphiteCard,
                        focusedBorderColor = CrimsonAccent,
                        unfocusedBorderColor = HairlineBorderStrong,
                        focusedTextColor = TextPureWhite,
                        unfocusedTextColor = TextPureWhite
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("home_hero_search")
                )

                if (matchingHeroes.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    GlassCard(contentPadding = PaddingValues(8.dp)) {
                        Column {
                            matchingHeroes.forEach { hero ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { onHeroSelected(hero.id) }
                                        .padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    HeroThumbnail(url = hero.portraitUrl, name = hero.name, size = 38.dp)
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = hero.name,
                                            style = MaterialTheme.typography.titleSmall,
                                            color = TextPureWhite
                                        )
                                        Text(
                                            text = hero.roles.joinToString(" • ") { it.label },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = TextSilver
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Quick Role Filters
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionHeader(
                    title = "Quick Roles",
                    actionLabel = "All Heroes",
                    onActionClick = onBrowseAllHeroes
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(HeroRole.entries) { role ->
                        RoleFilterPill(
                            label = role.label,
                            selected = false,
                            onClick = { onRoleSelected(role) },
                            modifier = Modifier.testTag("quick_role_${role.label.lowercase()}")
                        )
                    }
                }
            }
        }

        // Promotional Banners
        if (catalogueState.appConfig.banners.isNotEmpty()) {
            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(catalogueState.appConfig.banners, key = { it.id }) { banner ->
                        PromoBannerCard(
                            banner = banner,
                            onClick = {
                                banner.targetHeroId?.let(onHeroSelected) ?: onBrowseAllHeroes()
                            }
                        )
                    }
                }
            }
        }

        // Banner placement 2 (mid Home)
        if (bannerSlotMid != null) {
            item(key = "ad_banner_home_2") {
                bannerSlotMid()
            }
        }

        // Status Gate: Loading / Not Configured / Error / Real Catalogue Sections
        when (val status = catalogueState.status) {
            CatalogueStatus.Loading -> {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 40.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(color = CrimsonAccent)
                    }
                }
            }

            CatalogueStatus.NotConfigured -> {
                item {
                    EmptyStatePanel(
                        icon = Icons.Rounded.CloudOff,
                        title = "Catalogue Unavailable",
                        message = "The hero and skin catalogue is currently offline. Check your connection or try refreshing again.",
                        actionLabel = "Retry Connection",
                        onActionClick = onRefresh
                    )
                }
            }

            is CatalogueStatus.Error -> {
                item {
                    EmptyStatePanel(
                        icon = Icons.Rounded.CloudOff,
                        title = "Catalogue Unavailable",
                        message = status.message,
                        actionLabel = "Retry",
                        onActionClick = onRefresh
                    )
                }
            }

            CatalogueStatus.Ready -> {
                val heroById = catalogueState.heroes.associateBy { it.id }

                if (catalogueState.skins.isEmpty() && catalogueState.heroes.isEmpty()) {
                    item {
                        EmptyStatePanel(
                            icon = Icons.Rounded.AutoAwesome,
                            title = "No Published Catalogue Yet",
                            message = "No published heroes or skins are available right now.",
                            actionLabel = "Refresh",
                            onActionClick = onRefresh
                        )
                    }
                }

                // Featured Skins
                if (catalogueState.featuredSkins.isNotEmpty()) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            SectionHeader(
                                title = "Featured Skins",
                                subtitle = "Featured skin packages"
                            )
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                items(catalogueState.featuredSkins, key = { it.id }) { skin ->
                                    val hero = heroById[skin.heroId]
                                    SkinSpotlightCard(
                                        skin = skin,
                                        heroName = hero?.name ?: skin.heroName,
                                        isInstalled = skin.id in installedSkinIds,
                                        onCardClick = { onHeroSelected(skin.heroId) },
                                        onInjectClick = {
                                            if (hero != null) onSkinInject(hero, skin)
                                            else onHeroSelected(skin.heroId)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                // Recently Added Skins
                if (catalogueState.recentSkins.isNotEmpty()) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            SectionHeader(
                                title = "Recently Added",
                                subtitle = "Latest published skin packages"
                            )
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                items(catalogueState.recentSkins, key = { it.id }) { skin ->
                                    val hero = heroById[skin.heroId]
                                    SkinSpotlightCard(
                                        skin = skin,
                                        heroName = hero?.name ?: skin.heroName,
                                        isInstalled = skin.id in installedSkinIds,
                                        onCardClick = { onHeroSelected(skin.heroId) },
                                        onInjectClick = {
                                            if (hero != null) onSkinInject(hero, skin)
                                            else onHeroSelected(skin.heroId)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                // Popular Skins (Real install_count data only)
                if (catalogueState.popularSkins.isNotEmpty()) {
                    item {
                        SectionHeader(
                            title = "Popular Skins",
                            subtitle = "Ranked by verified installations"
                        )
                    }
                    items(catalogueState.popularSkins, key = { "pop_${it.id}" }) { skin ->
                        val hero = heroById[skin.heroId]
                        PopularSkinRow(
                            skin = skin,
                            heroName = hero?.name ?: skin.heroName,
                            isInstalled = skin.id in installedSkinIds,
                            onClick = { onHeroSelected(skin.heroId) }
                        )
                    }
                }
            }
        }

        // Banner placement 3 (bottom of Home)
        if (bannerSlotBottom != null) {
            item(key = "ad_banner_home_3") {
                bannerSlotBottom()
            }
        }
    }
}

@Composable
private fun PromoBannerCard(
    banner: PromoBanner,
    onClick: () -> Unit
) {
    GlassCard(
        modifier = Modifier
            .width(300.dp)
            .height(142.dp),
        accentGlow = true,
        onClick = onClick,
        contentPadding = PaddingValues(0.dp)
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            if (!banner.imageUrl.isNullOrBlank()) {
                AsyncImage(
                    model = banner.imageUrl,
                    contentDescription = banner.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            listOf(
                                ObsidianBlack.copy(alpha = 0.92f),
                                ObsidianBlack.copy(alpha = 0.45f)
                            )
                        )
                    )
            )
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                if (!banner.badge.isNullOrBlank()) {
                    StatusBadge(
                        text = banner.badge,
                        containerColor = CrimsonAccent,
                        contentColor = TextPureWhite
                    )
                } else {
                    Spacer(modifier = Modifier.height(1.dp))
                }
                Column {
                    Text(
                        text = banner.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPureWhite,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = banner.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSilver,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun SkinSpotlightCard(
    skin: Skin,
    heroName: String,
    isInstalled: Boolean,
    onCardClick: () -> Unit,
    onInjectClick: () -> Unit
) {
    GlassCard(
        modifier = Modifier.width(204.dp),
        onClick = onCardClick,
        contentPadding = PaddingValues(12.dp)
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(126.dp)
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
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, ObsidianBlack.copy(alpha = 0.72f))
                            )
                        )
                )
                StatusBadge(
                    text = skin.rarity.uppercase(),
                    containerColor = rarityColor(skin.rarity),
                    contentColor = TextPureWhite,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                )
                if (isInstalled) {
                    StatusBadge(
                        text = "INSTALLED",
                        containerColor = EmeraldSuccess,
                        contentColor = EmeraldSuccess,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = skin.name,
                style = MaterialTheme.typography.titleSmall,
                color = TextPureWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = heroName,
                style = MaterialTheme.typography.bodySmall,
                color = TextSilver,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val pkg = skin.activePackage
                val footerText = when {
                    skin.isAvailableToInstall && pkg != null -> formatFileSize(pkg.fileSize)
                    skin.packageStatus == SkinPackageStatus.PENDING_SYNC -> "Pending Sync"
                    skin.packageStatus == SkinPackageStatus.VERIFICATION_FAILED -> "Check Failed"
                    pkg != null -> formatFileSize(pkg.fileSize)
                    else -> "No Package"
                }
                Text(
                    text = footerText,
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSilver
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (skin.isAvailableToInstall) CrimsonAccent else GraphiteElevated
                        )
                        .clickable(enabled = skin.isAvailableToInstall, onClick = onInjectClick)
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Bolt,
                            contentDescription = "Inject",
                            tint = TextPureWhite,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(3.dp))
                        Text(
                            text = when {
                                skin.isAvailableToInstall -> "INJECT"
                                skin.packageStatus == SkinPackageStatus.PENDING_SYNC -> "SYNC"
                                else -> "N/A"
                            },
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = TextPureWhite
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PopularSkinRow(
    skin: Skin,
    heroName: String,
    isInstalled: Boolean,
    onClick: () -> Unit
) {
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        onClick = onClick,
        contentPadding = PaddingValues(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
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
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = skin.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = TextPureWhite,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "$heroName • ${skin.rarity}",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSilver
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.Download,
                        contentDescription = null,
                        tint = CrimsonAccent,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "${skin.installCount}",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextPureWhite
                    )
                }
                if (isInstalled) {
                    Spacer(modifier = Modifier.height(4.dp))
                    StatusBadge(
                        text = "ACTIVE",
                        containerColor = EmeraldSuccess,
                        contentColor = EmeraldSuccess
                    )
                }
            }
        }
    }
}

@Composable
fun HeroThumbnail(
    url: String?,
    name: String,
    size: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier
) {
    CircularHeroPortrait(
        imageUrl = url,
        heroName = name,
        size = size,
        borderColor = HairlineBorder,
        modifier = modifier
    )
}
