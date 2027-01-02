package dev.tuckcue.app.ui

import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.geometry.Offset
import android.view.accessibility.AccessibilityManager
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ActivityNotFoundException
import android.net.Uri
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.App
import dev.tuckcue.app.R
import kotlinx.coroutines.CancellationException
import java.time.LocalDate

/** System pickers, registered above every screen so a result is never dropped by navigation or the lock. */
class Pickers(
    val images: () -> Unit,
    val files: () -> Unit,
    val attach: (itemId: Long) -> Unit,
    val replace: (itemId: Long) -> Unit,
    val exportBackup: () -> Unit,
    val restoreBackup: () -> Unit,
    val exportReadable: () -> Unit,
    val importFile: () -> Unit,
    val photo: () -> Unit,
    /** An unencrypted copy of the chosen items only. */
    val exportSelected: (List<Long>) -> Unit,
    /** An unencrypted copy of one stored file, under [name]. */
    val saveCopy: (stored: String, name: String) -> Unit,
)

private data class Tab(val route: String, val label: String, val icon: Int)

private val tabs = listOf(
    Tab(Route.HOME, "Home", R.drawable.ic_home),
    Tab(Route.LIBRARY, "Library", R.drawable.ic_folder),
    Tab(Route.TASKS, "Tasks", R.drawable.ic_task),
    Tab(Route.PLAN, "Plan", R.drawable.ic_checklist),
    Tab(Route.ASSISTANT, "Ask", R.drawable.ic_search),
)

