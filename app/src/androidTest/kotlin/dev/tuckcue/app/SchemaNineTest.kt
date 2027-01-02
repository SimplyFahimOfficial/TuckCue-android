package dev.tuckcue.app

import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.planning.Organizer
import dev.tuckcue.app.storage.Backup
import dev.tuckcue.app.storage.EntryFields
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.EncryptedDatabase
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.PastResult
import dev.tuckcue.app.storage.SearchAlias
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Earlier AI results, the owner's search words and their own categories. */
@RunWith(AndroidJUnit4::class)
class SchemaNineTest {
    private fun past(itemId: Long) = PastResult(0, itemId, "GROQ", "synthetic/model", false, 42, "{}")

    @Test
    fun earlierResultsAndSearchWordsTravelInABackup(): Unit = runBlocking {
        val passphrase = "synthetic passphrase".toCharArray()
        TestLibrary().use { library ->
            TestLibrary().use { clean ->
                val repository = library.repository
                val item = repository.insert(Item(kind = Kind.NOTE, title = "Synthetic", body = "Synthetic", createdAt = 1))
                repository.online.insert(past(item.id))
                repository.knowledge.put(SearchAlias("chariot", "wombatron"))
                val archive = ByteArrayOutputStream()
                Backup(repository, iterations = 10_000).export(archive, passphrase)
                Backup(clean.repository).restore(archive.toByteArray().inputStream(), passphrase)
                val restored = clean.repository.items.all().single()
                assertEquals(listOf(past(restored.id)), clean.repository.online.history(restored.id).map { it.copy(id = 0) })
                assertEquals(listOf(SearchAlias("chariot", "wombatron")), clean.repository.knowledge.aliases())
                // Deleting the item takes its earlier results with it.
                clean.repository.delete(restored.id)
                assertEquals(emptyList<PastResult>(), clean.repository.online.history(restored.id))
            }
        }
    }

    @Test
    fun anOwnersCategoryIsSearchableAndTravelsInABackup(): Unit = runBlocking {
        val passphrase = "synthetic passphrase".toCharArray()
        TestLibrary().use { library ->
            TestLibrary().use { clean ->
                val repository = library.repository
                val item = repository.insert(Item(kind = Kind.NOTE, title = "Synthetic", body = "Synthetic", createdAt = 1))
                Organizer(repository).setEntry(item.id, EntryType.CUSTOM, null, mapOf("category" to "Wombatron"), "", 2)
                assertEquals(listOf(item.id), repository.search("wombatron").second.map { it.id })
                val archive = ByteArrayOutputStream()
                Backup(repository, iterations = 10_000).export(archive, passphrase)
                Backup(clean.repository).restore(archive.toByteArray().inputStream(), passphrase)
                val entry = clean.repository.knowledge.entry(clean.repository.items.all().single().id)!!
                assertEquals(EntryType.CUSTOM, entry.type)
                assertEquals("Wombatron", EntryFields.read(entry.fields)["category"])
            }
        }
    }

    @Test
    fun aVersionEightLibraryGainsTheNewTablesAndKeepsItsItems(): Unit = runBlocking {
        TestLibrary().use { library ->
            val name = "schema8-${System.nanoTime()}.db"
            val file = targetContext.getDatabasePath(name).apply { parentFile!!.mkdirs() }
            val key = library.vault.secret("database", mayCreate = false)
            val assets = InstrumentationRegistry.getInstrumentation().context.assets
            val schema = JSONObject(assets.open("dev.tuckcue.app.storage.TuckCueDatabase/8.json").bufferedReader().readText())
                .getJSONObject("database")
            EncryptedDatabase.driver(key).open(file.path).use { db ->
                val entities = schema.getJSONArray("entities")
                for (i in 0 until entities.length()) {
                    val entity = entities.getJSONObject(i)
                    val table = entity.getString("tableName")
                    db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                    val indices = entity.optJSONArray("indices") ?: continue
                    for (j in 0 until indices.length()) {
                        db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                    }
                }
                val setup = schema.getJSONArray("setupQueries")
                for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
                db.execSQL(
                    "INSERT INTO items(id,uuid,kind,title,titleEdited,body,summary,tags,userTags,extractedText,captureStatus," +
                        "analysisStatus,analysisNote,privacy,revision,analyzedRevision,aiRevision,createdAt,updatedAt," +
                        "sizeBytes,favorite,meta,extractorVersion,priority,custom) VALUES " +
                        "(1,'u1','NOTE','Kept',0,'written by version eight','','','','','SAVED','LOCAL_COMPLETE','','PRIVATE',1,1,0,5,5," +
                        "0,0,'',1,0,'{}')",
                )
                db.execSQL("PRAGMA user_version = 8")
            }
            val upgraded = EncryptedDatabase.open(targetContext, library.vault, name)
            try {
                assertEquals("written by version eight", upgraded.items().get(1)!!.body)
                upgraded.online().insert(past(1))
                assertEquals(1, upgraded.online().history(1).size)
                upgraded.knowledge().put(SearchAlias("a", "b"))
                assertEquals(1, upgraded.knowledge().aliases().size)
            } finally {
                upgraded.close()
                targetContext.deleteDatabase(name)
            }
        }
    }
}
