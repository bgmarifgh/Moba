package com.example.data.adb

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class AdbStatResult(
    val mode: Int,
    val size: Long,
    val mtime: Long
) {
    val exists: Boolean get() = mode != 0
    val isRegularFile: Boolean get() = (mode and S_IFMT) == S_IFREG
    val isDirectory: Boolean get() = (mode and S_IFMT) == S_IFDIR
    val isSymbolicLink: Boolean get() = (mode and S_IFMT) == S_IFLNK

    companion object {
        const val S_IFMT = 0xF000
        const val S_IFDIR = 0x4000
        const val S_IFREG = 0x8000
        const val S_IFLNK = 0xA000
    }
}

data class AdbDirEntry(
    val name: String,
    val mode: Int,
    val size: Long,
    val mtime: Long
) {
    val isDirectory: Boolean get() = (mode and AdbStatResult.S_IFMT) == AdbStatResult.S_IFDIR
    val isSymbolicLink: Boolean get() = (mode and AdbStatResult.S_IFMT) == AdbStatResult.S_IFLNK
}

/**
 * Binary ADB `sync:` protocol client supporting streaming STAT, LIST, RECV, and SEND
 * without buffering full files in memory or passing arbitrary filenames through shell commands.
 */
class AdbSyncSession(
    private val input: InputStream,
    private val output: OutputStream,
    private val closeHandle: Closeable
) : Closeable {

    companion object {
        const val MAX_SYNC_DATA_CHUNK = 64 * 1024
        const val DEFAULT_FILE_MODE = 420 // 0644 octal

        private val ID_STAT = byteArrayOf('S'.code.toByte(), 'T'.code.toByte(), 'A'.code.toByte(), 'T'.code.toByte())
        private val ID_LIST = byteArrayOf('L'.code.toByte(), 'I'.code.toByte(), 'S'.code.toByte(), 'T'.code.toByte())
        private val ID_SEND = byteArrayOf('S'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte())
        private val ID_RECV = byteArrayOf('R'.code.toByte(), 'E'.code.toByte(), 'C'.code.toByte(), 'V'.code.toByte())
        private val ID_DATA = byteArrayOf('D'.code.toByte(), 'A'.code.toByte(), 'T'.code.toByte(), 'A'.code.toByte())
        private val ID_DONE = byteArrayOf('D'.code.toByte(), 'O'.code.toByte(), 'N'.code.toByte(), 'E'.code.toByte())
        private val ID_QUIT = byteArrayOf('Q'.code.toByte(), 'U'.code.toByte(), 'I'.code.toByte(), 'T'.code.toByte())
    }

    fun stat(remotePath: String): AdbStatResult {
        val pathBytes = remotePath.toByteArray(Charsets.UTF_8)
        writeSyncRequest(ID_STAT, pathBytes.size)
        output.write(pathBytes)
        output.flush()

        val id = readId()
        if (id == "FAIL") {
            throw IOException(readFailMessage())
        }
        if (id != "STAT") {
            throw IOException("Unexpected ADB sync STAT response ID: $id")
        }
        val mode = readLeInt()
        val size = readLeInt().toLong() and 0xFFFF_FFFFL
        val mtime = readLeInt().toLong() and 0xFFFF_FFFFL
        return AdbStatResult(mode = mode, size = size, mtime = mtime)
    }

    fun list(remoteDir: String): List<AdbDirEntry> {
        val dirBytes = remoteDir.toByteArray(Charsets.UTF_8)
        writeSyncRequest(ID_LIST, dirBytes.size)
        output.write(dirBytes)
        output.flush()

        val entries = mutableListOf<AdbDirEntry>()
        while (true) {
            when (val id = readId()) {
                "DENT" -> {
                    val mode = readLeInt()
                    val size = readLeInt().toLong() and 0xFFFF_FFFFL
                    val mtime = readLeInt().toLong() and 0xFFFF_FFFFL
                    val nameLen = readLeInt()
                    val nameBytes = readExact(nameLen)
                    val name = String(nameBytes, Charsets.UTF_8)
                    if (name != "." && name != "..") {
                        entries.add(AdbDirEntry(name = name, mode = mode, size = size, mtime = mtime))
                    }
                }
                "DONE" -> {
                    // adbd sends 16 zero bytes with DONE for LIST
                    readExact(16)
                    return entries
                }
                "FAIL" -> throw IOException(readFailMessage())
                else -> throw IOException("Unexpected ADB sync LIST response ID: $id")
            }
        }
    }

    /**
     * Streams a remote file into [sink] without holding the whole file in memory.
     */
    fun receiveTo(remotePath: String, sink: OutputStream): Long {
        val pathBytes = remotePath.toByteArray(Charsets.UTF_8)
        writeSyncRequest(ID_RECV, pathBytes.size)
        output.write(pathBytes)
        output.flush()

        var totalBytes = 0L
        val buffer = ByteArray(MAX_SYNC_DATA_CHUNK)
        while (true) {
            when (val id = readId()) {
                "DATA" -> {
                    val len = readLeInt()
                    if (len < 0 || len > MAX_SYNC_DATA_CHUNK) {
                        throw IOException("Invalid ADB sync DATA length: $len")
                    }
                    readExactInto(buffer, len)
                    sink.write(buffer, 0, len)
                    totalBytes += len
                }
                "DONE" -> {
                    readLeInt()
                    sink.flush()
                    return totalBytes
                }
                "FAIL" -> throw IOException(readFailMessage())
                else -> throw IOException("Unexpected ADB sync RECV response ID: $id")
            }
        }
    }

    /**
     * Streams a remote file lazily via InputStream without loading the entire file into memory.
     */
    fun openReceiveStream(remotePath: String): InputStream {
        val pathBytes = remotePath.toByteArray(Charsets.UTF_8)
        writeSyncRequest(ID_RECV, pathBytes.size)
        output.write(pathBytes)
        output.flush()
        return SyncReceiveInputStream()
    }

    private inner class SyncReceiveInputStream : InputStream() {
        private var currentChunk: ByteArray? = null
        private var chunkPos = 0
        private var chunkLimit = 0
        private var eof = false
        private var closed = false
        private val singleByte = ByteArray(1)

        override fun read(): Int {
            val n = read(singleByte, 0, 1)
            return if (n == -1) -1 else singleByte[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (closed) throw IOException("Stream closed")
            if (len == 0) return 0
            if (eof) return -1

            while (chunkPos >= chunkLimit) {
                if (!loadNextChunk()) {
                    eof = true
                    return -1
                }
            }
            val available = chunkLimit - chunkPos
            val toCopy = minOf(available, len)
            System.arraycopy(currentChunk!!, chunkPos, b, off, toCopy)
            chunkPos += toCopy
            return toCopy
        }

        private fun loadNextChunk(): Boolean {
            return when (val id = readId()) {
                "DATA" -> {
                    val len = readLeInt()
                    if (len < 0 || len > MAX_SYNC_DATA_CHUNK) {
                        throw IOException("Invalid ADB sync DATA length: $len")
                    }
                    val buf = currentChunk?.takeIf { it.size >= len } ?: ByteArray(len)
                    readExactInto(buf, len)
                    currentChunk = buf
                    chunkPos = 0
                    chunkLimit = len
                    true
                }
                "DONE" -> {
                    readLeInt()
                    false
                }
                "FAIL" -> throw IOException(readFailMessage())
                else -> throw IOException("Unexpected ADB sync RECV response ID: $id")
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            runCatching { this@AdbSyncSession.close() }
        }
    }

    /**
     * Begins a streaming SEND transfer and returns an OutputStream that chunks writes
     * into 64 KB ADB sync DATA packets and finalizes with DONE/OKAY check on close().
     */
    fun openSendStream(remotePath: String, mode: Int = DEFAULT_FILE_MODE): OutputStream {
        val spec = "$remotePath,$mode".toByteArray(Charsets.UTF_8)
        writeSyncRequest(ID_SEND, spec.size)
        output.write(spec)
        output.flush()
        return SyncSendOutputStream()
    }

    private inner class SyncSendOutputStream : OutputStream() {
        private val chunkBuffer = ByteArray(MAX_SYNC_DATA_CHUNK)
        private var buffered = 0
        private var closed = false
        private var failed = false

        override fun write(b: Int) {
            if (closed) throw IOException("Stream already closed")
            chunkBuffer[buffered++] = b.toByte()
            if (buffered == MAX_SYNC_DATA_CHUNK) {
                flushChunk()
            }
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (closed) throw IOException("Stream already closed")
            if (len == 0) return
            var pos = off
            var remaining = len
            while (remaining > 0) {
                val space = MAX_SYNC_DATA_CHUNK - buffered
                val toCopy = minOf(space, remaining)
                System.arraycopy(b, pos, chunkBuffer, buffered, toCopy)
                buffered += toCopy
                pos += toCopy
                remaining -= toCopy
                if (buffered == MAX_SYNC_DATA_CHUNK) {
                    flushChunk()
                }
            }
        }

        private fun flushChunk() {
            if (buffered <= 0) return
            try {
                writeSyncRequest(ID_DATA, buffered)
                output.write(chunkBuffer, 0, buffered)
                buffered = 0
            } catch (t: Throwable) {
                failed = true
                throw t
            }
        }

        override fun flush() {
            if (closed) return
            flushChunk()
            try {
                output.flush()
            } catch (t: Throwable) {
                failed = true
                throw t
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            try {
                if (!failed) {
                    flushChunk()
                    val mtimeSeconds = (System.currentTimeMillis() / 1000L).toInt()
                    writeSyncRequest(ID_DONE, mtimeSeconds)
                    output.flush()
                    when (val id = readId()) {
                        "OKAY" -> readLeInt()
                        "FAIL" -> throw IOException("ADB sync write failed: ${readFailMessage()}")
                        else -> throw IOException("Unexpected ADB sync SEND close response: $id")
                    }
                }
            } finally {
                runCatching { this@AdbSyncSession.close() }
            }
        }
    }

    override fun close() {
        runCatching {
            writeSyncRequest(ID_QUIT, 0)
            output.flush()
        }
        runCatching { closeHandle.close() }
    }

    private fun writeSyncRequest(id: ByteArray, value: Int) {
        val header = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        header.put(id)
        header.putInt(value)
        output.write(header.array())
    }

    private fun readId(): String {
        val bytes = readExact(4)
        return String(bytes, Charsets.US_ASCII)
    }

    private fun readLeInt(): Int {
        val bytes = readExact(4)
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).int
    }

    private fun readFailMessage(): String {
        val len = readLeInt().coerceIn(0, 16 * 1024)
        if (len == 0) return "ADB sync operation failed"
        return String(readExact(len), Charsets.UTF_8)
    }

    private fun readExact(length: Int): ByteArray {
        val buf = ByteArray(length)
        readExactInto(buf, length)
        return buf
    }

    private fun readExactInto(target: ByteArray, length: Int) {
        var offset = 0
        while (offset < length) {
            val read = input.read(target, offset, length - offset)
            if (read < 0) throw EOFException("ADB sync stream closed unexpectedly ($offset/$length bytes read)")
            offset += read
        }
    }
}
