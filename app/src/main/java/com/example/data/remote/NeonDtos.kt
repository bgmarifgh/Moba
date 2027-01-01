package com.example.data.remote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ApiErrorDto(
    val error: String? = null,
    val code: String? = null
)

@Serializable
data class ApiHealthResponseDto(
    val status: String = "",
    val ok: Boolean? = null
)

@Serializable
data class PaginationDto(
    val page: Int = 1,
    val offset: Int = 0,
    val limit: Int = 0,
    val returned: Int = 0,
    val total: Int = 0,
    val totalPages: Int? = null,
    val hasMore: Boolean? = null,
    @SerialName("has_more") val hasMoreSnake: Boolean? = null,
    @SerialName("next_offset") val nextOffset: Int? = null
) {
    /**
     * Resolves whether another page exists across both live camelCase (`hasMore`, `totalPages`)
     * and snake_case (`has_more`, `next_offset`) pagination envelopes.
     */
    fun resolveHasMore(currentPage: Int, returnedCount: Int, loadedCount: Int): Boolean {
        if (returnedCount <= 0) return false
        hasMore?.let { return it }
        hasMoreSnake?.let { return it }
        nextOffset?.let { next ->
            if (total > 0) return next < total
            return next > offset
        }
        totalPages?.let { pages ->
            if (pages > 0) return currentPage < pages
        }
        if (total > 0) return loadedCount < total
        return false
    }
}

@Serializable
data class PaginatedResponseDto<T>(
    val ok: Boolean? = null,
    val items: List<T> = emptyList(),
    val pagination: PaginationDto = PaginationDto()
)

@Serializable
data class HeroRoleNestedDto(
    val role: String
)

@Serializable
data class HeroDto(
    val id: String,
    val slug: String,
    val name: String,
    val title: String? = null,
    @SerialName("portrait_path") val portraitPath: String? = null,
    @SerialName("splash_path") val splashPath: String? = null,
    @SerialName("portrait_url") val portraitUrl: String? = null,
    @SerialName("splash_url") val splashUrl: String? = null,
    @SerialName("portrait_verified") val portraitVerified: Boolean = false,
    @SerialName("splash_verified") val splashVerified: Boolean = false,
    @SerialName("sort_order") val sortOrder: Int = 0,
    @SerialName("is_published") val isPublished: Boolean = true,
    val roles: List<String> = emptyList(),
    @SerialName("hero_roles") val heroRoles: List<HeroRoleNestedDto> = emptyList(),
    @SerialName("skin_count") val skinCount: Int? = null
) {
    fun resolveRoleNames(): List<String> =
        if (roles.isNotEmpty()) roles else heroRoles.map { it.role }
}

@Serializable
data class SkinPackageDto(
    val id: String,
    @SerialName("skin_id") val skinId: String,
    @SerialName("storage_path") val storagePath: String = "",
    @SerialName("object_path") val objectPath: String? = null,
    @SerialName("bucket_name") val bucketName: String? = null,
    @SerialName("storage_project_id") val storageProjectId: String? = null,
    val version: String,
    @SerialName("package_variant") val packageVariant: String? = null,
    @SerialName("file_size") val fileSize: Long = 0L,
    @SerialName("sha256_checksum") val sha256Checksum: String = "",
    @SerialName("compatibility_status") val compatibilityStatus: String = "incompatible",
    @SerialName("publication_status") val publicationStatus: String? = null,
    @SerialName("verification_status") val verificationStatus: String? = null,
    @SerialName("storage_verified") val storageVerified: Boolean? = null,
    val downloadable: Boolean? = null,
    @SerialName("download_available") val downloadAvailable: Boolean? = null,
    @SerialName("package_status") val packageStatus: String? = null,
    @SerialName("asset_completeness") val assetCompleteness: String? = null,
    @SerialName("game_version") val gameVersion: String? = null,
    @SerialName("release_notes") val releaseNotes: String? = null,
    @SerialName("last_error") val lastError: String? = null,
    @SerialName("verified_at") val verifiedAt: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null
) {
    fun isPackagePublished(): Boolean =
        publicationStatus.equals("published", ignoreCase = true)

    fun isPackageStorageVerified(): Boolean =
        when {
            storageVerified != null -> storageVerified
            verificationStatus != null -> verificationStatus.isBlank() || verificationStatus.equals("verified", ignoreCase = true)
            else -> false
        }

    fun isVerifiedAndDownloadable(): Boolean {
        val statusAllows = packageStatus == null || packageStatus.equals("downloadable", ignoreCase = true)
        if (!statusAllows) return false

        val flagDownloadable = when {
            downloadable != null -> downloadable
            downloadAvailable != null -> downloadAvailable
            else -> false
        }
        return flagDownloadable && isPackageStorageVerified()
    }
}

