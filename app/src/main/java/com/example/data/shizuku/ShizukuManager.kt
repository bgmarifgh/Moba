package com.example.data.shizuku

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import com.example.BuildConfig
import com.example.core.model.GameDestinationStatus
import com.example.core.model.GameProcessCheckResult
import com.example.core.model.GameProcessState
import com.example.core.model.GameTarget
import com.example.core.model.ShizukuFailureCategory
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.io.IOException

class ShizukuDisconnectedException(
    message: String,
    cause: Throwable? = null
) : IOException(message, cause)

internal class ShizukuBinderContractException(
    val category: ShizukuFailureCategory,
    message: String,
    cause: Throwable? = null
) : IOException(message, cause)

interface ShizukuServiceClient {
    val statusFlow: StateFlow<ShizukuStatus>
    fun currentStatus(): ShizukuStatus
    fun isServiceConnected(): Boolean
    fun requireService(): IShizukuFileService
    fun setSelectedTargetGame(target: GameTarget)
    fun refreshAccessProbe(target: GameTarget = GameTarget.MOBA): ShizukuStatus
    fun inspectGameDestination(target: GameTarget, isInstalled: Boolean): GameDestinationStatus
    fun checkTargetGameRunning(packageName: String): GameProcessCheckResult
    fun onBinderFailure(error: Throwable)
}

