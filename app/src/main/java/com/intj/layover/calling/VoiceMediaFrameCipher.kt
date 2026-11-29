package com.intj.layover.calling

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure Kotlin AES-256-GCM frame-level AEAD cipher using the per-call directional keys derived by
 * [VoiceCallE2eeHandshake]. Mirrors WebRTC's native `FrameCryptor` (`AES_GCM`) frame protection
 * semantics and enables deterministic JVM round-trip, tamper, and directional-key testing.
 *
 * Wire format:
 * `[1 byte version = 0x01][4 byte salt prefix][8 byte big-endian frame counter][ciphertext + 16 byte GCM tag]`
 */
object VoiceMediaFrameCipher {
    const val FRAME_FORMAT_VERSION: Byte = 0x01
    const val KEY_SIZE_BYTES = 32
    const val IV_PREFIX_BYTES = 4
    const val FRAME_COUNTER_BYTES = 8
    const val IV_SIZE_BYTES = IV_PREFIX_BYTES + FRAME_COUNTER_BYTES
    const val GCM_TAG_BITS = 128
    const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
    private const val HEADER_SIZE_BYTES = 1 + IV_SIZE_BYTES

    private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
    private val secureRandom = SecureRandom()

    fun encryptFrame(
        key: ByteArray,
        frameCounter: Long,
        plaintextFrame: ByteArray,
        associatedData: ByteArray = ByteArray(0),
        ivPrefix: ByteArray? = null
    ): ByteArray {
        require(key.size == KEY_SIZE_BYTES) { "Frame key must be $KEY_SIZE_BYTES bytes (AES-256)" }
        require(frameCounter >= 0L) { "frameCounter must be non-negative" }

        val prefix = if (ivPrefix != null) {
            require(ivPrefix.size == IV_PREFIX_BYTES) { "ivPrefix must be $IV_PREFIX_BYTES bytes" }
            ivPrefix
        } else {
            ByteArray(IV_PREFIX_BYTES).also { secureRandom.nextBytes(it) }
        }

        val iv = ByteBuffer.allocate(IV_SIZE_BYTES)
            .put(prefix)
            .putLong(frameCounter)
            .array()

        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        if (associatedData.isNotEmpty()) {
            cipher.updateAAD(associatedData)
        }
        val ciphertextWithTag = cipher.doFinal(plaintextFrame)

        return ByteBuffer.allocate(HEADER_SIZE_BYTES + ciphertextWithTag.size)
            .put(FRAME_FORMAT_VERSION)
            .put(iv)
            .put(ciphertextWithTag)
            .array()
    }

    @Throws(GeneralSecurityException::class)
    fun decryptFrame(
        key: ByteArray,
        encryptedFrame: ByteArray,
        associatedData: ByteArray = ByteArray(0)
    ): ByteArray {
        require(key.size == KEY_SIZE_BYTES) { "Frame key must be $KEY_SIZE_BYTES bytes (AES-256)" }
        if (encryptedFrame.size < HEADER_SIZE_BYTES + GCM_TAG_BYTES) {
            throw GeneralSecurityException("Encrypted frame is truncated (${encryptedFrame.size} bytes)")
        }
        if (encryptedFrame[0] != FRAME_FORMAT_VERSION) {
            throw GeneralSecurityException("Unsupported encrypted frame version: ${encryptedFrame[0]}")
        }

        val iv = encryptedFrame.copyOfRange(1, HEADER_SIZE_BYTES)
        val ciphertextLen = encryptedFrame.size - HEADER_SIZE_BYTES

        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        if (associatedData.isNotEmpty()) {
            cipher.updateAAD(associatedData)
        }
        return cipher.doFinal(encryptedFrame, HEADER_SIZE_BYTES, ciphertextLen)
    }
}
