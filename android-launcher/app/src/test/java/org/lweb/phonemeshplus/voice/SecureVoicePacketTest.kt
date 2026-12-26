package org.lweb.phonemeshplus.voice

import org.junit.Assert.*
import org.junit.Test
import org.lweb.phonemeshplus.security.CryptoEngine
import org.lweb.phonemeshplus.security.StoredContact
import java.util.UUID

class SecureVoicePacketTest {
    @Test fun onlyIntendedContactCanDecryptAndPayloadIsBounded() {
        val alice = CryptoEngine.generateIdentity()
        val bob = CryptoEngine.generateIdentity()
        val charlie = CryptoEngine.generateIdentity()
        val bobContact = StoredContact("Bob", bob.nodeHash(), bob.signingPublic, bob.exchangePublic, true)
        val charlieContact = StoredContact("Charlie", charlie.nodeHash(), charlie.signingPublic, charlie.exchangePublic, true)
        val note = VoiceNoteEnvelope(UUID.randomUUID(), 12_000, ByteArray(15_000) { 7 })
        val packet = SecureVoicePacket.create(note, alice, bobContact)
        assertTrue(packet.encode().size <= VoiceNoteEnvelope.MAX_BUNDLE_BYTES)
        assertArrayEquals(note.oggOpus, SecureVoicePacket.open(packet, bob, StoredContact("Alice", alice.nodeHash(), alice.signingPublic, alice.exchangePublic, true))!!.oggOpus)
        assertNull(SecureVoicePacket.open(packet, charlie, StoredContact("Alice", alice.nodeHash(), alice.signingPublic, alice.exchangePublic, true)))
    }
}
