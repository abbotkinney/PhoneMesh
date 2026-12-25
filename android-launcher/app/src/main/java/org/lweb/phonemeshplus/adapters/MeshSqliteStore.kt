package org.lweb.phonemeshplus.adapters

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * Durable Android SQLite store in the app's private database directory.
 * The database survives ordinary process death, app restarts and device
 * reboots; uninstall/data-clear removes it unless separately backed up.
 */
class MeshSqliteStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "phonemesh_adapter.db", null, 4) {

    companion object {
        const val REPLAY_WINDOW_MS = 300_000L
    }

    override fun onCreate(db: SQLiteDatabase) {
        createPeerTables(db)
        createQueueTable(db)
        createHopLedger(db)
    }

    private fun createPeerTables(db: SQLiteDatabase) {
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
    }

    private fun createQueueTable(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE frame_queue (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                peer_id TEXT NOT NULL,
                transport TEXT NOT NULL,
                frame BLOB NOT NULL,
                queued_at_ms INTEGER NOT NULL,
                attempts INTEGER NOT NULL DEFAULT 0,
                priority INTEGER NOT NULL DEFAULT 0,
                next_attempt_ms INTEGER NOT NULL DEFAULT 0,
                expires_at_ms INTEGER NOT NULL DEFAULT 0
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX frame_queue_priority ON frame_queue(priority DESC, id ASC)")
        db.execSQL("CREATE INDEX frame_queue_retry ON frame_queue(transport, next_attempt_ms, priority DESC, id ASC)")
        db.execSQL("CREATE INDEX frame_queue_expiry ON frame_queue(expires_at_ms)")
    }

    private fun createHopLedger(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE hop_ledger (
                core_hash BLOB PRIMARY KEY NOT NULL,
                created_unix INTEGER NOT NULL,
                expires_unix INTEGER NOT NULL,
                remaining_hops INTEGER NOT NULL,
                priority INTEGER NOT NULL,
                hop_class INTEGER NOT NULL,
                last_seen_unix INTEGER NOT NULL
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX hop_ledger_expiry ON hop_ledger(expires_unix)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE frame_queue ADD COLUMN priority INTEGER NOT NULL DEFAULT 0")
            db.execSQL("CREATE INDEX frame_queue_priority ON frame_queue(priority DESC, id ASC)")
            createHopLedger(db)
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE frame_queue ADD COLUMN next_attempt_ms INTEGER NOT NULL DEFAULT 0")
            db.execSQL("CREATE INDEX frame_queue_retry ON frame_queue(transport, next_attempt_ms, priority DESC, id ASC)")
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE frame_queue ADD COLUMN expires_at_ms INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE frame_queue SET expires_at_ms = queued_at_ms + 86400000 WHERE expires_at_ms = 0")
            db.execSQL("CREATE INDEX frame_queue_expiry ON frame_queue(expires_at_ms)")
        }
    }

    @Synchronized
    fun pinPeerKey(peerId: String, x509Ed25519PublicKey: ByteArray, verified: Boolean, nowMs: Long) {
        require(peerId.isNotBlank() && x509Ed25519PublicKey.isNotEmpty())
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
            if (!c.moveToFirst()) null else c.getBlob(0) to (c.getInt(1) == 1)
        }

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
        val valid = try {
            val key = KeyFactory.getInstance("Ed25519")
                .generatePublic(X509EncodedKeySpec(encodedKey))
            Signature.getInstance("Ed25519").run {
                initVerify(key)
                update(canonicalSignedBytes)
                verify(signatureBytes)
            }
        } catch (_: Exception) { false }
        if (!valid) return false

        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("replay_nonces", "received_at_ms < ?",
                arrayOf((nowMs - REPLAY_WINDOW_MS).toString()))
            val values = ContentValues().apply {
                put("peer_id", peerId); put("nonce", nonce); put("received_at_ms", nowMs)
            }
            val inserted = db.insertWithOnConflict(
                "replay_nonces", null, values, SQLiteDatabase.CONFLICT_IGNORE
            )
            if (inserted == -1L) return false
            db.setTransactionSuccessful()
            return true
        } finally { db.endTransaction() }
    }

    @Synchronized
    fun enqueue(peerId: String, transport: String, frame: ByteArray, nowMs: Long, priority: Int = 0, expiresAtMs: Long = nowMs + 86_400_000L): Long {
        require(Rp13MnpContract.isValidWireFrame(frame))
        require(expiresAtMs > nowMs) { "Queued frame expiry must be in the future" }
        val values = ContentValues().apply {
            put("peer_id", peerId); put("transport", transport); put("frame", frame)
            put("queued_at_ms", nowMs); put("priority", priority.coerceIn(0, 1))
            put("expires_at_ms", expiresAtMs)
        }
        return writableDatabase.insertOrThrow("frame_queue", null, values)
    }

    data class QueuedFrame(
        val id: Long, val peerId: String, val transport: String,
        val frame: ByteArray, val queuedAtMs: Long, val attempts: Int, val priority: Int
    )

    @Synchronized
    fun nextQueued(transport: String, limit: Int = 64, nowMs: Long = System.currentTimeMillis()): List<QueuedFrame> {
        writableDatabase.delete("frame_queue", "expires_at_ms <= ?", arrayOf(nowMs.toString()))
        return readableDatabase.query(
            "frame_queue", arrayOf("id", "peer_id", "transport", "frame", "queued_at_ms", "attempts", "priority"),
            "transport=? AND next_attempt_ms<=? AND expires_at_ms>?", arrayOf(transport, nowMs.toString(), nowMs.toString()), null, null, "priority DESC, id ASC",
            limit.coerceIn(1, 256).toString()
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(QueuedFrame(
                    c.getLong(0), c.getString(1), c.getString(2), c.getBlob(3),
                    c.getLong(4), c.getInt(5), c.getInt(6)
                ))
            }
        }
    }

    @Synchronized
    fun removeQueued(id: Long) {
        writableDatabase.delete("frame_queue", "id=?", arrayOf(id.toString()))
    }

    @Synchronized
    fun incrementAttempt(id: Long) {
        writableDatabase.execSQL(
            """UPDATE frame_queue
               SET next_attempt_ms = ? + MIN(60000, 1000 * (1 << MIN(attempts, 6))),
                   attempts = attempts + 1
               WHERE id = ?""".trimIndent(),
            arrayOf(System.currentTimeMillis(), id)
        )
    }

    @Synchronized
    internal fun recordHopAndQueue(
        coreHash16: ByteArray,
        createdUnix: Long,
        expiresUnix: Long,
        remainingHops: Int,
        priority: Int,
        hopClass: Int,
        lastSeenUnix: Long,
        targets: List<Pair<String, String>>,
        outboundFrame: ByteArray?
    ): Boolean {
        require(coreHash16.size == 16)
        require(outboundFrame == null || Rp13MnpContract.isValidWireFrame(outboundFrame))
        require(outboundFrame == null || targets.isNotEmpty())
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("hop_ledger", "expires_unix < ?", arrayOf(lastSeenUnix.toString()))
            val ledger = ContentValues().apply {
                put("core_hash", coreHash16); put("created_unix", createdUnix)
                put("expires_unix", expiresUnix); put("remaining_hops", remainingHops)
                put("priority", priority); put("hop_class", hopClass)
                put("last_seen_unix", lastSeenUnix)
            }
            val inserted = db.insertWithOnConflict(
                "hop_ledger", null, ledger, SQLiteDatabase.CONFLICT_IGNORE
            )
            if (inserted == -1L) return false

            if (outboundFrame != null) {
                targets.distinct().forEach { (peerId, transport) ->
                    val queued = ContentValues().apply {
                        put("peer_id", peerId); put("transport", transport)
                        put("frame", outboundFrame); put("queued_at_ms", lastSeenUnix * 1000L)
                        put("priority", priority)
                        put("expires_at_ms", expiresUnix * 1000L)
                    }
                    db.insertOrThrow("frame_queue", null, queued)
                }
            }
            db.setTransactionSuccessful()
            return true
        } finally { db.endTransaction() }
    }
}
