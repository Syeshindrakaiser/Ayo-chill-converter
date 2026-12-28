package com.example.rescue

/**
 * Sub-format classification inside the [RescueKind.ARCHIVE] bucket. Pure JVM
 * (no Android imports) so it can be exercised by plain unit tests.
 *
 * Detection order: container magic bytes first, then file-name suffixes; the
 * 16-byte head read happens in [RescueBytes.headCapped] before this call.
 */
enum class ArchiveSubKind(val label: String) {
    ZIP("ZIP/JAR/APK/OOXML"),
    RAR("RAR"),
    SEVEN_Z("7-Zip"),
    TAR("TAR"),
    TAR_GZ("TAR.GZ / TGZ"),
    GZIP("gzip"),
    UNKNOWN("Unrecognized archive")
}

internal object ArchiveDetect {

    fun detect(head: ByteArray, name: String): ArchiveSubKind {
        fun sig(vararg b: Int): Boolean {
            if (head.size < b.size) return false
            for (i in b.indices) if ((head[i].toInt() and 0xFF) != b[i]) return false
            return true
        }
        val lower = name.lowercase()

        when {
            // ZIP local header / empty/spanned central-header marker
            sig(0x50, 0x4B, 0x03, 0x04) || sig(0x50, 0x4B, 0x05, 0x06) ->
                return ArchiveSubKind.ZIP
            // RAR 4.x: "Rar!\u001a\u0007\u0000"; RAR 5.x: ...\u0007\u0001\u0000
            sig(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00) ->
                return ArchiveSubKind.RAR
            sig(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00) ->
                return ArchiveSubKind.RAR
            // 7-Zip signature: 37 7A BC AF 27 1C
            sig(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C) ->
                return ArchiveSubKind.SEVEN_Z
            // gzip; a gzip stream wrapping a tar is classified by name suffix
            sig(0x1F, 0x8B) ->
                return if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz"))
                    ArchiveSubKind.TAR_GZ else ArchiveSubKind.GZIP
            // ustar magic at offset 257
            head.size >= 262 &&
                head[257] == 'u'.code.toByte() && head[258] == 's'.code.toByte() &&
                head[259] == 't'.code.toByte() && head[260] == 'a'.code.toByte() &&
                head[261] == 'r'.code.toByte() ->
                return ArchiveSubKind.TAR
        }

        return when {
            lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> ArchiveSubKind.TAR_GZ
            lower.endsWith(".tar") -> ArchiveSubKind.TAR
            lower.endsWith(".rar") -> ArchiveSubKind.RAR
            lower.endsWith(".7z") -> ArchiveSubKind.SEVEN_Z
            lower.endsWith(".gz") || lower.endsWith(".gzip") -> ArchiveSubKind.GZIP
            else -> when (RescueBytes.extension(name)) {
                "zip", "jar", "apk", "aab", "xapk", "apks", "apkm", "war", "ear",
                "cbz", "epub", "docx", "xlsx", "pptx", "odt", "ods", "odp" ->
                    ArchiveSubKind.ZIP
                else -> ArchiveSubKind.UNKNOWN
            }
        }
    }
}
