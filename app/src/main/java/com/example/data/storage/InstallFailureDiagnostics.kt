package com.example.data.storage

import com.example.core.model.GameTarget
import com.example.core.model.InstallFailureDiagnostics
import com.example.core.model.InstallPhase
import com.example.core.model.RecommendedBackendAction
import com.example.core.model.StorageDiagnosticErrorCode
import com.example.core.model.StorageMode
import com.example.data.shizuku.ShizukuDisconnectedException
import java.io.IOException

class GameRunningException(message: String) : IOException(message)

class BackupRestorationException(
    message: String,
    val restoredCount: Int = 0,
    val failedCount: Int = 0,
    cause: Throwable? = null
) : IOException(message, cause)

class ChecksumMismatchException(message: String) : IOException(message)

object InstallFailureClassifier {

    fun classify(
        throwable: Throwable,
        failedPhase: InstallPhase,
        activeBackend: StorageMode?,
        zipPreservedInCache: Boolean,
        gameFilesWereTouched: Boolean,
        targetGame: GameTarget = GameTarget.MOBA,
        targetPath: String? = targetGame.fixedAssetsPath
    ): InstallFailureDiagnostics {
        val rawMsg = throwable.message.orEmpty()
        val lower = rawMsg.lowercase()

        val code = when {
            throwable is ClassifiedStorageException -> throwable.errorCode
            throwable is GameRunningException -> StorageDiagnosticErrorCode.GAME_RUNNING
            throwable is InsufficientStorageException -> StorageDiagnosticErrorCode.INSUFFICIENT_STORAGE
            throwable is BackupRestorationException -> StorageDiagnosticErrorCode.BACKUP_RESTORATION_FAILED
            throwable is ChecksumMismatchException -> StorageDiagnosticErrorCode.CHECKSUM_MISMATCH
            throwable is ZipValidationException -> StorageDiagnosticErrorCode.INVALID_ZIP_PACKAGE
            throwable is ShizukuDisconnectedException -> {
                when {
                    lower.contains("not running") -> StorageDiagnosticErrorCode.SHIZUKU_NOT_RUNNING
                    lower.contains("permission") || lower.contains("authorized") ->
                        StorageDiagnosticErrorCode.SHIZUKU_PERMISSION_DENIED
                    failedPhase in setOf(InstallPhase.BACKING_UP, InstallPhase.EXTRACTING, InstallPhase.VERIFYING_FILES) ->
                        StorageDiagnosticErrorCode.CONNECTION_LOST_DURING_INSTALL
                    else -> StorageDiagnosticErrorCode.SHIZUKU_USERSERVICE_FAILED
                }
            }
            lower.contains("currently running") || lower.contains("close the game") ->
                StorageDiagnosticErrorCode.GAME_RUNNING
            lower.contains("restore") && (lower.contains("failed") || lower.contains("rollback")) ->
                StorageDiagnosticErrorCode.BACKUP_RESTORATION_FAILED
            lower.contains("shizuku") && lower.contains("not running") ->
                StorageDiagnosticErrorCode.SHIZUKU_NOT_RUNNING
            lower.contains("shizuku") && (lower.contains("permission") || lower.contains("authorize")) ->
                StorageDiagnosticErrorCode.SHIZUKU_PERMISSION_DENIED
            lower.contains("shizuku") ->
                StorageDiagnosticErrorCode.SHIZUKU_USERSERVICE_FAILED
            lower.contains("does not exist") || lower.contains("directory missing") || lower.contains("could not identify") ->
                StorageDiagnosticErrorCode.GAME_DIRECTORY_MISSING
            lower.contains("deletion") || (lower.contains("delete") && lower.contains("blocked")) ->
                StorageDiagnosticErrorCode.FILE_DELETION_BLOCKED
            lower.contains("creation") || (lower.contains("create") && lower.contains("blocked")) ->
                StorageDiagnosticErrorCode.FILE_CREATION_BLOCKED
            (lower.contains("readable") && lower.contains("not writable")) || lower.contains("not writable") ->
                StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE
            lower.contains("insufficient") || lower.contains("free up") ->
                StorageDiagnosticErrorCode.INSUFFICIENT_STORAGE
            lower.contains("checksum") ->
                StorageDiagnosticErrorCode.CHECKSUM_MISMATCH
            lower.contains("download") || lower.contains("http") || lower.contains("wi-fi") ->
                StorageDiagnosticErrorCode.NETWORK_OR_DOWNLOAD_FAILED
            lower.contains("folder access") || lower.contains("folder permission") ->
                StorageDiagnosticErrorCode.SAF_PERMISSION_REQUIRED
            failedPhase in setOf(InstallPhase.BACKING_UP, InstallPhase.EXTRACTING, InstallPhase.VERIFYING_FILES) ->
                StorageDiagnosticErrorCode.INSTALLATION_INTERRUPTED
            else -> StorageDiagnosticErrorCode.UNCLASSIFIED_ERROR
        }

        return buildDiagnosticsForCode(
            code = code,
            rawMessage = rawMsg,
            failedPhase = failedPhase,
            activeBackend = activeBackend,
            zipPreservedInCache = zipPreservedInCache,
            gameFilesWereTouched = gameFilesWereTouched,
            targetGame = targetGame,
            targetPath = targetPath
        )
    }

