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
import com.example.core.model.AppBackendConfig
import com.example.core.model.GameProcessCheckResult
import com.example.core.model.GameProcessState
import com.example.core.model.SafBackendStatus
import com.example.core.model.StorageAccessState
import com.example.core.model.StorageCheckStep
import com.example.core.model.StorageDiagnosticErrorCode
import com.example.core.model.StorageDiagnosticReport
import com.example.core.model.StorageMode
import com.example.data.adb.AdbDisconnectedException
import com.example.data.adb.WirelessAdbClient
import com.example.data.shizuku.ShizukuDisconnectedException
import com.example.data.shizuku.ShizukuServiceClient
import java.io.File
import java.io.IOException

data class ResolvedStorageTarget(
    val concreteMode: StorageMode,
    val storage: AssetTargetStorage,
    val diagnosticReport: StorageDiagnosticReport
)

class StorageAccessHelper(
    private val context: Context,
    private val shizukuClient: ShizukuServiceClient? = null,
    private val wirelessAdbClient: WirelessAdbClient? = null
) {

    companion object {
        const val TARGET_PACKAGE = AppBackendConfig.TARGET_GAME_PACKAGE
        val DIRECT_TARGET_DIR = File(
            Environment.getExternalStorageDirectory(),
            "Android/data/$TARGET_PACKAGE/files/dragon2017/assets"
        )
        private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
    }

    fun isTargetGameInstalled(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    TARGET_PACKAGE,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(TARGET_PACKAGE, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Suggested initial URI for ACTION_OPEN_DOCUMENT_TREE targeting the game's assets folder.
     */
    fun buildSuggestedInitialUri(): Uri {
        val docId = "primary:Android/data/$TARGET_PACKAGE/files/dragon2017/assets"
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

    fun evaluateSafStatus(persistedUriString: String?): SafBackendStatus {
        val scopedRestricted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val directAvailable = DIRECT_TARGET_DIR.exists() && DIRECT_TARGET_DIR.isDirectory

        if (!persistedUriString.isNullOrBlank() && hasPersistedPermission(persistedUriString)) {
            val saf = SafAssetTargetStorage(context, Uri.parse(persistedUriString))
            val report = saf.runDiagnostics()
            return SafBackendStatus(
                persistedUri = persistedUriString,
                locationLabel = saf.describeRoot(),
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

        if (directAvailable) {
            val direct = DirectoryAssetTargetStorage(DIRECT_TARGET_DIR)
            val report = direct.runDiagnostics()
            if (report.allPassed) {
                return SafBackendStatus(
                    persistedUri = null,
                    locationLabel = DIRECT_TARGET_DIR.path,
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
            "Android 11+ restricts SAF folder selection inside Android/data/. Use Shizuku or Local ADB if the picker blocks com.mobiin.gp."
        } else {
            "Grant persistent SAF access to Android/data/$TARGET_PACKAGE/files/dragon2017/assets/."
        }
        return SafBackendStatus(
            persistedUri = persistedUriString,
            locationLabel = persistedUriString?.let { Uri.parse(it).lastPathSegment },
            scopedStorageRestricted = scopedRestricted,
            directLegacyAvailable = directAvailable,
            diagnosticMessage = reason
        )
    }

    fun resolveStorageAccess(persistedUriString: String?): StorageAccessState =
        resolveStorageAccess(StorageMode.SHIZUKU, persistedUriString)

    fun resolveStorageAccess(
        storageMode: StorageMode,
        persistedUriString: String?
    ): StorageAccessState {
        val gameInstalled = isTargetGameInstalled()

        return when (storageMode) {
            StorageMode.SHIZUKU -> resolveShizukuState(StorageMode.SHIZUKU, gameInstalled)
            StorageMode.LOCAL_ADB -> resolveLocalAdbState(StorageMode.LOCAL_ADB, gameInstalled)
            StorageMode.SAF -> resolveSafState(StorageMode.SAF, persistedUriString, gameInstalled)
        }
    }

    private fun resolveShizukuState(
        reportedActiveMode: StorageMode,
        gameInstalled: Boolean
    ): StorageAccessState {
        val client = shizukuClient
            ?: return StorageAccessState.Error(
                message = "Shizuku service manager is unavailable.",
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.SHIZUKU,
                canReconnectShizuku = true,
                errorCode = StorageDiagnosticErrorCode.SHIZUKU_USERSERVICE_FAILED
            )

        val status = if (client.isServiceConnected()) {
            client.refreshAccessProbe()
        } else {
            client.currentStatus()
        }

        return when {
            !status.shizukuInstalled -> StorageAccessState.NeedsPermission(
                isGameInstalled = gameInstalled,
                reason = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    "Shizuku is not installed. Install Shizuku, or switch to Local ADB or SAF in Settings."
                } else {
                    "Shizuku is not installed. Install Shizuku, or switch to SAF in Settings."
                },
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.SHIZUKU,
                errorCode = StorageDiagnosticErrorCode.SHIZUKU_NOT_RUNNING
            )
            !status.shizukuRunning -> StorageAccessState.Error(
                message = "Shizuku service is not running. Start Shizuku and tap Connect Shizuku.",
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.SHIZUKU,
                canReconnectShizuku = true,
                errorCode = StorageDiagnosticErrorCode.SHIZUKU_NOT_RUNNING
            )
            !status.permissionGranted -> StorageAccessState.NeedsPermission(
                isGameInstalled = gameInstalled,
                reason = "bgminject is not authorized to use Shizuku. Tap Authorize Shizuku.",
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.SHIZUKU,
                canAuthorizeShizuku = true,
                errorCode = StorageDiagnosticErrorCode.SHIZUKU_PERMISSION_DENIED
            )
            !status.userServiceConnected -> StorageAccessState.Error(
                message = status.diagnosticMessage.ifBlank {
                    "Shizuku UserService is disconnected. Tap Connect Shizuku."
                },
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.SHIZUKU,
                canReconnectShizuku = true,
                errorCode = StorageDiagnosticErrorCode.SHIZUKU_USERSERVICE_FAILED
            )
            !status.isFullyReady -> StorageAccessState.Error(
                message = status.diagnosticMessage.ifBlank {
                    "Shizuku 8-step verification failed for ${AppBackendConfig.TARGET_ASSETS_RELATIVE_DISPLAY}."
                },
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.SHIZUKU,
                canReconnectShizuku = true,
                errorCode = status.lastErrorCode ?: StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE
            )
            else -> {
                val uidLabel = if (status.serviceUid == 0) "Root" else "Shell"
                StorageAccessState.Granted(
                    locationLabel = "Shizuku ($uidLabel) • dragon2017/assets",
                    isGameInstalled = gameInstalled,
                    activeMode = reportedActiveMode,
                    resolvedConcreteMode = StorageMode.SHIZUKU,
                    availableTargetBytes = status.availableTargetBytes,
                    diagnosticReport = status.diagnosticReport
                )
            }
        }
    }

    private fun resolveLocalAdbState(
        reportedActiveMode: StorageMode,
        gameInstalled: Boolean
    ): StorageAccessState {
        val client = wirelessAdbClient
            ?: return StorageAccessState.Error(
                message = "Local ADB manager is unavailable.",
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.LOCAL_ADB,
                errorCode = StorageDiagnosticErrorCode.ADB_CONNECTION_FAILED
            )

        val status = if (client.isConnected()) {
            client.refreshAccessProbe()
            client.currentStatus()
        } else {
            client.currentStatus()
        }

        return when {
            !status.androidVersionSupported -> StorageAccessState.Error(
                message = status.diagnosticMessage.ifBlank {
                    "Local ADB Wireless Debugging requires Android 11+ (API 30). Use Shizuku or SAF."
                },
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.LOCAL_ADB,
                errorCode = StorageDiagnosticErrorCode.WIRELESS_DEBUGGING_DISABLED
            )
            !status.isPaired -> StorageAccessState.NeedsPermission(
                isGameInstalled = gameInstalled,
                reason = status.diagnosticMessage.ifBlank {
                    "Pair bgminject with Android Wireless Debugging in Settings."
                },
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.LOCAL_ADB,
                canConnectWirelessAdb = true,
                errorCode = status.lastErrorCode ?: StorageDiagnosticErrorCode.ADB_AUTH_REJECTED
            )
            !status.isConnected || !status.shellConnected -> StorageAccessState.Error(
                message = status.diagnosticMessage.ifBlank {
                    "Local ADB is not connected. Tap Connect in Settings -> Local ADB."
                },
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.LOCAL_ADB,
                canReconnectWirelessAdb = true,
                errorCode = status.lastErrorCode ?: StorageDiagnosticErrorCode.ADB_CONNECTION_FAILED
            )
            !status.isFullyReady -> StorageAccessState.Error(
                message = status.diagnosticMessage.ifBlank {
                    "Local ADB 8-step storage probe failed for ${AppBackendConfig.TARGET_ASSETS_RELATIVE_DISPLAY}."
                },
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.LOCAL_ADB,
                canReconnectWirelessAdb = true,
                errorCode = status.lastErrorCode ?: StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE
            )
            else -> {
                val endpoint = if (status.activeHost != null && status.activePort != null) {
                    "${status.activeHost}:${status.activePort}"
                } else {
                    "TLS"
                }
                StorageAccessState.Granted(
                    locationLabel = "Local ADB ($endpoint) • dragon2017/assets",
                    isGameInstalled = gameInstalled,
                    activeMode = reportedActiveMode,
                    resolvedConcreteMode = StorageMode.LOCAL_ADB,
                    availableTargetBytes = status.availableTargetBytes,
                    diagnosticReport = status.diagnosticReport
                )
            }
        }
    }

    private fun resolveSafState(
        reportedActiveMode: StorageMode,
        persistedUriString: String?,
        gameInstalled: Boolean
    ): StorageAccessState {
        val safStatus = evaluateSafStatus(persistedUriString)
        if (safStatus.isFullyReady) {
            return StorageAccessState.Granted(
                locationLabel = safStatus.locationLabel ?: "SAF folder",
                isGameInstalled = gameInstalled,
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
                activeMode = reportedActiveMode,
                resolvedConcreteMode = StorageMode.SAF,
                errorCode = report?.errorCode ?: StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE
            )
        }

        val reason = if (!gameInstalled) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                "Target game ($TARGET_PACKAGE) was not detected on this device. Install the game or configure Shizuku / Local ADB / SAF."
            } else {
                "Target game ($TARGET_PACKAGE) was not detected on this device. Install the game or configure Shizuku / SAF."
            }
        } else {
            safStatus.diagnosticMessage
        }

        return StorageAccessState.NeedsPermission(
            isGameInstalled = gameInstalled,
            reason = reason,
            activeMode = reportedActiveMode,
            resolvedConcreteMode = StorageMode.SAF,
            errorCode = StorageDiagnosticErrorCode.SAF_PERMISSION_REQUIRED
        )
    }

    fun openTargetStorage(persistedUriString: String?): AssetTargetStorage? =
        openTargetStorage(StorageMode.SHIZUKU, persistedUriString)

    fun openTargetStorage(
        storageMode: StorageMode,
        persistedUriString: String?
    ): AssetTargetStorage? {
        return runCatching {
            requireTargetStorage(storageMode, persistedUriString)
        }.getOrNull()
    }

    fun requireTargetStorage(
        storageMode: StorageMode,
        persistedUriString: String?
    ): AssetTargetStorage = requireTargetStorageLocked(storageMode, persistedUriString).storage

    /**
     * Resolves and locks strictly the user's selected storage backend ONLY after all 8 diagnostic checks pass.
     * Never automatically switches to or replaces another storage method on failure.
     */
    fun requireTargetStorageLocked(
        storageMode: StorageMode,
        persistedUriString: String?
    ): ResolvedStorageTarget {
        return when (storageMode) {
            StorageMode.SHIZUKU -> requireShizukuLocked()
            StorageMode.LOCAL_ADB -> requireLocalAdbLocked()
            StorageMode.SAF -> requireSafLocked(persistedUriString)
        }
    }

    private fun requireShizukuLocked(): ResolvedStorageTarget {
        val client = shizukuClient
            ?: throw ClassifiedStorageException(
                StorageDiagnosticErrorCode.SHIZUKU_USERSERVICE_FAILED,
                "Shizuku manager is not initialized.",
                "Shizuku Connection"
            )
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
                        st.diagnosticMessage.ifBlank { "Shizuku UserService is disconnected." }
            }
            throw ShizukuDisconnectedException(msg, ClassifiedStorageException(code, msg, "Shizuku Connection"))
        }

        val storage = ShizukuAssetTargetStorage(client)
        val status = client.refreshAccessProbe()
        val report = status.diagnosticReport ?: storage.runDiagnostics()
        if (!status.userServiceConnected) {
            throw ShizukuDisconnectedException(status.diagnosticMessage)
        }
        if (!report.allPassed) {
            throw ClassifiedStorageException(
                errorCode = report.errorCode ?: StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE,
                message = report.summary.ifBlank {
                    "Shizuku could not verify all 8 storage checks for ${AppBackendConfig.TARGET_ASSETS_RELATIVE_DISPLAY}."
                },
                failedStep = "Shizuku Storage Diagnostics"
            )
        }
        return ResolvedStorageTarget(StorageMode.SHIZUKU, storage, report)
    }

    private fun requireLocalAdbLocked(): ResolvedStorageTarget {
        val client = wirelessAdbClient
            ?: throw ClassifiedStorageException(
                StorageDiagnosticErrorCode.ADB_CONNECTION_FAILED,
                "Local ADB manager is not initialized.",
                "Local ADB Connection"
            )
        val initialStatus = client.currentStatus()
        if (!initialStatus.androidVersionSupported) {
            throw ClassifiedStorageException(
                StorageDiagnosticErrorCode.WIRELESS_DEBUGGING_DISABLED,
                initialStatus.diagnosticMessage.ifBlank {
                    "Local ADB Wireless Debugging requires Android 11+ (API 30)."
                },
                "Local ADB Android Version Check"
            )
        }
        if (!client.isConnected() || !initialStatus.shellConnected) {
            val code = initialStatus.lastErrorCode ?: if (!initialStatus.isPaired) {
                StorageDiagnosticErrorCode.ADB_AUTH_REJECTED
            } else {
                StorageDiagnosticErrorCode.ADB_CONNECTION_FAILED
            }
            val msg = initialStatus.diagnosticMessage.ifBlank {
                "Local ADB is not connected. Pair and connect in Settings."
            }
            throw AdbDisconnectedException(msg, code)
        }

        val storage = EmbeddedAdbAssetTargetStorage(client)
        val report = client.refreshAccessProbe()
        if (!report.allPassed) {
            throw ClassifiedStorageException(
                errorCode = report.errorCode ?: StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE,
                message = report.summary.ifBlank {
                    "Local ADB 8-step storage probe failed for ${AppBackendConfig.TARGET_ASSETS_RELATIVE_DISPLAY}."
                },
                failedStep = "Local ADB Storage Diagnostics"
            )
        }
        return ResolvedStorageTarget(StorageMode.LOCAL_ADB, storage, report)
    }

    private fun requireSafLocked(persistedUriString: String?): ResolvedStorageTarget {
        if (!persistedUriString.isNullOrBlank() && hasPersistedPermission(persistedUriString)) {
            val saf = SafAssetTargetStorage(context, Uri.parse(persistedUriString))
            val report = saf.runDiagnostics()
            if (report.allPassed) {
                return ResolvedStorageTarget(StorageMode.SAF, saf, report)
            }
            throw ClassifiedStorageException(
                errorCode = report.errorCode ?: StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE,
                message = report.summary,
                failedStep = "SAF Storage Diagnostics"
            )
        }

        val direct = DirectoryAssetTargetStorage(DIRECT_TARGET_DIR)
        if (DIRECT_TARGET_DIR.exists()) {
            val report = direct.runDiagnostics()
            if (report.allPassed) {
                return ResolvedStorageTarget(StorageMode.SAF, direct, report)
            }
            throw ClassifiedStorageException(
                errorCode = report.errorCode ?: StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE,
                message = report.summary,
                failedStep = "Direct Storage Diagnostics"
            )
        }

        val guidance = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            "Folder access required. Grant SAF permission to /Android/data/$TARGET_PACKAGE/files/dragon2017/assets/ or switch to Shizuku / Local ADB in Settings."
        } else {
            "Folder access required. Grant SAF permission to /Android/data/$TARGET_PACKAGE/files/dragon2017/assets/ or switch to Shizuku in Settings."
        }
        throw ClassifiedStorageException(
            errorCode = StorageDiagnosticErrorCode.SAF_PERMISSION_REQUIRED,
            message = guidance,
            failedStep = "SAF Permission Check"
        )
    }

    fun checkGameRunning(concreteMode: StorageMode): GameProcessCheckResult {
        when (concreteMode) {
            StorageMode.SHIZUKU -> {
                val client = shizukuClient
                    ?: return GameProcessCheckResult(
                        GameProcessState.UNCERTAIN,
                        "Shizuku manager unavailable to verify whether $TARGET_PACKAGE is running."
                    )
                return client.checkTargetGameRunning(TARGET_PACKAGE)
            }
            StorageMode.LOCAL_ADB -> {
                val client = wirelessAdbClient
                    ?: return GameProcessCheckResult(
                        GameProcessState.UNCERTAIN,
                        "Local ADB manager unavailable to verify whether $TARGET_PACKAGE is running."
                    )
                return client.checkTargetGameRunning(TARGET_PACKAGE)
            }
            StorageMode.SAF -> Unit
        }

        // Fallback via Android ActivityManager when using SAF without privileged service
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val procs = runCatching { am?.runningAppProcesses }.getOrNull()
        if (procs != null && procs.any { proc ->
                proc.processName == TARGET_PACKAGE ||
                    proc.processName.startsWith("$TARGET_PACKAGE:") ||
                    proc.pkgList?.contains(TARGET_PACKAGE) == true
            }
        ) {
            return GameProcessCheckResult(
                GameProcessState.RUNNING,
                "$TARGET_PACKAGE appears to be running."
            )
        }

        return GameProcessCheckResult(
            GameProcessState.NOT_RUNNING,
            if (!isTargetGameInstalled()) {
                "$TARGET_PACKAGE is not installed."
            } else {
                "Ensure $TARGET_PACKAGE is closed before injecting in Native SAF mode."
            }
        )
    }

    fun availableInternalBytes(): Long {
        val stat = StatFs(context.filesDir.absolutePath)
        return stat.availableBytes
    }
}
