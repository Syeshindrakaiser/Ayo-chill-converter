package com.example.packettracer

import org.bouncycastle.crypto.engines.TwofishEngine
import org.bouncycastle.crypto.modes.CBCBlockCipher
import org.bouncycastle.crypto.modes.EAXBlockCipher
import org.bouncycastle.crypto.paddings.PaddedBufferedBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.BufferedWriter
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterReader
import java.io.OutputStreamWriter
import java.io.Reader
import java.io.StringReader
import java.io.Writer
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import javax.xml.parsers.SAXParser
import javax.xml.parsers.SAXParserFactory

/**
 * Result of offline Packet Tracer (.pka / .pkt) decryption & sanitization.
 *
 * Implements the MIT-licensed cisco-pka-to-xml / pka2xml decryption pipeline
 * purely offline using Bouncy Castle (Twofish + EAX) and standard zlib.
 *
 * Uses streaming SAX sanitization (zero DOM allocation) so large CCNA Mega Labs
 * stay well within Android's heap limit.
 */
sealed interface PacketTracerDecodeResult {
    data class Success(
        val sanitizedXml: String,
        val rawByteCount: Int,
        val rawXmlCharCount: Int,
        val pipelineUsed: String,
        val isActivity: Boolean,
        val strippedSections: List<String>,
        val sanitizedXmlFile: File? = null,
        val sanitizedXmlTotalChars: Int = sanitizedXml.length,
        val instructionPixmaps: Map<String, String> = emptyMap()
    ) : PacketTracerDecodeResult

    data class Failure(
        val fileName: String,
        val fileSizeBytes: Long,
        val stage: String,
        val message: String,
        val technicalDetail: String
    ) : PacketTracerDecodeResult {
        fun copyableReport(): String = buildString {
            appendLine("Packet Tracer Decode Error")
            appendLine("File: $fileName")
            appendLine("Size: $fileSizeBytes bytes")
            appendLine("Stage: $stage")
            appendLine("Reason: $message")
            if (technicalDetail.isNotBlank()) {
                appendLine("Diagnostics: $technicalDetail")
            }
        }.trim()
    }
}

object PacketTracerCrypto {

    private val KEY_MODERN = ByteArray(16) { 137.toByte() } // 0x89 * 16
    private val IV_MODERN = ByteArray(16) { 16.toByte() }   // 0x10 * 16

    /**
     * Keep full sanitized XML in memory only when small (<= 1.5 MB).
     * Larger files spill directly to a temporary cache file during streaming sanitization
     * while retaining a bounded preview for the XML viewer tab.
     */
    private const val MAX_IN_MEMORY_XML_CHARS = 1_500_000
    private const val XML_PREVIEW_CHARS = 200_000

    private val SKIPPED_ACTIVITY_CHILDREN = setOf(
        "COMPARISONS",
        "INITIALSETUP",
        "LOCKINGTREE",
        "VARIABLE_MANAGER",
        "OVERALL_INCOMPLETE_FEEDBACK",
        "OVERALL_COMPLETE_FEEDBACK",
        "DYNAMIC_PERCENTAGE_FEEDBACK",
        "USER_PROFILE_LOCKED",
        "USER_PROFILE_NOGUEST",
        "COMPONENT_LIST",
        "CLEAN_ACTIVITY",
        "SCRIPT_MODULE",
        "AUTHOR",
        "CEPS"
    )

    private val SKIPPED_SENSITIVE_TAGS = setOf(
        "ANSWERNETWORK",
        "ANSWER_NETWORK",
        "INITIALNETWORK",
        "INITIALSETUP",
        "COMPARISONS",
        "COMPARISONTREE",
        "COMPARISON_TREE",
        "ASSESSMENT",
        "ASSESSMENTITEMS",
        "ASSESSMENT_ITEMS",
        "ACTIVITYPASS",
        "ACTIVITY_PASSWORD",
        "UNLOCK_PASSWORD",
        "PASSWORD",
        "PASSWD",
        "MU_PASSWORD",
        "WPA_EAP_PASSWORD",
        "USERPASSWORD",
        "ADMINPASSWORD",
        "ENABLEPASS",
        "ENABLESECRET",
        "SECRET",
        "PASS_HASH",
        "PASSWORD_HASH",
        "AUTH_PASSWORD",
        "WPA_PSK",
        "WEP_KEY",
        "RSA_KEY",
        "TEMP_RSA_KEY",
        "PRE_SHARED_KEY",
        "PPPOE_PASSWORD",
        "TACACS_KEY",
        "RADIUS_KEY",
        "LOCKING",
        "LOCKING_DATA",
        "LOCKINGTREE",
        "LOCK_SETTINGS",
        "INTERFACE_LOCK",
        "NODE_LOCKING",
        "TARGET_NETWORK",
        "CHECK_ITEMS",
        "CONFORMANCE"
    )

