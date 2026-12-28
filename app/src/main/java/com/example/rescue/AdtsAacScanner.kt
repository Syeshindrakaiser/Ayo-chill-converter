package com.example.rescue

/** Pure ADTS AAC frame salvage: keep valid sync frames, skip corrupt blocks. */
internal object AdtsAacScanner {

    data class Scan(val bytes: ByteArray, val keptBytes: Int, val frameCount: Int)

    fun scan(data: ByteArray): Scan {
        val out = java.io.ByteArrayOutputStream()
        var kept = 0
        var frames = 0
        var i = 0
        while (i < data.size - 7) {
            if (data[i].toInt() and 0xFF != 0xFF || (data[i + 1].toInt() and 0xF0) != 0xF0) { i++; continue }
            val len = ((data[i + 3].toInt() and 0x03) shl 11) or
                ((data[i + 4].toInt() and 0xFF) shl 3) or
                (data[i + 5].toInt() ushr 5)
            if (len < 7 || len > 8192 || i + len > data.size) { i++; continue }
            out.write(data, i, len)
            kept += len; frames++; i += len
        }
        return Scan(out.toByteArray(), kept, frames)
    }
}
