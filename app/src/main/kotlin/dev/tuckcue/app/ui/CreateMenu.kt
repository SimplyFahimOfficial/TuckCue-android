package dev.tuckcue.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import dev.tuckcue.app.R
import kotlinx.coroutines.launch
import java.time.LocalDateTime

/** What limits a reminder; shown wherever reminders are set up. */
const val REMINDER_LIMITS =
    "A monthly reminder on the 29th to 31st uses the last day of shorter months. A time skipped by daylight saving " +
        "moves later; a repeated one alerts the first time. After Force stop in system settings, no reminder alerts " +
        "until you open TuckCue again."

private data class Choice(val label: String, val icon: Int, val action: () -> Unit)

/** The one place to make something new: a sheet within reach of the thumb. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreateMenu(viewModel: MainViewModel, pickers: Pickers) {
    var open by rememberSaveable { mutableStateOf(false) }
    var dialog by rememberSaveable { mutableStateOf<String?>(null) }
    var reminder by rememberSaveable { mutableStateOf("") }
    // A reminder was confirmed but notification access has not been asked for yet.
    var pending by rememberSaveable { mutableStateOf<LocalDateTime?>(null) }
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        pending?.let { viewModel.remindNew(reminder, it) }
        pending = null
    }

    val haptics = LocalHapticFeedback.current
    FloatingActionButton(
        onClick = {
            haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
            open = true
        },
    ) { Icon(painterResource(R.drawable.ic_add), "Create") }
    if (open) {
        val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val scope = rememberCoroutineScope()
        val choices = listOf(
            Choice("Note", R.drawable.ic_note) { viewModel.open(Route.edit(0)) },
            Choice("Task", R.drawable.ic_task) { viewModel.newTask() },
            Choice("Reminder", R.drawable.ic_reminder) { reminder = ""; dialog = "reminder" },
            Choice("Link", R.drawable.ic_link) { dialog = "link" },
            Choice("Take photo", R.drawable.ic_camera) { pickers.photo() },
            Choice("Screenshot or photo", R.drawable.ic_image) { pickers.images() },
            Choice("File", R.drawable.ic_file) { pickers.files() },
            Choice("Record audio", R.drawable.ic_audio) { viewModel.open(Route.RECORD) },
            Choice("Collection", R.drawable.ic_collection) { dialog = "collection" },
            Choice("Folder", R.drawable.ic_folder) { dialog = "folder" },
            Choice("Plan entry", R.drawable.ic_checklist) { dialog = "plan" },
        )
        ModalBottomSheet(onDismissRequest = { open = false }, sheetState = sheet) {
            val columns = gridColumns() + 1
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = Space.m).padding(bottom = Space.m)) {
                choices.chunked(columns).forEach { row ->
                    Row(Modifier.fillMaxWidth()) {
                        row.forEach { choice ->
                            Column(
                                Modifier.weight(1f).clip(MaterialTheme.shapes.medium)
                                    .clickable(role = Role.Button) {
                                        scope.launch { sheet.hide() }.invokeOnCompletion {
                                            open = false
                                            choice.action()
                                        }
                                    }
                                    .padding(vertical = Space.s + Space.xs, horizontal = Space.xs),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(Space.s),
                            ) {
                                Box(
                                    Modifier.size(56.dp).background(MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.shapes.large),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(painterResource(choice.icon), null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
                                }
                                Text(choice.label, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
                            }
                        }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }

    when (dialog) {
        "reminder" -> FormDialog(
            "New reminder", "Choose time", enabled = reminder.isNotBlank(), onDismiss = { dialog = null },
            onConfirm = {
                pickDateTime(context, null, null) { at ->
                    if (Build.VERSION.SDK_INT >= 33 &&
                        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) {
                        pending = at
                        permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        viewModel.remindNew(reminder, at)
                    }
                }
            },
        ) {
            OutlinedTextField(reminder, { reminder = it.take(200) }, Modifier.fillMaxWidth(), label = { Text("Remind me to") })
            Text("It is also added to your tasks. $REMINDER_LIMITS", style = MaterialTheme.typography.bodySmall)
        }
        "link" -> TextDialog("Paste a web link", "", onDismiss = { dialog = null }, keyboard = KeyboardType.Uri) {
            viewModel.saveLink(it)
        }
        "collection" -> NameDialog("New collection", onDismiss = { dialog = null }) { name, _ ->
            viewModel.message.value = "Collection created. It is in the Library."
            viewModel.createCollection(name)
        }
        "folder" -> NameDialog("New folder", onDismiss = { dialog = null }) { name, _ ->
            viewModel.message.value = "Folder created. It is in the Library."
            viewModel.createFolder(name, null)
        }
        "plan" -> PlanEntryDialog(knowledgeViewModel(), { dialog = null }, pickItem = true)
    }
}
