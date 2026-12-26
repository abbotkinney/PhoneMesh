package org.lweb.phonemeshplus.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransportCapabilityTest {
    private fun local(
        id: String,
        kind: TransportKind = TransportKind.BLE,
        available: Boolean = true,
        bidirectional: Boolean = true,
        maxPayload: Int = 512,
        types: Set<PacketType> = setOf(PacketType.TEXT, PacketType.OPUS_VOICE, PacketType.SOS),
        quality: Int = 80,
        latency: Long = 40,
        power: TransportPowerCost = TransportPowerCost.MODERATE,
        peers: Int = 4
    ) = TransportCapabilities(
        id, kind, available, bidirectional, maxPayload, types,
        quality, latency, power, peers
    )

    @Test
    fun negotiationUsesIntersectionAndConservativeLimits() {
        val agreed = TransportCapabilityNegotiator.negotiate(
            local("ble", maxPayload = 900, quality = 90, latency = 20, peers = 6),
            PeerTransportOffer(
                kind = TransportKind.BLE,
                bidirectional = false,
                maxPayloadBytes = 240,
                supportedPacketTypes = setOf(PacketType.TEXT, PacketType.SOS),
                linkQuality = 65,
                estimatedLatencyMillis = 75,
                powerCost = TransportPowerCost.HIGH,
                maxConcurrentPeers = 2
            )
        )

        requireNotNull(agreed)
        assertEquals("ble", agreed.transportId)
        assertFalse(agreed.bidirectional)
        assertEquals(240, agreed.maxPayloadBytes)
        assertEquals(setOf(PacketType.TEXT, PacketType.SOS), agreed.supportedPacketTypes)
        assertEquals(65, agreed.linkQuality)
        assertEquals(75L, agreed.estimatedLatencyMillis)
        assertEquals(TransportPowerCost.HIGH, agreed.powerCost)
        assertEquals(2, agreed.maxConcurrentPeers)
    }

    @Test
    fun negotiationRejectsUnavailableWrongKindAndNoCommonPacketTypes() {
        val base = local("ble")
        val peer = PeerTransportOffer(
            TransportKind.BLE, true, 128, setOf(PacketType.TEXT),
            70, 50, TransportPowerCost.LOW, 1
        )
        assertNull(TransportCapabilityNegotiator.negotiate(base.copy(available = false), peer))
        assertNull(TransportCapabilityNegotiator.negotiate(
            base,
            peer.copy(kind = TransportKind.WIFI_AWARE)
        ))
        assertNull(TransportCapabilityNegotiator.negotiate(
            base.copy(supportedPacketTypes = setOf(PacketType.SOS)),
            peer
        ))
    }

    @Test
    fun selectorFiltersIncompatibleAndRanksByLinkQualityByDefault() {
        val candidates = listOf(
            local("ble", quality = 70, latency = 20),
            local("wifi", kind = TransportKind.WIFI_AWARE, quality = 95, latency = 80),
            local("offline", available = false, quality = 100),
            local("one-way", bidirectional = false, quality = 99),
            local("small", maxPayload = 8, quality = 98)
        )

        val ranked = TransportSelector.rank(
            candidates,
            TransportDemand(PacketType.TEXT, payloadBytes = 32, maximumLatencyMillis = 100)
        )

        assertEquals(listOf("wifi", "ble"), ranked.map { it.transportId })
    }

    @Test
    fun selectorCanPreferLowerPowerWithinCompatibleCandidates() {
        val candidates = listOf(
            local("fast", quality = 99, power = TransportPowerCost.HIGH),
            local("efficient", quality = 72, power = TransportPowerCost.LOW),
            local("middle", quality = 85, power = TransportPowerCost.MODERATE)
        )

        val ranked = TransportSelector.rank(
            candidates,
            TransportDemand(PacketType.OPUS_VOICE, 100, preferLowPower = true)
        )

        assertEquals(listOf("efficient", "middle", "fast"), ranked.map { it.transportId })
    }

    @Test
    fun selectorHonorsQualityLatencyAndPacketTypeConstraints() {
        val candidates = listOf(
            local("weak", quality = 30),
            local("slow", latency = 500),
            local("text-only", types = setOf(PacketType.TEXT))
        )

        val ranked = TransportSelector.rank(
            candidates,
            TransportDemand(
                packetType = PacketType.OPUS_VOICE,
                payloadBytes = 64,
                minimumLinkQuality = 50,
                maximumLatencyMillis = 200
            )
        )

        assertTrue(ranked.isEmpty())
    }

    @Test
    fun equalCandidatesHaveStableIdTieBreak() {
        val candidates = listOf(local("z"), local("a"), local("m"))
        val ranked = TransportSelector.rank(
            candidates,
            TransportDemand(PacketType.TEXT, 10)
        )
        assertEquals(listOf("a", "m", "z"), ranked.map { it.transportId })
    }
}
