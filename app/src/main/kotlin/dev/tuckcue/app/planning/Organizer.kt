package dev.tuckcue.app.planning

import androidx.room3.withWriteTransaction
import dev.tuckcue.app.sources.Recipe
import dev.tuckcue.app.storage.Entry
import dev.tuckcue.app.storage.EntryFields
import dev.tuckcue.app.storage.EntryStatus
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.PlanEntry
import dev.tuckcue.app.storage.Relation
import dev.tuckcue.app.storage.RelationKind
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.StudyCard
import dev.tuckcue.app.storage.Tags
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** What is known about making one recipe. [servings] is null when nothing states it. */
data class RecipeSource(val itemId: Long, val title: String, val lines: List<String>, val servings: Int?)

/** One recipe chosen for a grocery list, cooked for [servings] people where its own number is known. */
data class Wanted(val recipe: RecipeSource, val servings: Int? = null) {
    val factor: Double
        get() {
            val stated = recipe.servings ?: return 1.0
            return (servings ?: stated).toDouble() / stated
        }
}

/** Another item that may belong with one, and why. */
data class Suggestion(val itemId: Long, val title: String, val reasons: List<String>)

/** The writes behind the organising screens, on the repository so they can be tested on a database. */
class Organizer(private val repository: Repository) {
    private val knowledge = repository.knowledge

    /** Saves what an item is. False if the item no longer exists. */
    suspend fun setEntry(
        itemId: Long,
        type: EntryType,
        status: EntryStatus?,
        fields: Map<String, String>,
        source: String,
        now: Long,
    ): Boolean = repository.db.withWriteTransaction {
        repository.items.get(itemId) ?: return@withWriteTransaction false
        knowledge.put(Entry(itemId, type, status, EntryFields.write(fields), source, now))
        repository.refreshIndex(itemId)
        true
    }

    /** Changes the current entry, keeping whatever [change] leaves alone. */
    suspend fun updateEntry(itemId: Long, now: Long, change: (Entry) -> Entry): Unit = repository.db.withWriteTransaction {
        val entry = knowledge.entry(itemId) ?: return@withWriteTransaction
        knowledge.put(change(entry).copy(itemId = itemId, updatedAt = now))
        repository.refreshIndex(itemId)
    }

    suspend fun removeEntry(itemId: Long): Unit = repository.db.withWriteTransaction {
        knowledge.dropEntry(itemId)
        repository.refreshIndex(itemId)
    }

    /** One link of a kind between two items, whichever way round it was made. */
    suspend fun relate(fromId: Long, toId: Long, kind: RelationKind, now: Long): Boolean = repository.db.withWriteTransaction {
        if (fromId == toId || repository.items.get(fromId) == null || repository.items.get(toId) == null) {
            return@withWriteTransaction false
        }
        val reversed = knowledge.relationsOf(fromId).any { it.kind == kind && it.fromId == toId && it.toId == fromId }
        // The other direction is the same link for "related", and a loop for the rest.
        if (reversed) return@withWriteTransaction false
        knowledge.insert(Relation(fromId = fromId, toId = toId, kind = kind, createdAt = now)) > 0
    }

