package org.lweb.phonemeshplus.adapters

import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.junit.runner.RunWith
import org.junit.Assert.*
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
class Rp13MnpContractTest {
    private fun runtime(
        onCore: (ByteArray) -> Rp13FrameAdmission = { Rp13FrameAdmission(true) },
        onBridge: (Byte) -> Unit = {}
    ) = object : LWebRuntimeBridge {
        override fun onRp13FrameReceived(rp13Frame: ByteArray, transportName: String, peerLinkId: String, rssi: Int?) = onCore(rp13Frame)
        override fun onMnpBridgeByteReceived(bridgeByte: Byte, transportName: String, peerLinkId: String) = onBridge(bridgeByte)
        override fun onPeerLinkStateChanged(peerLinkId: String, connected: Boolean) = Unit
        override fun sendTransportFrame(frame: ByteArray, transportName: String, peerLinkId: String) = Unit
    }

    @Test fun acceptsOnlyThirteenOrFourteenBytes() {
        for (n in 0..64) assertEquals(n == 13 || n == 14, Rp13MnpContract.isValidWireFrame(ByteArray(n)))
    }

    @Test fun bridgeByteIsAppendedWithoutChangingRp13() {
        val original = ByteArray(13) { (it * 7).toByte() }
        val extended = Rp13MnpContract.attachMnpBridgeByte(original, 0x5a)
        assertEquals(14, extended.size)
        assertArrayEquals(original, extended.copyOfRange(0, 13))
        assertEquals(0x5a.toByte(), extended[13])
        assertNotSame(original, extended)
    }

    @Test fun extractsCoreAndBridgeSeparately() {
        val core = ByteArray(13) { it.toByte() }
        val extended = Rp13MnpContract.attachMnpBridgeByte(core, 0x7f)
        assertArrayEquals(core, Rp13MnpContract.extractRp13(extended))
        assertEquals(0x7f.toByte(), Rp13MnpContract.extractMnpBridgeByte(extended))
        assertNull(Rp13MnpContract.extractMnpBridgeByte(core))
    }

