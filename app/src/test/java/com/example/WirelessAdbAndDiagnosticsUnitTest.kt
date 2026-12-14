package com.example

import com.example.core.model.GameProcessCheckResult
import com.example.core.model.GameProcessState
import com.example.core.model.InstallPhase
import com.example.core.model.RecommendedBackendAction
import com.example.core.model.StorageCheckStep
import com.example.core.model.StorageDiagnosticErrorCode
import com.example.core.model.StorageDiagnosticReport
import com.example.core.model.StorageMode
import com.example.core.model.WirelessAdbStatus
import com.example.data.adb.AdbCommandResult
import com.example.data.adb.AdbDisconnectedException
import com.example.data.adb.AdbKeyStorage
import com.example.data.adb.AdbStatResult
import com.example.data.adb.AdbSyncSession
import com.example.data.adb.WirelessAdbClient
import com.example.data.local.BackupDao
import com.example.data.local.BackupFileEntity
import com.example.data.local.InstalledSkinDao
import com.example.data.local.InstalledSkinEntity
import com.example.data.local.InstalledSkinFileEntity
import com.example.data.storage.AssetTargetStorage
import com.example.data.storage.BackupAndInstallEngine
import com.example.data.storage.BackupRestorationException
import com.example.data.storage.ChecksumMismatchException
import com.example.data.storage.ClassifiedStorageException
import com.example.data.storage.DirectoryAssetTargetStorage
import com.example.data.storage.EmbeddedAdbAssetTargetStorage
import com.example.data.storage.GameRunningException
import com.example.data.storage.InstallFailureClassifier
import com.example.data.storage.InsufficientStorageException
import com.example.data.storage.StorageProbeRunner
import com.example.data.storage.ZipPackageValidator
import com.example.data.storage.ZipValidationException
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
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

private class MockSyncInstalledSkinDao : InstalledSkinDao {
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

private class MockSyncBackupDao : BackupDao {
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

class WirelessAdbAndDiagnosticsUnitTest {

    private lateinit var tempRoot: File
    private lateinit var gameAssetsDir: File
    private lateinit var backupDir: File

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("bgminject_adb_diag_test").toFile()
        gameAssetsDir = File(tempRoot, "Android/data/com.mobiin.gp/files/dragon2017/assets").apply { mkdirs() }
        backupDir = File(tempRoot, "backups/originals").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    @Test
    fun `adbKeyStorage generates and persists RSA 2048 keypair and valid X509 v3 certificate`() {
        val keyDir = File(tempRoot, "adb_keys")
        val keyStorage = AdbKeyStorage(keyDir)
        assertFalse(keyStorage.hasPersistedKeys())

        val generated = keyStorage.getOrCreateKeys()
        assertTrue(keyStorage.hasPersistedKeys())
        assertTrue(File(keyDir, "adbkey.pk8").exists())
        assertTrue(File(keyDir, "adbkey.cer").exists())

        val priv = generated.privateKey as RSAPrivateKey
        val pub = generated.certificate.publicKey as RSAPublicKey
        assertEquals(2048, pub.modulus.bitLength())
        assertEquals(pub.modulus, priv.modulus)
        generated.certificate.checkValidity()
        assertEquals("X.509", generated.certificate.type)
        assertTrue(generated.certificate.subjectX500Principal.name.contains("bgminject"))

        // Reload from disk and ensure identical keypair + certificate are returned
        val reloadedStorage = AdbKeyStorage(keyDir)
        assertTrue(reloadedStorage.hasPersistedKeys())
        val reloaded = reloadedStorage.getOrCreateKeys()
        assertArrayEquals(generated.privateKey.encoded, reloaded.privateKey.encoded)
        assertArrayEquals(generated.certificate.encoded, reloaded.certificate.encoded)
    }

