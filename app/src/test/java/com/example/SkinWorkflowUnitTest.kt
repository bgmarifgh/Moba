package com.example

import com.example.core.model.CompatibilityStatus
import com.example.core.model.GameTarget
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
    private val map = linkedMapOf<Pair<String, String>, InstalledSkinEntity>()
    private val flow = MutableStateFlow<List<InstalledSkinEntity>>(emptyList())

    override fun observeAll(): Flow<List<InstalledSkinEntity>> = flow
    override fun observeActive(): Flow<List<InstalledSkinEntity>> = flow
    override suspend fun getBySkinAndPackage(skinId: String, targetPackage: String): InstalledSkinEntity? =
        map[skinId to targetPackage]
    override suspend fun getBySkinId(skinId: String): InstalledSkinEntity? =
        map.values.firstOrNull { it.skinId == skinId }
    override suspend fun upsert(entity: InstalledSkinEntity) {
        map[entity.skinId to entity.targetPackage] = entity
        flow.value = map.values.toList()
    }
    override suspend fun deleteBySkinAndPackage(skinId: String, targetPackage: String) {
        map.remove(skinId to targetPackage)
        flow.value = map.values.toList()
    }
    override suspend fun deleteBySkinId(skinId: String) {
        val keys = map.keys.filter { it.first == skinId }
        keys.forEach { map.remove(it) }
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
    override suspend fun getBackupByKey(backupKey: String): BackupFileEntity? = backups[backupKey]
    override suspend fun insertIfAbsent(entity: BackupFileEntity): Long {
        if (backups.containsKey(entity.backupKey)) return -1L
        backups[entity.backupKey] = entity
        backupsFlow.value = backups.values.toList()
        return 1L
    }
    override suspend fun deleteBackupByKey(backupKey: String) {
        backups.remove(backupKey)
        backupsFlow.value = backups.values.toList()
    }
    override suspend fun deleteAllBackups() {
        backups.clear()
        backupsFlow.value = emptyList()
    }
    override suspend fun upsertSkinFiles(files: List<InstalledSkinFileEntity>) {
        files.forEach { file ->
            skinFiles.removeAll {
                it.skinId == file.skinId &&
                    it.targetPackage == file.targetPackage &&
                    it.relativePath == file.relativePath
            }
            skinFiles.add(file)
        }
    }
    override suspend fun getFilesForSkin(skinId: String, targetPackage: String): List<InstalledSkinFileEntity> =
        skinFiles.filter { it.skinId == skinId && it.targetPackage == targetPackage }
    override suspend fun deleteFilesForSkin(skinId: String, targetPackage: String) {
        skinFiles.removeAll { it.skinId == skinId && it.targetPackage == targetPackage }
    }
    override suspend fun countOtherSkinsUsingFile(
        relativePath: String,
        excludingSkinId: String,
        targetPackage: String
    ): Int = skinFiles.count {
        it.relativePath == relativePath && it.targetPackage == targetPackage && it.skinId != excludingSkinId
    }
    override suspend fun deleteAllSkinFiles() {
        skinFiles.clear()
    }
}

class SkinWorkflowUnitTest {

    private lateinit var tempRoot: File
    private lateinit var mobaAssetsDir: File
    private lateinit var mobileAssetsDir: File
    private lateinit var backupDir: File
    private lateinit var extractTempDir: File
    private lateinit var cacheDownloadsDir: File
    private lateinit var installedSkinDao: InMemoryInstalledSkinDao
    private lateinit var backupDao: InMemoryBackupDao

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("bgminject_workflow_test").toFile()
        mobaAssetsDir = File(tempRoot, "Android/data/com.mobiin.gp/files/dragon2017/assets").apply { mkdirs() }
        mobileAssetsDir = File(tempRoot, "Android/data/com.mobile.legends/files/res/assets").apply { mkdirs() }
        backupDir = File(tempRoot, "backups/originals").apply { mkdirs() }
        extractTempDir = File(tempRoot, "extract_tmp").apply { mkdirs() }
        cacheDownloadsDir = File(tempRoot, "downloads").apply { mkdirs() }
        installedSkinDao = InMemoryInstalledSkinDao()
        backupDao = InMemoryBackupDao()
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    @Test
    fun `zip validator allows arbitrary folder structures including AstClnPacl and blocks traversal`() {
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

        // Custom / unfamiliar / nested / incomplete folders must ALL succeed cleanly
        val customZip = File(tempRoot, "custom_folders.zip")
        ZipOutputStream(FileOutputStream(customZip)).use { zos ->
            listOf(
                "AstClnPacl/a.dat" to "ast",
                "Art/hero.tex" to "art",
                "CustomPack/Sub/Nested/file.bin" to "nested",
                "__MACOSX/._junk" to "ignored",
                "root_index.dat" to "root"
            ).forEach { (name, payload) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(payload.toByteArray())
                zos.closeEntry()
            }
        }

        val validation = ZipPackageValidator.validate(customZip)
        assertEquals(setOf("AstClnPacl", "Art", "CustomPack", "Root"), validation.detectedFolders)
        assertEquals(4, validation.entries.size)
        assertEquals(1, validation.skippedCount)
    }

