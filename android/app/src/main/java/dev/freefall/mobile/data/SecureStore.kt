package dev.freefall.mobile.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Abstraction so the controller and tests never touch the Android Keystore directly. */
interface KeyVault {
    fun getApiKey(): String?
    fun putApiKey(key: String)
    fun clearApiKey()
}

/**
 * API key storage: AES-256-GCM with a non-exportable key held in the Android Keystore (hardware-backed
 * where the device supports it). Only the ciphertext + IV are written to SharedPreferences.
 * The key is never logged, never put in a URL, and `allowBackup=false` keeps it out of cloud backups.
 */
class SecureStore(context: Context) : KeyVault {
    private val prefs = context.applicationContext.getSharedPreferences("freefall_secure", Context.MODE_PRIVATE)

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    override fun putApiKey(key: String) {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val enc = cipher.doFinal(key.trim().toByteArray(Charsets.UTF_8))
        prefs.edit()
            .putString(K_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString(K_DATA, Base64.encodeToString(enc, Base64.NO_WRAP))
            .apply()
    }

    override fun getApiKey(): String? {
        val iv = prefs.getString(K_IV, null) ?: return null
        val data = prefs.getString(K_DATA, null) ?: return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: Exception) {
            // Keystore key lost (e.g. lock-screen change/reinstall): the stored blob is unusable.
            clearApiKey()
            null
        }
    }

    override fun clearApiKey() {
        prefs.edit().remove(K_IV).remove(K_DATA).apply()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "freefall_api_key_v1"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val K_IV = "iv"
        const val K_DATA = "data"
    }
}
