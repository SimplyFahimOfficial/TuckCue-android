package dev.tuckcue.app.capture

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.App
import dev.tuckcue.app.BuildConfig
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.ui.TuckCueTheme
import dev.tuckcue.app.ui.statusLine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ShareState(
    val total: Int = 0,
    val results: List<Saved> = emptyList(),
    val done: Boolean = false,
    val private: Boolean = false,
    /** Every stream is open, so closing the sheet can no longer lose access to a file. */
    val opened: Boolean = false,
    val problem: String? = null,
)

/** Runs the import in the application scope so dismissing the sheet never cancels a copy. */
class ShareViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as App
    val state = MutableStateFlow(ShareState())
    private var started = false

    fun start(payload: SharePayload) {
        if (started) return
        started = true
        if (payload.isEmpty) {
            state.value = ShareState(done = true, problem = "There is nothing TuckCue can save from this share.")
            return
        }
        state.value = ShareState(total = maxOf(payload.uris.size, 1))
        app.scope.launch {
            try {
                app.ready.await()
                if (payload.uris.isEmpty()) {
                    add(app.importer.saveText(payload.text!!, payload.subject))
                } else {
                    // Open every stream before the first copy, while the grant is certainly alive.
                    val sources = app.importer.open(payload.uris, payload.mime)
                    state.update { it.copy(opened = true) }
                    app.importer.saveFiles(sources, payload.text ?: payload.subject, ::add)
                }
                val problems = listOfNotNull(
                    payload.rejected.takeIf { it > 0 }?.let { "$it item(s) were refused." },
                    "Only the first ${SharePayload.MAX_TEXT} characters of the text were kept.".takeIf { payload.truncated },
                )
                state.update { it.copy(done = true, problem = problems.joinToString(" ").ifEmpty { null }) }
            } catch (e: Exception) {
                state.update { it.copy(done = true, problem = "Not saved (${e.javaClass.simpleName}). Try sharing again.") }
            }
        }
    }

    private fun add(saved: Saved) = state.update { it.copy(results = it.results + saved) }

    /** Applies to duplicates too; switching off restores what each item had when this sheet opened. */
    fun setPrivate(private: Boolean) {
        state.update { it.copy(private = private) }
        change {
            state.value.results.forEach { saved ->
                app.repository.modify(saved.item.id) { it.copy(privacy = if (private) Privacy.PRIVATE else saved.item.privacy) }
            }
        }
    }

    /** Removes what this share created; earlier duplicates stay. */
    fun undo() = change {
        state.value.results.filterNot { it.duplicate }.forEach { app.repository.delete(it.item.id) }
    }

    private fun change(block: suspend () -> Unit) {
        app.scope.launch {
            try {
                block()
            } catch (e: Exception) {
                state.update { it.copy(problem = "That change failed (${e.javaClass.simpleName}).") }
            }
        }
    }
}

class ShareActivity : ComponentActivity() {
    private val viewModel: ShareViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val payload = SharePayload.from(this, intent)
        viewModel.start(payload)
        // Which fields another app supplied, for checking real shares on a device. Never logged.
        val received = "Received: ${intent.action?.substringAfterLast('.')} · ${intent.type} · " +
            "subject ${if (payload.subject == null) "no" else "yes"} · " +
            "${payload.text?.length ?: 0} characters · ${payload.uris.size} file(s)"
        // Closing the activity ends the URI grant, so it stays until every file is open.
        setFinishOnTouchOutside(false)
        setContent {
            TuckCueTheme {
                val state by viewModel.state.collectAsStateWithLifecycle()
                BackHandler(enabled = !state.opened && !state.done) {}
                Surface(shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val saved = state.results.count { it.item.captureStatus == CaptureStatus.SAVED }
                        Text(
                            when {
                                !state.done -> "Saving ${state.results.size + 1} of ${state.total}…"
                                saved == 0 -> "Not saved"
                                saved < state.results.size -> "Saved $saved of ${state.results.size}"
                                state.results.all { it.duplicate } -> "Already in TuckCue"
                                else -> "Saved to TuckCue"
                            },
                            style = MaterialTheme.typography.titleLarge,
                        )
                        state.problem?.let { Text(it) }
                        if (BuildConfig.DEBUG) Text(received, style = MaterialTheme.typography.labelSmall)
                        state.results.forEach {
                            Text(it.item.title, maxLines = 1)
                            Text(statusLine(it.item), style = MaterialTheme.typography.bodySmall)
                        }
                        if (state.done && saved > 0) {
                            Row(
                                Modifier.fillMaxWidth().toggleable(state.private, role = Role.Switch) { viewModel.setPrivate(it) },
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("Private: never send to AI")
                                Switch(checked = state.private, onCheckedChange = null)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (state.done && state.results.any { !it.duplicate }) {
                                TextButton(onClick = { viewModel.undo(); finish() }) { Text("Undo") }
                            }
                            TextButton(enabled = state.opened || state.done, onClick = { finish() }) {
                                Text(if (state.done) "Done" else "Hide")
                            }
                        }
                    }
                }
            }
        }
    }
}