    /**
     * The ingredient lines of an item: what the owner typed in its details, else the recipe the page
     * stated, else the lines under an "Ingredients" heading in its text. Null if the item is gone.
     */
    suspend fun recipe(itemId: Long): RecipeSource? {
        val item = repository.items.get(itemId) ?: return null
        val fields = EntryFields.read(knowledge.entry(itemId)?.fields ?: "{}")
        val page = repository.online.source(itemId)?.recipe?.takeIf { it.isNotEmpty() }
            ?.let { runCatching { Json.decodeFromString(Recipe.serializer(), it) }.getOrNull() }
        val lines = fields["ingredients"]?.lines()?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() }
            ?: page?.ingredients?.takeIf { it.isNotEmpty() }
            ?: Ingredients.section(item.body).ifEmpty { Ingredients.section(item.extractedText) }
        val servings = Ingredients.servings(fields["servings"].orEmpty()) ?: Ingredients.servings(page?.servings.orEmpty())
        return RecipeSource(itemId, item.title, lines, servings)
    }

    /** What the owner listed in the Pantry plan; a ticked line has run out. */
    suspend fun pantry(): List<String> =
        knowledge.planEntries().filter { it.plan.equals(PANTRY, ignoreCase = true) && !it.done }.map { it.note }

    /** A checklist note of what the chosen recipes need beyond the pantry, linked to them. Null if they list nothing. */
    suspend fun groceryList(wanted: List<Wanted>, now: Long): Item? {
        val (lines, covered) = Ingredients.shop(wanted.map { RecipeLines(it.recipe.lines, it.factor) }, pantry())
        if (lines.isEmpty() && covered.isEmpty()) return null
        val from = wanted.map {
            val scaled = it.servings?.takeIf { chosen -> it.recipe.servings != null && chosen != it.recipe.servings }
            it.recipe.title + (scaled?.let { count -> " (for $count)" } ?: "")
        }
        return checklist(
            "Grocery list: ${wanted.joinToString { it.recipe.title }}",
            "From: ${from.joinToString()}" +
                if (covered.isEmpty()) "" else "\nAlready in the pantry: ${covered.joinToString()}",
            lines,
            wanted.map { it.recipe.itemId },
            now,
        )
    }

    /** A note with `- [ ]` lines that says which items it was made from. */
    /** A note of [body] linked to the items it was drawn from. */
    suspend fun noteFrom(title: String, body: String, sources: List<Long>, now: Long): Item = repository.db.withWriteTransaction {
        // Private like any note, so nothing read from a private item becomes less private.
        val note = repository.insert(Item(kind = Kind.NOTE, title = title.take(120), titleEdited = true, body = body, createdAt = now))
        sources.distinct().forEach { relate(note.id, it, RelationKind.EXTRACTED_FROM, now) }
        note
    }

    private suspend fun checklist(title: String, intro: String, lines: List<String>, sources: List<Long>, now: Long): Item =
        repository.db.withWriteTransaction {
            // A note is private by default, so nothing read from a private item becomes less private.
            val note = repository.insert(
                Item(
                    kind = Kind.NOTE,
                    title = title.take(120),
                    titleEdited = true,
                    body = (listOf(intro, "").filter { intro.isNotEmpty() } + lines.map { "- [ ] $it" }).joinToString("\n"),
                    createdAt = now,
                ),
            )
            sources.distinct().forEach { relate(note.id, it, RelationKind.EXTRACTED_FROM, now) }
            note
        }

    /**
     * A recipe, product or place found inside another item, as an item of its own that points back to it.
     * It is a private note, so nothing in it becomes less private than where it came from. Null if the
     * source is gone or there is no title.
     */
    suspend fun saveAsItem(sourceId: Long, type: EntryType, title: String, text: String, now: Long): Item? =
        repository.db.withWriteTransaction {
            val source = repository.items.get(sourceId)
            if (source == null || title.isBlank()) return@withWriteTransaction null
            val note = repository.insert(
                Item(kind = Kind.NOTE, title = title.trim().take(120), titleEdited = true, body = text.trim(), createdAt = now),
            )
            val offered = EntryTypes.fields(type).map { it.key }.toSet()
            val fields = EntryFields.read(knowledge.entry(sourceId)?.fields ?: "{}").toMutableMap()
            source.sourceUrl?.let { fields.putIfAbsent("url", it) }
            // Blank text keeps what the source already had.
            if (text.isNotBlank()) {
                if (type == EntryType.RECIPE) fields["ingredients"] = text
                if (type == EntryType.PLACE) fields["address"] = text
            }
            if (type == EntryType.RECIPE) recipe(sourceId)?.servings?.let { fields["servings"] = it.toString() }
            setEntry(note.id, type, null, fields.filterKeys { it in offered }, "“${source.title.take(80)}”", now)
            relate(note.id, sourceId, RelationKind.EXTRACTED_FROM, now)
            note
        }

    /**
     * Items not yet linked to this one that share a tag, a maker or subject, or a web link with it, most
     * reasons first. Only exact matches count, and everything is read on the phone.
     */
    suspend fun suggestions(itemId: Long): List<Suggestion> {
        val item = repository.items.get(itemId) ?: return emptyList()
        val skip = knowledge.relationsOf(itemId).flatMap { listOf(it.fromId, it.toId) }.toSet() + itemId
        val found = LinkedHashMap<Long, Pair<String, LinkedHashSet<String>>>()
        fun add(other: Item, reason: String) {
            if (other.id !in skip) found.getOrPut(other.id) { other.title to LinkedHashSet() }.second += reason
        }
        for (tag in Tags.list(item.userTags).take(MAX_CLUES)) {
            repository.search("tag:$tag", MAX_MATCHES, literal = true).second.forEach { add(it, "Tag: $tag") }
        }
        val mine = EntryFields.read(knowledge.entry(itemId)?.fields ?: "{}")
        for (key in listOf("creator", "subject")) {
            val value = mine[key] ?: continue
            for (other in repository.search(value, MAX_MATCHES, literal = true).second) {
                val theirs = knowledge.entry(other.id)?.let { EntryFields.read(it.fields)[key] }
                if (theirs.equals(value, ignoreCase = true)) add(other, "Same ${if (key == "creator") "maker" else key}: $value")
            }
        }
        val links = (listOfNotNull(item.sourceUrl, mine["url"]) + WEB_LINK.findAll(item.body).map { it.value.trimEnd('.', ',', ')') })
            .distinct().take(MAX_CLUES)
        for (link in links) {
            for (other in repository.search(link, MAX_MATCHES, literal = true).second) {
                val theirs = knowledge.entry(other.id)?.let { EntryFields.read(it.fields)["url"] }
                val same = other.sourceUrl == link || theirs == link || WEB_LINK.findAll(other.body).any { it.value.trimEnd('.', ',', ')') == link }
                if (same) add(other, "Same link")
            }
        }
        return found.map { (id, value) -> Suggestion(id, value.first, value.second.toList()) }
            .sortedByDescending { it.reasons.size }.take(5)
    }

    suspend fun addCard(itemId: Long, front: String, back: String, today: Long, now: Long): Boolean =
        repository.db.withWriteTransaction {
            if (repository.items.get(itemId) == null || front.isBlank() || back.isBlank()) return@withWriteTransaction false
            knowledge.insert(
                StudyCard(itemId = itemId, front = front.trim().take(MAX_CARD), back = back.trim().take(MAX_CARD), dueDay = today, createdAt = now),
            )
            repository.refreshIndex(itemId)
            true
        }

    suspend fun editCard(card: StudyCard, front: String, back: String) {
        if (front.isBlank() || back.isBlank()) return
        knowledge.update(card.copy(front = front.trim().take(MAX_CARD), back = back.trim().take(MAX_CARD)))
        repository.refreshIndex(card.itemId)
    }

    suspend fun deleteCard(card: StudyCard) {
        knowledge.dropCard(card.id)
        repository.refreshIndex(card.itemId)
    }

    suspend fun review(card: StudyCard, good: Boolean, today: Long, now: Long) =
        knowledge.update(Leitner.review(card, good, today, now))

    /** Adds to the end of [plan]. False if there is nothing to add or the linked item is gone. */
    suspend fun addToPlan(plan: String, itemId: Long?, day: Long?, note: String): Boolean = repository.db.withWriteTransaction {
        val name = plan.trim().take(MAX_PLAN_NAME)
        if (name.isEmpty() || (itemId == null && note.isBlank())) return@withWriteTransaction false
        if (itemId != null && repository.items.get(itemId) == null) return@withWriteTransaction false
        val all = knowledge.planEntries()
        val own = all.filter { it.plan == name }
        // A new plan goes last once the owner has put plans in an order; until then they go by name.
        val position = own.maxOfOrNull { it.position + 1 }
            ?: all.maxOfOrNull { it.position / PLAN_BLOCK }?.takeIf { it > 0 }?.let { (it + 1) * PLAN_BLOCK } ?: 0
        knowledge.insert(PlanEntry(plan = name, itemId = itemId, day = day, position = position, note = note.trim().take(MAX_NOTE)))
        itemId?.let { repository.refreshIndex(it) }
        true
    }

    suspend fun editPlanEntry(id: Long, day: Long?, note: String) = changePlanEntry(id) {
        it.copy(day = day, note = note.trim().take(MAX_NOTE))
    }

    suspend fun setPlanDone(id: Long, done: Boolean) = changePlanEntry(id) { it.copy(done = done) }

    private suspend fun changePlanEntry(id: Long, change: (PlanEntry) -> PlanEntry): Unit = repository.db.withWriteTransaction {
        knowledge.planEntries().find { it.id == id }?.let { entry ->
            knowledge.update(change(entry))
            entry.itemId?.let { repository.refreshIndex(it) }
        }
    }

    suspend fun deletePlanEntry(id: Long): Unit = repository.db.withWriteTransaction {
        val item = knowledge.plannedItem(id)
        knowledge.dropPlanEntry(id)
        item?.let { repository.refreshIndex(it) }
    }

    /** Swaps an entry with its neighbour among those of the same plan and day. */
    suspend fun movePlanEntry(id: Long, up: Boolean): Unit = repository.db.withWriteTransaction {
        val all = knowledge.planEntries()
        val entry = all.find { it.id == id } ?: return@withWriteTransaction
        val group = all.filter { it.plan == entry.plan && it.day == entry.day }.toMutableList()
        val from = group.indexOfFirst { it.id == id }
        val to = from + if (up) -1 else 1
        if (to !in group.indices) return@withWriteTransaction
        java.util.Collections.swap(group, from, to)
        val block = all.filter { it.plan == entry.plan }.minOf { it.position / PLAN_BLOCK } * PLAN_BLOCK
        group.forEachIndexed { index, row -> if (row.position != block + index) knowledge.update(row.copy(position = block + index)) }
    }

    /** False if the new name is blank or another plan has it. */
    suspend fun renamePlan(plan: String, to: String): Boolean = repository.db.withWriteTransaction {
        val name = to.trim().take(MAX_PLAN_NAME)
        val all = knowledge.planEntries()
        if (name.isEmpty() || all.any { it.plan != plan && it.plan.equals(name, ignoreCase = true) }) {
            return@withWriteTransaction false
        }
        all.filter { it.plan == plan }.forEach { knowledge.update(it.copy(plan = name)) }
        all.filter { it.plan == plan }.mapNotNull { it.itemId }.distinct().forEach { repository.refreshIndex(it) }
        true
    }

    /** Moves a whole plan one place. The order is kept in the entries' positions, so backups carry it. */
    suspend fun movePlan(plan: String, up: Boolean): Unit = repository.db.withWriteTransaction {
        val all = knowledge.planEntries()
        val order = planOrder(all).toMutableList()
        val from = order.indexOf(plan)
        val to = from + if (up) -1 else 1
        if (from < 0 || to !in order.indices) return@withWriteTransaction
        java.util.Collections.swap(order, from, to)
        for (row in all) {
            val position = order.indexOf(row.plan) * PLAN_BLOCK + row.position % PLAN_BLOCK
            if (position != row.position) knowledge.update(row.copy(position = position))
        }
    }

    /** Unticks every entry, to start a routine again. */
    suspend fun resetPlan(plan: String): Unit = repository.db.withWriteTransaction {
        knowledge.planEntries().filter { it.plan == plan && it.done }.forEach { knowledge.update(it.copy(done = false)) }
    }

    suspend fun deletePlan(plan: String): Unit = repository.db.withWriteTransaction {
        val rows = knowledge.planEntries().filter { it.plan == plan }
        rows.forEach { knowledge.dropPlanEntry(it.id) }
        rows.mapNotNull { it.itemId }.distinct().forEach { repository.refreshIndex(it) }
    }

    /** A checklist of a plan as it is saved, linked to the items it mentions. Null if the plan is empty. */
    suspend fun planChecklist(plan: String, now: Long): Item? {
        val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
        val sources = mutableListOf<Long>()
        val lines = knowledge.planEntries().filter { it.plan == plan }.map { entry ->
            val item = entry.itemId?.let { repository.items.get(it) }?.takeIf { it.deletedAt == null }
            item?.let { sources += it.id }
            val what = listOfNotNull(entry.note.replace(Regex("\\s+"), " ").takeIf { it.isNotEmpty() }, item?.title).joinToString(" · ")
            (entry.day?.let { LocalDate.ofEpochDay(it).format(date) + ": " } ?: "") + what.ifEmpty { "(item in the trash)" }
        }
        if (lines.isEmpty()) return null
        return checklist("$plan checklist", "", lines, sources, now)
    }

    companion object {
        const val MAX_CARD = 4_000
        const val MAX_NOTE = 2_000
        const val MAX_PLAN_NAME = 60
        const val PANTRY = "Pantry"
        private const val PLAN_BLOCK = 100_000
        private const val MAX_CLUES = 5
        private const val MAX_MATCHES = 20
        private val WEB_LINK = Regex("https?://[^\\s<>\"]+")

        /** Plan names as the owner arranged them; plans never moved go by name. */
        fun planOrder(entries: List<PlanEntry>): List<String> = entries.groupBy { it.plan }
            .map { (plan, own) -> plan to own.minOf { it.position / PLAN_BLOCK } }
            .sortedWith(compareBy<Pair<String, Int>> { it.second }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.first })
            .map { it.first }
    }
}
