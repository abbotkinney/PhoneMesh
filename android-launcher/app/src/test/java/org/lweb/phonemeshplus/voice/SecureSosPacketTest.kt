package org.lweb.phonemeshplus.voice

import org.junit.Assert.*
import org.junit.Test
import org.lweb.phonemeshplus.security.CryptoEngine
import org.lweb.phonemeshplus.security.StoredContact
import java.util.UUID

class SecureSosPacketTest {
    @Test fun privateSosDecryptsOnlyForIntendedContact() {
        val alice = CryptoEngine.generateIdentity()
        val bob = CryptoEngine.generateIdentity()
        val charlie = CryptoEngine.generateIdentity()
        val bobContact = StoredContact("Bob", bob.nodeHash(), bob.signingPublic, bob.exchangePublic, true)
        val aliceContact = StoredContact("Alice", alice.nodeHash(), alice.signingPublic, alice.exchangePublic, true)
        val id = UUID.randomUUID()
        val packet = SecureSosPacket.create(id, "Need assistance", alice, bobContact)
        val decoded = SecureSosPacket.open(packet, bob, aliceContact)
        assertEquals(id, decoded?.id)
        assertEquals("Need assistance", decoded?.message)
        assertNull(SecureSosPacket.open(packet, charlie, aliceContact))
    }

    @Test fun tamperedSosIsRejected() {
        val alice = CryptoEngine.generateIdentity()
        val bob = CryptoEngine.generateIdentity()
        val bobContact = StoredContact("Bob", bob.nodeHash(), bob.signingPublic, bob.exchangePublic, true)
        val aliceContact = StoredContact("Alice", alice.nodeHash(), alice.signingPublic, alice.exchangePublic, true)
        val packet = SecureSosPacket.create(UUID.randomUUID(), "Help", alice, bobContact)
        val tampered = org.lweb.phonemeshplus.mesh.MeshPacket(
            packet.ttl, packet.hopCount, packet.type, packet.packetId,
            packet.payload.also { it[it.lastIndex - 1] = (it[it.lastIndex - 1].toInt() xor 1).toByte() },
            packet.flags
        )
        try { SecureSosPacket.open(tampered, bob, aliceContact); fail("Tampered SOS must not decrypt") }
        catch (_: Exception) { }
    }
}
