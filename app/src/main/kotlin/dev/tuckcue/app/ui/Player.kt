package dev.tuckcue.app.ui

import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.tuckcue.app.App
import dev.tuckcue.app.extract.MediaFile
import dev.tuckcue.app.extract.mediaSource
import kotlinx.coroutines.delay

fun clock(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    val tail = "%02d".format(seconds % 60)
    return if (seconds < 3600) "${seconds / 60}:$tail" else "${seconds / 3600}:%02d:$tail".format(seconds / 60 % 60)
}

/** One recording or video, decrypted as the player asks for it. */
class Playback(app: App, file: MediaFile, private var startAt: Long) {
    var prepared by mutableStateOf(false)
        private set
    var playing by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var position by mutableLongStateOf(startAt)
    var duration by mutableLongStateOf(0)
        private set
    var aspect by mutableFloatStateOf(16f / 9f)
        private set

    private val player = MediaPlayer()
    private val source = runCatching { app.repository.attachments.mediaSource(file.file, file.size) }.getOrNull()
    private var released = false

    init {
        try {
            player.setOnPreparedListener {
                prepared = true
                duration = it.duration.toLong().coerceAtLeast(0)
                if (startAt > 0) seekTo(startAt)
            }
            player.setOnCompletionListener {
                playing = false
                position = duration
            }
            player.setOnErrorListener { _, _, _ ->
                failed = true
                playing = false
                true
            }
            player.setOnVideoSizeChangedListener { _, width, height -> if (width > 0 && height > 0) aspect = width.toFloat() / height }
            player.setDataSource(source!!)
            player.prepareAsync()
        } catch (e: Exception) {
            failed = true
        }
    }

    fun toggle() {
        if (!prepared || failed) return
        if (playing) {
            player.pause()
        } else {
            if (duration > 0 && position >= duration) seekTo(0)
            player.start()
        }
        playing = !playing
    }

    fun pause() {
        if (playing) toggle()
    }

    fun seekTo(ms: Long) {
        position = ms.coerceIn(0, maxOf(duration, 0))
        if (prepared && !failed) player.seekTo(position, MediaPlayer.SEEK_CLOSEST) else startAt = ms
    }

    fun tick() {
        if (playing && !released) position = player.currentPosition.toLong()
    }

    fun surface(surface: Surface?) {
        if (released) return
        player.setSurface(surface)
        // Draws the current picture while paused.
        if (surface != null && prepared) player.seekTo(position, MediaPlayer.SEEK_CLOSEST)
    }

    fun release() {
        released = true
        player.release()
        source?.close()
    }
}

/** Held at screen level, so scrolling the controls away does not stop the sound. */
@Composable
fun rememberPlayback(file: MediaFile): Playback {
    val app = LocalContext.current.applicationContext as App
    var saved by rememberSaveable(file.file) { mutableLongStateOf(0) }
    val playback = remember(file.file) { Playback(app, file, saved) }
    DisposableEffect(playback) {
        onDispose {
            saved = playback.position
            playback.release()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        playback.pause()
        saved = playback.position
    }
    LaunchedEffect(playback.playing) {
        while (playback.playing) {
            playback.tick()
            delay(200)
        }
    }
    return playback
}

@Composable
fun PlayerControls(playback: Playback, name: String, video: Boolean) {
    Column(Modifier.fillMaxWidth()) {
        if (video) {
            AndroidView(
                factory = { context ->
                    TextureView(context).apply {
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            private var surface: Surface? = null
                            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                                surface = Surface(texture).also(playback::surface)
                            }

                            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                                playback.surface(null)
                                surface?.release()
                                surface = null
                                return true
                            }

                            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
                            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).aspectRatio(playback.aspect)
                    .semantics { contentDescription = "Video $name" },
            )
        }
        if (playback.failed) {
            Text("This file cannot be played on this phone. The original is saved.", color = MaterialTheme.colorScheme.error)
            return@Column
        }
        var dragging by remember { mutableStateOf<Float?>(null) }
        Slider(
            value = dragging ?: playback.position.toFloat(),
            onValueChange = { dragging = it },
            onValueChangeFinished = {
                dragging?.let { playback.seekTo(it.toLong()) }
                dragging = null
            },
            valueRange = 0f..maxOf(1f, playback.duration.toFloat()),
            enabled = playback.prepared,
            modifier = Modifier.semantics {
                contentDescription = "Position"
                stateDescription = "${clock(playback.position)} of ${clock(playback.duration)}"
            },
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = playback::toggle, enabled = playback.prepared) { Text(if (playback.playing) "Pause" else "Play") }
            TextButton(onClick = { playback.seekTo(playback.position - 10_000) }, enabled = playback.prepared) { Text("Back 10 s") }
            Text("${clock(playback.position)} / ${clock(playback.duration)}", style = MaterialTheme.typography.labelLarge)
        }
    }
}
