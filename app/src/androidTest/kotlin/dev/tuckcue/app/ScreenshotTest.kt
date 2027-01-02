package dev.tuckcue.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import dev.tuckcue.app.storage.StudyCard
import dev.tuckcue.app.storage.SegmentKind
import dev.tuckcue.app.storage.SavedSearch
import dev.tuckcue.app.storage.RelationKind
import dev.tuckcue.app.storage.Relation
import dev.tuckcue.app.storage.PlanEntry
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.EntryStatus
import dev.tuckcue.app.storage.EntryFields
import dev.tuckcue.app.storage.Entry
import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.ChatTurn
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.AnalysisStatus
import android.graphics.pdf.PdfDocument
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.storage.Folder
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.ItemCollection
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.ui.MainViewModel
import dev.tuckcue.app.ui.MediaViewModel
import dev.tuckcue.app.analysis.Part
import dev.tuckcue.app.analysis.Selection
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import android.content.Intent
import dev.tuckcue.app.assistant.AssistantViewModel
import dev.tuckcue.app.capture.ShareActivity
import org.junit.Rule
import dev.tuckcue.app.ui.Route
import dev.tuckcue.app.ui.TasksTab
import dev.tuckcue.app.analysis.AiExtraction
import dev.tuckcue.app.analysis.AiFact
import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.sources.Recipe
import dev.tuckcue.app.storage.AiResult
import dev.tuckcue.app.storage.LinkState
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.Source
import kotlinx.serialization.json.Json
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
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val welcomed = Welcomed()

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
                    createdAt = now, analysisStatus = AnalysisStatus.LOCAL_COMPLETE, analyzedRevision = 1,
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
        val bill = add(Kind.NOTE, "Electricity bill", "Pay ₹1,250 by ${LocalDate.now().plusDays(4)}. Help: help@example.org")
        add(Kind.NOTE, "Passport", "Renew before the passport expires on ${LocalDate.now().plusDays(40)}.")
        repository.refreshFacts(note.id)
        repository.refreshFacts(bill.id)
        repository.items.all().filter { it.title == "Passport" }.forEach { repository.refreshFacts(it.id) }
        seedOnline()
        note.id to bill.id
    }

    /** A retrieved recipe link, an AI result and an import, all written directly: nothing is sent or fetched. */
    private suspend fun seedOnline() {
        val repository = app.repository
        val now = System.currentTimeMillis()
        val today = LocalDate.now().toEpochDay()
        // Cloud mode so the screens show their controls. There is no key, so nothing can leave.
        app.online.settings.mode = NetworkMode.CLOUD
        app.online.settings.provider = ProviderId.GROQ
        val url = "https://example.com/lemon-rice"
        val link = repository.items.all().single { it.sourceUrl == url }
        repository.modify(link.id) { it.copy(privacy = Privacy.PUBLIC, createdAt = System.currentTimeMillis() + 60_000) }
        val image = repository.attachments.write(picture().inputStream())
        val recipe = Recipe(
            "Lemon rice", listOf("1 cup rice", "1 lemon", "1 tsp mustard seeds"),
            listOf("Cook the rice.", "Temper the mustard seeds.", "Fold in lemon juice."), "2", 25,
        )
        repository.putSource(
            Source(
                link.id, LinkState.ARTICLE, url = url, title = "Lemon rice (synthetic)", siteName = "Example Kitchen",
                author = "A. Cook", published = "2027-01-02", readingMinutes = 2,
                description = "A quick synthetic recipe for testing.",
                article = "# Before you start\nRinse the rice well. Use fresh lemons for the best flavour.\n- Serve warm.",
                recipe = Json.encodeToString(Recipe.serializer(), recipe), imageFile = image.name, fetchedAt = System.currentTimeMillis(),
            ),
        )
        val extraction = AiExtraction(
            shortSummary = "A 25 minute lemon rice for two.", category = "recipe", language = "en", tags = listOf("rice", "quick"),
            facts = listOf(
                AiFact("keypoint", "Rinse the rice first", quote = "Rinse the rice well"),
                AiFact("task", "Buy fresh lemons", quote = "Use fresh lemons"),
            ),
            unresolved = listOf("No cooking time for the rice itself"),
        )
        repository.online.put(
            AiResult(
                link.id, 1, "GROQ", "openai/gpt-oss-20b", 2, "synthetic", auto = false, excerpt = false, truncated = false,
                dropped = 0, json = Json.encodeToString(AiExtraction.serializer(), extraction), createdAt = System.currentTimeMillis(),
            ),
        )
        // Short, so the AI section is on screen without scrolling.
        val meeting = repository.insert(
            Item(
                kind = Kind.TEXT, title = "Workshop notice", body = "Workshop on 5 January 2027. Bring a laptop. Fee ₹200.",
                privacy = Privacy.PREVIEW, createdAt = System.currentTimeMillis(), analysisStatus = AnalysisStatus.LOCAL_COMPLETE,
                analyzedRevision = 1,
            ),
        )
        val summary = AiExtraction(
            shortSummary = "A workshop on 5 January 2027 with a ₹200 fee.", category = "event", language = "en",
            facts = listOf(
                AiFact("task", "Bring a laptop", quote = "Bring a laptop"),
                AiFact("amount", "Fee", "200", "INR", quote = "Fee ₹200"),
            ),
        )
        repository.online.put(
            AiResult(
                meeting.id, 1, "GROQ", "openai/gpt-oss-20b", 2, "synthetic", auto = false, excerpt = false, truncated = false,
                dropped = 0, json = Json.encodeToString(AiExtraction.serializer(), summary), createdAt = System.currentTimeMillis(),
            ),
        )
        val knowledge = repository.knowledge
        val recording = repository.media(wav(12), Kind.AUDIO, "audio/wav", "Lecture recording")
        knowledge.insert(ContentSegment(itemId = recording.id, kind = SegmentKind.TRANSCRIPT, startMs = 0, endMs = 5_000, text = "Today we cover acids and bases.", source = "GroqCloud", createdAt = 1))
        knowledge.insert(ContentSegment(itemId = recording.id, kind = SegmentKind.TRANSCRIPT, startMs = 5_000, endMs = 12_000, text = "Revise chapter four before Friday.", source = "GroqCloud", uncertain = true, createdAt = 1))
        repository.media(document(), Kind.PDF, "application/pdf", "Course handout")
        val film = repository.insert(Item(kind = Kind.NOTE, title = "The Synthetic Voyage", body = "Recommended by a friend.", createdAt = now))
        knowledge.put(Entry(film.id, EntryType.MOVIE, EntryStatus.WANT, EntryFields.write(mapOf("creator" to "A. Director", "year" to "2026")), "Typed by you", now))
        knowledge.insert(Relation(fromId = film.id, toId = link.id, kind = RelationKind.RELATED, createdAt = now))
        knowledge.insert(StudyCard(itemId = recording.id, front = "What turns litmus red?", back = "An acid.", dueDay = today, createdAt = now))
        knowledge.insert(PlanEntry(plan = "Meals", itemId = link.id, day = today, note = "Dinner"))
        knowledge.insert(PlanEntry(plan = "Meals", day = today + 1, note = "Use leftover rice", done = true))
        knowledge.insert(SavedSearch(name = "Films to watch", query = "entry:movie status:want"))
        knowledge.insert(ChatTurn(question = "what tasks are due today?", answer = "1 task is due today: Submit registration form.", sources = repository.items.all().first { it.title == "Submit registration form" }.uuid, origin = "On this phone", createdAt = now))
        repository.insert(
            Item(
                kind = Kind.FILE, title = "Scan that did not copy", createdAt = now, captureStatus = CaptureStatus.FAILED,
                analysisStatus = AnalysisStatus.UNSUPPORTED, analysisNote = "Not enough free storage. Free some space and share it again.",
            ),
        )
        val broken = repository.insert(
            Item(kind = Kind.URL, title = "Unreachable page", body = "https://example.com/missing", sourceUrl = "https://example.com/missing", createdAt = now),
        )
        repository.putSource(Source(broken.id, LinkState.FAILED, "The page no longer exists (404).", "https://example.com/missing"))
        app.online.imports.start(
            "bookmarks.html", app.online.imports.preview("https://example.org/a\nhttps://example.org/b\n$url").candidates,
        )
        app.online.imports.save()
    }

    private fun recipeLink(): Long = runBlocking {
        app.repository.items.all().first { it.sourceUrl == "https://example.com/lemon-rice" }.id
    }

    private fun titled(title: String): Long = runBlocking { app.repository.items.all().first { it.title == title }.id }

    /** Two pages of synthetic text. */
    private fun document(): ByteArray {
        val pdf = PdfDocument()
        listOf("Handout page one: acids and bases.", "Handout page two: salts and indicators.").forEachIndexed { index, line ->
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(595, 842, index + 1).create())
            page.canvas.drawText(line, 50f, 100f, Paint().apply { textSize = 24f })
            pdf.finishPage(page)
        }
        return ByteArrayOutputStream().also { pdf.writeTo(it); pdf.close() }.toByteArray()
    }

    /** What a new owner sees, and what Offline mode says on a link. */
    private fun captureEmpty(night: String) {
        runBlocking {
            app.ready.await()
            val repository = app.repository
            repository.items.all().forEach { repository.delete(it.id) }
            // The other tests here leave these behind, which pushes the empty state out of a lazy list.
            repository.library.folders().forEach { repository.library.deleteFolder(it.id) }
            repository.library.collections().forEach { repository.library.deleteCollection(it.id) }
            repository.knowledge.savedSearches().forEach { repository.knowledge.dropSearch(it.id) }
            repository.knowledge.planEntries().forEach { repository.knowledge.dropPlanEntry(it.id) }
            repository.knowledge.clearTurns()
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val shows = listOf("Nothing saved yet.", "Nothing saved yet.", "No tasks.", "No plans yet.", "Answers come from your library")
            for ((route, expected) in TABS.zip(shows)) {
                scenario.onActivity { androidx.lifecycle.ViewModelProvider(it)[MainViewModel::class.java].tab(route) }
                capture("empty-$route-$night", expected)
            }
        }
    }

    private fun workshop(): Long = runBlocking { app.repository.items.all().first { it.title == "Workshop notice" }.id }

    private companion object {
        val TABS = listOf(Route.HOME, Route.LIBRARY, Route.TASKS, Route.PLAN, Route.ASSISTANT)
    }

    /** [expected] is text only the loaded screen shows, so an error or a spinner fails the run. */
    private fun capture(name: String, expected: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.waitForIdleSync()
        compose.waitUntil("$name shows \"$expected\"", 30_000) {
            compose.onAllNodesWithText(expected, substring = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        // Long enough for a slow emulator to finish loading a screen.
        Thread.sleep(4_000)
        compose.waitForIdle()
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }

    /** Runs [block] once in light and once in dark, with a fresh activity for it to use. */
    private fun inBothThemes(block: (night: String) -> Unit) {
        try {
            for ((mode, name) in listOf("no" to "light", "yes" to "dark")) {
                shell("cmd uimode night $mode")
                Thread.sleep(2_000)
                block(name)
            }
        } finally {
            shell("cmd uimode night no")
        }
    }

    /** Opens the app, lets [set] choose what it shows, and hands over for the pictures. */
    private fun show(set: (MainViewModel) -> Unit, then: (ActivityScenario<MainActivity>) -> Unit) =
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { set(androidx.lifecycle.ViewModelProvider(it)[MainViewModel::class.java]) }
            then(scenario)
        }

    private fun tap(text: String) = compose.onNodeWithText(text).performClick()

    /** A task with a start day, a blocker and a field of the owner's own, and two copies of one note. */
    private fun seedOthers(): Long = runBlocking {
        val repository = app.repository
        val today = LocalDate.now().toEpochDay()
        val now = System.currentTimeMillis()
        val task = repository.insert(Item(kind = Kind.TASK, title = "Assemble the bookshelf", createdAt = now, dueDay = today + 5))
        repository.setStart(task.id, today + 2)
        repository.block(task.id, titled("Buy a notebook"), now)
        repository.setCustom(task.id, "Room", "Study")
        val weekend = repository.library.collections().single { it.name == "Weekend" }
        repository.setCollectionCover(weekend.id, cover())
        repository.library.join(weekend.id, titled("Lemon rice recipe"))
        repository.setCover(titled("The Synthetic Voyage"), cover())
        repeat(2) { repository.insert(Item(kind = Kind.NOTE, title = "Library hours", body = "Open nine to five on weekdays.", createdAt = now)) }
        repository.knowledge.insert(PlanEntry(plan = "Pantry", note = "2 kg rice"))
        task.id
    }

    private fun cover(): ByteArray {
        val bitmap = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.rgb(6, 78, 59))
            drawCircle(460f, 120f, 70f, Paint().apply { color = Color.rgb(198, 246, 107); isAntiAlias = true })
        }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
    }

    @Test
    fun captureTheOtherScreens() {
        seed()
        val task = seedOthers()
        val weekend = runBlocking { app.repository.library.collections().single { it.name == "Weekend" }.id }
        inBothThemes { night ->
            show({ it.welcome.value = true }) { capture("onboarding-$night", "Welcome to TuckCue") }
            show({}) {
                capture("fab-home-$night", "Recently saved")
                compose.onNodeWithContentDescription("Create").performClick()
                capture("create-menu-$night", "Plan entry")
            }
            show({ if (!it.grid.value) it.toggleGrid() }) {
                capture("grid-$night", "Recently saved")
                it.onActivity { activity -> androidx.lifecycle.ViewModelProvider(activity)[MainViewModel::class.java].toggleGrid() }
            }
            show({ it.open(Route.item(task)) }) { capture("task-detail-$night", "Blocked by: Buy a notebook") }
            show({ it.open(Route.collection(weekend)) }) {
                capture("collection-$night", "Lemon rice recipe")
                tap("Arrange items")
                capture("collection-order-$night", "Up")
            }
            show({ it.open(Route.DUPLICATES) }) {
                capture("duplicates-$night", "Merge these 2")
                tap("Merge these 2")
                capture("merge-preview-$night", "This cannot be undone")
            }
            show({ it.tab(Route.PLAN) }) { capture("pantry-$night", "2 kg rice") }
            show({ it.open(Route.item(recipeLink())) }) {
                compose.waitUntil(30_000) {
                    compose.onAllNodesWithText("Make grocery list").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Make grocery list").performScrollTo().performClick()
                capture("grocery-$night", "Servings")
            }
            show({ it.open(Route.STUDY) }) {
                capture("study-question-$night", "What turns litmus red?")
                tap("Show answer")
                capture("study-answer-$night", "An acid.")
            }
            show({ it.open(Route.SETTINGS) }) {
                compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Export encrypted backup"))
                tap("Export encrypted backup")
                capture("backup-$night", "Protect this backup")
            }
            show({ it.tab(Route.LIBRARY); it.search("notes about trip") }) { capture("search-chips-$night", "type: note") }
            show({ it.tab(Route.ASSISTANT) }) {
                it.onActivity { activity ->
                    androidx.lifecycle.ViewModelProvider(activity)[AssistantViewModel::class.java].ask("what tasks are due today?")
                }
                capture("assistant-result-$night", "Understood as")
            }
            val share = Intent(targetContext, ShareActivity::class.java).setAction(Intent.ACTION_SEND)
                .setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Synthetic ticket number $night 4821")
            ActivityScenario.launch<ShareActivity>(share).use { capture("share-sheet-$night", "Saved to TuckCue") }
        }
    }

    /** The largest font size Android offers, on the screens used most. */
    @Test
    fun captureTheLargestText() {
        val (note, _) = seed()
        val task = seedOthers()
        val screens = listOf(
            // Lazy lists only compose what fits, and little does at this size.
            Triple("home", Route.HOME, "Today"), Triple("library", Route.LIBRARY, "Filter and sort"),
            Triple("tasks", Route.TASKS, "Add a task"), Triple("plan", Route.PLAN, "Meals"),
            Triple("ask", Route.ASSISTANT, "Answers come from your library"),
            Triple("note", Route.item(note), "Before leaving"), Triple("task-detail", Route.item(task), "Blocked by: Buy a notebook"),
            Triple("editor", Route.edit(note), "Before leaving"), Triple("settings", Route.SETTINGS, "Intelligence settings"),
        )
        try {
            shell("settings put system font_scale 2.0")
            Thread.sleep(2_000)
            for ((name, route, expected) in screens) {
                show({
                    it.tab(Route.HOME)
                    if (route != Route.HOME) {
                        if (route in TABS) it.tab(route) else it.open(route)
                    }
                }) { capture("$name-xl", expected) }
            }
        } finally {
            shell("settings put system font_scale 1.0")
        }
    }

    @Test
    fun captureTheMainScreens() {
        for ((mode, name) in listOf("no" to "light", "yes" to "dark")) {
            shell("cmd uimode night $mode")
            Thread.sleep(2_000)
            captureEmpty(name)
        }
        val (note, bill) = seed()
        val shot = runBlocking { app.repository.items.all().single { it.kind == Kind.IMAGE }.id }
        val month = java.time.format.DateTimeFormatter.ofPattern("LLLL yyyy").format(LocalDate.now())
        // Name, route and a text the loaded screen shows.
        val screens = listOf(
            Triple("home", Route.HOME, "Today"), Triple("library", Route.LIBRARY, "Weekend"),
            Triple("search", Route.LIBRARY, "Passport"), Triple("tasks", Route.TASKS, "Renew library card"),
            Triple("review", Route.TASKS, "Remind me"), Triple("calendar", Route.TASKS, month),
            Triple("note", Route.item(note), "Before leaving"), Triple("bill", Route.item(bill), "help@example.org"),
            Triple("image", Route.item(shot), "Exam timetable"), Triple("editor", Route.edit(note), "Before leaving"),
            Triple("settings", Route.SETTINGS, "Intelligence settings"), Triple("link", Route.item(recipeLink()), "Example Kitchen"),
            Triple("reader", Route.reader(recipeLink()), "Lemon rice (synthetic)"),
            Triple("analyse", Route.analyse(recipeLink()), "To GroqCloud"), Triple("intelligence", Route.INTELLIGENCE, "Mode"),
            Triple("import", Route.IMPORT, "Paste links"), Triple("summary", Route.item(workshop()), "A workshop on 5 January"),
            Triple("audio", Route.media(titled("Lecture recording")), "Today we cover acids"),
            Triple("pdf", Route.pdf(titled("Course handout")), "Page 1 of 2"),
            Triple("send", Route.sendMedia(titled("Lecture recording")), "Send to GroqCloud"),
            Triple("record", Route.RECORD, "Start recording"), Triple("plan", Route.PLAN, "Meals"),
            Triple("study", Route.STUDY, "What turns litmus red?"), Triple("films", Route.type("MOVIE"), "The Synthetic Voyage"),
            Triple("film", Route.item(titled("The Synthetic Voyage")), "Recommended by a friend"),
            Triple("ask", Route.ASSISTANT, "Answers come from your library"),
            Triple("failed", Route.item(titled("Scan that did not copy")), "Pick the file again"),
            Triple("unreachable", Route.item(titled("Unreachable page")), "The page no longer exists"),
        )
        try {
            for (night in listOf("no" to "light", "yes" to "dark")) {
                shell("cmd uimode night ${night.first}")
                Thread.sleep(2_000)
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    for ((name, route, expected) in screens) {
                        scenario.onActivity {
                            val model = androidx.lifecycle.ViewModelProvider(it)[MainViewModel::class.java]
                            model.tab(Route.HOME)
                            model.search(if (name == "search") "pa" else "")
                            model.tasksTab.value = when (name) {
                                "review" -> TasksTab.REVIEW
                                "calendar" -> TasksTab.CALENDAR
                                else -> TasksTab.LIST
                            }
                            if (name == "send") {
                                // The review screen shows what was chosen on the media screen; the recording is the item's own file.
                                androidx.lifecycle.ViewModelProvider(it)[MediaViewModel::class.java].sending = Selection(0, Part.AUDIO)
                            }
                            if (route != Route.HOME) {
                                if (route in TABS) model.tab(route) else model.open(route)
                            }
                        }
                        capture("$name-${night.second}", expected)
                    }
                }
            }
            // The largest common text size, to check that nothing is clipped.
            shell("settings put system font_scale 1.3")
            Thread.sleep(2_000)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                capture("home-dark-large-text", "Today")
                scenario.onActivity {
                    androidx.lifecycle.ViewModelProvider(it)[MainViewModel::class.java].open(Route.item(workshop()))
                }
                capture("summary-dark-large-text", "A workshop on 5 January")
            }
            runBlocking { app.online.setMode(NetworkMode.OFFLINE) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { androidx.lifecycle.ViewModelProvider(it)[MainViewModel::class.java].open(Route.item(recipeLink())) }
                capture("offline-link-dark-large-text", "Lemon rice recipe")
            }
            // Landscape, for the wide layout.
            shell("settings put system font_scale 1.0")
            InstrumentationRegistry.getInstrumentation().uiAutomation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_90)
            ActivityScenario.launch(MainActivity::class.java).use { capture("home-dark-landscape", "Today") }
        } finally {
            InstrumentationRegistry.getInstrumentation().uiAutomation.setRotation(android.app.UiAutomation.ROTATION_UNFREEZE)
            runBlocking { app.online.setMode(NetworkMode.OFFLINE) }
            shell("settings put system font_scale 1.0")
            shell("cmd uimode night no")
        }
    }
}
