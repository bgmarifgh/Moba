package com.example.data.shizuku

import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import com.example.core.model.GameTarget
import com.example.shizuku.IShizukuFileService
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

interface ShizukuSpawnedProcess {
    fun openStdoutStream(): InputStream
    fun openStderrStream(): InputStream
    fun openStdinStream(): OutputStream
    fun detachReadPfd(): ParcelFileDescriptor
    fun detachWritePfd(): ParcelFileDescriptor
    fun flushStagedWriteIfNeeded() {}
    fun isProcessAlive(): Boolean
    fun waitForTimeout(timeout: Long, unit: TimeUnit): Boolean
    fun waitFor(): Int
    fun exitValue(): Int
    fun destroy()
}

class RemoteProcessAdapter(
    private val remote: IRemoteProcess
) : ShizukuSpawnedProcess {
    override fun openStdoutStream(): InputStream =
        ParcelFileDescriptor.AutoCloseInputStream(remote.inputStream)

    override fun openStderrStream(): InputStream =
        ParcelFileDescriptor.AutoCloseInputStream(remote.errorStream)

    override fun openStdinStream(): OutputStream =
        ParcelFileDescriptor.AutoCloseOutputStream(remote.outputStream)

    override fun detachReadPfd(): ParcelFileDescriptor = remote.inputStream

    override fun detachWritePfd(): ParcelFileDescriptor = remote.outputStream

    override fun isProcessAlive(): Boolean =
        runCatching { remote.asBinder().isBinderAlive && remote.alive() }.getOrDefault(false)

    override fun waitForTimeout(timeout: Long, unit: TimeUnit): Boolean =
        remote.waitForTimeout(timeout, unit.name)

    override fun waitFor(): Int = remote.waitFor()

    override fun exitValue(): Int = remote.exitValue()

    override fun destroy() {
        remote.destroy()
    }
}

interface ShizukuProcessRunner {
    fun isMainBinderAlive(): Boolean
    fun startProcess(
        command: Array<String>,
        env: Array<String>? = null,
        dir: String? = null
    ): ShizukuSpawnedProcess
}

class BinderShizukuProcessRunner : ShizukuProcessRunner {
    override fun isMainBinderAlive(): Boolean =
        runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    override fun startProcess(
        command: Array<String>,
        env: Array<String>?,
        dir: String?
    ): ShizukuSpawnedProcess {
        val binder = Shizuku.getBinder()
            ?: throw RemoteException("Shizuku main binder is unavailable.")
        if (!runCatching { binder.isBinderAlive && binder.pingBinder() }.getOrDefault(false)) {
            throw RemoteException("Shizuku main binder is not responding.")
        }
        val shizukuService = IShizukuService.Stub.asInterface(binder)
            ?: throw RemoteException("Unable to bind IShizukuService interface.")
        val remote = shizukuService.newProcess(command, env, dir)
            ?: throw RemoteException("Shizuku newProcess returned null.")
        return RemoteProcessAdapter(remote)
    }
}

/**
 * Fallback IShizukuFileService backed directly by Shizuku's IShizukuService.newProcess RPC.
 *
 * Used automatically when Shizuku.bindUserService (app_process + ServiceStarter + LoadedApk)
 * times out or fails on OEM Android 10 / MIUI / ColorOS builds, while keeping the exact same
 * IShizukuFileService AIDL contract, path confinement, symlink rejection, and real probe steps.
 */
