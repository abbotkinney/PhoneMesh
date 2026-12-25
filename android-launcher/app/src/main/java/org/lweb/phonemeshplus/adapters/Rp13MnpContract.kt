package org.lweb.phonemeshplus.adapters

/** RP13 is 13 bytes; MNP transport metadata, when present, is byte 13. */
object Rp13MnpContract {
    const val RP13_LEN = 13
    const val MNP_BRIDGE_LEN = 1
    const val RP13_MNP_LEN = RP13_LEN + MNP_BRIDGE_LEN

    enum class HopClass(val wireValue: Int) {
        DIRECT_UNICAST(0), LOCAL_PICONET_FLOOD(1),
        STORE_CARRY_FORWARD(2), REVERSE_ACK(3);

        companion object {
            fun fromWire(value: Int): HopClass =
                values().firstOrNull { it.wireValue == value }
                    ?: throw IllegalArgumentException("Unknown hop class $value")
        }
    }

    data class MnpBridge(
        val remainingHops: Int,
        val sosPriority: Boolean,
        val hasResourceBlob: Boolean,
        val hopClass: HopClass
    ) {
        init { require(remainingHops in 0..15) }

        fun encode(): Byte = (
            (remainingHops shl 4) or
            ((if (sosPriority) 1 else 0) shl 3) or
            ((if (hasResourceBlob) 1 else 0) shl 2) or
            hopClass.wireValue
        ).toByte()

        fun decrementForForwarding(): MnpBridge {
            require(remainingHops > 0) { "Hop limit exhausted" }
            return copy(remainingHops = remainingHops - 1)
        }

        companion object {
            fun decode(value: Byte): MnpBridge {
                val b = value.toInt() and 0xff
                return MnpBridge(
                    remainingHops = (b ushr 4) and 0x0f,
                    sosPriority = (b and 0x08) != 0,
                    hasResourceBlob = (b and 0x04) != 0,
                    hopClass = HopClass.fromWire(b and 0x03)
                )
            }
        }
    }

    data class DecodedTransportFrame(val rp13: ByteArray, val mnpBridgeByte: Byte?) {
        val hasMnpBridge: Boolean get() = mnpBridgeByte != null
        val mnpBridge: MnpBridge? get() = mnpBridgeByte?.let(MnpBridge::decode)
    }

    fun isValidWireFrame(frame: ByteArray): Boolean =
        frame.size == RP13_LEN || frame.size == RP13_MNP_LEN

    fun isMnpExtended(frame: ByteArray): Boolean = frame.size == RP13_MNP_LEN

    fun attachMnpBridgeByte(rp13: ByteArray, bridgeByte: Byte): ByteArray {
        require(rp13.size == RP13_LEN) { "RP13 must be exactly 13 bytes" }
        return rp13.copyOf(RP13_MNP_LEN).also { it[RP13_LEN] = bridgeByte }
    }

    fun attachMnpBridge(rp13: ByteArray, bridge: MnpBridge): ByteArray =
        attachMnpBridgeByte(rp13, bridge.encode())

    fun extractRp13(frame: ByteArray): ByteArray {
        require(isValidWireFrame(frame)) { "Wire frame must be exactly 13 or 14 bytes" }
        return frame.copyOfRange(0, RP13_LEN)
    }

    fun extractMnpBridgeByte(frame: ByteArray): Byte? {
        require(isValidWireFrame(frame)) { "Wire frame must be exactly 13 or 14 bytes" }
        return if (frame.size == RP13_MNP_LEN) frame[RP13_LEN] else null
    }

    fun decode(frame: ByteArray): DecodedTransportFrame =
        DecodedTransportFrame(extractRp13(frame), extractMnpBridgeByte(frame))
}
