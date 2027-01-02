package com.example.data.ads

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.core.analytics.AnalyticsManager
import com.example.core.model.AdMobConstants
import com.example.core.model.RewardedAdLoadStatus
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.rewarded.RewardedAd
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback
import com.google.android.gms.ads.rewarded.ServerSideVerificationOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Google AdMob manager strictly enforcing rewarded format separation,
 * ServerSideVerificationOptions tagging, single-flight initialization,
 * and duplicate-show / duplicate-reward guards.
 */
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

    private val _isInitializedFlow = MutableStateFlow(false)
    val isInitializedFlow: StateFlow<Boolean> = _isInitializedFlow.asStateFlow()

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
        if (initCompleted.get()) {
            _isInitializedFlow.value = true
            return
        }
        if (!initStarted.compareAndSet(false, true)) return
        _loadStatus.value = RewardedAdLoadStatus.INITIALIZING
        runOnMain {
            runCatching {
                Log.i(TAG, "Initializing Google Mobile Ads SDK...")
                MobileAds.initialize(appContext) {
                    initCompleted.set(true)
                    _isInitializedFlow.value = true
                    if (_loadStatus.value == RewardedAdLoadStatus.INITIALIZING) {
                        _loadStatus.value = RewardedAdLoadStatus.IDLE
                    }
                    Log.i(TAG, "Google Mobile Ads SDK initialized successfully.")
                }
            }.onFailure { err ->
                initStarted.set(false)
                _isInitializedFlow.value = false
                _loadStatus.value = RewardedAdLoadStatus.ERROR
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
        if (cleanId == AdMobConstants.TEST_BANNER_AD_UNIT_ID) {
            Log.e(TAG, "Blocked banner unit ID from being loaded as rewarded ad!")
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
        anonymousUserId: String?,
        onRewardEarned: (grantToken: String) -> Unit,
        onUnavailable: (String) -> Unit,
        onDismissed: (earnedReward: Boolean) -> Unit
    ) {
        val cleanId = adUnitId.trim()
        if (cleanId.isEmpty() || cleanId == AdMobConstants.TEST_BANNER_AD_UNIT_ID) {
            onUnavailable("Video advertisements are not properly configured right now. Please try again later.")
            return
        }
        if (isShowing.get()) {
            Log.d(TAG, "AdMob rewarded ad is already showing; ignoring duplicate call.")
            return
        }
        initializeIfNeeded()

        val activityRef = WeakReference(activity)
        val existing = loadedRewardedAd
        if (existing != null && loadedAdUnitId == cleanId) {
            showLoadedAd(
                activity = activity,
                ad = existing,
                anonymousUserId = anonymousUserId,
                onRewardEarned = onRewardEarned,
                onShowFailed = onUnavailable,
                onDismissed = onDismissed
            )
            return
        }

        if (isLoading.get() && loadingAdUnitId == cleanId) {
            _statusMessage.value = "Video advertisement is still loading. Please try again in a moment."
            return
        }

        _loadStatus.value = RewardedAdLoadStatus.LOADING
        _statusMessage.value = "Loading video ad…"
        loadRewardedInternal(
            adUnitId = cleanId,
            onLoaded = { ad ->
                val targetActivity = activityRef.get()
                if (targetActivity == null || targetActivity.isFinishing || targetActivity.isDestroyed) {
                    _loadStatus.value = RewardedAdLoadStatus.READY
                    _statusMessage.value = null
                    onUnavailable("Unable to display video ad right now. Please try again.")
                    return@loadRewardedInternal
                }
                showLoadedAd(
                    activity = targetActivity,
                    ad = ad,
                    anonymousUserId = anonymousUserId,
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
        Log.i(TAG, "Loading AdMob rewarded ad unit: $adUnitId")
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
                            Log.i(TAG, "AdMob rewarded ad loaded: unit=$adUnitId")
                            AnalyticsManager.trackAdLoaded("admob", "rewarded")
                            onLoaded?.invoke(rewardedAd)
                        }

                        override fun onAdFailedToLoad(loadAdError: LoadAdError) {
                            isLoading.set(false)
                            loadingAdUnitId = null
                            loadedRewardedAd = null
                            loadedAdUnitId = null
                            _loadStatus.value = RewardedAdLoadStatus.UNAVAILABLE
                            Log.w(TAG, "AdMob rewarded load failed: code=${loadAdError.code}, msg=${loadAdError.message}")
                            AnalyticsManager.trackAdLoadFailed("admob", "rewarded", loadAdError.code.toString())
                            val msg = when (loadAdError.code) {
                                AdRequest.ERROR_CODE_NETWORK_ERROR ->
                                    "Unable to load video ad due to a network issue. Please check your connection and retry."
                                AdRequest.ERROR_CODE_NO_FILL ->
                                    "No video advertisement is available right now. Please try again in a moment."
                                else ->
                                    "Unable to load video advertisement right now. Please try again."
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
                val msg = "Unable to load video advertisement right now. Please try again."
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
        anonymousUserId: String?,
        onRewardEarned: (grantToken: String) -> Unit,
        onShowFailed: (String) -> Unit,
        onDismissed: (earnedReward: Boolean) -> Unit
    ) {
        if (!isShowing.compareAndSet(false, true)) {
            return
        }
        val rewardGrantedForAttempt = AtomicBoolean(false)
        val attemptToken = "admob_${UUID.randomUUID()}"

        // Attach SSV metadata for backend reward verification where webhook endpoint is configured.
        runCatching {
            val ssvBuilder = ServerSideVerificationOptions.Builder()
                .setCustomData(attemptToken)
            if (!anonymousUserId.isNullOrBlank()) {
                ssvBuilder.setUserId(anonymousUserId)
            }
            ad.setServerSideVerificationOptions(ssvBuilder.build())
        }

        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdShowedFullScreenContent() {
                loadedRewardedAd = null
                loadedAdUnitId = null
                _loadStatus.value = RewardedAdLoadStatus.SHOWING
                _statusMessage.value = null
                Log.i(TAG, "AdMob rewarded ad displayed: attempt=$attemptToken")
                AnalyticsManager.trackAdImpression("admob", "rewarded")
                AnalyticsManager.trackRewardedAdStarted("admob")
            }

            override fun onAdClicked() {
                AnalyticsManager.trackAdClicked("admob", "rewarded")
            }

            override fun onAdDismissedFullScreenContent() {
                isShowing.set(false)
                loadedRewardedAd = null
                loadedAdUnitId = null
                _loadStatus.value = RewardedAdLoadStatus.IDLE
                val earned = rewardGrantedForAttempt.get()
                Log.i(TAG, "AdMob rewarded ad dismissed: earned=$earned, attempt=$attemptToken")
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
                Log.w(TAG, "AdMob rewarded show failed: code=${adError.code}, msg=${adError.message}")
                AnalyticsManager.trackAdLoadFailed("admob", "rewarded", adError.code.toString())
                val msg = "Could not display video ad. Please retry in a moment."
                _statusMessage.value = msg
                onShowFailed(msg)
            }
        }

        runOnMain {
            runCatching {
                ad.show(activity) {
                    if (rewardGrantedForAttempt.compareAndSet(false, true)) {
                        Log.i(TAG, "AdMob reward earned callback verified: attempt=$attemptToken")
                        AnalyticsManager.trackRewardGranted("admob", AdMobConstants.EXEMPTION_DURATION_MINUTES)
                        onRewardEarned(attemptToken)
                    }
                }
            }.onFailure { err ->
                isShowing.set(false)
                loadedRewardedAd = null
                loadedAdUnitId = null
                _loadStatus.value = RewardedAdLoadStatus.ERROR
                AnalyticsManager.trackAdLoadFailed("admob", "rewarded", err.javaClass.simpleName)
                val msg = "Could not open video ad. Please retry in a moment."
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
