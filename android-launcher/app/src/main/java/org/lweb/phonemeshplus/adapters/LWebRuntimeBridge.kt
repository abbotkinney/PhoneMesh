package org.lweb.phonemeshplus.adapters

/** Result of authoritative local RP13 semantic admission. */
data class Rp13FrameAdmission(
    val accepted: Boolean,
    /** CID returned by the LWeb resource resolver for this admitted event, never an RID. */
    val expectedResourceCid: String? = null
)

/** Narrow hand-off into the existing LWeb runtime. */
interface LWebRuntimeBridge {
    fun onRp13FrameReceived(
        rp13Frame: ByteArray,
        transportName: String,
        peerLinkId: String,
        rssi: Int?
    ): Rp13FrameAdmission
    fun onMnpBridgeByteReceived(bridgeByte: Byte, transportName: String, peerLinkId: String)
    fun onPeerLinkStateChanged(peerLinkId: String, connected: Boolean)
    fun sendTransportFrame(frame: ByteArray, transportName: String, peerLinkId: String)
}

/** Routing inputs for a frame that has already passed local RP13 semantic admission. */
data class Rp13HopAdmission(
    val nowUnix: Long,
    val ledgerTtlSeconds: Long,
    val targets: List<Rp13HopEngine.HopTarget>,
    val shouldForward: (Rp13MnpContract.HopClass) -> Boolean,
    /** Verifies the exact CID returned by the authoritative LWeb resource resolver. */
    val cidReady: (String) -> Boolean = { false }
)

/**
 * Validates transport length, runs authoritative RP13 admission first, then submits
 * the unchanged 13/14-byte wire form to the hop engine. Resource-bearing frames
 * cannot be relayed unless admission returned a CID and the local store verifies it.
 */
class Rp13TransportIngress(
    private val runtime: LWebRuntimeBridge,
    private val hopReceiver: Rp13HopReceiver,
    private val admission: (String, String, Int?) -> Rp13HopAdmission
) {
    fun receive(
        wireBytes: ByteArray,
        transportName: String,
        peerLinkId: String,
        rssi: Int? = null
    ): Rp13HopEngine.Result {
        require(Rp13MnpContract.isValidWireFrame(wireBytes)) {
            "Rejected transport payload length " + wireBytes.size + "; expected 13 or 14"
        }
        val decoded = Rp13MnpContract.decode(wireBytes)
        val frameAdmission = runtime.onRp13FrameReceived(
            decoded.rp13.copyOf(), transportName, peerLinkId, rssi
        )
        if (!frameAdmission.accepted) {
            return Rp13HopEngine.Result(
                Rp13HopEngine.Status.ADMISSION_REJECTED, "", null, 0
            )
        }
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
            frameAdmission.expectedResourceCid,
            policy.cidReady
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
