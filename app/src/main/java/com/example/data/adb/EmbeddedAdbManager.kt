package com.example.data.adb

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.example.core.model.AppBackendConfig
import com.example.core.model.GameProcessCheckResult
import com.example.core.model.GameProcessState
import com.example.core.model.StorageDiagnosticErrorCode
import com.example.core.model.StorageDiagnosticReport
import com.example.core.model.StorageMode
import com.example.core.model.WirelessAdbStatus
import com.example.data.storage.ClassifiedStorageException
import com.example.data.storage.EmbeddedAdbAssetTargetStorage
import com.example.data.storage.StorageProbeRunner
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbAuthenticationFailedException
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.AdbStream
import io.github.muntashirakon.adb.android.AdbMdns
import io.github.muntashirakon.adb.android.AndroidUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.conscrypt.Conscrypt
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.security.PrivateKey
import java.security.Security
import java.security.cert.Certificate
import java.util.concurrent.TimeUnit

class AdbDisconnectedException(
    message: String,
    val errorCode: StorageDiagnosticErrorCode = StorageDiagnosticErrorCode.ADB_CONNECTION_FAILED,
    cause: Throwable? = null
) : IOException(message, cause)

data class AdbCommandResult(
    val exitCode: Int,
    val output: String
)

interface WirelessAdbClient {
    val statusFlow: StateFlow<WirelessAdbStatus>
    fun currentStatus(): WirelessAdbStatus
    fun isConnected(): Boolean
    fun adbUid(): Int
    fun openSyncSession(): AdbSyncSession
    fun runConfinedShell(command: String): AdbCommandResult
    fun onConnectionLost(error: Throwable): AdbDisconnectedException
    fun refreshAccessProbe(): StorageDiagnosticReport
    fun checkTargetGameRunning(packageName: String): GameProcessCheckResult
}

internal class BgmAdbConnectionManager(
    private val keyStorage: AdbKeyStorage
) : AbsAdbConnectionManager() {

    init {
        api = Build.VERSION.SDK_INT
        setThrowOnUnauthorised(true)
        setTimeout(15, TimeUnit.SECONDS)
    }

    override fun getPrivateKey(): PrivateKey = keyStorage.getOrCreateKeys().privateKey

    override fun getCertificate(): Certificate = keyStorage.getOrCreateKeys().certificate

    override fun getDeviceName(): String =
        "bgminject-${Build.MODEL.replace(Regex("[^A-Za-z0-9_-]"), "").take(16)}"
}

/**
 * Manages built-in Android 11+ Wireless Debugging TLS pairing, mDNS discovery,
 * connection lifecycle, confined storage probing, and target game process checks.
 * Does NOT expose any interactive or unrestricted shell terminal to UI callers.
 */
