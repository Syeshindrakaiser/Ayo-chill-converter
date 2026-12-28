package com.example.rescue

/**
 * Pure result model for the salvage cores (no Android types), so algorithms can
 * be unit tested on the JVM. The Android layer maps [CoreArtifact] entries onto
 * [com.example.converter.OutputStorage] through [RescueManager].
 */
internal data class CoreArtifact(
    val label: String,
    val fileName: String,
    val mime: String,
    val bytes: ByteArray,
    val partial: Boolean = false
) {
    override fun equals(other: Any?): Boolean = this === other ||
        (other is CoreArtifact && fileName == other.fileName && bytes.contentEquals(other.bytes))
    override fun hashCode(): Int = 31 * fileName.hashCode() + bytes.contentHashCode()
}

internal data class CoreResult(
    val outputs: List<CoreArtifact>,
    val fraction: Double,
    val lines: List<String>,
    val note: String = ""
)

internal object CoreLog {
    fun line(step: String, detail: String? = null): String =
        if (detail.isNullOrBlank()) "• $step" else "• $step — $detail"
}