    @Test
    fun `adbSyncSession supports streaming STAT LIST SEND and RECV over binary sync protocol`() {
        val remoteRoot = File(tempRoot, "sync_remote_root").apply { mkdirs() }
        File(remoteRoot, "UI").mkdirs()
        val largeSample = ByteArray(150 * 1024) { idx -> (idx % 251).toByte() }
        File(remoteRoot, "UI/existing.uasset").writeBytes(largeSample)

        fun newSyncPair(): Pair<AdbSyncSession, Thread> {
            val clientToServerOut = PipedOutputStream()
            val clientToServerIn = PipedInputStream(clientToServerOut, 64 * 1024)
            val serverToClientOut = PipedOutputStream()
            val serverToClientIn = PipedInputStream(serverToClientOut, 64 * 1024)
            val srv = thread {
                serveFakeAdbSync(clientToServerIn, serverToClientOut)
            }
            val session = AdbSyncSession(
                input = serverToClientIn,
                output = clientToServerOut,
                closeHandle = Closeable {
                    runCatching { clientToServerOut.close() }
                    runCatching { serverToClientIn.close() }
                }
            )
            return session to srv
        }

        val (sync1, srv1) = newSyncPair()
        sync1.use { sync ->
            val dirStat = sync.stat(remoteRoot.absolutePath)
            assertTrue(dirStat.exists)
            assertTrue(dirStat.isDirectory)

            val missingStat = sync.stat(File(remoteRoot, "missing.bin").absolutePath)
            assertFalse(missingStat.exists)

            val entries = sync.list(File(remoteRoot, "UI").absolutePath)
            assertEquals(1, entries.size)
            assertEquals("existing.uasset", entries[0].name)
            assertEquals(largeSample.size.toLong(), entries[0].size)

            // Streaming RECV (> 2 sync chunks)
            val receivedBytes = sync.openReceiveStream(File(remoteRoot, "UI/existing.uasset").absolutePath).use {
                it.readBytes()
            }
            assertArrayEquals(largeSample, receivedBytes)
        }
        srv1.join(3000)

        // Chunked streaming SEND (> 2 sync chunks) on dedicated stream
        val (sync2, srv2) = newSyncPair()
        val uploadTarget = File(remoteRoot, "Art/uploaded.tex").apply { parentFile?.mkdirs() }
        val uploadPayload = ByteArray(140 * 1024) { idx -> ((idx * 7) % 199).toByte() }
        sync2.openSendStream(uploadTarget.absolutePath, AdbSyncSession.DEFAULT_FILE_MODE).use { out ->
            out.write(uploadPayload)
        }
        assertArrayEquals(uploadPayload, uploadTarget.readBytes())
        srv2.join(3000)
    }

    @Test
    fun `embeddedAdbAssetTargetStorage enforces path confinement category rules df parsing and disconnect wrapping`() {
        var connected = true
        val dfOutput = mutableListOf(
            "/dev/fuse 12345678 2345678 4096000 30% /storage/emulated"
        )
        val adbClient = object : WirelessAdbClient {
            override val statusFlow: StateFlow<WirelessAdbStatus> = MutableStateFlow(
                WirelessAdbStatus(
                    isPaired = true,
                    isConnected = true,
                    shellConnected = true,
                    directoryExists = true,
                    directoryListable = true,
                    directoryReadable = true,
                    writeTestPassed = true,
                    readBackVerified = true,
                    deleteTestPassed = true,
                    availableTargetBytes = 512L * 1024L * 1024L
                )
            )
            override fun currentStatus(): WirelessAdbStatus = statusFlow.value
            override fun isConnected(): Boolean = connected
            override fun adbUid(): Int = 2000
            override fun openSyncSession(): AdbSyncSession {
                if (!connected) throw AdbDisconnectedException("Local ADB disconnected")
                throw UnsupportedOperationException("Not opened for static path tests")
            }
            override fun runConfinedShell(command: String): AdbCommandResult {
                if (!connected) throw AdbDisconnectedException("Local ADB disconnected")
                return AdbCommandResult(0, dfOutput.joinToString("\n"))
            }
            override fun onConnectionLost(error: Throwable): AdbDisconnectedException =
                AdbDisconnectedException("Lost connection", StorageDiagnosticErrorCode.ADB_CONNECTION_FAILED, error)
            override fun refreshAccessProbe(): StorageDiagnosticReport =
                StorageDiagnosticReport(StorageMode.LOCAL_ADB, emptyList())
            override fun checkTargetGameRunning(packageName: String): GameProcessCheckResult =
                GameProcessCheckResult(GameProcessState.NOT_RUNNING, "Closed")
        }

        val storage = EmbeddedAdbAssetTargetStorage(adbClient)

        // Safe resolution inside UI/Audio/Art
        assertEquals(
            "/storage/emulated/0/Android/data/com.mobiin.gp/files/dragon2017/assets/UI/hud.uasset",
            storage.resolveSafeRemotePath("UI/hud.uasset", requireCategoryPrefix = true, allowRoot = false)
        )

        // Rejected unsafe paths
        val invalid = listOf(
            "",
            "../other.txt",
            "UI/../../secret",
            "/etc/passwd",
            "C:\\UI\\test",
            "UI\\test",
            "UI/bad\u0000name",
            "Config/settings.ini",
            ".bgminject_diag_bad/sub"
        )
        for (bad in invalid) {
            try {
                storage.resolveSafeRemotePath(bad, requireCategoryPrefix = true, allowRoot = false)
                fail("Expected SecurityException for: $bad")
            } catch (_: SecurityException) {
                // expected
            }
        }

        // Single-line df -k parse
        assertEquals(4096000L * 1024L, storage.availableTargetBytes())

        // Wrapped 2-line df -k output where tail -n 1 returns 5 tokens
        dfOutput.clear()
        dfOutput.add("2000000 500000 1024000 50% /storage/emulated")
        assertEquals(1024000L * 1024L, storage.availableTargetBytes())

        // Disconnected ADB state surfaces AdbDisconnectedException
        connected = false
        try {
            storage.listEntries("UI")
            fail("Expected AdbDisconnectedException when ADB is disconnected")
        } catch (_: AdbDisconnectedException) {
            // expected
        }
    }

