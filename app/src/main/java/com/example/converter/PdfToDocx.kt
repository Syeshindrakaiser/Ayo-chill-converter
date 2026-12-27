package com.example.converter

import android.graphics.Bitmap
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingColor
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingColorN
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingColorSpace
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingDeviceCMYKColor
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingDeviceGrayColor
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingDeviceRGBColor
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.IdentityHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** PDF to DOCX that keeps bold, italic, color, size, indent, centering and spacing. */
object PdfToDocx {

    private data class Style(
        val bold: Boolean,
        val italic: Boolean,
        val color: String,
        val halfPoints: Int,
        val font: String
    )

    private class Run(val style: Style, val text: StringBuilder)

    private class Line(val page: Int, val left: Float, val y: Float, val size: Float) {
        var right = left
        val runs = mutableListOf<Run>()

        fun add(text: String, style: Style) {
            val last = runs.lastOrNull()
            if (last != null && last.style == style) last.text.append(text)
            else runs.add(Run(style, StringBuilder(text)))
        }
    }

    private class Picture(
        val page: Int, val left: Float, val top: Float,
        val width: Float, val height: Float, val jpeg: ByteArray
    )

    private class Collector : PDFTextStripper() {
        val pictures = mutableListOf<Picture>()
        val lines = mutableListOf<Line>()
        private val colors = IdentityHashMap<TextPosition, String>()
        private var current: Line? = null
        private var space = false

        init {
            sortByPosition = true
            addOperator(SetNonStrokingColorSpace())
            addOperator(SetNonStrokingColor())
            addOperator(SetNonStrokingColorN())
            addOperator(SetNonStrokingDeviceGrayColor())
            addOperator(SetNonStrokingDeviceRGBColor())
            addOperator(SetNonStrokingDeviceCMYKColor())
        }

        override fun processOperator(operator: Operator, operands: MutableList<COSBase>) {
            if (operator.name == "Do") {
                try {
                    val name = operands.firstOrNull() as? COSName
                    val image = if (name == null) null else resources.getXObject(name) as? PDImageXObject
                    if (image != null) addPicture(image)
                } catch (e: Exception) {
                    // A picture that cannot be read is skipped, the text still converts
                } catch (e: OutOfMemoryError) {
                    // Same for a picture too large for this phone
                }
            }
            super.processOperator(operator, operands)
        }

        private fun addPicture(image: PDImageXObject) {
            val matrix = graphicsState.currentTransformationMatrix
            val width = abs(matrix.scalingFactorX)
            val height = abs(matrix.scalingFactorY)
            if (width < 8f || height < 8f) return
            val box = currentPage.cropBox
            val left = matrix.translateX - box.lowerLeftX
            val top = box.height - (matrix.translateY - box.lowerLeftY) - height
            var bitmap: Bitmap = image.image
            val longest = max(bitmap.width, bitmap.height)
            if (longest > 1600) {
                bitmap = Bitmap.createScaledBitmap(
                    bitmap, max(1, bitmap.width * 1600 / longest), max(1, bitmap.height * 1600 / longest), true
                )
            }
            // JPEG has no transparency, so draw on white first
            val flat = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
            android.graphics.Canvas(flat).apply {
                drawColor(android.graphics.Color.WHITE)
                drawBitmap(bitmap, 0f, 0f, null)
            }
            val bytes = ByteArrayOutputStream()
            flat.compress(Bitmap.CompressFormat.JPEG, 90, bytes)
            pictures.add(Picture(currentPageNo, left, top, width, height, bytes.toByteArray()))
        }

        override fun processTextPosition(text: TextPosition) {
            val rgb = try {
                graphicsState.nonStrokingColor.toRGB()
            } catch (e: Exception) {
                0
            }
            colors[text] = String.format("%06X", rgb and 0xFFFFFF)
            super.processTextPosition(text)
        }

        override fun writeWordSeparator() {
            space = true
        }

