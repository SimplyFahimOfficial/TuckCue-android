package dev.tuckcue.app.ui

import android.graphics.BitmapFactory
import android.text.format.Formatter
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.analysis.AudioParts
import dev.tuckcue.app.analysis.MediaModels
import dev.tuckcue.app.analysis.MediaPreview
import dev.tuckcue.app.analysis.Part
import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.extract.MediaProblem
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.storage.MediaTask

/** Exactly what would be sent, to whom, before anything is. */
@Composable
fun SendMediaScreen(viewModel: MainViewModel, online: OnlineViewModel, id: Long) {
    TopBar("Review what is sent", onBack = viewModel::back)
    val ready by online.ready.collectAsStateWithLifecycle()
    if (!ready) return Loading()
    val media = mediaViewModel()
    val selection = media.sending
        ?: return EmptyState(dev.tuckcue.app.R.drawable.ic_file, "Nothing chosen", "Go back and choose what to send again.")
    val version by online.settingsVersion.collectAsStateWithLifecycle()
    val item by remember(id) { online.item(id) }.collectAsStateWithLifecycle(null)
    val prepared by produceState<Result<MediaPreview>?>(null, id, selection, version, item?.revision, item?.privacy) {
        value = null
        // Not before the item has loaded, so the file is not prepared twice.
        if (item != null) value = runCatching { online.online.media.preview(id, selection) }
    }
    val result = prepared ?: return Loading()
    val preview = result.getOrNull()
    val settings = online.online.settings
    val mode = remember(version) { settings.mode }
    if (preview == null) {
        val why = (result.exceptionOrNull() as? MediaProblem)?.message ?: "This could not be prepared."
        Page {
            item {
                Text(why, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { viewModel.open(Route.INTELLIGENCE) }) { Text("Intelligence settings") }
            }
        }
        return
    }
    val hasKey = hasKey(online, preview.provider, version)
    // A new preview has to be confirmed again.
    var reviewed by rememberSaveable(preview.payload.hash) { mutableStateOf(false) }
    val size = Formatter.formatShortFileSize(LocalContext.current, preview.payload.size)
    val picture = remember(preview.payload.hash) {
        if (preview.task == MediaTask.VISION) BitmapFactory.decodeByteArray(preview.payload.bytes, 0, preview.payload.bytes.size) else null
    }

    Page {
        item {
            Text(
                "To ${preview.provider.label}, model ${preview.model.substringAfterLast('/')}",
                style = MaterialTheme.typography.titleSmall,
            )
            if (preview.task == MediaTask.VISION) {
                val what = when {
                    preview.selection.part == Part.FRAME -> "One frame at ${clock(preview.selection.atMs ?: 0)} of the video"
                    preview.selection.region != null -> "The selected area of the picture"
                    else -> "The whole picture"
                }
                Text("$what, as a ${preview.payload.width}×${preview.payload.height} JPEG, $size. Nothing else of the file is sent.")
                picture?.let {
                    Image(
                        it.asImageBitmap(), "The picture that will be sent",
                        Modifier.fillMaxWidth().heightIn(max = 420.dp), contentScale = ContentScale.Fit,
                    )
                }
                Text(
                    "At most about ${MediaModels.visionNeurons(1_800, MediaModels.VISION_OUTPUT_TOKENS.toLong())} of the " +
                        "10,000 free daily neurons. This is an estimate.",
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                Text(preview.file.name, style = MaterialTheme.typography.bodyLarge)
                // So the owner can hear what would be sent.
                PlayerControls(rememberPlayback(preview.file), preview.file.name, video = false)
                val sound = if (preview.selection.part == Part.TRACK) "Only the sound of the video" else "The whole recording"
                val ends = preview.payload.ends
                if (ends.isEmpty()) {
                    Text("$sound: ${clock(preview.payload.durationMs)}, $size. The file name is not sent.")
                } else {
                    Text(
                        "$sound, ${clock(ends.last())} long, is sent in ${preview.parts} parts: ${preview.parts} separate " +
                            "requests, $size and about ${(preview.billedSeconds + 59) / 60} minutes of audio in all. Each part " +
                            "repeats ${AudioParts.OVERLAP_MS / 1000} seconds of the one before. The file name is not sent.",
                    )
                    Text(
                        "Sending approves exactly these parts. They go one at a time, and you can pause or cancel; " +
                            "what is already transcribed is kept.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (preview.billedSeconds > preview.secondsLeft) {
                        Text(
                            "Today's audio budget has ${preview.secondsLeft / 60} minutes left. The remaining parts wait for " +
                                "the following days.",
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                if (preview.payload.tagged) Text("Tags stored inside the file, such as title or place, are sent too.")
                Text(
                    "Counts ${preview.billedSeconds} seconds against the daily budget of ${settings.audioMinutes} minutes " +
                        "(${preview.secondsLeft / 60} left today) and ${preview.parts} of " +
                        "${settings.requestBudget(preview.provider)} daily requests." +
                        if (preview.provider == ProviderId.CLOUDFLARE) {
                            " About ${MediaModels.audioNeurons(preview.billedSeconds)} of the 10,000 free daily neurons."
                        } else {
                            ""
                        },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        item {
            Text(
                "The provider processes this to answer. It is encrypted on the way, not end to end. " +
                    "Anything visible or audible in it is sent: nothing is removed automatically.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (preview.private) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(reviewed, role = Role.Checkbox) { reviewed = it },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.s),
                ) {
                    Checkbox(reviewed, null)
                    Text("This item is private. I have checked exactly what is shown and want to send it.", Modifier.weight(1f))
                }
            }
            if (mode != NetworkMode.CLOUD || hasKey == false) {
                Text(
                    if (mode != NetworkMode.CLOUD) "Protected cloud is off." else "No key is saved for ${preview.provider.label}.",
                    color = MaterialTheme.colorScheme.error,
                )
                TextButton(onClick = { viewModel.open(Route.INTELLIGENCE) }) { Text("Intelligence settings") }
            }
            Button(
                enabled = mode == NetworkMode.CLOUD && hasKey == true && (!preview.private || reviewed),
                onClick = {
                    val hash = preview.payload.hash
                    val confirmed = reviewed
                    online.act {
                        val refused = this.media.approve(id, selection, hash, confirmed)
                        if (refused == null) {
                            kick()
                            viewModel.back()
                            "Queued for ${preview.provider.label}."
                        } else {
                            refused
                        }
                    }
                },
            ) {
                Text("Send " + (if (preview.parts > 1) "${preview.parts} parts " else "") + "to ${preview.provider.label}")
            }
        }
    }
}