    @Test
    fun `storageProbeRunner runs all 8 real checks cleans up temp file and classifies each failure accurately`() {
        val direct = DirectoryAssetTargetStorage(gameAssetsDir)
        val okReport = StorageProbeRunner.runEndToEndProbe(
            backend = StorageMode.LOCAL_ADB,
            storage = direct,
            connectionOk = true,
            connectionDetail = "ADB connected",
            directoryExistsCheck = { gameAssetsDir.exists() && gameAssetsDir.isDirectory }
        )
        assertTrue(okReport.allPassed)
        assertEquals(8, okReport.steps.size)
        assertTrue(okReport.availableBytes > 0L)
        val leftover = gameAssetsDir.listFiles()?.filter { it.name.startsWith(".bgminject_diag_") }.orEmpty()
        assertTrue("Probe temp file must always be removed", leftover.isEmpty())

        // Missing directory
        val missingReport = StorageProbeRunner.runEndToEndProbe(
            backend = StorageMode.SHIZUKU,
            storage = direct,
            connectionOk = true,
            directoryExistsCheck = { false }
        )
        assertFalse(missingReport.allPassed)
        assertEquals(StorageDiagnosticErrorCode.GAME_DIRECTORY_MISSING, missingReport.errorCode)
        assertFalse(missingReport.stepPassed(StorageCheckStep.DIRECTORY_EXISTS))

        // Listable & readable, but file creation blocked (and finally cleans nothing/handles IOException)
        File(gameAssetsDir, "UI").mkdirs()
        File(gameAssetsDir, "sample.txt").writeText("READ_OK")
        val createBlockedStorage = object : AssetTargetStorage by direct {
            override fun openOutputStream(relativePath: String): OutputStream {
                throw IOException("EACCES Permission denied creating file")
            }
        }
        val createBlockedReport = StorageProbeRunner.runEndToEndProbe(
            backend = StorageMode.LOCAL_ADB,
            storage = createBlockedStorage,
            connectionOk = true,
            directoryExistsCheck = { true }
        )
        assertFalse(createBlockedReport.allPassed)
        assertEquals(StorageDiagnosticErrorCode.FILE_CREATION_BLOCKED, createBlockedReport.errorCode)
        assertTrue(createBlockedReport.stepPassed(StorageCheckStep.READ_ACCESS))
        assertFalse(createBlockedReport.stepPassed(StorageCheckStep.WRITE_TEST))

        // Write succeeds, but delete blocked — verify DELETE_TEST fails cleanly
        val deleteBlockedStorage = object : AssetTargetStorage by direct {
            override fun deleteFile(relativePath: String): Boolean = false
        }
        val deleteBlockedReport = StorageProbeRunner.runEndToEndProbe(
            backend = StorageMode.SAF,
            storage = deleteBlockedStorage,
            connectionOk = true,
            directoryExistsCheck = { true }
        )
        assertFalse(deleteBlockedReport.allPassed)
        assertEquals(StorageDiagnosticErrorCode.FILE_DELETION_BLOCKED, deleteBlockedReport.errorCode)
        assertTrue(deleteBlockedReport.stepPassed(StorageCheckStep.WRITE_TEST))
        assertTrue(deleteBlockedReport.stepPassed(StorageCheckStep.READ_BACK_VERIFY))
        assertFalse(deleteBlockedReport.stepPassed(StorageCheckStep.DELETE_TEST))
        // Clean up the file created during the delete-blocked test
        gameAssetsDir.listFiles()?.filter { it.name.startsWith(".bgminject_diag_") }?.forEach { it.delete() }
    }

