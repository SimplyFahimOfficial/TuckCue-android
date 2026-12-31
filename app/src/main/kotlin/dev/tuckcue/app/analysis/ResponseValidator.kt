package dev.tuckcue.app.analysis

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal
import java.text.Normalizer
import java.time.LocalDate
import java.time.LocalTime

/** One extracted detail and the words of the sent content that support it. */
@Serializable
data class AiFact(
    val type: String,
    val text: String,
    val value: String? = null,
    val currency: String? = null,
    /** yyyy-MM-dd, only when the quoted words state it. */
    val date: String? = null,
    val time: String? = null,
    val quote: String,
)

@Serializable
data class AiExtraction(
    val title: String? = null,
    val shortSummary: String? = null,
    val detailedSummary: String? = null,
    val language: String? = null,
    val category: String? = null,
    val tags: List<String> = emptyList(),
    val facts: List<AiFact> = emptyList(),
    val unresolved: List<String> = emptyList(),
    /** Facts left out because their words were not in what was sent. */
    val dropped: Int = 0,
)

class InvalidResponseException(reason: String) : Exception(reason)

/**
 * Model output is untrusted data. A reply with the wrong shape, types or lengths is rejected whole. A
 * fact whose quoted words, name or number are not in the content is left out, so every fact shown can
 * be traced to what was actually sent.
 */
object ResponseValidator {
    const val SCHEMA_VERSION = 2
    val FACT_TYPES = listOf(
        "keypoint", "person", "place", "organization", "date", "deadline", "amount", "product", "task", "reminder",
        "ingredient", "step",
    )
    val CATEGORIES = listOf("article", "recipe", "video", "product", "event", "reference", "message", "receipt", "note", "other")

    /** Names that must appear in the content as written, not only be supported by a quote. */
    private val NAMED = setOf("person", "place", "organization")

    /**
     * [strict] is for replies to a request that carried the schema: every key present, none extra.
     * A prompt-only provider is never told that, so it may leave out null keys or add others.
     */
    fun validate(reply: String, content: String, strict: Boolean = false): AiExtraction = try {
        parse(reply, content, strict)
    } catch (e: InvalidResponseException) {
        throw e
    } catch (e: Exception) {
        // Parser messages can quote the response, so they are not propagated.
        throw InvalidResponseException("Response is not the expected JSON (${e.javaClass.simpleName})")
    }

