package org.lweb.phonemeshplus.security

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class StoredContact(
    val alias: String,
    val nodeHash: ByteArray,
    val signingPublic: ByteArray,
    val exchangePublic: ByteArray,
    val trusted: Boolean
) {
    val nodeHashHex: String get() = nodeHash.joinToString("") { "%02x".format(it) }
    val safetyCode: String get() = nodeHash.take(4).joinToString("") { "%02X".format(it) }
}

/** Stores verified identity artifacts separately from the untrusted pending-contact list. */
class ContactStore(context: Context) : SQLiteOpenHelper(context.applicationContext, "phonemesh-contacts.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE contacts (
            node_hash TEXT PRIMARY KEY NOT NULL, alias TEXT NOT NULL,
            signing_public BLOB NOT NULL, exchange_public BLOB NOT NULL,
            artifact BLOB NOT NULL, trusted INTEGER NOT NULL DEFAULT 0,
            added_at_ms INTEGER NOT NULL
        )""".trimIndent())
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    @Synchronized fun savePending(contact: VerifiedContact) = save(contact, false)
    @Synchronized fun saveTrusted(contact: VerifiedContact) = save(contact, true)

    private fun save(contact: VerifiedContact, trusted: Boolean) {
        val values = ContentValues().apply {
            put("node_hash", contact.nodeHash.joinToString("") { "%02x".format(it) })
            put("alias", contact.alias)
            put("signing_public", contact.signingPublic)
            put("exchange_public", contact.exchangePublic)
            put("artifact", contact.encodedArtifact)
            put("trusted", if (trusted) 1 else 0)
            put("added_at_ms", System.currentTimeMillis())
        }
        if (trusted) writableDatabase.insertWithOnConflict("contacts", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        else writableDatabase.insertWithOnConflict("contacts", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    @Synchronized fun revoke(nodeHash: ByteArray): Int =
        writableDatabase.delete("contacts", "node_hash = ?", arrayOf(nodeHash.joinToString("") { "%02x".format(it) }))

    @Synchronized fun approve(nodeHash: ByteArray): Int =
        writableDatabase.update("contacts", ContentValues().apply { put("trusted", 1) },
            "node_hash = ?", arrayOf(nodeHash.joinToString("") { "%02x".format(it) }))

    @Synchronized fun trustedContacts(): List<StoredContact> = query("trusted = 1")
    @Synchronized fun pendingContacts(): List<StoredContact> = query("trusted = 0")
    @Synchronized fun find(nodeHash: ByteArray): StoredContact? =
        query("node_hash = ?", arrayOf(nodeHash.joinToString("") { "%02x".format(it) })).firstOrNull()

    private fun query(selection: String, args: Array<String>? = null): List<StoredContact> {
        val result = mutableListOf<StoredContact>()
        readableDatabase.query("contacts", arrayOf("alias", "node_hash", "signing_public", "exchange_public", "trusted"),
            selection, args, null, null, "alias COLLATE NOCASE").use { c ->
            while (c.moveToNext()) {
                val hash = c.getString(1).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                result += StoredContact(c.getString(0), hash, c.getBlob(2), c.getBlob(3), c.getInt(4) == 1)
            }
        }
        return result
    }
}