    @Test
    fun `installFailureClassifier covers all 17 specified failure cases with honest recovery metadata`() {
        data class CaseSpec(
            val error: Throwable,
            val phase: InstallPhase,
            val backend: StorageMode?,
            val zipCached: Boolean,
            val filesTouched: Boolean,
            val expectedCode: StorageDiagnosticErrorCode,
            val expectedAction: RecommendedBackendAction
        )

        val cases = listOf(
            CaseSpec(
                ClassifiedStorageException(StorageDiagnosticErrorCode.SHIZUKU_NOT_RUNNING, "Shizuku not running"),
                InstallPhase.VERIFYING_PACKAGE, StorageMode.SHIZUKU, false, false,
                StorageDiagnosticErrorCode.SHIZUKU_NOT_RUNNING, RecommendedBackendAction.RECONNECT_SHIZUKU
            ),
            CaseSpec(
                ClassifiedStorageException(StorageDiagnosticErrorCode.SHIZUKU_PERMISSION_DENIED, "Permission denied"),
                InstallPhase.VERIFYING_PACKAGE, StorageMode.SHIZUKU, false, false,
                StorageDiagnosticErrorCode.SHIZUKU_PERMISSION_DENIED, RecommendedBackendAction.AUTHORIZE_SHIZUKU
            ),
            CaseSpec(
                ClassifiedStorageException(StorageDiagnosticErrorCode.SHIZUKU_USERSERVICE_FAILED, "UserService failed"),
                InstallPhase.VERIFYING_PACKAGE, StorageMode.SHIZUKU, false, false,
                StorageDiagnosticErrorCode.SHIZUKU_USERSERVICE_FAILED, RecommendedBackendAction.RECONNECT_SHIZUKU
            ),
            CaseSpec(
                ClassifiedStorageException(StorageDiagnosticErrorCode.WIRELESS_DEBUGGING_DISABLED, "Wireless Debugging disabled"),
                InstallPhase.VERIFYING_PACKAGE, StorageMode.LOCAL_ADB, false, false,
                StorageDiagnosticErrorCode.WIRELESS_DEBUGGING_DISABLED, RecommendedBackendAction.CONNECT_ADB
            ),
            CaseSpec(
                ClassifiedStorageException(StorageDiagnosticErrorCode.PAIRING_FAILED, "Pairing failed"),
                InstallPhase.VERIFYING_PACKAGE, StorageMode.LOCAL_ADB, false, false,
                StorageDiagnosticErrorCode.PAIRING_FAILED, RecommendedBackendAction.PAIR_ADB
            ),
            CaseSpec(
                ClassifiedStorageException(StorageDiagnosticErrorCode.PAIRING_CODE_INVALID_OR_EXPIRED, "Expired pairing code"),
                InstallPhase.VERIFYING_PACKAGE, StorageMode.LOCAL_ADB, false, false,
                StorageDiagnosticErrorCode.PAIRING_CODE_INVALID_OR_EXPIRED, RecommendedBackendAction.PAIR_ADB
            ),
            CaseSpec(
                AdbDisconnectedException("ADB connect timed out", StorageDiagnosticErrorCode.ADB_CONNECTION_FAILED),
                InstallPhase.VERIFYING_PACKAGE, StorageMode.LOCAL_ADB, false, false,
                StorageDiagnosticErrorCode.ADB_CONNECTION_FAILED, RecommendedBackendAction.CONNECT_ADB
            ),
            CaseSpec(
                AdbDisconnectedException("ADB authorization rejected", StorageDiagnosticErrorCode.ADB_AUTH_REJECTED),
                InstallPhase.VERIFYING_PACKAGE, StorageMode.LOCAL_ADB, false, false,
                StorageDiagnosticErrorCode.ADB_AUTH_REJECTED, RecommendedBackendAction.PAIR_ADB
            ),
            CaseSpec(
                ClassifiedStorageException(StorageDiagnosticErrorCode.GAME_DIRECTORY_MISSING, "Missing game dir"),
                InstallPhase.VERIFYING_PACKAGE, StorageMode.LOCAL_ADB, false, false,
                StorageDiagnosticErrorCode.GAME_DIRECTORY_MISSING, RecommendedBackendAction.OPEN_SETTINGS
            ),
            CaseSpec(
                ClassifiedStorageException(StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE, "Readable only"),
                InstallPhase.VERIFYING_PACKAGE, StorageMode.SAF, true, false,
                StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE, RecommendedBackendAction.OPEN_SETTINGS
            ),
            CaseSpec(
                ClassifiedStorageException(StorageDiagnosticErrorCode.FILE_CREATION_BLOCKED, "Creation blocked"),
                InstallPhase.EXTRACTING, StorageMode.SAF, true, false,
                StorageDiagnosticErrorCode.FILE_CREATION_BLOCKED, RecommendedBackendAction.OPEN_SETTINGS
            ),
            CaseSpec(
                ClassifiedStorageException(StorageDiagnosticErrorCode.FILE_DELETION_BLOCKED, "Deletion blocked"),
                InstallPhase.VERIFYING_PACKAGE, StorageMode.SAF, true, false,
                StorageDiagnosticErrorCode.FILE_DELETION_BLOCKED, RecommendedBackendAction.OPEN_SETTINGS
            ),
            CaseSpec(
                InsufficientStorageException("Free up 120 MB"),
                InstallPhase.BACKING_UP, StorageMode.LOCAL_ADB, true, false,
                StorageDiagnosticErrorCode.INSUFFICIENT_STORAGE, RecommendedBackendAction.NONE
            ),
            CaseSpec(
                GameRunningException("com.mobiin.gp is running"),
                InstallPhase.VERIFYING_PACKAGE, StorageMode.LOCAL_ADB, true, false,
                StorageDiagnosticErrorCode.GAME_RUNNING, RecommendedBackendAction.NONE
            ),
            CaseSpec(
                AdbDisconnectedException("ADB dropped mid-write"),
                InstallPhase.EXTRACTING, StorageMode.LOCAL_ADB, true, true,
                StorageDiagnosticErrorCode.CONNECTION_LOST_DURING_INSTALL, RecommendedBackendAction.CONNECT_ADB
            ),
            CaseSpec(
                IOException("Stream reset mid extraction"),
                InstallPhase.EXTRACTING, StorageMode.LOCAL_ADB, true, true,
                StorageDiagnosticErrorCode.INSTALLATION_INTERRUPTED, RecommendedBackendAction.OPEN_SETTINGS
            ),
            CaseSpec(
                BackupRestorationException("Rollback failed on 1 file", restoredCount = 1, failedCount = 1),
                InstallPhase.EXTRACTING, StorageMode.SHIZUKU, true, true,
                StorageDiagnosticErrorCode.BACKUP_RESTORATION_FAILED, RecommendedBackendAction.OPEN_SETTINGS
            ),
            CaseSpec(
                ChecksumMismatchException("SHA mismatch"),
                InstallPhase.VERIFYING_CHECKSUM, StorageMode.SHIZUKU, false, false,
                StorageDiagnosticErrorCode.CHECKSUM_MISMATCH, RecommendedBackendAction.NONE
            )
        )

        for (spec in cases) {
            val diag = InstallFailureClassifier.classify(
                throwable = spec.error,
                failedPhase = spec.phase,
                activeBackend = spec.backend,
                zipPreservedInCache = spec.zipCached,
                gameFilesWereTouched = spec.filesTouched
            )
            assertEquals("Wrong code for ${spec.expectedCode}", spec.expectedCode, diag.code)
            assertEquals("Wrong action for ${spec.expectedCode}", spec.expectedAction, diag.recommendedAction)
            assertEquals(spec.zipCached, diag.zipPreservedInCache)
            assertTrue(diag.title.isNotBlank())
            assertTrue(diag.whatHappened.isNotBlank())
            assertTrue(diag.possibleCauses.isNotEmpty())
            assertTrue(diag.nextSteps.isNotEmpty())
            assertTrue(diag.gameFilesModified.isNotBlank())
        }
    }

