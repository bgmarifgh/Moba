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
import com.example.core.model.AdProviderType
import com.example.core.model.InjectionAdFlowState
import com.example.core.model.RewardedAdLoadStatus
import com.example.core.model.RewardedAdUiState
import com.example.core.model.SafBackendStatus
import com.example.core.model.ShizukuStatus
import com.example.core.model.Skin
import com.example.core.model.StorageAccessState
import com.example.core.model.StorageMode
import com.example.core.model.ThemePreference
import com.example.core.model.safeElapsedRealtime
import com.example.data.ads.AdsManager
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
import java.util.concurrent.atomic.AtomicBoolean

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
    val adsManager: AdsManager = container.adsManager
    private var adFreeExpiryTickerJob: Job? = null
    private val injectionGateInFlight = AtomicBoolean(false)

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

    private val _nowElapsedMillis = MutableStateFlow(safeElapsedRealtime())
    val nowElapsedMillis: StateFlow<Long> = _nowElapsedMillis.asStateFlow()

    private val _injectionAdFlowState = MutableStateFlow<InjectionAdFlowState>(InjectionAdFlowState.Idle)
    val injectionAdFlowState: StateFlow<InjectionAdFlowState> = _injectionAdFlowState.asStateFlow()

    private data class ClockSnapshot(
        val wallMillis: Long,
        val elapsedMillis: Long
    )

    private data class ProviderAdSnapshot(
        val adMobStatus: RewardedAdLoadStatus,
        val unityStatus: RewardedAdLoadStatus,
        val adMobMessage: String?,
        val unityMessage: String?
    )

    val rewardedAdUiState: StateFlow<RewardedAdUiState> = combine(
        _adMobConfig,
        _rewardState,
        combine(_nowMillis, _nowElapsedMillis, ::ClockSnapshot),
        combine(
            adsManager.adMobManager.loadStatus,
            adsManager.unityAdsManager.loadStatus,
            adsManager.adMobManager.statusMessage,
            adsManager.unityAdsManager.statusMessage,
            ::ProviderAdSnapshot
        ),
        _injectionAdFlowState
    ) { config, reward, clock, providerSnap, flowState ->
        val activeStatus = when (config.activeProvider) {
            AdProviderType.ADMOB -> providerSnap.adMobStatus
            AdProviderType.UNITY -> providerSnap.unityStatus
        }
        val activeMsg = when (config.activeProvider) {
            AdProviderType.ADMOB -> providerSnap.adMobMessage
            AdProviderType.UNITY -> providerSnap.unityMessage
        }
        val effectiveFlowState = if (
            flowState is InjectionAdFlowState.Loading && activeStatus == RewardedAdLoadStatus.SHOWING
        ) {
            InjectionAdFlowState.Showing
        } else {
            flowState
        }
        RewardedAdUiState(
            loadStatus = activeStatus,
            rewardState = reward,
            configuredDurationMinutes = AdMobConstants.EXEMPTION_DURATION_MINUTES,
            isRewardedEnabled = config.isRewardedAvailableForActiveProvider(),
            activeProvider = config.activeProvider,
            statusMessage = activeMsg,
            injectionAdFlowState = effectiveFlowState,
            nowMillis = clock.wallMillis,
            nowElapsedMillis = clock.elapsedMillis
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
                if (installRepository.isOperationActive()) return@collect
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
            if (installRepository.isOperationActive()) {
                _cacheSizeBytes.value = installRepository.getCacheSizeBytes()
                _backupSizeBytes.value = installRepository.getBackupSizeBytes()
                return@launch
            }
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
            if (installRepository.isOperationActive()) return@launch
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
            if (installRepository.isOperationActive()) {
                _actionMessage.value = "Cannot switch target game while an injection or restore is running."
                return@launch
            }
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
            if (installRepository.isOperationActive()) return@launch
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
        if (!injectionGateInFlight.get()) {
            _injectionAdFlowState.value = InjectionAdFlowState.Idle
        }
        _pendingConfirmation.value = hero to skin
        preloadRewardedIfEligible()
        refreshGameDestinations()
    }

    fun dismissInjectionConfirmation() {
        if (injectionGateInFlight.get()) return
        _injectionAdFlowState.value = InjectionAdFlowState.Idle
        _pendingConfirmation.value = null
    }

    /**
     * Single mandatory INJECT gate:
     * 1. Checks active tamper-resistant 60-minute ad-free exemption.
     * 2. If active, begins skin injection immediately.
     * 3. Otherwise loads and shows a rewarded video from the active provider (no silent fallback).
     * 4. Grants exact 60-minute exemption and starts injection ONCE only after SDK reward verification.
     * 5. Early close/skip or load failure aborts without injection and exposes Retry.
     */
    fun confirmAndStartInjection(activity: Activity?) {
        val pending = _pendingConfirmation.value ?: return
        if (installState.value.isRunning) return

        val (nowWall, nowElapsed) = refreshRewardClockAndExpiry()
        if (_rewardState.value.isAdFreeActive(nowWall, nowElapsed)) {
            _injectionAdFlowState.value = InjectionAdFlowState.Idle
            _pendingConfirmation.value = null
            _showInstallSheet.value = true
            installRepository.startInjection(pending.first, pending.second, selectedGameTarget.value)
            return
        }

        if (activity == null) {
            _injectionAdFlowState.value = InjectionAdFlowState.Failed(
                message = "Unable to display a video advertisement right now. Please try again.",
                canRetry = true
            )
            return
        }

        val config = _adMobConfig.value
        if (!config.isConfigValid || !config.enabled || !config.isRewardedAvailableForActiveProvider()) {
            _injectionAdFlowState.value = InjectionAdFlowState.Failed(
                message = "Video advertisements are temporarily unavailable. Please retry in a moment.",
                canRetry = true
            )
            return
        }

        if (!injectionGateInFlight.compareAndSet(false, true)) return
        _injectionAdFlowState.value = InjectionAdFlowState.Loading

        viewModelScope.launch {
            val anonymousUserId = runCatching { preferencesRepository.getOrCreateDeviceId() }.getOrNull()
            val latestPending = _pendingConfirmation.value
            if (latestPending == null) {
                injectionGateInFlight.set(false)
                _injectionAdFlowState.value = InjectionAdFlowState.Idle
                return@launch
            }

            adsManager.showMandatoryRewardedForInjection(
                activity = activity,
                config = config,
                anonymousUserId = anonymousUserId,
                onVerifiedReward = { grantToken, providerRaw ->
                    viewModelScope.launch {
                        val verifiedWall = System.currentTimeMillis()
                        val verifiedElapsed = safeElapsedRealtime()
                        _nowMillis.value = verifiedWall
                        _nowElapsedMillis.value = verifiedElapsed

                        val (updatedState, granted) = AdMobRewardEngine.grantVerifiedReward(
                            current = _rewardState.value,
                            grantToken = grantToken,
                            provider = providerRaw,
                            nowWallMillis = verifiedWall,
                            nowElapsedMillis = verifiedElapsed
                        )
                        val alreadyActive = updatedState.isAdFreeActive(verifiedWall, verifiedElapsed)
                        if (!granted && !alreadyActive) {
                            injectionGateInFlight.set(false)
                            _injectionAdFlowState.value = InjectionAdFlowState.Failed(
                                message = "We could not verify this reward. Please retry the advertisement.",
                                canRetry = true
                            )
                            return@launch
                        }

                        if (updatedState != _rewardState.value) {
                            _rewardState.value = updatedState
                            preferencesRepository.saveAdMobRewardState(updatedState)
                        }
                        if (granted) {
                            _actionMessage.value = "Reward verified! 1 hour ad-free unlocked."
                        }
                        scheduleAdFreeExpiryTicker()

                        _injectionAdFlowState.value = InjectionAdFlowState.Verified
                        val targetPending = _pendingConfirmation.value ?: latestPending
                        _pendingConfirmation.value = null
                        _showInstallSheet.value = true
                        installRepository.startInjection(
                            targetPending.first,
                            targetPending.second,
                            selectedGameTarget.value
                        )
                        _injectionAdFlowState.value = InjectionAdFlowState.Idle
                        injectionGateInFlight.set(false)
                    }
                },
                onCancelledEarly = { message ->
                    injectionGateInFlight.set(false)
                    _injectionAdFlowState.value = InjectionAdFlowState.Failed(
                        message = message,
                        canRetry = true
                    )
                    preloadRewardedIfEligible()
                },
                onFailed = { message ->
                    injectionGateInFlight.set(false)
                    _injectionAdFlowState.value = InjectionAdFlowState.Failed(
                        message = message,
                        canRetry = true
                    )
                    preloadRewardedIfEligible()
                }
            )
        }
    }

    fun shouldShowBanner(placement: AdMobPlacement): Boolean =
        adsManager.isBannerEligible(
            placement = placement,
            config = _adMobConfig.value,
            rewardState = _rewardState.value,
            nowWallMillis = _nowMillis.value,
            nowElapsedMillis = _nowElapsedMillis.value
        )

    private suspend fun hydrateAdMobFromStorage() {
        val cachedConfig = preferencesRepository.loadCachedAdMobConfig()
        if (cachedConfig != null) {
            _adMobConfig.value = cachedConfig
            adsManager.applyConfigAndInitialize(cachedConfig)
        }
        val storedReward = preferencesRepository.loadAdMobRewardState()
        val nowWall = System.currentTimeMillis()
        val nowElapsed = safeElapsedRealtime()
        _nowMillis.value = nowWall
        _nowElapsedMillis.value = nowElapsed
        val reconciled = AdMobRewardEngine.reconcileAndPrune(storedReward, nowWall, nowElapsed)
        _rewardState.value = reconciled
        if (reconciled != storedReward) {
            preferencesRepository.saveAdMobRewardState(reconciled)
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
        adsManager.applyConfigAndInitialize(remoteConfig)
        preloadRewardedIfEligible()
    }

    private fun preloadRewardedIfEligible() {
        val nowWall = System.currentTimeMillis()
        val nowElapsed = safeElapsedRealtime()
        adsManager.preloadRewardedIfEligible(
            config = _adMobConfig.value,
            rewardState = _rewardState.value,
            nowWallMillis = nowWall,
            nowElapsedMillis = nowElapsed
        )
    }

    private fun refreshRewardClockAndExpiry(): Pair<Long, Long> {
        val nowWall = System.currentTimeMillis()
        val nowElapsed = safeElapsedRealtime()
        _nowMillis.value = nowWall
        _nowElapsedMillis.value = nowElapsed
        val previous = _rewardState.value
        val wasActive = previous.isAdFreeActive(nowWall, nowElapsed)
        val reconciled = AdMobRewardEngine.reconcileAndPrune(previous, nowWall, nowElapsed)
        if (reconciled != previous) {
            _rewardState.value = reconciled
            viewModelScope.launch {
                preferencesRepository.saveAdMobRewardState(reconciled)
            }
        }
        val isActiveNow = reconciled.isAdFreeActive(nowWall, nowElapsed)
        if (wasActive && !isActiveNow) {
            preloadRewardedIfEligible()
        }
        scheduleAdFreeExpiryTicker()
        return nowWall to nowElapsed
    }

    private fun scheduleAdFreeExpiryTicker() {
        adFreeExpiryTickerJob?.cancel()
        val nowWall = System.currentTimeMillis()
        val nowElapsed = safeElapsedRealtime()
        if (!_rewardState.value.isAdFreeActive(nowWall, nowElapsed)) return
        adFreeExpiryTickerJob = viewModelScope.launch {
            while (true) {
                val currentWall = System.currentTimeMillis()
                val currentElapsed = safeElapsedRealtime()
                _nowMillis.value = currentWall
                _nowElapsedMillis.value = currentElapsed
                val remaining = _rewardState.value.remainingMillis(currentWall, currentElapsed)
                if (remaining <= 0L) {
                    val reconciled = AdMobRewardEngine.reconcileAndPrune(
                        _rewardState.value,
                        currentWall,
                        currentElapsed
                    )
                    if (reconciled != _rewardState.value) {
                        _rewardState.value = reconciled
                        preferencesRepository.saveAdMobRewardState(reconciled)
                    }
                    preloadRewardedIfEligible()
                    break
                }
                delay(minOf(remaining, 1_000L))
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
