package com.example.ui.screens

import java.io.File

/** Turns CSV or TSV text into a table page for the Viewer. */
fun csvPage(cacheDir: File, text: String, ext: String): File {
    val clean = text.removePrefix("\uFEFF")
    val first = clean.lineSequence().firstOrNull().orEmpty()
    val separator = if (ext == "tsv") '\t'
        else listOf(',', ';', '\t').maxByOrNull { c -> first.count { it == c } } ?: ','

    val rows = mutableListOf<List<String>>()
    var row = mutableListOf<String>()
    val cell = StringBuilder()
    var quoted = false
    var i = 0
    fun endCell() {
        row.add(cell.toString())
        cell.setLength(0)
    }
    fun endRow() {
        endCell()
        if (row.any { it.isNotEmpty() }) rows.add(row)
        row = mutableListOf()
    }
    while (i < clean.length && rows.size < 3000) {
        val c = clean[i]
        if (quoted) {
            if (c != '"') cell.append(c)
            else if (clean.getOrNull(i + 1) == '"') { cell.append('"'); i++ }
            else quoted = false
        } else when (c) {
            '"' -> if (cell.isEmpty()) quoted = true else cell.append(c)
            separator -> endCell()
            '\n' -> endRow()
            '\r' -> {}
            else -> cell.append(c)
        }
        i++
    }
    if (rows.size < 3000 && (cell.isNotEmpty() || row.isNotEmpty())) endRow()

    fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    val columns = rows.maxOfOrNull { it.size } ?: 0
    val html = StringBuilder(
        "<meta charset='utf-8'><meta name='viewport' content='width=device-width, initial-scale=1'>" +
        "<style>body{margin:0;font:14px sans-serif;background:#fff;color:#111}" +
        "table{border-collapse:collapse}td,th{border:1px solid #d5d8dd;padding:6px 10px;white-space:nowrap;text-align:left}" +
        "th{position:sticky;top:0;background:#e8eefc}.n{color:#888;background:#f4f5f7;text-align:right}</style><table>"
    )
    rows.forEachIndexed { r, values ->
        val tag = if (r == 0) "th" else "td"
        html.append("<tr><$tag class='n'>").append(r + 1).append("</$tag>")
        for (c in 0 until columns) {
            html.append("<$tag>").append(esc(values.getOrElse(c) { "" })).append("</$tag>")
        }
        html.append("</tr>")
    }
    html.append("</table>")
    if (rows.size >= 3000 || text.length >= 400_000) html.append("<p>Only the first part of this file is shown.</p>")
    return File(cacheDir, "table.html").apply { writeText(html.toString()) }
}
