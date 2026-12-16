package com.example

import com.example.core.model.GameTarget
import com.example.core.model.InstallPhase
import com.example.core.model.RecommendedBackendAction
import com.example.core.model.StorageCheckStep
import com.example.core.model.StorageDiagnosticErrorCode
import com.example.core.model.StorageMode
import com.example.data.shizuku.ShizukuDisconnectedException
import com.example.data.shizuku.ShizukuSafeFileEngine
import com.example.data.storage.AssetTargetStorage
import com.example.data.storage.BackupRestorationException
import com.example.data.storage.ChecksumMismatchException
import com.example.data.storage.ClassifiedStorageException
import com.example.data.storage.DirectoryAssetTargetStorage
import com.example.data.storage.GameRunningException
import com.example.data.storage.InstallFailureClassifier
import com.example.data.storage.InsufficientStorageException
import com.example.data.storage.StorageProbeRunner
import com.example.data.storage.ZipValidationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files

class GameDestinationAndDiagnosticsUnitTest {

    private lateinit var tempRoot: File
    private lateinit var externalDataDir: File
    private lateinit var mobaAssetsDir: File

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("bgminject_dest_diag_test").toFile()
        externalDataDir = File(tempRoot, "Android/data").apply { mkdirs() }
        mobaAssetsDir = File(externalDataDir, "${GameTarget.MOBA.packageName}/files/dragon2017/assets").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    @Test
    fun `storageMode exposes only Shizuku and Folder Access and GameTarget defines both editions`() {
        assertEquals(listOf(StorageMode.SHIZUKU, StorageMode.SAF), StorageMode.entries)
        assertEquals(StorageMode.SHIZUKU, StorageMode.fromRaw("shizuku"))
        assertEquals(StorageMode.SAF, StorageMode.fromRaw("saf"))
        assertNull(StorageMode.fromRaw("local_adb"))
        assertNull(StorageMode.fromRaw("wireless_adb"))

        assertEquals("com.mobiin.gp", GameTarget.MOBA.packageName)
        assertEquals(
            "/storage/emulated/0/Android/data/com.mobiin.gp/files/dragon2017/assets",
            GameTarget.MOBA.fixedAssetsPath
        )
        assertEquals("com.mobile.legends", GameTarget.MOBILE.packageName)
        assertNull(GameTarget.MOBILE.fixedAssetsPath)
    }

    @Test
    fun `detectAssetsDirectoryForPackage dynamically detects Mobile Legends Mobile assets without guessing dragon2017`() {
        val mobileDataDir = File(externalDataDir, GameTarget.MOBILE.packageName).apply { mkdirs() }

        // Empty game folder -> must return null instead of guessing dragon2017/assets
        assertNull(
            ShizukuSafeFileEngine.detectAssetsDirectoryForPackage(
                gameDataDir = mobileDataDir,
                packageName = GameTarget.MOBILE.packageName,
                symlinkChecker = { Files.isSymbolicLink(it.toPath()) }
            )
        )

        // Unrelated cache folders -> must still return null
        File(mobileDataDir, "cache/temp").mkdirs()
        assertNull(
            ShizukuSafeFileEngine.detectAssetsDirectoryForPackage(
                gameDataDir = mobileDataDir,
                packageName = GameTarget.MOBILE.packageName,
                symlinkChecker = { Files.isSymbolicLink(it.toPath()) }
            )
        )

        // Real assets directory under a non-dragon2017 structure (e.g., files/mobile_res/assets)
        val realMobileAssets = File(mobileDataDir, "files/mobile_res/assets").apply { mkdirs() }
        File(realMobileAssets, "Art/hero/skin1/sub1/sub2").mkdirs()
        File(realMobileAssets, "Audio/sfx/bank/nested").mkdirs()
        File(realMobileAssets, "AstClnPacl").mkdirs()

        val detected = ShizukuSafeFileEngine.detectAssetsDirectoryForPackage(
            gameDataDir = mobileDataDir,
            packageName = GameTarget.MOBILE.packageName,
            symlinkChecker = { Files.isSymbolicLink(it.toPath()) }
        )
        assertNotNull(detected)
        assertEquals(realMobileAssets.canonicalPath, detected?.canonicalPath)
    }

    @Test
    fun `inspectGameDestination verifies fixed MOBA path and dynamic MOBILE path independently`() {
        val mobileDataDir = File(externalDataDir, GameTarget.MOBILE.packageName).apply { mkdirs() }
        val realMobileAssets = File(mobileDataDir, "files/unity_assets/assets").apply { mkdirs() }
        File(realMobileAssets, "Audio").mkdirs()

        val engine = ShizukuSafeFileEngine(
            initialTargetRootDir = mobaAssetsDir,
            externalDataRoot = externalDataDir
        )

        val mobaProbe = engine.inspectGameDestination(GameTarget.MOBA.packageName)
        assertTrue(mobaProbe.isAccessible)
        assertEquals(mobaAssetsDir.canonicalPath, File(mobaProbe.resolvedPath!!).canonicalPath)

        val mobileProbe = engine.inspectGameDestination(GameTarget.MOBILE.packageName)
        assertTrue(mobileProbe.isAccessible)
        assertEquals(realMobileAssets.canonicalPath, File(mobileProbe.resolvedPath!!).canonicalPath)

        // Remove MOBILE assets dir and ensure inspectGameDestination fails cleanly
        realMobileAssets.deleteRecursively()
        val failedMobileProbe = engine.inspectGameDestination(GameTarget.MOBILE.packageName)
        assertFalse(failedMobileProbe.isAccessible)
        assertNull(failedMobileProbe.resolvedPath)
    }

