package com.example

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import android.app.Activity
import com.example.core.model.AdMobPlacement
import com.example.core.model.HeroRole
import com.example.core.model.RecommendedBackendAction
import com.example.core.model.StorageMode
import com.example.data.remote.BackendConfig
import com.example.ui.BgmInjectViewModel
import com.example.ui.components.AdFreeStatusBadge
import com.example.ui.components.InjectionConfirmationDialog
import com.example.ui.components.InstallProgressSheet
import com.example.ui.components.ManagedBannerSlot
import com.example.ui.navigation.HeroDetailRoute
import com.example.ui.navigation.HeroesRoute
import com.example.ui.navigation.HistoryRoute
import com.example.ui.navigation.HomeRoute
import com.example.ui.navigation.MySkinsRoute
import com.example.ui.navigation.SettingsRoute
import com.example.ui.screens.HeroDetailScreen
import com.example.ui.screens.HeroesScreen
import com.example.ui.screens.HistoryScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.MySkinsScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.BgmInjectTheme
import com.example.ui.theme.CharcoalBase
import com.example.ui.theme.CrimsonAccent
import com.example.ui.theme.GraphiteCard
import com.example.ui.theme.GraphiteElevated
import com.example.ui.theme.HairlineBorderStrong
import com.example.ui.theme.ObsidianBlack
import com.example.ui.theme.TextPureWhite
import com.example.ui.theme.TextSilver

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val viewModel: BgmInjectViewModel = viewModel(factory = BgmInjectViewModel.Factory)
            val themePreference by viewModel.themePreference.collectAsStateWithLifecycle()

            val openTreeLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocumentTree()
            ) { uri ->
                viewModel.onSafTreeGranted(uri)
            }

            BgmInjectTheme(themePreference = themePreference) {
                BgmInjectRoot(
                    viewModel = viewModel,
                    onRequestSafFolder = {
                        try {
                            openTreeLauncher.launch(viewModel.suggestedSafInitialUri())
                        } catch (_: Exception) {
                            runCatching { openTreeLauncher.launch(null) }
                        }
                    }
                )
            }
        }
    }
}

private data class TopLevelDestination(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val route: Any,
    val testTag: String
)

private val TOP_LEVEL_DESTINATIONS = listOf(
    TopLevelDestination("Home", Icons.Filled.Home, Icons.Outlined.Home, HomeRoute, "nav_home"),
    TopLevelDestination("Heroes", Icons.Filled.Groups, Icons.Outlined.Groups, HeroesRoute(), "nav_heroes"),
    TopLevelDestination("My Skins", Icons.Filled.Layers, Icons.Outlined.Layers, MySkinsRoute, "nav_my_skins"),
    TopLevelDestination("History", Icons.Filled.History, Icons.Outlined.History, HistoryRoute, "nav_history"),
    TopLevelDestination("Settings", Icons.Filled.Settings, Icons.Outlined.Settings, SettingsRoute, "nav_settings")
)

