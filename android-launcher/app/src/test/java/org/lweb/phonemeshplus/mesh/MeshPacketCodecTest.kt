package org.lweb.phonemeshplus.mesh

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MeshPacketCodecTest {
    @Test
    fun roundTripsAllHeaderFieldsAndPayload() {
        val packet = MeshPacket(
            ttl = 7,
            hopCount = 2,
            type = PacketType.OPUS_VOICE,
            packetId = 0x0102030405060708L,
            payload = byteArrayOf(0, 1, 2, -1),
            flags = 0xA5
        )

        val raw = packet.encode()
        assertEquals(16 + packet.payload.size, raw.size)
        assertEquals(0x50, raw[0].toInt() and 0xFF)
        assertEquals(0x4D, raw[1].toInt() and 0xFF)
        assertEquals(7, raw[2].toInt() and 0xFF)
        assertEquals(2, raw[3].toInt() and 0xFF)
        assertEquals(0x02, raw[4].toInt() and 0xFF)
        assertEquals(0, raw[13].toInt() and 0xFF)
        assertEquals(4, raw[14].toInt() and 0xFF)
        assertEquals(0xA5, raw[15].toInt() and 0xFF)

        val decoded = MeshPacketCodec.decode(raw)
        assertEquals(packet.ttl, decoded.ttl)
        assertEquals(packet.hopCount, decoded.hopCount)
        assertEquals(packet.type, decoded.type)
        assertEquals(packet.packetId, decoded.packetId)
        assertEquals(packet.flags, decoded.flags)
        assertArrayEquals(packet.payload, decoded.payload)
    }

    @Test
    fun rejectsIncorrectMagicAndTruncatedOrOversizedPayload() {
        val valid = MeshPacket.create(PacketType.TEXT, byteArrayOf(1, 2)).encode()
        val badMagic = valid.copyOf().also { it[0] = 0 }
        assertThrows(IllegalArgumentException::class.java) { MeshPacketCodec.decode(badMagic) }
        assertThrows(IllegalArgumentException::class.java) { MeshPacketCodec.decode(valid.copyOf(15)) }
        assertThrows(IllegalArgumentException::class.java) { MeshPacketCodec.decode(valid + 0) }
    }

    @Test
    fun rejectsUnknownTypesAndZeroTtl() {
        val valid = MeshPacket.create(PacketType.TEXT, byteArrayOf()).encode()
        val badType = valid.copyOf().also { it[4] = 0x03 }
        val zeroTtl = valid.copyOf().also { it[2] = 0 }
        assertThrows(IllegalArgumentException::class.java) { MeshPacketCodec.decode(badType) }
        assertThrows(IllegalArgumentException::class.java) { MeshPacketCodec.decode(zeroTtl) }
    }
}
