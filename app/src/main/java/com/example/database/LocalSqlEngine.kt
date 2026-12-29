package com.example.database

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import com.example.converter.FileFormatUtils
import com.example.converter.OutputFileRef
import com.example.converter.OutputStorage
import com.example.converter.TextDecoderAndCsv
import java.io.File
import java.io.IOException
import java.util.Locale

data class LocalDbInfo(
    val name: String,
    val sizeBytes: Long
)

data class SqlExecutionResult(
    val activeDb: String,
    val output: String,
    val ok: Boolean
)

data class SqlImportResult(
    val activeDb: String,
    val output: String,
    val ok: Boolean
)

/**
 * Built-in local SQLite database engine living completely inside Ayo Converter.
 * Supports MariaDB-style commands (SHOW DATABASES, SHOW TABLES, USE, DESCRIBE),
 * multi-database switching, collision-safe .db/.sqlite/.sql/.csv/.tsv/.txt imports,
 * and .sql / .db / .csv exports with zero external apps or Termux dependency.
 */
class LocalSqlEngine(private val context: Context) {

    private val dbDir: File = File(context.filesDir, "local_databases").apply { mkdirs() }
    private val sqliteMagic = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    companion object {
        const val DEFAULT_DB = "default"
        private const val MAX_DISPLAY_ROWS = 200
        private const val MAX_TEXT_IMPORT_BYTES = 20L * 1024L * 1024L
        private const val MAX_DB_IMPORT_BYTES = 100L * 1024L * 1024L

        val HELP_TEXT = """
            Built-in Local SQL Terminal (SQLite engine)
            Note: Runs fully inside Ayo with zero Termux needed.

            MariaDB-style commands:
              SHOW DATABASES;
              CREATE DATABASE shop;
              USE shop;
              DROP DATABASE old_db;
              SHOW TABLES;
              DESCRIBE users;
              SHOW CREATE TABLE users;
              SELECT DATABASE();
              HELP;

            Standard SQL works too:
              CREATE TABLE notes (id INTEGER PRIMARY KEY, body TEXT);
              INSERT INTO notes (body) VALUES ('hello');
              SELECT * FROM notes;

            Import button supports:
              .db / .sqlite / .sqlite3  (copies safely into Ayo)
              .sql                      (SQLite & MariaDB dumps)
              .csv / .tsv               (creates table from header)
              .txt                      (auto-detects SQL or table)
        """.trimIndent()
    }

    init {
        ensureDefaultDatabase()
    }

    private fun ensureDefaultDatabase(): String {
        val existing = listDatabases()
        if (existing.isEmpty()) {
            val file = dbFile(DEFAULT_DB)
            SQLiteDatabase.openOrCreateDatabase(file, null).use { }
            return DEFAULT_DB
        }
        return existing.first().name
    }

    private fun dbFile(dbName: String): File {
        val safe = SqlScriptHelper.sanitizeDbName(dbName)
        val file = File(dbDir, "$safe.db").canonicalFile
        val root = dbDir.canonicalFile
        if (file.parentFile != root) {
            throw SecurityException("Invalid database name: $dbName")
        }
        return file
    }

    fun resolveActiveDb(requested: String?): String {
        val available = listDatabases().map { it.name }
        if (available.isEmpty()) return ensureDefaultDatabase()
        if (!requested.isNullOrBlank()) {
            val safe = SqlScriptHelper.sanitizeDbName(requested)
            if (available.any { it.equals(safe, ignoreCase = true) }) {
                return available.first { it.equals(safe, ignoreCase = true) }
            }
        }
        return available.firstOrNull { it == DEFAULT_DB } ?: available.first()
    }

    fun listDatabases(): List<LocalDbInfo> {
        val files = dbDir.listFiles { f -> f.isFile && f.name.endsWith(".db", ignoreCase = true) }
            .orEmpty()
            .sortedBy { it.name.lowercase(Locale.ROOT) }
        return files.map { f ->
            LocalDbInfo(
                name = f.name.removeSuffix(".db"),
                sizeBytes = f.length()
            )
        }
    }

