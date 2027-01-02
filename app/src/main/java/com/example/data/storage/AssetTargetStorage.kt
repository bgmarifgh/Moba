package com.example.data.storage

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import com.example.core.model.GameTarget
import com.example.core.model.StorageDiagnosticErrorCode
import com.example.core.model.StorageDiagnosticReport
import com.example.core.model.StorageMode
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.ArrayDeque

interface AssetTargetStorage {
    fun exists(relativePath: String): Boolean
    fun fileSize(relativePath: String): Long
    fun openInputStream(relativePath: String): InputStream?
    fun openOutputStream(relativePath: String): OutputStream
    fun deleteFile(relativePath: String): Boolean
    fun hasWriteAccess(): Boolean
    fun describeRoot(): String
    fun listEntries(relativeDir: String = ""): List<String> = emptyList()
    fun ensureDirectory(relativeDir: String) {}
    fun parentDirExists(relativePath: String): Boolean {
        val clean = relativePath.replace('\\', '/').trim('/')
        val parent = clean.substringBeforeLast('/', "")
        if (parent.isEmpty()) return true
        return runCatching {
            val grandParent = parent.substringBeforeLast('/', "")
            val dirName = parent.substringAfterLast('/')
            listEntries(grandParent).any { it == "$dirName/" }
        }.getOrDefault(false)
    }
    fun availableTargetBytes(): Long = -1L
    fun runDiagnostics(): StorageDiagnosticReport =
        StorageProbeRunner.runEndToEndProbe(
            backend = StorageMode.SAF,
            storage = this,
            connectionOk = true
        )
}

/**
 * Direct filesystem storage target with strict canonical path confinement.
 * Used when legacy direct access is available (Android 10) or in JVM/Robolectric tests.
 */
class DirectoryAssetTargetStorage(private val rootDir: File) : AssetTargetStorage {

    private val canonicalRoot: File = rootDir.canonicalFile

    private fun resolveSafe(relativePath: String): File {
        if (relativePath.contains('\u0000')) {
            throw SecurityException("Illegal null byte in relative path.")
        }
        val normalized = relativePath.replace('\\', '/').trimStart('/')
        val target = File(canonicalRoot, normalized).canonicalFile
        val rootPathWithSep = canonicalRoot.path.let {
            if (it.endsWith(File.separator)) it else it + File.separator
        }
        if (target.path != canonicalRoot.path && !target.path.startsWith(rootPathWithSep)) {
            throw SecurityException("Path escapes target assets directory: $relativePath")
        }
        return target
    }

    override fun exists(relativePath: String): Boolean {
        val file = resolveSafe(relativePath)
        return file.exists() && file.isFile
    }

    override fun fileSize(relativePath: String): Long {
        val file = resolveSafe(relativePath)
        return if (file.exists() && file.isFile) file.length() else -1L
    }

    override fun openInputStream(relativePath: String): InputStream? {
        val file = resolveSafe(relativePath)
        return if (file.exists() && file.isFile) FileInputStream(file) else null
    }

    override fun ensureDirectory(relativeDir: String) {
        val clean = relativeDir.replace('\\', '/').trim('/')
        if (clean.isEmpty()) {
            if (!canonicalRoot.exists() || !canonicalRoot.isDirectory) {
                throw IOException("Target assets root directory does not exist: ${canonicalRoot.path}")
            }
            return
        }
        val dir = resolveSafe(clean)
        if (dir.exists()) {
            if (!dir.isDirectory) {
                throw IOException("Expected directory but found file: ${dir.path}")
            }
            return
        }
        if (!dir.mkdirs() && !(dir.exists() && dir.isDirectory)) {
            throw IOException("Failed to create directory: ${dir.path}")
        }
    }

    override fun parentDirExists(relativePath: String): Boolean {
        val file = resolveSafe(relativePath)
        val parent = file.parentFile ?: return false
        return parent.exists() && parent.isDirectory
    }

    override fun openOutputStream(relativePath: String): OutputStream {
        val file = resolveSafe(relativePath)
        val parent = file.parentFile ?: throw IOException("Missing parent directory for $relativePath")
        if (!parent.exists() && !parent.mkdirs() && !(parent.exists() && parent.isDirectory)) {
            throw IOException("Failed to create directory: ${parent.path}")
        }
        if (!parent.isDirectory) {
            throw IOException("Expected directory but found file: ${parent.path}")
        }
        return FileOutputStream(file, false)
    }

    override fun deleteFile(relativePath: String): Boolean {
        val file = resolveSafe(relativePath)
        return if (file.exists()) file.delete() else true
    }

    override fun hasWriteAccess(): Boolean {
        return runDiagnostics().allPassed
    }

