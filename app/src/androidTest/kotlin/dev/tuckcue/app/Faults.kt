package dev.tuckcue.app

import androidx.room3.useWriterConnection
import dev.tuckcue.app.capture.OpenedSource
import kotlinx.coroutines.runBlocking
import java.io.InputStream

/** Makes a chosen statement fail, standing in for a write that is interrupted at that point. */
suspend fun TestLibrary.failOn(event: String) = db.useWriterConnection { connection ->
    connection.usePrepared("CREATE TRIGGER fault BEFORE $event BEGIN SELECT RAISE(ABORT, 'injected'); END") { it.step() }
    Unit
}

/** A synthetic file whose copy runs [duringCopy] before the first byte is read. */
fun syntheticSource(
    name: String,
    content: String = "synthetic $name",
    onClose: () -> Unit = {},
    duringCopy: suspend () -> Unit = {},
) = OpenedSource(
    name, "video/mp4", null,
    object : InputStream() {
        private val data = content.byteInputStream()
        private var ran = false
        override fun read() = data.read()
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (!ran) {
                ran = true
                runBlocking { duringCopy() }
            }
            return data.read(buffer, offset, length)
        }
        override fun close() = onClose()
    },
    null,
)