    @Test
    fun `adb mid-install disconnect stops writes immediately and never switches backends`() = runBlocking {
        val realStorage = DirectoryAssetTargetStorage(gameAssetsDir)
        val origUi = "ORIG_UI".toByteArray()
        val origArt = "ORIG_ART".toByteArray()
        realStorage.openOutputStream("UI/a.uasset").use { it.write(origUi) }
        realStorage.openOutputStream("Art/b.tex").use { it.write(origArt) }

        val zipFile = File(tempRoot, "adb_two_files.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("UI/a.uasset"))
            zos.write("NEW_UI".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("Art/b.tex"))
            zos.write("NEW_ART".toByteArray())
            zos.closeEntry()
        }
        val validation = ZipPackageValidator.validate(zipFile)

        var writes = 0
        var disconnected = false
        val flakyAdbStorage = object : AssetTargetStorage by realStorage {
            override fun openOutputStream(relativePath: String): OutputStream {
                if (disconnected) throw AdbDisconnectedException("Local ADB disconnected")
                writes++
                if (writes > 1) {
                    disconnected = true
                    throw AdbDisconnectedException("Local ADB socket closed")
                }
                return realStorage.openOutputStream(relativePath)
            }

            override fun deleteFile(relativePath: String): Boolean {
                if (disconnected) throw AdbDisconnectedException("Local ADB disconnected")
                return realStorage.deleteFile(relativePath)
            }
        }

        val engine = BackupAndInstallEngine(
            backupRootDir = backupDir,
            backupDao = MockSyncBackupDao(),
            installedSkinDao = MockSyncInstalledSkinDao(),
            availableBytesProvider = { 512L * 1024L * 1024L }
        )

        var caughtAdbDisconnect = false
        try {
            engine.installValidatedPackage(
                zipFile = zipFile,
                validation = validation,
                targetStorage = flakyAdbStorage,
                skinId = "skin-adb-drop",
                heroId = "hero-1",
                heroName = "Hero",
                skinName = "Skin",
                skinRarity = "Epic",
                skinArtworkUrl = null,
                packageId = "pkg-adb",
                packageVersion = "1.0.0",
                autoBackup = true,
                onPhaseChange = { _, _, _, _ -> }
            )
        } catch (e: AdbDisconnectedException) {
            caughtAdbDisconnect = e.message?.contains("Reconnect Local ADB", ignoreCase = true) == true
        }

        assertTrue("Mid-install ADB disconnect must bubble cleanly without fallback", caughtAdbDisconnect)
        assertArrayEquals(origArt, File(gameAssetsDir, "Art/b.tex").readBytes())
    }

