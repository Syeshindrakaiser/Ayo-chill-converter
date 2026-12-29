package com.example.database.mariadb

import com.example.converter.FileFormatUtils
import com.example.database.SqlScriptHelper
import java.io.File
import java.util.Locale

sealed class MariaDbServerState {
    data class MissingBinaries(val expectedDir: String, val missingFiles: List<String>) : MariaDbServerState()
    data object Stopped : MariaDbServerState()
    data class Starting(val step: String) : MariaDbServerState()
    data class Running(
        val activeDb: String,
        val serverVersion: String,
        val pid: String? = null
    ) : MariaDbServerState()
    data class Error(val message: String, val logTail: String = "") : MariaDbServerState()
}

data class MariaDbBinarySet(
    val nativeLibDir: File,
    val serverBin: File,
    val clientBin: File,
    val dumpBin: File?
)

enum class DatabaseImportRoute {
    MARIADB_SQL,
    MARIADB_CSV,
    MARIADB_TSV,
    MARIADB_JSON,
    SQLITE_DB,
    UNSUPPORTED
}

data class MariaDbCsvPlan(
    val tableName: String,
    val columns: List<String>,
    val rowCount: Int,
    val sqlStatements: List<String>,
    val previewRows: List<List<String>>
)

/**
 * Pure Kotlin configuration, W^X binary detection, sentinel framing, DELIMITER-aware
 * command wrapping, and MariaDB CSV import SQL generation.
 */
object MariaDbConfig {

    const val LIB_SERVER = "libmariadbd.so"
    const val LIB_CLIENT = "libmariadb.so"
    const val LIB_DUMP = "libmariadb_dump.so"
    const val DEFAULT_DB = "ayo_db"

    val HELP_TEXT = """
        Real Offline MariaDB Terminal (Unix socket · zero network)
        Sessions: switch between S1 and S2 to test real InnoDB locks!

        Core & analytics:
          WITH RECURSIVE, OVER (PARTITION BY ... ORDER BY ...),
          ROWS / RANGE BETWEEN, FOR SYSTEM_TIME, INTERSECT / EXCEPT,
          WITH ROLLUP, LATERAL, RETURNING

        JSON & generated columns:
          JSON_TABLE(), JSON_EXTRACT(), JSON_VALUE(), JSON_QUERY(),
          JSON_SET()/INSERT()/REPLACE()/REMOVE(), AS (...) VIRTUAL/PERSISTENT

        Procedural & scheduling (use DELIMITER // for multi-statement bodies):
          CREATE PROCEDURE / FUNCTION / TRIGGER / EVENT,
          DECLARE ... CURSOR / HANDLER, SIGNAL / RESIGNAL,
          PREPARE / EXECUTE / DEALLOCATE PREPARE

        Transactions & locking (test across S1 & S2):
          SAVEPOINT / ROLLBACK TO SAVEPOINT,
          SET TRANSACTION ISOLATION LEVEL ...,
          SELECT ... FOR UPDATE / LOCK IN SHARE MODE,
          SKIP LOCKED / NOWAIT, XA START / PREPARE / COMMIT

        Quick commands:
          SHOW DATABASES;   SHOW TABLES;   USE ayo_db;   STATUS;
          HELP;
    """.trimIndent()

    fun detectBinaries(nativeLibDir: File): Pair<MariaDbBinarySet?, List<String>> {
        val server = File(nativeLibDir, LIB_SERVER)
        val client = File(nativeLibDir, LIB_CLIENT)
        val dump = File(nativeLibDir, LIB_DUMP)
        val missing = mutableListOf<String>()
        if (!server.exists() || !server.canExecute()) missing.add(LIB_SERVER)
        if (!client.exists() || !client.canExecute()) missing.add(LIB_CLIENT)
        if (missing.isNotEmpty()) return null to missing
        return MariaDbBinarySet(
            nativeLibDir = nativeLibDir,
            serverBin = server,
            clientBin = client,
            dumpBin = dump.takeIf { it.exists() && it.canExecute() }
        ) to emptyList()
    }

