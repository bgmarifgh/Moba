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

enum class GameTarget(
    val raw: String,
    val displayName: String,
    val shortLabel: String,
    val packageName: String,
    val fixedAssetsPath: String?
) {
    MOBA(
        raw = "moba",
        displayName = "Mobile Legends: Bang Bang (MOBA)",
        shortLabel = "MLBB (MOBA)",
        packageName = "com.mobiin.gp",
        fixedAssetsPath = "/storage/emulated/0/Android/data/com.mobiin.gp/files/dragon2017/assets"
    ),
    MOBILE(
        raw = "mobile",
        displayName = "Mobile Legends: Bang Bang (Mobile)",
        shortLabel = "MLBB (Mobile)",
        packageName = "com.mobile.legends",
        fixedAssetsPath = null
    );

    companion object {
        fun fromRaw(raw: String?): GameTarget =
            entries.firstOrNull { it.raw.equals(raw, ignoreCase = true) } ?: MOBA

        fun fromPackage(packageName: String?): GameTarget =
            entries.firstOrNull { it.packageName.equals(packageName, ignoreCase = true) } ?: MOBA
    }
}

data class GameDestinationStatus(
    val target: GameTarget,
    val isInstalled: Boolean = false,
    val isAccessible: Boolean = false,
    val verifiedAssetsPath: String? = null,
    val availableBytes: Long = -1L,
    val statusMessage: String = "Checking game destination…"
)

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

enum class SkinPackageStatus(val raw: String, val label: String) {
    DOWNLOADABLE("downloadable", "Downloadable"),
    PENDING_SYNC("pending_sync", "Pending Sync"),
    VERIFICATION_FAILED("verification_failed", "Verification Failed"),
    NO_PACKAGE("no_package", "No Package"),
    UNAVAILABLE("unavailable", "Unavailable");

    companion object {
        fun fromRaw(raw: String?, hasPackage: Boolean = false): SkinPackageStatus {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.raw == normalized }
                ?: if (hasPackage) UNAVAILABLE else NO_PACKAGE
        }
    }
}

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
    val releaseNotes: String? = null,
    val createdAt: String? = null,
    val bucketName: String? = null,
    val storageProjectId: String? = null,
    val verificationStatus: String? = null,
    val storageVerified: Boolean = true,
    val downloadAvailable: Boolean = true,
    val packageStatus: SkinPackageStatus = if (downloadAvailable) SkinPackageStatus.DOWNLOADABLE else SkinPackageStatus.UNAVAILABLE,
    val lastError: String? = null
) {
    val isInstallable: Boolean
        get() = publicationStatus == PublicationStatus.PUBLISHED &&
            compatibilityStatus == CompatibilityStatus.COMPATIBLE &&
            storageVerified &&
            downloadAvailable &&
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
    val activePackage: SkinPackage?,
    val hasPackage: Boolean = activePackage != null,
    val hasInstallablePackage: Boolean = activePackage?.isInstallable == true,
    val downloadable: Boolean = activePackage?.isInstallable == true,
    val packageStatus: SkinPackageStatus = when {
        activePackage?.isInstallable == true -> SkinPackageStatus.DOWNLOADABLE
        activePackage != null -> activePackage.packageStatus
        else -> SkinPackageStatus.NO_PACKAGE
    }
) {
    val isAvailableToInstall: Boolean
        get() = downloadable && hasInstallablePackage && activePackage?.isInstallable == true
}

data class CatalogueSyncDiagnostics(
    val totalRemoteHeroes: Int = 0,
    val heroPagesFetched: Int = 0,
    val heroesLoaded: Int = 0,
    val totalRemoteSkins: Int = 0,
    val skinPagesFetched: Int = 0,
    val skinsLoaded: Int = 0,
    val skinsWithPackages: Int = 0,
    val skinsWithoutPackages: Int = 0,
    val skinsDownloadable: Int = 0,
    val skinsPendingSync: Int = 0,
    val skinsVerificationFailed: Int = 0,
    val totalRemotePackages: Int = 0,
    val packagePagesFetched: Int = 0,
    val packagesLoaded: Int = 0,
    val failedPages: Int = 0,
    val lastError: String? = null,
    val isComplete: Boolean = false
)

data class PromoBanner(
    val id: String,
    val title: String,
    val subtitle: String,
    val badge: String? = null,
    val imageUrl: String? = null,
    val targetHeroId: String? = null
)

