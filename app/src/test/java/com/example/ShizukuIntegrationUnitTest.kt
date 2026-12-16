package com.example

import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import com.example.core.model.GameDestinationStatus
import com.example.core.model.GameProcessCheckResult
import com.example.core.model.GameProcessState
import com.example.core.model.GameTarget
import com.example.core.model.ShizukuStatus
import com.example.data.local.BackupDao
import com.example.data.local.BackupFileEntity
import com.example.data.local.InstalledSkinDao
import com.example.data.local.InstalledSkinEntity
import com.example.data.local.InstalledSkinFileEntity
import com.example.data.shizuku.ShizukuDisconnectedException
import com.example.data.shizuku.ShizukuSafeFileEngine
import com.example.data.shizuku.ShizukuServiceClient
import com.example.data.storage.AssetTargetStorage
import com.example.data.storage.BackupAndInstallEngine
import com.example.data.storage.DirectoryAssetTargetStorage
import com.example.data.storage.InsufficientStorageException
import com.example.data.storage.ShizukuAssetTargetStorage
import com.example.data.storage.ZipPackageValidator
import com.example.data.storage.ZipValidationException
import com.example.shizuku.IShizukuFileService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private class TestInstalledSkinDao : InstalledSkinDao {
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

private class TestBackupDao : BackupDao {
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

private class FakeBinderAwareStorage(
    private val delegate: AssetTargetStorage,
    var failAfterWrites: Int = Int.MAX_VALUE,
    var binderDisconnected: Boolean = false
) : AssetTargetStorage {
    var writeCount = 0

    override fun exists(relativePath: String): Boolean {
        if (binderDisconnected) throw ShizukuDisconnectedException("Shizuku disconnected")
        return delegate.exists(relativePath)
    }

    override fun fileSize(relativePath: String): Long {
        if (binderDisconnected) throw ShizukuDisconnectedException("Shizuku disconnected")
        return delegate.fileSize(relativePath)
    }

    override fun openInputStream(relativePath: String): InputStream? {
        if (binderDisconnected) throw ShizukuDisconnectedException("Shizuku disconnected")
        return delegate.openInputStream(relativePath)
    }

    override fun openOutputStream(relativePath: String): OutputStream {
        if (binderDisconnected) throw ShizukuDisconnectedException("Shizuku disconnected")
        writeCount++
        if (writeCount > failAfterWrites) {
            binderDisconnected = true
            throw ShizukuDisconnectedException("Binder died mid-write at $relativePath")
        }
        return delegate.openOutputStream(relativePath)
    }

    override fun deleteFile(relativePath: String): Boolean {
        if (binderDisconnected) throw ShizukuDisconnectedException("Shizuku disconnected")
        return delegate.deleteFile(relativePath)
    }

    override fun hasWriteAccess(): Boolean = !binderDisconnected && delegate.hasWriteAccess()
    override fun describeRoot(): String = delegate.describeRoot()
    override fun listEntries(relativeDir: String): List<String> = delegate.listEntries(relativeDir)
    override fun availableTargetBytes(): Long = 512L * 1024L * 1024L
}

class ShizukuIntegrationUnitTest {

    private lateinit var tempRoot: File
    private lateinit var gameAssetsDir: File
    private lateinit var outsideDir: File
    private lateinit var backupDir: File

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("bgminject_shizuku_test").toFile()
        gameAssetsDir = File(tempRoot, "Android/data/com.mobiin.gp/files/dragon2017/assets").apply { mkdirs() }
        outsideDir = File(tempRoot, "outside_secret").apply { mkdirs() }
        backupDir = File(tempRoot, "backups/originals").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    @Test
    fun `userService enforces relative path confinement allows flexible folders and rejects traversal and symlinks`() {
        val service = ShizukuSafeFileEngine(gameAssetsDir)
        File(gameAssetsDir, "UI").mkdirs()
        File(gameAssetsDir, "UI/hud.uasset").writeText("HUD_DATA")
        File(gameAssetsDir, "AstClnPacl/nested").mkdirs()
        File(gameAssetsDir, "AstClnPacl/nested/data.pak").writeText("AST_DATA")
        File(outsideDir, "secret.txt").writeText("SECRET")

        // Valid relative paths across standard and custom asset folders
        val resolvedUi = service.resolveSafePath("UI/hud.uasset", allowRoot = false)
        assertEquals(File(gameAssetsDir, "UI/hud.uasset").canonicalFile, resolvedUi)
        val resolvedCustom = service.resolveSafePath("AstClnPacl/nested/data.pak", allowRoot = false)
        assertEquals(File(gameAssetsDir, "AstClnPacl/nested/data.pak").canonicalFile, resolvedCustom)
        assertTrue(service.exists("UI/hud.uasset"))
        assertTrue(service.isFile("AstClnPacl/nested/data.pak"))
        assertEquals(8L, service.fileSize("UI/hud.uasset"))
        assertEquals(listOf("hud.uasset"), service.listEntries("UI"))

        // Reject traversal, absolute paths, null bytes, backslashes, and internal diagnostic files
        val invalidWritePaths = listOf(
            "",
            "../outside_secret/secret.txt",
            "UI/../../outside_secret/secret.txt",
            "/storage/emulated/0/UI/hud.uasset",
            "C:\\UI\\hud.uasset",
            "UI\\hud.uasset",
            "UI/hud\u0000.uasset",
            "UI/./hud.uasset",
            "UI//hud.uasset"
        )
        for (bad in invalidWritePaths) {
            try {
                service.resolveSafePath(bad, allowRoot = false)
                fail("Expected SecurityException for invalid path: $bad")
            } catch (_: SecurityException) {
                // Expected
            }
        }

        // Reject live symlink escape outside target directory
        val liveLink = File(gameAssetsDir, "UI/escape_link").toPath()
        Files.createSymbolicLink(liveLink, outsideDir.toPath())
        try {
            service.resolveSafePath("UI/escape_link/secret.txt", allowRoot = false)
            fail("Expected SecurityException for symlink escape")
        } catch (_: SecurityException) {
            // Expected
        }

        // Reject dangling symlink
        val danglingLink = File(gameAssetsDir, "UI/dangling_link").toPath()
        Files.createSymbolicLink(danglingLink, File(outsideDir, "nonexistent_target").toPath())
        try {
            service.resolveSafePath("UI/dangling_link", allowRoot = false)
            fail("Expected SecurityException for dangling symlink")
        } catch (_: SecurityException) {
            // Expected
        }
    }

    @Test
    fun `userService deletes custom and standard confined files safely without allowing parent escape`() {
        val service = ShizukuSafeFileEngine(gameAssetsDir)
        File(gameAssetsDir, "AstClnPacl").mkdirs()
        val customFile = File(gameAssetsDir, "AstClnPacl/custom.bin").apply { writeText("CUSTOM") }
        File(gameAssetsDir, "Art").mkdirs()
        val artFile = File(gameAssetsDir, "Art/skin.tex").apply { writeText("REPLACEABLE") }
        val outsideSecret = File(outsideDir, "keep.ini").apply { writeText("KEEP_ME") }

        assertTrue(service.deleteFile("Art/skin.tex"))
        assertFalse(artFile.exists())
        assertTrue(service.deleteFile("AstClnPacl/custom.bin"))
        assertFalse(customFile.exists())

        try {
            service.deleteFile("../outside_secret/keep.ini")
            fail("Deleting outside target directory must be blocked")
        } catch (_: SecurityException) {
            // Expected
        }
        assertTrue(outsideSecret.exists())
    }

    @Test
    fun `zip validator accepts UI Audio Art AstClnPacl nested and root files while blocking unsafe entries`() {
        for (entryPath in listOf("UI/sample.dat", "Audio/voice.bnk", "Art/skin.tex", "AstClnPacl/sub/item.dat", "manifest.json")) {
            val zip = File(tempRoot, "single_${entryPath.replace('/', '_')}.zip")
            ZipOutputStream(FileOutputStream(zip)).use { zos ->
                zos.putNextEntry(ZipEntry(entryPath))
                zos.write("PAYLOAD_$entryPath".toByteArray())
                zos.closeEntry()
            }
            val result = ZipPackageValidator.validate(zip)
            assertEquals(1, result.entries.size)
            assertEquals(entryPath, result.entries.first().normalizedRelativePath)
        }

        val absoluteZip = File(tempRoot, "abs.zip")
        ZipOutputStream(FileOutputStream(absoluteZip)).use { zos ->
            zos.putNextEntry(ZipEntry("/UI/bad.uasset"))
            zos.write("bad".toByteArray())
            zos.closeEntry()
        }
        var threwAbs = false
        try {
            ZipPackageValidator.validate(absoluteZip)
        } catch (_: ZipValidationException) {
            threwAbs = true
        }
        assertTrue(threwAbs)
    }

    @Test
    fun `shizukuAssetTargetStorage wraps binder RemoteException as ShizukuDisconnectedException`() {
        val backing = ShizukuSafeFileEngine(gameAssetsDir)
        File(gameAssetsDir, "UI").mkdirs()
        File(gameAssetsDir, "UI/a.uasset").writeText("12345")

        var binderBroken = false
        var failureNotified = false

        val fakeRemote = object : IShizukuFileService {
            override fun asBinder(): IBinder = throw UnsupportedOperationException()
            override fun destroy() {}
            override fun healthCheck(): Bundle = Bundle().apply {
                putBoolean(com.example.data.shizuku.ShizukuFileUserService.KEY_HEALTH_OK, true)
                putString(
                    com.example.data.shizuku.ShizukuFileUserService.KEY_INTERFACE_DESCRIPTOR,
                    IShizukuFileService.DESCRIPTOR
                )
                putInt(com.example.data.shizuku.ShizukuFileUserService.KEY_UID, 2000)
            }
            override fun verifyTargetAccess(): Bundle = backing.verifyTargetAccessBundle()
            override fun verifyTargetAccessForPackage(packageName: String): Bundle = backing.verifyTargetAccessBundle()
            override fun inspectGameDestination(packageName: String): Bundle = backing.verifyTargetAccessBundle()
            override fun exists(relativePath: String): Boolean {
                if (binderBroken) throw DeadObjectException("Simulated binder death")
                return backing.exists(relativePath)
            }
            override fun isFile(relativePath: String): Boolean {
                if (binderBroken) throw DeadObjectException("Simulated binder death")
                return backing.isFile(relativePath)
            }
            override fun fileSize(relativePath: String): Long {
                if (binderBroken) throw RemoteException("Simulated remote failure")
                return backing.fileSize(relativePath)
            }
            override fun listEntries(relativeDir: String): List<String> = backing.listEntries(relativeDir)
            override fun openRead(relativePath: String, transferId: String): ParcelFileDescriptor =
                throw UnsupportedOperationException()
            override fun openWrite(relativePath: String, transferId: String): ParcelFileDescriptor =
                throw UnsupportedOperationException()
            override fun awaitTransfer(transferId: String): Long = 0L
            override fun deleteFile(relativePath: String): Boolean {
                if (binderBroken) throw DeadObjectException("Simulated binder death")
                return backing.deleteFile(relativePath)
            }
            override fun availableTargetBytes(): Long = 100_000_000L
            override fun checkPackageRunning(packageName: String): Bundle =
                throw UnsupportedOperationException()
        }

        val client = object : ShizukuServiceClient {
            override val statusFlow: StateFlow<ShizukuStatus> = MutableStateFlow(
                ShizukuStatus(
                    shizukuInstalled = true,
                    shizukuRunning = true,
                    permissionGranted = true,
                    userServiceConnected = true,
                    directoryExists = true,
                    directoryListable = true,
                    directoryReadable = true,
                    writeTestPassed = true,
                    readBackVerified = true,
                    deleteTestPassed = true,
                    resolvedAssetsPath = gameAssetsDir.path
                )
            )
            override fun currentStatus(): ShizukuStatus = statusFlow.value
            override fun isServiceConnected(): Boolean = !binderBroken
            override fun requireService(): IShizukuFileService = fakeRemote
            override fun setSelectedTargetGame(target: GameTarget) {}
            override fun refreshAccessProbe(target: GameTarget): ShizukuStatus = statusFlow.value
            override fun inspectGameDestination(target: GameTarget, isInstalled: Boolean): GameDestinationStatus =
                GameDestinationStatus(target = target, isInstalled = isInstalled, isAccessible = true, verifiedAssetsPath = gameAssetsDir.path)
            override fun checkTargetGameRunning(packageName: String): GameProcessCheckResult =
                GameProcessCheckResult(GameProcessState.NOT_RUNNING, "Closed")
            override fun onBinderFailure(error: Throwable) {
                failureNotified = true
            }
        }

        val storage = ShizukuAssetTargetStorage(client, GameTarget.MOBA, gameAssetsDir.path)
        assertTrue(storage.exists("UI/a.uasset"))
        assertEquals(5L, storage.fileSize("UI/a.uasset"))
        assertEquals(listOf("a.uasset"), storage.listEntries("UI"))

        binderBroken = true
        var threwDisconnected = false
        try {
            storage.exists("UI/a.uasset")
        } catch (_: ShizukuDisconnectedException) {
            threwDisconnected = true
        }
        assertTrue(threwDisconnected)
        assertTrue("onBinderFailure must be notified on RemoteException", failureNotified)
    }

    @Test
    fun `mid-install shizuku disconnect halts writes and preserves backups for post-reconnect restore`() = runBlocking {
        val realStorage = DirectoryAssetTargetStorage(gameAssetsDir)
        val origUi = "ORIG_UI_V1".toByteArray()
        val origAudio = "ORIG_AUDIO_V1".toByteArray()
        realStorage.openOutputStream("UI/one.uasset").use { it.write(origUi) }
        realStorage.openOutputStream("Audio/two.bnk").use { it.write(origAudio) }

        val zipFile = File(tempRoot, "two_files.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("UI/one.uasset"))
            zos.write("NEW_UI_V2".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("Audio/two.bnk"))
            zos.write("NEW_AUDIO_V2".toByteArray())
            zos.closeEntry()
        }
        val validation = ZipPackageValidator.validate(zipFile)

        val backupDao = TestBackupDao()
        val installedDao = TestInstalledSkinDao()
        val engine = BackupAndInstallEngine(
            backupRootDir = backupDir,
            backupDao = backupDao,
            installedSkinDao = installedDao,
            availableBytesProvider = { 512L * 1024L * 1024L }
        )

        // Simulate binder dying on the 2nd file write
        val flakyStorage = FakeBinderAwareStorage(realStorage, failAfterWrites = 1)
        var threwReconnectPrompt = false
        try {
            engine.installValidatedPackage(
                zipFile = zipFile,
                validation = validation,
                targetStorage = flakyStorage,
                skinId = "skin-disconnect",
                heroId = "hero-1",
                heroName = "Hero",
                skinName = "Skin",
                skinRarity = "Epic",
                skinArtworkUrl = null,
                packageId = "pkg-1",
                packageVersion = "1.0.0",
                autoBackup = true,
                targetGame = GameTarget.MOBA,
                verifiedAssetsPath = gameAssetsDir.path,
                onPhaseChange = { _, _, _, _ -> }
            )
        } catch (e: ShizukuDisconnectedException) {
            threwReconnectPrompt = e.message?.contains("Reconnect Shizuku", ignoreCase = true) == true
        }

        assertTrue("Should prompt user to reconnect Shizuku for rollback", threwReconnectPrompt)
        // 2nd file must NOT have been overwritten
        assertArrayEquals(origAudio, File(gameAssetsDir, "Audio/two.bnk").readBytes())
        // Backups recorded must still be preserved for recovery
        assertEquals(2, backupDao.getAllBackups().size)

        // After Shizuku reconnects, Restore All Originals restores the 1st overwritten file cleanly
        val reconnectedStorage = FakeBinderAwareStorage(realStorage, binderDisconnected = false)
        val restored = engine.restoreAllBackups { target ->
            if (target == GameTarget.MOBA) reconnectedStorage else error("Unexpected target $target")
        }
        assertEquals(2, restored)
        assertArrayEquals(origUi, File(gameAssetsDir, "UI/one.uasset").readBytes())
        assertArrayEquals(origAudio, File(gameAssetsDir, "Audio/two.bnk").readBytes())
        assertEquals(0, backupDao.getAllBackups().size)
    }

    @Test
    fun `probeTargetAccess performs real write read delete check and detects missing directory`() {
        val dataRoot = File(tempRoot, "Android/data")
        val engine = ShizukuSafeFileEngine(gameAssetsDir, externalDataRoot = dataRoot)
        val okProbe = engine.probeTargetAccess()
        assertTrue(okProbe.androidDataListable)
        assertTrue(okProbe.exists)
        assertTrue(okProbe.listable)
        assertTrue(okProbe.readable)
        assertTrue(okProbe.writable)
        assertTrue(okProbe.readBackVerified)
        assertTrue(okProbe.deleteVerified)
        val leftovers = gameAssetsDir.listFiles()?.filter { it.name.startsWith(".bgminject_probe_") }.orEmpty()
        assertTrue("Probe temp file must be removed after check", leftovers.isEmpty())

        val missingDir = File(tempRoot, "missing_game/files/dragon2017/assets")
        val missingEngine = ShizukuSafeFileEngine(missingDir, externalDataRoot = dataRoot)
        val failProbe = missingEngine.probeTargetAccess()
        assertFalse(failProbe.exists)
        assertFalse(failProbe.listable)
        assertFalse(failProbe.writable)
    }

    @Test
    fun `backupAndInstallEngine blocks install when target volume free space is insufficient`() = runBlocking {
        val realStorage = DirectoryAssetTargetStorage(gameAssetsDir)
        val lowTargetStorage = object : AssetTargetStorage by realStorage {
            override fun availableTargetBytes(): Long = 512L // Way below 20MB safety margin
        }

        val zipFile = File(tempRoot, "space_check.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("UI/test.uasset"))
            zos.write("HELLO".toByteArray())
            zos.closeEntry()
        }
        val validation = ZipPackageValidator.validate(zipFile)

        val engine = BackupAndInstallEngine(
            backupRootDir = backupDir,
            backupDao = TestBackupDao(),
            installedSkinDao = TestInstalledSkinDao(),
            availableBytesProvider = { 1024L * 1024L * 1024L }
        )

        var blocked = false
        try {
            engine.installValidatedPackage(
                zipFile = zipFile,
                validation = validation,
                targetStorage = lowTargetStorage,
                skinId = "skin-low-target",
                heroId = "hero-1",
                heroName = "Hero",
                skinName = "Skin",
                skinRarity = "Epic",
                skinArtworkUrl = null,
                packageId = "pkg-1",
                packageVersion = "1.0.0",
                autoBackup = true,
                targetGame = GameTarget.MOBA,
                verifiedAssetsPath = gameAssetsDir.path,
                onPhaseChange = { _, _, _, _ -> }
            )
        } catch (_: InsufficientStorageException) {
            blocked = true
        }
        assertTrue("Insufficient target-volume space must block installation", blocked)
    }
}
