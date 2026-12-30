package com.example.data

import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

data class ViewerSavedFile(
    val id: String,
    val displayName: String,
    val extension: String,
    val localFileName: String,
    val sourceUri: String?,
    val sha256: String,
    val sizeBytes: Long,
    val sourceLastModified: Long = 0L,
    val sourceSizeHint: Long = -1L,
    val savedAt: Long,
    val lastOpenedAt: Long,
    val updatedAt: Long,
    val pinned: Boolean = false,
    val originalDeleted: Boolean = false,
    val hasUpdateAvailable: Boolean = false
)

enum class ViewerImportStatus {
    SAVED_NEW,
    ALREADY_SAVED_DEDUPED,
    UPDATED_FROM_ORIGINAL,
    SKIPPED_TOO_LARGE,
    NOT_SAVED
}

data class ViewerImportOutcome(
    val item: ViewerSavedFile?,
    val status: ViewerImportStatus
)

sealed interface ViewerUpdateResult {
    data class Updated(val item: ViewerSavedFile) : ViewerUpdateResult
    data class AlreadyUpToDate(val item: ViewerSavedFile) : ViewerUpdateResult
    data object NoSourceLinked : ViewerUpdateResult
    data object SourceUnavailable : ViewerUpdateResult
    data class Error(val message: String) : ViewerUpdateResult
}

sealed interface ViewerDeleteOriginalResult {
    data class Deleted(val item: ViewerSavedFile) : ViewerDeleteOriginalResult
    data class NeedsSystemConsent(val intentSender: IntentSender) : ViewerDeleteOriginalResult
    data object NoSourceLinked : ViewerDeleteOriginalResult
    data class UnsupportedByProvider(val reason: String) : ViewerDeleteOriginalResult
}

/**
 * Offline local document library for Ayo Converter's Viewer (WPS / Word style).
 * Saves opened files locally in app files storage with SHA-256 deduplication so reopening
 * or re-picking the same file never creates duplicate copies, and supports syncing
 * updates from or deleting the external original copy.
 */
