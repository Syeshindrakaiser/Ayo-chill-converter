package com.example.database

import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import com.example.converter.OutputStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SqlExtrasTest {

    @Test
    fun jsonTableImporter_parsesArrayOfObjectsWithSparseKeysAndUnicode() {
        val raw = """
            [
              {"id": "007", "name": "Español ñ", "score": 99},
              {"id": "042", "name": "中文", "note": "extra col"}
            ]
        """.trimIndent()
        val rows = JsonTableImporter.parseToTableRows(raw)
        assertEquals(3, rows.size)
        assertEquals(listOf("id", "name", "score", "note"), rows[0])
        assertEquals(listOf("007", "Español ñ", "99", ""), rows[1])
        assertEquals(listOf("042", "中文", "", "extra col"), rows[2])
    }

    @Test
    fun jsonTableImporter_unwrapsDataObjectWrapper() {
        val raw = """{"ok": true, "data": [{"a": 1, "b": "x"}, {"a": 2, "b": "y"}]}"""
        val rows = JsonTableImporter.parseToTableRows(raw)
        assertEquals(3, rows.size)
        assertEquals(listOf("a", "b"), rows[0])
        assertEquals(listOf("1", "x"), rows[1])
        assertEquals(listOf("2", "y"), rows[2])
    }

    @Test(expected = IllegalArgumentException::class)
    fun jsonTableImporter_rejectsPrimitiveTopLevel() {
        JsonTableImporter.parseToTableRows("42")
    }

    @Test
    fun sqlTableImageExporter_rendersWideTableAndExportsPngAndJpeg() {
        val table = SqlOutputBlock.Table(
            columns = (1..8).map { "column_$it" },
            rows = listOf(
                (1..8).map { if (it == 3) "NULL" else "value_$it" },
                (1..8).map { "row2_item_$it" }
            ),
            footer = "2 rows in set"
        )
        val bitmap = SqlTableImageExporter.renderBitmap(table, "SELECT * FROM wide_sales;")
        try {
            assertEquals(Bitmap.Config.ARGB_8888, bitmap.config)
            assertTrue("Expected wide bitmap width, got ${bitmap.width}", bitmap.width >= 900)
            assertTrue("Expected valid bitmap height, got ${bitmap.height}", bitmap.height >= 250)
        } finally {
            bitmap.recycle()
        }

        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val storage = OutputStorage(ctx)
        val png = SqlTableImageExporter.export(storage, table, "wide_sales", TableImageFormat.PNG, null)
        val jpg = SqlTableImageExporter.export(storage, table, "wide_sales", TableImageFormat.JPG, null)
        val pngBytes = ctx.contentResolver.openInputStream(png.uri)?.use { it.readBytes() } ?: ByteArray(0)
        val jpgBytes = ctx.contentResolver.openInputStream(jpg.uri)?.use { it.readBytes() } ?: ByteArray(0)
        assertTrue(png.fileName.endsWith(".png"))
        assertTrue(jpg.fileName.endsWith(".jpg"))
        assertTrue("Expected real PNG header, got ${pngBytes.size} bytes", pngBytes.size > 100 && pngBytes[0] == 0x89.toByte() && pngBytes[1] == 0x50.toByte())
        assertTrue("Expected real JPEG header, got ${jpgBytes.size} bytes", jpgBytes.size > 100 && jpgBytes[0] == 0xFF.toByte() && jpgBytes[1] == 0xD8.toByte())
    }

    @Test
    fun sqlTableImageExporter_handlesEmptyTableSafely() {
        val empty = SqlOutputBlock.Table(columns = listOf("id", "label"), rows = emptyList(), footer = "0 rows")
        val bmp = SqlTableImageExporter.renderBitmap(empty, "SELECT * FROM empty_tbl;")
        try {
            assertTrue(bmp.width >= 320 && bmp.height >= 180)
        } finally {
            bmp.recycle()
        }
    }
}
