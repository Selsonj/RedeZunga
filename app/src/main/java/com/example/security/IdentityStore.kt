package com.example.security

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyPair
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Persists node ID, profile and EC identity keys.
 *
 * The EC private key is wrapped with an AES-GCM key held by AndroidKeyStore
 * (when available). The fallback keeps the key usable in environments without
 * AndroidKeyStore (for example some test runners) and logs a warning.
 */
class IdentityStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    @Volatile
    private var cachedKeys: KeyPair? = null

    val nodeId: String by lazy {
        synchronized(lock) { ensureNodeId() }
    }

    val nodeName: String
        get() = prefs.getString(KEY_NAME, null)?.takeIf { it.isNotBlank() } ?: defaultName()

    val location: String
        get() = prefs.getString(KEY_LOCATION, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_LOCATION

    val publicKeyBase64: String
        get() = MeshCrypto.publicKeyToBase64(keyPair().public)

    val fingerprint: String
        get() = MeshCrypto.fingerprint(publicKeyBase64)

    val onboardingCompleted: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING, false)

    fun markOnboardingCompleted() {
        prefs.edit().putBoolean(KEY_ONBOARDING, true).apply()
    }

    fun updateProfile(name: String, newLocation: String) {
        val cleanName = name.trim().ifBlank { defaultName() }
        val cleanLocation = newLocation.trim().ifBlank { DEFAULT_LOCATION }
        prefs.edit().putString(KEY_NAME, cleanName).putString(KEY_LOCATION, cleanLocation).apply()
    }

    fun sign(data: String): String = MeshCrypto.sign(data, keyPair().private)

    fun decrypt(payload: MeshCrypto.EncryptedPayload): String =
        MeshCrypto.decrypt(payload, keyPair().private, publicKeyBase64)

    private fun keyPair(): KeyPair {
        cachedKeys?.let { return it }
        synchronized(lock) {
            cachedKeys?.let { return it }
            val publicValue = prefs.getString(KEY_PUBLIC, null)
            val encryptedPrivate = prefs.getString(KEY_PRIVATE, null)
            val iv = prefs.getString(KEY_PRIVATE_IV, null)
            val pair = if (publicValue != null && encryptedPrivate != null) {
                val privateBytes = unwrapPrivateKey(encryptedPrivate, iv)
                KeyPair(
                    MeshCrypto.publicKeyFromBase64(publicValue),
                    MeshCrypto.privateKeyFromBase64(Base64.encodeToString(privateBytes, Base64.NO_WRAP))
                )
            } else {
                val generated = MeshCrypto.generateKeyPair()
                storeKeyPair(generated)
                generated
            }
            cachedKeys = pair
            return pair
        }
    }

    private fun storeKeyPair(pair: KeyPair) {
        val (wrapped, iv) = wrapPrivateKey(pair.private.encoded)
        prefs.edit()
            .putString(KEY_PUBLIC, MeshCrypto.publicKeyToBase64(pair.public))
            .putString(KEY_PRIVATE, wrapped)
            .putString(KEY_PRIVATE_IV, iv)
            .apply()
    }

    private fun ensureNodeId(): String {
        val existing = prefs.getString(KEY_NODE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val generated = UUID.randomUUID().toString()
        val editor = prefs.edit().putString(KEY_NODE_ID, generated)
        if (prefs.getString(KEY_NAME, null).isNullOrBlank()) {
            editor.putString(KEY_NAME, defaultName())
        }
        if (prefs.getString(KEY_LOCATION, null).isNullOrBlank()) {
            editor.putString(KEY_LOCATION, DEFAULT_LOCATION)
        }
        editor.apply()
        return generated
    }

    private fun wrapPrivateKey(raw: ByteArray): Pair<String, String> = try {
        val key = getOrCreateWrapKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val ciphertext = cipher.doFinal(raw)
        Base64.encodeToString(ciphertext, Base64.NO_WRAP) to Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
    } catch (e: Exception) {
        Log.w(TAG, "AndroidKeyStore indisponível; a guardar chave privada sem embrulho", e)
        Base64.encodeToString(raw, Base64.NO_WRAP) to ""
    }

    private fun unwrapPrivateKey(value: String, ivBase64: String?): ByteArray {
        val data = Base64.decode(value, Base64.NO_WRAP)
        if (ivBase64.isNullOrBlank()) return data
        val key = getOrCreateWrapKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            key,
            GCMParameterSpec(128, Base64.decode(ivBase64, Base64.NO_WRAP))
        )
        return cipher.doFinal(data)
    }

    private fun getOrCreateWrapKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keyStore.getKey(WRAP_KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                WRAP_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun defaultName(): String = "Zunga " + Build.MODEL.take(6)

    companion object {
        private const val TAG = "IdentityStore"
        private const val PREFS_NAME = "zunga_identity_v1"
        private const val WRAP_KEY_ALIAS = "zunga_identity_wrap_v1"
        private const val KEY_NODE_ID = "node_id"
        private const val KEY_NAME = "node_name"
        private const val KEY_LOCATION = "node_location"
        private const val KEY_PUBLIC = "public_key"
        private const val KEY_PRIVATE = "private_key"
        private const val KEY_PRIVATE_IV = "private_key_iv"
        private const val KEY_ONBOARDING = "onboarding_completed"
        private const val DEFAULT_LOCATION = "Moçâmedes, Namibe"
    }
}
