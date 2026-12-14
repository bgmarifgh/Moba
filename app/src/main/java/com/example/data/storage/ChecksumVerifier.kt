package com.example.data.storage

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

object ChecksumVerifier {
    private const val BUFFER_SIZE = 32 * 1024

    fun computeSha256(file: File): String {
        file.inputStream().buffered(BUFFER_SIZE).use { input ->
            return computeSha256(input)
        }
    }

    fun computeSha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifySha256(file: File, expectedHex: String): Boolean {
        val normalizedExpected = expectedHex.trim().lowercase()
        if (normalizedExpected.length != 64) return false
        return computeSha256(file) == normalizedExpected
    }
}
