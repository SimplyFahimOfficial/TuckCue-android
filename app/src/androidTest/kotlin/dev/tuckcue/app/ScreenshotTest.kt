package dev.tuckcue.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.storage.Folder
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.ItemCollection
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.ui.MainViewModel
import dev.tuckcue.app.ui.Route
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate

/**
 * Pictures of the main screens with synthetic content, for review. It empties the library, so only
 * scripts/device-checks.sh runs it, on a disposable emulator. Android 9 has no night mode outside car
 * mode and failed to run this, so the pictures come from newer releases.
 */
@ScriptOnly
@SdkSuppress(minSdkVersion = 29)
@RunWith(AndroidJUnit4::class)
class ScreenshotTest {
    private val directory = File(InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")!!).apply {
        // Android 9 does not let a test create the app's external directory until the app has asked for it.
        targetContext.getExternalFilesDir(null)
        check(isDirectory || mkdirs()) { "Cannot create $this" }
    }

    private fun picture(): ByteArray {
        val bitmap = Bitmap.createBitmap(900, 500, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            val paint = Paint().apply { color = Color.BLACK; textSize = 56f; isAntiAlias = true }
            drawText("Exam timetable (synthetic)", 40f, 100f, paint)
            drawText("Physics  12/01/2027  10:00", 40f, 220f, paint)
            drawText("Chemistry  15/01/2027", 40f, 320f, paint)
        }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun seed(): Pair<Long, Long> = runBlocking {
        app.ready.await()
        val repository = app.repository
        repository.items.all().forEach { repository.delete(it.id) }
        repository.library.folders().forEach { repository.library.deleteFolder(it.id) }
        repository.library.collections().forEach { repository.library.deleteCollection(it.id) }
        val today = LocalDate.now().toEpochDay()
        val now = System.currentTimeMillis()
        suspend fun add(kind: Kind, title: String, body: String = "", due: Long? = null, url: String? = null) =
            repository.insert(
                Item(
                    kind = kind, title = title, titleEdited = true, body = body, dueDay = due, sourceUrl = url,
                    createdAt = now, analysisStatus = dev.tuckcue.app.storage.AnalysisStatus.LOCAL_COMPLETE, analyzedRevision = 1,
                ),
            )
        val study = repository.library.insert(Folder(name = "Study"))
        repository.library.insert(Folder(name = "Home"))
        val weekend = repository.library.insert(ItemCollection(name = "Weekend"))
        add(Kind.TASK, "Renew library card", due = today - 1)
        add(Kind.TASK, "Submit registration form", due = today)
        add(Kind.TASK, "Buy a notebook", due = today + 3)
        add(Kind.URL, "Lemon rice recipe", "https://example.com/lemon-rice", url = "https://example.com/lemon-rice")
        val note = add(
            Kind.NOTE, "Trip checklist",
            "## Before leaving\n- [x] Book tickets\n- [ ] Charge camera\n- Pack a **rain jacket**\n\nSee https://example.com/map",
        )
        repository.modify(note.id) { it.copy(folderId = study) }
        repository.library.join(weekend, note.id)
        val image = repository.attachments.write(picture().inputStream())
        val shot = add(Kind.IMAGE, "Exam timetable")
        repository.modify(shot.id) {
            it.copy(
                attachment = image.name, sizeBytes = image.size, mime = "image/png", sha256 = image.sha256,
                extractedText = "Exam timetable (synthetic)\nPhysics 12/01/2027 10:00", folderId = study,
            )
        }
        note.id to shot.id
    }

    private fun capture(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.waitForIdleSync()
        // Long enough for a slow emulator to finish loading a screen.
        Thread.sleep(4_000)
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }

    @Test
    fun captureTheMainScreens() {
        val (note, shot) = seed()
        val screens = listOf(
            "home" to Route.HOME, "library" to Route.LIBRARY, "tasks" to Route.TASKS,
            "note" to Route.item(note), "image" to Route.item(shot), "editor" to Route.edit(note), "settings" to Route.SETTINGS,
        )
        try {
            for (night in listOf("no" to "light", "yes" to "dark")) {
                shell("cmd uimode night ${night.first}")
                Thread.sleep(2_000)
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    for ((name, route) in screens) {
                        scenario.onActivity {
                            val model = androidx.lifecycle.ViewModelProvider(it)[MainViewModel::class.java]
                            model.tab(Route.HOME)
                            if (route != Route.HOME) {
                                if (route == Route.LIBRARY || route == Route.TASKS) model.tab(route) else model.open(route)
                            }
                        }
                        capture("$name-${night.second}")
                    }
                }
            }
            // The largest common text size, to check that nothing is clipped.
            shell("settings put system font_scale 1.3")
            Thread.sleep(2_000)
            ActivityScenario.launch(MainActivity::class.java).use { capture("home-dark-large-text") }
        } finally {
            shell("settings put system font_scale 1.0")
            shell("cmd uimode night no")
        }
    }
}
