package dev.tuckcue.app

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.assistant.Assistant
import dev.tuckcue.app.assistant.Interpreter
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.Entry
import dev.tuckcue.app.storage.EntryFields
import dev.tuckcue.app.storage.EntryStatus
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Tags
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import kotlin.random.Random

/**
 * How well Library search and Ask find what an owner means, on a synthetic library. It measures and does
 * not gate: results go to logcat. `-e evalFile <device path>` runs another query file on the same items.
 */
@RunWith(AndroidJUnit4::class)
class RetrievalEvaluationTest {
    @Serializable
    private data class Spec(
        val key: String, val kind: Kind, val title: String, val body: String = "", val url: String? = null,
        val extracted: String = "", val tags: List<String> = emptyList(), val type: EntryType? = null,
        val status: EntryStatus? = null, val fields: Map<String, String> = emptyMap(), val dueInDays: Long? = null,
        val createdDaysAgo: Long? = null, val created: String? = null, val completedDaysAgo: Long? = null,
    )

    @Serializable
    private data class Query(val category: String, val query: String, val expected: List<String>, val previous: String? = null)

    private class Result(val query: Query, val returned: List<String>) {
        private val hits = returned.count { it in query.expected }.toDouble()
        val recall get() = hits / query.expected.size
        /** Over what was returned, so a short exact list is not penalised; returning nothing scores 0. */
        val precision get() = if (returned.isEmpty()) 0.0 else hits / returned.size
        val right get() = if (query.expected.isEmpty()) returned.isEmpty() else recall == 1.0 && precision == 1.0
    }

    @Test
    fun measureLibrarySearchAndAsk(): Unit = runBlocking {
        val items = Json.decodeFromString<List<Spec>>(asset("retrieval/items.json"))
        val file = InstrumentationRegistry.getArguments().getString("evalFile")
        val queries = Json.decodeFromString<List<Query>>(
            if (file == null) asset("retrieval/dev.json") else {
                require(Regex("[\\w./-]+").matches(file)) { "Unsupported evalFile path" }
                // Read as the shell user: the app may not open /data/local/tmp itself.
                shell("cat $file")
            },
        )
        val keys = items.map { it.key }.toSet()
        assertEquals("duplicate item keys", items.size, keys.size)
        assertTrue("no items or queries", items.isNotEmpty() && queries.isNotEmpty())
        queries.forEach {
            assertTrue("unknown expected key in ${it.query}", keys.containsAll(it.expected))
            assertEquals("only negatives expect nothing: ${it.query}", it.category == "negative", it.expected.isEmpty())
        }

        TestLibrary().use { library ->
            val repository = library.repository
            val today = LocalDate.now()
            val now = System.currentTimeMillis()
            val zone = ZoneId.systemDefault()
            fun noon(day: LocalDate) = day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            val keyOf = items.withIndex().associate { (index, spec) ->
                val created = when {
                    spec.created != null -> noon(LocalDate.parse(spec.created))
                    spec.createdDaysAgo == 0L -> now
                    // Unstated ages are old enough to stay out of "recent" questions.
                    else -> noon(today.minusDays(spec.createdDaysAgo ?: (40L + index)))
                }
                val item = repository.insert(
                    Item(
                        kind = spec.kind, title = spec.title, body = spec.body, sourceUrl = spec.url,
                        extractedText = spec.extracted, userTags = Tags.store(spec.tags), createdAt = created,
                        dueDay = spec.dueInDays?.let { today.toEpochDay() + it }, analysisStatus = AnalysisStatus.LOCAL_COMPLETE,
                    ),
                )
                repository.refreshFacts(item.id)
                spec.type?.let {
                    repository.knowledge.put(Entry(item.id, it, spec.status, fields = EntryFields.write(spec.fields), updatedAt = created))
                    repository.refreshIndex(item.id)
                }
                spec.completedDaysAgo?.let { repository.setDone(item.id, true, noon(today.minusDays(it))) }
                item.id to spec.key
            }

            val assistant = Assistant(repository, random = Random(1))
            val search = queries.map { query ->
                Result(query, repository.search(query.query, TOP).second.take(TOP).map { keyOf.getValue(it.id) })
            }
            val ask = queries.map { query ->
                val previous = query.previous?.let { assistant.answer(Interpreter.interpret(it, today)).request }
                val answer = assistant.answer(Interpreter.interpret(query.query, today, previous))
                Result(query, answer.hits.map { keyOf.getValue(it.item.id) }.distinct().take(TOP))
            }

            Log.i(TAG, "EVAL file=${file ?: "dev.json"} items=${items.size} queries=${queries.size}")
            report("library", search)
            report("ask", ask)
        }
    }

    private fun report(path: String, results: List<Result>) {
        fun line(name: String, rows: List<Result>) {
            val (negative, positive) = rows.partition { it.query.expected.isEmpty() }
            val parts = mutableListOf("EVAL path=$path category=$name n=${rows.size}")
            if (positive.isNotEmpty()) {
                parts += "recall@$TOP=%.3f precision@$TOP=%.3f".format(positive.map { it.recall }.average(), positive.map { it.precision }.average())
            }
            if (negative.isNotEmpty()) {
                parts += "correctlyNothing=%.3f (%d/%d)".format(
                    negative.count { it.right }.toDouble() / negative.size, negative.count { it.right }, negative.size,
                )
            }
            Log.i(TAG, parts.joinToString(" "))
        }
        results.groupBy { it.query.category }.forEach { (category, rows) -> line(category, rows) }
        line("OVERALL", results)
        results.filterNot { it.right }.forEach {
            val after = it.query.previous?.let { previous -> " after=\"$previous\"" }.orEmpty()
            Log.i(TAG, "EVAL-FAIL path=$path category=${it.query.category} query=\"${it.query.query}\"$after expected=${it.query.expected} returned=${it.returned}")
        }
    }

    private fun asset(name: String) =
        InstrumentationRegistry.getInstrumentation().context.assets.open(name).bufferedReader().use { it.readText() }

    private companion object {
        const val TAG = "TuckCueEvidence"
        const val TOP = 10
    }
}
