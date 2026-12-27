package com.example.converter

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Native Android PDF rendering and generation engine using android.graphics.pdf.PdfRenderer
 * and android.graphics.pdf.PdfDocument. Supports full Unicode (ñ, CJK), indentation,
 * multi-page tables, DOCX blocks, and landscape PPTX slide summaries.
 */
object PdfRendererEngine {

    private const val MARGIN_PT = 50f
    private const val FOOTER_SPACE_PT = 24f

    fun readPdfPageCount(resolver: ContentResolver, uri: Uri): Int? {
        return try {
            resolver.openFileDescriptor(uri, "r")?.use { fd ->
                PdfRenderer(fd).use { it.pageCount }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun renderPdfPages(
        resolver: ContentResolver,
        uri: Uri,
        outputFormat: OutputFormat,
        scaleFactor: Float,
        jpegQuality: Int,
        onPageRendered: (pageIndex: Int, totalPages: Int, bytes: ByteArray) -> Unit
    ) {
        val fd = resolver.openFileDescriptor(uri, "r")
            ?: throw IOException("Unable to open PDF file descriptor.")
        fd.use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                val count = renderer.pageCount
                if (count <= 0) throw IOException("PDF has no renderable pages.")

                for (i in 0 until count) {
                    renderer.openPage(i).use { page ->
                        // Keep bitmap dimensions bounded to prevent OOM on giant vector posters
                        val rawW = page.width * scaleFactor
                        val rawH = page.height * scaleFactor
                        val maxSide = 3600f
                        val capScale = min(1f, maxSide / max(rawW, rawH))
                        val targetW = max(1, (rawW * capScale).toInt())
                        val targetH = max(1, (rawH * capScale).toInt())

                        val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                        try {
                            bitmap.eraseColor(Color.WHITE)
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)

                            val out = ByteArrayOutputStream()
                            val compressFormat = if (outputFormat == OutputFormat.PNG) {
                                Bitmap.CompressFormat.PNG
                            } else {
                                Bitmap.CompressFormat.JPEG
                            }
                            val quality = if (outputFormat == OutputFormat.PNG) 100 else jpegQuality.coerceIn(70, 100)
                            bitmap.compress(compressFormat, quality, out)
                            onPageRendered(i + 1, count, out.toByteArray())
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }
            }
        }
    }

    fun textToPdf(
        text: String,
        title: String,
        pageSize: PdfPageSize,
        output: OutputStream
    ) {
        val safeText = text.replace("\r\n", "\n").replace("\r", "\n").ifEmpty { " " }
        val pageW = pageSize.widthPt
        val pageH = pageSize.heightPt
        val contentW = (pageW - MARGIN_PT * 2).toInt()
        val contentH = (pageH - MARGIN_PT * 2 - FOOTER_SPACE_PT).toInt()

        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(23, 33, 43)
            textSize = 11f
            typeface = Typeface.MONOSPACE
        }
        val layout = StaticLayout.Builder
            .obtain(safeText, 0, safeText.length, paint, contentW)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(2.5f, 1.15f)
            .setIncludePad(false)
            .build()

        val doc = PdfDocument()
        try {
            var line = 0
            var pageNum = 1
            while (line < layout.lineCount) {
                val top = layout.getLineTop(line)
                var end = line
                while (end < layout.lineCount && layout.getLineBottom(end) - top <= contentH) {
                    end++
                }
                if (end == line) end++

                val page = doc.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, pageNum).create())
                val canvas = page.canvas
                canvas.drawColor(Color.WHITE)

                canvas.save()
                canvas.translate(MARGIN_PT, MARGIN_PT)
                canvas.clipRect(0f, 0f, contentW.toFloat(), (layout.getLineBottom(end - 1) - top).toFloat())
                canvas.translate(0f, -top.toFloat())
                layout.draw(canvas)
                canvas.restore()

                drawPageFooter(canvas, pageW.toFloat(), pageH.toFloat(), title, pageNum)
                doc.finishPage(page)

                line = end
                pageNum++
            }
            doc.writeTo(output)
        } finally {
            doc.close()
        }
    }

    fun docxBlocksToPdf(
        blocks: List<DocxBlock>,
        title: String,
        pageSize: PdfPageSize,
        output: OutputStream
    ) {
        val pageW = pageSize.widthPt
        val pageH = pageSize.heightPt
        val contentW = pageW - MARGIN_PT * 2
        val maxY = pageH - MARGIN_PT - FOOTER_SPACE_PT

        val doc = PdfDocument()
        try {
            var pageNum = 1
            var page = doc.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, pageNum).create())
            var canvas = page.canvas
            canvas.drawColor(Color.WHITE)
            var cursorY = MARGIN_PT

            fun nextPage() {
                drawPageFooter(canvas, pageW.toFloat(), pageH.toFloat(), title, pageNum)
                doc.finishPage(page)
                pageNum++
                page = doc.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, pageNum).create())
                canvas = page.canvas
                canvas.drawColor(Color.WHITE)
                cursorY = MARGIN_PT
            }

            if (blocks.isEmpty()) {
                val emptyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.GRAY
                    textSize = 11f
                }
                canvas.drawText("(Empty document)", MARGIN_PT, cursorY + 14f, emptyPaint)
            } else {
                for (block in blocks) {
                    when (block) {
                        is DocxBlock.Paragraph -> {
                            if (block.text.isEmpty()) {
                                cursorY += 10f
                                if (cursorY > maxY) nextPage()
                                continue
                            }
                            val textSize = when (block.headingLevel) {
                                1 -> 18f
                                2 -> 14.5f
                                3 -> 12.5f
                                else -> 11f
                            }
                            val isBold = block.headingLevel > 0 || block.isBold
                            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                                color = if (block.headingLevel > 0) Color.rgb(17, 28, 39) else Color.rgb(34, 45, 58)
                                this.textSize = textSize
                                typeface = Typeface.create(Typeface.SANS_SERIF, if (isBold) Typeface.BOLD else Typeface.NORMAL)
                            }
                            val layout = StaticLayout.Builder
                                .obtain(block.text, 0, block.text.length, paint, contentW.toInt())
                                .setLineSpacing(2f, 1.2f)
                                .setIncludePad(false)
                                .build()

                            val blockH = layout.height.toFloat()
                            if (cursorY + blockH > maxY && cursorY > MARGIN_PT + 10f) {
                                nextPage()
                            }
                            canvas.save()
                            canvas.translate(MARGIN_PT, cursorY)
                            layout.draw(canvas)
                            canvas.restore()
                            cursorY += blockH + if (block.headingLevel > 0) 9f else 6f
                        }

                        is DocxBlock.Table -> {
                            val result = drawTable(
                                doc = doc,
                                initialPage = page,
                                initialCanvas = canvas,
                                initialPageNum = pageNum,
                                initialY = cursorY,
                                rows = block.rows,
                                pageW = pageW,
                                pageH = pageH,
                                maxY = maxY,
                                footerTitle = title,
                                sheetBanner = null
                            )
                            page = result.page
                            canvas = result.canvas
                            pageNum = result.pageNum
                            cursorY = result.cursorY + 10f
                        }
                    }
                }
            }

            drawPageFooter(canvas, pageW.toFloat(), pageH.toFloat(), title, pageNum)
            doc.finishPage(page)
            doc.writeTo(output)
        } finally {
            doc.close()
        }
    }

    fun sheetsToPdf(
        sheets: List<SpreadsheetSheet>,
        title: String,
        pageSize: PdfPageSize,
        output: OutputStream
    ) {
        val pageW = pageSize.widthPt
        val pageH = pageSize.heightPt
        val maxY = pageH - MARGIN_PT - FOOTER_SPACE_PT

        val doc = PdfDocument()
        try {
            var pageNum = 1
            var page = doc.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, pageNum).create())
            var canvas = page.canvas
            canvas.drawColor(Color.WHITE)
            var cursorY = MARGIN_PT

            sheets.forEachIndexed { idx, sheet ->
                if (idx > 0) {
                    drawPageFooter(canvas, pageW.toFloat(), pageH.toFloat(), title, pageNum)
                    doc.finishPage(page)
                    pageNum++
                    page = doc.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, pageNum).create())
                    canvas = page.canvas
                    canvas.drawColor(Color.WHITE)
                    cursorY = MARGIN_PT
                }
                val result = drawTable(
                    doc = doc,
                    initialPage = page,
                    initialCanvas = canvas,
                    initialPageNum = pageNum,
                    initialY = cursorY,
                    rows = sheet.rows,
                    pageW = pageW,
                    pageH = pageH,
                    maxY = maxY,
                    footerTitle = title,
                    sheetBanner = sheet.name
                )
                page = result.page
                canvas = result.canvas
                pageNum = result.pageNum
                cursorY = result.cursorY
            }

            drawPageFooter(canvas, pageW.toFloat(), pageH.toFloat(), title, pageNum)
            doc.finishPage(page)
            doc.writeTo(output)
        } finally {
            doc.close()
        }
    }

    fun slidesToPdf(
        slides: List<SlideContent>,
        title: String,
        output: OutputStream,
        size: Pair<Int, Int>? = null
    ) {
        // Landscape 16:9 presentation cards
        val pageW = 792
        val pageH = 446
        val (sizeW, sizeH) = size ?: (pageW to pageH)
        val doc = PdfDocument()
        try {
            slides.forEachIndexed { idx, slide ->
                val pageNum = idx + 1
                val page = doc.startPage(PdfDocument.PageInfo.Builder(sizeW, sizeH, pageNum).create())
                val canvas = page.canvas
                canvas.drawColor(Color.rgb(245, 247, 250))
                val fit = minOf(sizeW / pageW.toFloat(), sizeH / pageH.toFloat())
                canvas.translate((sizeW - pageW * fit) / 2, (sizeH - pageH * fit) / 2)
                canvas.scale(fit, fit)

                val cardRect = RectF(28f, 26f, pageW - 28f, pageH - 28f)
                val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
                canvas.drawRoundRect(cardRect, 12f, 12f, cardPaint)

                val accentBar = Paint().apply { color = Color.rgb(8, 127, 117) }
                canvas.drawRect(28f, 26f, pageW - 28f, 34f, accentBar)

                val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(17, 28, 39)
                    textSize = 20f
                    typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                }
                val titleLayout = StaticLayout.Builder
                    .obtain(slide.title, 0, slide.title.length, titlePaint, (pageW - 110))
                    .setMaxLines(2)
                    .build()
                canvas.save()
                canvas.translate(54f, 56f)
                titleLayout.draw(canvas)
                canvas.restore()

                var cursorY = 66f + titleLayout.height
                val divider = Paint().apply { color = Color.rgb(225, 232, 238); strokeWidth = 1f }
                canvas.drawLine(54f, cursorY, pageW - 54f, cursorY, divider)
                cursorY += 16f

                val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(44, 58, 72)
                    textSize = 12.5f
                }
                val availableBottom = pageH - 54f
                for (line in slide.lines) {
                    if (cursorY >= availableBottom) break
                    val bullet = "• $line"
                    val layout = StaticLayout.Builder
                        .obtain(bullet, 0, bullet.length, bodyPaint, pageW - 112)
                        .setLineSpacing(2f, 1.15f)
                        .build()
                    canvas.save()
                    canvas.translate(54f, cursorY)
                    canvas.clipRect(0f, 0f, (pageW - 112).toFloat(), availableBottom - cursorY)
                    layout.draw(canvas)
                    canvas.restore()
                    cursorY += layout.height + 8f
                }

                val footPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(120, 134, 149)
                    textSize = 9f
                }
                canvas.drawText(title, 54f, pageH - 38f, footPaint)
                val badge = "Slide ${slide.number} / ${slides.size}"
                val bw = footPaint.measureText(badge)
                canvas.drawText(badge, pageW - 54f - bw, pageH - 38f, footPaint)
                doc.finishPage(page)
            }
            doc.writeTo(output)
        } finally {
            doc.close()
        }
    }

    private data class TableCursor(
        val page: PdfDocument.Page,
        val canvas: Canvas,
        val pageNum: Int,
        val cursorY: Float
    )

    private fun drawTable(
        doc: PdfDocument,
        initialPage: PdfDocument.Page,
        initialCanvas: Canvas,
        initialPageNum: Int,
        initialY: Float,
        rows: List<List<String>>,
        pageW: Int,
        pageH: Int,
        maxY: Float,
        footerTitle: String,
        sheetBanner: String?
    ): TableCursor {
        var page = initialPage
        var canvas = initialCanvas
        var pageNum = initialPageNum
        var cursorY = initialY
        val contentW = pageW - MARGIN_PT * 2

        if (!sheetBanner.isNullOrBlank()) {
            val bannerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(8, 127, 117)
                textSize = 13f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            }
            canvas.drawText(sheetBanner, MARGIN_PT, cursorY + 13f, bannerPaint)
            cursorY += 24f
        }

        if (rows.isEmpty()) {
            val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.GRAY
                textSize = 10f
            }
            canvas.drawText("(Empty sheet)", MARGIN_PT, cursorY + 12f, emptyPaint)
            return TableCursor(page, canvas, pageNum, cursorY + 20f)
        }

        val maxCols = max(1, rows.maxOf { it.size })
        val colWidth = contentW / maxCols
        val fontSize = when {
            maxCols <= 4 -> 9.5f
            maxCols <= 7 -> 8.2f
            else -> 6.8f
        }
        val cellPad = 5f

        val borderPaint = Paint().apply {
            color = Color.rgb(212, 222, 230)
            style = Paint.Style.STROKE
            strokeWidth = 0.7f
        }
        val headerBg = Paint().apply { color = Color.rgb(228, 240, 239) }
        val altBg = Paint().apply { color = Color.rgb(248, 250, 252) }
        val headerTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(17, 28, 39)
            textSize = fontSize
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val cellTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(34, 45, 58)
            textSize = fontSize
        }

        rows.forEachIndexed { rowIdx, row ->
            val paint = if (rowIdx == 0) headerTextPaint else cellTextPaint
            val textW = max(10, (colWidth - cellPad * 2).toInt())
            val layouts = (0 until maxCols).map { colIdx ->
                val value = row.getOrNull(colIdx).orEmpty()
                StaticLayout.Builder
                    .obtain(value, 0, value.length, paint, textW)
                    .setMaxLines(4)
                    .build()
            }
            val rowH = max(18f, (layouts.maxOfOrNull { it.height } ?: 10) + cellPad * 2)

            if (cursorY + rowH > maxY && cursorY > MARGIN_PT + 10f) {
                drawPageFooter(canvas, pageW.toFloat(), pageH.toFloat(), footerTitle, pageNum)
                doc.finishPage(page)
                pageNum++
                page = doc.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, pageNum).create())
                canvas = page.canvas
                canvas.drawColor(Color.WHITE)
                cursorY = MARGIN_PT
            }

            if (rowIdx == 0) {
                canvas.drawRect(MARGIN_PT, cursorY, MARGIN_PT + contentW, cursorY + rowH, headerBg)
            } else if (rowIdx % 2 == 1) {
                canvas.drawRect(MARGIN_PT, cursorY, MARGIN_PT + contentW, cursorY + rowH, altBg)
            }

            for (colIdx in 0 until maxCols) {
                val left = MARGIN_PT + colIdx * colWidth
                canvas.drawRect(left, cursorY, left + colWidth, cursorY + rowH, borderPaint)
                canvas.save()
                canvas.translate(left + cellPad, cursorY + cellPad)
                layouts[colIdx].draw(canvas)
                canvas.restore()
            }
            cursorY += rowH
        }

        return TableCursor(page, canvas, pageNum, cursorY)
    }

    private fun drawPageFooter(
        canvas: Canvas,
        pageW: Float,
        pageH: Float,
        title: String,
        pageNum: Int
    ) {
        val rulePaint = Paint().apply {
            color = Color.rgb(228, 235, 240)
            strokeWidth = 0.6f
        }
        val footerY = pageH - MARGIN_PT * 0.55f
        canvas.drawLine(MARGIN_PT, footerY - 12f, pageW - MARGIN_PT, footerY - 12f, rulePaint)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(122, 136, 150)
            textSize = 8.5f
        }
        val shortTitle = if (title.length > 56) title.take(53) + "…" else title
        canvas.drawText(shortTitle, MARGIN_PT, footerY, textPaint)
        val pageLabel = "Page $pageNum"
        val labelWidth = textPaint.measureText(pageLabel)
        canvas.drawText(pageLabel, pageW - MARGIN_PT - labelWidth, footerY, textPaint)
    }
}
