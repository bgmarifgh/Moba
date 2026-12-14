package com.example.data.storage

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

data class ValidatedZipEntry(
    val originalEntryName: String,
    val normalizedRelativePath: String, // e.g. "UI/hero.uasset"
    val topFolder: String, // "UI", "Audio", or "Art"
    val declaredSize: Long
)

data class ZipValidationResult(
    val entries: List<ValidatedZipEntry>,
    val detectedFolders: Set<String>,
    val missingFolders: Set<String>,
    val totalUncompressedBytes: Long
)

class ZipValidationException(message: String) : Exception(message)

object ZipPackageValidator {

    val REQUIRED_ROOT_FOLDERS = setOf("UI", "Audio", "Art")
    private const val MAX_ENTRY_COUNT = 15_000
    private const val MAX_TOTAL_UNCOMPRESSED_BYTES = 2L * 1024L * 1024L * 1024L // 2 GB
    private const val MAX_SINGLE_ENTRY_BYTES = 512L * 1024L * 1024L // 512 MB

    fun validate(zipFile: File): ZipValidationResult {
        if (!zipFile.exists() || !zipFile.isFile || zipFile.length() == 0L) {
            throw ZipValidationException("Downloaded package file is missing or empty.")
        }

        val entries = mutableListOf<ValidatedZipEntry>()
        val detectedFolders = linkedSetOf<String>()
        var entryCount = 0
        var totalSize = 0L

        ZipInputStream(BufferedInputStream(FileInputStream(zipFile), 32 * 1024)).use { zis ->
            var entry: ZipEntry? = zis.nextEntry
            while (entry != null) {
                entryCount++
                if (entryCount > MAX_ENTRY_COUNT) {
                    throw ZipValidationException("Package exceeds maximum allowed file count ($MAX_ENTRY_COUNT).")
                }

                val rawName = entry.name
                assertSafeEntryPath(rawName)

                if (!entry.isDirectory) {
                    val normalized = normalizeToAssetRelativePath(rawName)
                    if (normalized != null) {
                        val size = entry.size
                        if (size > MAX_SINGLE_ENTRY_BYTES) {
                            throw ZipValidationException("Entry '$rawName' exceeds maximum file size limit.")
                        }
                        if (size > 0) {
                            totalSize += size
                            if (totalSize > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                                throw ZipValidationException("Package exceeds maximum uncompressed size limit.")
                            }
                        }
                        val topFolder = normalized.substringBefore('/')
                        detectedFolders.add(topFolder)
                        entries.add(
                            ValidatedZipEntry(
                                originalEntryName = rawName,
                                normalizedRelativePath = normalized,
                                topFolder = topFolder,
                                declaredSize = size
                            )
                        )
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        if (entries.isEmpty()) {
            throw ZipValidationException(
                "Invalid skin package: no UI, Audio, or Art asset folders were found inside the archive."
            )
        }

        val missing = REQUIRED_ROOT_FOLDERS - detectedFolders
        return ZipValidationResult(
            entries = entries,
            detectedFolders = detectedFolders,
            missingFolders = missing,
            totalUncompressedBytes = totalSize
        )
    }

    /**
     * Prevents ZIP path traversal (Zip Slip) attacks by rejecting absolute paths,
     * backslashes escaping root, null bytes, Windows drive letters, or '..' segments.
     */
    fun assertSafeEntryPath(entryName: String) {
        if (entryName.isBlank()) {
            throw ZipValidationException("Archive contains an empty entry path.")
        }
        if (entryName.contains('\u0000')) {
            throw ZipValidationException("Archive contains an illegal null-byte entry path.")
        }
        val unixStyle = entryName.replace('\\', '/')
        if (unixStyle.startsWith("/") || unixStyle.matches(Regex("^[A-Za-z]:.*"))) {
            throw ZipValidationException("Blocked unsafe absolute path in ZIP: $entryName")
        }
        val segments = unixStyle.split('/')
        if (segments.any { it == ".." }) {
            throw ZipValidationException("Blocked ZIP path traversal attempt: $entryName")
        }
    }

    /**
     * Locates UI, Audio, or Art directories inside the archive regardless of whether the
     * creator zipped the folders directly (`UI/...`) or wrapped them under `assets/UI/...`
     * or `dragon2017/assets/UI/...`.
     */
    fun normalizeToAssetRelativePath(rawEntryName: String): String? {
        val cleaned = rawEntryName.replace('\\', '/').trimStart('/')
        val segments = cleaned.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.size < 2) return null

        val matchIndex = segments.indexOfFirst { segment ->
            REQUIRED_ROOT_FOLDERS.any { it.equals(segment, ignoreCase = true) }
        }
        if (matchIndex == -1 || matchIndex == segments.lastIndex) return null

        val canonicalRoot = REQUIRED_ROOT_FOLDERS.first {
            it.equals(segments[matchIndex], ignoreCase = true)
        }
        val tail = segments.subList(matchIndex + 1, segments.size).joinToString("/")
        return "$canonicalRoot/$tail"
    }
}
