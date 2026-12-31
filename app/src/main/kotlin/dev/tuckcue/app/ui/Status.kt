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

fun statusLine(item: Listed): String {
    val kind = item.kind.name.lowercase().replaceFirstChar { it.uppercase() }
    val state = when {
        item.captureStatus == CaptureStatus.COPYING -> "copying…"
        item.captureStatus == CaptureStatus.FAILED -> "not saved: ${item.analysisNote}"
        item.analysisStatus == AnalysisStatus.PENDING -> "saved, waiting to read"
        item.analysisStatus == AnalysisStatus.RUNNING -> "saved, reading…"
        item.kind == Kind.URL && item.analysisStatus == AnalysisStatus.LOCAL_COMPLETE -> linkStateLabel(item.linkState)
        else -> item.analysisStatus.name.lowercase().replace('_', ' ')
    }
    return "$kind · $state"
}

