package org.lweb.phonemeshplus.mesh

/**
 * A transport moves opaque PhoneMesh byte arrays. It does not parse or rewrite
 * the 16-byte preamble. Each active transport has a stable local identifier.
 */
interface MeshTransport : AutoCloseable {
    val transportId: String
    fun start(onRawPacketReceived: (ByteArray) -> Unit)
    fun send(rawPacket: ByteArray)
    override fun close()
}
