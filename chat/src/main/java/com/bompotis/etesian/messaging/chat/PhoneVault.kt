// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** AES-GCM with a key that never leaves the Android Keystore; stored as iv and ciphertext. */
object PhoneVault : Vault {
    private const val ALIAS = "messaging_chat_keys"
    private const val TRANSFORM = "AES/GCM/NoPadding"
    private const val IV = 12

    private val key: SecretKey by lazy {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        }.generateKey()
    }

    override fun close(plain: ByteArray): ByteArray = Cipher.getInstance(TRANSFORM).run { init(Cipher.ENCRYPT_MODE, key); iv + doFinal(plain) }

    /** Only a value the key does not fit is none; a Keystore that fails for the moment is an error, or keys would be thrown away for it. */
    override fun open(closed: ByteArray): ByteArray? = try {
        Cipher.getInstance(TRANSFORM).run { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, closed, 0, IV)); doFinal(closed, IV, closed.size - IV) }
    } catch (e: javax.crypto.AEADBadTagException) { null }
}
