package dev.tuckcue.app.storage

import androidx.room3.withWriteTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import dev.tuckcue.app.tasks.Schedule
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.time.ZoneId
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class BackupException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class RestoreReport(val added: Int, val alreadyPresent: Int)

/** What an export could not include, so it is never reported as complete when it is not. */
data class ExportReport(val unreadableFiles: Int, val addedSinceStart: Int)

/**
 * Portable archive: header, then a Tink streaming-AEAD ciphertext of a ZIP holding the version, one
 * entry per item followed by its file, and the reminders. Items are streamed one at a time, so the
 * archive size is not bounded by memory. The key comes from the passphrase (PBKDF2-HMAC-SHA256),
 * never from the phone's Keystore. The header is authenticated.
 */
class Backup(private val repository: Repository, private val iterations: Int = 600_000) {

    /**
     * Writes the library as it was when the export started. Items and reminders are copied out in one
     * short transaction, so later writes neither wait for the export nor end up half included.
     * Refused while files are still being imported.
     */
    suspend fun export(output: OutputStream, passphrase: CharArray): ExportReport = withContext(Dispatchers.IO) {
        if (passphrase.size < MIN_PASSPHRASE) throw BackupException("Use at least $MIN_PASSPHRASE characters.")
        // The snapshot waits on disk rather than in memory, under a key that is never stored.
        val spool = File.createTempFile("snapshot", ".bin")
        try {
            val spoolAead = streamingAead(ByteArray(32).also { SecureRandom().nextBytes(it) })
            val (count, lastId) = spool.outputStream().use { file ->
                DataOutputStream(spoolAead.newEncryptingStream(file, MAGIC)).use { snapshot(it) }
            }
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val header = header(salt, iterations)
            val aead = streamingAead(key(passphrase, salt, iterations))
            output.write(header)
            var unreadable = 0
            DataInputStream(spoolAead.newDecryptingStream(spool.inputStream(), MAGIC)).use { records ->
                ZipOutputStream(aead.newEncryptingStream(output, header)).use { zip ->
                    zip.entry(MANIFEST, Json.encodeToString(Int.serializer(), VERSION), "")
                    repeat(count) {
                        var item = Json.decodeFromString(Item.serializer(), records.record())
                        // Checked first: a read failing halfway through an entry would spoil the archive.
                        if (item.attachment != null && !readable(item.attachment!!)) {
                            // Deleted since the snapshot: leave it out rather than restore it broken.
                            if (repository.items.get(item.id) == null) return@repeat
                            unreadable++
                            item = item.copy(
                                attachment = null,
                                captureStatus = CaptureStatus.FAILED,
                                analysisNote = "The file could not be read when this backup was made.",
                            )
                        }
                        zip.entry(
                            "$ITEM${item.id}",
                            Json.encodeToString(Item.serializer(), item),
                            "“${item.title.take(60)}” has too much text to back up. Shorten it, then export again.",
                        )
                        item.attachment?.let { name ->
                            zip.putNextEntry(ZipEntry(FILES + name))
                            repository.attachments.read(name).use { it.copyTo(zip) }
                            zip.closeEntry()
                        }
                    }
                    zip.entry(
                        REMINDERS,
                        records.record(),
                        "There are too many reminders to back up. Delete items with old reminders, then export again.",
                    )
                }
            }
            ExportReport(unreadable, repository.items.countAfter(lastId))
        } finally {
            spool.delete()
        }
    }

    /** Writes every item, then the reminders. Returns the item count and the newest row id. */
    private suspend fun snapshot(out: DataOutputStream): Pair<Int, Long> = repository.db.withWriteTransaction {
        val copying = repository.items.copying()
        if (copying > 0) {
            throw BackupException(
                "$copying file(s) are still being imported. Export again when they finish, or delete the ones marked copying.",
            )
        }
        val ids = repository.items.backupIds()
        var count = 0
        for (id in ids) {
            val item = repository.items.get(id) ?: continue
            out.record(Json.encodeToString(Item.serializer(), item))
            count++
        }
        val included = ids.toSet()
        val reminders = repository.reminders.all().filter { it.itemId in included }
        out.record(Json.encodeToString(ListSerializer(Reminder.serializer()), reminders))
        count to (ids.lastOrNull() ?: 0L)
    }