    fun listTables(dbName: String): List<String> {
        val file = dbFile(resolveActiveDb(dbName))
        if (!file.exists()) return emptyList()
        return SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            val tables = mutableListOf<String>()
            db.rawQuery(
                "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name",
                null
            ).use { c ->
                while (c.moveToNext()) tables.add(c.getString(0))
            }
            tables
        }
    }

    fun execute(currentDb: String, rawInput: String): SqlExecutionResult {
        var active = resolveActiveDb(currentDb)
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return SqlExecutionResult(active, "", true)

        val statements = SqlScriptHelper.splitStatements(trimmed)
        if (statements.isEmpty()) return SqlExecutionResult(active, "", true)

        val outputs = mutableListOf<String>()
        var allOk = true

        for (rawStmt in statements) {
            val stmt = SqlScriptHelper.stripLeadingComments(rawStmt).trim()
            if (stmt.isEmpty()) continue
            val res = runSingleStatement(active, stmt)
            active = res.activeDb
            if (res.output.isNotBlank()) outputs.add(res.output)
            if (!res.ok) {
                allOk = false
                break
            }
        }

        return SqlExecutionResult(
            activeDb = active,
            output = outputs.joinToString("\n\n").ifBlank { "OK" },
            ok = allOk
        )
    }

    private fun runSingleStatement(currentDb: String, stmt: String): SqlExecutionResult {
        val upper = stmt.uppercase(Locale.ROOT)

        // HELP
        if (upper == "HELP" || stmt == "\\h" || stmt == "\\?") {
            return SqlExecutionResult(currentDb, HELP_TEXT, true)
        }

        // SELECT DATABASE()
        if (Regex("(?i)^SELECT\\s+DATABASE\\s*\\(\\s*\\)$").matches(stmt)) {
            return SqlExecutionResult(
                currentDb,
                SqlScriptHelper.formatAsciiTable(listOf("DATABASE()"), listOf(listOf(currentDb))),
                true
            )
        }

        // SHOW DATABASES
        if (Regex("(?i)^SHOW\\s+DATABASES$").matches(stmt)) {
            val dbs = listDatabases()
            val rows = dbs.map { info ->
                val marker = if (info.name == currentDb) "*" else ""
                listOf(info.name, FileFormatUtils.formatBytes(info.sizeBytes), marker)
            }
            return SqlExecutionResult(
                currentDb,
                SqlScriptHelper.formatAsciiTable(listOf("Database", "Size", "Active"), rows),
                true
            )
        }

        // CREATE DATABASE [IF NOT EXISTS] name
        Regex("(?i)^CREATE\\s+(?:DATABASE|SCHEMA)(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+([`\"']?[^\\s;`\"']+[`\"']?)(?:\\s+.*)?$")
            .find(stmt)?.let { match ->
                val ifNotExists = upper.contains("IF NOT EXISTS")
                val name = SqlScriptHelper.sanitizeDbName(match.groupValues[1])
                val target = dbFile(name)
                if (target.exists()) {
                    return if (ifNotExists) {
                        SqlExecutionResult(currentDb, "Database '$name' already exists.", true)
                    } else {
                        SqlExecutionResult(currentDb, "Error: Database '$name' already exists.", false)
                    }
                }
                SQLiteDatabase.openOrCreateDatabase(target, null).use { }
                return SqlExecutionResult(name, "Created and switched to database '$name'.", true)
            }

        // DROP DATABASE [IF EXISTS] name
        Regex("(?i)^DROP\\s+(?:DATABASE|SCHEMA)(?:\\s+IF\\s+EXISTS)?\\s+([`\"']?[^\\s;`\"']+[`\"']?)$")
            .find(stmt)?.let { match ->
                val ifExists = upper.contains("IF EXISTS")
                val name = SqlScriptHelper.sanitizeDbName(match.groupValues[1])
                val target = dbFile(name)
                if (!target.exists()) {
                    return if (ifExists) {
                        SqlExecutionResult(currentDb, "Database '$name' did not exist.", true)
                    } else {
                        SqlExecutionResult(currentDb, "Error: Database '$name' not found.", false)
                    }
                }
                target.delete()
                File("${target.path}-wal").delete()
                File("${target.path}-shm").delete()
                File("${target.path}-journal").delete()
                val nextActive = ensureDefaultDatabase()
                val resolved = if (currentDb.equals(name, true)) nextActive else resolveActiveDb(currentDb)
                return SqlExecutionResult(resolved, "Dropped database '$name'. Active: '$resolved'.", true)
            }

        // USE name
        Regex("(?i)^USE\\s+([`\"']?[^\\s;`\"']+[`\"']?)$").find(stmt)?.let { match ->
            val name = SqlScriptHelper.sanitizeDbName(match.groupValues[1])
            val target = dbFile(name)
            if (!target.exists()) {
                return SqlExecutionResult(
                    currentDb,
                    "Error: Database '$name' not found. Run CREATE DATABASE $name; or SHOW DATABASES;",
                    false
                )
            }
            return SqlExecutionResult(name, "Database changed to '$name'.", true)
        }

        // SHOW TABLES / SHOW FULL TABLES
        if (Regex("(?i)^SHOW\\s+(?:FULL\\s+)?TABLES$").matches(stmt)) {
            return runReadQuery(
                currentDb,
                "SELECT name AS \"Tables_in_$currentDb\", type AS \"Type\" " +
                    "FROM sqlite_master WHERE type IN ('table','view') AND name NOT LIKE 'sqlite_%' ORDER BY name"
            )
        }

        // DESCRIBE table / DESC table / SHOW COLUMNS FROM table
        val descMatch = Regex("(?i)^(?:DESCRIBE|DESC)\\s+([`\"']?[^\\s;`\"']+[`\"']?)$").find(stmt)
            ?: Regex("(?i)^SHOW\\s+(?:FULL\\s+)?(?:COLUMNS|FIELDS)\\s+FROM\\s+([`\"']?[^\\s;`\"']+[`\"']?)$").find(stmt)
        if (descMatch != null) {
            val tableName = descMatch.groupValues[1].trim('`', '"', '\'')
            return runReadQuery(currentDb, "PRAGMA table_info(${SqlScriptHelper.quoteIdent(tableName)})")
        }

        // SHOW CREATE TABLE table
        Regex("(?i)^SHOW\\s+CREATE\\s+TABLE\\s+([`\"']?[^\\s;`\"']+[`\"']?)$").find(stmt)?.let { match ->
            val tableName = match.groupValues[1].trim('`', '"', '\'')
            val file = dbFile(currentDb)
            return try {
                SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery(
                        "SELECT sql FROM sqlite_master WHERE name = ? AND type IN ('table','view')",
                        arrayOf(tableName)
                    ).use { c ->
                        if (c.moveToFirst()) {
                            SqlExecutionResult(currentDb, (c.getString(0) ?: "(empty)") + ";", true)
                        } else {
                            SqlExecutionResult(currentDb, "Error: Table '$tableName' not found.", false)
                        }
                    }
                }
            } catch (e: Exception) {
                SqlExecutionResult(currentDb, "Error: ${e.message}", false)
            }
        }

        // Normalize MariaDB syntax if typed directly
        val normalized = SqlScriptHelper.normalizeMariaDbStatement(stmt)
        val sqlToRun = when (normalized) {
            is NormalizedStatement.Skip -> return SqlExecutionResult(currentDb, "Skipped (${normalized.reason}).", true)
            is NormalizedStatement.Run -> normalized.sql
        }

        val firstWord = sqlToRun.substringBefore(' ').substringBefore('\n').substringBefore('\t')
            .uppercase(Locale.ROOT)
        val isQuery = firstWord in setOf("SELECT", "PRAGMA", "WITH", "EXPLAIN", "VALUES")
        return if (isQuery) {
            runReadQuery(currentDb, sqlToRun)
        } else {
            runWriteStatement(currentDb, sqlToRun)
        }
    }

    private fun runReadQuery(dbName: String, sql: String): SqlExecutionResult {
        val file = dbFile(dbName)
        return try {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery(sql, null).use { cursor ->
                    val cols = cursor.columnNames.toList()
                    val rows = mutableListOf<List<String>>()
                    var truncated = false
                    while (cursor.moveToNext()) {
                        if (rows.size >= MAX_DISPLAY_ROWS) {
                            truncated = true
                            break
                        }
                        rows.add(readRowStrings(cursor))
                    }
                    val note = if (truncated) "showing first $MAX_DISPLAY_ROWS rows" else null
                    val tableText = SqlScriptHelper.formatAsciiTable(cols, rows, truncatedNote = note)
                    SqlExecutionResult(dbName, tableText, true)
                }
            }
        } catch (e: Exception) {
            SqlExecutionResult(dbName, "SQL error: ${e.message}", false)
        }
    }

    private fun runWriteStatement(dbName: String, sql: String): SqlExecutionResult {
        val file = dbFile(dbName)
        return try {
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.execSQL(sql)
                val upper = sql.uppercase(Locale.ROOT)
                val changes = if (upper.startsWith("INSERT") || upper.startsWith("UPDATE") ||
                    upper.startsWith("DELETE") || upper.startsWith("REPLACE")
                ) {
                    db.rawQuery("SELECT changes()", null).use { c ->
                        if (c.moveToFirst()) c.getLong(0) else 0L
                    }
                } else -1L
                val msg = if (changes >= 0) "Query OK, $changes row(s) affected." else "Query OK."
                SqlExecutionResult(dbName, msg, true)
            }
        } catch (e: Exception) {
            SqlExecutionResult(dbName, "SQL error: ${e.message}", false)
        }
    }

    private fun readRowStrings(cursor: Cursor): List<String> {
        val cols = cursor.columnCount
        return List(cols) { idx ->
            when (cursor.getType(idx)) {
                Cursor.FIELD_TYPE_NULL -> "NULL"
                Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(idx).toString()
                Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(idx).toString()
                Cursor.FIELD_TYPE_STRING -> cursor.getString(idx) ?: "NULL"
                Cursor.FIELD_TYPE_BLOB -> "<BLOB ${cursor.getBlob(idx)?.size ?: 0}B>"
                else -> cursor.getString(idx) ?: "NULL"
            }
        }
    }

    /**
     * Imports a user-picked file (.db/.sqlite/.sqlite3, .sql, .csv/.tsv, or .txt) into local storage.
     * Never overwrites existing databases or tables.
     */
    fun importFile(
        resolver: ContentResolver,
        uri: Uri,
        displayName: String,
        currentDb: String
    ): SqlImportResult {
        val active = resolveActiveDb(currentDb)
        val ext = FileFormatUtils.extensionOf(displayName)
        val stem = FileFormatUtils.baseNameWithoutExtension(displayName)

        return try {
            when (ext) {
                "db", "sqlite", "sqlite3" -> importSqliteFile(resolver, uri, stem, active)
                "csv" -> importDelimitedFile(resolver, uri, stem, active, forcedDelimiter = null)
                "tsv" -> importDelimitedFile(resolver, uri, stem, active, forcedDelimiter = '\t')
                "sql" -> importSqlScriptFile(resolver, uri, displayName, active)
                "json" -> {
                    val text = readBoundedText(resolver, uri)
                    val rows = JsonTableImporter.parseToTableRows(text)
                    importParsedRowsIntoNewTable(rows, "JSON", stem, active)
                }
                "txt" -> importTextAutoFile(resolver, uri, displayName, stem, active)
                else -> {
                    // Fallback: inspect magic bytes for SQLite database even without .db extension
                    val head = ByteArray(16)
                    val read = resolver.openInputStream(uri)?.use { it.read(head) } ?: 0
                    if (read == 16 && head.contentEquals(sqliteMagic)) {
                        importSqliteFile(resolver, uri, stem, active)
                    } else {
                        SqlImportResult(
                            active,
                            "Unsupported file type '.$ext'. Supported: .db, .sqlite, .sqlite3, .sql, .json, .csv, .tsv, .txt",
                            false
                        )
                    }
                }
            }
        } catch (e: Exception) {
            SqlImportResult(active, "Import failed for $displayName: ${e.message}", false)
        }
    }

    private fun importSqliteFile(
        resolver: ContentResolver,
        uri: Uri,
        rawStem: String,
        fallbackDb: String
    ): SqlImportResult {
        val base = SqlScriptHelper.sanitizeDbName(rawStem)
        var targetName = base
        var idx = 1
        while (dbFile(targetName).exists()) {
            targetName = "${base}_$idx"
            idx++
        }
        val dest = dbFile(targetName)

        var totalBytes = 0L
        try {
            resolver.openInputStream(uri)?.use { input ->
                dest.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n <= 0) break
                        totalBytes += n
                        if (totalBytes > MAX_DB_IMPORT_BYTES) {
                            throw IOException("Database file exceeds 100 MB safety limit.")
                        }
                        output.write(buffer, 0, n)
                    }
                }
            } ?: throw IOException("Could not open selected file.")

            if (totalBytes < 16) {
                dest.delete()
                return SqlImportResult(fallbackDb, "Rejected: file is not a valid SQLite database.", false)
            }
            val header = ByteArray(16)
            dest.inputStream().use { it.read(header) }
            if (!header.contentEquals(sqliteMagic)) {
                dest.delete()
                return SqlImportResult(
                    fallbackDb,
                    "Rejected: file header is not SQLite format 3. If it's a MariaDB/SQL dump, rename it to .sql and import again.",
                    false
                )
            }

            // Verify SQLite can open it cleanly
            val tables = SQLiteDatabase.openDatabase(dest.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                val names = mutableListOf<String>()
                db.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name",
                    null
                ).use { c -> while (c.moveToNext()) names.add(c.getString(0)) }
                names
            }

            val summary = buildString {
                appendLine("Imported database '$targetName' (${FileFormatUtils.formatBytes(totalBytes)}).")
                appendLine("Switched active DB to '$targetName'.")
                if (tables.isEmpty()) append("Tables: (none)")
                else append("Tables (${tables.size}): ${tables.joinToString(", ")}")
            }
            return SqlImportResult(targetName, summary, true)
        } catch (e: Exception) {
            if (dest.exists()) dest.delete()
            return SqlImportResult(fallbackDb, "Could not import database: ${e.message}", false)
        }
    }

    private fun readBoundedText(resolver: ContentResolver, uri: Uri): String {
        val bytes = resolver.openInputStream(uri)?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_TEXT_IMPORT_BYTES) {
                    throw IOException("Text/SQL file exceeds 20 MB safety limit.")
                }
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: throw IOException("Could not open selected file.")
        return TextDecoderAndCsv.decodeBytes(bytes)
    }

    private fun importTextAutoFile(
        resolver: ContentResolver,
        uri: Uri,
        displayName: String,
        stem: String,
        activeDb: String
    ): SqlImportResult {
        val text = readBoundedText(resolver, uri)
        if (text.isBlank()) {
            return SqlImportResult(activeDb, "Imported '$displayName': file is empty.", false)
        }
        return if (SqlScriptHelper.looksLikeSql(text)) {
            runSqlScriptText(text, displayName, activeDb)
        } else {
            val delim = SqlScriptHelper.detectDelimiter(text)
            if (delim != null) {
                importRowsIntoNewTable(text, delim, stem, activeDb)
            } else {
                SqlImportResult(
                    activeDb,
                    "Could not detect SQL or table columns (comma/semicolon/tab) in '$displayName'.",
                    false
                )
            }
        }
    }

    private fun importDelimitedFile(
        resolver: ContentResolver,
        uri: Uri,
        stem: String,
        activeDb: String,
        forcedDelimiter: Char?
    ): SqlImportResult {
        val text = readBoundedText(resolver, uri)
        val delim = forcedDelimiter ?: SqlScriptHelper.detectDelimiter(text) ?: ','
        return importRowsIntoNewTable(text, delim, stem, activeDb)
    }

    private fun importRowsIntoNewTable(
        text: String,
        delimiter: Char,
        rawStem: String,
        activeDb: String
    ): SqlImportResult {
        val rows = SqlScriptHelper.parseDelimited(text, delimiter)
            .filter { row -> row.any { it.isNotEmpty() } }
        val delimLabel = when (delimiter) {
            '\t' -> "TSV"
            ';' -> "semicolon CSV"
            else -> "CSV"
        }
        return importParsedRowsIntoNewTable(rows, delimLabel, rawStem, activeDb)
    }

    private fun importParsedRowsIntoNewTable(
        rows: List<List<String>>,
        label: String,
        rawStem: String,
        activeDb: String
    ): SqlImportResult {
        if (rows.isEmpty()) {
            return SqlImportResult(activeDb, "File contains no rows to import.", false)
        }

        val maxCols = rows.maxOf { it.size }.coerceAtLeast(1)
        val rawHeaders = List(maxCols) { idx ->
            rows.first().getOrElse(idx) { "" }.ifBlank { "col_${idx + 1}" }
        }
        val columns = SqlScriptHelper.uniqueColumnNames(rawHeaders)
        val dataRows = rows.drop(1)

        val file = dbFile(activeDb)
        val existingTables = listTables(activeDb).map { it.lowercase(Locale.ROOT) }.toSet()
        val baseTable = SqlScriptHelper.sanitizeIdentifier(rawStem, "imported_table")
        var tableName = baseTable
        var idx = 1
        while (tableName.lowercase(Locale.ROOT) in existingTables) {
            tableName = "${baseTable}_$idx"
            idx++
        }

        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.beginTransaction()
            try {
                val colDefs = columns.joinToString(", ") { "${SqlScriptHelper.quoteIdent(it)} TEXT" }
                db.execSQL("CREATE TABLE ${SqlScriptHelper.quoteIdent(tableName)} ($colDefs)")

                val placeholders = List(columns.size) { "?" }.joinToString(", ")
                val quotedCols = columns.joinToString(", ") { SqlScriptHelper.quoteIdent(it) }
                val compiled = db.compileStatement(
                    "INSERT INTO ${SqlScriptHelper.quoteIdent(tableName)} ($quotedCols) VALUES ($placeholders)"
                )
                compiled.use { stmt ->
                    for (row in dataRows) {
                        stmt.clearBindings()
                        for (c in columns.indices) {
                            stmt.bindString(c + 1, row.getOrElse(c) { "" })
                        }
                        stmt.executeInsert()
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        val previewRows = dataRows.take(5).map { r -> List(columns.size) { c -> r.getOrElse(c) { "" } } }
        val summary = buildString {
            appendLine("Imported $label into table '$tableName' in database '$activeDb' (${dataRows.size} rows, ${columns.size} cols).")
            if (previewRows.isNotEmpty()) {
                append(SqlScriptHelper.formatAsciiTable(columns, previewRows, truncatedNote = if (dataRows.size > 5) "preview of first 5" else null))
            }
        }
        return SqlImportResult(activeDb, summary, true)
    }

    private fun importSqlScriptFile(
        resolver: ContentResolver,
        uri: Uri,
        displayName: String,
        activeDb: String
    ): SqlImportResult {
        val text = readBoundedText(resolver, uri)
        return runSqlScriptText(text, displayName, activeDb)
    }

    private fun runSqlScriptText(text: String, sourceName: String, startDb: String): SqlImportResult {
        val statements = SqlScriptHelper.splitStatements(text)
        if (statements.isEmpty()) {
            return SqlImportResult(startDb, "SQL file '$sourceName' has no statements.", false)
        }

        var active = resolveActiveDb(startDb)
        var executed = 0
        var skipped = 0
        val errors = mutableListOf<String>()

        var currentDbConn: SQLiteDatabase? = null
        fun ensureOpen(dbName: String): SQLiteDatabase {
            val f = dbFile(dbName)
            if (currentDbConn == null || currentDbConn?.path != f.path) {
                currentDbConn?.let {
                    if (it.inTransaction()) {
                        it.setTransactionSuccessful()
                        it.endTransaction()
                    }
                    it.close()
                }
                currentDbConn = SQLiteDatabase.openOrCreateDatabase(f, null).also { it.beginTransaction() }
            }
            return currentDbConn!!
        }

        try {
            for ((index, rawStmt) in statements.withIndex()) {
                val stmt = SqlScriptHelper.stripLeadingComments(rawStmt).trim()
                if (stmt.isEmpty()) continue

                val createDbMatch = Regex("(?i)^CREATE\\s+(?:DATABASE|SCHEMA)(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+([`\"']?[^\\s;`\"']+[`\"']?)")
                    .find(stmt)
                if (createDbMatch != null) {
                    val name = SqlScriptHelper.sanitizeDbName(createDbMatch.groupValues[1])
                    val target = dbFile(name)
                    if (!target.exists()) {
                        SQLiteDatabase.openOrCreateDatabase(target, null).use { }
                    }
                    executed++
                    continue
                }

                val useMatch = Regex("(?i)^USE\\s+([`\"']?[^\\s;`\"']+[`\"']?)$").find(stmt)
                if (useMatch != null) {
                    val name = SqlScriptHelper.sanitizeDbName(useMatch.groupValues[1])
                    if (!dbFile(name).exists()) {
                        SQLiteDatabase.openOrCreateDatabase(dbFile(name), null).use { }
                    }
                    active = name
                    executed++
                    continue
                }

                when (val norm = SqlScriptHelper.normalizeMariaDbStatement(stmt)) {
                    is NormalizedStatement.Skip -> skipped++
                    is NormalizedStatement.Run -> {
                        val upper = norm.sql.uppercase(Locale.ROOT).replace(Regex("\\s+"), " ")
                        if (upper in setOf(
                                "BEGIN", "BEGIN TRANSACTION", "BEGIN DEFERRED", "BEGIN IMMEDIATE", "BEGIN EXCLUSIVE",
                                "COMMIT", "COMMIT TRANSACTION", "END", "END TRANSACTION",
                                "ROLLBACK", "ROLLBACK TRANSACTION", "START TRANSACTION"
                            )
                        ) {
                            skipped++
                            continue
                        }
                        try {
                            val db = ensureOpen(active)
                            val firstWord = norm.sql.substringBefore(' ').substringBefore('\n').uppercase(Locale.ROOT)
                            if (firstWord in setOf("SELECT", "PRAGMA", "WITH", "EXPLAIN")) {
                                db.rawQuery(norm.sql, null).use { it.count }
                            } else {
                                db.execSQL(norm.sql)
                            }
                            executed++
                        } catch (e: Exception) {
                            if (errors.size < 8) {
                                errors.add("Stmt #${index + 1}: ${e.message}")
                            } else if (errors.size == 8) {
                                errors.add("... more errors omitted")
                            }
                        }
                    }
                }
            }
        } finally {
            currentDbConn?.let {
                try {
                    if (it.inTransaction()) {
                        it.setTransactionSuccessful()
                        it.endTransaction()
                    }
                } finally {
                    it.close()
                }
            }
        }

        val summary = buildString {
            appendLine("Imported '$sourceName' into database '$active'.")
            appendLine("Executed: $executed · Skipped directives: $skipped · Failed: ${errors.size}")
            if (errors.isNotEmpty()) {
                append(errors.joinToString("\n"))
            }
        }
        return SqlImportResult(active, summary.trimEnd(), executed > 0 || errors.isEmpty())
    }

    fun exportSqlDump(storage: OutputStorage, dbName: String, customTreeUri: String?): OutputFileRef {
        val active = resolveActiveDb(dbName)
        val file = dbFile(active)
        return storage.writeUniqueFile(active, "sql", "text/plain", customTreeUri) { out ->
            val writer = out.bufferedWriter(Charsets.UTF_8)
            writer.write("-- Ayo Converter local SQL dump for database '$active'\n")
            writer.write("PRAGMA foreign_keys=OFF;\nBEGIN TRANSACTION;\n\n")

            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                val tables = mutableListOf<Pair<String, String>>()
                db.rawQuery(
                    "SELECT name, sql FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND sql IS NOT NULL ORDER BY name",
                    null
                ).use { c ->
                    while (c.moveToNext()) tables.add(c.getString(0) to c.getString(1))
                }

                for ((tableName, createSql) in tables) {
                    writer.write("$createSql;\n")
                    db.rawQuery("SELECT * FROM ${SqlScriptHelper.quoteIdent(tableName)}", null).use { c ->
                        val cols = c.columnNames
                        val colList = cols.joinToString(", ") { SqlScriptHelper.quoteIdent(it) }
                        while (c.moveToNext()) {
                            val vals = List(cols.size) { idx ->
                                when (c.getType(idx)) {
                                    Cursor.FIELD_TYPE_NULL -> "NULL"
                                    Cursor.FIELD_TYPE_INTEGER -> c.getLong(idx).toString()
                                    Cursor.FIELD_TYPE_FLOAT -> c.getDouble(idx).toString()
                                    Cursor.FIELD_TYPE_STRING -> SqlScriptHelper.quoteLiteral(c.getString(idx) ?: "")
                                    Cursor.FIELD_TYPE_BLOB -> {
                                        val bytes = c.getBlob(idx) ?: ByteArray(0)
                                        "X'${bytes.joinToString("") { "%02X".format(it) }}'"
                                    }
                                    else -> "NULL"
                                }
                            }.joinToString(", ")
                            writer.write("INSERT INTO ${SqlScriptHelper.quoteIdent(tableName)} ($colList) VALUES ($vals);\n")
                        }
                    }
                    writer.write("\n")
                }

                db.rawQuery(
                    "SELECT sql FROM sqlite_master WHERE type IN ('index','view','trigger') AND name NOT LIKE 'sqlite_%' AND sql IS NOT NULL ORDER BY type, name",
                    null
                ).use { c ->
                    while (c.moveToNext()) writer.write("${c.getString(0)};\n")
                }
            }
            writer.write("COMMIT;\n")
            writer.flush()
        }
    }

    fun exportDbFile(storage: OutputStorage, dbName: String, customTreeUri: String?): OutputFileRef {
        val active = resolveActiveDb(dbName)
        val file = dbFile(active)
        // Checkpoint WAL if active so the copied .db file is self-contained
        runCatching {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { it.moveToFirst() }
            }
        }
        return storage.writeUniqueFile(active, "db", "application/octet-stream", customTreeUri) { out ->
            file.inputStream().use { it.copyTo(out) }
        }
    }

    fun exportTableCsv(
        storage: OutputStorage,
        dbName: String,
        tableName: String,
        customTreeUri: String?
    ): OutputFileRef {
        val active = resolveActiveDb(dbName)
        val file = dbFile(active)
        val rows = mutableListOf<List<String>>()
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT * FROM ${SqlScriptHelper.quoteIdent(tableName)}", null).use { c ->
                rows.add(c.columnNames.toList())
                while (c.moveToNext()) {
                    rows.add(
                        List(c.columnCount) { idx ->
                            when (c.getType(idx)) {
                                Cursor.FIELD_TYPE_NULL -> ""
                                Cursor.FIELD_TYPE_INTEGER -> c.getLong(idx).toString()
                                Cursor.FIELD_TYPE_FLOAT -> c.getDouble(idx).toString()
                                Cursor.FIELD_TYPE_STRING -> c.getString(idx) ?: ""
                                Cursor.FIELD_TYPE_BLOB -> "<BLOB ${c.getBlob(idx)?.size ?: 0}B>"
                                else -> ""
                            }
                        }
                    )
                }
            }
        }
        val csvBytes = TextDecoderAndCsv.writeCsvBytes(rows)
        val stem = "${active}_${SqlScriptHelper.sanitizeIdentifier(tableName, "table")}"
        return storage.writeUniqueFile(stem, "csv", "text/csv", customTreeUri) { out ->
            out.write(csvBytes)
        }
    }
}
