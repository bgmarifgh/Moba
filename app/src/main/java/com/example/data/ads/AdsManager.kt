package com.example.data.ads

import android.app.Activity
import android.content.Context
import android.util.Log
import com.example.core.model.AdMobConfig
import com.example.core.model.AdMobPlacement
import com.example.core.model.AdMobRewardState
import com.example.core.model.AdProviderType
import com.example.core.model.RewardedAdLoadStatus
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Central advertising manager coordinating Google AdMob and Unity Ads.
 *
 * Strictly enforces:
 * - Manual provider selection from Neon backend (no mediation, no bidding, no silent fallback).
 * - Never substitutes a banner or interstitial for a mandatory rewarded video.
 * - Single-flight rewarded presentation (prevents duplicate windows or duplicate rewards).
 * - Single initialization order per active provider.
 */
class AdsManager(context: Context) {

    val adMobManager = AdMobManager(context)
    val unityAdsManager = UnityAdsManager(context)

    private val rewardedFlowActive = AtomicBoolean(false)

    fun loadStatusFor(provider: AdProviderType): StateFlow<RewardedAdLoadStatus> =
        when (provider) {
            AdProviderType.ADMOB -> adMobManager.loadStatus
            AdProviderType.UNITY -> unityAdsManager.loadStatus
        }

    fun statusMessageFor(provider: AdProviderType): StateFlow<String?> =
        when (provider) {
            AdProviderType.ADMOB -> adMobManager.statusMessage
            AdProviderType.UNITY -> unityAdsManager.statusMessage
        }

    fun applyConfigAndInitialize(config: AdMobConfig) {
        if (!config.isConfigValid || !config.enabled) {
            Log.i(TAG, "Ads disabled or invalid config; skipping SDK init.")
            return
        }
        when (config.activeProvider) {
            AdProviderType.UNITY -> {
                if (config.unityConfig.hasUsableGameId) {
                    Log.i(
                        TAG,
                        "Active provider: UNITY (gameId=${config.unityConfig.gameId}, testMode=${config.unityConfig.testMode}, " +
                            "banner=${config.unityConfig.bannerAdUnitId}, rewarded=${config.unityConfig.rewardedAdUnitId})"
                    )
                    unityAdsManager.initializeIfNeeded(
                        gameId = config.unityConfig.gameId,
                        isTestMode = config.unityConfig.testMode
                    )
                } else {
                    Log.w(TAG, "Unity selected but configuration is invalid/disabled.")
                }
            }
            AdProviderType.ADMOB -> {
                if (config.banner.hasUsableAdUnit || config.rewarded.hasUsableAdUnit) {
                    Log.i(
                        TAG,
                        "Active provider: ADMOB (env=${config.environment.raw}, " +
                            "bannerEnabled=${config.banner.enabled}, rewardedEnabled=${config.rewarded.enabled})"
                    )
                    adMobManager.initializeIfNeeded()
                }
            }
        }
    }

    fun preloadRewardedIfEligible(
        config: AdMobConfig,
        rewardState: AdMobRewardState,
        nowWallMillis: Long,
        nowElapsedMillis: Long
    ) {
        val eligible = config.canOfferRewardedAd(rewardState, nowWallMillis, nowElapsedMillis)
        when (config.activeProvider) {
            AdProviderType.UNITY -> {
                unityAdsManager.preloadRewardedAd(
                    gameId = config.unityConfig.gameId,
                    isTestMode = config.unityConfig.testMode,
                    placementId = config.unityConfig.rewardedAdUnitId,
                    enabled = eligible
                )
            }
            AdProviderType.ADMOB -> {
                adMobManager.preloadRewardedAd(
                    adUnitId = config.rewarded.adUnitId,
                    enabled = eligible
                )
            }
        }
    }

    fun isBannerEligible(
        placement: AdMobPlacement,
        config: AdMobConfig,
        rewardState: AdMobRewardState,
        nowWallMillis: Long,
        nowElapsedMillis: Long
    ): Boolean = config.shouldShowBanner(placement, rewardState, nowWallMillis, nowElapsedMillis)

    /**
     * Mandatory rewarded video gate before skin injection.
     *
     * Guarantees:
     * - Never runs two rewarded videos concurrently.
     * - Calls onVerifiedReward AT MOST ONCE per verified SDK reward callback.
     * - Calls onCancelledEarly if user closes/skips early (no reward, no injection).
     * - Calls onFailed on no-fill, init failure, network error, or show error (no reward, no injection).
     * - NEVER falls back to banners or interstitials.
     */
    fun showMandatoryRewardedForInjection(
        activity: Activity,
        config: AdMobConfig,
        anonymousUserId: String?,
        onVerifiedReward: (grantToken: String, providerRaw: String) -> Unit,
        onCancelledEarly: (String) -> Unit,
        onFailed: (String) -> Unit
    ) {
        if (!config.isConfigValid || !config.enabled || !config.isRewardedAvailableForActiveProvider()) {
            onFailed("Video advertisements are temporarily unavailable. Please retry in a moment.")
            return
        }

        if (!rewardedFlowActive.compareAndSet(false, true)) {
            Log.d(TAG, "Rewarded injection flow already active; ignoring duplicate tap.")
            return
        }

        val outcomeDelivered = AtomicBoolean(false)
        val provider = config.activeProvider

        when (provider) {
            AdProviderType.UNITY -> {
                val unity = config.unityConfig
                unityAdsManager.loadAndShowRewardedAd(
                    activity = activity,
                    gameId = unity.gameId,
                    isTestMode = unity.testMode,
                    placementId = unity.rewardedAdUnitId,
                    onRewardEarned = { grantToken ->
                        if (outcomeDelivered.compareAndSet(false, true)) {
                            rewardedFlowActive.set(false)
                            onVerifiedReward(grantToken, AdProviderType.UNITY.raw)
                        }
                    },
                    onUnavailable = { message ->
                        if (outcomeDelivered.compareAndSet(false, true)) {
                            rewardedFlowActive.set(false)
                            onFailed(message)
                        }
                    },
                    onDismissed = { earned ->
                        if (!earned && outcomeDelivered.compareAndSet(false, true)) {
                            rewardedFlowActive.set(false)
                            onCancelledEarly("Watch the full advertisement to unlock your injection. No injection was started.")
                        } else {
                            rewardedFlowActive.set(false)
                        }
                    }
                )
            }

            AdProviderType.ADMOB -> {
                adMobManager.loadAndShowRewardedAd(
                    activity = activity,
                    adUnitId = config.rewarded.adUnitId,
                    anonymousUserId = anonymousUserId,
                    onRewardEarned = { grantToken ->
                        if (outcomeDelivered.compareAndSet(false, true)) {
                            rewardedFlowActive.set(false)
                            onVerifiedReward(grantToken, AdProviderType.ADMOB.raw)
                        }
                    },
                    onUnavailable = { message ->
                        if (outcomeDelivered.compareAndSet(false, true)) {
                            rewardedFlowActive.set(false)
                            onFailed(message)
                        }
                    },
                    onDismissed = { earned ->
                        if (!earned && outcomeDelivered.compareAndSet(false, true)) {
                            rewardedFlowActive.set(false)
                            onCancelledEarly("Watch the full advertisement to unlock your injection. No injection was started.")
                        } else {
                            rewardedFlowActive.set(false)
                        }
                    }
                )
            }
        }
    }

    companion object {
        private const val TAG = "AdsManager"
    }
}