    @Test
    fun `complete injection extracts via temp directory copies all custom folders cleans temp and isolates backups per game`() = runBlocking {
        val originalArtBytes = "ORIGINAL_ART_TEX_V1".toByteArray()
        val originalAstBytes = "ORIGINAL_AST_PACK_V1".toByteArray()
        val unrelatedConfigBytes = "UNRELATED_GAME_CONFIG_KEEP_SAFE".toByteArray()

        val mobaStorage = DirectoryAssetTargetStorage(mobaAssetsDir)
        mobaStorage.openOutputStream("Art/hero_diffuse.tex").use { it.write(originalArtBytes) }
        mobaStorage.openOutputStream("AstClnPacl/pack.bin").use { it.write(originalAstBytes) }
        mobaStorage.openOutputStream("Config/settings.ini").use { it.write(unrelatedConfigBytes) }

        val mobileStorage = DirectoryAssetTargetStorage(mobileAssetsDir)
        mobileStorage.openOutputStream("Art/hero_diffuse.tex").use { it.write("MOBILE_ORIG".toByteArray()) }

        val newArtBytes = "MODDED_CRIMSON_ART_TEX".toByteArray()
        val newAstBytes = "MODDED_AST_PACK".toByteArray()
        val newCustomNestedBytes = "MODDED_CUSTOM_NESTED".toByteArray()

        val zipFile = File(tempRoot, "test_skin_pkg.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            listOf(
                "assets/Art/hero_diffuse.tex" to newArtBytes,
                "assets/AstClnPacl/pack.bin" to newAstBytes,
                "assets/CustomBundle/SubDir/effect.fx" to newCustomNestedBytes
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
        assertEquals(setOf("Art", "AstClnPacl", "CustomBundle"), validation.detectedFolders)
        assertEquals(3, validation.entries.size)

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

        val engine = BackupAndInstallEngine(
            backupRootDir = backupDir,
            backupDao = backupDao,
            installedSkinDao = installedSkinDao,
            availableBytesProvider = { 512L * 1024L * 1024L },
            tempExtractRootDir = extractTempDir
        )

        val report = engine.installValidatedPackage(
            zipFile = zipFile,
            validation = validation,
            targetStorage = mobaStorage,
            skinId = testSkin.id,
            heroId = testHero.id,
            heroName = testHero.name,
            skinName = testSkin.name,
            skinRarity = testSkin.rarity,
            skinArtworkUrl = testSkin.artworkUrl,
            packageId = pkg.id,
            packageVersion = pkg.version,
            autoBackup = true,
            targetGame = GameTarget.MOBA,
            verifiedAssetsPath = mobaAssetsDir.path,
            onPhaseChange = { _, _, _, _ -> }
        )

        assertEquals(3, report.copiedCount)
        assertEquals(0, report.skippedCount)
        assertEquals(0, report.failedCount)
        assertTrue("Temporary extraction directory must always be cleaned after install", extractTempDir.listFiles().isNullOrEmpty())

        assertArrayEquals(newArtBytes, File(mobaAssetsDir, "Art/hero_diffuse.tex").readBytes())
        assertArrayEquals(newAstBytes, File(mobaAssetsDir, "AstClnPacl/pack.bin").readBytes())
        assertArrayEquals(newCustomNestedBytes, File(mobaAssetsDir, "CustomBundle/SubDir/effect.fx").readBytes())
        assertArrayEquals(unrelatedConfigBytes, File(mobaAssetsDir, "Config/settings.ini").readBytes())
        // Mobile edition must remain completely untouched
        assertEquals("MOBILE_ORIG", File(mobileAssetsDir, "Art/hero_diffuse.tex").readText())

        val installedEntity = installedSkinDao.getBySkinAndPackage(testSkin.id, GameTarget.MOBA.packageName)
        assertNotNull(installedEntity)
        assertEquals("ACTIVE", installedEntity?.status)
        assertEquals(3, backupDao.getAllBackups().size)

        // Restore MOBA edition cleanly
        val restoredCount = engine.restoreSkin(testSkin.id, mobaStorage, GameTarget.MOBA.packageName)
        assertEquals(3, restoredCount)
        assertArrayEquals(originalArtBytes, File(mobaAssetsDir, "Art/hero_diffuse.tex").readBytes())
        assertArrayEquals(originalAstBytes, File(mobaAssetsDir, "AstClnPacl/pack.bin").readBytes())
        assertFalse("Newly added custom file should be removed on restore", File(mobaAssetsDir, "CustomBundle/SubDir/effect.fx").exists())
        assertArrayEquals(unrelatedConfigBytes, File(mobaAssetsDir, "Config/settings.ini").readBytes())
        assertNull(installedSkinDao.getBySkinAndPackage(testSkin.id, GameTarget.MOBA.packageName))
        assertEquals(0, backupDao.getAllBackups().size)
    }

    @Test
    fun `insufficient storage blocks install safely before modifying files or leaving temp files`() = runBlocking {
        val targetStorage = DirectoryAssetTargetStorage(mobaAssetsDir)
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
            availableBytesProvider = { 1024L },
            tempExtractRootDir = extractTempDir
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
                targetGame = GameTarget.MOBA,
                verifiedAssetsPath = mobaAssetsDir.path,
                onPhaseChange = { _, _, _, _ -> }
            )
        } catch (_: InsufficientStorageException) {
            threwStorage = true
        }

