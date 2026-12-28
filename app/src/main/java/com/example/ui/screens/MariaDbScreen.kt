package com.example.ui.screens

import android.app.PendingIntent
import android.content.*
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.ui.components.*
import kotlinx.coroutines.*

private const val TERMUX = "com.termux"
private const val PERMISSION = "com.termux.permission.RUN_COMMAND"
private const val SETUP = "mkdir -p ~/.termux && echo 'allow-external-apps=true' >> ~/.termux/termux.properties && termux-reload-settings"

// Starts the server first when it isn't running
private val START = """
mariadb-admin ping >/dev/null 2>&1 || {
  nohup mariadbd-safe --bind-address=127.0.0.1 </dev/null >/dev/null 2>&1 &
  for i in $(seq 30); do sleep 1; mariadb-admin ping >/dev/null 2>&1 && break; done
}

""".trimIndent()

// $1 is the database, $2 is what was typed
private val QUERY = START + "\n" + """mariadb --table ${'$'}{1:+-D "${'$'}1"} -e "${'$'}2" """
private val BACKUP = START + "\n" + """d=/sdcard/Download/fromterminal/mariadb; mkdir -p ${'$'}d && mariadb-dump --all-databases > ${'$'}d/backup.sql && ls -lh ${'$'}d"""

private fun runInTermux(c: Context, script: String, db: String, sql: String, done: (String, Boolean) -> Unit) {
    val action = "${c.packageName}.MARIADB.${System.nanoTime()}"
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            c.unregisterReceiver(this)
            val r = intent.getBundleExtra("result")
            val ok = r?.getInt("exitCode", -1) == 0
            val text = listOf("stdout", "stderr", "errmsg")
                .mapNotNull { r?.getString(it)?.trimEnd()?.ifEmpty { null } }.joinToString("\n")
            done(text.ifEmpty { if (ok) "OK" else "No output from Termux" }, ok)
        }
    }
    ContextCompat.registerReceiver(c, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
    val flags = PendingIntent.FLAG_ONE_SHOT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
    val back = PendingIntent.getBroadcast(c, 0, Intent(action).setPackage(c.packageName), flags)
    val run = Intent("com.termux.RUN_COMMAND")
        .setClassName(TERMUX, "com.termux.app.RunCommandService")
        .putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash")
        .putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-c", script, "ayo", db, sql))
        .putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
        .putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", back)
    ContextCompat.startForegroundService(c, run)
}

@Composable
fun MariaDbScreen() {
    val c = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val clip = LocalClipboardManager.current
    var log by remember { mutableStateOf("MariaDB ready. Type SQL and press Run.\n") }
    var input by remember { mutableStateOf("") }
    var db by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var granted by remember { mutableStateOf(ContextCompat.checkSelfPermission(c, PERMISSION) == PERMISSION_GRANTED) }
    val ask = rememberLauncherForActivityResult(RequestPermission()) { granted = it }
    val down = rememberScrollState()
    LaunchedEffect(log) { delay(50); down.scrollTo(down.maxValue) }

    fun send(sql: String, script: String = QUERY) {
        if (busy || sql.isBlank()) return
        granted = ContextCompat.checkSelfPermission(c, PERMISSION) == PERMISSION_GRANTED
        if (!granted) { ask.launch(PERMISSION); return }
        busy = true
        log += "\n${db.ifEmpty { "none" }}> $sql\n"
        val timeout = scope.launch {
            delay(60_000)
            busy = false
            log += "No reply. Open Termux once, then try again.\n"
        }
        try {
            runInTermux(c, script, db, sql) { text, ok ->
                timeout.cancel()
                busy = false
                log = (log + text + "\n").takeLast(40_000)
                val words = sql.trim().trimEnd(';').split(Regex("\\s+"))
                if (ok && words.size == 2 && words[0].equals("use", true)) db = words[1].trim('`')
            }
        } catch (e: Exception) {
            timeout.cancel()
            busy = false
            log += "Couldn't reach Termux: ${e.message}\n"
        }
    }

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!granted) {
            Text("One-time setup: tap Copy setup, paste it in Termux, then tap Allow.")
            AyoButton({ ask.launch(PERMISSION) }, Modifier.fillMaxWidth()) { Text("Allow") }
        }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            AyoTextButton({ clip.setText(AnnotatedString(SETUP)) }) { Text("Copy setup") }
            AyoTextButton({ send("SHOW DATABASES;") }) { Text("Databases") }
            AyoTextButton({ send("SHOW TABLES;") }) { Text("Tables") }
            AyoTextButton({ send("Back up all databases", BACKUP) }) { Text("Backup") }
            AyoTextButton({ log = "" }) { Text("Clear") }
        }
        SelectionContainer(Modifier.weight(1f).fillMaxWidth().clip(AyoShape).background(Color(0xFF0F172A))) {
            Text(log, Modifier.verticalScroll(down).horizontalScroll(rememberScrollState()).padding(12.dp),
                color = Color(0xFFD1FAE5), fontFamily = FontFamily.Monospace, fontSize = 12.sp, softWrap = false)
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(input, { input = it }, Modifier.weight(1f).padding(end = 8.dp),
                placeholder = { Text("SHOW DATABASES;") }, maxLines = 4, shape = AyoShape)
            AyoButton({ send(input); input = "" }, enabled = !busy) { Text("Run") }
        }
    }
}