@Composable
private fun BgmInjectRoot(
    viewModel: BgmInjectViewModel,
    onRequestSafFolder: () -> Unit
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination

    val catalogueState by viewModel.catalogueState.collectAsStateWithLifecycle()
    val storageState by viewModel.storageState.collectAsStateWithLifecycle()
    val storageMode by viewModel.storageMode.collectAsStateWithLifecycle()
    val selectedGameTarget by viewModel.selectedGameTarget.collectAsStateWithLifecycle()
    val gameDestinations by viewModel.gameDestinations.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val pendingConfirmation by viewModel.pendingConfirmation.collectAsStateWithLifecycle()
    val adMobConfig by viewModel.adMobConfig.collectAsStateWithLifecycle()
    val rewardState by viewModel.rewardState.collectAsStateWithLifecycle()
    val nowMillis by viewModel.nowMillis.collectAsStateWithLifecycle()
    val nowElapsedMillis by viewModel.nowElapsedMillis.collectAsStateWithLifecycle()
    val rewardedAdUiState by viewModel.rewardedAdUiState.collectAsStateWithLifecycle()
    val shizukuStatus by viewModel.shizukuStatus.collectAsStateWithLifecycle()
    val safStatus by viewModel.safStatus.collectAsStateWithLifecycle()
    val installedSkins by viewModel.installedSkins.collectAsStateWithLifecycle()
    val backups by viewModel.backups.collectAsStateWithLifecycle()
    val historyItems by viewModel.historyItems.collectAsStateWithLifecycle()
    val installState by viewModel.installState.collectAsStateWithLifecycle()
    val showInstallSheet by viewModel.showInstallSheet.collectAsStateWithLifecycle()
    val cacheSizeBytes by viewModel.cacheSizeBytes.collectAsStateWithLifecycle()
    val backupSizeBytes by viewModel.backupSizeBytes.collectAsStateWithLifecycle()
    val autoBackupEnabled by viewModel.autoBackupEnabled.collectAsStateWithLifecycle()
    val wifiOnlyDownloads by viewModel.wifiOnlyDownloads.collectAsStateWithLifecycle()
    val themePreference by viewModel.themePreference.collectAsStateWithLifecycle()
    val actionMessage by viewModel.actionMessage.collectAsStateWithLifecycle()

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.onAppResumed()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    fun openExternalHttpsUrl(rawUrl: String): Boolean {
        val safeUrl = BackendConfig.sanitizeStrictHttpsUrl(rawUrl)
        if (safeUrl == null) {
            viewModel.showMessage("Invalid or unsupported download link.")
            return false
        }
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrElse {
            viewModel.showMessage("No browser available to open this link.")
            false
        }
    }

    fun bannerSlotFor(placement: AdMobPlacement, placementKey: String): (@Composable () -> Unit)? {
        if (!adMobConfig.shouldShowBanner(placement, rewardState, nowMillis, nowElapsedMillis)) {
            return null
        }
        return {
            ManagedBannerSlot(
                placementKey = placementKey,
                placement = placement,
                adMobConfig = adMobConfig,
                rewardState = rewardState,
                nowMillis = nowMillis,
                nowElapsedMillis = nowElapsedMillis,
                adsManager = viewModel.adsManager
            )
        }
    }

    val installedMap = remember(installedSkins, selectedGameTarget) {
        installedSkins
            .filter { it.targetPackage == selectedGameTarget.packageName }
            .associateBy { it.skinId }
    }
    val installedSkinIds = remember(installedSkins, selectedGameTarget) {
        installedSkins
            .filter { it.targetPackage == selectedGameTarget.packageName && it.status == "ACTIVE" }
            .map { it.skinId }
            .toSet()
    }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(actionMessage) {
        val msg = actionMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearActionMessage()
        }
    }

    val isTopLevel = currentDestination?.let { dest ->
        dest.hasRoute<HomeRoute>() ||
            dest.hasRoute<HeroesRoute>() ||
            dest.hasRoute<MySkinsRoute>() ||
            dest.hasRoute<HistoryRoute>() ||
            dest.hasRoute<SettingsRoute>()
    } ?: true

    fun navigateTopLevel(route: Any) {
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    fun handleStorageSetupOrFix() {
        when (storageMode) {
            StorageMode.SAF -> onRequestSafFolder()
            StorageMode.SHIZUKU -> when {
                !shizukuStatus.shizukuInstalled || !shizukuStatus.shizukuRunning -> {
                    viewModel.recheckShizukuAccess()
                    navigateTopLevel(SettingsRoute)
                }
                !shizukuStatus.permissionGranted -> viewModel.authorizeShizuku()
                else -> viewModel.connectShizuku()
            }
        }
    }

    fun handleFailureAction(action: RecommendedBackendAction) {
        when (action) {
            RecommendedBackendAction.AUTHORIZE_SHIZUKU -> viewModel.authorizeShizuku()
            RecommendedBackendAction.RECONNECT_SHIZUKU -> viewModel.connectShizuku()
            RecommendedBackendAction.GRANT_SAF -> onRequestSafFolder()
            RecommendedBackendAction.OPEN_SETTINGS -> {
                viewModel.dismissInstallSheet()
                navigateTopLevel(SettingsRoute)
            }
            RecommendedBackendAction.NONE -> viewModel.retryLastInstall()
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(MaterialTheme.colorScheme.background, ObsidianBlack)
                )
            )
    ) {
        val useRail = maxWidth >= 700.dp

        Row(modifier = Modifier.fillMaxSize()) {
            if (useRail && isTopLevel) {
                NavigationRail(
                    containerColor = CharcoalBase,
                    contentColor = TextPureWhite,
                    modifier = Modifier.fillMaxHeight()
                ) {
                    TOP_LEVEL_DESTINATIONS.forEach { item ->
                        val selected = isRouteSelected(currentDestination, item.route)
                        NavigationRailItem(
                            selected = selected,
                            onClick = { navigateTopLevel(item.route) },
                            icon = {
                                Icon(
                                    imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                    contentDescription = item.label
                                )
                            },
                            label = { Text(item.label) },
                            colors = NavigationRailItemDefaults.colors(
                                selectedIconColor = TextPureWhite,
                                selectedTextColor = CrimsonAccent,
                                indicatorColor = CrimsonAccent.copy(alpha = 0.22f),
                                unselectedIconColor = TextSilver,
                                unselectedTextColor = TextSilver
                            ),
                            modifier = Modifier.testTag(item.testTag)
                        )
                    }
                }
            }

            Scaffold(
                containerColor = Color.Transparent,
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                modifier = Modifier.weight(1f)
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    NavHost(
                        navController = navController,
                        startDestination = HomeRoute,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        composable<HomeRoute> {
                            HomeScreen(
                                catalogueState = catalogueState,
                                storageState = storageState,
                                selectedGameTarget = selectedGameTarget,
                                installedSkinIds = installedSkinIds,
                                onRefresh = viewModel::refreshCatalogue,
                                onRoleSelected = { role ->
                                    navigateTopLevel(HeroesRoute(initialRole = role.label))
                                },
                                onHeroSelected = { heroId ->
                                    navController.navigate(HeroDetailRoute(heroId))
                                },
                                onSkinInject = { hero, skin ->
                                    viewModel.requestInjectionConfirmation(hero, skin)
                                },
                                onGrantStorageAccess = ::handleStorageSetupOrFix,
                                onBrowseAllHeroes = {
                                    navigateTopLevel(HeroesRoute())
                                },
                                onOpenUpdateUrl = { url -> openExternalHttpsUrl(url) },
                                bannerSlotTop = bannerSlotFor(AdMobPlacement.HOME, "home_1"),
                                bannerSlotMid = bannerSlotFor(AdMobPlacement.HOME, "home_2"),
                                bannerSlotBottom = bannerSlotFor(AdMobPlacement.HOME, "home_3"),
                                modifier = Modifier.statusBarsPadding()
                            )
                        }

                        composable<HeroesRoute> { entry ->
                            val args = entry.toRoute<HeroesRoute>()
                            val initialRole = args.initialRole?.let { HeroRole.fromString(it) }
                            HeroesScreen(
                                catalogueState = catalogueState,
                                initialRoleFilter = initialRole,
                                onHeroClick = { heroId ->
                                    navController.navigate(HeroDetailRoute(heroId))
                                },
                                onRefresh = viewModel::refreshCatalogue,
                                bannerSlotTop = bannerSlotFor(AdMobPlacement.CATALOGUE, "catalogue_1"),
                                bannerSlotMid = bannerSlotFor(AdMobPlacement.CATALOGUE, "catalogue_2"),
                                bannerSlotBottom = bannerSlotFor(AdMobPlacement.CATALOGUE, "catalogue_3"),
                                modifier = Modifier.statusBarsPadding()
                            )
                        }

                        composable<HeroDetailRoute> { entry ->
                            val args = entry.toRoute<HeroDetailRoute>()
                            val hero = catalogueState.heroes.firstOrNull { it.id == args.heroId }
                            val heroSkins = catalogueState.skins.filter { it.heroId == args.heroId }
                            HeroDetailScreen(
                                hero = hero,
                                skins = heroSkins,
                                installedMap = installedMap,
                                storageState = storageState,
                                onBack = { navController.popBackStack() },
                                onInjectSkin = viewModel::requestInjectionConfirmation,
                                onRestoreSkin = viewModel::restoreSkin,
                                onGrantStorageAccess = ::handleStorageSetupOrFix,
                                bannerSlotTop = bannerSlotFor(AdMobPlacement.HERO_DETAILS, "injection_1"),
                                bannerSlotMid = bannerSlotFor(AdMobPlacement.HERO_DETAILS, "injection_2"),
                                bannerSlotBottom = bannerSlotFor(AdMobPlacement.HERO_DETAILS, "injection_3")
                            )
                        }

                        composable<MySkinsRoute> {
                            MySkinsScreen(
                                installedSkins = installedSkins,
                                backups = backups,
                                backupSizeBytes = backupSizeBytes,
                                onRestoreSkin = viewModel::restoreSkin,
                                onOpenHero = { heroId ->
                                    navController.navigate(HeroDetailRoute(heroId))
                                },
                                onBrowseHeroes = {
                                    navigateTopLevel(HeroesRoute())
                                },
                                bannerSlotTop = bannerSlotFor(AdMobPlacement.MY_SKINS, "my_skins_1"),
                                bannerSlotMid = bannerSlotFor(AdMobPlacement.MY_SKINS, "my_skins_2"),
                                bannerSlotBottom = bannerSlotFor(AdMobPlacement.MY_SKINS, "my_skins_3"),
                                modifier = Modifier.statusBarsPadding()
                            )
                        }

                        composable<HistoryRoute> {
                            HistoryScreen(
                                historyItems = historyItems,
                                bannerSlotTop = bannerSlotFor(AdMobPlacement.HISTORY, "history_1"),
                                bannerSlotMid = bannerSlotFor(AdMobPlacement.HISTORY, "history_2"),
                                bannerSlotBottom = bannerSlotFor(AdMobPlacement.HISTORY, "history_3"),
                                modifier = Modifier.statusBarsPadding()
                            )
                        }

                        composable<SettingsRoute> {
                            SettingsScreen(
                                storageState = storageState,
                                storageMode = storageMode,
                                selectedGameTarget = selectedGameTarget,
                                gameDestinations = gameDestinations,
                                shizukuStatus = shizukuStatus,
                                safStatus = safStatus,
                                backupCount = backups.size,
                                backupSizeBytes = backupSizeBytes,
                                cacheSizeBytes = cacheSizeBytes,
                                autoBackupEnabled = autoBackupEnabled,
                                wifiOnlyDownloads = wifiOnlyDownloads,
                                themePreference = themePreference,
                                onSelectGameTarget = viewModel::selectGameTarget,
                                onRefreshGameDestinations = viewModel::refreshGameDestinations,
                                onSelectStorageMode = viewModel::setStorageMode,
                                onGrantFolderAccess = onRequestSafFolder,
                                onTestSafAccess = viewModel::testSafAccess,
                                onConnectShizuku = viewModel::connectShizuku,
                                onAuthorizeShizuku = viewModel::authorizeShizuku,
                                onRecheckShizukuAccess = viewModel::recheckShizukuAccess,
                                onDisconnectShizuku = viewModel::disconnectShizuku,
                                onToggleAutoBackup = viewModel::setAutoBackup,
                                onToggleWifiOnly = viewModel::setWifiOnlyDownloads,
                                onRestoreAllBackups = viewModel::restoreAllBackups,
                                onClearDownloadCache = viewModel::clearDownloadCache,
                                onThemeSelected = viewModel::setThemePreference,
                                rewardedAdUiState = rewardedAdUiState,
                                bannerSlotTop = bannerSlotFor(AdMobPlacement.SETTINGS, "settings_1"),
                                bannerSlotMid = bannerSlotFor(AdMobPlacement.SETTINGS, "settings_2"),
                                bannerSlotBottom = bannerSlotFor(AdMobPlacement.SETTINGS, "settings_3"),
                                modifier = Modifier.statusBarsPadding()
                            )
                        }
                    }

                    // Compact 1-hour ad-free countdown pill (non-blocking)
                    androidx.compose.animation.AnimatedVisibility(
                        visible = rewardedAdUiState.isAdFreeActive,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .statusBarsPadding()
                            .padding(top = 12.dp, end = 16.dp)
                    ) {
                        AdFreeStatusBadge(uiState = rewardedAdUiState)
                    }

                    // Floating iPhone-like Glass Bottom Bar (Phone / Compact)
                    androidx.compose.animation.AnimatedVisibility(
                        visible = !useRail && isTopLevel,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier.align(Alignment.BottomCenter)
                    ) {
                        FloatingGlassBottomBar(
                            currentDestination = currentDestination,
                            onSelect = ::navigateTopLevel
                        )
                    }
                }
            }
        }
    }

    pendingConfirmation?.let { (hero, skin) ->
        InjectionConfirmationDialog(
            hero = hero,
            skin = skin,
            selectedGame = selectedGameTarget,
            gameDestinations = gameDestinations,
            storageState = storageState,
            rewardedAdUiState = rewardedAdUiState,
            bannerSlotTop = bannerSlotFor(AdMobPlacement.SKIN_DETAILS, "confirm_1"),
            bannerSlotMid = bannerSlotFor(AdMobPlacement.SKIN_DETAILS, "confirm_2"),
            bannerSlotBottom = bannerSlotFor(AdMobPlacement.SKIN_DETAILS, "confirm_3"),
            onSelectGame = viewModel::selectGameTarget,
            onRefreshDestinations = viewModel::refreshGameDestinations,
            onSetupStorageAccess = ::handleStorageSetupOrFix,
            onConfirmInject = { viewModel.confirmAndStartInjection(context as? Activity) },
            onDismiss = viewModel::dismissInjectionConfirmation
        )
    }

    if (showInstallSheet) {
        InstallProgressSheet(
            state = installState,
            onDismiss = viewModel::dismissInstallSheet,
            onCancel = viewModel::cancelActiveInstall,
            onRetry = viewModel::retryLastInstall,
            onGrantFolderAccess = ::handleStorageSetupOrFix,
            onFailureAction = ::handleFailureAction
        )
    }
}

