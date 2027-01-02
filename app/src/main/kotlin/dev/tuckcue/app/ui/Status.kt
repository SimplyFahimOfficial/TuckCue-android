package dev.tuckcue.app.ui

import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Listed
import dev.tuckcue.app.storage.Kind
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private val dateTime = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)

fun format(millis: Long) = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).format(dateTime)

private fun kindLabel(kind: Kind) = when (kind) {
    Kind.NOTE -> "Note"
    Kind.TASK -> "Task"
    Kind.URL -> "Link"
    Kind.TEXT -> "Text"
    Kind.IMAGE -> "Image"
    Kind.AUDIO -> "Audio"
    Kind.VIDEO -> "Video"
    Kind.PDF -> "PDF"
    Kind.FILE -> "File"
}

fun readingLabel(status: AnalysisStatus) = when (status) {
    // Nothing sets the last two; old rows and backups may still name them. A waiting AI request has its own panel.
    AnalysisStatus.PENDING, AnalysisStatus.AWAITING_CONSENT, AnalysisStatus.QUEUED -> "saved, waiting to read"
    AnalysisStatus.RUNNING -> "saved, reading…"
    AnalysisStatus.LOCAL_COMPLETE -> "ready"
    AnalysisStatus.PARTIAL -> "partly read"
    AnalysisStatus.AI_COMPLETE -> "ready, with AI results"
    AnalysisStatus.UNSUPPORTED -> "saved, cannot be read"
    AnalysisStatus.FAILED -> "could not be read"
}

fun statusLine(item: Listed): String {
    val state = when {
        item.captureStatus == CaptureStatus.COPYING -> "copying…"
        item.captureStatus == CaptureStatus.FAILED -> "not saved: ${item.analysisNote}"
        item.kind == Kind.URL && item.analysisStatus == AnalysisStatus.LOCAL_COMPLETE -> linkStateLabel(item.linkState)
        else -> readingLabel(item.analysisStatus)
    }
    return "${kindLabel(item.kind)} · $state"
}

