package dev.tuckcue.app.sources

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One record of a CSV or JSON list. [number] is its place in the file, counting from 1. */
data class Record(val number: Int, val cells: List<String>)

/** A CSV or JSON link list, before the owner says which column is which. */
data class LinkTable(val columns: List<String>, val rows: List<Record>, val truncated: Boolean)

/** Column positions in a [LinkTable]; -1 for none. */
data class Mapping(val url: Int, val title: Int = -1, val folder: Int = -1, val tags: Int = -1)

data class RowProblem(val row: Int, val value: String, val reason: String)

/** The message is written for the owner. */
class TableProblem(message: String) : Exception(message)

/** Reads link lists with no platform code. The file is someone else's, so every size is bounded. */
object LinkTables {
    const val MAX_COLUMNS = 50
    /** A longer value is cut just past this, which also makes an over-long link fail as a link. */
    const val MAX_CELL = 4_096
    const val MAX_DEPTH = 32
    private const val MAX_ROWS = BookmarkParser.MAX_LINKS

    fun csv(text: String): LinkTable {
        val source = text.removePrefix("\uFEFF")
        val delimiter = delimiter(source)
        val records = ArrayList<Record>()
        var cells = ArrayList<String>()
        val cell = StringBuilder()
        var quoted = false
        var number = 1
        var at = 0
        var truncated = false
        fun add(char: Char) {
            if (cell.length <= MAX_CELL) cell.append(char)
        }
        fun endCell() {
            if (cells.size < MAX_COLUMNS) cells.add(cell.toString())
            cell.setLength(0)
        }
        fun endRecord() {
            endCell()
            if (cells.any { it.isNotBlank() }) {
                // One more than the limit, for the heading row.
                if (records.size > MAX_ROWS) truncated = true else records.add(Record(number, cells))
            }
            cells = ArrayList()
            number++
        }
        while (at < source.length && !truncated) {
            val char = source[at]
            when {
                quoted && char == '"' && source.getOrNull(at + 1) == '"' -> {
                    add('"')
                    at++
                }
                quoted && char == '"' -> quoted = false
                quoted -> add(char)
                // A quote opens a value only at its start; elsewhere it is an ordinary character.
                char == '"' && cell.isEmpty() -> quoted = true
                char == delimiter -> endCell()
                char == '\n' -> endRecord()
                char != '\r' -> add(char)
            }
            at++
        }
        if (quoted) throw TableProblem("A quoted value starting at or after row $number never ends.")
        if (!truncated && (cell.isNotEmpty() || cells.isNotEmpty())) endRecord()
        if (records.isEmpty()) throw TableProblem("The file has no rows.")
        // A first row without a link names the columns.
        val heading = records.first().cells.none { BookmarkParser.web(it) != null }
        val rows = if (heading) records.drop(1) else records
        val width = records.maxOf { it.cells.size }
        val columns = List(width) { index ->
            records.first().cells.getOrNull(index)?.takeIf { heading }?.let(::clean)?.take(80)?.ifEmpty { null } ?: "Column ${index + 1}"
        }
        return LinkTable(columns, rows.take(MAX_ROWS), truncated || rows.size > MAX_ROWS)
    }

    /** Whichever of comma, semicolon and tab is most common outside quotes in the first line. */
    private fun delimiter(text: String): Char {
        val counts = linkedMapOf(',' to 0, ';' to 0, '\t' to 0)
        var quoted = false
        for (char in text.take(MAX_CELL)) {
            if (char == '"') quoted = !quoted
            if (!quoted && char == '\n') break
            if (!quoted) counts[char]?.let { counts[char] = it + 1 }
        }
        return counts.maxBy { it.value }.key
    }