@Composable
private fun FloatingGlassBottomBar(
    currentDestination: androidx.navigation.NavDestination?,
    onSelect: (Any) -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        shape = RoundedCornerShape(26.dp),
        color = GraphiteCard.copy(alpha = 0.92f),
        border = BorderStroke(1.dp, HairlineBorderStrong),
        tonalElevation = 8.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            TOP_LEVEL_DESTINATIONS.forEach { item ->
                val selected = isRouteSelected(currentDestination, item.route)
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(18.dp))
                        .background(if (selected) CrimsonAccent.copy(alpha = 0.16f) else Color.Transparent)
                        .clickable { onSelect(item.route) }
                        .padding(vertical = 6.dp)
                        .testTag(item.testTag),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                        contentDescription = item.label,
                        tint = if (selected) CrimsonAccent else TextSilver,
                        modifier = Modifier.size(22.dp)
                    )
                    Text(
                        text = item.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) TextPureWhite else TextSilver,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

private fun isRouteSelected(
    destination: androidx.navigation.NavDestination?,
    route: Any
): Boolean {
    if (destination == null) return false
    return when (route) {
        is HomeRoute -> destination.hasRoute<HomeRoute>()
        is HeroesRoute -> destination.hasRoute<HeroesRoute>()
        is MySkinsRoute -> destination.hasRoute<MySkinsRoute>()
        is HistoryRoute -> destination.hasRoute<HistoryRoute>()
        is SettingsRoute -> destination.hasRoute<SettingsRoute>()
        else -> false
    }
}
