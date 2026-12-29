package dev.tuckcue.app.storage

import android.content.Context
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import kotlinx.coroutines.Dispatchers
import net.zetetic.database.DatabaseErrorHandler
import net.zetetic.database.sqlcipher.driver.SQLCipherDriver

object EncryptedDatabase {

    fun driver(rawKey: ByteArray): SQLCipherDriver {
        System.loadLibrary("sqlcipher")
        // Raw-key syntax skips SQLCipher's password KDF, which a random 256-bit key does not need.
        val password = "x'${rawKey.joinToString("") { "%02x".format(it) }}'".toByteArray()
        // The library's default handler deletes a database it cannot read, e.g. after a wrong key.
        val keepFile = DatabaseErrorHandler { _, _ -> }
        return SQLCipherDriver(password, null, keepFile)
    }

    fun open(context: Context, vault: Vault, name: String = "tuckcue.db"): TuckCueDatabase {
        val file = context.getDatabasePath(name)
        file.parentFile?.mkdirs()
        val key = vault.secret("database", mayCreate = !file.exists())
        return Room.databaseBuilder<TuckCueDatabase>(context, file.absolutePath)
            .setDriver(driver(key))
            .setQueryCoroutineContext(Dispatchers.IO)
            .addCallback(
                object : RoomDatabase.Callback() {
                    override suspend fun onOpen(connection: SQLiteConnection) {
                        // Term list used for typo correction; Room cannot declare fts5vocab tables.
                        connection.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS search_vocab USING fts5vocab(search_doc, 'row')")
                    }
                },
            )
            .build()
    }
}
