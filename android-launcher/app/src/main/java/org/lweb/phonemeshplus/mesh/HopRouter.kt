package org.lweb.phonemeshplus.mesh

import java.util.LinkedHashMap
import java.util.concurrent.CopyOnWriteArrayList

class HopRouter(
    private val onLocalPacket: (MeshPacket) -> Unit,
    private val dedupCapacity: Int = DEFAULT_DEDUP_CAPACITY
) {
    enum class ReceiveStatus {
        DELIVERED,
        RELAYED,
        DUPLICATE,
        INVALID
    }

    data class ReceiveResult(
        val status: ReceiveStatus,
        val relayedOn: List<String> = emptyList(),
        val error: String? = null
    )

    private val transports = CopyOnWriteArrayList<MeshTransport>()
    private val seenLock = Any()
    private val seen = object : LinkedHashMap<Long, Unit>(dedupCapacity + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Unit>?): Boolean =
            size > dedupCapacity
    }

    init {
        require(dedupCapacity > 0)
    }

    fun attach(transport: MeshTransport) {
        require(transports.none { it.transportId == transport.transportId }) {
            "Duplicate transport id: ${transport.transportId}"
        }
        transports += transport
        transport.start { raw -> receive(raw, transport.transportId) }
    }

    fun detach(transportId: String) {
        val transport = transports.firstOrNull { it.transportId == transportId } ?: return
        transports.remove(transport)
        transport.close()
    }

    fun receive(raw: ByteArray, ingressTransportId: String? = null): ReceiveResult {
        val packet = try {
            MeshPacketCodec.decode(raw)
        } catch (error: IllegalArgumentException) {
            return ReceiveResult(ReceiveStatus.INVALID, error = error.message)
        }

        val firstSeen = synchronized(seenLock) {
            if (seen.containsKey(packet.packetId)) {
                false
            } else {
                seen[packet.packetId] = Unit
                true
            }
        }
        if (!firstSeen) return ReceiveResult(ReceiveStatus.DUPLICATE)

        // Delivery is local-first. The app receives the original hop count.
        onLocalPacket(packet)

        if (packet.ttl <= 1 || packet.hopCount == 255) {
            return ReceiveResult(ReceiveStatus.DELIVERED)
        }

        val relayBytes = packet.forwardedCopy().encode()
        val relayed = mutableListOf<String>()
        for (transport in transports) {
            if (transport.transportId == ingressTransportId) continue
            try {
                transport.send(relayBytes.copyOf())
                relayed += transport.transportId
            } catch (_: Exception) {
                // A failed egress does not prevent attempts on other transports.
            }
        }

        return if (relayed.isEmpty()) {
            ReceiveResult(ReceiveStatus.DELIVERED)
        } else {
            ReceiveResult(ReceiveStatus.RELAYED, relayedOn = relayed)
        }
    }

    fun activeTransportIds(): List<String> = transports.map { it.transportId }

    companion object {
        const val DEFAULT_DEDUP_CAPACITY = 512
    }
}
