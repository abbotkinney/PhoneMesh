package org.lweb.phonemeshplus.mesh

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

enum class QueueKind { OUTBOUND, RELAY, ACK }
data class QueuedPacket(val rowId: Long, val kind: QueueKind, val messageId: String?, val recipientHash: String?, val rawPacket: ByteArray, val attempts: Int)

/** Durable store-carry-forward queue. General packets expire after 24h; SOS after 12h. */
class MeshQueueStore(context: Context) : SQLiteOpenHelper(context.applicationContext, "phonemesh-queue.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE packet_queue (
            row_id INTEGER PRIMARY KEY AUTOINCREMENT, packet_id TEXT NOT NULL, kind TEXT NOT NULL,
            message_id TEXT, recipient_hash TEXT, raw_packet BLOB NOT NULL,
            created_at_ms INTEGER NOT NULL, expires_at_ms INTEGER NOT NULL,
            next_attempt_ms INTEGER NOT NULL, attempts INTEGER NOT NULL DEFAULT 0, priority INTEGER NOT NULL DEFAULT 0,
            UNIQUE(packet_id, kind)
        )""".trimIndent())
        db.execSQL("CREATE INDEX queue_due ON packet_queue(priority DESC, next_attempt_ms, expires_at_ms)")
        db.execSQL("CREATE TABLE sos_seen (id TEXT PRIMARY KEY NOT NULL, timestamp_ms INTEGER NOT NULL, created_at_ms INTEGER NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    @Synchronized fun enqueue(packet: MeshPacket, kind: QueueKind, messageId: String? = null, recipientHash: String? = null, nowMs: Long = System.currentTimeMillis()) {
        purgeExpired(nowMs)
        val ttl = if (packet.type == PacketType.SOS) SOS_RETENTION_MS else STANDARD_RETENTION_MS
        val values = ContentValues().apply {
            put("packet_id", java.lang.Long.toUnsignedString(packet.packetId)); put("kind", kind.name)
            if (messageId != null) put("message_id", messageId)
            if (recipientHash != null) put("recipient_hash", recipientHash)
            put("raw_packet", packet.encode()); put("created_at_ms", nowMs)
            put("expires_at_ms", nowMs + ttl); put("next_attempt_ms", nowMs); put("attempts", 0)
            put("priority", when (packet.type) { PacketType.SOS -> 100; PacketType.DELIVERY_ACK -> 50; PacketType.CONTACT_INTRO -> 10; else -> 0 })
        }
        writableDatabase.insertWithOnConflict("packet_queue", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    @Synchronized fun due(nowMs: Long = System.currentTimeMillis(), limit: Int = 64): List<QueuedPacket> {
        purgeExpired(nowMs)
        val rows = mutableListOf<QueuedPacket>()
        readableDatabase.query("packet_queue",
            arrayOf("row_id", "kind", "message_id", "recipient_hash", "raw_packet", "attempts"),
            "next_attempt_ms <= ? AND expires_at_ms > ?", arrayOf(nowMs.toString(), nowMs.toString()),
            null, null, "priority DESC, created_at_ms ASC", limit.toString()).use { c ->
            while (c.moveToNext()) rows += QueuedPacket(c.getLong(0), QueueKind.valueOf(c.getString(1)),
                c.getString(2), c.getString(3), c.getBlob(4), c.getInt(5))
        }
        return rows
    }

    @Synchronized fun markAttempt(rowId: Long, nextAttemptAtMs: Long) {
        writableDatabase.execSQL("UPDATE packet_queue SET attempts = attempts + 1, next_attempt_ms = ? WHERE row_id = ?",
            arrayOf<Any>(nextAttemptAtMs, rowId))
    }
    @Synchronized fun remove(rowId: Long): Int = writableDatabase.delete("packet_queue", "row_id = ?", arrayOf(rowId.toString()))
    /** Cancels local outbound and ACK traffic for a contact that the user has revoked. Relay traffic is preserved. */
    @Synchronized fun cancelForContact(recipientHash: String): Int =
        writableDatabase.delete("packet_queue", "recipient_hash = ? AND kind IN (?, ?)",
            arrayOf(recipientHash, QueueKind.OUTBOUND.name, QueueKind.ACK.name))

    @Synchronized fun acknowledge(messageId: String, recipientHash: String): Int =
        writableDatabase.delete("packet_queue", "kind = ? AND message_id = ? AND recipient_hash = ?",
            arrayOf(QueueKind.OUTBOUND.name, messageId, recipientHash))
    @Synchronized fun size(nowMs: Long = System.currentTimeMillis()): Int {
        purgeExpired(nowMs)
        readableDatabase.rawQuery("SELECT COUNT(*) FROM packet_queue", null).use { c -> return if (c.moveToFirst()) c.getInt(0) else 0 }
    }
    @Synchronized fun recordSosOnce(id: java.util.UUID, timestampMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        writableDatabase.delete("sos_seen", "created_at_ms < ?", arrayOf((nowMs - SOS_RETENTION_MS).toString()))
        val values = ContentValues().apply {
            put("id", id.toString()); put("timestamp_ms", timestampMs); put("created_at_ms", nowMs)
        }
        return writableDatabase.insertWithOnConflict("sos_seen", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L
    }

    @Synchronized fun purgeExpired(nowMs: Long = System.currentTimeMillis()): Int {
        val removed = writableDatabase.delete("packet_queue", "expires_at_ms <= ?", arrayOf(nowMs.toString()))
        writableDatabase.delete("sos_seen", "created_at_ms < ?", arrayOf((nowMs - SOS_RETENTION_MS).toString()))
        return removed
    }

    companion object {
        const val STANDARD_RETENTION_MS = 24L * 60 * 60 * 1000
        const val SOS_RETENTION_MS = 12L * 60 * 60 * 1000
    }
}
