package dev.tuckcue.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.tuckcue.app.App
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.MergePreview

/** What merging [group] would combine and lose, shown before the owner agrees: a merge cannot be undone. */
@Composable
fun MergeDialog(group: List<Item>, onDismiss: () -> Unit, onMerge: () -> Unit) {
    val repository = (LocalContext.current.applicationContext as App).repository
    val ids = group.map { it.id }
    val preview by produceState<MergePreview?>(null, ids) {
        value = runCatching { repository.previewMerge(ids, System.currentTimeMillis()) }
            .getOrElse { MergePreview(refusal = "The preview could not be made. Close this and try again.") }
    }
    val shown = preview
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Merge ${group.size} items?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                when {
                    shown == null -> Loading()
                    shown.refusal != null -> Text("They cannot be merged. ${shown.refusal}")
                    else -> {
                        Text("“${group.first().title}” is kept. This cannot be undone.")
                        Text("Combined", style = MaterialTheme.typography.titleSmall)
                        if (shown.combined.isEmpty()) Text("The kept item gains nothing from the others.")
                        shown.combined.forEach { Text("• $it") }
                        Text("Lost", style = MaterialTheme.typography.titleSmall)
                        shown.lost.forEach { Text("• $it") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = shown != null && shown.refusal == null, onClick = { onDismiss(); onMerge() }) { Text("Merge") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
