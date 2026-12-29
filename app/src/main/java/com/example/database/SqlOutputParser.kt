package com.example.database

/**
 * Structured representation of raw SQL terminal output so the UI can render crisp
 * native tables, status badges, and code cards instead of a black dashed ASCII screen.
 */
sealed class SqlOutputBlock {
    data class Table(
        val columns: List<String>,
        val rows: List<List<String>>,
        val footer: String? = null
    ) : SqlOutputBlock()

    data class Status(
        val message: String,
        val isError: Boolean
    ) : SqlOutputBlock()

    data class Code(
        val title: String,
        val sql: String
    ) : SqlOutputBlock()

    data class Text(
        val text: String
    ) : SqlOutputBlock()
}

data class SqlCanvasEntry(
    val id: Long,
    val badge: String,
    val query: String,
    val blocks: List<SqlOutputBlock>,
    val ok: Boolean,
    val timeLabel: String
)

/**
 * Converts raw MariaDB / SQLite CLI output (including `+----+----+` ASCII borders)
 * into clean structured blocks ready for native Material 3 table cards.
 */
object SqlOutputParser {

    private val borderRegex = Regex("^\\+(?:-+\\+)+$")
    private val rowSummaryRegex = Regex("^(?:\\d+\\s+rows?(?:\\s+in\\s+set)?|\\(showing first|\\d+\\s+rows?\\s*\\(|Empty set).*", RegexOption.IGNORE_CASE)
    private val errorRegex = Regex("^(?:ERROR\\s+\\d+|SQL error:|Rejected:|Import failed|Export failed|Failed to |Session S\\d+ disconnected|Timed out|Could not )", RegexOption.IGNORE_CASE)
    private val successRegex = Regex("^(?:Query OK|Imported |Saved |Created |Dropped |Database changed|Skipped \\(|SQL file imported)", RegexOption.IGNORE_CASE)

    fun parse(raw: String, overallOk: Boolean = true): List<SqlOutputBlock> {
        val text = raw.trimEnd()
        if (text.isBlank()) {
            return listOf(SqlOutputBlock.Status("Query OK.", isError = false))
        }

        val lines = text.lines()
        val blocks = mutableListOf<SqlOutputBlock>()
        val prose = mutableListOf<String>()

        fun flushProse() {
            val cleaned = prose.joinToString("\n").trim()
            prose.clear()
            if (cleaned.isEmpty()) return

            val trimmed = cleaned.trim()
            when {
                trimmed.startsWith("CREATE TABLE ", ignoreCase = true) ||
                    trimmed.startsWith("CREATE VIEW ", ignoreCase = true) ||
                    trimmed.startsWith("CREATE PROCEDURE ", ignoreCase = true) ||
                    trimmed.startsWith("CREATE TRIGGER ", ignoreCase = true) -> {
                    val label = trimmed.substringBefore('(').trim().take(48)
                    blocks.add(SqlOutputBlock.Code(title = label, sql = trimmed))
                }
                else -> {
                    // Split distinct status/error lines cleanly while keeping multi-line guides grouped
                    val lineList = cleaned.lines()
                    val hasStatusHead = lineList.size <= 4 && lineList.any {
                        errorRegex.containsMatchIn(it.trim()) || successRegex.containsMatchIn(it.trim())
                    }
                    if (hasStatusHead) {
                        val isErr = lineList.any { errorRegex.containsMatchIn(it.trim()) } || !overallOk
                        blocks.add(SqlOutputBlock.Status(cleaned, isError = isErr))
                    } else if (!overallOk && errorRegex.containsMatchIn(trimmed)) {
                        blocks.add(SqlOutputBlock.Status(cleaned, isError = true))
                    } else {
                        blocks.add(SqlOutputBlock.Text(cleaned))
                    }
                }
            }
        }

        var i = 0
        while (i < lines.size) {
            val trimmed = lines[i].trim()
            if (isBorderLine(trimmed) && i + 2 < lines.size && isDataLine(lines[i + 1].trim())) {
                flushProse()
                val headerCells = splitPipeRow(lines[i + 1].trim())
                var j = i + 2
                // Expect separator border between header and rows
                if (j < lines.size && isBorderLine(lines[j].trim())) {
                    j++
                }
                val rows = mutableListOf<List<String>>()
                while (j < lines.size) {
                    val rowTrim = lines[j].trim()
                    if (isDataLine(rowTrim)) {
                        val cells = splitPipeRow(rowTrim)
                        rows.add(List(headerCells.size) { idx -> cells.getOrElse(idx) { "" } })
                        j++
                    } else if (isBorderLine(rowTrim)) {
                        j++
                        break
                    } else {
                        break
                    }
                }
                var footer: String? = null
                if (j < lines.size && rowSummaryRegex.containsMatchIn(lines[j].trim())) {
                    footer = lines[j].trim()
                    j++
                }
                blocks.add(
                    SqlOutputBlock.Table(
                        columns = headerCells,
                        rows = rows,
                        footer = footer ?: if (rows.size == 1) "1 row" else "${rows.size} rows"
                    )
                )
                i = j
            } else {
                prose.add(lines[i])
                i++
            }
        }
        flushProse()

        return if (blocks.isEmpty()) {
            listOf(SqlOutputBlock.Status(if (overallOk) "Query OK." else "Error", isError = !overallOk))
        } else {
            blocks
        }
    }

    private fun isBorderLine(line: String): Boolean =
        line.length >= 3 && borderRegex.matches(line)

    private fun isDataLine(line: String): Boolean =
        line.startsWith('|') && line.endsWith('|') && line.length >= 2

    private fun splitPipeRow(line: String): List<String> {
        val inner = line.removePrefix("|").removeSuffix("|")
        return inner.split('|').map { it.trim() }
    }
}
