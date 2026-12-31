package com.example.data.ads

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.core.analytics.AnalyticsManager
import com.example.core.model.RewardedAdLoadStatus
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.rewarded.RewardedAd
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class AdMobManager(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val initStarted = AtomicBoolean(false)
    private val initCompleted = AtomicBoolean(false)
    private val isShowing = AtomicBoolean(false)
    private val isLoading = AtomicBoolean(false)

    private var loadedRewardedAd: RewardedAd? = null
    private var loadedAdUnitId: String? = null
    private var loadingAdUnitId: String? = null

    private val _loadStatus = MutableStateFlow(RewardedAdLoadStatus.IDLE)
    val loadStatus: StateFlow<RewardedAdLoadStatus> = _loadStatus.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    fun initializeIfNeeded() {
        if (!initStarted.compareAndSet(false, true)) return
        runOnMain {
            runCatching {
                MobileAds.initialize(appContext) {
                    initCompleted.set(true)
                }
            }.onFailure { err ->
                initStarted.set(false)
                Log.w(TAG, "AdMob SDK initialization unavailable: ${err.message}")
            }
        }
    }

    fun hasLoadedAdFor(adUnitId: String): Boolean =
        loadedRewardedAd != null && loadedAdUnitId == adUnitId

    fun preloadRewardedAd(adUnitId: String, enabled: Boolean) {
        val cleanId = adUnitId.trim()
        if (!enabled || cleanId.isEmpty()) {
            clearLoadedAd()
            _loadStatus.value = RewardedAdLoadStatus.IDLE
            _statusMessage.value = null
            return
        }
        initializeIfNeeded()

        if (loadedRewardedAd != null && loadedAdUnitId == cleanId) {
            _loadStatus.value = RewardedAdLoadStatus.READY
            return
        }
        if (isLoading.get() && loadingAdUnitId == cleanId) {
            return
        }
        if (loadedAdUnitId != null && loadedAdUnitId != cleanId) {
            clearLoadedAd()
        }

        loadRewardedInternal(
            adUnitId = cleanId,
            onLoaded = null,
            onFailed = null
        )
    }

    fun loadAndShowRewardedAd(
        activity: Activity,
        adUnitId: String,
        onRewardEarned: (grantToken: String) -> Unit,
        onUnavailable: (String) -> Unit,
        onDismissed: (earnedReward: Boolean) -> Unit
    ) {
        val cleanId = adUnitId.trim()
        if (cleanId.isEmpty()) {
            onUnavailable("Optional rewarded ads are not configured right now.")
            return
        }
        if (isShowing.get()) {
            return
        }
        initializeIfNeeded()

        val activityRef = WeakReference(activity)
        val existing = loadedRewardedAd
        if (existing != null && loadedAdUnitId == cleanId) {
            showLoadedAd(
                activity = activity,
                ad = existing,
                onRewardEarned = onRewardEarned,
                onShowFailed = onUnavailable,
                onDismissed = onDismissed
            )
            return
        }

        if (isLoading.get() && loadingAdUnitId == cleanId) {
            _statusMessage.value = "Optional ad is still loading. Please try again in a moment."
            return
        }

        _loadStatus.value = RewardedAdLoadStatus.LOADING
        _statusMessage.value = "Loading optional rewarded ad…"
        loadRewardedInternal(
            adUnitId = cleanId,
            onLoaded = { ad ->
                val targetActivity = activityRef.get()
                if (targetActivity == null || targetActivity.isFinishing || targetActivity.isDestroyed) {
                    _loadStatus.value = RewardedAdLoadStatus.READY
                    _statusMessage.value = null
                    return@loadRewardedInternal
                }
                showLoadedAd(
                    activity = targetActivity,
                    ad = ad,
                    onRewardEarned = onRewardEarned,
                    onShowFailed = onUnavailable,
                    onDismissed = onDismissed
                )
            },
            onFailed = { message ->
                onUnavailable(message)
            }
        )
    }

    private fun loadRewardedInternal(
        adUnitId: String,
        onLoaded: ((RewardedAd) -> Unit)?,
        onFailed: ((String) -> Unit)?
    ) {
        isLoading.set(true)
        loadingAdUnitId = adUnitId
        _loadStatus.value = RewardedAdLoadStatus.LOADING
        AnalyticsManager.trackAdRequested("admob", "rewarded")

        runOnMain {
            val loadedSuccessfully = runCatching {
                val request = AdRequest.Builder().build()
                RewardedAd.load(
                    appContext,
                    adUnitId,
                    request,
                    object : RewardedAdLoadCallback() {
                        override fun onAdLoaded(rewardedAd: RewardedAd) {
                            isLoading.set(false)
                            loadingAdUnitId = null
                            loadedRewardedAd = rewardedAd
                            loadedAdUnitId = adUnitId
                            _loadStatus.value = RewardedAdLoadStatus.READY
                            _statusMessage.value = null
                            AnalyticsManager.trackAdLoaded("admob", "rewarded")
                            onLoaded?.invoke(rewardedAd)
                        }

                        override fun onAdFailedToLoad(loadAdError: LoadAdError) {
                            isLoading.set(false)
                            loadingAdUnitId = null
                            loadedRewardedAd = null
                            loadedAdUnitId = null
                            _loadStatus.value = RewardedAdLoadStatus.UNAVAILABLE
                            AnalyticsManager.trackAdLoadFailed("admob", "rewarded", loadAdError.code.toString())
                            val msg = if (loadAdError.code == AdRequest.ERROR_CODE_NETWORK_ERROR) {
                                "Unable to load optional ad due to a network error. You can still inject anytime."
                            } else {
                                "No optional rewarded ad is available right now. You can still inject anytime."
                            }
                            _statusMessage.value = msg
                            onFailed?.invoke(msg)
                        }
                    }
                )
            }.onFailure { err ->
                isLoading.set(false)
                loadingAdUnitId = null
                loadedRewardedAd = null
                loadedAdUnitId = null
                _loadStatus.value = RewardedAdLoadStatus.ERROR
                AnalyticsManager.trackAdLoadFailed("admob", "rewarded", err.javaClass.simpleName)
                val msg = "Optional rewarded ads are unavailable on this device. You can still inject anytime."
                _statusMessage.value = msg
                Log.w(TAG, "RewardedAd.load threw: ${err.message}")
                onFailed?.invoke(msg)
            }.isSuccess

            if (!loadedSuccessfully) {
                isLoading.set(false)
                loadingAdUnitId = null
            }
        }
    }

    private fun showLoadedAd(
        activity: Activity,
        ad: RewardedAd,
        onRewardEarned: (grantToken: String) -> Unit,
        onShowFailed: (String) -> Unit,
        onDismissed: (earnedReward: Boolean) -> Unit
    ) {
        if (!isShowing.compareAndSet(false, true)) {
            return
        }
        val rewardGrantedForAttempt = AtomicBoolean(false)
        val attemptToken = UUID.randomUUID().toString()

        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdShowedFullScreenContent() {
                loadedRewardedAd = null
                loadedAdUnitId = null
                _loadStatus.value = RewardedAdLoadStatus.SHOWING
                _statusMessage.value = null
                AnalyticsManager.trackAdImpression("admob", "rewarded")
                AnalyticsManager.trackRewardedAdStarted("admob")
            }

            override fun onAdDismissedFullScreenContent() {
                isShowing.set(false)
                loadedRewardedAd = null
                loadedAdUnitId = null
                _loadStatus.value = RewardedAdLoadStatus.IDLE
                val earned = rewardGrantedForAttempt.get()
                if (earned) {
                    AnalyticsManager.trackRewardedAdCompleted("admob")
                }
                onDismissed(earned)
            }

            override fun onAdFailedToShowFullScreenContent(adError: AdError) {
                isShowing.set(false)
                loadedRewardedAd = null
                loadedAdUnitId = null
                _loadStatus.value = RewardedAdLoadStatus.ERROR
                AnalyticsManager.trackAdLoadFailed("admob", "rewarded", adError.code.toString())
                val msg = "Optional ad could not be displayed. You can still inject anytime."
                _statusMessage.value = msg
                onShowFailed(msg)
            }
        }

        runOnMain {
            runCatching {
                ad.show(activity) { rewardItem ->
                    if (rewardGrantedForAttempt.compareAndSet(false, true)) {
                        AnalyticsManager.trackRewardGranted("admob", rewardItem.amount.takeIf { it > 0 } ?: 60)
                        onRewardEarned(attemptToken)
                    }
                }
            }.onFailure { err ->
                isShowing.set(false)
                loadedRewardedAd = null
                loadedAdUnitId = null
                _loadStatus.value = RewardedAdLoadStatus.ERROR
                AnalyticsManager.trackAdLoadFailed("admob", "rewarded", err.javaClass.simpleName)
                val msg = "Optional ad could not be opened on this device. You can still inject anytime."
                _statusMessage.value = msg
                Log.w(TAG, "RewardedAd.show threw: ${err.message}")
                onShowFailed(msg)
            }
        }
    }

    fun clearLoadedAd() {
        loadedRewardedAd = null
        loadedAdUnitId = null
        loadingAdUnitId = null
        isLoading.set(false)
    }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    companion object {
        private const val TAG = "AdMobManager"
    }
}
