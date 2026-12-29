package com.example.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.converter.OutputStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalSqlEngineTest {

    private lateinit var context: Context
    private lateinit var engine: LocalSqlEngine

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "local_databases").deleteRecursively()
        engine = LocalSqlEngine(context)
    }

    @Test
    fun splitStatements_handlesQuotesCommentsAndSemicolons() {
        val sql = """
            -- leading comment; ignored
            # hash comment; ignored
            /* block; comment */
            CREATE TABLE items (id INT, note TEXT);
            INSERT INTO items VALUES (1, 'a; b; ''quoted'''), (2, 'escaped \' semi;');
            SELECT `id`, "note" FROM items;
        """.trimIndent()

        val stmts = SqlScriptHelper.splitStatements(sql)
        assertEquals(3, stmts.size)
        assertTrue(stmts[0].startsWith("CREATE TABLE"))
        assertTrue(stmts[1].contains("'a; b; ''quoted'''"))
        assertTrue(stmts[1].contains("'escaped \\' semi;'"))
        assertTrue(stmts[2].startsWith("SELECT"))
    }

    @Test
    fun normalizeMariaDbCreateTable_convertsAutoIncrementAndIndexes() {
        val raw = """
            CREATE TABLE `users` (
              `id` int(11) unsigned NOT NULL AUTO_INCREMENT,
              `email` varchar(120) CHARACTER SET utf8mb4 NOT NULL COMMENT 'user email',
              `active` tinyint(1) DEFAULT 1,
              PRIMARY KEY (`id`),
              UNIQUE KEY `uq_email` (`email`),
              KEY `idx_active` (`active`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
        """.trimIndent()

        val norm = SqlScriptHelper.normalizeMariaDbStatement(raw)
        assertTrue(norm is NormalizedStatement.Run)
        val sql = (norm as NormalizedStatement.Run).sql
        assertTrue("Expected INTEGER PRIMARY KEY AUTOINCREMENT in: $sql", sql.contains("INTEGER PRIMARY KEY AUTOINCREMENT"))
        assertTrue("Expected UNIQUE (`email`) in: $sql", sql.contains("UNIQUE (`email`)"))
        assertFalse("ENGINE should be stripped: $sql", sql.contains("ENGINE=", ignoreCase = true))
        assertFalse("idx_active KEY should be stripped: $sql", sql.contains("idx_active"))
        assertFalse("COMMENT should be stripped: $sql", sql.contains("COMMENT", ignoreCase = true))
    }

    @Test
    fun databaseLifecycleAndMariaDbCommands_workEndToEnd() {
        val created = engine.execute("default", "CREATE DATABASE shop;")
        assertTrue(created.ok)
        assertEquals("shop", created.activeDb)

        val dbs = engine.execute("shop", "SHOW DATABASES;")
        assertTrue(dbs.ok)
        assertTrue(dbs.output.contains("default"))
        assertTrue(dbs.output.contains("shop"))

        val ddl = engine.execute(
            "shop",
            """
            CREATE TABLE products (id INTEGER PRIMARY KEY AUTOINCREMENT, code TEXT, name TEXT);
            INSERT INTO products (code, name) VALUES ('007', 'Café ñ 中文');
            """.trimIndent()
        )
        assertTrue(ddl.output, ddl.ok)

        val tables = engine.execute("shop", "SHOW TABLES;")
        assertTrue(tables.ok)
        assertTrue(tables.output.contains("products"))

        val desc = engine.execute("shop", "DESCRIBE products;")
        assertTrue(desc.ok)
        assertTrue(desc.output.contains("code"))

        val select = engine.execute("shop", "SELECT id, code, name FROM products;")
        assertTrue(select.ok)
        assertTrue(select.output.contains("007"))
        assertTrue(select.output.contains("Café ñ 中文"))
        assertTrue(select.output.contains("+---"))

        val switched = engine.execute("shop", "USE default;")
        assertTrue(switched.ok)
        assertEquals("default", switched.activeDb)

        val dropped = engine.execute("default", "DROP DATABASE shop;")
        assertTrue(dropped.ok)
        assertEquals(listOf("default"), engine.listDatabases().map { it.name })
    }

    @Test
    fun importCsv_preservesLeadingZerosQuotedCommasAndUnicode() {
        val csvFile = File(context.cacheDir, "people.csv")
        csvFile.writeText(
            "code,full_name,city\n" +
                "007,\"Bond, James\",\"Español ñ 中文\"\n" +
                "042,Ada Lovelace,London\n",
            Charsets.UTF_8
        )

        val res = engine.importFile(context.contentResolver, Uri.fromFile(csvFile), "people.csv", "default")
        assertTrue(res.output, res.ok)
        assertTrue(res.output.contains("people"))

        val query = engine.execute("default", "SELECT code, full_name, city FROM people ORDER BY code;")
        assertTrue(query.output, query.ok)
        assertTrue(query.output.contains("007"))
        assertTrue(query.output.contains("Bond, James"))
        assertTrue(query.output.contains("Español ñ 中文"))
        csvFile.delete()
    }

    @Test
    fun importMariaDbDumpSql_runsAndSkipsNoiseDirectives() {
        val dumpFile = File(context.cacheDir, "sample_mariadb.sql")
        dumpFile.writeText(
            """
            -- MariaDB dump
            SET NAMES utf8mb4;
            /*!40101 SET @OLD_CHARACTER_SET_CLIENT=@@CHARACTER_SET_CLIENT */;
            LOCK TABLES `customers` WRITE;
            CREATE TABLE `customers` (
              `id` int(11) NOT NULL AUTO_INCREMENT,
              `name` varchar(80) NOT NULL,
              PRIMARY KEY (`id`),
              KEY `idx_name` (`name`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
            INSERT INTO `customers` (`id`, `name`) VALUES (1, 'O\'Reilly'), (2, 'Ana ñ');
            UNLOCK TABLES;
            """.trimIndent(),
            Charsets.UTF_8
        )

        val res = engine.importFile(context.contentResolver, Uri.fromFile(dumpFile), "sample_mariadb.sql", "default")
        assertTrue(res.output, res.ok)

        val query = engine.execute("default", "SELECT id, name FROM customers ORDER BY id;")
        assertTrue(query.output, query.ok)
        assertTrue(query.output.contains("O'Reilly"))
        assertTrue(query.output.contains("Ana ñ"))
        dumpFile.delete()
    }

    @Test
    fun importTxt_autoDetectsSqlAndTsv() {
        val sqlTxt = File(context.cacheDir, "notes_sql.txt")
        sqlTxt.writeText(
            "CREATE TABLE notes (id INTEGER PRIMARY KEY, text TEXT);\nINSERT INTO notes VALUES (1, 'hi');\n",
            Charsets.UTF_8
        )
        val r1 = engine.importFile(context.contentResolver, Uri.fromFile(sqlTxt), "notes_sql.txt", "default")
        assertTrue(r1.output, r1.ok)
        assertTrue(engine.execute("default", "SELECT text FROM notes;").output.contains("hi"))
        sqlTxt.delete()

        val tsvTxt = File(context.cacheDir, "scores.txt")
        tsvTxt.writeText("player\tscore\nAlex\t009\nBea\t015\n", Charsets.UTF_8)
        val r2 = engine.importFile(context.contentResolver, Uri.fromFile(tsvTxt), "scores.txt", "default")
        assertTrue(r2.output, r2.ok)
        assertTrue(engine.execute("default", "SELECT player, score FROM scores;").output.contains("009"))
        tsvTxt.delete()
    }

    @Test
    fun importDb_acceptsValidSqliteAndRejectsInvalidFile() {
        val fakeFile = File(context.cacheDir, "not_a_db.db")
        fakeFile.writeText("plain text pretending to be db")
        val badRes = engine.importFile(context.contentResolver, Uri.fromFile(fakeFile), "not_a_db.db", "default")
        assertFalse(badRes.ok)
        assertTrue(badRes.output.contains("not SQLite format 3"))
        fakeFile.delete()

        val realFile = File(context.cacheDir, "imported_sample.db")
        realFile.delete()
        SQLiteDatabase.openOrCreateDatabase(realFile, null).use { db ->
            db.execSQL("CREATE TABLE books (title TEXT);")
            db.execSQL("INSERT INTO books VALUES ('Dune');")
        }
        val goodRes = engine.importFile(context.contentResolver, Uri.fromFile(realFile), "imported_sample.db", "default")
        assertTrue(goodRes.output, goodRes.ok)
        assertEquals("imported_sample", goodRes.activeDb)
        assertTrue(engine.execute(goodRes.activeDb, "SELECT title FROM books;").output.contains("Dune"))
        realFile.delete()
    }

    @Test
    fun exportSqlDump_roundTripsIntoFreshDatabase() {
        engine.execute(
            "default",
            "CREATE TABLE ledger (id INTEGER PRIMARY KEY, label TEXT); INSERT INTO ledger VALUES (1, 'Café''s \"Tab\"');"
        )
        val storage = OutputStorage(context)
        val ref = engine.exportSqlDump(storage, "default", customTreeUri = null)
        assertNotNull(ref.uri)
        val sqlDumpText = context.contentResolver.openInputStream(ref.uri)?.bufferedReader()?.readText().orEmpty()
        assertTrue(sqlDumpText.contains("CREATE TABLE ledger"))
        assertTrue(sqlDumpText.contains("INSERT INTO"))

        val dumpFile = File(context.cacheDir, "roundtrip.sql").apply { writeText(sqlDumpText, Charsets.UTF_8) }
        engine.execute("default", "CREATE DATABASE restored;")
        val imported = engine.importFile(context.contentResolver, Uri.fromFile(dumpFile), "roundtrip.sql", "restored")
        assertTrue(imported.output, imported.ok)
        val check = engine.execute("restored", "SELECT label FROM ledger;")
        assertTrue("Expected Café's \"Tab\" in:\n${check.output}\nImport:\n${imported.output}", check.output.contains("Café's \"Tab\""))
        dumpFile.delete()
    }

    @Test
    fun importJson_createsTableAndPreservesLeadingZerosAndUnicode() {
        val jsonFile = File(context.cacheDir, "items.json")
        jsonFile.writeText(
            """[{"sku":"007","title":"Café ñ"},{"sku":"012","title":"Tea"}]""",
            Charsets.UTF_8
        )
        val res = engine.importFile(context.contentResolver, Uri.fromFile(jsonFile), "items.json", "default")
        assertTrue(res.output, res.ok)
        val query = engine.execute("default", "SELECT sku, title FROM items ORDER BY sku;")
        assertTrue(query.output, query.ok)
        assertTrue(query.output.contains("007"))
        assertTrue(query.output.contains("Café ñ"))
        jsonFile.delete()
    }
}
