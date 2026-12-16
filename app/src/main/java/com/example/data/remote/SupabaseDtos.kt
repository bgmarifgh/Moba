package com.example.data.remote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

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
    @SerialName("sort_order") val sortOrder: Int = 0,
    @SerialName("hero_roles") val heroRoles: List<HeroRoleNestedDto> = emptyList()
)

@Serializable
data class HeroNameNestedDto(
    val name: String,
    @SerialName("is_published") val isPublished: Boolean = true
)

@Serializable
data class SkinNestedDto(
    val id: String,
    @SerialName("hero_id") val heroId: String,
    val name: String,
    val rarity: String = "Standard",
    @SerialName("artwork_path") val artworkPath: String? = null,
    @SerialName("is_featured") val isFeatured: Boolean = false,
    @SerialName("install_count") val installCount: Long = 0L,
    @SerialName("is_published") val isPublished: Boolean = false,
    @SerialName("created_at") val createdAt: String = "",
    val heroes: HeroNameNestedDto? = null
)

@Serializable
data class SkinPackageDto(
    val id: String,
    @SerialName("skin_id") val skinId: String,
    @SerialName("storage_path") val storagePath: String,
    val version: String,
    @SerialName("file_size") val fileSize: Long,
    @SerialName("sha256_checksum") val sha256Checksum: String,
    @SerialName("compatibility_status") val compatibilityStatus: String,
    @SerialName("publication_status") val publicationStatus: String? = null,
    @SerialName("is_published") val isPublished: Boolean? = null,
    @SerialName("game_version") val gameVersion: String? = null,
    @SerialName("release_notes") val releaseNotes: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    val skins: SkinNestedDto? = null
) {
    fun isPackagePublished(): Boolean {
        if (isPublished == true) return true
        return publicationStatus.equals("published", ignoreCase = true)
    }
}

@Serializable
data class SkinDto(
    val id: String,
    @SerialName("hero_id") val heroId: String,
    val name: String,
    val rarity: String = "Standard",
    @SerialName("artwork_path") val artworkPath: String? = null,
    @SerialName("is_featured") val isFeatured: Boolean = false,
    @SerialName("install_count") val installCount: Long = 0L,
    @SerialName("is_published") val isPublished: Boolean = false,
    @SerialName("created_at") val createdAt: String = "",
    val heroes: HeroNameNestedDto? = null,
    @SerialName("skin_packages") val skinPackages: List<SkinPackageDto> = emptyList()
)

@Serializable
data class AppSettingDto(
    val key: String,
    val value: JsonElement
)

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
data class SignedDownloadRequestDto(
    @SerialName("package_id") val packageId: String,
    @SerialName("skin_id") val skinId: String
)

@Serializable
data class SignedDownloadResponseDto(
    @SerialName("signed_url") val signedUrl: String? = null,
    @SerialName("signedURL") val storageSignedPath: String? = null,
    @SerialName("expires_in") val expiresIn: Int = 300,
    val error: String? = null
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
data class InstallationHistoryRemoteDto(
    val id: String,
    @SerialName("hero_id") val heroId: String? = null,
    @SerialName("skin_id") val skinId: String? = null,
    @SerialName("package_id") val packageId: String? = null,
    @SerialName("package_version") val packageVersion: String,
    val result: String,
    @SerialName("error_details") val errorDetails: String? = null,
    @SerialName("installed_at") val installedAt: String
)
