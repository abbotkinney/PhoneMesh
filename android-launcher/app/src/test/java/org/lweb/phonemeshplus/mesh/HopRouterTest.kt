package org.lweb.phonemeshplus.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HopRouterTest {
    private open class FakeTransport(
        override val transportId: String,
        private val startFailure: RuntimeException? = null
    ) : MeshTransport {
        val sent = mutableListOf<ByteArray>()
        var closed = false
        private var callback: ((ByteArray) -> Unit)? = null
        private var errorCallback: ((Throwable) -> Unit)? = null

        override fun start(
            onRawPacketReceived: (ByteArray) -> Unit,
            onTransportError: (Throwable) -> Unit
        ) {
            startFailure?.let { throw it }
            callback = onRawPacketReceived
            errorCallback = onTransportError
        }

        override fun send(rawPacket: ByteArray): TransportSendResult {
            sent += rawPacket.copyOf()
            return TransportSendResult(1)
        }

        override fun close() {
            closed = true
            callback = null
        }

        fun inject(raw: ByteArray) { callback?.invoke(raw) }
        fun fail(error: Throwable) { errorCallback?.invoke(error) }
    }

    private fun router(
        delivered: MutableList<MeshPacket> = mutableListOf(),
        errors: MutableList<Pair<String, Throwable>> = mutableListOf(),
        results: MutableList<Pair<String, HopRouter.ReceiveResult>> = mutableListOf()
    ) = HopRouter(
        onLocalPacket = delivered::add,
        onReceiveResult = { id, result -> results += id to result },
        onTransportError = { id, error -> errors += id to error }
    )

    @Test
    fun deliversAndRelaysOnEveryTransportExceptIngress() {
        val delivered = mutableListOf<MeshPacket>()
        val router = router(delivered)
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
        val router = router(delivered)
        val udp = FakeTransport("udp")
        router.attach(udp)
        val raw = MeshPacket.create(PacketType.TEXT, byteArrayOf(1)).encode()

        assertEquals(HopRouter.ReceiveStatus.RELAYED, router.receive(raw).status)
        assertEquals(HopRouter.ReceiveStatus.DUPLICATE, router.receive(raw).status)
        assertEquals(1, delivered.size)
        assertEquals(1, udp.sent.size)
    }

    @Test
    fun duplicatePacketRequestsStoreForwardRetryWithoutRedelivery() {
        val deferred = mutableListOf<MeshPacket>()
        val duplicates = mutableListOf<MeshPacket>()
        val router = HopRouter(
            onLocalPacket = {},
            onReceiveResult = { _, _ -> },
            onTransportError = { _, _ -> },
            onRelayDeferred = { deferred += it },
            onDuplicatePacket = { duplicates += it }
        )
        val udp = FakeTransport("udp")
        router.attach(udp)
        val packet = MeshPacket(5, 0, PacketType.OPUS_VOICE, 812L, byteArrayOf(1, 2))
        assertEquals(HopRouter.ReceiveStatus.RELAY_QUEUED, router.receive(packet.encode()).status)
        assertEquals(HopRouter.ReceiveStatus.DUPLICATE, router.receive(packet.encode()).status)
        assertEquals(1, duplicates.size)
        assertEquals(packet.packetId, duplicates.single().packetId)
        assertEquals(2, deferred.size)
        assertEquals(4, deferred.first().ttl)
        assertEquals(1, deferred.first().hopCount)
        assertEquals(4, deferred.last().ttl)
    }

    @Test
    fun deferredOutboundPacketSuppressesItsOwnNetworkEcho() {
        var localDeliveries = 0
        var duplicateCallbacks = 0
        val router = HopRouter(
            onLocalPacket = { localDeliveries++ },
            onReceiveResult = { _, _ -> },
            onTransportError = { _, _ -> },
            onDuplicatePacket = { duplicateCallbacks++ }
        )
        router.attach(FakeTransport("udp"))
        val packet = MeshPacket(5, 0, PacketType.OPUS_VOICE, 901L, byteArrayOf(4, 5))
        assertTrue(router.sendDeferred(packet).accepted)
        assertEquals(HopRouter.ReceiveStatus.DUPLICATE, router.receive(packet.encode(), "udp").status)
        assertEquals(0, localDeliveries)
        assertEquals(0, duplicateCallbacks)
    }

    @Test
    fun ttlOneIsDeliveredButNotRelayed() {
        val router = router()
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
    fun failedEgressIsReportedAndDoesNotPreventOtherTransports() {
        val delivered = mutableListOf<MeshPacket>()
        val router = router(delivered)
        val failed = object : FakeTransport("failed") {
            override fun send(rawPacket: ByteArray): TransportSendResult { throw IllegalStateException("radio unavailable") }
        }
        val working = FakeTransport("working")
        router.attach(failed)
        router.attach(working)

        val result = router.receive(
            MeshPacket(3, 0, PacketType.TEXT, 8L, byteArrayOf(9)).encode()
        )

        assertEquals(HopRouter.ReceiveStatus.PARTIALLY_RELAYED, result.status)
        assertEquals(listOf("working"), result.relayedOn)
        assertEquals("radio unavailable", result.failedOn["failed"])
        assertEquals(1, working.sent.size)
        assertEquals(1, delivered.size)
    }

    @Test
    fun allEgressFailuresAreVisible() {
        val router = router()
        val failed = object : FakeTransport("failed") {
            override fun send(rawPacket: ByteArray): TransportSendResult { throw IllegalStateException("no route") }
        }
        router.attach(failed)
        val result = router.receive(MeshPacket(2, 0, PacketType.TEXT, 9L, byteArrayOf()).encode())
        assertEquals(HopRouter.ReceiveStatus.RELAY_FAILED, result.status)
        assertEquals("no route", result.failedOn["failed"])
    }

    @Test
    fun localDeliveryFailureDoesNotPermanentlyPoisonDeduplication() {
        var shouldFail = true
        var deliveries = 0
        val router = HopRouter(
            onLocalPacket = {
                deliveries++
                if (shouldFail) throw IllegalStateException("storage full")
            },
            onReceiveResult = { _, _ -> },
            onTransportError = { _, _ -> }
        )
        val raw = MeshPacket(2, 0, PacketType.TEXT, 10L, byteArrayOf()).encode()

        assertEquals(HopRouter.ReceiveStatus.LOCAL_DELIVERY_FAILED, router.receive(raw).status)
        shouldFail = false
        assertEquals(HopRouter.ReceiveStatus.DELIVERED, router.receive(raw).status)
        assertEquals(2, deliveries)
    }

    @Test
    fun attachFailureClosesAndUnregistersTransport() {
        val router = router()
        val transport = FakeTransport("broken", IllegalStateException("start failed"))
        assertThrows(IllegalStateException::class.java) { router.attach(transport) }
        assertTrue(transport.closed)
        assertTrue(router.activeTransportIds().isEmpty())
    }

    @Test
    fun duplicateTransportIdIsRejectedWithoutReplacingExistingTransport() {
        val router = router()
        val first = FakeTransport("same")
        val second = FakeTransport("same")
        router.attach(first)
        assertThrows(IllegalArgumentException::class.java) { router.attach(second) }
        assertEquals(listOf("same"), router.activeTransportIds())
        assertFalse(first.closed)
        assertFalse(second.closed)
    }

    @Test
    fun transportErrorsAreForwarded() {
        val errors = mutableListOf<Pair<String, Throwable>>()
        val router = router(errors = errors)
        val transport = FakeTransport("radio")
        router.attach(transport)
        val failure = IOException("radio reset")
        transport.fail(failure)
        assertEquals("radio", errors.single().first)
        assertEquals(failure, errors.single().second)
    }

    @Test
    fun duplicatePacketIsDeliveredOnlyOnceUnderConcurrency() {
        val deliveries = AtomicInteger()
        val duplicateCallbacks = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val router = HopRouter(
            onLocalPacket = {
                deliveries.incrementAndGet()
                entered.countDown()
                check(release.await(2, TimeUnit.SECONDS))
            },
            onReceiveResult = { _, _ -> },
            onTransportError = { _, _ -> },
            onDuplicatePacket = { duplicateCallbacks.incrementAndGet() }
        )
        val raw = MeshPacket(2, 0, PacketType.TEXT, 11L, byteArrayOf()).encode()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit<HopRouter.ReceiveResult> { router.receive(raw) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val second = pool.submit<HopRouter.ReceiveResult> { router.receive(raw) }
            assertEquals(HopRouter.ReceiveStatus.DUPLICATE, second.get(2, TimeUnit.SECONDS).status)
            release.countDown()
            assertEquals(HopRouter.ReceiveStatus.DELIVERED, first.get(2, TimeUnit.SECONDS).status)
            assertEquals(1, deliveries.get())
            assertEquals(0, duplicateCallbacks.get())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }


    @Test
    fun dedupCapacityRejectsNewPacketsInsteadOfEvictingInFlightDelivery() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val router = HopRouter(
            dedupCapacity = 1,
            onLocalPacket = { entered.countDown(); check(release.await(2, TimeUnit.SECONDS)) },
            onReceiveResult = { _, _ -> },
            onTransportError = { _, _ -> }
        )
        val pool = Executors.newSingleThreadExecutor()
        try {
            val first = pool.submit<HopRouter.ReceiveResult> {
                router.receive(MeshPacket(2, 0, PacketType.TEXT, 21L, byteArrayOf()).encode())
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val second = router.receive(
                MeshPacket(2, 0, PacketType.TEXT, 22L, byteArrayOf()).encode()
            )
            assertEquals(HopRouter.ReceiveStatus.DEDUP_CAPACITY_EXCEEDED, second.status)
            release.countDown()
            assertEquals(HopRouter.ReceiveStatus.DELIVERED, first.get(2, TimeUnit.SECONDS).status)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }


    @Test
    fun partialTransportSendReportsSuccessfulAndFailedDestinations() {
        val router = router()
        val partial = object : FakeTransport("wifi") {
            override fun send(rawPacket: ByteArray) =
                TransportSendResult(1, mapOf("peer-b" to "connection reset"))
        }
        router.attach(partial)

        val result = router.receive(
            MeshPacket(2, 0, PacketType.TEXT, 31L, byteArrayOf()).encode()
        )

        assertEquals(HopRouter.ReceiveStatus.PARTIALLY_RELAYED, result.status)
        assertEquals(listOf("wifi"), result.relayedOn)
        assertEquals("connection reset", result.failedOn["wifi@peer-b"])
    }

    @Test
    fun dedupCacheIsBounded() {
        val router = HopRouter(
            onLocalPacket = {},
            onReceiveResult = { _, _ -> },
            onTransportError = { _, _ -> },
            dedupCapacity = 2
        )
        for (id in 1L..3L) {
            router.receive(MeshPacket(2, 0, PacketType.TEXT, id, byteArrayOf()).encode())
        }
        val evicted = router.receive(MeshPacket(2, 0, PacketType.TEXT, 1L, byteArrayOf()).encode())
        assertFalse(evicted.status == HopRouter.ReceiveStatus.DUPLICATE)
    }
    @Test
    fun localSendBroadcastsUnmodifiedPacketAndSuppressesLoopback() {
        val router = router()
        val nearby = FakeTransport("nearby")
        val aware = FakeTransport("wifi-aware")
        router.attach(nearby)
        router.attach(aware)
        val packet = MeshPacket(
            ttl = 6, hopCount = 0, type = PacketType.TEXT,
            packetId = 9001L, payload = byteArrayOf(4, 5, 6)
        )

        val result = router.sendLocal(packet)

        assertEquals(listOf("nearby", "wifi-aware"), result.sentOn)
        assertTrue(result.failedOn.isEmpty())
        val sent = MeshPacketCodec.decode(nearby.sent.single())
        assertEquals(packet.ttl, sent.ttl)
        assertEquals(packet.hopCount, sent.hopCount)
        assertEquals(packet.packetId, sent.packetId)
        assertEquals(packet.payload.toList(), sent.payload.toList())
        assertEquals(
            HopRouter.ReceiveStatus.DUPLICATE,
            router.receive(packet.encode(), ingressTransportId = "nearby").status
        )
    }

    @Test
    fun localSendReportsPartialTransportFailure() {
        val router = router()
        val working = FakeTransport("nearby")
        val partial = object : FakeTransport("wifi-aware") {
            override fun send(rawPacket: ByteArray) =
                TransportSendResult(0, mapOf("peer-b" to "not reachable"))
        }
        router.attach(working)
        router.attach(partial)

        val result = router.sendLocal(
            MeshPacket(5, 0, PacketType.TEXT, 9002L, byteArrayOf(1)).also { }
        )

        assertEquals(listOf("nearby"), result.sentOn)
        assertEquals("not reachable", result.failedOn["wifi-aware@peer-b"])
    }

    @Test
    fun failedLocalSendDoesNotPoisonPacketIdForRetry() {
        val router = router()
        val unavailable = object : FakeTransport("offline") {
            override fun send(rawPacket: ByteArray): TransportSendResult {
                throw IllegalStateException("radio unavailable")
            }
        }
        router.attach(unavailable)
        val packet = MeshPacket(4, 0, PacketType.TEXT, 9003L, byteArrayOf(2))

        assertFalse(router.sendLocal(packet).accepted)
        router.detach("offline")
        val recovered = FakeTransport("recovered")
        router.attach(recovered)

        assertEquals(listOf("recovered"), router.sendLocal(packet).sentOn)
    }

    @Test
    fun localSendWithoutTransportsReturnsClearError() {
        val result = router().sendLocal(
            MeshPacket(4, 0, PacketType.TEXT, 9004L, byteArrayOf())
        )
        assertEquals("No transports attached", result.error)
        assertTrue(result.sentOn.isEmpty())
    }

}
