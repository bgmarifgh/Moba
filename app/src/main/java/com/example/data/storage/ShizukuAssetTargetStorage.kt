package com.example.data.storage

import android.os.ParcelFileDescriptor
import android.os.RemoteException
import com.example.core.model.GameTarget
import com.example.core.model.StorageDiagnosticReport
import com.example.core.model.StorageMode
import com.example.data.shizuku.ShizukuDisconnectedException
import com.example.data.shizuku.ShizukuServiceClient
import com.example.shizuku.IShizukuFileService
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * Shizuku UserService-backed AssetTargetStorage implementation.
 * Uses ParcelFileDescriptor pipes for large file streaming (never byte[] over Binder).
 */
class ShizukuAssetTargetStorage(
    private val shizukuClient: ShizukuServiceClient,
    private val targetGame: GameTarget = GameTarget.MOBA,
    private val verifiedRootPath: String? = null
) : AssetTargetStorage {

    private inline fun <T> withService(block: (IShizukuFileService) -> T): T {
        val service = shizukuClient.requireService()
        return try {
            block(service)
        } catch (e: RemoteException) {
            val wrapped = ShizukuDisconnectedException(
                "Shizuku connection was lost during file operation. Reconnect Shizuku to continue.",
                e
            )
            shizukuClient.onBinderFailure(wrapped)
            throw wrapped
        } catch (se: SecurityException) {
            throw se
        } catch (io: IOException) {
            throw io
        } catch (t: Throwable) {
            throw IOException(t.message ?: "Shizuku file operation failed.", t)
        }
    }

    private fun verifyRootBinding() {
        val status = shizukuClient.currentStatus()
        if (status.targetPackage.isNotBlank() && status.resolvedAssetsPath?.isNotBlank() == true) {
            if (status.targetPackage != targetGame.packageName) {
                throw SecurityException(
                    "Shizuku target drifted from ${targetGame.packageName} to ${status.targetPackage}. Aborting operation to protect game files."
                )
            }
            if (!verifiedRootPath.isNullOrBlank()) {
                val expected = verifiedRootPath.trimEnd('/')
                val actual = status.resolvedAssetsPath.trimEnd('/')
                if (expected != actual) {
                    throw SecurityException(
                        "Shizuku target path drifted from $expected to $actual. Aborting operation to protect game files."
                    )
                }
            }
        }
    }

    override fun exists(relativePath: String): Boolean = withService { service ->
        verifyRootBinding()
        service.isFile(relativePath)
    }

    override fun fileSize(relativePath: String): Long = withService { service ->
        verifyRootBinding()
        service.fileSize(relativePath)
    }

    override fun openInputStream(relativePath: String): InputStream? = withService { service ->
        verifyRootBinding()
        if (!service.isFile(relativePath)) return@withService null
        val transferId = UUID.randomUUID().toString()
        val readPfd = service.openRead(relativePath, transferId)
            ?: throw IOException("Shizuku openRead returned null descriptor for: $relativePath")
        ShizukuPipeInputStream(readPfd, transferId, service, shizukuClient)
    }

    override fun openOutputStream(relativePath: String): OutputStream = withService { service ->
        verifyRootBinding()
        val transferId = UUID.randomUUID().toString()
        val writePfd = service.openWrite(relativePath, transferId)
            ?: throw IOException("Shizuku openWrite returned null descriptor for: $relativePath")
        ShizukuPipeOutputStream(writePfd, transferId, relativePath, service, shizukuClient)
    }

    override fun deleteFile(relativePath: String): Boolean = withService { service ->
        verifyRootBinding()
        service.deleteFile(relativePath)
    }

    override fun hasWriteAccess(): Boolean {
        return try {
            shizukuClient.refreshAccessProbe(targetGame).isFullyReady
        } catch (_: Throwable) {
            false
        }
    }

    override fun runDiagnostics(): StorageDiagnosticReport {
        val status = shizukuClient.refreshAccessProbe(targetGame)
        return status.diagnosticReport ?: StorageProbeRunner.runEndToEndProbe(
            backend = StorageMode.SHIZUKU,
            storage = this,
            connectionOk = false,
            connectionDetail = status.diagnosticMessage,
            connectionErrorCode = status.lastErrorCode
        )
    }

    override fun describeRoot(): String =
        verifiedRootPath?.takeIf { it.isNotBlank() }
            ?: shizukuClient.currentStatus().resolvedAssetsPath
            ?: targetGame.fixedAssetsPath
            ?: targetGame.packageName

    override fun listEntries(relativeDir: String): List<String> = withService { service ->
        service.listEntries(relativeDir) ?: emptyList()
    }

    override fun parentDirExists(relativePath: String): Boolean = withService { service ->
        verifyRootBinding()
        val clean = relativePath.replace('\\', '/').trim('/')
        val parent = clean.substringBeforeLast('/', "")
        if (parent.isEmpty()) true else service.exists(parent)
    }

    override fun availableTargetBytes(): Long = withService { service ->
        service.availableTargetBytes()
    }

    fun verifyAccessDiagnostics(): String {
        val status = shizukuClient.refreshAccessProbe(targetGame)
        return status.diagnosticMessage
    }

    private class ShizukuPipeInputStream(
        readPfd: ParcelFileDescriptor,
        private val transferId: String,
        private val service: IShizukuFileService,
        private val shizukuClient: ShizukuServiceClient
    ) : InputStream() {
        private val delegate = ParcelFileDescriptor.AutoCloseInputStream(readPfd)
        private var closed = false

        override fun read(): Int = delegate.read()

        override fun read(b: ByteArray): Int = delegate.read(b)

        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)

        override fun close() {
            if (closed) return
            closed = true
            var streamErr: Throwable? = null
            try {
                delegate.close()
            } catch (t: Throwable) {
                streamErr = t
            }
            try {
                service.awaitTransfer(transferId)
            } catch (e: RemoteException) {
                val wrapped = ShizukuDisconnectedException(
                    "Shizuku connection dropped while reading target asset.",
                    e
                )
                shizukuClient.onBinderFailure(wrapped)
                if (streamErr == null) throw wrapped
            } catch (t: Throwable) {
                if (streamErr == null) throw IOException(t.message ?: "Shizuku read transfer failed.", t)
            }
            if (streamErr != null) throw streamErr
        }
    }

    private class ShizukuPipeOutputStream(
        writePfd: ParcelFileDescriptor,
        private val transferId: String,
        private val relativePath: String,
        private val service: IShizukuFileService,
        private val shizukuClient: ShizukuServiceClient
    ) : OutputStream() {
        private val delegate = ParcelFileDescriptor.AutoCloseOutputStream(writePfd)
        private var closed = false
        private var writeFailed = false
        private var bytesWritten = 0L

        override fun write(b: Int) {
            try {
                delegate.write(b)
                bytesWritten += 1L
            } catch (t: Throwable) {
                writeFailed = true
                throw t
            }
        }

        override fun write(b: ByteArray) {
            try {
                delegate.write(b)
                bytesWritten += b.size.toLong()
            } catch (t: Throwable) {
                writeFailed = true
                throw t
            }
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            try {
                delegate.write(b, off, len)
                bytesWritten += len.toLong()
            } catch (t: Throwable) {
                writeFailed = true
                throw t
            }
        }

        override fun flush() {
            try {
                delegate.flush()
            } catch (t: Throwable) {
                writeFailed = true
                throw t
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            var closeErr: Throwable? = null
            try {
                delegate.flush()
            } catch (t: Throwable) {
                closeErr = t
            }
            try {
                delegate.close()
            } catch (t: Throwable) {
                if (closeErr == null) closeErr = t
            }

            try {
                val remoteWritten = service.awaitTransfer(transferId)
                if (!writeFailed && remoteWritten < 0L) {
                    throw IOException(
                        "Destination file missing after Shizuku write for $relativePath (sent=$bytesWritten bytes)."
                    )
                }
                if (!writeFailed && remoteWritten != bytesWritten) {
                    throw IOException(
                        "Shizuku remote write size verification failed for $relativePath (sent=$bytesWritten, remote=$remoteWritten)."
                    )
                }
            } catch (e: RemoteException) {
                val wrapped = ShizukuDisconnectedException(
                    "Shizuku disconnected while writing target asset. Writes stopped.",
                    e
                )
                shizukuClient.onBinderFailure(wrapped)
                if (!writeFailed) throw wrapped
            } catch (io: IOException) {
                if (!writeFailed) throw io
            } catch (t: Throwable) {
                if (!writeFailed) {
                    throw IOException(t.message ?: "Shizuku write verification failed.", t)
                }
            }
            if (closeErr != null && !writeFailed) throw closeErr
        }
    }
}
