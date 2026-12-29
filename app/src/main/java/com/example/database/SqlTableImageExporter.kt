package com.example.database

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import com.example.converter.OutputFileRef
import com.example.converter.OutputStorage
import kotlin.math.roundToInt

enum class TableImageFormat(val ext: String, val label: String, val mimeType: String, val compressFormat: Bitmap.CompressFormat) {
    PNG("png", "PNG (sharpest)", "image/png", Bitmap.CompressFormat.PNG),
    JPG("jpg", "JPEG (smaller)", "image/jpeg", Bitmap.CompressFormat.JPEG)
}

/**
 * Renders an entire SQL result table (all columns & all rows, never cropped horizontally)
 * into a crisp, styled PNG or JPEG image and saves it safely without overwriting existing files.
 */
object SqlTableImageExporter {

    private const val MAX_BITMAP_WIDTH = 4096
    private const val MAX_BITMAP_HEIGHT = 8192
    private const val MAX_ROWS_RENDER = 300
    private const val MAX_CELL_CHARS = 80

    fun export(
        storage: OutputStorage,
        table: SqlOutputBlock.Table,
        title: String,
        format: TableImageFormat,
        customTreeUri: String?,
        quality: Int = 92
    ): OutputFileRef {
        val bitmap = renderBitmap(table, title)
        try {
            val stem = SqlScriptHelper.sanitizeIdentifier(title.take(40), "sql_table")
            return storage.writeUniqueFile(stem, format.ext, format.mimeType, customTreeUri) { out ->
                bitmap.compress(format.compressFormat, quality.coerceIn(75, 100), out)
            }
        } finally {
            bitmap.recycle()
        }
    }

