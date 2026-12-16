package com.example.data.storage

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import com.example.core.model.GameDestinationStatus
import com.example.core.model.GameProcessCheckResult
import com.example.core.model.GameProcessState
import com.example.core.model.GameTarget
import com.example.core.model.SafBackendStatus
import com.example.core.model.StorageAccessState
import com.example.core.model.StorageCheckStep
import com.example.core.model.StorageDiagnosticErrorCode
import com.example.core.model.StorageDiagnosticReport
import com.example.core.model.StorageMode
import com.example.data.shizuku.ShizukuDisconnectedException
import com.example.data.shizuku.ShizukuSafeFileEngine
import com.example.data.shizuku.ShizukuServiceClient
import java.io.File

data class ResolvedStorageTarget(
    val concreteMode: StorageMode,
    val targetGame: GameTarget,
    val verifiedDestinationPath: String,
    val storage: AssetTargetStorage,
    val diagnosticReport: StorageDiagnosticReport
)

class StorageAccessHelper(
    private val context: Context,
    private val shizukuClient: ShizukuServiceClient? = null
) {

    companion object {
        const val TARGET_PACKAGE = "com.mobiin.gp"
        private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

        fun directDataRootFor(target: GameTarget): File = File(
            Environment.getExternalStorageDirectory(),
            "Android/data/${target.packageName}"
        )

        fun detectDirectTargetDir(target: GameTarget): File? {
            val gameDataDir = directDataRootFor(target)
            return if (target == GameTarget.MOBA) {
                val fixed = File(gameDataDir, "files/dragon2017/assets")
                if (fixed.exists() && fixed.isDirectory) fixed else null
            } else {
                ShizukuSafeFileEngine.detectAssetsDirectoryForPackage(gameDataDir, target.packageName)
            }
        }
    }

    fun isTargetGameInstalled(): Boolean = isGameInstalled(GameTarget.MOBA)

    fun isGameInstalled(target: GameTarget): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    target.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(target.packageName, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Suggested initial URI for ACTION_OPEN_DOCUMENT_TREE targeting the selected game's directory.
     */
    fun buildSuggestedInitialUri(target: GameTarget = GameTarget.MOBA): Uri {
        val docId = when (target) {
            GameTarget.MOBA -> "primary:Android/data/${target.packageName}/files/dragon2017/assets"
            GameTarget.MOBILE -> "primary:Android/data/${target.packageName}"
        }
        return DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, docId)
    }

    fun takePersistablePermission(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        context.contentResolver.takePersistableUriPermission(uri, flags)
    }

    fun hasPersistedPermission(uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        val targetUri = Uri.parse(uriString)
        return context.contentResolver.persistedUriPermissions.any { perm ->
            perm.uri == targetUri && perm.isReadPermission && perm.isWritePermission
        }
    }

    fun evaluateSafStatus(
        persistedUriString: String?,
        target: GameTarget = GameTarget.MOBA
    ): SafBackendStatus {
        val scopedRestricted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val directTargetDir = detectDirectTargetDir(target)
        val directAvailable = directTargetDir != null

        if (!persistedUriString.isNullOrBlank() && hasPersistedPermission(persistedUriString)) {
            val saf = SafAssetTargetStorage(context, Uri.parse(persistedUriString), target)
            val report = runCatching { saf.runDiagnostics() }.getOrElse { err ->
                val diagErr = if (err is ClassifiedStorageException) err.errorCode else StorageDiagnosticErrorCode.GAME_DIRECTORY_MISSING
                StorageDiagnosticReport(
                    backend = StorageMode.SAF,
                    steps = emptyList(),
                    errorCode = diagErr,
                    summary = err.message ?: "Selected folder is not accessible for ${target.displayName}."
                )
            }
            return SafBackendStatus(
                persistedUri = persistedUriString,
                locationLabel = report.resolvedPath ?: saf.describeRoot(),
                scopedStorageRestricted = scopedRestricted,
                directLegacyAvailable = directAvailable,
                directoryExists = report.stepPassed(StorageCheckStep.DIRECTORY_EXISTS),
                directoryListable = report.stepPassed(StorageCheckStep.DIRECTORY_LISTABLE),
                directoryReadable = report.stepPassed(StorageCheckStep.READ_ACCESS),
                writeTestPassed = report.stepPassed(StorageCheckStep.WRITE_TEST),
                readBackVerified = report.stepPassed(StorageCheckStep.READ_BACK_VERIFY),
                deleteTestPassed = report.stepPassed(StorageCheckStep.DELETE_TEST),
                availableTargetBytes = report.availableBytes,
                diagnosticReport = report,
                diagnosticMessage = report.summary
            )
        }

        if (directTargetDir != null) {
            val direct = DirectoryAssetTargetStorage(directTargetDir)
            val report = direct.runDiagnostics()
            if (report.allPassed) {
                return SafBackendStatus(
                    persistedUri = null,
                    locationLabel = directTargetDir.path,
                    scopedStorageRestricted = scopedRestricted,
                    directLegacyAvailable = true,
                    directoryExists = true,
                    directoryListable = true,
                    directoryReadable = true,
                    writeTestPassed = true,
                    readBackVerified = true,
                    deleteTestPassed = true,
                    availableTargetBytes = report.availableBytes,
                    diagnosticReport = report,
                    diagnosticMessage = report.summary
                )
            }
        }

        val reason = if (scopedRestricted) {
            "Android 11+ restricts direct folder picking inside Android/data/${target.packageName}. Use Shizuku for reliable access."
        } else {
            "Grant folder access to ${target.displayName}'s assets directory."
        }
        return SafBackendStatus(
            persistedUri = persistedUriString,
            locationLabel = persistedUriString?.let { Uri.parse(it).lastPathSegment },
            scopedStorageRestricted = scopedRestricted,
            directLegacyAvailable = directAvailable,
            diagnosticMessage = reason
        )
    }

    fun evaluateAllGameDestinations(
        storageMode: StorageMode,
        persistedUriString: String?
    ): Map<GameTarget, GameDestinationStatus> {
        return GameTarget.entries.associateWith { target ->
            val installed = isGameInstalled(target)
            when (storageMode) {
                StorageMode.SHIZUKU -> {
                    val client = shizukuClient
                    if (client == null) {
                        GameDestinationStatus(
                            target = target,
                            isInstalled = installed,
                            isAccessible = false,
                            verifiedAssetsPath = target.fixedAssetsPath,
                            statusMessage = "Shizuku service is unavailable."
                        )
                    } else {
                        client.inspectGameDestination(target, installed)
                    }
                }
                StorageMode.SAF -> {
                    val safStatus = evaluateSafStatus(persistedUriString, target)
                    GameDestinationStatus(
                        target = target,
                        isInstalled = installed,
                        isAccessible = safStatus.isFullyReady,
                        verifiedAssetsPath = safStatus.locationLabel ?: target.fixedAssetsPath,
                        availableBytes = safStatus.availableTargetBytes,
                        statusMessage = if (safStatus.isFullyReady) {
                            "Ready • ${safStatus.locationLabel ?: "Folder Access"}"
                        } else {
                            safStatus.diagnosticMessage
                        }
                    )
                }
            }
        }
    }

    fun resolveStorageAccess(persistedUriString: String?): StorageAccessState =
        resolveStorageAccess(StorageMode.SHIZUKU, GameTarget.MOBA, persistedUriString)

    fun resolveStorageAccess(
        storageMode: StorageMode,
        persistedUriString: String?
    ): StorageAccessState = resolveStorageAccess(storageMode, GameTarget.MOBA, persistedUriString)

    fun resolveStorageAccess(
        storageMode: StorageMode,
        target: GameTarget,
        persistedUriString: String?,
        forceProbe: Boolean = true
    ): StorageAccessState {
        val gameInstalled = isGameInstalled(target)
        return when (storageMode) {
            StorageMode.SHIZUKU -> resolveShizukuState(target, StorageMode.SHIZUKU, gameInstalled, forceProbe)
            StorageMode.SAF -> resolveSafState(target, StorageMode.SAF, persistedUriString, gameInstalled)
        }
    }

    private fun resolveShizukuState(
        target: GameTarget,
        reportedActiveMode: StorageMode,
        gameInstalled: Boolean,
        forceProbe: Boolean
    ): StorageAccessState {
        val client = shizukuClient
            ?: return StorageAccessState.Error(
                message = "Shizuku manager is unavailable.",
                targetGame = target,
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.SHIZUKU,
                canReconnectShizuku = true,
                errorCode = StorageDiagnosticErrorCode.SHIZUKU_USERSERVICE_FAILED
            )

        client.setSelectedTargetGame(target)
        val current = client.currentStatus()
        val status = if (client.isServiceConnected()) {
            val alreadyFreshForTarget = !forceProbe &&
                current.userServiceConnected &&
                current.targetPackage == target.packageName &&
                current.diagnosticReport != null
            if (alreadyFreshForTarget) current else client.refreshAccessProbe(target)
        } else {
            current
        }

        return when {
            !status.shizukuInstalled -> StorageAccessState.NeedsPermission(
                isGameInstalled = gameInstalled,
                reason = "Shizuku is not installed. Install Shizuku to inject skins safely, or select Folder Access in Settings.",
                targetGame = target,
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.SHIZUKU,
                errorCode = StorageDiagnosticErrorCode.SHIZUKU_NOT_RUNNING
            )
            !status.shizukuRunning -> StorageAccessState.Error(
                message = "Shizuku service is not running. Start Shizuku and tap Connect Shizuku.",
                targetGame = target,
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.SHIZUKU,
                canReconnectShizuku = true,
                errorCode = StorageDiagnosticErrorCode.SHIZUKU_NOT_RUNNING
            )
            !status.permissionGranted -> StorageAccessState.NeedsPermission(
                isGameInstalled = gameInstalled,
                reason = "bgminject is not authorized to use Shizuku. Tap Authorize Shizuku.",
                targetGame = target,
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.SHIZUKU,
                canAuthorizeShizuku = true,
                errorCode = StorageDiagnosticErrorCode.SHIZUKU_PERMISSION_DENIED
            )
            !status.userServiceConnected -> StorageAccessState.Error(
                message = status.diagnosticMessage.ifBlank {
                    "Shizuku is disconnected. Tap Connect Shizuku."
                },
                targetGame = target,
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.SHIZUKU,
                canReconnectShizuku = true,
                errorCode = StorageDiagnosticErrorCode.SHIZUKU_USERSERVICE_FAILED
            )
            !status.isFullyReady -> StorageAccessState.Error(
                message = status.diagnosticMessage.ifBlank {
                    "Could not verify write access for ${target.displayName} (${target.packageName})."
                },
                targetGame = target,
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.SHIZUKU,
                canReconnectShizuku = true,
                errorCode = status.lastErrorCode ?: StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE
            )
            else -> {
                val verifiedPath = status.resolvedAssetsPath
                    ?: target.fixedAssetsPath
                    ?: target.packageName
                val uidLabel = if (status.serviceUid == 0) "Root" else "Shell"
                StorageAccessState.Granted(
                    locationLabel = "Shizuku ($uidLabel) • ${target.shortLabel}",
                    isGameInstalled = gameInstalled,
                    targetGame = target,
                    verifiedDestinationPath = verifiedPath,
                    activeMode = reportedActiveMode,
                    resolvedConcreteMode = StorageMode.SHIZUKU,
                    availableTargetBytes = status.availableTargetBytes,
                    diagnosticReport = status.diagnosticReport
                )
            }
        }
    }

    private fun resolveSafState(
        target: GameTarget,
        reportedActiveMode: StorageMode,
        persistedUriString: String?,
        gameInstalled: Boolean
    ): StorageAccessState {
        val safStatus = evaluateSafStatus(persistedUriString, target)
        if (safStatus.isFullyReady) {
            val verifiedPath = safStatus.locationLabel ?: target.fixedAssetsPath ?: target.packageName
            return StorageAccessState.Granted(
                locationLabel = "${target.shortLabel} • $verifiedPath",
                isGameInstalled = gameInstalled,
                targetGame = target,
                verifiedDestinationPath = verifiedPath,
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.SAF,
                availableTargetBytes = safStatus.availableTargetBytes,
                diagnosticReport = safStatus.diagnosticReport
            )
        }

        if (!persistedUriString.isNullOrBlank() && hasPersistedPermission(persistedUriString)) {
            val report = safStatus.diagnosticReport
            return StorageAccessState.Error(
                message = report?.summary ?: safStatus.diagnosticMessage,
                targetGame = target,
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.SAF,
                errorCode = report?.errorCode ?: StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE
            )
        }

        val reason = if (!gameInstalled) {
            "${target.displayName} (${target.packageName}) was not detected on this device."
        } else {
            safStatus.diagnosticMessage
        }

        return StorageAccessState.NeedsPermission(
            isGameInstalled = gameInstalled,
            reason = reason,
            targetGame = target,
            activeMode = reportedActiveMode,
            resolvedConcreteMode = StorageMode.SAF,
            errorCode = StorageDiagnosticErrorCode.SAF_PERMISSION_REQUIRED
        )
    }

    fun openTargetStorage(persistedUriString: String?): AssetTargetStorage? =
        openTargetStorage(StorageMode.SHIZUKU, persistedUriString, GameTarget.MOBA)

    fun openTargetStorage(
        storageMode: StorageMode,
        persistedUriString: String?,
        target: GameTarget = GameTarget.MOBA
    ): AssetTargetStorage? {
        return runCatching {
            requireTargetStorage(storageMode, persistedUriString, target)
        }.getOrNull()
    }

    fun requireTargetStorage(
        storageMode: StorageMode,
        persistedUriString: String?,
        target: GameTarget = GameTarget.MOBA
    ): AssetTargetStorage = requireTargetStorageLocked(storageMode, persistedUriString, target).storage

    /**
     * Resolves and locks strictly the user's selected storage method and selected game destination
     * ONLY after all 8 diagnostic checks pass. Never switches games or storage methods automatically.
     */
    fun requireTargetStorageLocked(
        storageMode: StorageMode,
        persistedUriString: String?,
        target: GameTarget = GameTarget.MOBA
    ): ResolvedStorageTarget {
        return when (storageMode) {
            StorageMode.SHIZUKU -> requireShizukuLocked(target)
            StorageMode.SAF -> requireSafLocked(persistedUriString, target)
        }
    }

    private fun requireShizukuLocked(target: GameTarget): ResolvedStorageTarget {
        val client = shizukuClient
            ?: throw ClassifiedStorageException(
                StorageDiagnosticErrorCode.SHIZUKU_USERSERVICE_FAILED,
                "Shizuku manager is not initialized.",
                "Shizuku Connection"
            )
        client.setSelectedTargetGame(target)
        if (!client.isServiceConnected()) {
            val st = client.currentStatus()
            val (code, msg) = when {
                !st.shizukuInstalled || !st.shizukuRunning ->
                    StorageDiagnosticErrorCode.SHIZUKU_NOT_RUNNING to
                        "Shizuku service is not running. Start Shizuku and reconnect."
                !st.permissionGranted ->
                    StorageDiagnosticErrorCode.SHIZUKU_PERMISSION_DENIED to
                        "Shizuku permission not granted. Authorize bgminject in Settings."
                else ->
                    StorageDiagnosticErrorCode.SHIZUKU_USERSERVICE_FAILED to
                        st.diagnosticMessage.ifBlank { "Shizuku is disconnected." }
            }
            throw ShizukuDisconnectedException(msg, ClassifiedStorageException(code, msg, "Shizuku Connection"))
        }

        val status = client.refreshAccessProbe(target)
        if (!status.userServiceConnected) {
            throw ShizukuDisconnectedException(status.diagnosticMessage)
        }
        val verifiedPath = status.resolvedAssetsPath
            ?: target.fixedAssetsPath
        val storage = ShizukuAssetTargetStorage(
            shizukuClient = client,
            targetGame = target,
            verifiedRootPath = verifiedPath
        )
        val report = status.diagnosticReport ?: storage.runDiagnostics()
        if (!report.allPassed || verifiedPath.isNullOrBlank()) {
            throw ClassifiedStorageException(
                errorCode = report.errorCode ?: StorageDiagnosticErrorCode.GAME_DIRECTORY_MISSING,
                message = report.summary.ifBlank {
                    "Could not verify accessible assets directory for ${target.displayName} (${target.packageName})."
                },
                failedStep = "Game Destination Verification"
            )
        }
        return ResolvedStorageTarget(
            concreteMode = StorageMode.SHIZUKU,
            targetGame = target,
            verifiedDestinationPath = verifiedPath,
            storage = storage,
            diagnosticReport = report
        )
    }

    private fun requireSafLocked(
        persistedUriString: String?,
        target: GameTarget
    ): ResolvedStorageTarget {
        if (!persistedUriString.isNullOrBlank() && hasPersistedPermission(persistedUriString)) {
            val saf = SafAssetTargetStorage(context, Uri.parse(persistedUriString), target)
            val report = saf.runDiagnostics()
            if (report.allPassed) {
                return ResolvedStorageTarget(
                    concreteMode = StorageMode.SAF,
                    targetGame = target,
                    verifiedDestinationPath = report.resolvedPath ?: saf.describeRoot(),
                    storage = saf,
                    diagnosticReport = report
                )
            }
            throw ClassifiedStorageException(
                errorCode = report.errorCode ?: StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE,
                message = report.summary,
                failedStep = "Folder Access Diagnostics"
            )
        }

        val directDir = detectDirectTargetDir(target)
        if (directDir != null && directDir.exists()) {
            val direct = DirectoryAssetTargetStorage(directDir)
            val report = direct.runDiagnostics()
            if (report.allPassed) {
                return ResolvedStorageTarget(
                    concreteMode = StorageMode.SAF,
                    targetGame = target,
                    verifiedDestinationPath = directDir.path,
                    storage = direct,
                    diagnosticReport = report
                )
            }
            throw ClassifiedStorageException(
                errorCode = report.errorCode ?: StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE,
                message = report.summary,
                failedStep = "Direct Storage Diagnostics"
            )
        }

        val guidance = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            "Folder access required for ${target.displayName} (${target.packageName}). Grant folder access or connect Shizuku in Settings."
        } else {
            "Folder access required for ${target.displayName} (${target.packageName}). Grant folder access or use Shizuku in Settings."
        }
        throw ClassifiedStorageException(
            errorCode = StorageDiagnosticErrorCode.SAF_PERMISSION_REQUIRED,
            message = guidance,
            failedStep = "Folder Permission Check"
        )
    }

    fun checkGameRunning(
        concreteMode: StorageMode,
        target: GameTarget = GameTarget.MOBA
    ): GameProcessCheckResult {
        val pkg = target.packageName
        if (concreteMode == StorageMode.SHIZUKU) {
            val client = shizukuClient
                ?: return GameProcessCheckResult(
                    GameProcessState.UNCERTAIN,
                    "Shizuku unavailable to verify whether ${target.shortLabel} is running."
                )
            return client.checkTargetGameRunning(pkg)
        }

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val procs = runCatching { am?.runningAppProcesses }.getOrNull()
        if (procs != null && procs.any { proc ->
                proc.processName == pkg ||
                    proc.processName.startsWith("$pkg:") ||
                    proc.pkgList?.contains(pkg) == true
            }
        ) {
            return GameProcessCheckResult(
                GameProcessState.RUNNING,
                "${target.displayName} ($pkg) appears to be running."
            )
        }

        return GameProcessCheckResult(
            GameProcessState.NOT_RUNNING,
            if (!isGameInstalled(target)) {
                "${target.displayName} is not installed."
            } else {
                "Ensure ${target.shortLabel} is closed before injecting."
            }
        )
    }

    fun availableInternalBytes(): Long {
        val stat = StatFs(context.filesDir.absolutePath)
        return stat.availableBytes
    }
}
