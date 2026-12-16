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
import kotlinx.coroutines.delay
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

class ShizukuManager internal constructor(
    private val context: Context,
    private val remoteProcessServiceFactory: (() -> IShizukuFileService)? = null
) : ShizukuServiceClient {

    constructor(context: Context) : this(context, null)

    companion object {
        private const val TAG = "ShizukuManager"
        const val SHIZUKU_MANAGER_PACKAGE = "moe.shizuku.privileged.api"
        const val USER_SERVICE_TAG = "bgminject_shizuku_fs"
        private const val REQUEST_CODE_PERMISSION = 4102
        private const val USER_SERVICE_BIND_TIMEOUT_MS = 4_500L
        private const val PEEK_TIMEOUT_MS = 1_200L
        private const val HEALTH_CHECK_TIMEOUT_MS = 4_000L
        private const val UNBIND_SETTLE_DELAY_MS = 180L
        private const val TRANSPORT_USER_SERVICE = "UserService"
        private const val TRANSPORT_REMOTE_PROCESS = "Remote Process"
    }

    private data class BoundServiceHandle(
        val componentName: ComponentName?,
        val binder: IBinder,
        val connection: ServiceConnection
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectMutex = Mutex()
    private val binderLinkLock = Any()

    private val _statusFlow = MutableStateFlow(ShizukuStatus())
    override val statusFlow: StateFlow<ShizukuStatus> = _statusFlow.asStateFlow()

    @Volatile
    private var selectedTargetGame: GameTarget = GameTarget.MOBA

    @Volatile
    private var fileService: IShizukuFileService? = null

    @Volatile
    private var activeRemoteBridge: IShizukuFileService? = null

    @Volatile
    private var activeTransportLabel: String = ""

    @Volatile
    private var activeBinder: IBinder? = null

    @Volatile
    private var activeDeathRecipient: IBinder.DeathRecipient? = null

    @Volatile
    private var activeConnection: ServiceConnection? = null

    @Volatile
    private var manuallyDisconnected: Boolean = false

    @Volatile
    private var needsCleanUnbind: Boolean = false

    @Volatile
    private var autoBindSuppressedAfterFailure: Boolean = false

    @Volatile
    private var pendingBindDeferred: CompletableDeferred<BoundServiceHandle>? = null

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
        autoBindSuppressedAfterFailure = false
        scope.launch {
            refreshStatusAndAutoBindIfReady()
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        runCatching { Log.w(TAG, "Shizuku main binder died") }
        clearActiveServiceState(markNeedsCleanUnbind = true)
        autoBindSuppressedAfterFailure = false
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
                    autoBindSuppressedAfterFailure = false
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
        clearActiveServiceState(markNeedsCleanUnbind = false)
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        }
    }

    override fun currentStatus(): ShizukuStatus = _statusFlow.value

    override fun setSelectedTargetGame(target: GameTarget) {
        val prevTarget = selectedTargetGame
        selectedTargetGame = target
        val current = _statusFlow.value
        if (prevTarget != target || current.targetPackage != target.packageName) {
            val connected = isServiceConnected()
            _statusFlow.value = current.copy(
                targetPackage = target.packageName,
                resolvedAssetsPath = if (connected) null else target.fixedAssetsPath,
                androidDataListable = if (connected) current.androidDataListable else false,
                directoryExists = false,
                directoryListable = false,
                directoryReadable = false,
                writeTestPassed = false,
                readBackVerified = false,
                deleteTestPassed = false,
                diagnosticReport = null,
                lastErrorCode = if (connected) null else current.lastErrorCode
            )
        }
    }

    private fun isLiveService(svc: IShizukuFileService?): Boolean {
        if (svc == null) return false
        if (svc === activeRemoteBridge) {
            return if (svc is ShizukuRemoteProcessFileService) {
                svc.isBridgeAlive()
            } else {
                isShizukuRunning() &&
                    runCatching { svc.asBinder()?.let { it.isBinderAlive && it.pingBinder() } ?: true }
                        .getOrDefault(true)
            }
        }
        val binder = svc.asBinder() ?: return false
        return runCatching { binder.isBinderAlive && binder.pingBinder() }.getOrDefault(false)
    }

    override fun isServiceConnected(): Boolean = isLiveService(fileService)

    override fun requireService(): IShizukuFileService {
        val svc = fileService
        if (!isLiveService(svc)) {
            clearActiveServiceState(markNeedsCleanUnbind = svc != null && svc !== activeRemoteBridge)
            throw ShizukuDisconnectedException(
                "Shizuku file service is not connected. Reconnect Shizuku in Settings and retry."
            )
        }
        return svc!!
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
            autoBindSuppressedAfterFailure = false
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
        connectMutex.withLock {
            val installed = isShizukuAppInstalled()
            val running = isShizukuRunning()
            val permitted = hasShizukuPermission()

            if (isServiceConnected()) {
                return@withLock refreshAccessProbeInternal(selectedTargetGame)
            }

            if (running && permitted && !manuallyDisconnected && !autoBindSuppressedAfterFailure) {
                return@withLock connectAndVerifyLocked()
            }

            if (!running || !permitted) {
                autoBindSuppressedAfterFailure = false
                clearActiveServiceState(markNeedsCleanUnbind = false)
            }

            val current = _statusFlow.value
            if (autoBindSuppressedAfterFailure && running && permitted && current.failureCategory != null) {
                return@withLock current
            }

            updateStatusFromEnvironment(
                diagnosticOverride = when {
                    !installed -> "Shizuku app is not installed."
                    !running -> "Shizuku service is not running. Start Shizuku and retry."
                    !permitted -> "bgminject is not authorized in Shizuku. Tap Authorize Shizuku."
                    manuallyDisconnected -> "Shizuku file service disconnected. Tap Connect Shizuku."
                    else -> current.diagnosticMessage.ifBlank { "Ready to connect Shizuku." }
                },
                failureCategoryOverride = when {
                    !installed || !running -> ShizukuFailureCategory.BINDER_UNAVAILABLE
                    !permitted -> ShizukuFailureCategory.PERMISSION_DENIED
                    manuallyDisconnected -> null
                    else -> current.failureCategory
                }
            )
        }
    }

    suspend fun connectAndVerify(): ShizukuStatus = withContext(Dispatchers.IO) {
        connectMutex.withLock {
            manuallyDisconnected = false
            autoBindSuppressedAfterFailure = false
            connectAndVerifyLocked()
        }
    }

    private suspend fun connectAndVerifyLocked(): ShizukuStatus {
        val installed = isShizukuAppInstalled()
        val running = isShizukuRunning()
        val permitted = hasShizukuPermission()
        val serverVer = readShizukuVersion()

        if (!running) {
            clearActiveServiceState(markNeedsCleanUnbind = false)
            return updateStatusFromEnvironment(
                diagnosticOverride = if (installed) {
                    "Shizuku service unavailable. Open Shizuku and start the service first."
                } else {
                    "Shizuku is not installed on this device."
                },
                failureCategoryOverride = ShizukuFailureCategory.BINDER_UNAVAILABLE
            )
        }

        if (!permitted) {
            clearActiveServiceState(markNeedsCleanUnbind = false)
            return updateStatusFromEnvironment(
                diagnosticOverride = "Permission denied: bgminject is not authorized in Shizuku. Tap Authorize Shizuku.",
                failureCategoryOverride = ShizukuFailureCategory.PERMISSION_DENIED
            )
        }

        if (isServiceConnected()) {
            val alive = runCatching {
                val bundle = requireService().healthCheck()
                bundle.getBoolean(ShizukuFileUserService.KEY_HEALTH_OK, false)
            }.getOrDefault(false)
            if (alive) {
                return refreshAccessProbeInternal(selectedTargetGame)
            }
            clearActiveServiceState(markNeedsCleanUnbind = true)
        }

        val contractFailure = validateUserServiceContract()
        if (contractFailure != null) {
            clearActiveServiceState(markNeedsCleanUnbind = false)
            return updateStatusFromEnvironment(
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

        // Phase 1: If no forced reset is pending, try peeking an already-live UserService instance first.
        if (!needsCleanUnbind && activeConnection == null) {
            val peeked = tryBindExistingUserService()
            if (peeked != null) {
                val verified = verifyLiveBinderAndProbe(peeked)
                if (verified != null) {
                    return verified
                }
                needsCleanUnbind = true
            }
        }

        // Phase 2: Clean only if a dirty connection or prior unbind is actually pending, then bind UserService.
        if (needsCleanUnbind || activeConnection != null) {
            flushPriorUserService(killRemote = needsCleanUnbind || activeConnection != null)
        }

        var userServiceError: Throwable? = null
        val handle = try {
            awaitFreshUserServiceBind()
        } catch (t: Throwable) {
            userServiceError = t
            runCatching { Log.w(TAG, "Shizuku UserService bind threw: ${t.message}", t) }
            null
        }

        if (handle != null) {
            val verifiedStatus = verifyLiveBinderAndProbe(handle)
            if (verifiedStatus != null) {
                return verifiedStatus
            }
        }

        // Phase 3: Clean up the failed/timed-out UserService attempt cleanly, then establish direct
        // Shizuku Remote Process File Bridge over IShizukuService.newProcess (same authorized Binder).
        flushPriorUserService(killRemote = true)

        if (isShizukuRunning() && hasShizukuPermission()) {
            _statusFlow.value = _statusFlow.value.copy(
                shizukuInstalled = installed,
                shizukuRunning = true,
                permissionGranted = true,
                shizukuServerVersion = serverVer,
                isConnecting = true,
                diagnosticMessage = "Starting Shizuku remote file service (v$serverVer)…"
            )
            val remoteBridgeStatus = tryConnectRemoteProcessBridgeLocked()
            if (remoteBridgeStatus != null) {
                return remoteBridgeStatus
            }
        }

        autoBindSuppressedAfterFailure = true
        if (userServiceError != null) {
            val (category, detail) = classifyBindThrowable(userServiceError)
            return updateStatusFromEnvironment(
                diagnosticOverride = "${category.label}: $detail",
                failureCategoryOverride = category
            )
        }

        runCatching {
            Log.e(
                TAG,
                "Shizuku file service unavailable via both UserService (${USER_SERVICE_BIND_TIMEOUT_MS}ms) and Remote Process (tag=$USER_SERVICE_TAG)"
            )
        }
        val stillRunning = isShizukuRunning()
        val category = if (!stillRunning) {
            ShizukuFailureCategory.BINDER_UNAVAILABLE
        } else if (handle != null) {
            ShizukuFailureCategory.AIDL_IBINDER_MISMATCH
        } else {
            ShizukuFailureCategory.CONNECTION_TIMEOUT
        }
        val msg = if (!stillRunning) {
            "Shizuku stopped while starting file service. Restart Shizuku and retry."
        } else {
            "Shizuku v$serverVer is running & authorized, but neither UserService nor Remote Process file bridge responded. Keep Shizuku running in the background and tap Connect Shizuku."
        }
        return updateStatusFromEnvironment(
            diagnosticOverride = msg,
            failureCategoryOverride = category
        )
    }

    private fun createRemoteProcessBridge(): IShizukuFileService {
        val factory = remoteProcessServiceFactory
        if (factory != null) {
            return factory.invoke()
        }
        return ShizukuRemoteProcessFileService(
            initialRootPath = selectedTargetGame.fixedAssetsPath
                ?: ShizukuSafeFileEngine.DEFAULT_TARGET_ASSETS_DIR
        )
    }

    private fun tryConnectRemoteProcessBridgeLocked(): ShizukuStatus? {
        val bridge = runCatching { createRemoteProcessBridge() }.getOrElse { err ->
            runCatching { Log.e(TAG, "Failed to instantiate RemoteProcessFileService: ${err.message}", err) }
            return null
        }
        val health = runCatching { bridge.healthCheck() }.getOrElse { err ->
            runCatching { Log.w(TAG, "Shizuku Remote Process healthCheck failed: ${err.message}", err) }
            runCatching { bridge.destroy() }
            return null
        }
        if (!health.getBoolean(ShizukuFileUserService.KEY_HEALTH_OK, false)) {
            runCatching { bridge.destroy() }
            return null
        }

        activeRemoteBridge = bridge
        fileService = bridge
        activeConnection = null
        activeTransportLabel = health.getString(ShizukuFileUserService.KEY_CONNECTION_TRANSPORT)
            ?.takeIf { it.isNotBlank() }
            ?: TRANSPORT_REMOTE_PROCESS
        manuallyDisconnected = false
        needsCleanUnbind = false
        autoBindSuppressedAfterFailure = false

        val uid = health.getInt(ShizukuFileUserService.KEY_UID, -1)
        val pid = health.getInt(ShizukuFileUserService.KEY_PID, -1)
        runCatching {
            Log.i(TAG, "Verified Shizuku Remote Process bridge uid=$uid pid=$pid transport=$activeTransportLabel")
        }
        return refreshAccessProbeInternal(selectedTargetGame)
    }

    private suspend fun tryBindExistingUserService(): BoundServiceHandle? {
        val peekDeferred = CompletableDeferred<BoundServiceHandle>()
        val peekConnection = createServiceConnection(peekDeferred, failFastOnDisconnect = false)
        activeConnection = peekConnection

        val peekResult = withContext(Dispatchers.Main.immediate) {
            runCatching { Shizuku.peekUserService(userServiceArgs, peekConnection) }.getOrDefault(-1)
        }

        if (peekResult < 0) {
            withContext(Dispatchers.Main.immediate) {
                runCatching {
                    if (isShizukuRunning()) {
                        Shizuku.unbindUserService(userServiceArgs, peekConnection, false)
                    }
                }
            }
            if (activeConnection === peekConnection) {
                activeConnection = null
            }
            return null
        }

        pendingBindDeferred = peekDeferred
        return try {
            withTimeoutOrNull(PEEK_TIMEOUT_MS) {
                peekDeferred.await()
            }
        } catch (_: Throwable) {
            null
        } finally {
            if (pendingBindDeferred === peekDeferred) {
                pendingBindDeferred = null
            }
        }
    }

    private suspend fun awaitFreshUserServiceBind(): BoundServiceHandle? {
        val attemptDeferred = CompletableDeferred<BoundServiceHandle>()
        val attemptConnection = createServiceConnection(attemptDeferred, failFastOnDisconnect = true)
        activeConnection = attemptConnection
        pendingBindDeferred = attemptDeferred

        return try {
            withContext(Dispatchers.Main.immediate) {
                Shizuku.bindUserService(userServiceArgs, attemptConnection)
            }
            withTimeoutOrNull(USER_SERVICE_BIND_TIMEOUT_MS) {
                attemptDeferred.await()
            }
        } finally {
            if (pendingBindDeferred === attemptDeferred) {
                pendingBindDeferred = null
            }
        }
    }

    private fun createServiceConnection(
        deferred: CompletableDeferred<BoundServiceHandle>,
        failFastOnDisconnect: Boolean
    ): ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (activeConnection !== this) {
                runCatching { Log.w(TAG, "Ignoring stale onServiceConnected for $name") }
                return
            }
            if (binder == null) {
                deferred.completeExceptionally(
                    ShizukuBinderContractException(
                        ShizukuFailureCategory.USERSERVICE_LAUNCH_FAILURE,
                        "Shizuku returned a null binder for ${name?.className ?: USER_SERVICE_TAG}."
                    )
                )
                return
            }
            if (!runCatching { binder.isBinderAlive && binder.pingBinder() }.getOrDefault(false)) {
                deferred.completeExceptionally(
                    ShizukuBinderContractException(
                        ShizukuFailureCategory.BINDER_DISCONNECTED,
                        "Shizuku file service failed initial ping check."
                    )
                )
                return
            }
            val descriptor = runCatching { binder.interfaceDescriptor }.getOrNull()
            if (!descriptor.isNullOrBlank() && descriptor != IShizukuFileService.DESCRIPTOR) {
                deferred.completeExceptionally(
                    ShizukuBinderContractException(
                        ShizukuFailureCategory.AIDL_IBINDER_MISMATCH,
                        "Service interface mismatch: expected ${IShizukuFileService.DESCRIPTOR}, got $descriptor."
                    )
                )
                return
            }
            runCatching {
                Log.i(TAG, "UserService IBinder received component=${name?.flattenToShortString()} tag=$USER_SERVICE_TAG")
            }
            deferred.complete(BoundServiceHandle(name, binder, this))
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            runCatching { Log.w(TAG, "UserService onServiceDisconnected component=$name") }
            val isCurrent = activeConnection === this
            if (isCurrent) {
                clearActiveServiceState(markNeedsCleanUnbind = true)
            }
            if (!deferred.isCompleted) {
                if (failFastOnDisconnect) {
                    deferred.completeExceptionally(
                        ShizukuBinderContractException(
                            ShizukuFailureCategory.BINDER_DISCONNECTED,
                            "Shizuku file service stopped or disconnected during startup."
                        )
                    )
                }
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

        override fun onBindingDied(name: ComponentName?) {
            runCatching { Log.w(TAG, "UserService onBindingDied component=$name") }
            val isCurrent = activeConnection === this
            if (isCurrent) {
                clearActiveServiceState(markNeedsCleanUnbind = true)
            }
            if (!deferred.isCompleted) {
                deferred.completeExceptionally(
                    ShizukuBinderContractException(
                        ShizukuFailureCategory.BINDER_DISCONNECTED,
                        "Shizuku binding died during startup."
                    )
                )
            } else if (isCurrent) {
                updateStatusFromEnvironment(
                    diagnosticOverride = "Shizuku file service binding died. Tap Connect Shizuku to reconnect.",
                    failureCategoryOverride = ShizukuFailureCategory.BINDER_DISCONNECTED
                )
            }
        }

        override fun onNullBinding(name: ComponentName?) {
            runCatching { Log.e(TAG, "UserService onNullBinding component=$name") }
            val isCurrent = activeConnection === this
            if (isCurrent) {
                clearActiveServiceState(markNeedsCleanUnbind = true)
            }
            if (!deferred.isCompleted) {
                deferred.completeExceptionally(
                    ShizukuBinderContractException(
                        ShizukuFailureCategory.USERSERVICE_LAUNCH_FAILURE,
                        "Shizuku returned a null binding for ${name?.className ?: USER_SERVICE_TAG}."
                    )
                )
            }
        }
    }

    private suspend fun verifyLiveBinderAndProbe(handle: BoundServiceHandle): ShizukuStatus? {
        val stub = runCatching { IShizukuFileService.Stub.asInterface(handle.binder) }.getOrNull()
            ?: return null

        val health = withTimeoutOrNull(HEALTH_CHECK_TIMEOUT_MS) {
            runCatching { stub.healthCheck() }.getOrNull()
        } ?: return null

        if (!health.getBoolean(ShizukuFileUserService.KEY_HEALTH_OK, false)) {
            return null
        }
        val remoteDescriptor = health.getString(ShizukuFileUserService.KEY_INTERFACE_DESCRIPTOR).orEmpty()
        if (remoteDescriptor.isNotBlank() && remoteDescriptor != IShizukuFileService.DESCRIPTOR) {
            return null
        }

        linkBinderDeathRecipient(handle.binder, handle.connection)
        activeRemoteBridge = null
        fileService = stub
        activeConnection = handle.connection
        activeTransportLabel = health.getString(ShizukuFileUserService.KEY_CONNECTION_TRANSPORT)
            ?.takeIf { it.isNotBlank() }
            ?: TRANSPORT_USER_SERVICE
        manuallyDisconnected = false
        needsCleanUnbind = false
        autoBindSuppressedAfterFailure = false

        val uid = health.getInt(ShizukuFileUserService.KEY_UID, -1)
        val pid = health.getInt(ShizukuFileUserService.KEY_PID, -1)
        runCatching {
            Log.i(TAG, "Verified UserService healthCheck ok uid=$uid pid=$pid tag=$USER_SERVICE_TAG")
        }

        return refreshAccessProbeInternal(selectedTargetGame)
    }

    private fun linkBinderDeathRecipient(binder: IBinder, ownerConnection: ServiceConnection) {
        synchronized(binderLinkLock) {
            unlinkCurrentDeathRecipientLocked()
            val recipient = IBinder.DeathRecipient {
                runCatching { Log.w(TAG, "UserService IBinder DeathRecipient triggered") }
                if (activeConnection === ownerConnection || activeBinder === binder) {
                    clearActiveServiceState(markNeedsCleanUnbind = true)
                    updateStatusFromEnvironment(
                        diagnosticOverride = "Shizuku file service process terminated. Tap Connect Shizuku to reconnect.",
                        failureCategoryOverride = ShizukuFailureCategory.BINDER_DISCONNECTED
                    )
                }
            }
            val linked = runCatching {
                binder.linkToDeath(recipient, 0)
                true
            }.getOrDefault(false)
            if (linked) {
                activeBinder = binder
                activeDeathRecipient = recipient
            }
        }
    }

    private fun clearActiveServiceState(markNeedsCleanUnbind: Boolean) {
        synchronized(binderLinkLock) {
            unlinkCurrentDeathRecipientLocked()
            activeBinder = null
        }
        val bridgeToClose = activeRemoteBridge
        activeRemoteBridge = null
        if (bridgeToClose != null) {
            runCatching { bridgeToClose.destroy() }
        }
        fileService = null
        activeConnection = null
        activeTransportLabel = ""
        if (markNeedsCleanUnbind) {
            needsCleanUnbind = true
        }
    }

    private fun unlinkCurrentDeathRecipientLocked() {
        val binder = activeBinder
        val recipient = activeDeathRecipient
        if (binder != null && recipient != null) {
            runCatching { binder.unlinkToDeath(recipient, 0) }
        }
        activeDeathRecipient = null
    }

    private suspend fun flushPriorUserService(killRemote: Boolean) {
        val conn = activeConnection ?: createNoOpConnection()
        clearActiveServiceState(markNeedsCleanUnbind = false)

        if (isShizukuRunning()) {
            withContext(Dispatchers.Main.immediate) {
                if (killRemote) {
                    runCatching { Shizuku.unbindUserService(userServiceArgs, conn, true) }
                }
                // Always also call remove=false so ShizukuServiceConnections.CACHE[tag] and its connection set
                // are evicted immediately instead of waiting on async death callbacks.
                runCatching { Shizuku.unbindUserService(userServiceArgs, conn, false) }
            }
            if (killRemote) {
                delay(UNBIND_SETTLE_DELAY_MS)
            }
        }
        needsCleanUnbind = false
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
        autoBindSuppressedAfterFailure = false
        val hadUserService = activeConnection != null && activeRemoteBridge == null
        val connToUnbind = activeConnection ?: createNoOpConnection()
        clearActiveServiceState(markNeedsCleanUnbind = false)
        pendingBindDeferred?.cancel()
        pendingBindDeferred = null
        if (hadUserService) {
            scope.launch(Dispatchers.Main.immediate) {
                runCatching {
                    if (isShizukuRunning()) {
                        Shizuku.unbindUserService(userServiceArgs, connToUnbind, true)
                        Shizuku.unbindUserService(userServiceArgs, connToUnbind, false)
                    }
                }
            }
        }
        updateStatusFromEnvironment("Shizuku file service disconnected.", failureCategoryOverride = null)
    }

    override fun refreshAccessProbe(target: GameTarget): ShizukuStatus {
        return refreshAccessProbeInternal(target)
    }

    private fun refreshAccessProbeInternal(target: GameTarget): ShizukuStatus {
        selectedTargetGame = target
        val installed = isShizukuAppInstalled()
        val running = isShizukuRunning()
        val permitted = hasShizukuPermission()
        val svc = fileService
        if (!running || !permitted || !isLiveService(svc)) {
            if (svc != null) {
                clearActiveServiceState(markNeedsCleanUnbind = svc !== activeRemoteBridge)
            }
            return updateStatusFromEnvironment(
                failureCategoryOverride = when {
                    !running -> ShizukuFailureCategory.BINDER_UNAVAILABLE
                    !permitted -> ShizukuFailureCategory.PERMISSION_DENIED
                    else -> _statusFlow.value.failureCategory
                }
            )
        }

        val activeSvc = svc!!
        return try {
            val bundle = activeSvc.verifyTargetAccessForPackage(target.packageName)
            val exists = bundle.getBoolean(ShizukuFileUserService.KEY_EXISTS, false)
            val listable = bundle.getBoolean(ShizukuFileUserService.KEY_LISTABLE, false)
            val readable = bundle.getBoolean(ShizukuFileUserService.KEY_READABLE, false)
            val writable = bundle.getBoolean(ShizukuFileUserService.KEY_WRITABLE, false)
            val readBack = bundle.getBoolean(ShizukuFileUserService.KEY_READBACK_VERIFIED, false)
            val deleteOk = bundle.getBoolean(ShizukuFileUserService.KEY_DELETE_VERIFIED, false)
            val androidDataListable = bundle.getBoolean(ShizukuFileUserService.KEY_ANDROID_DATA_LISTABLE, false)
            val avail = bundle.getLong(ShizukuFileUserService.KEY_AVAILABLE_BYTES, 0L)
            val uid = bundle.getInt(ShizukuFileUserService.KEY_UID, -1)
            val diag = bundle.getString(ShizukuFileUserService.KEY_DIAGNOSTIC).orEmpty()
            val resolvedPath = bundle.getString(ShizukuFileUserService.KEY_RESOLVED_PATH)
                ?.takeIf { it.isNotBlank() }
            val transport = bundle.getString(ShizukuFileUserService.KEY_CONNECTION_TRANSPORT)
                ?.takeIf { it.isNotBlank() }
                ?: activeTransportLabel.ifBlank {
                    if (activeSvc === activeRemoteBridge) TRANSPORT_REMOTE_PROCESS else TRANSPORT_USER_SERVICE
                }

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
            val listDetail = when {
                listable && androidDataListable -> "Listed Android/data and target assets directory."
                listable -> "Target directory listing succeeded."
                androidDataListable -> "Listed Android/data, but target directory listing failed."
                else -> "Listing denied or unavailable."
            }

            val report = StorageDiagnosticReport(
                backend = StorageMode.SHIZUKU,
                steps = listOf(
                    StorageCheckResult(StorageCheckStep.CONNECTION, true, "Shizuku $transport ($uidLabel)"),
                    StorageCheckResult(
                        StorageCheckStep.DIRECTORY_EXISTS,
                        exists,
                        if (exists) "Verified path: ${resolvedPath ?: target.fixedAssetsPath ?: target.packageName}"
                        else diag.ifBlank { "Target game directory missing for ${target.displayName}." }
                    ),
                    StorageCheckResult(StorageCheckStep.DIRECTORY_LISTABLE, listable, listDetail),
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
                androidDataListable = androidDataListable,
                directoryExists = exists,
                directoryListable = listable,
                directoryReadable = readable,
                writeTestPassed = writable,
                readBackVerified = readBack,
                deleteTestPassed = deleteOk,
                availableTargetBytes = avail,
                serviceUid = uid,
                shizukuServerVersion = readShizukuVersion(),
                connectionTransport = transport,
                isConnecting = false,
                manuallyDisconnected = false,
                targetPackage = target.packageName,
                resolvedAssetsPath = resolvedPath,
                lastErrorCode = errCode,
                failureCategory = null,
                diagnosticReport = report,
                diagnosticMessage = diag.ifBlank {
                    if (exists && listable && readable && writable && readBack && deleteOk) {
                        "Shizuku $transport verified for ${target.displayName} ($uidLabel)."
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
        if (!isShizukuRunning() || !hasShizukuPermission() || !isLiveService(svc)) {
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

        val activeSvc = svc!!
        return try {
            val bundle = activeSvc.inspectGameDestination(target.packageName)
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
        if (isLiveService(svc)) {
            try {
                val bundle = svc!!.checkPackageRunning(packageName)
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
            clearActiveServiceState(markNeedsCleanUnbind = true)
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
            manuallyDisconnected -> "Shizuku file service disconnected."
            !connected -> "File service not connected yet."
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
        val activeTarget = selectedTargetGame
        val keepTargetResults = connected && current.targetPackage == activeTarget.packageName
        val next = ShizukuStatus(
            shizukuInstalled = installed,
            shizukuRunning = running,
            permissionGranted = permitted,
            userServiceConnected = connected,
            androidDataListable = if (keepTargetResults) current.androidDataListable else false,
            directoryExists = if (keepTargetResults) current.directoryExists else false,
            directoryListable = if (keepTargetResults) current.directoryListable else false,
            directoryReadable = if (keepTargetResults) current.directoryReadable else false,
            writeTestPassed = if (keepTargetResults) current.writeTestPassed else false,
            readBackVerified = if (keepTargetResults) current.readBackVerified else false,
            deleteTestPassed = if (keepTargetResults) current.deleteTestPassed else false,
            availableTargetBytes = if (keepTargetResults) current.availableTargetBytes else 0L,
            serviceUid = if (connected) current.serviceUid else -1,
            shizukuServerVersion = serverVer,
            connectionTransport = if (connected) activeTransportLabel else "",
            isConnecting = false,
            manuallyDisconnected = manuallyDisconnected,
            targetPackage = activeTarget.packageName,
            resolvedAssetsPath = if (keepTargetResults) current.resolvedAssetsPath else activeTarget.fixedAssetsPath,
            lastErrorCode = errCode,
            failureCategory = resolvedCategory,
            diagnosticReport = if (keepTargetResults) current.diagnosticReport else null,
            diagnosticMessage = message
        )
        _statusFlow.value = next
        return next
    }
}
