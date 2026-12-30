package dev.tuckcue.app.extract

import dev.tuckcue.app.storage.Fact
import dev.tuckcue.app.storage.FactType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import java.time.Instant
import java.time.ZoneId

/** The searchable dates and amounts of an item, derived only from its own text. */
object LocalFacts {
    fun of(item: Item, extractedText: String = item.extractedText): List<Fact> {
        // Only the owner's own writing is safely dated by its creation time.
        val reference = if (item.kind == Kind.NOTE || item.kind == Kind.TASK) {
            Instant.ofEpochMilli(item.createdAt).atZone(ZoneId.systemDefault()).toLocalDate()
        } else {
            null
        }
        val analysis = LocalAnalyzer.analyze(item.body + "\n" + extractedText, reference)
        return analysis.dates.mapNotNull { hit ->
            hit.date?.let { Fact(itemId = item.id, type = FactType.DATE, value = it.toEpochDay(), quote = hit.dateText) }
        } + analysis.amounts.map {
            Fact(itemId = item.id, type = FactType.AMOUNT, value = it.minor, currency = it.currency, quote = it.quote)
        }
    }
}
