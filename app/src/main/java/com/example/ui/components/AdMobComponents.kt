package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.OndemandVideo
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.core.analytics.AnalyticsManager
import com.example.core.model.AdMobConfig
import com.example.core.model.AdMobConstants
import com.example.core.model.AdMobPlacement
import com.example.core.model.AdMobRewardState
import com.example.core.model.AdProviderType
import com.example.core.model.InjectionAdFlowState
import com.example.core.model.RewardedAdUiState
import com.example.data.ads.AdsManager
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.CrimsonAccent
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.GraphiteElevated
import com.example.ui.theme.HairlineBorder
import com.example.ui.theme.HairlineBorderStrong
import com.example.ui.theme.TextPureWhite
import com.example.ui.theme.TextSilver
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.LoadAdError
import com.unity3d.services.banners.BannerErrorInfo
import com.unity3d.services.banners.BannerView
import com.unity3d.services.banners.UnityBannerSize

/**
 * Unified adaptive banner slot supporting both Google AdMob and Unity Ads.
 *
 * Each placementKey has its own independent view, lifecycle observer, load guard,
 * and cleanup callback. Automatically suppressed during active 60-minute exemptions.
 */
@Composable
fun ManagedBannerSlot(
    placementKey: String,
    placement: AdMobPlacement,
    adMobConfig: AdMobConfig,
    rewardState: AdMobRewardState,
    nowMillis: Long,
    nowElapsedMillis: Long,
    adsManager: AdsManager? = null,
    modifier: Modifier = Modifier
) {
    val eligible = adMobConfig.shouldShowBanner(placement, rewardState, nowMillis, nowElapsedMillis)
    if (!eligible) return

    when (adMobConfig.activeProvider) {
        AdProviderType.ADMOB -> AdMobAdaptiveBannerPlacement(
            placementKey = placementKey,
            adUnitId = adMobConfig.banner.adUnitId,
            adsManager = adsManager,
            modifier = modifier
        )

        AdProviderType.UNITY -> UnityAdaptiveBannerPlacement(
            placementKey = placementKey,
            gameId = adMobConfig.unityConfig.gameId,
            testMode = adMobConfig.unityConfig.testMode,
            placementId = adMobConfig.unityConfig.bannerAdUnitId,
            adsManager = adsManager,
            modifier = modifier
        )
    }
}

