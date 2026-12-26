package org.lweb.phonemeshplus.voice

import org.lweb.phonemeshplus.mesh.MeshPacket
import org.lweb.phonemeshplus.mesh.PacketType
import org.lweb.phonemeshplus.security.CryptoEngine
import org.lweb.phonemeshplus.security.IdentityKeys
import org.lweb.phonemeshplus.security.StoredContact
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID

/** End-to-end encrypted, recipient-addressed voice packet. Relays can read routing hashes, not audio. */
object SecureVoicePacket {
    private const val MAGIC_0: Byte = 0x53
    private const val MAGIC_1: Byte = 0x56
    private const val VERSION = 1
    private const val HEADER_BYTES = 39
    private const val SEAL_OVERHEAD = 12 + 16 + 64

    fun create(note: VoiceNoteEnvelope, sender: IdentityKeys, recipient: StoredContact, ttl: Int = 8): MeshPacket {
        require(recipient.trusted) { "Recipient has not been approved" }
        val header = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.BIG_ENDIAN).apply {
            put(MAGIC_0); put(MAGIC_1); put(VERSION.toByte())
            putLong(note.id.mostSignificantBits); putLong(note.id.leastSignificantBits)
            putInt(note.durationMs.toInt()); put(sender.nodeHash()); put(recipient.nodeHash)
        }.array()
        val sealed = CryptoEngine.seal(note.oggOpus, sender, recipient.exchangePublic, header)
        val payload = header + sealed
        require(payload.size + MeshPacket.HEADER_SIZE <= VoiceNoteEnvelope.MAX_BUNDLE_BYTES) {
            "Encrypted voice note exceeds the 32 KiB complete-bundle limit"
        }
        return MeshPacket.create(PacketType.OPUS_VOICE, payload, ttl)
    }

    fun messageId(packet: MeshPacket): java.util.UUID {
        val payload = packet.payload
        require(packet.type == PacketType.OPUS_VOICE && payload.size >= HEADER_BYTES + SEAL_OVERHEAD)
        validateHeader(payload)
        val input = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        input.position(3)
        return java.util.UUID(input.long, input.long)
    }

    fun senderHash(packet: MeshPacket): ByteArray {
        val payload = packet.payload
        require(packet.type == PacketType.OPUS_VOICE && payload.size >= HEADER_BYTES + SEAL_OVERHEAD)
        validateHeader(payload)
        return payload.copyOfRange(23, 31)
    }

    fun recipientHash(packet: MeshPacket): ByteArray {
        val payload = packet.payload
        require(packet.type == PacketType.OPUS_VOICE && payload.size >= HEADER_BYTES + SEAL_OVERHEAD)
        validateHeader(payload)
        return payload.copyOfRange(31, 39)
    }

    fun open(packet: MeshPacket, local: IdentityKeys, sender: StoredContact): VoiceNoteEnvelope? {
        if (packet.type != PacketType.OPUS_VOICE || !sender.trusted) return null
        val payload = packet.payload
        if (payload.size < HEADER_BYTES + SEAL_OVERHEAD) return null
        validateHeader(payload)
        val input = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        input.position(3)
        val id = UUID(input.long, input.long)
        val duration = input.int.toLong()
        val senderHash = ByteArray(8).also(input::get)
        val destinationHash = ByteArray(8).also(input::get)
        if (!MessageDigest.isEqual(senderHash, sender.nodeHash) ||
            !MessageDigest.isEqual(destinationHash, local.nodeHash())) return null
        val aad = payload.copyOfRange(0, HEADER_BYTES)
        val sealed = payload.copyOfRange(HEADER_BYTES, payload.size)
        val audio = CryptoEngine.open(sealed, local, sender.signingPublic, sender.exchangePublic, senderHash, aad)
        return VoiceNoteEnvelope(id, duration, audio)
    }

    private fun validateHeader(payload: ByteArray) {
        val input = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        require(input.get() == MAGIC_0 && input.get() == MAGIC_1) { "Invalid secure voice packet" }
        require((input.get().toInt() and 0xff) == VERSION) { "Unsupported secure voice packet version" }
        val durationOffset = 19
        val duration = ByteBuffer.wrap(payload, durationOffset, 4).order(ByteOrder.BIG_ENDIAN).int.toLong()
        require(duration in 1..VoiceNoteEnvelope.MAX_DURATION_MS) { "Invalid voice-note duration" }
    }
}
