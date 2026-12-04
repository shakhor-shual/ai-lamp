package com.ailamp.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object BundlePasswordStore {
    private const val KEY_ALIAS = "ai-lamp-bundle-password"
    private const val NONCE_SIZE = 12
    private const val TAG_BITS = 128

    private fun storage(context: Context) =
        AtomicFile(File(context.noBackupFilesDir, "bundle-password.enc"))

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @Synchronized
    fun read(context: Context): String? {
        val file = storage(context)
        if (!file.baseFile.exists()) return null
        val data = file.readFully()
        val key = keyStore().getKey(KEY_ALIAS, null) as? SecretKey ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, data, 0, NONCE_SIZE))
        return cipher.doFinal(data, NONCE_SIZE, data.size - NONCE_SIZE).toString(Charsets.UTF_8)
    }

    @Synchronized
    fun save(context: Context, password: String) {
        val key = (keyStore().getKey(KEY_ALIAS, null) as? SecretKey)
            ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(
                    KeyGenParameterSpec.Builder(
                        KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    ).setKeySize(256)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build()
                )
                generateKey()
            }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == NONCE_SIZE)
        val data = cipher.iv + cipher.doFinal(password.toByteArray(Charsets.UTF_8))
        val file = storage(context)
        val output = file.startWrite()
        try {
            output.write(data)
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }
}
