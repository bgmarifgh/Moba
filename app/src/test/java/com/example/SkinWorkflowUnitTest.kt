package com.example

import com.example.core.model.CompatibilityStatus
import com.example.core.model.Hero
import com.example.core.model.HeroRole
import com.example.core.model.PublicationStatus
import com.example.core.model.Skin
import com.example.core.model.SkinPackage
import com.example.data.local.BackupDao
import com.example.data.local.BackupFileEntity
import com.example.data.local.InstalledSkinDao
import com.example.data.local.InstalledSkinEntity
import com.example.data.local.InstalledSkinFileEntity
import com.example.data.storage.BackupAndInstallEngine
import com.example.data.storage.ChecksumVerifier
import com.example.data.storage.DirectoryAssetTargetStorage
import com.example.data.storage.InsufficientStorageException
import com.example.data.storage.PackageDownloader
import com.example.data.storage.ZipPackageValidator
import com.example.data.storage.ZipValidationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.ServerSocket
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

private class InMemoryInstalledSkinDao : InstalledSkinDao {
    private val map = linkedMapOf<String, InstalledSkinEntity>()
    private val flow = MutableStateFlow<List<InstalledSkinEntity>>(emptyList())

    override fun observeAll(): Flow<List<InstalledSkinEntity>> = flow
    override fun observeActive(): Flow<List<InstalledSkinEntity>> = flow
    override suspend fun getBySkinId(skinId: String): InstalledSkinEntity? = map[skinId]
    override suspend fun upsert(entity: InstalledSkinEntity) {
        map[entity.skinId] = entity
        flow.value = map.values.toList()
    }
    override suspend fun deleteBySkinId(skinId: String) {
        map.remove(skinId)
        flow.value = map.values.toList()
    }
    override suspend fun deleteAll() {
        map.clear()
        flow.value = emptyList()
    }
}

private class InMemoryBackupDao : BackupDao {
    private val backups = linkedMapOf<String, BackupFileEntity>()
    private val backupsFlow = MutableStateFlow<List<BackupFileEntity>>(emptyList())
    private val skinFiles = mutableListOf<InstalledSkinFileEntity>()

    override fun observeAllBackups(): Flow<List<BackupFileEntity>> = backupsFlow
    override suspend fun getAllBackups(): List<BackupFileEntity> = backups.values.toList()
    override suspend fun getBackupByPath(relativePath: String): BackupFileEntity? = backups[relativePath]
    override suspend fun insertIfAbsent(entity: BackupFileEntity): Long {
        if (backups.containsKey(entity.relativePath)) return -1L
        backups[entity.relativePath] = entity
        backupsFlow.value = backups.values.toList()
        return 1L
    }
    override suspend fun deleteBackupByPath(relativePath: String) {
        backups.remove(relativePath)
        backupsFlow.value = backups.values.toList()
    }
    override suspend fun deleteAllBackups() {
        backups.clear()
        backupsFlow.value = emptyList()
    }
    override suspend fun upsertSkinFiles(files: List<InstalledSkinFileEntity>) {
        files.forEach { file ->
            skinFiles.removeAll { it.skinId == file.skinId && it.relativePath == file.relativePath }
            skinFiles.add(file)
        }
    }
    override suspend fun getFilesForSkin(skinId: String): List<InstalledSkinFileEntity> =
        skinFiles.filter { it.skinId == skinId }
    override suspend fun deleteFilesForSkin(skinId: String) {
        skinFiles.removeAll { it.skinId == skinId }
    }
    override suspend fun countOtherSkinsUsingFile(relativePath: String, excludingSkinId: String): Int =
        skinFiles.count { it.relativePath == relativePath && it.skinId != excludingSkinId }
    override suspend fun deleteAllSkinFiles() {
        skinFiles.clear()
    }
}

class SkinWorkflowUnitTest {

