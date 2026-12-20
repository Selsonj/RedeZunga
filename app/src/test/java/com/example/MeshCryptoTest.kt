package com.example

import com.example.security.MeshCrypto
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MeshCryptoTest {

    @Test
    fun signAndVerifyDetectTampering() {
        val keyPair = MeshCrypto.generateKeyPair()
        val publicKey = MeshCrypto.publicKeyToBase64(keyPair.public)
        val signature = MeshCrypto.sign("mensagem", keyPair.private)
        assertTrue(MeshCrypto.verify("mensagem", signature, publicKey))
        assertFalse(MeshCrypto.verify("mensagem adulterada", signature, publicKey))
    }

    @Test
    fun encryptAndDecryptBetweenTwoIdentities() {
        val alice = MeshCrypto.generateKeyPair()
        val bob = MeshCrypto.generateKeyPair()
        val bobPublic = MeshCrypto.publicKeyToBase64(bob.public)
        val bobPrivate = MeshCrypto.privateKeyFromBase64(MeshCrypto.privateKeyToBase64(bob.private))
        assertNotEquals(bob, bobPrivate)

        val first = MeshCrypto.encrypt("olá bob", bobPublic)
        val second = MeshCrypto.encrypt("olá bob", bobPublic)
        assertNotEquals(first.ciphertextBase64, second.ciphertextBase64)

        val decrypted = MeshCrypto.decrypt(first, bobPrivate, bobPublic)
        org.junit.Assert.assertEquals("olá bob", decrypted)

        // Alice's key cannot decrypt Bob's message.
        try {
            MeshCrypto.decrypt(first, alice.private, MeshCrypto.publicKeyToBase64(alice.public))
            fail("A chave errada não deveria decifrar a mensagem")
        } catch (expected: Exception) {
        }
    }

    @Test
    fun tamperedCiphertextOrNonceIsRejected() {
        val bob = MeshCrypto.generateKeyPair()
        val bobPublic = MeshCrypto.publicKeyToBase64(bob.public)
        val payload = MeshCrypto.encrypt("segredo", bobPublic)
        val tampered = payload.copy(ciphertextBase64 = payload.ciphertextBase64.dropLast(4) + "AAAA")
        try {
            MeshCrypto.decrypt(tampered, bob.private, bobPublic)
            fail("Ciphertext adulterado deveria ser rejeitado")
        } catch (expected: Exception) {
        }
    }

    @Test
    fun fingerprintIsStableAndUnique() {
        val a = MeshCrypto.generateKeyPair()
        val b = MeshCrypto.generateKeyPair()
        val aPub = MeshCrypto.publicKeyToBase64(a.public)
        val bPub = MeshCrypto.publicKeyToBase64(b.public)
        org.junit.Assert.assertEquals(MeshCrypto.fingerprint(aPub), MeshCrypto.fingerprint(aPub))
        assertNotEquals(MeshCrypto.fingerprint(aPub), MeshCrypto.fingerprint(bPub))
        assertTrue(MeshCrypto.fingerprint(aPub).matches(Regex("([0-9A-F]{2}:){31}[0-9A-F]{2}")))
    }
}
