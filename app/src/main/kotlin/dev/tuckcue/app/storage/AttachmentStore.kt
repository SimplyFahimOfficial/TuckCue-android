package dev.tuckcue.app.storage

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

/** Tink streaming AEAD: chunked, authenticated, usable for large files. */
fun streamingAead(keyMaterial: ByteArray) = AesGcmHkdfStreaming(keyMaterial, "HmacSha256", 32, 1 shl 16, 0)

/** Whether [this] or one of its causes is the storage-full error. */
fun Throwable.isOutOfSpace(): Boolean = generateSequence(this) { it.cause }.take(8).any {
    (it is ErrnoException && it.errno == OsConstants.ENOSPC) || it.message?.contains("ENOSPC") == true ||
        // The database reports a full disk in its own words.
        it.message?.contains("database or disk is full") == true
}

class FileTooLargeException(val limit: Long) : IOException("File exceeds the ${limit / (1 shl 20)} MB import limit")

data class StoredFile(val name: String, val size: Long, val sha256: String)

/** Attachments live encrypted in app-private storage. The file name is authenticated with the content. */
class AttachmentStore(private val context: Context, private val vault: Vault) {
    private val dir = File(context.filesDir, "attachments")
    private val aead by lazy {
        val hasFiles = dir.listFiles()?.any { !it.name.endsWith(".part") } == true
        streamingAead(vault.secret("attachments", mayCreate = !hasFiles))
    }

    fun write(input: InputStream, limit: Long = MAX_BYTES): StoredFile {
        dir.mkdirs()
        val name = UUID.randomUUID().toString()
        val part = File(dir, "$name.part")
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        try {
            aead.newEncryptingStream(part.outputStream(), name.toByteArray()).use { out ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    size += read
                    if (size > limit) throw FileTooLargeException(limit)
                    digest.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                }
            }
            // On disk before the rename, so a power cut cannot leave a row pointing at a partial file.
            FileOutputStream(part, true).use { it.fd.sync() }
            if (!part.renameTo(File(dir, name))) throw IOException("Could not finish the copy")
        } finally {
            part.delete()
        }
        return StoredFile(name, size, digest.digest().joinToString("") { "%02x".format(it) })
    }

    fun read(name: String): InputStream =
        aead.newDecryptingStream(File(dir, name).inputStream(), name.toByteArray())

    /** Decrypts whatever is asked for, wherever it is. Not safe for use from two threads at once. */
    fun openChannel(name: String): java.nio.channels.SeekableByteChannel =
        aead.newSeekableDecryptingChannel(File(dir, name).inputStream().channel, name.toByteArray())

    /** A seekable descriptor that decrypts on demand, so PDF parsing never needs a plaintext file. */
    fun openSeekable(name: String, plainSize: Long): ParcelFileDescriptor {
        val channel = openChannel(name)
        val thread = HandlerThread("tuckcue-proxy-fd").apply { start() }
        val callback = object : ProxyFileDescriptorCallback() {
            override fun onGetSize() = plainSize
            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                channel.position(offset)
                val buffer = ByteBuffer.wrap(data, 0, size)
                while (buffer.hasRemaining()) if (channel.read(buffer) < 0) break
                return buffer.position()
            }

            override fun onRelease() {
                channel.close()
                thread.quitSafely()
            }
        }
        return context.getSystemService(StorageManager::class.java)
            .openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, Handler(thread.looper))
    }

    fun exists(name: String): Boolean = File(dir, name).isFile

    /** Size on disk, encrypted: a little over the file's own. */
    fun storedBytes(name: String): Long = File(dir, name).length()

    fun delete(name: String) {
        File(dir, name).delete()
    }

    /**
     * Removes partial copies and files no row points to, both left by a killed process. Newer files
     * belong to work running now. Call only with names read from a successfully opened database.
     */
    fun deleteLeftovers(referenced: Set<String>, olderThan: Long) {
        dir.listFiles { file -> file.name !in referenced && file.lastModified() < olderThan }?.forEach { it.delete() }
    }

    companion object {
        const val MAX_BYTES = 256L shl 20
    }
}
