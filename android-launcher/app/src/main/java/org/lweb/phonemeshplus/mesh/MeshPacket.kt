package org.lweb.phonemeshplus.mesh

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

enum class PacketType(val wireValue: Int) {
    TEXT(0x01),
    OPUS_VOICE(0x02),
    SOS(0xFF);

    companion object {
        fun fromWire(value: Int): PacketType =
            entries.firstOrNull { it.wireValue == value }
                ?: throw IllegalArgumentException("Unsupported packet type: $value")
    }
}

/**
 * PhoneMesh's fixed 16-byte transport-independent preamble.
 *
 * Offsets: magic[0..1], ttl[2], hopCount[3], type[4], packetId[5..12],
 * payloadLength[13..14] (big endian), flags[15].
 *
 * This header provides routing and duplicate suppression, not authentication.
 */
data class MeshPacket(
    val ttl: Int,
    val hopCount: Int,
    val type: PacketType,
    val packetId: Long,
    val payload: ByteArray,
    val flags: Int = 0
) {
    init {
        require(ttl in 1..255) { "TTL must be 1..255" }
        require(hopCount in 0..255) { "Hop count must be 0..255" }
        require(payload.size <= MAX_PAYLOAD_BYTES) { "Payload exceeds 16-bit length" }
        require(flags in 0..255) { "Flags must be an unsigned byte" }
    }

    fun encode(): ByteArray = MeshPacketCodec.encode(this)

    fun forwardedCopy(): MeshPacket {
        require(ttl > 1) { "Packet has no remaining relay TTL" }
        require(hopCount < 255) { "Hop count cannot be incremented" }
        return copy(ttl = ttl - 1, hopCount = hopCount + 1)
    }

    companion object {
        const val HEADER_SIZE = 16
        const val MAX_PAYLOAD_BYTES = 0xFFFF
        private val random = SecureRandom()

        fun create(
            type: PacketType,
            payload: ByteArray,
            ttl: Int = 8,
            flags: Int = 0
        ): MeshPacket = MeshPacket(
            ttl = ttl,
            hopCount = 0,
            type = type,
            packetId = random.nextLong(),
            payload = payload.copyOf(),
            flags = flags
        )
    }
}

object MeshPacketCodec {
    private const val MAGIC_0 = 0x50
    private const val MAGIC_1 = 0x4D

    fun encode(packet: MeshPacket): ByteArray {
        val output = ByteBuffer.allocate(MeshPacket.HEADER_SIZE + packet.payload.size)
            .order(ByteOrder.BIG_ENDIAN)
        output.put(MAGIC_0.toByte())
        output.put(MAGIC_1.toByte())
        output.put(packet.ttl.toByte())
        output.put(packet.hopCount.toByte())
        output.put(packet.type.wireValue.toByte())
        output.putLong(packet.packetId)
        output.putShort(packet.payload.size.toShort())
        output.put(packet.flags.toByte())
        output.put(packet.payload)
        return output.array()
    }

    fun decode(raw: ByteArray): MeshPacket {
        require(raw.size >= MeshPacket.HEADER_SIZE) { "Packet shorter than 16-byte preamble" }
        val input = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)

        require((input.get().toInt() and 0xFF) == MAGIC_0 &&
            (input.get().toInt() and 0xFF) == MAGIC_1) {
            "Invalid PhoneMesh magic"
        }

        val ttl = input.get().toInt() and 0xFF
        val hopCount = input.get().toInt() and 0xFF
        val type = PacketType.fromWire(input.get().toInt() and 0xFF)
        val packetId = input.long
        val payloadLength = input.short.toInt() and 0xFFFF
        val flags = input.get().toInt() and 0xFF

        require(ttl > 0) { "TTL must be greater than zero" }
        require(raw.size == MeshPacket.HEADER_SIZE + payloadLength) {
            "Payload length does not match datagram size"
        }

        return MeshPacket(
            ttl = ttl,
            hopCount = hopCount,
            type = type,
            packetId = packetId,
            payload = ByteArray(payloadLength).also(input::get),
            flags = flags
        )
    }
}
