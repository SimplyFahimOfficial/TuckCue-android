package dev.tuckcue.app

import android.os.Bundle
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.capture.Importer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Records how long saving short text and links takes. A measurement, not a limit: emulators vary too much for one. */
@RunWith(AndroidJUnit4::class)
class CaptureLatencyTest {
    @Test
    fun shortTextAndLinkSaves(): Unit = runBlocking {
        TestLibrary().use { library ->
            val importer = Importer(targetContext, library.repository, {})
            val inputs = mapOf<String, (Int) -> String>(
                "text" to { "Synthetic thought number $it" },
                "link" to { "https://example.com/page/$it" },
            )
            for ((what, input) in inputs) {
                val millis = (0 until SAVES).map {
                    val start = System.nanoTime()
                    importer.saveText(input(it))
                    (System.nanoTime() - start) / 1_000_000
                }.sorted()
                val line = "capture latency, $what: p50 ${millis[SAVES / 2 - 1]} ms, p95 ${millis[SAVES * 95 / 100 - 1]} ms, n=$SAVES"
                Log.i("TCDBG", line)
                InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("stream", "\n$line") })
            }
            assertEquals(2 * SAVES, library.repository.items.all().size)
        }
    }

    private companion object {
        const val SAVES = 100
    }
}
