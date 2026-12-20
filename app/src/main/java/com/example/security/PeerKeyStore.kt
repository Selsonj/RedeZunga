package com.example.security

import android.content.Context

/**
 * Trust-on-first-use storage for peers' public keys.
 * Once a peer key is registered it can never change silently.
 */
class PeerKeyStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun get(nodeId: String): String? = prefs.getString(nodeId, null)

    @Synchronized
    fun register(nodeId: String, publicKeyBase64: String): Boolean {
        val existing = prefs.getString(nodeId, null)
        if (existing == null) {
            prefs.edit().putString(nodeId, publicKeyBase64).apply()
            return true
        }
        return existing == publicKeyBase64
    }

    companion object {
        private const val PREFS_NAME = "zunga_peer_keys_v1"
    }
}
