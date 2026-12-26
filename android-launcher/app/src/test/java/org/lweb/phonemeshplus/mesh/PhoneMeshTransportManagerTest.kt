package org.lweb.phonemeshplus.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneMeshTransportManagerTest {
    private class FakeTransport(override val transportId: String) : MeshTransport {
        var started = false
        var closed = false

        override fun start(
            onRawPacketReceived: (ByteArray) -> Unit,
            onTransportError: (Throwable) -> Unit
        ) {
            check(!started)
            started = true
        }

        override fun send(rawPacket: ByteArray): TransportSendResult =
            TransportSendResult(acceptedDestinations = 1)

        override fun close() {
            closed = true
        }
    }

    private fun router() = HopRouter(
        onLocalPacket = {},
        onReceiveResult = { _, _ -> },
        onTransportError = { _, _ -> }
    )

    @Test
    fun attachRegistersAndStartsTransport() {
        val router = router()
        val manager = PhoneMeshTransportManager(router)
        val transport = FakeTransport("nearby")

        manager.attach(transport)

        assertTrue(transport.started)
        assertEquals(listOf("nearby"), manager.activeTransportIds())
        assertEquals(listOf("nearby"), router.activeTransportIds())
    }

    @Test
    fun detachRemovesAndClosesTransport() {
        val router = router()
        val manager = PhoneMeshTransportManager(router)
        val transport = FakeTransport("wifi-aware")
        manager.attach(transport)

        manager.detach("wifi-aware")

        assertTrue(transport.closed)
        assertTrue(manager.activeTransportIds().isEmpty())
        assertTrue(router.activeTransportIds().isEmpty())
    }

    @Test
    fun closeDetachesEveryTransportAndIsIdempotent() {
        val router = router()
        val manager = PhoneMeshTransportManager(router)
        val nearby = FakeTransport("nearby")
        val aware = FakeTransport("wifi-aware")
        manager.attach(nearby)
        manager.attach(aware)

        manager.close()
        manager.close()

        assertTrue(nearby.closed)
        assertTrue(aware.closed)
        assertTrue(manager.activeTransportIds().isEmpty())
        assertTrue(router.activeTransportIds().isEmpty())
    }

    @Test
    fun duplicateIdIsRejectedWithoutReplacingFirstTransport() {
        val router = router()
        val manager = PhoneMeshTransportManager(router)
        val first = FakeTransport("same")
        val second = FakeTransport("same")
        manager.attach(first)

        assertThrows(IllegalArgumentException::class.java) {
            manager.attach(second)
        }

        assertFalse(first.closed)
        assertFalse(second.started)
        assertEquals(listOf("same"), manager.activeTransportIds())
    }

    @Test
    fun closedManagerRejectsNewTransport() {
        val manager = PhoneMeshTransportManager(router())
        manager.close()
        val transport = FakeTransport("late")

        assertThrows(IllegalStateException::class.java) {
            manager.attach(transport)
        }
        assertFalse(transport.started)
    }
}
