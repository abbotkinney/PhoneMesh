package org.lweb.node

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Experimental Android implementation of RP13E protected-envelope v0.1.
 *
 * This is an envelope codec, not a peer handshake or key-enrollment system.
 * Callers must obtain sessions from a trusted provisioning layer. Never build
 * a session from an unauthenticated HELLO or transport-supplied node ID.
 */
class Rp13eSession(
    val peerId: Int,
    val localId: Int,
    key: ByteArray,
    val keyEpoch: Long
) {
    private val keyBytes = key.copyOf()

    init {
        require(peerId in 1..0xFFFE && localId in 1..0xFFFE && peerId != localId) {
            "RP13E peer/local IDs must be distinct non-reserved node IDs"
        }
        require(keyBytes.size == 32) { "RP13E directional key must be 32 bytes" }
        require(keyEpoch in 0L..0xFFFF_FFFFL) { "RP13E key epoch must fit u32" }
    }

    internal fun keyCopy(): ByteArray = keyBytes.copyOf()
}

data class Rp13eAuthenticatedFrame(
    val peerId: Int,
    val localId: Int,
    val keyEpoch: Long,
    val counter: ULong,
    val innerFrame: ByteArray,
    val mnpBridge: Int?
)

interface Rp13eCounterStore {
    /** Persist and return the next counter for one sender -> receiver key direction. */
    fun nextSendCounter(senderId: Int, receiverId: Int, epoch: Long): ULong

    /** Atomically accept only a strictly increasing counter for this receiver/peer. */
    fun acceptReceived(receiverId: Int, peerId: Int, epoch: Long, counter: ULong): Boolean
}

