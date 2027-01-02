package dev.tuckcue.app.assistant

import dev.tuckcue.app.planning.EntryTypes
import dev.tuckcue.app.search.Group
import dev.tuckcue.app.search.Multilingual
import dev.tuckcue.app.search.QueryPlan
import dev.tuckcue.app.search.Ranker
import dev.tuckcue.app.search.Search
import dev.tuckcue.app.search.SearchQuery
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.ENTRY_DAY
import dev.tuckcue.app.storage.EntryFields
import dev.tuckcue.app.storage.EntryStatus
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.FactState
import dev.tuckcue.app.storage.FactType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.LinkState
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.SegmentKind
import dev.tuckcue.app.storage.SourceText
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.random.Random

/** One item an answer rests on, why it is there, and its own words. */
data class Hit(val item: Item, val why: String, val quote: String?)

data class SummaryPart(val item: Item, val sentences: List<String>)

/** Built only from retrieved items. Counts, dates and random picks are computed here. */
data class Answer(
    val request: Request,
    val headline: String,
    val hits: List<Hit> = emptyList(),
    val total: Int = 0,
    val summary: List<SummaryPart> = emptyList(),
    val note: String? = null,
    /** "this collection" was said and none is chosen. */
    val chooseCollection: Boolean = false,
    /** Matching lines of plans that link no item, as "plan: note". */
    val planned: List<String> = emptyList(),
)

/** What the Library shows for a search; [chips] are the filters read from ordinary words. */
data class LibraryResult(val query: SearchQuery, val items: List<Item>, val chips: List<Chip> = emptyList(), val note: String? = null)

