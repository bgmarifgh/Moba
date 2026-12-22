package com.example

import com.example.core.model.CompatibilityStatus
import com.example.core.model.PublicationStatus
import com.example.core.model.SkinPackage
import com.example.core.model.SkinPackageStatus
import com.example.data.remote.BackendApiException
import com.example.data.remote.BackendConfig
import com.example.data.remote.InstallationHistoryInsertDto
import com.example.data.remote.NeonApiClient
import com.example.data.remote.buildSyncDiagnostics
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class PackageVisibilityUnitTest {

    private val apiBase = "https://bgminject.ai.studio"
    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun buildClient(handler: (Request) -> Response): NeonApiClient {
        val okHttp = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()
        return NeonApiClient(
            okHttpClient = okHttp,
            baseUrlProvider = { apiBase },
            configuredProvider = { true }
        )
    }

    private fun jsonResponse(request: Request, code: Int, body: String): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody(jsonMedia))
            .build()
    }

    @Test
    fun `production skin shape parses hero roles nested packages and all four package statuses`() = runBlocking {
        var downloadRequestBody = ""
        var receivedDeviceId: String? = null
        val client = buildClient { request ->
            val url = request.url
            when (url.encodedPath) {
                "/api/skins" -> jsonResponse(
                    request,
                    200,
                    """
                    {
                      "ok": true,
                      "items": [
                        {
                          "id": "skin-downloadable",
                          "hero_id": "hero-angela",
                          "name": "Summer Vibes",
                          "rarity": "Special",
                          "artwork_url": "/api/assets/by-path?path=skin-artwork%2Fsummer.jpg",
                          "is_featured": true,
                          "install_count": 0,
                          "is_published": false,
                          "created_at": "2026-12-16T09:23:14Z",
                          "hero": { "id": "hero-angela", "slug": "angela", "name": "Angela", "roles": ["Support"] },
                          "has_package": true,
                          "has_installable_package": true,
                          "downloadable": true,
                          "package_status": "downloadable",
                          "packages": [
                            {
                              "id": "pkg-dl-1",
                              "skin_id": "skin-downloadable",
                              "storage_path": "support/angela/summer.zip",
                              "version": "1.0.0",
                              "file_size": 3193459,
                              "sha256_checksum": "$shaA",
                              "compatibility_status": "compatible",
                              "publication_status": "published",
                              "storage_verified": true,
                              "downloadable": true,
                              "package_status": "downloadable",
                              "bucket_name": "moba-packages-3",
                              "storage_project_id": "tiny-cake-14663311"
                            }
                          ]
                        },
                        {
                          "id": "skin-pending",
                          "hero_id": "hero-lesley",
                          "name": "Stellar Brilliance",
                          "rarity": "Legend",
                          "is_published": true,
                          "created_at": "2026-12-16T09:23:14Z",
                          "hero": { "id": "hero-lesley", "slug": "lesley", "name": "Lesley", "roles": ["Marksman"] },
                          "has_package": true,
                          "has_installable_package": false,
                          "downloadable": false,
                          "package_status": "pending_sync",
                          "packages": [
                            {
                              "id": "pkg-pending-1",
                              "skin_id": "skin-pending",
                              "storage_path": "marksman/lesley/stellar.zip",
                              "version": "1.0.0",
                              "file_size": 36237436,
                              "sha256_checksum": "$shaB",
                              "compatibility_status": "compatible",
                              "publication_status": "published",
                              "storage_verified": false,
                              "downloadable": false,
                              "package_status": "pending_sync"
                            }
                          ]
                        },
                        {
                          "id": "skin-failed",
                          "hero_id": "hero-gusion",
                          "name": "Psion of Tomorrow",
                          "rarity": "Legend",
                          "is_published": true,
                          "created_at": "2026-12-16T09:23:14Z",
                          "hero": { "id": "hero-gusion", "slug": "gusion", "name": "Gusion", "roles": ["Assassin"] },
                          "has_package": true,
                          "has_installable_package": false,
                          "downloadable": false,
                          "package_status": "verification_failed",
                          "packages": [
                            {
                              "id": "pkg-failed-1",
                              "skin_id": "skin-failed",
                              "storage_path": "assassin/gusion/psion.zip",
                              "version": "1.0.0",
                              "file_size": 10570013,
                              "sha256_checksum": "$shaB",
                              "compatibility_status": "compatible",
                              "publication_status": "published",
                              "storage_verified": false,
                              "downloadable": false,
                              "package_status": "verification_failed",
                              "last_error": "Checksum mismatch in object store"
                            }
                          ]
                        },
                        {
                          "id": "skin-none",
                          "hero_id": "hero-aamon",
                          "name": "Soul Vessel",
                          "rarity": "Standard",
                          "is_published": true,
                          "created_at": "2026-12-13T11:50:06Z",
                          "hero": { "id": "hero-aamon", "slug": "aamon", "name": "Aamon", "roles": ["Assassin"] },
                          "has_package": false,
                          "has_installable_package": false,
                          "downloadable": false,
                          "package_status": "no_package",
                          "packages": []
                        }
                      ],
                      "pagination": { "page": 1, "limit": 200, "total": 4, "totalPages": 1, "hasMore": false }
                    }
                    """.trimIndent()
                )
                "/api/packages/pkg-dl-1/download" -> {
                    assertEquals("POST", request.method)
                    receivedDeviceId = request.header("x-device-id")
                    val buffer = Buffer()
                    request.body?.writeTo(buffer)
                    downloadRequestBody = buffer.readUtf8()
                    jsonResponse(
                        request,
                        200,
                        """{"signed_url":"https://s3.neon.storage.example/moba-packages-3/summer.zip?X-Amz-Signature=ok","expires_in":300,"bucket_name":"moba-packages-3","supports_range":true}"""
                    )
                }
                else -> jsonResponse(request, 404, "{}")
            }
        }

        val result = client.fetchAllPublishedSkins()
        assertTrue(result.isComplete)
        assertEquals(4, result.items.size)

        val dl = result.items.first { it.id == "skin-downloadable" }
        assertEquals("Angela", dl.heroName)
        assertEquals("$apiBase/api/assets/by-path?path=skin-artwork%2Fsummer.jpg", dl.artworkUrl)
        assertFalse("Linked skin.isPublished must remain false unchanged", dl.isPublished)
        assertTrue(dl.hasPackage)
        assertTrue(dl.hasInstallablePackage)
        assertTrue(dl.downloadable)
        assertTrue(dl.isAvailableToInstall)
        assertEquals(SkinPackageStatus.DOWNLOADABLE, dl.packageStatus)
        assertEquals(3193459L, dl.activePackage?.fileSize)
        assertEquals("moba-packages-3", dl.activePackage?.bucketName)

        val pending = result.items.first { it.id == "skin-pending" }
        assertTrue("pending_sync must keep hasPackage=true", pending.hasPackage)
        assertNotNull("pending_sync must preserve package metadata", pending.activePackage)
        assertFalse(pending.isAvailableToInstall)
        assertEquals(SkinPackageStatus.PENDING_SYNC, pending.packageStatus)
        assertEquals(36237436L, pending.activePackage?.fileSize)

        val failed = result.items.first { it.id == "skin-failed" }
        assertTrue("verification_failed must keep hasPackage=true", failed.hasPackage)
        assertNotNull("verification_failed must preserve package metadata", failed.activePackage)
        assertFalse(failed.isAvailableToInstall)
        assertEquals(SkinPackageStatus.VERIFICATION_FAILED, failed.packageStatus)
        assertEquals("Checksum mismatch in object store", failed.activePackage?.lastError)

        val none = result.items.first { it.id == "skin-none" }
        assertFalse(none.hasPackage)
        assertNull(none.activePackage)
        assertFalse(none.isAvailableToInstall)
        assertEquals(SkinPackageStatus.NO_PACKAGE, none.packageStatus)

        val signedUrl = client.authorizePackageDownloadUrl(dl.activePackage!!, deviceId = "dev-99")
        assertEquals("dev-99", receivedDeviceId)
        assertTrue(downloadRequestBody.contains("skin-downloadable"))
        assertTrue(signedUrl.contains("summer.zip"))

        var rejectedCode = 0
        try {
            client.authorizePackageDownloadUrl(pending.activePackage!!, deviceId = "dev-99")
        } catch (e: BackendApiException) {
            rejectedCode = e.statusCode
        }
        assertEquals(422, rejectedCode)
    }

    @Test
    fun `full page pagination fetches all 1251 skins 134 heroes and 858 packages matching production counts`() = runBlocking {
        val totalHeroes = 134
        val totalSkins = 1251
        val totalPackages = 858
        val pageSize = 200

        val client = buildClient { request ->
            val url = request.url
            val page = url.queryParameter("page")?.toIntOrNull() ?: 1
            val limit = url.queryParameter("limit")?.toIntOrNull() ?: pageSize
            val start = (page - 1) * limit
            when (url.encodedPath) {
                "/api/heroes" -> {
                    val end = minOf(start + limit, totalHeroes)
                    val items = (start until end).joinToString(",") { idx ->
                        """{"id":"hero-$idx","slug":"hero-$idx","name":"Hero $idx","roles":["Fighter"],"portrait_url":"/api/assets/by-path?path=hero-$idx.webp"}"""
                    }
                    val totalPages = (totalHeroes + limit - 1) / limit
                    val hasMore = end < totalHeroes
                    jsonResponse(
                        request,
                        200,
                        """{"ok":true,"items":[$items],"pagination":{"page":$page,"limit":$limit,"total":$totalHeroes,"totalPages":$totalPages,"hasMore":$hasMore}}"""
                    )
                }
                "/api/skins" -> {
                    val end = minOf(start + limit, totalSkins)
                    val items = (start until end).joinToString(",") { idx ->
                        val status = when {
                            idx < 576 -> "downloadable"
                            idx < 576 + 280 -> "pending_sync"
                            idx < 576 + 280 + 1 -> "verification_failed"
                            else -> "no_package"
                        }
                        val hasPkg = status != "no_package"
                        val dl = status == "downloadable"
                        val pkgArr = if (hasPkg) {
                            """[{"id":"pkg-$idx","skin_id":"skin-$idx","storage_path":"skins/$idx.zip","version":"1.0.0","file_size":1024,"sha256_checksum":"$shaA","compatibility_status":"compatible","publication_status":"published","storage_verified":$dl,"downloadable":$dl,"package_status":"$status"}]"""
                        } else {
                            "[]"
                        }
                        """{"id":"skin-$idx","hero_id":"hero-${idx % totalHeroes}","name":"Skin $idx","rarity":"Epic","is_published":true,"created_at":"2026-12-01T00:00:00Z","hero":{"id":"hero-${idx % totalHeroes}","slug":"hero-${idx % totalHeroes}","name":"Hero ${idx % totalHeroes}","roles":["Fighter"]},"has_package":$hasPkg,"has_installable_package":$dl,"downloadable":$dl,"package_status":"$status","packages":$pkgArr}"""
                    }
                    val totalPages = (totalSkins + limit - 1) / limit
                    val hasMore = end < totalSkins
                    jsonResponse(
                        request,
                        200,
                        """{"ok":true,"items":[$items],"pagination":{"page":$page,"limit":$limit,"total":$totalSkins,"totalPages":$totalPages,"hasMore":$hasMore}}"""
                    )
                }
                "/api/packages" -> {
                    val end = minOf(start + limit, totalPackages)
                    val items = (start until end).joinToString(",") { idx ->
                        val dl = idx < 577
                        val status = if (dl) "downloadable" else if (idx < 857) "pending_sync" else "verification_failed"
                        """{"id":"pkg-$idx","skin_id":"skin-$idx","storage_path":"skins/$idx.zip","version":"1.0.0","file_size":2048,"sha256_checksum":"$shaA","compatibility_status":"compatible","publication_status":"published","storage_verified":$dl,"downloadable":$dl,"package_status":"$status"}"""
                    }
                    val totalPages = (totalPackages + limit - 1) / limit
                    val hasMore = end < totalPackages
                    jsonResponse(
                        request,
                        200,
                        """{"ok":true,"items":[$items],"pagination":{"page":$page,"limit":$limit,"total":$totalPackages,"totalPages":$totalPages,"hasMore":$hasMore}}"""
                    )
                }
                else -> jsonResponse(request, 404, "{}")
            }
        }

        val heroesResult = client.fetchAllPublishedHeroes(pageSize = pageSize)
        val skinsResult = client.fetchAllPublishedSkins(pageSize = pageSize)
        val packagesResult = client.fetchAllPackages(pageSize = pageSize)
        val diag = buildSyncDiagnostics(heroesResult, skinsResult, packagesResult)

        assertTrue(diag.isComplete)
        assertEquals(0, diag.failedPages)
        assertEquals(134, diag.heroesLoaded)
        assertEquals(1, diag.heroPagesFetched)
        assertEquals(1251, diag.skinsLoaded)
        assertEquals(7, diag.skinPagesFetched)
        assertEquals(576, diag.skinsDownloadable)
        assertEquals(280, diag.skinsPendingSync)
        assertEquals(1, diag.skinsVerificationFailed)
        assertEquals(394, diag.skinsWithoutPackages)
        assertEquals(858, diag.packagesLoaded)
        assertEquals(5, diag.packagePagesFetched)
        assertEquals(1251, skinsResult.items.map { it.id }.toSet().size)
    }

    @Test
    fun `partial page failure marks result incomplete and stall guard stops repeated pages`() = runBlocking {
        val partialClient = buildClient { request ->
            val page = request.url.queryParameter("page")?.toIntOrNull() ?: 1
            if (page == 1) {
                jsonResponse(
                    request,
                    200,
                    """{"items":[{"id":"skin-1","hero_id":"h1","name":"Skin 1","is_published":true,"created_at":"2026-12-01T00:00:00Z"}],"pagination":{"page":1,"limit":200,"total":400,"totalPages":2,"has_more":true,"next_offset":200}}"""
                )
            } else {
                jsonResponse(request, 503, """{"error":"Neon pool temporarily unavailable","code":"DB_UNAVAILABLE"}""")
            }
        }
        val partial = partialClient.fetchAllPublishedSkins(pageSize = 200)
        assertFalse(partial.isComplete)
        assertEquals(1, partial.pagesFetched)
        assertEquals(1, partial.failedPages)
        assertEquals(1, partial.items.size)
        assertTrue(partial.lastError?.contains("Neon pool") == true)

        val stalledClient = buildClient { request ->
            jsonResponse(
                request,
                200,
                """{"items":[{"id":"dup-1","hero_id":"h1","name":"Dup","is_published":true,"created_at":"2026-12-01T00:00:00Z"}],"pagination":{"page":1,"limit":200,"total":400,"hasMore":true}}"""
            )
        }
        val stalled = stalledClient.fetchAllPublishedSkins(pageSize = 200)
        assertFalse(stalled.isComplete)
        assertEquals(2, stalled.pagesFetched)
        assertEquals(1, stalled.failedPages)
        assertTrue(stalled.lastError?.contains("stalled") == true)
    }

    @Test
    fun `settings wrapper downloads history health and url safety work accurately`() = runBlocking {
        var historyDeviceHeader: String? = null
        var historyBody = ""
        val client = buildClient { request ->
            when (request.url.encodedPath) {
                "/api/health" -> jsonResponse(request, 200, """{"ok":true}""")
                "/api/settings" -> jsonResponse(
                    request,
                    200,
                    """{"ok":true,"settings":{"target_game_package":"com.mobiin.gp","maintenance_mode":{"enabled":true,"message":"Planned window"},"promotional_banners":[{"id":"b1","title":"New Season","subtitle":"Latest skins","image_url":"banners/s1.jpg"}]}}"""
                )
                "/api/history" -> {
                    historyDeviceHeader = request.header("x-device-id")
                    val buffer = Buffer()
                    request.body?.writeTo(buffer)
                    historyBody = buffer.readUtf8()
                    jsonResponse(request, 201, """{"id":"hist-999","installed_at":"2026-12-22T00:00:00Z"}""")
                }
                else -> jsonResponse(request, 404, "{}")
            }
        }

        assertTrue(client.checkHealth())
        val cfg = client.fetchAppConfig()
        assertEquals("com.mobiin.gp", cfg.targetGamePackage)
        assertTrue(cfg.maintenanceEnabled)
        assertEquals("Planned window", cfg.maintenanceMessage)
        assertEquals(1, cfg.banners.size)
        assertEquals(
            "$apiBase/api/assets/by-path?bucket=skin-artwork&path=banners%2Fs1.jpg",
            cfg.banners.first().imageUrl
        )

        val insertedId = client.recordInstallationHistory(
            deviceId = "dev-abc",
            payload = InstallationHistoryInsertDto(
                deviceId = "dev-abc",
                heroId = "hero-1",
                skinId = "skin-1",
                packageId = "pkg-1",
                packageVersion = "1.2.3",
                result = "success"
            )
        )
        assertEquals("hist-999", insertedId)
        assertEquals("dev-abc", historyDeviceHeader)
        assertTrue(historyBody.contains("\"package_version\":\"1.2.3\""))

        // Download URL & asset URL security checks
        val validPkg = SkinPackage(
            id = "pkg-1",
            skinId = "skin-1",
            storagePath = "fighter/chou/pack.zip",
            version = "1.0.0",
            fileSize = 1024L,
            sha256Checksum = shaA,
            compatibilityStatus = CompatibilityStatus.COMPATIBLE,
            publicationStatus = PublicationStatus.PUBLISHED,
            storageVerified = true,
            downloadAvailable = true
        )
        val supabaseRejectClient = buildClient { request ->
            jsonResponse(request, 200, """{"signed_url":"https://legacy-project.supabase.co/storage/v1/object/sign/moba-skins/pack.zip?token=1"}""")
        }
        var rejectedCode = 0
        try {
            supabaseRejectClient.authorizePackageDownloadUrl(validPkg, "dev-1")
        } catch (e: BackendApiException) {
            rejectedCode = e.statusCode
        }
        assertEquals(502, rejectedCode)

        assertNull(BackendConfig.resolveAssetUrl("https://abc.supabase.co/storage/v1/object/public/a/b.png", apiBase))
        assertNull(BackendConfig.resolveAssetUrl("javascript:alert(1)", apiBase))
        assertNull(BackendConfig.assetByPathUrl("skin-artwork", "../secret.png", apiBase))
    }

    @Test
    fun `live production api verification via NeonApiClient`() = runBlocking {
        val enabled = System.getProperty("verifyLiveApi") == "true" || System.getenv("VERIFY_LIVE_API") == "true"
        assumeTrue("Run with VERIFY_LIVE_API=true to query live production", enabled)
        val okHttp = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
        val liveClient = NeonApiClient(
            okHttpClient = okHttp,
            baseUrlProvider = { "https://bgminject.ai.studio" },
            configuredProvider = { true }
        )

        assertTrue("Production /api/health must respond OK", liveClient.checkHealth())
        val cfg = liveClient.fetchAppConfig()
        assertTrue(cfg.isConfigured)

        val heroes = liveClient.fetchAllPublishedHeroes()
        val skins = liveClient.fetchAllPublishedSkins()
        val packages = liveClient.fetchAllPackages()
        val diag = buildSyncDiagnostics(heroes, skins, packages)

        println(
            "LIVE_VERIFY_SUMMARY: complete=${diag.isComplete} failedPages=${diag.failedPages} " +
                "heroes=${diag.heroesLoaded}/${diag.totalRemoteHeroes} (pages=${diag.heroPagesFetched}) " +
                "skins=${diag.skinsLoaded}/${diag.totalRemoteSkins} (pages=${diag.skinPagesFetched}) " +
                "downloadable=${diag.skinsDownloadable} pendingSync=${diag.skinsPendingSync} " +
                "verificationFailed=${diag.skinsVerificationFailed} noPackage=${diag.skinsWithoutPackages} " +
                "packages=${diag.packagesLoaded}/${diag.totalRemotePackages} (pages=${diag.packagePagesFetched}) " +
                "heroRolesSample=${heroes.items.take(2).map { it.name + ":" + it.roles.map { r -> r.label } }} " +
                "downloadableSample=${skins.items.firstOrNull { it.isAvailableToInstall }?.let { "${it.name}(${it.heroName}) size=${it.activePackage?.fileSize}" }}"
        )

        assertTrue("Sync must complete with zero failed pages", diag.isComplete && diag.failedPages == 0)
        assertEquals(134, diag.heroesLoaded)
        assertEquals(1251, diag.skinsLoaded)
        assertEquals(1251, skins.items.map { it.id }.toSet().size)
        assertEquals(576, diag.skinsDownloadable)
        assertEquals(280, diag.skinsPendingSync)
        assertEquals(1, diag.skinsVerificationFailed)
        assertEquals(394, diag.skinsWithoutPackages)
        assertEquals(858, diag.packagesLoaded)
        assertTrue("Hero roles must deserialize properly", heroes.items.all { it.roles.isNotEmpty() })
        assertTrue("All downloadable skins must have valid heroName and package metadata", skins.items.filter { it.isAvailableToInstall }.all { it.heroName.isNotBlank() && it.activePackage != null && it.activePackage!!.fileSize > 0L })
        assertTrue("All pending_sync skins must keep hasPackage=true and remain non-installable", skins.items.filter { it.packageStatus == SkinPackageStatus.PENDING_SYNC }.all { it.hasPackage && !it.isAvailableToInstall && it.activePackage != null })
        assertTrue("All verification_failed skins must keep hasPackage=true and remain non-installable", skins.items.filter { it.packageStatus == SkinPackageStatus.VERIFICATION_FAILED }.all { it.hasPackage && !it.isAvailableToInstall && it.activePackage != null })
        assertTrue("All no_package skins must have hasPackage=false and no activePackage", skins.items.filter { it.packageStatus == SkinPackageStatus.NO_PACKAGE }.all { !it.hasPackage && !it.isAvailableToInstall && it.activePackage == null })
    }
}
