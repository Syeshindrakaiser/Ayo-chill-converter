package com.example.rescue

/**
 * Pure byte-level helpers shared by every engine. No Android imports, so the
 * same logic runs under plain JVM unit tests.
 */
internal object ByteFacts {

    /** Byte-array prefix check (stdlib has no ByteArray.startsWith). */
    fun ByteArray.hasPrefix(prefix: ByteArray): Boolean {
        if (size < prefix.size) return false
        for (i in prefix.indices) if (this[i] != prefix[i]) return false
        return true
    }

    /** Every non-overlapping offset where [sig] occurs. */
    fun indexOfAll(data: ByteArray, sig: ByteArray): List<Int> {
        val out = ArrayList<Int>()
        if (sig.isEmpty() || data.size < sig.size) return out
        outer@ for (i in 0..data.size - sig.size) {
            for (j in sig.indices) if (data[i + j] != sig[j]) continue@outer
            out.add(i)
        }
        return out
    }

    /** Last offset of [sig], or -1 when absent. */
    fun lastIndexOfSig(data: ByteArray, sig: ByteArray): Int {
        val all = indexOfAll(data, sig)
        return if (all.isEmpty()) -1 else all.last()
    }

    /**
     * Human-readable runs out of a damaged binary/container: keeps printable
     * ASCII and high bytes (UTF-8 / Windows-1252 text), drops NUL and control
     * noise. Bounded by [maxChars].
     */
    fun extractReadableText(data: ByteArray, maxChars: Int = RescueLimits.MAX_TEXT_CHARS): String {
        val sb = StringBuilder()
        val run = StringBuilder()
        for (byte in data) {
            val c = byte.toInt() and 0xFF
            val printable = c in 32..126 || c == 9 || c == 10 || c == 13 || c in 0xC0..0xFF
            if (printable) {
                run.append(c.toChar())
            } else {
                if (run.length >= 4) {
                    sb.append(run).append('\n')
                    if (sb.length > maxChars) break
                }
                run.clear()
            }
        }
        if (run.length >= 4) sb.append(run)
        return sb.toString()
            .replace(Regex("[ \\t]{3,}"), " ")
            .trim()
            .take(maxChars)
    }
}
