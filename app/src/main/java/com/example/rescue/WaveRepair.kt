package com.example.rescue

import com.example.rescue.ByteFacts.hasPrefix

import java.io.ByteArrayOutputStream

/**
 * Pure WAV repair: parse whatever survives of the `fmt ` chunk and rebuild a
 * correct 44-byte PCM header around the recoverable sample bytes. Zeroed or
 * partially overwritten PCM stays as silence; only the container header is fixed.
 */
internal object WaveRepair {

    data class Fmt(
        val channels: Int,
        val sampleRate: Int,
        val bitsPerSample: Int,
        val pcmOffset: Int,
        val declaredPcmSize: Int
    )

    data class Rebuilt(val bytes: ByteArray, val pcmBytes: Int, val fmt: Fmt)

    private fun le32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    fun parseFmt(data: ByteArray): Fmt? {
        if (!data.hasPrefix("RIFF".toByteArray()) || data.size < 16) return null
        var channels = 1; var rate = 22050; var bits = 16
        var pcmOffset = 44; var declared = -1
        var p = 12
        while (p + 8 < data.size) {
            val id = String(data, p, 4, Charsets.US_ASCII)
            val size = le32(data, p + 4)
            when (id) {
                "fmt " -> {
                    channels = data[p + 10].toInt() and 0xFF
                    rate = le32(data, p + 12)
                    bits = data[p + 22].toInt() and 0xFF
                }
                "data" -> { pcmOffset = p + 8; declared = size; break }
            }
            if (size <= 0) break
            p += 8 + size + (size and 1)
        }
        if (channels <= 0 || channels > 8) channels = 1
        if (rate <= 0) rate = 22050
        if (bits != 16 && bits != 8 && bits != 24) bits = 16
        return Fmt(channels, rate, bits, pcmOffset, declared)
    }

    fun buildHeader(channels: Int, rate: Int, bits: Int, pcmSize: Int): ByteArray {
        val h = ByteArray(44)
        "RIFF".toByteArray().copyInto(h, 0)
        le32Into(h, 4, 36 + pcmSize)
        "WAVEfmt ".toByteArray().copyInto(h, 8)
        le32Into(h, 16, 16)
        h[20] = 1; h[21] = 0
        h[22] = channels.toByte(); h[23] = (channels shr 8).toByte()
        le32Into(h, 24, rate)
        le32Into(h, 28, rate * channels * bits / 8)
        h[32] = (channels * (bits / 8)).toByte(); h[33] = 0
        h[34] = bits.toByte(); h[35] = 0
        "data".toByteArray().copyInto(h, 36)
        le32Into(h, 40, pcmSize)
        return h
    }

    private fun le32Into(b: ByteArray, at: Int, v: Int) {
        b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte()
        b[at + 2] = (v shr 16).toByte(); b[at + 3] = (v shr 24).toByte()
    }

    /** Small-file rebuild used by tests and the audio engine fallback. */
    fun rebuild(data: ByteArray): Rebuilt? {
        val fmt = parseFmt(data) ?: return null
        val pcm = if (fmt.pcmOffset < data.size) data.copyOfRange(fmt.pcmOffset, data.size) else ByteArray(0)
        val header = buildHeader(fmt.channels, fmt.sampleRate, fmt.bitsPerSample, pcm.size)
        val out = ByteArrayOutputStream(header.size + pcm.size)
        out.write(header); out.write(pcm)
        return Rebuilt(out.toByteArray(), pcm.size, fmt)
    }
}
