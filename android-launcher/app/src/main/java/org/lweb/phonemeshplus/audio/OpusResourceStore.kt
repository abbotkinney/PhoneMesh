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
        if (bytes.size < 27 || bytes.size > MAX_BLOB_BYTES) return false
        var offset = 0
        var expectedSequence = 0L
        var streamSerial: Long? = null
        var firstPacket = ByteArray(0)
        var firstPacketComplete = false
        var firstPage = true
        var sawEos = false

        while (offset < bytes.size) {
            if (bytes.size - offset < 27 ||
                !bytes.copyOfRange(offset, offset + 4).contentEquals(OGG_CAPTURE) ||
                bytes[offset + 4].toInt() != 0
            ) return false
            val flags = bytes[offset + 5].toInt() and 0xff
            if ((flags and 0xf8) != 0) return false
            val serial = readLe32(bytes, offset + 14)
            val sequence = readLe32(bytes, offset + 18)
            val storedCrc = readLe32(bytes, offset + 22)
            val segmentCount = bytes[offset + 26].toInt() and 0xff
            val headerEnd = offset + 27 + segmentCount
            if (headerEnd > bytes.size) return false
            if (firstPage) {
                if ((flags and 0x02) == 0 || (flags and 0x01) != 0 || sequence != 0L) return false
                streamSerial = serial
                firstPage = false
            } else {
                if (serial != streamSerial || sequence != expectedSequence || (flags and 0x02) != 0) return false
            }
            expectedSequence = sequence + 1
            var bodyLength = 0
            for (i in 0 until segmentCount) bodyLength += bytes[offset + 27 + i].toInt() and 0xff
            val pageEnd = headerEnd + bodyLength
            if (pageEnd > bytes.size) return false
            val page = bytes.copyOfRange(offset, pageEnd)
            for (i in 22..25) page[i] = 0
            if (oggCrc(page) != storedCrc) return false

            var bodyOffset = headerEnd
            for (i in 0 until segmentCount) {
                val lace = bytes[offset + 27 + i].toInt() and 0xff
                if (!firstPacketComplete) {
                    if (firstPacket.size + lace > 512) return false
                    firstPacket += bytes.copyOfRange(bodyOffset, bodyOffset + lace)
                    if (lace < 255) firstPacketComplete = true
                }
                bodyOffset += lace
            }
            if ((flags and 0x04) != 0) {
                if (pageEnd != bytes.size) return false
                sawEos = true
            } else if (pageEnd == bytes.size) {
                return false
            }
            offset = pageEnd
        }
        if (firstPage || !firstPacketComplete || !sawEos || firstPacket.size < 19) return false
        if (!firstPacket.copyOfRange(0, 8).contentEquals(OPUS_HEAD)) return false
        val version = firstPacket[8].toInt() and 0xff
        val channels = firstPacket[9].toInt() and 0xff
        val mappingFamily = firstPacket[18].toInt() and 0xff
        if (version != 1 || channels !in 1..8) return false
        return when (mappingFamily) {
            0 -> channels <= 2 && firstPacket.size == 19
            1 -> firstPacket.size == 21 + channels &&
                (firstPacket[19].toInt() and 0xff) in 1..channels &&
                (firstPacket[20].toInt() and 0xff) <= (firstPacket[19].toInt() and 0xff)
            else -> false
        }
    }

    private fun readLe32(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xff) or
            ((bytes[offset + 1].toLong() and 0xff) shl 8) or
            ((bytes[offset + 2].toLong() and 0xff) shl 16) or
            ((bytes[offset + 3].toLong() and 0xff) shl 24)

    private fun oggCrc(page: ByteArray): Long {
        var crc = 0
        for (byte in page) {
            crc = crc xor ((byte.toInt() and 0xff) shl 24)
            repeat(8) {
                crc = if ((crc and Int.MIN_VALUE) != 0)
                    (crc shl 1) xor 0x04c11db7 else crc shl 1
            }
        }
        return crc.toLong() and 0xffffffffL
    }
}