    /**
     * Generates a mobile-tuned my.cnf locked strictly to a local Unix domain socket.
     * No TCP port is opened, so Ayo stays 100% free of android.permission.INTERNET.
     */
    fun buildMyCnf(
        baseDir: File,
        dataDir: File,
        shareDir: File,
        socketFile: File,
        pidFile: File,
        errorLogFile: File,
        tmpDir: File
    ): String {
        val lines = mutableListOf(
            "[mariadbd]",
            "basedir=${escapeIniPath(baseDir)}",
            "datadir=${escapeIniPath(dataDir)}",
            "tmpdir=${escapeIniPath(tmpDir)}",
            "socket=${escapeIniPath(socketFile)}",
            "pid-file=${escapeIniPath(pidFile)}",
            "log-error=${escapeIniPath(errorLogFile)}",
            "skip-networking=1",
            "skip-name-resolve=1",
            "event_scheduler=ON",
            "max_connections=8",
            "innodb_buffer_pool_size=32M",
            "innodb_log_file_size=16M",
            "innodb_flush_log_at_trx_commit=2",
            "innodb_use_native_aio=0",
            "performance_schema=OFF",
            "character-set-server=utf8mb4",
            "collation-server=utf8mb4_unicode_ci",
            "lower_case_table_names=1"
        )
        if (File(shareDir, "english/errmsg.sys").exists() || File(shareDir, "errmsg.sys").exists()) {
            lines.add("lc-messages-dir=${escapeIniPath(shareDir)}")
        }
        if (File(shareDir, "charsets").isDirectory) {
            lines.add("character-sets-dir=${escapeIniPath(File(shareDir, "charsets"))}")
        }
        lines.add("")
        lines.add("[client]")
        lines.add("socket=${escapeIniPath(socketFile)}")
        lines.add("default-character-set=utf8mb4")
        lines.add("")
        return lines.joinToString("\n")
    }

    private fun escapeIniPath(file: File): String =
        file.absolutePath.replace("\\", "/")

    /**
     * Wraps user SQL with a deterministic sentinel SELECT so the persistent interactive
     * `mariadb` CLI session can know the exact boundary of each command's output.
     * Preserves `DELIMITER //` blocks and restores `;` before emitting the sentinel.
     */
    fun formatCommandWithSentinel(rawSql: String, sentinel: String): String {
        val trimmed = rawSql.trim().removePrefix("\uFEFF")
        val hasCustomDelimiter = Regex("(?im)^\\s*DELIMITER\\s+(\\S+)").findAll(trimmed).lastOrNull()
        val lastDelimiter = hasCustomDelimiter?.groupValues?.get(1) ?: ";"

        val sb = StringBuilder()
        if (trimmed.isNotEmpty()) {
            sb.append(trimmed)
            val needsTerminator = !trimmed.endsWith(lastDelimiter) &&
                !Regex("(?i)^HELP\\s*;?$|^\\\\[h?]$").matches(trimmed)
            if (needsTerminator) {
                sb.append(lastDelimiter)
            }
            sb.append('\n')
        }
        if (lastDelimiter != ";") {
            sb.append("DELIMITER ;\n")
        }
        sb.append("SELECT '").append(sentinel).append("' AS __ayo_sentinel__;\n")
        return sb.toString()
    }

    /**
     * Extracts output before the sentinel marker emitted by `formatCommandWithSentinel`.
     * Returns null when the sentinel has not arrived yet.
     */
    fun extractUntilSentinel(buffer: String, sentinel: String): String? {
        val idx = buffer.indexOf(sentinel)
        if (idx < 0) return null
        val before = buffer.substring(0, idx)
        val lines = before.lines().toMutableList()
        // Strip the tiny ASCII table header/border produced by `SELECT '<sentinel>' AS __ayo_sentinel__`
        val headerIdx = lines.indexOfLast { it.contains("__ayo_sentinel__") }
        if (headerIdx >= 0) {
            var cut = headerIdx
            if (cut > 0) {
                val above = lines[cut - 1].trim()
                if (above.startsWith("+") && above.endsWith("+") && above.all { it == '+' || it == '-' }) {
                    cut--
                }
            }
            return lines.subList(0, cut).joinToString("\n").trimEnd()
        }
        return before.trimEnd()
    }

    fun quoteMariaIdent(name: String): String = "`${name.replace("`", "``")}`"

