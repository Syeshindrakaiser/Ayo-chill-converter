package com.example.database.mariadb

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.example.converter.FileFormatUtils
import com.example.converter.OutputFileRef
import com.example.converter.OutputStorage
import com.example.converter.TextDecoderAndCsv
import com.example.database.SqlScriptHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class MariaDbImportOutcome(
    val output: String,
    val ok: Boolean,
    val routeToSqlite: Boolean = false
)

/**
 * Manages the offline native MariaDB server (`libmariadbd.so`) running inside Ayo Converter.
 * Executes strictly from read-only `nativeLibraryDir` (Android 10+ W^X compliant) and listens
 * only on a private Unix domain socket (`mysql.sock`), requiring zero INTERNET permission.
 */
class MariaDbManager private constructor(private val appContext: Context) {

    private val baseDir: File = File(appContext.filesDir, "mariadb").apply { mkdirs() }
    private val dataDir: File = File(baseDir, "datadir")
    private val shareDir: File = File(baseDir, "share")
    private val tmpDir: File = File(baseDir, "tmp").apply { mkdirs() }
    private val cnfFile: File = File(baseDir, "my.cnf")
    val socketFile: File = File(baseDir, "mysql.sock")
    private val pidFile: File = File(baseDir, "mariadb.pid")
    private val errorLogFile: File = File(baseDir, "error.log")

    private val _state = MutableStateFlow<MariaDbServerState>(MariaDbServerState.Stopped)
    val state: StateFlow<MariaDbServerState> = _state.asStateFlow()

    private var serverProcess: Process? = null
    private var binaries: MariaDbBinarySet? = null
    private val sessions = mutableMapOf<Int, MariaDbSession>()

    init {
        refreshBinaryStatus()
    }

    fun refreshBinaryStatus(): MariaDbBinarySet? {
        val nativeDir = File(appContext.applicationInfo.nativeLibraryDir)
        val (found, missing) = MariaDbConfig.detectBinaries(nativeDir)
        binaries = found
        if (found == null) {
            _state.value = MariaDbServerState.MissingBinaries(
                expectedDir = "app/src/main/jniLibs/arm64-v8a/",
                missingFiles = missing
            )
        } else if (serverProcess?.isAlive != true) {
            _state.value = MariaDbServerState.Stopped
        }
        return found
    }

    fun isRunning(): Boolean = _state.value is MariaDbServerState.Running && serverProcess?.isAlive == true

    @Synchronized
    fun startServer(): MariaDbServerState {
        val bin = refreshBinaryStatus() ?: return _state.value
        if (isRunning()) return _state.value

        try {
            _state.value = MariaDbServerState.Starting("Preparing MariaDB files…")
            unpackAssetsIfPresent()
            dataDir.mkdirs()
            tmpDir.mkdirs()
            if (socketFile.exists()) socketFile.delete()
            if (pidFile.exists()) pidFile.delete()

            val cnf = MariaDbConfig.buildMyCnf(
                baseDir = baseDir,
                dataDir = dataDir,
                shareDir = shareDir,
                socketFile = socketFile,
                pidFile = pidFile,
                errorLogFile = errorLogFile,
                tmpDir = tmpDir
            )
            cnfFile.writeText(cnf, Charsets.UTF_8)

            if (!File(dataDir, "mysql").isDirectory) {
                _state.value = MariaDbServerState.Starting("Initializing MariaDB data directory…")
                bootstrapDataDir(bin)
            }

            _state.value = MariaDbServerState.Starting("Starting local mariadbd…")
            val args = listOf(
                bin.serverBin.absolutePath,
                "--defaults-file=${cnfFile.absolutePath}",
                "--console"
            )
            val pb = ProcessBuilder(args)
            pb.directory(baseDir)
            pb.environment()["LD_LIBRARY_PATH"] = bin.nativeLibDir.absolutePath
            pb.redirectErrorStream(true)
            val proc = pb.start()
            serverProcess = proc

            // Drain process log into error.log without blocking
            Thread({
                runCatching {
                    proc.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        errorLogFile.bufferedWriter(Charsets.UTF_8).use { out ->
                            var line: String?
                            while (reader.readLine().also { line = it } != null) {
                                out.appendLine(line)
                                out.flush()
                            }
                        }
                    }
                }
            }, "mariadbd-log").apply {
                isDaemon = true
                start()
            }

            val ready = waitForSocket(proc, timeoutMs = 20_000)
            if (!ready) {
                val tail = readLogTail()
                stopServer()
                val err = MariaDbServerState.Error("MariaDB did not become ready within 20s.", tail)
                _state.value = err
                return err
            }

            // Ensure default database exists & detect real server version
            val s1 = getOrCreateSession(1, bin)
            s1.execute("CREATE DATABASE IF NOT EXISTS ${MariaDbConfig.quoteMariaIdent(MariaDbConfig.DEFAULT_DB)} CHARACTER SET utf8mb4;")
            s1.execute("USE ${MariaDbConfig.quoteMariaIdent(MariaDbConfig.DEFAULT_DB)};")
            val verRes = s1.execute("SELECT VERSION();", timeoutMs = 5_000)
            val version = verRes.output.lines()
                .map { it.trim().trim('|').trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("+") && !it.contains("VERSION", true) }
                ?: "MariaDB"
            val pid = pidFile.takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }

