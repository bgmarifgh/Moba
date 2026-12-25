package com.example

import android.content.Context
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
import com.example.core.model.RewardedAdUiState
import com.example.data.local.PreferencesRepository
import com.example.data.remote.AdMobConfigDto
import com.example.data.remote.BackendApiException
import com.example.data.remote.NeonApiClient
import com.example.ui.components.OptionalRewardedAdCard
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
        schemaVersion: Int = 1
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
          }
        }
    """.trimIndent()

    @Test
    fun `parses top-level admob_config first and ignores private admob_production_ids`() = runTest {
        val topLevel = canonicalConfigJson(rewardDurationMinutes = 90)
        val nested = canonicalConfigJson(enabled = false, rewardDurationMinutes = 30)
        val body = """
            {
              "ok": true,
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
        assertEquals(90, admob.rewarded.rewardDurationMinutes)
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
        assertEquals(45, admob.rewarded.rewardDurationMinutes)
        AdMobPlacement.entries.forEach { placement ->
            assertTrue(admob.shouldShowBanner(placement, AdMobRewardState(), nowMillis = 1_000L))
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
    fun `production mode uses backend IDs directly and never silently substitutes test IDs`() {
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

        // Master toggle off disables all 7 banners
        val masterOff = cfg.copy(enabled = false)
        AdMobPlacement.entries.forEach { placement ->
            assertFalse(masterOff.shouldShowBanner(placement, reward))
        }

        // Banner toggle off disables all 7 banners
        val bannerOff = cfg.copy(banner = cfg.banner.copy(enabled = false))
        AdMobPlacement.entries.forEach { placement ->
            assertFalse(bannerOff.shouldShowBanner(placement, reward))
        }
    }

    @Test
    fun `reward callback stores pending reward, deduplicates, starts timer on first injection, hides all 7 banners, and restores on expiry`() {
        val config = AdMobConfigResolver.resolve(
            json.decodeFromString(AdMobConfigDto.serializer(), canonicalConfigJson(rewardDurationMinutes = 60))
        )
        val t0 = 1_700_000_000_000L

        // 1. Watching rewarded ad grants pending reward WITHOUT starting the timer
        val (pending, firstGranted) = AdMobRewardEngine.grantPendingReward(
            current = AdMobRewardState(),
            durationMinutes = 60,
            grantToken = "token-1"
        )
        assertTrue(firstGranted)
        assertTrue(pending.hasPendingReward)
        assertEquals(60, pending.pendingRewardDurationMinutes)
        assertEquals(0L, pending.adFreeExpiresAtMillis)
        assertFalse(pending.isAdFreeActive(t0))

        // Banners stay visible until the first injection starts the timer
        AdMobPlacement.entries.forEach { placement ->
            assertTrue(config.shouldShowBanner(placement, pending, t0))
        }

        // 2. Duplicate callback with same token is ignored
        val (deduped, secondGranted) = AdMobRewardEngine.grantPendingReward(
            current = pending,
            durationMinutes = 120,
            grantToken = "token-1"
        )
        assertFalse(secondGranted)
        assertEquals(60, deduped.pendingRewardDurationMinutes)

        // 3. First injection after reward starts the 1-hour ad-free countdown
        val activation = AdMobRewardEngine.consumePendingRewardOnFirstInjection(deduped, nowMillis = t0)
        assertTrue(activation.timerStarted)
        assertEquals(60, activation.activatedDurationMinutes)
        assertFalse(activation.state.hasPendingReward)
        assertEquals(t0 + 60L * 60_000L, activation.state.adFreeExpiresAtMillis)
        assertTrue(activation.state.isAdFreeActive(t0 + 1_000L))
        assertEquals(60, activation.state.remainingMinutes(t0 + 1_000L))

        // 4. All 7 banner placements are hidden while ad-free is active
        AdMobPlacement.entries.forEach { placement ->
            assertFalse(config.shouldShowBanner(placement, activation.state, t0 + 30L * 60_000L))
        }
        assertFalse(config.canOfferRewardedAd(activation.state, t0 + 30L * 60_000L))

        // 5. After expiry, banners return and user can optionally watch another rewarded ad
        val afterExpiry = t0 + 60L * 60_000L + 1L
        val pruned = AdMobRewardEngine.pruneExpired(activation.state, afterExpiry)
        assertFalse(pruned.isAdFreeActive(afterExpiry))
        assertEquals(0L, pruned.adFreeExpiresAtMillis)
        AdMobPlacement.entries.forEach { placement ->
            assertTrue(config.shouldShowBanner(placement, pruned, afterExpiry))
        }
        assertTrue(config.canOfferRewardedAd(pruned, afterExpiry))

        // 6. Unlimited injection without watching ads always works cleanly
        val noRewardCheck = AdMobRewardEngine.consumePendingRewardOnFirstInjection(pruned, afterExpiry)
        assertFalse(noRewardCheck.timerStarted)
        assertEquals(0L, noRewardCheck.state.adFreeExpiresAtMillis)
    }

    @Test
    fun `DataStore persists cached AdMob config and rewarded ad state across repository instances`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo1 = PreferencesRepository(context)
        val rawJson = canonicalConfigJson(rewardDurationMinutes = 75)
        repo1.saveCachedAdMobConfigJson(rawJson)

        val pendingState = AdMobRewardState(
            pendingRewardDurationMinutes = 75,
            adFreeExpiresAtMillis = 0L,
            lastGrantToken = "grant-xyz"
        )
        repo1.saveAdMobRewardState(pendingState)

        // Simulate app restart with a fresh repository handle
        val repo2 = PreferencesRepository(context)
        val cachedConfig = repo2.loadCachedAdMobConfig()
        assertNotNull(cachedConfig)
        assertEquals(AdMobConfigSource.CACHE, cachedConfig!!.source)
        assertEquals(75, cachedConfig.rewarded.rewardDurationMinutes)

        val loadedReward = repo2.loadAdMobRewardState()
        assertEquals(75, loadedReward.pendingRewardDurationMinutes)
        assertEquals("grant-xyz", loadedReward.lastGrantToken)

        // Clean up active state persistence check
        val activeState = AdMobRewardState(
            pendingRewardDurationMinutes = 0,
            adFreeExpiresAtMillis = 9_999_999_999_999L,
            lastGrantToken = "grant-xyz"
        )
        repo2.saveAdMobRewardState(activeState)
        assertEquals(9_999_999_999_999L, repo1.loadAdMobRewardState().adFreeExpiresAtMillis)
    }

    @Test
    fun `optional rewarded ad card renders idle, pending, and active states accurately`() {
        val activeNow = 10_000_000L
        val state = androidx.compose.runtime.mutableStateOf(
            RewardedAdUiState(
                isRewardedEnabled = true,
                configuredDurationMinutes = 60,
                nowMillis = activeNow
            )
        )

        composeTestRule.setContent {
            BgmInjectTheme {
                OptionalRewardedAdCard(
                    uiState = state.value,
                    onWatchOptionalAd = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("optional_rewarded_ad_card").assertIsDisplayed()
        composeTestRule.onNodeWithTag("watch_optional_rewarded_ad_button").assertIsDisplayed()

        // Pending reward state: timer NOT started yet
        composeTestRule.runOnUiThread {
            state.value = state.value.copy(
                rewardState = AdMobRewardState(pendingRewardDurationMinutes = 60)
            )
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("1 hour Ad-Free Ready").assertIsDisplayed()
        composeTestRule.onNodeWithTag("watch_optional_rewarded_ad_button").assertDoesNotExist()

        // Active ad-free state: shows remaining minutes
        composeTestRule.runOnUiThread {
            state.value = state.value.copy(
                rewardState = AdMobRewardState(
                    pendingRewardDurationMinutes = 0,
                    adFreeExpiresAtMillis = activeNow + 42L * 60_000L
                )
            )
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Ad-Free Active • 42m left").assertIsDisplayed()
    }
}
