package com.example.security

import android.util.Base64
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * v1 message cryptography: EC P-256 identity, per-message ephemeral ECDH,
 * HKDF-SHA256 key derivation and AES-256-GCM authenticated encryption.
 *
 * This replaces the old RSA + AES-CBC scheme. It is intentionally small and
 * covered by unit tests (valid decrypt, tampered ciphertext, wrong key).
 */
object MeshCrypto {
    private const val CURVE = "secp256r1"
    private const val GCM_TAG_BITS = 128
    private const val AES_KEY_BYTES = 32
    private const val IV_BYTES = 12
    private const val HKDF_INFO = "ZungaMesh-v1-msg"

    data class EncryptedPayload(
        val ciphertextBase64: String,
        val nonceBase64: String,
        val ephemeralPublicKeyBase64: String
    )

    fun generateKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec(CURVE), SecureRandom())
        }.genKeyPair()

    fun publicKeyToBase64(publicKey: PublicKey): String =
        Base64.encodeToString(publicKey.encoded, Base64.NO_WRAP)

    fun privateKeyToBase64(privateKey: PrivateKey): String =
        Base64.encodeToString(privateKey.encoded, Base64.NO_WRAP)

    fun publicKeyFromBase64(value: String): PublicKey =
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.decode(value, Base64.NO_WRAP)))

    fun privateKeyFromBase64(value: String): PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(Base64.decode(value, Base64.NO_WRAP)))

    fun fingerprint(publicKeyBase64: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(Base64.decode(publicKeyBase64, Base64.NO_WRAP))
        return digest.joinToString(":") { value -> "%02X".format(value.toInt() and 0xFF) }
    }

    fun sign(data: String, privateKey: PrivateKey): String {
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(privateKey)
        signature.update(data.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(signature.sign(), Base64.NO_WRAP)
    }

    fun verify(data: String, signatureBase64: String, publicKeyBase64: String): Boolean = try {
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initVerify(publicKeyFromBase64(publicKeyBase64))
        signature.update(data.toByteArray(Charsets.UTF_8))
        signature.verify(Base64.decode(signatureBase64, Base64.NO_WRAP))
    } catch (e: Exception) {
        false
    }

    fun encrypt(plaintext: String, recipientPublicKeyBase64: String): EncryptedPayload {
        val recipientPublicKey = publicKeyFromBase64(recipientPublicKeyBase64)
        val ephemeral = generateKeyPair()
        val shared = ecdh(ephemeral.private, recipientPublicKey)
        val key = deriveKey(shared, ephemeral.public.encoded, recipientPublicKey.encoded)
        val nonce = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return EncryptedPayload(
            ciphertextBase64 = Base64.encodeToString(ciphertext, Base64.NO_WRAP),
            nonceBase64 = Base64.encodeToString(nonce, Base64.NO_WRAP),
            ephemeralPublicKeyBase64 = publicKeyToBase64(ephemeral.public)
        )
    }

    fun decrypt(payload: EncryptedPayload, privateKey: PrivateKey, myPublicKeyBase64: String): String {
        val myPublicKey = publicKeyFromBase64(myPublicKeyBase64)
        val ephemeralPublicKey = publicKeyFromBase64(payload.ephemeralPublicKeyBase64)
        val shared = ecdh(privateKey, ephemeralPublicKey)
        val key = deriveKey(shared, ephemeralPublicKey.encoded, myPublicKey.encoded)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, Base64.decode(payload.nonceBase64, Base64.NO_WRAP))
        )
        val plaintext = cipher.doFinal(Base64.decode(payload.ciphertextBase64, Base64.NO_WRAP))
        return String(plaintext, Charsets.UTF_8)
    }

    private fun ecdh(privateKey: PrivateKey, publicKey: PublicKey): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(publicKey, true)
        return agreement.generateSecret()
    }

    private fun deriveKey(
        sharedSecret: ByteArray,
        ephemeralPublicBytes: ByteArray,
        recipientPublicBytes: ByteArray
    ): ByteArray {
        // HKDF-SHA256: salt = ephemeralPub || recipientPub, info = protocol label.
        val salt = ephemeralPublicBytes + recipientPublicBytes
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(sharedSecret)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(HKDF_INFO.toByteArray(Charsets.UTF_8))
        mac.update(0x01)
        return mac.doFinal().copyOf(AES_KEY_BYTES)
    }
}
