package com.example

import com.example.core.model.GameTarget
import com.example.data.local.BackupDao
import com.example.data.local.BackupFileEntity
import com.example.data.local.InstalledSkinDao
import com.example.data.local.InstalledSkinEntity
import com.example.data.local.InstalledSkinFileEntity
import com.example.data.shizuku.ShizukuProcessRunner
import com.example.data.shizuku.ShizukuRemoteProcessFileService
import com.example.data.shizuku.ShizukuSafeFileEngine
import com.example.data.shizuku.ShizukuServiceClient
import com.example.data.shizuku.ShizukuSpawnedProcess
import com.example.data.storage.AssetTargetStorage
import com.example.data.storage.BackupAndInstallEngine
import com.example.data.storage.ChecksumVerifier
import com.example.data.storage.DirectoryAssetTargetStorage
import com.example.data.storage.PartialInjectionException
import com.example.data.storage.ShizukuAssetTargetStorage
import com.example.data.storage.ZipPackageValidator
import com.example.shizuku.IShizukuFileService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private class DynAssetInstalledSkinDao : InstalledSkinDao {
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
        map.keys.filter { it.first == skinId }.forEach { map.remove(it) }
        flow.value = map.values.toList()
    }
    override suspend fun deleteAll() {
        map.clear()
        flow.value = emptyList()
    }
}

private class DynAssetBackupDao : BackupDao {
    private val backups = linkedMapOf<String, BackupFileEntity>()
    private val flow = MutableStateFlow<List<BackupFileEntity>>(emptyList())
    private val skinFiles = mutableListOf<InstalledSkinFileEntity>()

