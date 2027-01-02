package com.example.data.remote

import com.example.core.model.AdMobConfigResolver
import com.example.core.model.AdMobConfigSource
import com.example.core.model.AppBackendConfig
import com.example.core.model.AppUpdateBanner
import com.example.core.model.CatalogueSyncDiagnostics
import com.example.core.model.CompatibilityStatus
import com.example.core.model.Hero
import com.example.core.model.HeroRole
import com.example.core.model.PromoBanner
import com.example.core.model.PublicationStatus
import com.example.core.model.Skin
import com.example.core.model.SkinPackage
import com.example.core.model.SkinPackageStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URI
import java.net.URLEncoder

data class PaginatedResult<T>(
    val items: List<T>,
    val total: Int,
    val pagesFetched: Int,
    val failedPages: Int = 0,
    val lastError: String? = null,
    val isComplete: Boolean = true
)

interface CatalogueApiService {
    fun isConfigured(): Boolean
    suspend fun checkHealth(): Boolean
    suspend fun fetchAppConfig(): AppBackendConfig
    suspend fun fetchPublishedHeroes(page: Int = 1, limit: Int = NeonApiClient.DEFAULT_PAGE_SIZE): PaginatedResponseDto<HeroDto>
    suspend fun fetchAllPublishedHeroes(pageSize: Int = NeonApiClient.DEFAULT_PAGE_SIZE): PaginatedResult<Hero>
    suspend fun fetchPublishedSkins(
        page: Int = 1,
        limit: Int = NeonApiClient.DEFAULT_PAGE_SIZE,
        heroId: String? = null
    ): PaginatedResponseDto<SkinDto>
    suspend fun fetchAllPublishedSkins(
        pageSize: Int = NeonApiClient.DEFAULT_PAGE_SIZE,
        heroId: String? = null
    ): PaginatedResult<Skin>
    suspend fun fetchSkinsForHero(heroId: String): List<Skin>
    suspend fun fetchPackages(
        skinId: String? = null,
        page: Int = 1,
        limit: Int = NeonApiClient.DEFAULT_PAGE_SIZE
    ): PaginatedResponseDto<SkinPackageDto>
    suspend fun fetchAllPackages(
        skinId: String? = null,
        pageSize: Int = NeonApiClient.DEFAULT_PAGE_SIZE
    ): PaginatedResult<SkinPackage>
    suspend fun authorizePackageDownloadUrl(pkg: SkinPackage, deviceId: String? = null): String
    suspend fun recordInstallationHistory(deviceId: String, payload: InstallationHistoryInsertDto): String?
}

class BackendNotConfiguredException(message: String) : IOException(message)
class BackendApiException(val statusCode: Int, message: String, val errorCode: String? = null) : IOException(message)