@Composable
private fun AdMobAdaptiveBannerPlacement(
    placementKey: String,
    adUnitId: String,
    adsManager: AdsManager?,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val isInitialized = if (adsManager != null) {
        adsManager.adMobManager.isInitializedFlow.collectAsState().value
    } else {
        true
    }
    var adFailed by remember(adUnitId, placementKey) { mutableStateOf(false) }
    var adLoaded by remember(adUnitId, placementKey) { mutableStateOf(false) }
    var activeAdView by remember(adUnitId, placementKey) { mutableStateOf<AdView?>(null) }

    if (adFailed) return

    DisposableEffect(lifecycleOwner, activeAdView) {
        val adView = activeAdView
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> runCatching { adView?.resume() }
                Lifecycle.Event.ON_PAUSE -> runCatching { adView?.pause() }
                Lifecycle.Event.ON_DESTROY -> runCatching { adView?.destroy() }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            runCatching { adView?.destroy() }
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .testTag("ad_banner_$placementKey")
    ) {
        val widthDp = maxWidth.value.toInt().coerceAtLeast(320)
        val adaptiveSize = remember(context, widthDp) {
            runCatching {
                AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(context, widthDp)
            }.getOrDefault(AdSize.BANNER)
        }
        val bannerHeightDp = remember(adaptiveSize) {
            adaptiveSize.height.coerceAtLeast(50)
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(GraphiteElevated.copy(alpha = 0.5f))
                .border(1.dp, HairlineBorder, RoundedCornerShape(14.dp))
                .padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (adLoaded) {
                Text(
                    text = "AD",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSilver,
                    modifier = Modifier.align(Alignment.Start)
                )
            }
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                if (isInitialized) {
                    AndroidView(
                        factory = { ctx ->
                            AdView(ctx).apply {
                                setAdSize(adaptiveSize)
                                this.adUnitId = adUnitId
                                adListener = object : AdListener() {
                                    override fun onAdLoaded() {
                                        adLoaded = true
                                        adFailed = false
                                        AnalyticsManager.trackAdLoaded("admob", "banner")
                                    }

                                    override fun onAdFailedToLoad(error: LoadAdError) {
                                        adLoaded = false
                                        adFailed = true
                                        AnalyticsManager.trackAdLoadFailed("admob", "banner", error.code.toString())
                                    }

                                    override fun onAdImpression() {
                                        AnalyticsManager.trackAdImpression("admob", "banner")
                                    }

                                    override fun onAdClicked() {
                                        AnalyticsManager.trackAdClicked("admob", "banner")
                                    }
                                }
                                runCatching {
                                    AnalyticsManager.trackAdRequested("admob", "banner")
                                    loadAd(AdRequest.Builder().build())
                                }.onFailure {
                                    adFailed = true
                                    AnalyticsManager.trackAdLoadFailed("admob", "banner", it.javaClass.simpleName)
                                }
                                activeAdView = this
                            }
                        },
                        onRelease = { view ->
                            runCatching { view.destroy() }
                            if (activeAdView === view) activeAdView = null
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(if (adLoaded) bannerHeightDp.dp else 1.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun UnityAdaptiveBannerPlacement(
    placementKey: String,
    gameId: String,
    testMode: Boolean,
    placementId: String,
    adsManager: AdsManager?,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val isInitialized = if (adsManager != null) {
        adsManager.unityAdsManager.isInitializedFlow.collectAsState().value
    } else {
        true
    }
    var adFailed by remember(placementId, placementKey) { mutableStateOf(false) }
    var adLoaded by remember(placementId, placementKey) { mutableStateOf(false) }
    var activeBannerView by remember(placementId, placementKey) { mutableStateOf<BannerView?>(null) }

    // Ensure Unity SDK initializes before requesting BannerView.load()
    DisposableEffect(gameId, testMode, adsManager) {
        adsManager?.unityAdsManager?.initializeIfNeeded(gameId, testMode)
        onDispose { }
    }

    if (adFailed) return

    DisposableEffect(lifecycleOwner, activeBannerView) {
        val banner = activeBannerView
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) {
                runCatching { banner?.destroy() }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            runCatching { banner?.destroy() }
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(GraphiteElevated.copy(alpha = 0.5f))
            .border(1.dp, HairlineBorder, RoundedCornerShape(14.dp))
            .padding(horizontal = 6.dp, vertical = 6.dp)
            .testTag("ad_banner_$placementKey"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (adLoaded) {
            Text(
                text = "AD",
                style = MaterialTheme.typography.labelSmall,
                color = TextSilver,
                modifier = Modifier.align(Alignment.Start)
            )
        }
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            if (isInitialized) {
                AndroidView(
                    factory = { ctx ->
                        val bannerSize = runCatching {
                            UnityBannerSize.getDynamicSize(ctx)
                        }.getOrDefault(UnityBannerSize(320, 50))
                        BannerView(ctx, placementId, bannerSize).apply {
                            listener = object : BannerView.IListener {
                                override fun onBannerLoaded(bannerAdView: BannerView?) {
                                    adLoaded = true
                                    adFailed = false
                                    AnalyticsManager.trackAdLoaded("unity", "banner")
                                }

                                override fun onBannerShown(bannerAdView: BannerView?) {
                                    AnalyticsManager.trackAdImpression("unity", "banner")
                                }

                                override fun onBannerClick(bannerAdView: BannerView?) {
                                    AnalyticsManager.trackAdClicked("unity", "banner")
                                }

                                override fun onBannerFailedToLoad(
                                    bannerAdView: BannerView?,
                                    errorInfo: BannerErrorInfo?
                                ) {
                                    adLoaded = false
                                    adFailed = true
                                    AnalyticsManager.trackAdLoadFailed(
                                        "unity",
                                        "banner",
                                        errorInfo?.errorCode?.name ?: "banner_load_failed"
                                    )
                                }

                                override fun onBannerLeftApplication(bannerAdView: BannerView?) = Unit
                            }
                            runCatching {
                                AnalyticsManager.trackAdRequested("unity", "banner")
                                load()
                            }.onFailure {
                                adFailed = true
                                AnalyticsManager.trackAdLoadFailed("unity", "banner", it.javaClass.simpleName)
                            }
                            activeBannerView = this
                        }
                    },
                    onRelease = { view ->
                        runCatching { view.destroy() }
                        if (activeBannerView === view) activeBannerView = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (adLoaded) 54.dp else 1.dp)
                )
            }
        }
    }
}

/**
 * Compact remaining-time indicator shown across the app while the 60-minute ad-free exemption is active.
 */
@Composable
fun AdFreeStatusBadge(
    uiState: RewardedAdUiState,
    modifier: Modifier = Modifier
) {
    if (!uiState.isAdFreeActive) return
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(EmeraldSuccess.copy(alpha = 0.16f))
            .border(1.dp, EmeraldSuccess.copy(alpha = 0.5f), RoundedCornerShape(999.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp)
            .testTag("ad_free_status_badge"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Icon(
            imageVector = Icons.Rounded.Timer,
            contentDescription = "Ad-free timer",
            tint = EmeraldSuccess,
            modifier = Modifier.size(14.dp)
        )
        Text(
            text = "Ad-Free • ${uiState.countdownLabel}",
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = EmeraldSuccess,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Read-only status card for Settings showing the active 1-hour exemption or explaining
 * how completing a rewarded video on injection unlocks 60 minutes ad-free.
 * Contains NO bypass button and NO second inject control.
 */
@Composable
fun AdFreeStatusCard(
    uiState: RewardedAdUiState,
    modifier: Modifier = Modifier
) {
    val active = uiState.isAdFreeActive
    val borderColor = if (active) EmeraldSuccess.copy(alpha = 0.45f) else HairlineBorderStrong
    val iconTint = if (active) EmeraldSuccess else CrimsonAccent
    val iconVector = if (active) Icons.Rounded.Timer else Icons.Rounded.OndemandVideo

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(GraphiteElevated.copy(alpha = 0.65f))
            .border(1.dp, borderColor, RoundedCornerShape(16.dp))
            .padding(14.dp)
            .testTag("ad_free_status_card"),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = iconVector,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = if (active) {
                    "Ad-Free Active • ${uiState.countdownLabel}"
                } else {
                    "Ad-Supported Free Access"
                },
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = TextPureWhite
            )
        }
        Text(
            text = if (active) {
                "All banner ads are hidden and injections start immediately until the 1-hour timer expires."
            } else {
                AdMobConstants.MANDATORY_REWARD_MESSAGE
            },
            style = MaterialTheme.typography.bodySmall,
            color = TextSilver
        )
    }
}

/**
 * Mandatory rewarded-video status & retry card rendered inside InjectionConfirmationDialog
 * right above the single primary INJECT button.
 */
@Composable
fun MandatoryRewardNoticeCard(
    uiState: RewardedAdUiState,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    val flowState = uiState.injectionAdFlowState
    val isActive = uiState.isAdFreeActive

    val borderColor = when {
        isActive || flowState is InjectionAdFlowState.Verified -> EmeraldSuccess.copy(alpha = 0.5f)
        flowState is InjectionAdFlowState.Failed -> AmberWarning.copy(alpha = 0.55f)
        else -> HairlineBorderStrong
    }
    val iconTint = when {
        isActive || flowState is InjectionAdFlowState.Verified -> EmeraldSuccess
        flowState is InjectionAdFlowState.Failed -> AmberWarning
        else -> CrimsonAccent
    }
    val iconVector = when {
        isActive -> Icons.Rounded.Timer
        flowState is InjectionAdFlowState.Verified -> Icons.Rounded.CheckCircle
        flowState is InjectionAdFlowState.Failed -> Icons.Rounded.ErrorOutline
        else -> Icons.Rounded.OndemandVideo
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(GraphiteElevated.copy(alpha = 0.72f))
            .border(1.dp, borderColor, RoundedCornerShape(16.dp))
            .padding(14.dp)
            .testTag("mandatory_reward_notice_card"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (flowState is InjectionAdFlowState.Loading || flowState is InjectionAdFlowState.Showing) {
                CircularProgressIndicator(
                    color = CrimsonAccent,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(16.dp)
                )
            } else {
                Icon(
                    imageVector = iconVector,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(18.dp)
                )
            }
            Text(
                text = when {
                    isActive -> "Ad-Free Active • ${uiState.countdownLabel}"
                    flowState is InjectionAdFlowState.Loading -> "Loading Video Advertisement…"
                    flowState is InjectionAdFlowState.Showing -> "Complete Video to Unlock Injection"
                    flowState is InjectionAdFlowState.Verified -> "Reward Verified • Starting Injection"
                    flowState is InjectionAdFlowState.Failed -> "Advertisement Not Completed"
                    else -> "Unlock Free Injection"
                },
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = TextPureWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Text(
            text = when {
                isActive ->
                    "You have an active 1-hour ad-free exemption. Tap INJECT to begin immediately."
                flowState is InjectionAdFlowState.Loading ->
                    "Preparing a short rewarded video. Your injection starts automatically once completed."
                flowState is InjectionAdFlowState.Showing ->
                    "Finish watching the full video advertisement to unlock this injection and 1 hour ad-free."
                flowState is InjectionAdFlowState.Verified ->
                    "Thank you for supporting BGMInject! 1 hour ad-free access has been unlocked."
                flowState is InjectionAdFlowState.Failed ->
                    flowState.message
                else ->
                    AdMobConstants.MANDATORY_REWARD_MESSAGE
            },
            style = MaterialTheme.typography.bodySmall,
            color = TextSilver
        )

        if (flowState is InjectionAdFlowState.Failed && flowState.canRetry && !isActive) {
            OutlinedButton(
                onClick = onRetry,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("retry_rewarded_ad_button"),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, CrimsonAccent.copy(alpha = 0.85f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPureWhite)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("Retry Advertisement", maxLines = 1)
            }
        }
    }
}
