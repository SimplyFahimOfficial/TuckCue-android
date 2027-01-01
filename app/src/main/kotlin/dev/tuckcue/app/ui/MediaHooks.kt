package dev.tuckcue.app.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.App
import dev.tuckcue.app.analysis.AiQueue
import dev.tuckcue.app.analysis.MediaQueue
import dev.tuckcue.app.analysis.Selection
import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.extract.mediaFiles
import dev.tuckcue.app.storage.Attachment
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.MediaJob
import dev.tuckcue.app.storage.MediaTask
import kotlinx.coroutines.launch

@Composable
fun mediaViewModel(): MediaViewModel {
    val activity = LocalActivity.current as ComponentActivity
    return remember(activity) { ViewModelProvider(activity)[MediaViewModel::class.java] }
}

/** On an item: the ways into its pictures, recordings, videos and documents, and what is waiting. */
@Composable
fun MediaSection(viewModel: MainViewModel, item: Item, attachments: List<Attachment>) {
    if (item.deletedAt != null || item.captureStatus != CaptureStatus.SAVED) return
    val files = mediaFiles(item, attachments)
    if (files.isEmpty()) return
    val media = mediaViewModel()
    val ready by media.ready.collectAsStateWithLifecycle()
    if (!ready) return
    val job by remember(item.id) { media.job(item.id) }.collectAsStateWithLifecycle(null)
    val segments by remember(item.id) { media.segments(item.id) }.collectAsStateWithLifecycle(emptyList())

    SectionHeader("Open and read")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        files.forEach { file ->
            val action = when (file.kind) {
                Kind.IMAGE -> "Read or crop picture"
                Kind.AUDIO -> "Play and transcribe"
                Kind.VIDEO -> "Play video"
                else -> "Read pages"
            }
            OutlinedButton(
                onClick = {
                    media.shown = file.attachmentId
                    viewModel.open(if (file.kind == Kind.PDF) Route.pdf(item.id) else Route.media(item.id))
                },
            ) { Text(if (files.size == 1) action else "$action: ${file.name.take(30)}") }
        }
    }
    if (segments.isNotEmpty()) {
        Text("${segments.size} pieces of text read from these files are searchable.", style = MaterialTheme.typography.bodySmall)
    }
    job?.let { MediaJobPanel(it) }
}

@Composable
fun MediaJobPanel(job: MediaJob) {
    val app = LocalActivity.current!!.application as App
    val provider = ProviderId.entries.find { it.name == job.provider }?.label ?: job.provider
    Panel(onClick = null) {
        Column(Modifier.padding(Space.m)) {
            Text(
                (if (job.task == MediaTask.TRANSCRIBE) "Transcription by " else "Picture reading by ") + provider,
                style = MaterialTheme.typography.titleSmall,
            )
            Text(job.note.ifEmpty { "Queued." }, style = MaterialTheme.typography.bodySmall)
            val selection = Selection.parse(job.selection)
            val parts = selection?.ends?.size ?: 0
            if (parts > 0) {
                Text("${selection!!.done} of $parts parts transcribed.", style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator({ selection.done.toFloat() / parts }, Modifier.fillMaxWidth())
            } else if (job.nextAttemptAt != AiQueue.NEVER) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                TextButton(onClick = {
                    app.scope.launch {
                        if (app.online.media.retry(job.itemId, job.requestId)) app.online.kick()
                    }
                }) { Text(if (job.note == MediaQueue.PAUSED) "Resume" else "Retry now") }
                if (parts > 0 && job.nextAttemptAt != AiQueue.NEVER) {
                    TextButton(onClick = { app.scope.launch { app.online.media.pause(job.itemId, job.requestId) } }) { Text("Pause") }
                }
                TextButton(onClick = { app.scope.launch { app.online.media.cancel(job.itemId, job.requestId) } }) {
                    Text(if (job.nextAttemptAt == AiQueue.NEVER && job.note != MediaQueue.PAUSED) "Dismiss" else "Cancel")
                }
            }
        }
    }
}