class Assistant(
    private val repository: Repository,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val random: Random = Random.Default,
) {
    private val date = DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.ENGLISH)

    private fun show(day: Long) = LocalDate.ofEpochDay(day).format(date)

    suspend fun answer(request: Request, chosenCollection: Long? = null): Answer {
        if (!request.hasFilters && request.intent == Intent.FIND) {
            return Answer(request, "I did not find anything to search for in that. Name a word, a type or a date.")
        }
        var collection: Long? = null
        if (request.thisCollection) {
            collection = chosenCollection ?: return Answer(request, "Which collection?", chooseCollection = true)
        }
        request.collectionName?.let { name ->
            collection = repository.library.collections().find { it.name.equals(name, ignoreCase = true) }?.id
                ?: return Answer(request, "There is no collection named “$name”.")
        }

        var (query, found) = retrieve(request, collection)
        // Plan lines with no item of their own can only be found by their words.
        val planned = if (request.chips().all { it.type == Chip.Type.TERM }) repository.planMatches(request.terms) else emptyList()
        var widened: String? = null
        // A thing nobody marked with a type is still worth showing, and said to be unmarked.
        if (found.isEmpty() && request.entryType != null && request.progress == null && request.terms.isNotEmpty()) {
            val (looser, all) = retrieve(request.copy(entryType = null), collection)
            if (all.isNotEmpty()) {
                query = looser
                found = all
                widened = "Nothing with these words is marked or described as ${request.entryType.label.lowercase()}. These match the words only."
            }
        }

        // "Not due this week" asks for no date as evidence: what has none is not due then either.
        val dated = request.due?.outside == false || request.deadline
        val evidence = if (dated) found.mapNotNull { item -> dated(item, request.due)?.let { item to it } } else emptyList()
        val matched = if (dated) evidence.sortedBy { it.second.day }.map { it.first } else found
        var note = listOfNotNull(
            widened,
            query.caveat(),
            untimed(Search(repository.db), query, request, zone(), LIMIT, null, collection),
            "Anything that mentions an excluded word is left out.".takeIf { request.without.isNotEmpty() },
            "Completed tasks are left out.".takeIf { request.kinds == setOf(Kind.TASK) && request.progress == null },
            "Only items marked with a type and a status are counted.".takeIf { request.progress != null && Kind.TASK !in request.kinds },
        ).joinToString(" ").ifEmpty { null }

        if (matched.isEmpty()) {
            val headline = when {
                planned.isNotEmpty() -> "Nothing saved as an item matches, but your plans mention it."
                request.only.isNotEmpty() -> "The chosen items do not say enough to answer that."
                else -> "I do not have enough saved to answer that. Nothing matched all of the filters below; remove one to widen the search."
            }
            return Answer(request, headline, note = note, planned = planned)
        }

        val shown = if (request.intent == Intent.RANDOM) listOf(matched.random(random)) else matched.take(SHOWN)
        val snippets = repository.snippets(query, shown)
        val whys = evidence.associate { it.first.id to it.second }
        val hits = shown.map { item ->
            val found1 = whys[item.id]
            val finished = item.completedAt.takeIf { request.completed != null }
            Hit(
                item,
                found1?.why ?: finished?.let { "Finished " + show(day(it)) }
                    ?: "${item.kind.name.lowercase().replaceFirstChar(Char::uppercase)} · saved " + show(day(item.createdAt)),
                // A match by title or a related word still shows what the item says.
                found1?.quote?.takeIf { it.isNotBlank() } ?: snippets[item.id]?.text ?: opening(item),
            )
        }
        val count = if (found.size >= LIMIT) "at least $LIMIT" else "${matched.size}"
        val items = if (matched.size == 1) "item" else "items"
        val summary = if (request.intent == Intent.SUMMARIZE) {
            hits.take(SUMMARISED).map { SummaryPart(it.item, Summarizer.summarize(textOf(it.item), if (hits.size == 1) 6 else 2)) }
        } else {
            emptyList()
        }
        if (request.intent == Intent.SUMMARIZE) {
            note = listOfNotNull(note, incomplete(hits.take(SUMMARISED).map { it.item })).joinToString(" ").ifEmpty { null }
        }
        val nothingSays = query.substituted.keys.joinToString(" or ") { "“$it”" }
        val headline = when {
            query.substituted.isNotEmpty() && request.intent == Intent.COUNT ->
                "No saved item says $nothingSays. $count saved $items ${if (matched.size == 1) "matches" else "match"} another spelling."
            query.substituted.isNotEmpty() && request.intent == Intent.FIND ->
                "No saved item says $nothingSays. Found $count $items with another spelling."
            request.intent == Intent.SUMMARIZE && summary.all { it.sentences.isEmpty() } ->
                "I found $count $items but none has readable text to summarise."
            request.intent == Intent.SUMMARIZE ->
                "Summary of ${summary.size} of $count $items, in their own words."
            request.intent == Intent.COUNT -> "$count saved $items match."
            request.intent == Intent.RANDOM -> "Picked at random from $count."
            query.match == SearchQuery.Match.CLOSEST -> "Not enough saved to be sure. Closest: $count $items."
            dated && evidence.any { it.second.day != UNDATED } ->
                "$count $items with a date. The earliest is ${show(evidence.minOf { it.second.day })}."
            else -> "Found $count $items."
        }
        return Answer(request, headline, hits, matched.size, summary, note, planned = planned)
    }

    suspend fun library(
        text: String,
        limit: Int,
        folderId: Long? = null,
        collectionId: Long? = null,
        removed: List<String> = emptyList(),
    ): LibraryResult = library(Search(repository.db), zone(), text, limit, folderId, collectionId, removed)

    private suspend fun opening(item: Item): String? {
        val text = textOf(item).trim().replace(Regex("\\s+"), " ")
        if (text.length <= QUOTE) return text.ifEmpty { null }
        val end = if (Character.isHighSurrogate(text[QUOTE - 1])) QUOTE - 1 else QUOTE
        return text.substring(0, end) + "…"
    }

    /** One chosen item, summarised from its own sentences. */
    suspend fun summarize(itemId: Long): Answer {
        val item = repository.items.get(itemId)?.takeIf { it.deletedAt == null }
            ?: return Answer(Request(intent = Intent.SUMMARIZE), "That item is no longer in the library.")
        val sentences = Summarizer.summarize(textOf(item), 6)
        return Answer(
            Request(intent = Intent.SUMMARIZE),
            if (sentences.isEmpty()) "This item has no readable text to summarise." else "Summary in the item's own words.",
            listOf(Hit(item, item.kind.name.lowercase().replaceFirstChar(Char::uppercase), null)),
            1,
            listOf(SummaryPart(item, sentences)),
            incomplete(listOf(item)),
        )
    }

    private fun day(millis: Long) = Instant.ofEpochMilli(millis).atZone(zone()).toLocalDate().toEpochDay()

    /** Says which summaries rest on part of an item, so they do not pass for the whole of it. */
    private suspend fun incomplete(items: List<Item>): String? {
        val partial = items.filter { item ->
            item.analysisStatus == AnalysisStatus.PARTIAL || item.linkState == LinkState.PARTIAL ||
                repository.library.attachments(item.id).any { it.status == AnalysisStatus.PARTIAL } ||
                textOf(item).length > Summarizer.LIMIT
        }
        if (partial.isEmpty()) return null
        return "Incomplete: only part of ${partial.joinToString { "“${it.title}”" }} was read or summarised."
    }

    /** Everything readable in an item. The title is left to the caller. */
    suspend fun textOf(item: Item, identifiers: Boolean = true): String {
        val page = repository.online.source(item.id)?.takeIf { it.hasContent }?.let {
            listOf(if (identifiers) it.description else "", SourceText.recipe(it.recipe, identifiers).joinToString("\n"), it.article)
        }.orEmpty()
        val parts = listOf(item.body.takeIf { it != item.sourceUrl }.orEmpty(), item.extractedText) + page +
            repository.library.attachments(item.id).map { it.extractedText.orEmpty() } +
            // An AI's reading of a picture is its guess, not the item's own words, until the owner corrects it.
            repository.knowledge.segments(item.id).filter { it.kind != SegmentKind.VISION || it.edited }.map { it.text }
        return parts.filter { it.isNotBlank() }.distinct().joinToString("\n")
    }

    private suspend fun retrieve(request: Request, collection: Long?): Pair<SearchQuery, List<Item>> {
        val query = SearchQuery(
            terms = request.terms, quoted = request.quoted, tags = request.tags, currency = request.currency,
            minAmount = request.minAmount, maxAmount = request.maxAmount,
            savedFromDay = request.saved?.takeUnless { it.outside }?.from, savedToDay = request.saved?.takeUnless { it.outside }?.to,
            sort = if (request.newest) SearchQuery.Sort.NEWEST else SearchQuery.Sort.RELEVANCE,
        )
        // A count is of the words asked for, not of narrower or nearly matching ones.
        return Search(repository.db).run(
            query, LIMIT, collectionId = collection, extra = conditions(request, zone()), literal = request.intent == Intent.COUNT,
        )
    }

    private data class Dated(val day: Long, val why: String, val quote: String)

    /** The date that makes [item] due in [range] (any date if null), with the words it came from. */
    private suspend fun dated(item: Item, range: Days?): Dated? {
        fun inside(day: Long) = range == null || (day >= (range.from ?: Long.MIN_VALUE + 1) && day <= (range.to ?: Long.MAX_VALUE))
        item.dueDay?.takeIf(::inside)?.let { return Dated(it, "Due ${show(it)}", "") }
        repository.reminders.forItem(item.id)
            .filter { it.state == dev.tuckcue.app.storage.ReminderState.SCHEDULED || it.state == dev.tuckcue.app.storage.ReminderState.FIRED }
            .map { Instant.ofEpochMilli(it.snoozedUntil ?: it.nextAt).atZone(zone()).toLocalDate().toEpochDay() to it.text }
            .filter { inside(it.first) }.minByOrNull { it.first }?.let { return Dated(it.first, "Reminder ${show(it.first)}", it.second) }
        if (range != null && (range.from == null || item.kind == Kind.TASK)) return null
        repository.knowledge.entry(item.id)?.let { entry ->
            val fields = EntryFields.read(entry.fields)
            val label = when (entry.type) {
                EntryType.EVENT -> "Event on "
                EntryType.PROJECT -> "Target date "
                EntryType.BILL -> "Bill due ".takeIf { fields["paidOn"].isNullOrBlank() && entry.status != EntryStatus.DONE }
                else -> null
            } ?: return@let
            val day = EntryTypes.day(fields["date"].orEmpty())?.takeIf(::inside) ?: return@let
            return Dated(day, label + show(day), "")
        }
        val facts = repository.items.facts(item.id).filter { it.state != FactState.DISMISSED }
        val dates = facts.filter {
            (it.type == FactType.DATE || it.type == FactType.ACTION) && it.value != dev.tuckcue.app.storage.NO_DAY && inside(it.value) &&
                // A date on something already paid or cancelled is not a deadline.
                !SETTLED.containsMatchIn(it.quote)
        }
        dates.minByOrNull { it.value }?.let { return Dated(it.value, "Dated ${show(it.value)}", it.quote) }
        // "Has a deadline" also covers an action with no day.
        val action = facts.find { range == null && it.type == FactType.ACTION && !SETTLED.containsMatchIn(it.quote) }
        return action?.let { Dated(UNDATED, "Action with no clear date", it.quote) }
    }

    companion object {
    /**
     * The Library's search. Ordinary words that name a type, a date or a state become filters, each shown
     * and removable; [removed] lists the ones taken away. If the words find items only as plain words, that
     * is what they were.
     */
    suspend fun library(
        search: Search,
        zone: ZoneId,
        text: String,
        limit: Int,
        folderId: Long? = null,
        collectionId: Long? = null,
        removed: List<String> = emptyList(),
    ): LibraryResult {
        val typed = SearchQuery.parse(text)
        suspend fun plain() = search.run(typed, limit, folderId, collectionId).let { LibraryResult(it.first, it.second) }
        val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() && !SearchQuery.FILTER.matches(it) }
        if (words.size < 2) return plain()
        var request = Interpreter.interpret(words.joinToString(" "), LocalDate.now(zone), keep = QueryPlan.SOFT)
        if (request.chips().all { it.type == Chip.Type.TERM }) return plain()
        removed.forEach { label -> request.chips().find { it.label == label }?.let { request = request.without(it) } }
        val money = request.minAmount != null || request.maxAmount != null
        val query = typed.copy(
            terms = request.terms,
            quoted = request.quoted,
            matched = request.terms,
            tags = typed.tags + request.tags,
            currency = if (money) request.currency else typed.currency,
            minAmount = request.minAmount ?: typed.minAmount,
            maxAmount = request.maxAmount ?: typed.maxAmount,
            savedFromDay = request.saved?.takeUnless { it.outside }?.from ?: typed.savedFromDay,
            savedToDay = request.saved?.takeUnless { it.outside }?.to ?: typed.savedToDay,
            sort = if (request.newest && typed.sort == SearchQuery.Sort.RELEVANCE) SearchQuery.Sort.NEWEST else typed.sort,
        )
        val (ran, found) = search.run(query, limit, folderId, collectionId, extra = conditions(request, zone))
        val note = untimed(search, query, request, zone, limit, folderId, collectionId)
        // A filter that finds nothing is an answer. Only titles that say the words may join the results.
        val strict = request.without.isNotEmpty() || money || request.progress != null ||
            request.minRuntime != null || request.maxRuntime != null
        if (removed.isEmpty() && !strict) {
            val literal = plain().items
            // A title like "The Day After Tomorrow" is not a date.
            val phrase = words.joinToString(" ")
            var titled = literal.filter { it.title.contains(phrase, ignoreCase = true) }
            // A type word such as "file" must not hide a title that says every word typed.
            if (request.saved == null && request.due == null && request.completed == null && !request.deadline) {
                val each = typed.terms.map { Group(it, listOf(it)) }
                titled = titled + literal.filter { Ranker.titleHits(it.title, each) == each.size }
            }
            if (titled.isNotEmpty()) {
                val shown = (titled + found).distinctBy { it.id }.take(limit)
                return LibraryResult(ran.copy(matched = (typed.terms + ran.matched).distinct()), shown, request.chips(), note)
            }
        }
        return LibraryResult(ran, found, request.chips(), note)
    }

    /** Which films and series a running-time filter could not judge, by name. */
    private suspend fun untimed(
        search: Search,
        query: SearchQuery,
        request: Request,
        zone: ZoneId,
        limit: Int,
        folderId: Long?,
        collectionId: Long?,
    ): String? {
        if (request.minRuntime == null && request.maxRuntime == null) return null
        // The same question without the running time, among those that have none.
        val others = conditions(request.copy(minRuntime = null, maxRuntime = null), zone) + (
            "items.id IN (SELECT itemId FROM entries WHERE type IN ('MOVIE', 'SERIES') AND " +
                "CAST(coalesce(json_extract(CASE WHEN json_valid(fields) THEN fields END, '$.runtime'), 0) AS INTEGER) <= 0)" to
                emptyList()
            )
        val titles = search.run(query, limit, folderId, collectionId, extra = others).second.map { "“${it.title}”" }
        if (titles.isEmpty()) return "Only films and series with a running time typed in are counted."
        val more = if (titles.size > NAMED) " and ${titles.size - NAMED} more" else ""
        return "Not listed, because no running time is typed in: ${titles.take(NAMED).joinToString()}$more."
    }

    /** Filters the search box has no syntax for. Only names of TuckCue's own enums are written into the SQL. */
    private fun conditions(request: Request, zone: ZoneId): List<Pair<String, List<Any>>> = buildList {
        if (request.only.isNotEmpty()) add("items.id IN (${request.only.joinToString { "?" }})" to request.only)
        if (request.minRuntime != null || request.maxRuntime != null) {
            add(
                "items.id IN (SELECT itemId FROM entries WHERE type IN ('MOVIE', 'SERIES') AND json_valid(fields) " +
                    "AND CAST(json_extract(fields, '$.runtime') AS INTEGER) BETWEEN ? AND ?)" to
                    listOf((request.minRuntime ?: 1).toLong(), (request.maxRuntime ?: Int.MAX_VALUE).toLong()),
            )
        }
        if (request.kinds.isNotEmpty()) add("items.kind IN (${request.kinds.joinToString { "'${it.name}'" }})" to emptyList())
        val taskOnly = request.kinds == setOf(Kind.TASK)
        fun millis(day: Long) = LocalDate.ofEpochDay(day).atStartOfDay(zone).toInstant().toEpochMilli()
        request.without.forEach { word ->
            val forms = SearchQuery.matchExpression(listOf(QueryPlan.excluded(word)))
            add("items.id NOT IN (SELECT rowid FROM search_doc WHERE search_doc MATCH ?)" to listOf(forms))
        }
        request.saved?.takeIf { it.outside }?.let {
            add(
                "(items.createdAt < ? OR items.createdAt >= ?)" to
                    listOf(it.from?.let(::millis) ?: 0L, it.to?.let { to -> millis(to + 1) } ?: Long.MAX_VALUE),
            )
        }
        request.completed?.let {
            // "More than 2 weeks ago" has no start.
            val within = "items.completedAt >= ? AND items.completedAt < ?"
            add(
                (if (it.outside) "items.completedAt IS NOT NULL AND NOT ($within)" else within) to
                    listOf(it.from?.let(::millis) ?: 0L, it.to?.let { to -> millis(to + 1) } ?: Long.MAX_VALUE),
            )
        }
        request.due?.let { due ->
            val from = due.from ?: (Long.MIN_VALUE + 1)
            val to = due.to ?: Long.MAX_VALUE
            val any = mutableListOf("items.dueDay BETWEEN ? AND ?")
            val args = mutableListOf<Any>(from, to)
            // A reminder that has rung stays open until marked done.
            any += "EXISTS(SELECT 1 FROM reminders WHERE reminders.itemId = items.id AND state IN ('SCHEDULED', 'FIRED') " +
                "AND COALESCE(snoozedUntil, nextAt) >= ? AND COALESCE(snoozedUntil, nextAt) < ?)"
            args += due.from?.let(::millis) ?: 0L
            args += millis(to + 1)
            // "Overdue" means the owner's own due dates and reminders, not every past date written anywhere.
            if (due.from != null) {
                if (!taskOnly) {
                    any += "EXISTS(SELECT 1 FROM facts WHERE facts.itemId = items.id AND type IN ('DATE', 'ACTION') " +
                        "AND state != 'DISMISSED' AND value BETWEEN ? AND ?)"
                    args += from
                    args += to
                    any += "EXISTS(SELECT 1 FROM entries WHERE entries.itemId = items.id AND $ENTRY_DAY BETWEEN ? AND ?)"
                    args += from
                    args += to
                }
            }
            // No due date makes the comparison NULL, and NOT NULL would drop the item instead of keeping it.
            val within = any.joinToString(" OR ", "(", ")")
            add((if (due.outside) "NOT coalesce($within, 0)" else within) to args)
        }
        if (request.deadline) {
            add(
                "(items.dueDay IS NOT NULL OR EXISTS(SELECT 1 FROM facts WHERE facts.itemId = items.id AND type IN ('DATE', 'ACTION') " +
                    "AND state != 'DISMISSED') OR EXISTS(SELECT 1 FROM entries WHERE entries.itemId = items.id AND $ENTRY_DAY IS NOT NULL) " +
                    "OR EXISTS(SELECT 1 FROM reminders WHERE reminders.itemId = items.id AND state IN ('SCHEDULED', 'FIRED')))" to
                    emptyList(),
            )
        }
        val dated = request.due != null || request.deadline
        val progress = request.progress
        when {
            taskOnly && progress == Progress.DONE -> add("items.completedAt IS NOT NULL" to emptyList())
            taskOnly || dated -> add("items.completedAt IS NULL" to emptyList())
        }
        val types = request.entryType?.let { setOf(it) } ?: request.media
        if (progress != null && !taskOnly) {
            val status = when (progress) {
                Progress.NOT_DONE -> if (types.isEmpty()) "status IN ('WANT', 'ACTIVE')" else "(status IS NULL OR status != 'DONE')"
                else -> "status = '${progress.name}'"
            }
            val of = if (types.isEmpty()) "" else " AND type IN (${types.joinToString { "'${it.name}'" }})"
            add("items.id IN (SELECT itemId FROM entries WHERE $status$of)" to emptyList())
        } else if (progress == null) {
            // Marked with the type, or not marked at all and saying so itself.
            request.entryType?.let { type ->
                add(
                    "(items.id IN (SELECT itemId FROM entries WHERE type = '${type.name}') OR (items.id NOT IN (SELECT itemId FROM entries) " +
                        "AND items.id IN (SELECT rowid FROM search_doc WHERE search_doc MATCH ?)))" to
                        listOf(SearchQuery.matchExpression(listOf(describing(type)))),
                )
            }
        }
    }

    private fun describing(type: EntryType): List<String> = when (type) {
        EntryType.RECIPE -> listOf("recipe", "recipes", "ingredients", "रेसिपी", "রেসিপি")
        EntryType.MOVIE -> listOf("film", "films", "movie", "movies", "फिल्म", "সিনেমা")
        EntryType.BOOK -> listOf("book", "books", "किताब", "বই")
        EntryType.ARTICLE -> listOf("article", "articles")
        EntryType.BILL -> listOf("bill", "bills", "बिल", "বিল")
        EntryType.MUSIC -> listOf("music", "song", "songs", "गाना", "गाने", "संगीत", "গান", "সঙ্গীত")
        EntryType.GUIDE -> listOf("guide", "guides", "गाइड", "গাইড")
        else -> listOf(type.label.lowercase(), type.label.lowercase() + "s")
    }.map { java.text.Normalizer.normalize(it, java.text.Normalizer.Form.NFKC) + Multilingual.EXACT }

        const val LIMIT = 500
        const val SHOWN = 20
        const val SUMMARISED = 10
        private const val QUOTE = 160
        private const val NAMED = 5
        private const val UNDATED = Long.MAX_VALUE
        private val SETTLED = Regex("(?i)already paid|paid in full|paid on|payment (received|successful|completed?)|cancelled")
    }
}