    @Test fun rejectsEveryOtherLength() {
        listOf(0, 1, 12, 15, 16, 26, 27, 28, 255).forEach { n ->
            assertFalse(Rp13MnpContract.isValidWireFrame(ByteArray(n)))
            try { Rp13MnpContract.decode(ByteArray(n)); fail("Expected invalid length " + n + " to be rejected") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun mnpBridgeBitFieldsEncodeAndDecodeExactly() {
        val bridge = Rp13MnpContract.MnpBridge(6, true, true, Rp13MnpContract.HopClass.STORE_CARRY_FORWARD)
        assertEquals(0x6e.toByte(), bridge.encode())
        assertEquals(bridge, Rp13MnpContract.MnpBridge.decode(bridge.encode()))
    }

    @Test fun forwardingDecrementsOnlyHopNibble() {
        val core = ByteArray(13) { (it * 3).toByte() }
        val initial = Rp13MnpContract.MnpBridge(6, true, true, Rp13MnpContract.HopClass.LOCAL_PICONET_FLOOD)
        val forwarded = Rp13MnpContract.attachMnpBridge(core, initial.decrementForForwarding())
        assertArrayEquals(core, forwarded.copyOfRange(0, 13))
        assertEquals(0x5d.toByte(), forwarded[13])
    }

    @Test fun hopLimitZeroCannotBeDecremented() {
        val bridge = Rp13MnpContract.MnpBridge(0, false, false, Rp13MnpContract.HopClass.DIRECT_UNICAST)
        try { bridge.decrementForForwarding(); fail("Expected exhausted hop limit to reject forwarding") }
        catch (_: IllegalArgumentException) { }
    }


    @Test fun failedForwardingAttemptIsRetainedWithBackoff() {
        val store = MeshSqliteStore(RuntimeEnvironment.getApplication())
        val now = System.currentTimeMillis()
        val id = store.enqueue("peer-7", "ble-gatt", ByteArray(13), now)
        assertEquals(1, store.nextQueued("ble-gatt", nowMs = now).size)

        store.incrementAttempt(id)
        assertTrue(store.nextQueued("ble-gatt", nowMs = System.currentTimeMillis()).isEmpty())

        val retryReadyAt = System.currentTimeMillis() + 1100L
        val retried = store.nextQueued("ble-gatt", nowMs = retryReadyAt)
        assertEquals(1, retried.size)
        assertEquals(id, retried.single().id)
        assertEquals(1, retried.single().attempts)
        store.close()
    }


    @Test fun expiredForwardingFramesAreRemovedFromPersistentQueue() {
        val store = MeshSqliteStore(RuntimeEnvironment.getApplication())
        val now = System.currentTimeMillis()
        val id = store.enqueue(
            "peer-8", "ble-gatt", ByteArray(13), now,
            expiresAtMs = now + 1000L
        )
        assertEquals(1, store.nextQueued("ble-gatt", nowMs = now).size)
        assertTrue(store.nextQueued("ble-gatt", nowMs = now + 1000L).isEmpty())
        assertTrue(store.nextQueued("ble-gatt", nowMs = now + 1000L).none { it.id == id })
        store.close()
    }


    @Test fun policyBlockedHopCanBeRetriedAfterRouteClassBecomesAvailable() {
        val store = MeshSqliteStore(RuntimeEnvironment.getApplication())
        val engine = Rp13HopEngine(store)
        val core = ByteArray(13) { (it + 3).toByte() }
        val packet = Rp13MnpContract.attachMnpBridge(core, Rp13MnpContract.MnpBridge(
            3, false, false, Rp13MnpContract.HopClass.DIRECT_UNICAST
        ))
        val blocked = engine.receive(
            packet, 1700000000L, 300L, emptyList(), { false }
        )
        assertEquals(Rp13HopEngine.Status.POLICY_BLOCKED, blocked.status)

        val retried = engine.receive(
            packet, 1700000001L, 300L,
            listOf(Rp13HopEngine.HopTarget("next-hop", "ble-gatt")),
            { true }
        )
        assertEquals(Rp13HopEngine.Status.QUEUED, retried.status)
        assertEquals(1, retried.queuedTargets)
        store.close()
    }

    @Test fun resourceBlobIsRejectedByDefaultWithoutVerifier() {
        val engine = Rp13HopEngine(MeshSqliteStore(RuntimeEnvironment.getApplication()))
        val core = ByteArray(13) { (it + 1).toByte() }
        val packet = Rp13MnpContract.attachMnpBridge(core, Rp13MnpContract.MnpBridge(
            4, false, true, Rp13MnpContract.HopClass.STORE_CARRY_FORWARD
        ))
        val result = engine.receive(packet, 1700000000L, 300L, emptyList(), { true })
        assertEquals(Rp13HopEngine.Status.RESOURCE_NOT_READY, result.status)
        assertEquals(0, result.queuedTargets)
    }

    @Test fun ingressSendsBothWireFormsThroughLocalAdmissionAndHopReceiver() {
        val local = mutableListOf<ByteArray>()
        val hopped = mutableListOf<ByteArray>()
        val bridge = mutableListOf<Byte>()
        val receiver = object : Rp13HopReceiver {
            override fun receive(wireFrame: ByteArray, nowUnix: Long, ledgerTtlSeconds: Long, targets: List<Rp13HopEngine.HopTarget>, shouldForward: (Rp13MnpContract.HopClass) -> Boolean, expectedResourceCid: String?, cidReady: (String) -> Boolean): Rp13HopEngine.Result {
                hopped.add(wireFrame.copyOf())
                return Rp13HopEngine.Result(Rp13HopEngine.Status.ACCEPTED_LOCAL_ONLY, "test", null, 0)
            }
        }
        val ingress = Rp13TransportIngress(runtime({ local.add(it.copyOf()); Rp13FrameAdmission(true) }, { bridge.add(it) }), receiver) { _, _, _ ->
            Rp13HopAdmission(1700000000L, 300L, emptyList(), { true })
        }
        val core = ByteArray(13) { (it + 1).toByte() }
        ingress.receive(core, "test", "peer-1")
        val extended = Rp13MnpContract.attachMnpBridgeByte(core, 0x33)
        ingress.receive(extended, "test", "peer-1")
        assertEquals(2, local.size)
        assertArrayEquals(core, local[0])
        assertArrayEquals(core, local[1])
        assertEquals(2, hopped.size)
        assertArrayEquals(core, hopped[0])
        assertArrayEquals(extended, hopped[1])
        assertEquals(listOf(0x33.toByte()), bridge)
    }

    @Test fun ingressRejectsInvalidLengthBeforeAnyAdmission() {
        var called = false
        val receiver = object : Rp13HopReceiver {
            override fun receive(wireFrame: ByteArray, nowUnix: Long, ledgerTtlSeconds: Long, targets: List<Rp13HopEngine.HopTarget>, shouldForward: (Rp13MnpContract.HopClass) -> Boolean, expectedResourceCid: String?, cidReady: (String) -> Boolean) =
                Rp13HopEngine.Result(Rp13HopEngine.Status.ACCEPTED_LOCAL_ONLY, "test", null, 0)
        }
        val ingress = Rp13TransportIngress(runtime({ called = true; Rp13FrameAdmission(true) }, { called = true }), receiver) { _, _, _ ->
            called = true
            Rp13HopAdmission(1700000000L, 300L, emptyList(), { true })
        }
        try { ingress.receive(ByteArray(15), "test", "peer"); fail("Invalid frame should throw") }
        catch (_: IllegalArgumentException) { }
        assertFalse(called)
    }
    @Test fun ingressPassesResolverCidUnchangedToHopReceiver() {
        val expectedCid = "a".repeat(64)
        var receivedCid: String? = null
        val receiver = object : Rp13HopReceiver {
            override fun receive(
                wireFrame: ByteArray, nowUnix: Long, ledgerTtlSeconds: Long,
                targets: List<Rp13HopEngine.HopTarget>,
                shouldForward: (Rp13MnpContract.HopClass) -> Boolean,
                expectedResourceCid: String?, cidReady: (String) -> Boolean
            ): Rp13HopEngine.Result {
                receivedCid = expectedResourceCid
                return Rp13HopEngine.Result(Rp13HopEngine.Status.ACCEPTED_LOCAL_ONLY, "test", 1, 0)
            }
        }
        val ingress = Rp13TransportIngress(runtime({ Rp13FrameAdmission(true, expectedCid) }), receiver) { _, _, _ ->
            Rp13HopAdmission(1700000000L, 300L, emptyList(), { true })
        }
        val core = ByteArray(13) { (it + 1).toByte() }
        val packet = Rp13MnpContract.attachMnpBridge(core, Rp13MnpContract.MnpBridge(
            1, false, true, Rp13MnpContract.HopClass.STORE_CARRY_FORWARD
        ))
        ingress.receive(packet, "test", "peer-1")
        assertEquals(expectedCid, receivedCid)
    }

    @Test fun ingressDoesNotInventCidWhenResolverOmitsIt() {
        var receivedCid: String? = "stale"
        val receiver = object : Rp13HopReceiver {
            override fun receive(
                wireFrame: ByteArray, nowUnix: Long, ledgerTtlSeconds: Long,
                targets: List<Rp13HopEngine.HopTarget>,
                shouldForward: (Rp13MnpContract.HopClass) -> Boolean,
                expectedResourceCid: String?, cidReady: (String) -> Boolean
            ): Rp13HopEngine.Result {
                receivedCid = expectedResourceCid
                return Rp13HopEngine.Result(Rp13HopEngine.Status.RESOURCE_NOT_READY, "test", 1, 0)
            }
        }
        val ingress = Rp13TransportIngress(runtime(), receiver) { _, _, _ ->
            Rp13HopAdmission(1700000000L, 300L, emptyList(), { true })
        }
        val core = ByteArray(13) { (it + 1).toByte() }
        val packet = Rp13MnpContract.attachMnpBridge(core, Rp13MnpContract.MnpBridge(
            1, false, true, Rp13MnpContract.HopClass.STORE_CARRY_FORWARD
        ))
        ingress.receive(packet, "test", "peer-1")
        assertNull(receivedCid)
    }

}
