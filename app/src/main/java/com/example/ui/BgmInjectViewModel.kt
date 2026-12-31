package com.example.ui

import android.app.Activity
import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.BgmInjectApplication
import com.example.core.model.AdMobConfig
import com.example.core.model.AdMobConstants
import com.example.core.model.AdMobPlacement
import com.example.core.model.AdMobRewardEngine
import com.example.core.model.AdMobRewardState
import com.example.core.model.AppBackendConfig
import com.example.core.model.CatalogueSyncDiagnostics
import com.example.core.model.GameDestinationStatus
import com.example.core.model.GameTarget
import com.example.core.model.Hero
import com.example.core.model.InstallProgressState
import com.example.core.model.RewardedAdLoadStatus
import com.example.core.model.RewardedAdUiState
import com.example.core.model.SafBackendStatus
import com.example.core.model.ShizukuStatus
import com.example.core.model.Skin
import com.example.core.model.StorageAccessState
import com.example.core.model.StorageMode
import com.example.core.model.AdProviderType
import com.example.core.model.ThemePreference
import com.example.data.local.BackupFileEntity
import com.example.data.local.InstallationHistoryEntity
import com.example.data.local.InstalledSkinEntity
import com.example.data.remote.BackendNotConfiguredException
import com.example.data.remote.buildSyncDiagnostics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface CatalogueStatus {
    data object Loading : CatalogueStatus
    data object Ready : CatalogueStatus
    data object NotConfigured : CatalogueStatus
    data class Error(val message: String) : CatalogueStatus
}

data class CatalogueUiState(
    val status: CatalogueStatus = CatalogueStatus.Loading,
    val appConfig: AppBackendConfig = AppBackendConfig(isConfigured = false),
    val heroes: List<Hero> = emptyList(),
    val skins: List<Skin> = emptyList(),
    val syncDiagnostics: CatalogueSyncDiagnostics? = null,
    val isRefreshing: Boolean = false
) {
    val featuredSkins: List<Skin>
        get() = skins.filter { it.isFeatured }

    val recentSkins: List<Skin>
        get() = skins.sortedByDescending { skin ->
            val pkgTime = skin.activePackage?.createdAt.orEmpty()
            if (pkgTime > skin.createdAt) pkgTime else skin.createdAt
        }.take(12)

    val popularSkins: List<Skin>
        get() = skins.filter { it.installCount > 0L }
            .sortedByDescending { it.installCount }
            .take(10)
}

class BgmInjectViewModel(application: Application) : AndroidViewModel(application) {

    private val container = (application as BgmInjectApplication).container
    private val catalogueRepository = container.catalogueRepository
    private val installRepository = container.installationRepository
    private val preferencesRepository = container.preferencesRepository
    private val storageAccessHelper = container.storageAccessHelper
    private val shizukuManager = container.shizukuManager
    private val adMobManager = container.adMobManager
    private val unityAdsManager = container.unityAdsManager
    private var adFreeExpiryTickerJob: Job? = null

    private val _catalogueState = MutableStateFlow(CatalogueUiState())
    val catalogueState: StateFlow<CatalogueUiState> = _catalogueState.asStateFlow()

    private val _storageState = MutableStateFlow<StorageAccessState>(
        StorageAccessState.NeedsPermission(
            isGameInstalled = false,
            reason = "Checking storage access…"
        )
    )
    val storageState: StateFlow<StorageAccessState> = _storageState.asStateFlow()

    val shizukuStatus: StateFlow<ShizukuStatus> = shizukuManager.statusFlow

    private val _safStatus = MutableStateFlow(SafBackendStatus())
    val safStatus: StateFlow<SafBackendStatus> = _safStatus.asStateFlow()

