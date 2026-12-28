package com.example.rescue

import android.net.Uri

/**
 * Android-facing rescue result models. The pure cores in this package produce
 * [CoreArtifact]; [RescueManager] maps those onto storage-backed URIs here.
 * No `typealias` aliasing the result type (older compilers rejected nested
 * typealiases); engines return [EngineResult] directly.
 */
enum class RescueKind(val label: String) {
    IMAGE("Image"),
    AUDIO("Audio"),
    VIDEO("Video"),
    ARCHIVE("Archive"),
    DOCUMENT("Document"),
    TEXT("Text"),
    UNKNOWN("Unknown file")
}

data class SalvagedOutput(
    val label: String,
    val fileName: String,
    val uri: Uri,
    val mimeType: String,
    val sizeBytes: Long,
    val openable: Boolean = true
)

data class RescueReport(
    val kind: RescueKind,
    val originalName: String,
    val originalSizeBytes: Long,
    val salvagedFraction: Double,
    val logLines: List<String>,
    val outputs: List<SalvagedOutput>,
    val note: String = ""
)

data class EngineResult(
    val outputs: List<SalvagedOutput>,
    val fraction: Double,
    val lines: List<String>,
    val note: String = ""
)

internal object RescueLog {
    fun line(step: String, detail: String? = null): String =
        if (detail.isNullOrBlank()) "• $step" else "• $step — $detail"
}