    /** An array of links or of objects, or an object holding such an array. */
    fun json(text: String): LinkTable {
        val source = text.removePrefix("\uFEFF")
        // Checked first: a deeply nested file would otherwise exhaust the stack.
        if (tooDeep(source)) throw TableProblem("This JSON is nested too deeply.")
        val root = try {
            Json.parseToJsonElement(source)
        } catch (e: SerializationException) {
            throw TableProblem("This is not valid JSON.")
        }
        val list = root as? JsonArray ?: (root as? JsonObject)?.values?.firstNotNullOfOrNull { it as? JsonArray }
            ?: throw TableProblem("No list of links was found in this JSON.")
        val columns = LinkedHashSet<String>()
        val objects = list.take(MAX_ROWS).map { element ->
            val fields = when {
                element is JsonObject -> element
                element is JsonPrimitive && element !is JsonNull -> JsonObject(mapOf("url" to element))
                else -> JsonObject(emptyMap())
            }
            fields.keys.forEach { if (columns.size < MAX_COLUMNS) columns.add(it) }
            fields
        }
        val rows = objects.mapIndexed { index, fields -> Record(index + 1, columns.map { value(fields[it]) }) }
        if (rows.isEmpty()) throw TableProblem("The list is empty.")
        return LinkTable(columns.map { clean(it).take(80) }, rows, list.size > MAX_ROWS)
    }

    /** Text and lists of text; anything nested further is left out. */
    private fun value(element: JsonElement?): String = when (element) {
        is JsonNull, null -> ""
        is JsonPrimitive -> element.content
        is JsonArray -> element.filter { it is JsonPrimitive && it !is JsonNull }.joinToString(",") { (it as JsonPrimitive).content }
        else -> ""
    }.take(MAX_CELL + 1)

    private fun tooDeep(text: String): Boolean {
        var depth = 0
        var quoted = false
        var escaped = false
        for (char in text) {
            when {
                escaped -> escaped = false
                quoted && char == '\\' -> escaped = true
                char == '"' -> quoted = !quoted
                quoted -> Unit
                char == '[' || char == '{' -> if (++depth > MAX_DEPTH) return true
                char == ']' || char == '}' -> depth--
            }
        }
        return false
    }

    /** The first guess at which column is which, by name and then by what the columns hold. */
    fun guess(table: LinkTable): Mapping {
        fun named(vararg names: String) = table.columns.indexOfFirst { it.trim().lowercase() in names }
        val url = named("url", "link", "href", "uri", "address").takeIf { it >= 0 }
            ?: table.columns.indices.firstOrNull { column ->
                val values = table.rows.asSequence().mapNotNull { it.cells.getOrNull(column)?.ifBlank { null } }.take(20).toList()
                values.isNotEmpty() && values.count { BookmarkParser.web(it) != null } * 2 > values.size
            } ?: -1
        return Mapping(
            url, named("title", "name"), named("folder", "path", "category"), named("tags", "tag", "labels", "keywords"),
        )
    }

    /** What an import with [mapping] would hold, and why each other row would be left out. Saves nothing. */
    fun read(table: LinkTable, mapping: Mapping): Parsed {
        val problems = ArrayList<RowProblem>()
        val links = table.rows.mapNotNull { row ->
            fun cell(column: Int) = row.cells.getOrNull(column).orEmpty()
            val value = cell(mapping.url).trim()
            val url = BookmarkParser.web(value)
            if (url == null) {
                val reason = if (value.isEmpty()) "No link in this row." else "Not a web link."
                problems.add(RowProblem(row.number, clean(value).take(200), reason))
                null
            } else {
                ImportCandidate(
                    url,
                    clean(cell(mapping.title)).take(120),
                    cell(mapping.folder).split('/').map { clean(it).take(80) }.filter { it.isNotEmpty() }.take(6),
                    cell(mapping.tags).split(',', ';', '|').map(::clean).filter { it.isNotEmpty() }.take(20),
                )
            }
        }
        return Parsed(links, problems.size, table.truncated, problems)
    }

    /** One line, without control characters. */
    private fun clean(text: String) = text.replace(Regex("[\\s\\p{Cc}]+"), " ").trim()
}
