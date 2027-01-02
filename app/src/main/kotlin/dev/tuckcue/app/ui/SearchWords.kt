package dev.tuckcue.app.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.R
import dev.tuckcue.app.search.QueryPlan

/** The owner's own synonyms, which Library search and Ask also look for. */
@Composable
fun SearchWords(viewModel: MainViewModel) {
    var open by rememberSaveable { mutableStateOf(false) }
    ActionRow("Your search words") { open = true }
    if (!open) return
    val aliases by viewModel.aliases.collectAsStateWithLifecycle()
    var word by rememberSaveable { mutableStateOf("") }
    var others by rememberSaveable { mutableStateOf("") }
    ChoiceDialog("Your search words", onDismiss = { open = false }) {
        Text(
            "Searching for the word also finds the others. Quoted words are searched only as typed.",
            style = MaterialTheme.typography.bodySmall,
        )
        aliases.forEach { alias ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${alias.word} = ${alias.others}", Modifier.weight(1f))
                ActionIcon(R.drawable.ic_delete, "Remove ${alias.word}") { viewModel.removeAlias(alias.word) }
            }
        }
        OutlinedTextField(word, { word = it.take(60) }, Modifier.fillMaxWidth(), label = { Text("Word") }, singleLine = true)
        OutlinedTextField(
            others, { others = it.take(500) }, Modifier.fillMaxWidth(), label = { Text("Also find (separate with commas)") },
        )
        val alias = QueryPlan.alias(word, others)
        TextButton(
            enabled = alias != null,
            onClick = {
                alias?.let(viewModel::saveAlias)
                word = ""
                others = ""
            },
        ) { Text("Add") }
    }
}
