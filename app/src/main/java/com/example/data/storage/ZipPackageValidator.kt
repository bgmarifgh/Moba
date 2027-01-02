package com.example.data.storage

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

data class ValidatedZipEntry(
    val originalEntryName: String,
    val normalizedRelativePath: String, // e.g. "Art/hero.tex", "AstClnPacl/a.dat", "Custom/Sub/file.bin"
    val topFolder: String,
    val declaredSize: Long
)

data class ZipValidationResult(
    val entries: List<ValidatedZipEntry>,
    val detectedFolders: Set<String>,
    val skippedCount: Int,
    val totalUncompressedBytes: Long
)

data class ExtractedTempAsset(
    val relativePath: String,
    val tempFile: File,
    val sizeBytes: Long,
    val sha256: String = ""
)

data class TempExtractionResult(
    val tempRootDir: File,
    val files: List<ExtractedTempAsset>,
    val skippedCount: Int,
    val totalExtractedBytes: Long
)

class ZipValidationException(message: String) : Exception(message)

object ZipPackageValidator {

    private const val MAX_ENTRY_COUNT = 15_000
    private const val MAX_TOTAL_UNCOMPRESSED_BYTES = 2L * 1024L * 1024L * 1024L // 2 GB
    private const val MAX_SINGLE_ENTRY_BYTES = 512L * 1024L * 1024L // 512 MB
    private const val STREAM_BUFFER_SIZE = 32 * 1024

    private data class RawEntryRecord(
        val originalName: String,
        val segments: List<String>,
        val declaredSize: Long
    )

