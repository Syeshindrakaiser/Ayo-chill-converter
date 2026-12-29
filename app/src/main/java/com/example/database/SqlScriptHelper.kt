package com.example.database

import com.example.converter.TextDecoderAndCsv
import java.util.Locale

sealed class NormalizedStatement {
    data class Skip(val reason: String) : NormalizedStatement()
    data class Run(val sql: String) : NormalizedStatement()
}

/**
 * Pure Kotlin SQL parsing, MariaDB-dump normalization, delimited text detection,
 * identifier safety, and ASCII table formatting helpers.
 */
object SqlScriptHelper {

    /**
     * Splits a SQL script into individual statements on unquoted semicolons.
     * Respects single-quoted strings ('...' with '' or \'), double-quoted identifiers,
     * backtick identifiers, -- line comments, # line comments, and block comments.
     */
    fun splitStatements(script: String): List<String> {
        val clean = script.removePrefix("\uFEFF")
        val statements = mutableListOf<String>()
        val current = StringBuilder()
        var i = 0
        val len = clean.length

        var inSingle = false
        var inDouble = false
        var inBacktick = false
        var inLineComment = false
        var inBlockComment = false
        var blockIsMysqlConditional = false

        while (i < len) {
            val c = clean[i]
            val next = if (i + 1 < len) clean[i + 1] else '\u0000'

            when {
                inLineComment -> {
                    current.append(c)
                    if (c == '\n') inLineComment = false
                }
                inBlockComment -> {
                    if (c == '*' && next == '/') {
                        if (!blockIsMysqlConditional) {
                            current.append("*/")
                        }
                        inBlockComment = false
                        blockIsMysqlConditional = false
                        i++
                    } else if (!blockIsMysqlConditional) {
                        current.append(c)
                    }
                }
                inSingle -> {
                    current.append(c)
                    if (c == '\\' && i + 1 < len) {
                        current.append(next)
                        i++
                    } else if (c == '\'') {
                        if (next == '\'') {
                            current.append('\'')
                            i++
                        } else {
                            inSingle = false
                        }
                    }
                }
                inDouble -> {
                    current.append(c)
                    if (c == '"') {
                        if (next == '"') {
                            current.append('"')
                            i++
                        } else {
                            inDouble = false
                        }
                    }
                }
                inBacktick -> {
                    current.append(c)
                    if (c == '`') {
                        if (next == '`') {
                            current.append('`')
                            i++
                        } else {
                            inBacktick = false
                        }
                    }
                }
                else -> {
                    when {
                        c == '-' && next == '-' -> {
                            inLineComment = true
                            current.append("--")
                            i++
                        }
                        c == '#' -> {
                            inLineComment = true
                            current.append(c)
                        }
                        c == '/' && next == '*' -> {
                            inBlockComment = true
                            blockIsMysqlConditional = (i + 2 < len && clean[i + 2] == '!')
                            if (!blockIsMysqlConditional) {
                                current.append("/*")
                            }
                            i++
                        }
                        c == '\'' -> {
                            inSingle = true
                            current.append(c)
                        }
                        c == '"' -> {
                            inDouble = true
                            current.append(c)
                        }
                        c == '`' -> {
                            inBacktick = true
                            current.append(c)
                        }
                        c == ';' -> {
                            val trimmed = stripLeadingComments(current.toString()).trim()
                            if (trimmed.isNotEmpty()) statements.add(trimmed)
                            current.setLength(0)
                        }
                        else -> current.append(c)
                    }
                }
            }
            i++
        }

        val tail = stripLeadingComments(current.toString()).trim()
        if (tail.isNotEmpty()) statements.add(tail)
        return statements
    }

