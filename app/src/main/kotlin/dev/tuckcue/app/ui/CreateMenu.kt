package dev.tuckcue.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import dev.tuckcue.app.R
import java.time.LocalDateTime

/** What limits a reminder; shown wherever reminders are set up. */
const val REMINDER_LIMITS =
    "A monthly reminder on the 29th to 31st uses the last day of shorter months. A time skipped by daylight saving " +
        "moves later; a repeated one alerts the first time. After Force stop in system settings, no reminder alerts " +
        "until you open TuckCue again."

/** The one place to make something new. */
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

    Box {
        FloatingActionButton(onClick = { open = true }) { Icon(painterResource(R.drawable.ic_add), "Create") }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            @Composable
            fun choice(label: String, action: () -> Unit) = DropdownMenuItem(
                { Text(label) },
                onClick = {
                    open = false
                    action()
                },
            )
            choice("Note") { viewModel.open(Route.edit(0)) }
            choice("Task") { viewModel.newTask() }
            choice("Reminder") { reminder = ""; dialog = "reminder" }
            choice("Link") { dialog = "link" }
            choice("Take photo") { pickers.photo() }
            choice("Screenshot or photo") { pickers.images() }
            choice("File") { pickers.files() }
            choice("Record audio") { viewModel.open(Route.RECORD) }
            choice("Collection") { dialog = "collection" }
            choice("Folder") { dialog = "folder" }
            choice("Plan entry") { dialog = "plan" }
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