@Serializable
data class SkinDto(
    val id: String,
    @SerialName("hero_id") val heroId: String,
    @SerialName("hero_name") val heroName: String = "",
    val hero: HeroDto? = null,
    @SerialName("hero_roles") val heroRoles: List<String> = emptyList(),
    val name: String,
    val rarity: String = "Standard",
    val description: String? = null,
    @SerialName("artwork_path") val artworkPath: String? = null,
    @SerialName("artwork_url") val artworkUrl: String? = null,
    @SerialName("artwork_verified") val artworkVerified: Boolean = false,
    @SerialName("is_featured") val isFeatured: Boolean = false,
    @SerialName("install_count") val installCount: Long = 0L,
    @SerialName("is_published") val isPublished: Boolean = false,
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("updated_at") val updatedAt: String? = null,
    @SerialName("has_package") val hasPackage: Boolean? = null,
    @SerialName("has_installable_package") val hasInstallablePackage: Boolean? = null,
    val downloadable: Boolean? = null,
    @SerialName("download_available") val downloadAvailable: Boolean? = null,
    @SerialName("package_status") val packageStatus: String? = null,
    val packages: List<SkinPackageDto> = emptyList(),
    @SerialName("active_package") val activePackage: SkinPackageDto? = null
) {
    fun resolveHeroName(): String =
        hero?.name?.takeIf { it.isNotBlank() } ?: heroName

    /**
     * Selects the primary package for display and injection:
     * 1. Prefer a published, verified, downloadable, compatible package.
     * 2. Otherwise keep a published package (e.g., pending_sync or verification_failed) so its metadata stays visible.
     * 3. Otherwise fall back to the legacy active_package or first listed package.
     */
    fun resolvePrimaryPackage(): SkinPackageDto? {
        val candidates = if (packages.isNotEmpty()) packages else listOfNotNull(activePackage)
        if (candidates.isEmpty()) return null
        return candidates.firstOrNull {
            it.isPackagePublished() &&
                it.compatibilityStatus.equals("compatible", ignoreCase = true) &&
                it.isVerifiedAndDownloadable() &&
                it.sha256Checksum.length == 64
        } ?: candidates.firstOrNull { it.isPackagePublished() }
            ?: candidates.firstOrNull()
    }
}

@Serializable
data class PromoBannerDto(
    val id: String = "",
    val title: String = "",
    val subtitle: String = "",
    val badge: String? = null,
    @SerialName("image_url") val imageUrl: String? = null,
    @SerialName("target_hero_id") val targetHeroId: String? = null
)

@Serializable
data class MaintenanceDto(
    val enabled: Boolean = false,
    val message: String? = null
)

@Serializable
data class AppUpdateBannerDto(
    val enabled: Boolean = false,
    @SerialName("image_url") val imageUrl: String? = null,
    val title: String = "",
    val message: String = "",
    @SerialName("action_label") val actionLabel: String = "",
    @SerialName("action_url") val actionUrl: String? = null,
    @SerialName("show_in_android") val showInAndroid: Boolean = false
)

@Serializable
data class AdMobPlacementsDto(
    val home: Boolean = false,
    val catalogue: Boolean = false,
    @SerialName("hero_details") val heroDetails: Boolean = false,
    @SerialName("skin_details") val skinDetails: Boolean = false,
    @SerialName("my_skins") val mySkins: Boolean = false,
    val history: Boolean = false,
    val settings: Boolean = false
)

@Serializable
data class AdMobBannerDto(
    val enabled: Boolean = false,
    @SerialName("app_id") val appId: String? = null,
    @SerialName("ad_unit_id") val adUnitId: String? = null,
    val placements: AdMobPlacementsDto? = null
)

@Serializable
data class AdMobRewardedDto(
    val enabled: Boolean = false,
    @SerialName("app_id") val appId: String? = null,
    @SerialName("ad_unit_id") val adUnitId: String? = null,
    @SerialName("reward_duration_minutes") val rewardDurationMinutes: Int? = null
)

@Serializable
data class AdMobInterstitialDto(
    val enabled: Boolean = false,
    @SerialName("app_id") val appId: String? = null,
    @SerialName("ad_unit_id") val adUnitId: String? = null
)

@Serializable
data class AdMobNativeDto(
    val enabled: Boolean = false,
    @SerialName("ad_unit_id") val adUnitId: String? = null
)

@Serializable
data class UnityAdsConfigDto(
    val enabled: Boolean = true,
    val environment: String = "test",
    @SerialName("game_id") val gameId: String? = null,
    @SerialName("banner_ad_unit_id") val bannerAdUnitId: String? = null,
    @SerialName("interstitial_ad_unit_id") val interstitialAdUnitId: String? = null,
    @SerialName("rewarded_ad_unit_id") val rewardedAdUnitId: String? = null,
    @SerialName("banner_enabled") val bannerEnabled: Boolean? = null,
    @SerialName("interstitial_enabled") val interstitialEnabled: Boolean? = null,
    @SerialName("rewarded_enabled") val rewardedEnabled: Boolean? = null,
    @SerialName("test_mode") val testMode: Boolean? = null
)

