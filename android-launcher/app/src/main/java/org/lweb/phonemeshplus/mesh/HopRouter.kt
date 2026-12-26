package org.lweb.phonemeshplus.mesh

import java.util.LinkedHashMap

class HopRouter(
    private val onLocalPacket: (MeshPacket) -> Unit,
    private val onReceiveResult: (String, ReceiveResult) -> Unit,
    private val onTransportError: (String, Throwable) -> Unit,
    private val dedupCapacity: Int = DEFAULT_DEDUP_CAPACITY
) {
    enum class ReceiveStatus {
        DELIVERED,
        RELAYED,
        PARTIALLY_RELAYED,
        RELAY_FAILED,
        DUPLICATE,
        INVALID,
        LOCAL_DELIVERY_FAILED,
        DEDUP_CAPACITY_EXCEEDED
    }

    data class ReceiveResult(
        val status: ReceiveStatus,
        val relayedOn: List<String> = emptyList(),
        val failedOn: Map<String, String> = emptyMap(),
        val error: String? = null
    )

    data class SendResult(
        val sentOn: List<String> = emptyList(),
        val failedOn: Map<String, String> = emptyMap(),
        val error: String? = null
    ) {
        val accepted: Boolean
            get() = sentOn.isNotEmpty()
    }

    private val transportsLock = Any()
    private val transports = LinkedHashMap<String, MeshTransport>()
    private val seenLock = Any()
    private val seen = LinkedHashMap<Long, Boolean>(minOf(dedupCapacity, 1024), 0.75f, true)

    init {
        require(dedupCapacity > 0)
    }

    /**
     * Registration and start are serialized with detach so a transport cannot
     * be closed and then accidentally started by a racing attach operation.
     */
    fun attach(transport: MeshTransport) {
        require(transport.transportId.isNotBlank()) { "Transport id must not be blank" }
        synchronized(transportsLock) {
            require(!transports.containsKey(transport.transportId)) {
                "Duplicate transport id: ${transport.transportId}"
            }
            transports[transport.transportId] = transport
            try {
                transport.start(
                    onRawPacketReceived = { raw ->
                        val result = receive(raw, transport.transportId)
                        onReceiveResult(transport.transportId, result)
                    },
                    onTransportError = { error ->
                        onTransportError(transport.transportId, error)
                    }
                )
            } catch (failure: Throwable) {
                transports.remove(transport.transportId, transport)
                try {
                    transport.close()
                } catch (closeFailure: Throwable) {
                    failure.addSuppressed(closeFailure)
                }
                throw failure
            }
        }
    }

    fun detach(transportId: String) {
        val transport = synchronized(transportsLock) {
            transports.remove(transportId)
        } ?: return
        transport.close()
    }

    /**
     * Sends a locally originated packet without changing its TTL or hop count.
     * The packet ID is entered into the dedup cache before transmission so a
     * copy that loops back from the mesh is not delivered to the originator.
     */
    fun sendLocal(packet: MeshPacket): SendResult {
        val egress = synchronized(transportsLock) { transports.values.toList() }
        if (egress.isEmpty()) return SendResult(error = "No transports attached")

        val admissionError = synchronized(seenLock) {
            if (seen.containsKey(packet.packetId)) {
                "Packet ID has already been admitted"
            } else {
                if (seen.size >= dedupCapacity) {
                    val completed = seen.entries.firstOrNull { it.value }
                    if (completed == null) {
                        return@synchronized "Deduplication cache is full"
                    }
                    seen.remove(completed.key)
                }
                seen[packet.packetId] = true
                null
            }
        }
        if (admissionError != null) return SendResult(error = admissionError)

        val raw = packet.encode()
        val sent = mutableListOf<String>()
        val failed = linkedMapOf<String, String>()
        for (transport in egress) {
            try {
                val result = transport.send(raw.copyOf())
                if (result.acceptedDestinations > 0) sent += transport.transportId
                result.failedDestinations.forEach { (destination, message) ->
                    failed["${transport.transportId}@$destination"] = message
                }
            } catch (error: Exception) {
                failed[transport.transportId] =
                    error.message ?: error.javaClass.simpleName
            }
        }

        if (sent.isEmpty()) {
            synchronized(seenLock) {
                if (seen[packet.packetId] == true) seen.remove(packet.packetId)
            }
        }
        return SendResult(sentOn = sent, failedOn = failed)
    }

    fun receive(raw: ByteArray, ingressTransportId: String? = null): ReceiveResult {
        val packet = try {
            MeshPacketCodec.decode(raw)
        } catch (error: IllegalArgumentException) {
            return ReceiveResult(ReceiveStatus.INVALID, error = error.message)
        }

        val admission = synchronized(seenLock) {
            if (seen.containsKey(packet.packetId)) {
                // Refresh recency for a packet that is still in the bounded cache.
                seen[packet.packetId]
                ReceiveStatus.DUPLICATE
            } else {
                if (seen.size >= dedupCapacity) {
                    // Never evict an in-flight delivery: doing so could admit a
                    // concurrent duplicate and deliver the same packet twice.
                    val completed = seen.entries.firstOrNull { it.value }
                    if (completed == null) {
                        return ReceiveResult(ReceiveStatus.DEDUP_CAPACITY_EXCEEDED)
                    }
                    seen.remove(completed.key)
                }
                seen[packet.packetId] = false // false means local delivery is in flight
                null
            }
        }
        if (admission == ReceiveStatus.DUPLICATE) {
            return ReceiveResult(ReceiveStatus.DUPLICATE)
        }

        try {
            onLocalPacket(packet)
        } catch (error: Exception) {
            synchronized(seenLock) {
                if (seen[packet.packetId] == false) seen.remove(packet.packetId)
            }
            return ReceiveResult(
                ReceiveStatus.LOCAL_DELIVERY_FAILED,
                error = error.message ?: error.javaClass.simpleName
            )
        }

        synchronized(seenLock) {
            // The entry may have been evicted while the local callback was running.
            if (seen.containsKey(packet.packetId)) seen[packet.packetId] = true
        }

        if (packet.ttl <= 1 || packet.hopCount == 255) {
            return ReceiveResult(ReceiveStatus.DELIVERED)
        }

        val relayBytes = packet.forwardedCopy().encode()
        val egress = synchronized(transportsLock) {
            transports.values.filter { it.transportId != ingressTransportId }
        }
        val relayed = mutableListOf<String>()
        val failed = linkedMapOf<String, String>()

        for (transport in egress) {
            try {
                val sendResult = transport.send(relayBytes.copyOf())
                if (sendResult.acceptedDestinations > 0) {
                    relayed += transport.transportId
                }
                sendResult.failedDestinations.forEach { (destination, message) ->
                    failed["${transport.transportId}@$destination"] = message
                }
            } catch (error: Exception) {
                failed[transport.transportId] =
                    error.message ?: error.javaClass.simpleName
            }
        }

        val status = when {
            failed.isEmpty() && relayed.isNotEmpty() -> ReceiveStatus.RELAYED
            failed.isNotEmpty() && relayed.isNotEmpty() -> ReceiveStatus.PARTIALLY_RELAYED
            failed.isNotEmpty() -> ReceiveStatus.RELAY_FAILED
            else -> ReceiveStatus.DELIVERED
        }
        return ReceiveResult(status, relayedOn = relayed, failedOn = failed)
    }

    fun activeTransportIds(): List<String> =
        synchronized(transportsLock) { transports.keys.toList() }

    companion object {
        const val DEFAULT_DEDUP_CAPACITY = 512
    }
}
