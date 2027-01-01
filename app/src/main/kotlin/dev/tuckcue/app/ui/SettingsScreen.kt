package dev.tuckcue.app.ui

import dev.tuckcue.app.tasks.Briefing
import androidx.compose.runtime.mutableIntStateOf
import android.os.Build
import android.app.TimePickerDialog
import android.Manifest
import android.app.Activity
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tuckcue.app.App
import dev.tuckcue.app.BuildConfig
import dev.tuckcue.app.R
import dev.tuckcue.app.security.AppLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.lifecycle.compose.LifecycleResumeEffect

/** Runs [onSuccess] after the owner proves who they are. */
@Composable
private fun rememberAuthentication(lock: AppLock, activity: Activity): (String, () -> Unit) -> Unit {
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    // Only used on Android 9, where the screen-lock credential is a separate system screen.
    val credential = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) pending?.invoke()
        pending = null
    }
    return { title, onSuccess ->
        pending = onSuccess
        lock.authenticate(activity, title, credential::launch, onSuccess)
    }
}

@Composable
fun LockScreen(lock: AppLock, activity: Activity) {
    val authenticate = rememberAuthentication(lock, activity)
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Space.xl),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        EmptyState(R.drawable.ic_lock, "TuckCue is locked", "Your library is hidden until you unlock it.")
        if (lock.deviceSecure()) {
            Button(onClick = { authenticate("Unlock TuckCue", lock::unlock) }) { Text("Unlock") }
        } else {
            // Without any screen lock there is nothing to check; keeping the door shut would lose the library.
            Text("This phone no longer has a screen lock, so app lock cannot work.")
            Button(onClick = { lock.set(false) }) { Text("Turn off app lock and open") }
        }
    }
}

