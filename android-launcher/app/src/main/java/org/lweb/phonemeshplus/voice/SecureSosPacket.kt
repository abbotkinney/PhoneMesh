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

data class DecryptedSos(val id: UUID, val timestampMs: Long, val senderHash: ByteArray, val message: String)

/** Private, recipient-addressed SOS. Relays see routing hashes and ciphertext only. */
object SecureSosPacket {
    private const val MAGIC_0: Byte = 0x53
    private const val MAGIC_1: Byte = 0x53
    private const val VERSION = 1
    private const val HEADER_BYTES = 43
    private const val SEAL_OVERHEAD = 12 + 16 + 64

    fun create(id: UUID, message: String, sender: IdentityKeys, recipient: StoredContact): MeshPacket {
        require(recipient.trusted)
        val plain = message.trim().toByteArray(Charsets.UTF_8)
        require(plain.isNotEmpty() && plain.size <= 512)
        val timestamp = System.currentTimeMillis()
        val header = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.BIG_ENDIAN).apply {
            put(MAGIC_0); put(MAGIC_1); put(VERSION.toByte())
            putLong(id.mostSignificantBits); putLong(id.leastSignificantBits)
            putLong(timestamp); put(sender.nodeHash()); put(recipient.nodeHash)
        }.array()
        val sealed = CryptoEngine.seal(plain, sender, recipient.exchangePublic, header)
        val payload = header + sealed
        require(payload.size + MeshPacket.HEADER_SIZE <= 32 * 1024)
        return MeshPacket.create(PacketType.SOS, payload, ttl = 15)
    }

    fun messageId(packet: MeshPacket): UUID {
        val p = packet.payload
        validate(p)
        val input = ByteBuffer.wrap(p).order(ByteOrder.BIG_ENDIAN)
        input.position(3)
        return UUID(input.long, input.long)
    }

    fun senderHash(packet: MeshPacket): ByteArray {
        val p = packet.payload; validate(p)
        return p.copyOfRange(27, 35)
    }

    fun recipientHash(packet: MeshPacket): ByteArray {
        val p = packet.payload; validate(p)
        return p.copyOfRange(35, 43)
    }

    fun open(packet: MeshPacket, local: IdentityKeys, sender: StoredContact): DecryptedSos? {
        if (packet.type != PacketType.SOS || !sender.trusted) return null
        val p = packet.payload
        validate(p)
        val input = ByteBuffer.wrap(p).order(ByteOrder.BIG_ENDIAN)
        input.position(3)
        val id = UUID(input.long, input.long)
        val timestamp = input.long
        val source = ByteArray(8).also(input::get)
        val destination = ByteArray(8).also(input::get)
        val now = System.currentTimeMillis()
        if (timestamp > now + 60_000L || now - timestamp > 12L * 60 * 60 * 1000) return null
        if (!MessageDigest.isEqual(source, sender.nodeHash) || !MessageDigest.isEqual(destination, local.nodeHash())) return null
        val aad = p.copyOfRange(0, HEADER_BYTES)
        val sealed = p.copyOfRange(HEADER_BYTES, p.size)
        val message = CryptoEngine.open(sealed, local, sender.signingPublic, sender.exchangePublic, source, aad)
            .toString(Charsets.UTF_8)
        return DecryptedSos(id, timestamp, source, message)
    }

    private fun validate(payload: ByteArray) {
        require(payload.size in (HEADER_BYTES + SEAL_OVERHEAD)..(32 * 1024 - MeshPacket.HEADER_SIZE))
        val input = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        require(input.get() == MAGIC_0 && input.get() == MAGIC_1)
        require((input.get().toInt() and 0xff) == VERSION)
    }
}
