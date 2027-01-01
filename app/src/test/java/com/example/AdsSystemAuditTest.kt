package com.example

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.example.core.model.AdMobConfig
import com.example.core.model.AdMobConstants
import com.example.core.model.AdMobPlacement
import com.example.core.model.AdMobRewardEngine
import com.example.core.model.AdMobRewardState
import com.example.core.model.AdProviderType
import com.example.core.model.CompatibilityStatus
import com.example.core.model.GameDestinationStatus
import com.example.core.model.GameTarget
import com.example.core.model.Hero
import com.example.core.model.HeroRole
import com.example.core.model.InjectionAdFlowState
import com.example.core.model.PublicationStatus
import com.example.core.model.RewardedAdUiState
import com.example.core.model.SafBackendStatus
import com.example.core.model.ShizukuStatus
import com.example.core.model.Skin
import com.example.core.model.SkinPackage
import com.example.core.model.StorageAccessState
import com.example.core.model.StorageMode
import com.example.core.model.ThemePreference
import com.example.ui.CatalogueStatus
import com.example.ui.CatalogueUiState
import com.example.ui.components.InjectionConfirmationDialog
import com.example.ui.components.MandatoryRewardNoticeCard
import com.example.ui.screens.HeroDetailScreen
import com.example.ui.screens.HeroesScreen
import com.example.ui.screens.HistoryScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.MySkinsScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.BgmInjectTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AdsSystemAuditTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private fun testBanner(tag: String): @Composable () -> Unit = {
        Box(
            modifier = Modifier
                .height(32.dp)
                .testTag(tag)
        ) {
            Text(tag)
        }
    }

    private fun sampleHero() = Hero(
        id = "hero-1",
        slug = "tigreal",
        name = "Tigreal",
        title = "Warrior of Dawn",
        roles = listOf(HeroRole.TANK),
        portraitUrl = null,
        splashUrl = null
    )

    private fun sampleSkin() = Skin(
        id = "skin-1",
        heroId = "hero-1",
        heroName = "Tigreal",
        name = "Lightborn Defender",
        rarity = "Lightborn",
        artworkUrl = null,
        isFeatured = true,
        installCount = 10L,
        isPublished = true,
        createdAt = "2026-01-01T00:00:00Z",
        activePackage = SkinPackage(
            id = "pkg-1",
            skinId = "skin-1",
            storagePath = "packages/tigreal/lightborn.zip",
            version = "1.0.0",
            fileSize = 1024L,
            sha256Checksum = "a".repeat(64),
            compatibilityStatus = CompatibilityStatus.COMPATIBLE,
            publicationStatus = PublicationStatus.PUBLISHED,
            storageVerified = true,
            downloadAvailable = true
        )
    )

    @Test
    fun `clock manipulation backwards or forwards never extends 60 minute exemption`() {
        val wall0 = 1_700_000_000_000L
        val elapsed0 = 500_000L
        val (granted, ok) = AdMobRewardEngine.grantVerifiedReward(
            current = AdMobRewardState(),
            grantToken = "tok-clock-1",
            provider = "unity",
            nowWallMillis = wall0,
            nowElapsedMillis = elapsed0
        )
        assertTrue(ok)

        // User rolls wall clock BACK by 10 hours during same boot session; monotonic elapsed still advances 15m
        val backWall = wall0 - 10L * 3_600_000L
        val elapsedAfter15m = elapsed0 + 15L * 60_000L
        val remAfterTamperBack = AdMobRewardEngine.computeRemainingMillis(granted, backWall, elapsedAfter15m)
        assertEquals(45L * 60_000L, remAfterTamperBack)

        // User rolls wall clock FORWARD by 10 hours during same boot session; monotonic elapsed still advances 20m
        val fwdWall = wall0 + 10L * 3_600_000L
        val elapsedAfter20m = elapsed0 + 20L * 60_000L
        val remAfterTamperFwd = AdMobRewardEngine.computeRemainingMillis(granted, fwdWall, elapsedAfter20m)
        assertEquals(40L * 60_000L, remAfterTamperFwd)

        // Simulate reboot (elapsed resets lower than lastSeenElapsed) while user also rolled wall clock backwards
        val reconciled = AdMobRewardEngine.reconcileAndPrune(granted, wall0 + 30L * 60_000L, elapsed0 + 30L * 60_000L)
        val afterRebootBackClock = AdMobRewardEngine.computeRemainingMillis(
            state = reconciled,
            nowWallMillis = wall0 - 5L * 3_600_000L,
            nowElapsedMillis = 10_000L
        )
        assertEquals(30L * 60_000L, afterRebootBackClock)
    }

    @Test
    fun `active exemption rejects second reward grant extension and deduplicates tokens`() {
        val wall0 = 1_700_000_000_000L
        val elapsed0 = 1_000_000L
        val (first, firstGranted) = AdMobRewardEngine.grantVerifiedReward(
            current = AdMobRewardState(),
            grantToken = "tok-a",
            provider = "admob",
            nowWallMillis = wall0,
            nowElapsedMillis = elapsed0
        )
        assertTrue(firstGranted)

        // Different token 20 minutes later MUST NOT reset or extend timer
        val (second, secondGranted) = AdMobRewardEngine.grantVerifiedReward(
            current = first,
            grantToken = "tok-b",
            provider = "unity",
            nowWallMillis = wall0 + 20L * 60_000L,
            nowElapsedMillis = elapsed0 + 20L * 60_000L
        )
        assertFalse(secondGranted)
        assertEquals(first.adFreeExpiresAtMillis, second.adFreeExpiresAtMillis)
        assertEquals(first.adFreeExpiresAtElapsedMillis, second.adFreeExpiresAtElapsedMillis)
        assertTrue("tok-b" in second.redeemedTokens)
    }

    @Test
    fun `provider switching strictly gates banners and rewarded ads per active provider`() {
        val unityActive = AdMobConfig.safeTestFallback(provider = AdProviderType.UNITY)
        assertTrue(unityActive.isBannerFormatAvailableForActiveProvider())
        assertTrue(unityActive.isRewardedAvailableForActiveProvider())
        assertTrue(unityActive.shouldShowBanner(AdMobPlacement.HOME, AdMobRewardState()))

        // Disabling Unity rewarded must NOT fall back to AdMob rewarded
        val unityRewardOff = unityActive.copy(
            unityConfig = unityActive.unityConfig.copy(rewardedEnabled = false)
        )
        assertFalse(unityRewardOff.isRewardedAvailableForActiveProvider())
        assertTrue(unityRewardOff.isBannerFormatAvailableForActiveProvider())

        // Disabling AdMob banner when AdMob is active hides banners while keeping Unity config untouched
        val admobActive = AdMobConfig.safeTestFallback(provider = AdProviderType.ADMOB)
        val admobBannerOff = admobActive.copy(
            banner = admobActive.banner.copy(enabled = false)
        )
        assertFalse(admobBannerOff.isBannerFormatAvailableForActiveProvider())
        assertTrue(admobBannerOff.isRewardedAvailableForActiveProvider())
    }

    @Test
    fun `mandatory rewarded notice card renders idle, loading, showing, verified, and failed retry states`() {
        val uiState = androidx.compose.runtime.mutableStateOf(
            RewardedAdUiState(
                isRewardedEnabled = true,
                injectionAdFlowState = InjectionAdFlowState.Idle
            )
        )
        composeTestRule.setContent {
            BgmInjectTheme {
                MandatoryRewardNoticeCard(
                    uiState = uiState.value,
                    onRetry = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(AdMobConstants.MANDATORY_REWARD_MESSAGE).assertIsDisplayed()

        composeTestRule.runOnUiThread {
            uiState.value = uiState.value.copy(injectionAdFlowState = InjectionAdFlowState.Loading)
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Loading Video Advertisement…").assertIsDisplayed()

        composeTestRule.runOnUiThread {
            uiState.value = uiState.value.copy(injectionAdFlowState = InjectionAdFlowState.Showing)
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Complete Video to Unlock Injection").assertIsDisplayed()

        composeTestRule.runOnUiThread {
            uiState.value = uiState.value.copy(injectionAdFlowState = InjectionAdFlowState.Verified)
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Reward Verified • Starting Injection").assertIsDisplayed()

        composeTestRule.runOnUiThread {
            uiState.value = uiState.value.copy(
                injectionAdFlowState = InjectionAdFlowState.Failed("No ad available right now.")
            )
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("No ad available right now.").assertIsDisplayed()
        composeTestRule.onNodeWithTag("retry_rewarded_ad_button").assertIsDisplayed()
    }

    @Test
    @Config(sdk = [36], qualifiers = "w412dp-h3600dp-xxhdpi")
    fun `all six screens render three distinct banner slots when ads active`() {
        val hero = sampleHero()
        val skin = sampleSkin()
        val catalogue = CatalogueUiState(
            status = CatalogueStatus.Ready,
            heroes = listOf(hero),
            skins = listOf(skin)
        )
        val storageGranted = StorageAccessState.Granted(
            locationLabel = "Shizuku",
            isGameInstalled = true,
            targetGame = GameTarget.MOBA,
            verifiedDestinationPath = GameTarget.MOBA.fixedAssetsPath.orEmpty(),
            activeMode = StorageMode.SHIZUKU
        )

        val screen = androidx.compose.runtime.mutableStateOf("home")
        composeTestRule.setContent {
            BgmInjectTheme {
                when (screen.value) {
                    "home" -> HomeScreen(
                        catalogueState = catalogue,
                        storageState = storageGranted,
                        installedSkinIds = emptySet(),
                        onRefresh = {},
                        onRoleSelected = {},
                        onHeroSelected = {},
                        onSkinInject = { _, _ -> },
                        onGrantStorageAccess = {},
                        onBrowseAllHeroes = {},
                        bannerSlotTop = testBanner("home_1"),
                        bannerSlotMid = testBanner("home_2"),
                        bannerSlotBottom = testBanner("home_3")
                    )

                    "heroes" -> HeroesScreen(
                        catalogueState = catalogue,
                        onHeroClick = {},
                        onRefresh = {},
                        bannerSlotTop = testBanner("catalogue_1"),
                        bannerSlotMid = testBanner("catalogue_2"),
                        bannerSlotBottom = testBanner("catalogue_3")
                    )

                    "hero_detail" -> HeroDetailScreen(
                        hero = hero,
                        skins = listOf(skin),
                        installedMap = emptyMap(),
                        storageState = storageGranted,
                        onBack = {},
                        onInjectSkin = { _, _ -> },
                        onRestoreSkin = {},
                        onGrantStorageAccess = {},
                        bannerSlotTop = testBanner("injection_1"),
                        bannerSlotMid = testBanner("injection_2"),
                        bannerSlotBottom = testBanner("injection_3")
                    )

                    "my_skins" -> MySkinsScreen(
                        installedSkins = emptyList(),
                        backups = emptyList(),
                        backupSizeBytes = 0L,
                        onRestoreSkin = {},
                        onOpenHero = {},
                        onBrowseHeroes = {},
                        bannerSlotTop = testBanner("my_skins_1"),
                        bannerSlotMid = testBanner("my_skins_2"),
                        bannerSlotBottom = testBanner("my_skins_3")
                    )

                    "history" -> HistoryScreen(
                        historyItems = emptyList(),
                        bannerSlotTop = testBanner("history_1"),
                        bannerSlotMid = testBanner("history_2"),
                        bannerSlotBottom = testBanner("history_3")
                    )

                    "settings" -> SettingsScreen(
                        storageState = storageGranted,
                        storageMode = StorageMode.SHIZUKU,
                        selectedGameTarget = GameTarget.MOBA,
                        gameDestinations = mapOf(GameTarget.MOBA to GameDestinationStatus(GameTarget.MOBA)),
                        shizukuStatus = ShizukuStatus(),
                        safStatus = SafBackendStatus(),
                        backupCount = 0,
                        backupSizeBytes = 0L,
                        cacheSizeBytes = 0L,
                        autoBackupEnabled = true,
                        wifiOnlyDownloads = false,
                        themePreference = ThemePreference.OBSIDIAN,
                        onSelectGameTarget = {},
                        onRefreshGameDestinations = {},
                        onSelectStorageMode = {},
                        onGrantFolderAccess = {},
                        onTestSafAccess = {},
                        onConnectShizuku = {},
                        onAuthorizeShizuku = {},
                        onRecheckShizukuAccess = {},
                        onDisconnectShizuku = {},
                        onToggleAutoBackup = {},
                        onToggleWifiOnly = {},
                        onRestoreAllBackups = {},
                        onClearDownloadCache = {},
                        onThemeSelected = {},
                        rewardedAdUiState = RewardedAdUiState(),
                        bannerSlotTop = testBanner("settings_1"),
                        bannerSlotMid = testBanner("settings_2"),
                        bannerSlotBottom = testBanner("settings_3")
                    )
                }
            }
        }

        val expectedTags = mapOf(
            "home" to listOf("home_1", "home_2", "home_3"),
            "heroes" to listOf("catalogue_1", "catalogue_2", "catalogue_3"),
            "hero_detail" to listOf("injection_1", "injection_2", "injection_3"),
            "my_skins" to listOf("my_skins_1", "my_skins_2", "my_skins_3"),
            "history" to listOf("history_1", "history_2", "history_3"),
            "settings" to listOf("settings_1", "settings_2", "settings_3")
        )

        expectedTags.forEach { (route, tags) ->
            composeTestRule.runOnUiThread { screen.value = route }
            composeTestRule.waitForIdle()
            tags.forEach { tag ->
                composeTestRule.onNodeWithTag(tag, useUnmergedTree = true).assertExists()
            }
        }
    }

    @Test
    fun `injection confirmation dialog supports three distinct banner slots`() {
        val hero = sampleHero()
        val skin = sampleSkin()
        val dests = mapOf(
            GameTarget.MOBA to GameDestinationStatus(
                target = GameTarget.MOBA,
                isInstalled = true,
                isAccessible = true,
                verifiedAssetsPath = GameTarget.MOBA.fixedAssetsPath
            )
        )
        val storageGranted = StorageAccessState.Granted(
            locationLabel = "Shizuku",
            isGameInstalled = true,
            targetGame = GameTarget.MOBA,
            verifiedDestinationPath = GameTarget.MOBA.fixedAssetsPath.orEmpty(),
            activeMode = StorageMode.SHIZUKU
        )
        composeTestRule.setContent {
            BgmInjectTheme {
                InjectionConfirmationDialog(
                    hero = hero,
                    skin = skin,
                    selectedGame = GameTarget.MOBA,
                    gameDestinations = dests,
                    storageState = storageGranted,
                    rewardedAdUiState = RewardedAdUiState(isRewardedEnabled = true),
                    bannerSlotTop = testBanner("confirm_1"),
                    bannerSlotMid = testBanner("confirm_2"),
                    bannerSlotBottom = testBanner("confirm_3"),
                    onSelectGame = {},
                    onRefreshDestinations = {},
                    onSetupStorageAccess = {},
                    onConfirmInject = {},
                    onDismiss = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("confirm_1", useUnmergedTree = true).assertExists()
        composeTestRule.onNodeWithTag("confirm_2", useUnmergedTree = true).assertExists()
        composeTestRule.onNodeWithTag("confirm_3", useUnmergedTree = true).assertExists()
    }
}
