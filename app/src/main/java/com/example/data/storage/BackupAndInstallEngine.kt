package com.example.data.storage

import com.example.core.model.FileFailureDetail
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

data class InstallExecutionReport(
    val expectedCount: Int,
    val copiedCount: Int,
    val verifiedCount: Int,
    val skippedCount: Int,
    val failedCount: Int,
    val totalInstalledBytes: Long,
    val detectedFolders: Set<String>,
    val backedUpCount: Int = 0,
    val newlyInstalledCount: Int = 0,
    val retriedCount: Int = 0,
    val failedFiles: List<FileFailureDetail> = emptyList(),
    val extractionMs: Long = 0L,
    val backupMs: Long = 0L,
    val copyMs: Long = 0L,
    val verificationMs: Long = 0L
) {
    val fileCount: Int get() = verifiedCount
    val isFullyVerified: Boolean
        get() = expectedCount > 0 &&
            copiedCount == expectedCount &&
            verifiedCount == expectedCount &&
            failedCount == 0 &&
            failedFiles.isEmpty()
}

data class RollbackReport(
    val restoredCount: Int,
    val failedPaths: List<String>,
    val connectionLost: Boolean
)

class InsufficientStorageException(message: String) : IOException(message)

class PartialInjectionException(
    message: String,
    val expectedCount: Int,
    val copiedCount: Int,
    val verifiedCount: Int,
    val failedFiles: List<FileFailureDetail>,
    cause: Throwable? = null
) : IOException(message, cause)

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
        private const val MAX_SINGLE_FILE_ATTEMPTS = 3
        private val RETRY_BACKOFFS_MS = longArrayOf(150L, 300L)
    }

    /**
     * Preserves original package + directory structure and filename for new backups.
     * Existing legacy `<sha256>.bak` records remain fully supported via `backup.backupFilePath`.
     */
    internal fun backupStorageFileFor(targetPackage: String, relativePath: String): File {
        val safePkg = targetPackage.trim().replace(Regex("[^a-zA-Z0-9._-]"), "_")
        if (safePkg.isBlank() || safePkg == "." || safePkg == "..") {
            throw SecurityException("Invalid backup package segment: $targetPackage")
        }
        val cleanRel = relativePath.replace('\\', '/').trimStart('/')
        if (cleanRel.isBlank() || cleanRel.contains('\u0000')) {
            throw SecurityException("Invalid backup relative path: $relativePath")
        }
        val segments = cleanRel.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            throw SecurityException("Blocked unsafe backup path traversal: $relativePath")
        }
        val baseCanonical = backupRootDir.canonicalFile
        val basePrefix = baseCanonical.path.let {
            if (it.endsWith(File.separator)) it else it + File.separator
        }
        val resolved = File(File(baseCanonical, safePkg), segments.joinToString(File.separator)).canonicalFile
        if (!resolved.path.startsWith(basePrefix)) {
            throw SecurityException("Backup destination escapes backup root: $relativePath")
        }
        return resolved
    }

    private fun isBackupRecordValid(backup: BackupFileEntity): Boolean {
        if (backup.wasNewlyAdded) return true
        val path = backup.backupFilePath?.takeIf { it.isNotBlank() } ?: return false
        val file = File(path)
        if (!file.exists() || !file.isFile || !file.canRead()) return false
        if (backup.originalSizeBytes >= 0L && file.length() != backup.originalSizeBytes) return false
        val expectedSha = backup.originalSha256?.trim()?.lowercase()
        if (!expectedSha.isNullOrBlank() && expectedSha.length == 64) {
            val actualSha = runCatching { ChecksumVerifier.computeSha256(file) }.getOrNull() ?: return false
            if (actualSha != expectedSha) return false
        }
        return true
    }

    private fun assertTargetRootMatchesGame(
        targetStorage: AssetTargetStorage,
        targetGame: GameTarget,
        verifiedAssetsPath: String
    ) {
        val currentDesc = targetStorage.describeRoot().trim().trimEnd('/')
        val expectedPath = verifiedAssetsPath.trim().trimEnd('/')
        if (expectedPath.isNotBlank() && currentDesc.isNotBlank() && currentDesc != expectedPath) {
            // Allow SAF document IDs vs full display path if the storage isn't reporting another game's package
            val otherGame = GameTarget.entries.firstOrNull { it != targetGame }
            if (otherGame != null && currentDesc.contains(otherGame.packageName, ignoreCase = true)) {
                throw SecurityException(
                    "Target root mismatch: expected ${targetGame.packageName} but storage resolved to ${otherGame.packageName}."
                )
            }
        }
        val otherGame = GameTarget.entries.firstOrNull { it != targetGame }
        if (otherGame != null && currentDesc.contains(otherGame.packageName, ignoreCase = true)) {
            throw SecurityException(
                "Target root mismatch: expected ${targetGame.packageName} but got ${currentDesc}."
            )
        }
    }

    private fun ensureParentDirForAsset(targetStorage: AssetTargetStorage, relativePath: String) {
        val clean = relativePath.replace('\\', '/').trim('/')
        val parentRel = clean.substringBeforeLast('/', "")
        if (parentRel.isNotEmpty()) {
            targetStorage.ensureDirectory(parentRel)
        }
    }

    private fun copyTempAssetToTarget(
        targetStorage: AssetTargetStorage,
        asset: ExtractedTempAsset
    ): Long {
        if (!asset.tempFile.exists() || !asset.tempFile.canRead() || asset.tempFile.length() != asset.sizeBytes) {
            throw IOException("Extracted temp file missing or corrupted before copy (${asset.relativePath}).")
        }
        ensureParentDirForAsset(targetStorage, asset.relativePath)
        var fileBytes = 0L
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
        if (fileBytes != asset.sizeBytes) {
            throw IOException(
                "Copy size mismatch (expected ${asset.sizeBytes} bytes, wrote $fileBytes bytes) for ${asset.relativePath}"
            )
        }
        return fileBytes
    }

    private fun verifyCopiedDestinationFile(
        targetStorage: AssetTargetStorage,
        relativePath: String,
        expectedBytes: Long,
        expectedSha256: String
    ): String? {
        if (!targetStorage.exists(relativePath)) {
            val parentOk = runCatching { targetStorage.parentDirExists(relativePath) }.getOrDefault(false)
            val rootDesc = runCatching { targetStorage.describeRoot() }.getOrDefault("")
            val fullDisplay = if (rootDesc.isNotBlank()) "${rootDesc.trimEnd('/')}/$relativePath" else relativePath
            return "Destination file missing after copy (parent dir exists: $parentOk, target: $fullDisplay)."
        }
        val actualSize = targetStorage.fileSize(relativePath)
        if (actualSize < 0L) {
            return "Unable to verify destination file size (stat returned $actualSize)."
        }
        if (actualSize != expectedBytes) {
            return "Size mismatch (expected $expectedBytes bytes, found $actualSize bytes)."
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var readBytes = 0L
        val readOk = targetStorage.openInputStream(relativePath)?.use { input ->
            val buf = ByteArray(IO_BUFFER_SIZE)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
                readBytes += read
            }
            true
        } ?: false
        if (!readOk) {
            return "Could not read back destination file for verification."
        }
        if (readBytes != expectedBytes) {
            return "Read-back byte count mismatch (expected $expectedBytes, read $readBytes)."
        }
        if (expectedSha256.length == 64) {
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (actualSha != expectedSha256.lowercase()) {
                return "SHA-256 mismatch (expected ${expectedSha256.take(12)}…, got ${actualSha.take(12)}…)."
            }
        }
        return null
    }

    /**
     * Streams ZIP contents into an isolated temporary directory, backs up affected originals scoped
     * to [targetGame] preserving directory structure and filenames, copies every extracted file,
     * reads back and verifies existence, exact size, and SHA-256 checksum on EVERY file, and
     * always cleans temporary files in `finally`.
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
        onPhaseChange: (backingUp: Boolean, currentFile: Int, totalFiles: Int, detail: String) -> Unit,
        onVerifyProgress: ((verified: Int, total: Int, detail: String) -> Unit)? = null
    ): InstallExecutionReport = withContext(Dispatchers.IO) {
        assertTargetRootMatchesGame(targetStorage, targetGame, verifiedAssetsPath)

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
        val writtenAssets = LinkedHashMap<String, ExtractedTempAsset>()
        val sessionOriginalExisted = HashMap<String, Boolean>()
        val installedMappings = mutableListOf<InstalledSkinFileEntity>()
        val failedFiles = mutableListOf<FileFailureDetail>()
        var copiedCount = 0
        var verifiedCount = 0
        var backedUpCount = 0
        var newlyInstalledCount = 0
        var retriedCount = 0
        var skippedCount = validation.skippedCount
        var failedCount = 0
        var totalWritten = 0L
        var extractionMs = 0L
        var backupMs = 0L
        var copyMs = 0L
        var verificationMs = 0L

        try {
            // Phase 1: Stream-extract archive cleanly to isolated temp directory with SHA-256 capture
            val extractStart = System.nanoTime()
            val tempExtraction = ZipPackageValidator.extractToTempDirectory(
                zipFile = zipFile,
                validation = validation,
                tempRootDir = sessionTempDir
            )
            extractionMs = (System.nanoTime() - extractStart) / 1_000_000L
            skippedCount = maxOf(validation.skippedCount, tempExtraction.skippedCount)

            val extractedFiles = tempExtraction.files
            if (extractedFiles.isEmpty()) {
                throw ZipValidationException("Skin package archive contained zero extractable files.")
            }
            if (extractedFiles.size != validation.entries.size) {
                throw ZipValidationException(
                    "Archive extraction mismatch: expected ${validation.entries.size} files, extracted ${extractedFiles.size}."
                )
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

            // Phase 2: Verified backup of original files preserving directory structure & filenames
            if (autoBackup) {
                val backupStart = System.nanoTime()
                assertTargetRootMatchesGame(targetStorage, targetGame, verifiedAssetsPath)
                onPhaseChange(true, 0, totalFiles, "Inspecting original files for backup…")
                for ((index, asset) in extractedFiles.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val backupKey = BackupFileEntity.buildKey(targetGame.packageName, asset.relativePath)
                    val existingBackup = backupDao.getBackupByKey(backupKey)
                    if (existingBackup != null) {
                        if (isBackupRecordValid(existingBackup)) {
                            // Never overwrite an already-valid original backup
                            sessionOriginalExisted[asset.relativePath] = !existingBackup.wasNewlyAdded
                            if (existingBackup.wasNewlyAdded) {
                                newlyInstalledCount++
                            }
                            backedUpCount++
                            if (index % 10 == 0 || index == totalFiles - 1) {
                                onPhaseChange(true, index + 1, totalFiles, "Verified existing backup ${index + 1}/$totalFiles")
                            }
                            continue
                        }
                    }

                    val existsInGame = targetStorage.exists(asset.relativePath)
                    sessionOriginalExisted[asset.relativePath] = existsInGame
                    if (existsInGame) {
                        val expectedOrigSize = targetStorage.fileSize(asset.relativePath)
                        if (expectedOrigSize < 0L) {
                            throw IOException("Backup failed: cannot determine original file size for ${asset.relativePath}")
                        }
                        val backupDest = backupStorageFileFor(targetGame.packageName, asset.relativePath)
                        val backupParent = backupDest.parentFile
                            ?: throw IOException("Backup failed: missing backup parent directory for ${asset.relativePath}")
                        if (!backupParent.exists() && !backupParent.mkdirs()) {
                            throw IOException("Backup failed: could not create backup directory ${backupParent.path}")
                        }

                        // Write to a sibling temp file first so a valid backup is never overwritten by an incomplete write
                        val tempBackup = File(backupParent, ".${backupDest.name}.${UUID.randomUUID().toString().take(8)}.tmp")
                        val digest = MessageDigest.getInstance("SHA-256")
                        var copiedBytes = 0L
                        try {
                            targetStorage.openInputStream(asset.relativePath)?.use { input ->
                                FileOutputStream(tempBackup, false).use { out ->
                                    val buf = ByteArray(IO_BUFFER_SIZE)
                                    while (true) {
                                        val read = input.read(buf)
                                        if (read <= 0) break
                                        out.write(buf, 0, read)
                                        digest.update(buf, 0, read)
                                        copiedBytes += read
                                    }
                                    out.flush()
                                    out.fd.sync()
                                }
                            } ?: throw IOException("Could not read original file for backup: ${asset.relativePath}")

                            val capturedSha = digest.digest().joinToString("") { "%02x".format(it) }
                            if (!tempBackup.exists() || !tempBackup.canRead() || tempBackup.length() != copiedBytes) {
                                throw IOException("Backup verification failed (size/readability) for ${asset.relativePath}")
                            }
                            if (copiedBytes != expectedOrigSize) {
                                throw IOException(
                                    "Backup incomplete for ${asset.relativePath} (expected $expectedOrigSize bytes, backed up $copiedBytes bytes)"
                                )
                            }
                            val verifySha = ChecksumVerifier.computeSha256(tempBackup)
                            if (verifySha != capturedSha) {
                                throw IOException("Backup checksum verification failed for ${asset.relativePath}")
                            }

                            // Only promote temp backup once fully verified; never destroy an existing valid backup
                            if (backupDest.exists() && existingBackup != null && isBackupRecordValid(existingBackup)) {
                                tempBackup.delete()
                            } else {
                                if (backupDest.exists() && !backupDest.delete()) {
                                    throw IOException("Could not replace invalid backup file for ${asset.relativePath}")
                                }
                                if (!tempBackup.renameTo(backupDest)) {
                                    tempBackup.copyTo(backupDest, overwrite = true)
                                    tempBackup.delete()
                                }
                            }

                            if (!backupDest.exists() || !backupDest.canRead() || backupDest.length() != copiedBytes) {
                                throw IOException("Final backup confirmation failed for ${asset.relativePath}")
                            }

                            if (existingBackup != null) {
                                backupDao.deleteBackupByKey(backupKey)
                            }
                            backupDao.insertIfAbsent(
                                BackupFileEntity(
                                    backupKey = backupKey,
                                    targetPackage = targetGame.packageName,
                                    relativePath = asset.relativePath,
                                    backupFilePath = backupDest.absolutePath,
                                    originalSizeBytes = copiedBytes,
                                    originalSha256 = capturedSha,
                                    wasNewlyAdded = false,
                                    backedUpAtMillis = System.currentTimeMillis()
                                )
                            )
                            backedUpCount++
                        } catch (t: Throwable) {
                            runCatching { if (tempBackup.exists()) tempBackup.delete() }
                            throw t
                        }
                    } else {
                        if (existingBackup != null) {
                            backupDao.deleteBackupByKey(backupKey)
                        }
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
                        backedUpCount++
                        newlyInstalledCount++
                    }

                    if (index % 10 == 0 || index == totalFiles - 1) {
                        onPhaseChange(true, index + 1, totalFiles, "Backed up & verified ${index + 1}/$totalFiles files")
                    }
                }
                backupMs = (System.nanoTime() - backupStart) / 1_000_000L
            } else {
                for (asset in extractedFiles) {
                    currentCoroutineContext().ensureActive()
                    val existsInGame = targetStorage.exists(asset.relativePath)
                    sessionOriginalExisted[asset.relativePath] = existsInGame
                    if (!existsInGame) newlyInstalledCount++
                }
            }

            // Phase 3: Copy EVERY extracted file preserving relative paths into targetStorage
            // (creating missing parent directories automatically; never skipping absent destination files).
            try {
                val copyStart = System.nanoTime()
                assertTargetRootMatchesGame(targetStorage, targetGame, verifiedAssetsPath)
                for (asset in extractedFiles) {
                    currentCoroutineContext().ensureActive()
                    var fileBytes = -1L
                    var lastCopyErr: Throwable? = null
                    for (attempt in 1..MAX_SINGLE_FILE_ATTEMPTS) {
                        currentCoroutineContext().ensureActive()
                        try {
                            writtenAssets[asset.relativePath] = asset
                            fileBytes = copyTempAssetToTarget(targetStorage, asset)
                            lastCopyErr = null
                            break
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (de: ShizukuDisconnectedException) {
                            lastCopyErr = de
                            throw de
                        } catch (se: SecurityException) {
                            lastCopyErr = se
                            throw se
                        } catch (copyErr: Throwable) {
                            lastCopyErr = copyErr
                            if (attempt < MAX_SINGLE_FILE_ATTEMPTS) {
                                retriedCount++
                                onPhaseChange(
                                    false,
                                    copiedCount,
                                    totalFiles,
                                    "Retrying ${asset.relativePath} (${attempt + 1}/$MAX_SINGLE_FILE_ATTEMPTS)…"
                                )
                                delay(RETRY_BACKOFFS_MS[(attempt - 1).coerceAtMost(RETRY_BACKOFFS_MS.lastIndex)])
                            }
                        }
                    }

                    if (lastCopyErr != null || fileBytes != asset.sizeBytes) {
                        val reason = lastCopyErr?.message
                            ?: "Copy size mismatch (expected ${asset.sizeBytes}, wrote $fileBytes)"
                        failedFiles.add(FileFailureDetail(asset.relativePath, reason))
                        failedCount++
                        throw (lastCopyErr ?: IOException("$reason for ${asset.relativePath}"))
                    }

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
                        "Copying ${asset.relativePath} ($copiedCount/$totalFiles)"
                    )
                }
                copyMs = (System.nanoTime() - copyStart) / 1_000_000L

                // Phase 4: Read-back verification of EVERY copied file (existence, exact size, SHA-256)
                // with safe single-file retry before declaring failure and rolling back.
                val verifyStart = System.nanoTime()
                assertTargetRootMatchesGame(targetStorage, targetGame, verifiedAssetsPath)
                onVerifyProgress?.invoke(0, totalFiles, "Verifying $totalFiles injected files…")
                for ((index, asset) in extractedFiles.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val expectedSha = asset.sha256.ifBlank {
                        runCatching { ChecksumVerifier.computeSha256(asset.tempFile) }.getOrDefault("")
                    }
                    var failureReason: String? = null
                    for (attempt in 1..MAX_SINGLE_FILE_ATTEMPTS) {
                        currentCoroutineContext().ensureActive()
                        failureReason = try {
                            verifyCopiedDestinationFile(
                                targetStorage = targetStorage,
                                relativePath = asset.relativePath,
                                expectedBytes = asset.sizeBytes,
                                expectedSha256 = expectedSha
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: ShizukuDisconnectedException) {
                            failedFiles.add(FileFailureDetail(asset.relativePath, e.message ?: "Shizuku disconnected during verification"))
                            failedCount++
                            throw e
                        } catch (se: SecurityException) {
                            failedFiles.add(FileFailureDetail(asset.relativePath, se.message ?: "Security check blocked verification"))
                            failedCount++
                            throw se
                        } catch (t: Throwable) {
                            t.message ?: "Verification threw unexpected error"
                        }

                        if (failureReason == null) {
                            break
                        }
                        if (attempt < MAX_SINGLE_FILE_ATTEMPTS) {
                            retriedCount++
                            onVerifyProgress?.invoke(
                                index,
                                totalFiles,
                                "Retrying missing/failed file ${asset.relativePath} (${attempt + 1}/$MAX_SINGLE_FILE_ATTEMPTS)…"
                            )
                            delay(RETRY_BACKOFFS_MS[(attempt - 1).coerceAtMost(RETRY_BACKOFFS_MS.lastIndex)])
                            try {
                                copyTempAssetToTarget(targetStorage, asset)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: ShizukuDisconnectedException) {
                                failedFiles.add(FileFailureDetail(asset.relativePath, e.message ?: "Shizuku disconnected during retry"))
                                failedCount++
                                throw e
                            } catch (se: SecurityException) {
                                failedFiles.add(FileFailureDetail(asset.relativePath, se.message ?: "Security check blocked retry"))
                                failedCount++
                                throw se
                            } catch (retryErr: Throwable) {
                                failureReason = retryErr.message ?: failureReason
                            }
                        }
                    }

                    if (failureReason != null) {
                        failedFiles.add(FileFailureDetail(asset.relativePath, failureReason))
                        failedCount++
                    } else {
                        verifiedCount++
                    }
                    onVerifyProgress?.invoke(
                        index + 1,
                        totalFiles,
                        "Verified $verifiedCount/$totalFiles files"
                    )
                }
                verificationMs = (System.nanoTime() - verifyStart) / 1_000_000L

                if (verifiedCount != totalFiles || failedCount > 0 || failedFiles.isNotEmpty()) {
                    val sample = failedFiles.take(3).joinToString("; ") { "${it.relativePath}: ${it.reason}" }
                    throw PartialInjectionException(
                        message = "Verification incomplete: $verifiedCount/$totalFiles verified, ${failedFiles.size} failed. $sample",
                        expectedCount = totalFiles,
                        copiedCount = copiedCount,
                        verifiedCount = verifiedCount,
                        failedFiles = failedFiles.toList()
                    )
                }
            } catch (t: Throwable) {
                val rollback = rollbackFiles(
                    relativePaths = writtenAssets.keys.toList(),
                    targetPackage = targetGame.packageName,
                    targetStorage = targetStorage,
                    sessionOriginalExisted = sessionOriginalExisted
                )
                if (t is CancellationException) throw t
                val countsSummary = "(verified=$verifiedCount/${extractedFiles.size}, copied=$copiedCount, skipped=$skippedCount, failed=$failedCount)"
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
                if (t is PartialInjectionException) {
                    throw t
                }
                throw t
            }

            if (verifiedCount == 0 || verifiedCount != extractedFiles.size || failedCount > 0) {
                throw PartialInjectionException(
                    message = "Injection incomplete (verified=$verifiedCount/${extractedFiles.size}, copied=$copiedCount, skipped=$skippedCount, failed=$failedCount).",
                    expectedCount = extractedFiles.size,
                    copiedCount = copiedCount,
                    verifiedCount = verifiedCount,
                    failedFiles = failedFiles.toList()
                )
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
                    fileCount = verifiedCount,
                    totalInstalledBytes = totalWritten,
                    includedFolders = validation.detectedFolders.sorted().joinToString(",")
                )
            )

            InstallExecutionReport(
                expectedCount = extractedFiles.size,
                copiedCount = copiedCount,
                verifiedCount = verifiedCount,
                skippedCount = skippedCount,
                failedCount = failedCount,
                totalInstalledBytes = totalWritten,
                detectedFolders = validation.detectedFolders,
                backedUpCount = backedUpCount,
                newlyInstalledCount = newlyInstalledCount,
                retriedCount = retriedCount,
                failedFiles = emptyList(),
                extractionMs = extractionMs,
                backupMs = backupMs,
                copyMs = copyMs,
                verificationMs = verificationMs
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
        targetStorage: AssetTargetStorage,
        sessionOriginalExisted: Map<String, Boolean> = emptyMap()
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
                val backup = backupDao.getBackupByPath(relPath, targetPackage)
                if (backup != null) {
                    restoreSingleFile(backup, targetStorage)
                    restoredCount++
                } else if (sessionOriginalExisted[relPath] == false) {
                    // Newly installed file without a DB backup record (e.g. autoBackup disabled): remove it cleanly.
                    if (!targetStorage.deleteFile(relPath) || targetStorage.exists(relPath)) {
                        failedPaths.add(relPath)
                    } else {
                        restoredCount++
                    }
                } else {
                    failedPaths.add(relPath)
                }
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
            if (targetStorage.exists(backup.relativePath)) {
                throw IOException("Added asset still exists after restore delete: ${backup.relativePath}")
            }
        } else {
            val backupPath = backup.backupFilePath?.takeIf { it.isNotBlank() }
                ?: throw IOException("Backup file path missing in database for ${backup.relativePath}")
            val backupFile = File(backupPath)
            if (!backupFile.exists() || !backupFile.isFile || !backupFile.canRead()) {
                throw IOException("Backup archive missing or unreadable for ${backup.relativePath}")
            }
            val expectedSize = if (backup.originalSizeBytes >= 0L) backup.originalSizeBytes else backupFile.length()
            if (backupFile.length() != expectedSize) {
                throw IOException(
                    "Backup file size mismatch for ${backup.relativePath} (expected $expectedSize, found ${backupFile.length()})"
                )
            }
            val expectedSha = backup.originalSha256?.trim()?.lowercase().orEmpty()
            if (expectedSha.length == 64 && ChecksumVerifier.computeSha256(backupFile) != expectedSha) {
                throw IOException("Backup archive failed SHA-256 verification for ${backup.relativePath}")
            }

            var writtenBytes = 0L
            FileInputStream(backupFile).buffered(IO_BUFFER_SIZE).use { input ->
                targetStorage.openOutputStream(backup.relativePath).use { out ->
                    val buf = ByteArray(IO_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        writtenBytes += read
                    }
                    out.flush()
                }
            }
            if (writtenBytes != expectedSize) {
                throw IOException("Restore write size mismatch for ${backup.relativePath} (expected $expectedSize, wrote $writtenBytes)")
            }

            val verifyError = verifyCopiedDestinationFile(
                targetStorage = targetStorage,
                relativePath = backup.relativePath,
                expectedBytes = expectedSize,
                expectedSha256 = expectedSha
            )
            if (verifyError != null) {
                throw IOException("Restore verification failed for ${backup.relativePath}: $verifyError")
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
