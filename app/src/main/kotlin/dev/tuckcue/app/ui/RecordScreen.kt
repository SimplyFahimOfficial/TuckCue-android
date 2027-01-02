package dev.tuckcue.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

/** Records speech. Leaving the screen or the app saves what was recorded; only Discard throws it away. */
@Composable
fun RecordScreen(viewModel: MainViewModel) {
    TopBar("Record audio", onBack = viewModel::back)
    val media = mediaViewModel()
    val ready by media.ready.collectAsStateWithLifecycle()
    if (!ready) return Loading()
    val activity = LocalActivity.current!!
    val since by media.recordingSince.collectAsStateWithLifecycle()
    val recorded by media.recorded.collectAsStateWithLifecycle()
    var problem by rememberSaveable { mutableStateOf("") }
    var discarding by rememberSaveable { mutableStateOf(false) }

    fun start() {
        problem = if (media.startRecording()) "" else "The microphone cannot be used right now."
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) start() else problem = "Recording needs the microphone permission. It can be allowed in system settings."
    }

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (!activity.isChangingConfigurations) media.stopRecording(keep = true)
    }
    DisposableEffect(Unit) {
        onDispose {
            if (!activity.isChangingConfigurations) {
                media.stopRecording(keep = true)
                media.leftRecording()
            }
        }
    }
    val view = LocalView.current
    DisposableEffect(since != null) {
        view.keepScreenOn = since != null
        onDispose { view.keepScreenOn = false }
    }
    // Opens the new item once it is saved, if the owner is still here.
    LaunchedEffect(recorded) {
        recorded?.let {
            media.recorded.value = null
            viewModel.back()
            viewModel.open(Route.item(it))
        }
    }

    Page {
        item {
            val started = since
            if (started == null) {
                Button(
                    onClick = {
                        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                            start()
                        } else {
                            permission.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    },
                ) { Text("Start recording") }
            } else {
                var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
                LaunchedEffect(started) {
                    while (true) {
                        now = SystemClock.elapsedRealtime()
                        delay(500)
                    }
                }
                Text("Recording", Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
                Text(clock(now - started), style = MaterialTheme.typography.headlineMedium)
                Button(onClick = { media.stopRecording(keep = true, open = true) }) { Text("Stop and save") }
                TextButton(onClick = { discarding = true }) { Text("Discard") }
            }
        }
        item {
            if (problem.isNotEmpty()) Text(problem, color = MaterialTheme.colorScheme.error)
            Text(
                "The recording is encrypted on this phone. Nothing is sent unless you ask for a transcript and press Send.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    if (discarding) {
        ConfirmDialog("Discard the recording?", "It will not be saved.", "Discard", onDismiss = { discarding = false }) {
            media.stopRecording(keep = false)
        }
    }
}
