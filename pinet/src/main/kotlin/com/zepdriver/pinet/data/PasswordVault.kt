package com.zepdriver.pinet.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.core.content.edit
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Saved SSH passwords, for users who tick "remember password". Each is
 * encrypted with an AES-256-GCM key that never leaves the Android Keystore,
 * and stored as base64(iv || ciphertext) in private preferences that are
 * excluded from backup. Any failure reads as "nothing saved".
 */
class PasswordVault(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("pinet_vault", Context.MODE_PRIVATE)

    fun load(account: String): String? {
        val stored = prefs.getString(account, null) ?: return null
        return try {
            val bytes = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
            cipher.updateAAD(account.toByteArray())
            String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
        } catch (e: Exception) {
            // Key lost (restored data, keystore reset) or data damaged: forget the entry.
            Log.w(TAG, "saved password unreadable: ${e.javaClass.simpleName}")
            forget(account)
            null
        }
    }

    /** Returns false when the keystore refused; the password is then simply not remembered. */
    fun save(account: String, password: String): Boolean = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key()) // The keystore picks a fresh random IV.
        cipher.updateAAD(account.toByteArray()) // Ties the ciphertext to its host and user.
        val sealed = cipher.iv + cipher.doFinal(password.toByteArray(Charsets.UTF_8))
        prefs.edit { putString(account, Base64.encodeToString(sealed, Base64.NO_WRAP)) }
        true
    } catch (e: Exception) {
        Log.w(TAG, "could not save password: ${e.javaClass.simpleName}")
        false
    }

    fun forget(account: String) = prefs.edit { remove(account) }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply { init(spec) }.generateKey()
    }

    companion object {
        private const val TAG = "PiNetVault"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val ALIAS = "pinet_passwords"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128

        fun account(user: String, host: String, port: Int): String = "$user@$host:$port"
    }
}