    val storageMode: StateFlow<StorageMode> = preferencesRepository.storageModeFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), StorageMode.SHIZUKU)

    val selectedGameTarget: StateFlow<GameTarget> = preferencesRepository.selectedGameTargetFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), GameTarget.MOBA)

    private val _gameDestinations = MutableStateFlow(
        GameTarget.entries.associateWith { GameDestinationStatus(target = it) }
    )
    val gameDestinations: StateFlow<Map<GameTarget, GameDestinationStatus>> =
        _gameDestinations.asStateFlow()

    private val _pendingConfirmation = MutableStateFlow<Pair<Hero, Skin>?>(null)
    val pendingConfirmation: StateFlow<Pair<Hero, Skin>?> = _pendingConfirmation.asStateFlow()

    private val _adMobConfig = MutableStateFlow(AdMobConfig.disabledFallback("Loading ad configuration."))
    val adMobConfig: StateFlow<AdMobConfig> = _adMobConfig.asStateFlow()

    private val _rewardState = MutableStateFlow(AdMobRewardState())
    val rewardState: StateFlow<AdMobRewardState> = _rewardState.asStateFlow()

    private val _nowMillis = MutableStateFlow(System.currentTimeMillis())
    val nowMillis: StateFlow<Long> = _nowMillis.asStateFlow()

    val rewardedAdUiState: StateFlow<RewardedAdUiState> = combine(
        _adMobConfig,
        _rewardState,
        adMobManager.loadStatus,
        adMobManager.statusMessage,
        _nowMillis
    ) { config, reward, loadStatus, statusMsg, now ->
        RewardedAdUiState(
            loadStatus = loadStatus,
            rewardState = reward,
            configuredDurationMinutes = config.rewarded.rewardDurationMinutes
                .takeIf { it > 0 } ?: AdMobConstants.DEFAULT_REWARD_DURATION_MINUTES,
            isRewardedEnabled = config.isConfigValid && config.enabled && config.rewarded.hasUsableAdUnit,
            statusMessage = statusMsg,
            nowMillis = now
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RewardedAdUiState())

    private val _cacheSizeBytes = MutableStateFlow(0L)
    val cacheSizeBytes: StateFlow<Long> = _cacheSizeBytes.asStateFlow()

    private val _backupSizeBytes = MutableStateFlow(0L)
    val backupSizeBytes: StateFlow<Long> = _backupSizeBytes.asStateFlow()

    private val _actionMessage = MutableStateFlow<String?>(null)
    val actionMessage: StateFlow<String?> = _actionMessage.asStateFlow()

    private val _showInstallSheet = MutableStateFlow(false)
    val showInstallSheet: StateFlow<Boolean> = _showInstallSheet.asStateFlow()

    val installState: StateFlow<InstallProgressState> = installRepository.installState

    val installedSkins: StateFlow<List<InstalledSkinEntity>> = installRepository.installedSkinsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val backups: StateFlow<List<BackupFileEntity>> = installRepository.backupsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val historyItems: StateFlow<List<InstallationHistoryEntity>> = installRepository.historyFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val themePreference: StateFlow<ThemePreference> = preferencesRepository.themePreferenceFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ThemePreference.OBSIDIAN)

    val autoBackupEnabled: StateFlow<Boolean> = preferencesRepository.autoBackupFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val wifiOnlyDownloads: StateFlow<Boolean> = preferencesRepository.wifiOnlyDownloadsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private data class StorageSyncKey(
        val shizukuInstalled: Boolean,
        val shizukuRunning: Boolean,
        val permissionGranted: Boolean,
        val userServiceConnected: Boolean,
        val isConnecting: Boolean,
        val isFullyReady: Boolean,
        val serviceUid: Int,
        val targetPackage: String,
        val failureLabel: String?,
        val diagnosticMessage: String,
        val mode: StorageMode,
        val safUri: String?,
        val selectedTarget: GameTarget
    )

    init {
        viewModelScope.launch {
            hydrateAdMobFromStorage()
        }
        refreshCatalogue()
        viewModelScope.launch {
            shizukuManager.refreshStatusAndAutoBindIfReady()
            refreshStorageAndMetrics()
        }
        viewModelScope.launch {
            var lastKey: StorageSyncKey? = null
            combine(
                shizukuManager.statusFlow,
                preferencesRepository.storageModeFlow,
                preferencesRepository.safTreeUriFlow,
                preferencesRepository.selectedGameTargetFlow
            ) { shizuku, mode, uri, target ->
                StorageSyncKey(
                    shizukuInstalled = shizuku.shizukuInstalled,
                    shizukuRunning = shizuku.shizukuRunning,
                    permissionGranted = shizuku.permissionGranted,
                    userServiceConnected = shizuku.userServiceConnected,
                    isConnecting = shizuku.isConnecting,
                    isFullyReady = shizuku.isFullyReady,
                    serviceUid = shizuku.serviceUid,
                    targetPackage = shizuku.targetPackage,
                    failureLabel = shizuku.failureCategory?.label,
                    diagnosticMessage = shizuku.diagnosticMessage,
                    mode = mode,
                    safUri = uri,
                    selectedTarget = target
                )
            }.collect { key ->
                if (key == lastKey) return@collect
                val shouldRefreshDestinations = lastKey == null ||
                    lastKey?.userServiceConnected != key.userServiceConnected ||
                    lastKey?.mode != key.mode ||
                    lastKey?.safUri != key.safUri ||
                    lastKey?.selectedTarget != key.selectedTarget
                lastKey = key
                shizukuManager.setSelectedTargetGame(key.selectedTarget)
                _storageState.value = installRepository.resolveStorageState(
                    target = key.selectedTarget,
                    forceProbe = false
                )
                _safStatus.value = installRepository.evaluateSafBackend(key.selectedTarget)
                if (shouldRefreshDestinations && !key.isConnecting) {
                    _gameDestinations.value = installRepository.evaluateAllGameDestinations()
                }
            }
        }
    }

    fun refreshCatalogue() {
        viewModelScope.launch {
            val isFirstLoad = _catalogueState.value.heroes.isEmpty() && _catalogueState.value.skins.isEmpty()
            _catalogueState.value = _catalogueState.value.copy(
                status = if (isFirstLoad) CatalogueStatus.Loading else _catalogueState.value.status,
                isRefreshing = true
            )

            if (!catalogueRepository.isBackendConfigured()) {
                _catalogueState.value = CatalogueUiState(
                    status = CatalogueStatus.NotConfigured,
                    appConfig = AppBackendConfig(isConfigured = false),
                    heroes = emptyList(),
                    skins = emptyList(),
                    isRefreshing = false
                )
                return@launch
            }

            try {
                // Fetch /api/settings safely so HTTP 503 or malformed config never blocks startup or catalogue loading.
                val config = runCatching { catalogueRepository.loadAppConfig() }
                    .onSuccess { applyRemoteAdMobConfig(it) }
                    .getOrElse {
                        _catalogueState.value.appConfig.copy(isConfigured = true)
                    }
                val heroesResult = catalogueRepository.loadAllHeroes()
                val skinsResult = catalogueRepository.loadAllSkins()
                val packagesResult = runCatching { catalogueRepository.loadAllPackages() }.getOrNull()
                val diagnostics = buildSyncDiagnostics(heroesResult, skinsResult, packagesResult)

                val syncIncomplete = !heroesResult.isComplete || !skinsResult.isComplete ||
                    heroesResult.failedPages > 0 || skinsResult.failedPages > 0
                val hasExistingCatalogue = _catalogueState.value.heroes.isNotEmpty() || _catalogueState.value.skins.isNotEmpty()

                if (syncIncomplete) {
                    val errorSummary = diagnostics.lastError
                        ?: "Catalogue sync was incomplete (${diagnostics.heroesLoaded}/${diagnostics.totalRemoteHeroes} heroes, ${diagnostics.skinsLoaded}/${diagnostics.totalRemoteSkins} skins)."
                    if (hasExistingCatalogue) {
                        _catalogueState.value = _catalogueState.value.copy(
                            status = CatalogueStatus.Ready,
                            appConfig = config,
                            syncDiagnostics = diagnostics,
                            isRefreshing = false
                        )
                        _actionMessage.value = "Refresh incomplete; keeping previously loaded catalogue. $errorSummary"
                    } else if (heroesResult.items.isNotEmpty() || skinsResult.items.isNotEmpty()) {
                        _catalogueState.value = CatalogueUiState(
                            status = CatalogueStatus.Ready,
                            appConfig = config,
                            heroes = heroesResult.items,
                            skins = skinsResult.items,
                            syncDiagnostics = diagnostics,
                            isRefreshing = false
                        )
                        _actionMessage.value = "Partial catalogue loaded (${diagnostics.skinsLoaded}/${diagnostics.totalRemoteSkins} skins). $errorSummary"
                    } else {
                        _catalogueState.value = _catalogueState.value.copy(
                            status = CatalogueStatus.Error(errorSummary),
                            appConfig = config,
                            syncDiagnostics = diagnostics,
                            isRefreshing = false
                        )
                    }
                } else {
                    _catalogueState.value = CatalogueUiState(
                        status = CatalogueStatus.Ready,
                        appConfig = config,
                        heroes = heroesResult.items,
                        skins = skinsResult.items,
                        syncDiagnostics = diagnostics,
                        isRefreshing = false
                    )
                }
            } catch (_: BackendNotConfiguredException) {
                _catalogueState.value = _catalogueState.value.copy(
                    status = CatalogueStatus.NotConfigured,
                    isRefreshing = false
                )
            } catch (t: Throwable) {
                val hasExistingCatalogue = _catalogueState.value.heroes.isNotEmpty() || _catalogueState.value.skins.isNotEmpty()
                if (hasExistingCatalogue) {
                    _catalogueState.value = _catalogueState.value.copy(
                        isRefreshing = false
                    )
                    _actionMessage.value = t.message ?: "Unable to refresh catalogue; keeping previous data."
                } else {
                    _catalogueState.value = _catalogueState.value.copy(
                        status = CatalogueStatus.Error(t.message ?: "Unable to load skin catalogue."),
                        isRefreshing = false
                    )
                }
            }
        }
    }

    fun refreshStorageAndMetrics() {
        viewModelScope.launch {
            val target = selectedGameTarget.value
            _storageState.value = installRepository.resolveStorageState(target)
            _safStatus.value = installRepository.evaluateSafBackend(target)
            _gameDestinations.value = installRepository.evaluateAllGameDestinations()
            _cacheSizeBytes.value = installRepository.getCacheSizeBytes()
            _backupSizeBytes.value = installRepository.getBackupSizeBytes()
        }
    }

    fun refreshBackendsOnResume() {
        viewModelScope.launch {
            shizukuManager.refreshStatusAndAutoBindIfReady()
            refreshStorageAndMetrics()
        }
    }

    fun onAppResumed() {
        refreshRewardClockAndExpiry()
        preloadRewardedIfEligible()
        refreshBackendsOnResume()
    }

    fun selectGameTarget(target: GameTarget) {
        viewModelScope.launch {
            preferencesRepository.setSelectedGameTarget(target)
            shizukuManager.setSelectedTargetGame(target)
            if (shizukuManager.isServiceConnected()) {
                withContext(Dispatchers.IO) {
                    shizukuManager.refreshAccessProbe(target)
                }
            }
            _storageState.value = installRepository.resolveStorageState(target)
            _safStatus.value = installRepository.evaluateSafBackend(target)
            _gameDestinations.value = installRepository.evaluateAllGameDestinations()
        }
    }

    fun refreshGameDestinations() {
        viewModelScope.launch {
            if (shizukuManager.isServiceConnected()) {
                withContext(Dispatchers.IO) {
                    shizukuManager.refreshAccessProbe(selectedGameTarget.value)
                }
            }
            _storageState.value = installRepository.resolveStorageState(selectedGameTarget.value)
            _gameDestinations.value = installRepository.evaluateAllGameDestinations()
        }
    }

    fun setStorageMode(mode: StorageMode) {
        viewModelScope.launch {
            preferencesRepository.setStorageMode(mode)
            if (mode == StorageMode.SHIZUKU) {
                shizukuManager.refreshStatusAndAutoBindIfReady()
            }
            val target = selectedGameTarget.value
            _storageState.value = installRepository.resolveStorageState(target)
            _safStatus.value = installRepository.evaluateSafBackend(target)
            _gameDestinations.value = installRepository.evaluateAllGameDestinations()
        }
    }

    fun connectShizuku() {
        viewModelScope.launch {
            val status = shizukuManager.connectAndVerify()
            refreshStorageAndMetrics()
            _actionMessage.value = status.diagnosticMessage
        }
    }

    fun authorizeShizuku() {
        shizukuManager.requestPermission()
    }

    fun recheckShizukuAccess() {
        viewModelScope.launch {
            val target = selectedGameTarget.value
            val status = if (shizukuManager.isServiceConnected()) {
                withContext(Dispatchers.IO) {
                    shizukuManager.refreshAccessProbe(target)
                }
            } else {
                shizukuManager.connectAndVerify()
            }
            refreshStorageAndMetrics()
            _actionMessage.value = status.diagnosticMessage
        }
    }

    fun disconnectShizuku() {
        shizukuManager.disconnect()
        refreshStorageAndMetrics()
        _actionMessage.value = "Shizuku disconnected."
    }

    fun testSafAccess() {
        viewModelScope.launch {
            val target = selectedGameTarget.value
            val status = installRepository.evaluateSafBackend(target)
            _safStatus.value = status
            _storageState.value = installRepository.resolveStorageState(target)
            _gameDestinations.value = installRepository.evaluateAllGameDestinations()
            _actionMessage.value = status.diagnosticMessage
        }
    }

    fun onSafTreeGranted(uri: Uri?) {
        if (uri == null) return
        viewModelScope.launch {
            try {
                storageAccessHelper.takePersistablePermission(uri)
                preferencesRepository.setSafTreeUri(uri.toString())
                preferencesRepository.setStorageMode(StorageMode.SAF)
                refreshStorageAndMetrics()
                _actionMessage.value = "Folder access granted and saved."
            } catch (t: Throwable) {
                _actionMessage.value = "Could not persist folder permission: ${t.message}"
            }
        }
    }

    fun requestInjectionConfirmation(hero: Hero, skin: Skin) {
        refreshRewardClockAndExpiry()
        _pendingConfirmation.value = hero to skin
        preloadRewardedIfEligible()
        refreshGameDestinations()
    }

    fun dismissInjectionConfirmation() {
        _pendingConfirmation.value = null
    }

    fun confirmAndStartInjection() {
        val pending = _pendingConfirmation.value ?: return
        _pendingConfirmation.value = null
        consumePendingRewardOnFirstInjection()
        _showInstallSheet.value = true
        installRepository.startInjection(pending.first, pending.second, selectedGameTarget.value)
    }

    fun watchOptionalRewardedAd(activity: Activity) {
        val now = System.currentTimeMillis()
        _nowMillis.value = now
        val config = _adMobConfig.value
        val currentReward = AdMobRewardEngine.pruneExpired(_rewardState.value, now)
        if (currentReward != _rewardState.value) {
            _rewardState.value = currentReward
            viewModelScope.launch { preferencesRepository.saveAdMobRewardState(currentReward) }
        }

        if (currentReward.hasPendingReward) {
            _actionMessage.value = "Your ${AdMobRewardEngine.formatDurationLabel(currentReward.pendingRewardDurationMinutes)} ad-free reward is ready and will start on your next injection."
            return
        }
        if (currentReward.isAdFreeActive(now)) {
            _actionMessage.value = "Ad-free mode is already active (${currentReward.remainingMinutes(now)}m left)."
            return
        }

        val durationMinutes = config.rewarded.rewardDurationMinutes
            .takeIf { it > 0 } ?: AdMobConstants.DEFAULT_REWARD_DURATION_MINUTES

        if (config.activeProvider == AdProviderType.UNITY) {
            val unityCfg = config.unityConfig
            if (!unityCfg.enabled || !unityCfg.hasUsableGameId) {
                _actionMessage.value = "Unity Ads are currently unavailable. You can still inject anytime."
                return
            }
            unityAdsManager.initializeIfNeeded(unityCfg.gameId, unityCfg.testMode)
            unityAdsManager.loadAndShowRewardedAd(
                activity = activity,
                adUnitId = unityCfg.rewardedAdUnitId,
                onRewardEarned = { grantToken ->
                    onRewardedAdEarned(durationMinutes, grantToken)
                },
                onUnavailable = { message ->
                    _actionMessage.value = message
                },
                onDismissed = { earned ->
                    if (!earned) {
                        _actionMessage.value = "Ad closed before completion. You can still inject anytime."
                    }
                    preloadRewardedIfEligible()
                }
            )
        } else {
            if (!config.isConfigValid || !config.enabled || !config.rewarded.hasUsableAdUnit) {
                _actionMessage.value = "Optional rewarded ads are currently unavailable. You can still inject anytime."
                return
            }
            adMobManager.loadAndShowRewardedAd(
                activity = activity,
                adUnitId = config.rewarded.adUnitId,
                onRewardEarned = { grantToken ->
                    onRewardedAdEarned(durationMinutes, grantToken)
                },
                onUnavailable = { message ->
                    _actionMessage.value = message
                },
                onDismissed = { earned ->
                    if (!earned) {
                        _actionMessage.value = "Ad closed before completion. You can still inject anytime."
                    }
                    preloadRewardedIfEligible()
                }
            )
        }
    }

    fun shouldShowBanner(placement: AdMobPlacement): Boolean =
        _adMobConfig.value.shouldShowBanner(placement, _rewardState.value, _nowMillis.value)

    private suspend fun hydrateAdMobFromStorage() {
        val cachedConfig = preferencesRepository.loadCachedAdMobConfig()
        if (cachedConfig != null) {
            _adMobConfig.value = cachedConfig
            if (cachedConfig.enabled) {
                if (cachedConfig.activeProvider == AdProviderType.UNITY) {
                    unityAdsManager.initializeIfNeeded(cachedConfig.unityConfig.gameId, cachedConfig.unityConfig.testMode)
                } else if (cachedConfig.banner.hasUsableAdUnit || cachedConfig.rewarded.hasUsableAdUnit) {
                    adMobManager.initializeIfNeeded()
                }
            }
        }
        val storedReward = preferencesRepository.loadAdMobRewardState()
        val now = System.currentTimeMillis()
        _nowMillis.value = now
        val pruned = AdMobRewardEngine.pruneExpired(storedReward, now)
        _rewardState.value = pruned
        if (pruned != storedReward) {
            preferencesRepository.saveAdMobRewardState(pruned)
        }
        scheduleAdFreeExpiryTicker()
        preloadRewardedIfEligible()
    }

    private fun applyRemoteAdMobConfig(appConfig: AppBackendConfig) {
        val remoteConfig = appConfig.adMobConfig ?: return
        if (!remoteConfig.isConfigValid) {
            if (!_adMobConfig.value.isConfigValid) {
                _adMobConfig.value = remoteConfig
            }
            return
        }
        _adMobConfig.value = remoteConfig
        appConfig.rawAdMobConfigJson?.let { rawJson ->
            viewModelScope.launch {
                preferencesRepository.saveCachedAdMobConfigJson(rawJson)
            }
        }
        if (remoteConfig.enabled) {
            if (remoteConfig.activeProvider == AdProviderType.UNITY) {
                unityAdsManager.initializeIfNeeded(remoteConfig.unityConfig.gameId, remoteConfig.unityConfig.testMode)
            } else if (remoteConfig.banner.hasUsableAdUnit || remoteConfig.rewarded.hasUsableAdUnit) {
                adMobManager.initializeIfNeeded()
            }
        }
        preloadRewardedIfEligible()
    }

    private fun preloadRewardedIfEligible() {
        val config = _adMobConfig.value
        val now = System.currentTimeMillis()
        val eligible = config.canOfferRewardedAd(_rewardState.value, now)
        if (config.activeProvider == AdProviderType.UNITY) {
            val unityCfg = config.unityConfig
            if (unityCfg.enabled && unityCfg.hasUsableGameId) {
                unityAdsManager.initializeIfNeeded(unityCfg.gameId, unityCfg.testMode)
                unityAdsManager.preloadRewardedAd(unityCfg.rewardedAdUnitId, eligible)
            }
        } else {
            adMobManager.preloadRewardedAd(
                adUnitId = config.rewarded.adUnitId,
                enabled = eligible
            )
        }
    }

    private fun onRewardedAdEarned(durationMinutes: Int, grantToken: String) {
        val (updated, granted) = AdMobRewardEngine.grantPendingReward(
            current = _rewardState.value,
            durationMinutes = durationMinutes,
            grantToken = grantToken
        )
        if (!granted) return
        _rewardState.value = updated
        viewModelScope.launch {
            preferencesRepository.saveAdMobRewardState(updated)
        }
        val label = AdMobRewardEngine.formatDurationLabel(updated.pendingRewardDurationMinutes)
        _actionMessage.value = "Ad-free reward earned! Your $label timer starts on your first injection."
    }

    private fun consumePendingRewardOnFirstInjection() {
        val now = System.currentTimeMillis()
        _nowMillis.value = now
        val result = AdMobRewardEngine.consumePendingRewardOnFirstInjection(_rewardState.value, now)
        if (result.state != _rewardState.value) {
            _rewardState.value = result.state
            viewModelScope.launch {
                preferencesRepository.saveAdMobRewardState(result.state)
            }
        }
        if (result.timerStarted) {
            val label = AdMobRewardEngine.formatDurationLabel(result.activatedDurationMinutes)
            _actionMessage.value = "$label ad-free mode started."
            scheduleAdFreeExpiryTicker()
        }
    }

    private fun refreshRewardClockAndExpiry() {
        val now = System.currentTimeMillis()
        _nowMillis.value = now
        val pruned = AdMobRewardEngine.pruneExpired(_rewardState.value, now)
        if (pruned != _rewardState.value) {
            _rewardState.value = pruned
            viewModelScope.launch {
                preferencesRepository.saveAdMobRewardState(pruned)
            }
            preloadRewardedIfEligible()
        }
        scheduleAdFreeExpiryTicker()
    }

    private fun scheduleAdFreeExpiryTicker() {
        adFreeExpiryTickerJob?.cancel()
        val expiresAt = _rewardState.value.adFreeExpiresAtMillis
        val now = System.currentTimeMillis()
        if (expiresAt <= now) return
        adFreeExpiryTickerJob = viewModelScope.launch {
            while (true) {
                val currentNow = System.currentTimeMillis()
                val remaining = _rewardState.value.remainingMillis(currentNow)
                if (remaining <= 0L) {
                    refreshRewardClockAndExpiry()
                    break
                }
                delay(minOf(remaining, 30_000L))
                _nowMillis.value = System.currentTimeMillis()
            }
        }
    }

    fun showMessage(message: String) {
        _actionMessage.value = message
    }

    fun openInstallSheet() {
        _showInstallSheet.value = true
    }

    fun dismissInstallSheet() {
        _showInstallSheet.value = false
        if (!installState.value.isRunning) {
            installRepository.resetInstallState()
        }
        refreshStorageAndMetrics()
    }

    fun cancelActiveInstall() {
        installRepository.cancelActiveInstall()
    }

    fun retryLastInstall() {
        installRepository.retryLastInstall()
    }

    fun restoreSkin(skin: InstalledSkinEntity) {
        viewModelScope.launch {
            val result = installRepository.restoreSkin(skin)
            result.onSuccess { restored ->
                _actionMessage.value = "Restored original files for ${skin.skinName} ($restored files)."
            }.onFailure { err ->
                _actionMessage.value = err.message ?: "Failed to restore skin."
            }
            refreshStorageAndMetrics()
        }
    }

    fun restoreAllBackups() {
        viewModelScope.launch {
            val result = installRepository.restoreAllBackups()
            result.onSuccess { count ->
                _actionMessage.value = "Restored $count backed-up files to original state."
            }.onFailure { err ->
                _actionMessage.value = err.message ?: "Failed to restore backups."
            }
            refreshStorageAndMetrics()
        }
    }

    fun clearDownloadCache() {
        viewModelScope.launch {
            val freed = installRepository.clearDownloadCache()
            _cacheSizeBytes.value = installRepository.getCacheSizeBytes()
            _actionMessage.value = if (freed > 0L) {
                "Cleared ${freed / 1024} KB of temporary downloads."
            } else {
                "Download cache is already empty."
            }
        }
    }

    fun setThemePreference(preference: ThemePreference) {
        viewModelScope.launch {
            preferencesRepository.setThemePreference(preference)
        }
    }

    fun setAutoBackup(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setAutoBackup(enabled)
        }
    }

    fun setWifiOnlyDownloads(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setWifiOnlyDownloads(enabled)
        }
    }

    fun clearActionMessage() {
        _actionMessage.value = null
    }

    fun suggestedSafInitialUri(): Uri =
        storageAccessHelper.buildSuggestedInitialUri(selectedGameTarget.value)

    companion object {
        val Factory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : androidx.lifecycle.ViewModel> create(
                modelClass: Class<T>,
                extras: androidx.lifecycle.viewmodel.CreationExtras
            ): T {
                val app = extras[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY]
                    ?: error("Application key missing from CreationExtras")
                return BgmInjectViewModel(app) as T
            }
        }
    }
}
