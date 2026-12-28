package com.example.rescue

/** Pure PDF trailer salvage: keep the last %%EOF body and append a synthetic trailer. */
internal object PdfRepair {

    private val EOF = "%%EOF".toByteArray()
    private val STARTXREF = "startxref".toByteArray()

    fun hasStartXref(data: ByteArray): Boolean = ByteFacts.indexOfAll(data, STARTXREF).isNotEmpty()

    /**
     * Truncates at the last %%EOF when present; if no xref/startxref exists,
     * appends a minimal trailer so viewers attempt opening the surviving objects.
     */
    fun appendTrailer(data: ByteArray): ByteArray {
        val eof = ByteFacts.lastIndexOfSig(data, EOF)
        val body = if (eof >= 0) data.copyOfRange(0, eof + EOF.size) else data
        if (hasStartXref(body)) return body
        val tail = ("\ntrailer\n<< /Size 100 /Root 1 0 R /Info 2 0 R >>\nstartxref\n0\n%%EOF\n").toByteArray()
        return body + tail
    }
}
