package com.example.rescue

import android.net.Uri
import java.io.File

/** Source reference handed to engines; the original Uri bytes are never modified. */
internal data class FileRef(
    val file: File,
    val stem: String,
    val originalName: String,
    val originalUri: Uri,
    val originalSizeBytes: Long
)
