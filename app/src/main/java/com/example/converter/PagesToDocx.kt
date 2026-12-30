package com.example.converter

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Pure-Kotlin builder that packs rendered JPEG pages into an editable DOCX archive across all CPU ABIs. */
object PagesToDocx {

    private const val W_NS = "http://schemas.openxmlformats.org/"

    fun jpegSize(data: ByteArray): Pair<Int, Int> {
        var i = 2
        while (i + 3 < data.size) {
            while (i < data.size && (data[i].toInt() and 0xFF) != 0xFF) i++
            while (i < data.size && (data[i].toInt() and 0xFF) == 0xFF) i++
            if (i >= data.size) break
            val marker = data[i].toInt() and 0xFF
            i++
            if (marker == 0xD8 || marker == 0xD9 || marker == 0x01 || (marker in 0xD0..0xD7)) {
                continue
            }
            if (i + 1 >= data.size) break
            val length = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            if (length < 2 || i + length > data.size) break
            if (marker == 0xC0 || marker == 0xC1 || marker == 0xC2) {
                if (i + 6 >= data.size) break
                val h = ((data[i + 3].toInt() and 0xFF) shl 8) or (data[i + 4].toInt() and 0xFF)
                val w = ((data[i + 5].toInt() and 0xFF) shl 8) or (data[i + 6].toInt() and 0xFF)
                if (w > 0 && h > 0) return w to h
            }
            i += length
        }
        throw IllegalArgumentException("Bad page image")
    }

    fun convert(folder: File, out: File): String {
        val pages = folder.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".jpg", ignoreCase = true) }
            ?.sortedBy { it.nameWithoutExtension.toIntOrNull() ?: Int.MAX_VALUE }
            .orEmpty()

        val log = mutableListOf<String>()
        val body = StringBuilder()
        val rels = StringBuilder()
        var sect = ""

        ZipOutputStream(out.outputStream().buffered()).use { zip ->
            pages.forEachIndexed { idx, file ->
                val n = idx + 1
                val name = file.name
                val data = file.readBytes()
                val (rawW, rawH) = jpegSize(data)
                val w = rawW / 2.0
                val h = rawH / 2.0

                zip.putNextEntry(ZipEntry("word/media/$name"))
                zip.write(data)
                zip.closeEntry()

                rels.append(
                    "<Relationship Id=\"img$n\" Type=\"${W_NS}officeDocument/2006/relationships/image\" Target=\"media/$name\"/>"
                )
                if (sect.isNotEmpty()) {
                    body.append("<w:p><w:pPr>$sect</w:pPr></w:p>")
                }
                val cx = (w * 0.97 * 12700).toLong()
                val cy = (h * 0.97 * 12700).toLong()
                body.append(
                    "<w:p><w:pPr><w:spacing w:before=\"0\" w:after=\"0\"/><w:jc w:val=\"center\"/></w:pPr>" +
                        "<w:r><w:drawing><wp:inline>" +
                        "<wp:extent cx=\"$cx\" cy=\"$cy\"/><wp:docPr id=\"$n\" name=\"Page $n\"/>" +
                        "<a:graphic><a:graphicData uri=\"${W_NS}drawingml/2006/picture\"><pic:pic>" +
                        "<pic:nvPicPr><pic:cNvPr id=\"$n\" name=\"$name\"/><pic:cNvPicPr/></pic:nvPicPr>" +
                        "<pic:blipFill><a:blip r:embed=\"img$n\"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>" +
                        "<pic:spPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"$cx\" cy=\"$cy\"/></a:xfrm>" +
                        "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></pic:spPr>" +
                        "</pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>"
                )
                val orient = if (w > h) " w:orient=\"landscape\"" else ""
                sect = "<w:sectPr><w:pgSz w:w=\"${(w * 20).toInt()}\" w:h=\"${(h * 20).toInt()}\"$orient/>" +
                    "<w:pgMar w:top=\"0\" w:right=\"0\" w:bottom=\"0\" w:left=\"0\" w:header=\"0\" w:footer=\"0\" w:gutter=\"0\"/></w:sectPr>"
                log += "page $n/${pages.size} added"
            }

            val head = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            val ns = "xmlns:w=\"${W_NS}wordprocessingml/2006/main\" xmlns:r=\"${W_NS}officeDocument/2006/relationships\" " +
                "xmlns:wp=\"${W_NS}drawingml/2006/wordprocessingDrawing\" xmlns:a=\"${W_NS}drawingml/2006/main\" xmlns:pic=\"${W_NS}drawingml/2006/picture\""

            fun writeText(path: String, content: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }

            writeText("word/document.xml", "$head<w:document $ns><w:body>$body$sect</w:body></w:document>")
            writeText(
                "[Content_Types].xml",
                head + "<Types xmlns=\"${W_NS}package/2006/content-types\">" +
                    "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
                    "<Default Extension=\"xml\" ContentType=\"application/xml\"/><Default Extension=\"jpg\" ContentType=\"image/jpeg\"/>" +
                    "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>"
            )
            writeText(
                "_rels/.rels",
                head + "<Relationships xmlns=\"${W_NS}package/2006/relationships\">" +
                    "<Relationship Id=\"rId1\" Type=\"${W_NS}officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/></Relationships>"
            )
            writeText(
                "word/_rels/document.xml.rels",
                head + "<Relationships xmlns=\"${W_NS}package/2006/relationships\">$rels</Relationships>"
            )
        }
        return log.joinToString("\n")
    }
}
