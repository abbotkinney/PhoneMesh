package org.lweb.phonemeshplus.audio

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.security.MessageDigest

/**
 * App-private durable storage for verified OGG/Opus blobs, addressed by SHA-256.
 * Resource identifiers are hashes of the complete stored bytes.
 */
class OpusResourceStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    companion object {
        const val DATABASE_NAME = "opus_resources.db"
        const val DATABASE_VERSION = 1
        const val DEFAULT_TTL_SECONDS = 604_800L
        const val MAX_TTL_SECONDS = 604_800L
        const val MAX_BLOB_BYTES = 32_768
        private val OGG_CAPTURE = byteArrayOf(0x4f, 0x67, 0x67, 0x53)
        private val OPUS_HEAD = "OpusHead".toByteArray(Charsets.US_ASCII)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE opus_blobs (
                sha256_hex TEXT PRIMARY KEY NOT NULL,
                ogg_bytes BLOB NOT NULL,
                created_unix INTEGER NOT NULL,
                expires_unix INTEGER NOT NULL
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX opus_blobs_expiry ON opus_blobs(expires_unix)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Version 1 is the initial schema. Add explicit migrations when the version changes.
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Synchronized
    fun saveVerifiedOgg(
        oggBytes: ByteArray,
        nowUnix: Long,
        ttlSec: Long = DEFAULT_TTL_SECONDS
    ): String? {
        if (nowUnix < 0 || oggBytes.size !in 1..MAX_BLOB_BYTES || !isOggOpus(oggBytes)) return null
        if (ttlSec !in 1L..MAX_TTL_SECONDS) return null
        val expires = try { Math.addExact(nowUnix, ttlSec) } catch (_: ArithmeticException) { return null }
        val hash = sha256Hex(oggBytes)
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("opus_blobs", "expires_unix<=?", arrayOf(nowUnix.toString()))
            val values = ContentValues().apply {
                put("sha256_hex", hash)
                put("ogg_bytes", oggBytes)
                put("created_unix", nowUnix)
                put("expires_unix", expires)
            }
            val inserted = db.insertWithOnConflict(
                "opus_blobs", null, values, SQLiteDatabase.CONFLICT_REPLACE
            )
            if (inserted == -1L) return null
            db.setTransactionSuccessful()
            return hash
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun loadVerifiedOgg(sha256Hex: String, nowUnix: Long): ByteArray? {
        val normalized = normalizeHash(sha256Hex) ?: return null
        if (nowUnix < 0) return null
        purgeExpired(nowUnix)
        return readableDatabase.query(
            "opus_blobs", arrayOf("ogg_bytes"),
            "sha256_hex=? AND expires_unix>?",
            arrayOf(normalized, nowUnix.toString()), null, null, null
        ).use { cursor ->
            if (!cursor.moveToFirst()) null
            else cursor.getBlob(0).takeIf {
                it.size in 1..MAX_BLOB_BYTES && isOggOpus(it) && sha256Hex(it) == normalized
            }
        }
    }

    @Synchronized
    fun hasValidResource(sha256Hex: String, nowUnix: Long): Boolean =
        loadVerifiedOgg(sha256Hex, nowUnix) != null

    /**
     * Adapts the hop engine's 13-byte-core callback without guessing RP13 field offsets.
     * The supplied resolver must extract the resource digest according to the RP13
     * resource contract; null or malformed resolutions fail closed.
     */
    fun resourceReadyCallback(
        resolveSha256ForRp13Core: (ByteArray) -> String?,
        nowUnix: () -> Long
    ): (ByteArray) -> Boolean = { core ->
        if (core.size != 13) false
        else {
            val digest = runCatching { resolveSha256ForRp13Core(core.copyOf()) }.getOrNull()
            digest?.let { hash ->
                runCatching { hasValidResource(hash, nowUnix()) }.getOrDefault(false)
            } ?: false
        }
    }

    @Synchronized
    fun purgeExpired(nowUnix: Long): Int {
        if (nowUnix < 0) return 0
        return writableDatabase.delete(
            "opus_blobs", "expires_unix<=?", arrayOf(nowUnix.toString())
        )
    }

    private fun normalizeHash(value: String): String? =
        value.lowercase().takeIf { it.matches(Regex("^[0-9a-f]{64}$")) }

    private fun isOggOpus(bytes: ByteArray): Boolean {
        if (bytes.size < 36 || !bytes.copyOfRange(0, 4).contentEquals(OGG_CAPTURE)) return false
        val end = minOf(bytes.size, 512)
        return (0..(end - OPUS_HEAD.size)).any { offset ->
            bytes.copyOfRange(offset, offset + OPUS_HEAD.size).contentEquals(OPUS_HEAD)
        }
    }
}