    @Test
    fun `storageMode exposes only three independent methods and requires shell connection for Local ADB readiness`() {
        assertEquals(
            listOf(StorageMode.SHIZUKU, StorageMode.LOCAL_ADB, StorageMode.SAF),
            StorageMode.entries
        )
        assertEquals(StorageMode.LOCAL_ADB, StorageMode.fromRaw("local_adb"))
        assertEquals(StorageMode.LOCAL_ADB, StorageMode.fromRaw("wireless_adb"))
        assertEquals(null, StorageMode.fromRaw("auto"))

        val tlsOnly = WirelessAdbStatus(
            androidVersionSupported = true,
            isPaired = true,
            isConnected = true,
            shellConnected = false,
            directoryExists = true,
            directoryListable = true,
            directoryReadable = true,
            writeTestPassed = true,
            readBackVerified = true,
            deleteTestPassed = true
        )
        assertFalse("Local ADB must not report ready without active ADB shell session", tlsOnly.gameDirectoryAccessible)
        assertFalse("Local ADB must not report ready without active ADB shell session", tlsOnly.isFullyReady)

        val fullReady = tlsOnly.copy(shellConnected = true)
        assertTrue(fullReady.gameDirectoryAccessible)
        assertTrue(fullReady.isFullyReady)
    }

