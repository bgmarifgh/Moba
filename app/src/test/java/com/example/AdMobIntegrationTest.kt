package com.example

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.example.core.model.AdMobConfigResolver
import com.example.core.model.AdMobConfigSource
import com.example.core.model.AdMobConstants
import com.example.core.model.AdMobEnvironment
import com.example.core.model.AdMobPlacement
import com.example.core.model.AdMobRewardEngine
import com.example.core.model.AdMobRewardState
import com.example.core.model.AdProviderType
import com.example.core.model.RewardedAdUiState
import com.example.data.local.PreferencesRepository
import com.example.data.remote.AdMobConfigDto
import com.example.data.remote.BackendApiException
import com.example.data.remote.NeonApiClient
import com.example.ui.components.AdFreeStatusCard
import com.example.ui.theme.BgmInjectTheme
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AdMobIntegrationTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private fun fakeApiClient(statusCode: Int = 200, responseJson: String): NeonApiClient {
        val interceptor = Interceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(statusCode)
                .message(if (statusCode == 200) "OK" else "Service Unavailable")
                .body(responseJson.toResponseBody("application/json".toMediaType()))
                .build()
        }
        return NeonApiClient(
            okHttpClient = OkHttpClient.Builder().addInterceptor(interceptor).build(),
            baseUrlProvider = { "https://bgminject.ai.studio" },
            configuredProvider = { true }
        )
    }

    private fun canonicalConfigJson(
        enabled: Boolean = true,
        environment: String = "test",
        bannerEnabled: Boolean = true,
        bannerAppId: String = AdMobConstants.TEST_APP_ID,
        bannerUnitId: String = AdMobConstants.TEST_BANNER_AD_UNIT_ID,
        rewardedEnabled: Boolean = true,
        rewardedAppId: String = AdMobConstants.TEST_APP_ID,
        rewardedUnitId: String = AdMobConstants.TEST_REWARDED_AD_UNIT_ID,
        rewardDurationMinutes: Int = 60,
        schemaVersion: Int = 1,
        extraFields: String = ""
    ): String = """
        {
          "schema_version": $schemaVersion,
          "enabled": $enabled,
          "environment": "$environment",
          "banner": {
            "enabled": $bannerEnabled,
            "app_id": "$bannerAppId",
            "ad_unit_id": "$bannerUnitId",
            "placements": {
              "home": true,
              "catalogue": true,
              "hero_details": true,
              "skin_details": true,
              "my_skins": true,
              "history": true,
              "settings": true
            }
          },
          "rewarded": {
            "enabled": $rewardedEnabled,
            "app_id": "$rewardedAppId",
            "ad_unit_id": "$rewardedUnitId",
            "reward_duration_minutes": $rewardDurationMinutes
          }$extraFields
        }
    """.trimIndent()

    @Test
    fun `parses top-level admob_config, enforces exact 60m exemption, and resolves top-level unity provider`() = runTest {
        val topLevel = canonicalConfigJson(rewardDurationMinutes = 90)
        val nested = canonicalConfigJson(enabled = false, rewardDurationMinutes = 30)
        val body = """
            {
              "ok": true,
              "active_provider": "unity",
              "unity_config": {
                "enabled": true,
                "environment": "test",
                "game_id": "5753281",
                "banner_ad_unit_id": "Banner_Android",
                "rewarded_ad_unit_id": "Rewarded_Android",
                "banner_enabled": true,
                "rewarded_enabled": true,
                "test_mode": true
              },
              "admob_config": $topLevel,
              "admob_production_ids": {
                "banner_app_id": "ca-app-pub-9999999999999999~1111111111",
                "banner_ad_unit_id": "ca-app-pub-9999999999999999/2222222222"
              },
              "settings": {
                "target_game_package": "com.mobiin.gp",
                "admob_config": $nested
              }
            }
        """.trimIndent()

        val appConfig = fakeApiClient(responseJson = body).fetchAppConfig()
        val admob = appConfig.adMobConfig
        assertNotNull(admob)
        assertTrue(admob!!.isConfigValid)
        assertTrue(admob.enabled)
        assertEquals(AdMobEnvironment.TEST, admob.environment)
        assertEquals(AdProviderType.UNITY, admob.activeProvider)
        assertEquals("5753281", admob.unityConfig.gameId)
        assertEquals("Banner_Android", admob.unityConfig.bannerAdUnitId)
        assertEquals("Rewarded_Android", admob.unityConfig.rewardedAdUnitId)
        assertEquals(60, admob.rewarded.rewardDurationMinutes)
        assertEquals(AdMobConstants.TEST_APP_ID, admob.banner.appId)
        assertEquals(AdMobConstants.TEST_BANNER_AD_UNIT_ID, admob.banner.adUnitId)
        assertEquals(AdMobConstants.TEST_REWARDED_AD_UNIT_ID, admob.rewarded.adUnitId)
        assertNotNull(appConfig.rawAdMobConfigJson)
    }

    @Test
    fun `falls back to settings admob_config when top-level field is absent`() = runTest {
        val nested = canonicalConfigJson(rewardDurationMinutes = 45)
        val body = """
            {
              "ok": true,
              "settings": {
                "target_game_package": "com.mobiin.gp",
                "admob_config": $nested
              }
            }
        """.trimIndent()

        val admob = fakeApiClient(responseJson = body).fetchAppConfig().adMobConfig!!
        assertTrue(admob.isConfigValid)
        assertEquals(60, admob.rewarded.rewardDurationMinutes)
        AdMobPlacement.entries.forEach { placement ->
            assertTrue(admob.shouldShowBanner(placement, AdMobRewardState(), nowMillis = 1_000L, nowElapsedMillis = 500L))
        }
    }

    @Test
    fun `test mode always enforces official Google test IDs even if backend sends other IDs`() = runTest {
        val configJson = canonicalConfigJson(
            environment = "test",
            bannerAppId = "ca-app-pub-1234567890123456~1234567890",
            bannerUnitId = "ca-app-pub-1234567890123456/1234567890",
            rewardedAppId = "ca-app-pub-1234567890123456~0987654321",
            rewardedUnitId = "ca-app-pub-1234567890123456/0987654321"
        )
        val dto = json.decodeFromString(AdMobConfigDto.serializer(), configJson)
        val resolved = AdMobConfigResolver.resolve(dto, AdMobConfigSource.REMOTE)

        assertEquals(AdMobEnvironment.TEST, resolved.environment)
        assertEquals(AdMobConstants.TEST_APP_ID, resolved.banner.appId)
        assertEquals(AdMobConstants.TEST_BANNER_AD_UNIT_ID, resolved.banner.adUnitId)
        assertEquals(AdMobConstants.TEST_APP_ID, resolved.rewarded.appId)
        assertEquals(AdMobConstants.TEST_REWARDED_AD_UNIT_ID, resolved.rewarded.adUnitId)
    }

    @Test
    fun `production mode uses backend IDs directly, rejects swapped unit IDs, and never substitutes test IDs`() {
        val prodAppId = "ca-app-pub-1122334455667788~9988776655"
        val prodBannerUnit = "ca-app-pub-1122334455667788/1111222233"
        val prodRewardedUnit = "ca-app-pub-1122334455667788/4444555566"

        val validProdDto = json.decodeFromString(
            AdMobConfigDto.serializer(),
            canonicalConfigJson(
                environment = "production",
                bannerAppId = prodAppId,
                bannerUnitId = prodBannerUnit,
                rewardedAppId = prodAppId,
                rewardedUnitId = prodRewardedUnit
            )
        )
        val validProd = AdMobConfigResolver.resolve(validProdDto)
        assertEquals(AdMobEnvironment.PRODUCTION, validProd.environment)
        assertEquals(prodAppId, validProd.banner.appId)
        assertEquals(prodBannerUnit, validProd.banner.adUnitId)
        assertEquals(prodRewardedUnit, validProd.rewarded.adUnitId)
        assertTrue(validProd.banner.hasUsableAdUnit)
        assertTrue(validProd.rewarded.hasUsableAdUnit)

        // Swapped/duplicate banner & rewarded unit IDs must disable both formats safely
        val duplicateProdDto = json.decodeFromString(
            AdMobConfigDto.serializer(),
            canonicalConfigJson(
                environment = "production",
                bannerAppId = prodAppId,
                bannerUnitId = prodBannerUnit,
                rewardedAppId = prodAppId,
                rewardedUnitId = prodBannerUnit
            )
        )
        val duplicateProd = AdMobConfigResolver.resolve(duplicateProdDto)
        assertFalse(duplicateProd.banner.hasUsableAdUnit)
        assertFalse(duplicateProd.rewarded.hasUsableAdUnit)

        // Invalid production IDs must disable format rather than silently substituting test IDs
        val invalidProdDto = json.decodeFromString(
            AdMobConfigDto.serializer(),
            canonicalConfigJson(
                environment = "production",
                bannerAppId = "invalid-app-id",
                bannerUnitId = "",
                rewardedAppId = prodAppId,
                rewardedUnitId = "bad-unit"
            )
        )
        val invalidProd = AdMobConfigResolver.resolve(invalidProdDto)
        assertEquals(AdMobEnvironment.PRODUCTION, invalidProd.environment)
        assertFalse(invalidProd.banner.enabled)
        assertFalse(invalidProd.banner.hasUsableAdUnit)
        assertFalse(invalidProd.rewarded.enabled)
        assertFalse(invalidProd.rewarded.hasUsableAdUnit)
        assertFalse(invalidProd.banner.adUnitId == AdMobConstants.TEST_BANNER_AD_UNIT_ID)
        assertFalse(invalidProd.rewarded.adUnitId == AdMobConstants.TEST_REWARDED_AD_UNIT_ID)
    }

    @Test
    fun `unsupported schema version, missing config, and HTTP 503 fail safely`() = runTest {
        val unsupportedDto = json.decodeFromString(
            AdMobConfigDto.serializer(),
            canonicalConfigJson(schemaVersion = 99)
        )
        val unsupported = AdMobConfigResolver.resolve(unsupportedDto)
        assertFalse(unsupported.isConfigValid)
        assertFalse(unsupported.enabled)
        AdMobPlacement.entries.forEach { placement ->
            assertFalse(unsupported.shouldShowBanner(placement, AdMobRewardState()))
        }

        val missing = fakeApiClient(responseJson = """{"ok":true,"settings":{}}""").fetchAppConfig().adMobConfig!!
        assertFalse(missing.isConfigValid)
        assertFalse(missing.enabled)

        var threw503 = false
        try {
            fakeApiClient(statusCode = 503, responseJson = """{"error":"Quota exceeded"}""").fetchAppConfig()
        } catch (e: BackendApiException) {
            threw503 = e.statusCode == 503
        }
        assertTrue(threw503)
    }

    @Test
    fun `master toggle, banner toggle, rewarded toggle, and all 7 placements gate visibility accurately`() {
        val allPlacementsEnabled = """
            {
              "schema_version": 1,
              "enabled": true,
              "environment": "test",
              "banner": {
                "enabled": true,
                "app_id": "${AdMobConstants.TEST_APP_ID}",
                "ad_unit_id": "${AdMobConstants.TEST_BANNER_AD_UNIT_ID}",
                "placements": {
                  "home": true,
                  "catalogue": false,
                  "hero_details": true,
                  "skin_details": false,
                  "my_skins": true,
                  "history": false,
                  "settings": true
                }
              },
              "rewarded": {
                "enabled": false,
                "app_id": "${AdMobConstants.TEST_APP_ID}",
                "ad_unit_id": "${AdMobConstants.TEST_REWARDED_AD_UNIT_ID}",
                "reward_duration_minutes": 60
              }
            }
        """.trimIndent()
        val cfg = AdMobConfigResolver.resolve(json.decodeFromString(AdMobConfigDto.serializer(), allPlacementsEnabled))
        val reward = AdMobRewardState()
        assertTrue(cfg.shouldShowBanner(AdMobPlacement.HOME, reward))
        assertFalse(cfg.shouldShowBanner(AdMobPlacement.CATALOGUE, reward))
        assertTrue(cfg.shouldShowBanner(AdMobPlacement.HERO_DETAILS, reward))
        assertFalse(cfg.shouldShowBanner(AdMobPlacement.SKIN_DETAILS, reward))
        assertTrue(cfg.shouldShowBanner(AdMobPlacement.MY_SKINS, reward))
        assertFalse(cfg.shouldShowBanner(AdMobPlacement.HISTORY, reward))
        assertTrue(cfg.shouldShowBanner(AdMobPlacement.SETTINGS, reward))
        assertFalse(cfg.canOfferRewardedAd(reward))

        val masterOff = cfg.copy(enabled = false)
        AdMobPlacement.entries.forEach { placement ->
            assertFalse(masterOff.shouldShowBanner(placement, reward))
        }

        val bannerOff = cfg.copy(banner = cfg.banner.copy(enabled = false))
        AdMobPlacement.entries.forEach { placement ->
            assertFalse(bannerOff.shouldShowBanner(placement, reward))
        }
    }

    @Test
    fun `verified reward immediately activates exact 60m exemption, hides all banners, deduplicates, and restores on expiry`() {
        val config = AdMobConfigResolver.resolve(
            json.decodeFromString(AdMobConfigDto.serializer(), canonicalConfigJson(rewardDurationMinutes = 60))
        )
        val wall0 = 1_700_000_000_000L
        val elapsed0 = 100_000L

        val (active, firstGranted) = AdMobRewardEngine.grantVerifiedReward(
            current = AdMobRewardState(),
            grantToken = "token-1",
            provider = "admob",
            nowWallMillis = wall0,
            nowElapsedMillis = elapsed0
        )
        assertTrue(firstGranted)
        assertTrue(active.isAdFreeActive(wall0, elapsed0))
        assertEquals(60, active.remainingMinutes(wall0 + 1_000L, elapsed0 + 1_000L))
        assertEquals(wall0 + 3_600_000L, active.adFreeExpiresAtMillis)
        assertEquals(elapsed0 + 3_600_000L, active.adFreeExpiresAtElapsedMillis)
        assertEquals("admob", active.lastRewardProvider)

        // All 7 banner placements hidden during exemption
        AdMobPlacement.entries.forEach { placement ->
            assertFalse(config.shouldShowBanner(placement, active, wall0 + 1_800_000L, elapsed0 + 1_800_000L))
        }
        assertFalse(config.canOfferRewardedAd(active, wall0 + 1_800_000L, elapsed0 + 1_800_000L))

        // Duplicate token rejected
        val (deduped, secondGranted) = AdMobRewardEngine.grantVerifiedReward(
            current = active,
            grantToken = "token-1",
            provider = "admob",
            nowWallMillis = wall0 + 10_000L,
            nowElapsedMillis = elapsed0 + 10_000L
        )
        assertFalse(secondGranted)
        assertEquals(active.adFreeExpiresAtMillis, deduped.adFreeExpiresAtMillis)

        // After expiry, banners return and rewarded ads become eligible again
        val afterWall = wall0 + 3_600_001L
        val afterElapsed = elapsed0 + 3_600_001L
        val pruned = AdMobRewardEngine.reconcileAndPrune(deduped, afterWall, afterElapsed)
        assertFalse(pruned.isAdFreeActive(afterWall, afterElapsed))
        assertEquals(0L, pruned.adFreeExpiresAtMillis)
        AdMobPlacement.entries.forEach { placement ->
            assertTrue(config.shouldShowBanner(placement, pruned, afterWall, afterElapsed))
        }
        assertTrue(config.canOfferRewardedAd(pruned, afterWall, afterElapsed))
    }

    @Test
    fun `DataStore persists cached config and tamper-resistant reward anchors across repository instances`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo1 = PreferencesRepository(context)
        val rawJson = canonicalConfigJson(rewardDurationMinutes = 60)
        repo1.saveCachedAdMobConfigJson(rawJson)

        val rewardState = AdMobRewardState(
            pendingRewardDurationMinutes = 0,
            adFreeExpiresAtMillis = 1_700_003_600_000L,
            adFreeGrantedAtMillis = 1_700_000_000_000L,
            adFreeExpiresAtElapsedMillis = 3_700_000L,
            lastSeenWallMillis = 1_700_000_100_000L,
            lastSeenElapsedMillis = 200_000L,
            lastGrantToken = "grant-xyz",
            redeemedTokens = setOf("grant-abc", "grant-xyz"),
            lastRewardProvider = "unity"
        )
        repo1.saveAdMobRewardState(rewardState)

        val repo2 = PreferencesRepository(context)
        val cachedConfig = repo2.loadCachedAdMobConfig()
        assertNotNull(cachedConfig)
        assertEquals(AdMobConfigSource.CACHE, cachedConfig!!.source)
        assertEquals(60, cachedConfig.rewarded.rewardDurationMinutes)

        val loaded = repo2.loadAdMobRewardState()
        assertEquals(1_700_003_600_000L, loaded.adFreeExpiresAtMillis)
        assertEquals(1_700_000_000_000L, loaded.adFreeGrantedAtMillis)
        assertEquals(3_700_000L, loaded.adFreeExpiresAtElapsedMillis)
        assertEquals(1_700_000_100_000L, loaded.lastSeenWallMillis)
        assertEquals(200_000L, loaded.lastSeenElapsedMillis)
        assertEquals("grant-xyz", loaded.lastGrantToken)
        assertTrue("grant-abc" in loaded.redeemedTokens)
        assertTrue("grant-xyz" in loaded.redeemedTokens)
        assertEquals("unity", loaded.lastRewardProvider)
    }

    @Test
    fun `read-only AdFreeStatusCard renders free-access copy and active countdown accurately`() {
        val activeWall = 10_000_000L
        val activeElapsed = 500_000L
        val state = mutableStateOf(
            RewardedAdUiState(
                isRewardedEnabled = true,
                configuredDurationMinutes = 60,
                nowMillis = activeWall,
                nowElapsedMillis = activeElapsed
            )
        )

        composeTestRule.setContent {
            BgmInjectTheme {
                AdFreeStatusCard(uiState = state.value)
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("ad_free_status_card").assertIsDisplayed()
        composeTestRule.onNodeWithText("Ad-Supported Free Access").assertIsDisplayed()
        composeTestRule.onNodeWithText(AdMobConstants.MANDATORY_REWARD_MESSAGE).assertIsDisplayed()
        composeTestRule.onNodeWithTag("watch_optional_rewarded_ad_button").assertDoesNotExist()

        composeTestRule.runOnUiThread {
            state.value = state.value.copy(
                rewardState = AdMobRewardState(
                    adFreeExpiresAtMillis = activeWall + 42L * 60_000L,
                    adFreeExpiresAtElapsedMillis = activeElapsed + 42L * 60_000L,
                    lastSeenWallMillis = activeWall,
                    lastSeenElapsedMillis = activeElapsed
                )
            )
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Ad-Free Active • 42m 00s").assertIsDisplayed()
    }
}
