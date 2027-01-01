package com.example.data.repository

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.core.analytics.AnalyticsManager
import com.example.core.model.AppBackendConfig
import com.example.core.model.GameDestinationStatus
import com.example.core.model.GameProcessState
import com.example.core.model.GameTarget
import com.example.core.model.Hero
import com.example.core.model.InstallPhase
import com.example.core.model.InstallProgressState
import com.example.core.model.SafBackendStatus
import com.example.core.model.Skin
import com.example.core.model.SkinPackage
import com.example.core.model.StorageAccessState
import com.example.core.model.StorageMode
import com.example.data.local.BackupDao
import com.example.data.local.BackupFileEntity
import com.example.data.local.HistoryDao
import com.example.data.local.InstallationHistoryEntity
import com.example.data.local.InstalledSkinDao
import com.example.data.local.InstalledSkinEntity
import com.example.data.local.PreferencesRepository
import com.example.data.remote.CatalogueApiService
import com.example.data.remote.InstallationHistoryInsertDto
import com.example.data.remote.NeonApiClient
import com.example.data.remote.PaginatedResult
import android.util.Log
import com.example.core.model.InstallPhaseTimings
import com.example.data.storage.BackupAndInstallEngine
import com.example.data.storage.ChecksumMismatchException
import com.example.data.storage.ChecksumVerifier
import com.example.data.storage.GameRunningException
import com.example.data.storage.InstallFailureClassifier
import com.example.data.storage.PackageDownloader
import com.example.data.storage.PartialInjectionException
import com.example.data.storage.StorageAccessHelper
import com.example.data.storage.ZipPackageValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

class CatalogueRepository(
    private val service: CatalogueApiService
) {
    fun isBackendConfigured(): Boolean = service.isConfigured()

    suspend fun checkHealth(): Boolean = service.checkHealth()

    suspend fun loadAppConfig(): AppBackendConfig = service.fetchAppConfig()

    suspend fun loadAllHeroes(pageSize: Int = NeonApiClient.DEFAULT_PAGE_SIZE): PaginatedResult<Hero> =
        service.fetchAllPublishedHeroes(pageSize = pageSize)

    suspend fun loadAllSkins(
        pageSize: Int = NeonApiClient.DEFAULT_PAGE_SIZE,
        heroId: String? = null
    ): PaginatedResult<Skin> =
        service.fetchAllPublishedSkins(pageSize = pageSize, heroId = heroId)

    suspend fun loadSkinsForHero(heroId: String): List<Skin> =
        service.fetchSkinsForHero(heroId)

    suspend fun loadPackages(
        skinId: String? = null,
        page: Int = 1,
        limit: Int = NeonApiClient.DEFAULT_PAGE_SIZE
    ): List<SkinPackage> =
        service.fetchAllPackages(skinId = skinId, pageSize = limit).items

    suspend fun loadAllPackages(
        skinId: String? = null,
        pageSize: Int = NeonApiClient.DEFAULT_PAGE_SIZE
    ): PaginatedResult<SkinPackage> =
        service.fetchAllPackages(skinId = skinId, pageSize = pageSize)
}

