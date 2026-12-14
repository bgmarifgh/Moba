package com.example.data.storage

import com.example.core.model.InstallFailureDiagnostics
import com.example.core.model.InstallPhase
import com.example.core.model.RecommendedBackendAction
import com.example.core.model.StorageDiagnosticErrorCode
import com.example.core.model.StorageMode
import com.example.data.adb.AdbDisconnectedException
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
        gameFilesWereTouched: Boolean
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
            throwable is AdbDisconnectedException -> {
                when {
                    failedPhase in setOf(InstallPhase.BACKING_UP, InstallPhase.EXTRACTING, InstallPhase.VERIFYING_FILES) ->
                        StorageDiagnosticErrorCode.CONNECTION_LOST_DURING_INSTALL
                    else -> throwable.errorCode
                }
            }
            lower.contains("currently running") || lower.contains("close the game") ->
                StorageDiagnosticErrorCode.GAME_RUNNING
            lower.contains("restore") && (lower.contains("failed") || lower.contains("rollback")) ->
                StorageDiagnosticErrorCode.BACKUP_RESTORATION_FAILED
            lower.contains("pairing code") && (lower.contains("expired") || lower.contains("incorrect") || lower.contains("invalid")) ->
                StorageDiagnosticErrorCode.PAIRING_CODE_INVALID_OR_EXPIRED
            lower.contains("pairing failed") ->
                StorageDiagnosticErrorCode.PAIRING_FAILED
            lower.contains("wireless debugging") && lower.contains("disabled") ->
                StorageDiagnosticErrorCode.WIRELESS_DEBUGGING_DISABLED
            lower.contains("adb authentication") || lower.contains("authorization rejected") || lower.contains("unauthorised") ->
                StorageDiagnosticErrorCode.ADB_AUTH_REJECTED
            lower.contains("adb") && lower.contains("connection lost") ->
                StorageDiagnosticErrorCode.CONNECTION_LOST_DURING_INSTALL
            lower.contains("adb") && (lower.contains("connect") || lower.contains("timed out")) ->
                StorageDiagnosticErrorCode.ADB_CONNECTION_FAILED
            lower.contains("shizuku") && lower.contains("not running") ->
                StorageDiagnosticErrorCode.SHIZUKU_NOT_RUNNING
            lower.contains("shizuku") && (lower.contains("permission") || lower.contains("authorize")) ->
                StorageDiagnosticErrorCode.SHIZUKU_PERMISSION_DENIED
            lower.contains("shizuku") ->
                StorageDiagnosticErrorCode.SHIZUKU_USERSERVICE_FAILED
            lower.contains("does not exist") || lower.contains("directory missing") ->
                StorageDiagnosticErrorCode.GAME_DIRECTORY_MISSING
            lower.contains("deletion") || lower.contains("delete") && lower.contains("blocked") ->
                StorageDiagnosticErrorCode.FILE_DELETION_BLOCKED
            lower.contains("creation") || lower.contains("create") && lower.contains("blocked") ->
                StorageDiagnosticErrorCode.FILE_CREATION_BLOCKED
            lower.contains("readable") && lower.contains("not writable") || lower.contains("not writable") ->
                StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE
            lower.contains("insufficient") || lower.contains("free up") ->
                StorageDiagnosticErrorCode.INSUFFICIENT_STORAGE
            lower.contains("checksum") ->
                StorageDiagnosticErrorCode.CHECKSUM_MISMATCH
            lower.contains("download") || lower.contains("http") || lower.contains("wi-fi") ->
                StorageDiagnosticErrorCode.NETWORK_OR_DOWNLOAD_FAILED
            lower.contains("saf") || lower.contains("folder access required") ->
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
            gameFilesWereTouched = gameFilesWereTouched
        )
    }

    fun buildDiagnosticsForCode(
        code: StorageDiagnosticErrorCode,
        rawMessage: String,
        failedPhase: InstallPhase = InstallPhase.VERIFYING_PACKAGE,
        activeBackend: StorageMode? = null,
        zipPreservedInCache: Boolean = false,
        gameFilesWereTouched: Boolean = false
    ): InstallFailureDiagnostics {
        val phaseLabel = when (failedPhase) {
            InstallPhase.VERIFYING_PACKAGE -> "Storage & Package Pre-flight"
            InstallPhase.AUTHORIZING_DOWNLOAD -> "Download Authorization"
            InstallPhase.DOWNLOADING -> "Package Download"
            InstallPhase.VERIFYING_CHECKSUM -> "SHA-256 Verification"
            InstallPhase.VALIDATING_ZIP -> "ZIP Archive Validation"
            InstallPhase.BACKING_UP -> "Original Asset Backup"
            InstallPhase.EXTRACTING -> "Asset Replacement"
            InstallPhase.VERIFYING_FILES -> "Post-Install Verification"
            else -> "Storage Check"
        }

        val untouchedMsg = "No game files were modified."
        val rolledBackMsg = if (gameFilesWereTouched) {
            "Extraction stopped immediately and automatic rollback attempted to restore modified files."
        } else {
            untouchedMsg
        }

        return when (code) {
            StorageDiagnosticErrorCode.SHIZUKU_NOT_RUNNING -> InstallFailureDiagnostics(
                code = code,
                title = "Shizuku Service Not Running",
                whatHappened = "bgminject could not reach an active Shizuku binder service.",
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Shizuku app is not started after a device reboot.",
                    "Wireless Debugging stopped the Shizuku service."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Open Shizuku and start the service via Wireless Debugging.",
                    "Or select Local ADB or SAF manually in Settings -> Storage Access."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.RECONNECT_SHIZUKU
            )

            StorageDiagnosticErrorCode.SHIZUKU_PERMISSION_DENIED -> InstallFailureDiagnostics(
                code = code,
                title = "Shizuku Permission Denied",
                whatHappened = "Shizuku is running, but bgminject is not authorized to bind its privileged file service.",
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
                title = "Shizuku UserService Connection Failed",
                whatHappened = rawMessage.ifBlank { "Shizuku started, but the isolated UserService binder failed to connect." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "The Shizuku binder timed out or was killed by background battery limits.",
                    "Shizuku process needs to be restarted."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Tap Connect Shizuku in Settings -> Shizuku Integration.",
                    "Or select Local ADB in Settings -> Storage Access."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.RECONNECT_SHIZUKU
            )

            StorageDiagnosticErrorCode.WIRELESS_DEBUGGING_DISABLED -> InstallFailureDiagnostics(
                code = code,
                title = "Wireless Debugging Disabled",
                whatHappened = rawMessage.ifBlank { "Android Wireless Debugging is turned off or unsupported on this Android version." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Wireless Debugging toggle is OFF in Android Developer Options.",
                    "Wi-Fi disconnected, which automatically disables Wireless Debugging on Android 11+."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Connect to Wi-Fi and enable Settings -> Developer options -> Wireless debugging.",
                    "Open Settings -> Local ADB in bgminject to pair or connect."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.CONNECT_ADB
            )

            StorageDiagnosticErrorCode.PAIRING_FAILED -> InstallFailureDiagnostics(
                code = code,
                title = "Local ADB Pairing Failed",
                whatHappened = rawMessage.ifBlank { "bgminject could not complete TLS pairing with Wireless Debugging." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Pairing port changed when the Wireless Debugging pairing sheet was closed.",
                    "Device Wi-Fi changed or a VPN blocked local loopback mDNS traffic."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Keep the 'Pair device with pairing code' popup open in Android Wireless Debugging.",
                    "Use the displayed Pairing Port (not the main Connection Port) and tap Pair Device."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.PAIR_ADB
            )

            StorageDiagnosticErrorCode.PAIRING_CODE_INVALID_OR_EXPIRED -> InstallFailureDiagnostics(
                code = code,
                title = "Incorrect or Expired Pairing Code",
                whatHappened = "The 6-digit Wireless Debugging pairing code was rejected by Android.",
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "The 6-digit code was mistyped.",
                    "The pairing dialog was closed or timed out before pairing finished."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Tap 'Pair device with pairing code' again in Android Developer Options.",
                    "Enter the fresh 6-digit code and new pairing port into bgminject Settings."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.PAIR_ADB
            )

            StorageDiagnosticErrorCode.ADB_CONNECTION_FAILED -> InstallFailureDiagnostics(
                code = code,
                title = "Local ADB Connection Failed",
                whatHappened = rawMessage.ifBlank { "Unable to connect to the device's Wireless Debugging daemon." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Wireless Debugging is off or its randomized connection port changed.",
                    "The device has not been paired with bgminject yet."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Verify Wireless Debugging is enabled and check the IP/Port on that screen.",
                    "Reconnect Local ADB in Settings -> Storage Access."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.CONNECT_ADB
            )

            StorageDiagnosticErrorCode.ADB_AUTH_REJECTED -> InstallFailureDiagnostics(
                code = code,
                title = "Local ADB Authentication Rejected",
                whatHappened = "Android rejected bgminject's TLS/ADB public key during connection handshake.",
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "bgminject has not been paired yet, or paired authorization was revoked in Developer Options.",
                    "App data was cleared so the device only trusts the older key."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Open Wireless Debugging and pair bgminject again using a fresh 6-digit pairing code.",
                    "Make sure no stale authorization block prompt is waiting in Developer Options."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.PAIR_ADB
            )

            StorageDiagnosticErrorCode.GAME_DIRECTORY_MISSING -> InstallFailureDiagnostics(
                code = code,
                title = "Game Assets Directory Missing",
                whatHappened = "The target path /Android/data/com.mobiin.gp/files/dragon2017/assets/ does not exist.",
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Target game (com.mobiin.gp) is not installed on this device.",
                    "The game has not finished initial asset extraction yet (dragon2017/assets not created)."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Verify com.mobiin.gp is installed and launch it once so its dragon2017/assets folder is created.",
                    "Close the game completely before retrying installation."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.OPEN_SETTINGS
            )

            StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE -> InstallFailureDiagnostics(
                code = code,
                title = "Directory Readable But Not Writable",
                whatHappened = "bgminject can see the game folder, but write verification to dragon2017/assets/ failed.",
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Android Scoped Storage blocks write operations under SAF on this OS build.",
                    "POSIX permissions or SELinux policy restricted the current storage backend."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Select Shizuku or Local ADB in Settings -> Storage Access (if supported on your OS).",
                    "Run Test Access in Settings to confirm write verification passes."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.OPEN_SETTINGS
            )

            StorageDiagnosticErrorCode.FILE_CREATION_BLOCKED -> InstallFailureDiagnostics(
                code = code,
                title = "File Creation Blocked",
                whatHappened = "Creating the verification probe file inside dragon2017/assets/ was rejected.",
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Storage backend does not have write rights inside Android/data/com.mobiin.gp.",
                    "Storage volume is mounted read-only or protected by Scoped Storage."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Use Shizuku or Local ADB (Android 11+) in Settings and run Test Access."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.OPEN_SETTINGS
            )

            StorageDiagnosticErrorCode.FILE_DELETION_BLOCKED -> InstallFailureDiagnostics(
                code = code,
                title = "File Deletion Blocked",
                whatHappened = "A file was written during probing, but deleting the temporary probe file was blocked.",
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "DocumentProvider or filesystem permissions prohibit unlinking files cleanly.",
                    "Another process locked the file handle."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Use Shizuku or Local ADB so clean file deletion and rollback work reliably."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.OPEN_SETTINGS
            )

            StorageDiagnosticErrorCode.INSUFFICIENT_STORAGE -> InstallFailureDiagnostics(
                code = code,
                title = "Insufficient Storage Space",
                whatHappened = rawMessage.ifBlank { "Not enough free storage on internal backup storage or target volume." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Internal storage lacks room for original asset backups plus safety margin.",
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
                whatHappened = rawMessage.ifBlank { "com.mobiin.gp appears to be running or process state could not be verified closed." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "com.mobiin.gp is open in the foreground or active in recent apps.",
                    "A background game process is still holding asset files open."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Force-close com.mobiin.gp completely (swipe from Recents or App Info -> Force Stop).",
                    if (zipPreservedInCache) "Tap Retry — your validated ZIP package is already cached." else "Tap Retry once closed."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.NONE
            )

            StorageDiagnosticErrorCode.CONNECTION_LOST_DURING_INSTALL -> InstallFailureDiagnostics(
                code = code,
                title = "Storage Connection Lost During Installation",
                whatHappened = rawMessage.ifBlank { "The active ${activeBackend?.label ?: "storage"} connection dropped while modifying files." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Shizuku service or Local ADB connection dropped or Wi-Fi switched off mid-transfer.",
                    "Android terminated the background ADB/UserService process."
                ),
                gameFilesModified = rolledBackMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Reconnect your active storage backend in Settings.",
                    "If rollback could not finish remotely, tap Restore All Originals in Settings or retry installation."
                ),
                canRetry = true,
                recommendedAction = when (activeBackend) {
                    StorageMode.SHIZUKU -> RecommendedBackendAction.RECONNECT_SHIZUKU
                    StorageMode.LOCAL_ADB -> RecommendedBackendAction.CONNECT_ADB
                    else -> RecommendedBackendAction.OPEN_SETTINGS
                }
            )

            StorageDiagnosticErrorCode.INSTALLATION_INTERRUPTED -> InstallFailureDiagnostics(
                code = code,
                title = "Installation Interrupted",
                whatHappened = rawMessage.ifBlank { "File replacement was interrupted before verification completed." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "I/O failure while extracting entries or verifying file sizes.",
                    "Target directory permissions changed during extraction."
                ),
                gameFilesModified = rolledBackMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Check Settings -> Storage Access diagnostics and run Test Access.",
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
                    "Storage backend disconnected while restoring backed-up files.",
                    "Target directory is no longer writable or local backup archive was removed."
                ),
                gameFilesModified = "Partial restoration may remain in dragon2017/assets/. Unrestored backup entries were preserved.",
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Verify your storage backend passes all 8 checks in Settings.",
                    "Retry Restore Skin or Restore All Originals."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.OPEN_SETTINGS
            )

            StorageDiagnosticErrorCode.NETWORK_OR_DOWNLOAD_FAILED -> InstallFailureDiagnostics(
                code = code,
                title = "Package Download Failed",
                whatHappened = rawMessage.ifBlank { "Could not download the signed ZIP package from Supabase." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Internet connection dropped or Wi-Fi-only download mode is enabled.",
                    "Signed download URL expired or package is disabled on backend."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Check your network connection and Wi-Fi-only preference in Settings.",
                    "Tap Retry to resume any partial download."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.NONE
            )

            StorageDiagnosticErrorCode.CHECKSUM_MISMATCH -> InstallFailureDiagnostics(
                code = code,
                title = "Package Checksum Mismatch",
                whatHappened = rawMessage.ifBlank { "Downloaded ZIP SHA-256 hash did not match the backend package record." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Download was corrupted in transit.",
                    "Backend package checksum metadata is out of sync."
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
                    "Package lacks any supported UI, Audio, or Art directory.",
                    "Archive contained unsafe paths or exceeded extraction safety limits."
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
                title = "SAF Folder Access Required",
                whatHappened = rawMessage.ifBlank { "Persistent Storage Access Framework access has not been granted." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Folder permission has not been granted yet or was revoked.",
                    "Android 11+ restricts SAF selection inside Android/data/com.mobiin.gp/."
                ),
                gameFilesModified = untouchedMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Grant SAF access to dragon2017/assets/ or select Shizuku / Local ADB (Android 11+) in Settings."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.GRANT_SAF
            )

            StorageDiagnosticErrorCode.UNCLASSIFIED_ERROR -> InstallFailureDiagnostics(
                code = code,
                title = "Installation Failed",
                whatHappened = rawMessage.ifBlank { "An unexpected error halted installation." },
                failedStep = phaseLabel,
                possibleCauses = listOf(
                    "Unexpected I/O or backend error occurred."
                ),
                gameFilesModified = rolledBackMsg,
                zipPreservedInCache = zipPreservedInCache,
                nextSteps = listOf(
                    "Inspect Settings -> Storage Access diagnostics and retry."
                ),
                canRetry = true,
                recommendedAction = RecommendedBackendAction.OPEN_SETTINGS
            )
        }
    }
}
