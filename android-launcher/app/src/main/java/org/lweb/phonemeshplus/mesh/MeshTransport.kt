package org.lweb.phonemeshplus.mesh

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
    fun send(rawPacket: ByteArray)
    override fun close()
}
