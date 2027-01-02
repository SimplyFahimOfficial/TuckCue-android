package dev.tuckcue.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.search.Multilingual
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Cross-script search through the packaged SQLite's FTS5. */
@RunWith(AndroidJUnit4::class)
class TransliteratedSearchTest {
    private val library = TestLibrary()
    private val repository get() = library.repository

    @After fun tearDown() = library.close()

    private suspend fun add(title: String, body: String) = repository.insert(Item(kind = Kind.NOTE, title = title, body = body, createdAt = 1))

    private suspend fun titles(query: String) = repository.search(query).second.map { it.title }.toSet()

    @Test
    fun romanisedAndNativeSpellingsFindEachOther(): Unit = runBlocking {
        add("hindi", "आलू पराठा और परीक्षा")
        add("bengali", "আলু পোস্ত, পরীক্ষা")
        add("latin", "aloo tikki and a new kitab")
        add("book", "किताब खरीदना है")
        for (query in listOf("aloo", "alu", "आलू", "আলু", "potato")) assertEquals(query, setOf("hindi", "bengali", "latin"), titles(query))
        assertEquals(setOf("hindi", "bengali"), titles("pariksha"))
        assertEquals(setOf("book"), titles("kharidna"))
        assertEquals(setOf("book", "latin"), titles("किताब"))
        // Mixed scripts in one query.
        assertEquals(setOf("hindi"), titles("aloo परीक्षा paratha"))
        val (query, results) = repository.search("pariksha")
        val snippet = repository.snippets(query, results).values.first()
        assertTrue(snippet.highlights.isNotEmpty())
    }

    @Test
    fun typoCorrectionStillWorksAndNeverProposesSoundKeys(): Unit = runBlocking {
        add("cooking", "recipe with आलू")
        val (query, results) = repository.search("recpie")
        assertEquals(1, results.size)
        assertTrue("recipe" in query.matched)
        // The sound key of the typed word is searched; none from the index is offered as a correction of it.
        val offered = query.matched - Multilingual.expand("recpie").toSet()
        assertTrue("$offered", offered.isNotEmpty() && offered.none { Multilingual.MARK in it })
        assertEquals(emptySet<String>(), titles("qqqqqqq"))
    }

    @Test
    fun rebuildingGivesOldItemsTheirSoundKeys(): Unit = runBlocking {
        // "पराठा" is not in the synonym table, so only its sound key can match Latin letters.
        val item = add("old", "पराठा")
        // As an earlier version indexed it: the words alone.
        repository.items.index(item.id, "old पराठा")
        assertEquals(emptySet<String>(), titles("paratha"))
        repository.rebuildIndex()
        assertEquals(setOf("old"), titles("paratha"))
    }
}