class ViewerLibraryStore(
    context: Context,
    private val rootDir: File = File(context.applicationContext.filesDir, "viewer_library")
) {
    private val appContext = context.applicationContext
    private val resolver: ContentResolver = appContext.contentResolver
    private val filesDir = File(rootDir, "files")
    private val indexFile = File(rootDir, "index.json")
    private val mutex = Mutex()

    private val _items = MutableStateFlow(loadIndexSnapshot())
    val items: StateFlow<List<ViewerSavedFile>> = _items.asStateFlow()

    fun localFileFor(item: ViewerSavedFile): File = File(filesDir, item.localFileName)

    fun isInternalLibraryUri(uri: Uri?): Boolean {
        if (uri == null) return false
        if (uri.scheme == ContentResolver.SCHEME_FILE) {
            val path = uri.path ?: return false
            return runCatching {
                File(path).canonicalPath.startsWith(filesDir.canonicalPath)
            }.getOrDefault(false)
        }
        if (uri.authority == "${appContext.packageName}.fileprovider") {
            return uri.pathSegments.firstOrNull() == "viewer_library"
        }
        return false
    }

    fun shareUriFor(item: ViewerSavedFile): Uri? {
        val f = localFileFor(item)
        if (!f.exists()) return null
        return runCatching {
            FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", f)
        }.getOrElse { Uri.fromFile(f) }
    }

    suspend fun importOpenedFile(
        sourceUri: Uri?,
        sourceFile: File,
        displayName: String,
        resolvedExt: String,
        autoSave: Boolean,
        forceSave: Boolean = false
    ): ViewerImportOutcome = withContext(Dispatchers.IO) {
        if (!sourceFile.exists() || !sourceFile.isFile) {
            return@withContext ViewerImportOutcome(null, ViewerImportStatus.NOT_SAVED)
        }
        val size = sourceFile.length()
        val ext = sanitizeExt(resolvedExt.ifBlank {
            displayName.substringAfterLast('.', "").lowercase()
        })
        val cleanName = ensureDisplayName(displayName, ext)
        val externalUri = sourceUri?.takeUnless { isInternalLibraryUri(it) || it.scheme == ContentResolver.SCHEME_FILE }
        val externalUriStr = externalUri?.toString()
        val sha256 = computeSha256(sourceFile)
        val meta = externalUri?.let { querySourceMeta(it) }
        val now = System.currentTimeMillis()

        if (externalUri != null) {
            tryPersistPermission(externalUri)
        }

        mutex.withLock {
            val list = loadIndexSnapshot().toMutableList()

            // 1) Deduplicate by content hash + size (never store identical content twice)
            val byHashIdx = list.indexOfFirst {
                it.sha256 == sha256 && it.sizeBytes == size && localFileFor(it).exists()
            }
            if (byHashIdx >= 0) {
                val existing = list[byHashIdx]
                val preferredName = if (existing.displayName.startsWith("viewer.") && !cleanName.startsWith("viewer.")) {
                    cleanName
                } else {
                    existing.displayName
                }
                val refreshedUri = existing.sourceUri?.takeIf { it.isNotBlank() } ?: externalUriStr
                val updated = existing.copy(
                    displayName = preferredName,
                    sourceUri = refreshedUri,
                    sourceLastModified = meta?.lastModified ?: existing.sourceLastModified,
                    sourceSizeHint = meta?.sizeBytes ?: existing.sourceSizeHint,
                    lastOpenedAt = now,
                    hasUpdateAvailable = false
                )
                list[byHashIdx] = updated
                saveAndPublishLocked(list)
                return@withContext ViewerImportOutcome(updated, ViewerImportStatus.ALREADY_SAVED_DEDUPED)
            }

            // 2) Deduplicate by sourceUri (same external file was edited -> update local copy in place)
            if (externalUriStr != null) {
                val byUriIdx = list.indexOfFirst { it.sourceUri == externalUriStr }
                if (byUriIdx >= 0) {
                    val existing = list[byUriIdx]
                    val targetFileName = replaceLocalFile(existing.localFileName, existing.id, ext, sourceFile)
                    val updated = existing.copy(
                        displayName = cleanName,
                        extension = ext,
                        localFileName = targetFileName,
                        sha256 = sha256,
                        sizeBytes = size,
                        sourceLastModified = meta?.lastModified ?: 0L,
                        sourceSizeHint = meta?.sizeBytes ?: -1L,
                        lastOpenedAt = now,
                        updatedAt = now,
                        originalDeleted = false,
                        hasUpdateAvailable = false
                    )
                    list[byUriIdx] = updated
                    saveAndPublishLocked(list)
                    return@withContext ViewerImportOutcome(updated, ViewerImportStatus.UPDATED_FROM_ORIGINAL)
                }
            }

            if (!autoSave && !forceSave) {
                return@withContext ViewerImportOutcome(null, ViewerImportStatus.NOT_SAVED)
            }
            if (size > MAX_AUTO_COPY_BYTES && !forceSave) {
                return@withContext ViewerImportOutcome(null, ViewerImportStatus.SKIPPED_TOO_LARGE)
            }

            val id = UUID.randomUUID().toString().replace("-", "").take(12)
            val targetFileName = buildLocalFileName(id, ext)
            copyAtomically(sourceFile, File(filesDir, targetFileName))

            val created = ViewerSavedFile(
                id = id,
                displayName = cleanName,
                extension = ext,
                localFileName = targetFileName,
                sourceUri = externalUriStr,
                sha256 = sha256,
                sizeBytes = size,
                sourceLastModified = meta?.lastModified ?: 0L,
                sourceSizeHint = meta?.sizeBytes ?: -1L,
                savedAt = now,
                lastOpenedAt = now,
                updatedAt = now,
                pinned = false,
                originalDeleted = false,
                hasUpdateAvailable = false
            )
            list.add(0, created)
            saveAndPublishLocked(list)
            ViewerImportOutcome(created, ViewerImportStatus.SAVED_NEW)
        }
    }

    suspend fun touchOpened(id: String): ViewerSavedFile? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val list = loadIndexSnapshot().toMutableList()
            val idx = list.indexOfFirst { it.id == id }
            if (idx < 0) return@withContext null
            val updated = list[idx].copy(lastOpenedAt = System.currentTimeMillis())
            list[idx] = updated
            saveAndPublishLocked(list)
            updated
        }
    }

    suspend fun togglePin(id: String): ViewerSavedFile? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val list = loadIndexSnapshot().toMutableList()
            val idx = list.indexOfFirst { it.id == id }
            if (idx < 0) return@withContext null
            val updated = list[idx].copy(pinned = !list[idx].pinned)
            list[idx] = updated
            saveAndPublishLocked(list)
            updated
        }
    }

    fun findByLocalUri(uri: Uri): ViewerSavedFile? {
        if (uri.scheme == ContentResolver.SCHEME_FILE) {
            val fileName = uri.path?.let { File(it).name } ?: return null
            return _items.value.firstOrNull { it.localFileName == fileName }
        }
        return null
    }

    suspend fun deleteSavedItem(id: String): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val list = loadIndexSnapshot().toMutableList()
            val idx = list.indexOfFirst { it.id == id }
            if (idx < 0) return@withContext false
            val removed = list.removeAt(idx)
            runCatching { localFileFor(removed).delete() }
            saveAndPublishLocked(list)
            true
        }
    }

    suspend fun clearAll() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val list = loadIndexSnapshot()
            for (item in list) {
                runCatching { localFileFor(item).delete() }
            }
            saveAndPublishLocked(emptyList())
        }
    }

    suspend fun updateCopyFromOriginal(id: String): ViewerUpdateResult = withContext(Dispatchers.IO) {
        val current = _items.value.firstOrNull { it.id == id }
            ?: return@withContext ViewerUpdateResult.SourceUnavailable
        val rawUri = current.sourceUri
        if (rawUri.isNullOrBlank() || current.originalDeleted) {
            return@withContext ViewerUpdateResult.NoSourceLinked
        }
        val uri = Uri.parse(rawUri)
        val temp = File(rootDir, "sync_${UUID.randomUUID()}.tmp")
        try {
            rootDir.mkdirs()
            val input = runCatching { resolver.openInputStream(uri) }.getOrNull()
                ?: return@withContext ViewerUpdateResult.SourceUnavailable
            input.use { src -> temp.outputStream().use { dst -> src.copyTo(dst) } }
            val newSize = temp.length()
            val newSha = computeSha256(temp)
            val meta = querySourceMeta(uri)
            val now = System.currentTimeMillis()

            mutex.withLock {
                val list = loadIndexSnapshot().toMutableList()
                val idx = list.indexOfFirst { it.id == id }
                if (idx < 0) return@withContext ViewerUpdateResult.SourceUnavailable
                val latest = list[idx]
                if (newSha == latest.sha256 && localFileFor(latest).exists()) {
                    val refreshed = latest.copy(
                        sourceLastModified = meta.lastModified,
                        sourceSizeHint = meta.sizeBytes,
                        hasUpdateAvailable = false
                    )
                    list[idx] = refreshed
                    saveAndPublishLocked(list)
                    return@withContext ViewerUpdateResult.AlreadyUpToDate(refreshed)
                }

                val newName = meta.displayName?.takeIf { it.isNotBlank() } ?: latest.displayName
                val newExt = sanitizeExt(newName.substringAfterLast('.', latest.extension))
                val targetFileName = replaceLocalFile(latest.localFileName, latest.id, newExt, temp)
                val updated = latest.copy(
                    displayName = ensureDisplayName(newName, newExt),
                    extension = newExt,
                    localFileName = targetFileName,
                    sha256 = newSha,
                    sizeBytes = newSize,
                    sourceLastModified = meta.lastModified,
                    sourceSizeHint = meta.sizeBytes,
                    updatedAt = now,
                    lastOpenedAt = now,
                    hasUpdateAvailable = false
                )
                list[idx] = updated
                saveAndPublishLocked(list)
                ViewerUpdateResult.Updated(updated)
            }
        } catch (t: Throwable) {
            ViewerUpdateResult.Error(t.message ?: "Could not sync from original file.")
        } finally {
            runCatching { temp.delete() }
        }
    }

    suspend fun deleteOriginalExternalFile(id: String): ViewerDeleteOriginalResult = withContext(Dispatchers.IO) {
        val item = _items.value.firstOrNull { it.id == id }
            ?: return@withContext ViewerDeleteOriginalResult.NoSourceLinked
        if (!localFileFor(item).exists()) {
            return@withContext ViewerDeleteOriginalResult.UnsupportedByProvider("Local copy is missing.")
        }
        val rawUri = item.sourceUri
        if (rawUri.isNullOrBlank() || item.originalDeleted) {
            return@withContext ViewerDeleteOriginalResult.NoSourceLinked
        }
        val uri = Uri.parse(rawUri)
        if (isInternalLibraryUri(uri)) {
            return@withContext ViewerDeleteOriginalResult.NoSourceLinked
        }

        try {
            val deleted = when {
                uri.scheme == ContentResolver.SCHEME_FILE -> {
                    val path = uri.path
                    path != null && File(path).delete()
                }
                DocumentsContract.isDocumentUri(appContext, uri) -> {
                    DocumentsContract.deleteDocument(resolver, uri)
                }
                else -> {
                    resolver.delete(uri, null, null) > 0
                }
            }
            if (!deleted) {
                return@withContext ViewerDeleteOriginalResult.UnsupportedByProvider(
                    "The source app does not allow deleting this original file remotely."
                )
            }
            val updated = markOriginalDeleted(id) ?: item.copy(originalDeleted = true, hasUpdateAvailable = false)
            ViewerDeleteOriginalResult.Deleted(updated)
        } catch (e: SecurityException) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && e is RecoverableSecurityException) {
                ViewerDeleteOriginalResult.NeedsSystemConsent(e.userAction.actionIntent.intentSender)
            } else {
                ViewerDeleteOriginalResult.UnsupportedByProvider(
                    "This folder or app only granted read access, so only your local Ayo copy is managed."
                )
            }
        } catch (_: UnsupportedOperationException) {
            ViewerDeleteOriginalResult.UnsupportedByProvider(
                "This file provider is read-only and does not support deleting originals."
            )
        } catch (t: Throwable) {
            ViewerDeleteOriginalResult.UnsupportedByProvider(
                t.message ?: "Unable to delete original file."
            )
        }
    }

    suspend fun markOriginalDeleted(id: String): ViewerSavedFile? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val list = loadIndexSnapshot().toMutableList()
            val idx = list.indexOfFirst { it.id == id }
            if (idx < 0) return@withContext null
            val updated = list[idx].copy(originalDeleted = true, hasUpdateAvailable = false)
            list[idx] = updated
            saveAndPublishLocked(list)
            updated
        }
    }

    /**
     * Lightweight metadata check for linked external originals (size & last-modified only,
     * never reads file streams) so we can flag "Update available" without battery drain.
     */
    suspend fun checkExternalUpdates(): Int = withContext(Dispatchers.IO) {
        val snapshot = _items.value
        val changedIds = mutableSetOf<String>()
        for (item in snapshot) {
            val rawUri = item.sourceUri ?: continue
            if (item.originalDeleted) continue
            val uri = Uri.parse(rawUri)
            val meta = runCatching { querySourceMeta(uri) }.getOrNull() ?: continue
            val sizeChanged = meta.sizeBytes > 0 && item.sourceSizeHint > 0 && meta.sizeBytes != item.sourceSizeHint
            val timeChanged = meta.lastModified > 0L && item.sourceLastModified > 0L && meta.lastModified > item.sourceLastModified
            if (sizeChanged || timeChanged) {
                changedIds.add(item.id)
            }
        }
        if (changedIds.isEmpty()) return@withContext 0
        mutex.withLock {
            val list = loadIndexSnapshot().toMutableList()
            var changed = false
            for (i in list.indices) {
                val cur = list[i]
                if (cur.id in changedIds && !cur.hasUpdateAvailable) {
                    list[i] = cur.copy(hasUpdateAvailable = true)
                    changed = true
                }
            }
            if (changed) saveAndPublishLocked(list)
        }
        changedIds.size
    }

    suspend fun findById(id: String): ViewerSavedFile? = withContext(Dispatchers.IO) {
        _items.value.firstOrNull { it.id == id }
    }

    private fun tryPersistPermission(uri: Uri) {
        runCatching {
            resolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }.onFailure {
            runCatching {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    private data class SourceMeta(
        val displayName: String?,
        val sizeBytes: Long,
        val lastModified: Long
    )

    private fun querySourceMeta(uri: Uri): SourceMeta {
        var name: String? = null
        var size = -1L
        var modified = 0L
        runCatching {
            resolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameCol = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameCol >= 0 && !c.isNull(nameCol)) name = c.getString(nameCol)
                    val sizeCol = c.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeCol >= 0 && !c.isNull(sizeCol)) size = c.getLong(sizeCol)
                    val docModCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (docModCol >= 0 && !c.isNull(docModCol)) {
                        modified = c.getLong(docModCol)
                    } else {
                        val msModCol = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                        if (msModCol >= 0 && !c.isNull(msModCol)) {
                            modified = c.getLong(msModCol) * 1000L
                        }
                    }
                }
            }
        }
        return SourceMeta(name, size, modified)
    }

    private fun replaceLocalFile(oldFileName: String, id: String, newExt: String, source: File): String {
        val nextName = buildLocalFileName(id, newExt)
        val nextFile = File(filesDir, nextName)
        copyAtomically(source, nextFile)
        if (oldFileName != nextName && oldFileName.isNotBlank()) {
            runCatching { File(filesDir, oldFileName).delete() }
        }
        return nextName
    }

    private fun copyAtomically(source: File, target: File) {
        filesDir.mkdirs()
        val staging = File(filesDir, "${target.name}.part")
        source.inputStream().use { input ->
            staging.outputStream().use { output ->
                input.copyTo(output, bufferSize = 65536)
                output.flush()
            }
        }
        if (target.exists()) target.delete()
        if (!staging.renameTo(target)) {
            staging.copyTo(target, overwrite = true)
            staging.delete()
        }
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun saveAndPublishLocked(list: List<ViewerSavedFile>) {
        val sorted = list.sortedWith(
            compareByDescending<ViewerSavedFile> { it.pinned }
                .thenByDescending { it.lastOpenedAt }
        )
        rootDir.mkdirs()
        val arr = JSONArray()
        for (item in sorted) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("displayName", item.displayName)
                    put("extension", item.extension)
                    put("localFileName", item.localFileName)
                    put("sourceUri", item.sourceUri ?: JSONObject.NULL)
                    put("sha256", item.sha256)
                    put("sizeBytes", item.sizeBytes)
                    put("sourceLastModified", item.sourceLastModified)
                    put("sourceSizeHint", item.sourceSizeHint)
                    put("savedAt", item.savedAt)
                    put("lastOpenedAt", item.lastOpenedAt)
                    put("updatedAt", item.updatedAt)
                    put("pinned", item.pinned)
                    put("originalDeleted", item.originalDeleted)
                    put("hasUpdateAvailable", item.hasUpdateAvailable)
                }
            )
        }
        val tmp = File(rootDir, "index.json.tmp")
        tmp.writeText(arr.toString())
        if (indexFile.exists()) indexFile.delete()
        if (!tmp.renameTo(indexFile)) {
            tmp.copyTo(indexFile, overwrite = true)
            tmp.delete()
        }
        _items.value = sorted
    }

    private fun loadIndexSnapshot(): List<ViewerSavedFile> {
        if (!indexFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(indexFile.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val localName = obj.optString("localFileName", "")
                    if (localName.isBlank() || !File(filesDir, localName).exists()) continue
                    add(
                        ViewerSavedFile(
                            id = obj.getString("id"),
                            displayName = obj.getString("displayName"),
                            extension = obj.optString("extension", "file"),
                            localFileName = localName,
                            sourceUri = obj.optString("sourceUri", "").takeIf { it.isNotBlank() && it != "null" },
                            sha256 = obj.getString("sha256"),
                            sizeBytes = obj.optLong("sizeBytes", 0L),
                            sourceLastModified = obj.optLong("sourceLastModified", 0L),
                            sourceSizeHint = obj.optLong("sourceSizeHint", -1L),
                            savedAt = obj.optLong("savedAt", 0L),
                            lastOpenedAt = obj.optLong("lastOpenedAt", 0L),
                            updatedAt = obj.optLong("updatedAt", 0L),
                            pinned = obj.optBoolean("pinned", false),
                            originalDeleted = obj.optBoolean("originalDeleted", false),
                            hasUpdateAvailable = obj.optBoolean("hasUpdateAvailable", false)
                        )
                    )
                }
            }.sortedWith(
                compareByDescending<ViewerSavedFile> { it.pinned }
                    .thenByDescending { it.lastOpenedAt }
            )
        }.getOrDefault(emptyList())
    }

    private fun sanitizeExt(raw: String): String =
        raw.lowercase().filter { it.isLetterOrDigit() }.ifEmpty { "bin" }

    private fun buildLocalFileName(id: String, ext: String): String =
        if (ext == "bin") id else "$id.$ext"

    private fun ensureDisplayName(name: String, ext: String): String {
        val clean = name.substringAfterLast('/').trim().ifBlank { "document" }
        return if ('.' in clean || ext == "bin") clean else "$clean.$ext"
    }

    companion object {
        const val MAX_AUTO_COPY_BYTES: Long = 150L * 1024L * 1024L

        @Volatile
        private var instance: ViewerLibraryStore? = null

        fun getInstance(context: Context): ViewerLibraryStore {
            return instance ?: synchronized(this) {
                instance ?: ViewerLibraryStore(context.applicationContext).also { instance = it }
            }
        }
    }
}
