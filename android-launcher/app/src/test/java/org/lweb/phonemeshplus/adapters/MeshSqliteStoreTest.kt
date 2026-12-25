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

    private fun signedBytes(peerId: String, nonce: ByteArray): ByteArray =
        "PhoneMesh/RP13/peer-proof/v1\u0000".toByteArray() +
            peerId.toByteArray(Charsets.UTF_8) + byteArrayOf(0) + nonce

    private fun signature(bytes: ByteArray): ByteArray =
        Signature.getInstance("Ed25519").run {
            initSign(keyPair.private)
            update(bytes)
            sign()
        }

    @Test fun verifiedPinnedKeyAcceptsOneValidNonceExactlyOnce() {
        val peerId = "peer-a"
        val nonce = ByteArray(16) { (it + 1).toByte() }
        val bytes = signedBytes(peerId, nonce)
        store.pinPeerKey(peerId, keyPair.public.encoded, verified = true, nowMs = 1_700_000_000_000L)

        assertTrue(store.verifyAndConsumeNonce(peerId, nonce, bytes, signature(bytes), 1_700_000_000_000L))
        assertFalse(store.verifyAndConsumeNonce(peerId, nonce, bytes, signature(bytes), 1_700_000_000_001L))
    }

    @Test fun unknownOrUnverifiedKeysCannotAuthenticate() {
        val nonce = ByteArray(16) { it.toByte() }
        val bytes = signedBytes("peer-a", nonce)
        val proof = signature(bytes)

        assertFalse(store.verifyAndConsumeNonce("peer-a", nonce, bytes, proof, 1_700_000_000_000L))
        store.pinPeerKey("peer-a", keyPair.public.encoded, verified = false, nowMs = 1_700_000_000_000L)
        assertFalse(store.verifyAndConsumeNonce("peer-a", nonce, bytes, proof, 1_700_000_000_001L))
    }

    @Test fun invalidSignatureDoesNotConsumeNonce() {
        val peerId = "peer-a"
        val nonce = ByteArray(16) { (it + 3).toByte() }
        val bytes = signedBytes(peerId, nonce)
        val invalid = ByteArray(64)
        store.pinPeerKey(peerId, keyPair.public.encoded, verified = true, nowMs = 1_700_000_000_000L)

        assertFalse(store.verifyAndConsumeNonce(peerId, nonce, bytes, invalid, 1_700_000_000_000L))
        assertTrue(store.verifyAndConsumeNonce(peerId, nonce, bytes, signature(bytes), 1_700_000_000_001L))
    }

    @Test fun malformedNonceAndSignatureAreRejected() {
        val peerId = "peer-a"
        store.pinPeerKey(peerId, keyPair.public.encoded, verified = true, nowMs = 1_700_000_000_000L)
        val bytes = signedBytes(peerId, ByteArray(16))

        assertFalse(store.verifyAndConsumeNonce(peerId, ByteArray(11), bytes, signature(bytes), 1_700_000_000_000L))
        assertFalse(store.verifyAndConsumeNonce(peerId, ByteArray(16), bytes, ByteArray(63), 1_700_000_000_000L))
    }

    @Test fun replayEntryExpiresAtConfiguredWindowBoundary() {
        val peerId = "peer-a"
        val nonce = ByteArray(16) { (it + 9).toByte() }
        val bytes = signedBytes(peerId, nonce)
        val proof = signature(bytes)
        val now = 1_700_000_000_000L
        store.pinPeerKey(peerId, keyPair.public.encoded, verified = true, nowMs = now)

        assertTrue(store.verifyAndConsumeNonce(peerId, nonce, bytes, proof, now))
        assertFalse(store.verifyAndConsumeNonce(peerId, nonce, bytes, proof, now + MeshSqliteStore.REPLAY_WINDOW_MS - 1))
        assertFalse(store.verifyAndConsumeNonce(peerId, nonce, bytes, proof, now + MeshSqliteStore.REPLAY_WINDOW_MS))
        assertTrue(store.verifyAndConsumeNonce(peerId, nonce, bytes, proof, now + MeshSqliteStore.REPLAY_WINDOW_MS + 1))
    }
}
