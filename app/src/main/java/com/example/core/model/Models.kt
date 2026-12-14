package com.example.core.model

enum class HeroRole(val label: String) {
    FIGHTER("Fighter"),
    MAGE("Mage"),
    TANK("Tank"),
    ASSASSIN("Assassin"),
    MARKSMAN("Marksman"),
    SUPPORT("Support");

    companion object {
        fun fromString(value: String): HeroRole? =
            entries.firstOrNull { it.label.equals(value.trim(), ignoreCase = true) }
    }
}

enum class CompatibilityStatus(val raw: String, val label: String) {
    COMPATIBLE("compatible", "Compatible"),
    OUTDATED("outdated", "Outdated"),
    INCOMPATIBLE("incompatible", "Incompatible"),
    TESTING("testing", "Testing");

    companion object {
        fun fromRaw(raw: String?): CompatibilityStatus =
            entries.firstOrNull { it.raw.equals(raw, ignoreCase = true) } ?: INCOMPATIBLE
    }
}

enum class PublicationStatus(val raw: String, val label: String) {
    PUBLISHED("published", "Published"),
    DRAFT("draft", "Draft"),
    ARCHIVED("archived", "Archived"),
    DISABLED("disabled", "Disabled");

    companion object {
        fun fromRaw(raw: String?): PublicationStatus =
            entries.firstOrNull { it.raw.equals(raw, ignoreCase = true) } ?: DISABLED
    }
}

data class Hero(
    val id: String,
    val slug: String,
    val name: String,
    val title: String?,
    val roles: List<HeroRole>,
    val portraitUrl: String?,
    val splashUrl: String?,
    val sortOrder: Int = 0
)

data class SkinPackage(
    val id: String,
    val skinId: String,
    val storagePath: String,
    val version: String,
    val fileSize: Long,
    val sha256Checksum: String,
    val compatibilityStatus: CompatibilityStatus,
    val publicationStatus: PublicationStatus,
    val gameVersion: String? = null,
    val releaseNotes: String? = null
) {
    val isInstallable: Boolean
        get() = publicationStatus == PublicationStatus.PUBLISHED &&
            compatibilityStatus == CompatibilityStatus.COMPATIBLE &&
            storagePath.isNotBlank() &&
            sha256Checksum.length == 64
}

data class Skin(
    val id: String,
    val heroId: String,
    val heroName: String = "",
    val name: String,
    val rarity: String,
    val artworkUrl: String?,
    val isFeatured: Boolean,
    val installCount: Long,
    val isPublished: Boolean,
    val createdAt: String,
    val activePackage: SkinPackage?
) {
    val isAvailableToInstall: Boolean
        get() = isPublished && (activePackage?.isInstallable == true)
}

data class PromoBanner(
    val id: String,
    val title: String,
    val subtitle: String,
    val badge: String? = null,
    val imageUrl: String? = null,
    val targetHeroId: String? = null
)

data class AppBackendConfig(
    val isConfigured: Boolean,
    val targetGamePackage: String = TARGET_GAME_PACKAGE,
    val maintenanceEnabled: Boolean = false,
    val maintenanceMessage: String? = null,
    val banners: List<PromoBanner> = emptyList()
) {
    companion object {
        const val TARGET_GAME_PACKAGE = "com.mobiin.gp"
        const val TARGET_ASSETS_RELATIVE_DISPLAY =
            "/storage/emulated/0/Android/data/com.mobiin.gp/files/dragon2017/assets/"
    }
}

enum class StorageMode(val raw: String, val label: String) {
    SHIZUKU("shizuku", "Shizuku"),
    LOCAL_ADB("local_adb", "Local ADB"),
    SAF("saf", "SAF");

    companion object {
        fun fromRaw(raw: String?): StorageMode? {
            if (raw.equals("wireless_adb", ignoreCase = true)) return LOCAL_ADB
            return entries.firstOrNull { it.raw.equals(raw, ignoreCase = true) }
        }
    }
}

