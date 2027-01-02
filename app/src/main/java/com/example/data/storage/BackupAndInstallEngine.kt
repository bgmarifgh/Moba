package com.example.data.storage

import com.example.core.model.GameTarget
import com.example.core.model.StorageDiagnosticErrorCode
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
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

data class InstallExecutionReport(
    val copiedCount: Int,
    val skippedCount: Int,
    val failedCount: Int,
    val totalInstalledBytes: Long,
    val detectedFolders: Set<String>
) {
    val fileCount: Int get() = copiedCount
}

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
    private val availableBytesProvider: () -> Long,
    private val tempExtractRootDir: File = File(backupRootDir.parentFile ?: backupRootDir, "extract_tmp")
) {
    companion object {
        private const val IO_BUFFER_SIZE = 32 * 1024
        private const val SAFETY_MARGIN_BYTES = 20L * 1024L * 1024L // 20 MB headroom
    }

    private fun backupStorageFileFor(backupKey: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(backupKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(backupRootDir, "$digest.bak")
    }

    /**
     * Streams ZIP contents into an isolated temporary directory, backs up affected originals scoped
     * to [targetGame], copies every extracted file preserving relative directory structure, verifies
     * each written file, and always cleans temporary files in `finally`.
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
        targetGame: GameTarget = GameTarget.MOBA,
        verifiedAssetsPath: String = targetStorage.describeRoot(),
        onPhaseChange: (backingUp: Boolean, currentFile: Int, totalFiles: Int, detail: String) -> Unit
    ): InstallExecutionReport = withContext(Dispatchers.IO) {
        if (!targetStorage.hasWriteAccess()) {
            throw IOException("Target game asset directory is not writable or failed verification probe.")
        }

        val estimatedSize = validation.totalUncompressedBytes.coerceAtLeast(zipFile.length())
        val freeInternalBytes = availableBytesProvider()
        val requiredTempAndBackupBytes = estimatedSize + (estimatedSize / 2L) + SAFETY_MARGIN_BYTES
        if (freeInternalBytes < requiredTempAndBackupBytes) {
            throw InsufficientStorageException(
                "Insufficient internal storage for safe extraction & backup. Free up at least ${requiredTempAndBackupBytes / (1024 * 1024)} MB."
            )
        }

        if (!backupRootDir.exists() && !backupRootDir.mkdirs()) {
            throw IOException("Could not create local backup directory: ${backupRootDir.path}")
        }

        val sessionTempDir = File(tempExtractRootDir, "session_${UUID.randomUUID().toString().take(8)}")
        val writtenSizes = LinkedHashMap<String, Long>()
        val installedMappings = mutableListOf<InstalledSkinFileEntity>()
        var copiedCount = 0
        var skippedCount = validation.skippedCount
        var failedCount = 0
        var totalWritten = 0L

        try {
            // Phase 1: Stream-extract archive cleanly to isolated temp directory
            val tempExtraction = ZipPackageValidator.extractToTempDirectory(
                zipFile = zipFile,
                validation = validation,
                tempRootDir = sessionTempDir
            )
            skippedCount = maxOf(validation.skippedCount, tempExtraction.skippedCount)

            val extractedFiles = tempExtraction.files
            if (extractedFiles.isEmpty()) {
                throw ZipValidationException("Skin package archive contained zero extractable files.")
            }

            // Verify target storage space using actual extracted byte size
            val targetFreeBytes = targetStorage.availableTargetBytes()
            val requiredTargetBytes = tempExtraction.totalExtractedBytes + SAFETY_MARGIN_BYTES
            if (targetFreeBytes >= 0L && targetFreeBytes < requiredTargetBytes) {
                throw InsufficientStorageException(
                    "Insufficient space on target storage volume. Free up at least ${requiredTargetBytes / (1024 * 1024)} MB."
                )
            }

            val totalFiles = extractedFiles.size

            // Phase 2: Deduplicated backup of original files scoped to targetGame.packageName
            if (autoBackup) {
                onPhaseChange(true, 0, totalFiles, "Inspecting original files for backup…")
                for ((index, asset) in extractedFiles.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val backupKey = BackupFileEntity.buildKey(targetGame.packageName, asset.relativePath)
                    val existingBackup = backupDao.getBackupByKey(backupKey)
                    if (existingBackup != null) {
                        val stillValid = existingBackup.wasNewlyAdded ||
                            (existingBackup.backupFilePath != null && File(existingBackup.backupFilePath).exists())
                        if (stillValid) continue
                    }

                    val existsInGame = targetStorage.exists(asset.relativePath)
                    if (existsInGame) {
                        val backupDest = backupStorageFileFor(backupKey)
                        val digest = MessageDigest.getInstance("SHA-256")
                        var copiedBytes = 0L
                        targetStorage.openInputStream(asset.relativePath)?.use { input ->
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
                        } ?: throw IOException("Could not read original file for backup: ${asset.relativePath}")

                        if (!backupDest.exists() || backupDest.length() != copiedBytes) {
                            throw IOException("Backup confirmation failed for ${asset.relativePath}")
                        }

                        val sha = digest.digest().joinToString("") { "%02x".format(it) }
                        backupDao.insertIfAbsent(
                            BackupFileEntity(
                                backupKey = backupKey,
                                targetPackage = targetGame.packageName,
                                relativePath = asset.relativePath,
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
                                backupKey = backupKey,
                                targetPackage = targetGame.packageName,
                                relativePath = asset.relativePath,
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

            // Phase 3: Copy every extracted file preserving relative paths into targetStorage
            try {
                for (asset in extractedFiles) {
                    currentCoroutineContext().ensureActive()
                    var fileBytes = 0L
                    try {
                        FileInputStream(asset.tempFile).buffered(IO_BUFFER_SIZE).use { input ->
                            targetStorage.openOutputStream(asset.relativePath).use { out ->
                                val buf = ByteArray(IO_BUFFER_SIZE)
                                while (true) {
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    out.write(buf, 0, read)
                                    fileBytes += read
                                }
                                out.flush()
                            }
                        }
                    } catch (copyErr: Throwable) {
                        failedCount++
                        throw copyErr
                    }

                    if (fileBytes != asset.sizeBytes) {
                        failedCount++
                        throw IOException("Copy size mismatch for ${asset.relativePath} (expected ${asset.sizeBytes}, wrote $fileBytes)")
                    }

                    writtenSizes[asset.relativePath] = fileBytes
                    installedMappings.add(
                        InstalledSkinFileEntity(
                            skinId = skinId,
                            targetPackage = targetGame.packageName,
                            relativePath = asset.relativePath,
                            installedSizeBytes = fileBytes
                        )
                    )
                    totalWritten += fileBytes
                    copiedCount++
                    onPhaseChange(
                        false,
                        copiedCount,
                        totalFiles,
                        "Injecting ${asset.relativePath} ($copiedCount/$totalFiles)"
                    )
                }

                // Phase 4: Verify every copied file exists and matches expected byte length
                for ((relPath, expectedBytes) in writtenSizes) {
                    currentCoroutineContext().ensureActive()
                    if (!targetStorage.exists(relPath)) {
                        failedCount++
                        throw IOException("Verification failed: target file missing ($relPath)")
                    }
                    val actualSize = targetStorage.fileSize(relPath)
                    if (actualSize >= 0L && actualSize != expectedBytes) {
                        failedCount++
                        throw IOException("Verification failed: size mismatch for $relPath (expected $expectedBytes, got $actualSize)")
                    }
                }
            } catch (t: Throwable) {
                val rollback = rollbackFiles(writtenSizes.keys.toList(), targetGame.packageName, targetStorage)
                if (t is CancellationException) throw t
                val countsSummary = "(copied=$copiedCount, skipped=$skippedCount, failed=$failedCount)"
                if (rollback.connectionLost) {
                    val baseReason = t.message ?: "Storage connection lost during injection."
                    val hint = "$baseReason $countsSummary. Writes stopped; reconnect Shizuku and restore originals in Settings."
                    if (t is ShizukuDisconnectedException) {
                        throw ShizukuDisconnectedException(hint, t)
                    }
                    throw ClassifiedStorageException(
                        errorCode = StorageDiagnosticErrorCode.CONNECTION_LOST_DURING_INSTALL,
                        message = hint,
                        failedStep = "Rollback After Connection Loss",
                        cause = t
                    )
                }
                if (rollback.failedPaths.isNotEmpty()) {
                    val baseReason = t.message ?: "Injection interrupted"
                    throw BackupRestorationException(
                        message = "$baseReason $countsSummary. Automatic rollback could not restore ${rollback.failedPaths.size} file(s).",
                        restoredCount = rollback.restoredCount,
                        failedCount = rollback.failedPaths.size,
                        cause = t
                    )
                }
                throw t
            }

            if (copiedCount == 0 || failedCount > 0) {
                throw IOException("Injection incomplete (copied=$copiedCount, skipped=$skippedCount, failed=$failedCount).")
            }

            backupDao.upsertSkinFiles(installedMappings)
            installedSkinDao.upsert(
                InstalledSkinEntity(
                    skinId = skinId,
                    targetPackage = targetGame.packageName,
                    targetAssetsPath = verifiedAssetsPath,
                    heroId = heroId,
                    heroName = heroName,
                    skinName = skinName,
                    skinRarity = skinRarity,
                    skinArtworkUrl = skinArtworkUrl,
                    packageId = packageId,
                    packageVersion = packageVersion,
                    installedAtMillis = System.currentTimeMillis(),
                    status = "ACTIVE",
                    fileCount = copiedCount,
                    totalInstalledBytes = totalWritten,
                    includedFolders = validation.detectedFolders.sorted().joinToString(",")
                )
            )

            InstallExecutionReport(
                copiedCount = copiedCount,
                skippedCount = skippedCount,
                failedCount = failedCount,
                totalInstalledBytes = totalWritten,
                detectedFolders = validation.detectedFolders
            )
        } finally {
            runCatching {
                if (sessionTempDir.exists()) {
                    sessionTempDir.deleteRecursively()
                }
            }
        }
    }

    private suspend fun rollbackFiles(
        relativePaths: List<String>,
        targetPackage: String,
        targetStorage: AssetTargetStorage
    ): RollbackReport {
        var restoredCount = 0
        val failedPaths = mutableListOf<String>()
        var disconnected = false

        for (relPath in relativePaths) {
            if (disconnected) {
                failedPaths.add(relPath)
                continue
            }
            try {
                val backup = backupDao.getBackupByPath(relPath, targetPackage) ?: continue
                restoreSingleFile(backup, targetStorage)
                restoredCount++
            } catch (_: ShizukuDisconnectedException) {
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

    suspend fun restoreSkin(
        skinId: String,
        targetStorage: AssetTargetStorage,
        targetPackage: String = GameTarget.MOBA.packageName
    ): Int = withContext(Dispatchers.IO) {
        if (!targetStorage.hasWriteAccess()) {
            throw BackupRestorationException(
                "Target game asset directory is not writable. Check your storage permissions first."
            )
        }

        val skinFiles = backupDao.getFilesForSkin(skinId, targetPackage)
        var restoredCount = 0

        for (mapping in skinFiles) {
            val sharedCount = backupDao.countOtherSkinsUsingFile(
                relativePath = mapping.relativePath,
                excludingSkinId = skinId,
                targetPackage = targetPackage
            )
            if (sharedCount > 0) {
                continue
            }
            val backup = backupDao.getBackupByPath(mapping.relativePath, targetPackage)
            if (backup != null) {
                try {
                    restoreSingleFile(backup, targetStorage)
                    backup.backupFilePath?.let { File(it).delete() }
                    backupDao.deleteBackupByKey(backup.backupKey)
                    restoredCount++
                } catch (e: ShizukuDisconnectedException) {
                    throw ShizukuDisconnectedException(
                        "Shizuku disconnected during restoration ($restoredCount files restored so far). Reconnect Shizuku and retry restore.",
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

        backupDao.deleteFilesForSkin(skinId, targetPackage)
        installedSkinDao.deleteBySkinAndPackage(skinId, targetPackage)
        restoredCount
    }

    suspend fun restoreAllBackups(
        storageResolver: suspend (GameTarget) -> AssetTargetStorage
    ): Int = withContext(Dispatchers.IO) {
        val allBackups = backupDao.getAllBackups()
        if (allBackups.isEmpty()) {
            backupDao.deleteAllSkinFiles()
            installedSkinDao.deleteAll()
            return@withContext 0
        }

        val storageByPackage = HashMap<String, AssetTargetStorage>()
        var restoredCount = 0
        for (backup in allBackups) {
            val targetGame = GameTarget.fromPackage(backup.targetPackage)
            val storage = storageByPackage.getOrPut(backup.targetPackage) {
                storageResolver(targetGame).also {
                    if (!it.hasWriteAccess()) {
                        throw BackupRestorationException(
                            "Target game asset directory for ${targetGame.displayName} is not writable."
                        )
                    }
                }
            }

            try {
                restoreSingleFile(backup, storage)
                backup.backupFilePath?.let { File(it).delete() }
                backupDao.deleteBackupByKey(backup.backupKey)
                restoredCount++
            } catch (e: ShizukuDisconnectedException) {
                throw ShizukuDisconnectedException(
                    "Shizuku disconnected while restoring backups ($restoredCount/${allBackups.size} restored). Reconnect Shizuku and retry.",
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

    suspend fun restoreAllBackups(targetStorage: AssetTargetStorage): Int =
        restoreAllBackups { targetStorage }

    suspend fun calculateTotalBackupBytes(): Long = withContext(Dispatchers.IO) {
        backupDao.getAllBackups().sumOf { entity ->
            val file = entity.backupFilePath?.let(::File)
            if (file != null && file.exists()) file.length() else 0L
        }
    }
}
