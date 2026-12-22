package pl.arekp.deskmate.personal

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val ALIAS = "deskmate.personal.v1"
private const val PREFS = "settings"

internal fun seal(key: SecretKey, id: String, data: JSONObject): ByteArray {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, key)
    cipher.updateAAD("owner:$id".toByteArray())
    return cipher.iv + cipher.doFinal(data.toString().toByteArray())
}

internal fun openRow(key: SecretKey, id: String, bytes: ByteArray): JSONObject {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
    cipher.updateAAD("owner:$id".toByteArray())
    return JSONObject(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
}

internal class Vault(context: Context) : SQLiteOpenHelper(
    context, File(context.noBackupFilesDir, "personal.db").absolutePath, null, 2,
    { error("Uszkodzona baza pamięci") }
) {
    private val keys by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }
    private fun key() = keys.getKey(ALIAS, null) as SecretKey

    override fun onCreate(db: SQLiteDatabase) {
        if (!keys.containsAlias(ALIAS)) {
            KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            }.generateKey()
        }
        db.execSQL("CREATE TABLE records(profileId TEXT NOT NULL DEFAULT 'owner', id TEXT PRIMARY KEY, expiry INTEGER, data BLOB NOT NULL)")
        Rows(db, key()).settings(JSONObject())
        createOperations(db)
    }

    private fun createOperations(db: SQLiteDatabase) =
        db.execSQL("CREATE TABLE operations(id TEXT PRIMARY KEY NOT NULL, data BLOB NOT NULL)")

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion == 1 && newVersion == 2)
        createOperations(db)
    }

    fun <T> transaction(block: Rows.(JSONObject) -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val rows = Rows(db, key())
            val prefs = rows.prefs() // także przy pustej liście sprawdź klucz
            val before = prefs.toString()
            db.delete("records", "expiry <= ?", arrayOf(System.currentTimeMillis().toString()))
            val result = rows.block(prefs)
            if (before != prefs.toString()) rows.settings(prefs)
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }
}

internal class Rows(private val db: SQLiteDatabase, private val key: SecretKey) {
    // Potwierdzenia przeżywają również clear(): spóźniona próba nie odtworzy wpisu.
    fun receipt(id: String): JSONObject? =
        db.rawQuery("SELECT data FROM operations WHERE id=?", arrayOf(id)).use {
            if (it.moveToFirst()) openRow(key, "operation:$id", it.getBlob(0)) else null
        }

    fun record(id: String, data: JSONObject) {
        db.execSQL("INSERT OR REPLACE INTO operations(id,data) VALUES(?,?)",
            arrayOf(id, seal(key, "operation:$id", data)))
    }

    fun prefs() = db.rawQuery("SELECT data FROM records WHERE id=?", arrayOf(PREFS)).use {
        check(it.moveToFirst())
        openRow(key, PREFS, it.getBlob(0))
    }

    fun settings(value: JSONObject) = write(PREFS, null, value)
    fun save(entry: Entry) = write(entry.id, entry.expiry.takeUnless { it == Long.MAX_VALUE }, entry.json())
    private fun write(id: String, expiry: Long?, data: JSONObject) {
        db.execSQL("INSERT OR REPLACE INTO records(id,expiry,data) VALUES(?,?,?)",
            arrayOf(id, expiry, seal(key, id, data)))
    }

    fun entries(journal: Boolean = false): List<Entry> {
        val filter = if (journal) "" else " AND expiry IS NULL"
        return db.rawQuery("SELECT id,data FROM records WHERE profileId='owner' AND id<>?$filter", arrayOf(PREFS)).use {
            buildList {
                while (it.moveToNext()) {
                    val id = it.getString(0)
                    add(Entry.read(id, openRow(key, id, it.getBlob(1))))
                }
            }
        }
    }

    fun delete(id: String) = db.delete("records", "id=? AND id<>?", arrayOf(id, PREFS))
    fun clear() = db.delete("records", "id<>?", arrayOf(PREFS))
}
