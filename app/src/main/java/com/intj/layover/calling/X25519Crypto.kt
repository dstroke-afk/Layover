package com.intj.layover.calling

import java.math.BigInteger
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Ephemeral X25519 key pair (raw 32-byte RFC 7748 private scalar and 32-byte u-coordinate public key).
 */
class X25519KeyPair(
    val privateKey: ByteArray,
    val publicKey: ByteArray
) {
    init {
        require(privateKey.size == X25519Crypto.KEY_SIZE_BYTES) {
            "X25519 private key must be ${X25519Crypto.KEY_SIZE_BYTES} bytes"
        }
        require(publicKey.size == X25519Crypto.KEY_SIZE_BYTES) {
            "X25519 public key must be ${X25519Crypto.KEY_SIZE_BYTES} bytes"
        }
    }

    fun zeroizePrivateKey() {
        privateKey.fill(0)
    }

    override fun toString(): String = "X25519KeyPair(publicKeyLen=${publicKey.size}, privateKey=<redacted>)"
}

/**
 * Pure Kotlin RFC 7748 X25519 Diffie-Hellman implementation compatible across Android API 31+
 * and standard JVM unit tests without requiring Android 13 (API 33) JCA X25519 support.
 */
object X25519Crypto {
    const val KEY_SIZE_BYTES = 32

    // Field prime p = 2^255 - 19
    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val P_MINUS_2: BigInteger = P.subtract(BigInteger.TWO)
    private val A24: BigInteger = BigInteger.valueOf(121665)

    // RFC 7748 basepoint u = 9 (little-endian 32 bytes)
    private val BASEPOINT: ByteArray = ByteArray(KEY_SIZE_BYTES).apply { this[0] = 9 }

    fun generateKeyPair(random: SecureRandom = SecureRandom()): X25519KeyPair {
        val rawPrivate = ByteArray(KEY_SIZE_BYTES)
        random.nextBytes(rawPrivate)
        val clampedPrivate = clampScalar(rawPrivate)
        val publicKey = scalarMult(clampedPrivate, BASEPOINT)
        return X25519KeyPair(privateKey = clampedPrivate, publicKey = publicKey)
    }

    fun publicKeyFromPrivate(privateKey: ByteArray): ByteArray {
        require(privateKey.size == KEY_SIZE_BYTES) {
            "X25519 private key must be $KEY_SIZE_BYTES bytes"
        }
        return scalarMult(privateKey, BASEPOINT)
    }

    /**
     * Computes the 32-byte RFC 7748 X25519 shared secret and rejects low-order peer points
     * that yield the all-zero output (RFC 7748 Section 6.1).
     */
    fun computeSharedSecret(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
        require(privateKey.size == KEY_SIZE_BYTES) {
            "X25519 private key must be $KEY_SIZE_BYTES bytes"
        }
        require(peerPublicKey.size == KEY_SIZE_BYTES) {
            "X25519 peer public key must be $KEY_SIZE_BYTES bytes"
        }
        val secret = scalarMult(privateKey, peerPublicKey)
        if (isAllZero(secret)) {
            throw IllegalArgumentException("X25519 produced an invalid low-order all-zero shared secret")
        }
        return secret
    }

    /**
     * RFC 7748 Section 5 scalar multiplication `X25519(k, u)`.
     */
    internal fun scalarMult(scalarBytes: ByteArray, uBytes: ByteArray): ByteArray {
        require(scalarBytes.size == KEY_SIZE_BYTES) { "Scalar must be $KEY_SIZE_BYTES bytes" }
        require(uBytes.size == KEY_SIZE_BYTES) { "u-coordinate must be $KEY_SIZE_BYTES bytes" }

        val k = decodeScalar25519(scalarBytes)
        val x1 = decodeUCoordinate(uBytes)

        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swap = 0

        for (t in 254 downTo 0) {
            val kt = if (k.testBit(t)) 1 else 0
            swap = swap xor kt
            if (swap != 0) {
                val tmpX = x2
                x2 = x3
                x3 = tmpX
                val tmpZ = z2
                z2 = z3
                z3 = tmpZ
            }
            swap = kt

            val a = modP(x2.add(z2))
            val aa = modP(a.multiply(a))
            val b = modP(x2.subtract(z2))
            val bb = modP(b.multiply(b))
            val e = modP(aa.subtract(bb))
            val c = modP(x3.add(z3))
            val d = modP(x3.subtract(z3))
            val da = modP(d.multiply(a))
            val cb = modP(c.multiply(b))

            val daPlusCb = modP(da.add(cb))
            val daMinusCb = modP(da.subtract(cb))

            x3 = modP(daPlusCb.multiply(daPlusCb))
            z3 = modP(x1.multiply(modP(daMinusCb.multiply(daMinusCb))))
            x2 = modP(aa.multiply(bb))
            z2 = modP(e.multiply(modP(aa.add(modP(A24.multiply(e))))))
        }

        if (swap != 0) {
            x2 = x3
            z2 = z3
        }

        val result = modP(x2.multiply(z2.modPow(P_MINUS_2, P)))
        return encodeUCoordinate(result)
    }