@Composable
fun TuckCueScreen(viewModel: MainViewModel) {
    val activity = LocalActivity.current!!
    val lock = (activity.application as App).lock
    val online = remember(activity) { ViewModelProvider(activity as ComponentActivity)[OnlineViewModel::class.java] }
    // Export asks for the passphrase before creating a file; restore asks after picking one.
    var exporting by rememberSaveable { mutableStateOf(false) }
    var restoreFrom by rememberSaveable { mutableStateOf<Uri?>(null) }
    var attachTo by rememberSaveable { mutableLongStateOf(0) }
    var replacing by rememberSaveable { mutableLongStateOf(0) }

    val createBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        viewModel.finishExport(it)
    }
    val createReadable = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) {
        if (it != null) viewModel.exportReadable(it)
    }
    var exportIds by rememberSaveable { mutableStateOf(longArrayOf()) }
    val createSelected = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) {
        if (it != null && exportIds.isNotEmpty()) viewModel.exportReadable(it, exportIds.toSet())
    }
    var copying by rememberSaveable { mutableStateOf("") }
    val createCopy = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        if (it != null) viewModel.saveCopy(copying, it)
    }
    val openBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { restoreFrom = it }
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10)) {
        if (it.isNotEmpty()) viewModel.import(it)
    }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) viewModel.import(it)
    }
    val pickAttachment = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) viewModel.attach(attachTo, it)
    }
    val pickImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) online.previewFile(it)
    }
    val media = mediaViewModel()
    var capture by rememberSaveable { mutableStateOf("") }
    val takePicture = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        media.photoTaken(capture, taken)
        capture = ""
    }
    val pickReplacement = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) viewModel.replaceFailed(replacing, it)
    }
    val pickers = Pickers(
        images = { pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
        files = { pickFile.launch(arrayOf("*/*")) },
        attach = { attachTo = it; pickAttachment.launch(arrayOf("*/*")) },
        replace = { replacing = it; pickReplacement.launch(arrayOf("*/*")) },
        exportBackup = { exporting = true },
        restoreBackup = { openBackup.launch(arrayOf("*/*")) },
        exportReadable = { createReadable.launch("tuckcue-readable-${LocalDate.now()}.zip") },
        exportSelected = {
            exportIds = it.toLongArray()
            createSelected.launch("tuckcue-selected-${LocalDate.now()}.zip")
        },
        saveCopy = { stored, name ->
            copying = stored
            createCopy.launch(name)
        },
        importFile = {
            pickImport.launch(
                arrayOf(
                    "text/html", "text/plain", "application/xhtml+xml", "application/octet-stream", "application/json",
                    "text/csv", "text/comma-separated-values", "text/tab-separated-values",
                ),
            )
        },
        photo = {
            val (name, uri) = media.newCapture()
            capture = name
            try {
                takePicture.launch(uri)
            } catch (e: ActivityNotFoundException) {
                viewModel.message.value = "No camera app is available."
            }
        },
    )

    // With the lock on, screenshots and the recent-apps preview are blocked too.
    LaunchedEffect(lock.enabled) {
        if (lock.enabled) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    // Locking removes the screens; this keeps what was typed into them until they return.
    val screens = rememberSaveableStateHolder()
    Surface(Modifier.fillMaxSize()) {
        if (lock.locked) {
            LockScreen(lock, activity)
        } else {
            // Never over a screen a notification or shortcut asked for; the share sheet is a separate activity.
            val welcome by viewModel.welcome.collectAsStateWithLifecycle()
            val stack by viewModel.stack.collectAsStateWithLifecycle()
            if (welcome && stack == listOf(Route.HOME)) {
                WelcomeScreen(viewModel, pickers)
            } else {
                screens.SaveableStateProvider("screens") { Shell(viewModel, online, pickers, activity) }
            }
            if (exporting) {
                PassphraseDialog(exporting = true, onDismiss = { exporting = false }) { passphrase ->
                    exporting = false
                    viewModel.prepareExport(passphrase)
                    createBackup.launch("tuckcue-${LocalDate.now()}.tcbk")
                }
            }
            restoreFrom?.let { uri ->
                PassphraseDialog(exporting = false, onDismiss = { restoreFrom = null }) { passphrase ->
                    viewModel.restore(uri, passphrase)
                    restoreFrom = null
                }
            }
            val restored by viewModel.restored.collectAsStateWithLifecycle()
            restored?.let { result ->
                ChoiceDialog("Restore", onDismiss = { viewModel.restored.value = null }) {
                    Text(result.summary)
                    val conflicts = result.conflicts
                    if (conflicts.isNotEmpty()) {
                        Text("${conflicts.size} item(s) differ from the backup. The copy on this phone was kept.")
                        conflicts.take(50).forEach { Text("• $it", maxLines = 2, overflow = TextOverflow.Ellipsis) }
                        if (conflicts.size > 50) Text("and ${conflicts.size - 50} more")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun Shell(viewModel: MainViewModel, online: OnlineViewModel, pickers: Pickers, activity: Activity) {
    val stack by viewModel.stack.collectAsStateWithLifecycle()
    val route = stack.last()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val undoable by viewModel.undoable.collectAsStateWithLifecycle()
    val error by viewModel.storageError.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(message) {
        message?.let {
            // Long enough to read at large text or with a screen reader.
            snackbar.showSnackbar(it, withDismissAction = true, duration = SnackbarDuration.Long)
            viewModel.message.value = null
        }
    }
    LaunchedEffect(undoable) {
        undoable?.let { (text, undo) ->
            if (snackbar.showSnackbar(text, "Undo", duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) undo()
            viewModel.undoable.value = null
        }
    }

    // The editor handles back itself so that leaving always applies or keeps the draft.
    val editing = route.startsWith(Route.EDIT)
    // Seekable, so a back gesture shows the screen it leads to under the finger.
    val screen = remember { SeekableTransitionState(route) }
    val transition = rememberTransition(screen, "screen")
    LaunchedEffect(route) { screen.animateTo(route) }
    val scope = rememberCoroutineScope()
    BackHandler(enabled = stack.size == 1 && route != Route.HOME) { viewModel.tab(Route.HOME) }
    PredictiveBackHandler(enabled = stack.size > 1 && !editing) { events ->
        try {
            events.collect { if (ValueAnimator.areAnimatorsEnabled()) screen.seekTo(it.progress, stack[stack.size - 2]) }
            viewModel.back()
        } catch (e: CancellationException) {
            // The gesture was let go: run back to the screen still open.
            scope.launch { screen.animateTo(screen.currentState) }
            throw e
        }
    }

    val onTab = stack.size == 1 && tabs.any { it.route == route }
    BoxWithConstraints {
        val wide = maxWidth >= 600.dp
        Row {
            if (wide) {
                NavigationRail {
                    // Scrolls, so large text in landscape cannot cut a destination off.
                    Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                        tabs.forEach {
                            NavigationRailItem(
                                selected = stack.first() == it.route,
                                onClick = { viewModel.tab(it.route) },
                                icon = { Icon(painterResource(it.icon), null) },
                                label = { TabLabel(it.label) },
                            )
                        }
                    }
                }
            }
            // A long scroll down puts the tabs away and any scroll up brings them back. A screen reader keeps them.
            var barHidden by remember(route) { mutableStateOf(false) }
            val longScroll = with(LocalDensity.current) { 240.dp.toPx() }
            val accessibility = activity.getSystemService(AccessibilityManager::class.java)
            val tabScroll = remember(route, longScroll) {
                object : NestedScrollConnection {
                    var down = 0f

                    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                        if (consumed.y < 0) {
                            down -= consumed.y
                            if (down > longScroll && !accessibility.isTouchExplorationEnabled) barHidden = true
                        } else if (consumed.y > 0) {
                            down = 0f
                            barHidden = false
                        }
                        return Offset.Zero
                    }
                }
            }
            Scaffold(
                Modifier.weight(1f).nestedScroll(tabScroll),
                snackbarHost = { SnackbarHost(snackbar) },
                bottomBar = {
                    if (!wide && onTab && !barHidden) {
                        NavigationBar {
                            tabs.forEach {
                                NavigationBarItem(
                                    selected = route == it.route,
                                    onClick = { viewModel.tab(it.route) },
                                    icon = { Icon(painterResource(it.icon), null) },
                                    label = { TabLabel(it.label) },
                                )
                            }
                        }
                    }
                },
                floatingActionButton = {
                    if (tabs.any { it.route == route }) CreateMenu(viewModel, pickers)
                },
            ) { padding ->
                val modifier = Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize().imePadding()
                val holder = rememberSaveableStateHolder()
                // A screen that left the stack starts fresh when opened again, once it has animated out.
                // Tabs keep their place.
                val held = rememberSaveable { ArrayList<String>() }
                LaunchedEffect(stack, transition.currentState, transition.targetState) {
                    stack.filterNot { it in held }.forEach { held.add(it) }
                    if (transition.currentState != route || transition.targetState != route) return@LaunchedEffect
                    held.filter { screen -> screen !in stack && tabs.none { it.route == screen } }.forEach {
                        holder.removeState(it)
                        held.remove(it)
                    }
                }
                if (error != null) {
                    Text(error!!, modifier.padding(Space.m), color = MaterialTheme.colorScheme.error)
                } else {
                    SharedTransitionLayout(modifier) {
                        transition.AnimatedContent(
                            transitionSpec = {
                                val tabSwitch = tabs.any { it.route == initialState } && tabs.any { it.route == targetState }
                                // A screen being left is no longer on the stack, or is above the one returned to.
                                val back = initialState !in stack || stack.indexOf(targetState) < stack.indexOf(initialState)
                                screenTransition(tabSwitch, back)
                            },
                        ) { current ->
                            holder.SaveableStateProvider(current) {
                                CompositionLocalProvider(
                                    LocalSharedScope provides this@SharedTransitionLayout,
                                    LocalScreenScope provides this,
                                ) {
                                    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                                        Destination(current, viewModel, online, pickers, activity)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Shrinks rather than breaking a word over two lines at very large text. */
@Composable
private fun TabLabel(text: String) =
    Text(text, maxLines = 1, autoSize = TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = MaterialTheme.typography.labelMedium.fontSize))

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.Destination(
    route: String,
    viewModel: MainViewModel,
    online: OnlineViewModel,
    pickers: Pickers,
    activity: Activity,
) {
    Route.id(route, Route.ITEM)?.let { DetailScreen(viewModel, online, it, pickers); return }
    Route.id(route, Route.READER)?.let { ReaderScreen(viewModel, online, it); return }
    Route.id(route, Route.ANALYSE)?.let { AnalyseScreen(viewModel, online, it); return }
    Route.id(route, Route.MEDIA)?.let { MediaScreen(viewModel, it, Route.place(route)); return }
    Route.id(route, Route.PDF)?.let { PdfScreen(viewModel, it, Route.place(route)); return }
    Route.id(route, Route.SEND_MEDIA)?.let { SendMediaScreen(viewModel, online, it); return }
    if (route.startsWith(Route.TYPE)) return TypeScreen(viewModel, route.removePrefix(Route.TYPE))
    Route.id(route, Route.EDIT)?.let { EditorScreen(viewModel, it, pickers); return }
    Route.id(route, Route.FOLDER)?.let { FolderScreen(viewModel, pickers, it); return }
    Route.id(route, Route.COLLECTION)?.let { CollectionScreen(viewModel, pickers, it); return }
    when (route) {
        Route.LIBRARY -> LibraryScreen(viewModel, pickers)
        Route.TASKS -> TasksScreen(viewModel)
        Route.SETTINGS -> SettingsScreen(viewModel, pickers, activity)
        Route.TRASH -> TrashScreen(viewModel)
        Route.ABOUT -> AboutScreen(viewModel)
        Route.DUPLICATES -> DuplicatesScreen(viewModel)
        Route.SEARCH_WORDS -> SearchWordsScreen(viewModel)
        Route.INTELLIGENCE -> IntelligenceScreen(viewModel, online)
        Route.IMPORT -> ImportScreen(viewModel, online, pickers)
        Route.RECORD -> RecordScreen(viewModel)
        Route.PLAN -> PlanScreen(viewModel)
        Route.STUDY -> StudyScreen(viewModel)
        Route.ASSISTANT -> AssistantScreen(viewModel)
        else -> HomeScreen(viewModel, online)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TopBar(title: String, onBack: (() -> Unit)? = null, actions: @Composable () -> Unit = {}) {
    TopAppBar(
        title = { Text(title, Modifier.semantics { heading() }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        navigationIcon = { if (onBack != null) ActionIcon(R.drawable.ic_back, "Back", onClick = onBack) },
        actions = { actions() },
    )
}

@Composable
fun SearchAction(viewModel: MainViewModel) =
    ActionIcon(R.drawable.ic_search, "Search") { viewModel.openSearch() }

@Composable
fun SettingsAction(viewModel: MainViewModel) =
    ActionIcon(R.drawable.ic_settings, "Settings") { viewModel.open(Route.SETTINGS) }