    internal fun renderBitmap(table: SqlOutputBlock.Table, title: String): Bitmap {
        val outerPad = 36f
        val cellPadH = 22f
        val headerHeight = 68f
        val colHeaderHeight = 54f
        val rowHeight = 46f
        val footerHeight = 46f

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0F172A")
            textSize = 26f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#64748B")
            textSize = 18f
        }
        val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1E3A8A")
            textSize = 20f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1E293B")
            textSize = 19f
        }
        val nullPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#64748B")
            textSize = 16f
            typeface = Typeface.MONOSPACE
        }
        val bgPaint = Paint().apply { color = Color.WHITE }
        val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFFFFF") }
        val tableHeaderBg = Paint().apply { color = Color.parseColor("#DBEAFE") }
        val zebraPaint = Paint().apply { color = Color.parseColor("#F8FAFC") }
        val footerBg = Paint().apply { color = Color.parseColor("#F1F5F9") }
        val nullBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#E2E8F0") }
        val linePaint = Paint().apply {
            color = Color.parseColor("#CBD5E1")
            strokeWidth = 1.5f
            style = Paint.Style.STROKE
        }

        val safeCols = table.columns.ifEmpty { listOf("result") }
        val rowsToDraw = table.rows.take(MAX_ROWS_RENDER)
        val truncatedNote = if (table.rows.size > MAX_ROWS_RENDER) {
            "Showing first $MAX_ROWS_RENDER of ${table.rows.size} rows"
        } else null

        // Measure natural width of every column so the whole table fits without clipping
        val colWidths = safeCols.indices.map { idx ->
            var maxW = headerPaint.measureText(safeCols[idx]) + cellPadH * 2
            for (r in rowsToDraw) {
                val cell = r.getOrElse(idx) { "" }.let { if (it.length > MAX_CELL_CHARS) it.take(MAX_CELL_CHARS - 1) + "…" else it }
                val w = cellPaint.measureText(cell) + cellPadH * 2
                if (w > maxW) maxW = w
            }
            maxW.coerceIn(110f, 520f)
        }

        val tableWidth = colWidths.sum().coerceAtLeast(520f)
        val bodyRowsCount = rowsToDraw.size.coerceAtLeast(1)
        val totalNaturalWidth = (tableWidth + outerPad * 2).roundToInt()
        val totalNaturalHeight = (
            outerPad * 2 + headerHeight + colHeaderHeight + (bodyRowsCount * rowHeight) + footerHeight
            ).roundToInt()

        val scaleX = if (totalNaturalWidth > MAX_BITMAP_WIDTH) MAX_BITMAP_WIDTH.toFloat() / totalNaturalWidth else 1f
        val scaleY = if (totalNaturalHeight > MAX_BITMAP_HEIGHT) MAX_BITMAP_HEIGHT.toFloat() / totalNaturalHeight else 1f
        val scale = minOf(scaleX, scaleY, 1f)

        val bmpWidth = (totalNaturalWidth * scale).roundToInt().coerceAtLeast(320)
        val bmpHeight = (totalNaturalHeight * scale).roundToInt().coerceAtLeast(180)
        val bitmap = Bitmap.createBitmap(bmpWidth, bmpHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawRect(0f, 0f, bmpWidth.toFloat(), bmpHeight.toFloat(), bgPaint)
        canvas.scale(scale, scale)

        // Title bar
        val cleanTitle = title.replace('\n', ' ').trim().take(72).ifEmpty { "SQL Table Result" }
        canvas.drawText(cleanTitle, outerPad, outerPad + 30f, titlePaint)
        canvas.drawText(
            "${safeCols.size} columns · ${table.rows.size} rows",
            outerPad,
            outerPad + 56f,
            subtitlePaint
        )

        val tableLeft = outerPad
        val tableTop = outerPad + headerHeight
        val tableBottom = tableTop + colHeaderHeight + (bodyRowsCount * rowHeight) + footerHeight
        val tableRight = tableLeft + tableWidth

        // Card background + rounded outline
        val rect = RectF(tableLeft, tableTop, tableRight, tableBottom)
        canvas.drawRoundRect(rect, 12f, 12f, cardPaint)

        // Column header band
        canvas.drawRect(tableLeft, tableTop, tableRight, tableTop + colHeaderHeight, tableHeaderBg)
        var x = tableLeft
        safeCols.forEachIndexed { idx, col ->
            canvas.drawText(
                clipToWidth(col, headerPaint, colWidths[idx] - cellPadH * 2),
                x + cellPadH,
                tableTop + 34f,
                headerPaint
            )
            x += colWidths[idx]
        }
        canvas.drawLine(tableLeft, tableTop + colHeaderHeight, tableRight, tableTop + colHeaderHeight, linePaint)

        // Data rows
        if (rowsToDraw.isEmpty()) {
            canvas.drawText("No rows returned", tableLeft + cellPadH, tableTop + colHeaderHeight + 30f, subtitlePaint)
        } else {
            rowsToDraw.forEachIndexed { rIdx, row ->
                val yTop = tableTop + colHeaderHeight + rIdx * rowHeight
                if (rIdx % 2 == 1) {
                    canvas.drawRect(tableLeft, yTop, tableRight, yTop + rowHeight, zebraPaint)
                }
                var cx = tableLeft
                safeCols.indices.forEach { cIdx ->
                    val raw = row.getOrElse(cIdx) { "" }
                    if (raw.equals("NULL", ignoreCase = true)) {
                        val badgeRect = RectF(cx + cellPadH, yTop + 11f, cx + cellPadH + 62f, yTop + 35f)
                        canvas.drawRoundRect(badgeRect, 6f, 6f, nullBg)
                        canvas.drawText("NULL", cx + cellPadH + 10f, yTop + 29f, nullPaint)
                    } else {
                        val text = clipToWidth(
                            raw.replace('\n', ' ').replace('\r', ' '),
                            cellPaint,
                            colWidths[cIdx] - cellPadH * 2
                        )
                        canvas.drawText(text, cx + cellPadH, yTop + 30f, cellPaint)
                    }
                    cx += colWidths[cIdx]
                }
                canvas.drawLine(tableLeft, yTop + rowHeight, tableRight, yTop + rowHeight, linePaint)
            }
        }

        // Column grid dividers
        var vx = tableLeft
        for (i in 0 until colWidths.lastIndex) {
            vx += colWidths[i]
            canvas.drawLine(vx, tableTop, vx, tableBottom - footerHeight, linePaint)
        }

        // Footer bar
        val footerTop = tableBottom - footerHeight
        canvas.drawRect(tableLeft, footerTop, tableRight, tableBottom, footerBg)
        val footerText = truncatedNote ?: table.footer ?: "${table.rows.size} rows · Exported offline by Ayo Converter"
        canvas.drawText(footerText, tableLeft + cellPadH, footerTop + 29f, subtitlePaint)

        // Outer border
        canvas.drawRoundRect(rect, 12f, 12f, linePaint)
        return bitmap
    }

    private fun clipToWidth(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + "…") > maxWidth) {
            end--
        }
        return text.substring(0, end.coerceAtLeast(1)) + "…"
    }
}
