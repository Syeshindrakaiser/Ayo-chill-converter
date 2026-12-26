package com.example.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "conversion_records")
data class ConversionRecord(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sourceName: String,
    val sourceExt: String,
    val targetExt: String,
    val outputNamesCsv: String,
    val outputUrisCsv: String,
    val primaryMimeType: String,
    val outputCount: Int,
    val inputSizeBytes: Long,
    val outputSizeBytes: Long,
    val durationMs: Long,
    val locationLabel: String,
    val status: String, // "COMPLETED" or "FAILED"
    val errorMessage: String? = null,
    val timestamp: Long = System.currentTimeMillis()
) {
    val isCompleted: Boolean get() = status == STATUS_COMPLETED
    val outputNames: List<String>
        get() = outputNamesCsv.split(SEPARATOR).filter { it.isNotBlank() }
    val outputUris: List<String>
        get() = outputUrisCsv.split(SEPARATOR).filter { it.isNotBlank() }

    companion object {
        const val STATUS_COMPLETED = "COMPLETED"
        const val STATUS_FAILED = "FAILED"
        const val SEPARATOR = "\u001F"
    }
}
