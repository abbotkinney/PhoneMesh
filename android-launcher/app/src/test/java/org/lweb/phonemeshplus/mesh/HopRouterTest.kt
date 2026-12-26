package org.lweb.phonemeshplus.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HopRouterTest {
    private class FakeTransport(override val transportId: String) : MeshTransport {
        val sent = mutableListOf<ByteArray>()
        private var callback: ((ByteArray) -> Unit)? = null
        override fun start(onRawPacketReceived: (ByteArray) -> Unit) { callback = onRawPacketReceived }
        override fun send(rawPacket: ByteArray) { sent += rawPacket.copyOf() }
        override fun close() { callback = null }
        fun inject(raw: ByteArray) { callback?.invoke(raw) }
    }

    @Test
    fun deliversAndRelaysOnEveryTransportExceptIngress() {
        val delivered = mutableListOf<MeshPacket>()
        val router = HopRouter(onLocalPacket = delivered::add)
        val ble = FakeTransport("ble")
        val udp = FakeTransport("udp")
        val usb = FakeTransport("usb")
        router.attach(ble)
        router.attach(udp)
        router.attach(usb)

        val packet = MeshPacket(
            ttl = 5, hopCount = 1, type = PacketType.TEXT,
            packetId = 99L, payload = byteArrayOf(42)
        )
        val result = router.receive(packet.encode(), ingressTransportId = "ble")

        assertEquals(HopRouter.ReceiveStatus.RELAYED, result.status)
        assertEquals(1, delivered.size)
        assertTrue(ble.sent.isEmpty())
        assertEquals(1, udp.sent.size)
        assertEquals(1, usb.sent.size)

        val relayed = MeshPacketCodec.decode(udp.sent.single())
        assertEquals(4, relayed.ttl)
        assertEquals(2, relayed.hopCount)
        assertEquals(packet.packetId, relayed.packetId)
        assertEquals(packet.payload.toList(), relayed.payload.toList())
    }

    @Test
    fun duplicatePacketIsNotDeliveredOrRelayedTwice() {
        val delivered = mutableListOf<MeshPacket>()
        val router = HopRouter(onLocalPacket = delivered::add)
        val udp = FakeTransport("udp")
        router.attach(udp)
        val raw = MeshPacket.create(PacketType.TEXT, byteArrayOf(1)).encode()

        assertEquals(HopRouter.ReceiveStatus.RELAYED, router.receive(raw).status)
        assertEquals(HopRouter.ReceiveStatus.DUPLICATE, router.receive(raw).status)
        assertEquals(1, delivered.size)
        assertEquals(1, udp.sent.size)
    }

    @Test
    fun ttlOneIsDeliveredButNotRelayed() {
        val router = HopRouter(onLocalPacket = {})
        val udp = FakeTransport("udp")
        router.attach(udp)
        val packet = MeshPacket(
            ttl = 1, hopCount = 3, type = PacketType.SOS,
            packetId = 4L, payload = byteArrayOf()
        )

        assertEquals(HopRouter.ReceiveStatus.DELIVERED, router.receive(packet.encode()).status)
        assertTrue(udp.sent.isEmpty())
    }

    @Test
    fun dedupCacheIsBounded() {
        val router = HopRouter(onLocalPacket = {}, dedupCapacity = 2)
        for (id in 1L..3L) {
            router.receive(MeshPacket(2, 0, PacketType.TEXT, id, byteArrayOf()).encode())
        }
        val evicted = router.receive(MeshPacket(2, 0, PacketType.TEXT, 1L, byteArrayOf()).encode())
        assertFalse(evicted.status == HopRouter.ReceiveStatus.DUPLICATE)
    }
}