    fun quoteMariaLiteral(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('\'')
        for (c in value) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '\'' -> sb.append("\\'")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\u0000' -> sb.append("\\0")
                else -> sb.append(c)
            }
        }
        sb.append('\'')
        return sb.toString()
    }

    /**
     * Generates a MariaDB InnoDB CREATE TABLE + batched INSERT script from parsed CSV/TSV rows.
     * Stores columns as TEXT so leading zeros (e.g. `007`), Unicode (`ñ`, CJK), and quotes stay intact.
     */
    fun buildCsvToMariaDbSql(
        rawTableStem: String,
        rows: List<List<String>>,
        existingTables: Set<String> = emptySet(),
        batchSize: Int = 100
    ): MariaDbCsvPlan {
        val nonEmpty = rows.filter { row -> row.any { it.isNotEmpty() } }
        require(nonEmpty.isNotEmpty()) { "File contains no rows to import." }

        val maxCols = nonEmpty.maxOf { it.size }.coerceAtLeast(1)
        val rawHeaders = List(maxCols) { idx ->
            nonEmpty.first().getOrElse(idx) { "" }.ifBlank { "col_${idx + 1}" }
        }
        val columns = SqlScriptHelper.uniqueColumnNames(rawHeaders)
        val dataRows = nonEmpty.drop(1)

        val lowerExisting = existingTables.map { it.lowercase(Locale.ROOT) }.toSet()
        val baseTable = SqlScriptHelper.sanitizeIdentifier(rawTableStem, "imported_table")
        var tableName = baseTable
        var suffix = 1
        while (tableName.lowercase(Locale.ROOT) in lowerExisting) {
            tableName = "${baseTable}_$suffix"
            suffix++
        }

        val colDefs = columns.joinToString(", ") { "${quoteMariaIdent(it)} TEXT" }
        val createSql = "CREATE TABLE ${quoteMariaIdent(tableName)} ($colDefs) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;"
        val statements = mutableListOf(createSql)

        if (dataRows.isNotEmpty()) {
            val colList = columns.joinToString(", ") { quoteMariaIdent(it) }
            statements.add("START TRANSACTION;")
            for (chunk in dataRows.chunked(batchSize.coerceAtLeast(1))) {
                val valuesSql = chunk.joinToString(", ") { row ->
                    val cells = List(columns.size) { c -> quoteMariaLiteral(row.getOrElse(c) { "" }) }
                    "(${cells.joinToString(", ")})"
                }
                statements.add("INSERT INTO ${quoteMariaIdent(tableName)} ($colList) VALUES $valuesSql;")
            }
            statements.add("COMMIT;")
        }

        val preview = dataRows.take(5).map { r -> List(columns.size) { c -> r.getOrElse(c) { "" } } }
        return MariaDbCsvPlan(
            tableName = tableName,
            columns = columns,
            rowCount = dataRows.size,
            sqlStatements = statements,
            previewRows = preview
        )
    }

    fun classifyImportFile(fileName: String, sampleText: String? = null): DatabaseImportRoute {
        return when (FileFormatUtils.extensionOf(fileName)) {
            "db", "sqlite", "sqlite3" -> DatabaseImportRoute.SQLITE_DB
            "sql" -> DatabaseImportRoute.MARIADB_SQL
            "csv" -> DatabaseImportRoute.MARIADB_CSV
            "tsv" -> DatabaseImportRoute.MARIADB_TSV
            "json" -> DatabaseImportRoute.MARIADB_JSON
            "txt" -> {
                if (sampleText.isNullOrBlank()) return DatabaseImportRoute.UNSUPPORTED
                if (SqlScriptHelper.looksLikeSql(sampleText)) {
                    DatabaseImportRoute.MARIADB_SQL
                } else {
                    when (SqlScriptHelper.detectDelimiter(sampleText)) {
                        '\t' -> DatabaseImportRoute.MARIADB_TSV
                        ',', ';' -> DatabaseImportRoute.MARIADB_CSV
                        else -> DatabaseImportRoute.UNSUPPORTED
                    }
                }
            }
            else -> DatabaseImportRoute.UNSUPPORTED
        }
    }
}