    private fun DataOutputStream.record(json: String) {
        val bytes = json.toByteArray()
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.record(): String = ByteArray(readInt()).also(::readFully).decodeToString()

    private fun readable(name: String): Boolean = try {
        repository.attachments.read(name).use { input ->
            val sink = ByteArray(1 shl 16)
            while (input.read(sink) != -1) Unit
        }
        true
    } catch (_: Exception) {
        false
    }

    /**
     * Everything happens in one transaction that commits only after the last byte has been
     * authenticated. Existing items are never overwritten.
     */
    suspend fun restore(input: InputStream, passphrase: CharArray): RestoreReport = withContext(Dispatchers.IO) {
        val staged = mutableListOf<String>()
        var committed = false
        val source = SourceStream(input)
        try {
            val header = ByteArray(HEADER_BYTES)
            DataInputStream(source).readFully(header)
            val view = DataInputStream(header.inputStream())
            val magic = ByteArray(MAGIC.size).also(view::readFully)
            if (!magic.contentEquals(MAGIC)) throw BackupException("This is not a TuckCue backup.")
            val salt = ByteArray(16).also(view::readFully)
            val rounds = view.readInt()
            // Bounded so a crafted file cannot stall the app.
            if (rounds !in 1..5_000_000) throw BackupException("Unsupported backup settings.")
            val plain = DecryptedStream(streamingAead(key(passphrase, salt, rounds)).newDecryptingStream(source, header))
            val report = repository.db.withWriteTransaction { apply(plain, staged) }
            committed = true
            report
        } catch (e: BackupException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: VaultUnavailableException) {
            throw BackupException(
                "This phone cannot unlock TuckCue's file key, so nothing was restored. Restart the phone and try again.", e,
            )
        } catch (e: FileTooLargeException) {
            throw BackupException("A file in the backup is larger than TuckCue accepts. Nothing was changed.", e)
        } catch (e: Exception) {
            val causes = generateSequence<Throwable>(e) { it.cause }.take(8).toList()
            // Only what the archive's own bytes caused is blamed on the passphrase or the file.
            val message = when {
                e.isOutOfSpace() -> "Not enough free storage to restore. Free some space and try again. Nothing was changed."
                causes.any { it is SourceReadException } ->
                    "The backup file could not be read. Make sure it is still available and try again. Nothing was changed."
                causes.any { it is DamagedBackupException || it is ZipException || it is EOFException } ->
                    "Wrong passphrase or damaged backup. Nothing was changed."
                else -> "Restore did not finish (${e.javaClass.simpleName}). Nothing was changed. Try again, and restart the phone if it keeps failing."
            }
            throw BackupException(message, e)
        } finally {
            if (!committed) staged.forEach(repository.attachments::delete)
        }
    }

    private suspend fun apply(plain: InputStream, staged: MutableList<String>): RestoreReport {
        val zip = ZipInputStream(plain)
        if (zip.nextEntry?.name != MANIFEST) throw BackupException("Backup has no version entry.")
        val version = zip.decode(Int.serializer())
        if (version != VERSION) throw BackupException("Backup version $version is not supported.")

        var added = 0
        var present = 0
        val ids = mutableMapOf<Long, Long>()
        var entry = zip.nextEntry
        while (entry != null && entry.name.startsWith(ITEM)) {
            var item = zip.decode(Item.serializer())
            val exists = repository.items.byUuid(item.uuid) != null
            item.attachment?.let { name ->
                if (zip.nextEntry?.name != FILES + name) throw BackupException("Backup is missing files.")
                if (!exists) {
                    val stored = repository.attachments.write(zip)
                    staged += stored.name
                    if (stored.sha256 != item.sha256) throw BackupException("A file in the backup is damaged.")
                    item = item.copy(attachment = stored.name)
                }
            }
            if (exists) {
                present++
            } else {
                ids[item.id] = repository.insert(item.copy(id = 0, analyzedRevision = 0)).id
                added++
            }
            entry = zip.nextEntry
        }
        if (entry?.name != REMINDERS) throw BackupException("Backup is incomplete.")
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        for (reminder in zip.decode(ListSerializer(Reminder.serializer()))) {
            val itemId = ids[reminder.itemId] ?: continue
            // Recomputed here, in this phone's zone: the stored instant was right only where it was made.
            repository.reminders.insert(Schedule.restored(reminder, now, zone).copy(id = 0, itemId = itemId))
        }
        // The ZIP reader stops early; draining verifies the final segment and detects truncation.
        val sink = ByteArray(8192)
        while (plain.read(sink) != -1) Unit
        return RestoreReport(added, present)
    }

    /** Restore reads each record whole and refuses larger ones, so export must not write them. */
    private fun ZipOutputStream.entry(name: String, json: String, tooLarge: String) {
        val bytes = json.toByteArray()
        if (bytes.size > MAX_RECORD_BYTES) throw BackupException(tooLarge)
        putNextEntry(ZipEntry(name))
        write(bytes)
        closeEntry()
    }

    private fun <T> InputStream.decode(serializer: KSerializer<T>): T {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            if (out.size() + count > MAX_RECORD_BYTES) throw BackupException("A backup record is too large.")
            out.write(buffer, 0, count)
        }
        return try {
            Json.decodeFromString(serializer, out.toByteArray().decodeToString())
        } catch (e: IllegalArgumentException) {
            // SerializationException is one: the record is not what this version writes.
            throw DamagedBackupException(e)
        }
    }