    fun buildDiagnosticsForCode(
        code: StorageDiagnosticErrorCode,
        rawMessage: String,
        failedPhase: InstallPhase = InstallPhase.VERIFYING_PACKAGE,
        activeBackend: StorageMode? = null,
        zipPreservedInCache: Boolean = false,
        gameFilesWereTouched: Boolean = false,
        targetGame: GameTarget = GameTarget.MOBA,
        targetPath: String? = targetGame.fixedAssetsPath
    ): InstallFailureDiagnostics {
        val phaseLabel = when (failedPhase) {
            InstallPhase.VERIFYING_PACKAGE -> "Storage & Package Pre-flight"
            InstallPhase.AUTHORIZING_DOWNLOAD -> "Download Authorization"
            InstallPhase.DOWNLOADING -> "Package Download"
            InstallPhase.VERIFYING_CHECKSUM -> "SHA-256 Verification"
            InstallPhase.VALIDATING_ZIP -> "ZIP Archive Validation"
            InstallPhase.BACKING_UP -> "Original Asset Backup"
            InstallPhase.EXTRACTING -> "Asset Injection"
            InstallPhase.VERIFYING_FILES -> "Post-Install Verification"
            else -> "Storage Check"
        }

        val resolvedDisplayPath = targetPath ?: "Android/data/${targetGame.packageName}"
        val untouchedMsg = "No game files were modified."
        val rolledBackMsg = if (gameFilesWereTouched) {
            "Injection stopped immediately and automatic rollback attempted to restore modified files."
        } else {
            untouchedMsg
        }

        return when (code) {
            StorageDiagnosticErrorCode.SHIZUKU_NOT_RUNNING -> InstallFailureDiagnostics(
                code = code,
                title = "Shizuku Service Not Running",
                whatHappened = "bgminject could not reach an active Shizuku service.",
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Shizuku app has not been started after a device reboot.",
                    "Wireless Debugging stopped the Shizuku service."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Open Shizuku and start the service, then tap Retry.",
                    "Or configure Folder Access in Settings."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.RECONNECT_SHIZUKU
            )

            StorageDiagnosticErrorCode.SHIZUKU_PERMISSION_DENIED -> InstallFailureDiagnostics(
                code = code,
                title = "Shizuku Permission Denied",
                whatHappened = "Shizuku is running, but bgminject is not authorized to access game asset folders.",
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Permission prompt was denied or revoked inside Shizuku.",
                    "Shizuku was updated or reinstalled."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Tap Authorize Shizuku and allow bgminject in the system dialog.",
                    "Tap Retry once permission is granted."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.AUTHORIZE_SHIZUKU
            )

            StorageDiagnosticErrorCode.SHIZUKU_USERSERVICE_FAILED -> InstallFailureDiagnostics(
                code = code,
                title = "Shizuku Connection Failed",
                whatHappened = rawMessage.ifBlank { "Shizuku started, but the privileged file helper failed to connect." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "The connection timed out or was stopped by background battery limits.",
                    "Shizuku needs to be restarted."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Tap Connect Shizuku in Settings -> Shizuku Integration.",
                    "Disable battery optimization for Shizuku and bgminject if the timeout repeats."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.RECONNECT_SHIZUKU
            )

            StorageDiagnosticErrorCode.GAME_DIRECTORY_MISSING -> InstallFailureDiagnostics(
                code = code,
                title = "Game Assets Directory Unavailable",
                whatHappened = rawMessage.ifBlank {
                    "Could not locate or verify an accessible assets folder for ${targetGame.displayName} ($resolvedDisplayPath)."
                },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "${targetGame.displayName} (${targetGame.packageName}) is not installed on this device.",
                    "The game has not completed initial asset download yet.",
                    "Your selected game version does not match the installed app."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Verify ${targetGame.displayName} is installed and launch it once to initialize its asset folders.",
                    "Check Settings -> Target Game to switch between MLBB (MOBA) and MLBB (Mobile)."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.OPEN_SETTINGS
            )

            StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE -> InstallFailureDiagnostics(
                code = code,
                title = "Directory Readable But Not Writable",
                whatHappened = "bgminject can view $resolvedDisplayPath, but write verification failed.",
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Android folder restrictions blocked direct writes on this OS build.",
                    "System storage permissions restricted write access."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Use Shizuku in Settings -> Storage Access and run Test Access.",
                    "Ensure the selected game destination passes all checks."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.OPEN_SETTINGS
            )

            StorageDiagnosticErrorCode.FILE_CREATION_BLOCKED -> InstallFailureDiagnostics(
                code = code,
                title = "File Creation Blocked",
                whatHappened = "Creating the verification probe file inside $resolvedDisplayPath was rejected.",
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Active storage method lacks write permission inside Android/data/${targetGame.packageName}.",
                    "Storage volume is read-only or protected."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Connect and authorize Shizuku in Settings and run Test Access."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.OPEN_SETTINGS
            )

            StorageDiagnosticErrorCode.FILE_DELETION_BLOCKED -> InstallFailureDiagnostics(
                code = code,
                title = "File Deletion Blocked",
                whatHappened = "A probe file was written, but deleting the temporary probe file was blocked.",
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Storage permissions prohibit unlinking files cleanly.",
                    "Another process held a lock on the file."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Use Shizuku so clean file deletion and rollback work reliably."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.OPEN_SETTINGS
            )

            StorageDiagnosticErrorCode.INSUFFICIENT_STORAGE -> InstallFailureDiagnostics(
                code = code,
                title = "Insufficient Storage Space",
                whatHappened = rawMessage.ifBlank { "Not enough free storage on backup storage or target volume." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Device storage lacks room for original asset backups plus safety margin.",
                    "Target shared storage volume lacks room for extracted assets."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Free up storage space on your device or clear cached downloads in Settings.",
                    "Tap Retry once sufficient space is available."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.NONE
            )

            StorageDiagnosticErrorCode.GAME_RUNNING -> InstallFailureDiagnostics(
                code = code,
                title = "Target Game Is Running",
                whatHappened = rawMessage.ifBlank {
                    "${targetGame.displayName} (${targetGame.packageName}) appears to be running."
                },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "${targetGame.shortLabel} is open in the foreground or recent apps.",
                    "A background game process is holding asset files open."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Force-close ${targetGame.displayName} completely before injecting.",
                    if (zipPreservedInCache) "Tap Retry — your validated ZIP package is already cached." else "Tap Retry once closed."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.NONE
            )

            StorageDiagnosticErrorCode.CONNECTION_LOST_DURING_INSTALL -> InstallFailureDiagnostics(
                code = code,
                title = "Storage Connection Lost During Injection",
                whatHappened = rawMessage.ifBlank { "The active ${activeBackend?.label ?: "storage"} connection dropped while modifying files." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Shizuku service stopped or restarted mid-transfer.",
                    "Android terminated the background helper process."
                ),
                gameFilesModified = rolledBackMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Reconnect Shizuku in Settings.",
                    "If rollback could not finish remotely, tap Restore All Originals in Settings or retry injection."
                ),
                canRetry = true,
                recommendedAction = when (activeBackend) {
                    StorageMode.SHIZUKU -> RecommendedBackendAction.RECONNECT_SHIZUKU
                    else -> RecommendedBackendAction.OPEN_SETTINGS
                }
            )

            StorageDiagnosticErrorCode.INSTALLATION_INTERRUPTED -> InstallFailureDiagnostics(
                code = code,
                title = "Injection Interrupted",
                whatHappened = rawMessage.ifBlank { "File replacement was interrupted before verification completed." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "I/O failure while copying files or verifying file sizes.",
                    "Target directory permissions changed during injection."
                ),
                gameFilesModified = rolledBackMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Check Settings -> Storage Access checks and run Test Access.",
                    "Tap Retry to reinstall using the preserved package."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.OPEN_SETTINGS
            )

            StorageDiagnosticErrorCode.BACKUP_RESTORATION_FAILED -> InstallFailureDiagnostics(
                code = code,
                title = "Backup Restoration Failed",
                whatHappened = rawMessage.ifBlank { "Failed to restore one or more backed-up original assets." },
                failedStep = "Original Asset Restoration",
                possibleCauses = listOf(
                    "Storage connection dropped while restoring backed-up files.",
                    "Target directory is no longer writable."
                ),
                gameFilesModified = "Partial restoration may remain in $resolvedDisplayPath. Unrestored backup entries were preserved.",
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Verify your storage access passes all checks in Settings.",
                    "Retry Restore Skin or Restore All Originals."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.OPEN_SETTINGS
            )

            StorageDiagnosticErrorCode.NETWORK_OR_DOWNLOAD_FAILED -> InstallFailureDiagnostics(
                code = code,
                title = "Package Download Failed",
                whatHappened = rawMessage.ifBlank { "Could not download the skin package." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Internet connection dropped or Wi-Fi-only download mode is enabled.",
                    "Download link expired or skin package is temporarily unavailable."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Check your network connection and Wi-Fi-only preference in Settings.",
                    "Tap Retry to download again."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.NONE
            )

            StorageDiagnosticErrorCode.CHECKSUM_MISMATCH -> InstallFailureDiagnostics(
                code = code,
                title = "Package Checksum Mismatch",
                whatHappened = rawMessage.ifBlank { "Downloaded ZIP SHA-256 hash did not match the expected package checksum." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Download was corrupted in transit.",
                    "Package checksum metadata is out of sync."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = false,
                nextSteps = listOf(
                    "The corrupted file was removed. Tap Retry to download a clean copy."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.NONE
            )

            StorageDiagnosticErrorCode.INVALID_ZIP_PACKAGE -> InstallFailureDiagnostics(
                code = code,
                title = "Invalid Skin ZIP Archive",
                whatHappened = rawMessage.ifBlank { "ZIP structure validation rejected this package." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Archive contained zero extractable asset files.",
                    "Archive contained unsafe paths (traversal/symlinks) or exceeded safety limits."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = false,
                nextSteps = listOf(
                    "Report this skin package to the catalogue administrator."
                ),
                canRetry = false,
                recommendedAction = RecommendedBackendAction.NONE
            )

            StorageDiagnosticErrorCode.SAF_PERMISSION_REQUIRED -> InstallFailureDiagnostics(
                code = code,
                title = "Folder Access Required",
                whatHappened = rawMessage.ifBlank { "Persistent folder permission has not been granted for ${targetGame.displayName}." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Folder permission has not been granted yet or was revoked.",
                    "Android 11+ restricts folder selection inside Android/data/${targetGame.packageName}/."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Grant folder access or switch to Shizuku in Settings."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.GRANT_SAF
            )

            StorageDiagnosticErrorCode.UNCLASSIFIED_ERROR -> InstallFailureDiagnostics(
                code = code,
                title = "Injection Failed",
                whatHappened = rawMessage.ifBlank { "An unexpected error halted injection." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Unexpected I/O or file transfer error occurred."
                ),
                gameFilesModified = rolledBackMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Inspect Settings -> Storage Access checks and retry."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.OPEN_SETTINGS
            )
        }
    }
}