enum class StorageDiagnosticErrorCode {
    SHIZUKU_NOT_RUNNING,
    SHIZUKU_PERMISSION_DENIED,
    SHIZUKU_USERSERVICE_FAILED,
    WIRELESS_DEBUGGING_DISABLED,
    PAIRING_FAILED,
    PAIRING_CODE_INVALID_OR_EXPIRED,
    ADB_CONNECTION_FAILED,
    ADB_AUTH_REJECTED,
    GAME_DIRECTORY_MISSING,
    DIRECTORY_READABLE_NOT_WRITABLE,
    FILE_CREATION_BLOCKED,
    FILE_DELETION_BLOCKED,
    INSUFFICIENT_STORAGE,
    GAME_RUNNING,
    CONNECTION_LOST_DURING_INSTALL,
    INSTALLATION_INTERRUPTED,
    BACKUP_RESTORATION_FAILED,
    NETWORK_OR_DOWNLOAD_FAILED,
    CHECKSUM_MISMATCH,
    INVALID_ZIP_PACKAGE,
    SAF_PERMISSION_REQUIRED,
    UNCLASSIFIED_ERROR
}

enum class RecommendedBackendAction {
    NONE,
    RECONNECT_SHIZUKU,
    AUTHORIZE_SHIZUKU,
    CONNECT_ADB,
    PAIR_ADB,
    GRANT_SAF,
    OPEN_SETTINGS
}

data class InstallFailureDiagnostics(
    val code: StorageDiagnosticErrorCode,
    val title: String,
    val whatHappened: String,
    val failedStep: String,
    val possibleCauses: List<String>,
    val gameFilesModified: String,
    val zipPreservedInCache: Boolean,
    val nextSteps: List<String>,
    val canRetry: Boolean = true,
    val recommendedAction: RecommendedBackendAction = RecommendedBackendAction.NONE
)

enum class StorageCheckStep(val label: String) {
    CONNECTION("Connection"),
    DIRECTORY_EXISTS("Directory Exists"),
    DIRECTORY_LISTABLE("Directory Listing"),
    READ_ACCESS("Read Access"),
    WRITE_TEST("Write Test"),
    READ_BACK_VERIFY("Read-Back Verify"),
    DELETE_TEST("Delete Verify"),
    STORAGE_SPACE("Storage Space")
}

data class StorageCheckResult(
    val step: StorageCheckStep,
    val passed: Boolean,
    val detail: String
)

data class StorageDiagnosticReport(
    val backend: StorageMode,
    val steps: List<StorageCheckResult>,
    val availableBytes: Long = -1L,
    val errorCode: StorageDiagnosticErrorCode? = null,
    val summary: String = "",
    val verifiedAtMillis: Long = System.currentTimeMillis()
) {
    val allPassed: Boolean
        get() = steps.size >= StorageCheckStep.entries.size && steps.all { it.passed }

    fun stepPassed(step: StorageCheckStep): Boolean =
        steps.firstOrNull { it.step == step }?.passed == true
}

enum class ShizukuFailureCategory(val label: String) {
    BINDER_UNAVAILABLE("Shizuku binder unavailable"),
    PERMISSION_DENIED("Permission denied"),
    USERSERVICE_LAUNCH_FAILURE("UserService launch failure"),
    CLASS_NOT_FOUND("Class not found"),
    AIDL_IBINDER_MISMATCH("AIDL/IBinder mismatch"),
    CONSTRUCTOR_EXCEPTION("Constructor exception"),
    BINDER_DISCONNECTED("Binder disconnected"),
    CONNECTION_TIMEOUT("Connection timeout")
}

