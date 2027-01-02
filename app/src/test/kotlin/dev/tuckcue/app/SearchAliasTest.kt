package dev.tuckcue.app

import dev.tuckcue.app.search.QueryPlan
import dev.tuckcue.app.search.Search
import dev.tuckcue.app.search.SearchIndex
import dev.tuckcue.app.search.SearchQuery
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.SearchAlias
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SearchAliasTest {
    private val rows = listOf(
        Item(id = 1, kind = Kind.NOTE, title = "Activa service", createdAt = 1),
        Item(id = 2, kind = Kind.NOTE, title = "Red two wheeler papers", createdAt = 1),
    )

    private fun found(text: String, vararg aliases: SearchAlias): List<Long> = runBlocking {
        val index = object : SearchIndex by FakeIndex(rows) {
            override suspend fun aliases() = aliases.toList()
        }
        Search(index).run(SearchQuery.parse(text), 10).second.map { it.id }.sorted()
    }

    @Test
    fun anOwnersWordAlsoFindsWhatTheyStandFor() {
        val alias = QueryPlan.alias(" Chariot ", "Activa, two wheeler, activa, chariot")!!
        assertEquals(SearchAlias("chariot", "Activa, two wheeler, activa"), alias)
        assertEquals(emptyList<Long>(), found("chariot"))
        assertEquals(listOf(1L, 2L), found("chariot", alias))
        // Only that way round, and a quoted word stays literal.
        assertEquals(listOf(1L), found("activa", alias))
        assertEquals(emptyList<Long>(), found("\"chariot\"", alias))
    }

    @Test
    fun anAliasNeedsOneWordAndSomethingElse() {
        assertNull(QueryPlan.alias("two words", "x"))
        assertNull(QueryPlan.alias("word", " , word,!"))
        assertNull(QueryPlan.alias("", "x"))
    }
}
