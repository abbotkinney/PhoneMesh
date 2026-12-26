package org.lweb.phonemeshplus.mesh

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** SQLite ledger for TX budget charges; survives Activity, service, and process restarts. */
class TrafficBudgetStore(context: Context) : SQLiteOpenHelper(context.applicationContext, "phonemesh-tx-budget.db", null, 1), TrafficBudgetPersistence {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE tx_charge (row_id INTEGER PRIMARY KEY AUTOINCREMENT, timestamp_ms INTEGER NOT NULL, bytes INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX tx_charge_time ON tx_charge(timestamp_ms)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    @Synchronized override fun loadRecent(nowWallMs: Long, windowMs: Long): List<PersistedTrafficCharge> {
        val charges = mutableListOf<PersistedTrafficCharge>()
        writableDatabase.delete("tx_charge", "timestamp_ms > ?", arrayOf(nowWallMs.toString()))
        writableDatabase.delete("tx_charge", "timestamp_ms < ?", arrayOf((nowWallMs - windowMs).toString()))
        readableDatabase.query("tx_charge", arrayOf("timestamp_ms", "bytes"),
            "timestamp_ms >= ? AND timestamp_ms <= ?", arrayOf((nowWallMs - windowMs).toString(), nowWallMs.toString()),
            null, null, "timestamp_ms ASC").use { c ->
            while (c.moveToNext()) charges += PersistedTrafficCharge(c.getLong(0), c.getLong(1))
        }
        return charges
    }

    @Synchronized override fun record(timestampWallMs: Long, bytes: Long) {
        val values = ContentValues().apply { put("timestamp_ms", timestampWallMs); put("bytes", bytes) }
        check(writableDatabase.insert("tx_charge", null, values) != -1L) { "Could not persist TX budget charge" }
    }

    @Synchronized override fun purgeBefore(cutoffWallMs: Long) {
        writableDatabase.delete("tx_charge", "timestamp_ms < ?", arrayOf(cutoffWallMs.toString()))
    }
}
