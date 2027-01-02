package com.example

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.example.core.model.AppUpdateBanner
import com.example.core.model.CompatibilityStatus
import com.example.core.model.GameDestinationStatus
import com.example.core.model.GameTarget
import com.example.core.model.Hero
import com.example.core.model.HeroRole
import com.example.core.model.InjectionAdGate
import com.example.core.model.InjectionAdGateState
import com.example.core.model.InjectionAdStep
import com.example.core.model.InjectionAdTapAction
import com.example.core.model.PublicationStatus
import com.example.core.model.Skin
import com.example.core.model.SkinPackage
import com.example.core.model.StorageAccessState
import com.example.core.model.StorageMode
import com.example.data.remote.BackendConfig
import com.example.data.remote.NeonApiClient
import com.example.ui.components.AppUpdateBannerCard
import com.example.ui.components.CircularHeroPortrait
import com.example.ui.components.InjectionConfirmationDialog
import com.example.ui.theme.BgmInjectTheme
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AdGateAndUpdateBannerTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private fun fakeApiClient(responseJson: String): NeonApiClient {
        val interceptor = Interceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(responseJson.toResponseBody("application/json".toMediaType()))
                .build()
        }
        return NeonApiClient(
            okHttpClient = OkHttpClient.Builder().addInterceptor(interceptor).build(),
            baseUrlProvider = { "https://bgminject.ai.studio" },
            configuredProvider = { true }
        )
    }

    private fun sampleHero(portraitUrl: String? = null) = Hero(
        id = "hero-1",
        slug = "tigreal",
        name = "Tigreal",
        title = "Warrior of Dawn",
        roles = listOf(HeroRole.TANK),
        portraitUrl = portraitUrl,
        splashUrl = null
    )

    private fun sampleSkin(
        id: String = "skin-1",
        pkgId: String = "pkg-1",
        name: String = "Lightborn Defender"
    ): Skin {
        val pkg = SkinPackage(
            id = pkgId,
            skinId = id,
            storagePath = "packages/tigreal/lightborn.zip",
            version = "1.0.0",
            fileSize = 1024L,
            sha256Checksum = "a".repeat(64),
            compatibilityStatus = CompatibilityStatus.COMPATIBLE,
            publicationStatus = PublicationStatus.PUBLISHED,
            storageVerified = true,
            downloadAvailable = true
        )
        return Skin(
            id = id,
            heroId = "hero-1",
            heroName = "Tigreal",
            name = name,
            rarity = "Lightborn",
            artworkUrl = null,
            isFeatured = false,
            installCount = 42L,
            isPublished = true,
            createdAt = "2026-01-01T00:00:00Z",
            activePackage = pkg
        )
    }

    @Test
    fun `ad gate enforces two step smartlink flow and prevents duplicate browser launches`() {
        val initial = InjectionAdGateState()
        assertEquals(
            "Watch Ads and Inject",
            initial.buttonLabelFor("skin-1", "pkg-1")
        )

        val (waiting, firstAction) = InjectionAdGate.onPrimaryTap(initial, "skin-1", "pkg-1")
        assertEquals(
            InjectionAdTapAction.OpenSmartlink(InjectionAdGate.ADSTERRA_SMARTLINK_URL),
            firstAction
        )
        assertEquals(InjectionAdStep.WAITING_FOR_RETURN, waiting.step)
        assertTrue(waiting.isWaitingForReturn("skin-1", "pkg-1"))
        assertEquals("Watch Ads and Inject", waiting.buttonLabelFor("skin-1", "pkg-1"))

        val (stillWaiting, duplicateAction) = InjectionAdGate.onPrimaryTap(waiting, "skin-1", "pkg-1")
        assertEquals(InjectionAdTapAction.IgnoreDuplicateTap, duplicateAction)
        assertEquals(InjectionAdStep.WAITING_FOR_RETURN, stillWaiting.step)

        val ready = InjectionAdGate.onBrowserReturn(stillWaiting)
        assertEquals(InjectionAdStep.READY_TO_INJECT, ready.step)
        assertTrue(ready.isReadyToInject("skin-1", "pkg-1"))
        assertEquals("Inject", ready.buttonLabelFor("skin-1", "pkg-1"))

        val (resetAfterSecondTap, secondAction) = InjectionAdGate.onPrimaryTap(ready, "skin-1", "pkg-1")
        assertEquals(InjectionAdTapAction.ProceedToInject, secondAction)
        assertEquals(InjectionAdStep.REQUIRES_AD, resetAfterSecondTap.step)
        assertNull(resetAfterSecondTap.skinId)
        assertEquals("Watch Ads and Inject", resetAfterSecondTap.buttonLabelFor("skin-1", "pkg-1"))
    }

    @Test
    fun `ad gate resets on skin or package switch, browser launch failure, and explicit reset`() {
        val (_, _) = InjectionAdGate.onPrimaryTap(InjectionAdGateState(), "skin-1", "pkg-1")
        val readyForSkin1 = InjectionAdGate.onBrowserReturn(
            InjectionAdGateState(skinId = "skin-1", packageId = "pkg-1", step = InjectionAdStep.WAITING_FOR_RETURN)
        )
        assertEquals("Inject", readyForSkin1.buttonLabelFor("skin-1", "pkg-1"))
        assertEquals("Watch Ads and Inject", readyForSkin1.buttonLabelFor("skin-2", "pkg-2"))

        val (switchedState, switchedAction) = InjectionAdGate.onPrimaryTap(readyForSkin1, "skin-2", "pkg-2")
        assertTrue(switchedAction is InjectionAdTapAction.OpenSmartlink)
        assertEquals("skin-2", switchedState.skinId)
        assertEquals("pkg-2", switchedState.packageId)
        assertEquals(InjectionAdStep.WAITING_FOR_RETURN, switchedState.step)

        val (pkgSwitchedState, pkgSwitchedAction) = InjectionAdGate.onPrimaryTap(readyForSkin1, "skin-1", "pkg-99")
        assertTrue(pkgSwitchedAction is InjectionAdTapAction.OpenSmartlink)
        assertEquals("pkg-99", pkgSwitchedState.packageId)

        val reverted = InjectionAdGate.onBrowserLaunchFailed(switchedState)
        assertEquals(InjectionAdStep.REQUIRES_AD, reverted.step)
        assertEquals("Watch Ads and Inject", reverted.buttonLabelFor("skin-2", "pkg-2"))

        val cleared = InjectionAdGate.reset()
        assertEquals(InjectionAdStep.REQUIRES_AD, cleared.step)
        assertNull(cleared.skinId)
        assertNull(cleared.packageId)

        // ON_RESUME without prior smartlink tap stays REQUIRES_AD
        assertEquals(InjectionAdStep.REQUIRES_AD, InjectionAdGate.onBrowserReturn(cleared).step)
    }

    @Test
    fun `strict HTTPS sanitization allows HTTPS and rejects unsafe or legacy Supabase URLs`() {
        assertEquals(
            "https://bgminject.ai.studio/releases/latest.apk",
            BackendConfig.sanitizeStrictHttpsUrl("  https://bgminject.ai.studio/releases/latest.apk  ")
        )
        assertEquals(
            "https://bgminject.ai.studio/api/assets/banner-1",
            BackendConfig.resolveHttpsAssetUrl("/api/assets/banner-1", "https://bgminject.ai.studio")
        )
        assertNull(BackendConfig.sanitizeStrictHttpsUrl("http://bgminject.ai.studio/app.apk"))
        assertNull(BackendConfig.sanitizeStrictHttpsUrl("javascript:alert(1)"))
        assertNull(BackendConfig.sanitizeStrictHttpsUrl("data:text/html,hi"))
        assertNull(BackendConfig.sanitizeStrictHttpsUrl("file:///sdcard/app.apk"))
        assertNull(BackendConfig.sanitizeStrictHttpsUrl("intent://example#Intent;end"))
        assertNull(BackendConfig.sanitizeStrictHttpsUrl("https:///missing-host"))
        assertNull(BackendConfig.sanitizeStrictHttpsUrl("https://abc.supabase.co/storage/v1/object/a.apk"))
        assertNull(BackendConfig.resolveHttpsAssetUrl("http://cdn.example.com/banner.png", "https://bgminject.ai.studio"))
        assertNull(BackendConfig.resolveHttpsAssetUrl("/api/assets/banner-1", "http://insecure.example.com"))

        val badBanner = AppUpdateBanner(
            enabled = true,
            showInAndroid = true,
            title = "Update",
            actionUrl = "https:///no-host"
        )
        assertFalse(badBanner.hasValidHttpsActionUrl)
    }

    @Test
    fun `settings API parses enabled, disabled, hidden, missing image, and sanitized update banner`() = runTest {
        val enabledJson = """
            {
              "ok": true,
              "settings": {
                "target_game_package": "com.mobiin.gp",
                "update_banner": {
                  "enabled": true,
                  "show_in_android": true,
                  "image_url": "/api/assets/update-banner.png",
                  "title": "bgminject v1.1 Available",
                  "message": "Includes faster patching and improved stability.",
                  "action_label": "Download Update",
                  "action_url": "https://bgminject.ai.studio/downloads/bgminject-1.1.apk"
                }
              }
            }
        """.trimIndent()
        val enabledBanner = fakeApiClient(enabledJson).fetchAppConfig().updateBanner
        assertTrue(enabledBanner != null && enabledBanner.shouldDisplay)
        assertEquals("https://bgminject.ai.studio/api/assets/update-banner.png", enabledBanner!!.imageUrl)
        assertEquals("bgminject v1.1 Available", enabledBanner.title)
        assertEquals("Download Update", enabledBanner.effectiveActionLabel)
        assertTrue(enabledBanner.hasValidHttpsActionUrl)

        val disabledJson = """
            {
              "ok": true,
              "settings": {
                "update_banner": {
                  "enabled": false,
                  "show_in_android": true,
                  "title": "Hidden Banner",
                  "action_url": "https://bgminject.ai.studio/app.apk"
                }
              }
            }
        """.trimIndent()
        val disabledBanner = fakeApiClient(disabledJson).fetchAppConfig().updateBanner
        assertFalse(disabledBanner!!.shouldDisplay)

        val hiddenInAndroidJson = """
            {
              "ok": true,
              "settings": {
                "app_update_banner": {
                  "enabled": true,
                  "show_in_android": false,
                  "title": "Web Only Banner"
                }
              }
            }
        """.trimIndent()
        assertFalse(fakeApiClient(hiddenInAndroidJson).fetchAppConfig().updateBanner!!.shouldDisplay)

        val invalidUrlMissingImageJson = """
            {
              "ok": true,
              "update_banner": {
                "enabled": true,
                "show_in_android": true,
                "image_url": "http://insecure.example.com/banner.png",
                "title": "Security Update",
                "message": "Please update when ready.",
                "action_label": "",
                "action_url": "javascript:alert(1)"
              }
            }
        """.trimIndent()
        val sanitizedBanner = fakeApiClient(invalidUrlMissingImageJson).fetchAppConfig().updateBanner!!
        assertTrue(sanitizedBanner.shouldDisplay)
        assertNull(sanitizedBanner.imageUrl)
        assertNull(sanitizedBanner.actionUrl)
        assertFalse(sanitizedBanner.hasValidHttpsActionUrl)
        assertEquals("Update Now", sanitizedBanner.effectiveActionLabel)

        val noBannerJson = """
            {
              "ok": true,
              "settings": {
                "target_game_package": "com.mobiin.gp",
                "promotional_banners": []
              }
            }
        """.trimIndent()
        assertNull(fakeApiClient(noBannerJson).fetchAppConfig().updateBanner)
    }

    @Test
    fun `update banner card renders only when enabled and opens valid HTTPS URL`() {
        var openedUrl: String? = null
        val banner = AppUpdateBanner(
            enabled = true,
            showInAndroid = true,
            imageUrl = null,
            title = "New Release Ready",
            message = "Tap below to open the update page.",
            actionLabel = "Get Update",
            actionUrl = "https://bgminject.ai.studio/releases/v1.1"
        )

        composeTestRule.setContent {
            BgmInjectTheme {
                AppUpdateBannerCard(
                    banner = banner,
                    onOpenActionUrl = { openedUrl = it }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("app_update_banner").assertIsDisplayed()
        composeTestRule.onNodeWithText("New Release Ready").assertIsDisplayed()
        composeTestRule.onNodeWithTag("app_update_banner_action").assertIsDisplayed().performClick()
        assertEquals("https://bgminject.ai.studio/releases/v1.1", openedUrl)
    }

    @Test
    fun `update banner card stays hidden when disabled or hidden in Android`() {
        val disabled = AppUpdateBanner(
            enabled = false,
            showInAndroid = true,
            title = "Should Not Show"
        )
        composeTestRule.setContent {
            BgmInjectTheme {
                AppUpdateBannerCard(
                    banner = disabled,
                    onOpenActionUrl = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("app_update_banner").assertDoesNotExist()
    }

    @Test
    fun `circular hero portrait renders initials fallback cleanly with null image`() {
        composeTestRule.setContent {
            BgmInjectTheme {
                CircularHeroPortrait(
                    imageUrl = null,
                    heroName = "Yi Sun-shin",
                    size = 64.dp
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("YI").assertIsDisplayed()
    }

    @Test
    fun `injection confirmation dialog switches primary button from Watch Ads and Inject to Inject`() {
        val hero = sampleHero(portraitUrl = null)
        val skin = sampleSkin()
        val dests = mapOf(
            GameTarget.MOBA to GameDestinationStatus(
                target = GameTarget.MOBA,
                isInstalled = true,
                isAccessible = true,
                verifiedAssetsPath = GameTarget.MOBA.fixedAssetsPath
            ),
            GameTarget.MOBILE to GameDestinationStatus(target = GameTarget.MOBILE)
        )
        val storageState = StorageAccessState.Granted(
            locationLabel = "Shizuku",
            isGameInstalled = true,
            targetGame = GameTarget.MOBA,
            verifiedDestinationPath = GameTarget.MOBA.fixedAssetsPath.orEmpty(),
            activeMode = StorageMode.SHIZUKU
        )

        val adState = androidx.compose.runtime.mutableStateOf(InjectionAdGateState())
        composeTestRule.setContent {
            BgmInjectTheme {
                InjectionConfirmationDialog(
                    hero = hero,
                    skin = skin,
                    selectedGame = GameTarget.MOBA,
                    gameDestinations = dests,
                    storageState = storageState,
                    adGateState = adState.value,
                    onSelectGame = {},
                    onRefreshDestinations = {},
                    onSetupStorageAccess = {},
                    onConfirmInject = {
                        adState.value = InjectionAdGate.onPrimaryTap(adState.value, skin.id, skin.activePackage?.id).first
                    },
                    onDismiss = {}
                )
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("confirm_inject_button")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()
            .assertTextContains("Watch Ads and Inject")
            .performClick()

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("confirm_inject_button")
            .performScrollTo()
            .assertIsNotEnabled()
            .assertTextContains("Watch Ads and Inject")

        composeTestRule.runOnUiThread {
            adState.value = InjectionAdGate.onBrowserReturn(adState.value)
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("confirm_inject_button")
            .performScrollTo()
            .assertIsEnabled()
            .assertTextContains("Inject")
    }
}
