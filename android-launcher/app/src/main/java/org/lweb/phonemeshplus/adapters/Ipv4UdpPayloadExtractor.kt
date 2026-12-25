package org.lweb.phonemeshplus.adapters

/**
 * Bounds-checked IPv4/UDP extractor for packets read from the Android TUN fd.
 * It returns UDP payload bytes only; it does not route arbitrary IP packets,
 * forge responses, or reinterpret the RP13 payload.
 */
object Ipv4UdpPayloadExtractor {
    fun extract(
        packet: ByteArray,
        expectedDestinationIpv4: ByteArray = byteArrayOf(10, 77, 0, 2)
    ): ByteArray? {
        if (packet.size < 20 || packet[0].toInt().ushr(4) != 4) return null
        val ihl = (packet[0].toInt() and 0x0f) * 4
        if (ihl < 20 || packet.size < ihl + 8) return null
        val totalLength = u16(packet, 2)
        if (totalLength < ihl + 8 || totalLength > packet.size) return null
        if ((packet[9].toInt() and 0xff) != 17) return null // UDP only
        if (!packet.copyOfRange(16, 20).contentEquals(expectedDestinationIpv4)) return null

        val fragment = u16(packet, 6)
        if ((fragment and 0x1fff) != 0) return null // fragmented IPv4 is not reassembled here

        val udpOffset = ihl
        val udpLength = u16(packet, udpOffset + 4)
        if (udpLength < 8 || udpOffset + udpLength > totalLength) return null
        return packet.copyOfRange(udpOffset + 8, udpOffset + udpLength)
    }

    private fun u16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)
}