class ShizukuManager(
    private val context: Context
) : ShizukuServiceClient {

    companion object {
        private const val TAG = "ShizukuManager"
        const val SHIZUKU_MANAGER_PACKAGE = "moe.shizuku.privileged.api"
        const val USER_SERVICE_TAG = "bgminject_shizuku_fs"
        private const val REQUEST_CODE_PERMISSION = 4102
        private const val BIND_TIMEOUT_MS = 15_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectMutex = Mutex()

    private val _statusFlow = MutableStateFlow(ShizukuStatus())
    override val statusFlow: StateFlow<ShizukuStatus> = _statusFlow.asStateFlow()

    @Volatile
    private var selectedTargetGame: GameTarget = GameTarget.MOBA

    @Volatile
    private var fileService: IShizukuFileService? = null

    @Volatile
    private var activeConnection: ServiceConnection? = null

    @Volatile
    private var manuallyDisconnected: Boolean = false

    @Volatile
    private var needsCleanUnbind: Boolean = false

    @Volatile
    private var pendingBindDeferred: CompletableDeferred<IShizukuFileService>? = null

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        val packageId = context.packageName.ifBlank { BuildConfig.APPLICATION_ID }
        Shizuku.UserServiceArgs(
            ComponentName(
                packageId,
                ShizukuFileUserService::class.java.name
            )
        )
            .tag(USER_SERVICE_TAG)
            .daemon(false)
            .processNameSuffix("shizuku_fs")
            .debuggable(false)
            .version(BuildConfig.VERSION_CODE)
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        runCatching { Log.i(TAG, "Shizuku binder received (v=${readShizukuVersion()})") }
        scope.launch {
            refreshStatusAndAutoBindIfReady()
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        runCatching { Log.w(TAG, "Shizuku main binder died") }
        fileService = null
        activeConnection = null
        needsCleanUnbind = true
        pendingBindDeferred?.completeExceptionally(
            ShizukuBinderContractException(
                ShizukuFailureCategory.BINDER_DISCONNECTED,
                "Shizuku service stopped or restarted."
            )
        )
        updateStatusFromEnvironment(
            diagnosticOverride = "Shizuku service stopped or restarted. Restart Shizuku and tap Connect Shizuku.",
            failureCategoryOverride = ShizukuFailureCategory.BINDER_DISCONNECTED
        )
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
                        diagnosticOverride = "Shizuku permission was denied for bgminject. Tap Authorize Shizuku to grant access.",
                        failureCategoryOverride = ShizukuFailureCategory.PERMISSION_DENIED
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

    override fun setSelectedTargetGame(target: GameTarget) {
        selectedTargetGame = target
        _statusFlow.value = _statusFlow.value.copy(
            targetPackage = target.packageName,
            resolvedAssetsPath = if (_statusFlow.value.targetPackage == target.packageName) {
                _statusFlow.value.resolvedAssetsPath
            } else {
                target.fixedAssetsPath
            }
        )
    }

    override fun isServiceConnected(): Boolean {
        val svc = fileService ?: return false
        return runCatching { svc.asBinder().pingBinder() }.getOrDefault(false)
    }

    override fun requireService(): IShizukuFileService {
        val svc = fileService
        if (svc == null || !runCatching { svc.asBinder().pingBinder() }.getOrDefault(false)) {
            fileService = null
            needsCleanUnbind = true
            throw ShizukuDisconnectedException(
                "Shizuku file service is not connected. Reconnect Shizuku in Settings and retry."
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

    private fun readShizukuVersion(): Int =
        if (isShizukuRunning()) runCatching { Shizuku.getVersion() }.getOrDefault(-1) else -1

    fun requestPermission(): Boolean {
        if (!isShizukuRunning()) {
            updateStatusFromEnvironment(
                diagnosticOverride = "Start the Shizuku service first before authorizing bgminject.",
                failureCategoryOverride = ShizukuFailureCategory.BINDER_UNAVAILABLE
            )
            return false
        }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(false)) {
            updateStatusFromEnvironment(
                diagnosticOverride = "Please update Shizuku to v11+ to support runtime permission.",
                failureCategoryOverride = ShizukuFailureCategory.BINDER_UNAVAILABLE
            )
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
            updateStatusFromEnvironment(
                diagnosticOverride = "Could not request Shizuku permission: ${t.message}",
                failureCategoryOverride = ShizukuFailureCategory.PERMISSION_DENIED
            )
            false
        }
    }

    suspend fun refreshStatusAndAutoBindIfReady(): ShizukuStatus = withContext(Dispatchers.IO) {
        if (connectMutex.isLocked) {
            return@withContext _statusFlow.value
        }
        val installed = isShizukuAppInstalled()
        val running = isShizukuRunning()
        val permitted = hasShizukuPermission()
        if (running && permitted && !manuallyDisconnected && !isServiceConnected()) {
            connectAndVerify()
        } else if (isServiceConnected()) {
            refreshAccessProbe(selectedTargetGame)
        } else {
            updateStatusFromEnvironment(
                diagnosticOverride = when {
                    !installed -> "Shizuku app is not installed."
                    !running -> "Shizuku service is not running. Start Shizuku and retry."
                    !permitted -> "bgminject is not authorized in Shizuku. Tap Authorize Shizuku."
                    manuallyDisconnected -> "Shizuku file service disconnected. Tap Connect Shizuku."
                    else -> "Ready to connect Shizuku."
                },
                failureCategoryOverride = when {
                    !installed || !running -> ShizukuFailureCategory.BINDER_UNAVAILABLE
                    !permitted -> ShizukuFailureCategory.PERMISSION_DENIED
                    else -> null
                }
            )
        }
    }

    suspend fun connectAndVerify(): ShizukuStatus = withContext(Dispatchers.IO) {
        connectMutex.withLock {
            manuallyDisconnected = false
            val installed = isShizukuAppInstalled()
            val running = isShizukuRunning()
            val permitted = hasShizukuPermission()
            val serverVer = readShizukuVersion()

            if (!running) {
                fileService = null
                activeConnection = null
                return@withLock updateStatusFromEnvironment(
                    diagnosticOverride = if (installed) {
                        "Shizuku service unavailable. Open Shizuku and start the service first."
                    } else {
                        "Shizuku is not installed on this device."
                    },
                    failureCategoryOverride = ShizukuFailureCategory.BINDER_UNAVAILABLE
                )
            }

            if (!permitted) {
                fileService = null
                activeConnection = null
                return@withLock updateStatusFromEnvironment(
                    diagnosticOverride = "Permission denied: bgminject is not authorized in Shizuku. Tap Authorize Shizuku.",
                    failureCategoryOverride = ShizukuFailureCategory.PERMISSION_DENIED
                )
            }

            if (isServiceConnected()) {
                return@withLock refreshAccessProbe(selectedTargetGame)
            }

            val contractFailure = validateUserServiceContract()
            if (contractFailure != null) {
                fileService = null
                return@withLock updateStatusFromEnvironment(
                    diagnosticOverride = "${contractFailure.first.label}: ${contractFailure.second}",
                    failureCategoryOverride = contractFailure.first
                )
            }

            _statusFlow.value = _statusFlow.value.copy(
                shizukuInstalled = installed,
                shizukuRunning = true,
                permissionGranted = true,
                shizukuServerVersion = serverVer,
                isConnecting = true,
                manuallyDisconnected = false,
                targetPackage = selectedTargetGame.packageName,
                failureCategory = null,
                diagnosticMessage = "Connecting Shizuku file service (v$serverVer)…"
            )

            val priorConnection = activeConnection
            if (priorConnection != null || needsCleanUnbind) {
                withContext(Dispatchers.Main.immediate) {
                    runCatching {
                        Shizuku.unbindUserService(
                            userServiceArgs,
                            priorConnection ?: createNoOpConnection(),
                            true
                        )
                    }
                }
                activeConnection = null
                needsCleanUnbind = false
            }

            val attemptDeferred = CompletableDeferred<IShizukuFileService>()
            pendingBindDeferred = attemptDeferred

            val attemptConnection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    if (activeConnection !== this) {
                        runCatching { Log.w(TAG, "Ignoring stale onServiceConnected for $name") }
                        return
                    }
                    if (binder == null) {
                        attemptDeferred.completeExceptionally(
                            ShizukuBinderContractException(
                                ShizukuFailureCategory.USERSERVICE_LAUNCH_FAILURE,
                                "Shizuku returned a null binder for ${name?.className ?: USER_SERVICE_TAG}."
                            )
                        )
                        return
                    }
                    if (!runCatching { binder.pingBinder() }.getOrDefault(false)) {
                        attemptDeferred.completeExceptionally(
                            ShizukuBinderContractException(
                                ShizukuFailureCategory.BINDER_DISCONNECTED,
                                "Shizuku file service failed initial ping check."
                            )
                        )
                        return
                    }
                    val descriptor = runCatching { binder.interfaceDescriptor }.getOrNull()
                    if (!descriptor.isNullOrBlank() && descriptor != IShizukuFileService.DESCRIPTOR) {
                        attemptDeferred.completeExceptionally(
                            ShizukuBinderContractException(
                                ShizukuFailureCategory.AIDL_IBINDER_MISMATCH,
                                "Service interface mismatch: expected ${IShizukuFileService.DESCRIPTOR}, got $descriptor."
                            )
                        )
                        return
                    }
                    val stub = runCatching { IShizukuFileService.Stub.asInterface(binder) }.getOrNull()
                    if (stub == null) {
                        attemptDeferred.completeExceptionally(
                            ShizukuBinderContractException(
                                ShizukuFailureCategory.AIDL_IBINDER_MISMATCH,
                                "Unable to bind IShizukuFileService interface."
                            )
                        )
                        return
                    }

                    runCatching {
                        Log.i(TAG, "UserService bound cleanly component=${name?.flattenToShortString()} tag=$USER_SERVICE_TAG")
                    }
                    fileService = stub
                    manuallyDisconnected = false
                    needsCleanUnbind = false
                    attemptDeferred.complete(stub)
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    runCatching { Log.w(TAG, "UserService onServiceDisconnected component=$name") }
                    val isCurrent = activeConnection === this
                    if (isCurrent) {
                        fileService = null
                        activeConnection = null
                        needsCleanUnbind = true
                    }
                    if (!attemptDeferred.isCompleted) {
                        attemptDeferred.completeExceptionally(
                            ShizukuBinderContractException(
                                ShizukuFailureCategory.BINDER_DISCONNECTED,
                                "Shizuku file service stopped or disconnected during startup."
                            )
                        )
                    } else if (isCurrent) {
                        updateStatusFromEnvironment(
                            diagnosticOverride = if (manuallyDisconnected) {
                                "Shizuku file service disconnected by user."
                            } else {
                                "Shizuku file service disconnected. Tap Connect Shizuku to reconnect."
                            },
                            failureCategoryOverride = if (manuallyDisconnected) null else ShizukuFailureCategory.BINDER_DISCONNECTED
                        )
                    }
                }
            }

            activeConnection = attemptConnection

            return@withLock try {
                withContext(Dispatchers.Main.immediate) {
                    Shizuku.bindUserService(userServiceArgs, attemptConnection)
                }
                val bound = withTimeoutOrNull(BIND_TIMEOUT_MS) {
                    attemptDeferred.await()
                }
                if (bound == null) {
                    runCatching { Log.e(TAG, "Timed out waiting ${BIND_TIMEOUT_MS}ms for Shizuku UserService (tag=$USER_SERVICE_TAG)") }
                    cleanupFailedAttempt(attemptConnection)
                    val stillRunning = isShizukuRunning()
                    val category = if (!stillRunning) {
                        ShizukuFailureCategory.BINDER_UNAVAILABLE
                    } else {
                        ShizukuFailureCategory.CONNECTION_TIMEOUT
                    }
                    val msg = if (!stillRunning) {
                        "Shizuku stopped while starting file service. Restart Shizuku and retry."
                    } else {
                        "Connection timeout (${BIND_TIMEOUT_MS / 1000}s): Shizuku v$serverVer is running & authorized, " +
                            "but the file service did not respond. Disable Battery Saver / enable Autostart for Shizuku and bgminject, or restart Shizuku."
                    }
                    updateStatusFromEnvironment(
                        diagnosticOverride = msg,
                        failureCategoryOverride = category
                    )
                } else {
                    refreshAccessProbe(selectedTargetGame)
                }
            } catch (t: Throwable) {
                runCatching { Log.e(TAG, "Shizuku bindUserService error: ${t.message}", t) }
                cleanupFailedAttempt(attemptConnection)
                val (category, detail) = classifyBindThrowable(t)
                updateStatusFromEnvironment(
                    diagnosticOverride = "${category.label}: $detail",
                    failureCategoryOverride = category
                )
            } finally {
                if (pendingBindDeferred === attemptDeferred) {
                    pendingBindDeferred = null
                }
            }
        }
    }

    private suspend fun cleanupFailedAttempt(attemptConnection: ServiceConnection) {
        fileService = null
        if (activeConnection === attemptConnection) {
            activeConnection = null
        }
        needsCleanUnbind = true
        withContext(Dispatchers.Main.immediate) {
            runCatching {
                if (isShizukuRunning()) {
                    Shizuku.unbindUserService(userServiceArgs, attemptConnection, true)
                }
            }
        }
    }

    private fun createNoOpConnection(): ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {}
        override fun onServiceDisconnected(name: ComponentName?) {}
    }

    internal fun validateUserServiceContract(
        className: String = ShizukuFileUserService::class.java.name
    ): Pair<ShizukuFailureCategory, String>? {
        val cls = try {
            Class.forName(className)
        } catch (e: ClassNotFoundException) {
            return ShizukuFailureCategory.CLASS_NOT_FOUND to
                "Service class '$className' was not found."
        } catch (t: Throwable) {
            return ShizukuFailureCategory.CLASS_NOT_FOUND to
                "Unable to load service class '$className': ${t.message ?: t.javaClass.simpleName}"
        }

        if (!IBinder::class.java.isAssignableFrom(cls) ||
            !IShizukuFileService.Stub::class.java.isAssignableFrom(cls)
        ) {
            return ShizukuFailureCategory.AIDL_IBINDER_MISMATCH to
                "${cls.simpleName} does not implement IShizukuFileService.Stub."
        }

        if (IShizukuFileService.DESCRIPTOR.isBlank()) {
            return ShizukuFailureCategory.AIDL_IBINDER_MISMATCH to
                "IShizukuFileService descriptor is missing."
        }

        val hasNoArg = runCatching { cls.getConstructor() }.isSuccess
        val hasContextArg = runCatching { cls.getConstructor(Context::class.java) }.isSuccess
        if (!hasNoArg && !hasContextArg) {
            return ShizukuFailureCategory.CONSTRUCTOR_EXCEPTION to
                "${cls.simpleName} is missing public () and (Context) constructors."
        }

        return null
    }

    internal fun classifyBindThrowable(t: Throwable): Pair<ShizukuFailureCategory, String> {
        if (t is ShizukuBinderContractException) {
            return t.category to (t.message ?: t.category.label)
        }
        val msg = t.message.orEmpty()
        val cause = t.cause
        return when {
            t is SecurityException || cause is SecurityException ||
                msg.contains("permission", ignoreCase = true) ->
                ShizukuFailureCategory.PERMISSION_DENIED to
                    (msg.ifBlank { "Shizuku permission denied." })

            t is ClassNotFoundException || cause is ClassNotFoundException ->
                ShizukuFailureCategory.CLASS_NOT_FOUND to
                    (msg.ifBlank { "Shizuku service class not found." })

            t is NoSuchMethodException || cause is NoSuchMethodException ||
                t is InstantiationException || cause is InstantiationException ||
                msg.contains("InvocationTarget", ignoreCase = true) ->
                ShizukuFailureCategory.CONSTRUCTOR_EXCEPTION to
                    (msg.ifBlank { "Failed to initialize Shizuku service." })

            msg.contains("AIDL", ignoreCase = true) ||
                msg.contains("IBinder", ignoreCase = true) ||
                msg.contains("descriptor", ignoreCase = true) ->
                ShizukuFailureCategory.AIDL_IBINDER_MISMATCH to
                    (msg.ifBlank { "Service interface mismatch." })

            t is IllegalStateException && msg.contains("binder", ignoreCase = true) ->
                ShizukuFailureCategory.BINDER_UNAVAILABLE to
                    "Shizuku service has not been received yet."

            t is RemoteException || cause is RemoteException || t is ShizukuDisconnectedException ->
                ShizukuFailureCategory.BINDER_DISCONNECTED to
                    (msg.ifBlank { "Shizuku service disconnected during connection." })

            else ->
                ShizukuFailureCategory.USERSERVICE_LAUNCH_FAILURE to
                    (msg.ifBlank { t.javaClass.simpleName })
        }
    }

    fun disconnect() {
        manuallyDisconnected = true
        needsCleanUnbind = false
        val connToUnbind = activeConnection
        activeConnection = null
        fileService = null
        pendingBindDeferred?.cancel()
        pendingBindDeferred = null
        scope.launch(Dispatchers.Main.immediate) {
            runCatching {
                if (isShizukuRunning()) {
                    Shizuku.unbindUserService(
                        userServiceArgs,
                        connToUnbind ?: createNoOpConnection(),
                        true
                    )
                }
            }
        }
        updateStatusFromEnvironment("Shizuku file service disconnected.", failureCategoryOverride = null)
    }

    override fun refreshAccessProbe(target: GameTarget): ShizukuStatus {
        selectedTargetGame = target
        val installed = isShizukuAppInstalled()
        val running = isShizukuRunning()
        val permitted = hasShizukuPermission()
        val svc = fileService
        if (!running || !permitted || svc == null || !runCatching { svc.asBinder().pingBinder() }.getOrDefault(false)) {
            if (svc != null && !runCatching { svc.asBinder().pingBinder() }.getOrDefault(false)) {
                fileService = null
                activeConnection = null
                needsCleanUnbind = true
            }
            return updateStatusFromEnvironment(
                failureCategoryOverride = when {
                    !running -> ShizukuFailureCategory.BINDER_UNAVAILABLE
                    !permitted -> ShizukuFailureCategory.PERMISSION_DENIED
                    else -> _statusFlow.value.failureCategory
                }
            )
        }

        return try {
            val bundle = svc.verifyTargetAccessForPackage(target.packageName)
            val exists = bundle.getBoolean(ShizukuFileUserService.KEY_EXISTS, false)
            val listable = bundle.getBoolean(ShizukuFileUserService.KEY_LISTABLE, false)
            val readable = bundle.getBoolean(ShizukuFileUserService.KEY_READABLE, false)
            val writable = bundle.getBoolean(ShizukuFileUserService.KEY_WRITABLE, false)
            val readBack = bundle.getBoolean(ShizukuFileUserService.KEY_READBACK_VERIFIED, false)
            val deleteOk = bundle.getBoolean(ShizukuFileUserService.KEY_DELETE_VERIFIED, false)
            val avail = bundle.getLong(ShizukuFileUserService.KEY_AVAILABLE_BYTES, 0L)
            val uid = bundle.getInt(ShizukuFileUserService.KEY_UID, -1)
            val diag = bundle.getString(ShizukuFileUserService.KEY_DIAGNOSTIC).orEmpty()
            val resolvedPath = bundle.getString(ShizukuFileUserService.KEY_RESOLVED_PATH)
                ?.takeIf { it.isNotBlank() }

            val errCode = when {
                !exists -> StorageDiagnosticErrorCode.GAME_DIRECTORY_MISSING
                !writable -> StorageDiagnosticErrorCode.FILE_CREATION_BLOCKED
                !readBack -> StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE
                !deleteOk -> StorageDiagnosticErrorCode.FILE_DELETION_BLOCKED
                else -> null
            }

            val uidLabel = when (uid) {
                0 -> "Root (UID 0)"
                2000 -> "Shell (UID 2000)"
                else -> "UID $uid"
            }

            val report = StorageDiagnosticReport(
                backend = StorageMode.SHIZUKU,
                steps = listOf(
                    StorageCheckResult(StorageCheckStep.CONNECTION, true, "Shizuku connected ($uidLabel)"),
                    StorageCheckResult(
                        StorageCheckStep.DIRECTORY_EXISTS,
                        exists,
                        if (exists) "Verified path: ${resolvedPath ?: target.fixedAssetsPath ?: target.packageName}"
                        else diag.ifBlank { "Target game directory missing for ${target.displayName}." }
                    ),
                    StorageCheckResult(StorageCheckStep.DIRECTORY_LISTABLE, listable, if (listable) "Directory listing succeeded." else "Listing denied or unavailable."),
                    StorageCheckResult(StorageCheckStep.READ_ACCESS, readable, if (readable) "Read access verified." else "Read access failed."),
                    StorageCheckResult(StorageCheckStep.WRITE_TEST, writable, if (writable) "Temp file creation & write passed." else "File creation/write blocked."),
                    StorageCheckResult(StorageCheckStep.READ_BACK_VERIFY, readBack, if (readBack) "Read-back matched written payload." else "Read-back verification failed."),
                    StorageCheckResult(StorageCheckStep.DELETE_TEST, deleteOk, if (deleteOk) "Temporary probe file deleted cleanly." else "File deletion blocked."),
                    StorageCheckResult(StorageCheckStep.STORAGE_SPACE, avail > 0L, if (avail > 0L) "${avail / (1024 * 1024)} MB free" else "Unavailable")
                ),
                availableBytes = avail,
                errorCode = errCode,
                summary = diag,
                resolvedPath = resolvedPath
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
                shizukuServerVersion = readShizukuVersion(),
                isConnecting = false,
                manuallyDisconnected = false,
                targetPackage = target.packageName,
                resolvedAssetsPath = resolvedPath,
                lastErrorCode = errCode,
                failureCategory = null,
                diagnosticReport = report,
                diagnosticMessage = diag.ifBlank {
                    if (exists && listable && readable && writable && readBack && deleteOk) {
                        "Shizuku access verified for ${target.displayName} ($uidLabel)."
                    } else {
                        "Target directory verification incomplete ($uidLabel)."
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

    override fun inspectGameDestination(target: GameTarget, isInstalled: Boolean): GameDestinationStatus {
        val svc = fileService
        if (!isShizukuRunning() || !hasShizukuPermission() || svc == null ||
            !runCatching { svc.asBinder().pingBinder() }.getOrDefault(false)
        ) {
            val st = currentStatus()
            val msg = when {
                !st.shizukuInstalled -> "Install Shizuku to check ${target.shortLabel}."
                !st.shizukuRunning -> "Start Shizuku to verify ${target.shortLabel}."
                !st.permissionGranted -> "Authorize Shizuku to inspect ${target.shortLabel}."
                else -> "Connect Shizuku to verify ${target.shortLabel} destination."
            }
            return GameDestinationStatus(
                target = target,
                isInstalled = isInstalled,
                isAccessible = false,
                verifiedAssetsPath = target.fixedAssetsPath,
                availableBytes = -1L,
                statusMessage = msg
            )
        }

        return try {
            val bundle = svc.inspectGameDestination(target.packageName)
            val exists = bundle.getBoolean(ShizukuFileUserService.KEY_EXISTS, false)
            val listable = bundle.getBoolean(ShizukuFileUserService.KEY_LISTABLE, false)
            val readable = bundle.getBoolean(ShizukuFileUserService.KEY_READABLE, false)
            val writable = bundle.getBoolean(ShizukuFileUserService.KEY_WRITABLE, false)
            val readBack = bundle.getBoolean(ShizukuFileUserService.KEY_READBACK_VERIFIED, false)
            val deleteOk = bundle.getBoolean(ShizukuFileUserService.KEY_DELETE_VERIFIED, false)
            val avail = bundle.getLong(ShizukuFileUserService.KEY_AVAILABLE_BYTES, -1L)
            val diag = bundle.getString(ShizukuFileUserService.KEY_DIAGNOSTIC).orEmpty()
            val resolvedPath = bundle.getString(ShizukuFileUserService.KEY_RESOLVED_PATH)
                ?.takeIf { it.isNotBlank() }

            val accessible = exists && listable && readable && writable && readBack && deleteOk
            GameDestinationStatus(
                target = target,
                isInstalled = isInstalled,
                isAccessible = accessible,
                verifiedAssetsPath = resolvedPath,
                availableBytes = avail,
                statusMessage = when {
                    accessible -> "Ready • ${resolvedPath ?: target.fixedAssetsPath}"
                    diag.isNotBlank() -> diag
                    !isInstalled -> "${target.displayName} is not installed."
                    else -> "Assets folder is not accessible yet."
                }
            )
        } catch (t: Throwable) {
            onBinderFailure(t)
            GameDestinationStatus(
                target = target,
                isInstalled = isInstalled,
                isAccessible = false,
                verifiedAssetsPath = target.fixedAssetsPath,
                statusMessage = t.message ?: "Unable to verify ${target.displayName}."
            )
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
            activeConnection = null
            needsCleanUnbind = true
            updateStatusFromEnvironment(
                diagnosticOverride = "Shizuku connection lost (${error.message ?: "binder died"}). Tap Connect Shizuku to reconnect.",
                failureCategoryOverride = ShizukuFailureCategory.BINDER_DISCONNECTED
            )
        }
    }

    private fun updateStatusFromEnvironment(
        diagnosticOverride: String? = null,
        failureCategoryOverride: ShizukuFailureCategory? = _statusFlow.value.failureCategory
    ): ShizukuStatus {
        val installed = isShizukuAppInstalled()
        val running = isShizukuRunning()
        val permitted = hasShizukuPermission()
        val connected = isServiceConnected()
        val serverVer = readShizukuVersion()

        val message = diagnosticOverride ?: when {
            !installed -> "Shizuku is not installed."
            !running -> "Shizuku binder unavailable. Start the Shizuku service."
            !permitted -> "Permission denied: Shizuku authorization required for bgminject."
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

        val resolvedCategory = when {
            connected -> null
            !installed || !running -> ShizukuFailureCategory.BINDER_UNAVAILABLE
            !permitted -> ShizukuFailureCategory.PERMISSION_DENIED
            manuallyDisconnected -> null
            else -> failureCategoryOverride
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
            shizukuServerVersion = serverVer,
            isConnecting = false,
            manuallyDisconnected = manuallyDisconnected,
            lastErrorCode = errCode,
            failureCategory = resolvedCategory,
            diagnosticReport = if (connected) current.diagnosticReport else null,
            diagnosticMessage = message
        )
        _statusFlow.value = next
        return next
    }
}
