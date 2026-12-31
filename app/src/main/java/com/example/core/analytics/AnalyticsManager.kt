package com.example.core.analytics

import android.app.Application
import android.util.Log
import com.posthog.PostHog
import com.posthog.android.PostHogAndroid
import com.posthog.android.PostHogAndroidConfig

object AnalyticsManager {
    private const val TAG = "AnalyticsManager"
    private const val POSTHOG_PROJECT_ID = "859119"
    private const val POSTHOG_HOST = "https://us.i.posthog.com"

    private var isInitialized = false

    fun initialize(application: Application) {
        if (isInitialized) return
        runCatching {
            val config = PostHogAndroidConfig(
                projectToken = POSTHOG_PROJECT_ID,
                host = POSTHOG_HOST
            ).apply {
                captureApplicationLifecycleEvents = false
                captureScreenViews = false
                debug = false
            }
            PostHogAndroid.setup(application, config)
            isInitialized = true
            trackEvent("app_opened")
            trackEvent("app_session_started")
        }.onFailure { err ->
            Log.w(TAG, "Failed to initialize PostHog analytics: ${err.message}")
        }
    }

    fun trackEvent(event: String, properties: Map<String, Any?> = emptyMap()) {
        if (!isInitialized) return
        runCatching {
            val sanitized = properties.filterValues { it != null } as Map<String, Any>
            PostHog.capture(event, properties = sanitized)
        }.onFailure { err ->
            Log.w(TAG, "Failed to track event '$event': ${err.message}")
        }
    }

    // Specific tracking helpers conforming to privacy requirements (anonymous, non-sensitive properties)
    fun trackHomeViewed() = trackEvent("home_viewed", mapOf("screen" to "home"))
    fun trackHeroListViewed() = trackEvent("hero_list_viewed", mapOf("screen" to "heroes"))
    fun trackHeroSelected(heroId: String, heroName: String) = trackEvent("hero_selected", mapOf("hero_id" to heroId, "hero_name" to heroName))
    fun trackSkinListViewed(heroId: String) = trackEvent("skin_list_viewed", mapOf("hero_id" to heroId, "screen" to "hero_detail"))
    fun trackSkinSelected(skinId: String, skinName: String) = trackEvent("skin_selected", mapOf("skin_id" to skinId, "skin_name" to skinName))

    fun trackSkinDownloadStarted(skinId: String, version: String) = trackEvent("skin_download_started", mapOf("skin_id" to skinId, "version" to version))
    fun trackSkinDownloadCompleted(skinId: String, version: String) = trackEvent("skin_download_completed", mapOf("skin_id" to skinId, "version" to version))
    fun trackSkinDownloadFailed(skinId: String, error: String) = trackEvent("skin_download_failed", mapOf("skin_id" to skinId, "error_category" to error))

    fun trackSkinInstallStarted(skinId: String, targetGame: String) = trackEvent("skin_install_started", mapOf("skin_id" to skinId, "target_game" to targetGame))
    fun trackSkinInstallCompleted(skinId: String, targetGame: String) = trackEvent("skin_install_completed", mapOf("skin_id" to skinId, "target_game" to targetGame))
    fun trackSkinInstallFailed(skinId: String, error: String) = trackEvent("skin_install_failed", mapOf("skin_id" to skinId, "error_category" to error))

    fun trackHistoryViewed() = trackEvent("history_viewed", mapOf("screen" to "history"))
    fun trackSettingsViewed() = trackEvent("settings_viewed", mapOf("screen" to "settings"))

    fun trackAdRequested(network: String, format: String) = trackEvent("ad_requested", mapOf("ad_network" to network, "ad_format" to format))
    fun trackAdLoaded(network: String, format: String) = trackEvent("ad_loaded", mapOf("ad_network" to network, "ad_format" to format))
    fun trackAdLoadFailed(network: String, format: String, error: String) = trackEvent("ad_load_failed", mapOf("ad_network" to network, "ad_format" to format, "error_category" to error))
    fun trackAdImpression(network: String, format: String) = trackEvent("ad_impression", mapOf("ad_network" to network, "ad_format" to format))
    fun trackAdClicked(network: String, format: String) = trackEvent("ad_clicked", mapOf("ad_network" to network, "ad_format" to format))

    fun trackRewardedAdStarted(network: String) = trackEvent("rewarded_ad_started", mapOf("ad_network" to network, "ad_format" to "rewarded"))
    fun trackRewardedAdCompleted(network: String) = trackEvent("rewarded_ad_completed", mapOf("ad_network" to network, "ad_format" to "rewarded"))
    fun trackRewardGranted(network: String, durationMinutes: Int) = trackEvent("reward_granted", mapOf("ad_network" to network, "reward_duration_minutes" to durationMinutes))

    fun trackAppError(category: String, message: String) = trackEvent("app_error", mapOf("error_category" to category, "error_message" to message.take(100)))
}
