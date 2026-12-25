package org.lweb.phonemeshplus.adapters

/**
 * PhoneMesh transport boundary for RP13 and RP13+MNP.
 *
 * RP13 is always exactly 13 bytes. The optional MNP bridge octet is a
 * separate, opaque transport-side byte at offset 13. Its bit assignments
 * belong to MNP and are deliberately not interpreted here.
 */
object Rp13MnpContract {
    const val RP13_LEN = 13
    const val MNP_BRIDGE_LEN = 1
    const val RP13_MNP_LEN = RP13_LEN + MNP_BRIDGE_LEN

    data class DecodedTransportFrame(
        val rp13: ByteArray,
        val mnpBridgeByte: Byte?
    ) {
        val hasMnpBridge: Boolean get() = mnpBridgeByte != null
    }

    fun isValidWireFrame(frame: ByteArray): Boolean =
        frame.size == RP13_LEN || frame.size == RP13_MNP_LEN

    fun isMnpExtended(frame: ByteArray): Boolean = frame.size == RP13_MNP_LEN

    /** Adds one opaque bridge byte without changing any of the 13 RP13 bytes. */
    fun attachMnpBridgeByte(rp13: ByteArray, bridgeByte: Byte): ByteArray {
        require(rp13.size == RP13_LEN) { "RP13 must be exactly 13 bytes" }
        return rp13.copyOf(RP13_MNP_LEN).also { it[RP13_LEN] = bridgeByte }
    }

    /** Returns a defensive copy of bytes 0..12 from either accepted form. */
    fun extractRp13(frame: ByteArray): ByteArray {
        require(isValidWireFrame(frame)) { "Wire frame must be exactly 13 or 14 bytes" }
        return frame.copyOfRange(0, RP13_LEN)
    }

    /** Returns byte 13 only for the 14-byte transport form. */
    fun extractMnpBridgeByte(frame: ByteArray): Byte? {
        require(isValidWireFrame(frame)) { "Wire frame must be exactly 13 or 14 bytes" }
        return if (frame.size == RP13_MNP_LEN) frame[RP13_LEN] else null
    }

    fun decode(frame: ByteArray): DecodedTransportFrame =
        DecodedTransportFrame(extractRp13(frame), extractMnpBridgeByte(frame))
}
