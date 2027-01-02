package com.example.ui.screens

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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.model.Hero
import com.example.core.model.HeroRole
import com.example.ui.CatalogueStatus
import com.example.ui.CatalogueUiState
import com.example.ui.components.CircularHeroPortrait
import com.example.ui.components.EmptyStatePanel
import com.example.ui.components.GlassCard
import com.example.ui.components.RoleFilterPill
import com.example.ui.components.StatusBadge
import com.example.ui.theme.CrimsonAccent
import com.example.ui.theme.GraphiteCard
import com.example.ui.theme.HairlineBorderStrong
import com.example.ui.theme.TextPureWhite
import com.example.ui.theme.TextSilver

@Composable
fun HeroesScreen(
    catalogueState: CatalogueUiState,
    initialRoleFilter: HeroRole? = null,
    onHeroClick: (String) -> Unit,
    onRefresh: () -> Unit,
    bannerSlotTop: (@Composable () -> Unit)? = null,
    bannerSlotMid: (@Composable () -> Unit)? = null,
    bannerSlotBottom: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    androidx.compose.runtime.LaunchedEffect(Unit) {
        com.example.core.analytics.AnalyticsManager.trackHeroListViewed()
    }
    var selectedRole by remember(initialRoleFilter) { mutableStateOf(initialRoleFilter) }
    var searchQuery by remember { mutableStateOf("") }

    val skinCountByHero = remember(catalogueState.skins) {
        catalogueState.skins.groupingBy { it.heroId }.eachCount()
    }

    val filteredHeroes = remember(catalogueState.heroes, selectedRole, searchQuery) {
        val q = searchQuery.trim()
        catalogueState.heroes.filter { hero ->
            val matchesRole = selectedRole == null || selectedRole in hero.roles
            val matchesQuery = q.isEmpty() ||
                hero.name.contains(q, ignoreCase = true) ||
                (hero.title?.contains(q, ignoreCase = true) == true)
            matchesRole && matchesQuery
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Hero Catalogue",
                    style = MaterialTheme.typography.headlineMedium,
                    color = TextPureWhite
                )
                Text(
                    text = "${filteredHeroes.size} published heroes",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSilver
                )
            }
            IconButton(
                onClick = onRefresh,
                modifier = Modifier.testTag("heroes_refresh_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = "Refresh heroes",
                    tint = TextPureWhite
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        if (bannerSlotTop != null) {
            bannerSlotTop()
            Spacer(modifier = Modifier.height(10.dp))
        }

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("Search heroes…", color = TextSilver) },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = "Search heroes",
                    tint = CrimsonAccent
                )
            },
            singleLine = true,
            shape = RoundedCornerShape(18.dp),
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
                .testTag("heroes_search_input")
        )

        Spacer(modifier = Modifier.height(12.dp))

        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                RoleFilterPill(
                    label = "All",
                    selected = selectedRole == null,
                    onClick = { selectedRole = null },
                    modifier = Modifier.testTag("role_filter_all")
                )
            }
            items(HeroRole.entries) { role ->
                RoleFilterPill(
                    label = role.label,
                    selected = selectedRole == role,
                    onClick = {
                        selectedRole = if (selectedRole == role) null else role
                    },
                    modifier = Modifier.testTag("role_filter_${role.label.lowercase()}")
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        if (bannerSlotMid != null) {
            bannerSlotMid()
            Spacer(modifier = Modifier.height(12.dp))
        }

        when (val status = catalogueState.status) {
            CatalogueStatus.Loading -> {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(bottom = 110.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(color = CrimsonAccent)
                    }
                    bannerSlotBottom?.invoke()
                }
            }

            CatalogueStatus.NotConfigured -> {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(bottom = 110.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    EmptyStatePanel(
                        icon = Icons.Rounded.CloudOff,
                        title = "Catalogue Unavailable",
                        message = "The hero and skin catalogue is currently offline. Check your connection or try refreshing again.",
                        actionLabel = "Retry",
                        onActionClick = onRefresh
                    )
                    bannerSlotBottom?.invoke()
                }
            }

            is CatalogueStatus.Error -> {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(bottom = 110.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    EmptyStatePanel(
                        icon = Icons.Rounded.CloudOff,
                        title = "Unable to Load Heroes",
                        message = status.message,
                        actionLabel = "Retry",
                        onActionClick = onRefresh
                    )
                    bannerSlotBottom?.invoke()
                }
            }

            CatalogueStatus.Ready -> {
                if (filteredHeroes.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(bottom = 110.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        EmptyStatePanel(
                            icon = Icons.Rounded.Group,
                            title = "No Heroes Found",
                            message = if (searchQuery.isNotBlank() || selectedRole != null) {
                                "No published heroes match the selected role or search filter."
                            } else {
                                "No published heroes are available in the catalogue right now."
                            }
                        )
                        bannerSlotBottom?.invoke()
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 152.dp),
                        contentPadding = PaddingValues(bottom = 110.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        items(filteredHeroes, key = { it.id }) { hero ->
                            HeroGridCard(
                                hero = hero,
                                skinCount = skinCountByHero[hero.id] ?: 0,
                                onClick = { onHeroClick(hero.id) }
                            )
                        }
                        if (bannerSlotBottom != null) {
                            item(
                                key = "ad_banner_catalogue_3",
                                span = { GridItemSpan(maxLineSpan) }
                            ) {
                                bannerSlotBottom()
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HeroGridCard(
    hero: Hero,
    skinCount: Int,
    onClick: () -> Unit
) {
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("hero_card_${hero.slug}"),
        onClick = onClick,
        contentPadding = PaddingValues(12.dp)
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            StatusBadge(
                text = "$skinCount ${if (skinCount == 1) "SKIN" else "SKINS"}",
                containerColor = CrimsonAccent,
                contentColor = TextPureWhite,
                modifier = Modifier.align(Alignment.TopEnd)
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CircularHeroPortrait(
                    imageUrl = hero.portraitUrl,
                    heroName = hero.name,
                    size = 92.dp,
                    borderWidth = 1.5.dp,
                    borderColor = HairlineBorderStrong
                )
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = hero.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPureWhite,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (hero.roles.isNotEmpty()) {
                        Text(
                            text = hero.roles.joinToString(" / ") { it.label },
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSilver,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}