    private lateinit var tempRoot: File
    private lateinit var gameAssetsDir: File
    private lateinit var backupDir: File
    private lateinit var cacheDownloadsDir: File
    private lateinit var installedSkinDao: InMemoryInstalledSkinDao
    private lateinit var backupDao: InMemoryBackupDao

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("bgminject_workflow_test").toFile()
        gameAssetsDir = File(tempRoot, "Android/data/com.mobiin.gp/files/dragon2017/assets").apply { mkdirs() }
        backupDir = File(tempRoot, "backups/originals").apply { mkdirs() }
        cacheDownloadsDir = File(tempRoot, "downloads").apply { mkdirs() }
        installedSkinDao = InMemoryInstalledSkinDao()
        backupDao = InMemoryBackupDao()
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    @Test
    fun `zip validator blocks path traversal and missing asset folders`() {
        val traversalZip = File(tempRoot, "evil_traversal.zip")
        ZipOutputStream(FileOutputStream(traversalZip)).use { zos ->
            zos.putNextEntry(ZipEntry("../../etc/passwd"))
            zos.write("bad".toByteArray())
            zos.closeEntry()
        }

        var blockedTraversal = false
        try {
            ZipPackageValidator.validate(traversalZip)
        } catch (e: ZipValidationException) {
            blockedTraversal = e.message?.contains("traversal", ignoreCase = true) == true
        }
        assertTrue("Path traversal must be blocked", blockedTraversal)

        val missingFoldersZip = File(tempRoot, "missing_folders.zip")
        ZipOutputStream(FileOutputStream(missingFoldersZip)).use { zos ->
            zos.putNextEntry(ZipEntry("Misc/readme.txt"))
            zos.write("no asset dirs".toByteArray())
            zos.closeEntry()
        }

        var blockedMissing = false
        try {
            ZipPackageValidator.validate(missingFoldersZip)
        } catch (e: ZipValidationException) {
            blockedMissing = e.message?.contains("UI, Audio, or Art", ignoreCase = true) == true
        }
        assertTrue("Missing UI/Audio/Art folders must fail validation", blockedMissing)
    }

    @Test
    fun `complete injection backup verify and restore workflow succeeds`() = runBlocking {
        val originalUiBytes = "ORIGINAL_UI_ATLAS_V1".toByteArray()
        val originalAudioBytes = "ORIGINAL_AUDIO_BANK_V1".toByteArray()
        val originalArtBytes = "ORIGINAL_ART_TEX_V1".toByteArray()
        val unrelatedConfigBytes = "UNRELATED_GAME_CONFIG_KEEP_SAFE".toByteArray()

        val targetStorage = DirectoryAssetTargetStorage(gameAssetsDir)
        targetStorage.openOutputStream("UI/hero_hud.uasset").use { it.write(originalUiBytes) }
        targetStorage.openOutputStream("Audio/hero_voice.bnk").use { it.write(originalAudioBytes) }
        targetStorage.openOutputStream("Art/hero_diffuse.tex").use { it.write(originalArtBytes) }
        targetStorage.openOutputStream("Config/settings.ini").use { it.write(unrelatedConfigBytes) }

        val newUiBytes = "MODDED_CRIMSON_UI_ATLAS".toByteArray()
        val newAudioBytes = "MODDED_CRIMSON_AUDIO_BANK".toByteArray()
        val newArtBytes = "MODDED_CRIMSON_ART_TEX".toByteArray()
        val addedFxBytes = "MODDED_NEW_GLOW_PARTICLE".toByteArray()

        val zipFile = File(tempRoot, "test_skin_pkg.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            listOf(
                "assets/UI/hero_hud.uasset" to newUiBytes,
                "assets/Audio/hero_voice.bnk" to newAudioBytes,
                "assets/Art/hero_diffuse.tex" to newArtBytes,
                "assets/Art/crimson_glow.fx" to addedFxBytes
            ).forEach { (name, bytes) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }

        val sha256 = ChecksumVerifier.computeSha256(zipFile)
        assertTrue(ChecksumVerifier.verifySha256(zipFile, sha256))
        assertFalse(ChecksumVerifier.verifySha256(zipFile, "0".repeat(64)))

        val validation = ZipPackageValidator.validate(zipFile)
        assertEquals(setOf("UI", "Audio", "Art"), validation.detectedFolders)
        assertTrue(validation.missingFolders.isEmpty())
        assertEquals(4, validation.entries.size)

        val testHero = Hero(
            id = "hero-1",
            slug = "crimson-blade",
            name = "Crimson Blade",
            title = "Shadow Vanguard",
            roles = listOf(HeroRole.FIGHTER, HeroRole.ASSASSIN),
            portraitUrl = null,
            splashUrl = null
        )
        val pkg = SkinPackage(
            id = "pkg-1",
            skinId = "skin-1",
            storagePath = "fighter/hero-1/skin-1/package.zip",
            version = "1.2.0",
            fileSize = zipFile.length(),
            sha256Checksum = sha256,
            compatibilityStatus = CompatibilityStatus.COMPATIBLE,
            publicationStatus = PublicationStatus.PUBLISHED
        )
        val testSkin = Skin(
            id = "skin-1",
            heroId = testHero.id,
            heroName = testHero.name,
            name = "Obsidian Requiem",
            rarity = "Collector",
            artworkUrl = null,
            isFeatured = true,
            installCount = 0L,
            isPublished = true,
            createdAt = "2026-12-01T00:00:00Z",
            activePackage = pkg
        )
        assertTrue(testSkin.isAvailableToInstall)

        val engine = BackupAndInstallEngine(
            backupRootDir = backupDir,
            backupDao = backupDao,
            installedSkinDao = installedSkinDao,
            availableBytesProvider = { 512L * 1024L * 1024L }
        )

        val report = engine.installValidatedPackage(
            zipFile = zipFile,
            validation = validation,
            targetStorage = targetStorage,
            skinId = testSkin.id,
            heroId = testHero.id,
            heroName = testHero.name,
            skinName = testSkin.name,
            skinRarity = testSkin.rarity,
            skinArtworkUrl = testSkin.artworkUrl,
            packageId = pkg.id,
            packageVersion = pkg.version,
            autoBackup = true,
            onPhaseChange = { _, _, _, _ -> }
        )

        assertEquals(4, report.fileCount)
        assertArrayEquals(newUiBytes, File(gameAssetsDir, "UI/hero_hud.uasset").readBytes())
        assertArrayEquals(newAudioBytes, File(gameAssetsDir, "Audio/hero_voice.bnk").readBytes())
        assertArrayEquals(newArtBytes, File(gameAssetsDir, "Art/hero_diffuse.tex").readBytes())
        assertArrayEquals(addedFxBytes, File(gameAssetsDir, "Art/crimson_glow.fx").readBytes())
        assertArrayEquals(unrelatedConfigBytes, File(gameAssetsDir, "Config/settings.ini").readBytes())

        val installedEntity = installedSkinDao.getBySkinId(testSkin.id)
        assertNotNull(installedEntity)
        assertEquals("ACTIVE", installedEntity?.status)
        assertEquals(4, backupDao.getAllBackups().size)

        // Re-install must NOT overwrite original backup with modded bytes
        engine.installValidatedPackage(
            zipFile = zipFile,
            validation = validation,
            targetStorage = targetStorage,
            skinId = testSkin.id,
            heroId = testHero.id,
            heroName = testHero.name,
            skinName = testSkin.name,
            skinRarity = testSkin.rarity,
            skinArtworkUrl = testSkin.artworkUrl,
            packageId = pkg.id,
            packageVersion = pkg.version,
            autoBackup = true,
            onPhaseChange = { _, _, _, _ -> }
        )

        val restoredCount = engine.restoreSkin(testSkin.id, targetStorage)
        assertEquals(4, restoredCount)
        assertArrayEquals(originalUiBytes, File(gameAssetsDir, "UI/hero_hud.uasset").readBytes())
        assertArrayEquals(originalAudioBytes, File(gameAssetsDir, "Audio/hero_voice.bnk").readBytes())
        assertArrayEquals(originalArtBytes, File(gameAssetsDir, "Art/hero_diffuse.tex").readBytes())
        assertFalse("Newly added skin file should be removed on restore", File(gameAssetsDir, "Art/crimson_glow.fx").exists())
        assertArrayEquals(unrelatedConfigBytes, File(gameAssetsDir, "Config/settings.ini").readBytes())
        assertNull(installedSkinDao.getBySkinId(testSkin.id))
        assertEquals(0, backupDao.getAllBackups().size)
    }