    fun stripLeadingComments(sql: String): String {
        var i = 0
        val len = sql.length
        while (i < len) {
            while (i < len && sql[i].isWhitespace()) i++
            if (i + 1 < len && sql[i] == '-' && sql[i + 1] == '-') {
                i = sql.indexOf('\n', i + 2).let { if (it < 0) len else it + 1 }
            } else if (i < len && sql[i] == '#') {
                i = sql.indexOf('\n', i + 1).let { if (it < 0) len else it + 1 }
            } else if (i + 1 < len && sql[i] == '/' && sql[i + 1] == '*') {
                val end = sql.indexOf("*/", i + 2)
                i = if (end < 0) len else end + 2
            } else {
                break
            }
        }
        return sql.substring(i)
    }

    /**
     * Converts common MariaDB / MySQL dump syntax into SQLite-compatible SQL
     * while leaving standard SQLite statements intact.
     */
    fun normalizeMariaDbStatement(rawStmt: String): NormalizedStatement {
        val stmt = stripLeadingComments(rawStmt).trim().trimEnd(';').trim()
        if (stmt.isEmpty()) return NormalizedStatement.Skip("empty")
        val upper = stmt.uppercase(Locale.ROOT)

        if (upper.startsWith("LOCK TABLES") || upper.startsWith("UNLOCK TABLES")) {
            return NormalizedStatement.Skip("table lock directive")
        }
        if (upper.startsWith("DELIMITER ")) {
            return NormalizedStatement.Skip("delimiter directive")
        }
        if (upper.startsWith("SET ") && !upper.startsWith("SET PRAGMA")) {
            return NormalizedStatement.Skip("session SET directive")
        }
        if (upper.startsWith("START TRANSACTION")) {
            return NormalizedStatement.Skip("transaction handled automatically")
        }
        if (upper == "BEGIN" || upper == "COMMIT" || upper == "ROLLBACK") {
            return NormalizedStatement.Run(stmt)
        }
        if (upper.startsWith("CREATE TABLE")) {
            return NormalizedStatement.Run(convertCreateTable(stmt))
        }
        if (upper.startsWith("INSERT IGNORE INTO")) {
            val converted = stmt.replaceFirst(Regex("(?i)^INSERT\\s+IGNORE\\s+INTO"), "INSERT OR IGNORE INTO")
            return NormalizedStatement.Run(convertMysqlStringEscapes(converted))
        }
        if (upper.startsWith("INSERT ")) {
            return NormalizedStatement.Run(convertMysqlStringEscapes(stmt))
        }
        return NormalizedStatement.Run(convertMysqlStringEscapes(stmt))
    }

