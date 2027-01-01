package dev.tuckcue.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.key
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.tuckcue.app.R
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Listed
import dev.tuckcue.app.search.Snippet
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import dev.tuckcue.app.storage.Kind
import kotlinx.coroutines.launch
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults

@DrawableRes
fun iconFor(kind: Kind) = when (kind) {
    Kind.NOTE, Kind.TEXT -> R.drawable.ic_note
    Kind.TASK -> R.drawable.ic_task
    Kind.URL -> R.drawable.ic_link
    Kind.IMAGE -> R.drawable.ic_image
    Kind.AUDIO -> R.drawable.ic_audio
    Kind.VIDEO -> R.drawable.ic_video
    Kind.PDF -> R.drawable.ic_pdf
    Kind.FILE -> R.drawable.ic_file
}

@Composable
fun ActionIcon(@DrawableRes icon: Int, description: String, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled) { Icon(painterResource(icon), description) }
}

/** A filter chip with a check when selected: the fill colour alone is hard to see. */
@Composable
fun CheckChip(selected: Boolean, onClick: () -> Unit, label: String) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
        leadingIcon = if (selected) {
            { Icon(painterResource(R.drawable.ic_check), null, Modifier.size(FilterChipDefaults.IconSize)) }
        } else {
            null
        },
    )
}

