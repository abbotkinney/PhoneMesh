package org.lweb.node

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Rp13eProtectedProfileTest {
    private class MemoryCounters : Rp13eCounterStore {
        private val tx = mutableMapOf<Triple<Int, Int, Long>, ULong>()
        private val rx = mutableMapOf<Pair<Int, Int>, Pair<Long, ULong>>()

        override fun nextSendCounter(senderId: Int, receiverId: Int, epoch: Long): ULong {
            val key = Triple(senderId, receiverId, epoch)
            val next = (tx[key] ?: 0uL) + 1uL
            tx[key] = next
            return next
        }

        override fun acceptReceived(receiverId: Int, peerId: Int, epoch: Long, counter: ULong): Boolean {
            val key = receiverId to peerId
            val previous = rx[key]
            if (previous != null && (epoch < previous.first ||
                    (epoch == previous.first && counter <= previous.second))) return false
            rx[key] = epoch to counter
            return true
        }
    }

    private val key = ByteArray(32) { 0x11 }
    private val sender = Rp13eSession(peerId = 2, localId = 1, key = key, keyEpoch = 7)
    private val receiver = Rp13eSession(peerId = 1, localId = 2, key = key, keyEpoch = 7)
    private val hello = byteArrayOf(
        0x01, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0
    )

    @Test
    fun matchesPythonProtectedEnvelopeGoldenVector() {
        val expected = "e1000000070000000000000001d656e4aae3ffa87a82e060f53d9fa1ad351e8df00c1e6c2c180b9b5269"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val actual = Rp13eProtectedProfile.sealFrame(hello, sender, 1uL)
        assertArrayEquals(expected, actual)
        assertEquals(Rp13eProtectedProfile.WIRE_SIZE, actual.size)
    }

    @Test
    fun authenticatesAndReturnsUnchangedInnerFrame() {
        val counters = MemoryCounters()
        val envelope = Rp13eProtectedProfile.sealFrame(hello, sender, 1uL)
        val opened = Rp13eProtectedProfile.openFrame(envelope, receiver, counters)
        assertArrayEquals(hello, opened.innerFrame)
        assertEquals(1, opened.peerId)
        assertEquals(2, opened.localId)
        assertEquals(7L, opened.keyEpoch)
        assertEquals(1uL, opened.counter)
        assertEquals(null, opened.mnpBridge)
    }

    @Test
    fun rejectsTamperingAndWrongDirectionalIdentity() {
        val counters = MemoryCounters()
        val envelope = Rp13eProtectedProfile.sealFrame(hello, sender, 1uL)
        val changed = envelope.copyOf().also { it[20] = (it[20].toInt() xor 1).toByte() }
        assertThrows(Exception::class.java) {
            Rp13eProtectedProfile.openFrame(changed, receiver, counters)
        }
        val wrongPeer = Rp13eSession(peerId = 3, localId = 2, key = key, keyEpoch = 7)
        assertThrows(Exception::class.java) {
            Rp13eProtectedProfile.openFrame(envelope, wrongPeer, counters)
        }
    }

    @Test
    fun rejectsReplayAndStaleCounters() {
        val counters = MemoryCounters()
        val envelope = Rp13eProtectedProfile.sealFrame(hello, sender, 2uL)
        Rp13eProtectedProfile.openFrame(envelope, receiver, counters)
        assertThrows(Exception::class.java) {
            Rp13eProtectedProfile.openFrame(envelope, receiver, counters)
        }
        val older = Rp13eProtectedProfile.sealFrame(hello, sender, 1uL)
        assertThrows(Exception::class.java) {
            Rp13eProtectedProfile.openFrame(older, receiver, counters)
        }
    }

    @Test
    fun authenticatesOptionalMnpInsideCiphertext() {
        val counters = MemoryCounters()
        val envelope = Rp13eProtectedProfile.sealFrame(hello, sender, 1uL, mnpBridge = 0x21)
        assertEquals(Rp13eProtectedProfile.MNP_WIRE_SIZE, envelope.size)
        val opened = Rp13eProtectedProfile.openFrame(envelope, receiver, counters)
        assertEquals(0x21, opened.mnpBridge)
        val tampered = envelope.copyOf().also { it[it.lastIndex - 16] = (it[it.lastIndex - 16].toInt() xor 1).toByte() }
        assertThrows(Exception::class.java) {
            Rp13eProtectedProfile.openFrame(tampered, receiver, MemoryCounters())
        }
    }

    @Test
    fun rejectsReservedMnpVerbAndInvalidFrameLength() {
        assertThrows(IllegalArgumentException::class.java) {
            Rp13eProtectedProfile.sealFrame(hello, sender, 1uL, mnpBridge = 0x60)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Rp13eProtectedProfile.sealFrame(byteArrayOf(1, 2), sender, 1uL)
        }
    }

    @Test
    fun sendCounterIsMonotonic() {
        val counters = MemoryCounters()
        val first = Rp13eProtectedProfile.sealNextFrame(hello, sender, counters)
        val second = Rp13eProtectedProfile.sealNextFrame(hello, sender, counters)
        assertEquals(1L, first.copyOfRange(5, 13).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) })
        assertEquals(2L, second.copyOfRange(5, 13).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) })
    }
}