@Composable
fun SettingsScreen(viewModel: MainViewModel, pickers: Pickers, activity: Activity) {
    val lock = (activity.application as App).lock
    val authenticate = rememberAuthentication(lock, activity)
    val lastBackup by viewModel.lastBackup.collectAsStateWithLifecycle()
    var warning by rememberSaveable { mutableStateOf(false) }
    val waiting by viewModel.waitingCaptures.collectAsStateWithLifecycle()
    var discarding by rememberSaveable { mutableStateOf(false) }
    val unsaved = "${waiting.size} unsaved ${if (waiting.size == 1) "recording or photo" else "recordings or photos"}"
    LifecycleResumeEffect(Unit) {
        viewModel.findWaitingCaptures()
        onPauseOrDispose {}
    }

    TopBar("Settings", onBack = viewModel::back)
    Page {
        if (waiting.isNotEmpty()) {
            // First: until saved, these are neither encrypted nor in any backup.
            item(key = "waiting") {
                SectionHeader(unsaved)
                Text("Kept on this phone but not yet in your library or its backups.")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    OutlinedButton(onClick = viewModel::retryWaitingCaptures) { Text("Try again") }
                    TextButton(onClick = { discarding = true }) { Text("Discard") }
                }
            }
        }
        item {
            SectionHeader("Intelligence")
            Text("Network access, AI provider, keys, consent and usage. Offline until you choose otherwise.")
            OutlinedButton(onClick = { viewModel.open(Route.INTELLIGENCE) }) { Text("Intelligence settings") }
        }
        item {
            SectionHeader("Security")
            val secure = lock.deviceSecure()
            Row(
                Modifier.fillMaxWidth()
                    .toggleable(lock.enabled, enabled = secure || lock.enabled, role = Role.Switch) { on ->
                        authenticate(if (on) "Turn on app lock" else "Turn off app lock") { lock.set(on) }
                    }
                    .padding(vertical = Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("App lock", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        if (secure || lock.enabled) "Biometric or screen lock. Also hides screenshots and reminder text."
                        else "Set a screen lock on this phone to use it.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(lock.enabled, onCheckedChange = null, enabled = secure || lock.enabled)
            }
            if (lock.enabled) {
                Text("Lock after leaving the app", style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    listOf("At once" to 0L, "30 seconds" to 30_000L, "5 minutes" to 300_000L).forEach { (label, grace) ->
                        CheckChip(selected = lock.graceMillis == grace, onClick = { lock.set(true, grace) }, label = label)
                    }
                }
            }
        }
        item {
            SectionHeader("Backup")
            Text(
                if (lastBackup == 0L) "No backup has been exported from this install. Uninstalling erases the library."
                else "Last encrypted backup: ${format(lastBackup)}",
            )
            OutlinedButton(onClick = pickers.exportBackup) { Text("Export encrypted backup") }
            OutlinedButton(onClick = pickers.restoreBackup) { Text("Restore backup") }
            TextButton(onClick = { warning = true }) { Text("Export readable copy (not encrypted)") }
        }
        item {
            SectionHeader("Reminders")
            ReminderPermissions()
            Text("Alerts need notification access. Some phones also restrict background apps.")
            Text("Reminders, the daily briefing, and the weekly summary and suggestions can each be silenced on their own.")
            TextButton(onClick = {
                activity.startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName),
                )
            }) { Text("Notification settings") }
            BriefingSetting()
        }
        item { ResurfacingSettings() }
        item {
            SectionHeader("Library care")
            TextButton(onClick = { viewModel.open(Route.IMPORT) }) { Text("Import links or bookmarks") }
            TextButton(onClick = { viewModel.open(Route.DUPLICATES) }) { Text("Find duplicates") }
            TextButton(onClick = viewModel::rebuildIndex) { Text("Rebuild search index") }
        }
        item {
            SectionHeader("Privacy")
            Text(
                "Offline mode makes no network requests. Each item is private, preview or public, which decides what " +
                    "may be fetched or sent. A private folder or collection makes everything inside private. Reminders and " +
                    "text reading keep working while the app is locked.",
            )
        }
        item {
            SectionHeader("About")
            TextButton(onClick = { viewModel.open(Route.TRASH) }) { Text("Trash") }
            TextButton(onClick = { viewModel.open(Route.ABOUT) }) { Text("Open-source licences") }
            Text("TuckCue ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall)
        }
    }
    if (discarding) {
        ConfirmDialog(
            "Discard $unsaved?", "They are deleted and cannot be recovered.", "Discard",
            onDismiss = { discarding = false },
        ) { viewModel.discardWaitingCaptures(waiting) }
    }
    if (warning) {
        ConfirmDialog(
            "Export without encryption?",
            "The copy holds your notes, files and private items in plain form. Anyone who gets the file can read it. " +
                "It cannot be restored into TuckCue; use an encrypted backup for that.",
            "Export readable copy",
            onDismiss = { warning = false },
        ) { pickers.exportReadable() }
    }
}

/** Off until asked for. It counts what is due; with resurfacing on and app lock off it may also name one suggestion. */
@Composable
private fun BriefingSetting() {
    val context = LocalContext.current
    var on by remember { mutableStateOf(Briefing.isOn(context)) }
    var minute by remember { mutableIntStateOf(Briefing.minute(context)) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    Row(
        Modifier.fillMaxWidth()
            .toggleable(on, role = Role.Switch) {
                on = it
                Briefing.set(context, it)
                if (it && Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            .padding(vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Daily briefing", style = MaterialTheme.typography.bodyLarge)
            Text("A count of what is due. It may arrive a little late.", style = MaterialTheme.typography.bodySmall)
        }
        Switch(on, onCheckedChange = null)
    }
    if (on) {
        TextButton(onClick = {
            TimePickerDialog(
                context,
                { _, hour, chosen ->
                    minute = hour * 60 + chosen
                    Briefing.set(context, true, minute)
                },
                minute / 60, minute % 60, android.text.format.DateFormat.is24HourFormat(context),
            ).show()
        }) { Text("Briefing time: ${formatMinutes(minute)}") }
    }
}

@Composable
fun AboutScreen(viewModel: MainViewModel) {
    val context = LocalContext.current
    val notices by produceState(emptyList<String>()) {
        value = withContext(Dispatchers.IO) {
            context.assets.open("notices.txt").bufferedReader().use { it.readText() }.split("\n\n")
        }
    }
    TopBar("Open-source licences", onBack = viewModel::back)
    Page {
        items(notices.size) { Text(notices[it], style = MaterialTheme.typography.bodySmall) }
    }
}
