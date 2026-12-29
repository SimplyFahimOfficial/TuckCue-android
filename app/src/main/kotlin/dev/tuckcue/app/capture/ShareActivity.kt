package dev.tuckcue.app.capture

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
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
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.defaultPrivacy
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
                    for (source in sources) add(app.importer.saveFile(source, payload.text ?: payload.subject))
                }
                state.update {
                    it.copy(done = true, problem = payload.rejected.takeIf { n -> n > 0 }?.let { n -> "$n item(s) were refused." })
                }
            } catch (e: Exception) {
                state.update { it.copy(done = true, problem = "Not saved (${e.javaClass.simpleName}). Try sharing again.") }
            }
        }
    }

    private fun add(saved: Saved) = state.update { it.copy(results = it.results + saved) }

    fun setPrivate(private: Boolean) {
        state.update { it.copy(private = private) }
        app.scope.launch {
            state.value.results.filterNot { it.duplicate }.forEach { saved ->
                app.repository.modify(saved.item.id) {
                    it.copy(privacy = if (private) Privacy.PRIVATE else defaultPrivacy(it.kind))
                }
            }
        }
    }

    /** Removes what this share created; earlier duplicates stay. */
    fun undo() {
        app.scope.launch {
            state.value.results.filterNot { it.duplicate }.forEach { app.repository.delete(it.item.id) }
        }
    }
}

class ShareActivity : ComponentActivity() {
    private val viewModel: ShareViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel.start(SharePayload.from(this, intent))
        setContent {
            TuckCueTheme {
                val state by viewModel.state.collectAsStateWithLifecycle()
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
                            TextButton(onClick = { finish() }) { Text(if (state.done) "Done" else "Hide") }
                        }
                    }
                }
            }
        }
    }
}
