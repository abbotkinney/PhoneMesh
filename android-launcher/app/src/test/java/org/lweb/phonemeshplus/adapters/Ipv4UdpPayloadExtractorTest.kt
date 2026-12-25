package org.lweb.phonemeshplus.adapters

import org.junit.Assert.*
import org.junit.Test

class Ipv4UdpPayloadExtractorTest {
    private fun packet(payload: ByteArray): ByteArray {
        val p = ByteArray(20 + 8 + payload.size)
        p[0] = 0x45.toByte()
        p[2] = (p.size ushr 8).toByte(); p[3] = p.size.toByte()
        p[9] = 17.toByte()
        p[16] = 10.toByte(); p[17] = 77.toByte(); p[18] = 0.toByte(); p[19] = 2.toByte()
        p[20] = 0x23.toByte(); p[21] = 0x91.toByte()
        val udpLen = 8 + payload.size
        p[24] = (udpLen ushr 8).toByte(); p[25] = udpLen.toByte()
        payload.copyInto(p, 28)
        return p
    }

    @Test fun extractsUdpPayloadAtExactBounds() {
        val data = byteArrayOf(1, 2, 3, 4, 5)
        assertArrayEquals(data, Ipv4UdpPayloadExtractor.extract(packet(data)))
    }

    @Test fun rejectsWrongProtocolDestinationAndTruncation() {
        val p = packet(byteArrayOf(1, 2, 3))
        p[9] = 6
        assertNull(Ipv4UdpPayloadExtractor.extract(p))
        val q = packet(byteArrayOf(1, 2, 3))
        q[19] = 3
        assertNull(Ipv4UdpPayloadExtractor.extract(q))
        assertNull(Ipv4UdpPayloadExtractor.extract(byteArrayOf(0x45.toByte())))
    }

    @Test fun rejectsFragmentedAndInvalidUdpLengths() {
        val fragmented = packet(byteArrayOf(1))
        fragmented[7] = 1
        assertNull(Ipv4UdpPayloadExtractor.extract(fragmented))
        val invalid = packet(byteArrayOf(1))
        invalid[24] = 0
        invalid[25] = 7
        assertNull(Ipv4UdpPayloadExtractor.extract(invalid))
    }
}
