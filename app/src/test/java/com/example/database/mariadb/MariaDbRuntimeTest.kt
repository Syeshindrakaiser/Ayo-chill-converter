package com.example.database.mariadb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MariaDbRuntimeTest {

    @Test
    fun detectBinaries_reportsMissingWhenNotBundled() {
        val dir = createTempDirectory("empty_native_libs").toFile()
        try {
            val (bins, missing) = MariaDbConfig.detectBinaries(dir)
            assertNull(bins)
            assertEquals(listOf("libmariadbd.so", "libmariadb.so"), missing)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun detectBinaries_succeedsWhenExecutableServerAndClientPresent() {
        val dir = createTempDirectory("mock_native_libs").toFile()
        try {
            val server = File(dir, "libmariadbd.so").apply { writeText("bin"); setExecutable(true) }
            val client = File(dir, "libmariadb.so").apply { writeText("bin"); setExecutable(true) }
            val dump = File(dir, "libmariadb_dump.so").apply { writeText("bin"); setExecutable(true) }

            val (bins, missing) = MariaDbConfig.detectBinaries(dir)
            assertNotNull(bins)
            assertTrue(missing.isEmpty())
            assertEquals(server.absolutePath, bins?.serverBin?.absolutePath)
            assertEquals(client.absolutePath, bins?.clientBin?.absolutePath)
            assertEquals(dump.absolutePath, bins?.dumpBin?.absolutePath)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun buildMyCnf_enforcesOfflineUnixSocketAndMobileTuning() {
        val root = createTempDirectory("mariadb_cfg").toFile()
        try {
            val share = File(root, "share").apply { mkdirs() }
            File(share, "english").apply { mkdirs() }.let { File(it, "errmsg.sys").writeText("msg") }
            File(share, "charsets").mkdirs()

            val cnf = MariaDbConfig.buildMyCnf(
                baseDir = root,
                dataDir = File(root, "datadir"),
                shareDir = share,
                socketFile = File(root, "mysql.sock"),
                pidFile = File(root, "mariadb.pid"),
                errorLogFile = File(root, "error.log"),
                tmpDir = File(root, "tmp")
            )
            assertTrue(cnf.contains("skip-networking=1"))
            assertTrue(cnf.contains("event_scheduler=ON"))
            assertTrue(cnf.contains("innodb_buffer_pool_size=32M"))
            assertTrue(cnf.contains("character-set-server=utf8mb4"))
            assertTrue(cnf.contains("lc-messages-dir="))
            assertTrue(cnf.contains("character-sets-dir="))
            assertTrue(cnf.contains("mysql.sock"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun formatCommandWithSentinel_handlesStandardAndDelimiterProcedureBlocks() {
        val s1 = MariaDbConfig.formatCommandWithSentinel("SELECT 1", "__SENT1__")
        assertTrue(s1.startsWith("SELECT 1;\n"))
        assertTrue(s1.contains("SELECT '__SENT1__' AS __ayo_sentinel__;"))

        val proc = """
            DELIMITER //
            CREATE PROCEDURE demo_sig()
            BEGIN
              SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'boom';
            END //
        """.trimIndent()
        val s2 = MariaDbConfig.formatCommandWithSentinel(proc, "__SENT2__")
        assertTrue("Expected DELIMITER reset before sentinel in:\n$s2", s2.contains("DELIMITER ;\nSELECT '__SENT2__'"))
    }

    @Test
    fun extractUntilSentinel_stripsSentinelTableFrame() {
        val raw = """
            +----+-------+
            | id | name  |
            +----+-------+
            | 1  | Alice |
            +----+-------+
            +------------------+
            | __ayo_sentinel__ |
            +------------------+
            | __DONE_1__       |
            +------------------+
        """.trimIndent()
        val extracted = MariaDbConfig.extractUntilSentinel(raw, "__DONE_1__")
        assertNotNull(extracted)
        assertTrue(extracted!!.contains("Alice"))
        assertFalse(extracted.contains("__ayo_sentinel__"))
        assertFalse(extracted.contains("__DONE_1__"))
        assertNull(MariaDbConfig.extractUntilSentinel("still running...", "__DONE_1__"))
    }

    @Test
    fun buildCsvToMariaDbSql_preservesLeadingZerosEscapesAndUnicode() {
        val rows = listOf(
            listOf("code", "label", "notes"),
            listOf("007", "O'Reilly\\Co", "Español ñ 中文")
        )
        val plan = MariaDbConfig.buildCsvToMariaDbSql("my data", rows, existingTables = setOf("my_data"))
        assertEquals("my_data_1", plan.tableName)
        assertEquals(1, plan.rowCount)
        assertTrue(plan.sqlStatements.first().contains("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4"))
        val insert = plan.sqlStatements.first { it.startsWith("INSERT INTO") }
        assertTrue(insert.contains("'007'"))
        assertTrue(insert.contains("'O\\'Reilly\\\\Co'"))
        assertTrue(insert.contains("'Español ñ 中文'"))
    }

    @Test
    fun classifyImportFile_routesSqliteSqlCsvTsvAndTxtCorrectly() {
        assertEquals(DatabaseImportRoute.SQLITE_DB, MariaDbConfig.classifyImportFile("legacy.db"))
        assertEquals(DatabaseImportRoute.SQLITE_DB, MariaDbConfig.classifyImportFile("notes.sqlite3"))
        assertEquals(DatabaseImportRoute.MARIADB_SQL, MariaDbConfig.classifyImportFile("dump.sql"))
        assertEquals(DatabaseImportRoute.MARIADB_JSON, MariaDbConfig.classifyImportFile("records.json"))
        assertEquals(DatabaseImportRoute.MARIADB_CSV, MariaDbConfig.classifyImportFile("sales.csv"))
        assertEquals(DatabaseImportRoute.MARIADB_TSV, MariaDbConfig.classifyImportFile("scores.tsv"))
        assertEquals(
            DatabaseImportRoute.MARIADB_SQL,
            MariaDbConfig.classifyImportFile("proc.txt", "CREATE PROCEDURE p() BEGIN SELECT 1; END;")
        )
        assertEquals(
            DatabaseImportRoute.MARIADB_TSV,
            MariaDbConfig.classifyImportFile("data.txt", "a\tb\n1\t2\n")
        )
        assertEquals(
            DatabaseImportRoute.UNSUPPORTED,
            MariaDbConfig.classifyImportFile("random.txt", "just a plain note")
        )
    }
}