    @Test
    fun `insufficient storage blocks install safely before modifying files`() = runBlocking {
        val targetStorage = DirectoryAssetTargetStorage(gameAssetsDir)
        targetStorage.openOutputStream("UI/safe.uasset").use { it.write("SAFE".toByteArray()) }

        val zipFile = File(tempRoot, "small.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("UI/safe.uasset"))
            zos.write("CHANGED".toByteArray())
            zos.closeEntry()
        }
        val validation = ZipPackageValidator.validate(zipFile)

        val lowSpaceEngine = BackupAndInstallEngine(
            backupRootDir = backupDir,
            backupDao = backupDao,
            installedSkinDao = installedSkinDao,
            availableBytesProvider = { 1024L } // Only 1 KB free
        )

        var threwStorage = false
        try {
            lowSpaceEngine.installValidatedPackage(
                zipFile = zipFile,
                validation = validation,
                targetStorage = targetStorage,
                skinId = "skin-low",
                heroId = "hero-1",
                heroName = "Hero",
                skinName = "Skin",
                skinRarity = "Epic",
                skinArtworkUrl = null,
                packageId = "pkg-1",
                packageVersion = "1.0.0",
                autoBackup = true,
                onPhaseChange = { _, _, _, _ -> }
            )
        } catch (_: InsufficientStorageException) {
            threwStorage = true
        }

        assertTrue(threwStorage)
        assertEquals("SAFE", File(gameAssetsDir, "UI/safe.uasset").readText())
    }

