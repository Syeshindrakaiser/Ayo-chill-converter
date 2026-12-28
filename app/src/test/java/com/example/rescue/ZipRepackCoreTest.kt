package com.example.rescue

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Pure JVM test for [ZipRepackCore]: valid entries stream through the sink intact. */
class ZipRepackCoreTest {

    private class Recorder : ZipRepackCore.EntrySink {
        val entries = mutableListOf<Pair<String, ByteArray>>()
        val logs = mutableListOf<String>()
        override fun entry(name: String, bytes: ByteArray, partial: Boolean) {
            entries += name to bytes
        }
        override fun log(message: String) { logs += message }
    }

    @Test
    fun `walks both entries with original payloads`() {
        val todo = "weekend plan\nshop\nfix files\n".toByteArray()
        val csv = "a,1\nb,2\n".toByteArray()
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            zos.putNextEntry(ZipEntry("notes/todo.txt")); zos.write(todo); zos.closeEntry()
            zos.putNextEntry(ZipEntry("data/scores.csv")); zos.write(csv); zos.closeEntry()
        }

        val sink = Recorder()
        val count = ZipRepackCore.walkValidZip(ByteArrayInputStream(bos.toByteArray()), sink)

        assertEquals(2, count)
        assertEquals(setOf("notes/todo.txt", "data/scores.csv"), sink.entries.map { it.first }.toSet())
        assertEquals(String(todo, Charsets.UTF_8),
            String(sink.entries.first { it.first == "notes/todo.txt" }.second, Charsets.UTF_8))
        assertEquals(String(csv, Charsets.UTF_8),
            String(sink.entries.first { it.first == "data/scores.csv" }.second, Charsets.UTF_8))
    }
}
