package org.lweb.phonemeshplus.mesh

import org.junit.Assert.*
import org.junit.Test

class HopRouterTrafficBudgetTest {
    private class FakeTransport(
        override val transportId: String,
        private val fanout: Int,
        private val maximum: Int
    ) : MeshTransport {
        var sends = 0
        override fun estimateFanout(): Int = fanout
        override fun supportsPayloadSize(bytes: Int): Boolean = bytes <= maximum
        override fun start(onRawPacketReceived: (ByteArray) -> Unit, onTransportError: (Throwable) -> Unit) = Unit
        override fun send(rawPacket: ByteArray): TransportSendResult {
            sends++
            return TransportSendResult(fanout)
        }
        override fun sendPaced(rawPacket: ByteArray, beforeEachDestination: () -> Unit): TransportSendResult {
            repeat(fanout) { beforeEachDestination() }
            sends++
            return TransportSendResult(fanout)
        }
        override fun close() = Unit
    }

    @Test fun chargesEveryEstimatedDestinationCopyAndSkipsTooSmallTransport() {
        val budget = TrafficBudget(clock = { 0L })
        val router = HopRouter({}, { _, _ -> }, { _, _ -> }, trafficBudget = budget)
        val nearby = FakeTransport("nearby", fanout = 2, maximum = 32 * 1024)
        val aware = FakeTransport("aware-follow-up", fanout = 1, maximum = 255)
        router.attach(nearby)
        router.attach(aware)

        val packet = MeshPacket.create(PacketType.OPUS_VOICE, ByteArray(500))
        val encodedSize = packet.encode().size
        val result = router.sendLocal(packet)

        assertTrue(result.accepted)
        assertEquals(1, nearby.sends)
        assertEquals(0, aware.sends)
        assertEquals(encodedSize * 2L, budget.bytesUsed())
        assertEquals("Payload exceeds transport limit", result.failedOn["aware-follow-up"])
    }
}
