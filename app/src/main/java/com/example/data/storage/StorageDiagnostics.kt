package com.example.data.storage

import com.example.core.model.StorageCheckResult
import com.example.core.model.StorageCheckStep
import com.example.core.model.StorageDiagnosticErrorCode
import com.example.core.model.StorageDiagnosticReport
import com.example.core.model.StorageMode
import java.io.IOException
import java.util.UUID

/**
 * Custom exceptions carrying exact storage diagnostic failure classification so the UI
 * can explain what failed, whether game files were modified, and exact next steps.
 */
class ClassifiedStorageException(
    val errorCode: StorageDiagnosticErrorCode,
    message: String,
    val failedStep: String = "Storage verification",
    cause: Throwable? = null
) : IOException(message, cause)

object StorageProbeRunner {

    private const val PROBE_PREFIX = ".bgminject_diag_"

    /**
     * Executes all 8 mandatory storage verification checks against [storage] without
     * synthesizing false passes. Always deletes any temporary probe file in finally.
     */
    fun runEndToEndProbe(
        backend: StorageMode,
        storage: AssetTargetStorage,
        connectionOk: Boolean = true,
        connectionDetail: String = "Backend connected and authorized.",
        connectionErrorCode: StorageDiagnosticErrorCode? = null,
        directoryExistsCheck: () -> Boolean = { true }
    ): StorageDiagnosticReport {
        val steps = mutableListOf<StorageCheckResult>()

        if (!connectionOk) {
            steps.add(StorageCheckResult(StorageCheckStep.CONNECTION, false, connectionDetail))
            steps.add(StorageCheckResult(StorageCheckStep.DIRECTORY_EXISTS, false, "Skipped — backend not connected."))
            steps.add(StorageCheckResult(StorageCheckStep.DIRECTORY_LISTABLE, false, "Skipped — backend not connected."))
            steps.add(StorageCheckResult(StorageCheckStep.READ_ACCESS, false, "Skipped — backend not connected."))
            steps.add(StorageCheckResult(StorageCheckStep.WRITE_TEST, false, "Skipped — backend not connected."))
            steps.add(StorageCheckResult(StorageCheckStep.READ_BACK_VERIFY, false, "Skipped — backend not connected."))
            steps.add(StorageCheckResult(StorageCheckStep.DELETE_TEST, false, "Skipped — backend not connected."))
            steps.add(StorageCheckResult(StorageCheckStep.STORAGE_SPACE, false, "Skipped — backend not connected."))
            return StorageDiagnosticReport(
                backend = backend,
                steps = steps,
                availableBytes = -1L,
                errorCode = connectionErrorCode ?: defaultConnectionError(backend),
                summary = connectionDetail
            )
        }

        steps.add(StorageCheckResult(StorageCheckStep.CONNECTION, true, connectionDetail))

        val dirExists = runCatching { directoryExistsCheck() }.getOrDefault(false)
        if (!dirExists) {
            val missingMsg = "Target game directory missing: ${storage.describeRoot()}"
            steps.add(StorageCheckResult(StorageCheckStep.DIRECTORY_EXISTS, false, missingMsg))
            steps.add(StorageCheckResult(StorageCheckStep.DIRECTORY_LISTABLE, false, "Directory does not exist."))
            steps.add(StorageCheckResult(StorageCheckStep.READ_ACCESS, false, "Directory does not exist."))
            steps.add(StorageCheckResult(StorageCheckStep.WRITE_TEST, false, "Directory does not exist."))
            steps.add(StorageCheckResult(StorageCheckStep.READ_BACK_VERIFY, false, "Directory does not exist."))
            steps.add(StorageCheckResult(StorageCheckStep.DELETE_TEST, false, "Directory does not exist."))
            val avail = runCatching { storage.availableTargetBytes() }.getOrDefault(-1L)
            steps.add(
                StorageCheckResult(
                    StorageCheckStep.STORAGE_SPACE,
                    avail >= 0L,
                    if (avail >= 0L) "${avail / (1024 * 1024)} MB available" else "Unavailable"
                )
            )
            return StorageDiagnosticReport(
                backend = backend,
                steps = steps,
                availableBytes = avail,
                errorCode = StorageDiagnosticErrorCode.GAME_DIRECTORY_MISSING,
                summary = missingMsg
            )
        }
        steps.add(StorageCheckResult(StorageCheckStep.DIRECTORY_EXISTS, true, "Directory exists."))

        var entries: List<String> = emptyList()
        val listError = runCatching {
            entries = storage.listEntries("")
        }.exceptionOrNull()
        val listable = listError == null
        steps.add(
            StorageCheckResult(
                StorageCheckStep.DIRECTORY_LISTABLE,
                listable,
                if (listError == null) "Listed ${entries.size} entries." else "Listing failed: ${listError.message}"
            )
        )

        var existingSampleReadable = false
        val sampleName = entries.firstOrNull { !it.endsWith("/") && !it.startsWith(PROBE_PREFIX) }
        if (sampleName != null) {
            existingSampleReadable = runCatching {
                storage.openInputStream(sampleName)?.use { stream ->
                    val buf = ByteArray(16)
                    stream.read(buf) >= 0
                } ?: false
            }.getOrDefault(false)
        }

        val probeName = "$PROBE_PREFIX${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val probePayload = "bgminject-diag-${System.nanoTime()}".toByteArray(Charsets.UTF_8)

        var writePassed = false
        var readBackPassed = false
        var deletePassed = false
        var writeDetail = "Not run"
        var readBackDetail = "Skipped because write test failed."
        var deleteDetail = "Skipped because write test failed."
        var failureCode: StorageDiagnosticErrorCode? = if (!listable) StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE else null

        try {
            val writeErr = runCatching {
                storage.openOutputStream(probeName).use { out ->
                    out.write(probePayload)
                    out.flush()
                }
            }.exceptionOrNull()

            if (writeErr == null) {
                writePassed = true
                writeDetail = "Created temporary probe file (${probePayload.size} bytes)."
            } else {
                writePassed = false
                writeDetail = writeErr.message ?: "File creation/write was blocked."
                failureCode = if (existingSampleReadable || listable) {
                    StorageDiagnosticErrorCode.FILE_CREATION_BLOCKED
                } else {
                    StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE
                }
            }

            if (writePassed) {
                val readResult = runCatching {
                    storage.openInputStream(probeName)?.use { it.readBytes() }
                }
                val readBytes = readResult.getOrNull()
                if (readBytes != null && readBytes.contentEquals(probePayload)) {
                    readBackPassed = true
                    readBackDetail = "Read-back matched written payload exactly."
                } else {
                    readBackPassed = false
                    readBackDetail = readResult.exceptionOrNull()?.message
                        ?: "Read-back content did not match written probe payload."
                    failureCode = failureCode ?: StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE
                }

                val deleteRes = runCatching {
                    val deleted = storage.deleteFile(probeName)
                    val stillThere = runCatching { storage.exists(probeName) }.getOrDefault(false)
                    deleted && !stillThere
                }
                if (deleteRes.getOrDefault(false)) {
                    deletePassed = true
                    deleteDetail = "Temporary probe deleted cleanly."
                } else {
                    deletePassed = false
                    deleteDetail = deleteRes.exceptionOrNull()?.message
                        ?: "Temporary probe deletion was blocked by target storage."
                    failureCode = failureCode ?: StorageDiagnosticErrorCode.FILE_DELETION_BLOCKED
                }
            }
        } finally {
            runCatching {
                if (storage.exists(probeName)) {
                    storage.deleteFile(probeName)
                }
            }
        }

        val readAccessOk = existingSampleReadable || readBackPassed
        val readAccessDetail = when {
            existingSampleReadable && readBackPassed -> "Read verified on existing & probe files."
            readBackPassed -> "Read access verified via probe file."
            existingSampleReadable -> "Existing file readable, but probe write/read-back failed."
            else -> "Unable to read from target directory."
        }

        steps.add(StorageCheckResult(StorageCheckStep.READ_ACCESS, readAccessOk, readAccessDetail))
        steps.add(StorageCheckResult(StorageCheckStep.WRITE_TEST, writePassed, writeDetail))
        steps.add(StorageCheckResult(StorageCheckStep.READ_BACK_VERIFY, readBackPassed, readBackDetail))
        steps.add(StorageCheckResult(StorageCheckStep.DELETE_TEST, deletePassed, deleteDetail))

        val avail = runCatching { storage.availableTargetBytes() }.getOrDefault(-1L)
        val spaceOk = avail > 0L
        steps.add(
            StorageCheckResult(
                StorageCheckStep.STORAGE_SPACE,
                spaceOk,
                if (avail >= 0L) "${avail / (1024 * 1024)} MB free" else "Target free space could not be queried"
            )
        )

        val allOk = steps.all { it.passed }
        val summary = when {
            allOk -> "All 8 storage verification checks passed (${avail / (1024 * 1024)} MB free)."
            !writePassed -> "Target directory is not writable: $writeDetail"
            !readBackPassed -> "Read-back verification failed: $readBackDetail"
            !deletePassed -> "File deletion blocked: $deleteDetail"
            !listable -> "Directory listing blocked."
            else -> "Target storage verification incomplete."
        }

        return StorageDiagnosticReport(
            backend = backend,
            steps = steps,
            availableBytes = avail,
            errorCode = if (allOk) null else (failureCode ?: StorageDiagnosticErrorCode.DIRECTORY_READABLE_NOT_WRITABLE),
            summary = summary
        )
    }

    private fun defaultConnectionError(backend: StorageMode): StorageDiagnosticErrorCode = when (backend) {
        StorageMode.SHIZUKU -> StorageDiagnosticErrorCode.SHIZUKU_USERSERVICE_FAILED
        StorageMode.LOCAL_ADB -> StorageDiagnosticErrorCode.ADB_CONNECTION_FAILED
        StorageMode.SAF -> StorageDiagnosticErrorCode.SAF_PERMISSION_REQUIRED
    }
}