    private val SENSITIVE_ATTR_REGEX = Regex(
        pattern = """(?:password|passwd|secret|psk|pass_hash|authkey|auth_key)""",
        option = RegexOption.IGNORE_CASE
    )

    private val IOS_SECRET_PATTERNS = listOf(
        Regex("""(?im)(^\s*)(enable\s+(?:secret|password)(?:\s+\d+)?\s+)(.+)""") to "$1$2[REDACTED]",
        Regex("""(?im)(^\s*)(username\s+\S+(?:\s+privilege\s+\d+)?\s+(?:secret|password)(?:\s+\d+)?\s+)(.+)""") to "$1$2[REDACTED]",
        Regex("""(?im)(^\s*)(password(?:\s+\d+)?\s+)(.+)""") to "$1$2[REDACTED]",
        Regex("""(?im)(^\s*)(secret(?:\s+\d+)?\s+)(.+)""") to "$1$2[REDACTED]",
        Regex("""(?im)(^\s*)(crypto\s+isakmp\s+key\s+)(\S+)(.*)""") to "$1$2[REDACTED]$4",
        Regex("""(?im)(^\s*)(snmp-server\s+community\s+)(\S+)(.*)""") to "$1$2[REDACTED]$4",
        Regex("""(?im)(^\s*)(key-string\s+(?:\d+\s+)?)(.+)""") to "$1$2[REDACTED]",
        Regex("""(?im)(^\s*)(wpa-psk\s+(?:ascii|hex)\s+(?:\d+\s+)?)(.+)""") to "$1$2[REDACTED]",
        Regex("""(?im)(^\s*)((?:tacacs-server|radius-server)\s+key(?:\s+\d+)?\s+)(.+)""") to "$1$2[REDACTED]",
        Regex("""(?im)(^\s*)(ip\s+ospf\s+message-digest-key\s+\d+\s+md5(?:\s+\d+)?\s+)(.+)""") to "$1$2[REDACTED]"
    )

    internal fun sanitizeIosConfigLine(line: String): String {
        var out = line
        for ((regex, replacement) in IOS_SECRET_PATTERNS) {
            out = regex.replace(out, replacement)
        }
        return out
    }

    private class NotPacketTracerXmlException(message: String) : Exception(message)

