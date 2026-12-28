package com.example.rescue

/**
 * Pure MP3 frame salvage (no Android imports).
 *
 * Two passes:
 *  1. collect structurally valid MPEG audio headers (sync word, layer III,
 *     sane bitrate / sample-rate / frame length);
 *  2. keep the (version, bitrate index, sample-rate index) group that forms
 *     realistic frame-to-frame spacing, then keep only headers linked to a
 *     neighbour at that spacing. Random 0xFFE0 bytes inside compressed payload
 *     never chain and are dropped.
 *
 * Output spans one header to the next accepted header, so padding/estimate
 * errors do not drop bytes; garbage gaps become silence in the player.
 */
internal object Mp3FrameScanner {

    private val BITRATES_L3 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
    private val SR_MPEG1 = intArrayOf(44100, 48000, 32000, 0)
    private val SR_MPEG2 = intArrayOf(22050, 24000, 16000, 0)
    private val SR_MPEG25 = intArrayOf(11025, 12000, 8000, 0)

    data class Frame(val off: Int, val len: Int, val ver: Int, val brIdx: Int, val srIdx: Int)
    data class Scan(val bytes: ByteArray, val keptBytes: Int, val frameCount: Int)

    fun scan(data: ByteArray): Scan {
        val frames = ArrayList<Frame>()
        var i = 0
        val n = data.size
        while (i < n - 4) {
            if (data[i].toInt() and 0xFF != 0xFF || data[i + 1].toInt() and 0xE0 != 0xE0) { i++; continue }
            val b1 = data[i + 1].toInt()
            val ver = (b1 shr 3) and 3
            val layer = (b1 shr 1) and 3
            if (ver == 1 || layer != 1) { i++; continue }
            val brIdx = (data[i + 2].toInt() shr 4) and 15
            val srIdx = (data[i + 3].toInt() shr 2) and 3
            val br = BITRATES_L3[brIdx]
            val sr = when (ver) { 3 -> SR_MPEG1[srIdx]; 2 -> SR_MPEG2[srIdx]; 0 -> SR_MPEG25[srIdx]; else -> 0 }
            if (br <= 0 || sr <= 0) { i++; continue }
            val padding = data[i + 2].toInt() and 1
            val scale = if (ver == 3) 144000 else 72000
            val len = scale * br / sr + padding
            if (len < 96 || len > 65536 || i + len > n) { i++; continue }
            frames += Frame(i, len, ver, brIdx, srIdx)
            i += len
        }

        fun chainCount(list: List<Frame>): Int {
            val s = list.sortedBy { it.off }
            var count = 0
            for (k in 1 until s.size) {
                val a = s[k - 1]; val b = s[k]
                val gap = b.off - a.off
                if (gap >= 0.75 * a.len && gap <= 1.6 * b.len) count++
            }
            return count
        }

        val best = frames.groupBy { Triple(it.ver, it.brIdx, it.srIdx) }
            .maxByOrNull { chainCount(it.value) }
            ?.value
            ?.sortedBy { it.off }
            .orEmpty()

        val linked = BooleanArray(best.size)
        for (k in best.indices) {
            val a = best[k]
            if (k + 1 < best.size) {
                val b = best[k + 1]; val gap = b.off - a.off
                if (gap >= 0.75 * a.len && gap <= 1.6 * b.len) { linked[k] = true; linked[k + 1] = true }
            }
            if (k > 0) {
                val c = best[k - 1]; val gap = a.off - c.off
                if (gap >= 0.75 * c.len && gap <= 1.6 * a.len) { linked[k] = true; linked[k - 1] = true }
            }
        }

        val out = java.io.ByteArrayOutputStream()
        var kept = 0
        for (k in best.indices) {
            if (!linked[k]) continue
            val a = best[k]
            val end = minOf(n, a.off + a.len)
            if (end <= a.off) continue
            out.write(data, a.off, end - a.off)
            kept += end - a.off
        }
        return Scan(out.toByteArray(), kept, linked.count { it })
    }
}
