package com.krane.app

import android.util.Base64
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/*
 * End-to-end encryption for files that fall back to the relay.
 *
 * Both phones generate an ephemeral P-256 key pair for each transfer, swap
 * public keys in the file-offer / file-accept messages, and derive the same
 * AES-256-GCM key with ECDH + HKDF-SHA256. The relay only ever sees the
 * encrypted chunks (IV + ciphertext + tag), never the file or the key.
 */
object TransferCrypto {

    private const val INFO = "krane-e2e-v1"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private val random = SecureRandom()

    fun newKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

    fun encodePublicKey(pair: KeyPair): String =
        Base64.encodeToString(pair.public.encoded, Base64.NO_WRAP)

    fun decodePublicKey(value: String): PublicKey =
        KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.decode(value, Base64.DEFAULT))
        )

    fun deriveKey(privateKey: PrivateKey, peerPublicKey: PublicKey, transferId: String): SecretKeySpec {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(peerPublicKey, true)
        val shared = agreement.generateSecret()

        val prk = hmac(INFO.toByteArray(Charsets.US_ASCII), shared)
        val okm = hmac(prk, transferId.toByteArray(Charsets.US_ASCII) + byteArrayOf(1))
        return SecretKeySpec(okm, "AES")
    }

    fun encrypt(key: SecretKeySpec, transferId: String, plaintext: ByteArray, length: Int): ByteArray {
        val iv = ByteArray(IV_BYTES)
        random.nextBytes(iv)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(transferId.toByteArray(Charsets.US_ASCII))

        val body = cipher.doFinal(plaintext, 0, length)
        val output = ByteArray(iv.size + body.size)
        System.arraycopy(iv, 0, output, 0, iv.size)
        System.arraycopy(body, 0, output, iv.size, body.size)
        return output
    }

    fun decrypt(key: SecretKeySpec, transferId: String, data: ByteArray): ByteArray {
        if (data.size <= IV_BYTES) throw IllegalArgumentException("Encrypted chunk is too short.")

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            key,
            GCMParameterSpec(TAG_BITS, data, 0, IV_BYTES)
        )
        cipher.updateAAD(transferId.toByteArray(Charsets.US_ASCII))
        return cipher.doFinal(data, IV_BYTES, data.size - IV_BYTES)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }
}
