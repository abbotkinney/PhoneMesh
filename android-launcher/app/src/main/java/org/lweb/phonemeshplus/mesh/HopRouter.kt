package org.lweb.phonemeshplus.mesh

import java.util.LinkedHashMap
import java.security.MessageDigest

data class PacketDiagnostic(
    val timestampMs: Long,
    val elapsedRealtimeNs: Long,
    val event: String,
    val packetId: String?,
    val packetType: String?,
    val ttl: Int?,
    val hopCount: Int?,
    val byteCount: Int,
    val budgetedCopies: Int,
    val transportId: String?,
    val outcome: String,
    val sha256: String
)

class HopRouter(
    private val onLocalPacket: (MeshPacket) -> Unit,
    private val onReceiveResult: (String, ReceiveResult) -> Unit,
    private val onTransportError: (String, Throwable) -> Unit,
    private val dedupCapacity: Int = DEFAULT_DEDUP_CAPACITY,
    private val trafficBudget: TrafficBudget = TrafficBudget(),
    private val onRelayDeferred: ((MeshPacket) -> Unit)? = null,
    private val onDiagnosticEvent: (PacketDiagnostic) -> Unit = {},
    private val onDuplicatePacket: (MeshPacket) -> Unit = {}
) {
    enum class ReceiveStatus { DELIVERED, RELAYED, PARTIALLY_RELAYED, RELAY_QUEUED, RELAY_FAILED, DUPLICATE, INVALID, LOCAL_DELIVERY_FAILED, DEDUP_CAPACITY_EXCEEDED }
    data class ReceiveResult(val status: ReceiveStatus, val relayedOn: List<String> = emptyList(), val failedOn: Map<String, String> = emptyMap(), val error: String? = null)
    data class SendResult(val sentOn: List<String> = emptyList(), val failedOn: Map<String, String> = emptyMap(), val error: String? = null) {
        val accepted: Boolean get() = sentOn.isNotEmpty()
    }

    private val transportsLock = Any()
    private val transports = LinkedHashMap<String, MeshTransport>()
    private val seenLock = Any()
    private val seen = LinkedHashMap<Long, SeenState>(minOf(dedupCapacity, 1024), 0.75f, true)
    private enum class SeenState { IN_FLIGHT, LOCAL_ORIGIN, REMOTE_RECEIVED }
    private enum class Admission { ACCEPTED, COMPLETED_DUPLICATE, IN_FLIGHT_DUPLICATE, LOCAL_ECHO, CAPACITY_EXCEEDED }

    init { require(dedupCapacity > 0) }

    fun attach(transport: MeshTransport) {
        require(transport.transportId.isNotBlank())
        synchronized(transportsLock) {
            require(!transports.containsKey(transport.transportId)) { "Duplicate transport id: ${transport.transportId}" }
            transports[transport.transportId] = transport
            try {
                transport.start(
                    onRawPacketReceived = { raw ->
                        val result = receive(raw, transport.transportId)
                        val packet = runCatching { MeshPacketCodec.decode(raw) }.getOrNull()
                        emitDiagnostic("rx", packet, transport.transportId, result.status.name, raw.size, raw)
                        onReceiveResult(transport.transportId, result)
                    },
                    onTransportError = { error -> onTransportError(transport.transportId, error) }
                )
            } catch (failure: Throwable) {
                transports.remove(transport.transportId, transport)
                try { transport.close() } catch (closeFailure: Throwable) { failure.addSuppressed(closeFailure) }
                throw failure
            }
        }
    }

    fun detach(transportId: String) {
        val transport = synchronized(transportsLock) { transports.remove(transportId) } ?: return
        transport.close()
    }

    fun sendLocal(packet: MeshPacket): SendResult {
        val egress = synchronized(transportsLock) { transports.values.toList() }
        if (egress.isEmpty()) return SendResult(error = "No transports attached")
        val admissionError = synchronized(seenLock) {
            if (seen.containsKey(packet.packetId)) "Packet ID has already been admitted"
            else {
                if (seen.size >= dedupCapacity) {
                    val completed = seen.entries.firstOrNull { it.value != SeenState.IN_FLIGHT }
                    if (completed == null) return@synchronized "Deduplication cache is full"
                    seen.remove(completed.key)
                }
                seen[packet.packetId] = SeenState.LOCAL_ORIGIN
                null
            }
        }
        if (admissionError != null) return SendResult(error = admissionError)
        val result = transmit(packet)
        if (!result.accepted) synchronized(seenLock) {
            if (seen[packet.packetId] == SeenState.LOCAL_ORIGIN) seen.remove(packet.packetId)
        }
        return result
    }

    /** Replays a durably queued packet without changing its packet ID, TTL, or hop count. */
    fun sendDeferred(packet: MeshPacket): SendResult {
        var newlyAdmitted = false
        val admissionError = synchronized(seenLock) {
            if (seen.containsKey(packet.packetId)) {
                if (seen[packet.packetId] == SeenState.IN_FLIGHT) "Packet is currently being delivered" else null
            } else {
                if (seen.size >= dedupCapacity) {
                    val completed = seen.entries.firstOrNull { it.value != SeenState.IN_FLIGHT }
                    if (completed == null) "Deduplication cache is full"
                    else {
                        seen.remove(completed.key)
                        seen[packet.packetId] = SeenState.LOCAL_ORIGIN
                        newlyAdmitted = true
                        null
                    }
                } else {
                    seen[packet.packetId] = SeenState.LOCAL_ORIGIN
                    newlyAdmitted = true
                    null
                }
            }
        }
        if (admissionError != null) return SendResult(error = admissionError)
        val result = transmit(packet)
        if (!result.accepted && newlyAdmitted) synchronized(seenLock) {
            if (seen[packet.packetId] == SeenState.LOCAL_ORIGIN) seen.remove(packet.packetId)
        }
        return result
    }

    private fun transmit(packet: MeshPacket): SendResult {
        val egress = synchronized(transportsLock) { transports.values.toList() }
        if (egress.isEmpty()) return SendResult(error = "No transports attached")
        val raw = packet.encode()
        val sent = mutableListOf<String>()
        val failed = linkedMapOf<String, String>()
        for (transport in egress) {
            try {
                if (!transport.supportsPayloadSize(raw.size)) {
                    failed[transport.transportId] = "Payload exceeds transport limit"
                    continue
                }
                var chargedCopies = 0
                val result = transport.sendPaced(raw.copyOf()) {
                    trafficBudget.acquire(raw.size.toLong())
                    chargedCopies++
                    emitDiagnostic("tx_copy", packet, transport.transportId, "budget_acquired", raw.size, raw, 1)
                }
                if (result.acceptedDestinations > 0) sent += transport.transportId
                emitDiagnostic("tx", packet, transport.transportId,
                    "accepted=${result.acceptedDestinations};failed=${result.failedDestinations.size}", raw.size, raw, chargedCopies)
                result.failedDestinations.forEach { (destination, message) ->
                    failed["${transport.transportId}@${destination}"] = message
                }
            } catch (error: Exception) {
                failed[transport.transportId] = error.message ?: error.javaClass.simpleName
            }
        }
        return SendResult(sentOn = sent, failedOn = failed)
    }

    fun receive(raw: ByteArray, ingressTransportId: String? = null): ReceiveResult {
        val packet = try { MeshPacketCodec.decode(raw) } catch (error: IllegalArgumentException) {
            return ReceiveResult(ReceiveStatus.INVALID, error = error.message)
        }
        val admission = synchronized(seenLock) {
            if (seen.containsKey(packet.packetId)) {
                when (seen[packet.packetId]) {
                    SeenState.IN_FLIGHT -> Admission.IN_FLIGHT_DUPLICATE
                    SeenState.LOCAL_ORIGIN -> Admission.LOCAL_ECHO
                    SeenState.REMOTE_RECEIVED -> Admission.COMPLETED_DUPLICATE
                    null -> Admission.ACCEPTED
                }
            } else {
                if (seen.size >= dedupCapacity) {
                    val completed = seen.entries.firstOrNull { it.value != SeenState.IN_FLIGHT }
                    if (completed == null) Admission.CAPACITY_EXCEEDED
                    else {
                        seen.remove(completed.key)
                        seen[packet.packetId] = SeenState.IN_FLIGHT
                        Admission.ACCEPTED
                    }
                } else {
                    seen[packet.packetId] = SeenState.IN_FLIGHT
                    Admission.ACCEPTED
                }
            }
        }
        if (admission == Admission.CAPACITY_EXCEEDED) return ReceiveResult(ReceiveStatus.DEDUP_CAPACITY_EXCEEDED)
        if (admission == Admission.IN_FLIGHT_DUPLICATE || admission == Admission.LOCAL_ECHO) return ReceiveResult(ReceiveStatus.DUPLICATE)
        if (admission == Admission.COMPLETED_DUPLICATE) {
            try { onDuplicatePacket(packet) } catch (error: Exception) { onTransportError("duplicate", error) }
            if (packet.ttl > 1 && packet.hopCount < 255 && onRelayDeferred != null) {
                try { onRelayDeferred.invoke(packet.forwardedCopy()) } catch (error: Exception) {
                    onTransportError("relay-queue", error)
                }
            }
            return ReceiveResult(ReceiveStatus.DUPLICATE)
        }
        try { onLocalPacket(packet) } catch (error: Exception) {
            synchronized(seenLock) { if (seen[packet.packetId] == SeenState.IN_FLIGHT) seen.remove(packet.packetId) }
            return ReceiveResult(ReceiveStatus.LOCAL_DELIVERY_FAILED, error = error.message ?: error.javaClass.simpleName)
        }
        synchronized(seenLock) { if (seen.containsKey(packet.packetId)) seen[packet.packetId] = SeenState.REMOTE_RECEIVED }
        if (packet.ttl <= 1 || packet.hopCount == 255) return ReceiveResult(ReceiveStatus.DELIVERED)

        val forwardedPacket = packet.forwardedCopy()
        if (onRelayDeferred != null) {
            return try {
                onRelayDeferred.invoke(forwardedPacket)
                ReceiveResult(ReceiveStatus.RELAY_QUEUED)
            } catch (error: Exception) {
                onTransportError("relay-queue", error)
                ReceiveResult(ReceiveStatus.RELAY_FAILED, error = error.message ?: "Relay queue insertion failed")
            }
        }
        val relayBytes = forwardedPacket.encode()
        val egress = synchronized(transportsLock) { transports.values.filter { it.transportId != ingressTransportId } }
        val relayed = mutableListOf<String>()
        val failed = linkedMapOf<String, String>()
        for (transport in egress) {
            try {
                if (!transport.supportsPayloadSize(relayBytes.size)) {
                    failed[transport.transportId] = "Payload exceeds transport limit"
                    continue
                }
                var chargedCopies = 0
                val result = transport.sendPaced(relayBytes.copyOf()) {
                    trafficBudget.acquire(relayBytes.size.toLong())
                    chargedCopies++
                    emitDiagnostic("relay_tx_copy", forwardedPacket, transport.transportId, "budget_acquired", relayBytes.size, relayBytes, 1)
                }
                emitDiagnostic("relay_tx", forwardedPacket, transport.transportId,
                    "accepted=${result.acceptedDestinations};failed=${result.failedDestinations.size}", relayBytes.size, relayBytes, chargedCopies)
                if (result.acceptedDestinations > 0) relayed += transport.transportId
                result.failedDestinations.forEach { (destination, message) -> failed["${transport.transportId}@${destination}"] = message }
            } catch (error: Exception) {
                failed[transport.transportId] = error.message ?: error.javaClass.simpleName
            }
        }
        val status = when {
            failed.isEmpty() && relayed.isNotEmpty() -> ReceiveStatus.RELAYED
            failed.isNotEmpty() && relayed.isNotEmpty() -> ReceiveStatus.PARTIALLY_RELAYED
            failed.isNotEmpty() -> ReceiveStatus.RELAY_FAILED
            else -> ReceiveStatus.DELIVERED
        }
        if (relayed.isEmpty() && failed.isEmpty()) return ReceiveResult(ReceiveStatus.DELIVERED)
        if (relayed.isEmpty()) return ReceiveResult(ReceiveStatus.RELAY_FAILED, failedOn = failed, error = "No egress transport accepted the relay")
        return ReceiveResult(status, relayedOn = relayed, failedOn = failed)
    }

    private fun emitDiagnostic(event: String, packet: MeshPacket?, transportId: String?, outcome: String, byteCount: Int, raw: ByteArray, budgetedCopies: Int = 0) {
        val hash = MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) }
        val diagnostic = PacketDiagnostic(
            System.currentTimeMillis(), System.nanoTime(), event,
            packet?.let { java.lang.Long.toUnsignedString(it.packetId) },
            packet?.type?.name, packet?.ttl, packet?.hopCount, byteCount, budgetedCopies, transportId, outcome, hash
        )
        runCatching { onDiagnosticEvent(diagnostic) }
    }

    fun activeTransportIds(): List<String> = synchronized(transportsLock) { transports.keys.toList() }
    companion object { const val DEFAULT_DEDUP_CAPACITY = 512 }
}
