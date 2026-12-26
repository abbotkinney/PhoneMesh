package org.lweb.phonemeshplus.security

import org.lweb.phonemeshplus.mesh.MeshPacket
import org.lweb.phonemeshplus.mesh.PacketType
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID

data class VerifiedDeliveryAck(val messageId: UUID, val senderHash: ByteArray, val recipientHash: ByteArray)

/** Signed final-recipient receipt; relays can forward it without learning voice contents. */
object DeliveryAck {
    private const val MAGIC_0: Byte = 0x41
    private const val MAGIC_1: Byte = 0x4B
    private const val VERSION = 1
    private const val BODY_BYTES = 43
    private const val SIGNATURE_BYTES = 64

    fun create(messageId: UUID, recipientIdentity: IdentityKeys, originalSenderHash: ByteArray): MeshPacket {
        require(originalSenderHash.size == 8)
        val body = ByteBuffer.allocate(BODY_BYTES).order(ByteOrder.BIG_ENDIAN).apply {
            put(MAGIC_0); put(MAGIC_1); put(VERSION.toByte())
            putLong(messageId.mostSignificantBits); putLong(messageId.leastSignificantBits)
            put(recipientIdentity.nodeHash()); put(originalSenderHash); putLong(System.currentTimeMillis())
        }.array()
        return MeshPacket.create(PacketType.DELIVERY_ACK, body + CryptoEngine.signDetached(body, recipientIdentity.signingPrivate), ttl = 8)
    }

    fun verify(packet: MeshPacket, local: IdentityKeys, contacts: ContactStore): VerifiedDeliveryAck? {
        if (packet.type != PacketType.DELIVERY_ACK) return null
        val payload = packet.payload
        if (payload.size != BODY_BYTES + SIGNATURE_BYTES) return null
        val input = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        if (input.get() != MAGIC_0 || input.get() != MAGIC_1 || (input.get().toInt() and 0xff) != VERSION) return null
        val messageId = UUID(input.long, input.long)
        val senderHash = ByteArray(8).also(input::get)
        val recipientHash = ByteArray(8).also(input::get)
        val timestamp = input.long
        val now = System.currentTimeMillis()
        if (timestamp > now + 60_000L || now - timestamp > 24L * 60 * 60 * 1000) return null
        if (!MessageDigest.isEqual(recipientHash, local.nodeHash())) return null
        val contact = contacts.find(senderHash) ?: return null
        if (!contact.trusted) return null
        val body = payload.copyOfRange(0, BODY_BYTES)
        val signature = payload.copyOfRange(BODY_BYTES, payload.size)
        if (!CryptoEngine.verifyDetached(body, signature, contact.signingPublic)) return null
        return VerifiedDeliveryAck(messageId, senderHash, recipientHash)
    }
}
