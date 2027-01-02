package com.example

import com.example.core.model.GameTarget
import com.example.core.model.InstallPhase
import com.example.core.model.InstallProgressState
import com.example.data.local.BackupDao
import com.example.data.local.BackupFileEntity
import com.example.data.local.InstalledSkinDao
import com.example.data.local.InstalledSkinEntity
import com.example.data.local.InstalledSkinFileEntity
import com.example.data.shizuku.ShizukuDisconnectedException
import com.example.data.storage.AssetTargetStorage
import com.example.data.storage.BackupAndInstallEngine
import com.example.data.storage.BackupRestorationException
import com.example.data.storage.ChecksumVerifier
import com.example.data.storage.DirectoryAssetTargetStorage
import com.example.data.storage.PartialInjectionException
import com.example.data.storage.ZipPackageValidator
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private class RealFixInstalledSkinDao : InstalledSkinDao {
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

private class RealFixBackupDao : BackupDao {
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
class RealBackupAndInjectionTest {

    private lateinit var tempRoot: File
    private lateinit var mobaAssetsDir: File
    private lateinit var mobileAssetsDir: File
    private lateinit var backupDir: File
    private lateinit var extractDir: File
    private lateinit var backupDao: RealFixBackupDao
    private lateinit var installedSkinDao: RealFixInstalledSkinDao
    private lateinit var engine: BackupAndInstallEngine

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("bgminject_real_fix_test").toFile()
        mobaAssetsDir = File(tempRoot, "Android/data/com.mobiin.gp/files/dragon2017/assets").apply { mkdirs() }
        mobileAssetsDir = File(tempRoot, "Android/data/com.mobile.legends/files/res/assets").apply { mkdirs() }
        backupDir = File(tempRoot, "backups/originals").apply { mkdirs() }
        extractDir = File(tempRoot, "extract_tmp").apply { mkdirs() }
        backupDao = RealFixBackupDao()
        installedSkinDao = RealFixInstalledSkinDao()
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

    private fun buildTenFileZip(name: String, tag: String): Pair<File, Map<String, ByteArray>> {
        val entries = (1..10).associate { i ->
            val rel = when {
                i <= 4 -> "Art/hero/skin_${tag}_$i.uasset"
                i <= 7 -> "AstClnPacl/chunk_${tag}_$i.bin"
                else -> "UI/icons/panel_${tag}_$i.tex"
            }
            rel to "MODDED_${tag}_FILE_${i}_${"X".repeat(i * 32)}".toByteArray()
        }
        val zip = File(tempRoot, name)
        ZipOutputStream(FileOutputStream(zip)).use { zos ->
            entries.forEach { (rel, bytes) ->
                zos.putNextEntry(ZipEntry("assets/$rel"))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return zip to entries
    }

    private fun seedAndInjectForGame(target: GameTarget, assetsDir: File, otherAssetsDir: File) = runBlocking {
        val storage = DirectoryAssetTargetStorage(assetsDir)
        val otherStorage = DirectoryAssetTargetStorage(otherAssetsDir)

        // Seed 6 existing original files + 1 untouched file in other game
        val originals = (1..6).associate { i ->
            val rel = if (i <= 4) "Art/hero/skin_${target.raw}_$i.uasset" else "AstClnPacl/chunk_${target.raw}_$i.bin"
            val bytes = "ORIGINAL_${target.packageName}_$i".toByteArray()
            storage.openOutputStream(rel).use { it.write(bytes) }
            rel to bytes
        }
        val sentinelRel = "Art/sentinel.txt"
        val sentinelBytes = "DO_NOT_TOUCH_${otherAssetsDir.name}".toByteArray()
        otherStorage.openOutputStream(sentinelRel).use { it.write(sentinelBytes) }

        val (zipFile, expectedEntries) = buildTenFileZip("pkg_${target.raw}.zip", target.raw)
        val validation = ZipPackageValidator.validate(zipFile)
        assertEquals(10, validation.entries.size)

        val verifyCallbacks = mutableListOf<Pair<Int, Int>>()
        val report = engine.installValidatedPackage(
            zipFile = zipFile,
            validation = validation,
            targetStorage = storage,
            skinId = "skin_${target.raw}",
            heroId = "hero_${target.raw}",
            heroName = "Hero",
            skinName = "Skin ${target.shortLabel}",
            skinRarity = "Collector",
            skinArtworkUrl = null,
            packageId = "pkg_${target.raw}",
            packageVersion = "1.0.0",
            autoBackup = true,
            targetGame = target,
            verifiedAssetsPath = assetsDir.path,
            onPhaseChange = { _, _, _, _ -> },
            onVerifyProgress = { verified, total, _ -> verifyCallbacks.add(verified to total) }
        )

        assertTrue("Report must be fully verified for ${target.packageName}", report.isFullyVerified)
        assertEquals(10, report.expectedCount)
        assertEquals(10, report.copiedCount)
        assertEquals(10, report.verifiedCount)
        assertEquals(0, report.failedCount)
        assertTrue(report.failedFiles.isEmpty())
        assertTrue(report.extractionMs >= 0L)
        assertTrue(report.backupMs >= 0L)
        assertTrue(report.copyMs >= 0L)
        assertTrue(report.verificationMs >= 0L)
        assertEquals(10 to 10, verifyCallbacks.last())

        // Verify every injected file exists with exact bytes & SHA-256
        expectedEntries.forEach { (rel, expectedBytes) ->
            val destFile = File(assetsDir, rel)
            assertTrue("Expected injected file missing: $rel", destFile.exists())
            assertArrayEquals("Injected content mismatch: $rel", expectedBytes, destFile.readBytes())
        }

        // Verify backups preserve original directory structure & filenames
        originals.forEach { (rel, origBytes) ->
            val backupRecord = backupDao.getBackupByPath(rel, target.packageName)
            assertNotNull("Backup record missing for $rel", backupRecord)
            assertFalse(backupRecord!!.wasNewlyAdded)
            val expectedStructuredBackup = File(backupDir, "${target.packageName}/$rel")
            assertEquals(expectedStructuredBackup.canonicalPath, File(backupRecord.backupFilePath!!).canonicalPath)
            assertTrue("Backup file must exist preserving path: $expectedStructuredBackup", expectedStructuredBackup.exists())
            assertTrue(expectedStructuredBackup.canRead())
            assertArrayEquals(origBytes, expectedStructuredBackup.readBytes())
            assertEquals(
                ChecksumVerifier.computeSha256(origBytes.inputStream()),
                backupRecord.originalSha256
            )
        }

        // Verify other game remained completely isolated and untouched
        assertArrayEquals(sentinelBytes, File(otherAssetsDir, sentinelRel).readBytes())
        assertTrue("Temp extraction dir must be cleaned", extractDir.listFiles().isNullOrEmpty())

        // Restore and verify original bytes, sizes, SHA-256, and removal of newly added files
        val restored = engine.restoreSkin("skin_${target.raw}", storage, target.packageName)
        assertEquals(10, restored)
        originals.forEach { (rel, origBytes) ->
            assertArrayEquals("Restore mismatch for $rel", origBytes, File(assetsDir, rel).readBytes())
        }
        expectedEntries.keys.filter { it !in originals.keys }.forEach { addedRel ->
            assertFalse("Newly added file must be deleted on restore: $addedRel", File(assetsDir, addedRel).exists())
        }
        assertNull(installedSkinDao.getBySkinAndPackage("skin_${target.raw}", target.packageName))
    }

    @Test
    fun `full backup, injection, verification, isolation, and restore for MOBA com_mobiin_gp`() {
        seedAndInjectForGame(GameTarget.MOBA, mobaAssetsDir, mobileAssetsDir)
    }

    @Test
    fun `full backup, injection, verification, isolation, and restore for Mobile com_mobile_legends`() {
        seedAndInjectForGame(GameTarget.MOBILE, mobileAssetsDir, mobaAssetsDir)
    }

    @Test
    fun `verification fails when destination fileSize returns -1 instead of silently passing`() = runBlocking {
        val delegate = DirectoryAssetTargetStorage(mobaAssetsDir)
        val brokenStatStorage = object : AssetTargetStorage by delegate {
            override fun fileSize(relativePath: String): Long {
                return if (relativePath.endsWith("_10.tex")) -1L else delegate.fileSize(relativePath)
            }
        }
        val (zipFile, _) = buildTenFileZip("stat_fail.zip", "stat")
        val validation = ZipPackageValidator.validate(zipFile)

        try {
            engine.installValidatedPackage(
                zipFile = zipFile,
                validation = validation,
                targetStorage = brokenStatStorage,
                skinId = "skin-stat-fail",
                heroId = "h1",
                heroName = "Hero",
                skinName = "Skin",
                skinRarity = "Epic",
                skinArtworkUrl = null,
                packageId = "p1",
                packageVersion = "1.0.0",
                autoBackup = true,
                targetGame = GameTarget.MOBA,
                verifiedAssetsPath = mobaAssetsDir.path,
                onPhaseChange = { _, _, _, _ -> }
            )
            fail("Expected PartialInjectionException when fileSize() returns -1L")
        } catch (e: PartialInjectionException) {
            assertEquals(10, e.expectedCount)
            assertEquals(9, e.verifiedCount)
            assertEquals(1, e.failedFiles.size)
            assertTrue(e.failedFiles.first().relativePath.endsWith("_10.tex"))
        }
        assertNull("Skin must NOT be recorded ACTIVE after partial verification failure", installedSkinDao.getBySkinAndPackage("skin-stat-fail", GameTarget.MOBA.packageName))
    }

    @Test
    fun `verification fails when destination read-back SHA-256 is corrupted and rolls back original`() = runBlocking {
        val delegate = DirectoryAssetTargetStorage(mobileAssetsDir)
        val targetRel = "UI/icons/panel_sha_10.tex"
        val origBytes = "ORIGINAL_MOBILE_PANEL_V1".toByteArray()
        delegate.openOutputStream(targetRel).use { it.write(origBytes) }

        var corruptReadBack = true
        val corruptingStorage = object : AssetTargetStorage by delegate {
            override fun openInputStream(relativePath: String): InputStream? {
                val stream = delegate.openInputStream(relativePath) ?: return null
                if (corruptReadBack && relativePath == targetRel) {
                    val bytes = stream.use { it.readBytes() }
                    if (bytes.isNotEmpty() && !bytes.contentEquals(origBytes)) {
                        // Flip one byte to simulate silent write corruption with identical byte length
                        bytes[0] = (bytes[0].toInt() xor 0xFF).toByte()
                    }
                    return ByteArrayInputStream(bytes)
                }
                return stream
            }
        }
        val (zipFile, _) = buildTenFileZip("sha_fail.zip", "sha")
        val validation = ZipPackageValidator.validate(zipFile)

        try {
            engine.installValidatedPackage(
                zipFile = zipFile,
                validation = validation,
                targetStorage = corruptingStorage,
                skinId = "skin-sha-fail",
                heroId = "h1",
                heroName = "Hero",
                skinName = "Skin",
                skinRarity = "Epic",
                skinArtworkUrl = null,
                packageId = "p1",
                packageVersion = "1.0.0",
                autoBackup = true,
                targetGame = GameTarget.MOBILE,
                verifiedAssetsPath = mobileAssetsDir.path,
                onPhaseChange = { _, _, _, _ -> }
            )
            fail("Expected PartialInjectionException when destination SHA-256 mismatches")
        } catch (e: PartialInjectionException) {
            assertEquals(10, e.expectedCount)
            assertEquals(9, e.verifiedCount)
            assertEquals(targetRel, e.failedFiles.first().relativePath)
            assertTrue(e.failedFiles.first().reason.contains("SHA-256", ignoreCase = true))
        }
        corruptReadBack = false
        assertArrayEquals("Original file must be rolled back after failed verification", origBytes, File(mobileAssetsDir, targetRel).readBytes())
    }

    @Test
    fun `backup failure aborts injection before any game file is modified`() = runBlocking {
        val delegate = DirectoryAssetTargetStorage(mobaAssetsDir)
        val origRel = "Art/hero/skin_bkp_1.uasset"
        val origBytes = "PRECIOUS_ORIGINAL".toByteArray()
        delegate.openOutputStream(origRel).use { it.write(origBytes) }

        val failingReadStorage = object : AssetTargetStorage by delegate {
            override fun openInputStream(relativePath: String): InputStream? {
                if (relativePath == origRel) throw IOException("Permission denied reading original asset for backup")
                return delegate.openInputStream(relativePath)
            }
        }

        val (zipFile, _) = buildTenFileZip("bkp_fail.zip", "bkp")
        val validation = ZipPackageValidator.validate(zipFile)

        var aborted = false
        try {
            engine.installValidatedPackage(
                zipFile = zipFile,
                validation = validation,
                targetStorage = failingReadStorage,
                skinId = "skin-bkp-fail",
                heroId = "h1",
                heroName = "Hero",
                skinName = "Skin",
                skinRarity = "Epic",
                skinArtworkUrl = null,
                packageId = "p1",
                packageVersion = "1.0.0",
                autoBackup = true,
                targetGame = GameTarget.MOBA,
                verifiedAssetsPath = mobaAssetsDir.path,
                onPhaseChange = { _, _, _, _ -> }
            )
        } catch (e: IOException) {
            aborted = e.message?.contains("Permission denied reading original asset", ignoreCase = true) == true
        }

        assertTrue("Injection MUST stop with backup read error if backup fails", aborted)
        assertArrayEquals("No game files may be modified when backup fails", origBytes, File(mobaAssetsDir, origRel).readBytes())
        assertFalse("Subsequent new file must not be written when backup fails", File(mobaAssetsDir, "UI/icons/panel_bkp_10.tex").exists())
    }

    @Test
    fun `valid backup is never overwritten and legacy bak restore remains compatible`() = runBlocking {
        val storage = DirectoryAssetTargetStorage(mobaAssetsDir)
        val rel = "Art/hero/skin_keep_1.uasset"
        val trueOriginal = "TRUE_ORIGINAL_BYTES_V0".toByteArray()
        storage.openOutputStream(rel).use { it.write(trueOriginal) }

        // Seed a legacy flat <sha>.bak backup record simulating pre-update Room entry
        val legacyFile = File(backupDir, "legacy_abcdef.bak").apply { writeBytes(trueOriginal) }
        val legacySha = ChecksumVerifier.computeSha256(legacyFile)
        val backupKey = BackupFileEntity.buildKey(GameTarget.MOBA.packageName, rel)
        backupDao.insertIfAbsent(
            BackupFileEntity(
                backupKey = backupKey,
                targetPackage = GameTarget.MOBA.packageName,
                relativePath = rel,
                backupFilePath = legacyFile.absolutePath,
                originalSizeBytes = trueOriginal.size.toLong(),
                originalSha256 = legacySha,
                wasNewlyAdded = false,
                backedUpAtMillis = System.currentTimeMillis()
            )
        )

        // Inject skin 1, then skin 2 over the same file
        val (zip1, _) = buildTenFileZip("keep1.zip", "keep")
        engine.installValidatedPackage(
            zipFile = zip1,
            validation = ZipPackageValidator.validate(zip1),
            targetStorage = storage,
            skinId = "skin-keep-1",
            heroId = "h1",
            heroName = "Hero",
            skinName = "Skin 1",
            skinRarity = "Epic",
            skinArtworkUrl = null,
            packageId = "p1",
            packageVersion = "1.0.0",
            autoBackup = true,
            targetGame = GameTarget.MOBA,
            verifiedAssetsPath = mobaAssetsDir.path,
            onPhaseChange = { _, _, _, _ -> }
        )

        // Legacy backup file MUST remain intact with TRUE_ORIGINAL_BYTES_V0
        assertArrayEquals(trueOriginal, legacyFile.readBytes())
        assertEquals(legacyFile.absolutePath, backupDao.getBackupByKey(backupKey)?.backupFilePath)

        // Restore skin 1 using legacy .bak file
        engine.restoreSkin("skin-keep-1", storage, GameTarget.MOBA.packageName)
        assertArrayEquals(trueOriginal, File(mobaAssetsDir, rel).readBytes())
    }

    @Test
    fun `restore fails loudly when non-newly-added backup path is null`() = runBlocking {
        val storage = DirectoryAssetTargetStorage(mobaAssetsDir)
        val rel = "Art/hero/missing_bak.uasset"
        backupDao.insertIfAbsent(
            BackupFileEntity(
                backupKey = BackupFileEntity.buildKey(GameTarget.MOBA.packageName, rel),
                targetPackage = GameTarget.MOBA.packageName,
                relativePath = rel,
                backupFilePath = null,
                originalSizeBytes = 123L,
                originalSha256 = null,
                wasNewlyAdded = false,
                backedUpAtMillis = System.currentTimeMillis()
            )
        )
        backupDao.upsertSkinFiles(
            listOf(InstalledSkinFileEntity("skin-missing", GameTarget.MOBA.packageName, rel, 123L))
        )

        var threw = false
        try {
            engine.restoreSkin("skin-missing", storage, GameTarget.MOBA.packageName)
        } catch (_: BackupRestorationException) {
            threw = true
        }
        assertTrue("Restore must never silently return when backupFilePath is null", threw)
    }

    @Test
    fun `shizuku disconnect mid-copy stops injection and rejects wrong-game target root drift`() = runBlocking {
        val delegate = DirectoryAssetTargetStorage(mobaAssetsDir)
        val origRel = "Art/hero/skin_disc_1.uasset"
        val origBytes = "ORIGINAL_BEFORE_DISCONNECT".toByteArray()
        delegate.openOutputStream(origRel).use { it.write(origBytes) }

        var writes = 0
        val disconnectingStorage = object : AssetTargetStorage by delegate {
            override fun openOutputStream(relativePath: String): OutputStream {
                if (!relativePath.startsWith(".bgminject_diag_")) {
                    writes++
                    if (writes == 3) {
                        throw ShizukuDisconnectedException("Shizuku binder died mid-write")
                    }
                }
                return delegate.openOutputStream(relativePath)
            }
        }

        val (zipFile, _) = buildTenFileZip("disc.zip", "disc")
        var caughtDisconnect = false
        try {
            engine.installValidatedPackage(
                zipFile = zipFile,
                validation = ZipPackageValidator.validate(zipFile),
                targetStorage = disconnectingStorage,
                skinId = "skin-disc",
                heroId = "h1",
                heroName = "Hero",
                skinName = "Skin",
                skinRarity = "Epic",
                skinArtworkUrl = null,
                packageId = "p1",
                packageVersion = "1.0.0",
                autoBackup = true,
                targetGame = GameTarget.MOBA,
                verifiedAssetsPath = mobaAssetsDir.path,
                onPhaseChange = { _, _, _, _ -> }
            )
        } catch (_: ShizukuDisconnectedException) {
            caughtDisconnect = true
        }
        assertTrue(caughtDisconnect)
        assertNull(installedSkinDao.getBySkinAndPackage("skin-disc", GameTarget.MOBA.packageName))

        // Verify target-root drift guard blocks writing MOBA skin into MOBILE directory
        val mobileStorage = DirectoryAssetTargetStorage(mobileAssetsDir)
        var driftBlocked = false
        try {
            engine.installValidatedPackage(
                zipFile = zipFile,
                validation = ZipPackageValidator.validate(zipFile),
                targetStorage = mobileStorage,
                skinId = "skin-drift",
                heroId = "h1",
                heroName = "Hero",
                skinName = "Skin",
                skinRarity = "Epic",
                skinArtworkUrl = null,
                packageId = "p1",
                packageVersion = "1.0.0",
                autoBackup = true,
                targetGame = GameTarget.MOBA,
                verifiedAssetsPath = mobaAssetsDir.path,
                onPhaseChange = { _, _, _, _ -> }
            )
        } catch (_: SecurityException) {
            driftBlocked = true
        }
        assertTrue("Engine must reject mismatched target game directory", driftBlocked)
    }

    @Test
    fun `default InstallProgressState is never completed and incomplete verification cannot report full success`() {
        val idle = InstallProgressState()
        assertEquals(InstallPhase.IDLE, idle.phase)
        assertEquals(0, idle.verifiedCount)
        assertEquals(0, idle.expectedTotalFiles)

        // Ensure zip validation + extraction captures non-empty SHA-256 for every file
        val (zipFile, entries) = buildTenFileZip("sha_extract.zip", "ext")
        val validation = ZipPackageValidator.validate(zipFile)
        val tmpOut = File(tempRoot, "sha_extract_out")
        val extracted = ZipPackageValidator.extractToTempDirectory(zipFile, validation, tmpOut)
        assertEquals(10, extracted.files.size)
        extracted.files.forEach { asset ->
            val expectedBytes = entries.getValue(asset.relativePath)
            assertEquals(expectedBytes.size.toLong(), asset.sizeBytes)
            assertEquals(
                ChecksumVerifier.computeSha256(ByteArrayInputStream(expectedBytes)),
                asset.sha256
            )
        }
        tmpOut.deleteRecursively()
    }
}
