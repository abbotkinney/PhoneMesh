package org.lweb.phonemeshplus.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Stores long-term identity private keys encrypted by a non-exportable Android Keystore AES key. */
class IdentityVault(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("phonemesh_identity_v1", Context.MODE_PRIVATE)
    private val keyAlias = "phonemesh.identity.v1"

    @Synchronized fun getOrCreate(): IdentityKeys {
        val signPub = prefs.getString("sign_pub", null)
        if (signPub != null) {
            return IdentityKeys(
                Base64.decode(signPub, Base64.NO_WRAP),
                decrypt(prefs.getString("sign_priv", null) ?: error("Missing encrypted signing key")),
                Base64.decode(prefs.getString("exchange_pub", null) ?: error("Missing exchange public key"), Base64.NO_WRAP),
                decrypt(prefs.getString("exchange_priv", null) ?: error("Missing encrypted exchange key"))
            )
        }
        val keys = CryptoEngine.generateIdentity()
        val edit = prefs.edit()
            .putString("sign_pub", Base64.encodeToString(keys.signingPublic, Base64.NO_WRAP))
            .putString("sign_priv", encrypt(keys.signingPrivate))
            .putString("exchange_pub", Base64.encodeToString(keys.exchangePublic, Base64.NO_WRAP))
            .putString("exchange_priv", encrypt(keys.exchangePrivate))
        check(edit.commit()) { "Could not persist PhoneMesh identity" }
        return keys
    }

    /** Replaces this installation's signing and exchange identity while retaining the local Keystore wrapping key. */
    @Synchronized fun rotate(): IdentityKeys {
        val keys = CryptoEngine.generateIdentity()
        val edit = prefs.edit()
            .putString("sign_pub", Base64.encodeToString(keys.signingPublic, Base64.NO_WRAP))
            .putString("sign_priv", encrypt(keys.signingPrivate))
            .putString("exchange_pub", Base64.encodeToString(keys.exchangePublic, Base64.NO_WRAP))
            .putString("exchange_priv", encrypt(keys.exchangePrivate))
        check(edit.commit()) { "Could not persist the rotated PhoneMesh identity" }
        return keys
    }

    private fun getSecretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(
            keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build())
        return generator.generateKey()
    }

    private fun encrypt(plain: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getSecretKey())
        val encrypted = cipher.doFinal(plain)
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): ByteArray {
        val blob = Base64.decode(encoded, Base64.NO_WRAP)
        require(blob.size > 12 + 16) { "Encrypted identity key is truncated" }
        val iv = blob.copyOfRange(0, 12)
        val ciphertext = blob.copyOfRange(12, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getSecretKey(), GCMParameterSpec(128, iv))
        return cipher.doFinal(ciphertext)
    }
}
