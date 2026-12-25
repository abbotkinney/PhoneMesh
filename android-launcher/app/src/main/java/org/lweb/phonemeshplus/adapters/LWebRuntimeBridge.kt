package org.lweb.phonemeshplus.adapters

/**
 * Narrow hand-off into the existing LWeb runtime.
 *
 * Implementations must route the RP13-only byte array to the canonical RP13
 * admission entry point. The optional MNP octet is delivered separately and
 * must never be appended to the frame passed to RP13.
 */
interface LWebRuntimeBridge {
    fun onRp13FrameReceived(
        rp13Frame: ByteArray,
        transportName: String,
        peerLinkId: String,
        rssi: Int?
    )

    fun onMnpBridgeByteReceived(
        bridgeByte: Byte,
        transportName: String,
        peerLinkId: String
    )

    fun onPeerLinkStateChanged(peerLinkId: String, connected: Boolean)

    fun sendTransportFrame(
        frame: ByteArray,
        transportName: String,
        peerLinkId: String
    )
}

/**
 * The only receive entry point adapters should call. It validates the outer
 * transport length, splits the optional MNP byte, and forwards exactly 13
 * bytes to RP13 admission.
 */
class Rp13TransportIngress(private val runtime: LWebRuntimeBridge) {
    fun receive(
        wireBytes: ByteArray,
        transportName: String,
        peerLinkId: String,
        rssi: Int? = null
    ) {
        require(Rp13MnpContract.isValidWireFrame(wireBytes)) {
            "Rejected transport payload length ${wireBytes.size}; expected 13 or 14"
        }
        val decoded = Rp13MnpContract.decode(wireBytes)
        runtime.onRp13FrameReceived(
            decoded.rp13.copyOf(),
            transportName,
            peerLinkId,
            rssi
        )
        decoded.mnpBridgeByte?.let {
            runtime.onMnpBridgeByteReceived(it, transportName, peerLinkId)
        }
    }

    fun sendRp13(
        rp13Frame: ByteArray,
        transportName: String,
        peerLinkId: String
    ) {
        require(rp13Frame.size == Rp13MnpContract.RP13_LEN)
        runtime.sendTransportFrame(rp13Frame.copyOf(), transportName, peerLinkId)
    }

    fun sendRp13WithMnp(
        rp13Frame: ByteArray,
        bridgeByte: Byte,
        transportName: String,
        peerLinkId: String
    ) {
        runtime.sendTransportFrame(
            Rp13MnpContract.attachMnpBridgeByte(rp13Frame, bridgeByte),
            transportName,
            peerLinkId
        )
    }
}