        override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
            for (p in textPositions) {
                val name = p.font.name ?: ""
                val lower = name.lowercase()
                val weight = p.font.fontDescriptor?.fontWeight ?: 0f
                val size = if (p.fontSizeInPt > 0f) p.fontSizeInPt else 11f
                val style = Style(
                    bold = lower.contains("bold") || lower.contains("black") || lower.contains("heavy") || weight >= 600f,
                    italic = lower.contains("italic") || lower.contains("oblique"),
                    color = colors[p] ?: "000000",
                    halfPoints = (size * 2).roundToInt(),
                    font = when {
                        lower.contains("times") -> "Times New Roman"
                        lower.contains("courier") || lower.contains("mono") -> "Courier New"
                        lower.contains("calibri") -> "Calibri"
                        else -> "Arial"
                    }
                )
                var line = current
                if (line == null || line.page != currentPageNo || abs(line.y - p.yDirAdj) > size * 0.5f) {
                    line = Line(currentPageNo, p.xDirAdj, p.yDirAdj, size)
                    lines.add(line)
                    current = line
                    space = false
                }
                if (space && line.runs.isNotEmpty()) line.add(" ", line.runs.last().style)
                space = false
                line.add(p.unicode ?: "", style)
                line.right = max(line.right, p.xDirAdj + p.widthDirAdj)
            }
        }
    }

    private fun twips(points: Float): Int = (points * 20).roundToInt()

    private fun runXml(run: Run): String {
        val s = run.style
        val text = TextDecoderAndCsv.escapeXml(TextDecoderAndCsv.stripIllegalXmlChars(run.text.toString()))
        val bold = if (s.bold) "<w:b/>" else ""
        val italic = if (s.italic) "<w:i/>" else ""
        return "<w:r><w:rPr><w:rFonts w:ascii=\"${s.font}\" w:hAnsi=\"${s.font}\" w:cs=\"${s.font}\"/>" +
            "$bold$italic<w:color w:val=\"${s.color}\"/><w:sz w:val=\"${s.halfPoints}\"/></w:rPr>" +
            "<w:t xml:space=\"preserve\">$text</w:t></w:r>"
    }

    fun write(doc: PDDocument, output: OutputStream) {
        val collector = Collector()
        collector.getText(doc)
        val lines = collector.lines

        val box = doc.getPage(0).cropBox
        val rotated = doc.getPage(0).rotation % 180 != 0
        val width = if (rotated) box.height else box.width
        val height = if (rotated) box.width else box.height

        val pictures = collector.pictures.sortedWith(compareBy<Picture>({ it.page }, { it.top }))
        val left = (lines.minOfOrNull { it.left } ?: 72f).coerceIn(18f, width / 3)
        val right = (lines.maxOfOrNull { it.right } ?: (width - 72f)).coerceIn(width * 2 / 3, width - 18f)
        val top = (lines.minOfOrNull { it.y - it.size } ?: 72f).coerceIn(18f, height / 4)

        fun centered(l: Line) = abs((l.left + l.right) / 2 - width / 2) < 6f && l.left > left + 24f

        val body = StringBuilder()
        var i = 0
        var next = 0
        var lastPage = 0
        var lastBottom = 0f

        fun gapBefore(page: Int, y: Float) = if (lastPage != page) 0f else max(0f, y - lastBottom)

        /** Writes the pictures that sit above the given position. */
        fun flushPictures(page: Int, y: Float) {
            while (next < pictures.size) {
                val pic = pictures[next]
                if (pic.page > page || (pic.page == page && pic.top > y)) return
                next++
                val fit = minOf(1f, (right - left + 4f) / pic.width, (height - top - 40f) / pic.height)
                val cx = (pic.width * fit * 12700).roundToInt()
                val cy = (pic.height * fit * 12700).roundToInt()
                body.append("<w:p><w:pPr>")
                if (lastPage != 0 && lastPage != pic.page) body.append("<w:pageBreakBefore/>")
                body.append("<w:spacing w:before=\"${twips(gapBefore(pic.page, pic.top))}\" w:after=\"0\"/>")
                if (abs(pic.left + pic.width / 2 - width / 2) < 12f) body.append("<w:jc w:val=\"center\"/>")
                else if (pic.left - left > 3f) body.append("<w:ind w:left=\"${twips(pic.left - left)}\"/>")
                body.append("</w:pPr><w:r><w:drawing><wp:inline><wp:extent cx=\"$cx\" cy=\"$cy\"/>")
                body.append("<wp:docPr id=\"$next\" name=\"Picture $next\"/><a:graphic>")
                body.append("<a:graphicData uri=\"http://schemas.openxmlformats.org/drawingml/2006/picture\"><pic:pic>")
                body.append("<pic:nvPicPr><pic:cNvPr id=\"$next\" name=\"p$next.jpg\"/><pic:cNvPicPr/></pic:nvPicPr>")
                body.append("<pic:blipFill><a:blip r:embed=\"img$next\"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>")
                body.append("<pic:spPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"$cx\" cy=\"$cy\"/></a:xfrm>")
                body.append("<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></pic:spPr></pic:pic>")
                body.append("</a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>")
                lastPage = pic.page
                lastBottom = pic.top + pic.height
            }
        }

        while (i < lines.size) {
            val first = lines[i]
            val group = mutableListOf(first)
            while (i + group.size < lines.size) {
                val a = group.last()
                val b = lines[i + group.size]
                val wraps = a.page == b.page &&
                    !centered(a) && !centered(b) &&
                    abs(a.size - b.size) < 0.6f &&
                    abs(a.left - b.left) < 3f &&
                    b.y - a.y < a.size * 1.7f &&
                    a.right > right - (right - left) * 0.2f
                if (!wraps) break
                group.add(b)
            }
            i += group.size

            flushPictures(first.page, first.y - first.size)
            val newPage = lastPage != 0 && lastPage != first.page
            val gap = max(0f, gapBefore(first.page, first.y - first.size) - first.size * 0.2f)

            body.append("<w:p><w:pPr>")
            if (newPage) body.append("<w:pageBreakBefore/>")
            body.append("<w:spacing w:before=\"${twips(gap)}\" w:after=\"0\" w:line=\"240\" w:lineRule=\"auto\"/>")
            if (centered(first)) body.append("<w:jc w:val=\"center\"/>")
            else if (first.left - left > 3f) body.append("<w:ind w:left=\"${twips(first.left - left)}\"/>")
            body.append("</w:pPr>")
            group.forEachIndexed { index, line ->
                line.runs.forEach { body.append(runXml(it)) }
                if (index < group.lastIndex) {
                    body.append("<w:r><w:t xml:space=\"preserve\"> </w:t></w:r>")
                }
            }
            body.append("</w:p>")
            lastPage = group.last().page
            lastBottom = group.last().y + group.last().size * 0.2f
        }
        flushPictures(Int.MAX_VALUE, Float.MAX_VALUE)

        val document = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
            "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" " +
            "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" " +
            "xmlns:wp=\"http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing\" " +
            "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" " +
            "xmlns:pic=\"http://schemas.openxmlformats.org/drawingml/2006/picture\"><w:body>" +
            body +
            "<w:sectPr><w:pgSz w:w=\"${twips(width)}\" w:h=\"${twips(height)}\"/>" +
            "<w:pgMar w:top=\"${twips(top)}\" w:right=\"${twips(max(18f, width - right - 4f))}\" " +
            "w:bottom=\"${twips(36f)}\" w:left=\"${twips(left)}\"/></w:sectPr></w:body></w:document>"

        val types = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
            "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
            "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
            "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
            "<Default Extension=\"jpg\" ContentType=\"image/jpeg\"/>" +
            "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>" +
            "</Types>"

        val rels = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
            "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
            "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/>" +
            "</Relationships>"

        val imageRels = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
            "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
            pictures.indices.joinToString("") {
                "<Relationship Id=\"img${it + 1}\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/p${it + 1}.jpg\"/>"
            } +
            "</Relationships>"

        ZipOutputStream(output).use { zip ->
            pictures.forEachIndexed { index, pic ->
                zip.putNextEntry(ZipEntry("word/media/p${index + 1}.jpg"))
                zip.write(pic.jpeg)
                zip.closeEntry()
            }
            listOf(
                "[Content_Types].xml" to types, "_rels/.rels" to rels,
                "word/_rels/document.xml.rels" to imageRels, "word/document.xml" to document
            )
                .forEach { (name, xml) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(xml.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
        }
    }
}
