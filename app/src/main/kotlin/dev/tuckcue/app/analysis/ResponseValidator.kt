package dev.tuckcue.app.analysis

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.LocalDate
import java.time.LocalTime

data class AiEntity(val type: String, val value: String, val currency: String?, val evidence: String)

data class AiAction(val text: String, val dateText: String?, val date: LocalDate?, val time: LocalTime?, val evidence: String)

data class AiExtraction(
    val title: String?,
    val summary: String?,
    val tags: List<String>,
    val entities: List<AiEntity>,
    val actions: List<AiAction>,
)

class InvalidResponseException(reason: String) : Exception(reason)

/** Model output is untrusted data. Any violation rejects the whole response. */
object ResponseValidator {
    val ENTITY_TYPES = listOf("person", "organization", "location", "product", "recipe", "amount", "date", "url")

    /**
     * [strict] is for replies to a request that carried the schema: every key present, none extra.
     * A prompt-only provider is never told that, so it may leave out null keys or add others.
     */
    fun validate(content: String, segmentIds: Set<String>, strict: Boolean = false): AiExtraction = try {
        parse(content, segmentIds, strict)
    } catch (e: InvalidResponseException) {
        throw e
    } catch (e: Exception) {
        // Parser messages can quote the response, so they are not propagated.
        throw InvalidResponseException("Response is not the expected JSON (${e.javaClass.simpleName})")
    }

    private fun parse(content: String, segmentIds: Set<String>, strict: Boolean): AiExtraction {
        fun JsonObject.keys(expected: Set<String>, what: String) = require(!strict || keys == expected, "$what fields")
        require(content.length <= 20_000, "response too large")
        val json = content.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val root = Json.parseToJsonElement(json) as? JsonObject ?: fail("not an object")
        root.keys(setOf("version", "title", "summary", "tags", "entities", "actions"), "response")
        // A number 1, not "1", 1.0 or true.
        val version = root["version"] as? JsonPrimitive
        require(version != null && !version.isString && version !is JsonNull && version.content == "1", "unsupported version")

        fun evidence(o: JsonObject) = o.text("evidence", 20).also { require(it in segmentIds, "unknown evidence id") }!!

        val entities = root.list("entities", 50).map { element ->
            val o = element as? JsonObject ?: fail("entity")
            o.keys(setOf("type", "value", "currency", "evidence"), "entity")
            val type = o.text("type", 20)!!
            require(type in ENTITY_TYPES, "unknown entity type")
            // Declared as a string: a number, boolean or null is not silently turned into text.
            val value = o.text("value", 500)!!
            require(value.isNotBlank() && value.length <= 500, "entity value")
            val currency = o.text("currency", 3, optional = true)
            require(currency == null || currency.matches(Regex("[A-Z]{3}")), "currency")
            if (type == "amount") require(value.toBigDecimalOrNull()?.signum().let { it != null && it >= 0 }, "amount")
            if (type == "url") require(value.matches(Regex("(?i)https?://\\S+")), "url")
            AiEntity(type, value, currency, evidence(o))
        }
        val actions = root.list("actions", 20).map { element ->
            val o = element as? JsonObject ?: fail("action")
            o.keys(setOf("text", "dateText", "date", "time", "evidence"), "action")
            AiAction(
                text = o.text("text", 300)!!,
                dateText = o.text("dateText", 100, optional = true),
                date = o.text("date", 10, optional = true)?.let(LocalDate::parse),
                time = o.text("time", 5, optional = true)?.let(LocalTime::parse),
                evidence = evidence(o),
            )
        }
        val tags = root.list("tags", 12).map { element ->
            val tag = (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: fail("tag")
            require(tag.isNotBlank() && tag.length <= 40, "tag")
            tag
        }
        return AiExtraction(
            title = root.text("title", 200, optional = true),
            summary = root.text("summary", 2000, optional = true),
            tags = tags,
            entities = entities,
            actions = actions,
        )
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

    private fun require(condition: Boolean, reason: String) {
        if (!condition) fail(reason)
    }

    private fun fail(reason: String): Nothing = throw InvalidResponseException("Invalid response: $reason")
}
