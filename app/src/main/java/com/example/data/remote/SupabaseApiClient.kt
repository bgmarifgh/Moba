package com.example.data.remote

import com.example.core.model.AppBackendConfig
import com.example.core.model.CompatibilityStatus
import com.example.core.model.Hero
import com.example.core.model.HeroRole
import com.example.core.model.PromoBanner
import com.example.core.model.PublicationStatus
import com.example.core.model.Skin
import com.example.core.model.SkinPackage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.CacheControl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

interface SupabaseCatalogueService {
    fun isConfigured(): Boolean
    suspend fun fetchAppConfig(): AppBackendConfig
    suspend fun fetchPublishedHeroes(offset: Int = 0, limit: Int = 100): List<Hero>
    suspend fun fetchPublishedSkins(offset: Int = 0, limit: Int = 200): List<Skin>
    suspend fun fetchSkinsForHero(heroId: String): List<Skin>
    suspend fun authorizePackageDownloadUrl(pkg: SkinPackage): String
    suspend fun recordInstallationHistory(deviceId: String, payload: InstallationHistoryInsertDto): String?
}

class SupabaseNotConfiguredException(message: String) : IOException(message)
class SupabaseApiException(val statusCode: Int, message: String) : IOException(message)

class SupabaseApiClient(
    private val okHttpClient: OkHttpClient,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    },
    private val baseUrlProvider: () -> String = { SupabaseConfig.url },
    private val anonKeyProvider: () -> String = { SupabaseConfig.anonKey },
    private val configuredProvider: () -> Boolean = { SupabaseConfig.isConfigured },
    private val publicAssetUrlProvider: (String, String?) -> String? = { bucket, path ->
        SupabaseConfig.publicAssetUrl(bucket, path)
    }
) : SupabaseCatalogueService {

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }

    override fun isConfigured(): Boolean = configuredProvider()

    private fun requireConfigured() {
        SupabaseConfig.logDiagnosticsOnce()
        if (!configuredProvider()) {
            throw SupabaseNotConfiguredException(
                "Supabase BuildConfig is not configured (${SupabaseConfig.safeDiagnosticSummary()}). Rebuild with valid SUPABASE_URL and SUPABASE_ANON_KEY."
            )
        }
    }

    private fun baseRequestBuilder(fullUrl: String, deviceId: String? = null): Request.Builder {
        val key = anonKeyProvider()
        val builder = Request.Builder()
            .url(fullUrl)
            .header("apikey", key)
            .header("Authorization", "Bearer $key")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .cacheControl(CacheControl.FORCE_NETWORK)
        if (!deviceId.isNullOrBlank()) {
            builder.header("x-device-id", deviceId)
        }
        return builder
    }

    override suspend fun fetchAppConfig(): AppBackendConfig = withContext(Dispatchers.IO) {
        SupabaseConfig.logDiagnosticsOnce()
        if (!configuredProvider()) {
            return@withContext AppBackendConfig(isConfigured = false)
        }
        val endpoint = "${baseUrlProvider()}/rest/v1/app_settings?select=key,value&is_public=eq.true"
        val request = baseRequestBuilder(endpoint).get().build()
        val body = executeForBody(request)
        val settings = json.decodeFromString<List<AppSettingDto>>(body)

        var targetPackage = AppBackendConfig.TARGET_GAME_PACKAGE
        var maintenanceEnabled = false
        var maintenanceMessage: String? = null
        val banners = mutableListOf<PromoBanner>()

        for (setting in settings) {
            when (setting.key) {
                "target_game_package" -> {
                    val prim = setting.value as? JsonPrimitive
                    prim?.contentOrNull?.takeIf { it.isNotBlank() }?.let { targetPackage = it }
                }
                "maintenance_mode" -> {
                    if (setting.value is JsonObject) {
                        val m = json.decodeFromJsonElement<MaintenanceDto>(setting.value)
                        maintenanceEnabled = m.enabled
                        maintenanceMessage = m.message
                    }
                }
                "promotional_banners" -> {
                    if (setting.value is JsonArray) {
                        val list = json.decodeFromJsonElement<List<PromoBannerDto>>(setting.value)
                        list.forEach { dto ->
                            if (dto.title.isNotBlank()) {
                                banners.add(
                                    PromoBanner(
                                        id = dto.id.ifBlank { dto.title },
                                        title = dto.title,
                                        subtitle = dto.subtitle,
                                        badge = dto.badge,
                                        imageUrl = publicAssetUrlProvider("skin-artwork", dto.imageUrl),
                                        targetHeroId = dto.targetHeroId
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }

        AppBackendConfig(
            isConfigured = true,
            targetGamePackage = targetPackage,
            maintenanceEnabled = maintenanceEnabled,
            maintenanceMessage = maintenanceMessage,
            banners = banners
        )
    }

    override suspend fun fetchPublishedHeroes(offset: Int, limit: Int): List<Hero> = withContext(Dispatchers.IO) {
        requireConfigured()
        val endpoint = "${baseUrlProvider()}/rest/v1/heroes" +
            "?select=id,slug,name,title,portrait_path,splash_path,sort_order,hero_roles(role)" +
            "&is_published=eq.true" +
            "&order=sort_order.asc,name.asc"

        val rangeEnd = offset + limit - 1
        val request = baseRequestBuilder(endpoint)
            .header("Range-Unit", "items")
            .header("Range", "$offset-$rangeEnd")
            .get()
            .build()

        val body = executeForBody(request)
        val dtos = json.decodeFromString<List<HeroDto>>(body)
        dtos.map { it.toDomain() }
    }

    override suspend fun fetchPublishedSkins(offset: Int, limit: Int): List<Skin> = withContext(Dispatchers.IO) {
        requireConfigured()
        val endpoint = "${baseUrlProvider()}/rest/v1/skin_packages" +
            "?select=*,skins!inner(id,hero_id,name,rarity,artwork_path,is_featured,install_count,is_published,created_at," +
            "heroes!inner(name,is_published))" +
            "&skins.heroes.is_published=eq.true" +
            "&order=created_at.desc"

        val rangeEnd = offset + limit - 1
        val request = baseRequestBuilder(endpoint)
            .header("Range-Unit", "items")
            .header("Range", "$offset-$rangeEnd")
            .get()
            .build()

        val body = executeForBody(request)
        val dtos = json.decodeFromString<List<SkinPackageDto>>(body)
        mapPublishedPackagesToSkins(dtos)
    }

    override suspend fun fetchSkinsForHero(heroId: String): List<Skin> = withContext(Dispatchers.IO) {
        requireConfigured()
        val endpoint = "${baseUrlProvider()}/rest/v1/skin_packages" +
            "?select=*,skins!inner(id,hero_id,name,rarity,artwork_path,is_featured,install_count,is_published,created_at," +
            "heroes!inner(name,is_published))" +
            "&skins.hero_id=eq.$heroId" +
            "&skins.heroes.is_published=eq.true" +
            "&order=created_at.desc"

        val request = baseRequestBuilder(endpoint).get().build()
        val body = executeForBody(request)
        val dtos = json.decodeFromString<List<SkinPackageDto>>(body)
        mapPublishedPackagesToSkins(dtos)
    }

    override suspend fun authorizePackageDownloadUrl(pkg: SkinPackage): String = withContext(Dispatchers.IO) {
        requireConfigured()

        // 1. Preferred: authorized Supabase Edge Function for private 'moba-skins' bucket
        val fnEndpoint = "${baseUrlProvider()}/functions/v1/get-skin-download-url"
        val payload = json.encodeToString(
            SignedDownloadRequestDto.serializer(),
            SignedDownloadRequestDto(packageId = pkg.id, skinId = pkg.skinId)
        )
        val fnRequest = baseRequestBuilder(fnEndpoint)
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()

        okHttpClient.newCall(fnRequest).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (response.isSuccessful) {
                val parsed = json.decodeFromString<SignedDownloadResponseDto>(raw)
                val url = parsed.signedUrl
                if (!url.isNullOrBlank()) return@withContext normalizeSignedUrl(url)
            } else {
                val parsedErr = runCatching {
                    json.decodeFromString<SignedDownloadResponseDto>(raw).error
                }.getOrNull()
                if (response.code != 404 || !parsedErr.isNullOrBlank()) {
                    throw SupabaseApiException(
                        response.code,
                        parsedErr ?: "Download authorization failed (HTTP ${response.code})."
                    )
                }
            }
        }

        // 2. Fallback: Storage sign endpoint (if RLS policy permits signed URL creation)
        val cleanPath = pkg.storagePath.trimStart('/')
        val signEndpoint = "${baseUrlProvider()}/storage/v1/object/sign/moba-skins/$cleanPath"
        val signRequest = baseRequestBuilder(signEndpoint)
            .post("""{"expiresIn":300}""".toRequestBody(JSON_MEDIA))
            .build()

        okHttpClient.newCall(signRequest).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (response.isSuccessful) {
                val parsed = json.decodeFromString<SignedDownloadResponseDto>(raw)
                val url = parsed.signedUrl ?: parsed.storageSignedPath
                if (!url.isNullOrBlank()) return@withContext normalizeSignedUrl(url)
            }
            throw SupabaseApiException(
                response.code,
                "Unable to authorize private package download. Deploy the 'get-skin-download-url' Edge Function on Supabase (HTTP ${response.code})."
            )
        }
    }

    override suspend fun recordInstallationHistory(
        deviceId: String,
        payload: InstallationHistoryInsertDto
    ): String? = withContext(Dispatchers.IO) {
        if (!configuredProvider()) return@withContext null
        val endpoint = "${baseUrlProvider()}/rest/v1/installation_history"
        val bodyJson = json.encodeToString(InstallationHistoryInsertDto.serializer(), payload)
        val request = baseRequestBuilder(endpoint, deviceId = deviceId)
            .header("Prefer", "return=representation")
            .post(bodyJson.toRequestBody(JSON_MEDIA))
            .build()

        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@withContext null
            val raw = response.body?.string().orEmpty()
            val created = runCatching {
                json.decodeFromString<List<InstallationHistoryRemoteDto>>(raw).firstOrNull()?.id
            }.getOrNull()
            created
        }
    }

    private fun normalizeSignedUrl(rawUrl: String): String {
        val url = baseUrlProvider()
        return when {
            rawUrl.startsWith("https://") || rawUrl.startsWith("http://") -> rawUrl
            rawUrl.startsWith("/storage/v1/") -> "$url$rawUrl"
            rawUrl.startsWith("/") -> "$url/storage/v1$rawUrl"
            else -> "$url/storage/v1/$rawUrl"
        }
    }

    private fun executeForBody(request: Request): String {
        okHttpClient.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw SupabaseApiException(
                    response.code,
                    "Supabase request failed (HTTP ${response.code}): ${raw.take(220)}"
                )
            }
            return raw
        }
    }

    private fun HeroDto.toDomain(): Hero {
        val roles = heroRoles.mapNotNull { HeroRole.fromString(it.role) }.distinct()
        return Hero(
            id = id,
            slug = slug,
            name = name,
            title = title,
            roles = roles,
            portraitUrl = publicAssetUrlProvider("hero-assets", portraitPath),
            splashUrl = publicAssetUrlProvider("hero-assets", splashPath),
            sortOrder = sortOrder
        )
    }

    private fun mapPublishedPackagesToSkins(packages: List<SkinPackageDto>): List<Skin> {
        val groupedBySkin = LinkedHashMap<String, MutableList<SkinPackageDto>>()
        for (pkg in packages) {
            if (!pkg.isPackagePublished()) continue
            val skin = pkg.skins ?: continue
            if (skin.heroes?.isPublished == false) continue
            groupedBySkin.getOrPut(pkg.skinId) { mutableListOf() }.add(pkg)
        }

        return groupedBySkin.values.mapNotNull { pkgList ->
            val sorted = pkgList.sortedByDescending { it.createdAt ?: "" }
            val bestPackage = sorted.firstOrNull {
                CompatibilityStatus.fromRaw(it.compatibilityStatus) == CompatibilityStatus.COMPATIBLE
            } ?: sorted.firstOrNull() ?: return@mapNotNull null

            val skinMeta = bestPackage.skins ?: return@mapNotNull null
            Skin(
                id = skinMeta.id,
                heroId = skinMeta.heroId,
                heroName = skinMeta.heroes?.name.orEmpty(),
                name = skinMeta.name,
                rarity = skinMeta.rarity,
                artworkUrl = publicAssetUrlProvider("skin-artwork", skinMeta.artworkPath),
                isFeatured = skinMeta.isFeatured,
                installCount = skinMeta.installCount,
                // Preserve the linked skin's actual publication flag unchanged.
                isPublished = skinMeta.isPublished,
                createdAt = skinMeta.createdAt,
                activePackage = bestPackage.toDomain()
            )
        }
    }

    private fun SkinPackageDto.toDomain(): SkinPackage {
        val resolvedStatus = if (isPackagePublished()) {
            PublicationStatus.PUBLISHED
        } else {
            PublicationStatus.fromRaw(publicationStatus)
        }
        return SkinPackage(
            id = id,
            skinId = skinId,
            storagePath = storagePath,
            version = version,
            fileSize = fileSize,
            sha256Checksum = sha256Checksum,
            compatibilityStatus = CompatibilityStatus.fromRaw(compatibilityStatus),
            publicationStatus = resolvedStatus,
            gameVersion = gameVersion,
            releaseNotes = releaseNotes,
            createdAt = createdAt
        )
    }
}
