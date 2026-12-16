package com.example

import android.os.ParcelFileDescriptor
import com.example.core.model.GameTarget
import com.example.data.shizuku.ShizukuFileUserService
import com.example.data.shizuku.ShizukuProcessRunner
import com.example.data.shizuku.ShizukuRemoteProcessFileService
import com.example.data.shizuku.ShizukuServiceClient
import com.example.data.shizuku.ShizukuSpawnedProcess
import com.example.data.storage.ShizukuAssetTargetStorage
import com.example.shizuku.IShizukuFileService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private class HostShellProcessAdapter(
    private val process: Process,
    private val stagingDir: File
) : ShizukuSpawnedProcess {
    private var stagedReadFile: File? = null
    private var stagedWriteFile: File? = null

    override fun openStdoutStream(): InputStream = process.inputStream
    override fun openStderrStream(): InputStream = process.errorStream
    override fun openStdinStream(): OutputStream = process.outputStream

    override fun detachReadPfd(): ParcelFileDescriptor {
        val file = File(stagingDir, "read_${UUID.randomUUID()}.bin").also { stagedReadFile = it }
        process.inputStream.use { input ->
            file.outputStream().use { out ->
                input.copyTo(out)
            }
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun detachWritePfd(): ParcelFileDescriptor {
        val file = File(stagingDir, "write_${UUID.randomUUID()}.bin").also { stagedWriteFile = it }
        return ParcelFileDescriptor.open(
            file,
            ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
        )
    }

    override fun flushStagedWriteIfNeeded() {
        val file = stagedWriteFile ?: return
        process.outputStream.use { out ->
            if (file.exists()) {
                file.inputStream().use { input ->
                    input.copyTo(out)
                }
            }
            out.flush()
        }
    }

    override fun isProcessAlive(): Boolean = process.isAlive

    override fun waitForTimeout(timeout: Long, unit: TimeUnit): Boolean =
        process.waitFor(timeout, unit)

    override fun waitFor(): Int = process.waitFor()

    override fun exitValue(): Int = process.exitValue()

    override fun destroy() {
        process.destroyForcibly()
        stagedReadFile?.delete()
        stagedWriteFile?.delete()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ShizukuRemoteProcessRobolectricTest {

    private lateinit var tempRoot: File
    private lateinit var stagingDir: File
    private lateinit var androidDataDir: File
    private lateinit var mobaAssetsDir: File
    private lateinit var mobileAssetsDir: File
    private lateinit var outsideDir: File
    private lateinit var remoteService: ShizukuRemoteProcessFileService
    private val mainBinderAlive = AtomicBoolean(true)

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("bgminject_shizuku_remote_test").toFile()
        stagingDir = File(tempRoot, "pfd_staging").apply { mkdirs() }
        androidDataDir = File(tempRoot, "Android/data").apply { mkdirs() }
        mobaAssetsDir = File(androidDataDir, "com.mobiin.gp/files/dragon2017/assets").apply { mkdirs() }
        mobileAssetsDir = File(androidDataDir, "com.mobile.legends/files/dragon2020/assets").apply {
            mkdirs()
            File(this, "Art").mkdirs()
            File(this, "UI").mkdirs()
        }
        outsideDir = File(tempRoot, "outside").apply { mkdirs() }

        val runner = object : ShizukuProcessRunner {
            override fun isMainBinderAlive(): Boolean = mainBinderAlive.get()
            override fun startProcess(
                command: Array<String>,
                env: Array<String>?,
                dir: String?
            ): ShizukuSpawnedProcess {
                val pb = ProcessBuilder(*command)
                if (!dir.isNullOrBlank()) pb.directory(File(dir))
                return HostShellProcessAdapter(pb.start(), stagingDir)
            }
        }

        remoteService = ShizukuRemoteProcessFileService(
            initialRootPath = mobaAssetsDir.path,
            externalDataRootPath = androidDataDir.path,
            processRunner = runner,
            shellBinaryPath = "/bin/sh"
        )
    }

    @After
    fun tearDown() {
        runCatching { remoteService.destroy() }
        tempRoot.deleteRecursively()
    }

    @Test
    fun `remote process bridge verifies binder health, Android data listing, target dir, write, read-back, and delete`() {
        // 1. Binder / remote process health check
        val health = remoteService.healthCheck()
        assertTrue(health.getBoolean(ShizukuFileUserService.KEY_HEALTH_OK, false))
        assertTrue(health.getInt(ShizukuFileUserService.KEY_UID, -1) >= 0)
        assertTrue(health.getInt(ShizukuFileUserService.KEY_PID, -1) > 0)
        assertEquals("Remote Process", health.getString(ShizukuFileUserService.KEY_CONNECTION_TRANSPORT))
        assertTrue(remoteService.isBridgeAlive())

        // 2-6. Android/data listing + fixed MOBA directory access + write + read-back + delete
        val mobaBundle = remoteService.verifyTargetAccessForPackage(GameTarget.MOBA.packageName)
        assertTrue(mobaBundle.getBoolean(ShizukuFileUserService.KEY_ANDROID_DATA_LISTABLE, false))
        assertTrue(mobaBundle.getBoolean(ShizukuFileUserService.KEY_EXISTS, false))
        assertTrue(mobaBundle.getBoolean(ShizukuFileUserService.KEY_LISTABLE, false))
        assertTrue(mobaBundle.getBoolean(ShizukuFileUserService.KEY_READABLE, false))
        assertTrue(mobaBundle.getBoolean(ShizukuFileUserService.KEY_WRITABLE, false))
        assertTrue(mobaBundle.getBoolean(ShizukuFileUserService.KEY_READBACK_VERIFIED, false))
        assertTrue(mobaBundle.getBoolean(ShizukuFileUserService.KEY_DELETE_VERIFIED, false))
        assertEquals(mobaAssetsDir.canonicalPath, File(mobaBundle.getString(ShizukuFileUserService.KEY_RESOLVED_PATH)!!).canonicalPath)
        assertTrue(
            "Probe temp files must be deleted after verification",
            mobaAssetsDir.listFiles()?.none { it.name.startsWith(".bgminject_probe_") } == true
        )

        // Dynamic Mobile Legends package discovery via remote shell
        val mobileBundle = remoteService.verifyTargetAccessForPackage(GameTarget.MOBILE.packageName)
        assertTrue(mobileBundle.getBoolean(ShizukuFileUserService.KEY_ANDROID_DATA_LISTABLE, false))
        assertTrue(mobileBundle.getBoolean(ShizukuFileUserService.KEY_EXISTS, false))
        assertTrue(mobileBundle.getBoolean(ShizukuFileUserService.KEY_WRITABLE, false))
        assertTrue(mobileBundle.getBoolean(ShizukuFileUserService.KEY_READBACK_VERIFIED, false))
        assertTrue(mobileBundle.getBoolean(ShizukuFileUserService.KEY_DELETE_VERIFIED, false))
        assertEquals(mobileAssetsDir.canonicalPath, File(mobileBundle.getString(ShizukuFileUserService.KEY_RESOLVED_PATH)!!).canonicalPath)
    }

    @Test
    fun `remote process bridge streams binary write read delete via ParcelFileDescriptor and enforces confinement`() {
        val statusFlow = MutableStateFlow(com.example.core.model.ShizukuStatus())
        val client = object : ShizukuServiceClient {
            override val statusFlow: StateFlow<com.example.core.model.ShizukuStatus> = statusFlow
            override fun currentStatus() = statusFlow.value
            override fun isServiceConnected(): Boolean = remoteService.isBridgeAlive()
            override fun requireService(): IShizukuFileService = remoteService
            override fun setSelectedTargetGame(target: GameTarget) {}
            override fun refreshAccessProbe(target: GameTarget) = statusFlow.value
            override fun inspectGameDestination(target: GameTarget, isInstalled: Boolean) =
                com.example.core.model.GameDestinationStatus(target = target, isInstalled = isInstalled, isAccessible = true)
            override fun checkTargetGameRunning(packageName: String) =
                com.example.core.model.GameProcessCheckResult(com.example.core.model.GameProcessState.NOT_RUNNING, "Closed")
            override fun onBinderFailure(error: Throwable) {}
        }
        val storage = ShizukuAssetTargetStorage(client, GameTarget.MOBA, mobaAssetsDir.path)

        // Write arbitrary binary payload (including null bytes and non-UTF8 bytes)
        val payload = byteArrayOf(0x00, 0x01, 0x7F, -128, -1, 0x42, 0x55, 0x0A, 0x0D)
        storage.openOutputStream("AstClnPacl/nested/test_asset.bin").use { out ->
            out.write(payload)
        }
        assertTrue(storage.exists("AstClnPacl/nested/test_asset.bin"))
        assertEquals(payload.size.toLong(), storage.fileSize("AstClnPacl/nested/test_asset.bin"))
        assertTrue(storage.listEntries("AstClnPacl/nested").contains("test_asset.bin"))

        val readBack = storage.openInputStream("AstClnPacl/nested/test_asset.bin")?.use { it.readBytes() }
        assertArrayEquals(payload, readBack)

        assertTrue(storage.deleteFile("AstClnPacl/nested/test_asset.bin"))
        assertFalse(storage.exists("AstClnPacl/nested/test_asset.bin"))

        // Reject traversal & symlink escapes
        try {
            remoteService.resolveConfinedPath("../outside/secret.txt", allowRoot = false)
            fail("Traversal must be rejected")
        } catch (_: SecurityException) {
        }

        val link = File(mobaAssetsDir, "UI/link_out").toPath()
        File(mobaAssetsDir, "UI").mkdirs()
        Files.createSymbolicLink(link, outsideDir.toPath())
        assertFalse(remoteService.exists("UI/link_out"))

        // Main binder death immediately invalidates isBridgeAlive()
        mainBinderAlive.set(false)
        assertFalse(remoteService.isBridgeAlive())
    }
}
