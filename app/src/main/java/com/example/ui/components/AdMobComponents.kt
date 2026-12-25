package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.rounded.OndemandVideo
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.core.model.AdMobConfig
import com.example.core.model.AdMobPlacement
import com.example.core.model.AdMobRewardState
import com.example.core.model.RewardedAdLoadStatus
import com.example.core.model.RewardedAdUiState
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

@Composable
fun AdMobBannerSlot(
    placement: AdMobPlacement,
    adMobConfig: AdMobConfig,
    rewardState: AdMobRewardState,
    nowMillis: Long,
    modifier: Modifier = Modifier
) {
    val eligible = adMobConfig.shouldShowBanner(placement, rewardState, nowMillis)
    if (!eligible) return

    val adUnitId = adMobConfig.banner.adUnitId
    val lifecycleOwner = LocalLifecycleOwner.current
    var adFailed by remember(adUnitId, placement) { mutableStateOf(false) }
    var adLoaded by remember(adUnitId, placement) { mutableStateOf(false) }
    var activeAdView by remember(adUnitId, placement) { mutableStateOf<AdView?>(null) }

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

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(GraphiteElevated.copy(alpha = 0.5f))
            .border(1.dp, HairlineBorder, RoundedCornerShape(14.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .testTag("admob_banner_${placement.id}"),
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
            AndroidView(
                factory = { context ->
                    AdView(context).apply {
                        setAdSize(AdSize.BANNER)
                        this.adUnitId = adUnitId
                        adListener = object : AdListener() {
                            override fun onAdLoaded() {
                                adLoaded = true
                                adFailed = false
                            }

                            override fun onAdFailedToLoad(error: LoadAdError) {
                                adLoaded = false
                                adFailed = true
                            }
                        }
                        runCatching {
                            loadAd(AdRequest.Builder().build())
                        }.onFailure {
                            adFailed = true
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
                    .height(if (adLoaded) 52.dp else 1.dp)
            )
        }
    }
}

@Composable
fun OptionalRewardedAdCard(
    uiState: RewardedAdUiState,
    onWatchOptionalAd: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false
) {
    val shouldShow = uiState.isRewardedEnabled || uiState.hasPendingReward || uiState.isAdFreeActive
    if (!shouldShow) return

    val borderColor = when {
        uiState.isAdFreeActive || uiState.hasPendingReward -> EmeraldSuccess.copy(alpha = 0.45f)
        else -> HairlineBorderStrong
    }
    val iconTint = when {
        uiState.isAdFreeActive || uiState.hasPendingReward -> EmeraldSuccess
        else -> CrimsonAccent
    }
    val iconVector = when {
        uiState.isAdFreeActive -> Icons.Rounded.Timer
        uiState.hasPendingReward -> Icons.Rounded.CheckCircle
        else -> Icons.Rounded.OndemandVideo
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(GraphiteElevated.copy(alpha = 0.65f))
            .border(1.dp, borderColor, RoundedCornerShape(16.dp))
            .padding(if (compact) 12.dp else 14.dp)
            .testTag("optional_rewarded_ad_card"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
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
                text = when {
                    uiState.isAdFreeActive -> "Ad-Free Active • ${uiState.remainingMinutes}m left"
                    uiState.hasPendingReward -> "${uiState.durationLabel.replaceFirstChar { it.uppercase() }} Ad-Free Ready"
                    else -> "Optional Rewarded Ad"
                },
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = TextPureWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Text(
            text = when {
                uiState.isAdFreeActive ->
                    "Banner ads are hidden across all screens until the timer expires. Injection remains unlimited."
                uiState.hasPendingReward ->
                    "Reward earned! Your ${uiState.durationLabel} ad-free timer starts automatically when you begin your next skin injection."
                else ->
                    "Skin injection is always available without watching ads. Watching is optional — complete an ad to get ${uiState.durationLabel} ad-free, starting on your first injection afterward."
            },
            style = MaterialTheme.typography.bodySmall,
            color = TextSilver
        )

        if (!uiState.statusMessage.isNullOrBlank() && !uiState.isAdFreeActive && !uiState.hasPendingReward) {
            Text(
                text = uiState.statusMessage,
                style = MaterialTheme.typography.labelSmall,
                color = TextSilver
            )
        }

        if (uiState.isRewardedEnabled && !uiState.isAdFreeActive && !uiState.hasPendingReward) {
            val isBusy = uiState.loadStatus == RewardedAdLoadStatus.LOADING ||
                uiState.loadStatus == RewardedAdLoadStatus.SHOWING
            OutlinedButton(
                onClick = onWatchOptionalAd,
                enabled = !isBusy,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("watch_optional_rewarded_ad_button"),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, CrimsonAccent.copy(alpha = if (isBusy) 0.35f else 0.85f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPureWhite)
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        color = CrimsonAccent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Loading Ad…", maxLines = 1)
                } else {
                    Icon(
                        imageVector = Icons.Rounded.OndemandVideo,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Watch Ad for ${uiState.durationLabel} Ad-Free", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
