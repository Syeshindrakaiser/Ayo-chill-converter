package com.example.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.TableChart
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.database.TableImageFormat

data class SqlSnippetTemplate(
    val title: String,
    val category: String,
    val sql: String
)

object SqlSnippets {
    val templates: List<SqlSnippetTemplate> = listOf(
        SqlSnippetTemplate(
            title = "SELECT top 50 rows",
            category = "Basic",
            sql = "SELECT *\nFROM your_table\nLIMIT 50;"
        ),
        SqlSnippetTemplate(
            title = "CREATE TABLE",
            category = "Schema",
            sql = "CREATE TABLE items (\n  id INT PRIMARY KEY AUTO_INCREMENT,\n  name VARCHAR(100) NOT NULL,\n  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP\n);"
        ),
        SqlSnippetTemplate(
            title = "WITH RECURSIVE tree",
            category = "Analytics",
            sql = "WITH RECURSIVE nums AS (\n  SELECT 1 AS n\n  UNION ALL\n  SELECT n + 1 FROM nums WHERE n < 10\n)\nSELECT * FROM nums;"
        ),
        SqlSnippetTemplate(
            title = "Window OVER (RANK / LAG)",
            category = "Analytics",
            sql = "SELECT\n  id,\n  amount,\n  ROW_NUMBER() OVER (ORDER BY amount DESC) AS rn,\n  LAG(amount) OVER (ORDER BY id) AS prev_amt\nFROM sales;"
        ),
        SqlSnippetTemplate(
            title = "GROUP BY WITH ROLLUP",
            category = "Analytics",
            sql = "SELECT category, SUM(amount) AS total\nFROM sales\nGROUP BY category WITH ROLLUP;"
        ),
        SqlSnippetTemplate(
            title = "JSON_TABLE()",
            category = "JSON",
            sql = "SELECT jt.*\nFROM JSON_TABLE(\n  '[{\"id\":1,\"name\":\"A\"},{\"id\":2,\"name\":\"B\"}]',\n  '$[*]'\n  COLUMNS (\n    id INT PATH '$.id',\n    name VARCHAR(50) PATH '$.name'\n  )\n) AS jt;"
        ),
        SqlSnippetTemplate(
            title = "CREATE PROCEDURE (DELIMITER //)",
            category = "MariaDB",
            sql = "DELIMITER //\nCREATE PROCEDURE demo_check(IN val INT)\nBEGIN\n  IF val < 0 THEN\n    SIGNAL SQLSTATE '45000'\n      SET MESSAGE_TEXT = 'Negative value';\n  END IF;\n  SELECT val AS ok_value;\nEND //\nDELIMITER ;"
        ),
        SqlSnippetTemplate(
            title = "SAVEPOINT transaction",
            category = "Tx",
            sql = "START TRANSACTION;\nSAVEPOINT sp1;\n-- your writes here\nROLLBACK TO SAVEPOINT sp1;\nCOMMIT;"
        ),
        SqlSnippetTemplate(
            title = "FOR UPDATE SKIP LOCKED",
            category = "Locks",
            sql = "START TRANSACTION;\nSELECT * FROM jobs\nWHERE status = 'pending'\nORDER BY id\nLIMIT 1\nFOR UPDATE SKIP LOCKED;"
        )
    )
}

/**
 * One-tap table browser dialog giving quick View, Structure, Count, and CSV shortcuts.
 */
@Composable
fun TableShortcutsDialog(
    dbName: String,
    tables: List<String>,
    onView: (String) -> Unit,
    onDescribe: (String) -> Unit,
    onCount: (String) -> Unit,
    onExportCsv: (String) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Tables in '$dbName'") },
        text = {
            if (tables.isEmpty()) {
                Text(
                    "No tables in this database yet. Tap Import to load a .csv, .json, .sql, .tsv, or .txt file.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    tables.forEach { table ->
                        Surface(
                            shape = AyoShape,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.TableChart,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = table,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    ShortcutPill("View", "tbl_view_$table") { onView(table) }
                                    ShortcutPill("Cols", "tbl_desc_$table") { onDescribe(table) }
                                    ShortcutPill("Count", "tbl_cnt_$table") { onCount(table) }
                                    ShortcutPill("CSV", "tbl_csv_$table") { onExportCsv(table) }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

@Composable
private fun RowScope.ShortcutPill(label: String, tag: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
        modifier = Modifier
            .weight(1f)
            .minimumInteractiveComponentSize()
            .testTag(tag)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(vertical = 8.dp)
        ) {
            Text(
                text = label,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
fun SqlSnippetsDialog(
    onPick: (String) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("SQL Shortcuts & Templates") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SqlSnippets.templates.forEach { tpl ->
                    Surface(
                        shape = AyoShape,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(AyoShape)
                            .clickable { onPick(tpl.sql) }
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = tpl.title,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = tpl.category,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            Text(
                                text = tpl.sql,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.5.sp,
                                maxLines = 3,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

@Composable
fun ExportTableImageDialog(
    tableColumns: Int,
    tableRows: Int,
    onPickFormat: (TableImageFormat) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save whole table as image") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Renders all $tableColumns columns and $tableRows rows cleanly (nothing cropped) to Downloads/Ayo Converter without overwriting existing files.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                AyoButton(
                    onClick = { onPickFormat(TableImageFormat.PNG) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("export_table_png_button")
                ) {
                    Icon(Icons.Rounded.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Save as PNG (sharpest)")
                }
                AyoOutlinedButton(
                    onClick = { onPickFormat(TableImageFormat.JPG) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("export_table_jpg_button")
                ) {
                    Icon(Icons.Rounded.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Save as JPEG (smaller)")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
