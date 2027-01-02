package dev.tuckcue.app

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.assistant.ResurfacingPrefs
import dev.tuckcue.app.planning.Organizer
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.tasks.Briefing
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

/** Each kind of notification has its own channel, and the lock hides names whichever was used. */
@RunWith(AndroidJUnit4::class)
class NotificationChannelTest {
    private val manager = targetContext.getSystemService(NotificationManager::class.java)

    private fun posted() = manager.activeNotifications.find { it.id == -1 }?.notification

    private fun reset() {
        app.lock.set(false)
        targetContext.getSharedPreferences("resurfacing", Context.MODE_PRIVATE).edit().clear().commit()
        Briefing.set(targetContext, false)
        Briefing.setStudy(targetContext, false)
        targetContext.getSharedPreferences("briefing", Context.MODE_PRIVATE).edit().clear().commit()
        manager.cancel(-1)
    }

    @Test
    fun theStudyReminderIsOffByDefaultOnItsOwnChannelAndNamesNothing(): Unit = runBlocking {
        app.ready.await()
        if (Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(targetContext.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        reset()
        fun studying() = manager.activeNotifications.find { it.id == -2 }?.notification
        TestLibrary().use { library ->
            try {
                val item = library.repository.insert(Item(kind = Kind.NOTE, title = "Synthetic deck", createdAt = 1))
                val day = LocalDate.of(2031, 3, 10)
                Organizer(library.repository).addCard(item.id, "Synthetic question", "Synthetic answer", day.toEpochDay(), 1)
                assertFalse(Briefing.studyOn(targetContext))
                Briefing.deliver(targetContext, library.db, day.atTime(9, 0))
                assertNull(studying())

                Briefing.setStudy(targetContext, true)
                Briefing.deliver(targetContext, library.db, day.atTime(9, 0))
                eventually { studying() != null }
                assertEquals("study", studying()!!.channelId)
                // The alert of reminder 1 has the same request code and screen; they must stay two intents.
                val reminderOne = PendingIntent.getActivity(
                    targetContext, 1, Intent(targetContext, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                assertNotEquals(reminderOne, studying()!!.contentIntent)
                assertEquals("1 study card is due.", studying()!!.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
                // It is the only thing asked for, so nothing else is posted.
                assertNull(posted())

                // Quiet hours hold it back.
                manager.cancel(-2)
                eventually { studying() == null }
                ResurfacingPrefs(targetContext).on = true
                Briefing.deliver(targetContext, library.db, day.plusDays(1).atTime(23, 0))
                kotlinx.coroutines.delay(1_000)
                assertNull(studying())
            } finally {
                manager.cancel(-2)
                reset()
            }
        }
    }

    @Test
    fun theWeeklySummaryAndTheDailyCountsUseTheirOwnChannels(): Unit = runBlocking {
        app.ready.await()
        if (Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(targetContext.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        reset()
        TestLibrary().use { library ->
            try {
                library.repository.insert(Item(kind = Kind.NOTE, title = "Synthetic forgotten", createdAt = 1))
                ResurfacingPrefs(targetContext).apply {
                    on = true
                    weekly = true
                }
                Briefing.set(targetContext, false)
                val day = LocalDate.of(2031, 3, 10)
                Briefing.deliver(targetContext, library.db, day.atTime(9, 0))
                eventually { posted()?.channelId == "resurfacing" }

                // Turning the lock on takes the named summary down.
                app.lock.set(true, 0)
                eventually { posted() == null }

                // While locked, what is posted names nothing and shows no text on the lock screen.
                // A second item, since one just shown is not suggested again.
                library.repository.insert(Item(kind = Kind.NOTE, title = "Synthetic forgotten later", createdAt = 1))
                Briefing.deliver(targetContext, library.db, day.plusDays(7).atTime(9, 0))
                eventually { posted() != null }
                val text = posted()!!.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
                assertFalse(text, "Synthetic forgotten" in text)
                assertNull(posted()!!.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT))

                reset()
                ResurfacingPrefs(targetContext).weekly = false
                Briefing.set(targetContext, true)
                val today = day.plusDays(20)
                library.repository.insert(Item(kind = Kind.TASK, title = "t", createdAt = 1, dueDay = today.toEpochDay()))
                Briefing.deliver(targetContext, library.db, today.atTime(9, 0))
                eventually { posted()?.channelId == "briefing" }
            } finally {
                reset()
            }
        }
    }
}