    fun decodeBytes(
        raw: ByteArray,
        fileName: String,
        cacheDir: File? = null
    ): PacketTracerDecodeResult {
        if (raw.isEmpty()) {
            return PacketTracerDecodeResult.Failure(
                fileName = fileName,
                fileSizeBytes = 0L,
                stage = "Input Validation",
                message = "The selected file is empty (0 bytes).",
                technicalDetail = "No bytes available to decrypt."
            )
        }

        // 0. Check if already plaintext XML (some legacy/unencrypted .pkt exports)
        val trimmedHead = raw.copyOfRange(0, minOf(raw.size, 256))
            .toString(Charsets.UTF_8)
            .trimStart('\uFEFF')
            .trimStart()
        if (trimmedHead.startsWith("<?xml", ignoreCase = true) ||
            trimmedHead.startsWith("<PACKETTRACER", ignoreCase = true)
        ) {
            return sanitizeStreamToResult(
                xmlStreamFactory = { ByteArrayInputStream(raw) },
                rawByteCount = raw.size,
                pipeline = "Plaintext XML",
                fileName = fileName,
                cacheDir = cacheDir
            )
        }

        val diagnostics = mutableListOf<String>()

        // 1. Modern Packet Tracer (5.3.3 - 9.x): Stage1 -> Twofish-EAX -> Stage2 -> qUncompress
        val modernDecrypted = try {
            decryptModernToStage2(raw)
        } catch (err: Throwable) {
            diagnostics.add("Twofish-EAX: ${err::class.java.simpleName}: ${err.message}")
            null
        }

        if (modernDecrypted != null) {
            val (stage2, m) = modernDecrypted
            val res = sanitizeZlibToResult(
                data = stage2,
                length = m,
                rawByteCount = raw.size,
                pipeline = "Twofish-128-EAX + qUncompress",
                fileName = fileName,
                cacheDir = cacheDir,
                allowFallbackOnNotPt = true
            )
            if (res != null) return res
            diagnostics.add("Twofish-EAX: Decompressed payload is not Packet Tracer XML.")
        }

        // 2. Legacy fallback (PT < 5.3.3): Twofish-CBC with 0x89 key / 0x10 IV
        val legacyDecrypted = try {
            decryptLegacyToZlib(raw)
        } catch (err: Throwable) {
            diagnostics.add("Legacy Twofish-CBC: ${err::class.java.simpleName}: ${err.message}")
            null
        }

        if (legacyDecrypted != null) {
            val (out, len) = legacyDecrypted
            val res = sanitizeZlibToResult(
                data = out,
                length = len,
                rawByteCount = raw.size,
                pipeline = "Legacy Twofish-CBC + qUncompress",
                fileName = fileName,
                cacheDir = cacheDir,
                allowFallbackOnNotPt = true
            )
            if (res != null) return res
            diagnostics.add("Legacy Twofish-CBC: Decompressed payload is not Packet Tracer XML.")
        }

        // 3. Legacy PT 4.1 - 5.3.2 XOR + qUncompress
        val legacyXor = try {
            val n = raw.size
            if (n > 6) {
                val cand = ByteArray(n) { i -> (raw[i].toInt() xor ((n - i) and 0xFF)).toByte() }
                val cmf = cand[4].toInt() and 0xFF
                val flg = cand[5].toInt() and 0xFF
                val expSize = ((cand[0].toInt() and 0xFF) shl 24) or
                    ((cand[1].toInt() and 0xFF) shl 16) or
                    ((cand[2].toInt() and 0xFF) shl 8) or
                    (cand[3].toInt() and 0xFF)
                if (expSize in 1..128 * 1024 * 1024 && cmf == 0x78 && ((cmf shl 8) or flg) % 31 == 0) cand else null
            } else {
                null
            }
        } catch (err: Throwable) {
            diagnostics.add("Legacy XOR: ${err::class.java.simpleName}: ${err.message}")
            null
        }
        if (legacyXor != null) {
            val res = sanitizeZlibToResult(
                data = legacyXor,
                length = legacyXor.size,
                rawByteCount = raw.size,
                pipeline = "Legacy XOR + qUncompress",
                fileName = fileName,
                cacheDir = cacheDir,
                allowFallbackOnNotPt = true
            )
            if (res != null) return res
            diagnostics.add("Legacy XOR: Decompressed payload is not Packet Tracer XML.")
        }

        return PacketTracerDecodeResult.Failure(
            fileName = fileName,
            fileSizeBytes = raw.size.toLong(),
            stage = "Decryption & Decompression",
            message = "Could not decrypt this Packet Tracer file. It may be corrupted, unsupported, or not a valid .pka/.pkt archive.",
            technicalDetail = diagnostics.joinToString("\n")
        )
    }

    private fun decryptModernToStage2(raw: ByteArray): Pair<ByteArray, Int> {
        val n = raw.size
        val stage1 = ByteArray(n) { i ->
            (raw[n - 1 - i].toInt() xor ((n - i * n) and 0xFF)).toByte()
        }
        val eax = EAXBlockCipher(TwofishEngine())
        eax.init(false, AEADParameters(KeyParameter(KEY_MODERN), 128, IV_MODERN))
        val decrypted = ByteArray(eax.getOutputSize(stage1.size))
        var len = eax.processBytes(stage1, 0, stage1.size, decrypted, 0)
        len += eax.doFinal(decrypted, len)
        require(len > 6) { "Decompressed buffer too short ($len bytes) for Qt qCompress header." }

        // Transform in place to avoid holding an extra decrypted buffer copy
        val m = len
        for (i in 0 until m) {
            decrypted[i] = (decrypted[i].toInt() xor ((m - i) and 0xFF)).toByte()
        }
        return decrypted to m
    }

    private fun decryptLegacyToZlib(raw: ByteArray): Pair<ByteArray, Int> {
        val cipher = PaddedBufferedBlockCipher(CBCBlockCipher(TwofishEngine()))
        cipher.init(false, ParametersWithIV(KeyParameter(KEY_MODERN), IV_MODERN))
        val out = ByteArray(cipher.getOutputSize(raw.size))
        var len = cipher.processBytes(raw, 0, raw.size, out, 0)
        len += cipher.doFinal(out, len)
        require(len > 6) { "Decompressed buffer too short ($len bytes) for Qt qCompress header." }
        return out to len
    }

