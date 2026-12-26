package org.lweb.phonemeshplus.security

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class IdentityKeys(
    val signingPublic: ByteArray,
    val signingPrivate: ByteArray,
    val exchangePublic: ByteArray,
    val exchangePrivate: ByteArray
) {
    fun nodeHash(): ByteArray = MessageDigest.getInstance("SHA-256").digest(signingPublic).copyOf(8)
}

data class VerifiedContact(
    val alias: String,
    val signingPublic: ByteArray,
    val exchangePublic: ByteArray,
    val nodeHash: ByteArray,
    val encodedArtifact: ByteArray
)

/** Ed25519 identity, X25519 key agreement, HKDF-SHA256, ChaCha20-Poly1305. */
object CryptoEngine {
    private val provider = BouncyCastleProvider()
    private val random = SecureRandom()
    private const val ARTIFACT_MAGIC = 0x504D4349 // PMCI
    private const val ARTIFACT_VERSION = 1
    private const val SIGNATURE_BYTES = 64
    private const val NONCE_BYTES = 12
    private const val TAG_BYTES = 16

    fun generateIdentity(): IdentityKeys {
        val ed = KeyPairGenerator.getInstance("Ed25519", provider).generateKeyPair()
        val x = KeyPairGenerator.getInstance("X25519", provider).generateKeyPair()
        return IdentityKeys(ed.public.encoded, ed.private.encoded, x.public.encoded, x.private.encoded)
    }