data class ShizukuStatus(
    val shizukuInstalled: Boolean = false,
    val shizukuRunning: Boolean = false,
    val permissionGranted: Boolean = false,
    val userServiceConnected: Boolean = false,
    val directoryExists: Boolean = false,
    val directoryListable: Boolean = false,
    val directoryReadable: Boolean = false,
    val writeTestPassed: Boolean = false,
    val readBackVerified: Boolean = false,
    val deleteTestPassed: Boolean = false,
    val availableTargetBytes: Long = 0L,
    val serviceUid: Int = -1,
    val shizukuServerVersion: Int = -1,
    val isConnecting: Boolean = false,
    val manuallyDisconnected: Boolean = false,
    val lastErrorCode: StorageDiagnosticErrorCode? = null,
    val failureCategory: ShizukuFailureCategory? = null,
    val diagnosticReport: StorageDiagnosticReport? = null,
    val diagnosticMessage: String = "Checking Shizuku status…"
) {
    val gameDirectoryAccessible: Boolean
        get() = userServiceConnected && directoryExists && directoryListable && directoryReadable

    val isFullyReady: Boolean
        get() = shizukuInstalled && shizukuRunning && permissionGranted &&
            userServiceConnected && gameDirectoryAccessible && writeTestPassed &&
            readBackVerified && deleteTestPassed
}

data class WirelessAdbStatus(
    val androidVersionSupported: Boolean = true,
    val wirelessDebuggingLikelyDisabled: Boolean = false,
    val isPaired: Boolean = false,
    val isDiscovering: Boolean = false,
    val isPairing: Boolean = false,
    val isConnecting: Boolean = false,
    val isConnected: Boolean = false,
    val shellConnected: Boolean = false,
    val discoveredPairHost: String? = null,
    val discoveredPairPort: Int? = null,
    val discoveredConnectHost: String? = null,
    val discoveredConnectPort: Int? = null,
    val activeHost: String? = null,
    val activePort: Int? = null,
    val adbUid: Int = -1,
    val directoryExists: Boolean = false,
    val directoryListable: Boolean = false,
    val directoryReadable: Boolean = false,
    val writeTestPassed: Boolean = false,
    val readBackVerified: Boolean = false,
    val deleteTestPassed: Boolean = false,
    val availableTargetBytes: Long = -1L,
    val manuallyDisconnected: Boolean = false,
    val lastErrorCode: StorageDiagnosticErrorCode? = null,
    val diagnosticReport: StorageDiagnosticReport? = null,
    val diagnosticMessage: String = "Local ADB is not connected."
) {
    val gameDirectoryAccessible: Boolean
        get() = isConnected && shellConnected && directoryExists && directoryListable && directoryReadable

    val isFullyReady: Boolean
        get() = isConnected && shellConnected && gameDirectoryAccessible && writeTestPassed &&
            readBackVerified && deleteTestPassed
}

data class SafBackendStatus(
    val persistedUri: String? = null,
    val locationLabel: String? = null,
    val scopedStorageRestricted: Boolean = true,
    val directLegacyAvailable: Boolean = false,
    val directoryExists: Boolean = false,
    val directoryListable: Boolean = false,
    val directoryReadable: Boolean = false,
    val writeTestPassed: Boolean = false,
    val readBackVerified: Boolean = false,
    val deleteTestPassed: Boolean = false,
    val availableTargetBytes: Long = -1L,
    val diagnosticReport: StorageDiagnosticReport? = null,
    val diagnosticMessage: String = "No SAF folder permission granted."
) {
    val isFullyReady: Boolean
        get() = directoryExists && directoryListable && directoryReadable &&
            writeTestPassed && readBackVerified && deleteTestPassed
}

enum class GameProcessState {
    NOT_RUNNING,
    RUNNING,
    UNCERTAIN
}

data class GameProcessCheckResult(
    val state: GameProcessState,
    val detail: String
)

sealed interface StorageAccessState {
    val activeMode: StorageMode
    val resolvedConcreteMode: StorageMode?