    @Test
    fun `package downloader resumes partial download without restarting`() = runBlocking {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("UI/panel.uasset"))
            zos.write("RESUMABLE_CONTENT_PAYLOAD_1234567890".repeat(20).toByteArray())
            zos.closeEntry()
        }
        val fullPayload = baos.toByteArray()
        val expectedSha = ChecksumVerifier.computeSha256(fullPayload.inputStream())

        val downloader = PackageDownloader(OkHttpClient(), cacheDownloadsDir)
        val partFile = downloader.getPartialPackageFile("pkg-resume", "2.0.0")
        val splitPoint = fullPayload.size / 2
        partFile.writeBytes(fullPayload.copyOfRange(0, splitPoint))

        var requestedRangeHeader: String? = null
        val server = ServerSocket(0)
        val serverThread = thread {
            server.use { srv ->
                val socket = srv.accept()
                socket.use { s ->
                    val reader = s.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Range:", ignoreCase = true)) {
                            requestedRangeHeader = line.substringAfter(':').trim()
                        }
                    }
                    val remaining = fullPayload.copyOfRange(splitPoint, fullPayload.size)
                    val headers = "HTTP/1.1 206 Partial Content\r\n" +
                        "Content-Length: ${remaining.size}\r\n" +
                        "Content-Range: bytes $splitPoint-${fullPayload.size - 1}/${fullPayload.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    s.getOutputStream().write(headers.toByteArray())
                    s.getOutputStream().write(remaining)
                    s.getOutputStream().flush()
                }
            }
        }

        val downloaded = downloader.downloadPackage(
            signedUrl = "http://127.0.0.1:${server.localPort}/package.zip",
            packageId = "pkg-resume",
            version = "2.0.0",
            expectedSize = fullPayload.size.toLong(),
            expectedSha256 = expectedSha,
            onProgress = { _, _ -> }
        )
        serverThread.join(3000)

        assertEquals("bytes=$splitPoint-", requestedRangeHeader)
        assertTrue(ChecksumVerifier.verifySha256(downloaded, expectedSha))
    }

    @Test
    fun `edge function response dto parses exact get-skin-download-url contract`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; isLenient = true }
        val reqBody = json.encodeToString(
            com.example.data.remote.SignedDownloadRequestDto.serializer(),
            com.example.data.remote.SignedDownloadRequestDto(
                packageId = "11111111-1111-4111-8111-111111111111",
                skinId = "22222222-2222-4222-8222-222222222222"
            )
        )
        assertTrue(reqBody.contains("\"package_id\""))
        assertTrue(reqBody.contains("\"skin_id\""))

        val successJson = """
            {
              "signed_url": "https://example.supabase.co/storage/v1/object/sign/moba-skins/test/package.zip?token=abc",
              "expires_in": 300,
              "package_id": "11111111-1111-4111-8111-111111111111",
              "version": "1.0.0",
              "file_size": 1024,
              "sha256_checksum": "${"a".repeat(64)}"
            }
        """.trimIndent()
        val parsed = json.decodeFromString<com.example.data.remote.SignedDownloadResponseDto>(successJson)
        assertEquals(
            "https://example.supabase.co/storage/v1/object/sign/moba-skins/test/package.zip?token=abc",
            parsed.signedUrl
        )
        assertEquals(300, parsed.expiresIn)
        assertNull(parsed.error)

        val errJson = """{"error":"This package is not published (status: draft)."}"""
        val parsedErr = json.decodeFromString<com.example.data.remote.SignedDownloadResponseDto>(errJson)
        assertEquals("This package is not published (status: draft).", parsedErr.error)
    }

    @Test
    fun `supabase config normalizes quotes, rejects placeholders, and never exposes key in logs`() {
        val placeholderDiag = com.example.data.remote.SupabaseConfig.evaluateValues(
            "https://your-project-ref.supabase.co",
            "your-supabase-anon-key"
        )
        assertFalse(placeholderDiag.isConfigured)
        assertTrue(placeholderDiag.urlIsPlaceholder)
        assertTrue(placeholderDiag.anonKeyIsPlaceholder)

        val emptyDiag = com.example.data.remote.SupabaseConfig.evaluateValues(" ", "")
        assertFalse(emptyDiag.isConfigured)
        assertFalse(emptyDiag.urlPresent)
        assertFalse(emptyDiag.anonKeyPresent)

        val secretKey = "sb_publishable_fake_unit_test_secret_value_12345"
        val validDiag = com.example.data.remote.SupabaseConfig.evaluateValues(
            " \"https://demo-project.supabase.co/\" ",
            "'$secretKey'"
        )
        assertTrue(validDiag.isConfigured)
        assertTrue(validDiag.urlValid)
        assertTrue(validDiag.anonKeyValid)
        assertEquals("https://demo-project.supabase.co", validDiag.url)
        assertEquals(secretKey, validDiag.anonKey)

        val logSummary = validDiag.safeLogSummary()
        assertFalse(logSummary.contains(secretKey))
        assertFalse(logSummary.contains("demo-project"))
        assertTrue(logSummary.contains("isConfigured=true"))
        assertTrue(logSummary.contains("length=${secretKey.length}"))
    }
}