    @Test
    fun `zip validator accepts optional UI Audio Art combinations and rejects empty packages`() {
        val uiAndArtZip = File(tempRoot, "ui_art_only.zip")
        ZipOutputStream(FileOutputStream(uiAndArtZip)).use { zos ->
            zos.putNextEntry(ZipEntry("UI/hud.uasset"))
            zos.write("ui".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("Art/tex.uasset"))
            zos.write("art".toByteArray())
            zos.closeEntry()
        }
        val res = ZipPackageValidator.validate(uiAndArtZip)
        assertEquals(setOf("UI", "Art"), res.detectedFolders)
        assertEquals(setOf("Audio"), res.missingFolders)

        val emptyDirZip = File(tempRoot, "dirs_only.zip")
        ZipOutputStream(FileOutputStream(emptyDirZip)).use { zos ->
            zos.putNextEntry(ZipEntry("UI/"))
            zos.closeEntry()
        }
        try {
            ZipPackageValidator.validate(emptyDirZip)
            fail("ZIP with zero files must be rejected")
        } catch (_: ZipValidationException) {
            // expected
        }
    }

    private fun serveFakeAdbSync(input: InputStream, output: OutputStream) {
        fun readExact(len: Int): ByteArray {
            val buf = ByteArray(len)
            var off = 0
            while (off < len) {
                val n = input.read(buf, off, len - off)
                if (n <= 0) throw EOFException("Closed")
                off += n
            }
            return buf
        }

        fun readLeInt(): Int = ByteBuffer.wrap(readExact(4)).order(ByteOrder.LITTLE_ENDIAN).int

        fun writeLeInt(v: Int) {
            output.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
        }

        try {
            while (true) {
                val idBytes = ByteArray(4)
                val first = input.read()
                if (first < 0) break
                idBytes[0] = first.toByte()
                val rest = readExact(3)
                System.arraycopy(rest, 0, idBytes, 1, 3)
                val cmd = String(idBytes, Charsets.US_ASCII)
                val arg = readLeInt()
                when (cmd) {
                    "QUIT" -> break
                    "STAT" -> {
                        val path = String(readExact(arg), Charsets.UTF_8)
                        val f = File(path)
                        output.write("STAT".toByteArray())
                        val mode = when {
                            !f.exists() -> 0
                            f.isDirectory -> AdbStatResult.S_IFDIR or 493
                            else -> AdbStatResult.S_IFREG or 420
                        }
                        writeLeInt(mode)
                        writeLeInt(if (f.isFile) f.length().toInt() else 0)
                        writeLeInt((f.lastModified() / 1000L).toInt())
                        output.flush()
                    }
                    "LIST" -> {
                        val path = String(readExact(arg), Charsets.UTF_8)
                        val dir = File(path)
                        dir.listFiles()?.forEach { child ->
                            val nameBytes = child.name.toByteArray(Charsets.UTF_8)
                            output.write("DENT".toByteArray())
                            val mode = if (child.isDirectory) AdbStatResult.S_IFDIR or 493 else AdbStatResult.S_IFREG or 420
                            writeLeInt(mode)
                            writeLeInt(if (child.isFile) child.length().toInt() else 0)
                            writeLeInt((child.lastModified() / 1000L).toInt())
                            writeLeInt(nameBytes.size)
                            output.write(nameBytes)
                        }
                        output.write("DONE".toByteArray())
                        output.write(ByteArray(16))
                        output.flush()
                    }
                    "RECV" -> {
                        val path = String(readExact(arg), Charsets.UTF_8)
                        val bytes = File(path).readBytes()
                        var offset = 0
                        while (offset < bytes.size) {
                            val chunk = minOf(AdbSyncSession.MAX_SYNC_DATA_CHUNK, bytes.size - offset)
                            output.write("DATA".toByteArray())
                            writeLeInt(chunk)
                            output.write(bytes, offset, chunk)
                            offset += chunk
                        }
                        output.write("DONE".toByteArray())
                        writeLeInt(0)
                        output.flush()
                    }
                    "SEND" -> {
                        val spec = String(readExact(arg), Charsets.UTF_8)
                        val targetPath = spec.substringBeforeLast(',')
                        val outFile = File(targetPath).apply { parentFile?.mkdirs() }
                        val baos = ByteArrayOutputStream()
                        while (true) {
                            val subCmd = String(readExact(4), Charsets.US_ASCII)
                            val subVal = readLeInt()
                            if (subCmd == "DATA") {
                                baos.write(readExact(subVal))
                            } else if (subCmd == "DONE") {
                                outFile.writeBytes(baos.toByteArray())
                                output.write("OKAY".toByteArray())
                                writeLeInt(0)
                                output.flush()
                                break
                            }
                        }
                    }
                }
            }
        } catch (_: EOFException) {
            // client closed
        }
    }
}