/** Durable counter and replay state. Unsigned u64 values are stored as 8-byte BLOBs. */
class Rp13eSqliteCounterStore(context: Context) : SQLiteOpenHelper(
    context.applicationContext, "rp13e-counters.db", null, 1
), Rp13eCounterStore {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE tx(sender INTEGER NOT NULL, receiver INTEGER NOT NULL, epoch INTEGER NOT NULL, counter BLOB NOT NULL, PRIMARY KEY(sender,receiver))"
        )
        db.execSQL(
            "CREATE TABLE rx(receiver INTEGER NOT NULL, peer INTEGER NOT NULL, epoch INTEGER NOT NULL, counter BLOB NOT NULL, PRIMARY KEY(receiver,peer))"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        throw IllegalStateException("No automatic RP13E counter database migration is defined")
    }

    @Synchronized
    override fun nextSendCounter(senderId: Int, receiverId: Int, epoch: Long): ULong {
        validateIds(senderId, receiverId)
        require(epoch in 0L..0xFFFF_FFFFL)
        val db = writableDatabase
        db.beginTransaction()
        try {
            val row = db.rawQuery(
                "SELECT epoch,counter FROM tx WHERE sender=? AND receiver=?",
                arrayOf(senderId.toString(), receiverId.toString())
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) to cursor.getBlob(1) else null
            }
            val next = if (row == null || epoch > row.first) {
                1uL
            } else {
                require(epoch == row.first) { "Cannot send with a retired RP13E key epoch" }
                val previous = decodeCounter(row.second)
                check(previous < ULong.MAX_VALUE) { "RP13E counter exhausted; rotate keys" }
                previous + 1uL
            }
            val values = ContentValues().apply {
                put("sender", senderId)
                put("receiver", receiverId)
                put("epoch", epoch)
                put("counter", encodeCounter(next))
            }
            db.insertWithOnConflict("tx", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
            return next
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    override fun acceptReceived(receiverId: Int, peerId: Int, epoch: Long, counter: ULong): Boolean {
        validateIds(receiverId, peerId)
        if (epoch !in 0L..0xFFFF_FFFFL || counter == 0uL) return false
        val db = writableDatabase
        db.beginTransaction()
        try {
            val row = db.rawQuery(
                "SELECT epoch,counter FROM rx WHERE receiver=? AND peer=?",
                arrayOf(receiverId.toString(), peerId.toString())
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) to cursor.getBlob(1) else null
            }
            if (row != null && (epoch < row.first ||
                    (epoch == row.first && counter <= decodeCounter(row.second)))) {
                return false
            }
            val values = ContentValues().apply {
                put("receiver", receiverId)
                put("peer", peerId)
                put("epoch", epoch)
                put("counter", encodeCounter(counter))
            }
            db.insertWithOnConflict("rx", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    private fun validateIds(first: Int, second: Int) {
        require(first in 1..0xFFFE && second in 1..0xFFFE && first != second)
    }

    private fun encodeCounter(value: ULong): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(value.toLong()).array()

    private fun decodeCounter(value: ByteArray): ULong {
        require(value.size == 8) { "Corrupt RP13E counter record" }
        return ByteBuffer.wrap(value).order(ByteOrder.BIG_ENDIAN).long.toULong()
    }
}

object Rp13eProtectedProfile {
    const val PROFILE_MARKER: Int = 0xE1
    const val BASE_FRAME_SIZE: Int = 13
    const val MNP_FRAME_SIZE: Int = 14
    const val HEADER_SIZE: Int = 13
    const val TAG_SIZE: Int = 16
    const val WIRE_SIZE: Int = HEADER_SIZE + BASE_FRAME_SIZE + TAG_SIZE
    const val MNP_WIRE_SIZE: Int = HEADER_SIZE + MNP_FRAME_SIZE + TAG_SIZE
    private const val MAX_COUNTER: ULong = ULong.MAX_VALUE
    private val DOMAIN = "RP13E-CHACHA20-POLY1305-v0.1".toByteArray(Charsets.US_ASCII)
    private val ALLOWED_MNP_VERBS = setOf(0, 1, 2, 3, 4, 5, 13, 14)

    /** Low-level encoder. Production callers should use sealNextFrame(). */
    fun sealFrame(
        innerFrame: ByteArray,
        session: Rp13eSession,
        counter: ULong,
        mnpBridge: Int? = null
    ): ByteArray {
        require(counter in 1uL..MAX_COUNTER) { "RP13E counter must be nonzero" }
        validateInnerFrame(innerFrame)
        val plaintext = if (mnpBridge == null) innerFrame.copyOf() else {
            validateMnpBridge(mnpBridge)
            innerFrame + byteArrayOf(mnpBridge.toByte())
        }
        val prefix = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
            .put(PROFILE_MARKER.toByte())
            .putInt(session.keyEpoch.toInt())
            .putLong(counter.toLong())
            .array()
        val cipher = Cipher.getInstance("ChaCha20-Poly1305")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(session.keyCopy(), "ChaCha20"),
            IvParameterSpec(nonce(session.keyEpoch, counter))
        )
        cipher.updateAAD(aad(
            session.keyEpoch, counter, session.localId, session.peerId
        ))
        val encrypted = cipher.doFinal(plaintext)
        return prefix + encrypted
    }

    fun sealNextFrame(
        innerFrame: ByteArray,
        session: Rp13eSession,
        counters: Rp13eCounterStore,
        mnpBridge: Int? = null
    ): ByteArray {
        val counter = counters.nextSendCounter(session.localId, session.peerId, session.keyEpoch)
        return sealFrame(innerFrame, session, counter, mnpBridge)
    }

    /** Authenticate before durable replay reservation; returns only authenticated plaintext. */
    fun openFrame(
        envelope: ByteArray,
        session: Rp13eSession,
        counters: Rp13eCounterStore
    ): Rp13eAuthenticatedFrame {
        require(envelope.size == WIRE_SIZE || envelope.size == MNP_WIRE_SIZE) {
            "Invalid RP13E protected envelope length"
        }
        require((envelope[0].toInt() and 0xFF) == PROFILE_MARKER) {
            "Unknown RP13E protected profile marker"
        }
        val buffer = ByteBuffer.wrap(envelope).order(ByteOrder.BIG_ENDIAN)
        buffer.get()
        val epoch = buffer.int.toLong() and 0xFFFF_FFFFL
        val counter = buffer.long.toULong()
        require(epoch == session.keyEpoch) { "RP13E key epoch mismatch" }
        require(counter != 0uL) { "Invalid RP13E replay counter" }

        val cipher = Cipher.getInstance("ChaCha20-Poly1305")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(session.keyCopy(), "ChaCha20"),
            IvParameterSpec(nonce(epoch, counter))
        )
        cipher.updateAAD(aad(epoch, counter, session.peerId, session.localId))
        val plaintext = cipher.doFinal(envelope.copyOfRange(HEADER_SIZE, envelope.size))
        require(plaintext.size == BASE_FRAME_SIZE || plaintext.size == MNP_FRAME_SIZE) {
            "Invalid authenticated RP13E payload length"
        }
        val inner = plaintext.copyOfRange(0, BASE_FRAME_SIZE)
        validateInnerFrame(inner)
        val mnp = if (plaintext.size == MNP_FRAME_SIZE) {
            val value = plaintext[BASE_FRAME_SIZE].toInt() and 0xFF
            validateMnpBridge(value)
            value
        } else null

        check(counters.acceptReceived(session.localId, session.peerId, epoch, counter)) {
            "Replayed or stale RP13E protected frame"
        }
        return Rp13eAuthenticatedFrame(
            peerId = session.peerId,
            localId = session.localId,
            keyEpoch = epoch,
            counter = counter,
            innerFrame = inner,
            mnpBridge = mnp
        )
    }

    private fun validateInnerFrame(frame: ByteArray) {
        require(frame.size == BASE_FRAME_SIZE) { "RP13 inner frame must be exactly 13 bytes" }
        require(((frame[0].toInt() and 0xFF) ushr 6) == 0) {
            "RP13E inner frame must use RP13 v1"
        }
    }

    private fun validateMnpBridge(value: Int) {
        require(value in 0..255) { "MNP bridge must be one byte" }
        val verb = (value ushr 4) and 0x0F
        require(verb in ALLOWED_MNP_VERBS) { "Unknown or reserved MNP bridge verb" }
    }

    private fun nonce(epoch: Long, counter: ULong): ByteArray =
        ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            .putInt(epoch.toInt()).putLong(counter.toLong()).array()

    private fun aad(epoch: Long, counter: ULong, senderId: Int, receiverId: Int): ByteArray =
        DOMAIN + byteArrayOf(PROFILE_MARKER.toByte()) +
            ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
                .putInt(epoch.toInt()).putLong(counter.toLong())
                .putShort(senderId.toShort()).putShort(receiverId.toShort()).array()
}
