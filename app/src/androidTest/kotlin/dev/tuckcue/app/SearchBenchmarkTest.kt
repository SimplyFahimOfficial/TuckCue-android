package dev.tuckcue.app

import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.room3.withWriteTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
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
            "किताब खरीदना फीस जमा परीक्षा समय সময় বই কিনতে পরীক্ষা রসিদ বাজার"
        ).split(' ')

    @Test
    fun tenThousandRecords(): Unit = runBlocking {
        TestLibrary().use { library ->
            val repository = library.repository
            val random = Random(1)
            // A long tail of unique tokens keeps the vocabulary realistic for typo correction.
            fun sentence(n: Int) = List(n) { if (it % 7 == 6) "ref${random.nextInt(40_000)}" else words.random(random) }.joinToString(" ")

            val start = SystemClock.elapsedRealtime()
            (0 until RECORDS).chunked(500).forEach { batch ->
                library.db.withWriteTransaction {
                    batch.forEach { i ->
                        val item = repository.insert(
                            Item(kind = Kind.NOTE, title = sentence(5), body = sentence(60), createdAt = i.toLong()),
                        )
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
                "rare" to "ref123",
                "amount" to "amount<500",
                "dateRange" to "after:2027-03-01 before:2027-03-07",
                "typo" to "recpie",
                "noMatch" to "qqqqqqq",
            )
            for ((name, query) in queries) {
                repository.search(query)
                val times = List(40) {
                    val from = System.nanoTime()
                    repository.search(query)
                    (System.nanoTime() - from) / 1e6
                }.sorted()
                val results = repository.search(query).second.size
                assertTrue("$name returned $results", if (name == "noMatch") results == 0 else results > 0)
                Log.i(TAG, "BENCH query=$name results=$results p50Ms=%.1f p95Ms=%.1f".format(times[19], times[37]))
                // A sanity ceiling only; the 250 ms product target is judged from the logged values.
                assertTrue("$name p95 ${times[37]}", times[37] < 3_000)
            }

            val rebuild = SystemClock.elapsedRealtime()
            repository.rebuildIndex()
            Log.i(TAG, "BENCH rebuildIndexMs=${SystemClock.elapsedRealtime() - rebuild}")
        }
    }

    private companion object {
        const val TAG = "TuckCueEvidence"
        const val RECORDS = 10_000
    }
}