    fun createContactArtifact(alias: String, keys: IdentityKeys): ByteArray {
        val aliasBytes = alias.trim().toByteArray(Charsets.UTF_8).also {
            require(it.isNotEmpty() && it.size <= 32) { "Alias must be 1..32 UTF-8 bytes" }
        }
        val body = ByteBuffer.allocate(4 + 1 + 1 + aliasBytes.size + 2 + keys.signingPublic.size +
            2 + keys.exchangePublic.size + 8).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(ARTIFACT_MAGIC); put(ARTIFACT_VERSION.toByte()); put(aliasBytes.size.toByte())
            put(aliasBytes); putShort(keys.signingPublic.size.toShort()); put(keys.signingPublic)
            putShort(keys.exchangePublic.size.toShort()); put(keys.exchangePublic); put(keys.nodeHash())
        }.array()
        return body + sign(body, keys.signingPrivate)
    }

    fun verifyContactArtifact(encoded: ByteArray): VerifiedContact {
        require(encoded.size in 1..512) { "Contact artifact size is invalid" }
        require(encoded.size >= 4 + 1 + 1 + 1 + 2 + 1 + 2 + 1 + 8 + SIGNATURE_BYTES)
        val body = encoded.copyOfRange(0, encoded.size - SIGNATURE_BYTES)
        val signature = encoded.copyOfRange(encoded.size - SIGNATURE_BYTES, encoded.size)
        val input = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN)
        require(input.int == ARTIFACT_MAGIC) { "Not a PhoneMesh contact artifact" }
        require((input.get().toInt() and 0xff) == ARTIFACT_VERSION) { "Unsupported contact artifact version" }
        val aliasLength = input.get().toInt() and 0xff
        require(aliasLength in 1..32 && input.remaining() >= aliasLength + 2 + 2 + 8)
        val aliasBytes = ByteArray(aliasLength).also(input::get)
        val alias = aliasBytes.toString(Charsets.UTF_8)
        val signLength = input.short.toInt() and 0xffff
        require(signLength in 1..128 && input.remaining() >= signLength + 2 + 8)
        val signPublic = ByteArray(signLength).also(input::get)
        val dhLength = input.short.toInt() and 0xffff
        require(dhLength in 1..128 && input.remaining() == dhLength + 8)
        val dhPublic = ByteArray(dhLength).also(input::get)
        val nodeHash = ByteArray(8).also(input::get)
        val expectedHash = MessageDigest.getInstance("SHA-256").digest(signPublic).copyOf(8)
        require(MessageDigest.isEqual(nodeHash, expectedHash)) { "Contact routing hash does not match signing key" }
        require(verify(body, signature, signPublic)) { "Contact artifact signature is invalid" }
        return VerifiedContact(alias, signPublic, dhPublic, nodeHash, encoded.copyOf())
    }

    fun seal(plaintext: ByteArray, sender: IdentityKeys, recipientExchangePublic: ByteArray, associatedData: ByteArray): ByteArray {
        val key = deriveKey(sender.exchangePrivate, recipientExchangePublic, sender.nodeHash(), associatedData)
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance("ChaCha20-Poly1305", provider)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
        cipher.updateAAD(associatedData)
        val ciphertext = cipher.doFinal(plaintext)
        val signed = associatedData + nonce + ciphertext
        return nonce + ciphertext + sign(signed, sender.signingPrivate)
    }

    fun open(
        sealed: ByteArray,
        recipient: IdentityKeys,
        senderSigningPublic: ByteArray,
        senderExchangePublic: ByteArray,
        senderNodeHash: ByteArray,
        associatedData: ByteArray
    ): ByteArray {
        require(sealed.size >= NONCE_BYTES + TAG_BYTES + SIGNATURE_BYTES) { "Sealed payload is truncated" }
        val signatureOffset = sealed.size - SIGNATURE_BYTES
        val nonce = sealed.copyOfRange(0, NONCE_BYTES)
        val ciphertext = sealed.copyOfRange(NONCE_BYTES, signatureOffset)
        val signature = sealed.copyOfRange(signatureOffset, sealed.size)
        require(verify(associatedData + nonce + ciphertext, signature, senderSigningPublic)) {
            "Sender signature is invalid"
        }
        val key = deriveKey(recipient.exchangePrivate, senderExchangePublic, senderNodeHash, associatedData)
        val cipher = Cipher.getInstance("ChaCha20-Poly1305", provider)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
        cipher.updateAAD(associatedData)
        return cipher.doFinal(ciphertext)
    }

    fun signDetached(data: ByteArray, privateEncoded: ByteArray): ByteArray = sign(data, privateEncoded)

    fun verifyDetached(data: ByteArray, signature: ByteArray, publicEncoded: ByteArray): Boolean =
        verify(data, signature, publicEncoded)

    private fun sign(data: ByteArray, privateEncoded: ByteArray): ByteArray {
        val key = KeyFactory.getInstance("Ed25519", provider).generatePrivate(PKCS8EncodedKeySpec(privateEncoded))
        return Signature.getInstance("Ed25519", provider).run { initSign(key, random); update(data); sign() }
    }

    private fun verify(data: ByteArray, signature: ByteArray, publicEncoded: ByteArray): Boolean = try {
        val key = KeyFactory.getInstance("Ed25519", provider).generatePublic(X509EncodedKeySpec(publicEncoded))
        Signature.getInstance("Ed25519", provider).run { initVerify(key); update(data); verify(signature) }
    } catch (_: Exception) { false }

    private fun deriveKey(privateEncoded: ByteArray, peerPublicEncoded: ByteArray, senderHash: ByteArray, aad: ByteArray): ByteArray {
        val privateKey = KeyFactory.getInstance("X25519", provider).generatePrivate(PKCS8EncodedKeySpec(privateEncoded))
        val publicKey = KeyFactory.getInstance("X25519", provider).generatePublic(X509EncodedKeySpec(peerPublicEncoded))
        val shared = KeyAgreement.getInstance("X25519", provider).run { init(privateKey); doPhase(publicKey, true); generateSecret() }
        val salt = MessageDigest.getInstance("SHA-256").digest(senderHash + aad)
        val hkdf = HKDFBytesGenerator(SHA256Digest())
        hkdf.init(HKDFParameters(shared, salt, "PhoneMesh/voice/v1".toByteArray(Charsets.UTF_8)))
        val output = ByteArray(32)
        hkdf.generateBytes(output, 0, output.size)
        return output
    }
}
