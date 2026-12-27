package com.example.converter

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Offline DOCX to PDF: text formatting, pictures, simple tables and page breaks. */
object DocxToPdf {

    private fun Element.kids(): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
    private fun Element.kid(name: String): Element? = kids().firstOrNull { it.tagName == name }
    private fun Element.all(name: String): List<Element> =
        getElementsByTagName(name).let { n -> (0 until n.length).map { n.item(it) as Element } }
    private fun Element.value(name: String): String? = kid(name)?.getAttribute("w:val")
    private fun Element.points(attr: String): Float? = getAttribute(attr).toFloatOrNull()?.div(20f)

    private fun xml(bytes: ByteArray): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(ByteArrayInputStream(bytes)).documentElement

    private class Style(
        var size: Float = 11f, var bold: Boolean = false, var italic: Boolean = false,
        var underline: Boolean = false, var strike: Boolean = false, var color: Int = Color.BLACK,
        var font: String = "sans-serif", var align: String = "left",
        var before: Float = 0f, var after: Float = 0f, var line: Float = 1f
    ) {
        fun copy() = Style(size, bold, italic, underline, strike, color, font, align, before, after, line)

        fun runProps(r: Element?) {
            if (r == null) return
            fun on(n: String): Boolean? = r.kid(n)?.let { it.getAttribute("w:val") !in listOf("0", "false", "none") }
            r.value("w:sz")?.toFloatOrNull()?.let { size = it / 2 }
            on("w:b")?.let { bold = it }
            on("w:i")?.let { italic = it }
            on("w:u")?.let { underline = it }
            on("w:strike")?.let { strike = it }
            r.value("w:color")?.toIntOrNull(16)?.let { color = 0xFF000000.toInt() or it }
            r.kid("w:rFonts")?.getAttribute("w:ascii")?.lowercase()?.takeIf { it.isNotEmpty() }?.let {
                font = when {
                    "courier" in it || "mono" in it || "consolas" in it -> "monospace"
                    "times" in it || "georgia" in it || "cambria" in it -> "serif"
                    else -> "sans-serif"
                }
            }
        }

        fun paraProps(p: Element?) {
            if (p == null) return
            p.value("w:jc")?.let { align = it }
            p.kid("w:spacing")?.let { s ->
                s.points("w:before")?.let { before = it }
                s.points("w:after")?.let { after = it }
                val rule = s.getAttribute("w:lineRule")
                if (rule == "" || rule == "auto") s.getAttribute("w:line").toFloatOrNull()?.let { line = it / 240f }
            }
        }
    }

    private class Pages(val pdf: PdfDocument) {
        var width = 595f; var height = 842f
        var left = 72f; var right = 72f; var top = 72f; var bottom = 72f
        var y = 0f
        var count = 0
        private var page: PdfDocument.Page? = null
        val textWidth get() = max(50f, width - left - right)

        fun canvas(): Canvas {
            var p = page
            if (p == null) {
                count++
                p = pdf.startPage(PdfDocument.PageInfo.Builder(width.roundToInt(), height.roundToInt(), count).create())
                page = p
                y = top
            }
            return p.canvas
        }

        fun finish() {
            page?.let { pdf.finishPage(it) }
            page = null
        }

        fun room(h: Float) {
            canvas()
            if (y + h > height - bottom + 0.5f && y > top) {
                finish()
                canvas()
            }
        }
    }

    private class Doc(val files: Map<String, ByteArray>) {
        val base = Style()
        private val styles = HashMap<String, Element>()
        val images = HashMap<String, String>()
        var defaultStyle: String? = null

        init {
            files["word/styles.xml"]?.let { bytes ->
                val root = xml(bytes)
                root.kid("w:docDefaults")?.let { d ->
                    base.runProps(d.kid("w:rPrDefault")?.kid("w:rPr"))
                    base.paraProps(d.kid("w:pPrDefault")?.kid("w:pPr"))
                }
                root.all("w:style").forEach {
                    styles[it.getAttribute("w:styleId")] = it
                    if (it.getAttribute("w:type") == "paragraph" && it.getAttribute("w:default") == "1")
                        defaultStyle = it.getAttribute("w:styleId")
                }
            }
            files["word/_rels/document.xml.rels"]?.let { bytes ->
                xml(bytes).all("Relationship").forEach {
                    images[it.getAttribute("Id")] = "word/" + it.getAttribute("Target").removePrefix("/word/")
                }
            }
        }