    @Test
    fun `storageProbeRunner runs all 8 real checks cleans up temp file and classifies each failure accurately`() {
        val direct = DirectoryAssetTargetStorage(mobaAssetsDir)
        val okReport = StorageProbeRunner.runEndToEndProbe(
            backend = StorageMode.SHIZUKU,
            storage = direct,
            connectionOk = true,
            connectionDetail = "Shizuku connected",
            directoryExistsCheck = { mobaAssetsDir.exists() && mobaAssetsDir.isDirectory }
        )
        assertTrue(okReport.allPassed)
        assertEquals(8, okReport.steps.size)
        assertTrue(okReport.availableBytes > 0L)
        assertEquals(mobaAssetsDir.path, okReport.resolvedPath)
        val leftover = mobaAssetsDir.listFiles()?.filter { it.name.startsWith(".bgminject_diag_") }.orEmpty()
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

        // Listable & readable, but file creation blocked
        File(mobaAssetsDir, "UI").mkdirs()
        File(mobaAssetsDir, "sample.txt").writeText("READ_OK")
        val createBlockedStorage = object : AssetTargetStorage by direct {
            override fun openOutputStream(relativePath: String): OutputStream {
                throw IOException("EACCES Permission denied creating file")
            }
        }
        val createBlockedReport = StorageProbeRunner.runEndToEndProbe(
            backend = StorageMode.SHIZUKU,
            storage = createBlockedStorage,
            connectionOk = true,
            directoryExistsCheck = { true }
        )
        assertFalse(createBlockedReport.allPassed)
        assertEquals(StorageDiagnosticErrorCode.FILE_CREATION_BLOCKED, createBlockedReport.errorCode)
        assertTrue(createBlockedReport.stepPassed(StorageCheckStep.READ_ACCESS))
        assertFalse(createBlockedReport.stepPassed(StorageCheckStep.WRITE_TEST))

        // Write succeeds, but delete blocked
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
        mobaAssetsDir.listFiles()?.filter { it.name.startsWith(".bgminject_diag_") }?.forEach { it.delete() }
    }

    @Test
    fun `installFailureClassifier covers all failure cases cleanly without backend jargon`() {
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
                ClassifiedStorageException(StorageDiagnosticErrorCode.GAME_DIRECTORY_MISSING, "Missing game dir"),
                InstallPhase.VERIFYING_PACKAGE, StorageMode.SHIZUKU, false, false,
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
                ClassifiedStorageException(StorageDiagnosticErrorCode.SAF_PERMISSION_REQUIRED, "Folder access required"),
                InstallPhase.VERIFYING_PACKAGE, StorageMode.SAF, false, false,
                StorageDiagnosticErrorCode.SAF_PERMISSION_REQUIRED, RecommendedBackendAction.GRANT_SAF
            ),
            CaseSpec(
                InsufficientStorageException("Free up 120 MB"),
                InstallPhase.BACKING_UP, StorageMode.SHIZUKU, true, false,
                StorageDiagnosticErrorCode.INSUFFICIENT_STORAGE, RecommendedBackendAction.NONE
            ),
            CaseSpec(
                GameRunningException("com.mobile.legends is running"),
                InstallPhase.VERIFYING_PACKAGE, StorageMode.SHIZUKU, true, false,
                StorageDiagnosticErrorCode.GAME_RUNNING, RecommendedBackendAction.NONE
            ),
            CaseSpec(
                ShizukuDisconnectedException("Shizuku dropped mid-write"),
                InstallPhase.EXTRACTING, StorageMode.SHIZUKU, true, true,
                StorageDiagnosticErrorCode.CONNECTION_LOST_DURING_INSTALL, RecommendedBackendAction.RECONNECT_SHIZUKU
            ),
            CaseSpec(
                IOException("Stream reset mid extraction"),
                InstallPhase.EXTRACTING, StorageMode.SAF, true, true,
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
            ),
            CaseSpec(
                ZipValidationException("Archive contained unsafe path"),
                InstallPhase.VALIDATING_ZIP, StorageMode.SHIZUKU, false, false,
                StorageDiagnosticErrorCode.INVALID_ZIP_PACKAGE, RecommendedBackendAction.NONE
            )
        )

        for (spec in cases) {
            val diag = InstallFailureClassifier.classify(
                throwable = spec.error,
                failedPhase = spec.phase,
                activeBackend = spec.backend,
                zipPreservedInCache = spec.zipCached,
                gameFilesWereTouched = spec.filesTouched,
                targetGame = GameTarget.MOBILE,
                targetPath = "/storage/emulated/0/Android/data/com.mobile.legends/files/res/assets"
            )
            assertEquals("Wrong code for ${spec.expectedCode}", spec.expectedCode, diag.code)
            assertEquals("Wrong action for ${spec.expectedCode}", spec.expectedAction, diag.recommendedAction)
            assertEquals(spec.zipCached, diag.zipPreservedInCache)
            assertTrue(diag.title.isNotBlank())
            assertTrue(diag.whatHappened.isNotBlank())
            assertFalse(diag.whatHappened.contains("Supabase", ignoreCase = true))
            assertFalse(diag.whatHappened.contains("Local ADB", ignoreCase = true))
        }
    }
}
