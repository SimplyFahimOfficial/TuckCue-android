package dev.tuckcue.app

import androidx.room3.RoomRawQuery
import androidx.sqlite.SQLiteStatement
import dev.tuckcue.app.assistant.Assistant
import dev.tuckcue.app.assistant.LibraryResult
import dev.tuckcue.app.extract.LocalAnalyzer
import dev.tuckcue.app.search.Multilingual
import dev.tuckcue.app.search.Search
import dev.tuckcue.app.search.SearchIndex
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import kotlinx.coroutines.runBlocking
import java.lang.reflect.Proxy
import java.time.ZoneOffset

/**
 * The full-text matching and the filters a JVM test can judge: words, exclusions and kinds. [blocked] stands
 * in for the other filters: SQL containing one of these finds nothing.
 */
class FakeIndex(private val rows: List<Item>, private val blocked: List<String> = emptyList()) : SearchIndex {
    var vocabularyReads = 0
    var loads = 0

    private fun tokens(text: String): List<String> {
        val normal = LocalAnalyzer.normalize(text)
        return (normal + " " + Multilingual.indexForms(normal)).lowercase()
            .split(Regex("[^\\p{L}\\p{M}\\p{N}\\p{Co}]+")).filter { it.isNotEmpty() }
    }

    private val index = rows.associate { it.id to tokens(it.title + "\n" + it.body + "\n" + it.extractedText + "\n" + it.userTags) }

    private fun matches(tokens: List<String>, expression: String) = expression.split(" AND ").all { group ->
        Regex("\"([^\"]*)\"(\\*?)").findAll(group).any { term ->
            val (text, star) = term.destructured
            val words = text.lowercase().split(' ')
            tokens.windowed(words.size).any { window ->
                window.dropLast(1) == words.dropLast(1) &&
                    if (star.isEmpty()) window.last() == words.last() else window.last().startsWith(words.last())
            }
        }
    }

    private fun bound(query: RoomRawQuery): List<String> {
        val values = sortedMapOf<Int, String>()
        val statement = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SQLiteStatement::class.java)) { _, method, args ->
            if (method.name.startsWith("bind")) values[args[0] as Int] = args[1].toString()
            null
        } as SQLiteStatement
        query.getBindingFunction().invoke(statement)
        return values.values.toList()
    }

    private fun run(query: RoomRawQuery): List<Item> {
        val sql = query.sql
        if (blocked.any { it in sql }) return emptyList()
        val args = bound(query)
        var found = rows
        if ("search_doc JOIN" in sql) found = found.filter { matches(index.getValue(it.id), args[0]) }
        if ("NOT IN (SELECT rowid FROM search_doc" in sql) {
            val from = if ("search_doc JOIN" in sql) 1 else 0
            // Exclusions are bound before any other match expression.
            args.drop(from).take(sql.split("NOT IN (SELECT rowid FROM search_doc").size - 1)
                .forEach { out -> found = found.filterNot { matches(index.getValue(it.id), out) } }
        }
        Regex("items\\.kind IN \\(([^)]*)\\)").find(sql)?.let { match ->
            val kinds = match.groupValues[1].split(',').map { it.trim(' ', '\'') }
            found = found.filter { it.kind.name in kinds }
        }
        if ("items.kind = ?" in sql) found = found.filter { item -> Kind.entries.any { it == item.kind && it.name in args } }
        return found.sortedByDescending { it.createdAt }
    }

    override suspend fun items(query: RoomRawQuery) = run(query).also { loads++ }
    override suspend fun ids(query: RoomRawQuery) = run(query).map { it.id }
    override suspend fun byIds(ids: List<Long>) = rows.filter { it.id in ids }.also { loads++ }
    override suspend fun size() = rows.size
    override suspend fun present(expression: String) = index.values.any { matches(it, expression) }

    override suspend fun vocabulary(from: Int, to: Int): List<String> {
        vocabularyReads++
        return index.values.flatten().distinct().filter { word -> word.length in from..to && word.none { it.isDigit() } }
    }

    fun library(text: String): LibraryResult = runBlocking { Assistant.library(Search(this@FakeIndex), ZoneOffset.UTC, text, 50) }

    fun titles(text: String) = library(text).items.map { it.title }

    companion object {
        /** One item per title, the first the newest; "TASK|Title|body" sets the kind and body. */
        fun of(vararg rows: String, blocked: List<String> = emptyList()) = FakeIndex(
            rows.mapIndexed { i, row ->
                val parts = row.split('|')
                val kind = Kind.entries.find { it.name == parts[0] }
                val rest = if (kind == null) parts else parts.drop(1)
                Item(
                    id = i + 1L, kind = kind ?: Kind.NOTE, title = rest[0], body = rest.getOrElse(1) { "" },
                    createdAt = (rows.size - i).toLong(),
                )
            },
            blocked,
        )
    }
}
