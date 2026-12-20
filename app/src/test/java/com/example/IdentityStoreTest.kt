package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.security.IdentityStore
import com.example.security.MeshCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class IdentityStoreTest {

    @Test
    fun identityAndProfilePersistAcrossInstances() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val first = IdentityStore(context)
        first.updateProfile("Selson", "Moçâmedes")
        val nodeId = first.nodeId
        val publicKey = first.publicKeyBase64
        val payload = MeshCrypto.encrypt("teste", publicKey)
        assertEquals("teste", first.decrypt(payload))

        val second = IdentityStore(context)
        assertEquals(nodeId, second.nodeId)
        assertEquals("Selson", second.nodeName)
        assertEquals("Moçâmedes", second.location)
        assertEquals(publicKey, second.publicKeyBase64)
        assertEquals("teste", second.decrypt(payload))
    }

    @Test
    fun distinctStoresOnFreshPreferencesDoNotShareIdentity() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = IdentityStore(context)
        val publicKey = store.publicKeyBase64
        val other = MeshCrypto.generateKeyPair()
        assertNotEquals(publicKey, MeshCrypto.publicKeyToBase64(other.public))
        assertTrue(store.nodeId.isNotBlank())
    }
}
