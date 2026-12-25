package org.lweb.phonemeshplus.adapters

/** Narrow hand-off into the existing LWeb runtime. */
interface LWebRuntimeBridge {
    fun onRp13FrameReceived(rp13Frame: ByteArray, transportName: String, peerLinkId: String, rssi: Int?)
    fun onMnpBridgeByteReceived(bridgeByte: Byte, transportName: String, peerLinkId: String)
    fun onPeerLinkStateChanged(peerLinkId: String, connected: Boolean)
    fun sendTransportFrame(frame: ByteArray, transportName: String, peerLinkId: String)
}

/** Runtime-selected routing inputs for one received transport frame. */
data class Rp13HopAdmission(
    val nowUnix: Long,
    val ledgerTtlSeconds: Long,
    val targets: List<Rp13HopEngine.HopTarget>,
    val shouldForward: (Rp13MnpContract.HopClass) -> Boolean,
    /** Must be supplied by a verified LWeb Resource Engine; default denies. */
    val resourceReady: (ByteArray) -> Boolean = { false }
)

/**
 * Validates transport length, gives exactly 13 bytes to local RP13 admission,
 * then submits the original 13/14-byte wire form to the hop engine. The hop
 * engine performs its dedupe-ledger insert and fan-out queue writes in one
 * SQLite transaction.
 */
class Rp13TransportIngress(
    private val runtime: LWebRuntimeBridge,
    private val hopReceiver: Rp13HopReceiver,
    private val admission: (String, String, Int?) -> Rp13HopAdmission
) {
    fun receive(wireBytes: ByteArray, transportName: String, peerLinkId: String, rssi: Int? = null): Rp13HopEngine.Result {
        require(Rp13MnpContract.isValidWireFrame(wireBytes)) {
            "Rejected transport payload length " + wireBytes.size + "; expected 13 or 14"
        }
        val decoded = Rp13MnpContract.decode(wireBytes)
        runtime.onRp13FrameReceived(decoded.rp13.copyOf(), transportName, peerLinkId, rssi)
        decoded.mnpBridgeByte?.let {
            runtime.onMnpBridgeByteReceived(it, transportName, peerLinkId)
        }
        val policy = admission(transportName, peerLinkId, rssi)
        return hopReceiver.receive(
            wireBytes.copyOf(),
            policy.nowUnix,
            policy.ledgerTtlSeconds,
            policy.targets,
            policy.shouldForward,
            policy.resourceReady
        )
    }

    fun sendRp13(rp13Frame: ByteArray, transportName: String, peerLinkId: String) {
        require(rp13Frame.size == Rp13MnpContract.RP13_LEN)
        runtime.sendTransportFrame(rp13Frame.copyOf(), transportName, peerLinkId)
    }

    fun sendRp13WithMnp(rp13Frame: ByteArray, bridgeByte: Byte, transportName: String, peerLinkId: String) {
        runtime.sendTransportFrame(
            Rp13MnpContract.attachMnpBridgeByte(rp13Frame, bridgeByte),
            transportName,
            peerLinkId
        )
    }
}