/** [list] as full-width rows, or two tiles to a row. */
fun <T : Listed> LazyListScope.rowsOrTiles(
    list: List<T>,
    grid: Boolean,
    key: (Long) -> Any = { it },
    cell: @Composable (T, Modifier) -> Unit,
) {
    if (!grid) {
        items(list, key = { key(it.id) }) { cell(it, Modifier.animateItem()) }
    } else {
        items(list.chunked(2), key = { key(it.first().id) }) { pair ->
            Row(Modifier.animateItem(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                // Keyed by item, so a swipe's state does not pass to the neighbour that takes its place.
                pair.forEach { item -> key(item.id) { cell(item, Modifier.weight(1f)) } }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

/** Switches Home and the Library between rows and tiles. */
@Composable
fun GridToggle(viewModel: MainViewModel) {
    val grid by viewModel.grid.collectAsStateWithLifecycle()
    ActionIcon(if (grid) R.drawable.ic_list else R.drawable.ic_grid, if (grid) "Show as list" else "Show as grid") { viewModel.toggleGrid() }
}

/** A centred, width-limited scrolling screen. */
@Composable
fun Page(modifier: Modifier = Modifier, state: LazyListState = rememberLazyListState(), content: LazyListScope.() -> Unit) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            Modifier.widthIn(max = Space.contentWidth).fillMaxSize(),
            state = state,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(start = Space.m, end = Space.m, top = Space.s, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(Space.s),
            content = content,
        )
    }
}

@Composable
fun SectionHeader(title: String, modifier: Modifier = Modifier, action: @Composable () -> Unit = {}) {
    Row(modifier.fillMaxWidth().padding(top = Space.m), verticalAlignment = Alignment.CenterVertically) {
        Text(
            title,
            Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
        )
        action()
    }
}

@Composable
fun EmptyState(@DrawableRes icon: Int, title: String, hint: String, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().padding(Space.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        Icon(painterResource(icon), null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
        Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Text(hint, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun Loading(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(Space.xl), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
}

@Composable
fun Panel(onClick: (() -> Unit)?, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    if (onClick == null) {
        Card(modifier.fillMaxWidth(), colors = colors, content = content)
    } else {
        Card(onClick, modifier.fillMaxWidth(), colors = colors, content = content)
    }
}

/**
 * One saved item. Swiping towards the start moves it to the trash; the same action is offered to
 * screen readers, so the gesture is never the only way.
 */
@Composable
fun ItemRow(
    item: Listed,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onTrash: (() -> Unit)? = null,
    note: String? = null,
    snippet: Snippet? = null,
    /** Starts choosing several items. */
    onLongClick: (() -> Unit)? = null,
    /** Set while several items are being chosen. */
    selected: Boolean? = null,
    /** Narrow, with the icon above the words, for a grid. */
    tile: Boolean = false,
) {
    val tint = if (item.captureStatus == CaptureStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    val words: @Composable () -> Unit = {
        Text(item.title, style = MaterialTheme.typography.titleMedium, maxLines = if (tile) 3 else 2, overflow = TextOverflow.Ellipsis)
        Text(
            note ?: statusLine(item),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        snippet?.let { Text(highlighted(it), style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis) }
    }
    val row: @Composable () -> Unit = {
        Card(
            Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
                .combinedClickable(onLongClickLabel = "Select", onLongClick = onLongClick, onClick = onClick)
                .semantics {
                    if (selected != null) this.selected = selected
                    if (onTrash != null) {
                        customActions = listOf(CustomAccessibilityAction("Move to trash") { onTrash(); true })
                    }
                },
            colors = CardDefaults.cardColors(
                containerColor = if (selected == true) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
            ),
        ) {
            if (tile) {
                Column(Modifier.padding(Space.m).heightIn(min = 96.dp), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Icon(painterResource(iconFor(item.kind)), null, tint = tint)
                        if (selected != null) Checkbox(selected, null)
                    }
                    words()
                }
            } else {
                Row(Modifier.padding(Space.m).heightIn(min = 40.dp), horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    Icon(painterResource(iconFor(item.kind)), null, tint = tint)
                    Column(Modifier.weight(1f)) { words() }
                    if (selected != null) Checkbox(selected, null)
                }
            }
        }
    }
    if (onTrash == null) {
        Box(modifier) { row() }
    } else {
        val haptics = LocalHapticFeedback.current
        val state = rememberSwipeToDismissBoxState()
        val scope = rememberCoroutineScope()
        SwipeToDismissBox(
            state,
            modifier = modifier,
            enableDismissFromStartToEnd = false,
            onDismiss = {
                if (it == SwipeToDismissBoxValue.EndToStart) {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onTrash()
                    // Undo brings the same row back with its saved state, which must not dismiss it again.
                    scope.launch { state.reset() }
                }
            },
            backgroundContent = {
                Box(Modifier.fillMaxSize().padding(end = Space.l), contentAlignment = Alignment.CenterEnd) {
                    if (state.targetValue == SwipeToDismissBoxValue.EndToStart) {
                        Icon(painterResource(R.drawable.ic_delete), null, tint = MaterialTheme.colorScheme.error)
                    }
                }
            },
        ) { row() }
    }
}

@Composable
private fun highlighted(snippet: Snippet): AnnotatedString {
    val mark = SpanStyle(
        background = MaterialTheme.colorScheme.primaryContainer,
        color = MaterialTheme.colorScheme.onPrimaryContainer,
        fontWeight = FontWeight.SemiBold,
    )
    return buildAnnotatedString {
        append(snippet.text)
        snippet.highlights.forEach { if (it.last < snippet.text.length) addStyle(mark, it.first, it.last + 1) }
    }
}

@Composable
fun ConfirmDialog(title: String, text: String, confirm: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = { onDismiss(); onConfirm() }) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Name, and whether everything inside is private. Used for folders and collections. */
@Composable
fun NameDialog(
    title: String,
    initial: String = "",
    initialPrivate: Boolean? = null,
    onDismiss: () -> Unit,
    onConfirm: (String, Boolean) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(initial) }
    var private by rememberSaveable { mutableStateOf(initialPrivate == true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                if (initialPrivate != null) {
                    Row(
                        Modifier.fillMaxWidth().toggleable(private, role = Role.Checkbox) { private = it }.padding(vertical = Space.s),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(private, null)
                        Text("Private: never send anything in it to AI", Modifier.padding(start = Space.s))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = { onDismiss(); onConfirm(name, private) }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun ChoiceDialog(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()), content = content) },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
