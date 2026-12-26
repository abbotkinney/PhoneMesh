package org.lweb.phonemeshplus.security

import org.junit.Assert.*
import org.junit.Test

class CryptoEngineTest {
    @Test fun contactArtifactIsSignedAndTamperingIsRejected() {
        val identity = CryptoEngine.generateIdentity()
        val artifact = CryptoEngine.createContactArtifact("VeniceNode", identity)
        val verified = CryptoEngine.verifyContactArtifact(artifact)
        assertEquals("VeniceNode", verified.alias)
        assertArrayEquals(identity.nodeHash(), verified.nodeHash)
        val altered = artifact.copyOf().also { it[6] = (it[6].toInt() xor 1).toByte() }
        try { CryptoEngine.verifyContactArtifact(altered); fail("Tampering should be rejected") }
        catch (_: IllegalArgumentException) { }
    }
    @Test fun x25519AndChaChaPoly1305RoundTripAndAuthenticate() {
        val alice = CryptoEngine.generateIdentity()
        val bob = CryptoEngine.generateIdentity()
        val aad = "voice-note-v1".toByteArray()
        val clear = ByteArray(2048) { (it % 251).toByte() }
        val sealed = CryptoEngine.seal(clear, alice, bob.exchangePublic, aad)
        assertArrayEquals(clear, CryptoEngine.open(sealed, bob, alice.signingPublic, alice.exchangePublic, alice.nodeHash(), aad))
        val corrupted = sealed.copyOf().also { it[20] = (it[20].toInt() xor 1).toByte() }
        try { CryptoEngine.open(corrupted, bob, alice.signingPublic, alice.exchangePublic, alice.nodeHash(), aad); fail("Tampering should be rejected") }
        catch (_: Exception) { }
    }
}
