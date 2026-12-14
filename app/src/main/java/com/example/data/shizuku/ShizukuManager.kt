package com.example.data.shizuku

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.RemoteException
import com.example.BuildConfig
import com.example.core.model.GameProcessCheckResult
import com.example.core.model.GameProcessState
import com.example.core.model.ShizukuStatus
import com.example.core.model.StorageCheckResult
import com.example.core.model.StorageCheckStep
import com.example.core.model.StorageDiagnosticErrorCode
import com.example.core.model.StorageDiagnosticReport
import com.example.core.model.StorageMode
import com.example.shizuku.IShizukuFileService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.io.IOException

class ShizukuDisconnectedException(
    message: String,
    cause: Throwable? = null
) : IOException(message, cause)

interface ShizukuServiceClient {
    val statusFlow: StateFlow<ShizukuStatus>
    fun currentStatus(): ShizukuStatus
    fun isServiceConnected(): Boolean
    fun requireService(): IShizukuFileService
    fun refreshAccessProbe(): ShizukuStatus
    fun checkTargetGameRunning(packageName: String): GameProcessCheckResult
    fun onBinderFailure(error: Throwable)
}

class ShizukuManager(
    private val context: Context
) : ShizukuServiceClient {

    companion object {
        const val SHIZUKU_MANAGER_PACKAGE = "moe.shizuku.privileged.api"
        private const val REQUEST_CODE_PERMISSION = 4102
        private const val BIND_TIMEOUT_MS = 8_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectMutex = Mutex()

    private val _statusFlow = MutableStateFlow(ShizukuStatus())
    override val statusFlow: StateFlow<ShizukuStatus> = _statusFlow.asStateFlow()

    @Volatile
    private var fileService: IShizukuFileService? = null

    @Volatile
    private var manuallyDisconnected: Boolean = false

    @Volatile
    private var pendingBindDeferred: CompletableDeferred<IShizukuFileService>? = null

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(
                BuildConfig.APPLICATION_ID,
                ShizukuFileUserService::class.java.name
            )
        )
            .daemon(false)
            .processNameSuffix("shizuku_fs")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val stub = if (binder != null && binder.pingBinder()) {
                IShizukuFileService.Stub.asInterface(binder)
            } else null

            fileService = stub
            if (stub != null) {
                manuallyDisconnected = false
                pendingBindDeferred?.complete(stub)
                scope.launch {
                    refreshAccessProbe()
                }
            } else {
                val err = ShizukuDisconnectedException("Shizuku UserService returned an inactive binder.")
                pendingBindDeferred?.completeExceptionally(err)
                updateStatusFromEnvironment("UserService binder is inactive.")
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            fileService = null
            pendingBindDeferred?.completeExceptionally(
                ShizukuDisconnectedException("Shizuku UserService disconnected.")
            )
            updateStatusFromEnvironment(
                if (manuallyDisconnected) {
                    "Shizuku UserService disconnected by user."
                } else {
                    "Shizuku UserService disconnected unexpectedly. Tap Connect Shizuku to reconnect."
                }
            )
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        scope.launch {
            refreshStatusAndAutoBindIfReady()
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        fileService = null
        pendingBindDeferred?.completeExceptionally(
            ShizukuDisconnectedException("Shizuku service stopped.")
        )
        updateStatusFromEnvironment("Shizuku service stopped or restarted.")
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQUEST_CODE_PERMISSION) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    manuallyDisconnected = false
                    scope.launch {
                        connectAndVerify()
                    }
                } else {
                    updateStatusFromEnvironment(
                        "Shizuku permission was denied for bgminject. Tap Authorize Shizuku to grant access."
                    )
                }
            }
        }

    init {
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        }
        updateStatusFromEnvironment()
    }

    fun release() {
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        }
    }

    override fun currentStatus(): ShizukuStatus = _statusFlow.value

    override fun isServiceConnected(): Boolean {
        val svc = fileService ?: return false
        return runCatching { svc.asBinder().pingBinder() }.getOrDefault(false)
    }

    override fun requireService(): IShizukuFileService {
        val svc = fileService
        if (svc == null || !runCatching { svc.asBinder().pingBinder() }.getOrDefault(false)) {
            fileService = null
            throw ShizukuDisconnectedException(
                "Shizuku UserService is not connected. Reconnect Shizuku in Settings and retry."
            )
        }
        return svc
    }

    fun isShizukuAppInstalled(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    SHIZUKU_MANAGER_PACKAGE,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(SHIZUKU_MANAGER_PACKAGE, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    fun isShizukuRunning(): Boolean =
        runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun hasShizukuPermission(): Boolean {
        if (!isShizukuRunning()) return false
        return runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    fun requestPermission(): Boolean {
        if (!isShizukuRunning()) {
            updateStatusFromEnvironment("Start the Shizuku service first before authorizing bgminject.")
            return false
        }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(false)) {
            updateStatusFromEnvironment("Please update Shizuku to v11+ to support runtime permission.")
            return false
        }
        if (hasShizukuPermission()) {
            scope.launch { connectAndVerify() }
            return true
        }
        return try {
            Shizuku.requestPermission(REQUEST_CODE_PERMISSION)
            true
        } catch (t: Throwable) {
            updateStatusFromEnvironment("Could not request Shizuku permission: ${t.message}")
            false
        }
    }

    suspend fun refreshStatusAndAutoBindIfReady(): ShizukuStatus {
        val installed = isShizukuAppInstalled()
        val running = isShizukuRunning()
        val permitted = hasShizukuPermission()
        return if (running && permitted && !manuallyDisconnected && !isServiceConnected()) {
            connectAndVerify()
        } else if (isServiceConnected()) {
            refreshAccessProbe()
        } else {
            updateStatusFromEnvironment(
                diagnosticOverride = when {
                    !installed -> "Shizuku app is not installed."
                    !running -> "Shizuku service is not running. Start Shizuku via Wireless Debugging or ADB."
                    !permitted -> "bgminject is not authorized in Shizuku. Tap Authorize Shizuku."
                    manuallyDisconnected -> "Shizuku UserService disconnected. Tap Connect Shizuku."
                    else -> "Ready to connect Shizuku UserService."
                }
            )
        }
    }

    suspend fun connectAndVerify(): ShizukuStatus = connectMutex.withLock {
        manuallyDisconnected = false
        val installed = isShizukuAppInstalled()
        val running = isShizukuRunning()
        val permitted = hasShizukuPermission()

        if (!running) {
            fileService = null
            return@withLock updateStatusFromEnvironment(
                if (installed) {
                    "Shizuku service is not running. Open Shizuku and start the service first."
                } else {
                    "Shizuku is not installed on this device."
                }
            )
        }

        if (!permitted) {
            fileService = null
            return@withLock updateStatusFromEnvironment(
                "bgminject does not have Shizuku permission yet. Tap Authorize Shizuku."
            )
        }

        if (isServiceConnected()) {
            return@withLock refreshAccessProbe()
        }

        _statusFlow.value = _statusFlow.value.copy(
            shizukuInstalled = installed,
            shizukuRunning = true,
            permissionGranted = true,
            isConnecting = true,
            manuallyDisconnected = false,
            diagnosticMessage = "Connecting to Shizuku UserService…"
        )

        val deferred = CompletableDeferred<IShizukuFileService>()
        pendingBindDeferred = deferred

        try {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
            val bound = withTimeoutOrNull(BIND_TIMEOUT_MS) {
                deferred.await()
            }
            if (bound == null) {
                fileService = null
                return@withLock updateStatusFromEnvironment(
                    "Timed out waiting for Shizuku UserService to bind."
                )
            }
            return@withLock refreshAccessProbe()
        } catch (t: Throwable) {
            fileService = null
            return@withLock updateStatusFromEnvironment(
                "Failed to connect Shizuku UserService: ${t.message ?: t.javaClass.simpleName}"
            )
        } finally {
            if (pendingBindDeferred === deferred) {
                pendingBindDeferred = null
            }
        }
    }

    fun disconnect() {
        manuallyDisconnected = true
        fileService = null
        pendingBindDeferred?.cancel()
        pendingBindDeferred = null
        runCatching {
            if (isShizukuRunning()) {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
            }
        }
        updateStatusFromEnvironment("Shizuku UserService disconnected.")
    }

    override fun refreshAccessProbe(): ShizukuStatus {
        val installed = isShizukuAppInstalled()
        val running = isShizukuRunning()
        val permitted = hasShizukuPermission()
        val svc = fileService
        if (!running || !permitted || svc == null || !runCatching { svc.asBinder().pingBinder() }.getOrDefault(false)) {
            if (svc != null && !runCatching { svc.asBinder().pingBinder() }.getOrDefault(false)) {
                fileService = null
            }
            return updateStatusFromEnvironment()
        }

        return try {
            val bundle = svc.verifyTargetAccess()
            val exists = bundle.getBoolean(ShizukuFileUserService.KEY_EXISTS, false)
            val listable = bundle.getBoolean(ShizukuFileUserService.KEY_LISTABLE, false)
            val readable = bundle.getBoolean(ShizukuFileUserService.KEY_READABLE, false)
            val writable = bundle.getBoolean(ShizukuFileUserService.KEY_WRITABLE, false)
            val readBack = bundle.getBoolean(ShizukuFileUserService.KEY_READBACK_VERIFIED, false)
            val deleteOk = bundle.getBoolean(ShizukuFileUserService.KEY_DELETE_VERIFIED, false)
            val avail = bundle.getLong(ShizukuFileUserService.KEY_AVAILABLE_BYTES, 0L)
            val uid = bundle.getInt(ShizukuFileUserService.KEY_UID, -1)
            val diag = bundle.getString(ShizukuFileUserService.KEY_DIAGNOSTIC).orEmpty()

            val errCode = when {
                !exists -> StorageDiagnosticErrorCode.GAME_DIRECTORY_MISSING
                !writable -> StorageDiagnosticErrorCode.FILE_CREATION_BLOCKED
                !readBack -> StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE
                !deleteOk -> StorageDiagnosticErrorCode.FILE_DELETION_BLOCKED
                else -> null
            }

            val report = StorageDiagnosticReport(
                backend = StorageMode.SHIZUKU,
                steps = listOf(
                    StorageCheckResult(StorageCheckStep.CONNECTION, true, if (uid == 0) "UserService connected (Root)" else "UserService connected (Shell)"),
                    StorageCheckResult(StorageCheckStep.DIRECTORY_EXISTS, exists, if (exists) "Directory exists." else "Target game directory missing."),
                    StorageCheckResult(StorageCheckStep.DIRECTORY_LISTABLE, listable, if (listable) "Directory listing succeeded." else "Listing denied."),
                    StorageCheckResult(StorageCheckStep.READ_ACCESS, readable, if (readable) "Read access verified." else "Read access failed."),
                    StorageCheckResult(StorageCheckStep.WRITE_TEST, writable, if (writable) "Temp file creation & write passed." else "File creation/write blocked."),
                    StorageCheckResult(StorageCheckStep.READ_BACK_VERIFY, readBack, if (readBack) "Read-back matched written payload." else "Read-back verification failed."),
                    StorageCheckResult(StorageCheckStep.DELETE_TEST, deleteOk, if (deleteOk) "Temporary probe file deleted cleanly." else "File deletion blocked."),
                    StorageCheckResult(StorageCheckStep.STORAGE_SPACE, avail > 0L, if (avail > 0L) "${avail / (1024 * 1024)} MB free" else "Unavailable")
                ),
                availableBytes = avail,
                errorCode = errCode,
                summary = diag
            )

            val next = ShizukuStatus(
                shizukuInstalled = installed,
                shizukuRunning = true,
                permissionGranted = true,
                userServiceConnected = true,
                directoryExists = exists,
                directoryListable = listable,
                directoryReadable = readable,
                writeTestPassed = writable,
                readBackVerified = readBack,
                deleteTestPassed = deleteOk,
                availableTargetBytes = avail,
                serviceUid = uid,
                isConnecting = false,
                manuallyDisconnected = false,
                lastErrorCode = errCode,
                diagnosticReport = report,
                diagnosticMessage = diag.ifBlank {
                    if (exists && listable && readable && writable && readBack && deleteOk) {
                        "Shizuku storage access verified."
                    } else {
                        "Target directory verification incomplete."
                    }
                }
            )
            _statusFlow.value = next
            next
        } catch (t: Throwable) {
            onBinderFailure(t)
            _statusFlow.value
        }
    }

    override fun checkTargetGameRunning(packageName: String): GameProcessCheckResult {
        val svc = fileService
        if (svc != null && runCatching { svc.asBinder().pingBinder() }.getOrDefault(false)) {
            try {
                val bundle = svc.checkPackageRunning(packageName)
                val statusStr = bundle.getString(ShizukuFileUserService.KEY_PROCESS_STATUS)
                val detail = bundle.getString(ShizukuFileUserService.KEY_PROCESS_DETAIL).orEmpty()
                val state = when (statusStr) {
                    ShizukuFileUserService.STATUS_RUNNING -> GameProcessState.RUNNING
                    ShizukuFileUserService.STATUS_NOT_RUNNING -> GameProcessState.NOT_RUNNING
                    else -> GameProcessState.UNCERTAIN
                }
                return GameProcessCheckResult(
                    state = state,
                    detail = detail.ifBlank { "Checked process status for $packageName." }
                )
            } catch (e: RemoteException) {
                onBinderFailure(e)
            } catch (_: Throwable) {
            }
        }

        // Fallback check via Android ActivityManager when Shizuku UserService is unavailable
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val runningProcs = runCatching { am?.runningAppProcesses }.getOrNull()
        if (runningProcs != null) {
            val found = runningProcs.any { proc ->
                proc.processName == packageName ||
                    proc.processName.startsWith("$packageName:") ||
                    proc.pkgList?.contains(packageName) == true
            }
            if (found) {
                return GameProcessCheckResult(
                    state = GameProcessState.RUNNING,
                    detail = "$packageName is currently running."
                )
            }
        }

        return GameProcessCheckResult(
            state = GameProcessState.UNCERTAIN,
            detail = "Unable to verify whether $packageName is closed without an active Shizuku UserService."
        )
    }

    override fun onBinderFailure(error: Throwable) {
        if (error is RemoteException || error is ShizukuDisconnectedException) {
            fileService = null
            updateStatusFromEnvironment(
                "Shizuku connection lost (${error.message ?: "binder died"}). Tap Connect Shizuku to reconnect."
            )
        }
    }

    private fun updateStatusFromEnvironment(diagnosticOverride: String? = null): ShizukuStatus {
        val installed = isShizukuAppInstalled()
        val running = isShizukuRunning()
        val permitted = hasShizukuPermission()
        val connected = isServiceConnected()

        val message = diagnosticOverride ?: when {
            !installed -> "Shizuku is not installed."
            !running -> "Shizuku service is not running."
            !permitted -> "Shizuku permission required for bgminject."
            manuallyDisconnected -> "Shizuku UserService disconnected."
            !connected -> "UserService not connected yet."
            else -> "Connected."
        }

        val errCode = when {
            !installed || !running -> StorageDiagnosticErrorCode.SHIZUKU_NOT_RUNNING
            !permitted -> StorageDiagnosticErrorCode.SHIZUKU_PERMISSION_DENIED
            !connected -> StorageDiagnosticErrorCode.SHIZUKU_USERSERVICE_FAILED
            else -> _statusFlow.value.lastErrorCode
        }

        val current = _statusFlow.value
        val next = ShizukuStatus(
            shizukuInstalled = installed,
            shizukuRunning = running,
            permissionGranted = permitted,
            userServiceConnected = connected,
            directoryExists = if (connected) current.directoryExists else false,
            directoryListable = if (connected) current.directoryListable else false,
            directoryReadable = if (connected) current.directoryReadable else false,
            writeTestPassed = if (connected) current.writeTestPassed else false,
            readBackVerified = if (connected) current.readBackVerified else false,
            deleteTestPassed = if (connected) current.deleteTestPassed else false,
            availableTargetBytes = if (connected) current.availableTargetBytes else 0L,
            serviceUid = if (connected) current.serviceUid else -1,
            isConnecting = false,
            manuallyDisconnected = manuallyDisconnected,
            lastErrorCode = errCode,
            diagnosticReport = if (connected) current.diagnosticReport else null,
            diagnosticMessage = message
        )
        _statusFlow.value = next
        return next
    }
}
