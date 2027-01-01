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

    /** A checklist note of everything the chosen recipes need, linked to them. Null if they list nothing. */
    suspend fun groceryList(wanted: List<Wanted>, now: Long): Item? {
        val lines = Ingredients.combine(wanted.map { RecipeLines(it.recipe.lines, it.factor) })
        if (lines.isEmpty()) return null
        val from = wanted.map {
            val scaled = it.servings?.takeIf { chosen -> it.recipe.servings != null && chosen != it.recipe.servings }
            it.recipe.title + (scaled?.let { count -> " (for $count)" } ?: "")
        }
        return checklist(
            "Grocery list: ${wanted.joinToString { it.recipe.title }}",
            "From: ${from.joinToString()}",
            lines,
            wanted.map { it.recipe.itemId },
            now,
        )
    }

    /** A note with `- [ ]` lines that says which items it was made from. */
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

    suspend fun addCard(itemId: Long, front: String, back: String, today: Long, now: Long): Boolean =
        repository.db.withWriteTransaction {
            if (repository.items.get(itemId) == null || front.isBlank() || back.isBlank()) return@withWriteTransaction false
            knowledge.insert(
                StudyCard(itemId = itemId, front = front.trim().take(MAX_CARD), back = back.trim().take(MAX_CARD), dueDay = today, createdAt = now),
            )
            true
        }

    suspend fun editCard(card: StudyCard, front: String, back: String) {
        if (front.isBlank() || back.isBlank()) return
        knowledge.update(card.copy(front = front.trim().take(MAX_CARD), back = back.trim().take(MAX_CARD)))
    }

    suspend fun review(card: StudyCard, good: Boolean, today: Long, now: Long) =
        knowledge.update(Leitner.review(card, good, today, now))

    /** Adds to the end of [plan]. False if there is nothing to add or the linked item is gone. */
    suspend fun addToPlan(plan: String, itemId: Long?, day: Long?, note: String): Boolean = repository.db.withWriteTransaction {
        val name = plan.trim().take(MAX_PLAN_NAME)
        if (name.isEmpty() || (itemId == null && note.isBlank())) return@withWriteTransaction false
        if (itemId != null && repository.items.get(itemId) == null) return@withWriteTransaction false
        val last = knowledge.planEntries().filter { it.plan == name }.maxOfOrNull { it.position } ?: -1
        knowledge.insert(
            PlanEntry(plan = name, itemId = itemId, day = day, position = last + 1, note = note.trim().take(MAX_NOTE)),
        )
        true
    }

    suspend fun editPlanEntry(id: Long, day: Long?, note: String) = changePlanEntry(id) {
        it.copy(day = day, note = note.trim().take(MAX_NOTE))
    }

    suspend fun setPlanDone(id: Long, done: Boolean) = changePlanEntry(id) { it.copy(done = done) }

    private suspend fun changePlanEntry(id: Long, change: (PlanEntry) -> PlanEntry): Unit = repository.db.withWriteTransaction {
        knowledge.planEntries().find { it.id == id }?.let { knowledge.update(change(it)) }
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
        group.forEachIndexed { index, row -> if (row.position != index) knowledge.update(row.copy(position = index)) }
    }

    suspend fun deletePlan(plan: String): Unit = repository.db.withWriteTransaction {
        knowledge.planEntries().filter { it.plan == plan }.forEach { knowledge.dropPlanEntry(it.id) }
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
    }
}