    private fun header(salt: ByteArray, rounds: Int): ByteArray = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).apply {
            write(MAGIC)
            write(salt)
            writeInt(rounds)
        }
    }.toByteArray()

    private fun key(passphrase: CharArray, salt: ByteArray, rounds: Int): ByteArray {
        val spec = PBEKeySpec(passphrase, salt, rounds, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    companion object {
        const val MIN_PASSPHRASE = 10
        private const val VERSION = 1
        private const val MANIFEST = "version.json"
        private const val ITEM = "item/"
        private const val FILES = "files/"
        private const val REMINDERS = "reminders.json"
        internal const val MAX_RECORD_BYTES = 20 shl 20
        private val MAGIC = "TCBK1".toByteArray()
        private val HEADER_BYTES = MAGIC.size + 16 + 4
    }
}

/** Reading the backup file itself failed: the provider or storage, not the archive's contents. */
private class SourceReadException(cause: IOException) : IOException(cause)

/** The archive's bytes failed authentication or do not form a valid backup. */
private class DamagedBackupException(cause: Exception) : IOException(cause)

/** Marks failures of the backup file's own reads, so they are not taken for a damaged archive. */
private class SourceStream(input: InputStream) : FilterInputStream(input) {
    override fun read(): Int = source { super.read() }
    override fun read(b: ByteArray, off: Int, len: Int): Int = source { super.read(b, off, len) }
    override fun skip(n: Long): Long = source { super.skip(n) }
    override fun available(): Int = source { super.available() }

    private inline fun <T> source(block: () -> T): T = try {
        block()
    } catch (e: SourceReadException) {
        throw e
    } catch (e: IOException) {
        throw SourceReadException(e)
    }
}

/** Any other failure of the decrypting stream means the ciphertext did not authenticate or ended early. */
private class DecryptedStream(input: InputStream) : FilterInputStream(input) {
    override fun read(): Int = checked { super.read() }
    override fun read(b: ByteArray, off: Int, len: Int): Int = checked { super.read(b, off, len) }
    override fun skip(n: Long): Long = checked { super.skip(n) }

    private inline fun <T> checked(block: () -> T): T = try {
        block()
    } catch (e: SourceReadException) {
        throw e
    } catch (e: IOException) {
        throw DamagedBackupException(e)
    }
}