    data class Granted(
        val locationLabel: String,
        val isGameInstalled: Boolean,
        override val activeMode: StorageMode = StorageMode.SAF,
        override val resolvedConcreteMode: StorageMode? = activeMode,
        val availableTargetBytes: Long = -1L,
        val diagnosticReport: StorageDiagnosticReport? = null
    ) : StorageAccessState

    data class NeedsPermission(
        val isGameInstalled: Boolean,
        val reason: String,
        override val activeMode: StorageMode = StorageMode.SAF,
        override val resolvedConcreteMode: StorageMode? = null,
        val canAuthorizeShizuku: Boolean = false,
        val canConnectShizuku: Boolean = false,
        val canConnectWirelessAdb: Boolean = false,
        val errorCode: StorageDiagnosticErrorCode? = null
    ) : StorageAccessState

    data class Error(
        val message: String,
        override val activeMode: StorageMode = StorageMode.SAF,
        override val resolvedConcreteMode: StorageMode? = null,
        val canReconnectShizuku: Boolean = false,
        val canReconnectWirelessAdb: Boolean = false,
        val errorCode: StorageDiagnosticErrorCode? = null
    ) : StorageAccessState
}

enum class InstallPhase {
    IDLE,
    VERIFYING_PACKAGE,
    AUTHORIZING_DOWNLOAD,
    DOWNLOADING,
    VERIFYING_CHECKSUM,
    VALIDATING_ZIP,
    BACKING_UP,
    EXTRACTING,
    VERIFYING_FILES,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class InstallProgressState(
    val skinId: String = "",
    val skinName: String = "",
    val heroName: String = "",
    val packageVersion: String = "",
    val activeBackend: StorageMode? = null,
    val phase: InstallPhase = InstallPhase.IDLE,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val currentFileIndex: Int = 0,
    val totalFiles: Int = 0,
    val statusDetail: String = "",
    val errorMessage: String? = null,
    val failureDiagnostics: InstallFailureDiagnostics? = null,
    val detectedFolders: Set<String> = emptySet(),
    val missingFolders: Set<String> = emptySet()
) {
    val isRunning: Boolean
        get() = phase in setOf(
            InstallPhase.VERIFYING_PACKAGE,
            InstallPhase.AUTHORIZING_DOWNLOAD,
            InstallPhase.DOWNLOADING,
            InstallPhase.VERIFYING_CHECKSUM,
            InstallPhase.VALIDATING_ZIP,
            InstallPhase.BACKING_UP,
            InstallPhase.EXTRACTING,
            InstallPhase.VERIFYING_FILES
        )

    val downloadFraction: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f

    val installFraction: Float
        get() = when (phase) {
            InstallPhase.IDLE -> 0f
            InstallPhase.VERIFYING_PACKAGE -> 0.05f
            InstallPhase.AUTHORIZING_DOWNLOAD -> 0.1f
            InstallPhase.DOWNLOADING -> 0.1f + 0.45f * downloadFraction
            InstallPhase.VERIFYING_CHECKSUM -> 0.6f
            InstallPhase.VALIDATING_ZIP -> 0.68f
            InstallPhase.BACKING_UP -> 0.76f
            InstallPhase.EXTRACTING -> {
                val fileProgress = if (totalFiles > 0) currentFileIndex.toFloat() / totalFiles else 0f
                0.76f + 0.19f * fileProgress.coerceIn(0f, 1f)
            }
            InstallPhase.VERIFYING_FILES -> 0.96f
            InstallPhase.COMPLETED -> 1f
            InstallPhase.FAILED, InstallPhase.CANCELLED -> 0f
        }
}

enum class ThemePreference(val raw: String, val label: String) {
    OBSIDIAN("obsidian", "Obsidian Pure"),
    CHARCOAL("charcoal", "Charcoal Matte"),
    CRIMSON_NOIR("crimson_noir", "Crimson Noir");

    companion object {
        fun fromRaw(raw: String?): ThemePreference =
            entries.firstOrNull { it.raw == raw } ?: OBSIDIAN
    }
}