    private fun convertCreateTable(stmt: String): String {
        val openIdx = stmt.indexOf('(')
        val closeIdx = findMatchingCloseParen(stmt, openIdx)
        if (openIdx < 0 || closeIdx <= openIdx) return stmt

        val header = stmt.substring(0, openIdx).trim()
        val body = stmt.substring(openIdx + 1, closeIdx)
        val items = splitTopLevelCommas(body)

        var separatePkCol: String? = null
        val kept = mutableListOf<String>()

        for (rawItem in items) {
            val item = rawItem.trim()
            if (item.isEmpty()) continue
            val upper = item.uppercase(Locale.ROOT)

            // Skip non-unique secondary index definitions (MariaDB syntax)
            if (Regex("^(KEY|INDEX|FULLTEXT\\s+KEY|FULLTEXT\\s+INDEX|SPATIAL\\s+KEY|SPATIAL\\s+INDEX)\\b").containsMatchIn(upper)) {
                continue
            }

            // Convert UNIQUE KEY `name` (`col`) -> UNIQUE (`col`)
            val uniqueKeyMatch = Regex("(?i)^UNIQUE\\s+(?:KEY|INDEX)(?:\\s+(?:`[^`]+`|\"[^\"]+\"|\\S+))?\\s*\\((.+)\\)$").find(item)
            if (uniqueKeyMatch != null) {
                kept.add("UNIQUE (${uniqueKeyMatch.groupValues[1]})")
                continue
            }

            // Track simple single-column PRIMARY KEY (`col`) for AUTO_INCREMENT rewrite
            val pkMatch = Regex("(?i)^PRIMARY\\s+KEY\\s*\\(\\s*[`\"]?([^`\"\\s,]+)[`\"]?\\s*\\)$").find(item)
            if (pkMatch != null) {
                separatePkCol = pkMatch.groupValues[1]
                kept.add(item)
                continue
            }

            // Drop MariaDB-specific CHECK/CONSTRAINT noise only if untouched; keep standard foreign keys
            kept.add(convertColumnDefinition(item))
        }

        // If a column has AUTO_INCREMENT and PRIMARY KEY (`col`) was separate, fold them for SQLite
        if (separatePkCol != null) {
            val pkLower = separatePkCol.lowercase(Locale.ROOT)
            var folded = false
            val updated = kept.map { line ->
                val colMatch = Regex("^\\s*[`\"]?([^`\"\\s]+)[`\"]?\\s+(.*)$", RegexOption.DOT_MATCHES_ALL).find(line)
                if (colMatch != null &&
                    colMatch.groupValues[1].lowercase(Locale.ROOT) == pkLower &&
                    line.contains("AUTOINCREMENT", ignoreCase = true)
                ) {
                    folded = true
                    val colName = quoteIdent(colMatch.groupValues[1])
                    "$colName INTEGER PRIMARY KEY AUTOINCREMENT"
                } else {
                    line
                }
            }
            if (folded) {
                val filtered = updated.filterNot {
                    Regex("(?i)^PRIMARY\\s+KEY\\s*\\(\\s*[`\"]?${Regex.escape(separatePkCol)}[`\"]?\\s*\\)$").matches(it.trim())
                }
                return "$header (\n  ${filtered.joinToString(",\n  ")}\n)"
            }
        }

        return "$header (\n  ${kept.joinToString(",\n  ")}\n)"
    }

    private fun convertColumnDefinition(raw: String): String {
        var col = raw
        // Strip MySQL column metadata attributes
        col = col.replace(Regex("(?i)\\s+CHARACTER\\s+SET\\s+\\w+"), "")
        col = col.replace(Regex("(?i)\\s+COLLATE\\s+[\\w]+"), "")
        col = col.replace(Regex("(?i)\\s+ON\\s+UPDATE\\s+CURRENT_TIMESTAMP(?:\\(\\d*\\))?"), "")
        col = col.replace(Regex("(?i)\\s+COMMENT\\s+'(?:''|\\\\'|[^'])*'"), "")
        col = col.replace(Regex("(?i)\\bUNSIGNED\\b"), "")
        col = col.replace(Regex("(?i)\\bZEROFILL\\b"), "")

        // Map MySQL types to SQLite affinities cleanly
        col = col.replace(Regex("(?i)\\b(?:TINY|SMALL|MEDIUM|BIG)?INT(?:EGER)?\\s*\\(\\d+\\)"), "INTEGER")
        col = col.replace(Regex("(?i)\\b(?:TINY|SMALL|MEDIUM|BIG)INT\\b"), "INTEGER")
        col = col.replace(Regex("(?i)\\bBOOL(?:EAN)?\\b"), "INTEGER")
        col = col.replace(Regex("(?i)\\b(?:LONG|MEDIUM|TINY)?TEXT\\b"), "TEXT")
        col = col.replace(Regex("(?i)\\b(?:VAR)?CHAR\\s*\\(\\d+\\)"), "TEXT")
        col = col.replace(Regex("(?i)\\bENUM\\s*\\([^)]*\\)"), "TEXT")
        col = col.replace(Regex("(?i)\\bSET\\s*\\([^)]*\\)"), "TEXT")
        col = col.replace(Regex("(?i)\\b(?:DATETIME|TIMESTAMP)(?:\\(\\d*\\))?\\b"), "TEXT")
        col = col.replace(Regex("(?i)\\b(?:DOUBLE|FLOAT)(?:\\s+PRECISION)?(?:\\([^)]*\\))?\\b"), "REAL")
        col = col.replace(Regex("(?i)\\bDECIMAL\\s*\\([^)]*\\)"), "REAL")
        col = col.replace(Regex("(?i)\\b(?:LONG|MEDIUM|TINY)?BLOB\\b"), "BLOB")

        // Normalize AUTO_INCREMENT -> AUTOINCREMENT (SQLite expects INTEGER PRIMARY KEY AUTOINCREMENT)
        if (col.contains(Regex("(?i)\\bAUTO_INCREMENT\\b"))) {
            col = col.replace(Regex("(?i)\\bAUTO_INCREMENT\\b"), "AUTOINCREMENT")
            col = col.replace(Regex("(?i)\\bINT\\b"), "INTEGER")
        }

        // Convert CURRENT_TIMESTAMP() to CURRENT_TIMESTAMP
        col = col.replace(Regex("(?i)CURRENT_TIMESTAMP\\(\\d*\\)"), "CURRENT_TIMESTAMP")
        return col.replace(Regex("\\s{2,}"), " ").trim()
    }

