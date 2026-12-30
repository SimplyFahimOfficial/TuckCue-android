package dev.tuckcue.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.tuckcue.app.R
import dev.tuckcue.app.storage.EditDraft
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

private fun TextFieldState.apply(change: Markdown.Change) = edit {
    replace(change.from, change.to, change.text)
    selection = TextRange(change.selectionStart.coerceAtMost(length), change.selectionEnd.coerceAtMost(length))
}

@Composable
fun ColumnScope.EditorScreen(viewModel: MainViewModel, id: Long, pickers: Pickers) {
    LaunchedEffect(id) { viewModel.startEditing(id) }
    val state = viewModel.editor?.takeIf { it.itemId == id }
    if (state == null) {
        TopBar("Edit", onBack = viewModel::back)
        Loading()
        return
    }
    key(id) { Editor(viewModel, state, pickers) }
}

@Composable
private fun ColumnScope.Editor(viewModel: MainViewModel, state: EditorState, pickers: Pickers) {
    val title = rememberTextFieldState(state.title)
    val body = rememberTextFieldState(state.body)
    val isNew = state.itemId == EditDraft.NEW_NOTE
    fun keep() = viewModel.keepDraft(title.text.toString(), body.text.toString())
    fun finish() = viewModel.finishEditing(title.text.toString(), body.text.toString())

    // Autosave: the draft follows typing, and is flushed when the app leaves the screen.
    LaunchedEffect(Unit) {
        snapshotFlow { title.text.toString() to body.text.toString() }.collectLatest {
            delay(400)
            if (it.first != viewModel.editor?.title || it.second != viewModel.editor?.body) keep()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { keep() }
    // Navigating away by another route, such as the rail or a notification, keeps the last keystrokes.
    DisposableEffect(Unit) { onDispose { keep() } }
    BackHandler(onBack = ::finish)

    TopBar(if (isNew) "New note" else "Edit", onBack = ::finish) {
        TextButton(onClick = ::finish) { Text("Done") }
    }
    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = Space.contentWidth).fillMaxSize().padding(horizontal = Space.m)) {
            Text(
                if (state.recovered) "Recovered unsaved changes." else "Changes are kept as you type.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(title, label = { Text("Title") }, lineLimits = TextFieldLineLimits.SingleLine, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(body, label = { Text("Text") }, modifier = Modifier.fillMaxWidth().weight(1f))
        }
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        fun prefix(marker: String) = body.apply(Markdown.prefixLine(body.text.toString(), body.selection.start, marker))
        fun wrap(mark: String) = body.apply(Markdown.wrap(body.text.toString(), body.selection.min, body.selection.max, mark))
        ActionIcon(R.drawable.ic_undo, "Undo", body.undoState.canUndo) { body.undoState.undo() }
        ActionIcon(R.drawable.ic_redo, "Redo", body.undoState.canRedo) { body.undoState.redo() }
        ActionIcon(R.drawable.ic_heading, "Heading") { prefix("## ") }
        ActionIcon(R.drawable.ic_bold, "Bold") { wrap("**") }
        ActionIcon(R.drawable.ic_italic, "Italic") { wrap("_") }
        ActionIcon(R.drawable.ic_list, "Bulleted list") { prefix("- ") }
        ActionIcon(R.drawable.ic_checklist, "Checklist") { prefix("- [ ] ") }
        ActionIcon(R.drawable.ic_attach, "Add files", !isNew || title.text.isNotBlank() || body.text.isNotBlank()) {
            if (isNew) {
                viewModel.saveNewNoteForAttachments(title.text.toString(), body.text.toString(), pickers.attach)
            } else {
                keep()
                pickers.attach(state.itemId)
            }
        }
    }

    viewModel.conflict?.let { current ->
        ChoiceDialog("This item changed while you were editing", onDismiss = {}) {
            Text("Saved now: " + current.body.take(300).ifEmpty { current.title })
            Text("Yours: " + body.text.toString().take(300).ifEmpty { title.text.toString() })
            TextButton(onClick = { viewModel.resolveConflict(MainViewModel.Resolution.MINE) }) { Text("Keep mine") }
            TextButton(onClick = { viewModel.resolveConflict(MainViewModel.Resolution.SAVED) }) { Text("Keep the saved version") }
            TextButton(onClick = { viewModel.resolveConflict(MainViewModel.Resolution.BOTH) }) { Text("Keep both") }
        }
    }
}
