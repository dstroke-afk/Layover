package com.intj.layover.backup

import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure client-side end-to-end encryption helper for Layover chat & media backups.
 *
 * Uses PBKDF2WithHmacSHA256 (100,000 iterations) to derive a 256-bit AES key from the user's
 * password + 16-byte random salt, and AES-256-GCM (12-byte random IV, 128-bit auth tag) for
 * authenticated encryption of both chat backup JSON snapshots and binary media blobs.
 */
object BackupCrypto {
    const val SALT_LENGTH_BYTES = 16
    const val IV_LENGTH_BYTES = 12
    const val KEY_LENGTH_BITS = 256
    const val KEY_LENGTH_BYTES = KEY_LENGTH_BITS / 8
    const val GCM_TAG_LENGTH_BITS = 128
    const val GCM_TAG_LENGTH_BYTES = GCM_TAG_LENGTH_BITS / 8
    const val PBKDF2_ITERATIONS = 100_000

    private const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val AES_ALGORITHM = "AES"
    private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"

    private val secureRandom = SecureRandom()

    /**
     * Generates a cryptographically strong 16-byte random salt for PBKDF2 key derivation.
     */
    fun generateSalt(): ByteArray {
        val salt = ByteArray(SALT_LENGTH_BYTES)
        secureRandom.nextBytes(salt)
        return salt
    }

    /**
     * Generates a cryptographically strong random 256-bit (32-byte) AES key for passwordless
     * end-to-end encrypted chat & media backups.
     */
    fun generateRandomKeyBytes(): ByteArray {
        val key = ByteArray(KEY_LENGTH_BYTES)
        secureRandom.nextBytes(key)
        return key
    }

    /**
     * Derives a 256-bit (32-byte) AES key from [password] and [salt] using
     * PBKDF2WithHmacSHA256 with 100,000 iterations.
     */
    fun deriveKey(password: String, salt: ByteArray): ByteArray {
        require(password.isNotEmpty()) { "Backup password must not be empty" }
        require(salt.isNotEmpty()) { "Backup salt must not be empty" }

        val spec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_LENGTH_BITS)
        return try {
            val factory = SecretKeyFactory.getInstance(PBKDF2_ALGORITHM)
            factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    /**
     * Encrypts [plainBytes] using AES-256-GCM with a fresh 12-byte random IV and 128-bit auth tag.
     *
     * @return Pair of `(iv, ciphertext)` where `iv` is 12 bytes and `ciphertext` includes the 16-byte GCM tag.
     */
    fun encrypt(plainBytes: ByteArray, keyBytes: ByteArray): Pair<ByteArray, ByteArray> {
        require(keyBytes.size == KEY_LENGTH_BYTES) {
            "AES-256 key must be $KEY_LENGTH_BYTES bytes (got ${keyBytes.size})"
        }
        val iv = ByteArray(IV_LENGTH_BYTES)
        secureRandom.nextBytes(iv)

        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        val secretKey = SecretKeySpec(keyBytes, AES_ALGORITHM)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
        val ciphertext = cipher.doFinal(plainBytes)
        return iv to ciphertext
    }

    /**
     * Decrypts [ciphertext] using AES-256-GCM with [iv] and [keyBytes].
     *
     * Throws [GeneralSecurityException] (specifically `AEADBadTagException`) on wrong key or tampered data.
     */
    @Throws(GeneralSecurityException::class)
    fun decrypt(ciphertext: ByteArray, iv: ByteArray, keyBytes: ByteArray): ByteArray {
        require(keyBytes.size == KEY_LENGTH_BYTES) {
            "AES-256 key must be $KEY_LENGTH_BYTES bytes (got ${keyBytes.size})"
        }
        require(iv.size == IV_LENGTH_BYTES) {
            "AES-GCM IV must be $IV_LENGTH_BYTES bytes (got ${iv.size})"
        }
        require(ciphertext.size >= GCM_TAG_LENGTH_BYTES) {
            "AES-GCM ciphertext is too short (${ciphertext.size} bytes)"
        }

        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        val secretKey = SecretKeySpec(keyBytes, AES_ALGORITHM)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    /**
     * Encrypts a binary media payload and prepends the 12-byte IV to the ciphertext:
     * `blob = iv (12 bytes) || ciphertext (plainBytes.size + 16-byte GCM tag)`.
     */
    fun encryptMediaBlob(plainBytes: ByteArray, keyBytes: ByteArray): ByteArray {
        val (iv, ciphertext) = encrypt(plainBytes, keyBytes)
        val blob = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, blob, 0, iv.size)
        System.arraycopy(ciphertext, 0, blob, iv.size, ciphertext.size)
        return blob
    }

    /**
     * Decrypts a binary media blob produced by [encryptMediaBlob], extracting the leading 12-byte IV.
     *
     * Throws [GeneralSecurityException] or [IllegalArgumentException] on wrong key, truncated blob, or tampered data.
     */
    @Throws(GeneralSecurityException::class)
    fun decryptMediaBlob(blob: ByteArray, keyBytes: ByteArray): ByteArray {
        require(blob.size >= IV_LENGTH_BYTES + GCM_TAG_LENGTH_BYTES) {
            "Encrypted media blob is too short (${blob.size} bytes)"
        }
        val iv = blob.copyOfRange(0, IV_LENGTH_BYTES)
        val ciphertext = blob.copyOfRange(IV_LENGTH_BYTES, blob.size)
        return decrypt(ciphertext = ciphertext, iv = iv, keyBytes = keyBytes)
    }
}
