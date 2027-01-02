package dev.tuckcue.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics

/** Shown once after a fresh install. It asks for no permission and changes no setting. */
@Composable
fun WelcomeScreen(viewModel: MainViewModel, pickers: Pickers) {
    fun leave(next: () -> Unit) {
        viewModel.welcomed()
        next()
    }
    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = Space.contentWidth).fillMaxWidth().verticalScroll(rememberScrollState()).padding(Space.l),
            verticalArrangement = Arrangement.spacedBy(Space.m),
        ) {
            Text("Welcome to TuckCue", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium)
            Text("Offline to start. TuckCue makes no network requests until you choose another mode in Settings.")
            Text("Everything is kept encrypted on this phone. There is no account. Search and reminders work without a connection.")
            Text("Notes and tasks start as private. Nothing is sent to AI unless you set that up and allow it.")
            Text("Uninstalling erases the library, so export an encrypted backup from Settings now and then.")
            Button(onClick = { leave { viewModel.open(Route.edit(0)) } }, Modifier.fillMaxWidth()) { Text("Write a first note") }
            OutlinedButton(onClick = { leave { viewModel.open(Route.IMPORT) } }, Modifier.fillMaxWidth()) {
                Text("Import bookmarks or a link list")
            }
            OutlinedButton(onClick = { leave(pickers.restoreBackup) }, Modifier.fillMaxWidth()) { Text("Restore a backup") }
            TextButton(onClick = viewModel::welcomed, Modifier.align(Alignment.CenterHorizontally)) { Text("Skip") }
        }
    }
}
