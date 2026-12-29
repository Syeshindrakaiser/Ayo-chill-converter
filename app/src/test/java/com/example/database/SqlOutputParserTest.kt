package com.example.database

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SqlOutputParserTest {

    @Test
    fun parse_convertsAsciiTableAndFooterIntoStructuredTableBlock() {
        val raw = """
            +----+-------+------+
            | id | name  | note |
            +----+-------+------+
            | 1  | Alice | NULL |
            | 2  | Bob   | hi   |
            +----+-------+------+
            2 rows in set (0.00 sec)
        """.trimIndent()

        val blocks = SqlOutputParser.parse(raw, overallOk = true)
        assertEquals(1, blocks.size)
        val table = blocks.first() as SqlOutputBlock.Table
        assertEquals(listOf("id", "name", "note"), table.columns)
        assertEquals(2, table.rows.size)
        assertEquals(listOf("1", "Alice", "NULL"), table.rows[0])
        assertEquals(listOf("2", "Bob", "hi"), table.rows[1])
        assertEquals("2 rows in set (0.00 sec)", table.footer)
    }

    @Test
    fun parse_handlesStatusErrorAndCreateTableCodeBlocks() {
        val okBlocks = SqlOutputParser.parse("Query OK, 3 row(s) affected.", overallOk = true)
        assertTrue(okBlocks.first() is SqlOutputBlock.Status)
        assertFalse((okBlocks.first() as SqlOutputBlock.Status).isError)

        val errBlocks = SqlOutputParser.parse("ERROR 1064 (42000): You have an error in your SQL syntax", overallOk = false)
        assertTrue(errBlocks.first() is SqlOutputBlock.Status)
        assertTrue((errBlocks.first() as SqlOutputBlock.Status).isError)

        val ddlBlocks = SqlOutputParser.parse("CREATE TABLE users (id INT PRIMARY KEY, name TEXT);", overallOk = true)
        assertTrue(ddlBlocks.first() is SqlOutputBlock.Code)
    }

    @Test
    fun parse_handlesImportSummaryFollowedByPreviewTable() {
        val raw = """
            Imported CSV into table 'people' in database 'default' (2 rows, 2 cols).
            +------+-------+
            | code | name  |
            +------+-------+
            | 007  | James |
            | 042  | Ada   |
            +------+-------+
            2 rows
        """.trimIndent()

        val blocks = SqlOutputParser.parse(raw, overallOk = true)
        assertEquals(2, blocks.size)
        assertTrue(blocks[0] is SqlOutputBlock.Status)
        assertFalse((blocks[0] as SqlOutputBlock.Status).isError)
        val table = blocks[1] as SqlOutputBlock.Table
        assertEquals(listOf("code", "name"), table.columns)
        assertEquals("007", table.rows[0][0])
        assertEquals("2 rows", table.footer)
    }
}
