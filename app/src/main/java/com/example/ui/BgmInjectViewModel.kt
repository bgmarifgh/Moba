package com.example.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.BgmInjectApplication
import com.example.core.model.AppBackendConfig
import com.example.core.model.CatalogueSyncDiagnostics
import com.example.core.model.GameDestinationStatus
import com.example.core.model.GameTarget
import com.example.core.model.Hero
import com.example.core.model.InjectionAdGate
import com.example.core.model.InjectionAdGateState
import com.example.core.model.InjectionAdTapAction
import com.example.core.model.InstallPhase
import com.example.core.model.InstallProgressState
import com.example.core.model.SafBackendStatus
import com.example.core.model.ShizukuStatus
import com.example.core.model.Skin
import com.example.core.model.StorageAccessState
import com.example.core.model.StorageMode
import com.example.core.model.ThemePreference
import com.example.data.local.BackupFileEntity
import com.example.data.local.InstallationHistoryEntity
import com.example.data.local.InstalledSkinEntity
import com.example.data.remote.BackendNotConfiguredException
import com.example.data.remote.buildSyncDiagnostics
import kotlinx.coroutines.Dispatchers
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

    private val _adGateState = MutableStateFlow(InjectionAdGateState())
    val adGateState: StateFlow<InjectionAdGateState> = _adGateState.asStateFlow()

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
        refreshCatalogue()
        viewModelScope.launch {
            installRepository.installState.collect { state ->
                if (state.phase in setOf(InstallPhase.COMPLETED, InstallPhase.FAILED, InstallPhase.CANCELLED)) {
                    _adGateState.value = InjectionAdGate.reset()
                }
            }
        }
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
                val config = catalogueRepository.loadAppConfig()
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
        _adGateState.value = InjectionAdGate.onBrowserReturn(_adGateState.value)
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
        val pkgId = skin.activePackage?.id
        _adGateState.value = InjectionAdGate.syncSelectedSkin(_adGateState.value, skin.id, pkgId)
        _pendingConfirmation.value = hero to skin
        refreshGameDestinations()
    }

    fun dismissInjectionConfirmation() {
        _pendingConfirmation.value = null
        _adGateState.value = InjectionAdGate.reset()
    }

    fun handleInjectionPrimaryTap(): InjectionAdTapAction {
        val pending = _pendingConfirmation.value ?: return InjectionAdTapAction.IgnoreDuplicateTap
        val skin = pending.second
        val (nextState, action) = InjectionAdGate.onPrimaryTap(
            current = _adGateState.value,
            skinId = skin.id,
            packageId = skin.activePackage?.id
        )
        _adGateState.value = nextState
        if (action is InjectionAdTapAction.ProceedToInject) {
            confirmAndStartInjection()
        }
        return action
    }

    fun onExternalAdLaunchFailed() {
        _adGateState.value = InjectionAdGate.onBrowserLaunchFailed(_adGateState.value)
        _actionMessage.value = "Unable to open browser. Please check your default browser app and try again."
    }

    fun confirmAndStartInjection() {
        val pending = _pendingConfirmation.value ?: return
        _pendingConfirmation.value = null
        _adGateState.value = InjectionAdGate.reset()
        _showInstallSheet.value = true
        installRepository.startInjection(pending.first, pending.second, selectedGameTarget.value)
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
            _adGateState.value = InjectionAdGate.reset()
        }
        refreshStorageAndMetrics()
    }

    fun cancelActiveInstall() {
        _adGateState.value = InjectionAdGate.reset()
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
