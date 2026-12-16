package com.example

import com.example.core.model.CompatibilityStatus
import com.example.core.model.PublicationStatus
import com.example.core.model.Skin
import com.example.core.model.SkinPackage
import com.example.data.remote.SupabaseApiClient
import com.example.data.remote.SupabaseApiException
import com.example.ui.CatalogueUiState
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PackageVisibilityUnitTest {

    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun buildClient(handler: (Request) -> Response): SupabaseApiClient {
        val okHttp = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()
        return SupabaseApiClient(
            okHttpClient = okHttp,
            baseUrlProvider = { "https://demo-project.supabase.co" },
            anonKeyProvider = { "anon-test-key" },
            configuredProvider = { true },
            publicAssetUrlProvider = { bucket, path ->
                path?.takeIf { it.isNotBlank() }?.let {
                    "https://demo-project.supabase.co/storage/v1/object/public/$bucket/${it.trimStart('/')}"
                }
            }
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
    fun `published package with unpublished skin is visible preserves skin isPublished false and downloads`() = runBlocking {
        var requestedUrl = ""
        var edgeRequestBody = ""
        val client = buildClient { request ->
            val url = request.url.toString()
            when {
                url.contains("/rest/v1/skin_packages") -> {
                    requestedUrl = url
                    assertEquals("no-cache", request.header("Cache-Control"))
                    jsonResponse(
                        request,
                        200,
                        """
                        [
                          {
                            "id": "11111111-1111-4111-8111-111111111111",
                            "skin_id": "22222222-2222-4222-8222-222222222222",
                            "storage_path": "assassin/gusion/shadow-eclipse.zip",
                            "version": "1.4.0",
                            "file_size": 12582912,
                            "sha256_checksum": "$shaA",
                            "compatibility_status": "compatible",
                            "publication_status": "published",
                            "game_version": "1.9.42",
                            "release_notes": "Initial package release",
                            "created_at": "2026-12-16T02:00:00Z",
                            "skins": {
                              "id": "22222222-2222-4222-8222-222222222222",
                              "hero_id": "33333333-3333-4333-8333-333333333333",
                              "name": "Shadow Eclipse",
                              "rarity": "Legend",
                              "artwork_path": "gusion/shadow-eclipse.jpg",
                              "is_featured": true,
                              "install_count": 42,
                              "is_published": false,
                              "created_at": "2026-10-01T00:00:00Z",
                              "heroes": {
                                "name": "Gusion",
                                "is_published": true
                              }
                            }
                          }
                        ]
                        """.trimIndent()
                    )
                }
                url.contains("/functions/v1/get-skin-download-url") -> {
                    val buffer = okio.Buffer()
                    request.body?.writeTo(buffer)
                    edgeRequestBody = buffer.readUtf8()
                    jsonResponse(
                        request,
                        200,
                        """
                        {
                          "signed_url": "https://demo-project.supabase.co/storage/v1/object/sign/moba-skins/assassin/gusion/shadow-eclipse.zip?token=ok",
                          "expires_in": 300,
                          "package_id": "11111111-1111-4111-8111-111111111111",
                          "version": "1.4.0",
                          "file_size": 12582912,
                          "sha256_checksum": "$shaA"
                        }
                        """.trimIndent()
                    )
                }
                else -> jsonResponse(request, 404, "{}")
            }
        }

        val skins = client.fetchPublishedSkins()
        assertTrue("Query must target /rest/v1/skin_packages", requestedUrl.contains("/rest/v1/skin_packages"))
        assertFalse("Query must not filter skins.is_published=eq.true", requestedUrl.contains("skins.is_published=eq.true"))
        assertEquals(1, skins.size)

        val skin = skins.first()
        assertEquals("Shadow Eclipse", skin.name)
        assertEquals("Gusion", skin.heroName)
        assertEquals("Legend", skin.rarity)
        assertTrue(skin.artworkUrl?.endsWith("gusion/shadow-eclipse.jpg") == true)
        assertFalse("Linked skin.isPublished must remain false unchanged", skin.isPublished)
        assertTrue("Published package on unpublished skin must be installable", skin.isAvailableToInstall)
        assertNotNull(skin.activePackage)
        assertEquals(PublicationStatus.PUBLISHED, skin.activePackage?.publicationStatus)

        val heroSkins = client.fetchSkinsForHero("33333333-3333-4333-8333-333333333333")
        assertEquals(1, heroSkins.size)
        assertEquals("11111111-1111-4111-8111-111111111111", heroSkins.first().activePackage?.id)

        val signedUrl = client.authorizePackageDownloadUrl(skin.activePackage!!)
        assertTrue(edgeRequestBody.contains("11111111-1111-4111-8111-111111111111"))
        assertEquals(
            "https://demo-project.supabase.co/storage/v1/object/sign/moba-skins/assassin/gusion/shadow-eclipse.zip?token=ok",
            signedUrl
        )
    }

    @Test
    fun `published package with published skin is visible and downloadable`() = runBlocking {
        val client = buildClient { request ->
            if (request.url.toString().contains("/rest/v1/skin_packages")) {
                jsonResponse(
                    request,
                    200,
                    """
                    [
                      {
                        "id": "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                        "skin_id": "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                        "storage_path": "mage/kagura/water-lily.zip",
                        "version": "2.0.0",
                        "file_size": 8388608,
                        "sha256_checksum": "$shaA",
                        "compatibility_status": "compatible",
                        "publication_status": "published",
                        "created_at": "2026-12-15T12:00:00Z",
                        "skins": {
                          "id": "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                          "hero_id": "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
                          "name": "Water Lily",
                          "rarity": "Collector",
                          "artwork_path": "kagura/water-lily.jpg",
                          "is_featured": false,
                          "install_count": 100,
                          "is_published": true,
                          "created_at": "2026-12-15T12:00:00Z",
                          "heroes": {
                            "name": "Kagura",
                            "is_published": true
                          }
                        }
                      }
                    ]
                    """.trimIndent()
                )
            } else {
                jsonResponse(
                    request,
                    200,
                    """{"signed_url":"https://demo-project.supabase.co/storage/v1/object/sign/moba-skins/mage/kagura/water-lily.zip?token=1"}"""
                )
            }
        }

        val skins = client.fetchPublishedSkins()
        assertEquals(1, skins.size)
        assertTrue(skins.first().isPublished)
        assertTrue(skins.first().isAvailableToInstall)

        val url = client.authorizePackageDownloadUrl(skins.first().activePackage!!)
        assertTrue(url.contains("water-lily.zip"))
    }

    @Test
    fun `unpublished package with published skin is hidden and rejected`() = runBlocking {
        val client = buildClient { request ->
            val url = request.url.toString()
            if (url.contains("/rest/v1/skin_packages")) {
                jsonResponse(
                    request,
                    200,
                    """
                    [
                      {
                        "id": "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
                        "skin_id": "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
                        "storage_path": "tank/tigreal/draft-pack.zip",
                        "version": "1.0.0",
                        "file_size": 4096,
                        "sha256_checksum": "$shaA",
                        "compatibility_status": "compatible",
                        "publication_status": "draft",
                        "is_published": false,
                        "created_at": "2026-12-15T12:00:00Z",
                        "skins": {
                          "id": "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
                          "hero_id": "ffffffff-ffff-4fff-8fff-ffffffffffff",
                          "name": "Lightborn Defender",
                          "rarity": "Epic",
                          "artwork_path": "tigreal/lightborn.jpg",
                          "is_featured": true,
                          "install_count": 10,
                          "is_published": true,
                          "created_at": "2026-12-15T12:00:00Z",
                          "heroes": {
                            "name": "Tigreal",
                            "is_published": true
                          }
                        }
                      }
                    ]
                    """.trimIndent()
                )
            } else {
                jsonResponse(request, 403, """{"error":"This package is not published (status: draft)."}""")
            }
        }

        val skins = client.fetchPublishedSkins()
        assertTrue("Unpublished package must remain hidden even when linked skin is published", skins.isEmpty())

        val unpublishedPkg = SkinPackage(
            id = "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
            skinId = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
            storagePath = "tank/tigreal/draft-pack.zip",
            version = "1.0.0",
            fileSize = 4096L,
            sha256Checksum = shaA,
            compatibilityStatus = CompatibilityStatus.COMPATIBLE,
            publicationStatus = PublicationStatus.DRAFT
        )
        val publishedSkinWithDraftPkg = Skin(
            id = unpublishedPkg.skinId,
            heroId = "ffffffff-ffff-4fff-8fff-ffffffffffff",
            heroName = "Tigreal",
            name = "Lightborn Defender",
            rarity = "Epic",
            artworkUrl = null,
            isFeatured = true,
            installCount = 10L,
            isPublished = true,
            createdAt = "2026-12-15T12:00:00Z",
            activePackage = unpublishedPkg
        )
        assertFalse(publishedSkinWithDraftPkg.isAvailableToInstall)

        var rejectedStatus = 0
        try {
            client.authorizePackageDownloadUrl(unpublishedPkg)
        } catch (e: SupabaseApiException) {
            rejectedStatus = e.statusCode
        }
        assertEquals(403, rejectedStatus)
    }

    @Test
    fun `unpublished package with unpublished skin is hidden`() = runBlocking {
        val client = buildClient { request ->
            jsonResponse(
                request,
                200,
                """
                [
                  {
                    "id": "99999999-9999-4999-8999-999999999999",
                    "skin_id": "88888888-8888-4888-8888-888888888888",
                    "storage_path": "fighter/chou/secret-draft.zip",
                    "version": "0.9.0",
                    "file_size": 2048,
                    "sha256_checksum": "$shaA",
                    "compatibility_status": "compatible",
                    "publication_status": "draft",
                    "is_published": false,
                    "created_at": "2026-12-15T12:00:00Z",
                    "skins": {
                      "id": "88888888-8888-4888-8888-888888888888",
                      "hero_id": "77777777-7777-4777-8777-777777777777",
                      "name": "Hidden Draft Skin",
                      "rarity": "Special",
                      "is_published": false,
                      "created_at": "2026-12-15T12:00:00Z",
                      "heroes": {
                        "name": "Chou",
                        "is_published": true
                      }
                    }
                  }
                ]
                """.trimIndent()
            )
        }

        val skins = client.fetchPublishedSkins()
        assertTrue(skins.isEmpty())
    }

    @Test
    fun `manually uploaded and auto imported published packages with unpublished skins follow identical rules`() = runBlocking {
        val client = buildClient { request ->
            jsonResponse(
                request,
                200,
                """
                [
                  {
                    "id": "10000000-0000-4000-8000-000000000001",
                    "skin_id": "20000000-0000-4000-8000-000000000001",
                    "storage_path": "manual-uploads/hayabusa-custom-v3.zip",
                    "version": "3.0.0",
                    "file_size": 9437184,
                    "sha256_checksum": "$shaA",
                    "compatibility_status": "compatible",
                    "publication_status": "draft",
                    "is_published": true,
                    "created_at": "2026-12-16T01:00:00Z",
                    "skins": {
                      "id": "20000000-0000-4000-8000-000000000001",
                      "hero_id": "30000000-0000-4000-8000-000000000001",
                      "name": "Shura Manual",
                      "rarity": "Limited",
                      "artwork_path": "manual/shura.jpg",
                      "is_published": false,
                      "created_at": "2026-08-01T00:00:00Z",
                      "heroes": { "name": "Hayabusa", "is_published": true }
                    }
                  },
                  {
                    "id": "10000000-0000-4000-8000-000000000002",
                    "skin_id": "20000000-0000-4000-8000-000000000002",
                    "storage_path": "auto-import/ling/serene-plume.zip",
                    "version": "1.1.0",
                    "file_size": 7340032,
                    "sha256_checksum": "$shaB",
                    "compatibility_status": "compatible",
                    "publication_status": "published",
                    "created_at": "2026-12-16T00:30:00Z",
                    "skins": {
                      "id": "20000000-0000-4000-8000-000000000002",
                      "hero_id": "30000000-0000-4000-8000-000000000002",
                      "name": "Serene Plume",
                      "rarity": "Collector",
                      "artwork_path": "ling/serene.jpg",
                      "is_published": false,
                      "created_at": "2026-07-01T00:00:00Z",
                      "heroes": { "name": "Ling", "is_published": true }
                    }
                  }
                ]
                """.trimIndent()
            )
        }

        val skins = client.fetchPublishedSkins()
        assertEquals(2, skins.size)
        assertTrue(skins.all { !it.isPublished && it.isAvailableToInstall })
        assertEquals("manual-uploads/hayabusa-custom-v3.zip", skins[0].activePackage?.storagePath)
        assertEquals("auto-import/ling/serene-plume.zip", skins[1].activePackage?.storagePath)

        // Verify recentSkins orders newly published packages ahead of older skin creation timestamps
        val uiState = CatalogueUiState(skins = skins)
        assertEquals("Shura Manual", uiState.recentSkins.first().name)
    }

    @Test
    fun `refresh reveals newly published package without mutating unpublished skin`() = runBlocking {
        var packagePublishedNow = false
        val client = buildClient { request ->
            val pkgStatus = if (packagePublishedNow) "published" else "draft"
            jsonResponse(
                request,
                200,
                """
                [
                  {
                    "id": "40000000-0000-4000-8000-000000000001",
                    "skin_id": "50000000-0000-4000-8000-000000000001",
                    "storage_path": "marksman/granger/starfall.zip",
                    "version": "1.0.1",
                    "file_size": 5242880,
                    "sha256_checksum": "$shaA",
                    "compatibility_status": "compatible",
                    "publication_status": "$pkgStatus",
                    "created_at": "2026-12-16T03:00:00Z",
                    "skins": {
                      "id": "50000000-0000-4000-8000-000000000001",
                      "hero_id": "60000000-0000-4000-8000-000000000001",
                      "name": "Starfall Knight",
                      "rarity": "Legend",
                      "is_published": false,
                      "created_at": "2026-12-01T00:00:00Z",
                      "heroes": { "name": "Granger", "is_published": true }
                    }
                  }
                ]
                """.trimIndent()
            )
        }

        assertTrue(client.fetchPublishedSkins().isEmpty())

        packagePublishedNow = true
        val refreshed = client.fetchPublishedSkins()
        assertEquals(1, refreshed.size)
        assertFalse(refreshed.first().isPublished)
        assertTrue(refreshed.first().isAvailableToInstall)
    }

    @Test
    fun `supabase migration and edge function do not gate packages on skin is_published`() {
        val repoRoot = listOf(File("."), File("..")).firstOrNull { File(it, "supabase").isDirectory }
            ?: return
        val migration002 = File(repoRoot, "supabase/migrations/002_independent_package_visibility.sql").readText()
        val edgeFn = File(repoRoot, "supabase/functions/get-skin-download-url/index.ts").readText()

        assertFalse(migration002.contains("s.is_published = true"))
        assertFalse(migration002.contains("update public.skins", ignoreCase = true))
        assertTrue(migration002.contains("Public read published skin packages metadata"))
        assertTrue(migration002.contains("Public read published skins"))

        assertFalse(edgeFn.contains("!skin.is_published"))
        assertTrue(edgeFn.contains("isPackagePublished"))
    }
}
