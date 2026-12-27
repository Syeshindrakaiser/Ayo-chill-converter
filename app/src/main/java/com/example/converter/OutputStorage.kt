package com.example.converter

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * Collision-safe local output storage supporting:
 * 1. Custom SAF folder (via DocumentsContract)
 * 2. MediaStore Downloads/Ayo Converter (Android 10+)
 * 3. App-external Downloads/Ayo Converter with FileProvider URI (Android 7–9)
 *
 * Guarantees existing files are NEVER overwritten (appends _1, _2, ...).
 */
class OutputStorage(private val context: Context) {

    private val relativeFolder = "Download/Ayo Converter"

    fun locationLabel(customTreeUri: String?, customFolderLabel: String?): String {
        if (!customTreeUri.isNullOrBlank() && !customFolderLabel.isNullOrBlank()) {
            return customFolderLabel
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "Downloads/Ayo Converter"
        } else {
            "App Downloads/Ayo Converter"
        }
    }

    fun writeUniqueFile(
        stem: String,
        ext: String,
        mimeType: String,
        customTreeUri: String?,
        writer: (OutputStream) -> Unit
    ): OutputFileRef {
        val treeUri = customTreeUri?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
        if (treeUri != null) {
            val safResult = runCatching { writeToSafTree(treeUri, stem, ext, mimeType, writer) }
            if (safResult.isSuccess) return safResult.getOrThrow()
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            writeToMediaStoreDownloads(stem, ext, mimeType, writer)
        } else {
            writeToLegacyAppDownloads(stem, ext, mimeType, writer)
        }
    }

    private fun writeToMediaStoreDownloads(
        stem: String,
        ext: String,
        mimeType: String,
        writer: (OutputStream) -> Unit
    ): OutputFileRef {
        val resolver = context.contentResolver
        val existingNames = queryExistingMediaStoreNames()
        val finalName = FileFormatUtils.uniqueFileName(stem, ext) { it in existingNames }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, finalName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativeFolder)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }

        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create output file in Downloads/Ayo Converter.")

        var success = false
        try {
            resolver.openOutputStream(uri)?.use { stream ->
                writer(stream)
                stream.flush()
            } ?: throw IOException("Could not open output stream for $finalName.")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            }
            success = true
            val size = queryUriSize(uri)
            return OutputFileRef(finalName, uri, mimeType, size)
        } finally {
            if (!success) {
                runCatching { resolver.delete(uri, null, null) }
            }
        }
    }

    private fun queryExistingMediaStoreNames(): Set<String> {
        val names = mutableSetOf<String>()
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        val selectionArgs = arrayOf("$relativeFolder%")
        runCatching {
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                null
            )?.use { cursor ->
                val col = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                if (col >= 0) {
                    while (cursor.moveToNext()) {
                        cursor.getString(col)?.let { names.add(it) }
                    }
                }
            }
        }
        return names
    }

    private fun writeToSafTree(
        treeUri: Uri,
        stem: String,
        ext: String,
        mimeType: String,
        writer: (OutputStream) -> Unit
    ): OutputFileRef {
        val resolver = context.contentResolver
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)

        val existingNames = querySafExistingNames(treeUri, treeDocId)
        val finalName = FileFormatUtils.uniqueFileName(stem, ext) { it in existingNames }

        val createdUri = DocumentsContract.createDocument(resolver, parentDocUri, mimeType, finalName)
            ?: throw IOException("Cannot create document in selected folder.")

        var success = false
        try {
            resolver.openOutputStream(createdUri)?.use { stream ->
                writer(stream)
                stream.flush()
            } ?: throw IOException("Cannot write to selected folder.")
            success = true
            val size = queryUriSize(createdUri)
            return OutputFileRef(finalName, createdUri, mimeType, size)
        } finally {
            if (!success) {
                runCatching { DocumentsContract.deleteDocument(resolver, createdUri) }
            }
        }
    }

    private fun querySafExistingNames(treeUri: Uri, parentDocId: String): Set<String> {
        val names = mutableSetOf<String>()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        runCatching {
            context.contentResolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                val idx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                if (idx >= 0) {
                    while (cursor.moveToNext()) {
                        cursor.getString(idx)?.let { names.add(it) }
                    }
                }
            }
        }
        return names
    }

    private fun writeToLegacyAppDownloads(
        stem: String,
        ext: String,
        mimeType: String,
        writer: (OutputStream) -> Unit
    ): OutputFileRef {
        val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.filesDir, "downloads")
        val targetDir = File(baseDir, "Ayo Converter").apply { mkdirs() }
        val finalName = FileFormatUtils.uniqueFileName(stem, ext) { candidate ->
            File(targetDir, candidate).exists()
        }
        val outFile = File(targetDir, finalName)
        var success = false
        try {
            outFile.outputStream().use { stream ->
                writer(stream)
                stream.flush()
            }
            success = true
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                outFile
            )
            return OutputFileRef(finalName, uri, mimeType, outFile.length())
        } finally {
            if (!success && outFile.exists()) {
                outFile.delete()
            }
        }
    }

    private fun queryUriSize(uri: Uri): Long {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else -1L
                } else -1L
            } ?: -1L
        }.getOrDefault(-1L)
    }
}
