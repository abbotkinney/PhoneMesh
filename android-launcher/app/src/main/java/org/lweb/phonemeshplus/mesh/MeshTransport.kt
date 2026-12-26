package org.lweb.phonemeshplus.mesh

/**
 * Per-destination submission outcome of one transport send. Acceptance means the local transport
 * accepted the bytes for transmission; it is not an end-to-end delivery acknowledgement. A transport must report
 * partial success instead of converting it into an ambiguous all-or-nothing
 * result. A completely empty result is invalid.
 */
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

/**
 * A transport moves opaque PhoneMesh byte arrays. It does not parse or rewrite
 * the 16-byte preamble. start() must either complete successfully or throw;
 * asynchronous transport errors must be reported through onTransportError.
 */
interface MeshTransport : AutoCloseable {
    val transportId: String
    fun start(
        onRawPacketReceived: (ByteArray) -> Unit,
        onTransportError: (Throwable) -> Unit
    )
    fun send(rawPacket: ByteArray): TransportSendResult
    override fun close()
}