class NeonApiClient(
    private val okHttpClient: OkHttpClient,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    },
    private val baseUrlProvider: () -> String = { BackendConfig.baseUrl },
    private val configuredProvider: () -> Boolean = { BackendConfig.isConfigured }
) : CatalogueApiService {

    companion object {
        const val DEFAULT_PAGE_SIZE = 200
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }

    override fun isConfigured(): Boolean = configuredProvider()

    private fun requireConfigured() {
        BackendConfig.logDiagnosticsOnce()
        if (!configuredProvider()) {
            throw BackendNotConfiguredException(
                "Backend API URL is not configured (${BackendConfig.safeDiagnosticSummary()}). Set BACKEND_API_BASE_URL and rebuild."
            )
        }
    }

    private fun baseRequestBuilder(fullUrl: String, deviceId: String? = null): Request.Builder {
        val builder = Request.Builder()
            .url(fullUrl)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .cacheControl(CacheControl.FORCE_NETWORK)
        if (!deviceId.isNullOrBlank()) {
            builder.header("x-device-id", deviceId.trim())
        }
        return builder
    }

    private fun apiBaseUrl(): String = baseUrlProvider().trimEnd('/')

    override suspend fun checkHealth(): Boolean = withContext(Dispatchers.IO) {
        if (!configuredProvider()) return@withContext false
        val endpoint = "${apiBaseUrl()}/api/health"
        val request = baseRequestBuilder(endpoint).get().build()
        runCatching {
            okHttpClient.newCall(request).execute().use { response ->
                response.isSuccessful
            }
        }.getOrDefault(false)
    }

    override suspend fun fetchAppConfig(): AppBackendConfig = withContext(Dispatchers.IO) {
        BackendConfig.logDiagnosticsOnce()
        if (!configuredProvider()) {
            return@withContext AppBackendConfig(isConfigured = false)
        }
        val base = apiBaseUrl()
        val endpoint = "$base/api/settings"
        val request = baseRequestBuilder(endpoint).get().build()
        val body = executeForBody(request)
        val dto = json.decodeFromString(AppSettingsResponseDto.serializer(), body)

        val targetPackage = dto.resolveTargetGamePackage()
            ?.takeIf { it.isNotBlank() }
            ?: AppBackendConfig.TARGET_GAME_PACKAGE

        val maintenance = dto.resolveMaintenanceMode()
        val banners = dto.resolvePromotionalBanners().mapNotNull { bannerDto ->
            if (bannerDto.title.isBlank()) return@mapNotNull null
            val resolvedImage = resolveBannerImageUrl(bannerDto.imageUrl, base)
            PromoBanner(
                id = bannerDto.id.ifBlank { bannerDto.title },
                title = bannerDto.title,
                subtitle = bannerDto.subtitle,
                badge = bannerDto.badge,
                imageUrl = resolvedImage,
                targetHeroId = bannerDto.targetHeroId
            )
        }

        val updateBanner = dto.resolveUpdateBanner()?.let { ub ->
            AppUpdateBanner(
                enabled = ub.enabled,
                showInAndroid = ub.showInAndroid,
                imageUrl = BackendConfig.resolveHttpsAssetUrl(ub.imageUrl, base),
                title = ub.title.trim(),
                message = ub.message.trim(),
                actionLabel = ub.actionLabel.trim(),
                actionUrl = BackendConfig.sanitizeStrictHttpsUrl(ub.actionUrl)
            )
        }

        val rawAdMobDto = dto.resolveAdMobConfig()
        val resolvedProviderOverride = dto.resolveActiveProvider()
        val resolvedUnityOverride = dto.resolveUnityConfig()
        val resolvedAdMob = AdMobConfigResolver.resolve(
            dto = rawAdMobDto,
            source = AdMobConfigSource.REMOTE,
            activeProviderOverride = resolvedProviderOverride,
            unityConfigOverride = resolvedUnityOverride
        )
        val rawAdMobJson = if (resolvedAdMob.isConfigValid && rawAdMobDto != null) {
            val normalizedForCache = rawAdMobDto.copy(
                activeProvider = resolvedProviderOverride ?: rawAdMobDto.activeProvider,
                unityConfig = resolvedUnityOverride ?: rawAdMobDto.unityConfig
            )
            runCatching { json.encodeToString(AdMobConfigDto.serializer(), normalizedForCache) }.getOrNull()
        } else {
            null
        }

        AppBackendConfig(
            isConfigured = true,
            targetGamePackage = targetPackage,
            maintenanceEnabled = maintenance?.enabled == true,
            maintenanceMessage = maintenance?.message,
            banners = banners,
            updateBanner = updateBanner,
            adMobConfig = resolvedAdMob,
            rawAdMobConfigJson = rawAdMobJson
        )
    }

    override suspend fun fetchPublishedHeroes(
        page: Int,
        limit: Int
    ): PaginatedResponseDto<HeroDto> = withContext(Dispatchers.IO) {
        requireConfigured()
        val safePage = page.coerceAtLeast(1)
        val safeLimit = limit.coerceIn(1, 500)
        val endpoint = "${apiBaseUrl()}/api/heroes?page=$safePage&limit=$safeLimit&published=true"
        val request = baseRequestBuilder(endpoint).get().build()
        val body = executeForBody(request)
        json.decodeFromString(PaginatedResponseDto.serializer(HeroDto.serializer()), body)
    }

    override suspend fun fetchAllPublishedHeroes(pageSize: Int): PaginatedResult<Hero> =
        withContext(Dispatchers.IO) {
            requireConfigured()
            val safeLimit = pageSize.coerceIn(1, 500)
            val base = apiBaseUrl()
            paginateAll(
                label = "heroes",
                fetchPage = { page -> fetchPublishedHeroes(page = page, limit = safeLimit) },
                idOf = { it.id },
                mapItem = { it.toDomain(base) }
            )
        }

    override suspend fun fetchPublishedSkins(
        page: Int,
        limit: Int,
        heroId: String?
    ): PaginatedResponseDto<SkinDto> = withContext(Dispatchers.IO) {
        requireConfigured()
        val safePage = page.coerceAtLeast(1)
        val safeLimit = limit.coerceIn(1, 500)
        val heroFilter = heroId?.trim()?.takeIf { it.isNotEmpty() }?.let {
            "&hero_id=${URLEncoder.encode(it, Charsets.UTF_8.name())}"
        }.orEmpty()
        val endpoint = "${apiBaseUrl()}/api/skins?page=$safePage&limit=$safeLimit$heroFilter"
        val request = baseRequestBuilder(endpoint).get().build()
        val body = executeForBody(request)
        json.decodeFromString(PaginatedResponseDto.serializer(SkinDto.serializer()), body)
    }

    override suspend fun fetchAllPublishedSkins(
        pageSize: Int,
        heroId: String?
    ): PaginatedResult<Skin> = withContext(Dispatchers.IO) {
        requireConfigured()
        val safeLimit = pageSize.coerceIn(1, 500)
        val base = apiBaseUrl()
        paginateAll(
            label = "skins",
            fetchPage = { page -> fetchPublishedSkins(page = page, limit = safeLimit, heroId = heroId) },
            idOf = { it.id },
            mapItem = { it.toDomain(base) }
        )
    }

    override suspend fun fetchSkinsForHero(heroId: String): List<Skin> =
        fetchAllPublishedSkins(pageSize = DEFAULT_PAGE_SIZE, heroId = heroId).items

    override suspend fun fetchPackages(
        skinId: String?,
        page: Int,
        limit: Int
    ): PaginatedResponseDto<SkinPackageDto> = withContext(Dispatchers.IO) {
        requireConfigured()
        val safePage = page.coerceAtLeast(1)
        val safeLimit = limit.coerceIn(1, 500)
        val skinFilter = skinId?.trim()?.takeIf { it.isNotEmpty() }?.let {
            "&skin_id=${URLEncoder.encode(it, Charsets.UTF_8.name())}"
        }.orEmpty()
        val endpoint = "${apiBaseUrl()}/api/packages?publication_status=published&page=$safePage&limit=$safeLimit$skinFilter"
        val request = baseRequestBuilder(endpoint).get().build()
        val body = executeForBody(request)
        json.decodeFromString(PaginatedResponseDto.serializer(SkinPackageDto.serializer()), body)
    }

    override suspend fun fetchAllPackages(
        skinId: String?,
        pageSize: Int
    ): PaginatedResult<SkinPackage> = withContext(Dispatchers.IO) {
        requireConfigured()
        val safeLimit = pageSize.coerceIn(1, 500)
        paginateAll(
            label = "packages",
            fetchPage = { page -> fetchPackages(skinId = skinId, page = page, limit = safeLimit) },
            idOf = { it.id },
            mapItem = { it.toDomain() }
        )
    }

    /**
     * Fetches every page until `hasMore` / `has_more` is false with no arbitrary max catalogue size.
     * Guards only against genuine server stalls (empty page or zero newly discovered IDs while claiming more pages).
     */
    private suspend fun <Dto, Domain> paginateAll(
        label: String,
        fetchPage: suspend (page: Int) -> PaginatedResponseDto<Dto>,
        idOf: (Dto) -> String,
        mapItem: (Dto) -> Domain
    ): PaginatedResult<Domain> {
        val byId = LinkedHashMap<String, Domain>()
        var currentPage = 1
        var reportedTotal = 0
        var pagesFetched = 0
        var failedPages = 0
        var lastError: String? = null
        var isComplete = false

        while (true) {
            val response = try {
                fetchPage(currentPage)
            } catch (t: Throwable) {
                failedPages++
                lastError = t.message ?: "Failed loading $label page $currentPage."
                break
            }

            pagesFetched++
            if (response.pagination.total > 0) {
                reportedTotal = maxOf(reportedTotal, response.pagination.total)
            }

            val sizeBefore = byId.size
            for (dto in response.items) {
                byId[idOf(dto)] = mapItem(dto)
            }
            val newlyAdded = byId.size - sizeBefore
            val returnedCount = response.items.size
            val hasMore = response.pagination.resolveHasMore(
                currentPage = currentPage,
                returnedCount = returnedCount,
                loadedCount = byId.size
            )

            if (!hasMore) {
                isComplete = true
                break
            }
            if (newlyAdded == 0) {
                // Defensive stall guard if backend ignores page parameter and keeps repeating page 1
                failedPages++
                lastError = "Pagination stalled on $label page $currentPage (no new unique records returned)."
                break
            }
            currentPage++
        }

        return PaginatedResult(
            items = byId.values.toList(),
            total = maxOf(reportedTotal, byId.size),
            pagesFetched = pagesFetched,
            failedPages = failedPages,
            lastError = lastError,
            isComplete = isComplete
        )
    }

    override suspend fun authorizePackageDownloadUrl(
        pkg: SkinPackage,
        deviceId: String?
    ): String = withContext(Dispatchers.IO) {
        requireConfigured()
        if (!pkg.isInstallable) {
            throw BackendApiException(
                statusCode = 422,
                message = "Package is not verified and downloadable (${pkg.packageStatus.label}).",
                errorCode = "PACKAGE_NOT_DOWNLOADABLE"
            )
        }
        val base = apiBaseUrl()
        val encodedPkgId = URLEncoder.encode(pkg.id, Charsets.UTF_8.name())
        val endpoint = "$base/api/packages/$encodedPkgId/download"
        val payload = json.encodeToString(
            PackageDownloadRequestDto.serializer(),
            PackageDownloadRequestDto(skinId = pkg.skinId)
        )
        val request = baseRequestBuilder(endpoint, deviceId = deviceId)
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()

        okHttpClient.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            val parsed = runCatching {
                json.decodeFromString(SignedDownloadResponseDto.serializer(), raw)
            }.getOrNull()

            if (!response.isSuccessful) {
                throw BackendApiException(
                    statusCode = response.code,
                    message = parsed?.error ?: "Package download authorization failed (HTTP ${response.code}).",
                    errorCode = parsed?.code
                )
            }

            val rawUrl = parsed?.signedUrl?.trim().orEmpty()
            if (rawUrl.isEmpty()) {
                throw BackendApiException(
                    statusCode = response.code,
                    message = "Backend returned an empty download URL.",
                    errorCode = "EMPTY_DOWNLOAD_URL"
                )
            }
            normalizeDownloadUrl(rawUrl, base)
                ?: throw BackendApiException(
                    statusCode = 502,
                    message = "Backend returned an invalid or unsupported download URL.",
                    errorCode = "INVALID_DOWNLOAD_URL"
                )
        }
    }

    override suspend fun recordInstallationHistory(
        deviceId: String,
        payload: InstallationHistoryInsertDto
    ): String? = withContext(Dispatchers.IO) {
        if (!configuredProvider()) return@withContext null
        val endpoint = "${apiBaseUrl()}/api/history"
        val bodyJson = json.encodeToString(InstallationHistoryInsertDto.serializer(), payload)
        val request = baseRequestBuilder(endpoint, deviceId = deviceId)
            .post(bodyJson.toRequestBody(JSON_MEDIA))
            .build()

        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@withContext null
            val raw = response.body?.string().orEmpty()
            runCatching {
                json.decodeFromString(InstallationHistoryResponseDto.serializer(), raw).id
            }.getOrElse {
                runCatching {
                    json.decodeFromString(
                        ListSerializer(InstallationHistoryResponseDto.serializer()),
                        raw
                    ).firstOrNull()?.id
                }.getOrNull()
            }
        }
    }

    private fun resolveBannerImageUrl(rawUrl: String?, apiBaseUrl: String): String? {
        val cleaned = rawUrl?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        val lower = cleaned.lowercase()
        return when {
            lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("/api/") ->
                BackendConfig.resolveAssetUrl(cleaned, apiBaseUrl)
            lower.startsWith("javascript:") || lower.startsWith("data:") || lower.startsWith("file:") ->
                null
            else ->
                BackendConfig.assetByPathUrl("skin-artwork", cleaned, apiBaseUrl)
        }
    }

    private fun normalizeDownloadUrl(rawUrl: String, apiBaseUrl: String): String? {
        val lower = rawUrl.lowercase()
        if (lower.startsWith("javascript:") || lower.startsWith("data:") || lower.startsWith("file:")) {
            return null
        }
        if (lower.startsWith("https://") || lower.startsWith("http://")) {
            val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return null
            val host = uri.host?.lowercase().orEmpty()
            if (host.isEmpty() || host.endsWith(".supabase.co") || host.contains("supabase.in")) {
                return null
            }
            return rawUrl
        }
        if (rawUrl.startsWith("/api/")) {
            return "${apiBaseUrl.trimEnd('/')}$rawUrl"
        }
        return null
    }

    private fun executeForBody(request: Request): String {
        okHttpClient.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val parsedErr = runCatching {
                    json.decodeFromString(ApiErrorDto.serializer(), raw)
                }.getOrNull()
                throw BackendApiException(
                    statusCode = response.code,
                    message = parsedErr?.error
                        ?: "Backend request failed (HTTP ${response.code}): ${raw.take(220)}",
                    errorCode = parsedErr?.code
                )
            }
            return raw
        }
    }

    private fun HeroDto.toDomain(apiBaseUrl: String): Hero {
        val resolvedRoles = resolveRoleNames().mapNotNull { HeroRole.fromString(it) }.distinct()
        return Hero(
            id = id,
            slug = slug,
            name = name,
            title = title,
            roles = resolvedRoles,
            portraitUrl = BackendConfig.resolveAssetUrl(portraitUrl, apiBaseUrl),
            splashUrl = BackendConfig.resolveAssetUrl(splashUrl, apiBaseUrl),
            sortOrder = sortOrder
        )
    }

    private fun SkinDto.toDomain(apiBaseUrl: String): Skin {
        val primaryPkgDto = resolvePrimaryPackage()
        val domainPkg = primaryPkgDto
            ?.takeIf { it.isPackagePublished() }
            ?.toDomain()

        val resolvedHasPackage = hasPackage ?: (domainPkg != null || packages.isNotEmpty())
        val resolvedStatus = SkinPackageStatus.fromRaw(
            raw = packageStatus ?: domainPkg?.packageStatus?.raw,
            hasPackage = resolvedHasPackage
        )
        val pkgInstallable = domainPkg?.isInstallable == true
        val resolvedDownloadable = (downloadable ?: downloadAvailable ?: pkgInstallable) && pkgInstallable
        val resolvedHasInstallable = (hasInstallablePackage ?: pkgInstallable) && pkgInstallable

        return Skin(
            id = id,
            heroId = heroId,
            heroName = resolveHeroName(),
            name = name,
            rarity = rarity,
            artworkUrl = BackendConfig.resolveAssetUrl(artworkUrl, apiBaseUrl),
            isFeatured = isFeatured,
            installCount = installCount,
            isPublished = isPublished,
            createdAt = createdAt,
            activePackage = domainPkg,
            hasPackage = resolvedHasPackage,
            hasInstallablePackage = resolvedHasInstallable,
            downloadable = resolvedDownloadable,
            packageStatus = if (resolvedDownloadable) SkinPackageStatus.DOWNLOADABLE else resolvedStatus
        )
    }

    private fun SkinPackageDto.toDomain(): SkinPackage {
        val resolvedPubStatus = PublicationStatus.fromRaw(publicationStatus)
        val verified = isPackageStorageVerified()
        val confirmedDownloadable = isPackagePublished() && isVerifiedAndDownloadable()
        val resolvedPkgStatus = SkinPackageStatus.fromRaw(
            raw = packageStatus ?: if (confirmedDownloadable) "downloadable" else "unavailable",
            hasPackage = true
        )
        return SkinPackage(
            id = id,
            skinId = skinId,
            storagePath = storagePath,
            version = version,
            fileSize = fileSize,
            sha256Checksum = sha256Checksum,
            compatibilityStatus = CompatibilityStatus.fromRaw(compatibilityStatus),
            publicationStatus = resolvedPubStatus,
            gameVersion = gameVersion,
            releaseNotes = releaseNotes,
            createdAt = createdAt,
            bucketName = bucketName,
            storageProjectId = storageProjectId,
            verificationStatus = verificationStatus,
            storageVerified = verified,
            downloadAvailable = confirmedDownloadable,
            packageStatus = resolvedPkgStatus,
            lastError = lastError
        )
    }
}

