package dev.tuckcue.app

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import dev.tuckcue.app.ui.MainViewModel
import dev.tuckcue.app.ui.TuckCueScreen
import dev.tuckcue.app.ui.TuckCueTheme

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Keeps note contents out of the recent-apps thumbnail without blocking screenshots.
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        setContent { TuckCueTheme { TuckCueScreen(viewModel) } }
    }
}
