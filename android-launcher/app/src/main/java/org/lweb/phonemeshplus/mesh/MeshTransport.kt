package org.lweb.phonemeshplus.mesh

data class TransportSendResult(
    val acceptedDestinations: Int,
    val failedDestinations: Map<String, String> = emptyMap()
) {
    init {
        require(acceptedDestinations >= 0)
        require(acceptedDestinations > 0 || failedDestinations.isNotEmpty()) {
            "A send result must report at least one success or failure"
        }
    }
}

/** Opaque-byte transport. estimateFanout is a best-effort snapshot used for aggregate TX accounting. */
interface MeshTransport : AutoCloseable {
    val transportId: String
    fun estimateFanout(): Int = 1
    fun supportsPayloadSize(bytes: Int): Boolean = true
    fun start(onRawPacketReceived: (ByteArray) -> Unit, onTransportError: (Throwable) -> Unit)
    fun send(rawPacket: ByteArray): TransportSendResult
    fun sendPaced(rawPacket: ByteArray, beforeEachDestination: () -> Unit): TransportSendResult {
        beforeEachDestination()
        return send(rawPacket)
    }
    override fun close()
}
