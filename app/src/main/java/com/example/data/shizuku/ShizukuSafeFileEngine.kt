package com.example.data.shizuku

import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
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
    val diagnostic: String
)

/**
 * Pure file-system engine used by ShizukuFileUserService.
 * Kept independent of android.os.Binder so path confinement, symlink rejection,
 * and file operations are directly unit-testable on the JVM.
 */
class ShizukuSafeFileEngine(
    private val targetRootDir: File
) {
    companion object {
        const val DEFAULT_TARGET_ASSETS_DIR =
            "/storage/emulated/0/Android/data/com.mobiin.gp/files/dragon2017/assets"

        val ALLOWED_CATEGORY_ROOTS = setOf("UI", "Audio", "Art")
        private const val IO_BUFFER_SIZE = 64 * 1024
        private const val TRANSFER_TIMEOUT_SECONDS = 120L

        const val KEY_EXISTS = "exists"
        const val KEY_LISTABLE = "listable"
        const val KEY_READABLE = "readable"
        const val KEY_WRITABLE = "writable"
        const val KEY_READBACK_VERIFIED = "readback_verified"
        const val KEY_DELETE_VERIFIED = "delete_verified"
        const val KEY_AVAILABLE_BYTES = "available_bytes"
        const val KEY_UID = "uid"
        const val KEY_DIAGNOSTIC = "diagnostic"

        const val KEY_PROCESS_STATUS = "process_status"
        const val KEY_PROCESS_DETAIL = "process_detail"
        const val STATUS_NOT_RUNNING = "NOT_RUNNING"
        const val STATUS_RUNNING = "RUNNING"
        const val STATUS_UNCERTAIN = "UNCERTAIN"
    }

    private data class PosixStat(val uid: Int, val gid: Int, val mode: Int)

    private val ioExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "shizuku-fs-io").apply { isDaemon = true }
    }
    private val pendingTransfers = ConcurrentHashMap<String, CompletableFuture<Long>>()
    private val canonicalRoot: File by lazy { targetRootDir.canonicalFile }

    fun shutdown() {
        ioExecutor.shutdownNow()
    }

    fun probeTargetAccess(): TargetAccessProbeResult {
        val uid = currentUidOrMinusOne()

        if (isSymbolicLinkSafe(targetRootDir)) {
            return TargetAccessProbeResult(
                exists = false,
                listable = false,
                readable = false,
                writable = false,
                availableBytes = 0L,
                uid = uid,
                diagnostic = "Target assets path is a symbolic link and was rejected for safety."
            )
        }

        val exists = targetRootDir.exists() && targetRootDir.isDirectory
        if (!exists) {
            val gameBase = File("/storage/emulated/0/Android/data/com.mobiin.gp")
            val diag = if (gameBase.exists()) {
                "Game folder found, but dragon2017/assets/ does not exist yet. Launch the game once to initialize assets."
            } else {
                "Target game assets directory does not exist: ${targetRootDir.path}"
            }
            return TargetAccessProbeResult(
                exists = false,
                listable = false,
                readable = false,
                writable = false,
                availableBytes = safeStatFsAvailableBytes(),
                uid = uid,
                diagnostic = diag
            )
        }

        val entries = targetRootDir.listFiles()
        val listable = entries != null
        val availBytes = safeStatFsAvailableBytes()

        var readable = false
        var writable = false
        var readBackVerified = false
        var deleteVerified = false
        var diag: String

        val probeName = ".bgminject_probe_${UUID.randomUUID().toString().take(8)}"
        val probeFile = File(canonicalRoot, probeName)
        val probePayload = "bgminject-probe-${System.nanoTime()}".toByteArray(Charsets.UTF_8)
        try {
            val dirStat = if (uid == 0) captureDirectoryReferenceStat(canonicalRoot) else null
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
                else -> "Verified directory access, listing, write, read-back, delete, and ${availBytes / (1024 * 1024)} MB free."
            }
        } catch (t: Throwable) {
            diag = "Write/read probe failed in target directory: ${t.message ?: t.javaClass.simpleName}"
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
            diagnostic = diag
        )
    }

    fun verifyTargetAccessBundle(): Bundle {
        val probe = probeTargetAccess()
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
        }
    }

    fun exists(relativePath: String): Boolean {
        val target = resolveSafePath(relativePath, requireCategoryPrefix = false, allowRoot = false)
        return target.exists()
    }

    fun isFile(relativePath: String): Boolean {
        val target = resolveSafePath(relativePath, requireCategoryPrefix = false, allowRoot = false)
        return target.exists() && target.isFile
    }

    fun fileSize(relativePath: String): Long {
        val target = resolveSafePath(relativePath, requireCategoryPrefix = false, allowRoot = false)
        return if (target.exists() && target.isFile) target.length() else -1L
    }

    fun listEntries(relativeDir: String): List<String> {
        val dir = resolveSafePath(
            relativeDir,
            requireCategoryPrefix = false,
            allowRoot = relativeDir.isBlank()
        )
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        val children = dir.listFiles() ?: throw IOException("Directory listing denied for: $relativeDir")
        return children
            .filter { !isSymbolicLinkSafe(it) }
            .map { child -> if (child.isDirectory) "${child.name}/" else child.name }
            .sorted()
    }

    fun openRead(relativePath: String, transferId: String): ParcelFileDescriptor {
        val target = resolveSafePath(relativePath, requireCategoryPrefix = false, allowRoot = false)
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
        val target = resolveSafePath(relativePath, requireCategoryPrefix = true, allowRoot = false)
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
            throw IllegalStateException(cause.message ?: "Shizuku stream transfer failed.", cause)
        }
    }

    fun deleteFile(relativePath: String): Boolean {
        val target = resolveSafePath(relativePath, requireCategoryPrefix = true, allowRoot = false)
        if (!target.exists()) return true
        if (target.isDirectory) {
            throw IllegalStateException("Refusing to delete directory via deleteFile: $relativePath")
        }
        return target.delete()
    }

    fun availableTargetBytes(): Long = safeStatFsAvailableBytes()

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

    fun resolveSafePath(
        relativePath: String,
        requireCategoryPrefix: Boolean,
        allowRoot: Boolean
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

        val trimmed = relativePath.trim()
        if (trimmed.isEmpty()) {
            if (allowRoot) {
                if (isSymbolicLinkSafe(targetRootDir)) {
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

        if (requireCategoryPrefix && segments.first() !in ALLOWED_CATEGORY_ROOTS) {
            throw SecurityException(
                "Operation restricted to UI, Audio, or Art directories (got '${segments.first()}')."
            )
        }

        if (isSymbolicLinkSafe(targetRootDir)) {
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
                applyOwnershipAndModeIfRoot(dir, refStat.uid, refStat.gid, refStat.mode)
            }
        }
    }

    private fun isSymbolicLinkSafe(file: File): Boolean {
        val lstatRes = runCatching { Os.lstat(file.path) }
        val stat = lstatRes.getOrNull()
        if (stat != null) {
            return OsConstants.S_ISLNK(stat.st_mode)
        }
        val ex = lstatRes.exceptionOrNull()
        if (ex is ErrnoException) {
            return false
        }

        // Pure JVM host unit test fallback when android.system.Os is stubbed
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

    private fun safeStatFsAvailableBytes(): Long {
        return runCatching {
            val path = when {
                targetRootDir.exists() -> targetRootDir.absolutePath
                File("/storage/emulated/0").exists() -> "/storage/emulated/0"
                else -> targetRootDir.parentFile?.absolutePath ?: "/"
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
