package org.lweb.phonemeshplus.mesh

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

enum class PacketType(val wireValue: Int) {
    TEXT(0x01),
    OPUS_VOICE(0x02),
    CONTACT_INTRO(0x03),
    DELIVERY_ACK(0x04),
    HEARTBEAT(0x05),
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
 * Payload bytes are defensively copied on construction and access. This header
 * provides routing and duplicate suppression, not authentication.
 */
class MeshPacket(
    val ttl: Int,
    val hopCount: Int,
    val type: PacketType,
    val packetId: Long,
    payload: ByteArray,
    val flags: Int = 0
) {
    private val payloadBytes = payload.copyOf()
    val payload: ByteArray
        get() = payloadBytes.copyOf()

    val payloadSize: Int
        get() = payloadBytes.size

    init {
        require(ttl in 1..255) { "TTL must be 1..255" }
        require(hopCount in 0..255) { "Hop count must be 0..255" }
        require(payloadBytes.size <= MAX_PAYLOAD_BYTES) { "Complete PhoneMesh packet exceeds 32 KiB" }
        require(flags in 0..255) { "Flags must be an unsigned byte" }
    }

    fun encode(): ByteArray = MeshPacketCodec.encode(this)

    fun forwardedCopy(): MeshPacket {
        require(ttl > 1) { "Packet has no remaining relay TTL" }
        require(hopCount < 255) { "Hop count cannot be incremented" }
        return MeshPacket(ttl - 1, hopCount + 1, type, packetId, payloadBytes, flags)
    }

    internal fun writePayloadTo(output: ByteBuffer) {
        output.put(payloadBytes)
    }

    companion object {
        const val HEADER_SIZE = 16
        const val MAX_PACKET_BYTES = 32 * 1024
        const val MAX_PAYLOAD_BYTES = MAX_PACKET_BYTES - HEADER_SIZE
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
            payload = payload,
            flags = flags
        )
    }
}

object MeshPacketCodec {
    private const val MAGIC_0 = 0x50
    private const val MAGIC_1 = 0x4D

    fun encode(packet: MeshPacket): ByteArray {
        val output = ByteBuffer.allocate(MeshPacket.HEADER_SIZE + packet.payloadSize)
            .order(ByteOrder.BIG_ENDIAN)
        output.put(MAGIC_0.toByte())
        output.put(MAGIC_1.toByte())
        output.put(packet.ttl.toByte())
        output.put(packet.hopCount.toByte())
        output.put(packet.type.wireValue.toByte())
        output.putLong(packet.packetId)
        output.putShort(packet.payloadSize.toShort())
        output.put(packet.flags.toByte())
        packet.writePayloadTo(output)
        return output.array()
    }

    fun decode(raw: ByteArray): MeshPacket {
        require(raw.size >= MeshPacket.HEADER_SIZE) { "Packet shorter than 16-byte preamble" }
        require(raw.size <= MeshPacket.MAX_PACKET_BYTES) { "Complete PhoneMesh packet exceeds 32 KiB" }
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