        fun apply(style: Style, id: String?, depth: Int = 0) {
            val e = styles[id ?: return] ?: return
            if (depth < 10) apply(style, e.value("w:basedOn"), depth + 1)
            style.paraProps(e.kid("w:pPr"))
            style.runProps(e.kid("w:rPr"))
        }
    }

    private fun layout(text: CharSequence, style: Style, width: Float): StaticLayout {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG)
        paint.textSize = style.size
        val align = when (style.align) {
            "center" -> Layout.Alignment.ALIGN_CENTER
            "right", "end" -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_NORMAL
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, max(1, width.toInt()))
            .setAlignment(align)
            .setLineSpacing(0f, style.line)
            .build()
    }

    private fun drawFlow(pages: Pages, l: StaticLayout, x: Float) {
        for (i in 0 until l.lineCount) {
            val h = (l.getLineBottom(i) - l.getLineTop(i)).toFloat()
            pages.room(h)
            val c = pages.canvas()
            c.save()
            c.translate(x, pages.y - l.getLineTop(i))
            c.clipRect(-20f, l.getLineTop(i).toFloat(), l.width + 20f, l.getLineBottom(i).toFloat())
            l.draw(c)
            c.restore()
            pages.y += h
        }
    }

    private fun picture(doc: Doc, pages: Pages, drawing: Element, style: Style) {
        val id = drawing.all("a:blip").firstOrNull()?.getAttribute("r:embed") ?: return
        val bytes = doc.files[doc.images[id]] ?: return
        val bitmap: Bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
        val extent = drawing.all("wp:extent").firstOrNull()
        var w = extent?.getAttribute("cx")?.toFloatOrNull()?.div(12700f) ?: bitmap.width * 0.75f
        var h = extent?.getAttribute("cy")?.toFloatOrNull()?.div(12700f) ?: bitmap.height * 0.75f
        val scale = min(1f, min(pages.textWidth / w, (pages.height - pages.top - pages.bottom) / h))
        w *= scale
        h *= scale
        pages.room(h)
        val x = pages.left + when (style.align) {
            "center" -> (pages.textWidth - w) / 2
            "right", "end" -> pages.textWidth - w
            else -> 0f
        }
        pages.canvas().drawBitmap(bitmap, null, RectF(x, pages.y, x + w, pages.y + h), Paint(Paint.FILTER_BITMAP_FLAG))
        pages.y += h
    }

    private fun runs(e: Element, out: MutableList<Element>) {
        for (k in e.kids()) when (k.tagName) {
            "w:r" -> out.add(k)
            "w:pPr", "w:del", "mc:Fallback" -> {}
            else -> runs(k, out)
        }
    }

    private fun style(doc: Doc, p: Element): Style {
        val s = doc.base.copy()
        val props = p.kid("w:pPr")
        doc.apply(s, props?.value("w:pStyle") ?: doc.defaultStyle)
        s.paraProps(props)
        return s
    }

    private fun append(doc: Doc, text: SpannableStringBuilder, value: String, s: Style) {
        val start = text.length
        text.append(value)
        fun span(what: Any) = text.setSpan(what, start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        span(AbsoluteSizeSpan(s.size.roundToInt()))
        span(TypefaceSpan(s.font))
        span(ForegroundColorSpan(s.color))
        val face = (if (s.bold) Typeface.BOLD else 0) or (if (s.italic) Typeface.ITALIC else 0)
        if (face != 0) span(StyleSpan(face))
        if (s.underline) span(UnderlineSpan())
        if (s.strike) span(StrikethroughSpan())
    }

    private fun paragraph(doc: Doc, pages: Pages, p: Element) {
        val s = style(doc, p)
        val props = p.kid("w:pPr")
        if (props?.kid("w:pageBreakBefore") != null && pages.y > pages.top) {
            pages.finish()
        }
        val indent = props?.kid("w:ind")?.let { it.points("w:left") ?: it.points("w:start") }
            ?: if (props?.kid("w:numPr") != null) 18f else 0f
        var text = SpannableStringBuilder()
        var drew = false
        if (props?.kid("w:numPr") != null) append(doc, text, "• ", s)

        fun flush() {
            if (text.isEmpty()) return
            drawFlow(pages, layout(text, s, pages.textWidth - indent), pages.left + indent)
            text = SpannableStringBuilder()
            drew = true
        }

        pages.canvas()
        pages.y += s.before
        val list = mutableListOf<Element>()
        runs(p, list)
        for (r in list) {
            val rs = s.copy()
            val rp = r.kid("w:rPr")
            doc.apply(rs, rp?.value("w:rStyle"))
            rs.runProps(rp)
            for (k in r.kids()) when (k.tagName) {
                "w:t" -> append(doc, text, k.textContent, rs)
                "w:tab" -> append(doc, text, "    ", rs)
                "w:br", "w:cr" -> if (k.getAttribute("w:type") == "page") {
                    flush()
                    pages.canvas()
                    pages.finish()
                    drew = true
                } else append(doc, text, "\n", rs)
                "w:drawing" -> {
                    flush()
                    picture(doc, pages, k, s)
                    drew = true
                }
            }
        }
        flush()
        // An empty line still takes space, except the one that only ends a section
        if (!drew && props?.kid("w:sectPr") == null) {
            pages.room(s.size * 1.2f)
            pages.y += s.size * 1.2f
        }
        pages.y += s.after
    }

    private fun table(doc: Doc, pages: Pages, t: Element) {
        val grid = t.kid("w:tblGrid")?.kids()?.map { it.points("w:w") ?: 0f }.orEmpty()
        val total = grid.sum()
        val scale = if (total > pages.textWidth) pages.textWidth / total else 1f
        val line = Paint().apply { this.style = Paint.Style.STROKE; strokeWidth = 0.5f }
        for (row in t.kids().filter { it.tagName == "w:tr" }) {
            val cells = row.kids().filter { it.tagName == "w:tc" }
            var column = 0
            val boxes = cells.map { cell ->
                val span = cell.kid("w:tcPr")?.value("w:gridSpan")?.toIntOrNull() ?: 1
                var w = if (total > 0f) grid.drop(column).take(span).sum() * scale else pages.textWidth / cells.size
                if (w <= 0f) w = pages.textWidth / cells.size
                column += span
                val parts = cell.all("w:p").map { p ->
                    val s = style(doc, p)
                    val text = SpannableStringBuilder()
                    val list = mutableListOf<Element>()
                    runs(p, list)
                    for (r in list) {
                        val rs = s.copy()
                        rs.runProps(r.kid("w:rPr"))
                        r.kids().filter { it.tagName == "w:t" }.forEach { append(doc, text, it.textContent, rs) }
                    }
                    layout(text, s, w - 8f)
                }
                w to parts
            }
            val h = (boxes.maxOfOrNull { box -> box.second.sumOf { it.height } } ?: 0) + 4f
            pages.room(h)
            val c = pages.canvas()
            var x = pages.left
            for ((w, parts) in boxes) {
                c.drawRect(x, pages.y, x + w, pages.y + h, line)
                c.save()
                c.clipRect(x, pages.y, x + w, pages.y + h)
                c.translate(x + 4f, pages.y + 2f)
                parts.forEach {
                    it.draw(c)
                    c.translate(0f, it.height.toFloat())
                }
                c.restore()
                x += w
            }
            pages.y += h
        }
    }

    /** Returns the number of pages written. */
    fun convert(input: InputStream, output: OutputStream): Int {
        val files = HashMap<String, ByteArray>()
        ZipInputStream(input).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                if (e.name.startsWith("word/")) files[e.name] = zip.readBytes()
            }
        }
        val doc = Doc(files)
        val body = xml(files["word/document.xml"] ?: error("This is not a DOCX file")).kid("w:body")
            ?: error("The document is empty")

        val pdf = PdfDocument()
        try {
            val pages = Pages(pdf)
            val blocks = mutableListOf<Element>()

            fun section(sect: Element?) {
                pages.finish()
                sect?.kid("w:pgSz")?.let {
                    pages.width = it.points("w:w") ?: pages.width
                    pages.height = it.points("w:h") ?: pages.height
                }
                sect?.kid("w:pgMar")?.let {
                    pages.left = it.points("w:left") ?: pages.left
                    pages.right = it.points("w:right") ?: pages.right
                    pages.top = it.points("w:top") ?: pages.top
                    pages.bottom = it.points("w:bottom") ?: pages.bottom
                }
                pages.canvas()
                for (b in blocks) when (b.tagName) {
                    "w:p" -> paragraph(doc, pages, b)
                    "w:tbl" -> table(doc, pages, b)
                }
                blocks.clear()
            }

            fun walk(e: Element) {
                for (k in e.kids()) when (k.tagName) {
                    "w:p" -> {
                        blocks.add(k)
                        k.kid("w:pPr")?.kid("w:sectPr")?.let { section(it) }
                    }
                    "w:tbl" -> blocks.add(k)
                    "w:sdt" -> k.kid("w:sdtContent")?.let { walk(it) }
                }
            }
            walk(body)
            section(body.kid("w:sectPr"))
            pages.finish()
            pdf.writeTo(output)
            return pages.count
        } finally {
            pdf.close()
        }
    }
}
