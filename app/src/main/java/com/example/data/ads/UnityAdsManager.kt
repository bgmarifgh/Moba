package com.example.data.ads

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.core.analytics.AnalyticsManager
import com.example.core.model.RewardedAdLoadStatus
import com.unity3d.ads.IUnityAdsInitializationListener
import com.unity3d.ads.IUnityAdsLoadListener
import com.unity3d.ads.IUnityAdsShowListener
import com.unity3d.ads.UnityAds
import com.unity3d.ads.UnityAdsShowOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class UnityAdsManager(context: Context) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val initStarted = AtomicBoolean(false)
    private val initCompleted = AtomicBoolean(false)
    private val isShowing = AtomicBoolean(false)
    private val isLoading = AtomicBoolean(false)

    private var activeGameId: String = DEFAULT_GAME_ID
    private var activeAdUnitId: String = DEFAULT_REWARDED_UNIT_ID
    private var testMode: Boolean = true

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

    fun initializeIfNeeded(gameId: String?, isTestMode: Boolean) {
        val cleanGameId = gameId?.trim()?.takeIf { it.isNotBlank() } ?: DEFAULT_GAME_ID
        activeGameId = cleanGameId
        testMode = isTestMode

        if (!initStarted.compareAndSet(false, true)) return
        runOnMain {
            runCatching {
                AnalyticsManager.trackAdRequested("unity", "initialization")
                UnityAds.initialize(appContext, cleanGameId, testMode, object : IUnityAdsInitializationListener {
                    override fun onInitializationComplete() {
                        initCompleted.set(true)
                        AnalyticsManager.trackAdLoaded("unity", "initialization")
                    }

                    override fun onInitializationFailed(error: UnityAds.UnityAdsInitializationError, message: String) {
                        initStarted.set(false)
                        AnalyticsManager.trackAdLoadFailed("unity", "initialization", error.name)
                        Log.w(TAG, "Unity Ads initialization failed: $error - $message")
                    }
                })
            }.onFailure { err ->
                initStarted.set(false)
                AnalyticsManager.trackAdLoadFailed("unity", "initialization", err.javaClass.simpleName)
                Log.w(TAG, "Unity Ads init threw: ${err.message}")
            }
        }
    }

    fun preloadRewardedAd(adUnitId: String?, enabled: Boolean) {
        val cleanId = adUnitId?.trim()?.takeIf { it.isNotBlank() } ?: DEFAULT_REWARDED_UNIT_ID
        activeAdUnitId = cleanId
        if (!enabled) {
            _loadStatus.value = RewardedAdLoadStatus.IDLE
            return
        }
        if (isLoading.get()) return

        isLoading.set(true)
        _loadStatus.value = RewardedAdLoadStatus.LOADING
        AnalyticsManager.trackAdRequested("unity", "rewarded")

        runOnMain {
            runCatching {
                UnityAds.load(cleanId, object : IUnityAdsLoadListener {
                    override fun onUnityAdsAdLoaded(placementId: String) {
                        isLoading.set(false)
                        _loadStatus.value = RewardedAdLoadStatus.READY
                        _statusMessage.value = null
                        AnalyticsManager.trackAdLoaded("unity", "rewarded")
                    }

                    override fun onUnityAdsFailedToLoad(placementId: String, error: UnityAds.UnityAdsLoadError, message: String) {
                        isLoading.set(false)
                        _loadStatus.value = RewardedAdLoadStatus.UNAVAILABLE
                        val msg = "Unity Ads rewarded ad unavailable right now. You can still inject anytime."
                        _statusMessage.value = msg
                        AnalyticsManager.trackAdLoadFailed("unity", "rewarded", error.name)
                    }
                })
            }.onFailure { err ->
                isLoading.set(false)
                _loadStatus.value = RewardedAdLoadStatus.ERROR
                _statusMessage.value = "Unity Ads load error. You can still inject anytime."
                AnalyticsManager.trackAdLoadFailed("unity", "rewarded", err.javaClass.simpleName)
            }
        }
    }

    fun loadAndShowRewardedAd(
        activity: Activity,
        adUnitId: String?,
        onRewardEarned: (grantToken: String) -> Unit,
        onUnavailable: (String) -> Unit,
        onDismissed: (earnedReward: Boolean) -> Unit
    ) {
        val cleanId = adUnitId?.trim()?.takeIf { it.isNotBlank() } ?: DEFAULT_REWARDED_UNIT_ID
        activeAdUnitId = cleanId

        if (isShowing.get()) return

        val activityRef = WeakReference(activity)
        val attemptToken = UUID.randomUUID().toString()
        val rewardGranted = AtomicBoolean(false)

        isShowing.set(true)
        _loadStatus.value = RewardedAdLoadStatus.SHOWING
        AnalyticsManager.trackRewardedAdStarted("unity")

        runOnMain {
            runCatching {
                UnityAds.show(
                    activity,
                    cleanId,
                    UnityAdsShowOptions(),
                    object : IUnityAdsShowListener {
                        override fun onUnityAdsShowStart(placementId: String) {
                            AnalyticsManager.trackAdImpression("unity", "rewarded")
                        }

                        override fun onUnityAdsShowClick(placementId: String) {
                            AnalyticsManager.trackAdClicked("unity", "rewarded")
                        }

                        override fun onUnityAdsShowComplete(placementId: String, state: UnityAds.UnityAdsShowCompletionState) {
                            isShowing.set(false)
                            _loadStatus.value = RewardedAdLoadStatus.IDLE
                            val earned = state == UnityAds.UnityAdsShowCompletionState.COMPLETED
                            if (earned && rewardGranted.compareAndSet(false, true)) {
                                AnalyticsManager.trackRewardedAdCompleted("unity")
                                onRewardEarned(attemptToken)
                            }
                            onDismissed(earned)
                            preloadRewardedAd(cleanId, true)
                        }

                        override fun onUnityAdsShowFailure(placementId: String, error: UnityAds.UnityAdsShowError, message: String) {
                            isShowing.set(false)
                            _loadStatus.value = RewardedAdLoadStatus.ERROR
                            val msg = "Unity Ads show failed. You can still inject anytime."
                            _statusMessage.value = msg
                            AnalyticsManager.trackAdLoadFailed("unity", "rewarded", error.name)
                            onUnavailable(msg)
                            onDismissed(false)
                        }
                    }
                )
            }.onFailure { err ->
                isShowing.set(false)
                _loadStatus.value = RewardedAdLoadStatus.ERROR
                val msg = "Unity Ads show error. You can still inject anytime."
                _statusMessage.value = msg
                AnalyticsManager.trackAdLoadFailed("unity", "rewarded", err.javaClass.simpleName)
                onUnavailable(msg)
                onDismissed(false)
            }
        }
    }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    companion object {
        private const val TAG = "UnityAdsManager"
        const val DEFAULT_GAME_ID = "5753281"
        const val DEFAULT_REWARDED_UNIT_ID = "Rewarded_Android"
    }
}