data class AppUpdateBanner(
    val enabled: Boolean = false,
    val showInAndroid: Boolean = false,
    val imageUrl: String? = null,
    val title: String = "",
    val message: String = "",
    val actionLabel: String = "",
    val actionUrl: String? = null
) {
    val effectiveActionLabel: String
        get() = actionLabel.trim().ifBlank { "Update Now" }

    val hasValidHttpsActionUrl: Boolean
        get() {
            val url = actionUrl?.trim().orEmpty()
            if (!url.startsWith("https://", ignoreCase = true)) return false
            val host = runCatching { java.net.URI(url).host?.lowercase().orEmpty() }.getOrDefault("")
            return host.isNotBlank() &&
                !host.endsWith(".supabase.co") &&
                !host.contains("supabase.in")
        }

    val shouldDisplay: Boolean
        get() = enabled &&
            showInAndroid &&
            (title.isNotBlank() || message.isNotBlank() || !imageUrl.isNullOrBlank())
}

enum class InjectionAdStep {
    REQUIRES_AD,
    WAITING_FOR_RETURN,
    READY_TO_INJECT
}

data class InjectionAdGateState(
    val skinId: String? = null,
    val packageId: String? = null,
    val step: InjectionAdStep = InjectionAdStep.REQUIRES_AD
) {
    fun buttonLabelFor(targetSkinId: String, targetPackageId: String?): String {
        return if (skinId == targetSkinId &&
            packageId == targetPackageId &&
            step == InjectionAdStep.READY_TO_INJECT
        ) {
            "Inject"
        } else {
            "Watch Ads and Inject"
        }
    }

    fun isWaitingForReturn(targetSkinId: String, targetPackageId: String?): Boolean =
        skinId == targetSkinId &&
            packageId == targetPackageId &&
            step == InjectionAdStep.WAITING_FOR_RETURN

    fun isReadyToInject(targetSkinId: String, targetPackageId: String?): Boolean =
        skinId == targetSkinId &&
            packageId == targetPackageId &&
            step == InjectionAdStep.READY_TO_INJECT
}

sealed interface InjectionAdTapAction {
    data class OpenSmartlink(val url: String) : InjectionAdTapAction
    data object IgnoreDuplicateTap : InjectionAdTapAction
    data object ProceedToInject : InjectionAdTapAction
}

object InjectionAdGate {
    const val ADSTERRA_SMARTLINK_URL = "https://asiafilm.org/4/f26e646632bd1d0a4c8db5cd2023608a"

    fun syncSelectedSkin(
        current: InjectionAdGateState,
        skinId: String,
        packageId: String?
    ): InjectionAdGateState {
        return if (current.skinId == skinId && current.packageId == packageId) {
            current
        } else {
            InjectionAdGateState(
                skinId = skinId,
                packageId = packageId,
                step = InjectionAdStep.REQUIRES_AD
            )
        }
    }

    fun onPrimaryTap(
        current: InjectionAdGateState,
        skinId: String,
        packageId: String?
    ): Pair<InjectionAdGateState, InjectionAdTapAction> {
        val synced = syncSelectedSkin(current, skinId, packageId)
        return when (synced.step) {
            InjectionAdStep.REQUIRES_AD -> {
                synced.copy(step = InjectionAdStep.WAITING_FOR_RETURN) to
                    InjectionAdTapAction.OpenSmartlink(ADSTERRA_SMARTLINK_URL)
            }
            InjectionAdStep.WAITING_FOR_RETURN -> {
                synced to InjectionAdTapAction.IgnoreDuplicateTap
            }
            InjectionAdStep.READY_TO_INJECT -> {
                InjectionAdGateState() to InjectionAdTapAction.ProceedToInject
            }
        }
    }

    fun onBrowserReturn(current: InjectionAdGateState): InjectionAdGateState {
        return if (current.step == InjectionAdStep.WAITING_FOR_RETURN && current.skinId != null) {
            current.copy(step = InjectionAdStep.READY_TO_INJECT)
        } else {
            current
        }
    }

    fun onBrowserLaunchFailed(current: InjectionAdGateState): InjectionAdGateState {
        return if (current.step == InjectionAdStep.WAITING_FOR_RETURN) {
            current.copy(step = InjectionAdStep.REQUIRES_AD)
        } else {
            current
        }
    }

    fun reset(): InjectionAdGateState = InjectionAdGateState()
}

