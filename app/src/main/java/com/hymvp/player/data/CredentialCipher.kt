package com.hymvp.player.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Small Android Keystore AES-GCM wrapper for remembered LAN credentials and
 * Jellyfin access tokens. The ciphertext (IV + payload) is stored in
 * SharedPreferences; the key never leaves the Keystore. Failures degrade to
 * "not remembered" rather than plaintext.
 */
object CredentialCipher {
    private const val ALIAS_SMB = "hymvp.smb.secret.v1"
    private const val ALIAS_JELLYFIN = "hymvp.jellyfin.token.v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    @Synchronized
    private fun key(alias: String): SecretKey? {
        return try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(alias, null) as? SecretKey) ?: createKey(alias)
        } catch (_: Throwable) {
            null
        }
    }

    private fun createKey(alias: String): SecretKey? {
        return try {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            val spec = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
            gen.init(spec)
            gen.generateKey()
        } catch (_: Throwable) {
            null
        }
    }

    @Synchronized
    private fun encryptWithAlias(alias: String, plain: String): String {
        if (plain.isEmpty()) return ""
        return try {
            val k = key(alias) ?: return ""
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, k)
            val iv = cipher.iv
            val enc = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val packed = ByteArray(iv.size + enc.size)
            System.arraycopy(iv, 0, packed, 0, iv.size)
            System.arraycopy(enc, 0, packed, iv.size, enc.size)
            Base64.encodeToString(packed, Base64.NO_WRAP)
        } catch (_: Throwable) {
            ""
        }
    }

    @Synchronized
    private fun decryptOrNullWithAlias(alias: String, encoded: String): String? {
        if (encoded.isEmpty()) return null
        return try {
            val k = key(alias) ?: return null
            val packed = Base64.decode(encoded, Base64.NO_WRAP)
            if (packed.size <= IV_BYTES) return null
            val iv = packed.copyOfRange(0, IV_BYTES)
            val enc = packed.copyOfRange(IV_BYTES, packed.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(enc), Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

    fun encrypt(plain: String): String = encryptWithAlias(ALIAS_SMB, plain)

    fun decryptOrNull(encoded: String): String? = decryptOrNullWithAlias(ALIAS_SMB, encoded)

    fun decrypt(encoded: String): String = decryptOrNull(encoded).orEmpty()

    fun encryptJellyfinToken(plain: String): String = encryptWithAlias(ALIAS_JELLYFIN, plain)

    fun decryptJellyfinToken(encoded: String): String? = decryptOrNullWithAlias(ALIAS_JELLYFIN, encoded)
}