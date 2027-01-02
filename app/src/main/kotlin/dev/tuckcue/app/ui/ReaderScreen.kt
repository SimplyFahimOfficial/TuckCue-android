package dev.tuckcue.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.analysis.ResponseValidator

private class Line(val text: String, val kind: Char)

/** The saved copy of a page, readable offline. Web text is shown as plain text: nothing in it is a link or markup. */
@Composable
fun ReaderScreen(viewModel: MainViewModel, online: OnlineViewModel, id: Long) {
    TopBar("Saved page", onBack = viewModel::back)
    val source by remember(id) { online.source(id) }.collectAsStateWithLifecycle(null)
    val item by remember(id) { online.item(id) }.collectAsStateWithLifecycle(null)
    val current = source ?: return Loading()
    val lines = remember(current.article, current.recipe, item?.body, item?.extractedText) {
        buildList {
            if (current.title.isNotEmpty()) add(Line(current.title, 't'))
            val by = listOf(current.siteName, current.author, current.published.take(10)).filter { it.isNotEmpty() }
            if (by.isNotEmpty()) add(Line(by.joinToString(" · "), 's'))
            if (current.description.isNotEmpty()) add(Line(current.description, 's'))
            recipeOf(current)?.let { recipe ->
                if (recipe.ingredients.isNotEmpty()) add(Line("Ingredients", 'h'))
                recipe.ingredients.forEach { add(Line(it, '-')) }
                if (recipe.steps.isNotEmpty()) add(Line("Method", 'h'))
                recipe.steps.forEach { add(Line(it, 'p')) }
            }
            current.article.lineSequence().filter { it.isNotBlank() }.forEach {
                add(
                    when {
                        it.startsWith("# ") -> Line(it.drop(2), 'h')
                        it.startsWith("- ") -> Line(it.drop(2), '-')
                        else -> Line(it, 'p')
                    },
                )
            }
        }
    }
    val marked = remember(lines, online.highlight) {
        val wanted = online.highlight?.let(ResponseValidator::normalize) ?: return@remember -1
        lines.indexOfFirst { wanted in ResponseValidator.normalize(it.text) }
    }
    val kept = remember(id) { viewModel.place(id, pdf = false) }
    val list = rememberLazyListState(kept?.index ?: 0, kept?.offset ?: 0)
    LaunchedEffect(marked) { if (marked >= 0) list.scrollToItem(marked) }
    // Looking up a quoted fact is not reading, so it leaves the place alone.
    if (online.highlight == null) KeepPlace(viewModel, list, id, pdf = false)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        SelectionContainer {
            LazyColumn(
                Modifier.widthIn(max = Space.contentWidth).fillMaxSize(),
                state = list,
                contentPadding = PaddingValues(start = Space.m, end = Space.m, bottom = 96.dp),
            ) {
                itemsIndexed(lines) { index, line ->
                    val highlight = if (index == marked) Modifier.background(MaterialTheme.colorScheme.primaryContainer) else Modifier
                    val color = if (index == marked) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                    val style = when (line.kind) {
                        't' -> MaterialTheme.typography.headlineSmall
                        'h' -> MaterialTheme.typography.titleLarge
                        's' -> MaterialTheme.typography.bodySmall
                        else -> MaterialTheme.typography.bodyLarge
                    }
                    Text(
                        if (line.kind == '-') "• ${line.text}" else line.text,
                        highlight.fillMaxWidth().padding(vertical = Space.xs)
                            .then(if (line.kind == 't' || line.kind == 'h') Modifier.semantics { heading() } else Modifier),
                        style = style,
                        color = color,
                    )
                }
                if (online.highlight != null && marked < 0) {
                    item { Text("The quoted words are not in the saved page.", style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
}
