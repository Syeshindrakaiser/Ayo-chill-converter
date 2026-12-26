package com.example.converter

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Pure Kotlin text decoding, RFC-4180 CSV parsing/serialization, and XML safety helpers.
 * Mirrors and strengthens YO HYDROGEN desktop engine.py behavior:
 * - Decodes UTF-16 LE/BE BOM, UTF-8 BOM, strict UTF-8, then Windows-1252 fallback
 * - Preserves Unicode (ñ, Chinese/CJK, emojis) and leading indentation
 * - Strips illegal XML control chars when writing OOXML
 */
object TextDecoderAndCsv {

    private val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
    private val cp1252: Charset = Charset.forName("windows-1252")

    fun decodeBytes(data: ByteArray): String {
        if (data.isEmpty()) return ""
        // UTF-16 BOM LE (FF FE) or BE (FE FF)
        if (data.size >= 2) {
            val b0 = data[0].toInt() and 0xFF
            val b1 = data[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) {
                return String(data, 2, data.size - 2, Charsets.UTF_16LE)
            }
            if (b0 == 0xFE && b1 == 0xFF) {
                return String(data, 2, data.size - 2, Charsets.UTF_16BE)
            }
        }
        // UTF-8 BOM
        val startOffset = if (
            data.size >= 3 &&
            data[0] == utf8Bom[0] &&
            data[1] == utf8Bom[1] &&
            data[2] == utf8Bom[2]
        ) 3 else 0

        // Strict UTF-8 first
        try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return decoder.decode(ByteBuffer.wrap(data, startOffset, data.size - startOffset))
                .toString()
                .replace("\r\n", "\n")
                .replace("\r", "\n")
        } catch (_: CharacterCodingException) {
            // Fall back to Windows-1252
            return String(data, 0, data.size, cp1252)
                .replace("\r\n", "\n")
                .replace("\r", "\n")
        }
    }

    /**
     * Parses RFC-4180 CSV content handling quoted fields, escaped quotes (""),
     * commas inside quotes, and embedded newlines inside quotes.
     */
    fun parseCsv(text: String): List<List<String>> {
        val clean = text.removePrefix("\uFEFF")
        if (clean.isEmpty()) return emptyList()

        val rows = mutableListOf<List<String>>()
        var currentRow = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        val len = clean.length

        while (i < len) {
            val c = clean[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < len && clean[i + 1] == '"') {
                        field.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(c)
                }
            } else {
                when (c) {
                    '"' -> inQuotes = true
                    ',' -> {
                        currentRow.add(field.toString())
                        field.setLength(0)
                    }
                    '\r' -> {
                        if (i + 1 < len && clean[i + 1] == '\n') i++
                        currentRow.add(field.toString())
                        field.setLength(0)
                        rows.add(currentRow)
                        currentRow = mutableListOf()
                    }
                    '\n' -> {
                        currentRow.add(field.toString())
                        field.setLength(0)
                        rows.add(currentRow)
                        currentRow = mutableListOf()
                    }
                    else -> field.append(c)
                }
            }
            i++
        }

        if (field.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(field.toString())
            rows.add(currentRow)
        }

        return rows
    }

    /**
     * Serializes rows to UTF-8 with BOM CSV (matching engine.py so Excel opens Unicode cleanly).
     */
    fun writeCsvBytes(rows: List<List<String>>): ByteArray {
        val sb = StringBuilder()
        for (row in rows) {
            for (idx in row.indices) {
                if (idx > 0) sb.append(',')
                val value = row[idx]
                val needsQuotes = value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
                if (needsQuotes) {
                    sb.append('"')
                    sb.append(value.replace("\"", "\"\""))
                    sb.append('"')
                } else {
                    sb.append(value)
                }
            }
            sb.append("\r\n")
        }
        return utf8Bom + sb.toString().toByteArray(Charsets.UTF_8)
    }

    fun stripIllegalXmlChars(input: String): String {
        val out = StringBuilder(input.length)
        for (c in input) {
            if (c >= ' ' || c == '\t' || c == '\n' || c == '\r') {
                out.append(c)
            }
        }
        return out.toString()
    }

    fun escapeXml(input: String): String {
        val safe = stripIllegalXmlChars(input)
        val out = StringBuilder(safe.length + 16)
        for (c in safe) {
            when (c) {
                '&' -> out.append("&amp;")
                '<' -> out.append("&lt;")
                '>' -> out.append("&gt;")
                '"' -> out.append("&quot;")
                '\'' -> out.append("&apos;")
                else -> out.append(c)
            }
        }
        return out.toString()
    }

    fun excelColumnIndex(cellRef: String): Int {
        var col = 0
        for (c in cellRef) {
            if (c in 'A'..'Z') {
                col = col * 26 + (c - 'A' + 1)
            } else if (c in 'a'..'z') {
                col = col * 26 + (c - 'a' + 1)
            } else {
                break
            }
        }
        return if (col > 0) col - 1 else -1
    }

    fun excelColumnName(indexZeroBased: Int): String {
        var n = indexZeroBased + 1
        val sb = StringBuilder()
        while (n > 0) {
            val rem = (n - 1) % 26
            sb.append(('A'.code + rem).toChar())
            n = (n - 1) / 26
        }
        return sb.reverse().toString()
    }
}