class SkinInstallationRepository(
    private val context: Context,
    private val apiService: CatalogueApiService,
    private val storageAccessHelper: StorageAccessHelper,
    private val packageDownloader: PackageDownloader,
    private val backupAndInstallEngine: BackupAndInstallEngine,
    private val preferencesRepository: PreferencesRepository,
    private val installedSkinDao: InstalledSkinDao,
    private val backupDao: BackupDao,
    private val historyDao: HistoryDao
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val installMutex = Mutex()
    private var activeJob: Job? = null
    private var lastAttemptedSkin: Pair<Hero, Skin>? = null
    private var lastAttemptedTarget: GameTarget? = null

    private val _installState = MutableStateFlow(InstallProgressState())
    val installState: StateFlow<InstallProgressState> = _installState.asStateFlow()

    val installedSkinsFlow: Flow<List<InstalledSkinEntity>> = installedSkinDao.observeAll()
    val backupsFlow: Flow<List<BackupFileEntity>> = backupDao.observeAllBackups()
    val historyFlow: Flow<List<InstallationHistoryEntity>> = historyDao.observeAll()

    fun isOperationActive(): Boolean = installMutex.isLocked

    fun startInjection(hero: Hero, skin: Skin, explicitTarget: GameTarget? = null) {
        if (!installMutex.tryLock()) {
            return
        }
        lastAttemptedSkin = hero to skin
        val initialVersion = skin.activePackage?.version ?: "unknown"
        val initialTarget = explicitTarget ?: GameTarget.MOBA

        // Reset immediately on caller thread so stale COMPLETED state from an earlier run can never flash.
        _installState.value = InstallProgressState(
            skinId = skin.id,
            skinName = skin.name,
            heroName = hero.name,
            packageVersion = initialVersion,
            targetGame = initialTarget,
            targetAssetsPath = initialTarget.fixedAssetsPath ?: initialTarget.packageName,
            phase = InstallPhase.VERIFYING_PACKAGE,
            statusDetail = "Preparing injection…"
        )

        activeJob = scope.launch {
            val overallStartNs = System.nanoTime()
            val targetGame = explicitTarget ?: preferencesRepository.selectedGameTargetFlow.first()
            lastAttemptedTarget = targetGame
            var currentVersion = initialVersion
            val pkg = skin.activePackage
            var currentPhase = InstallPhase.VERIFYING_PACKAGE
            var lockedBackend: StorageMode? = null
            var verifiedAssetsPath: String = targetGame.fixedAssetsPath ?: targetGame.packageName
            var downloadedZipFile: File? = null
            var gameFilesTouched = false
            var storageVerifyMs = 0L
            var downloadMs = 0L
            var checksumMs = 0L
            var zipValidationMs = 0L

            try {
                // 1. Verify published, compatible package & lock destination game + storage backend
                _installState.value = InstallProgressState(
                    skinId = skin.id,
                    skinName = skin.name,
                    heroName = hero.name,
                    packageVersion = currentVersion,
                    targetGame = targetGame,
                    targetAssetsPath = verifiedAssetsPath,
                    phase = InstallPhase.VERIFYING_PACKAGE,
                    statusDetail = "Verifying ${targetGame.shortLabel} destination…"
                )

                if (pkg == null || !skin.isAvailableToInstall) {
                    throw IOException("This skin does not currently have a published, compatible package.")
                }
                currentVersion = pkg.version
                val cachedCandidate = packageDownloader.getFinalPackageFile(pkg.id, pkg.version)
                if (cachedCandidate.exists() && cachedCandidate.length() > 0L) {
                    downloadedZipFile = cachedCandidate
                }

                val storageVerifyStartNs = System.nanoTime()
                val preferredMode = preferencesRepository.storageModeFlow.first()
                val persistedUri = preferencesRepository.safTreeUriFlow.first()
                val resolvedTarget = storageAccessHelper.requireTargetStorageLocked(
                    storageMode = preferredMode,
                    persistedUriString = persistedUri,
                    target = targetGame
                )
                storageVerifyMs = (System.nanoTime() - storageVerifyStartNs) / 1_000_000L
                lockedBackend = resolvedTarget.concreteMode
                verifiedAssetsPath = resolvedTarget.verifiedDestinationPath

                _installState.value = _installState.value.copy(
                    activeBackend = lockedBackend,
                    targetGame = targetGame,
                    targetAssetsPath = verifiedAssetsPath,
                    statusDetail = "Locked ${targetGame.shortLabel} (${lockedBackend.label}) • Checking game status…"
                )

                // Safety check: block injection only if the selected game is running
                assertGameNotRunning(lockedBackend, targetGame)

                val cachedAlreadyValid = downloadedZipFile?.let {
                    it.exists() && ChecksumVerifier.verifySha256(it, pkg.sha256Checksum)
                } == true

                if (!cachedAlreadyValid && preferencesRepository.wifiOnlyDownloadsFlow.first() && !isOnUnmeteredOrWifi()) {
                    throw IOException("Wi-Fi-only downloads are enabled in Settings. Connect to Wi-Fi or disable the setting.")
                }

                // 2. Obtain authorized signed download URL
                currentPhase = InstallPhase.AUTHORIZING_DOWNLOAD
                _installState.value = _installState.value.copy(
                    phase = InstallPhase.AUTHORIZING_DOWNLOAD,
                    totalBytes = pkg.fileSize,
                    statusDetail = "Preparing package download…"
                )
                val deviceId = preferencesRepository.getOrCreateDeviceId()
                val signedUrl = apiService.authorizePackageDownloadUrl(pkg, deviceId)

                // 3 & 4. Download ZIP with streaming progress & Range resume
                currentPhase = InstallPhase.DOWNLOADING
                _installState.value = _installState.value.copy(
                    phase = InstallPhase.DOWNLOADING,
                    statusDetail = "Downloading package v${pkg.version}…"
                )
                AnalyticsManager.trackSkinDownloadStarted(skin.id, pkg.version)
                val dlStartNs = System.nanoTime()
                val zipFile = try {
                    packageDownloader.downloadPackage(
                        signedUrl = signedUrl,
                        packageId = pkg.id,
                        version = pkg.version,
                        expectedSize = pkg.fileSize,
                        expectedSha256 = pkg.sha256Checksum
                    ) { downloaded, total ->
                        _installState.value = _installState.value.copy(
                            phase = InstallPhase.DOWNLOADING,
                            downloadedBytes = downloaded,
                            totalBytes = if (total > 0L) total else pkg.fileSize,
                            statusDetail = "Downloading (${formatBytes(downloaded)} / ${formatBytes(if (total > 0L) total else pkg.fileSize)})"
                        )
                    }
                } catch (t: Throwable) {
                    AnalyticsManager.trackSkinDownloadFailed(skin.id, t.message ?: "download_failed")
                    throw t
                }
                downloadMs = (System.nanoTime() - dlStartNs) / 1_000_000L
                AnalyticsManager.trackSkinDownloadCompleted(skin.id, pkg.version)
                downloadedZipFile = zipFile

                // 5. Verify SHA-256 checksum
                currentPhase = InstallPhase.VERIFYING_CHECKSUM
                _installState.value = _installState.value.copy(
                    phase = InstallPhase.VERIFYING_CHECKSUM,
                    statusDetail = "Verifying package integrity…"
                )
                val checksumStartNs = System.nanoTime()
                val checksumValid = ChecksumVerifier.verifySha256(zipFile, pkg.sha256Checksum)
                checksumMs = (System.nanoTime() - checksumStartNs) / 1_000_000L
                if (!checksumValid) {
                    zipFile.delete()
                    downloadedZipFile = null
                    val checksumErr = "Package checksum verification failed."
                    AnalyticsManager.trackSkinDownloadFailed(skin.id, checksumErr)
                    throw ChecksumMismatchException("$checksumErr The corrupted file was deleted.")
                }

                // 6. Validate flexible ZIP structure & path safety (all valid asset folders supported)
                currentPhase = InstallPhase.VALIDATING_ZIP
                _installState.value = _installState.value.copy(
                    phase = InstallPhase.VALIDATING_ZIP,
                    statusDetail = "Inspecting archive contents & safety rules…"
                )
                val zipValStartNs = System.nanoTime()
                val validation = ZipPackageValidator.validate(zipFile)
                zipValidationMs = (System.nanoTime() - zipValStartNs) / 1_000_000L

                // 7, 8, 9. Re-check selected game isn't running -> Backup originals -> Extract & copy -> Read-back verify
                assertGameNotRunning(lockedBackend, targetGame)
                val autoBackup = preferencesRepository.autoBackupFlow.first()
                currentPhase = InstallPhase.BACKING_UP
                AnalyticsManager.trackSkinInstallStarted(skin.id, targetGame.packageName)
                val report = try {
                    backupAndInstallEngine.installValidatedPackage(
                        zipFile = zipFile,
                        validation = validation,
                        targetStorage = resolvedTarget.storage,
                        skinId = skin.id,
                        heroId = hero.id,
                        heroName = hero.name,
                        skinName = skin.name,
                        skinRarity = skin.rarity,
                        skinArtworkUrl = skin.artworkUrl,
                        packageId = pkg.id,
                        packageVersion = pkg.version,
                        autoBackup = autoBackup,
                        targetGame = targetGame,
                        verifiedAssetsPath = verifiedAssetsPath,
                        onPhaseChange = { backingUp, currentFile, totalFiles, detail ->
                            if (!backingUp) {
                                gameFilesTouched = true
                                currentPhase = InstallPhase.EXTRACTING
                            } else {
                                currentPhase = InstallPhase.BACKING_UP
                            }
                            _installState.value = _installState.value.copy(
                                phase = if (backingUp) InstallPhase.BACKING_UP else InstallPhase.EXTRACTING,
                                currentFileIndex = currentFile,
                                totalFiles = totalFiles,
                                expectedTotalFiles = validation.entries.size,
                                detectedFolders = validation.detectedFolders,
                                skippedCount = validation.skippedCount,
                                statusDetail = detail
                            )
                        },
                        onVerifyProgress = { verified, total, detail ->
                            currentPhase = InstallPhase.VERIFYING_FILES
                            _installState.value = _installState.value.copy(
                                phase = InstallPhase.VERIFYING_FILES,
                                currentFileIndex = verified,
                                totalFiles = total,
                                expectedTotalFiles = total,
                                verifiedCount = verified,
                                statusDetail = detail
                            )
                        }
                    )
                } catch (t: Throwable) {
                    AnalyticsManager.trackSkinInstallFailed(skin.id, t.message ?: "install_failed")
                    throw t
                }

                if (!report.isFullyVerified) {
                    throw PartialInjectionException(
                        message = "Injection verification incomplete: ${report.verifiedCount}/${report.expectedCount} verified, ${report.failedCount} failed.",
                        expectedCount = report.expectedCount,
                        copiedCount = report.copiedCount,
                        verifiedCount = report.verifiedCount,
                        failedFiles = report.failedFiles
                    )
                }

                val totalMs = (System.nanoTime() - overallStartNs) / 1_000_000L
                val timings = InstallPhaseTimings(
                    storageVerifyMs = storageVerifyMs,
                    downloadMs = downloadMs,
                    checksumMs = checksumMs,
                    zipValidationMs = zipValidationMs,
                    extractionMs = report.extractionMs,
                    backupMs = report.backupMs,
                    copyMs = report.copyMs,
                    verificationMs = report.verificationMs,
                    totalMs = totalMs
                )
                runCatching {
                    Log.i(
                        "SkinInstallDiag",
                        "VERIFIED ${targetGame.packageName} skin=${skin.id} files=${report.verifiedCount}/${report.expectedCount} ${timings.toCompactSummary()}"
                    )
                }

                AnalyticsManager.trackSkinInstallCompleted(skin.id, targetGame.packageName)

                // 10. Record verified success in history
                recordHistory(
                    targetPackage = targetGame.packageName,
                    heroId = hero.id,
                    heroName = hero.name,
                    skinId = skin.id,
                    skinName = skin.name,
                    packageId = pkg.id,
                    packageVersion = pkg.version,
                    result = "success",
                    errorDetails = null
                )

                _installState.value = _installState.value.copy(
                    phase = InstallPhase.COMPLETED,
                    currentFileIndex = report.verifiedCount,
                    totalFiles = report.expectedCount,
                    expectedTotalFiles = report.expectedCount,
                    copiedCount = report.copiedCount,
                    verifiedCount = report.verifiedCount,
                    skippedCount = report.skippedCount,
                    failedCount = report.failedCount,
                    failedFiles = emptyList(),
                    phaseTimings = timings,
                    detectedFolders = report.detectedFolders,
                    failureDiagnostics = null,
                    errorMessage = null,
                    statusDetail = "Verified ${report.verifiedCount}/${report.expectedCount} files in ${targetGame.shortLabel} (${totalMs}ms)."
                )
            } catch (ce: CancellationException) {
                recordHistory(
                    targetPackage = targetGame.packageName,
                    heroId = hero.id,
                    heroName = hero.name,
                    skinId = skin.id,
                    skinName = skin.name,
                    packageId = pkg?.id,
                    packageVersion = currentVersion,
                    result = "cancelled",
                    errorDetails = "Cancelled by user"
                )
                _installState.value = _installState.value.copy(
                    phase = InstallPhase.CANCELLED,
                    statusDetail = "Injection cancelled safely.",
                    errorMessage = null,
                    failureDiagnostics = null
                )
            } catch (t: Throwable) {
                val msg = t.message ?: "Injection failed unexpectedly."
                val zipPreserved = downloadedZipFile?.exists() == true && downloadedZipFile.length() > 0L
                val diagnostics = InstallFailureClassifier.classify(
                    throwable = t,
                    failedPhase = currentPhase,
                    activeBackend = lockedBackend,
                    zipPreservedInCache = zipPreserved,
                    gameFilesWereTouched = gameFilesTouched,
                    targetGame = targetGame,
                    targetPath = verifiedAssetsPath
                )
                recordHistory(
                    targetPackage = targetGame.packageName,
                    heroId = hero.id,
                    heroName = hero.name,
                    skinId = skin.id,
                    skinName = skin.name,
                    packageId = pkg?.id,
                    packageVersion = currentVersion,
                    result = "failed",
                    errorDetails = "${diagnostics.title}: $msg"
                )
                val partial = t as? PartialInjectionException
                val failedTotalMs = (System.nanoTime() - overallStartNs) / 1_000_000L
                val failureTimings = InstallPhaseTimings(
                    storageVerifyMs = storageVerifyMs,
                    downloadMs = downloadMs,
                    checksumMs = checksumMs,
                    zipValidationMs = zipValidationMs,
                    totalMs = failedTotalMs
                )
                runCatching {
                    Log.w(
                        "SkinInstallDiag",
                        "FAILED ${targetGame.packageName} phase=$currentPhase ${failureTimings.toCompactSummary()} err=$msg"
                    )
                }
                _installState.value = _installState.value.copy(
                    phase = InstallPhase.FAILED,
                    expectedTotalFiles = partial?.expectedCount ?: _installState.value.expectedTotalFiles,
                    copiedCount = partial?.copiedCount ?: _installState.value.copiedCount,
                    verifiedCount = partial?.verifiedCount ?: _installState.value.verifiedCount,
                    failedCount = partial?.failedFiles?.size ?: maxOf(1, _installState.value.failedCount),
                    failedFiles = partial?.failedFiles ?: _installState.value.failedFiles,
                    phaseTimings = failureTimings,
                    statusDetail = if (partial != null) {
                        "Partial failure (${partial.verifiedCount}/${partial.expectedCount} verified)"
                    } else {
                        diagnostics.title
                    },
                    errorMessage = msg,
                    failureDiagnostics = diagnostics
                )
            } finally {
                activeJob = null
                if (installMutex.isLocked) {
                    installMutex.unlock()
                }
            }
        }
    }

    fun cancelActiveInstall() {
        packageDownloader.cancelActiveDownload()
        activeJob?.cancel()
    }

    fun retryLastInstall() {
        val last = lastAttemptedSkin ?: return
        startInjection(last.first, last.second, lastAttemptedTarget)
    }

    fun resetInstallState() {
        if (!_installState.value.isRunning) {
            _installState.value = InstallProgressState()
        }
    }

    suspend fun restoreSkin(skin: InstalledSkinEntity): Result<Int> {
        if (!installMutex.tryLock()) {
            return Result.failure(IllegalStateException("Another injection or restore operation is already running."))
        }
        return try {
            val targetGame = GameTarget.fromPackage(skin.targetPackage)
            val storageMode = preferencesRepository.storageModeFlow.first()
            val persistedUri = preferencesRepository.safTreeUriFlow.first()
            val resolved = storageAccessHelper.requireTargetStorageLocked(storageMode, persistedUri, targetGame)
            assertGameNotRunning(resolved.concreteMode, targetGame)

            val restoredCount = backupAndInstallEngine.restoreSkin(
                skinId = skin.skinId,
                targetStorage = resolved.storage,
                targetPackage = skin.targetPackage
            )
            recordHistory(
                targetPackage = skin.targetPackage,
                heroId = skin.heroId,
                heroName = skin.heroName,
                skinId = skin.skinId,
                skinName = skin.skinName,
                packageId = skin.packageId,
                packageVersion = skin.packageVersion,
                result = "restored",
                errorDetails = null
            )
            Result.success(restoredCount)
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            installMutex.unlock()
        }
    }

    suspend fun restoreAllBackups(): Result<Int> {
        if (!installMutex.tryLock()) {
            return Result.failure(IllegalStateException("Another operation is currently in progress."))
        }
        return try {
            val storageMode = preferencesRepository.storageModeFlow.first()
            val persistedUri = preferencesRepository.safTreeUriFlow.first()
            val restoredCount = backupAndInstallEngine.restoreAllBackups { targetGame ->
                val resolved = storageAccessHelper.requireTargetStorageLocked(storageMode, persistedUri, targetGame)
                assertGameNotRunning(resolved.concreteMode, targetGame)
                resolved.storage
            }
            Result.success(restoredCount)
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            installMutex.unlock()
        }
    }

    suspend fun clearDownloadCache(): Long = withContext(Dispatchers.IO) {
        packageDownloader.clearDownloadsCache()
    }

    suspend fun getCacheSizeBytes(): Long = withContext(Dispatchers.IO) {
        packageDownloader.calculateCacheSizeBytes()
    }

    suspend fun getBackupSizeBytes(): Long = backupAndInstallEngine.calculateTotalBackupBytes()

    suspend fun resolveStorageState(
        target: GameTarget? = null,
        forceProbe: Boolean = true
    ): StorageAccessState = withContext(Dispatchers.IO) {
        val mode = preferencesRepository.storageModeFlow.first()
        val uri = preferencesRepository.safTreeUriFlow.first()
        val effectiveTarget = target ?: preferencesRepository.selectedGameTargetFlow.first()
        storageAccessHelper.resolveStorageAccess(mode, effectiveTarget, uri, forceProbe = forceProbe)
    }

    suspend fun evaluateAllGameDestinations(): Map<GameTarget, GameDestinationStatus> = withContext(Dispatchers.IO) {
        val mode = preferencesRepository.storageModeFlow.first()
        val uri = preferencesRepository.safTreeUriFlow.first()
        storageAccessHelper.evaluateAllGameDestinations(mode, uri)
    }

    suspend fun evaluateSafBackend(target: GameTarget? = null): SafBackendStatus = withContext(Dispatchers.IO) {
        val uri = preferencesRepository.safTreeUriFlow.first()
        val effectiveTarget = target ?: preferencesRepository.selectedGameTargetFlow.first()
        storageAccessHelper.evaluateSafStatus(uri, effectiveTarget)
    }

    private fun assertGameNotRunning(concreteMode: StorageMode, targetGame: GameTarget) {
        val check = storageAccessHelper.checkGameRunning(concreteMode, targetGame)
        when (check.state) {
            GameProcessState.RUNNING -> {
                throw GameRunningException(
                    "${targetGame.displayName} (${targetGame.packageName}) is currently running. Close the game completely before modifying skin assets."
                )
            }
            GameProcessState.UNCERTAIN -> {
                if (concreteMode == StorageMode.SHIZUKU) {
                    throw GameRunningException(
                        "Cannot verify whether ${targetGame.shortLabel} (${targetGame.packageName}) is closed (${check.detail}). Close the game completely and try again."
                    )
                }
            }
            GameProcessState.NOT_RUNNING -> Unit
        }
    }

    private suspend fun recordHistory(
        targetPackage: String,
        heroId: String,
        heroName: String,
        skinId: String,
        skinName: String,
        packageId: String?,
        packageVersion: String,
        result: String,
        errorDetails: String?
    ) {
        val localId = historyDao.insert(
            InstallationHistoryEntity(
                targetPackage = targetPackage,
                heroId = heroId,
                heroName = heroName,
                skinId = skinId,
                skinName = skinName,
                packageId = packageId,
                packageVersion = packageVersion,
                installedAtMillis = System.currentTimeMillis(),
                result = result,
                errorDetails = errorDetails,
                syncedToSupabase = false
            )
        )
        runCatching {
            val deviceId = preferencesRepository.getOrCreateDeviceId()
            val remoteId = apiService.recordInstallationHistory(
                deviceId = deviceId,
                payload = InstallationHistoryInsertDto(
                    deviceId = deviceId,
                    heroId = heroId,
                    skinId = skinId,
                    packageId = packageId,
                    packageVersion = packageVersion,
                    result = result,
                    errorDetails = errorDetails
                )
            )
            if (remoteId != null) {
                historyDao.markSynced(localId, remoteId)
            }
        }
    }

    private fun isOnUnmeteredOrWifi(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        return when {
            mb >= 1.0 -> String.format("%.1f MB", mb)
            kb >= 1.0 -> String.format("%.0f KB", kb)
            else -> "$bytes B"
        }
    }
}