    fun validate(zipFile: File): ZipValidationResult {
        if (!zipFile.exists() || !zipFile.isFile || zipFile.length() == 0L) {
            throw ZipValidationException("Downloaded package file is missing or empty.")
        }

        val rawFiles = mutableListOf<RawEntryRecord>()
        var entryCount = 0
        var totalSize = 0L
        var skippedCount = 0

        ZipInputStream(BufferedInputStream(FileInputStream(zipFile), STREAM_BUFFER_SIZE)).use { zis ->
            var entry: ZipEntry? = zis.nextEntry
            while (entry != null) {
                entryCount++
                if (entryCount > MAX_ENTRY_COUNT) {
                    throw ZipValidationException("Package exceeds maximum allowed entry count ($MAX_ENTRY_COUNT).")
                }

                val rawName = entry.name
                assertSafeEntryPath(rawName)

                if (entry.isDirectory) {
                    zis.closeEntry()
                    entry = zis.nextEntry
                    continue
                }

                val segments = parseSafeSegments(rawName)
                if (segments.isEmpty() || isOsMetadataEntry(segments)) {
                    skippedCount++
                    zis.closeEntry()
                    entry = zis.nextEntry
                    continue
                }

                val size = entry.size
                if (size > MAX_SINGLE_ENTRY_BYTES) {
                    throw ZipValidationException("Entry '$rawName' exceeds maximum file size limit.")
                }
                if (size > 0L) {
                    totalSize += size
                    if (totalSize > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                        throw ZipValidationException("Package exceeds maximum uncompressed size limit.")
                    }
                }

                rawFiles.add(
                    RawEntryRecord(
                        originalName = rawName,
                        segments = segments,
                        declaredSize = size
                    )
                )

                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        if (rawFiles.isEmpty()) {
            throw ZipValidationException("Skin package archive contains no valid files.")
        }

        val stripSegments = computeCommonWrapperPrefixLength(rawFiles)
        val entries = mutableListOf<ValidatedZipEntry>()
        val detectedFolders = linkedSetOf<String>()
        val seenPaths = HashSet<String>(rawFiles.size)
        val directoryPrefixes = HashSet<String>()

        for (raw in rawFiles) {
            val effectiveSegments = if (stripSegments > 0 && raw.segments.size > stripSegments) {
                raw.segments.subList(stripSegments, raw.segments.size)
            } else {
                raw.segments
            }
            val relPath = effectiveSegments.joinToString("/")
            if (!seenPaths.add(relPath)) {
                throw ZipValidationException("Archive contains duplicate file entry: $relPath")
            }

            // Track parent folder prefixes to detect file/directory path collisions
            val prefixBuilder = StringBuilder()
            for (i in 0 until effectiveSegments.lastIndex) {
                if (prefixBuilder.isNotEmpty()) prefixBuilder.append('/')
                prefixBuilder.append(effectiveSegments[i])
                directoryPrefixes.add(prefixBuilder.toString())
            }

            val topFolder = if (effectiveSegments.size > 1) effectiveSegments.first() else "Root"
            detectedFolders.add(topFolder)
            entries.add(
                ValidatedZipEntry(
                    originalEntryName = raw.originalName,
                    normalizedRelativePath = relPath,
                    topFolder = topFolder,
                    declaredSize = raw.declaredSize
                )
            )
        }

        for (path in seenPaths) {
            if (path in directoryPrefixes) {
                throw ZipValidationException("Archive contains conflicting file and directory path: $path")
            }
        }

        return ZipValidationResult(
            entries = entries,
            detectedFolders = detectedFolders,
            skippedCount = skippedCount,
            totalUncompressedBytes = totalSize
        )
    }

    /**
     * Streams all validated ZIP entries directly into an isolated temporary directory without
     * loading the entire archive into memory, enforcing actual extracted size limits and path confinement.
     */
    fun extractToTempDirectory(
        zipFile: File,
        validation: ZipValidationResult,
        tempRootDir: File,
        onProgress: (current: Int, total: Int, relativePath: String) -> Unit = { _, _, _ -> }
    ): TempExtractionResult {
        if (tempRootDir.exists()) {
            tempRootDir.deleteRecursively()
        }
        if (!tempRootDir.mkdirs()) {
            throw IOException("Could not create temporary extraction directory: ${tempRootDir.path}")
        }

        val canonicalTempRoot = tempRootDir.canonicalFile
        val rootPrefix = canonicalTempRoot.path.let {
            if (it.endsWith(File.separator)) it else it + File.separator
        }

        val entryByOriginalName = validation.entries.associateBy { it.originalEntryName }
        val extractedAssets = ArrayList<ExtractedTempAsset>(validation.entries.size)
        var actualTotalBytes = 0L
        var skippedDuringExtract = 0
        val total = validation.entries.size

        try {
            ZipInputStream(BufferedInputStream(FileInputStream(zipFile), STREAM_BUFFER_SIZE)).use { zis ->
                val buffer = ByteArray(STREAM_BUFFER_SIZE)
                var zipEntry = zis.nextEntry
                while (zipEntry != null) {
                    assertSafeEntryPath(zipEntry.name)
                    if (!zipEntry.isDirectory) {
                        val validated = entryByOriginalName[zipEntry.name]
                        if (validated == null) {
                            skippedDuringExtract++
                        } else {
                            val destFile = File(canonicalTempRoot, validated.normalizedRelativePath).canonicalFile
                            if (!destFile.path.startsWith(rootPrefix)) {
                                throw ZipValidationException("Blocked unsafe temp extraction target: ${validated.normalizedRelativePath}")
                            }
                            val parent = destFile.parentFile
                                ?: throw IOException("Missing temp parent directory for ${validated.normalizedRelativePath}")
                            if (!parent.exists() && !parent.mkdirs()) {
                                throw IOException("Failed to create temp directory: ${parent.path}")
                            }

                            var entryBytes = 0L
                            val digest = MessageDigest.getInstance("SHA-256")
                            FileOutputStream(destFile, false).use { out ->
                                while (true) {
                                    val read = zis.read(buffer)
                                    if (read <= 0) break
                                    entryBytes += read
                                    if (entryBytes > MAX_SINGLE_ENTRY_BYTES) {
                                        throw ZipValidationException(
                                            "Extracted file '${validated.normalizedRelativePath}' exceeds maximum file size limit."
                                        )
                                    }
                                    actualTotalBytes += read
                                    if (actualTotalBytes > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                                        throw ZipValidationException("Extracted package exceeds maximum uncompressed size limit.")
                                    }
                                    digest.update(buffer, 0, read)
                                    out.write(buffer, 0, read)
                                }
                                out.flush()
                                out.fd.sync()
                            }

                            if (!destFile.exists() || !destFile.canRead() || destFile.length() != entryBytes) {
                                throw IOException(
                                    "Extracted asset verification failed for '${validated.normalizedRelativePath}' (expected $entryBytes bytes, found ${destFile.length()} bytes)."
                                )
                            }

                            val sha256Hex = digest.digest().joinToString("") { "%02x".format(it) }
                            extractedAssets.add(
                                ExtractedTempAsset(
                                    relativePath = validated.normalizedRelativePath,
                                    tempFile = destFile,
                                    sizeBytes = entryBytes,
                                    sha256 = sha256Hex
                                )
                            )
                            onProgress(extractedAssets.size, total, validated.normalizedRelativePath)
                        }
                    }
                    zis.closeEntry()
                    zipEntry = zis.nextEntry
                }
            }
            if (extractedAssets.size != validation.entries.size) {
                throw ZipValidationException(
                    "Archive extraction incomplete: extracted ${extractedAssets.size} of ${validation.entries.size} validated files."
                )
            }
            return TempExtractionResult(
                tempRootDir = canonicalTempRoot,
                files = extractedAssets,
                skippedCount = skippedDuringExtract,
                totalExtractedBytes = actualTotalBytes
            )
        } catch (t: Throwable) {
            runCatching { tempRootDir.deleteRecursively() }
            throw t
        }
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
        if (entryName.contains('\\')) {
            throw ZipValidationException("Blocked unsafe backslash path in ZIP: $entryName")
        }
        if (entryName.startsWith("/") || entryName.matches(Regex("^[A-Za-z]:.*"))) {
            throw ZipValidationException("Blocked unsafe absolute path in ZIP: $entryName")
        }
        val segments = entryName.split('/')
        if (segments.any { it == ".." }) {
            throw ZipValidationException("Blocked ZIP path traversal attempt: $entryName")
        }
    }

    private fun parseSafeSegments(rawEntryName: String): List<String> {
        return rawEntryName
            .trimStart('/')
            .split('/')
            .filter { it.isNotEmpty() && it != "." }
    }

    private fun isOsMetadataEntry(segments: List<String>): Boolean {
        if (segments.first().equals("__MACOSX", ignoreCase = true)) return true
        val fileName = segments.last()
        return fileName == ".DS_Store" || fileName.equals("Thumbs.db", ignoreCase = true)
    }

    /**
     * Strips common packaging wrappers (`dragon2017/assets/...` or `assets/...`) ONLY when every
     * valid file entry in the archive shares that wrapper prefix, preserving all folders underneath
     * (including UI, Audio, Art, AstClnPacl, or any unfamiliar custom folders).
     */
    private fun computeCommonWrapperPrefixLength(rawFiles: List<RawEntryRecord>): Int {
        if (rawFiles.isEmpty()) return 0
        val allUnderDragonAssets = rawFiles.all {
            it.segments.size >= 3 &&
                it.segments[0].equals("dragon2017", ignoreCase = true) &&
                it.segments[1].equals("assets", ignoreCase = true)
        }
        if (allUnderDragonAssets) return 2

        val allUnderAssets = rawFiles.all {
            it.segments.size >= 2 &&
                it.segments[0].equals("assets", ignoreCase = true)
        }
        if (allUnderAssets) return 1

        return 0
    }
}
