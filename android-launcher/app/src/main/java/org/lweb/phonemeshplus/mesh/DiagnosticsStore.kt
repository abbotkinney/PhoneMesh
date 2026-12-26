package org.lweb.phonemeshplus.mesh

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID

data class DiagnosticRow(
    val timestampMs: Long, val elapsedRealtimeNs: Long, val event: String, val packetId: String?, val packetType: String?,
    val ttl: Int?, val hopCount: Int?, val byteCount: Int, val budgetedCopies: Int,
    val transportId: String?, val outcome: String, val sha256: String
)

/** Durable, payload-free evidence log for physical multi-phone test runs. */
class DiagnosticsStore(context: Context) : SQLiteOpenHelper(context.applicationContext, "phonemesh-diagnostics.db", null, 1) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("phonemesh_diagnostics", Context.MODE_PRIVATE)
    val runId: String get() = prefs.getString("run_id", null) ?: newRun()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE diagnostics (
            row_id INTEGER PRIMARY KEY AUTOINCREMENT, run_id TEXT NOT NULL,
            timestamp_ms INTEGER NOT NULL, elapsed_ns INTEGER NOT NULL, event TEXT NOT NULL,
            packet_id TEXT, packet_type TEXT, ttl INTEGER, hop_count INTEGER,
            byte_count INTEGER NOT NULL, budgeted_copies INTEGER NOT NULL DEFAULT 0,
            transport_id TEXT, outcome TEXT NOT NULL, sha256 TEXT NOT NULL
        )""".trimIndent())
        db.execSQL("CREATE INDEX diagnostics_run ON diagnostics(run_id, row_id)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    @Synchronized fun newRun(): String {
        val id = UUID.randomUUID().toString()
        prefs.edit().putString("run_id", id).commit()
        return id
    }

    @Synchronized fun append(event: PacketDiagnostic) {
        val values = ContentValues().apply {
            put("run_id", runId); put("timestamp_ms", event.timestampMs); put("elapsed_ns", event.elapsedRealtimeNs)
            put("event", event.event)
            event.packetId?.let { put("packet_id", it) } ?: putNull("packet_id")
            event.packetType?.let { put("packet_type", it) } ?: putNull("packet_type")
            event.ttl?.let { put("ttl", it) } ?: putNull("ttl")
            event.hopCount?.let { put("hop_count", it) } ?: putNull("hop_count")
            put("byte_count", event.byteCount); put("budgeted_copies", event.budgetedCopies)
            event.transportId?.let { put("transport_id", it) } ?: putNull("transport_id")
            put("outcome", event.outcome.replace("|", "/").replace("\n", " "))
            put("sha256", event.sha256)
        }
        writableDatabase.insert("diagnostics", null, values)
        writableDatabase.execSQL("DELETE FROM diagnostics WHERE row_id NOT IN (SELECT row_id FROM diagnostics ORDER BY row_id DESC LIMIT 10000)")
    }

    @Synchronized fun recent(limit: Int = 40): List<DiagnosticRow> {
        val rows = mutableListOf<DiagnosticRow>()
        readableDatabase.query("diagnostics",
            arrayOf("timestamp_ms", "elapsed_ns", "event", "packet_id", "packet_type", "ttl", "hop_count", "byte_count", "budgeted_copies", "transport_id", "outcome", "sha256"),
            "run_id = ?", arrayOf(runId), null, null, "row_id DESC", limit.coerceIn(1, 5000).toString()).use { c ->
            while (c.moveToNext()) rows += DiagnosticRow(
                c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getString(4),
                if (c.isNull(5)) null else c.getInt(5), if (c.isNull(6)) null else c.getInt(6),
                c.getInt(7), c.getInt(8), c.getString(9), c.getString(10), c.getString(11)
            )
        }
        return rows
    }

    @Synchronized fun exportText(): String {
        val lines = mutableListOf("PhoneMesh physical test log", "run_id=$runId",
            "timestamp_ms|elapsed_realtime_ns|event|packet_id|packet_type|ttl|hop_count|bytes|budgeted_copies|budgeted_bytes|transport|outcome|sha256")
        recent(5000).asReversed().forEach { row ->
            lines += listOf(row.timestampMs, row.elapsedRealtimeNs, row.event, row.packetId ?: "", row.packetType ?: "",
                row.ttl?.toString() ?: "", row.hopCount?.toString() ?: "", row.byteCount,
                row.budgetedCopies, row.byteCount * row.budgetedCopies, row.transportId ?: "",
                row.outcome, row.sha256).joinToString("|")
        }
        return lines.joinToString("\n")
    }

    @Synchronized fun count(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM diagnostics WHERE run_id = ?", arrayOf(runId)).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }
}
