package com.example.data.storage

import com.example.core.model.AppBackendConfig
import com.example.core.model.StorageDiagnosticReport
import com.example.data.adb.AdbSyncSession
import com.example.data.adb.WirelessAdbClient
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Embedded Wireless ADB-backed AssetTargetStorage implementation.
 * Uses binary ADB `sync:` streaming for reads/writes/listing/stat and strictly confines
 * every operation inside /storage/emulated/0/Android/data/com.mobiin.gp/files/dragon2017/assets/.
 */
class EmbeddedAdbAssetTargetStorage(
    private val adbClient: WirelessAdbClient,
    private val targetRootPath: String = DEFAULT_TARGET_ASSETS_DIR
) : AssetTargetStorage {

    companion object {
        const val DEFAULT_TARGET_ASSETS_DIR =
            "/storage/emulated/0/Android/data/${AppBackendConfig.TARGET_GAME_PACKAGE}/files/dragon2017/assets"
        private const val DIAG_FILE_PREFIX = ".bgminject_diag_"
        private val ALLOWED_CATEGORY_ROOTS = setOf("UI", "Audio", "Art")
    }

    private data class RemoteStatInfo(val uid: Int, val gid: Int, val modeOctal: String)

    fun isTargetRootDirectoryPresent(): Boolean {
        return adbClient.openSyncSession().use { sync ->
            val stat = sync.stat(targetRootPath)
            if (stat.isSymbolicLink) {
                throw SecurityException("Target assets directory is a symbolic link and was rejected.")
            }
            stat.exists && stat.isDirectory
        }
    }

    override fun exists(relativePath: String): Boolean {
        val resolved = resolveSafeRemotePath(relativePath, requireCategoryPrefix = false, allowRoot = false)
        return adbClient.openSyncSession().use { sync ->
            val stat = sync.stat(resolved)
            if (stat.isSymbolicLink) {
                throw SecurityException("Target file is a symbolic link and was rejected: $relativePath")
            }
            stat.exists && stat.isRegularFile
        }
    }

    override fun fileSize(relativePath: String): Long {
        val resolved = resolveSafeRemotePath(relativePath, requireCategoryPrefix = false, allowRoot = false)
        return adbClient.openSyncSession().use { sync ->
            val stat = sync.stat(resolved)
            if (stat.isSymbolicLink) {
                throw SecurityException("Target file is a symbolic link: $relativePath")
            }
            if (stat.exists && stat.isRegularFile) stat.size else -1L
        }
    }

    override fun openInputStream(relativePath: String): InputStream? {
        val resolved = resolveSafeRemotePath(relativePath, requireCategoryPrefix = false, allowRoot = false)
        assertNoSymlinksAlongPath(relativePath)
        val sync = adbClient.openSyncSession()
        return try {
            val stat = sync.stat(resolved)
            if (!stat.exists || !stat.isRegularFile) {
                sync.close()
                null
            } else {
                sync.openReceiveStream(resolved)
            }
        } catch (t: Throwable) {
            sync.close()
            if (t is SecurityException) throw t
            throw IOException("ADB read failed for $relativePath: ${t.message}", t)
        }
    }

    override fun openOutputStream(relativePath: String): OutputStream {
        val isDiagProbe = isDiagnosticProbeFile(relativePath)
        val resolved = resolveSafeRemotePath(
            relativePath = relativePath,
            requireCategoryPrefix = !isDiagProbe,
            allowRoot = false
        )
        assertNoSymlinksAlongPath(relativePath)

        val uid = adbClient.adbUid()
        val parentRel = relativePath.substringBeforeLast('/', "")
        val parentRemote = if (parentRel.isEmpty()) targetRootPath else "$targetRootPath/$parentRel"

        ensureParentDirSafely(parentRemote, uid)

        val existingStat = if (uid == 0) captureRemoteStat(resolved) else null
        val refStat = if (uid == 0 && existingStat == null) captureRemoteStat(parentRemote) else null
        val sendMode = existingStat?.modeOctal?.toIntOrNull(8) ?: AdbSyncSession.DEFAULT_FILE_MODE

        val sync = adbClient.openSyncSession()
        return try {
            val rawOut = sync.openSendStream(resolved, sendMode)
            if (uid == 0) {
                val targetStat = existingStat ?: refStat
                if (targetStat != null) {
                    OwnershipPreservingOutputStream(rawOut) {
                        val fileMode = if (existingStat != null) existingStat.modeOctal else "0644"
                        applyOwnershipAndModeIfRoot(resolved, targetStat.uid, targetStat.gid, fileMode)
                    }
                } else {
                    rawOut
                }
            } else {
                rawOut
            }
        } catch (t: Throwable) {
            sync.close()
            if (t is SecurityException) throw t
            throw IOException("ADB write failed for $relativePath: ${t.message}", t)
        }
    }

    override fun deleteFile(relativePath: String): Boolean {
        val isDiagProbe = isDiagnosticProbeFile(relativePath)
        val resolved = resolveSafeRemotePath(
            relativePath = relativePath,
            requireCategoryPrefix = !isDiagProbe,
            allowRoot = false
        )
        assertNoSymlinksAlongPath(relativePath)
        val stat = adbClient.openSyncSession().use { it.stat(resolved) }
        if (!stat.exists) return true
        if (stat.isDirectory) {
            throw SecurityException("Refusing to delete directory via deleteFile: $relativePath")
        }
        val res = adbClient.runConfinedShell("rm -f ${shellQuote(resolved)}")
        return res.exitCode == 0
    }

    override fun hasWriteAccess(): Boolean {
        return runCatching {
            adbClient.refreshAccessProbe().allPassed
        }.getOrDefault(false)
    }

    override fun runDiagnostics(): StorageDiagnosticReport = adbClient.refreshAccessProbe()

    override fun describeRoot(): String = targetRootPath

    override fun listEntries(relativeDir: String): List<String> {
        val resolved = resolveSafeRemotePath(
            relativeDir,
            requireCategoryPrefix = false,
            allowRoot = relativeDir.isBlank()
        )
        return adbClient.openSyncSession().use { sync ->
            val rootStat = sync.stat(targetRootPath)
            if (rootStat.isSymbolicLink) {
                throw SecurityException("Target root directory is a symbolic link.")
            }
            val entries = sync.list(resolved)
            entries
                .filter { !it.isSymbolicLink }
                .map { if (it.isDirectory) "${it.name}/" else it.name }
                .sorted()
        }
    }

    override fun availableTargetBytes(): Long {
        val res = runCatching {
            adbClient.runConfinedShell("df -k ${shellQuote(targetRootPath)} | tail -n 1")
        }.getOrNull() ?: return -1L
        if (res.exitCode != 0 || res.output.isBlank()) return -1L
        val tokens = res.output.trim().split(Regex("\\s+"))
        // Toybox/POSIX df -k: 6 columns (fs blocks used avail use% mount), or 5 if wrapped
        val availKb = when {
            tokens.size >= 6 -> tokens[3].toLongOrNull()
            tokens.size >= 4 -> tokens[2].toLongOrNull()
            else -> null
        } ?: return -1L
        return availKb * 1024L
    }

    fun resolveSafeRemotePath(
        relativePath: String,
        requireCategoryPrefix: Boolean,
        allowRoot: Boolean
    ): String {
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
            if (allowRoot) return targetRootPath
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

        return "$targetRootPath/${segments.joinToString("/")}"
    }

    private fun isDiagnosticProbeFile(relativePath: String): Boolean {
        val trimmed = relativePath.trim()
        return !trimmed.contains('/') && trimmed.startsWith(DIAG_FILE_PREFIX) &&
            trimmed.matches(Regex("^\\.bgminject_diag_[A-Za-z0-9_-]{6,32}$"))
    }

    private fun assertNoSymlinksAlongPath(relativePath: String) {
        val segments = relativePath.trim().split('/').filter { it.isNotEmpty() }
        adbClient.openSyncSession().use { sync ->
            if (sync.stat(targetRootPath).isSymbolicLink) {
                throw SecurityException("Target root directory is a symbolic link.")
            }
            val pathBuilder = StringBuilder(targetRootPath)
            for (seg in segments) {
                pathBuilder.append('/').append(seg)
                val st = sync.stat(pathBuilder.toString())
                if (st.isSymbolicLink) {
                    throw SecurityException("Blocked symlink escape at segment: $seg")
                }
            }
        }
    }

    private fun ensureParentDirSafely(parentRemotePath: String, uid: Int) {
        val existing = adbClient.openSyncSession().use { it.stat(parentRemotePath) }
        if (existing.exists) {
            if (existing.isSymbolicLink) {
                throw SecurityException("Parent directory is a symlink: $parentRemotePath")
            }
            if (!existing.isDirectory) {
                throw IOException("Expected directory but found file: $parentRemotePath")
            }
            return
        }

        val refStat = if (uid == 0) captureRemoteStat(targetRootPath) else null
        val mkdirRes = adbClient.runConfinedShell("mkdir -p ${shellQuote(parentRemotePath)}")
        if (mkdirRes.exitCode != 0) {
            throw IOException("Failed to create remote directory ($parentRemotePath): ${mkdirRes.output}")
        }
        if (uid == 0 && refStat != null) {
            applyOwnershipAndModeIfRoot(parentRemotePath, refStat.uid, refStat.gid, refStat.modeOctal)
        }
    }

    private fun captureRemoteStat(remotePath: String): RemoteStatInfo? {
        val res = runCatching {
            adbClient.runConfinedShell("stat -c '%u %g %a' ${shellQuote(remotePath)}")
        }.getOrNull() ?: return null
        if (res.exitCode != 0) return null
        val parts = res.output.trim().split(Regex("\\s+"))
        if (parts.size < 3) return null
        val uid = parts[0].toIntOrNull() ?: return null
        val gid = parts[1].toIntOrNull() ?: return null
        val mode = parts[2].takeIf { it.matches(Regex("^[0-7]{3,4}$")) } ?: return null
        return RemoteStatInfo(uid, gid, mode)
    }

    private fun applyOwnershipAndModeIfRoot(remotePath: String, uid: Int, gid: Int, modeOctal: String) {
        if (adbClient.adbUid() != 0) return
        runCatching {
            adbClient.runConfinedShell("chown $uid:$gid ${shellQuote(remotePath)} && chmod $modeOctal ${shellQuote(remotePath)}")
        }
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"

    private class OwnershipPreservingOutputStream(
        private val delegate: OutputStream,
        private val onAfterClose: () -> Unit
    ) : OutputStream() {
        override fun write(b: Int) = delegate.write(b)
        override fun write(b: ByteArray) = delegate.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = delegate.write(b, off, len)
        override fun flush() = delegate.flush()
        override fun close() {
            delegate.close()
            onAfterClose()
        }
    }
}
