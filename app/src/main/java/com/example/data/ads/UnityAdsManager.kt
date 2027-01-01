package com.example.data.ads

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.BuildConfig
import com.example.core.analytics.AnalyticsManager
import com.example.core.model.AdMobConstants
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unity Ads 4.x manager with strict initialization ordering and ready-state gating.
 *
 * Root causes fixed from prior implementation:
 * 1. UnityAds.load() is now strictly queued until onInitializationComplete() fires.
 * 2. UnityAds.show() is NEVER called before onUnityAdsAdLoaded() confirms the placement is ready.
 * 3. Exposes isInitializedFlow so Unity BannerView placements wait for SDK init before calling load().
 * 4. Separates banner and rewarded placement IDs and prevents duplicate simultaneous loads/shows.
 * 5. Never exposes raw SDK technical errors to end users.
 */
class UnityAdsManager(context: Context) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val initStarted = AtomicBoolean(false)
    private val initCompleted = AtomicBoolean(false)
    private val isShowing = AtomicBoolean(false)
    private val isLoading = AtomicBoolean(false)
    private val rewardLoaded = AtomicBoolean(false)

    private var activeGameId: String = AdMobConstants.DEFAULT_UNITY_GAME_ID
    private var activeRewardedPlacementId: String = AdMobConstants.DEFAULT_UNITY_REWARDED_PLACEMENT_ID
    private var loadedPlacementId: String? = null
    private var testMode: Boolean = true

    private val pendingAfterInitActions = CopyOnWriteArrayList<() -> Unit>()
    private val pendingInitFailureActions = CopyOnWriteArrayList<(String) -> Unit>()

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

    fun initializeIfNeeded(
        gameId: String?,
        isTestMode: Boolean,
        onReady: (() -> Unit)? = null,
        onFailed: ((String) -> Unit)? = null
    ) {
        val cleanGameId = gameId?.trim()?.takeIf { it.isNotBlank() } ?: AdMobConstants.DEFAULT_UNITY_GAME_ID
        val alreadySdkInit = runCatching { UnityAds.isInitialized }.getOrDefault(false)

        if (initCompleted.get() || alreadySdkInit) {
            initCompleted.set(true)
            initStarted.set(true)
            _isInitializedFlow.value = true
            onReady?.invoke()
            return
        }

        if (onReady != null) pendingAfterInitActions.add(onReady)
        if (onFailed != null) pendingInitFailureActions.add(onFailed)

        activeGameId = cleanGameId
        testMode = isTestMode

        if (!initStarted.compareAndSet(false, true)) {
            Log.d(TAG, "Unity Ads initialization already in progress for gameId=$activeGameId")
            return
        }

        val supported = runCatching { UnityAds.isSupported }.getOrDefault(true)
        if (!supported) {
            initStarted.set(false)
            Log.w(TAG, "Unity Ads is not supported on this device/runtime.")
            _loadStatus.value = RewardedAdLoadStatus.UNAVAILABLE
            dispatchInitFailure("Ads are unavailable right now. Please try again later.")
            return
        }

        _loadStatus.value = RewardedAdLoadStatus.INITIALIZING
        runOnMain {
            runCatching {
                UnityAds.debugMode = BuildConfig.DEBUG || testMode
                Log.i(TAG, "Initializing Unity Ads: gameId=$cleanGameId, testMode=$testMode")
                AnalyticsManager.trackAdRequested("unity", "initialization")
                UnityAds.initialize(
                    appContext,
                    cleanGameId,
                    testMode,
                    object : IUnityAdsInitializationListener {
                        override fun onInitializationComplete() {
                            Log.i(TAG, "Unity Ads initialization complete (gameId=$cleanGameId, testMode=$testMode)")
                            initCompleted.set(true)
                            _isInitializedFlow.value = true
                            if (_loadStatus.value == RewardedAdLoadStatus.INITIALIZING) {
                                _loadStatus.value = RewardedAdLoadStatus.IDLE
                            }
                            AnalyticsManager.trackAdLoaded("unity", "initialization")
                            val readyCallbacks = ArrayList(pendingAfterInitActions)
                            pendingAfterInitActions.clear()
                            pendingInitFailureActions.clear()
                            readyCallbacks.forEach { cb -> runCatching { cb() } }
                        }

                        override fun onInitializationFailed(
                            error: UnityAds.UnityAdsInitializationError,
                            message: String
                        ) {
                            Log.w(TAG, "Unity Ads initialization failed: $error - $message")
                            initStarted.set(false)
                            initCompleted.set(false)
                            _isInitializedFlow.value = false
                            _loadStatus.value = RewardedAdLoadStatus.ERROR
                            AnalyticsManager.trackAdLoadFailed("unity", "initialization", error.name)
                            dispatchInitFailure("Unable to load video ad right now. Please check your connection and retry.")
                        }
                    }
                )
            }.onFailure { err ->
                Log.w(TAG, "Unity Ads init threw: ${err.message}")
                initStarted.set(false)
                initCompleted.set(false)
                _isInitializedFlow.value = false
                _loadStatus.value = RewardedAdLoadStatus.ERROR
                AnalyticsManager.trackAdLoadFailed("unity", "initialization", err.javaClass.simpleName)
                dispatchInitFailure("Unable to load video ad right now. Please try again.")
            }
        }
    }

    private fun dispatchInitFailure(userMessage: String) {
        _statusMessage.value = userMessage
        val failCallbacks = ArrayList(pendingInitFailureActions)
        pendingAfterInitActions.clear()
        pendingInitFailureActions.clear()
        failCallbacks.forEach { cb -> runCatching { cb(userMessage) } }
    }

    fun preloadRewardedAd(
        gameId: String?,
        isTestMode: Boolean,
        placementId: String?,
        enabled: Boolean
    ) {
        val cleanId = placementId?.trim()?.takeIf { it.isNotBlank() }
            ?: AdMobConstants.DEFAULT_UNITY_REWARDED_PLACEMENT_ID
        activeRewardedPlacementId = cleanId

        if (!enabled) {
            rewardLoaded.set(false)
            loadedPlacementId = null
            _loadStatus.value = RewardedAdLoadStatus.IDLE
            _statusMessage.value = null
            return
        }

        if (rewardLoaded.get() && loadedPlacementId == cleanId) {
            _loadStatus.value = RewardedAdLoadStatus.READY
            return
        }
        if (isLoading.get() || isShowing.get()) return

        initializeIfNeeded(
            gameId = gameId,
            isTestMode = isTestMode,
            onReady = {
                loadRewardedInternal(cleanId, onLoaded = null, onFailed = null)
            },
            onFailed = { /* logged inside initializeIfNeeded */ }
        )
    }

    fun loadAndShowRewardedAd(
        activity: Activity,
        gameId: String?,
        isTestMode: Boolean,
        placementId: String?,
        onRewardEarned: (grantToken: String) -> Unit,
        onUnavailable: (String) -> Unit,
        onDismissed: (earnedReward: Boolean) -> Unit
    ) {
        val cleanId = placementId?.trim()?.takeIf { it.isNotBlank() }
            ?: AdMobConstants.DEFAULT_UNITY_REWARDED_PLACEMENT_ID
        activeRewardedPlacementId = cleanId

        if (isShowing.get()) {
            Log.d(TAG, "Unity rewarded ad is already showing; ignoring duplicate call.")
            return
        }

        val activityRef = WeakReference(activity)
        _statusMessage.value = "Loading video ad…"

        initializeIfNeeded(
            gameId = gameId,
            isTestMode = isTestMode,
            onReady = {
                val currentActivity = activityRef.get()
                if (currentActivity == null || currentActivity.isFinishing || currentActivity.isDestroyed) {
                    _loadStatus.value = RewardedAdLoadStatus.IDLE
                    onUnavailable("Unable to show video ad right now. Please try again.")
                    return@initializeIfNeeded
                }

                // Only call UnityAds.show() when the placement has actually finished loading!
                if (rewardLoaded.get() && loadedPlacementId == cleanId) {
                    showLoadedRewardedAd(
                        activity = currentActivity,
                        placementId = cleanId,
                        onRewardEarned = onRewardEarned,
                        onUnavailable = onUnavailable,
                        onDismissed = onDismissed
                    )
                } else {
                    _loadStatus.value = RewardedAdLoadStatus.LOADING
                    loadRewardedInternal(
                        placementId = cleanId,
                        onLoaded = {
                            val targetActivity = activityRef.get()
                            if (targetActivity == null || targetActivity.isFinishing || targetActivity.isDestroyed) {
                                _loadStatus.value = RewardedAdLoadStatus.READY
                                onUnavailable("Unable to show video ad right now. Please try again.")
                                return@loadRewardedInternal
                            }
                            showLoadedRewardedAd(
                                activity = targetActivity,
                                placementId = cleanId,
                                onRewardEarned = onRewardEarned,
                                onUnavailable = onUnavailable,
                                onDismissed = onDismissed
                            )
                        },
                        onFailed = { message ->
                            onUnavailable(message)
                        }
                    )
                }
            },
            onFailed = { message ->
                onUnavailable(message)
            }
        )
    }

    private fun loadRewardedInternal(
        placementId: String,
        onLoaded: (() -> Unit)?,
        onFailed: ((String) -> Unit)?
    ) {
        if (!isLoading.compareAndSet(false, true)) {
            Log.d(TAG, "Unity rewarded load already in progress for placement=$placementId")
            return
        }
        rewardLoaded.set(false)
        loadedPlacementId = null
        _loadStatus.value = RewardedAdLoadStatus.LOADING
        Log.i(TAG, "Loading Unity rewarded placement: $placementId")
        AnalyticsManager.trackAdRequested("unity", "rewarded")

        runOnMain {
            runCatching {
                UnityAds.load(placementId, object : IUnityAdsLoadListener {
                    override fun onUnityAdsAdLoaded(loadedId: String) {
                        isLoading.set(false)
                        rewardLoaded.set(true)
                        loadedPlacementId = loadedId
                        _loadStatus.value = RewardedAdLoadStatus.READY
                        _statusMessage.value = null
                        Log.i(TAG, "Unity rewarded ad loaded successfully: placement=$loadedId")
                        AnalyticsManager.trackAdLoaded("unity", "rewarded")
                        onLoaded?.invoke()
                    }

                    override fun onUnityAdsFailedToLoad(
                        failedId: String,
                        error: UnityAds.UnityAdsLoadError,
                        message: String
                    ) {
                        isLoading.set(false)
                        rewardLoaded.set(false)
                        loadedPlacementId = null
                        _loadStatus.value = RewardedAdLoadStatus.UNAVAILABLE
                        val userMsg = friendlyLoadErrorMessage(error)
                        _statusMessage.value = userMsg
                        Log.w(TAG, "Unity rewarded load failed: placement=$failedId, error=$error, message=$message")
                        AnalyticsManager.trackAdLoadFailed("unity", "rewarded", error.name)
                        onFailed?.invoke(userMsg)
                    }
                })
            }.onFailure { err ->
                isLoading.set(false)
                rewardLoaded.set(false)
                loadedPlacementId = null
                _loadStatus.value = RewardedAdLoadStatus.ERROR
                val userMsg = "Unable to load video ad right now. Please try again."
                _statusMessage.value = userMsg
                Log.w(TAG, "UnityAds.load threw: ${err.message}")
                AnalyticsManager.trackAdLoadFailed("unity", "rewarded", err.javaClass.simpleName)
                onFailed?.invoke(userMsg)
            }
        }
    }

    private fun showLoadedRewardedAd(
        activity: Activity,
        placementId: String,
        onRewardEarned: (grantToken: String) -> Unit,
        onUnavailable: (String) -> Unit,
        onDismissed: (earnedReward: Boolean) -> Unit
    ) {
        if (!isShowing.compareAndSet(false, true)) {
            return
        }
        val attemptToken = "unity_${UUID.randomUUID()}"
        val rewardGranted = AtomicBoolean(false)

        // Consume the loaded placement so a second show cannot reuse it.
        rewardLoaded.set(false)
        loadedPlacementId = null
        _loadStatus.value = RewardedAdLoadStatus.SHOWING
        _statusMessage.value = null
        Log.i(TAG, "Showing Unity rewarded ad: placement=$placementId, attempt=$attemptToken")
        AnalyticsManager.trackRewardedAdStarted("unity")

        runOnMain {
            runCatching {
                UnityAds.show(
                    activity,
                    placementId,
                    UnityAdsShowOptions(),
                    object : IUnityAdsShowListener {
                        override fun onUnityAdsShowStart(id: String) {
                            Log.i(TAG, "Unity rewarded ad started: placement=$id")
                            AnalyticsManager.trackAdImpression("unity", "rewarded")
                        }

                        override fun onUnityAdsShowClick(id: String) {
                            Log.d(TAG, "Unity rewarded ad clicked: placement=$id")
                            AnalyticsManager.trackAdClicked("unity", "rewarded")
                        }

                        override fun onUnityAdsShowComplete(
                            id: String,
                            state: UnityAds.UnityAdsShowCompletionState
                        ) {
                            isShowing.set(false)
                            _loadStatus.value = RewardedAdLoadStatus.IDLE
                            val earned = state == UnityAds.UnityAdsShowCompletionState.COMPLETED
                            Log.i(TAG, "Unity rewarded ad completed: placement=$id, state=$state, earned=$earned")
                            if (earned && rewardGranted.compareAndSet(false, true)) {
                                AnalyticsManager.trackRewardedAdCompleted("unity")
                                AnalyticsManager.trackRewardGranted("unity", AdMobConstants.EXEMPTION_DURATION_MINUTES)
                                onRewardEarned(attemptToken)
                            }
                            onDismissed(earned)
                        }

                        override fun onUnityAdsShowFailure(
                            id: String,
                            error: UnityAds.UnityAdsShowError,
                            message: String
                        ) {
                            isShowing.set(false)
                            _loadStatus.value = RewardedAdLoadStatus.ERROR
                            val userMsg = "Could not display video ad. Please retry in a moment."
                            _statusMessage.value = userMsg
                            Log.w(TAG, "Unity rewarded show failed: placement=$id, error=$error, message=$message")
                            AnalyticsManager.trackAdLoadFailed("unity", "rewarded", error.name)
                            onUnavailable(userMsg)
                        }
                    }
                )
            }.onFailure { err ->
                isShowing.set(false)
                _loadStatus.value = RewardedAdLoadStatus.ERROR
                val userMsg = "Could not open video ad. Please retry in a moment."
                _statusMessage.value = userMsg
                Log.w(TAG, "UnityAds.show threw: ${err.message}")
                AnalyticsManager.trackAdLoadFailed("unity", "rewarded", err.javaClass.simpleName)
                onUnavailable(userMsg)
            }
        }
    }

    private fun friendlyLoadErrorMessage(error: UnityAds.UnityAdsLoadError): String =
        when (error) {
            UnityAds.UnityAdsLoadError.NO_FILL ->
                "No video advertisement is available right now. Please try again in a moment."
            UnityAds.UnityAdsLoadError.TIMEOUT ->
                "Video advertisement timed out while loading. Please check your connection and retry."
            else ->
                "Unable to load video advertisement right now. Please try again."
        }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    companion object {
        private const val TAG = "UnityAdsManager"
    }
}