    private fun sanitizeZlibToResult(
        data: ByteArray,
        length: Int,
        rawByteCount: Int,
        pipeline: String,
        fileName: String,
        cacheDir: File?,
        allowFallbackOnNotPt: Boolean
    ): PacketTracerDecodeResult? {
        if (length <= 6) {
            return if (allowFallbackOnNotPt) null else PacketTracerDecodeResult.Failure(
                fileName = fileName,
                fileSizeBytes = rawByteCount.toLong(),
                stage = "Decryption & Decompression",
                message = "Decompressed buffer too short ($length bytes) for Qt qCompress header.",
                technicalDetail = "Invalid qCompress payload."
            )
        }

        val inflater = Inflater()
        return try {
            val zis = InflaterInputStream(ByteArrayInputStream(data, 4, length - 4), inflater, 65536)
            val result = sanitizeStreamInternal(
                inputStream = zis,
                rawByteCount = rawByteCount,
                pipeline = pipeline,
                cacheDir = cacheDir
            )
            result
        } catch (_: NotPacketTracerXmlException) {
            if (allowFallbackOnNotPt) null else PacketTracerDecodeResult.Failure(
                fileName = fileName,
                fileSizeBytes = rawByteCount.toLong(),
                stage = "XML Sanitization",
                message = "Decompressed payload is not Packet Tracer XML.",
                technicalDetail = "Root element did not start with PACKETTRACER."
            )
        } catch (e: OutOfMemoryError) {
            System.gc()
            PacketTracerDecodeResult.Failure(
                fileName = fileName,
                fileSizeBytes = rawByteCount.toLong(),
                stage = "XML Sanitization",
                message = "This Packet Tracer file ran out of device memory while opening.",
                technicalDetail = "${e::class.java.simpleName}: ${e.message}"
            )
        } catch (e: Throwable) {
            PacketTracerDecodeResult.Failure(
                fileName = fileName,
                fileSizeBytes = rawByteCount.toLong(),
                stage = "XML Sanitization",
                message = "Decrypted bytes could not be parsed as valid Packet Tracer XML.",
                technicalDetail = "${e::class.java.simpleName}: ${e.message}"
            )
        } finally {
            inflater.end()
        }
    }

    private fun sanitizeStreamToResult(
        xmlStreamFactory: () -> java.io.InputStream,
        rawByteCount: Int,
        pipeline: String,
        fileName: String,
        cacheDir: File?
    ): PacketTracerDecodeResult = try {
        xmlStreamFactory().use { stream ->
            sanitizeStreamInternal(stream, rawByteCount, pipeline, cacheDir)
        }
    } catch (e: OutOfMemoryError) {
        System.gc()
        PacketTracerDecodeResult.Failure(
            fileName = fileName,
            fileSizeBytes = rawByteCount.toLong(),
            stage = "XML Sanitization",
            message = "This Packet Tracer file ran out of device memory while opening.",
            technicalDetail = "${e::class.java.simpleName}: ${e.message}"
        )
    } catch (e: Throwable) {
        PacketTracerDecodeResult.Failure(
            fileName = fileName,
            fileSizeBytes = rawByteCount.toLong(),
            stage = "XML Sanitization",
            message = "Decrypted bytes could not be parsed as valid Packet Tracer XML.",
            technicalDetail = "${e::class.java.simpleName}: ${e.message}"
        )
    }

    private fun sanitizeStreamInternal(
        inputStream: java.io.InputStream,
        rawByteCount: Int,
        pipeline: String,
        cacheDir: File?
    ): PacketTracerDecodeResult.Success {
        val safeReader = XmlSafeReader(inputStream.bufferedReader(Charsets.UTF_8))
        val sink = BoundedXmlSink(
            maxInMemoryChars = MAX_IN_MEMORY_XML_CHARS,
            previewLimitChars = XML_PREVIEW_CHARS,
            cacheDir = cacheDir
        )
        val handler = SanitizingSaxHandler(sink)

        try {
            val parser = newSafeSaxParser()
            parser.parse(InputSource(safeReader), handler)
            sink.flush()

            if (!handler.sawRoot) {
                sink.deleteTempFile()
                throw NotPacketTracerXmlException("Empty XML document.")
            }

            val totalChars = sink.totalChars
            val preview = sink.buildPreview()
            val tempFile = sink.spillFile

            return PacketTracerDecodeResult.Success(
                sanitizedXml = preview,
                rawByteCount = rawByteCount,
                rawXmlCharCount = safeReader.rawCharsRead,
                pipelineUsed = pipeline,
                isActivity = handler.isActivity,
                strippedSections = handler.stripped.toList(),
                sanitizedXmlFile = tempFile,
                sanitizedXmlTotalChars = totalChars,
                instructionPixmaps = handler.instructionPixmaps.toMap()
            )
        } catch (t: Throwable) {
            sink.closeQuietly()
            sink.deleteTempFile()
            throw t
        } finally {
            sink.closeQuietly()
        }
    }