    override fun observeAllBackups(): Flow<List<BackupFileEntity>> = flow
    override suspend fun getAllBackups(): List<BackupFileEntity> = backups.values.toList()
    override suspend fun getBackupByKey(backupKey: String): BackupFileEntity? = backups[backupKey]
    override suspend fun insertIfAbsent(entity: BackupFileEntity): Long {
        if (backups.containsKey(entity.backupKey)) return -1L
        backups[entity.backupKey] = entity
        flow.value = backups.values.toList()
        return 1L
    }
    override suspend fun deleteBackupByKey(backupKey: String) {
        backups.remove(backupKey)
        flow.value = backups.values.toList()
    }
    override suspend fun deleteAllBackups() {
        backups.clear()
        flow.value = emptyList()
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DynamicAssetInjectionTest {

    companion object {
        private const val ALUCARD_PATH =
            "Art/android/zzpl_n/zzpl_next_war2alucard_skill03_ui_skin06_add.unity3d"
    }

    private lateinit var tempRoot: File
    private lateinit var mobaAssetsDir: File
    private lateinit var mobileAssetsDir: File
    private lateinit var backupDir: File
    private lateinit var extractDir: File
    private lateinit var backupDao: DynAssetBackupDao
    private lateinit var installedSkinDao: DynAssetInstalledSkinDao
    private lateinit var engine: BackupAndInstallEngine

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("bgminject_dynamic_assets_test").toFile()
        mobaAssetsDir = File(tempRoot, "Android/data/com.mobiin.gp/files/dragon2017/assets").apply { mkdirs() }
        mobileAssetsDir = File(tempRoot, "Android/data/com.mobile.legends/files/res/assets").apply { mkdirs() }
        backupDir = File(tempRoot, "backups/originals").apply { mkdirs() }
        extractDir = File(tempRoot, "extract_tmp").apply { mkdirs() }
        backupDao = DynAssetBackupDao()
        installedSkinDao = DynAssetInstalledSkinDao()
        engine = BackupAndInstallEngine(
            backupRootDir = backupDir,
            backupDao = backupDao,
            installedSkinDao = installedSkinDao,
            availableBytesProvider = { 512L * 1024L * 1024L },
            tempExtractRootDir = extractDir
        )
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    private fun createZip(name: String, entries: Map<String, ByteArray>): File {
        val zip = File(tempRoot, name)
        ZipOutputStream(FileOutputStream(zip)).use { zos ->
            entries.forEach { (rel, bytes) ->
                zos.putNextEntry(ZipEntry(rel))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return zip
    }

    @Test
    fun `installs mixed existing and missing files across all categories for both games and restores cleanly`() = runBlocking {
        val entries = linkedMapOf(
            "Art/android/existing_hero.unity3d" to "NEW_EXISTING_HERO".toByteArray(),
            ALUCARD_PATH to "ALUCARD_SKILL03_DATA_PAYLOAD".toByteArray(),
            "Audio/android/example.audio" to "AUDIO_BANK_BYTES".toByteArray(),
            "UI/android/panel_new.unity3d" to "UI_PANEL_BYTES".toByteArray(),
            "AstcInPack/hero/tex.astc" to "ASTC_TEXTURE_BYTES".toByteArray(),
            "CustomPack/sub/extra.bin" to "CUSTOM_PACK_BYTES".toByteArray()
        )
        val zip = createZip("mixed_categories.zip", entries)
        val originalExistingBytes = "ORIGINAL_PHONE_FILE_BYTES".toByteArray()

        for ((target, assetsDir) in listOf(
            GameTarget.MOBA to mobaAssetsDir,
            GameTarget.MOBILE to mobileAssetsDir
        )) {
            // Only ONE file pre-exists on the phone; all other folders & files do NOT exist.
            val existingFile = File(assetsDir, "Art/android/existing_hero.unity3d")
            existingFile.parentFile!!.mkdirs()
            existingFile.writeBytes(originalExistingBytes)
            assertFalse(File(assetsDir, ALUCARD_PATH).exists())
            assertFalse(File(assetsDir, "Audio/android").exists())
            assertFalse(File(assetsDir, "UI/android").exists())
            assertFalse(File(assetsDir, "AstcInPack/hero").exists())
            assertFalse(File(assetsDir, "CustomPack/sub").exists())

            val storage = DirectoryAssetTargetStorage(assetsDir)
            val validation = ZipPackageValidator.validate(zip)
            val report = engine.installValidatedPackage(
                zipFile = zip,
                validation = validation,
                targetStorage = storage,
                skinId = "alucard_${target.raw}",
                heroId = "hero_alucard",
                heroName = "Alucard",
                skinName = "Obsidian Blade",
                skinRarity = "Legend",
                skinArtworkUrl = null,
                packageId = "pkg_${target.raw}",
                packageVersion = "1.0",
                autoBackup = true,
                targetGame = target,
                verifiedAssetsPath = assetsDir.path,
                onPhaseChange = { _, _, _, _ -> }
            )

            assertTrue("Expected full verification for ${target.packageName}", report.isFullyVerified)
            assertEquals(entries.size, report.expectedCount)
            assertEquals(entries.size, report.copiedCount)
            assertEquals(entries.size, report.verifiedCount)
            assertEquals(5, report.newlyInstalledCount)
            assertEquals(0, report.failedCount)
            assertTrue(report.detectedFolders.containsAll(setOf("Art", "Audio", "UI", "AstcInPack", "CustomPack")))

            // Every package file exists at its exact relative path with identical contents.
            entries.forEach { (rel, expectedBytes) ->
                val dest = File(assetsDir, rel)
                assertTrue("Missing destination file $rel for ${target.packageName}", dest.exists() && dest.isFile)
                assertArrayEquals(expectedBytes, dest.readBytes())
            }

            // Existing file has verified backup; newly installed files are marked wasNewlyAdded=true.
            val existingBackup = backupDao.getBackupByPath("Art/android/existing_hero.unity3d", target.packageName)
            assertNotNull(existingBackup)
            assertFalse(existingBackup!!.wasNewlyAdded)
            assertArrayEquals(originalExistingBytes, File(existingBackup.backupFilePath).readBytes())
            assertEquals(
                ChecksumVerifier.computeSha256(File(existingBackup.backupFilePath)),
                existingBackup.originalSha256
            )

            val newBackup = backupDao.getBackupByPath(ALUCARD_PATH, target.packageName)
            assertNotNull(newBackup)
            assertTrue(newBackup!!.wasNewlyAdded)

            // Restore restores original existing file and removes all 5 newly installed files.
            val restored = engine.restoreSkin("alucard_${target.raw}", storage, target.packageName)
            assertEquals(entries.size, restored)
            assertArrayEquals(originalExistingBytes, existingFile.readBytes())
            listOf(
                ALUCARD_PATH,
                "Audio/android/example.audio",
                "UI/android/panel_new.unity3d",
                "AstcInPack/hero/tex.astc",
                "CustomPack/sub/extra.bin"
            ).forEach { rel ->
                assertFalse("Newly installed file should be removed on restore: $rel", File(assetsDir, rel).exists())
            }
        }
    }

    @Test
    fun `retries only failed alucard file when transiently missing after copy on 122 file package`() = runBlocking {
        val entries = linkedMapOf<String, ByteArray>()
        for (i in 1..121) {
            entries["Art/android/asset_$i.unity3d"] = "DATA_$i".toByteArray()
        }
        entries[ALUCARD_PATH] = "ALUCARD_122ND_FILE".toByteArray()
        val zip = createZip("package_122.zip", entries)

        val real = DirectoryAssetTargetStorage(mobaAssetsDir)
        val missingOnceTriggered = AtomicBoolean(false)
        val copyCounts = ConcurrentHashMap<String, AtomicInteger>()

        val flakyStorage = object : AssetTargetStorage by real {
            override fun openOutputStream(relativePath: String): OutputStream {
                copyCounts.computeIfAbsent(relativePath) { AtomicInteger(0) }.incrementAndGet()
                return real.openOutputStream(relativePath)
            }

            override fun exists(relativePath: String): Boolean {
                // Simulate the exact transient "Destination file missing after copy" only on the 122nd file
                // during the first verification check (after it was already copied once).
                if (relativePath == ALUCARD_PATH &&
                    (copyCounts[ALUCARD_PATH]?.get() ?: 0) == 1 &&
                    missingOnceTriggered.compareAndSet(false, true)
                ) {
                    return false
                }
                return real.exists(relativePath)
            }
        }

        val validation = ZipPackageValidator.validate(zip)
        val report = engine.installValidatedPackage(
            zipFile = zip,
            validation = validation,
            targetStorage = flakyStorage,
            skinId = "alucard_122",
            heroId = "hero_alucard",
            heroName = "Alucard",
            skinName = "Obsidian Blade",
            skinRarity = "Legend",
            skinArtworkUrl = null,
            packageId = "pkg_122",
            packageVersion = "1.2",
            autoBackup = true,
            targetGame = GameTarget.MOBA,
            verifiedAssetsPath = mobaAssetsDir.path,
            onPhaseChange = { _, _, _, _ -> }
        )

        assertTrue(report.isFullyVerified)
        assertEquals(122, report.verifiedCount)
        assertEquals(1, report.retriedCount)
        assertEquals("Only the failed file should be copied twice", 2, copyCounts[ALUCARD_PATH]?.get())
        assertEquals("Other 121 files must not be restarted", 1, copyCounts["Art/android/asset_1.unity3d"]?.get())
        assertTrue(File(mobaAssetsDir, ALUCARD_PATH).exists())
        assertArrayEquals(entries[ALUCARD_PATH], File(mobaAssetsDir, ALUCARD_PATH).readBytes())
    }

    @Test
    fun `rolls back existing and newly installed files and preserves zip when missing file fails all retries`() = runBlocking {
        val existingRel = "Art/android/existing.unity3d"
        val origBytes = "ORIGINAL_BYTES".toByteArray()
        File(mobaAssetsDir, existingRel).apply {
            parentFile!!.mkdirs()
            writeBytes(origBytes)
        }

        val zip = createZip(
            "perm_missing.zip",
            linkedMapOf(
                existingRel to "MODDED_EXISTING".toByteArray(),
                ALUCARD_PATH to "ALUCARD_BYTES".toByteArray(),
                "Audio/android/new.audio" to "AUDIO_BYTES".toByteArray()
            )
        )

        val real = DirectoryAssetTargetStorage(mobaAssetsDir)
        val alucardAttempts = AtomicInteger(0)
        val alwaysMissingStorage = object : AssetTargetStorage by real {
            override fun openOutputStream(relativePath: String): OutputStream {
                if (relativePath == ALUCARD_PATH) alucardAttempts.incrementAndGet()
                return real.openOutputStream(relativePath)
            }

            override fun exists(relativePath: String): Boolean {
                if (relativePath == ALUCARD_PATH && alucardAttempts.get() > 0) return false
                return real.exists(relativePath)
            }
        }

        val validation = ZipPackageValidator.validate(zip)
        try {
            engine.installValidatedPackage(
                zipFile = zip,
                validation = validation,
                targetStorage = alwaysMissingStorage,
                skinId = "perm_fail",
                heroId = "hero_alucard",
                heroName = "Alucard",
                skinName = "Fail Test",
                skinRarity = "Epic",
                skinArtworkUrl = null,
                packageId = "pkg_fail",
                packageVersion = "1.0",
                autoBackup = true,
                targetGame = GameTarget.MOBA,
                verifiedAssetsPath = mobaAssetsDir.path,
                onPhaseChange = { _, _, _, _ -> }
            )
            fail("Expected PartialInjectionException when destination file remains missing")
        } catch (ex: PartialInjectionException) {
            assertEquals(3, alucardAttempts.get())
            assertTrue(ex.failedFiles.any {
                it.relativePath == ALUCARD_PATH &&
                    it.reason.contains("Destination file missing after copy") &&
                    it.reason.contains("parent dir exists: true")
            })
        }

        assertTrue("ZIP must be preserved for retry", zip.exists())
        assertArrayEquals("Existing file must be rolled back", origBytes, File(mobaAssetsDir, existingRel).readBytes())
        assertFalse("Newly installed file must be deleted on rollback", File(mobaAssetsDir, "Audio/android/new.audio").exists())
        assertTrue(
            "Incomplete injection must not be recorded as installed",
            installedSkinDao.getBySkinAndPackage("perm_fail", GameTarget.MOBA.packageName) == null
        )
    }

    @Test
    fun `autoBackup false rollback still deletes newly created files on failure`() = runBlocking {
        val zip = createZip(
            "no_autobackup_fail.zip",
            linkedMapOf(
                "Audio/android/new_only.audio" to "AUDIO_BYTES".toByteArray(),
                ALUCARD_PATH to "ALUCARD_BYTES".toByteArray()
            )
        )
        val real = DirectoryAssetTargetStorage(mobaAssetsDir)
        val missingAfterCopy = object : AssetTargetStorage by real {
            override fun exists(relativePath: String): Boolean =
                if (relativePath == ALUCARD_PATH) false else real.exists(relativePath)
        }

        try {
            engine.installValidatedPackage(
                zipFile = zip,
                validation = ZipPackageValidator.validate(zip),
                targetStorage = missingAfterCopy,
                skinId = "no_backup_fail",
                heroId = "hero_alucard",
                heroName = "Alucard",
                skinName = "No Backup",
                skinRarity = "Epic",
                skinArtworkUrl = null,
                packageId = "pkg_nobak",
                packageVersion = "1.0",
                autoBackup = false,
                targetGame = GameTarget.MOBA,
                verifiedAssetsPath = mobaAssetsDir.path,
                onPhaseChange = { _, _, _, _ -> }
            )
            fail("Expected failure")
        } catch (_: PartialInjectionException) {
        }

        assertFalse(
            "Newly added file should be removed by rollback even when autoBackup=false",
            File(mobaAssetsDir, "Audio/android/new_only.audio").exists()
        )
    }

    @Test
    fun `detectAssetsDirectoryForPackage recognizes AstcInPack folder spelling`() {
        val isolatedGameDir = File(tempRoot, "isolated/Android/data/com.mobile.legends")
        val customAssetsRoot = File(isolatedGameDir, "files/custom_assets")
        File(customAssetsRoot, "AstcInPack").mkdirs()
        File(customAssetsRoot, "Art").mkdirs()

        val detected = ShizukuSafeFileEngine.detectAssetsDirectoryForPackage(
            gameDataDir = isolatedGameDir,
            packageName = GameTarget.MOBILE.packageName
        )
        assertEquals(customAssetsRoot.canonicalPath, detected?.canonicalPath)
    }

    @Test
    fun `shizuku remote process keeps persistent shell alive and installs missing alucard nested directory`() {
        val stagingDir = File(tempRoot, "shizuku_staging").apply { mkdirs() }
        val androidDataDir = File(tempRoot, "Android/data")
        val runner = object : ShizukuProcessRunner {
            override fun isMainBinderAlive(): Boolean = true
            override fun startProcess(
                command: Array<String>,
                env: Array<String>?,
                dir: String?
            ): ShizukuSpawnedProcess {
                val proc = ProcessBuilder(*command).start()
                var stagedRead: File? = null
                var stagedWrite: File? = null
                return object : ShizukuSpawnedProcess {
                    override fun openStdoutStream(): InputStream = proc.inputStream
                    override fun openStderrStream(): InputStream = proc.errorStream
                    override fun openStdinStream(): OutputStream = proc.outputStream
                    override fun detachReadPfd(): android.os.ParcelFileDescriptor {
                        val f = File(stagingDir, "r_${UUID.randomUUID()}").also { stagedRead = it }
                        proc.inputStream.use { i -> f.outputStream().use { o -> i.copyTo(o) } }
                        return android.os.ParcelFileDescriptor.open(f, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
                    }
                    override fun detachWritePfd(): android.os.ParcelFileDescriptor {
                        val f = File(stagingDir, "w_${UUID.randomUUID()}").also { stagedWrite = it }
                        return android.os.ParcelFileDescriptor.open(
                            f,
                            android.os.ParcelFileDescriptor.MODE_READ_WRITE or
                                android.os.ParcelFileDescriptor.MODE_CREATE or
                                android.os.ParcelFileDescriptor.MODE_TRUNCATE
                        )
                    }
                    override fun flushStagedWriteIfNeeded() {
                        val f = stagedWrite ?: return
                        proc.outputStream.use { o ->
                            if (f.exists()) f.inputStream().use { i -> i.copyTo(o) }
                            o.flush()
                        }
                    }
                    override fun isProcessAlive(): Boolean = proc.isAlive
                    override fun waitForTimeout(timeout: Long, unit: TimeUnit): Boolean =
                        proc.waitFor(timeout, unit)
                    override fun waitFor(): Int = proc.waitFor()
                    override fun exitValue(): Int = proc.exitValue()
                    override fun destroy() {
                        proc.destroyForcibly()
                        stagedRead?.delete()
                        stagedWrite?.delete()
                    }
                }
            }
        }

        val service = ShizukuRemoteProcessFileService(
            initialRootPath = mobaAssetsDir.path,
            externalDataRootPath = androidDataDir.path,
            processRunner = runner,
            shellBinaryPath = "/bin/sh"
        )
        try {
            val pidBefore = service.healthCheck().getInt("pid", -1)
            assertTrue(pidBefore > 0)

            // Deleting a missing file and listing a missing directory must NOT kill the persistent shell.
            assertTrue(service.deleteFile("Art/android/nonexistent.unity3d"))
            try {
                service.listEntries("Art/android/missing_dir")
                fail("Expected missing dir listing to throw")
            } catch (_: Exception) {
            }
            val pidAfter = service.healthCheck().getInt("pid", -1)
            assertEquals("Persistent shell PID must stay alive across non-zero subshell checks", pidBefore, pidAfter)

            val client = object : ShizukuServiceClient {
                private val flow = MutableStateFlow(com.example.core.model.ShizukuStatus())
                override val statusFlow: StateFlow<com.example.core.model.ShizukuStatus> = flow
                override fun currentStatus() = flow.value
                override fun isServiceConnected(): Boolean = service.isBridgeAlive()
                override fun requireService(): IShizukuFileService = service
                override fun setSelectedTargetGame(target: GameTarget) {}
                override fun refreshAccessProbe(target: GameTarget) = flow.value
                override fun inspectGameDestination(target: GameTarget, isInstalled: Boolean) =
                    com.example.core.model.GameDestinationStatus(target = target, isInstalled = isInstalled, isAccessible = true)
                override fun checkTargetGameRunning(packageName: String) =
                    com.example.core.model.GameProcessCheckResult(com.example.core.model.GameProcessState.NOT_RUNNING, "Closed")
                override fun onBinderFailure(error: Throwable) {}
            }
            val storage = ShizukuAssetTargetStorage(client, GameTarget.MOBA, mobaAssetsDir.path)
            val payload = "SHIZUKU_REMOTE_ALUCARD_PAYLOAD".toByteArray()
            storage.openOutputStream(ALUCARD_PATH).use { it.write(payload) }

            assertTrue(storage.parentDirExists(ALUCARD_PATH))
            assertTrue(storage.exists(ALUCARD_PATH))
            assertEquals(payload.size.toLong(), storage.fileSize(ALUCARD_PATH))
            assertArrayEquals(payload, storage.openInputStream(ALUCARD_PATH)?.use { it.readBytes() })
        } finally {
            service.destroy()
        }
    }
}