    /**
     * Converts MySQL backslash escapes inside single-quoted literals (e.g. \' \\ \n \r \t)
     * into SQLite-standard literal strings ('').
     */
    fun convertMysqlStringEscapes(sql: String): String {
        if (!sql.contains('\\')) return sql
        val out = StringBuilder(sql.length)
        var i = 0
        val len = sql.length
        var inSingle = false
        var inDouble = false
        var inBacktick = false

        while (i < len) {
            val c = sql[i]
            val next = if (i + 1 < len) sql[i + 1] else '\u0000'
            when {
                inSingle -> {
                    if (c == '\\' && i + 1 < len) {
                        when (next) {
                            '\'' -> out.append("''")
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            '0' -> out.append("")
                            else -> out.append(next)
                        }
                        i++
                    } else if (c == '\'') {
                        out.append(c)
                        if (next == '\'') {
                            out.append('\'')
                            i++
                        } else {
                            inSingle = false
                        }
                    } else {
                        out.append(c)
                    }
                }
                inDouble -> {
                    out.append(c)
                    if (c == '"') {
                        if (next == '"') {
                            out.append('"')
                            i++
                        } else {
                            inDouble = false
                        }
                    }
                }
                inBacktick -> {
                    out.append(c)
                    if (c == '`') {
                        if (next == '`') {
                            out.append('`')
                            i++
                        } else {
                            inBacktick = false
                        }
                    }
                }
                else -> {
                    when (c) {
                        '\'' -> inSingle = true
                        '"' -> inDouble = true
                        '`' -> inBacktick = true
                    }
                    out.append(c)
                }
            }
            i++
        }
        return out.toString()
    }

