package com.example.data.storage

import com.example.core.model.StorageDiagnosticErrorCode
import com.example.data.adb.AdbDisconnectedException
import com.example.data.local.BackupDao
import com.example.data.local.BackupFileEntity
import com.example.data.local.InstalledSkinDao
import com.example.data.local.InstalledSkinEntity
import com.example.data.local.InstalledSkinFileEntity
import com.example.data.shizuku.ShizukuDisconnectedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipInputStream

data class InstallExecutionReport(
    val fileCount: Int,
    val totalInstalledBytes: Long,
    val detectedFolders: Set<String>,
    val missingFolders: Set<String>
)

data class RollbackReport(
    val restoredCount: Int,
    val failedPaths: List<String>,
    val connectionLost: Boolean
)

class InsufficientStorageException(message: String) : IOException(message)

class BackupAndInstallEngine(
    private val backupRootDir: File,
    private val backupDao: BackupDao,
    private val installedSkinDao: InstalledSkinDao,
    private val availableBytesProvider: () -> Long
) {
    companion object {
        private const val IO_BUFFER_SIZE = 32 * 1024
        private const val SAFETY_MARGIN_BYTES = 20L * 1024L * 1024L // 20 MB headroom
    }

    private fun backupStorageFileFor(relativePath: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(relativePath.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(backupRootDir, "$digest.bak")
    }

    /**
     * Backs up affected original files (skipping any file already backed up),
     * extracts UI/Audio/Art files to targetStorage using streaming I/O,
     * and verifies every written file. Rolls back automatically on error or cancellation.
     */
    suspend fun installValidatedPackage(
        zipFile: File,
        validation: ZipValidationResult,
        targetStorage: AssetTargetStorage,
        skinId: String,
        heroId: String,
        heroName: String,
        skinName: String,
        skinRarity: String,
        skinArtworkUrl: String?,
        packageId: String,
        packageVersion: String,
        autoBackup: Boolean,
        onPhaseChange: (backingUp: Boolean, currentFile: Int, totalFiles: Int, detail: String) -> Unit
    ): InstallExecutionReport = withContext(Dispatchers.IO) {
        if (!targetStorage.hasWriteAccess()) {
            throw IOException("Target game asset directory is not writable or failed verification probe.")
        }

        // Check available internal storage for backups + safety margin
        val freeInternalBytes = availableBytesProvider()
        val requiredBackupBytes = (validation.totalUncompressedBytes / 2L) + SAFETY_MARGIN_BYTES
        if (freeInternalBytes < requiredBackupBytes) {
            throw InsufficientStorageException(
                "Insufficient internal storage for safe backup. Free up at least ${requiredBackupBytes / (1024 * 1024)} MB."
            )
        }

        // Check available space on target volume if reported by storage backend
        val targetFreeBytes = targetStorage.availableTargetBytes()
        val requiredTargetBytes = validation.totalUncompressedBytes + SAFETY_MARGIN_BYTES
        if (targetFreeBytes >= 0L && targetFreeBytes < requiredTargetBytes) {
            throw InsufficientStorageException(
                "Insufficient space on target storage volume. Free up at least ${requiredTargetBytes / (1024 * 1024)} MB."
            )
        }

        if (!backupRootDir.exists() && !backupRootDir.mkdirs()) {
            throw IOException("Could not create local backup directory: ${backupRootDir.path}")
        }

        val entryByOriginalName = validation.entries.associateBy { it.originalEntryName }
        val totalFiles = validation.entries.size

        // Phase A: Deduplicated backup of affected original files BEFORE replacing anything
        if (autoBackup) {
            onPhaseChange(true, 0, totalFiles, "Inspecting original files for backup…")
            for ((index, validated) in validation.entries.withIndex()) {
                currentCoroutineContext().ensureActive()
                val existingBackup = backupDao.getBackupByPath(validated.normalizedRelativePath)
                if (existingBackup != null) {
                    val stillValid = existingBackup.wasNewlyAdded ||
                        (existingBackup.backupFilePath != null && File(existingBackup.backupFilePath).exists())
                    if (stillValid) continue
                }

                val existsInGame = targetStorage.exists(validated.normalizedRelativePath)
                if (existsInGame) {
                    val backupDest = backupStorageFileFor(validated.normalizedRelativePath)
                    val digest = MessageDigest.getInstance("SHA-256")
                    var copiedBytes = 0L
                    targetStorage.openInputStream(validated.normalizedRelativePath)?.use { input ->
                        FileOutputStream(backupDest, false).use { out ->
                            val buf = ByteArray(IO_BUFFER_SIZE)
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                out.write(buf, 0, read)
                                digest.update(buf, 0, read)
                                copiedBytes += read
                            }
                            out.fd.sync()
                        }
                    } ?: throw IOException("Could not read original file for backup: ${validated.normalizedRelativePath}")

                    if (!backupDest.exists() || backupDest.length() != copiedBytes) {
                        throw IOException("Backup confirmation failed for ${validated.normalizedRelativePath}")
                    }

                    val sha = digest.digest().joinToString("") { "%02x".format(it) }
                    backupDao.insertIfAbsent(
                        BackupFileEntity(
                            relativePath = validated.normalizedRelativePath,
                            backupFilePath = backupDest.absolutePath,
                            originalSizeBytes = copiedBytes,
                            originalSha256 = sha,
                            wasNewlyAdded = false,
                            backedUpAtMillis = System.currentTimeMillis()
                        )
                    )
                } else {
                    backupDao.insertIfAbsent(
                        BackupFileEntity(
                            relativePath = validated.normalizedRelativePath,
                            backupFilePath = null,
                            originalSizeBytes = 0L,
                            originalSha256 = null,
                            wasNewlyAdded = true,
                            backedUpAtMillis = System.currentTimeMillis()
                        )
                    )
                }

                if (index % 10 == 0 || index == totalFiles - 1) {
                    onPhaseChange(true, index + 1, totalFiles, "Backed up & verified ${index + 1}/$totalFiles files")
                }
            }
        }

        // Phase B: Streaming ZIP extraction & file replacement
        val writtenSizes = LinkedHashMap<String, Long>()
        val installedMappings = mutableListOf<InstalledSkinFileEntity>()
        var processed = 0
        var totalWritten = 0L

        try {
            ZipInputStream(BufferedInputStream(FileInputStream(zipFile), IO_BUFFER_SIZE)).use { zis ->
                var zipEntry = zis.nextEntry
                while (zipEntry != null) {
                    currentCoroutineContext().ensureActive()
                    val matched = if (!zipEntry.isDirectory) entryByOriginalName[zipEntry.name] else null
                    if (matched != null) {
                        var fileBytes = 0L
                        targetStorage.openOutputStream(matched.normalizedRelativePath).use { out ->
                            val buf = ByteArray(IO_BUFFER_SIZE)
                            while (true) {
                                val read = zis.read(buf)
                                if (read <= 0) break
                                out.write(buf, 0, read)
                                fileBytes += read
                            }
                            out.flush()
                        }
                        writtenSizes[matched.normalizedRelativePath] = fileBytes
                        installedMappings.add(
                            InstalledSkinFileEntity(
                                skinId = skinId,
                                relativePath = matched.normalizedRelativePath,
                                installedSizeBytes = fileBytes
                            )
                        )
                        totalWritten += fileBytes
                        processed++
                        onPhaseChange(
                            false,
                            processed,
                            totalFiles,
                            "Installing ${matched.normalizedRelativePath} ($processed/$totalFiles)"
                        )
                    }
                    zis.closeEntry()
                    zipEntry = zis.nextEntry
                }
            }

            if (processed != totalFiles) {
                throw IOException("Extraction count mismatch: expected $totalFiles files, wrote $processed.")
            }

            // Phase C: Verify every written file in targetStorage
            for ((relPath, expectedBytes) in writtenSizes) {
                currentCoroutineContext().ensureActive()
                if (!targetStorage.exists(relPath)) {
                    throw IOException("Verification failed: target file missing ($relPath)")
                }
                val actualSize = targetStorage.fileSize(relPath)
                if (actualSize >= 0L && actualSize != expectedBytes) {
                    throw IOException("Verification failed: size mismatch for $relPath (expected $expectedBytes, got $actualSize)")
                }
            }
        } catch (t: Throwable) {
            // Stop further writes and attempt rollback if target storage is still reachable
            val rollback = rollbackFiles(writtenSizes.keys.toList(), targetStorage)
            if (t is CancellationException) throw t
            if (rollback.connectionLost) {
                val baseReason = t.message ?: "Storage connection lost during installation."
                val hint = "$baseReason Writes were stopped. Reconnect your storage backend and tap Restore All Originals in Settings to restore ${rollback.failedPaths.size} remaining file(s)."
                when (t) {
                    is ShizukuDisconnectedException -> throw ShizukuDisconnectedException(
                        "$baseReason Writes were stopped. Reconnect Shizuku and tap Restore All Originals in Settings to restore ${rollback.failedPaths.size} remaining file(s).",
                        t
                    )
                    is AdbDisconnectedException -> throw AdbDisconnectedException(
                        "$baseReason Writes were stopped. Reconnect Local ADB and tap Restore All Originals in Settings to restore ${rollback.failedPaths.size} remaining file(s).",
                        StorageDiagnosticErrorCode.CONNECTION_LOST_DURING_INSTALL,
                        t
                    )
                    else -> throw ClassifiedStorageException(
                        errorCode = StorageDiagnosticErrorCode.CONNECTION_LOST_DURING_INSTALL,
                        message = hint,
                        failedStep = "Rollback After Connection Loss",
                        cause = t
                    )
                }
            }
            if (rollback.failedPaths.isNotEmpty()) {
                val baseReason = t.message ?: "Installation interrupted"
                throw BackupRestorationException(
                    message = "$baseReason Automatic rollback could not restore ${rollback.failedPaths.size} file(s). Verify storage access and run Restore All Originals.",
                    restoredCount = rollback.restoredCount,
                    failedCount = rollback.failedPaths.size,
                    cause = t
                )
            }
            throw t
        }

        // Persist Room tracking for My Skins & future Restore
        backupDao.upsertSkinFiles(installedMappings)
        installedSkinDao.upsert(
            InstalledSkinEntity(
                skinId = skinId,
                heroId = heroId,
                heroName = heroName,
                skinName = skinName,
                skinRarity = skinRarity,
                skinArtworkUrl = skinArtworkUrl,
                packageId = packageId,
                packageVersion = packageVersion,
                installedAtMillis = System.currentTimeMillis(),
                status = "ACTIVE",
                fileCount = processed,
                totalInstalledBytes = totalWritten,
                includedFolders = validation.detectedFolders.sorted().joinToString(",")
            )
        )

        InstallExecutionReport(
            fileCount = processed,
            totalInstalledBytes = totalWritten,
            detectedFolders = validation.detectedFolders,
            missingFolders = validation.missingFolders
        )
    }

    private suspend fun rollbackFiles(
        relativePaths: List<String>,
        targetStorage: AssetTargetStorage
    ): RollbackReport {
        var restoredCount = 0
        val failedPaths = mutableListOf<String>()
        var disconnected = false

        for (index in relativePaths.indices) {
            val relPath = relativePaths[index]
            if (disconnected) {
                failedPaths.add(relPath)
                continue
            }
            try {
                val backup = backupDao.getBackupByPath(relPath) ?: continue
                restoreSingleFile(backup, targetStorage)
                restoredCount++
            } catch (_: ShizukuDisconnectedException) {
                disconnected = true
                failedPaths.add(relPath)
            } catch (_: AdbDisconnectedException) {
                disconnected = true
                failedPaths.add(relPath)
            } catch (_: Exception) {
                failedPaths.add(relPath)
            }
        }
        return RollbackReport(
            restoredCount = restoredCount,
            failedPaths = failedPaths,
            connectionLost = disconnected
        )
    }

    private fun restoreSingleFile(
        backup: BackupFileEntity,
        targetStorage: AssetTargetStorage
    ) {
        if (backup.wasNewlyAdded) {
            if (!targetStorage.deleteFile(backup.relativePath)) {
                throw IOException("Could not delete added asset during restore: ${backup.relativePath}")
            }
        } else {
            val backupPath = backup.backupFilePath ?: return
            val backupFile = File(backupPath)
            if (!backupFile.exists()) {
                throw IOException("Backup archive missing for ${backup.relativePath}")
            }
            FileInputStream(backupFile).buffered(IO_BUFFER_SIZE).use { input ->
                targetStorage.openOutputStream(backup.relativePath).use { out ->
                    input.copyTo(out, IO_BUFFER_SIZE)
                    out.flush()
                }
            }
        }
    }

    /**
     * Restores original game files for a specific installed skin without deleting unrelated game files
     * or files still actively used by another installed skin.
     */
    suspend fun restoreSkin(
        skinId: String,
        targetStorage: AssetTargetStorage
    ): Int = withContext(Dispatchers.IO) {
        if (!targetStorage.hasWriteAccess()) {
            throw BackupRestorationException(
                "Target game asset directory is not writable. Check your selected storage method permissions first."
            )
        }

        val skinFiles = backupDao.getFilesForSkin(skinId)
        var restoredCount = 0

        for (mapping in skinFiles) {
            val sharedCount = backupDao.countOtherSkinsUsingFile(mapping.relativePath, skinId)
            if (sharedCount > 0) {
                continue
            }
            val backup = backupDao.getBackupByPath(mapping.relativePath)
            if (backup != null) {
                try {
                    restoreSingleFile(backup, targetStorage)
                    backup.backupFilePath?.let { File(it).delete() }
                    backupDao.deleteBackupByPath(backup.relativePath)
                    restoredCount++
                } catch (e: ShizukuDisconnectedException) {
                    throw ShizukuDisconnectedException(
                        "Shizuku disconnected during restoration ($restoredCount files restored so far). Reconnect Shizuku and retry restore.",
                        e
                    )
                } catch (e: AdbDisconnectedException) {
                    throw AdbDisconnectedException(
                        "Local ADB disconnected during restoration ($restoredCount files restored so far). Reconnect Local ADB and retry restore.",
                        StorageDiagnosticErrorCode.CONNECTION_LOST_DURING_INSTALL,
                        e
                    )
                } catch (t: Throwable) {
                    throw BackupRestorationException(
                        "Backup restoration failed for ${backup.relativePath}: ${t.message}",
                        restoredCount = restoredCount,
                        failedCount = 1,
                        cause = t
                    )
                }
            }
        }

        backupDao.deleteFilesForSkin(skinId)
        installedSkinDao.deleteBySkinId(skinId)
        restoredCount
    }

    /**
     * Restores all backed up files and clears all installed skin records.
     */
    suspend fun restoreAllBackups(targetStorage: AssetTargetStorage): Int = withContext(Dispatchers.IO) {
        if (!targetStorage.hasWriteAccess()) {
            throw BackupRestorationException(
                "Target game asset directory is not writable. Check your selected storage method permissions first."
            )
        }

        val allBackups = backupDao.getAllBackups()
        var restoredCount = 0
        for (backup in allBackups) {
            try {
                restoreSingleFile(backup, targetStorage)
                backup.backupFilePath?.let { File(it).delete() }
                backupDao.deleteBackupByPath(backup.relativePath)
                restoredCount++
            } catch (e: ShizukuDisconnectedException) {
                throw ShizukuDisconnectedException(
                    "Shizuku disconnected while restoring backups ($restoredCount/${allBackups.size} restored). Reconnect Shizuku and tap Restore All Originals again.",
                    e
                )
            } catch (e: AdbDisconnectedException) {
                throw AdbDisconnectedException(
                    "Local ADB disconnected while restoring backups ($restoredCount/${allBackups.size} restored). Reconnect Local ADB and tap Restore All Originals again.",
                    StorageDiagnosticErrorCode.CONNECTION_LOST_DURING_INSTALL,
                    e
                )
            } catch (t: Throwable) {
                throw BackupRestorationException(
                    "Backup restoration failed for ${backup.relativePath}: ${t.message}",
                    restoredCount = restoredCount,
                    failedCount = allBackups.size - restoredCount,
                    cause = t
                )
            }
        }

        backupDao.deleteAllSkinFiles()
        installedSkinDao.deleteAll()
        restoredCount
    }

    suspend fun calculateTotalBackupBytes(): Long = withContext(Dispatchers.IO) {
        backupDao.getAllBackups().sumOf { entity ->
            val file = entity.backupFilePath?.let(::File)
            if (file != null && file.exists()) file.length() else 0L
        }
    }
}