data class AppBackendConfig(
    val isConfigured: Boolean,
    val targetGamePackage: String = TARGET_GAME_PACKAGE,
    val maintenanceEnabled: Boolean = false,
    val maintenanceMessage: String? = null,
    val banners: List<PromoBanner> = emptyList(),
    val updateBanner: AppUpdateBanner? = null
) {
    companion object {
        const val TARGET_GAME_PACKAGE = "com.mobiin.gp"
        const val TARGET_ASSETS_RELATIVE_DISPLAY =
            "/storage/emulated/0/Android/data/com.mobiin.gp/files/dragon2017/assets/"
    }
}

enum class StorageMode(val raw: String, val label: String) {
    SHIZUKU("shizuku", "Shizuku"),
    SAF("saf", "Folder Access");

    companion object {
        fun fromRaw(raw: String?): StorageMode? {
            return entries.firstOrNull { it.raw.equals(raw, ignoreCase = true) }
        }
    }
}

enum class StorageDiagnosticErrorCode {
    SHIZUKU_NOT_RUNNING,
    SHIZUKU_PERMISSION_DENIED,
    SHIZUKU_USERSERVICE_FAILED,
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
    val resolvedPath: String? = null,
    val verifiedAtMillis: Long = System.currentTimeMillis()
) {
    val allPassed: Boolean
        get() = steps.size >= StorageCheckStep.entries.size && steps.all { it.passed }

    fun stepPassed(step: StorageCheckStep): Boolean =
        steps.firstOrNull { it.step == step }?.passed == true
}

enum class ShizukuFailureCategory(val label: String) {
    BINDER_UNAVAILABLE("Shizuku unavailable"),
    PERMISSION_DENIED("Permission denied"),
    USERSERVICE_LAUNCH_FAILURE("Service launch failure"),
    CLASS_NOT_FOUND("Service component missing"),
    AIDL_IBINDER_MISMATCH("Service interface mismatch"),
    CONSTRUCTOR_EXCEPTION("Service initialization failure"),
    BINDER_DISCONNECTED("Service disconnected"),
    CONNECTION_TIMEOUT("Connection timeout")
}

data class ShizukuStatus(
    val shizukuInstalled: Boolean = false,
    val shizukuRunning: Boolean = false,
    val permissionGranted: Boolean = false,
    val userServiceConnected: Boolean = false,
    val androidDataListable: Boolean = false,
    val directoryExists: Boolean = false,
    val directoryListable: Boolean = false,
    val directoryReadable: Boolean = false,
    val writeTestPassed: Boolean = false,
    val readBackVerified: Boolean = false,
    val deleteTestPassed: Boolean = false,
    val availableTargetBytes: Long = 0L,
    val serviceUid: Int = -1,
    val shizukuServerVersion: Int = -1,
    val connectionTransport: String = "",
    val isConnecting: Boolean = false,
    val manuallyDisconnected: Boolean = false,
    val targetPackage: String = GameTarget.MOBA.packageName,
    val resolvedAssetsPath: String? = null,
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
    val diagnosticMessage: String = "No folder permission granted."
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
        val targetGame: GameTarget = GameTarget.MOBA,
        val verifiedDestinationPath: String = "",
        override val activeMode: StorageMode = StorageMode.SHIZUKU,
        override val resolvedConcreteMode: StorageMode? = activeMode,
        val availableTargetBytes: Long = -1L,
        val diagnosticReport: StorageDiagnosticReport? = null
    ) : StorageAccessState

    data class NeedsPermission(
        val isGameInstalled: Boolean,
        val reason: String,
        val targetGame: GameTarget = GameTarget.MOBA,
        override val activeMode: StorageMode = StorageMode.SHIZUKU,
        override val resolvedConcreteMode: StorageMode? = null,
        val canAuthorizeShizuku: Boolean = false,
        val canConnectShizuku: Boolean = false,
        val errorCode: StorageDiagnosticErrorCode? = null
    ) : StorageAccessState

    data class Error(
        val message: String,
        val targetGame: GameTarget = GameTarget.MOBA,
        override val activeMode: StorageMode = StorageMode.SHIZUKU,
        override val resolvedConcreteMode: StorageMode? = null,
        val canReconnectShizuku: Boolean = false,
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
    val targetGame: GameTarget = GameTarget.MOBA,
    val targetAssetsPath: String = "",
    val activeBackend: StorageMode? = null,
    val phase: InstallPhase = InstallPhase.IDLE,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val currentFileIndex: Int = 0,
    val totalFiles: Int = 0,
    val copiedCount: Int = 0,
    val skippedCount: Int = 0,
    val failedCount: Int = 0,
    val statusDetail: String = "",
    val errorMessage: String? = null,
    val failureDiagnostics: InstallFailureDiagnostics? = null,
    val detectedFolders: Set<String> = emptySet()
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