class EmbeddedAdbManager(
    private val context: Context,
    private val keyStorage: AdbKeyStorage = AdbKeyStorage(File(context.filesDir, "adb_keys"))
) : WirelessAdbClient {

    companion object {
        private const val TARGET_ASSETS_PATH =
            "/storage/emulated/0/Android/data/${AppBackendConfig.TARGET_GAME_PACKAGE}/files/dragon2017/assets"
        private const val PREF_PAIRED_MARKER = "adb_paired_ok"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opMutex = Mutex()
    private val pairedMarkerFile = File(context.filesDir, "adb_keys/$PREF_PAIRED_MARKER")

    private val _statusFlow = MutableStateFlow(
        WirelessAdbStatus(
            androidVersionSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
            isPaired = keyStorage.hasPersistedKeys() && pairedMarkerFile.exists(),
            diagnosticMessage = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                "Local ADB Wireless Debugging requires Android 11+ (API 30). Use Shizuku or SAF."
            } else {
                "Enable Developer options -> Wireless debugging, then pair and connect Local ADB."
            }
        )
    )
    override val statusFlow: StateFlow<WirelessAdbStatus> = _statusFlow.asStateFlow()

    @Volatile
    private var connectionManager: BgmAdbConnectionManager? = null

    private var pairingMdns: AdbMdns? = null
    private var connectMdns: AdbMdns? = null

    init {
        runCatching {
            if (Security.getProvider("Conscrypt") == null) {
                Security.insertProviderAt(Conscrypt.newProvider(), 1)
            }
        }
    }

    override fun currentStatus(): WirelessAdbStatus = _statusFlow.value

    override fun isConnected(): Boolean {
        val mgr = connectionManager ?: return false
        return runCatching { mgr.isConnected }.getOrDefault(false)
    }

    override fun adbUid(): Int = _statusFlow.value.adbUid

    fun suggestedLocalIp(): String {
        val discovered = _statusFlow.value.discoveredConnectHost
            ?: _statusFlow.value.discoveredPairHost
        if (!discovered.isNullOrBlank()) return discovered
        return runCatching { AndroidUtils.getHostIpAddress(context) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "127.0.0.1"
    }

    fun startDiscovery() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            _statusFlow.value = _statusFlow.value.copy(
                androidVersionSupported = false,
                isDiscovering = false,
                lastErrorCode = StorageDiagnosticErrorCode.WIRELESS_DEBUGGING_DISABLED,
                diagnosticMessage = "Built-in Wireless Debugging TLS discovery requires Android 11+."
            )
            return
        }

        stopDiscovery()
        _statusFlow.value = _statusFlow.value.copy(isDiscovering = true)

        runCatching {
            pairingMdns = AdbMdns(
                context.applicationContext,
                AdbMdns.SERVICE_TYPE_TLS_PAIRING
            ) { address: InetAddress?, port: Int ->
                if (address != null && port > 0) {
                    val host = address.hostAddress ?: return@AdbMdns
                    _statusFlow.value = _statusFlow.value.copy(
                        discoveredPairHost = host,
                        discoveredPairPort = port,
                        wirelessDebuggingLikelyDisabled = false
                    )
                }
            }.also { it.start() }

            connectMdns = AdbMdns(
                context.applicationContext,
                AdbMdns.SERVICE_TYPE_TLS_CONNECT
            ) { address: InetAddress?, port: Int ->
                if (address != null && port > 0) {
                    val host = address.hostAddress ?: return@AdbMdns
                    _statusFlow.value = _statusFlow.value.copy(
                        discoveredConnectHost = host,
                        discoveredConnectPort = port,
                        wirelessDebuggingLikelyDisabled = false
                    )
                }
            }.also { it.start() }
        }.onFailure { err ->
            _statusFlow.value = _statusFlow.value.copy(
                isDiscovering = false,
                diagnosticMessage = "mDNS discovery unavailable (${err.message ?: "NSD error"}). Enter IP and port manually."
            )
        }
    }

    fun stopDiscovery() {
        runCatching { pairingMdns?.stop() }
        runCatching { connectMdns?.stop() }
        pairingMdns = null
        connectMdns = null
        if (_statusFlow.value.isDiscovering) {
            _statusFlow.value = _statusFlow.value.copy(isDiscovering = false)
        }
    }

    suspend fun pair(
        hostInput: String,
        pairingPortInput: Int,
        pairingCodeInput: String
    ): Result<WirelessAdbStatus> = withContext(Dispatchers.IO) {
        opMutex.withLock {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                val updated = _statusFlow.value.copy(
                    androidVersionSupported = false,
                    lastErrorCode = StorageDiagnosticErrorCode.WIRELESS_DEBUGGING_DISABLED,
                    diagnosticMessage = "Wireless Debugging pairing requires Android 11+ (API 30)."
                )
                _statusFlow.value = updated
                return@withLock Result.failure(
                    ClassifiedStorageException(
                        StorageDiagnosticErrorCode.WIRELESS_DEBUGGING_DISABLED,
                        updated.diagnosticMessage,
                        failedStep = "Local ADB Pairing"
                    )
                )
            }

            val host = hostInput.trim().ifBlank { suggestedLocalIp() }
            val code = pairingCodeInput.trim()
            if (pairingPortInput !in 1..65535) {
                val msg = "Enter a valid Wireless Debugging pairing port (1–65535)."
                _statusFlow.value = _statusFlow.value.copy(
                    lastErrorCode = StorageDiagnosticErrorCode.PAIRING_FAILED,
                    diagnosticMessage = msg
                )
                return@withLock Result.failure(
                    ClassifiedStorageException(StorageDiagnosticErrorCode.PAIRING_FAILED, msg, "Local ADB Pairing")
                )
            }
            if (code.length != 6 || !code.all { it.isDigit() }) {
                val msg = "Pairing code must be the 6-digit number shown in Android's pairing dialog."
                _statusFlow.value = _statusFlow.value.copy(
                    lastErrorCode = StorageDiagnosticErrorCode.PAIRING_CODE_INVALID_OR_EXPIRED,
                    diagnosticMessage = msg
                )
                return@withLock Result.failure(
                    ClassifiedStorageException(
                        StorageDiagnosticErrorCode.PAIRING_CODE_INVALID_OR_EXPIRED,
                        msg,
                        "Local ADB Pairing"
                    )
                )
            }

            _statusFlow.value = _statusFlow.value.copy(
                isPairing = true,
                lastErrorCode = null,
                diagnosticMessage = "Pairing with $host:$pairingPortInput…"
            )

            return@withLock try {
                val mgr = getOrCreateManager()
                val paired = mgr.pair(host, pairingPortInput, code)
                if (!paired) {
                    throw IOException("Pairing failed — verify pairing code and ensure the Android pairing popup is still open.")
                }
                pairedMarkerFile.parentFile?.mkdirs()
                pairedMarkerFile.writeText("paired:${System.currentTimeMillis()}")
                val next = _statusFlow.value.copy(
                    isPaired = true,
                    isPairing = false,
                    wirelessDebuggingLikelyDisabled = false,
                    lastErrorCode = null,
                    diagnosticMessage = "Device paired successfully. Now connect using the Wireless Debugging connection port."
                )
                _statusFlow.value = next
                Result.success(next)
            } catch (t: Throwable) {
                val mappedCode = classifyPairingError(t)
                val msg = when (mappedCode) {
                    StorageDiagnosticErrorCode.PAIRING_CODE_INVALID_OR_EXPIRED ->
                        "Incorrect or expired 6-digit pairing code. Re-open Android's pairing dialog and try again."
                    StorageDiagnosticErrorCode.WIRELESS_DEBUGGING_DISABLED ->
                        "Wireless Debugging appears disabled. Turn it on in Developer options and ensure Wi-Fi is connected."
                    else ->
                        "Pairing failed (${t.message ?: t.javaClass.simpleName}). Confirm host $host and pairing port $pairingPortInput."
                }
                _statusFlow.value = _statusFlow.value.copy(
                    isPairing = false,
                    lastErrorCode = mappedCode,
                    diagnosticMessage = msg
                )
                Result.failure(ClassifiedStorageException(mappedCode, msg, "Local ADB Pairing", t))
            }
        }
    }

    suspend fun connect(
        hostInput: String,
        connectPortInput: Int
    ): Result<WirelessAdbStatus> = withContext(Dispatchers.IO) {
        opMutex.withLock {
            val host = hostInput.trim().ifBlank {
                _statusFlow.value.discoveredConnectHost ?: suggestedLocalIp()
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                val msg = "Local ADB Wireless Debugging requires Android 11+ (API 30)."
                _statusFlow.value = _statusFlow.value.copy(
                    androidVersionSupported = false,
                    lastErrorCode = StorageDiagnosticErrorCode.WIRELESS_DEBUGGING_DISABLED,
                    diagnosticMessage = msg
                )
                return@withLock Result.failure(
                    ClassifiedStorageException(StorageDiagnosticErrorCode.WIRELESS_DEBUGGING_DISABLED, msg, "Local ADB Connect")
                )
            }
            if (connectPortInput !in 1..65535) {
                val msg = "Enter a valid Wireless Debugging connection port (shown on the Wireless debugging main page)."
                _statusFlow.value = _statusFlow.value.copy(
                    lastErrorCode = StorageDiagnosticErrorCode.ADB_CONNECTION_FAILED,
                    diagnosticMessage = msg
                )
                return@withLock Result.failure(
                    ClassifiedStorageException(StorageDiagnosticErrorCode.ADB_CONNECTION_FAILED, msg, "Local ADB Connect")
                )
            }

            _statusFlow.value = _statusFlow.value.copy(
                isConnecting = true,
                shellConnected = false,
                manuallyDisconnected = false,
                lastErrorCode = null,
                diagnosticMessage = "Connecting over TLS to $host:$connectPortInput…"
            )

            return@withLock try {
                val mgr = getOrCreateManager()
                if (mgr.isConnected) {
                    runCatching { mgr.disconnect() }
                }
                val connected = mgr.connect(host, connectPortInput)
                if (!connected || !mgr.isConnected) {
                    throw IOException("ADB TLS handshake did not establish an active session.")
                }

                val (uid, shellOk) = verifyShellSession(mgr)
                if (!shellOk) {
                    runCatching { mgr.disconnect() }
                    throw IOException("ADB TLS connected, but ADB shell session verification failed.")
                }

                _statusFlow.value = _statusFlow.value.copy(
                    isPaired = true,
                    isConnecting = false,
                    isConnected = true,
                    shellConnected = true,
                    activeHost = host,
                    activePort = connectPortInput,
                    adbUid = uid,
                    manuallyDisconnected = false,
                    wirelessDebuggingLikelyDisabled = false
                )
                pairedMarkerFile.parentFile?.mkdirs()
                runCatching { pairedMarkerFile.writeText("connected:${System.currentTimeMillis()}") }

                val report = refreshAccessProbeInternal()
                val finalStatus = _statusFlow.value
                if (!report.allPassed) {
                    val code = report.errorCode ?: StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE
                    Result.failure(ClassifiedStorageException(code, report.summary, "Storage Verification"))
                } else {
                    Result.success(finalStatus)
                }
            } catch (t: Throwable) {
                val code = classifyConnectError(t)
                if (code == StorageDiagnosticErrorCode.ADB_AUTH_REJECTED) {
                    runCatching { pairedMarkerFile.delete() }
                }
                val msg = when (code) {
                    StorageDiagnosticErrorCode.ADB_AUTH_REJECTED ->
                        "ADB authentication rejected or pairing required. Pair bgminject using a fresh 6-digit pairing code."
                    StorageDiagnosticErrorCode.WIRELESS_DEBUGGING_DISABLED ->
                        "Wireless Debugging is disabled or unreachable on $host:$connectPortInput."
                    else ->
                        "Local ADB connection failed: ${t.message ?: t.javaClass.simpleName}"
                }
                val likelyDisabled = code == StorageDiagnosticErrorCode.WIRELESS_DEBUGGING_DISABLED ||
                    (_statusFlow.value.discoveredConnectPort == null && msg.contains("refused", ignoreCase = true))

                _statusFlow.value = _statusFlow.value.copy(
                    isConnecting = false,
                    isConnected = false,
                    shellConnected = false,
                    isPaired = if (code == StorageDiagnosticErrorCode.ADB_AUTH_REJECTED) false else _statusFlow.value.isPaired,
                    wirelessDebuggingLikelyDisabled = likelyDisabled,
                    lastErrorCode = code,
                    directoryExists = false,
                    directoryListable = false,
                    directoryReadable = false,
                    writeTestPassed = false,
                    readBackVerified = false,
                    deleteTestPassed = false,
                    diagnosticMessage = msg
                )
                Result.failure(ClassifiedStorageException(code, msg, "Local ADB Connect", t))
            }
        }
    }

    suspend fun reconnect(
        fallbackHost: String? = null,
        fallbackPort: Int? = null
    ): Result<WirelessAdbStatus> {
        val current = _statusFlow.value
        val host = current.discoveredConnectHost
            ?: current.activeHost
            ?: fallbackHost
            ?: suggestedLocalIp()
        val port = current.discoveredConnectPort
            ?: current.activePort
            ?: fallbackPort
            ?: -1

        if (port !in 1..65535 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return withContext(Dispatchers.IO) {
                opMutex.withLock {
                    _statusFlow.value = _statusFlow.value.copy(
                        isConnecting = true,
                        shellConnected = false,
                        manuallyDisconnected = false,
                        diagnosticMessage = "Discovering active Wireless Debugging port via mDNS…"
                    )
                    try {
                        val mgr = getOrCreateManager()
                        val autoOk = mgr.connectTls(context.applicationContext, 6_000L)
                        if (!autoOk || !mgr.isConnected) {
                            throw IOException("Could not auto-discover Wireless Debugging port. Enter the current port manually.")
                        }
                        val (uid, shellOk) = verifyShellSession(mgr)
                        if (!shellOk) {
                            runCatching { mgr.disconnect() }
                            throw IOException("ADB TLS connected, but ADB shell session verification failed.")
                        }
                        _statusFlow.value = _statusFlow.value.copy(
                            isPaired = true,
                            isConnecting = false,
                            isConnected = true,
                            shellConnected = true,
                            activeHost = mgr.hostAddress ?: host,
                            adbUid = uid,
                            manuallyDisconnected = false
                        )
                        refreshAccessProbeInternal()
                        Result.success(_statusFlow.value)
                    } catch (t: Throwable) {
                        val code = classifyConnectError(t)
                        _statusFlow.value = _statusFlow.value.copy(
                            isConnecting = false,
                            isConnected = false,
                            shellConnected = false,
                            lastErrorCode = code,
                            diagnosticMessage = t.message ?: "Local ADB auto-connect failed."
                        )
                        Result.failure(ClassifiedStorageException(code, t.message ?: "Local ADB auto-connect failed", "Local ADB Reconnect", t))
                    }
                }
            }
        }

        return connect(host, port)
    }

    fun disconnect() {
        runCatching { connectionManager?.disconnect() }
        _statusFlow.value = _statusFlow.value.copy(
            isConnected = false,
            shellConnected = false,
            isConnecting = false,
            manuallyDisconnected = true,
            adbUid = -1,
            directoryExists = false,
            directoryListable = false,
            directoryReadable = false,
            writeTestPassed = false,
            readBackVerified = false,
            deleteTestPassed = false,
            availableTargetBytes = -1L,
            diagnosticReport = null,
            diagnosticMessage = "Local ADB disconnected."
        )
    }

    override fun openSyncSession(): AdbSyncSession {
        val mgr = connectionManager
        if (mgr == null || !runCatching { mgr.isConnected }.getOrDefault(false)) {
            throw onConnectionLost(IOException("Local ADB connection is closed."))
        }
        return try {
            val stream: AdbStream = mgr.openStream("sync:")
            AdbSyncSession(
                input = stream.openInputStream(),
                output = stream.openOutputStream(),
                closeHandle = stream
            )
        } catch (t: Throwable) {
            throw onConnectionLost(t)
        }
    }

    override fun runConfinedShell(command: String): AdbCommandResult {
        val mgr = connectionManager
        if (mgr == null || !runCatching { mgr.isConnected }.getOrDefault(false)) {
            throw onConnectionLost(IOException("Local ADB connection is not active."))
        }
        return try {
            val wrapped = "$command; printf '\\n__BGM_EXIT:%d__\\n' \$?"
            val stream = mgr.openStream("shell:$wrapped")
            val raw = stream.use { s ->
                s.openInputStream().bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
            val exitRegex = Regex("__BGM_EXIT:(\\d+)__")
            val match = exitRegex.findAll(raw).lastOrNull()
            val code = match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val cleanOut = raw.replace(exitRegex, "").trimEnd()
            AdbCommandResult(exitCode = code, output = cleanOut)
        } catch (t: Throwable) {
            if (isConnectionException(t)) {
                throw onConnectionLost(t)
            }
            throw IOException("ADB command execution failed: ${t.message}", t)
        }
    }

    override fun onConnectionLost(error: Throwable): AdbDisconnectedException {
        val disconnected = AdbDisconnectedException(
            message = "Local ADB connection lost: ${error.message ?: "connection dropped"}.",
            errorCode = StorageDiagnosticErrorCode.CONNECTION_LOST_DURING_INSTALL,
            cause = error
        )
        if (!runCatching { connectionManager?.isConnected == true }.getOrDefault(false)) {
            _statusFlow.value = _statusFlow.value.copy(
                isConnected = false,
                shellConnected = false,
                isConnecting = false,
                lastErrorCode = StorageDiagnosticErrorCode.CONNECTION_LOST_DURING_INSTALL,
                directoryExists = false,
                directoryListable = false,
                directoryReadable = false,
                writeTestPassed = false,
                readBackVerified = false,
                deleteTestPassed = false,
                diagnosticMessage = disconnected.message ?: "Local ADB connection lost."
            )
        }
        return disconnected
    }

    override fun refreshAccessProbe(): StorageDiagnosticReport = refreshAccessProbeInternal()

    private fun refreshAccessProbeInternal(): StorageDiagnosticReport {
        val current = _statusFlow.value
        val mgr = connectionManager
        val connected = isConnected()
        if (!connected || mgr == null) {
            val report = StorageProbeRunner.runEndToEndProbe(
                backend = StorageMode.LOCAL_ADB,
                storage = EmbeddedAdbAssetTargetStorage(this),
                connectionOk = false,
                connectionDetail = current.diagnosticMessage.ifBlank { "Local ADB is not connected." },
                connectionErrorCode = current.lastErrorCode ?: StorageDiagnosticErrorCode.ADB_CONNECTION_FAILED
            )
            _statusFlow.value = current.copy(
                isConnected = false,
                shellConnected = false,
                directoryExists = false,
                directoryListable = false,
                directoryReadable = false,
                writeTestPassed = false,
                readBackVerified = false,
                deleteTestPassed = false,
                diagnosticReport = report
            )
            return report
        }

        val (verifiedUid, shellOk) = verifyShellSession(mgr)
        if (!shellOk) {
            val msg = "ADB TLS socket open, but ADB shell session is not responding."
            val report = StorageProbeRunner.runEndToEndProbe(
                backend = StorageMode.LOCAL_ADB,
                storage = EmbeddedAdbAssetTargetStorage(this),
                connectionOk = false,
                connectionDetail = msg,
                connectionErrorCode = StorageDiagnosticErrorCode.ADB_CONNECTION_FAILED
            )
            _statusFlow.value = current.copy(
                isConnected = true,
                shellConnected = false,
                directoryExists = false,
                directoryListable = false,
                directoryReadable = false,
                writeTestPassed = false,
                readBackVerified = false,
                deleteTestPassed = false,
                lastErrorCode = StorageDiagnosticErrorCode.ADB_CONNECTION_FAILED,
                diagnosticReport = report,
                diagnosticMessage = msg
            )
            return report
        }

        val effectiveUid = if (verifiedUid >= 0) verifiedUid else current.adbUid
        val storage = EmbeddedAdbAssetTargetStorage(this)
        val report = StorageProbeRunner.runEndToEndProbe(
            backend = StorageMode.LOCAL_ADB,
            storage = storage,
            connectionOk = true,
            connectionDetail = "Local ADB TLS + shell connected (${current.activeHost ?: "device"}:${current.activePort ?: 0}, uid $effectiveUid)",
            directoryExistsCheck = { storage.isTargetRootDirectoryPresent() }
        )

        val dirExists = report.stepPassed(com.example.core.model.StorageCheckStep.DIRECTORY_EXISTS)
        val listable = report.stepPassed(com.example.core.model.StorageCheckStep.DIRECTORY_LISTABLE)
        val readable = report.stepPassed(com.example.core.model.StorageCheckStep.READ_ACCESS)
        val writable = report.stepPassed(com.example.core.model.StorageCheckStep.WRITE_TEST)
        val readBack = report.stepPassed(com.example.core.model.StorageCheckStep.READ_BACK_VERIFY)
        val deleteOk = report.stepPassed(com.example.core.model.StorageCheckStep.DELETE_TEST)

        _statusFlow.value = _statusFlow.value.copy(
            isConnected = true,
            shellConnected = true,
            adbUid = effectiveUid,
            directoryExists = dirExists,
            directoryListable = listable,
            directoryReadable = readable,
            writeTestPassed = writable,
            readBackVerified = readBack,
            deleteTestPassed = deleteOk,
            availableTargetBytes = report.availableBytes,
            lastErrorCode = report.errorCode,
            diagnosticReport = report,
            diagnosticMessage = report.summary
        )
        return report
    }

    override fun checkTargetGameRunning(packageName: String): GameProcessCheckResult {
        if (!packageName.matches(Regex("^[a-zA-Z0-9._]+$"))) {
            return GameProcessCheckResult(GameProcessState.UNCERTAIN, "Invalid package name.")
        }
        if (isConnected()) {
            val dumpsys = runCatching { runConfinedShell("dumpsys activity processes") }.getOrNull()
            if (dumpsys != null && dumpsys.exitCode == 0 && dumpsys.output.length > 80) {
                val pattern = Regex("(^|[^a-zA-Z0-9._])${Regex.escape(packageName)}(:[a-zA-Z0-9._]+)?($|[^a-zA-Z0-9._])")
                val running = dumpsys.output.lineSequence().any { line ->
                    (line.contains("ProcessRecord{") || line.contains("proc=") || line.contains("packageList")) &&
                        pattern.containsMatchIn(line)
                }
                if (running) {
                    return GameProcessCheckResult(GameProcessState.RUNNING, "$packageName is active in ActivityManager.")
                }
                val pidof = runCatching { runConfinedShell("pidof $packageName") }.getOrNull()
                if (pidof != null && pidof.exitCode == 0 && pidof.output.trim().isNotEmpty()) {
                    return GameProcessCheckResult(GameProcessState.RUNNING, "$packageName process detected (pid ${pidof.output.trim()}).")
                }
                return GameProcessCheckResult(GameProcessState.NOT_RUNNING, "Confirmed $packageName is not running via ADB.")
            }

            val ps = runCatching { runConfinedShell("ps -A -o NAME") }.getOrNull()
            if (ps != null && ps.exitCode == 0) {
                val names = ps.output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
                if (names.any { it == packageName || it.startsWith("$packageName:") }) {
                    return GameProcessCheckResult(GameProcessState.RUNNING, "$packageName found in running processes.")
                }
                if (names.any { it == "system_server" || it.startsWith("com.android.") || it.contains("zygote") }) {
                    return GameProcessCheckResult(GameProcessState.NOT_RUNNING, "Confirmed $packageName is not running via ADB.")
                }
            }
        }

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val runningProcs = runCatching { am?.runningAppProcesses }.getOrNull()
        if (runningProcs != null && runningProcs.any { proc ->
                proc.processName == packageName ||
                    proc.processName.startsWith("$packageName:") ||
                    proc.pkgList?.contains(packageName) == true
            }
        ) {
            return GameProcessCheckResult(GameProcessState.RUNNING, "$packageName is currently running.")
        }

        return GameProcessCheckResult(
            GameProcessState.UNCERTAIN,
            "Unable to confirm whether $packageName is closed without an active Local ADB connection."
        )
    }

    private fun getOrCreateManager(): BgmAdbConnectionManager {
        keyStorage.getOrCreateKeys()
        return connectionManager ?: BgmAdbConnectionManager(keyStorage).also {
            connectionManager = it
        }
    }

    internal fun verifyShellSession(mgr: BgmAdbConnectionManager): Pair<Int, Boolean> {
        return runCatching {
            mgr.openStream("shell:id -u && echo __BGM_SHELL_OK__").use { stream ->
                val out = stream.openInputStream().bufferedReader(Charsets.UTF_8).use { it.readText() }
                val lines = out.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
                val ok = lines.any { it == "__BGM_SHELL_OK__" }
                val uid = lines.firstNotNullOfOrNull { it.toIntOrNull() } ?: -1
                uid to (ok && uid >= 0)
            }
        }.getOrDefault(-1 to false)
    }

    private fun classifyPairingError(t: Throwable): StorageDiagnosticErrorCode {
        val msg = (t.message ?: "").lowercase()
        return when {
            msg.contains("spake") || msg.contains("bad") || msg.contains("invalid") ||
                msg.contains("incorrect") || msg.contains("expired") || msg.contains("password") ||
                msg.contains("auth") || msg.contains("key") ->
                StorageDiagnosticErrorCode.PAIRING_CODE_INVALID_OR_EXPIRED
            msg.contains("network is unreachable") || msg.contains("wifi") ->
                StorageDiagnosticErrorCode.WIRELESS_DEBUGGING_DISABLED
            else -> StorageDiagnosticErrorCode.PAIRING_FAILED
        }
    }

    private fun classifyConnectError(t: Throwable): StorageDiagnosticErrorCode {
        val msg = (t.message ?: "").lowercase()
        return when {
            t is AdbAuthenticationFailedException || t is AdbPairingRequiredException ->
                StorageDiagnosticErrorCode.ADB_AUTH_REJECTED
            msg.contains("unauthoris") || msg.contains("unauthoriz") || msg.contains("pairing required") || msg.contains("auth") ->
                StorageDiagnosticErrorCode.ADB_AUTH_REJECTED
            msg.contains("connection refused") || msg.contains("econnrefused") || msg.contains("unreachable") ->
                StorageDiagnosticErrorCode.ADB_CONNECTION_FAILED
            else -> StorageDiagnosticErrorCode.ADB_CONNECTION_FAILED
        }
    }

    private fun isConnectionException(t: Throwable): Boolean {
        val msg = (t.message ?: "").lowercase()
        return msg.contains("closed") || msg.contains("broken pipe") ||
            msg.contains("reset") || msg.contains("eof") || msg.contains("not connected")
    }
}
