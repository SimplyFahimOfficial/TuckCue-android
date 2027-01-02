package dev.tuckcue.app

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import dev.tuckcue.app.ui.MainViewModel
import dev.tuckcue.app.ui.Route
import dev.tuckcue.app.ui.TuckCueScreen
import dev.tuckcue.app.ui.TuckCueTheme

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Keeps note contents out of the recent-apps thumbnail without blocking screenshots.
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        if (savedInstanceState == null) openFrom(intent)
        setContent { TuckCueTheme { TuckCueScreen(viewModel) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openFrom(intent)
    }

    /**
     * A reminder notification carries the id of its item, never its content. Shortcuts and the widget
     * name a screen; the activity is exported, so only these names do anything.
     */
    private fun openFrom(intent: Intent) {
        // Reopening from recent apps delivers the old intent again.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val item = intent.getLongExtra(EXTRA_ITEM, 0)
        if (item > 0) viewModel.open(Route.item(item))
        when (intent.getStringExtra(EXTRA_ROUTE)) {
            "note" -> viewModel.open(Route.edit(0))
            "task" -> viewModel.newTask()
            "record" -> viewModel.open(Route.RECORD)
            "ask" -> viewModel.tab(Route.ASSISTANT)
            "study" -> viewModel.open(Route.STUDY)
        }
    }

    override fun onStart() {
        super.onStart()
        (application as App).lock.foreground()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) (application as App).lock.background()
    }

    companion object {
        const val EXTRA_ITEM = "item"
        const val EXTRA_ROUTE = "route"
    }
}
