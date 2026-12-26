package org.lweb.phonemeshplus.voice

import org.lweb.phonemeshplus.mesh.MeshPacket
import org.lweb.phonemeshplus.mesh.MeshPacketCodec
import org.lweb.phonemeshplus.mesh.PacketType
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/** Bounded OGG/Opus note envelope inside the transport-independent PM packet. */
data class VoiceNoteEnvelope(val id: UUID, val durationMs: Long, val oggOpus: ByteArray) {
    init {
        require(durationMs in 1..MAX_DURATION_MS)
        require(oggOpus.isNotEmpty() && oggOpus.size <= MAX_AUDIO_BYTES)
    }

    fun toMeshPacket(ttl: Int = 8): MeshPacket = MeshPacket.create(PacketType.OPUS_VOICE, encode(), ttl)

    fun encode(): ByteArray {
        val out = ByteBuffer.allocate(ENVELOPE_HEADER_BYTES + oggOpus.size).order(ByteOrder.BIG_ENDIAN)
        out.put(MAGIC_0); out.put(MAGIC_1); out.put(VERSION.toByte())
        out.putLong(id.mostSignificantBits); out.putLong(id.leastSignificantBits)
        out.putInt(durationMs.toInt()); out.put(oggOpus)
        return out.array()
    }

    companion object {
        const val MAX_BUNDLE_BYTES = 32 * 1024
        const val MAX_DURATION_MS = 15_000L
        const val ENVELOPE_HEADER_BYTES = 23
        const val MAX_AUDIO_BYTES = MAX_BUNDLE_BYTES - MeshPacket.HEADER_SIZE - ENVELOPE_HEADER_BYTES
        private const val VERSION = 1
        private const val MAGIC_0: Byte = 0x56
        private const val MAGIC_1: Byte = 0x4E

        fun decode(bytes: ByteArray): VoiceNoteEnvelope {
            require(bytes.size in (ENVELOPE_HEADER_BYTES + 1)..(MAX_BUNDLE_BYTES - MeshPacket.HEADER_SIZE))
            val input = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            require(input.get() == MAGIC_0 && input.get() == MAGIC_1) { "Invalid voice-note envelope" }
            require((input.get().toInt() and 0xff) == VERSION) { "Unsupported voice-note version" }
            val id = UUID(input.long, input.long)
            val duration = input.int.toLong()
            val audio = ByteArray(input.remaining()).also(input::get)
            return VoiceNoteEnvelope(id, duration, audio)
        }

        fun fromMeshPacket(packet: MeshPacket): VoiceNoteEnvelope {
            require(packet.type == PacketType.OPUS_VOICE) { "Packet is not a voice note" }
            return decode(packet.payload)
        }

        fun decodePacket(raw: ByteArray): Pair<MeshPacket, VoiceNoteEnvelope> {
            val packet = MeshPacketCodec.decode(raw)
            return packet to fromMeshPacket(packet)
        }
    }
}
