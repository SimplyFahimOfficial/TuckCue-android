package dev.tuckcue.app.storage

import androidx.room3.withWriteTransaction
import dev.tuckcue.app.extract.LocalAnalyzer
import dev.tuckcue.app.search.SearchQuery
import dev.tuckcue.app.search.Search

/** Every write keeps the item row, its facts and its search entry in one transaction. */
class Repository(val db: TuckCueDatabase, val attachments: AttachmentStore) {
    val items = db.items()
    val reminders = db.reminders()

    suspend fun insert(item: Item): Item = db.withWriteTransaction {
        val id = items.insert(item)
        item.copy(id = id).also { reindex(it) }
    }

    suspend fun update(item: Item) {
        db.withWriteTransaction {
            items.update(item)
            reindex(item)
        }
    }

    /** Applies [change] to the current row. Returns null if the item was deleted meanwhile. */
    suspend fun modify(id: Long, change: (Item) -> Item): Item? = db.withWriteTransaction {
        items.get(id)?.let(change)?.also {
            items.update(it)
            reindex(it)
        }
    }

    /**
     * A user edit: bumps the revision so older analysis results are discarded. Resetting the status
     * stops a discarded run from being mistaken for one that crashed.
     */
    suspend fun edit(id: Long, now: Long, change: (Item) -> Item): Item? = modify(id) { old ->
        change(old).copy(revision = old.revision + 1, updatedAt = now, analysisStatus = AnalysisStatus.PENDING, analysisNote = "")
    }

    /**
     * Writes analysis output only if the item still has the analysed [revision].
     * Returns false for a stale or deleted item.
     */
    suspend fun applyAnalysis(id: Long, revision: Int, facts: List<Fact>?, change: (Item) -> Item): Boolean =
        db.withWriteTransaction {
            val current = items.get(id)
            if (current == null || current.revision != revision) return@withWriteTransaction false
            val updated = change(current)
            items.update(updated)
            if (facts != null) {
                items.clearFacts(id)
                items.addFacts(facts)
            }
            reindex(updated)
            true
        }

    suspend fun delete(id: Long) {
        // Read inside the transaction so a file attached a moment ago is not left behind.
        val item = db.withWriteTransaction {
            items.get(id)?.also {
                items.unindex(id)
                items.delete(id)
            }
        }
        item?.attachment?.let(attachments::delete)
    }

    suspend fun search(text: String, limit: Int = 50): Pair<SearchQuery, List<Item>> = Search(db).run(text, limit)

    suspend fun rebuildIndex() {
        db.withWriteTransaction {
            items.clearIndex()
            items.all().forEach { reindex(it) }
        }
    }

    private suspend fun reindex(item: Item) {
        val text = listOf(item.title, item.body, item.sourceUrl.orEmpty(), item.extractedText, item.summary, item.tags)
        items.index(item.id, LocalAnalyzer.normalize(text.joinToString("\n")))
    }
}