    private fun parse(reply: String, content: String, strict: Boolean): AiExtraction {
        fun JsonObject.keys(expected: Set<String>, what: String) = require(!strict || keys == expected, "$what fields")
        require(reply.length <= 60_000, "response too large")
        val json = reply.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val root = Json.parseToJsonElement(json) as? JsonObject ?: fail("not an object")
        root.keys(
            setOf("version", "title", "shortSummary", "detailedSummary", "language", "category", "tags", "facts", "unresolved"),
            "response",
        )
        // A number 2, not "2", 2.0 or true.
        val version = root["version"] as? JsonPrimitive
        require(version != null && !version.isString && version !is JsonNull && version.content == "$SCHEMA_VERSION", "unsupported version")

        val source = normalize(content)
        var dropped = 0
        val facts = root.list("facts", 80).mapNotNull { element ->
            val o = element as? JsonObject ?: fail("fact")
            o.keys(setOf("type", "text", "value", "currency", "date", "time", "quote"), "fact")
            val type = o.text("type", 20)!!
            require(type in FACT_TYPES, "unknown fact type")
            val text = o.text("text", 500)!!
            require(text.isNotBlank(), "fact text")
            val value = o.text("value", 40, optional = true)?.takeIf { it.isNotBlank() }
            val number = value?.let {
                it.replace(",", "").toBigDecimalOrNull()?.takeIf { n -> n.signum() >= 0 && n.precision() <= 18 } ?: fail("value")
            }
            val currency = o.text("currency", 3, optional = true)
            require(currency == null || currency.matches(Regex("[A-Z]{3}")), "currency")
            val date = o.text("date", 10, optional = true)?.let { day ->
                val parsed = LocalDate.parse(day)
                require(parsed.year in 1900..2200, "date")
                parsed
            }
            val time = o.text("time", 5, optional = true)?.let { LocalTime.parse(it) }
            val quote = o.text("quote", 600)!!
            val quoted = normalize(quote)
            val traceable = quoted.length >= 2 && quoted in source &&
                (type !in NAMED || normalize(text) in source) &&
                (number == null || states(quoted, number))
            if (!traceable) {
                dropped++
                null
            } else {
                // A date the quoted words do not spell out (say "Friday") was worked out, so it is not kept.
                val stated = date?.takeIf { states(quoted, BigDecimal(it.dayOfMonth)) }
                AiFact(type, text.trim(), number?.toPlainString(), currency, stated?.toString(), time?.toString(), quote.trim())
            }
        }
        val category = root.text("category", 30, optional = true)?.lowercase()
        return AiExtraction(
            title = root.text("title", 200, optional = true)?.ifBlank { null },
            shortSummary = root.text("shortSummary", 600, optional = true)?.ifBlank { null },
            detailedSummary = root.text("detailedSummary", 4_000, optional = true)?.ifBlank { null },
            language = root.text("language", 35, optional = true)?.takeIf { it.matches(Regex("[A-Za-z]{2,3}([-_][A-Za-z0-9]{2,8})*")) },
            category = category?.takeIf { it in CATEGORIES },
            tags = root.strings("tags", 12, 40),
            facts = facts,
            unresolved = root.strings("unresolved", 20, 300),
            dropped = dropped,
        )
    }

    /** Case, width, quote marks, dashes and spacing do not make a quotation a different one. */
    fun normalize(text: String): String {
        val folded = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase()
        val out = StringBuilder(folded.length)
        var space = false
        for (char in folded) {
            val mapped = when (char) {
                '‘', '’', 'ʼ' -> '\''
                '“', '”', '„' -> '"'
                '–', '—', '−', '‐', '‑' -> '-'
                else -> Character.digit(char, 10).let { if (it >= 0) '0' + it else char }
            }
            if (mapped.isWhitespace()) {
                space = out.isNotEmpty()
            } else {
                if (space) out.append(' ')
                space = false
                out.append(mapped)
            }
        }
        return out.toString()
    }

    /** Whether [number] is written in the words, allowing grouping commas. */
    private fun states(quoted: String, number: BigDecimal): Boolean {
        val written = Regex("\\d[\\d,]*(\\.\\d+)?").findAll(quoted)
        return written.any { it.value.replace(",", "").toBigDecimalOrNull()?.compareTo(number) == 0 }
    }

    /** A string, or null or absent where [optional]: the prompt-only provider may leave out null keys. */
    private fun JsonObject.text(key: String, max: Int, optional: Boolean = false): String? {
        val value: JsonElement? = this[key]
        if (value == null || value is JsonNull) return if (optional) null else fail("missing $key")
        val primitive = value as? JsonPrimitive ?: fail(key)
        require(primitive.isString && primitive.content.length <= max, key)
        return primitive.content
    }

    private fun JsonObject.list(key: String, max: Int): JsonArray {
        val array = this[key] as? JsonArray ?: fail("missing $key")
        require(array.size <= max, "too many $key")
        return array
    }

    private fun JsonObject.strings(key: String, max: Int, length: Int): List<String> = list(key, max).map { element ->
        val value = (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: fail(key)
        require(value.length <= length, key)
        value.trim()
    }.filter { it.isNotEmpty() }

    private fun require(condition: Boolean, reason: String) {
        if (!condition) fail(reason)
    }

    private fun fail(reason: String): Nothing = throw InvalidResponseException("Invalid response: $reason")
}