    fun clampScalar(raw: ByteArray): ByteArray {
        require(raw.size == KEY_SIZE_BYTES) { "Scalar must be $KEY_SIZE_BYTES bytes" }
        val clamped = raw.copyOf()
        clamped[0] = (clamped[0].toInt() and 248).toByte()
        clamped[31] = (clamped[31].toInt() and 127).toByte()
        clamped[31] = (clamped[31].toInt() or 64).toByte()
        return clamped
    }

    private fun decodeScalar25519(raw: ByteArray): BigInteger {
        val clamped = clampScalar(raw)
        return littleEndianToBigInteger(clamped)
    }

    private fun decodeUCoordinate(uBytes: ByteArray): BigInteger {
        val masked = uBytes.copyOf()
        // RFC 7748 Section 5: mask the most significant bit in the final byte.
        masked[31] = (masked[31].toInt() and 0x7F).toByte()
        return littleEndianToBigInteger(masked).mod(P)
    }

    private fun encodeUCoordinate(value: BigInteger): ByteArray {
        val reduced = modP(value)
        val bigEndian = reduced.toByteArray()
        val out = ByteArray(KEY_SIZE_BYTES)
        var outIndex = 0
        for (i in bigEndian.lastIndex downTo 0) {
            if (outIndex >= KEY_SIZE_BYTES) break
            out[outIndex++] = bigEndian[i]
        }
        return out
    }

    private fun littleEndianToBigInteger(bytes: ByteArray): BigInteger {
        val bigEndian = ByteArray(bytes.size)
        for (i in bytes.indices) {
            bigEndian[bytes.lastIndex - i] = bytes[i]
        }
        return BigInteger(1, bigEndian)
    }

    private fun modP(value: BigInteger): BigInteger {
        val r = value.mod(P)
        return if (r.signum() < 0) r.add(P) else r
    }

    fun isAllZero(bytes: ByteArray): Boolean {
        var acc = 0
        for (b in bytes) {
            acc = acc or (b.toInt() and 0xFF)
        }
        return acc == 0
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or ((a[i].toInt() and 0xFF) xor (b[i].toInt() and 0xFF))
        }
        return diff == 0
    }
}

/**
 * RFC 5869 HKDF-SHA256 implementation for deriving per-call directional media encryption keys
 * and verification codes from the X25519 shared secret + authenticated call transcript.
 */
object HkdfSha256 {
    private const val HMAC_ALG = "HmacSHA256"
    private const val HASH_LEN = 32

    fun extract(salt: ByteArray, ikm: ByteArray): ByteArray {
        val effectiveSalt = if (salt.isEmpty()) ByteArray(HASH_LEN) else salt
        return hmacSha256(effectiveSalt, ikm)
    }

    fun expand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length > 0 && length <= 255 * HASH_LEN) {
            "Invalid HKDF-SHA256 output length: $length"
        }
        val n = (length + HASH_LEN - 1) / HASH_LEN
        val okm = ByteArray(length)
        var previousBlock = ByteArray(0)
        var offset = 0

        for (counter in 1..n) {
            val mac = Mac.getInstance(HMAC_ALG)
            mac.init(SecretKeySpec(prk, HMAC_ALG))
            if (previousBlock.isNotEmpty()) {
                mac.update(previousBlock)
            }
            if (info.isNotEmpty()) {
                mac.update(info)
            }
            mac.update(counter.toByte())
            previousBlock = mac.doFinal()

            val copyLen = minOf(HASH_LEN, length - offset)
            System.arraycopy(previousBlock, 0, okm, offset, copyLen)
            offset += copyLen
        }
        return okm
    }

    fun deriveKey(
        salt: ByteArray,
        ikm: ByteArray,
        info: ByteArray,
        length: Int
    ): ByteArray {
        val prk = extract(salt, ikm)
        return expand(prk, info, length)
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance(HMAC_ALG)
        mac.init(SecretKeySpec(key, HMAC_ALG))
        return mac.doFinal(data)
    }
}