fun buildSyncDiagnostics(
    heroesResult: PaginatedResult<Hero>,
    skinsResult: PaginatedResult<Skin>,
    packagesResult: PaginatedResult<SkinPackage>? = null
): CatalogueSyncDiagnostics = CatalogueSyncDiagnostics(
    totalRemoteHeroes = heroesResult.total,
    heroPagesFetched = heroesResult.pagesFetched,
    heroesLoaded = heroesResult.items.size,
    totalRemoteSkins = skinsResult.total,
    skinPagesFetched = skinsResult.pagesFetched,
    skinsLoaded = skinsResult.items.size,
    skinsWithPackages = skinsResult.items.count { it.hasPackage },
    skinsWithoutPackages = skinsResult.items.count { !it.hasPackage },
    skinsDownloadable = skinsResult.items.count { it.isAvailableToInstall },
    skinsPendingSync = skinsResult.items.count { it.packageStatus == SkinPackageStatus.PENDING_SYNC },
    skinsVerificationFailed = skinsResult.items.count { it.packageStatus == SkinPackageStatus.VERIFICATION_FAILED },
    totalRemotePackages = packagesResult?.total ?: 0,
    packagePagesFetched = packagesResult?.pagesFetched ?: 0,
    packagesLoaded = packagesResult?.items?.size ?: 0,
    failedPages = heroesResult.failedPages + skinsResult.failedPages + (packagesResult?.failedPages ?: 0),
    lastError = skinsResult.lastError ?: heroesResult.lastError ?: packagesResult?.lastError,
    isComplete = heroesResult.isComplete && skinsResult.isComplete && (packagesResult?.isComplete ?: true)
)
