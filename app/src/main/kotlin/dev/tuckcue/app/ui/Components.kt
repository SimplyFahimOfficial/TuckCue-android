package dev.tuckcue.app.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.remember
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.stateDescription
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
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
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

/** An action drawn as an icon over its name, so a row of controls stays compact and still says what each does. */
@Composable
fun LabelledIcon(@DrawableRes icon: Int, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(onClick, enabled = enabled, shape = MaterialTheme.shapes.medium, contentPadding = PaddingValues(Space.s)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(painterResource(icon), null)
            Text(label, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
        }
    }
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

/** Tiles to a row: more on a wide screen, one when very large text would squeeze two. */
@Composable
fun gridColumns(): Int {
    val screen = LocalConfiguration.current
    return when {
        screen.screenWidthDp >= 600 -> 3
        screen.fontScale >= 1.7f -> 1
        else -> 2
    }
}

/** [list] as full-width rows, or [columns] tiles to a row. */
fun <T : Listed> LazyListScope.rowsOrTiles(
    list: List<T>,
    grid: Boolean,
    columns: Int,
    key: (Long) -> Any = { it },
    cell: @Composable (T, Modifier) -> Unit,
) {
    if (!grid) {
        items(list, key = { key(it.id) }) { cell(it, Modifier.animateItem()) }
    } else {
        items(list.chunked(columns), key = { key(it.first().id) }) { row ->
            Row(Modifier.animateItem(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                // Keyed by item, so a swipe's state does not pass to the neighbour that takes its place.
                row.forEach { item -> key(item.id) { cell(item, Modifier.weight(1f)) } }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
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

/**
 * A heading that opens and closes what is under it, so a long screen shows only what is in use.
 * It follows [initiallyOpen] until the owner chooses.
 */
@Composable
fun Section(
    title: String,
    summary: String? = null,
    initiallyOpen: Boolean = false,
    action: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    var chosen by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val open = chosen ?: initiallyOpen
    val turn by animateFloatAsState(if (open) 180f else 0f, label = "chevron")
    Column(Modifier.fillMaxWidth()) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(
            Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
                .clickable(onClickLabel = if (open) "Collapse" else "Expand") { chosen = !open }
                .semantics(mergeDescendants = true) {
                    heading()
                    stateDescription = if (open) "Expanded" else "Collapsed"
                }
                .heightIn(min = 56.dp).padding(vertical = Space.s),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                if (summary != null) {
                    Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            // A button keeps its own target and is not part of the heading.
            action()
            Icon(painterResource(R.drawable.ic_expand), null, Modifier.rotate(turn))
        }
        AnimatedVisibility(open, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            Column(Modifier.padding(bottom = Space.s), verticalArrangement = Arrangement.spacedBy(Space.s), content = content)
        }
    }
}

/** One choice out of a few, as a chip that names the current one and opens the rest. */
@Composable
fun <T> ChoiceChip(name: String, choices: List<T>, chosen: T, label: (T) -> String, choose: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        AssistChip(
            onClick = { open = true },
            label = { Text("$name: ${label(chosen)}") },
            trailingIcon = { Icon(painterResource(R.drawable.ic_expand), null, Modifier.size(AssistChipDefaults.IconSize)) },
        )
        DropdownMenu(open, onDismissRequest = { open = false }) {
            choices.forEach { choice ->
                DropdownMenuItem(
                    { Text(label(choice)) },
                    modifier = Modifier.semantics { selected = choice == chosen },
                    trailingIcon = if (choice == chosen) ({ Icon(painterResource(R.drawable.ic_check), null) }) else null,
                    onClick = {
                        open = false
                        choose(choice)
                    },
                )
            }
        }
    }
}

/** Secondary actions behind one button. A null action is shown disabled. */
@Composable
fun OverflowMenu(description: String, vararg choices: Pair<String, (() -> Unit)?>) {
    var open by remember { mutableStateOf(false) }
    Box {
        ActionIcon(R.drawable.ic_more, description) { open = true }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            choices.forEach { (label, action) ->
                DropdownMenuItem(
                    { Text(label) },
                    enabled = action != null,
                    onClick = {
                        open = false
                        action?.invoke()
                    },
                )
            }
        }
    }
}

/** One settings or action row: the whole width is the target. */
@Composable
fun ActionRow(title: String, description: String? = null, onClick: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 56.dp).padding(vertical = Space.s),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
        if (description != null) {
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun EmptyState(@DrawableRes icon: Int, title: String, hint: String, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().padding(Space.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        Box(
            Modifier.size(88.dp).background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) { Icon(painterResource(icon), null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer) }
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

/** The item's picture, or its kind on a tinted square; a tick while it is chosen. */
@Composable
private fun Leading(item: Listed, selected: Boolean?, shared: Modifier, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val failed = item.captureStatus == CaptureStatus.FAILED
    AnimatedContent(
        selected == true,
        modifier,
        transitionSpec = { (scaleIn() + fadeIn()) togetherWith fadeOut() },
        label = "chosen",
    ) { chosen ->
        val box = Modifier.fillMaxSize().clip(MaterialTheme.shapes.small)
        val icon: @Composable (Int, Color, Color) -> Unit = { drawable, background, tint ->
            Box(box.background(background), contentAlignment = Alignment.Center) { Icon(painterResource(drawable), null, tint = tint) }
        }
        val kind: @Composable () -> Unit = {
            icon(
                iconFor(item.kind),
                if (failed) colors.errorContainer else colors.secondaryContainer,
                if (failed) colors.onErrorContainer else colors.onSecondaryContainer,
            )
        }
        val picture = item.thumbnail
        when {
            chosen -> icon(R.drawable.ic_check, colors.primary, colors.onPrimary)
            picture != null -> Box(shared) { Thumbnail(picture, box, kind) }
            else -> kind()
        }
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
    /** Narrow, with the picture above the words, for a grid. */
    tile: Boolean = false,
    /** False where the same item is listed twice on a screen, as its picture can only travel from one. */
    shared: Boolean = true,
) {
    val haptics = LocalHapticFeedback.current
    val travel = if (shared && item.thumbnail != null) Modifier.sharedPicture(item.id) else Modifier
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
    val container by animateColorAsState(
        if (selected == true) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        label = "row",
    )
    val row: @Composable () -> Unit = {
        Card(
            Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
                .combinedClickable(
                    onLongClickLabel = "Select",
                    onLongClick = onLongClick?.let {
                        {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            it()
                        }
                    },
                    onClick = onClick,
                )
                .semantics {
                    if (selected != null) this.selected = selected
                    if (onTrash != null) {
                        customActions = listOf(CustomAccessibilityAction("Move to trash") { onTrash(); true })
                    }
                },
            colors = CardDefaults.cardColors(containerColor = container),
        ) {
            if (tile) {
                Column(Modifier.padding(Space.s).heightIn(min = 128.dp), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                    val size = if (item.thumbnail != null) Modifier.fillMaxWidth().height(112.dp) else Modifier.size(48.dp)
                    Leading(item, selected, travel, size)
                    words()
                }
            } else {
                Row(
                    Modifier.padding(Space.s + Space.xs).heightIn(min = 48.dp),
                    horizontalArrangement = Arrangement.spacedBy(Space.s + Space.xs),
                ) {
                    Leading(item, selected, travel, Modifier.size(48.dp))
                    Column(Modifier.weight(1f)) { words() }
                }
            }
        }
    }
    if (onTrash == null) {
        Box(modifier) { row() }
    } else {
        val state = rememberSwipeToDismissBoxState()
        val scope = rememberCoroutineScope()
        SwipeToDismissBox(
            state,
            modifier = modifier,
            enableDismissFromStartToEnd = false,
            onDismiss = {
                if (it == SwipeToDismissBoxValue.EndToStart) {
                    haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                    onTrash()
                    // Undo brings the same row back with its saved state, which must not dismiss it again.
                    scope.launch { state.reset() }
                }
            },
            backgroundContent = {
                if (state.dismissDirection == SwipeToDismissBoxValue.EndToStart) {
                    val armed = state.targetValue == SwipeToDismissBoxValue.EndToStart
                    val grow by animateFloatAsState(if (armed) 1.25f else 1f, label = "trash")
                    Box(
                        Modifier.fillMaxSize().clip(MaterialTheme.shapes.medium)
                            .background(MaterialTheme.colorScheme.errorContainer).padding(end = Space.l),
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        Icon(painterResource(R.drawable.ic_delete), null, Modifier.scale(grow), tint = MaterialTheme.colorScheme.onErrorContainer)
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
                        Text("Private: nothing in it goes to AI unless you review and tick it", Modifier.padding(start = Space.s))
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
