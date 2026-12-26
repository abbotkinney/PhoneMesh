package org.lweb.phonemeshplus.mesh

/**
 * Runtime facts reported by a local transport adapter after platform discovery.
 *
 * These values are not wire-protocol fields. Adapters must populate them from
 * actual device/platform capability checks and, where applicable, a successful
 * peer capability handshake. A transport must not advertise a feature merely
 * because the Android API exists on the device.
 */
enum class TransportKind {
    BLE,
    WIFI_AWARE,
    WIFI_DIRECT,
    LAN_UDP,
    USB_CDC,
    ACOUSTIC
}

enum class TransportPowerCost {
    LOW,
    MODERATE,
    HIGH
}

data class TransportCapabilities(
    val transportId: String,
    val kind: TransportKind,
    val available: Boolean,
    val bidirectional: Boolean,
    val maxPayloadBytes: Int,
    val supportedPacketTypes: Set<PacketType>,
    val linkQuality: Int,
    val estimatedLatencyMillis: Long,
    val powerCost: TransportPowerCost,
    val maxConcurrentPeers: Int
) {
    init {
        require(transportId.isNotBlank()) { "Transport id must not be blank" }
        require(maxPayloadBytes in 0..MeshPacket.MAX_PAYLOAD_BYTES)
        require(linkQuality in 0..100)
        require(estimatedLatencyMillis >= 0)
        require(maxConcurrentPeers > 0)
    }
}

/** Capabilities advertised by the peer during an adapter-specific handshake. */
data class PeerTransportOffer(
    val kind: TransportKind,
    val bidirectional: Boolean,
    val maxPayloadBytes: Int,
    val supportedPacketTypes: Set<PacketType>,
    val linkQuality: Int,
    val estimatedLatencyMillis: Long,
    val powerCost: TransportPowerCost,
    val maxConcurrentPeers: Int
) {
    init {
        require(maxPayloadBytes in 0..MeshPacket.MAX_PAYLOAD_BYTES)
        require(linkQuality in 0..100)
        require(estimatedLatencyMillis >= 0)
        require(maxConcurrentPeers > 0)
    }
}

/**
 * Produces the conservative intersection of local and peer capabilities.
 * Returns null when the two endpoints cannot use this transport together.
 */
object TransportCapabilityNegotiator {
    fun negotiate(
        local: TransportCapabilities,
        peer: PeerTransportOffer
    ): TransportCapabilities? {
        if (!local.available || local.kind != peer.kind) return null

        val commonTypes = local.supportedPacketTypes intersect peer.supportedPacketTypes
        if (commonTypes.isEmpty()) return null

        return local.copy(
            bidirectional = local.bidirectional && peer.bidirectional,
            maxPayloadBytes = minOf(local.maxPayloadBytes, peer.maxPayloadBytes),
            supportedPacketTypes = commonTypes,
            linkQuality = minOf(local.linkQuality, peer.linkQuality),
            estimatedLatencyMillis = maxOf(
                local.estimatedLatencyMillis,
                peer.estimatedLatencyMillis
            ),
            powerCost = maxOf(local.powerCost, peer.powerCost),
            maxConcurrentPeers = minOf(local.maxConcurrentPeers, peer.maxConcurrentPeers)
        )
    }
}

data class TransportDemand(
    val packetType: PacketType,
    val payloadBytes: Int,
    val requireBidirectional: Boolean = true,
    val minimumLinkQuality: Int = 0,
    val maximumLatencyMillis: Long = Long.MAX_VALUE,
    val preferLowPower: Boolean = false
) {
    init {
        require(payloadBytes in 0..MeshPacket.MAX_PAYLOAD_BYTES)
        require(minimumLinkQuality in 0..100)
        require(maximumLatencyMillis >= 0)
    }
}

/**
 * Deterministic local transport ranking for initiating a transfer.
 *
 * This does not replace HopRouter flooding: received packets are still relayed
 * over every attached eligible transport except ingress. It only ranks
 * candidate links for an app-originated transfer.
 */
object TransportSelector {
    fun rank(
        candidates: Collection<TransportCapabilities>,
        demand: TransportDemand
    ): List<TransportCapabilities> {
        val eligible = candidates.filter { candidate ->
            candidate.available &&
                demand.packetType in candidate.supportedPacketTypes &&
                demand.payloadBytes <= candidate.maxPayloadBytes &&
                (!demand.requireBidirectional || candidate.bidirectional) &&
                candidate.linkQuality >= demand.minimumLinkQuality &&
                candidate.estimatedLatencyMillis <= demand.maximumLatencyMillis
        }

        val comparator = if (demand.preferLowPower) {
            compareBy<TransportCapabilities> { it.powerCost.ordinal }
                .thenByDescending { it.linkQuality }
                .thenBy { it.estimatedLatencyMillis }
                .thenByDescending { it.maxPayloadBytes }
                .thenBy { it.transportId }
        } else {
            compareByDescending<TransportCapabilities> { it.linkQuality }
                .thenBy { it.estimatedLatencyMillis }
                .thenBy { it.powerCost.ordinal }
                .thenByDescending { it.maxPayloadBytes }
                .thenBy { it.transportId }
        }
        return eligible.sortedWith(comparator)
    }
}
