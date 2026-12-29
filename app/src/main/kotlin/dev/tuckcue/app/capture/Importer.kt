package dev.tuckcue.app.capture

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dev.tuckcue.app.analysis.AnalysisPipeline
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.FileTooLargeException
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Repository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.InputStream

data class Saved(val item: Item, val duplicate: Boolean = false)

/** An incoming URI whose stream was opened while the permission grant was certainly alive. */
class OpenedSource(
    val name: String,
    val mime: String?,
    val declaredSize: Long?,
    val stream: InputStream?,
    val error: String?,
)

/** Saves originals durably first, then queues analysis. */
class Importer(
    private val context: Context,
    private val repository: Repository,
    private val analyze: (Long) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun saveText(text: String, subject: String? = null, kind: Kind? = null): Saved = withContext(Dispatchers.IO) {
        val url = SharedText.urls(text).firstOrNull()
        val actualKind = kind ?: if (url != null) Kind.URL else Kind.TEXT
        val body = text.trim()
        duplicateText(actualKind, body, url)?.let { return@withContext Saved(it, duplicate = true) }
        val item = repository.insert(
            Item(
                kind = actualKind,
                title = SharedText.title(body, subject),
                body = body,
                sourceUrl = url,
                createdAt = now(),
            ),
        )
        analyze(item.id)
        Saved(item)
    }

    private suspend fun duplicateText(kind: Kind, body: String, url: String?): Item? {
        repository.items.sameText(kind, body)?.let { return it }
        // A bare link shared again with different tracking parameters is the same bookmark.
        if (kind != Kind.URL || url == null || body != url) return null
        val wanted = SharedText.comparisonUrl(url)
        return repository.items.all().find {
            it.kind == Kind.URL && it.captureStatus == CaptureStatus.SAVED && it.body == it.sourceUrl &&
                SharedText.comparisonUrl(it.body) == wanted
        }
    }

    /** Call while the sharing activity is alive; an open descriptor outlives the URI grant. */
    suspend fun open(uris: List<Uri>, fallbackMime: String? = null): List<OpenedSource> = withContext(Dispatchers.IO) {
        uris.map { uri ->
            var name = "Shared file"
            var size: Long? = null
            var mime: String? = fallbackMime
            try {
                mime = context.contentResolver.getType(uri) ?: fallbackMime
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (nameColumn >= 0) cursor.getString(nameColumn)?.let { name = it.take(200) }
                            if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn)
                        }
                    }
                val stream = context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException()
                OpenedSource(name, mime, size, stream, null)
            } catch (e: Exception) {
                OpenedSource(name, mime, size, null, reason(e))
            }
        }
    }

    suspend fun saveFile(source: OpenedSource, caption: String? = null): Saved = withContext(Dispatchers.IO) {
        val kind = kindFor(source.mime, source.name)
        var item = repository.insert(
            Item(
                kind = kind,
                title = source.name.takeIf { it != "Shared file" } ?: AnalysisPipeline.placeholderTitle(kind),
                body = caption?.trim().orEmpty(),
                sourceUrl = caption?.let { SharedText.urls(it).firstOrNull() },
                mime = source.mime,
                captureStatus = CaptureStatus.COPYING,
                createdAt = now(),
            ),
        )
        suspend fun fail(reason: String): Saved {
            item = item.copy(captureStatus = CaptureStatus.FAILED, analysisStatus = AnalysisStatus.UNSUPPORTED, analysisNote = reason)
            repository.update(item)
            return Saved(item)
        }
        val stream = source.stream ?: return@withContext fail(source.error ?: "Could not open the file.")
        try {
            stream.use { input ->
                val declared = source.declaredSize
                if (declared != null && declared > context.filesDir.usableSpace - SPARE_BYTES) {
                    return@withContext fail("Not enough free storage.")
                }
                val stored = repository.attachments.write(input)
                val existing = repository.items.bySha(stored.sha256, item.id)
                if (existing != null) {
                    repository.attachments.delete(stored.name)
                    repository.delete(item.id)
                    // The file is already here, but a new note that came with it is not thrown away.
                    val note = item.body
                    val kept = if (note.isEmpty() || note in existing.body) {
                        existing
                    } else {
                        repository.edit(existing.id, now()) {
                            it.copy(body = listOf(it.body, note).filter(String::isNotEmpty).joinToString("\n\n"))
                        }?.also { analyze(it.id) } ?: existing
                    }
                    return@withContext Saved(kept, duplicate = true)
                }
                item = item.copy(
                    attachment = stored.name,
                    sizeBytes = stored.size,
                    sha256 = stored.sha256,
                    captureStatus = CaptureStatus.SAVED,
                )
                repository.update(item)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            withContext(NonCancellable) { fail("Copy was interrupted. Share it again.") }
            throw e
        } catch (e: Exception) {
            return@withContext fail(reason(e))
        }
        analyze(item.id)
        Saved(item)
    }

    /** Rows still COPYING from an earlier process can never finish: their grants and streams are gone. */
    suspend fun failInterrupted(processStart: Long) = withContext(Dispatchers.IO) {
        repository.items.interrupted(processStart).forEach {
            repository.update(
                it.copy(
                    captureStatus = CaptureStatus.FAILED,
                    analysisStatus = AnalysisStatus.UNSUPPORTED,
                    analysisNote = "Copy was interrupted. Share it again.",
                ),
            )
        }
    }

    private fun reason(e: Exception) = when (e) {
        is SecurityException -> "Access to the file was denied or has expired. Share it again."
        is FileNotFoundException -> "The file is no longer available."
        is FileTooLargeException -> e.message!!
        // Exception messages can contain paths or provider data, so only the type is kept.
        else -> "Copy failed (${e.javaClass.simpleName}). Share it again."
    }

    companion object {
        private const val SPARE_BYTES = 50L shl 20

        fun kindFor(mime: String?, name: String): Kind = when {
            mime?.startsWith("image/") == true -> Kind.IMAGE
            mime?.startsWith("audio/") == true -> Kind.AUDIO
            mime?.startsWith("video/") == true -> Kind.VIDEO
            mime == "application/pdf" || name.endsWith(".pdf", ignoreCase = true) -> Kind.PDF
            else -> Kind.FILE
        }
    }
}
