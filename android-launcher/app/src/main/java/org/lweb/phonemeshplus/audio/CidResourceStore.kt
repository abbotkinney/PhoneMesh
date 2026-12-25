package org.lweb.phonemeshplus.audio

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.security.MessageDigest

/**
 * Generic content-addressed local blob store.
 *
 * A CID is SHA-256 of the exact stored body bytes. Resource names/RIDs are
 * deliberately not accepted by this API.
 */
class CidResourceStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    companion object {
        const val DATABASE_NAME = "lweb_cid_resources.db"
        const val DATABASE_VERSION = 1
        const val DEFAULT_TTL_SECONDS = 604_800L
        const val MAX_TTL_SECONDS = 604_800L
        const val MAX_BLOB_BYTES = 32_768
        private const val TABLE = "cid_blobs"

        /**
         * Accepts only a host response containing a bounded blob whose bytes
         * independently hash to the declared CID. The CID is never used as a
         * database key until the body has passed this check.
         */
        fun persistVerifiedResponse(context: Context, response: String): String? {
            val root = try { org.json.JSONObject(response) } catch (_: Exception) { return null }
            if (!root.optBoolean("accepted", false)) return null
            val blob = root.optJSONObject("resource_blob") ?: return null
            val expectedCid = blob.optString("cid").lowercase()
            val responseCid = root.optString("expected_resource_cid").lowercase()
            if (!expectedCid.matches(Regex("^[0-9a-f]{64}$")) || responseCid != expectedCid) return null
            val encoded = blob.optString("body_b64")
            if (encoded.isBlank() || encoded.length > 44_000) return null
            val bytes = try {
                android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
            } catch (_: IllegalArgumentException) { return null }
            if (bytes.isEmpty() || bytes.size > MAX_BLOB_BYTES) return null
            val store = CidResourceStore(context.applicationContext)
            return try {
                if (store.cidFor(bytes) != expectedCid) return null
                val now = System.currentTimeMillis() / 1000L
                val storedCid = store.putByCid(bytes, now) ?: return null
                if (storedCid != expectedCid || !store.hasVerifiedCid(expectedCid, now)) null
                else expectedCid
            } finally { store.close() }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE $TABLE (
                cid_hex TEXT PRIMARY KEY NOT NULL,
                body_bytes BLOB NOT NULL,
                created_unix INTEGER NOT NULL,
                expires_unix INTEGER NOT NULL
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX cid_blobs_expiry ON $TABLE(expires_unix)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Version 1 is the initial schema. Add explicit, data-preserving migrations.
        // Do not drop content-addressed blobs during an upgrade.
    }

    fun cidFor(bodyBytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bodyBytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Synchronized
    fun putByCid(
        bodyBytes: ByteArray,
        nowUnix: Long,
        ttlSec: Long = DEFAULT_TTL_SECONDS
    ): String? {
        if (nowUnix < 0 || bodyBytes.isEmpty() || bodyBytes.size > MAX_BLOB_BYTES) return null
        if (ttlSec !in 1L..MAX_TTL_SECONDS) return null
        val expires = try { Math.addExact(nowUnix, ttlSec) }
            catch (_: ArithmeticException) { return null }
        val cid = cidFor(bodyBytes)
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(TABLE, "expires_unix<=?", arrayOf(nowUnix.toString()))
            val values = ContentValues().apply {
                put("cid_hex", cid)
                put("body_bytes", bodyBytes)
                put("created_unix", nowUnix)
                put("expires_unix", expires)
            }
            if (db.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE) == -1L) {
                return null
            }
            db.setTransactionSuccessful()
            return cid
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun getVerifiedByCid(cidHex: String, nowUnix: Long): ByteArray? {
        val cid = normalizeCid(cidHex) ?: return null
        if (nowUnix < 0) return null
        purgeExpired(nowUnix)
        return readableDatabase.query(
            TABLE, arrayOf("body_bytes"),
            "cid_hex=? AND expires_unix>?",
            arrayOf(cid, nowUnix.toString()), null, null, null
        ).use { cursor ->
            if (!cursor.moveToFirst()) null
            else cursor.getBlob(0).takeIf {
                it.isNotEmpty() && it.size <= MAX_BLOB_BYTES && cidFor(it) == cid
            }
        }
    }

    @Synchronized
    fun hasVerifiedCid(cidHex: String, nowUnix: Long): Boolean =
        getVerifiedByCid(cidHex, nowUnix) != null

    @Synchronized
    fun purgeExpired(nowUnix: Long): Int {
        if (nowUnix < 0) return 0
        return writableDatabase.delete(TABLE, "expires_unix<=?", arrayOf(nowUnix.toString()))
    }

    private fun normalizeCid(value: String): String? =
        value.lowercase().takeIf { it.matches(Regex("^[0-9a-f]{64}$")) }
}
