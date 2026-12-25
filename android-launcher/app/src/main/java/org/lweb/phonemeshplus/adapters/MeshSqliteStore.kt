package org.lweb.phonemeshplus.adapters

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * Durable peer-key and replay store. A nonce is consumed only after a valid
 * Ed25519 signature has been verified against the pinned key for that peer.
 *
 * Callers supply the exact canonical signed bytes defined by their higher
 * level authenticated envelope; this class does not invent a wire encoding.
 */
class MeshSqliteStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "phonemesh_adapter.db", null, 1) {

    companion object {
        const val REPLAY_WINDOW_MS = 300_000L
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE peers (
                peer_id TEXT PRIMARY KEY NOT NULL,
                public_key BLOB NOT NULL,
                verified INTEGER NOT NULL DEFAULT 0,
                updated_at_ms INTEGER NOT NULL
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE replay_nonces (
                peer_id TEXT NOT NULL,
                nonce BLOB NOT NULL,
                received_at_ms INTEGER NOT NULL,
                PRIMARY KEY(peer_id, nonce)
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX replay_received_at ON replay_nonces(received_at_ms)")
        db.execSQL("""
            CREATE TABLE frame_queue (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                peer_id TEXT NOT NULL,
                transport TEXT NOT NULL,
                frame BLOB NOT NULL,
                queued_at_ms INTEGER NOT NULL,
                attempts INTEGER NOT NULL DEFAULT 0
            )
        """.trimIndent())
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // No destructive implicit migration. Add explicit migrations here.
        throw IllegalStateException("No migration path from schema $oldVersion to $newVersion")
    }

    @Synchronized
    fun pinPeerKey(peerId: String, x509Ed25519PublicKey: ByteArray, verified: Boolean, nowMs: Long) {
        require(peerId.isNotBlank())
        require(x509Ed25519PublicKey.isNotEmpty())
        val values = ContentValues().apply {
            put("peer_id", peerId)
            put("public_key", x509Ed25519PublicKey)
            put("verified", if (verified) 1 else 0)
            put("updated_at_ms", nowMs)
        }
        writableDatabase.insertWithOnConflict("peers", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getPinnedPeerKey(peerId: String): Pair<ByteArray, Boolean>? =
        readableDatabase.query(
            "peers", arrayOf("public_key", "verified"), "peer_id=?",
            arrayOf(peerId), null, null, null
        ).use { c ->
            if (!c.moveToFirst()) null
            else c.getBlob(0) to (c.getInt(1) == 1)
        }

    /**
     * Returns true exactly once per (peer, nonce) inside the replay window.
     * Invalid signatures, unknown/unverified peers, malformed nonces, and
     * duplicate nonces return false. DB transaction makes insertion atomic.
     */
    @Synchronized
    fun verifyAndConsumeNonce(
        peerId: String,
        nonce: ByteArray,
        canonicalSignedBytes: ByteArray,
        signatureBytes: ByteArray,
        nowMs: Long
    ): Boolean {
        if (peerId.isBlank() || nonce.size !in 12..32 ||
            canonicalSignedBytes.isEmpty() || signatureBytes.size != 64) return false

        val (encodedKey, verified) = getPinnedPeerKey(peerId) ?: return false
        if (!verified) return false

        val signatureValid = try {
            val publicKey = KeyFactory.getInstance("Ed25519")
                .generatePublic(X509EncodedKeySpec(encodedKey))
            Signature.getInstance("Ed25519").run {
                initVerify(publicKey)
                update(canonicalSignedBytes)
                verify(signatureBytes)
            }
        } catch (_: Exception) {
            false
        }
        if (!signatureValid) return false

        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("replay_nonces", "received_at_ms < ?", arrayOf((nowMs - REPLAY_WINDOW_MS).toString()))
            val values = ContentValues().apply {
                put("peer_id", peerId)
                put("nonce", nonce)
                put("received_at_ms", nowMs)
            }
            val inserted = db.insertWithOnConflict(
                "replay_nonces", null, values, SQLiteDatabase.CONFLICT_IGNORE
            )
            if (inserted == -1L) return false
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun enqueue(peerId: String, transport: String, frame: ByteArray, nowMs: Long): Long {
        require(Rp13MnpContract.isValidWireFrame(frame)) {
            "Only 13-byte RP13 or 14-byte RP13+MNP transport frames may be queued"
        }
        val values = ContentValues().apply {
            put("peer_id", peerId)
            put("transport", transport)
            put("frame", frame)
            put("queued_at_ms", nowMs)
        }
        return writableDatabase.insertOrThrow("frame_queue", null, values)
    }

    @Synchronized
    fun removeQueued(id: Long) {
        writableDatabase.delete("frame_queue", "id=?", arrayOf(id.toString()))
    }
}