            val running = MariaDbServerState.Running(
                activeDb = MariaDbConfig.DEFAULT_DB,
                serverVersion = version,
                pid = pid
            )
            _state.value = running
            return running
        } catch (e: Exception) {
            stopServer()
            val err = MariaDbServerState.Error("Failed to start MariaDB: ${e.message}", readLogTail())
            _state.value = err
            return err
        }
    }

    private fun bootstrapDataDir(bin: MariaDbBinarySet) {
        val pb = ProcessBuilder(
            bin.serverBin.absolutePath,
            "--defaults-file=${cnfFile.absolutePath}",
            "--bootstrap",
            "--skip-grant-tables",
            "--console"
        )
        pb.directory(baseDir)
        pb.environment()["LD_LIBRARY_PATH"] = bin.nativeLibDir.absolutePath
        pb.redirectErrorStream(true)
        val proc = pb.start()
        proc.outputStream.bufferedWriter(Charsets.UTF_8).use { w ->
            w.write("CREATE DATABASE IF NOT EXISTS mysql;\n")
            w.write("CREATE DATABASE IF NOT EXISTS ${MariaDbConfig.quoteMariaIdent(MariaDbConfig.DEFAULT_DB)} CHARACTER SET utf8mb4;\n")
            w.flush()
        }
        val finished = proc.waitFor(30, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            throw IOException("MariaDB bootstrap timed out.")
        }
    }

    private fun waitForSocket(proc: Process, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive) return false
            if (socketFile.exists()) return true
            Thread.sleep(150)
        }
        return false
    }

    private fun unpackAssetsIfPresent() {
        val manager = appContext.assets
        val rootEntries = runCatching { manager.list("mariadb") }.getOrNull().orEmpty()
        if (rootEntries.isEmpty()) return
        copyAssetTree("mariadb", baseDir)
    }

    private fun copyAssetTree(assetPath: String, destDir: File) {
        val children = runCatching { appContext.assets.list(assetPath) }.getOrNull().orEmpty()
        if (children.isEmpty()) {
            destDir.parentFile?.mkdirs()
            if (!destDir.exists()) {
                appContext.assets.open(assetPath).use { input ->
                    destDir.outputStream().use { out -> input.copyTo(out) }
                }
            }
            return
        }
        destDir.mkdirs()
        for (child in children) {
            copyAssetTree("$assetPath/$child", File(destDir, child))
        }
    }

    @Synchronized
    fun stopServer() {
        sessions.values.forEach { it.close() }
        sessions.clear()
        val proc = serverProcess
        serverProcess = null
        if (proc != null && proc.isAlive) {
            proc.destroy()
            if (!proc.waitFor(5, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
            }
        }
        if (socketFile.exists()) socketFile.delete()
        if (binaries != null) {
            _state.value = MariaDbServerState.Stopped
        }
    }

    @Synchronized
    private fun getOrCreateSession(sessionId: Int, bin: MariaDbBinarySet): MariaDbSession {
        return sessions.getOrPut(sessionId) {
            MariaDbSession(sessionId, bin, socketFile, cnfFile, MariaDbConfig.DEFAULT_DB)
        }
    }

    fun activeDbFor(sessionId: Int): String =
        sessions[sessionId]?.activeDb ?: MariaDbConfig.DEFAULT_DB

    fun execute(sessionId: Int, sql: String): MariaDbQueryResult {
        val bin = binaries ?: return MariaDbQueryResult(
            "MariaDB binaries are not bundled in this APK yet.",
            ok = false
        )
        if (!isRunning()) {
            val st = startServer()
            if (st !is MariaDbServerState.Running) {
                return MariaDbQueryResult("MariaDB server is not running: $st", ok = false)
            }
        }
        val session = getOrCreateSession(sessionId, bin)
        val res = session.execute(sql)
        if (res.ok && _state.value is MariaDbServerState.Running) {
            val cur = _state.value as MariaDbServerState.Running
            if (sessionId == 1 && cur.activeDb != session.activeDb) {
                _state.value = cur.copy(activeDb = session.activeDb)
            }
        }
        return res
    }

    fun importFile(
        sessionId: Int,
        resolver: ContentResolver,
        uri: Uri,
        displayName: String
    ): MariaDbImportOutcome {
        val ext = FileFormatUtils.extensionOf(displayName)
        if (ext in setOf("db", "sqlite", "sqlite3")) {
            return MariaDbImportOutcome(
                output = "SQLite file detected ($displayName). Opening it in the SQLite .db mode.",
                ok = true,
                routeToSqlite = true
            )
        }
        val bin = binaries ?: return MariaDbImportOutcome(
            "MariaDB binaries are not bundled in this APK yet.",
            ok = false
        )
        if (!isRunning()) {
            val st = startServer()
            if (st !is MariaDbServerState.Running) {
                return MariaDbImportOutcome("Could not start MariaDB server.", ok = false)
            }
        }

        val tempFile = File(tmpDir, "import_${System.nanoTime()}.${ext.ifEmpty { "sql" }}")
        return try {
            resolver.openInputStream(uri)?.use { input ->
                tempFile.outputStream().use { out -> input.copyTo(out) }
            } ?: return MariaDbImportOutcome("Could not open selected file.", ok = false)

            val sampleText = if (ext == "txt") {
                val sampleBytes = tempFile.inputStream().use { s ->
                    val b = ByteArray(16 * 1024)
                    val n = s.read(b)
                    if (n > 0) b.copyOf(n) else ByteArray(0)
                }
                TextDecoderAndCsv.decodeBytes(sampleBytes)
            } else null

            when (MariaDbConfig.classifyImportFile(displayName, sampleText)) {
                DatabaseImportRoute.MARIADB_SQL -> {
                    val session = getOrCreateSession(sessionId, bin)
                    val res = session.streamSqlFile(tempFile)
                    MariaDbImportOutcome(res.output, res.ok)
                }
                DatabaseImportRoute.MARIADB_CSV, DatabaseImportRoute.MARIADB_TSV, DatabaseImportRoute.MARIADB_JSON -> {
                    val raw = TextDecoderAndCsv.decodeBytes(tempFile.readBytes())
                    val rows = when (ext) {
                        "json" -> com.example.database.JsonTableImporter.parseToTableRows(raw)
                        "tsv" -> SqlScriptHelper.parseDelimited(raw, '\t')
                        else -> SqlScriptHelper.parseDelimited(raw, SqlScriptHelper.detectDelimiter(raw) ?: ',')
                    }
                    val label = if (ext == "json") "JSON" else if (ext == "tsv") "TSV" else "CSV"
                    val session = getOrCreateSession(sessionId, bin)
                    val tablesRes = session.execute("SHOW TABLES;")
                    val existing = tablesRes.output.lines()
                        .map { it.trim().trim('|').trim() }
                        .filter { it.isNotEmpty() && !it.startsWith("+") && !it.startsWith("Tables_in_", true) }
                        .toSet()
                    val stem = FileFormatUtils.baseNameWithoutExtension(displayName)
                    val plan = MariaDbConfig.buildCsvToMariaDbSql(stem, rows, existing)
                    var allOk = true
                    val errBuf = StringBuilder()
                    for (stmt in plan.sqlStatements) {
                        val r = session.execute(stmt, timeoutMs = 60_000)
                        if (!r.ok) {
                            allOk = false
                            errBuf.appendLine(r.output)
                            break
                        }
                    }
                    val summary = if (allOk) {
                        buildString {
                            appendLine("Imported $label into InnoDB table '${plan.tableName}' (${plan.rowCount} rows, ${plan.columns.size} cols).")
                            if (plan.previewRows.isNotEmpty()) {
                                append(
                                    SqlScriptHelper.formatAsciiTable(
                                        plan.columns,
                                        plan.previewRows,
                                        truncatedNote = if (plan.rowCount > 5) "preview of first 5" else null
                                    )
                                )
                            }
                        }
                    } else {
                        "$label import failed:\n$errBuf"
                    }
                    MariaDbImportOutcome(summary, allOk)
                }
                DatabaseImportRoute.SQLITE_DB -> MariaDbImportOutcome(
                    "SQLite file detected. Switch to SQLite .db mode.",
                    ok = true,
                    routeToSqlite = true
                )
                DatabaseImportRoute.UNSUPPORTED -> MariaDbImportOutcome(
                    "Unsupported file type '.$ext'. Use .sql, .json, .csv, .tsv, .txt, or .db (SQLite mode).",
                    ok = false
                )
            }
        } catch (e: Exception) {
            MariaDbImportOutcome("Import failed: ${e.message}", ok = false)
        } finally {
            if (tempFile.exists()) tempFile.delete()
        }
    }

    fun exportSqlDump(storage: OutputStorage, dbName: String, customTreeUri: String?): OutputFileRef {
        val bin = binaries ?: throw IllegalStateException("MariaDB binaries not bundled.")
        val dumpBin = bin.dumpBin ?: throw IllegalStateException("mariadb-dump binary not bundled (${MariaDbConfig.LIB_DUMP}).")
        val pb = ProcessBuilder(
            dumpBin.absolutePath,
            "--defaults-extra-file=${cnfFile.absolutePath}",
            "--socket=${socketFile.absolutePath}",
            "--user=root",
            "--single-transaction",
            "--routines",
            "--triggers",
            "--events",
            "--default-character-set=utf8mb4",
            dbName
        )
        pb.environment()["LD_LIBRARY_PATH"] = bin.nativeLibDir.absolutePath
        return storage.writeUniqueFile(dbName, "sql", "text/plain", customTreeUri) { out ->
            val proc = pb.start()
            proc.inputStream.use { it.copyTo(out) }
            val code = proc.waitFor()
            if (code != 0) {
                val err = proc.errorStream.bufferedReader().use { it.readText() }
                throw IOException("mariadb-dump failed ($code): $err")
            }
        }
    }

    fun listTables(sessionId: Int): List<String> {
        val res = execute(sessionId, "SHOW TABLES;")
        if (!res.ok) return emptyList()
        return res.output.lines()
            .map { it.trim().trim('|').trim() }
            .filter {
                it.isNotEmpty() &&
                    !it.startsWith("+") &&
                    !it.startsWith("Tables_in_", true) &&
                    !it.endsWith("rows") &&
                    !it.endsWith("row")
            }
    }

    fun listDatabases(sessionId: Int): List<String> {
        val res = execute(sessionId, "SHOW DATABASES;")
        if (!res.ok) return emptyList()
        return res.output.lines()
            .map { it.trim().trim('|').trim() }
            .filter {
                it.isNotEmpty() &&
                    !it.startsWith("+") &&
                    !it.equals("Database", true) &&
                    !it.endsWith("rows") &&
                    !it.endsWith("row")
            }
    }

    fun exportTableCsv(
        sessionId: Int,
        storage: OutputStorage,
        dbName: String,
        tableName: String,
        customTreeUri: String?
    ): OutputFileRef {
        val bin = binaries ?: throw IllegalStateException("MariaDB binaries not bundled.")
        val args = listOf(
            bin.clientBin.absolutePath,
            "--defaults-extra-file=${cnfFile.absolutePath}",
            "--socket=${socketFile.absolutePath}",
            "--user=root",
            "--batch",
            "--raw",
            "--default-character-set=utf8mb4",
            dbName,
            "-e",
            "SELECT * FROM ${MariaDbConfig.quoteMariaIdent(tableName)};"
        )
        val pb = ProcessBuilder(args)
        pb.environment()["LD_LIBRARY_PATH"] = bin.nativeLibDir.absolutePath
        val proc = pb.start()
        val tsv = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val code = proc.waitFor()
        if (code != 0) {
            val err = proc.errorStream.bufferedReader().use { it.readText() }
            throw IOException("CSV export failed ($code): $err")
        }
        val rows = SqlScriptHelper.parseDelimited(tsv, '\t')
        val csvBytes = TextDecoderAndCsv.writeCsvBytes(rows)
        val stem = "${dbName}_${SqlScriptHelper.sanitizeIdentifier(tableName, "table")}"
        return storage.writeUniqueFile(stem, "csv", "text/csv", customTreeUri) { out ->
            out.write(csvBytes)
        }
    }

    private fun readLogTail(): String = runCatching {
        if (!errorLogFile.exists()) return ""
        errorLogFile.readLines().takeLast(20).joinToString("\n")
    }.getOrDefault("")

    companion object {
        @Volatile
        private var instance: MariaDbManager? = null

        fun getInstance(context: Context): MariaDbManager {
            return instance ?: synchronized(this) {
                instance ?: MariaDbManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
