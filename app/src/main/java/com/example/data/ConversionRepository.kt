package com.example.data

import kotlinx.coroutines.flow.Flow

class ConversionRepository(private val dao: ConversionDao) {
    val allRecords: Flow<List<ConversionRecord>> = dao.observeAll()

    suspend fun insert(record: ConversionRecord): Long = dao.insert(record)

    suspend fun deleteById(id: Long) = dao.deleteById(id)

    suspend fun clearAll() = dao.clearAll()
}