        assertTrue(threwStorage)
        assertEquals("SAFE", File(mobaAssetsDir, "UI/safe.uasset").readText())
        assertTrue(extractTempDir.listFiles().isNullOrEmpty())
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
    fun `download endpoint dto parses exact express package download contract`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; isLenient = true }
        val reqBody = json.encodeToString(
            com.example.data.remote.PackageDownloadRequestDto.serializer(),
            com.example.data.remote.PackageDownloadRequestDto(
                skinId = "22222222-2222-4222-8222-222222222222"
            )
        )
        assertTrue(reqBody.contains("\"skin_id\""))

        val successJson = """
            {
              "signed_url": "https://s3.neon.storage.example/moba-packages-1/test/package.zip?X-Amz-Signature=abc",
              "expires_in": 300,
              "package_id": "11111111-1111-4111-8111-111111111111",
              "version": "1.0.0",
              "file_size": 1024,
              "sha256_checksum": "${"a".repeat(64)}",
              "bucket_name": "moba-packages-1",
              "supports_range": true
            }
        """.trimIndent()
        val parsed = json.decodeFromString<com.example.data.remote.SignedDownloadResponseDto>(successJson)
        assertEquals(
            "https://s3.neon.storage.example/moba-packages-1/test/package.zip?X-Amz-Signature=abc",
            parsed.signedUrl
        )
        assertEquals(300, parsed.expiresIn)
        assertEquals("moba-packages-1", parsed.bucketName)
        assertEquals(true, parsed.supportsRange)
        assertNull(parsed.error)

        val errJson = """{"error":"This package is not published (status: draft).","code":"PACKAGE_NOT_PUBLISHED"}"""
        val parsedErr = json.decodeFromString<com.example.data.remote.SignedDownloadResponseDto>(errJson)
        assertEquals("This package is not published (status: draft).", parsedErr.error)
        assertEquals("PACKAGE_NOT_PUBLISHED", parsedErr.code)
    }

    @Test
    fun `backend config normalizes quotes rejects placeholders and blocks legacy supabase hosts`() {
        val placeholderDiag = com.example.data.remote.BackendConfig.evaluateValues("https://your-backend-host")
        assertFalse(placeholderDiag.isConfigured)
        assertTrue(placeholderDiag.urlIsPlaceholder)

        val supabaseDiag = com.example.data.remote.BackendConfig.evaluateValues("https://demo-project.supabase.co")
        assertFalse(supabaseDiag.isConfigured)
        assertFalse(supabaseDiag.urlValidHttps)

        val httpDiag = com.example.data.remote.BackendConfig.evaluateValues("http://insecure-host.run.app")
        assertFalse(httpDiag.isConfigured)
        assertFalse(httpDiag.urlValidHttps)

        val emptyDiag = com.example.data.remote.BackendConfig.evaluateValues(" ")
        assertFalse(emptyDiag.isConfigured)
        assertFalse(emptyDiag.urlPresent)

        val validDiag = com.example.data.remote.BackendConfig.evaluateValues(" \"https://bgminject-api.run.app/\" ")
        assertTrue(validDiag.isConfigured)
        assertTrue(validDiag.urlValidHttps)
        assertEquals("https://bgminject-api.run.app", validDiag.baseUrl)

        val logSummary = validDiag.safeLogSummary()
        assertFalse(logSummary.contains("bgminject-api"))
        assertTrue(logSummary.contains("isConfigured=true"))
    }
}
