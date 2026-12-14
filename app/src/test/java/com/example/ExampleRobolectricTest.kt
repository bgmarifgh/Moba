package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.core.model.GameProcessCheckResult
import com.example.core.model.GameProcessState
import com.example.core.model.StorageAccessState
import com.example.core.model.StorageDiagnosticErrorCode
import com.example.core.model.StorageDiagnosticReport
import com.example.core.model.StorageMode
import com.example.core.model.WirelessAdbStatus
import com.example.data.adb.AdbCommandResult
import com.example.data.adb.AdbDisconnectedException
import com.example.data.adb.AdbSyncSession
import com.example.data.adb.EmbeddedAdbManager
import com.example.data.adb.WirelessAdbClient
import com.example.data.storage.ClassifiedStorageException
import com.example.data.storage.StorageAccessHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExampleRobolectricTest {

    @Test
    fun `app identity and package name match bgminject`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("bgminject", appName)
        assertEquals("com.bgm.inject", context.packageName)
    }

    @Test
    @Config(sdk = [29])
    fun `android 10 marks Local ADB unsupported while keeping Shizuku and SAF independent`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val adbManager = EmbeddedAdbManager(context)
        assertFalse(adbManager.currentStatus().androidVersionSupported)

        val helper = StorageAccessHelper(
            context = context,
            shizukuClient = null,
            wirelessAdbClient = adbManager
        )

        val adbState = helper.resolveStorageAccess(StorageMode.LOCAL_ADB, null)
        assertTrue(adbState is StorageAccessState.Error)
        assertEquals(
            StorageDiagnosticErrorCode.WIRELESS_DEBUGGING_DISABLED,
            (adbState as StorageAccessState.Error).errorCode
        )

        // Must never fall back to SAF/Shizuku when LOCAL_ADB fails
        try {
            helper.requireTargetStorageLocked(StorageMode.LOCAL_ADB, null)
            fail("Expected ClassifiedStorageException when LOCAL_ADB is unsupported")
        } catch (e: ClassifiedStorageException) {
            assertEquals(StorageDiagnosticErrorCode.WIRELESS_DEBUGGING_DISABLED, e.errorCode)
        }
    }

    @Test
    @Config(sdk = [34])
    fun `selected storage modes never automatically switch to another backend when disconnected`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val readyFakeAdb = object : WirelessAdbClient {
            override val statusFlow: StateFlow<WirelessAdbStatus> = MutableStateFlow(
                WirelessAdbStatus(
                    androidVersionSupported = true,
                    isPaired = true,
                    isConnected = true,
                    shellConnected = true,
                    directoryExists = true,
                    directoryListable = true,
                    directoryReadable = true,
                    writeTestPassed = true,
                    readBackVerified = true,
                    deleteTestPassed = true,
                    availableTargetBytes = 256L * 1024L * 1024L
                )
            )
            override fun currentStatus(): WirelessAdbStatus = statusFlow.value
            override fun isConnected(): Boolean = true
            override fun adbUid(): Int = 2000
            override fun openSyncSession(): AdbSyncSession = throw UnsupportedOperationException()
            override fun runConfinedShell(command: String): AdbCommandResult = AdbCommandResult(0, "")
            override fun onConnectionLost(error: Throwable): AdbDisconnectedException = AdbDisconnectedException("lost")
            override fun refreshAccessProbe(): StorageDiagnosticReport =
                StorageDiagnosticReport(StorageMode.LOCAL_ADB, emptyList())
            override fun checkTargetGameRunning(packageName: String): GameProcessCheckResult =
                GameProcessCheckResult(GameProcessState.NOT_RUNNING, "Closed")
        }

        // Even with a ready Local ADB client present, selecting SHIZUKU or SAF must NOT auto-switch to LOCAL_ADB
        val helper = StorageAccessHelper(
            context = context,
            shizukuClient = null,
            wirelessAdbClient = readyFakeAdb
        )

        val shizukuState = helper.resolveStorageAccess(StorageMode.SHIZUKU, null)
        assertEquals(StorageMode.SHIZUKU, shizukuState.activeMode)
        assertTrue(shizukuState is StorageAccessState.Error)

        val safState = helper.resolveStorageAccess(StorageMode.SAF, null)
        assertEquals(StorageMode.SAF, safState.activeMode)
        assertTrue(safState is StorageAccessState.NeedsPermission)

        try {
            helper.requireTargetStorageLocked(StorageMode.SAF, null)
            fail("SAF failure must not fall back to Local ADB")
        } catch (e: ClassifiedStorageException) {
            assertEquals(StorageDiagnosticErrorCode.SAF_PERMISSION_REQUIRED, e.errorCode)
        }
    }

    @Test
    @Config(sdk = [34])
    fun `shizuku UserService satisfies Context and zero-arg constructors, AIDL Stub, and diagnostics`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = com.example.data.shizuku.ShizukuManager(context)

        // Exact UserService contract validation must pass with null failure
        val contractResult = manager.validateUserServiceContract()
        assertEquals(null, contractResult)

        // Both () and (Context) constructors must instantiate cleanly
        val noArgService = com.example.data.shizuku.ShizukuFileUserService()
        val ctxService = com.example.data.shizuku.ShizukuFileUserService(context)
        assertTrue(android.os.IBinder::class.java.isInstance(noArgService))
        assertTrue(com.example.shizuku.IShizukuFileService::class.java.isInstance(ctxService))
        assertEquals(
            com.example.shizuku.IShizukuFileService.DESCRIPTOR,
            noArgService.asBinder().interfaceDescriptor
        )

        // Contract failure categories must classify missing class and non-IBinder class accurately
        assertEquals(
            com.example.core.model.ShizukuFailureCategory.CLASS_NOT_FOUND,
            manager.validateUserServiceContract("com.example.does.NotExistService")?.first
        )
        assertEquals(
            com.example.core.model.ShizukuFailureCategory.AIDL_IBINDER_MISMATCH,
            manager.validateUserServiceContract(String::class.java.name)?.first
        )

        // Bind throwable classification covers all required categories
        assertEquals(
            com.example.core.model.ShizukuFailureCategory.PERMISSION_DENIED,
            manager.classifyBindThrowable(SecurityException("denied")).first
        )
        assertEquals(
            com.example.core.model.ShizukuFailureCategory.BINDER_UNAVAILABLE,
            manager.classifyBindThrowable(IllegalStateException("binder haven't been received")).first
        )
        assertEquals(
            com.example.core.model.ShizukuFailureCategory.CONSTRUCTOR_EXCEPTION,
            manager.classifyBindThrowable(NoSuchMethodException("<init>")).first
        )
        assertEquals(
            com.example.core.model.ShizukuFailureCategory.BINDER_DISCONNECTED,
            manager.classifyBindThrowable(android.os.DeadObjectException("dead")).first
        )
        assertEquals(
            com.example.core.model.ShizukuFailureCategory.USERSERVICE_LAUNCH_FAILURE,
            manager.classifyBindThrowable(RuntimeException("spawn failed")).first
        )

        manager.release()
    }
}

