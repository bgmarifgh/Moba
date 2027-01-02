package com.example.data.shizuku

import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.example.core.model.GameTarget
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class TargetAccessProbeResult(
    val exists: Boolean,
    val listable: Boolean,
    val readable: Boolean,
    val writable: Boolean,
    val readBackVerified: Boolean = false,
    val deleteVerified: Boolean = false,
    val availableBytes: Long,
    val uid: Int,
    val diagnostic: String,
    val resolvedPath: String? = null,
    val packageName: String? = null,
    val androidDataListable: Boolean = false
) {
    val isAccessible: Boolean
        get() = exists && listable && readable && writable && readBackVerified && deleteVerified
}

/**
 * Pure file-system engine used by ShizukuFileUserService.
 * Kept independent of android.os.Binder so path confinement, symlink rejection,
 * dynamic Mobile Legends directory detection, and file operations are directly unit-testable on the JVM.
 */
class ShizukuSafeFileEngine(
    initialTargetRootDir: File,
    private val externalDataRoot: File = File(DEFAULT_EXTERNAL_DATA_ROOT)
) {
    companion object {
        const val DEFAULT_EXTERNAL_DATA_ROOT = "/storage/emulated/0/Android/data"
        const val DEFAULT_TARGET_ASSETS_DIR =
            "/storage/emulated/0/Android/data/com.mobiin.gp/files/dragon2017/assets"

        private const val IO_BUFFER_SIZE = 64 * 1024
        private const val TRANSFER_TIMEOUT_SECONDS = 120L
        private const val MAX_DISCOVERY_DEPTH = 4
        private const val MAX_VISITED_DISCOVERY_DIRS = 120

        private val RECOGNIZED_ASSET_SUBDIRS = setOf(
            "art", "audio", "ui", "astcinpack", "astclnpacl", "document", "version", "assetbundles", "comlibs"
        )
        private val IGNORED_DISCOVERY_DIRS = setOf(
            "cache", "code_cache", "il2cpp", "shared_prefs", "unityshadercache", "no_backup", "lib"
        )

        const val KEY_EXISTS = "exists"
        const val KEY_LISTABLE = "listable"
        const val KEY_READABLE = "readable"
        const val KEY_WRITABLE = "writable"
        const val KEY_READBACK_VERIFIED = "readback_verified"
        const val KEY_DELETE_VERIFIED = "delete_verified"
        const val KEY_AVAILABLE_BYTES = "available_bytes"
        const val KEY_UID = "uid"
        const val KEY_PID = "pid"
        const val KEY_HEALTH_OK = "health_ok"
        const val KEY_INTERFACE_DESCRIPTOR = "interface_descriptor"
        const val KEY_DIAGNOSTIC = "diagnostic"
        const val KEY_RESOLVED_PATH = "resolved_path"
        const val KEY_DETECTED_PACKAGE = "detected_package"
        const val KEY_ANDROID_DATA_LISTABLE = "android_data_listable"
        const val KEY_CONNECTION_TRANSPORT = "connection_transport"

        const val KEY_PROCESS_STATUS = "process_status"
        const val KEY_PROCESS_DETAIL = "process_detail"
        const val STATUS_NOT_RUNNING = "NOT_RUNNING"
        const val STATUS_RUNNING = "RUNNING"
        const val STATUS_UNCERTAIN = "UNCERTAIN"

        /**
         * Dynamically discovers the real assets directory inside an installed game's Android/data/<pkg> directory
         * without blindly assuming a fixed subpath like dragon2017/assets.
         */
        fun detectAssetsDirectoryForPackage(
            gameDataDir: File,
            packageName: String,
            symlinkChecker: (File) -> Boolean = ::isSymbolicLinkCompat
        ): File? {
            if (packageName == GameTarget.MOBA.packageName) {
                val fixed = File(gameDataDir, "files/dragon2017/assets")
                return if (!symlinkChecker(fixed) && fixed.exists() && fixed.isDirectory) fixed else null
            }

            if (!gameDataDir.exists() || !gameDataDir.isDirectory || symlinkChecker(gameDataDir)) {
                return null
            }

            val canonicalBase = runCatching { gameDataDir.canonicalFile }.getOrNull() ?: return null
            val basePrefix = canonicalBase.path.let {
                if (it.endsWith(File.separator)) it else it + File.separator
            }

            data class Candidate(val dir: File, val depth: Int, val score: Int)
            val candidates = mutableListOf<Candidate>()
            val queue = ArrayDeque<Pair<File, Int>>()
            queue.add(canonicalBase to 0)
            var visitedDirs = 0

            while (queue.isNotEmpty() && visitedDirs < MAX_VISITED_DISCOVERY_DIRS) {
                val (dir, depth) = queue.removeFirst()
                visitedDirs++
                val dirCanonical = runCatching { dir.canonicalFile }.getOrNull() ?: continue
                if (dirCanonical.path != canonicalBase.path && !dirCanonical.path.startsWith(basePrefix)) {
                    continue
                }
                if (symlinkChecker(dir)) continue

                val children = runCatching { dir.listFiles() }.getOrNull() ?: continue
                val childDirs = children.filter { it.isDirectory && !symlinkChecker(it) }
                val hasChildFiles = children.any { it.isFile && !symlinkChecker(it) }

                val dirNameLower = dir.name.lowercase()
                val relFromBase = dirCanonical.path.removePrefix(basePrefix).replace('\\', '/')
                val underFiles = relFromBase == "files" || relFromBase.startsWith("files/")
                val recognizedMatches = childDirs.count { it.name.lowercase() in RECOGNIZED_ASSET_SUBDIRS }

                val isNamedAssets = dirNameLower == "assets" && dirCanonical != canonicalBase
                val hasStrongAssetStructure = recognizedMatches >= 2 && dirCanonical != canonicalBase

                if (isNamedAssets || hasStrongAssetStructure) {
                    var score = 0
                    if (isNamedAssets) score += 100
                    if (underFiles) score += 40
                    score += recognizedMatches * 25
                    if (childDirs.isNotEmpty()) score += 15
                    if (hasChildFiles) score += 10
                    score -= depth * 5
                    candidates.add(Candidate(dirCanonical, depth, score))
                    // Do not descend into subdirectories of an identified assets root (can hold thousands of files)
                    if (isNamedAssets) {
                        continue
                    }
                }

                if (depth < MAX_DISCOVERY_DEPTH) {
                    for (sub in childDirs) {
                        val subLower = sub.name.lowercase()
                        if (subLower !in IGNORED_DISCOVERY_DIRS && subLower !in RECOGNIZED_ASSET_SUBDIRS) {
                            queue.add(sub to (depth + 1))
                        }
                    }
                }
            }

            return candidates.maxWithOrNull(compareBy<Candidate> { it.score }.thenByDescending { -it.depth })?.dir
        }

        private fun isSymbolicLinkCompat(file: File): Boolean {
            val lstatRes = runCatching { Os.lstat(file.path) }
            val stat = lstatRes.getOrNull()
            if (stat != null) {
                return OsConstants.S_ISLNK(stat.st_mode)
            }
            val ex = lstatRes.exceptionOrNull()
            if (ex is ErrnoException) {
                return false
            }

            val nioSymlink = runCatching {
                val pathsCls = Class.forName("java.nio.file.Paths")
                val filesCls = Class.forName("java.nio.file.Files")
                val pathCls = Class.forName("java.nio.file.Path")
                val pathObj = pathsCls.getMethod("get", String::class.java, Array<String>::class.java)
                    .invoke(null, file.path, emptyArray<String>())
                filesCls.getMethod("isSymbolicLink", pathCls)
                    .invoke(null, pathObj) as Boolean
            }.getOrNull()
            if (nioSymlink != null) return nioSymlink

            val parentCanonical = file.parentFile?.canonicalFile ?: return false
            val expected = File(parentCanonical, file.name).path
            return file.canonicalFile.path != expected
        }
    }

    private data class PosixStat(val uid: Int, val gid: Int, val mode: Int)

    private val ioExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "shizuku-fs-io").apply { isDaemon = true }
    }
    private val pendingTransfers = ConcurrentHashMap<String, CompletableFuture<Long>>()

    @Volatile
    private var currentTargetRootDir: File = initialTargetRootDir

    fun currentRootPath(): String = currentTargetRootDir.path

    fun shutdown() {
        ioExecutor.shutdownNow()
    }

    fun probeTargetAccess(): TargetAccessProbeResult =
        probeDirectoryAccess(currentTargetRootDir, packageName = null)

    fun verifyTargetAccessBundle(): Bundle = toBundle(probeTargetAccess())

    fun inspectGameDestination(packageName: String): TargetAccessProbeResult {
        val uid = currentUidOrMinusOne()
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
                packageName = packageName
            )

        val canonicalExternalBase = runCatching { externalDataRoot.canonicalFile }.getOrElse { externalDataRoot }
        val androidDataListable = probeAndroidDataListable(canonicalExternalBase)
        val gameDataDir = File(canonicalExternalBase, target.packageName)

        if (target == GameTarget.MOBA) {
            val mobaAssets = File(gameDataDir, "files/dragon2017/assets")
            return probeDirectoryAccess(mobaAssets, target.packageName, androidDataListable)
        }

        // Mobile Legends: Bang Bang (Mobile) -> dynamically detect and verify real assets directory
        if (isSymbolicLinkSafe(gameDataDir)) {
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

        if (!gameDataDir.exists() || !gameDataDir.isDirectory) {
            return TargetAccessProbeResult(
                exists = false,
                listable = false,
                readable = false,
                writable = false,
                availableBytes = safeStatFsAvailableBytes(canonicalExternalBase),
                uid = uid,
                diagnostic = "Data directory for ${target.displayName} (${target.packageName}) was not found or is inaccessible. Launch the game once and verify permissions.",
                resolvedPath = null,
                packageName = target.packageName,
                androidDataListable = androidDataListable
            )
        }

        val detectedDir = detectAssetsDirectoryForPackage(
            gameDataDir = gameDataDir,
            packageName = target.packageName,
            symlinkChecker = ::isSymbolicLinkSafe
        )

        if (detectedDir == null) {
            val topChildren = runCatching {
                gameDataDir.listFiles()?.map { it.name }?.sorted()?.take(6).orEmpty()
            }.getOrDefault(emptyList())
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
                availableBytes = safeStatFsAvailableBytes(gameDataDir),
                uid = uid,
                diagnostic = "Could not identify the assets directory for ${target.displayName}. $detail Launch the game once to initialize assets.",
                resolvedPath = null,
                packageName = target.packageName,
                androidDataListable = androidDataListable
            )
        }

        return probeDirectoryAccess(detectedDir, target.packageName, androidDataListable)
    }

    fun selectTargetForPackage(packageName: String): TargetAccessProbeResult {
        val result = inspectGameDestination(packageName)
        val resolved = result.resolvedPath
        if (resolved != null && result.exists) {
            val candidate = File(resolved)
            val canonicalExternalBase = runCatching { externalDataRoot.canonicalFile }.getOrElse { externalDataRoot }
            val allowedPkgRoot = File(canonicalExternalBase, packageName).canonicalFile
            val pkgPrefix = allowedPkgRoot.path.let {
                if (it.endsWith(File.separator)) it else it + File.separator
            }
            val candidateCanonical = candidate.canonicalFile
            if (candidateCanonical.path.startsWith(pkgPrefix) && !isSymbolicLinkSafe(candidateCanonical)) {
                currentTargetRootDir = candidateCanonical
            }
        }
        return result
    }

    fun inspectGameDestinationBundle(packageName: String): Bundle =
        toBundle(inspectGameDestination(packageName))

    fun verifyTargetAccessForPackageBundle(packageName: String): Bundle =
        toBundle(selectTargetForPackage(packageName))

    private fun toBundle(probe: TargetAccessProbeResult): Bundle {
        return Bundle().apply {
            putBoolean(KEY_EXISTS, probe.exists)
            putBoolean(KEY_LISTABLE, probe.listable)
            putBoolean(KEY_READABLE, probe.readable)
            putBoolean(KEY_WRITABLE, probe.writable)
            putBoolean(KEY_READBACK_VERIFIED, probe.readBackVerified)
            putBoolean(KEY_DELETE_VERIFIED, probe.deleteVerified)
            putLong(KEY_AVAILABLE_BYTES, probe.availableBytes)
            putInt(KEY_UID, probe.uid)
            putString(KEY_DIAGNOSTIC, probe.diagnostic)
            putString(KEY_RESOLVED_PATH, probe.resolvedPath ?: "")
            putString(KEY_DETECTED_PACKAGE, probe.packageName ?: "")
            putBoolean(KEY_ANDROID_DATA_LISTABLE, probe.androidDataListable)
        }
    }

    private fun probeAndroidDataListable(androidDataDir: File): Boolean {
        if (isSymbolicLinkSafe(androidDataDir)) return false
        if (!androidDataDir.exists() || !androidDataDir.isDirectory) return false
        return runCatching { androidDataDir.listFiles() != null }.getOrDefault(false)
    }

    private fun probeDirectoryAccess(
        dir: File,
        packageName: String?,
        androidDataListableOverride: Boolean? = null
    ): TargetAccessProbeResult {
        val uid = currentUidOrMinusOne()
        val androidDataListable = androidDataListableOverride
            ?: probeAndroidDataListable(runCatching { externalDataRoot.canonicalFile }.getOrElse { externalDataRoot })

        if (isSymbolicLinkSafe(dir)) {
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

        val canonicalTarget = runCatching { dir.canonicalFile }.getOrElse { dir }
        val exists = canonicalTarget.exists() && canonicalTarget.isDirectory
        if (!exists) {
            val pkgRoot = packageName?.let { File(externalDataRoot, it) }
            val diag = if (pkgRoot != null && pkgRoot.exists()) {
                "Game data folder exists for $packageName, but assets directory (${canonicalTarget.path}) does not exist yet. Launch the game once to initialize assets."
            } else {
                "Target game assets directory does not exist: ${canonicalTarget.path}"
            }
            return TargetAccessProbeResult(
                exists = false,
                listable = false,
                readable = false,
                writable = false,
                availableBytes = safeStatFsAvailableBytes(canonicalTarget),
                uid = uid,
                diagnostic = diag,
                resolvedPath = null,
                packageName = packageName,
                androidDataListable = androidDataListable
            )
        }

        val entries = canonicalTarget.listFiles()
        val listable = entries != null
        val availBytes = safeStatFsAvailableBytes(canonicalTarget)

        var readable = false
        var writable = false
        var readBackVerified = false
        var deleteVerified = false
        var diag: String

        val probeName = ".bgminject_probe_${UUID.randomUUID().toString().take(8)}"
        val probeFile = File(canonicalTarget, probeName)
        val probePayload = "bgminject-probe-${System.nanoTime()}".toByteArray(Charsets.UTF_8)
        try {
            val dirStat = if (uid == 0) captureDirectoryReferenceStat(canonicalTarget) else null
            FileOutputStream(probeFile, false).use { out ->
                out.write(probePayload)
                out.fd.sync()
            }
            if (uid == 0 && dirStat != null) {
                val fileMode = dirStat.mode and 0x1B6
                applyOwnershipAndModeIfRoot(probeFile, dirStat.uid, dirStat.gid, fileMode)
            }
            writable = true

            val readBack = FileInputStream(probeFile).use { it.readBytes() }
            readBackVerified = readBack.contentEquals(probePayload)
            readable = readBackVerified

            val deleted = probeFile.delete()
            deleteVerified = deleted && !probeFile.exists()

            diag = when {
                !readBackVerified -> "Write probe created file but read-back verification did not match."
                !deleteVerified -> "Temporary probe file creation succeeded, but deletion was blocked."
                else -> "Verified access to ${canonicalTarget.path} (${availBytes / (1024 * 1024)} MB free)."
            }
        } catch (t: Throwable) {
            diag = "Write/read probe failed in ${canonicalTarget.path}: ${t.message ?: t.javaClass.simpleName}"
            if (!readable && entries != null) {
                val sampleFile = entries.firstOrNull { it.isFile && !isSymbolicLinkSafe(it) }
                if (sampleFile != null) {
                    readable = runCatching {
                        FileInputStream(sampleFile).use { stream ->
                            val buf = ByteArray(16)
                            stream.read(buf) >= 0
                        }
                    }.getOrDefault(false)
                }
            }
        } finally {
            runCatching { if (probeFile.exists()) probeFile.delete() }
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
            resolvedPath = canonicalTarget.path,
            packageName = packageName,
            androidDataListable = androidDataListable
        )
    }

    fun exists(relativePath: String): Boolean {
        val target = resolveSafePath(relativePath, allowRoot = false)
        return target.exists()
    }

    fun isFile(relativePath: String): Boolean {
        val target = resolveSafePath(relativePath, allowRoot = false)
        return target.exists() && target.isFile
    }

    fun fileSize(relativePath: String): Long {
        val target = resolveSafePath(relativePath, allowRoot = false)
        return if (target.exists() && target.isFile) target.length() else -1L
    }

    fun listEntries(relativeDir: String): List<String> {
        val dir = resolveSafePath(relativeDir, allowRoot = relativeDir.isBlank())
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        val children = dir.listFiles() ?: throw IOException("Directory listing denied for: $relativeDir")
        return children
            .filter { !isSymbolicLinkSafe(it) }
            .map { child -> if (child.isDirectory) "${child.name}/" else child.name }
            .sorted()
    }

    fun openRead(relativePath: String, transferId: String): ParcelFileDescriptor {
        val target = resolveSafePath(relativePath, allowRoot = false)
        if (!target.exists() || !target.isFile) {
            throw IllegalStateException("File does not exist: $relativePath")
        }
        val pipe = ParcelFileDescriptor.createPipe()
        val readFd = pipe[0]
        val writeFd = pipe[1]
        val future = CompletableFuture<Long>()
        pendingTransfers[transferId] = future

        ioExecutor.execute {
            var total = 0L
            try {
                FileInputStream(target).use { input ->
                    ParcelFileDescriptor.AutoCloseOutputStream(writeFd).use { out ->
                        val buffer = ByteArray(IO_BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            total += read
                        }
                        out.flush()
                    }
                }
                future.complete(total)
            } catch (t: Throwable) {
                runCatching { writeFd.close() }
                future.completeExceptionally(t)
            }
        }
        return readFd
    }

    fun openWrite(relativePath: String, transferId: String): ParcelFileDescriptor {
        val target = resolveSafePath(relativePath, allowRoot = false)
        val uid = currentUidOrMinusOne()
        val existingTargetStat = if (uid == 0 && target.exists()) captureExactStat(target) else null

        val parentDir = target.parentFile
            ?: throw IllegalStateException("Missing parent directory for: $relativePath")
        ensureParentDirectoriesSafely(parentDir, isRoot = (uid == 0))

        val dirRefStat = if (uid == 0 && existingTargetStat == null) {
            captureDirectoryReferenceStat(parentDir)
        } else null

        val pipe = ParcelFileDescriptor.createPipe()
        val readFd = pipe[0]
        val writeFd = pipe[1]
        val future = CompletableFuture<Long>()
        pendingTransfers[transferId] = future

        ioExecutor.execute {
            var total = 0L
            try {
                ParcelFileDescriptor.AutoCloseInputStream(readFd).use { input ->
                    FileOutputStream(target, false).use { out ->
                        val buffer = ByteArray(IO_BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            total += read
                        }
                        out.flush()
                        out.fd.sync()
                    }
                }
                if (uid == 0) {
                    if (existingTargetStat != null) {
                        applyOwnershipAndModeIfRoot(
                            target,
                            existingTargetStat.uid,
                            existingTargetStat.gid,
                            existingTargetStat.mode
                        )
                    } else if (dirRefStat != null) {
                        val derivedFileMode = dirRefStat.mode and 0x1B6
                        applyOwnershipAndModeIfRoot(
                            target,
                            dirRefStat.uid,
                            dirRefStat.gid,
                            derivedFileMode
                        )
                    }
                }
                if (!target.exists() || !target.isFile) {
                    throw IOException(
                        "Destination file missing immediately after write: ${target.path} (parentExists=${parentDir.exists() && parentDir.isDirectory})"
                    )
                }
                val actualLength = target.length()
                if (actualLength != total) {
                    throw IOException(
                        "Destination file size mismatch after write for ${target.path} (expected=$total, actual=$actualLength)"
                    )
                }
                future.complete(total)
            } catch (t: Throwable) {
                runCatching { readFd.close() }
                future.completeExceptionally(t)
            }
        }
        return writeFd
    }

    fun awaitTransfer(transferId: String): Long {
        val future = pendingTransfers.remove(transferId)
            ?: throw IllegalStateException("Unknown or already completed transfer: $transferId")
        return try {
            future.get(TRANSFER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            throw IllegalStateException(cause.message ?: "File transfer failed.", cause)
        }
    }

    fun deleteFile(relativePath: String): Boolean {
        val target = resolveSafePath(relativePath, allowRoot = false)
        if (!target.exists()) return true
        if (target.isDirectory) {
            throw IllegalStateException("Refusing to delete directory via deleteFile: $relativePath")
        }
        return target.delete()
    }

    fun availableTargetBytes(): Long = safeStatFsAvailableBytes(currentTargetRootDir)

    fun checkPackageRunning(packageName: String): Bundle {
        val bundle = Bundle()
        if (!packageName.matches(Regex("^[a-zA-Z0-9._]+$"))) {
            bundle.putString(KEY_PROCESS_STATUS, STATUS_UNCERTAIN)
            bundle.putString(KEY_PROCESS_DETAIL, "Invalid package name.")
            return bundle
        }

        val dumpsysResult = runCommandSafe(listOf("dumpsys", "activity", "processes"))
        if (dumpsysResult.exitCode == 0 && dumpsysResult.stdout.length > 100) {
            val matched = dumpsysResult.stdout.lineSequence().any { line ->
                (line.contains("ProcessRecord{") || line.contains("proc=") || line.contains("packageList")) &&
                    containsExactPackageToken(line, packageName)
            }
            if (matched) {
                bundle.putString(KEY_PROCESS_STATUS, STATUS_RUNNING)
                bundle.putString(KEY_PROCESS_DETAIL, "$packageName is active in ActivityManager.")
                return bundle
            }
            val pidofResult = runCommandSafe(listOf("pidof", packageName))
            if (pidofResult.exitCode == 0 && pidofResult.stdout.trim().isNotEmpty()) {
                bundle.putString(KEY_PROCESS_STATUS, STATUS_RUNNING)
                bundle.putString(KEY_PROCESS_DETAIL, "$packageName process detected (pid ${pidofResult.stdout.trim()}).")
                return bundle
            }
            bundle.putString(KEY_PROCESS_STATUS, STATUS_NOT_RUNNING)
            bundle.putString(KEY_PROCESS_DETAIL, "Confirmed $packageName is not running.")
            return bundle
        }

        val pidofResult = runCommandSafe(listOf("pidof", packageName))
        if (pidofResult.exitCode == 0 && pidofResult.stdout.trim().isNotEmpty()) {
            bundle.putString(KEY_PROCESS_STATUS, STATUS_RUNNING)
            bundle.putString(KEY_PROCESS_DETAIL, "$packageName process detected (pid ${pidofResult.stdout.trim()}).")
            return bundle
        }

        val psResult = runCommandSafe(listOf("ps", "-A", "-o", "NAME"))
        if (psResult.exitCode == 0) {
            val lines = psResult.stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            if (lines.any { it == packageName || it.startsWith("$packageName:") }) {
                bundle.putString(KEY_PROCESS_STATUS, STATUS_RUNNING)
                bundle.putString(KEY_PROCESS_DETAIL, "$packageName found in running process list.")
                return bundle
            }
            val seesOtherProcesses = lines.any {
                it == "system_server" || it.startsWith("com.android.") || it.contains("zygote")
            }
            if (seesOtherProcesses) {
                bundle.putString(KEY_PROCESS_STATUS, STATUS_NOT_RUNNING)
                bundle.putString(KEY_PROCESS_DETAIL, "Confirmed $packageName is not in running processes.")
                return bundle
            }
        }

        bundle.putString(KEY_PROCESS_STATUS, STATUS_UNCERTAIN)
        bundle.putString(
            KEY_PROCESS_DETAIL,
            "Unable to conclusively verify whether $packageName is closed on this device."
        )
        return bundle
    }

    private fun containsExactPackageToken(line: String, pkg: String): Boolean {
        val pattern = Regex("(^|[^a-zA-Z0-9._])${Regex.escape(pkg)}(:[a-zA-Z0-9._]+)?($|[^a-zA-Z0-9._])")
        return pattern.containsMatchIn(line)
    }

    /**
     * Resolves any safe relative path (including Art, Audio, UI, AstClnPacl, custom folders, and nested subpaths)
     * strictly confined inside the currently selected game's verified assets root.
     */
    fun resolveSafePath(
        relativePath: String,
        allowRoot: Boolean = false
    ): File {
        if (relativePath.contains('\u0000')) {
            throw SecurityException("Illegal null byte in relative path.")
        }
        if (relativePath.contains('\\')) {
            throw SecurityException("Backslashes are not allowed in relative path: $relativePath")
        }
        if (relativePath.startsWith("/") || relativePath.matches(Regex("^[A-Za-z]:.*"))) {
            throw SecurityException("Absolute paths are rejected: $relativePath")
        }

        val rootDir = currentTargetRootDir
        val canonicalRoot = rootDir.canonicalFile
        val trimmed = relativePath.trim()
        if (trimmed.isEmpty()) {
            if (allowRoot) {
                if (isSymbolicLinkSafe(rootDir)) {
                    throw SecurityException("Target root directory is a symbolic link.")
                }
                return canonicalRoot
            }
            throw SecurityException("Relative path cannot be blank.")
        }

        val segments = trimmed.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            throw SecurityException("Blocked path traversal or malformed segment in: $relativePath")
        }

        if (isSymbolicLinkSafe(rootDir)) {
            throw SecurityException("Target root directory is a symbolic link.")
        }

        var current = canonicalRoot
        val rootPrefix = canonicalRoot.path.let {
            if (it.endsWith(File.separator)) it else it + File.separator
        }
        for (segment in segments) {
            current = File(current, segment)
            if (isSymbolicLinkSafe(current)) {
                throw SecurityException("Blocked symlink escape at segment: ${current.name}")
            }
            if (current.exists()) {
                val resolvedCanonical = current.canonicalFile
                if (!resolvedCanonical.path.startsWith(rootPrefix)) {
                    throw SecurityException("Resolved path escapes target assets root: $relativePath")
                }
            }
        }

        val finalCanonical = current.canonicalFile
        if (!finalCanonical.path.startsWith(rootPrefix)) {
            throw SecurityException("Target path escapes assets directory: $relativePath")
        }
        return finalCanonical
    }

    private fun ensureParentDirectoriesSafely(parentDir: File, isRoot: Boolean) {
        val canonicalRoot = currentTargetRootDir.canonicalFile
        if (parentDir.exists()) {
            if (isSymbolicLinkSafe(parentDir)) {
                throw SecurityException("Parent directory is a symlink: ${parentDir.name}")
            }
            if (!parentDir.isDirectory) {
                throw IOException("Expected directory but found file: ${parentDir.path}")
            }
            return
        }

        val missingChain = mutableListOf<File>()
        var cursor: File? = parentDir
        while (cursor != null && !cursor.exists() && cursor.canonicalFile != canonicalRoot) {
            missingChain.add(cursor)
            cursor = cursor.parentFile
        }

        val refStat = if (isRoot) captureDirectoryReferenceStat(cursor ?: canonicalRoot) else null
        for (dir in missingChain.asReversed()) {
            if (!dir.exists() && !dir.mkdir()) {
                if (!dir.exists() || !dir.isDirectory) {
                    throw IOException("Failed to create directory: ${dir.path}")
                }
            }
            if (isSymbolicLinkSafe(dir)) {
                throw SecurityException("Created directory resolved as symlink: ${dir.name}")
            }
            if (isRoot && refStat != null) {
                applyOwnershipAndModeIfRoot(dir, refStat.uid, refStat.gid, refStat.mode or 0x100)
            }
        }
        if (!parentDir.exists() || !parentDir.isDirectory) {
            throw IOException("Parent directory does not exist after creation: ${parentDir.path}")
        }
    }

    private fun isSymbolicLinkSafe(file: File): Boolean = isSymbolicLinkCompat(file)

    private fun currentUidOrMinusOne(): Int =
        runCatching { Os.getuid() }.getOrDefault(-1)

    private fun captureExactStat(file: File): PosixStat? {
        return runCatching {
            val st = Os.lstat(file.path)
            PosixStat(st.st_uid, st.st_gid, st.st_mode and 0x1FF)
        }.getOrNull()
    }

    private fun captureDirectoryReferenceStat(startDir: File): PosixStat? {
        var cursor: File? = startDir
        while (cursor != null) {
            val st = captureExactStat(cursor)
            if (st != null) return st
            if (cursor.path == "/storage/emulated/0" || cursor.path == "/") break
            cursor = cursor.parentFile
        }
        return null
    }

    private fun applyOwnershipAndModeIfRoot(file: File, uid: Int, gid: Int, mode: Int) {
        if (currentUidOrMinusOne() != 0) return
        runCatching { Os.chown(file.path, uid, gid) }
        if (mode > 0) {
            runCatching { Os.chmod(file.path, mode) }
        }
    }

    private fun safeStatFsAvailableBytes(anchor: File): Long {
        return runCatching {
            val path = when {
                anchor.exists() -> anchor.absolutePath
                File("/storage/emulated/0").exists() -> "/storage/emulated/0"
                else -> anchor.parentFile?.absolutePath ?: "/"
            }
            StatFs(path).availableBytes
        }.getOrDefault(0L)
    }

    private data class CommandOutput(val exitCode: Int, val stdout: String)

    private fun runCommandSafe(args: List<String>): CommandOutput {
        return try {
            val proc = ProcessBuilder(args)
                .redirectErrorStream(true)
                .start()
            val finished = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                proc.waitFor(3, TimeUnit.SECONDS)
            } else {
                val deadline = System.currentTimeMillis() + 3_000L
                var done = false
                while (System.currentTimeMillis() < deadline) {
                    try {
                        proc.exitValue()
                        done = true
                        break
                    } catch (_: IllegalThreadStateException) {
                        Thread.sleep(50L)
                    }
                }
                done
            }
            if (!finished) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    proc.destroyForcibly()
                } else {
                    proc.destroy()
                }
                return CommandOutput(-1, "")
            }
            val output = proc.inputStream.bufferedReader().use { it.readText() }
            CommandOutput(proc.exitValue(), output)
        } catch (_: Throwable) {
            CommandOutput(-1, "")
        }
    }
}