class ShizukuRemoteProcessFileService(
    initialRootPath: String = ShizukuSafeFileEngine.DEFAULT_TARGET_ASSETS_DIR,
    private val externalDataRootPath: String = ShizukuSafeFileEngine.DEFAULT_EXTERNAL_DATA_ROOT,
    private val processRunner: ShizukuProcessRunner = BinderShizukuProcessRunner(),
    private val shellBinaryPath: String = "/system/bin/sh"
) : IShizukuFileService.Stub() {

    companion object {
        private const val TAG = "ShizukuRemoteProcFS"
        private const val SHELL_CMD_TIMEOUT_MS = 12_000L
        private const val TRANSFER_TIMEOUT_MS = 120_000L
        private const val MAX_DISCOVERY_DEPTH = 4
        private const val MAX_VISITED_DISCOVERY_DIRS = 120

        private val RECOGNIZED_ASSET_SUBDIRS = setOf(
            "art", "audio", "ui", "astcinpack", "astclnpacl", "document", "version", "assetbundles", "comlibs"
        )
        private val IGNORED_DISCOVERY_DIRS = setOf(
            "cache", "code_cache", "il2cpp", "shared_prefs", "unityshadercache", "no_backup", "lib"
        )

        internal fun shellQuote(value: String): String =
            "'" + value.replace("'", "'\\''") + "'"
    }

    private data class ShellResult(val exitCode: Int, val stdout: String)

    private data class DirEntryMeta(val name: String, val isDir: Boolean, val isFile: Boolean)

    private data class PendingPipeTransfer(
        val process: ShizukuSpawnedProcess,
        val absPath: String,
        val isWrite: Boolean
    )

    private class PersistentShellSession(
        val process: ShizukuSpawnedProcess,
        val stdinWriter: BufferedWriter,
        val stdoutReader: BufferedReader,
        val errorStream: InputStream,
        val errDrainThread: Thread
    ) {
        fun closeQuietly() {
            runCatching { stdinWriter.close() }
            runCatching { stdoutReader.close() }
            runCatching { errorStream.close() }
            runCatching { process.destroy() }
            runCatching { errDrainThread.interrupt() }
        }
    }

    private val shellLock = Any()
    private val readerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "shizuku-shell-reader").apply { isDaemon = true }
    }
    private val pendingTransfers = ConcurrentHashMap<String, PendingPipeTransfer>()

    @Volatile
    private var shellSession: PersistentShellSession? = null

    @Volatile
    private var destroyed: Boolean = false

    @Volatile
    private var currentTargetRootPath: String = normalizeAbsPath(initialRootPath)

    @Volatile
    private var cachedUid: Int = -1

    @Volatile
    private var cachedPid: Int = -1

    fun isBridgeAlive(): Boolean {
        if (destroyed || !processRunner.isMainBinderAlive()) return false
        val session = shellSession ?: return true
        return session.process.isProcessAlive()
    }

    override fun destroy() {
        destroyed = true
        synchronized(shellLock) {
            shellSession?.closeQuietly()
            shellSession = null
        }
        pendingTransfers.values.forEach { pending ->
            runCatching { pending.process.destroy() }
        }
        pendingTransfers.clear()
        runCatching { readerExecutor.shutdownNow() }
    }

    override fun healthCheck(): Bundle {
        if (destroyed) {
            throw RemoteException("Shizuku remote process bridge has been destroyed.")
        }
        val res = execShellOrThrowRemote("id -u && echo $$")
        if (res.exitCode != 0) {
            throw RemoteException("Shizuku remote shell health check failed (exit=${res.exitCode}).")
        }
        val lines = res.stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val uid = lines.getOrNull(0)?.toIntOrNull() ?: -1
        val pid = lines.getOrNull(1)?.toIntOrNull() ?: -1
        if (uid < 0 || pid <= 0) {
            throw RemoteException("Invalid Shizuku remote shell identity response: '${res.stdout}'.")
        }
        cachedUid = uid
        cachedPid = pid
        runCatching {
            Log.i(TAG, "Shizuku remote process bridge ready uid=$uid pid=$pid")
        }
        return Bundle().apply {
            putBoolean(ShizukuFileUserService.KEY_HEALTH_OK, true)
            putInt(ShizukuFileUserService.KEY_UID, uid)
            putInt(ShizukuFileUserService.KEY_PID, pid)
            putString(ShizukuFileUserService.KEY_INTERFACE_DESCRIPTOR, IShizukuFileService.DESCRIPTOR)
            putString(ShizukuFileUserService.KEY_RESOLVED_PATH, currentTargetRootPath)
            putString(ShizukuFileUserService.KEY_CONNECTION_TRANSPORT, "Remote Process")
        }
    }

    override fun verifyTargetAccess(): Bundle =
        toBundle(probeDirectoryAccess(currentTargetRootPath, packageName = null))

    override fun verifyTargetAccessForPackage(packageName: String): Bundle {
        val result = inspectGameDestinationInternal(packageName)
        val resolved = result.resolvedPath
        if (!resolved.isNullOrBlank() && result.exists) {
            val pkgRoot = "${normalizeAbsPath(externalDataRootPath)}/$packageName"
            val normResolved = normalizeAbsPath(resolved)
            if (normResolved == pkgRoot || normResolved.startsWith("$pkgRoot/")) {
                currentTargetRootPath = normResolved
            }
        }
        return toBundle(result)
    }

    override fun inspectGameDestination(packageName: String): Bundle =
        toBundle(inspectGameDestinationInternal(packageName))

    override fun exists(relativePath: String): Boolean {
        val abs = resolveConfinedPath(relativePath, allowRoot = false)
        val q = shellQuote(abs)
        val res = execShellOrThrowRemote("[ ! -L $q ] && [ -e $q ]")
        return res.exitCode == 0
    }

    override fun isFile(relativePath: String): Boolean {
        val abs = resolveConfinedPath(relativePath, allowRoot = false)
        val q = shellQuote(abs)
        val res = execShellOrThrowRemote("[ ! -L $q ] && [ -f $q ]")
        return res.exitCode == 0
    }

    override fun fileSize(relativePath: String): Long {
        val abs = resolveConfinedPath(relativePath, allowRoot = false)
        return queryFileSizeAbs(abs)
    }

    override fun listEntries(relativeDir: String): List<String> {
        val abs = resolveConfinedPath(relativeDir, allowRoot = relativeDir.isBlank())
        val entries = listDirectoryEntriesTyped(abs)
            ?: throw IOException("Directory listing denied for: $relativeDir")
        return entries
            .map { if (it.isDir) "${it.name}/" else it.name }
            .sorted()
    }

    override fun openRead(relativePath: String, transferId: String): ParcelFileDescriptor {
        val abs = resolveConfinedPath(relativePath, allowRoot = false)
        val q = shellQuote(abs)
        val check = execShellOrThrowRemote("[ ! -L $q ] && [ -f $q ]")
        if (check.exitCode != 0) {
            throw IllegalStateException("File does not exist: $relativePath")
        }
        val proc = processRunner.startProcess(
            arrayOf(shellBinaryPath, "-c", "exec cat \"\$1\"", "sh", abs),
            null,
            null
        )
        pendingTransfers[transferId] = PendingPipeTransfer(proc, abs, isWrite = false)
        return proc.detachReadPfd()
    }

    override fun openWrite(relativePath: String, transferId: String): ParcelFileDescriptor {
        val abs = resolveConfinedPath(relativePath, allowRoot = false)
        val parentAbs = abs.substringBeforeLast('/', "")
        if (parentAbs.isEmpty()) {
            throw IllegalStateException("Missing parent directory for: $relativePath")
        }
        ensureParentDirectoriesSafely(parentAbs)

        val script = buildString {
            append("umask 022\n")
            append("if [ -L \"\$2\" ]; then echo \"Blocked symlink parent directory: \$2\" >&2; exit 3; fi\n")
            append("if [ ! -d \"\$2\" ]; then mkdir -p \"\$2\" || { echo \"Failed to create parent directory: \$2\" >&2; exit 5; }; fi\n")
            append("if [ -L \"\$1\" ]; then echo \"Blocked symlink target file: \$1\" >&2; exit 3; fi\n")
            append("cat > \"\$1\"\n")
            append("rc=$?\n")
            append("if [ \$rc -ne 0 ]; then echo \"Write failed (exit=\$rc) for: \$1\" >&2; exit \$rc; fi\n")
            append("sync \"\$1\" 2>/dev/null || sync 2>/dev/null || true\n")
            append("if [ -L \"\$1\" ] || [ ! -f \"\$1\" ]; then\n")
            append("  echo \"Destination file missing immediately after write: \$1 (parent_exists=\$([ -d \"\$2\" ] && echo true || echo false))\" >&2\n")
            append("  exit 6\n")
            append("fi\n")
            append("exit 0")
        }
        val proc = processRunner.startProcess(
            arrayOf(shellBinaryPath, "-c", script, "sh", abs, parentAbs),
            null,
            null
        )
        pendingTransfers[transferId] = PendingPipeTransfer(proc, abs, isWrite = true)
        return proc.detachWritePfd()
    }

    override fun awaitTransfer(transferId: String): Long {
        val pending = pendingTransfers.remove(transferId)
            ?: throw IllegalStateException("Unknown or already completed transfer: $transferId")
        val proc = pending.process
        val errBuffer = StringBuilder()
        val errThread = Thread({
            runCatching {
                proc.openStderrStream().bufferedReader().use { reader ->
                    val chunk = CharArray(1024)
                    while (true) {
                        val read = reader.read(chunk)
                        if (read <= 0) break
                        synchronized(errBuffer) {
                            if (errBuffer.length < 4096) {
                                errBuffer.append(chunk, 0, minOf(read, 4096 - errBuffer.length))
                            }
                        }
                    }
                }
            }
        }, "shizuku-transfer-stderr").apply {
            isDaemon = true
            start()
        }

        if (pending.isWrite) {
            proc.flushStagedWriteIfNeeded()
        }
        val finished = try {
            proc.waitForTimeout(TRANSFER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (timeoutErr: Throwable) {
            try {
                proc.waitFor()
                true
            } catch (waitErr: Throwable) {
                runCatching { proc.destroy() }
                throw IllegalStateException(
                    "Shizuku file transfer failed waiting for completion on ${pending.absPath}: ${waitErr.message ?: timeoutErr.message}",
                    waitErr
                )
            }
        }
        if (!finished) {
            runCatching { proc.destroy() }
            runCatching { errThread.join(500) }
            throw IllegalStateException("Shizuku file transfer timed out for ${pending.absPath}.")
        }
        runCatching { errThread.join(1000) }
        val exitCode = runCatching { proc.exitValue() }.getOrElse { proc.waitFor() }
        val errText = synchronized(errBuffer) { errBuffer.toString().trim() }
        if (exitCode != 0) {
            throw IllegalStateException(
                errText.ifBlank { "Shizuku remote file transfer failed (exit=$exitCode)." }
            )
        }
        if (!pending.isWrite) {
            return 0L
        }
        var size = queryFileSizeAbs(pending.absPath)
        if (size < 0L) {
            val backoffs = longArrayOf(50L, 100L, 150L)
            for (delayMs in backoffs) {
                runCatching { Thread.sleep(delayMs) }
                execShellSafe("sync ${shellQuote(pending.absPath)} 2>/dev/null || sync 2>/dev/null || true")
                size = queryFileSizeAbs(pending.absPath)
                if (size >= 0L) break
            }
        }
        if (size < 0L) {
            val parentAbs = pending.absPath.substringBeforeLast('/', "")
            val parentExists = parentAbs.isNotEmpty() &&
                execShellSafe("[ ! -L ${shellQuote(parentAbs)} ] && [ -d ${shellQuote(parentAbs)} ]").exitCode == 0
            throw IllegalStateException(
                "Destination file missing after copy on ${pending.absPath} (parentExists=$parentExists)."
            )
        }
        return size
    }

    override fun deleteFile(relativePath: String): Boolean {
        val abs = resolveConfinedPath(relativePath, allowRoot = false)
        val q = shellQuote(abs)
        val res = execShellOrThrowRemote(
            "( if [ ! -e $q ] && [ ! -L $q ]; then exit 0; fi; " +
                "if [ -d $q ] && [ ! -L $q ]; then exit 2; fi; " +
                "rm -f $q && [ ! -e $q ] )"
        )
        if (res.exitCode == 2) {
            throw IllegalStateException("Refusing to delete directory via deleteFile: $relativePath")
        }
        return res.exitCode == 0
    }

    override fun availableTargetBytes(): Long = queryAvailableBytes(currentTargetRootPath)

    override fun checkPackageRunning(packageName: String): Bundle {
        val bundle = Bundle()
        if (!packageName.matches(Regex("^[a-zA-Z0-9._]+$"))) {
            bundle.putString(ShizukuFileUserService.KEY_PROCESS_STATUS, ShizukuFileUserService.STATUS_UNCERTAIN)
            bundle.putString(ShizukuFileUserService.KEY_PROCESS_DETAIL, "Invalid package name.")
            return bundle
        }

        val pidofRes = execShellSafe("pidof ${shellQuote(packageName)}")
        if (pidofRes.exitCode == 0 && pidofRes.stdout.trim().isNotEmpty()) {
            bundle.putString(ShizukuFileUserService.KEY_PROCESS_STATUS, ShizukuFileUserService.STATUS_RUNNING)
            bundle.putString(
                ShizukuFileUserService.KEY_PROCESS_DETAIL,
                "$packageName process detected (pid ${pidofRes.stdout.trim()})."
            )
            return bundle
        }

        val psRes = execShellSafe("ps -A -o NAME 2>/dev/null || ps -o NAME 2>/dev/null")
        if (psRes.exitCode == 0 && psRes.stdout.isNotBlank()) {
            val lines = psRes.stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            if (lines.any { it == packageName || it.startsWith("$packageName:") }) {
                bundle.putString(ShizukuFileUserService.KEY_PROCESS_STATUS, ShizukuFileUserService.STATUS_RUNNING)
                bundle.putString(
                    ShizukuFileUserService.KEY_PROCESS_DETAIL,
                    "$packageName found in running process list."
                )
                return bundle
            }
            if (lines.any { it == "system_server" || it.startsWith("com.android.") || it.contains("zygote") }) {
                bundle.putString(ShizukuFileUserService.KEY_PROCESS_STATUS, ShizukuFileUserService.STATUS_NOT_RUNNING)
                bundle.putString(
                    ShizukuFileUserService.KEY_PROCESS_DETAIL,
                    "Confirmed $packageName is not running."
                )
                return bundle
            }
        }

        bundle.putString(ShizukuFileUserService.KEY_PROCESS_STATUS, ShizukuFileUserService.STATUS_UNCERTAIN)
        bundle.putString(
            ShizukuFileUserService.KEY_PROCESS_DETAIL,
            "Unable to conclusively verify whether $packageName is closed."
        )
        return bundle
    }

    private fun inspectGameDestinationInternal(packageName: String): TargetAccessProbeResult {
        val uid = refreshUidIfNeeded()
        val target = GameTarget.entries.firstOrNull { it.packageName == packageName }
            ?: return TargetAccessProbeResult(
                exists = false,
                listable = false,
                readable = false,
                writable = false,
                availableBytes = 0L,
                uid = uid,
                diagnostic = "Unsupported target package: $packageName",
                resolvedPath = null,
                packageName = packageName,
                androidDataListable = false
            )

        val baseDataRoot = normalizeAbsPath(externalDataRootPath)
        val androidDataListable = probeAndroidDataListable(baseDataRoot)
        val gameDataDir = "$baseDataRoot/${target.packageName}"

        if (target == GameTarget.MOBA) {
            return probeDirectoryAccess(
                dirPath = "$gameDataDir/files/dragon2017/assets",
                packageName = target.packageName,
                androidDataListableOverride = androidDataListable
            )
        }

        val qGame = shellQuote(gameDataDir)
        if (execShellOrThrowRemote("[ -L $qGame ]").exitCode == 0) {
            return TargetAccessProbeResult(
                exists = false,
                listable = false,
                readable = false,
                writable = false,
                availableBytes = 0L,
                uid = uid,
                diagnostic = "Target game directory is a symbolic link and was rejected.",
                resolvedPath = null,
                packageName = target.packageName,
                androidDataListable = androidDataListable
            )
        }

        if (execShellOrThrowRemote("[ -d $qGame ]").exitCode != 0) {
            return TargetAccessProbeResult(
                exists = false,
                listable = false,
                readable = false,
                writable = false,
                availableBytes = queryAvailableBytes(baseDataRoot),
                uid = uid,
                diagnostic = "Data directory for ${target.displayName} (${target.packageName}) was not found or is inaccessible. Launch the game once and verify permissions.",
                resolvedPath = null,
                packageName = target.packageName,
                androidDataListable = androidDataListable
            )
        }

        val detectedPath = detectAssetsDirectoryRemote(gameDataDir, target.packageName)
        if (detectedPath == null) {
            val topChildren = listDirectoryEntriesTyped(gameDataDir)
                ?.map { it.name }
                ?.sorted()
                ?.take(6)
                .orEmpty()
            val detail = if (topChildren.isEmpty()) {
                "No accessible subdirectories were found inside ${target.packageName}."
            } else {
                "Found ${topChildren.joinToString(", ")}, but no verified assets directory could be identified."
            }
            return TargetAccessProbeResult(
                exists = false,
                listable = topChildren.isNotEmpty(),
                readable = false,
                writable = false,
                availableBytes = queryAvailableBytes(gameDataDir),
                uid = uid,
                diagnostic = "Could not identify the assets directory for ${target.displayName}. $detail Launch the game once to initialize assets.",
                resolvedPath = null,
                packageName = target.packageName,
                androidDataListable = androidDataListable
            )
        }

        return probeDirectoryAccess(
            dirPath = detectedPath,
            packageName = target.packageName,
            androidDataListableOverride = androidDataListable
        )
    }

    private fun detectAssetsDirectoryRemote(gameDataDir: String, packageName: String): String? {
        if (packageName == GameTarget.MOBA.packageName) {
            val fixed = "$gameDataDir/files/dragon2017/assets"
            val q = shellQuote(fixed)
            return if (execShellOrThrowRemote("[ ! -L $q ] && [ -d $q ]").exitCode == 0) fixed else null
        }

        data class Candidate(val path: String, val depth: Int, val score: Int)
        val candidates = mutableListOf<Candidate>()
        val queue = ArrayDeque<Pair<String, Int>>()
        val base = normalizeAbsPath(gameDataDir)
        queue.add(base to 0)
        var visited = 0

        while (queue.isNotEmpty() && visited < MAX_VISITED_DISCOVERY_DIRS) {
            val (dirPath, depth) = queue.removeFirst()
            visited++
            val entries = listDirectoryEntriesTyped(dirPath) ?: continue
            val childDirs = entries.filter { it.isDir }
            val hasChildFiles = entries.any { it.isFile }
            val dirNameLower = dirPath.substringAfterLast('/').lowercase()
            val relFromBase = dirPath.removePrefix(base).trimStart('/')
            val underFiles = relFromBase == "files" || relFromBase.startsWith("files/")
            val recognizedMatches = childDirs.count { it.name.lowercase() in RECOGNIZED_ASSET_SUBDIRS }

            val isNamedAssets = dirNameLower == "assets" && dirPath != base
            val hasStrongAssetStructure = recognizedMatches >= 2 && dirPath != base

            if (isNamedAssets || hasStrongAssetStructure) {
                var score = 0
                if (isNamedAssets) score += 100
                if (underFiles) score += 40
                score += recognizedMatches * 25
                if (childDirs.isNotEmpty()) score += 15
                if (hasChildFiles) score += 10
                score -= depth * 5
                candidates.add(Candidate(dirPath, depth, score))
                if (isNamedAssets) continue
            }

            if (depth < MAX_DISCOVERY_DEPTH) {
                for (sub in childDirs) {
                    val subLower = sub.name.lowercase()
                    if (subLower !in IGNORED_DISCOVERY_DIRS && subLower !in RECOGNIZED_ASSET_SUBDIRS) {
                        queue.add("$dirPath/${sub.name}" to (depth + 1))
                    }
                }
            }
        }

        return candidates.maxWithOrNull(compareBy<Candidate> { it.score }.thenByDescending { -it.depth })?.path
    }

    private fun probeAndroidDataListable(baseDataRoot: String): Boolean {
        val q = shellQuote(baseDataRoot)
        val res = execShellSafe("[ ! -L $q ] && [ -d $q ] && ls -1a $q >/dev/null 2>&1")
        return res.exitCode == 0
    }

    private fun probeDirectoryAccess(
        dirPath: String,
        packageName: String?,
        androidDataListableOverride: Boolean? = null
    ): TargetAccessProbeResult {
        val normDir = normalizeAbsPath(dirPath)
        val uid = refreshUidIfNeeded()
        val androidDataListable = androidDataListableOverride
            ?: probeAndroidDataListable(normalizeAbsPath(externalDataRootPath))

        val qDir = shellQuote(normDir)
        if (execShellOrThrowRemote("[ -L $qDir ]").exitCode == 0) {
            return TargetAccessProbeResult(
                exists = false,
                listable = false,
                readable = false,
                writable = false,
                availableBytes = 0L,
                uid = uid,
                diagnostic = "Target assets path is a symbolic link and was rejected for safety.",
                resolvedPath = null,
                packageName = packageName,
                androidDataListable = androidDataListable
            )
        }

        if (execShellOrThrowRemote("[ -d $qDir ]").exitCode != 0) {
            val pkgRoot = packageName?.let { "${normalizeAbsPath(externalDataRootPath)}/$it" }
            val pkgExists = pkgRoot != null && execShellSafe("[ -d ${shellQuote(pkgRoot)} ]").exitCode == 0
            val diag = if (pkgExists) {
                "Game data folder exists for $packageName, but assets directory ($normDir) does not exist yet. Launch the game once to initialize assets."
            } else {
                "Target game assets directory does not exist: $normDir"
            }
            return TargetAccessProbeResult(
                exists = false,
                listable = false,
                readable = false,
                writable = false,
                availableBytes = queryAvailableBytes(normDir),
                uid = uid,
                diagnostic = diag,
                resolvedPath = null,
                packageName = packageName,
                androidDataListable = androidDataListable
            )
        }

        val listedEntries = listDirectoryEntriesTyped(normDir)
        val listable = listedEntries != null
        val availBytes = queryAvailableBytes(normDir)

        var readable = false
        var writable = false
        var readBackVerified = false
        var deleteVerified = false
        var diag: String

        val probeName = ".bgminject_probe_${UUID.randomUUID().toString().replace("-", "").take(8)}"
        val probePath = "$normDir/$probeName"
        val qProbe = shellQuote(probePath)
        val probePayload = "bgminject-probe-${System.nanoTime()}"
        val qPayload = shellQuote(probePayload)

        try {
            val writeRes = execShellOrThrowRemote(
                "printf '%s' $qPayload > $qProbe && (sync $qProbe 2>/dev/null || sync)"
            )
            if (writeRes.exitCode != 0) {
                throw IOException("File creation/write failed in $normDir (exit=${writeRes.exitCode}).")
            }
            writable = true

            val readRes = execShellOrThrowRemote("cat $qProbe")
            if (readRes.exitCode == 0) {
                readBackVerified = readRes.stdout == probePayload
                readable = readBackVerified
            }

            val delRes = execShellOrThrowRemote("rm -f $qProbe && [ ! -e $qProbe ]")
            deleteVerified = delRes.exitCode == 0

            diag = when {
                !readBackVerified -> "Write probe created file but read-back verification did not match."
                !deleteVerified -> "Temporary probe file creation succeeded, but deletion was blocked."
                else -> "Verified access to $normDir (${availBytes / (1024 * 1024)} MB free)."
            }
        } catch (t: Throwable) {
            if (t is RemoteException) throw t
            diag = "Write/read probe failed in $normDir: ${t.message ?: t.javaClass.simpleName}"
            if (!readable && listedEntries != null) {
                val sample = listedEntries.firstOrNull { it.isFile }
                if (sample != null) {
                    val sampleQ = shellQuote("$normDir/${sample.name}")
                    readable = execShellSafe("dd if=$sampleQ bs=16 count=1 >/dev/null 2>&1").exitCode == 0
                }
            }
        } finally {
            runCatching { execShellSafe("rm -f $qProbe >/dev/null 2>&1") }
        }

        return TargetAccessProbeResult(
            exists = true,
            listable = listable,
            readable = readable,
            writable = writable,
            readBackVerified = readBackVerified,
            deleteVerified = deleteVerified,
            availableBytes = availBytes,
            uid = uid,
            diagnostic = diag,
            resolvedPath = normDir,
            packageName = packageName,
            androidDataListable = androidDataListable
        )
    }

    private fun listDirectoryEntriesTyped(absDirPath: String): List<DirEntryMeta>? {
        val qDir = shellQuote(absDirPath)
        val script = buildString {
            append("( if [ -L ").append(qDir).append(" ] || [ ! -d ").append(qDir).append(" ]; then exit 2; fi\n")
            append("ls -1a ").append(qDir).append(" 2>/dev/null | while IFS= read -r __n; do\n")
            append("  [ \"\$__n\" = \".\" ] || [ \"\$__n\" = \"..\" ] && continue\n")
            append("  __p=").append(qDir).append("/\"\$__n\"\n")
            append("  [ -L \"\$__p\" ] && continue\n")
            append("  if [ -d \"\$__p\" ]; then printf 'D\\t%s\\n' \"\$__n\"\n")
            append("  elif [ -f \"\$__p\" ]; then printf 'F\\t%s\\n' \"\$__n\"\n")
            append("  fi\n")
            append("done )\n")
        }
        // Check ls access explicitly first because pipe exit status is from while loop
        val accessCheck = execShellOrThrowRemote("ls -1a $qDir >/dev/null 2>&1")
        if (accessCheck.exitCode != 0) return null

        val listRes = execShellOrThrowRemote(script)
        if (listRes.exitCode != 0) return null

        return listRes.stdout.lineSequence()
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                val tab = line.indexOf('\t')
                if (tab <= 0) return@mapNotNull null
                val kind = line.substring(0, tab)
                val name = line.substring(tab + 1)
                if (name.isEmpty()) return@mapNotNull null
                DirEntryMeta(
                    name = name,
                    isDir = kind == "D",
                    isFile = kind == "F"
                )
            }
            .toList()
    }

    private fun ensureParentDirectoriesSafely(parentAbsPath: String) {
        val normRoot = normalizeAbsPath(currentTargetRootPath)
        val normParent = normalizeAbsPath(parentAbsPath)
        if (normParent != normRoot && !normParent.startsWith("$normRoot/")) {
            throw SecurityException("Parent directory escapes confined target root: $parentAbsPath")
        }
        val relParent = normParent.removePrefix(normRoot).trimStart('/')
        if (relParent.isEmpty()) {
            val qRoot = shellQuote(normRoot)
            val rootCheck = execShellOrThrowRemote("[ ! -L $qRoot ] && [ -d $qRoot ]")
            if (rootCheck.exitCode != 0) {
                throw IOException("Target root directory is inaccessible or invalid: $normRoot")
            }
            return
        }

        val segments = relParent.split('/').filter { it.isNotEmpty() }
        var cur = normRoot
        for (seg in segments) {
            cur = "$cur/$seg"
            val qCur = shellQuote(cur)
            // Wrap in subshell so non-zero status codes never terminate the persistent shell session.
            val res = execShellOrThrowRemote(
                "( if [ -L $qCur ]; then exit 3; fi; " +
                    "if [ -e $qCur ]; then " +
                    "  if [ ! -d $qCur ]; then exit 4; fi; " +
                    "else " +
                    "  mkdir -p $qCur 2>/dev/null || mkdir $qCur 2>/dev/null || true; " +
                    "  if [ -L $qCur ]; then exit 3; fi; " +
                    "  if [ ! -d $qCur ]; then exit 5; fi; " +
                    "fi; exit 0 )"
            )
            when (res.exitCode) {
                0 -> Unit
                3 -> throw SecurityException("Blocked symlink directory segment: $seg")
                4 -> throw IOException("Expected directory but found file: $cur")
                else -> throw IOException("Failed to create parent directory: $cur (exit=${res.exitCode})")
            }
        }
    }

    internal fun resolveConfinedPath(relativePath: String, allowRoot: Boolean): String {
        if (relativePath.contains('\u0000')) {
            throw SecurityException("Illegal null byte in relative path.")
        }
        if (relativePath.contains('\\')) {
            throw SecurityException("Backslashes are not allowed in relative path: $relativePath")
        }
        if (relativePath.startsWith("/") || relativePath.matches(Regex("^[A-Za-z]:.*"))) {
            throw SecurityException("Absolute paths are rejected: $relativePath")
        }
        val rootNorm = normalizeAbsPath(currentTargetRootPath)
        val trimmed = relativePath.trim()
        if (trimmed.isEmpty()) {
            if (allowRoot) return rootNorm
            throw SecurityException("Relative path cannot be blank.")
        }
        val segments = trimmed.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            throw SecurityException("Blocked path traversal or malformed segment in: $relativePath")
        }
        return "$rootNorm/${segments.joinToString("/")}"
    }

    private fun queryFileSizeAbs(absPath: String): Long {
        val q = shellQuote(absPath)
        val res = execShellOrThrowRemote(
            "if [ -L $q ] || [ ! -f $q ]; then echo -1; else (stat -c %s $q 2>/dev/null || wc -c < $q); fi"
        )
        if (res.exitCode != 0) return -1L
        return res.stdout.trim().lines().firstOrNull()?.trim()?.toLongOrNull() ?: -1L
    }

    private fun queryAvailableBytes(anchorPath: String): Long {
        val q = shellQuote(anchorPath)
        val res = execShellSafe(
            "__p=$q; if [ ! -e \"\$__p\" ]; then __p='/storage/emulated/0'; fi; " +
                "stat -f -c '%a %S' \"\$__p\" 2>/dev/null || df -k \"\$__p\" 2>/dev/null | tail -n 1"
        )
        if (res.exitCode != 0) return 0L
        val line = res.stdout.trim().lines().lastOrNull()?.trim().orEmpty()
        if (line.isEmpty()) return 0L
        val parts = line.split(Regex("\\s+"))
        if (parts.size == 2) {
            val availBlocks = parts[0].toLongOrNull()
            val blockSize = parts[1].toLongOrNull()
            if (availBlocks != null && blockSize != null && availBlocks >= 0L && blockSize > 0L) {
                return availBlocks * blockSize
            }
        }
        // df -k fallback: Filesystem 1K-blocks Used Available Use% Mounted
        if (parts.size >= 4) {
            val kb = parts[3].toLongOrNull()
            if (kb != null && kb >= 0L) return kb * 1024L
        }
        return 0L
    }

    private fun refreshUidIfNeeded(): Int {
        if (cachedUid >= 0) return cachedUid
        val res = execShellSafe("id -u")
        val uid = res.stdout.trim().toIntOrNull() ?: -1
        if (uid >= 0) cachedUid = uid
        return uid
    }

    private fun toBundle(probe: TargetAccessProbeResult): Bundle = Bundle().apply {
        putBoolean(ShizukuFileUserService.KEY_EXISTS, probe.exists)
        putBoolean(ShizukuFileUserService.KEY_LISTABLE, probe.listable)
        putBoolean(ShizukuFileUserService.KEY_READABLE, probe.readable)
        putBoolean(ShizukuFileUserService.KEY_WRITABLE, probe.writable)
        putBoolean(ShizukuFileUserService.KEY_READBACK_VERIFIED, probe.readBackVerified)
        putBoolean(ShizukuFileUserService.KEY_DELETE_VERIFIED, probe.deleteVerified)
        putLong(ShizukuFileUserService.KEY_AVAILABLE_BYTES, probe.availableBytes)
        putInt(ShizukuFileUserService.KEY_UID, probe.uid)
        putString(ShizukuFileUserService.KEY_DIAGNOSTIC, probe.diagnostic)
        putString(ShizukuFileUserService.KEY_RESOLVED_PATH, probe.resolvedPath ?: "")
        putString(ShizukuFileUserService.KEY_DETECTED_PACKAGE, probe.packageName ?: "")
        putBoolean(ShizukuFileUserService.KEY_ANDROID_DATA_LISTABLE, probe.androidDataListable)
        putString(ShizukuFileUserService.KEY_CONNECTION_TRANSPORT, "Remote Process")
    }

    private fun normalizeAbsPath(path: String): String {
        val trimmed = path.trim()
        return if (trimmed.length > 1) trimmed.trimEnd('/') else trimmed
    }

    private fun execShellSafe(script: String): ShellResult {
        return runCatching { execShellOrThrowRemote(script) }
            .getOrElse { ShellResult(-1, "") }
    }

    private fun execShellOrThrowRemote(script: String): ShellResult {
        if (destroyed) {
            throw RemoteException("Shizuku remote process bridge was disconnected.")
        }
        synchronized(shellLock) {
            if (!processRunner.isMainBinderAlive()) {
                shellSession?.closeQuietly()
                shellSession = null
                throw RemoteException("Shizuku binder is no longer alive.")
            }
            var lastError: Throwable? = null
            for (attempt in 0..1) {
                val session = try {
                    ensureShellSessionLocked()
                } catch (e: RemoteException) {
                    throw e
                } catch (t: Throwable) {
                    throw RemoteException("Failed to start Shizuku shell process: ${t.message}")
                }
                val token = "__BGM_${UUID.randomUUID().toString().replace("-", "").take(12)}__"
                try {
                    session.stdinWriter.write(script)
                    session.stdinWriter.newLine()
                    session.stdinWriter.write("__bgm_rc=$?")
                    session.stdinWriter.newLine()
                    session.stdinWriter.write("printf '\\n%s:%d\\n' '$token' \"\$__bgm_rc\"")
                    session.stdinWriter.newLine()
                    session.stdinWriter.flush()

                    val outputLines = mutableListOf<String>()
                    var exitCode: Int? = null
                    val deadline = System.currentTimeMillis() + SHELL_CMD_TIMEOUT_MS
                    while (true) {
                        val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
                        val future = readerExecutor.submit(Callable<String?> {
                            session.stdoutReader.readLine()
                        })
                        val line = try {
                            future.get(remaining, TimeUnit.MILLISECONDS)
                        } catch (t: Throwable) {
                            future.cancel(true)
                            throw IOException("Timed out reading Shizuku shell response.", t)
                        }
                        if (line == null) {
                            throw IOException("Shizuku remote shell stream closed unexpectedly.")
                        }
                        if (line.startsWith("$token:")) {
                            exitCode = line.substringAfter("$token:").trim().toIntOrNull() ?: 1
                            break
                        }
                        outputLines.add(line)
                    }
                    // Trim single synthetic empty line inserted by '\n%s:%d\n' when command had output
                    if (outputLines.isNotEmpty() && outputLines.last().isEmpty()) {
                        outputLines.removeAt(outputLines.lastIndex)
                    }
                    return ShellResult(exitCode ?: 1, outputLines.joinToString("\n"))
                } catch (t: Throwable) {
                    lastError = t
                    session.closeQuietly()
                    shellSession = null
                    if (attempt == 1 || !processRunner.isMainBinderAlive()) {
                        break
                    }
                }
            }
            throw RemoteException(
                "Shizuku remote process command failed: ${lastError?.message ?: "unknown error"}"
            )
        }
    }

    private fun ensureShellSessionLocked(): PersistentShellSession {
        val current = shellSession
        if (current != null && current.process.isProcessAlive()) {
            return current
        }
        current?.closeQuietly()
        shellSession = null

        val proc = processRunner.startProcess(arrayOf(shellBinaryPath), null, null)
        val stdinWriter = BufferedWriter(
            OutputStreamWriter(proc.openStdinStream(), Charsets.UTF_8)
        )
        val stdoutReader = BufferedReader(
            InputStreamReader(proc.openStdoutStream(), Charsets.UTF_8)
        )
        val errStream = proc.openStderrStream()
        val errThread = Thread({
            val buf = ByteArray(1024)
            runCatching {
                while (!Thread.currentThread().isInterrupted) {
                    if (errStream.read(buf) <= 0) break
                }
            }
        }, "shizuku-shell-stderr").apply {
            isDaemon = true
            start()
        }

        val created = PersistentShellSession(
            process = proc,
            stdinWriter = stdinWriter,
            stdoutReader = stdoutReader,
            errorStream = errStream,
            errDrainThread = errThread
        )
        shellSession = created
        return created
    }
}