@Serializable
data class AdMobConfigDto(
    @SerialName("schema_version") val schemaVersion: Int = 0,
    val enabled: Boolean = false,
    val environment: String = "",
    @SerialName("active_provider") val activeProvider: String? = null,
    @SerialName("ad_provider") val adProvider: String? = null,
    val banner: AdMobBannerDto? = null,
    val rewarded: AdMobRewardedDto? = null,
    val interstitial: AdMobInterstitialDto? = null,
    val native: AdMobNativeDto? = null,
    @SerialName("unity_config") val unityConfig: UnityAdsConfigDto? = null,
    @SerialName("config_version") val configVersion: Int? = null,
    @SerialName("updated_at") val updatedAt: String? = null
)

@Serializable
data class AppSettingsInnerDto(
    @SerialName("target_game_package") val targetGamePackage: String? = null,
    @SerialName("maintenance_mode") val maintenanceMode: MaintenanceDto? = null,
    @SerialName("promotional_banners") val promotionalBanners: List<PromoBannerDto> = emptyList(),
    @SerialName("update_banner") val updateBanner: AppUpdateBannerDto? = null,
    @SerialName("app_update_banner") val appUpdateBanner: AppUpdateBannerDto? = null,
    @SerialName("admob_config") val admobConfig: AdMobConfigDto? = null,
    @SerialName("active_provider") val activeProvider: String? = null,
    @SerialName("ad_provider") val adProvider: String? = null,
    @SerialName("unity_config") val unityConfig: UnityAdsConfigDto? = null
)

@Serializable
data class AppSettingsResponseDto(
    val ok: Boolean? = null,
    val settings: AppSettingsInnerDto? = null,
    @SerialName("target_game_package") val targetGamePackage: String? = null,
    @SerialName("maintenance_mode") val maintenanceMode: MaintenanceDto? = null,
    @SerialName("promotional_banners") val promotionalBanners: List<PromoBannerDto> = emptyList(),
    @SerialName("update_banner") val updateBanner: AppUpdateBannerDto? = null,
    @SerialName("app_update_banner") val appUpdateBanner: AppUpdateBannerDto? = null,
    @SerialName("admob_config") val admobConfig: AdMobConfigDto? = null,
    @SerialName("active_provider") val activeProvider: String? = null,
    @SerialName("ad_provider") val adProvider: String? = null,
    @SerialName("unity_config") val unityConfig: UnityAdsConfigDto? = null
) {
    fun resolveTargetGamePackage(): String? =
        settings?.targetGamePackage ?: targetGamePackage

    fun resolveMaintenanceMode(): MaintenanceDto? =
        settings?.maintenanceMode ?: maintenanceMode

    fun resolvePromotionalBanners(): List<PromoBannerDto> =
        settings?.promotionalBanners ?: promotionalBanners

    fun resolveUpdateBanner(): AppUpdateBannerDto? =
        settings?.updateBanner
            ?: settings?.appUpdateBanner
            ?: updateBanner
            ?: appUpdateBanner

    fun resolveActiveProvider(): String? =
        settings?.activeProvider
            ?: settings?.adProvider
            ?: activeProvider
            ?: adProvider
            ?: admobConfig?.activeProvider
            ?: admobConfig?.adProvider

    fun resolveUnityConfig(): UnityAdsConfigDto? =
        settings?.unityConfig
            ?: unityConfig
            ?: admobConfig?.unityConfig

    /**
     * Reads top-level `admob_config` first, falling back to `settings.admob_config`.
     * Intentionally ignores any private `admob_production_ids` field.
     */
    fun resolveAdMobConfig(): AdMobConfigDto? =
        admobConfig ?: settings?.admobConfig
}

@Serializable
data class PackageDownloadRequestDto(
    @SerialName("skin_id") val skinId: String
)

@Serializable
data class SignedDownloadResponseDto(
    @SerialName("signed_url") val signedUrl: String? = null,
    @SerialName("expires_in") val expiresIn: Int = 300,
    @SerialName("package_id") val packageId: String? = null,
    val version: String? = null,
    @SerialName("file_size") val fileSize: Long? = null,
    @SerialName("sha256_checksum") val sha256Checksum: String? = null,
    @SerialName("bucket_name") val bucketName: String? = null,
    @SerialName("supports_range") val supportsRange: Boolean? = null,
    val error: String? = null,
    val code: String? = null
)

@Serializable
data class InstallationHistoryInsertDto(
    @SerialName("device_id") val deviceId: String,
    @SerialName("hero_id") val heroId: String,
    @SerialName("skin_id") val skinId: String,
    @SerialName("package_id") val packageId: String?,
    @SerialName("package_version") val packageVersion: String,
    val result: String,
    @SerialName("error_details") val errorDetails: String? = null
)

@Serializable
data class InstallationHistoryResponseDto(
    val id: String,
    @SerialName("installed_at") val installedAt: String? = null
)
