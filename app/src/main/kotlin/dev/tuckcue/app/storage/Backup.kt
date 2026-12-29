package dev.tuckcue.app.storage

import androidx.room3.withWriteTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class BackupException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class RestoreReport(val added: Int, val alreadyPresent: Int)

@Serializable
private data class BackupData(val version: Int, val items: List<Item>, val reminders: List<Reminder>)

/**
 * Portable archive: header, then a Tink streaming-AEAD ciphertext of a ZIP. The key comes from the
 * passphrase (PBKDF2-HMAC-SHA256), never from the phone's Keystore. The header is authenticated.
 */
class Backup(private val repository: Repository, private val iterations: Int = 600_000) {

    suspend fun export(output: OutputStream, passphrase: CharArray) = withContext(Dispatchers.IO) {
        if (passphrase.size < MIN_PASSPHRASE) throw BackupException("Use at least $MIN_PASSPHRASE characters.")
        val (items, reminders) = repository.db.withWriteTransaction {
            val saved = repository.items.all().filter { it.captureStatus == CaptureStatus.SAVED }
            val ids = saved.map { it.id }.toSet()
            saved to repository.reminders.all().filter { it.itemId in ids }
        }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val header = header(salt, iterations)
        output.write(header)
        ZipOutputStream(streamingAead(key(passphrase, salt, iterations)).newEncryptingStream(output, header)).use { zip ->
            zip.putNextEntry(ZipEntry(DATA))
            zip.write(Json.encodeToString(BackupData.serializer(), BackupData(VERSION, items, reminders)).toByteArray())
            zip.closeEntry()
            for (name in items.mapNotNull { it.attachment }.distinct()) {
                zip.putNextEntry(ZipEntry(FILES + name))
                repository.attachments.read(name).use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    /**
     * Files are re-encrypted into a staging set while the archive is authenticated; rows are committed
     * in one transaction only after the last byte verifies. Existing items are never overwritten.
     */
    suspend fun restore(input: InputStream, passphrase: CharArray): RestoreReport = withContext(Dispatchers.IO) {
        val staged = mutableMapOf<String, StoredFile>()
        var committed = false
        try {
            val data = read(input, passphrase, staged)
            val report = commit(data, staged)
            committed = true
            report
        } catch (e: BackupException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw BackupException("Wrong passphrase or damaged backup. Nothing was changed.", e)
        } finally {
            if (!committed) staged.values.forEach { repository.attachments.delete(it.name) }
        }
    }

    private fun read(input: InputStream, passphrase: CharArray, staged: MutableMap<String, StoredFile>): BackupData {
        val header = ByteArray(HEADER_BYTES)
        DataInputStream(input).readFully(header)
        val view = DataInputStream(header.inputStream())
        val magic = ByteArray(MAGIC.size).also(view::readFully)
        if (!magic.contentEquals(MAGIC)) throw BackupException("This is not a TuckCue backup.")
        val salt = ByteArray(16).also(view::readFully)
        val rounds = view.readInt()
        // Bounded so a crafted file cannot stall the app.
        if (rounds !in 1..5_000_000) throw BackupException("Unsupported backup settings.")
        val plain = streamingAead(key(passphrase, salt, rounds)).newDecryptingStream(input, header)

        val zip = ZipInputStream(plain)
        if (zip.nextEntry?.name != DATA) throw BackupException("Backup has no data index.")
        val json = zip.readAtMost(MAX_DATA_BYTES).decodeToString()
        val data = Json.decodeFromString(BackupData.serializer(), json)
        if (data.version != VERSION) throw BackupException("Backup version ${data.version} is not supported.")

        val expected = data.items.mapNotNull { item -> item.attachment?.let { it to item } }.toMap()
        while (true) {
            val entry = zip.nextEntry ?: break
            val item = expected[entry.name.removePrefix(FILES)] ?: throw BackupException("Backup has an unexpected file.")
            val stored = repository.attachments.write(zip)
            staged[item.attachment!!] = stored
            if (stored.sha256 != item.sha256) throw BackupException("A file in the backup is damaged.")
        }
        // The ZIP reader stops early; draining verifies the final segment and detects truncation.
        val sink = ByteArray(8192)
        while (plain.read(sink) != -1) Unit
        if (!staged.keys.containsAll(expected.keys)) throw BackupException("Backup is missing files.")
        return data
    }

    private suspend fun commit(data: BackupData, staged: MutableMap<String, StoredFile>): RestoreReport {
        var added = 0
        var present = 0
        val unused = mutableListOf<String>()
        repository.db.withWriteTransaction {
            val ids = mutableMapOf<Long, Long>()
            for (item in data.items) {
                val existing = repository.items.byUuid(item.uuid)
                if (existing != null) {
                    present++
                    item.attachment?.let { old -> staged[old]?.let { unused += it.name } }
                    continue
                }
                val copy = item.copy(id = 0, attachment = item.attachment?.let { staged.getValue(it).name }, analyzedRevision = 0)
                ids[item.id] = repository.insert(copy).id
                added++
            }
            for (reminder in data.reminders) {
                val itemId = ids[reminder.itemId] ?: continue
                // A one-off reminder that is already past must not ring again after a restore.
                val past = reminder.recurrence == Recurrence.NONE && reminder.state == ReminderState.SCHEDULED &&
                    (reminder.snoozedUntil ?: reminder.nextAt) <= System.currentTimeMillis()
                val state = if (past) ReminderState.FIRED else reminder.state
                repository.reminders.insert(reminder.copy(id = 0, itemId = itemId, state = state))
            }
        }
        unused.forEach(repository.attachments::delete)
        return RestoreReport(added, present)
    }

    private fun InputStream.readAtMost(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count < 0) return out.toByteArray()
            if (out.size() + count > limit) throw BackupException("Backup index is too large.")
            out.write(buffer, 0, count)
        }
    }

    private fun header(salt: ByteArray, rounds: Int): ByteArray = java.io.ByteArrayOutputStream().also { bytes ->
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
        private const val DATA = "data.json"
        private const val FILES = "files/"
        private const val MAX_DATA_BYTES = 100 shl 20
        private val MAGIC = "TCBK1".toByteArray()
        private val HEADER_BYTES = MAGIC.size + 16 + 4
    }
}
