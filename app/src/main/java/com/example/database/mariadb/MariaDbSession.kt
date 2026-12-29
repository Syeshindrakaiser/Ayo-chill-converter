package com.example.database.mariadb

import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.OutputStreamWriter
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

data class MariaDbQueryResult(
    val output: String,
    val ok: Boolean,
    val timedOut: Boolean = false
)

/**
 * Persistent interactive `libmariadb.so` CLI session over a private Unix domain socket.
 * Keeping one process per tab preserves session state: USE db, PREPARE/EXECUTE,
 * temporary tables, SAVEPOINTs, SET TRANSACTION ISOLATION LEVEL, row locks (FOR UPDATE,
 * SKIP LOCKED, NOWAIT), and XA transactions.
 */
class MariaDbSession(
    val sessionId: Int,
    private val binaries: MariaDbBinarySet,
    private val socketFile: File,
    private val cnfFile: File,
    initialDb: String = MariaDbConfig.DEFAULT_DB
) {
    private var process: Process? = null
    private var stdin: BufferedWriter? = null
    private val stdoutBuffer = StringBuilder()
    private val stderrBuffer = StringBuilder()
    private val lock = Object()
    private val commandCounter = AtomicInteger(0)

    @Volatile
    var activeDb: String = initialDb
        private set

    val isAlive: Boolean
        get() = process?.isAlive == true

    @Synchronized
    fun ensureConnected() {
        if (isAlive) return
        close()

        val args = mutableListOf(
            binaries.clientBin.absolutePath,
            "--defaults-extra-file=${cnfFile.absolutePath}",
            "--socket=${socketFile.absolutePath}",
            "--user=root",
            "--table",
            "--unbuffered",
            "--force",
            "--comments",
            "--show-warnings",
            "--default-character-set=utf8mb4"
        )
        val pb = ProcessBuilder(args)
        pb.environment()["LD_LIBRARY_PATH"] = binaries.nativeLibDir.absolutePath
        val proc = pb.start()
        process = proc
        stdin = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))

        Thread({ readStream(proc.inputStream, stdoutBuffer) }, "mariadb-s$sessionId-out").apply {
            isDaemon = true
            start()
        }
        Thread({ readStream(proc.errorStream, stderrBuffer) }, "mariadb-s$sessionId-err").apply {
            isDaemon = true
            start()
        }

        // Select initial DB quietly if it exists
        if (activeDb.isNotBlank()) {
            execute("USE ${MariaDbConfig.quoteMariaIdent(activeDb)};", timeoutMs = 5_000)
        }
    }

    private fun readStream(stream: java.io.InputStream, target: StringBuilder) {
        val buf = CharArray(4096)
        try {
            stream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    val n = reader.read(buf)
                    if (n <= 0) break
                    synchronized(lock) {
                        target.append(buf, 0, n)
                        lock.notifyAll()
                    }
                }
            }
        } catch (_: IOException) {
            // Stream closed on session shutdown
        } finally {
            synchronized(lock) { lock.notifyAll() }
        }
    }

    @Synchronized
    fun execute(rawSql: String, timeoutMs: Long = 30_000): MariaDbQueryResult {
        val trimmed = rawSql.trim()
        if (trimmed.isEmpty()) return MariaDbQueryResult("", true)

        if (trimmed.equals("HELP;", true) || trimmed.equals("HELP", true) || trimmed == "\\h" || trimmed == "\\?") {
            return MariaDbQueryResult(MariaDbConfig.HELP_TEXT, true)
        }

        try {
            ensureConnected()
        } catch (e: Exception) {
            return MariaDbQueryResult("Failed to open MariaDB session S$sessionId: ${e.message}", false)
        }

        val sentinel = "__AYO_DONE_${sessionId}_${commandCounter.incrementAndGet()}_${System.nanoTime()}__"
        val payload = MariaDbConfig.formatCommandWithSentinel(trimmed, sentinel)

        synchronized(lock) {
            stdoutBuffer.setLength(0)
            stderrBuffer.setLength(0)
        }

        try {
            stdin?.write(payload)
            stdin?.flush()
        } catch (e: Exception) {
            close()
            return MariaDbQueryResult("Session S$sessionId disconnected: ${e.message}", false)
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        var capturedOut: String? = null
        var capturedErr: String
        var timedOut = false

        synchronized(lock) {
            while (true) {
                capturedOut = MariaDbConfig.extractUntilSentinel(stdoutBuffer.toString(), sentinel)
                if (capturedOut != null) {
                    capturedErr = stderrBuffer.toString().trim()
                    break
                }
                if (!isAlive) {
                    capturedErr = stderrBuffer.toString().trim()
                    break
                }
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) {
                    timedOut = true
                    capturedErr = stderrBuffer.toString().trim()
                    break
                }
                lock.wait(remaining.coerceAtMost(250))
            }
        }

        if (timedOut) {
            return MariaDbQueryResult(
                "Timed out after ${timeoutMs / 1000}s (query may be waiting on a row lock or running long). Try another session or stop/restart the server.",
                ok = false,
                timedOut = true
            )
        }

        val outText = capturedOut ?: stdoutBuffer.toString().trimEnd()
        val combined = buildString {
            if (outText.isNotBlank()) append(outText)
            if (capturedErr.isNotBlank()) {
                if (isNotEmpty()) append('\n')
                append(capturedErr)
            }
        }.ifBlank { "Query OK." }

        val hasError = capturedErr.contains(Regex("(?i)\\bERROR\\s+\\d+"))
        if (!hasError) {
            Regex("(?i)^\\s*USE\\s+[`\"']?([^\\s;`\"']+)[`\"']?").find(trimmed)?.let { m ->
                activeDb = m.groupValues[1]
            }
        }
        return MariaDbQueryResult(combined, ok = !hasError)
    }

    /**
     * Streams a large `.sql` file directly into a dedicated `mariadb` CLI invocation
     * so full MariaDB dumps (with `DELIMITER`, procedures, triggers, events, temporal tables)
     * run with zero memory blow-up or syntax translation.
     */
    fun streamSqlFile(sqlFile: File): MariaDbQueryResult {
        val args = mutableListOf(
            binaries.clientBin.absolutePath,
            "--defaults-extra-file=${cnfFile.absolutePath}",
            "--socket=${socketFile.absolutePath}",
            "--user=root",
            "--force",
            "--comments",
            "--default-character-set=utf8mb4"
        )
        if (activeDb.isNotBlank()) {
            args.add(activeDb)
        }
        val pb = ProcessBuilder(args)
        pb.environment()["LD_LIBRARY_PATH"] = binaries.nativeLibDir.absolutePath
        pb.redirectInput(sqlFile)
        pb.redirectErrorStream(true)
        return try {
            val proc = pb.start()
            val output = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.trim()
            val code = proc.waitFor()
            val ok = code == 0 && !output.contains(Regex("(?i)\\bERROR\\s+\\d+"))
            MariaDbQueryResult(
                output = output.ifBlank { if (ok) "SQL file imported cleanly." else "Import exited with code $code." },
                ok = ok
            )
        } catch (e: Exception) {
            MariaDbQueryResult("SQL stream import failed: ${e.message}", false)
        }
    }

    @Synchronized
    fun close() {
        runCatching { stdin?.close() }
        stdin = null
        runCatching { process?.destroy() }
        process = null
    }
}
