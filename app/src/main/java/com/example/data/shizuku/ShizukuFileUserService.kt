package com.example.data.shizuku

import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.annotation.Keep
import com.example.shizuku.IShizukuFileService
import java.io.File
import kotlin.system.exitProcess

@Keep
class ShizukuFileUserService internal constructor(
    private val engine: ShizukuSafeFileEngine
) : IShizukuFileService.Stub() {

    /**
     * Public zero-argument constructor required by Shizuku's UserService loader.
     */
    @Keep
    constructor() : this(ShizukuSafeFileEngine(File(DEFAULT_TARGET_ASSETS_DIR)))

    companion object {
        const val DEFAULT_TARGET_ASSETS_DIR = ShizukuSafeFileEngine.DEFAULT_TARGET_ASSETS_DIR
        const val KEY_EXISTS = ShizukuSafeFileEngine.KEY_EXISTS
        const val KEY_LISTABLE = ShizukuSafeFileEngine.KEY_LISTABLE
        const val KEY_READABLE = ShizukuSafeFileEngine.KEY_READABLE
        const val KEY_WRITABLE = ShizukuSafeFileEngine.KEY_WRITABLE
        const val KEY_READBACK_VERIFIED = ShizukuSafeFileEngine.KEY_READBACK_VERIFIED
        const val KEY_DELETE_VERIFIED = ShizukuSafeFileEngine.KEY_DELETE_VERIFIED
        const val KEY_AVAILABLE_BYTES = ShizukuSafeFileEngine.KEY_AVAILABLE_BYTES
        const val KEY_UID = ShizukuSafeFileEngine.KEY_UID
        const val KEY_DIAGNOSTIC = ShizukuSafeFileEngine.KEY_DIAGNOSTIC

        const val KEY_PROCESS_STATUS = ShizukuSafeFileEngine.KEY_PROCESS_STATUS
        const val KEY_PROCESS_DETAIL = ShizukuSafeFileEngine.KEY_PROCESS_DETAIL
        const val STATUS_NOT_RUNNING = ShizukuSafeFileEngine.STATUS_NOT_RUNNING
        const val STATUS_RUNNING = ShizukuSafeFileEngine.STATUS_RUNNING
        const val STATUS_UNCERTAIN = ShizukuSafeFileEngine.STATUS_UNCERTAIN
    }

    override fun destroy() {
        engine.shutdown()
        exitProcess(0)
    }

    override fun verifyTargetAccess(): Bundle = engine.verifyTargetAccessBundle()

    override fun exists(relativePath: String): Boolean = engine.exists(relativePath)

    override fun isFile(relativePath: String): Boolean = engine.isFile(relativePath)

    override fun fileSize(relativePath: String): Long = engine.fileSize(relativePath)

    override fun listEntries(relativeDir: String): List<String> = engine.listEntries(relativeDir)

    override fun openRead(relativePath: String, transferId: String): ParcelFileDescriptor =
        engine.openRead(relativePath, transferId)

    override fun openWrite(relativePath: String, transferId: String): ParcelFileDescriptor =
        engine.openWrite(relativePath, transferId)

    override fun awaitTransfer(transferId: String): Long = engine.awaitTransfer(transferId)

    override fun deleteFile(relativePath: String): Boolean = engine.deleteFile(relativePath)

    override fun availableTargetBytes(): Long = engine.availableTargetBytes()

    override fun checkPackageRunning(packageName: String): Bundle =
        engine.checkPackageRunning(packageName)
}