    override fun runDiagnostics(): StorageDiagnosticReport {
        return StorageProbeRunner.runEndToEndProbe(
            backend = StorageMode.SAF,
            storage = this,
            connectionOk = true,
            connectionDetail = "Direct filesystem access available.",
            directoryExistsCheck = { canonicalRoot.exists() && canonicalRoot.isDirectory }
        )
    }

    override fun describeRoot(): String = canonicalRoot.path

    override fun listEntries(relativeDir: String): List<String> {
        val dir = if (relativeDir.isBlank()) canonicalRoot else resolveSafe(relativeDir)
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.map { if (it.isDirectory) "${it.name}/" else it.name }
            ?.sorted()
            ?: emptyList()
    }

    override fun availableTargetBytes(): Long {
        val statFsBytes = runCatching {
            StatFs(canonicalRoot.path).availableBytes
        }.getOrNull()
        if (statFsBytes != null && statFsBytes > 0L) return statFsBytes
        return runCatching {
            if (canonicalRoot.exists()) canonicalRoot.usableSpace else -1L
        }.getOrDefault(-1L)
    }
}

/**
 * Android Folder Access implementation using DocumentsContract & ContentResolver.
 * Supports both Mobile Legends (MOBA) fixed path normalization and Mobile Legends (Mobile) dynamic discovery.
 */