    private fun findMatchingCloseParen(s: String, openIdx: Int): Int {
        if (openIdx < 0) return -1
        var depth = 0
        var inSingle = false
        var inDouble = false
        var inBacktick = false
        var i = openIdx
        while (i < s.length) {
            val c = s[i]
            when {
                inSingle -> {
                    if (c == '\\' && i + 1 < s.length) i++
                    else if (c == '\'') {
                        if (i + 1 < s.length && s[i + 1] == '\'') i++
                        else inSingle = false
                    }
                }
                inDouble -> if (c == '"') inDouble = false
                inBacktick -> if (c == '`') inBacktick = false
                else -> when (c) {
                    '\'' -> inSingle = true
                    '"' -> inDouble = true
                    '`' -> inBacktick = true
                    '(' -> depth++
                    ')' -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
            i++
        }
        return -1
    }

    private fun splitTopLevelCommas(body: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var depth = 0
        var inSingle = false
        var inDouble = false
        var inBacktick = false
        var i = 0
        while (i < body.length) {
            val c = body[i]
            when {
                inSingle -> {
                    current.append(c)
                    if (c == '\\' && i + 1 < body.length) {
                        current.append(body[i + 1]); i++
                    } else if (c == '\'') {
                        if (i + 1 < body.length && body[i + 1] == '\'') {
                            current.append('\''); i++
                        } else inSingle = false
                    }
                }
                inDouble -> {
                    current.append(c)
                    if (c == '"') inDouble = false
                }
                inBacktick -> {
                    current.append(c)
                    if (c == '`') inBacktick = false
                }
                else -> when (c) {
                    '\'' -> { inSingle = true; current.append(c) }
                    '"' -> { inDouble = true; current.append(c) }
                    '`' -> { inBacktick = true; current.append(c) }
                    '(' -> { depth++; current.append(c) }
                    ')' -> { depth = (depth - 1).coerceAtLeast(0); current.append(c) }
                    ',' -> {
                        if (depth == 0) {
                            result.add(current.toString())
                            current.setLength(0)
                        } else {
                            current.append(c)
                        }
                    }
                    else -> current.append(c)
                }
            }
            i++
        }
        if (current.isNotEmpty()) result.add(current.toString())
        return result
    }

    fun parseDelimited(text: String, delimiter: Char): List<List<String>> {
        if (delimiter == ',') return TextDecoderAndCsv.parseCsv(text)
        val clean = text.removePrefix("\uFEFF")
        if (clean.isEmpty()) return emptyList()

        val rows = mutableListOf<List<String>>()
        var currentRow = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        val len = clean.length

        while (i < len) {
            val c = clean[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < len && clean[i + 1] == '"') {
                        field.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(c)
                }
            } else {
                when (c) {
                    '"' -> inQuotes = true
                    delimiter -> {
                        currentRow.add(field.toString())
                        field.setLength(0)
                    }
                    '\r' -> {
                        if (i + 1 < len && clean[i + 1] == '\n') i++
                        currentRow.add(field.toString())
                        field.setLength(0)
                        rows.add(currentRow)
                        currentRow = mutableListOf()
                    }
                    '\n' -> {
                        currentRow.add(field.toString())
                        field.setLength(0)
                        rows.add(currentRow)
                        currentRow = mutableListOf()
                    }
                    else -> field.append(c)
                }
            }
            i++
        }
        if (field.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(field.toString())
            rows.add(currentRow)
        }
        return rows
    }

    fun detectDelimiter(text: String): Char? {
        val sampleLines = text.removePrefix("\uFEFF")
            .lineSequence()
            .filter { it.isNotBlank() }
            .take(5)
            .toList()
        if (sampleLines.isEmpty()) return null

        val candidates = listOf('\t', ',', ';')
        var best: Char? = null
        var bestScore = 0
        for (delim in candidates) {
            val counts = sampleLines.map { countUnquoted(it, delim) }
            val first = counts.first()
            if (first > 0) {
                val consistent = counts.count { it == first }
                val score = consistent * 10 + first
                if (score > bestScore) {
                    bestScore = score
                    best = delim
                }
            }
        }
        return best
    }

    private fun countUnquoted(line: String, ch: Char): Int {
        var inQuotes = false
        var count = 0
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (c == '"') {
                if (inQuotes && i + 1 < line.length && line[i + 1] == '"') i++
                else inQuotes = !inQuotes
            } else if (!inQuotes && c == ch) {
                count++
            }
            i++
        }
        return count
    }

    fun looksLikeSql(text: String): Boolean {
        val clean = stripLeadingComments(text.removePrefix("\uFEFF")).trim()
        if (clean.isEmpty()) return false
        val pattern = Regex(
            "(?im)^\\s*(?:CREATE\\s+(?:OR\\s+REPLACE\\s+)?(?:TABLE|INDEX|VIEW|DATABASE|TRIGGER|PROCEDURE|FUNCTION|EVENT)|DELIMITER\\s+\\S+|INSERT\\s+(?:OR\\s+\\w+\\s+|IGNORE\\s+)?INTO|UPDATE\\s+\\S+\\s+SET|DELETE\\s+FROM|DROP\\s+(?:TABLE|VIEW|INDEX|DATABASE|PROCEDURE|FUNCTION|TRIGGER|EVENT)|ALTER\\s+TABLE|SELECT\\s+|SHOW\\s+(?:DATABASES|TABLES|COLUMNS)|USE\\s+\\S+|PRAGMA\\s+|WITH\\s+|LOCK\\s+TABLES|XA\\s+(?:START|BEGIN|END|PREPARE|COMMIT|ROLLBACK)|SET\\s+(?:NAMES|FOREIGN_KEY_CHECKS|SQL_MODE|CHARACTER_SET|TRANSACTION))"
        )
        return pattern.containsMatchIn(clean)
    }