    internal fun newSafeSaxParser(): SAXParser {
        val spf = SAXParserFactory.newInstance().apply {
            isNamespaceAware = false
            isValidating = false
            // Android's Expat SAXParserFactory may reject Xerces-specific URIs, so apply best-effort.
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            runCatching { isXIncludeAware = false }
        }
        return spf.newSAXParser()
    }

    internal fun isValidXmlChar(code: Int): Boolean =
        code == 0x9 || code == 0xA || code == 0xD || (code in 0x20..0xD7FF) || (code in 0xE000..0xFFFD)

    internal fun stripInvalidXmlChars(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            if (isValidXmlChar(ch.code)) sb.append(ch)
        }
        return sb.toString()
    }

    /**
     * Streaming Reader that strips invalid XML 1.0 control characters on the fly
     * with zero extra full-document string allocations.
     */
    private class XmlSafeReader(input: Reader) : FilterReader(input) {
        var rawCharsRead: Int = 0
            private set

        override fun read(): Int {
            while (true) {
                val c = super.read()
                if (c == -1) return -1
                rawCharsRead++
                if (isValidXmlChar(c)) return c
            }
        }

        override fun read(cbuf: CharArray, off: Int, len: Int): Int {
            val n = super.read(cbuf, off, len)
            if (n <= 0) return n
            rawCharsRead += n
            var writeIdx = off
            val end = off + n
            for (readIdx in off until end) {
                val ch = cbuf[readIdx]
                if (isValidXmlChar(ch.code)) {
                    if (writeIdx != readIdx) cbuf[writeIdx] = ch
                    writeIdx++
                }
            }
            val written = writeIdx - off
            // Avoid returning 0 when non-EOF (would violate Reader contract)
            return if (written == 0) read(cbuf, off, len) else written
        }
    }

    /**
     * Writes sanitized XML into memory while small, and transparently spills to a temp file
     * once the output exceeds [maxInMemoryChars], keeping only a bounded preview string.
     */
    private class BoundedXmlSink(
        private val maxInMemoryChars: Int,
        private val previewLimitChars: Int,
        private val cacheDir: File?
    ) : Writer() {
        private var inMemory: StringBuilder? = StringBuilder(65536)
        private val previewBuf = StringBuilder(minOf(65536, previewLimitChars))
        private var fileWriter: BufferedWriter? = null
        var spillFile: File? = null
            private set
        var totalChars: Int = 0
            private set

        private fun ensureSpilledIfNeeded(extraChars: Int) {
            if (fileWriter != null) return
            if (totalChars + extraChars <= maxInMemoryChars) return
            val existing = inMemory ?: return
            val dir = cacheDir?.takeIf { it.isDirectory || it.mkdirs() }
            val file = File.createTempFile("pt_sanitized_", ".xml", dir)
            val writer = BufferedWriter(OutputStreamWriter(FileOutputStream(file), Charsets.UTF_8), 65536)
            writer.write(existing.toString())
            if (previewBuf.isEmpty()) {
                val copyLen = minOf(existing.length, previewLimitChars)
                previewBuf.append(existing, 0, copyLen)
            }
            existing.setLength(0)
            inMemory = null
            spillFile = file
            fileWriter = writer
        }

        override fun write(cbuf: CharArray, off: Int, len: Int) {
            if (len <= 0) return
            ensureSpilledIfNeeded(len)
            val fw = fileWriter
            if (fw != null) {
                fw.write(cbuf, off, len)
                if (previewBuf.length < previewLimitChars) {
                    val take = minOf(len, previewLimitChars - previewBuf.length)
                    previewBuf.append(cbuf, off, take)
                }
            } else {
                inMemory?.append(cbuf, off, len)
            }
            totalChars += len
        }

        override fun write(str: String) {
            if (str.isEmpty()) return
            ensureSpilledIfNeeded(str.length)
            val fw = fileWriter
            if (fw != null) {
                fw.write(str)
                if (previewBuf.length < previewLimitChars) {
                    val take = minOf(str.length, previewLimitChars - previewBuf.length)
                    previewBuf.append(str, 0, take)
                }
            } else {
                inMemory?.append(str)
            }
            totalChars += str.length
        }

        override fun write(c: Int) {
            ensureSpilledIfNeeded(1)
            val ch = c.toChar()
            val fw = fileWriter
            if (fw != null) {
                fw.write(c)
                if (previewBuf.length < previewLimitChars) {
                    previewBuf.append(ch)
                }
            } else {
                inMemory?.append(ch)
            }
            totalChars += 1
        }

        fun buildPreview(): String {
            val mem = inMemory
            if (mem != null) return mem.toString()
            val totalKb = totalChars / 1024
            val previewKb = previewBuf.length / 1024
            return buildString(previewBuf.length + 220) {
                append(previewBuf)
                append("\n\n<!-- On-screen preview truncated at ")
                append(previewKb)
                append(" KB to keep the viewer responsive.\n")
                append("     Full sanitized XML (")
                append(totalKb)
                append(" KB) is preserved — tap Copy or Save XML to save, share, or copy all parts. -->")
            }
        }

        override fun flush() {
            fileWriter?.flush()
        }

        override fun close() {
            fileWriter?.close()
            fileWriter = null
        }

        fun closeQuietly() {
            runCatching { fileWriter?.close() }
            fileWriter = null
        }

        fun deleteTempFile() {
            spillFile?.let { runCatching { it.delete() } }
            spillFile = null
        }
    }

    /**
     * Step 6 Read-Only & Security Boundary (streaming SAX):
     * Never expose or export the answer network, scoring comparisons, locking data, or activity password.
     */
    private class SanitizingSaxHandler(
        private val out: Writer
    ) : DefaultHandler() {
        var sawRoot = false
            private set
        var isActivity = false
            private set
        val stripped = linkedSetOf<String>()
        val instructionPixmaps = linkedMapOf<String, String>()

        private val stack = ArrayList<String>(16)
        private var skipDepth = 0
        private var keptCurrentNetwork = false
        private var pt5Depth = -1 // stack index of the kept PACKETTRACER5 (0 if standalone, 1 if inside activity)
        private var inConfigLine = false
        private val configLineBuf = StringBuilder(128)
        private var collectingPixmap = false
        private var pixmapEntryDepth = 0
        private var pixmapSubTag: String? = null
        private val pixmapPathBuf = StringBuilder()
        private val pixmapContentBuf = StringBuilder()
        private var pixmapTotalChars = 0

        override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
            InputSource(StringReader(""))

        override fun startDocument() {
            out.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        }

        override fun startElement(
            uri: String?,
            localName: String?,
            qName: String?,
            attributes: Attributes?
        ) {
            val name = (qName?.takeIf { it.isNotEmpty() } ?: localName.orEmpty())
            if (name.isEmpty()) return

            if (skipDepth > 0) {
                if (collectingPixmap) {
                    val upper = name.uppercase()
                    if (pixmapEntryDepth == 0 && (upper == "IMAGE" || upper == "FILE" || upper == "RESOURCE")) {
                        pixmapEntryDepth = skipDepth
                        pixmapPathBuf.setLength(0)
                        pixmapContentBuf.setLength(0)
                        pixmapSubTag = null
                    } else if (pixmapEntryDepth > 0 && skipDepth == pixmapEntryDepth + 1) {
                        when (upper) {
                            "IMAGE_PATH", "PATH", "NAME", "FILENAME", "FILE_NAME" -> {
                                pixmapPathBuf.setLength(0)
                                pixmapSubTag = "PATH"
                            }
                            "IMAGE_CONTENT", "CONTENT", "DATA", "TEXT", "IMAGE_DATA" -> {
                                pixmapContentBuf.setLength(0)
                                pixmapSubTag = "CONTENT"
                            }
                            else -> pixmapSubTag = null
                        }
                    }
                }
                skipDepth++
                return
            }

            val depth = stack.size
            if (depth == 0) {
                if (!name.startsWith("PACKETTRACER", ignoreCase = true)) {
                    throw NotPacketTracerXmlException("Root element '$name' is not Packet Tracer XML.")
                }
                sawRoot = true
                isActivity = name.equals("PACKETTRACER5_ACTIVITY", ignoreCase = true)
                if (!isActivity) {
                    pt5Depth = 0
                }
                writeStartTag(name, attributes, keepOnlyEnabled = false)
                stack.add(name)
                return
            }

            if (isActivity) {
                if (depth == 1) {
                    when (name) {
                        "PACKETTRACER5" -> {
                            if (!keptCurrentNetwork) {
                                keptCurrentNetwork = true
                                pt5Depth = 1
                            } else {
                                stripped.add("ANSWER_NETWORK")
                                skipDepth = 1
                                return
                            }
                        }
                        in SKIPPED_ACTIVITY_CHILDREN -> {
                            stripped.add(name)
                            skipDepth = 1
                            return
                        }
                        "OPTIONS" -> {
                            stripped.add("ACTIVITY_OPTIONS")
                            skipDepth = 1
                            return
                        }
                        "ACTIVITY" -> {
                            if (attributes != null) {
                                for (i in 0 until attributes.length) {
                                    val attr = attributes.getQName(i)
                                    if (attr != "ENABLED" && (attr.contains("PASS", ignoreCase = true) || attr == "VALUE")) {
                                        stripped.add("ACTIVITY_$attr")
                                    }
                                }
                            }
                            writeStartTag(name, attributes, keepOnlyEnabled = true)
                            stack.add(name)
                            return
                        }
                    }
                } else if (depth == 2 && stack[1] == "ACTIVITY" && name != "INSTRUCTIONS") {
                    stripped.add(name)
                    skipDepth = 1
                    collectingPixmap = name.equals("IMAGES", true) ||
                        name.equals("RESOURCES", true) ||
                        name.equals("PIXMAPBANK", true)
                    return
                }
            }

            val upper = name.uppercase()
            if (upper in SKIPPED_SENSITIVE_TAGS) {
                stripped.add(upper)
                skipDepth = 1
                return
            }

            // Internal password/lock & heavy non-topology asset stripping inside the kept PACKETTRACER5
            if (pt5Depth >= 0 && depth > pt5Depth) {
                val rel = depth - pt5Depth
                when {
                    rel == 1 && (name == "SCRIPT_MODULE" || name == "PIXMAPBANK" || name == "MOVIEBANK") -> {
                        stripped.add(name)
                        skipDepth = 1
                        if (name == "PIXMAPBANK") collectingPixmap = true
                        return
                    }
                    rel == 2 && name == "SCRIPT_MODULE_MANAGER" && stack[pt5Depth + 1] == "OPTIONS" -> {
                        stripped.add("SCRIPT_MODULE_MANAGER")
                        skipDepth = 1
                        return
                    }
                    rel == 2 && name == "PASS" && stack[pt5Depth + 1] == "OPTIONS" -> {
                        stripped.add("OPTIONS_PASS")
                        skipDepth = 1
                        return
                    }
                    rel == 3 && name == "TRUSTED_PUBLISHERS" && stack[pt5Depth + 1] == "OPTIONS" && stack[pt5Depth + 2] == "IPC_MANAGER" -> {
                        stripped.add("TRUSTED_PUBLISHERS")
                        skipDepth = 1
                        return
                    }
                    rel == 5 && name == "LOCK_SETTINGS" &&
                        stack[pt5Depth + 1] == "NETWORK" &&
                        stack[pt5Depth + 2] == "DEVICES" &&
                        stack[pt5Depth + 3] == "DEVICE" &&
                        stack[pt5Depth + 4] == "ENGINE" -> {
                        stripped.add("LOCK_SETTINGS")
                        skipDepth = 1
                        return
                    }
                }
            }

            val parentUpper = stack.lastOrNull()?.uppercase()
            inConfigLine = upper == "LINE" && (parentUpper == "RUNNINGCONFIG" || parentUpper == "STARTUPCONFIG")
            if (inConfigLine) {
                configLineBuf.setLength(0)
            }

            writeStartTag(name, attributes, keepOnlyEnabled = false)
            stack.add(name)
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (skipDepth > 0) {
                if (collectingPixmap && pixmapTotalChars < 4_000_000 && length > 0) {
                    when (pixmapSubTag) {
                        "PATH" -> if (pixmapPathBuf.length < 512) pixmapPathBuf.append(ch, start, length)
                        "CONTENT" -> if (pixmapContentBuf.length < 2_000_000) pixmapContentBuf.append(ch, start, length)
                    }
                }
                return
            }
            if (length <= 0) return
            if (inConfigLine) {
                configLineBuf.append(ch, start, length)
                return
            }
            writeEscapedText(ch, start, length)
        }

        override fun ignorableWhitespace(ch: CharArray, start: Int, length: Int) {
            if (skipDepth > 0 || length <= 0) return
            if (inConfigLine) {
                configLineBuf.append(ch, start, length)
                return
            }
            writeEscapedText(ch, start, length)
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            if (skipDepth > 0) {
                skipDepth--
                if (collectingPixmap) {
                    if (pixmapEntryDepth > 0 && skipDepth == pixmapEntryDepth + 1) {
                        pixmapSubTag = null
                    } else if (pixmapEntryDepth > 0 && skipDepth == pixmapEntryDepth) {
                        flushPixmapEntry()
                        pixmapEntryDepth = 0
                        pixmapSubTag = null
                    }
                    if (skipDepth == 0) {
                        collectingPixmap = false
                        pixmapEntryDepth = 0
                        pixmapSubTag = null
                    }
                }
                return
            }
            if (inConfigLine) {
                inConfigLine = false
                if (configLineBuf.isNotEmpty()) {
                    val masked = sanitizeIosConfigLine(configLineBuf.toString())
                    val arr = masked.toCharArray()
                    writeEscapedText(arr, 0, arr.size)
                    configLineBuf.setLength(0)
                }
            }
            val name = (qName?.takeIf { it.isNotEmpty() } ?: localName.orEmpty())
            if (stack.isNotEmpty()) {
                val popped = stack.removeAt(stack.size - 1)
                val closeName = name.ifEmpty { popped }
                out.write("</")
                out.write(closeName)
                out.write(">")
                if (pt5Depth == stack.size && isActivity) {
                    pt5Depth = -1
                }
            }
        }

        private fun flushPixmapEntry() {
            val rawPath = pixmapPathBuf.toString().trim()
            val rawContent = pixmapContentBuf.toString().replace(Regex("\\s+"), "")
            if (rawPath.isEmpty() || rawContent.isEmpty()) return
            if (pixmapTotalChars + rawContent.length > 4_000_000) return
            val dataUri = when {
                rawContent.startsWith("data:image/", ignoreCase = true) -> rawContent
                rawContent.startsWith("iVBORw") -> "data:image/png;base64,$rawContent"
                rawContent.startsWith("/9j/") -> "data:image/jpeg;base64,$rawContent"
                rawContent.startsWith("R0lGOD") -> "data:image/gif;base64,$rawContent"
                rawContent.startsWith("UklGR") -> "data:image/webp;base64,$rawContent"
                rawContent.startsWith("PHN2Zw") -> "data:image/svg+xml;base64,$rawContent"
                rawContent.startsWith("Qk") -> "data:image/bmp;base64,$rawContent"
                else -> {
                    val ext = rawPath.substringAfterLast('.', "").lowercase()
                    val mime = when (ext) {
                        "png" -> "image/png"
                        "jpg", "jpeg" -> "image/jpeg"
                        "gif" -> "image/gif"
                        "webp" -> "image/webp"
                        "svg" -> "image/svg+xml"
                        "bmp" -> "image/bmp"
                        else -> null
                    } ?: return
                    "data:$mime;base64,$rawContent"
                }
            }
            pixmapTotalChars += dataUri.length
            val normalized = rawPath.replace('\\', '/').trimStart('/')
            instructionPixmaps.putIfAbsent(rawPath.lowercase(), dataUri)
            instructionPixmaps.putIfAbsent(normalized.lowercase(), dataUri)
            val base = normalized.substringAfterLast('/')
            if (base.isNotEmpty()) {
                instructionPixmaps.putIfAbsent(base.lowercase(), dataUri)
            }
        }

        private fun writeStartTag(name: String, attributes: Attributes?, keepOnlyEnabled: Boolean) {
            out.write("<")
            out.write(name)
            if (attributes != null) {
                for (i in 0 until attributes.length) {
                    val attrName = attributes.getQName(i)?.takeIf { it.isNotEmpty() }
                        ?: attributes.getLocalName(i).orEmpty()
                    if (attrName.isEmpty()) continue
                    if (keepOnlyEnabled && attrName != "ENABLED") continue
                    val value = if (SENSITIVE_ATTR_REGEX.containsMatchIn(attrName)) {
                        "[REDACTED]"
                    } else {
                        attributes.getValue(i).orEmpty()
                    }
                    out.write(" ")
                    out.write(attrName)
                    out.write("=\"")
                    writeEscapedAttr(value)
                    out.write("\"")
                }
            }
            out.write(">")
        }

        private fun writeEscapedText(ch: CharArray, start: Int, length: Int) {
            val end = start + length
            var runStart = start
            for (i in start until end) {
                val c = ch[i]
                val replacement = when (c) {
                    '&' -> "&amp;"
                    '<' -> "&lt;"
                    '>' -> "&gt;"
                    else -> if (isValidXmlChar(c.code)) null else ""
                }
                if (replacement != null) {
                    if (i > runStart) out.write(ch, runStart, i - runStart)
                    if (replacement.isNotEmpty()) out.write(replacement)
                    runStart = i + 1
                }
            }
            if (end > runStart) out.write(ch, runStart, end - runStart)
        }

        private fun writeEscapedAttr(value: String) {
            var runStart = 0
            val len = value.length
            for (i in 0 until len) {
                val c = value[i]
                val replacement = when (c) {
                    '&' -> "&amp;"
                    '<' -> "&lt;"
                    '>' -> "&gt;"
                    '"' -> "&quot;"
                    else -> if (isValidXmlChar(c.code)) null else ""
                }
                if (replacement != null) {
                    if (i > runStart) out.write(value, runStart, i - runStart)
                    if (replacement.isNotEmpty()) out.write(replacement)
                    runStart = i + 1
                }
            }
            if (len > runStart) out.write(value, runStart, len - runStart)
        }
    }
}