class SafAssetTargetStorage(
    private val context: Context,
    private val treeUri: Uri,
    private val targetGame: GameTarget = GameTarget.MOBA
) : AssetTargetStorage {

    private val resolver: ContentResolver = context.contentResolver
    private val directoryDocIdCache = HashMap<String, String>()
    private var resolvedAssetsDocId: String? = null

    private data class DocChild(
        val documentId: String,
        val displayName: String,
        val mimeType: String,
        val size: Long
    )

    private fun getOrResolveAssetsRootDocId(): String {
        resolvedAssetsDocId?.let { return it }
        val treeRootId = DocumentsContract.getTreeDocumentId(treeUri)
        val lower = treeRootId.lowercase()

        val resolvedId = if (targetGame == GameTarget.MOBA) {
            if (lower.contains(GameTarget.MOBILE.packageName)) {
                throw ClassifiedStorageException(
                    StorageDiagnosticErrorCode.GAME_DIRECTORY_MISSING,
                    "Granted folder belongs to ${GameTarget.MOBILE.displayName}, not ${targetGame.displayName}.",
                    "Folder Access Target Verification"
                )
            }
            val extraSegments = when {
                lower.endsWith("/dragon2017/assets") || lower.endsWith(":dragon2017/assets") -> emptyList()
                lower.endsWith("/assets") -> emptyList()
                lower.endsWith("/dragon2017") -> listOf("assets")
                lower.endsWith("/files") -> listOf("dragon2017", "assets")
                lower.endsWith("/com.mobiin.gp") -> listOf("files", "dragon2017", "assets")
                else -> emptyList()
            }
            var currentId = treeRootId
            for (segment in extraSegments) {
                currentId = getOrCreateChildDir(currentId, segment)
            }
            currentId
        } else {
            discoverMobileAssetsDocId(treeRootId, lower)
                ?: throw ClassifiedStorageException(
                    StorageDiagnosticErrorCode.GAME_DIRECTORY_MISSING,
                    "Could not detect an accessible assets folder for ${targetGame.displayName} inside the granted folder.",
                    "Folder Access Target Detection"
                )
        }

        resolvedAssetsDocId = resolvedId
        directoryDocIdCache[""] = resolvedId
        return resolvedId
    }

    private fun discoverMobileAssetsDocId(treeRootId: String, lowerTreeRoot: String): String? {
        if (lowerTreeRoot.endsWith("/assets") || lowerTreeRoot.endsWith(":assets")) {
            return treeRootId
        }
        val recognized = setOf("art", "audio", "ui", "astcinpack", "astclnpacl", "document", "version", "assetbundles", "comlibs")
        val ignored = setOf("cache", "code_cache", "il2cpp", "shared_prefs", "unityshadercache", "no_backup", "lib")

        data class Candidate(val docId: String, val depth: Int, val score: Int)
        val candidates = mutableListOf<Candidate>()
        val queue = ArrayDeque<Pair<String, Int>>()
        queue.add(treeRootId to 0)

        while (queue.isNotEmpty()) {
            val (docId, depth) = queue.removeFirst()
            val children = listChildren(docId).filter { it.mimeType == DocumentsContract.Document.MIME_TYPE_DIR }
            val matchCount = children.count { it.displayName.lowercase() in recognized }
            val folderName = docId.substringAfterLast('/').substringAfterLast(':').lowercase()

            if ((folderName == "assets" && depth > 0) || matchCount >= 2) {
                var score = 0
                if (folderName == "assets") score += 100
                score += matchCount * 25
                score -= depth * 5
                candidates.add(Candidate(docId, depth, score))
            }

            if (depth < 4) {
                for (child in children) {
                    if (child.displayName.lowercase() !in ignored) {
                        queue.add(child.documentId to (depth + 1))
                    }
                }
            }
        }
        return candidates.maxWithOrNull(compareBy<Candidate> { it.score }.thenByDescending { -it.depth })?.docId
    }

    private fun listChildren(parentDocId: String): List<DocChild> {
        val out = mutableListOf<DocChild>()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            while (cursor.moveToNext()) {
                val childName = if (nameIdx >= 0) cursor.getString(nameIdx) else continue
                val docId = if (idIdx >= 0) cursor.getString(idIdx) else continue
                val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) ?: "" else ""
                val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else -1L
                out.add(DocChild(docId, childName, mime, size))
            }
        }
        return out
    }

    private fun queryChild(parentDocId: String, name: String): DocChild? {
        return listChildren(parentDocId).firstOrNull { it.displayName == name }
    }

    private fun getOrCreateChildDir(parentDocId: String, dirName: String): String {
        val existing = queryChild(parentDocId, dirName)
        if (existing != null) {
            if (existing.mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                return existing.documentId
            }
            throw IOException("Expected directory '$dirName' but found a file.")
        }
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val createdUri = DocumentsContract.createDocument(
            resolver,
            parentUri,
            DocumentsContract.Document.MIME_TYPE_DIR,
            dirName
        ) ?: throw IOException("Unable to create SAF directory '$dirName'")
        return DocumentsContract.getDocumentId(createdUri)
    }

    private fun findFileChild(relativePath: String, allowCacheRetry: Boolean = true): DocChild? {
        val segments = relativePath.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null
        var currentDirId = getOrResolveAssetsRootDocId()
        val pathBuilder = StringBuilder()
        var usedCache = false
        for (i in 0 until segments.lastIndex) {
            val seg = segments[i]
            if (pathBuilder.isNotEmpty()) pathBuilder.append('/')
            pathBuilder.append(seg)
            val key = pathBuilder.toString()
            val cached = directoryDocIdCache[key]
            currentDirId = if (cached != null) {
                usedCache = true
                cached
            } else {
                val child = queryChild(currentDirId, seg) ?: return if (allowCacheRetry && usedCache) {
                    invalidateDirCachePrefix(key)
                    findFileChild(relativePath, allowCacheRetry = false)
                } else {
                    null
                }
                if (child.mimeType != DocumentsContract.Document.MIME_TYPE_DIR) return null
                directoryDocIdCache[key] = child.documentId
                child.documentId
            }
        }
        val found = queryChild(currentDirId, segments.last())
        if (found == null && allowCacheRetry && usedCache) {
            val parentKey = segments.dropLast(1).joinToString("/")
            invalidateDirCachePrefix(parentKey)
            return findFileChild(relativePath, allowCacheRetry = false)
        }
        return found
    }

    private fun invalidateDirCachePrefix(prefix: String) {
        if (prefix.isEmpty()) {
            val root = directoryDocIdCache[""]
            directoryDocIdCache.clear()
            if (root != null) directoryDocIdCache[""] = root
            return
        }
        val toRemove = directoryDocIdCache.keys.filter { it == prefix || it.startsWith("$prefix/") }
        toRemove.forEach { directoryDocIdCache.remove(it) }
    }

    private fun ensureDirDocId(segments: List<String>): String {
        var currentDirId = getOrResolveAssetsRootDocId()
        val pathBuilder = StringBuilder()
        for (seg in segments) {
            if (pathBuilder.isNotEmpty()) pathBuilder.append('/')
            pathBuilder.append(seg)
            val key = pathBuilder.toString()
            currentDirId = directoryDocIdCache[key] ?: run {
                val createdOrFound = getOrCreateChildDir(currentDirId, seg)
                directoryDocIdCache[key] = createdOrFound
                createdOrFound
            }
        }
        return currentDirId
    }

    private fun ensureParentDirDocId(relativePath: String): Pair<String, String> {
        val segments = relativePath.split('/').filter { it.isNotEmpty() }
        require(segments.isNotEmpty()) { "Relative path cannot be empty" }
        val parentDirId = ensureDirDocId(segments.dropLast(1))
        return parentDirId to segments.last()
    }

    private fun queryDocumentDisplayName(docUri: Uri): String? {
        return runCatching {
            resolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    override fun ensureDirectory(relativeDir: String) {
        val segments = relativeDir.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) {
            getOrResolveAssetsRootDocId()
            return
        }
        ensureDirDocId(segments)
    }

    override fun parentDirExists(relativePath: String): Boolean {
        val segments = relativePath.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        if (segments.size <= 1) return true
        val parentPath = segments.dropLast(1).joinToString("/")
        val child = findFileChild(parentPath) ?: return false
        return child.mimeType == DocumentsContract.Document.MIME_TYPE_DIR
    }

    override fun exists(relativePath: String): Boolean {
        val child = findFileChild(relativePath) ?: return false
        return child.mimeType != DocumentsContract.Document.MIME_TYPE_DIR
    }

    override fun fileSize(relativePath: String): Long {
        val child = findFileChild(relativePath) ?: return -1L
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, child.documentId)
        val fdLength = runCatching {
            resolver.openAssetFileDescriptor(docUri, "r")?.use { it.length } ?: -1L
        }.getOrDefault(-1L)
        if (fdLength >= 0L) return fdLength
        return if (child.size >= 0L) child.size else -1L
    }

    override fun openInputStream(relativePath: String): InputStream? {
        val child = findFileChild(relativePath) ?: return null
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, child.documentId)
        return resolver.openInputStream(docUri)
    }

    override fun openOutputStream(relativePath: String): OutputStream {
        val (parentDirId, fileName) = ensureParentDirDocId(relativePath)
        val existing = queryChild(parentDirId, fileName)
        val targetDocUri = if (existing != null) {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, existing.documentId)
        } else {
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDirId)
            val created = DocumentsContract.createDocument(
                resolver,
                parentUri,
                "application/octet-stream",
                fileName
            ) ?: throw IOException("Failed to create SAF file: $relativePath")
            val actualName = queryDocumentDisplayName(created)
            if (actualName != null && actualName != fileName) {
                runCatching { DocumentsContract.deleteDocument(resolver, created) }
                throw IOException(
                    "Folder Access provider renamed '$fileName' to '$actualName'. Use Shizuku for exact asset filenames."
                )
            }
            created
        }
        return resolver.openOutputStream(targetDocUri, "wt")
            ?: resolver.openOutputStream(targetDocUri, "w")
            ?: throw IOException("Failed to open SAF output stream for: $relativePath")
    }

    override fun deleteFile(relativePath: String): Boolean {
        val child = findFileChild(relativePath) ?: return true
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, child.documentId)
        return try {
            DocumentsContract.deleteDocument(resolver, docUri)
        } catch (_: Exception) {
            false
        }
    }

    private fun queryTreeRootExists(): Boolean {
        return try {
            val rootUri = DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri)
            )
            resolver.query(
                rootUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null,
                null,
                null
            )?.use { it.moveToFirst() } == true
        } catch (_: Exception) {
            false
        }
    }

    override fun hasWriteAccess(): Boolean {
        return runDiagnostics().allPassed
    }

    override fun runDiagnostics(): StorageDiagnosticReport {
        val treePermitted = queryTreeRootExists()
        return StorageProbeRunner.runEndToEndProbe(
            backend = StorageMode.SAF,
            storage = this,
            connectionOk = treePermitted,
            connectionDetail = if (treePermitted) {
                "Persisted SAF folder URI granted."
            } else {
                "SAF folder permission is missing or revoked."
            },
            directoryExistsCheck = {
                val rootId = getOrResolveAssetsRootDocId()
                val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
                resolver.query(
                    uri,
                    arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                    null,
                    null,
                    null
                )?.use { it.moveToFirst() } == true
            }
        )
    }

    override fun describeRoot(): String {
        return try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Exception) {
            treeUri.toString()
        }
    }

    override fun listEntries(relativeDir: String): List<String> {
        val dirId = if (relativeDir.isBlank()) {
            getOrResolveAssetsRootDocId()
        } else {
            val child = findFileChild(relativeDir) ?: return emptyList()
            if (child.mimeType != DocumentsContract.Document.MIME_TYPE_DIR) return emptyList()
            child.documentId
        }
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        val out = mutableListOf<String>()
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                if (!name.isNullOrBlank()) {
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) ?: "" else ""
                    out.add(if (mime == DocumentsContract.Document.MIME_TYPE_DIR) "$name/" else name)
                }
            }
        } ?: throw IOException("SAF provider returned null cursor for directory listing.")
        return out.sorted()
    }

    override fun availableTargetBytes(): Long {
        return runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            if (docId.startsWith("primary:", ignoreCase = true)) {
                StatFs(Environment.getExternalStorageDirectory().path).availableBytes
            } else {
                StatFs(context.filesDir.path).availableBytes
            }
        }.getOrDefault(-1L)
    }
}
