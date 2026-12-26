package org.lweb.phonemeshplus.mesh

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class UdpLanTransportTest {
    private fun freePort(): Int = DatagramSocket(0).use { it.localPort }

    @Test
    fun sendsAndReceivesExactRawDatagramBytes() {
        val receivePort = freePort()
        val senderPort = freePort()
        val received = AtomicReference<ByteArray?>()
        val receivedLatch = CountDownLatch(1)
        val errors = mutableListOf<Throwable>()
        val receiver = UdpLanTransport("receiver", receivePort, emptyList())
        val sender = UdpLanTransport(
            "sender",
            senderPort,
            listOf(InetSocketAddress(InetAddress.getLoopbackAddress(), receivePort))
        )
        try {
            receiver.start(
                onRawPacketReceived = { bytes ->
                    received.set(bytes)
                    receivedLatch.countDown()
                },
                onTransportError = { errors += it }
            )
            sender.start(
                onRawPacketReceived = {},
                onTransportError = { errors += it }
            )
            val raw = MeshPacket(3, 1, PacketType.TEXT, 123L, byteArrayOf(4, 5, 6)).encode()
            val sendResult = sender.send(raw)

            assertEquals(1, sendResult.successfulDestinations)
            assertTrue(sendResult.failedDestinations.isEmpty())
            assertTrue(receivedLatch.await(2, TimeUnit.SECONDS))
            assertArrayEquals(raw, received.get())
            assertTrue(errors.isEmpty())
        } finally {
            sender.close()
            receiver.close()
        }
    }

    @Test
    fun oversizedDatagramIsRejectedWithoutStoppingTransport() {
        val port = freePort()
        val rejected = CountDownLatch(1)
        val receiver = UdpLanTransport("receiver", port, emptyList(), maxDatagramBytes = 16)
        try {
            receiver.start(
                onRawPacketReceived = { throw AssertionError("oversized datagram reached packet handler") },
                onTransportError = { rejected.countDown() }
            )
            DatagramSocket().use { sender ->
                val bytes = ByteArray(17)
                sender.send(DatagramPacket(
                    bytes,
                    bytes.size,
                    InetAddress.getLoopbackAddress(),
                    port
                ))
            }

            assertTrue(rejected.await(2, TimeUnit.SECONDS))
            assertTrue(receiver.isRunning)
        } finally {
            receiver.close()
        }
    }

    @Test
    fun failedBindDoesNotLeaveTransportMarkedRunningAndCanRetry() {
        val port = freePort()
        val blocker = DatagramSocket(port)
        val transport = UdpLanTransport("retry", port, emptyList())
        try {
            assertThrows(SocketException::class.java) {
                transport.start(onRawPacketReceived = {}, onTransportError = {})
            }
            assertFalse(transport.isRunning)

            blocker.close()
            transport.start(onRawPacketReceived = {}, onTransportError = {})
            assertTrue(transport.isRunning)
        } finally {
            blocker.close()
            transport.close()
        }
    }

    @Test
    fun sendRequiresStartedTransportAndAtLeastOnePeer() {
        val transport = UdpLanTransport("empty", freePort(), emptyList())
        val raw = ByteArray(MeshPacket.HEADER_SIZE)
        assertThrows(IllegalStateException::class.java) { transport.send(raw) }
        transport.start(onRawPacketReceived = {}, onTransportError = {})
        try {
            assertThrows(IllegalStateException::class.java) { transport.send(raw) }
        } finally {
            transport.close()
        }
    }

    @Test
    fun unresolvedPeerIsRejectedAtConfigurationTime() {
        assertThrows(IllegalArgumentException::class.java) {
            UdpLanTransport(
                "invalid",
                freePort(),
                listOf(InetSocketAddress.createUnresolved("unresolved.invalid", 12345))
            )
        }
    }
}
