package org.lweb.phonemeshplus.adapters

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature

@RunWith(RobolectricTestRunner::class)
class MeshSqliteStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var store: MeshSqliteStore
    private lateinit var keyPair: KeyPair

    @Before fun setUp() {
        context.deleteDatabase("phonemesh_adapter.db")
        store = MeshSqliteStore(context)
        keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    }

    @After fun tearDown() {
        store.close()
        context.deleteDatabase("phonemesh_adapter.db")
    }

    // Opaque test bytes only; this is deliberately not a PhoneMesh wire-format claim.
    private fun testPayload(peerId: String, nonce: ByteArray): ByteArray =
        peerId.toByteArray(Charsets.UTF_8) + byteArrayOf(0) + nonce

    private fun signature(bytes: ByteArray): ByteArray =
        Signature.getInstance("Ed25519").run {
            initSign(keyPair.private)
            update(bytes)
            sign()
        }

    @Test fun pinningNeverMarksCandidateKeyAsTrusted() {
        store.pinPeerKey("peer-a", keyPair.public.encoded, nowMs = 1_700_000_000_000L)
        val pinned = store.getPinnedPeerKey("peer-a")
        assertNotNull(pinned)
        assertArrayEquals(keyPair.public.encoded, pinned!!.first)
        assertFalse(pinned.second)
    }

    @Test fun validSignatureFromPinnedButUntrustedKeyCannotAuthenticate() {
        val peerId = "peer-a"
        val nonce = ByteArray(16) { (it + 1).toByte() }
        val payload = testPayload(peerId, nonce)
        store.pinPeerKey(peerId, keyPair.public.encoded, nowMs = 1_700_000_000_000L)

        assertFalse(store.verifyAndConsumeNonce(
            peerId, nonce, payload, signature(payload), 1_700_000_000_000L
        ))
    }

    @Test fun unknownKeyAndMalformedProofAreRejected() {
        val nonce = ByteArray(16) { it.toByte() }
        val payload = testPayload("unknown-peer", nonce)
        assertFalse(store.verifyAndConsumeNonce(
            "unknown-peer", nonce, payload, signature(payload), 1_700_000_000_000L
        ))
        store.pinPeerKey("known-peer", keyPair.public.encoded, nowMs = 1_700_000_000_000L)
        assertFalse(store.verifyAndConsumeNonce(
            "known-peer", ByteArray(11), payload, ByteArray(64), 1_700_000_000_000L
        ))
        assertFalse(store.verifyAndConsumeNonce(
            "known-peer", nonce, payload, ByteArray(63), 1_700_000_000_000L
        ))
    }

    @Test fun replacingPinnedCandidateStillDoesNotEstablishTrust() {
        store.pinPeerKey("peer-a", keyPair.public.encoded, nowMs = 1_700_000_000_000L)
        val replacement = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        store.pinPeerKey("peer-a", replacement.public.encoded, nowMs = 1_700_000_000_001L)

        val pinned = store.getPinnedPeerKey("peer-a")
        assertNotNull(pinned)
        assertArrayEquals(replacement.public.encoded, pinned!!.first)
        assertFalse(pinned.second)
    }
}