    fun sanitizeDbName(raw: String): String {
        val withoutExt = raw.trim()
            .trim('`', '"', '\'')
            .replace(Regex("(?i)\\.(db|sqlite3|sqlite)$"), "")
        val cleaned = withoutExt
            .replace(Regex("[^A-Za-z0-9_\\-]"), "_")
            .replace(Regex("_+"), "_")
            .trim('_', '-')
            .take(48)
        return cleaned.ifEmpty { "database" }
    }

    fun sanitizeIdentifier(raw: String, fallback: String): String {
        val cleaned = raw.trim()
            .replace(Regex("[^A-Za-z0-9_]"), "_")
            .replace(Regex("_+"), "_")
            .trim('_')
            .take(60)
        val nonEmpty = cleaned.ifEmpty { fallback }
        return if (nonEmpty.first().isDigit()) "c_$nonEmpty" else nonEmpty
    }

    fun uniqueColumnNames(rawHeaders: List<String>): List<String> {
        val seen = mutableMapOf<String, Int>()
        return rawHeaders.mapIndexed { idx, raw ->
            val base = sanitizeIdentifier(raw, "col_${idx + 1}")
            val key = base.lowercase(Locale.ROOT)
            val count = seen.getOrDefault(key, 0)
            seen[key] = count + 1
            if (count == 0) base else "${base}_${count + 1}"
        }
    }

    fun quoteIdent(name: String): String = "\"${name.replace("\"", "\"\"")}\""

    fun quoteLiteral(value: String): String = "'${value.replace("'", "''")}'"

    fun formatAsciiTable(
        columns: List<String>,
        rows: List<List<String>>,
        maxCellWidth: Int = 48,
        truncatedNote: String? = null
    ): String {
        if (columns.isEmpty()) return "(no columns)"
        fun clip(s: String): String {
            val single = s.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')
            return if (single.length > maxCellWidth) single.take(maxCellWidth - 1) + "…" else single
        }

        val safeCols = columns.map { clip(it) }
        val safeRows = rows.map { row ->
            List(columns.size) { idx -> clip(row.getOrElse(idx) { "NULL" }) }
        }
        val widths = IntArray(columns.size) { idx ->
            maxOf(safeCols[idx].length, safeRows.maxOfOrNull { it[idx].length } ?: 0).coerceAtLeast(1)
        }

        val border = buildString {
            append('+')
            for (w in widths) {
                repeat(w + 2) { append('-') }
                append('+')
            }
        }
        fun renderRow(cells: List<String>): String = buildString {
            append('|')
            for (i in widths.indices) {
                append(' ')
                val v = cells[i]
                append(v)
                repeat((widths[i] - v.length).coerceAtLeast(0)) { append(' ') }
                append(" |")
            }
        }

        val sb = StringBuilder()
        sb.appendLine(border)
        sb.appendLine(renderRow(safeCols))
        sb.appendLine(border)
        for (row in safeRows) {
            sb.appendLine(renderRow(row))
        }
        sb.appendLine(border)
        val countLabel = if (rows.size == 1) "1 row" else "${rows.size} rows"
        sb.append(countLabel)
        if (!truncatedNote.isNullOrBlank()) {
            sb.append(" ($truncatedNote)")
        }
        return sb.toString()
    }
}
