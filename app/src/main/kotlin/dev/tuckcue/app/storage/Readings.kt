package dev.tuckcue.app.storage

import androidx.room3.withWriteTransaction
import dev.tuckcue.app.extract.ContentExtractor

/** What was read from recordings, pictures and pages, and how it reaches search, facts and AI analysis. */

/** The transcript of one file as running text. Empty if there is none. */
suspend fun Repository.transcript(itemId: Long, attachmentId: Long): String = knowledge.segments(itemId)
    .filter { it.kind == SegmentKind.TRANSCRIPT && it.attachmentId == attachmentId }
    .sortedWith(compareBy({ it.startMs }, { it.id }))
    .joinToString("\n") { it.text }
    .take(ContentExtractor.MAX_TEXT)

/**
 * Makes the transcript the file's extracted text, so search, local facts and the reviewed text analysis
 * work on it. [note] says what is missing from a partial one.
 */
suspend fun Repository.syncTranscript(itemId: Long, attachmentId: Long, note: String = "") = withdrawing {
    val text = transcript(itemId, attachmentId)
    val status = if (note.isEmpty()) AnalysisStatus.LOCAL_COMPLETE else AnalysisStatus.PARTIAL
    val before = if (attachmentId != 0L) library.attachment(attachmentId)?.extractedText else items.get(itemId)?.extractedText
    // Words already approved for sending, or quoted in a result, may just have been removed.
    if (!before.isNullOrBlank() && before != text) dropStaleAnalysis(itemId)
    if (attachmentId != 0L) {
        if (library.attachment(attachmentId)?.itemId == itemId) setAttachmentText(attachmentId, text, status, note)
    } else {
        modify(itemId) {
            if (it.captureStatus != CaptureStatus.SAVED) {
                it
            } else {
                it.copy(
                    extractedText = text, analysisStatus = status, analysisNote = note,
                    // Read completely, so an edit of the title or notes does not read the file again.
                    analyzedRevision = it.revision, extractorVersion = 1,
                )
            }
        }
        refreshFacts(itemId)
    }
    // Segments are searched too, also when the text did not change.
    refreshIndex(itemId)
}

/** Adds [segment], replacing an uncorrected reading of the same place. False if the item is gone. */
suspend fun Repository.putReading(segment: ContentSegment): Boolean = db.withWriteTransaction {
    if (items.get(segment.itemId) == null) return@withWriteTransaction false
    // The file may have been removed while it was being read.
    if (segment.attachmentId != 0L && library.attachment(segment.attachmentId)?.itemId != segment.itemId) {
        return@withWriteTransaction false
    }
    val samePlace = knowledge.segments(segment.itemId).filter {
        it.kind == segment.kind && it.attachmentId == segment.attachmentId &&
            it.page == segment.page && it.startMs == segment.startMs && it.region == segment.region
    }
    // The owner's correction stands; reading the place again would bring the wrong words back beside it.
    if (samePlace.any { it.edited }) return@withWriteTransaction true
    samePlace.forEach { knowledge.dropSegment(it.id) }
    knowledge.insert(segment)
    refreshIndex(segment.itemId)
    true
}

private val CANDIDATE = Regex("Possible (film|product|place|recipe): (.+?)(?: \\(confidence \\d+%\\))?")

/** What an AI reading of a picture suggests it is, and its name, from a line written for that suggestion. */
fun candidateOf(line: String): Pair<EntryType, String>? {
    val (type, name) = CANDIDATE.matchEntire(line)?.destructured ?: return null
    val entry = when (type) {
        "film" -> EntryType.MOVIE
        "product" -> EntryType.PRODUCT
        "place" -> EntryType.PLACE
        else -> EntryType.RECIPE
    }
    return entry to name
}

/** The owner's correction. It is kept when the file is read again. */
suspend fun Repository.editSegment(id: Long, text: String) = withdrawing {
    val segment = knowledge.segment(id) ?: return@withdrawing
    val corrected = text.trim().take(20_000)
    if (corrected.isEmpty() || corrected == segment.text) return@withdrawing
    knowledge.update(segment.copy(text = corrected, edited = true, uncertain = false))
    changed(segment)
}

suspend fun Repository.deleteSegment(id: Long) = withdrawing {
    val segment = knowledge.segment(id) ?: return@withdrawing
    knowledge.dropSegment(id)
    changed(segment)
}

private suspend fun Repository.changed(segment: ContentSegment) {
    if (segment.kind != SegmentKind.TRANSCRIPT) {
        refreshIndex(segment.itemId)
        return
    }
    val note = if (segment.attachmentId == 0L) items.get(segment.itemId)?.analysisNote
    else library.attachment(segment.attachmentId)?.note
    syncTranscript(segment.itemId, segment.attachmentId, note.orEmpty())
}
