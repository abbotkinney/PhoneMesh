package org.lweb.phonemeshplus.adapters

import org.junit.Assert.*
import org.junit.Test

class Rp13MnpContractTest {
    @Test fun acceptsOnlyThirteenOrFourteenBytes() {
        for (n in 0..64) {
            assertEquals(n == 13 || n == 14,
                Rp13MnpContract.isValidWireFrame(ByteArray(n)))
        }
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
            try {
                Rp13MnpContract.decode(ByteArray(n))
                fail("Expected invalid length $n to be rejected")
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun mnpBridgeBitFieldsEncodeAndDecodeExactly() {
        val bridge = Rp13MnpContract.MnpBridge(
            remainingHops = 6,
            sosPriority = true,
            hasResourceBlob = true,
            hopClass = Rp13MnpContract.HopClass.STORE_CARRY_FORWARD
        )
        assertEquals(0x6e.toByte(), bridge.encode())
        assertEquals(bridge, Rp13MnpContract.MnpBridge.decode(bridge.encode()))
    }

    @Test fun forwardingDecrementsOnlyHopNibble() {
        val core = ByteArray(13) { (it * 3).toByte() }
        val initial = Rp13MnpContract.MnpBridge(
            6, true, true, Rp13MnpContract.HopClass.LOCAL_PICONET_FLOOD
        )
        val packet = Rp13MnpContract.attachMnpBridge(core, initial)
        val decoded = Rp13MnpContract.decode(packet)
        val forwarded = Rp13MnpContract.attachMnpBridge(
            decoded.rp13, decoded.mnpBridge!!.decrementForForwarding()
        )
        assertArrayEquals(core, forwarded.copyOfRange(0, 13))
        assertEquals(0x5d.toByte(), forwarded[13])
    }

    @Test fun hopLimitZeroCannotBeDecremented() {
        val bridge = Rp13MnpContract.MnpBridge(
            0, false, false, Rp13MnpContract.HopClass.DIRECT_UNICAST
        )
        try {
            bridge.decrementForForwarding()
            fail("Expected exhausted hop limit to reject forwarding")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun ingressPassesOnlyThirteenBytesToRp13AndSeparatesBridge() {
        var admitted: ByteArray? = null
        var bridge: Byte? = null
        val runtime = object : LWebRuntimeBridge {
            override fun onRp13FrameReceived(rp13Frame: ByteArray, transportName: String, peerLinkId: String, rssi: Int?) {
                admitted = rp13Frame
            }
            override fun onMnpBridgeByteReceived(bridgeByte: Byte, transportName: String, peerLinkId: String) {
                bridge = bridgeByte
            }
            override fun onPeerLinkStateChanged(peerLinkId: String, connected: Boolean) = Unit
            override fun sendTransportFrame(frame: ByteArray, transportName: String, peerLinkId: String) = Unit
        }
        val core = ByteArray(13) { (it + 1).toByte() }
        Rp13TransportIngress(runtime).receive(
            Rp13MnpContract.attachMnpBridgeByte(core, 0x33),
            "test",
            "peer-1",
            -55
        )
        assertArrayEquals(core, admitted)
        assertEquals(13, admitted!!.size)
        assertEquals(0x33.toByte(), bridge)
    }

    @Test fun ingressRejectsInvalidLengthBeforeRuntimeCallback() {
        var called = false
        val runtime = object : LWebRuntimeBridge {
            override fun onRp13FrameReceived(rp13Frame: ByteArray, transportName: String, peerLinkId: String, rssi: Int?) { called = true }
            override fun onMnpBridgeByteReceived(bridgeByte: Byte, transportName: String, peerLinkId: String) { called = true }
            override fun onPeerLinkStateChanged(peerLinkId: String, connected: Boolean) = Unit
            override fun sendTransportFrame(frame: ByteArray, transportName: String, peerLinkId: String) = Unit
        }
        try {
            Rp13TransportIngress(runtime).receive(ByteArray(15), "test", "peer")
            fail("Invalid frame should throw")
        } catch (_: IllegalArgumentException) { }
        assertFalse(called)
    }
}
