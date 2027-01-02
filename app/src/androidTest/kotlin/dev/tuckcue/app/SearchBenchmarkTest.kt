package dev.tuckcue.app

import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.room3.RoomRawQuery
import androidx.room3.withWriteTransaction
import kotlinx.coroutines.flow.first
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.assistant.Assistant
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Entry
import dev.tuckcue.app.storage.Fact
import dev.tuckcue.app.storage.FactType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import kotlin.random.Random

/** 10,000 synthetic records through the real encrypted schema. Emulator numbers are not phone numbers. */
@RunWith(AndroidJUnit4::class)
class SearchBenchmarkTest {
    private val words = (
        "potato recipe cumin lamp desk exam timetable physics chemistry invoice receipt train ticket " +
            "library renewal meeting garden paint brush movie ticket flight hotel booking water filter " +
            "kheer dessert किताब खरीदना फीस जमा परीक्षा समय সময় বই কিনতে পরীক্ষা রসিদ বাজার"
        ).split(' ')

    @Test
    fun tenThousandRecords(): Unit = runBlocking {
        TestLibrary().use { library ->
            val repository = library.repository
            val random = Random(1)
            // A long tail of unique tokens keeps the vocabulary realistic for typo correction.
            fun sentence(n: Int) = List(n) { if (it % 7 == 6) "ref${random.nextInt(40_000)}" else words.random(random) }.joinToString(" ")

            // Saved today, so that a question about this year has something to find.
            val saved = System.currentTimeMillis() - RECORDS
            val start = SystemClock.elapsedRealtime()
            (0 until RECORDS).chunked(500).forEach { batch ->
                library.db.withWriteTransaction {
                    batch.forEach { i ->
                        // A few long documents, where finding the matching words costs most.
                        val long = if (i % 500 == 0) sentence(8_000) else ""
                        val item = repository.insert(
                            Item(kind = Kind.NOTE, title = sentence(5), body = sentence(60), extractedText = long, createdAt = saved + i),
                        )
                        // Typed entries, for the questions that filter by type.
                        if (i % 10 == 0) repository.knowledge.put(Entry(item.id, EntryType.RECIPE, updatedAt = saved + i))
                        if (i % 4 == 0) {
                            repository.items.addFacts(
                                listOf(
                                    Fact(itemId = item.id, type = FactType.AMOUNT, value = random.nextLong(100, 1_000_000), currency = "INR", quote = ""),
                                    Fact(itemId = item.id, type = FactType.DATE, value = LocalDate.of(2027, 1, 1).toEpochDay() + random.nextInt(365), quote = ""),
                                ),
                            )
                        }
                    }
                }
            }
            val indexingMillis = SystemClock.elapsedRealtime() - start
            val size = library.databaseFile.parentFile!!.listFiles { f -> f.name.startsWith(library.databaseName) }!!.sumOf { it.length() }
            Log.i(TAG, "BENCH device=${Build.MODEL} api=${Build.VERSION.SDK_INT} records=$RECORDS insertAndIndexMs=$indexingMillis dbBytes=$size")

            val queries = mapOf(
                "word" to "potato",
                "prefix" to "tim",
                "twoWords" to "exam physics",
                "hindi" to "परीक्षा",
                "bengali" to "পরীক্ষা",
                // Latin letters that find the Hindi and Bengali words through their sound keys.
                "romanised" to "pariksha",
                "rare" to "ref123",
                "amount" to "amount<500",
                "dateRange" to "after:2027-03-01 before:2027-03-07",
                "typo" to "recpie",
                "noMatch" to "qqqqqqq",
                // Many synonyms and narrower words, and a filter read from ordinary words.
                "broad" to "recipe for sweet food",
                "filtered" to "recipe notes saved this year",
            )
            for ((name, query) in queries) {
                // What the screen does: the Library's search and the matching text under each result.
                suspend fun screen() = Assistant(repository).library(query, PAGE).also { repository.snippets(it.query, it.items) }
                screen()
                val times = List(40) {
                    val from = System.nanoTime()
                    screen()
                    (System.nanoTime() - from) / 1e6
                }.sorted()
                val results = screen().items.size
                assertTrue("$name returned $results", if (name == "noMatch") results == 0 else results > 0)
                Log.i(TAG, "BENCH query=$name results=$results p50Ms=%.1f p95Ms=%.1f".format(times[19], times[37]))
                // Room for a slow shared emulator; the 250 ms product target is judged from the logged values.
                assertTrue("$name p95 ${times[37]}", times[37] < 750)
            }

            // The list before and after: 200 whole rows, against one page of the light projection.
            suspend fun time(block: suspend () -> Int): String {
                block()
                val times = List(20) {
                    val from = System.nanoTime()
                    block()
                    (System.nanoTime() - from) / 1e6
                }.sorted()
                return "p50Ms=%.1f p95Ms=%.1f".format(times[9], times[18])
            }
            val old = time { repository.items.search(RoomRawQuery("SELECT * FROM items WHERE deletedAt IS NULL ORDER BY createdAt DESC LIMIT 200")).size }
            Log.i(TAG, "BENCH list=before200FullRows $old")
            Log.i(TAG, "BENCH list=after60ProjectedRows " + time { repository.items.observePage(60).first().size })
            Log.i(TAG, "BENCH list=after960ProjectedRows " + time { repository.items.observePage(960).first().size })
            fun heap(): Long {
                Runtime.getRuntime().gc()
                return Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
            }
            val empty = heap()
            val full = repository.items.search(RoomRawQuery("SELECT * FROM items ORDER BY createdAt DESC LIMIT 200"))
            val withFull = heap()
            val light = repository.items.observePage(200).first()
            Log.i(TAG, "BENCH heapBytes full200=${withFull - empty} projected200=${heap() - withFull} rows=${full.size + light.size}")

            val rebuild = SystemClock.elapsedRealtime()
            repository.rebuildIndex()
            Log.i(TAG, "BENCH rebuildIndexMs=${SystemClock.elapsedRealtime() - rebuild}")
        }
    }

    private companion object {
        const val TAG = "TuckCueEvidence"
        const val RECORDS = 10_000
        /** The Library's first page. */
        const val PAGE = 60
    }
}
