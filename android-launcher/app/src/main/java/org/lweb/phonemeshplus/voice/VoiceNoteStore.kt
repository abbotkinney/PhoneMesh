package org.lweb.phonemeshplus.voice

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID
import org.lweb.phonemeshplus.security.LocalDataCipher

/** Durable local voicemail box with seven-day expiry. */
class VoiceNoteStore(context: Context) : SQLiteOpenHelper(context.applicationContext, "phonemesh-voice.db", null, 1) {
    private val localCipher = LocalDataCipher()
    data class StoredNote(val id: UUID, val durationMs: Long, val createdAtMs: Long, val oggOpus: ByteArray, val hops: Int)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE voice_notes (
            id TEXT PRIMARY KEY NOT NULL, duration_ms INTEGER NOT NULL,
            created_at_ms INTEGER NOT NULL, ogg_opus BLOB NOT NULL, hops INTEGER NOT NULL
        )""".trimIndent())
        db.execSQL("CREATE INDEX voice_notes_created ON voice_notes(created_at_ms)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    @Synchronized fun save(note: VoiceNoteEnvelope, hops: Int, nowMs: Long = System.currentTimeMillis()) {
        require(hops in 0..255); purgeExpired(nowMs)
        val values = ContentValues().apply {
            put("id", note.id.toString()); put("duration_ms", note.durationMs)
            put("created_at_ms", nowMs); put("ogg_opus", localCipher.encrypt(note.oggOpus)); put("hops", hops)
        }
        writableDatabase.insertWithOnConflict("voice_notes", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    @Synchronized fun list(nowMs: Long = System.currentTimeMillis()): List<StoredNote> {
        purgeExpired(nowMs)
        val notes = mutableListOf<StoredNote>()
        readableDatabase.query("voice_notes", arrayOf("id", "duration_ms", "created_at_ms", "ogg_opus", "hops"),
            null, null, null, null, "created_at_ms DESC").use { c ->
            while (c.moveToNext()) {
                try {
                    notes += StoredNote(UUID.fromString(c.getString(0)), c.getLong(1), c.getLong(2), localCipher.decrypt(c.getBlob(3)), c.getInt(4))
                } catch (_: Exception) {
                    // A row that cannot authenticate is never exposed as playable audio.
                }
            }
        }
        return notes
    }

    @Synchronized fun delete(id: UUID): Int =
        writableDatabase.delete("voice_notes", "id = ?", arrayOf(id.toString()))

    @Synchronized fun purgeExpired(nowMs: Long = System.currentTimeMillis()): Int =
        writableDatabase.delete("voice_notes", "created_at_ms < ?", arrayOf((nowMs - RETENTION_MS).toString()))

    companion object { const val RETENTION_MS = 7L * 24 * 60 * 60 * 1000 }
}
