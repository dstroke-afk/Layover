package com.intj.layover.calling

import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class OnlineEncryptedCiphertext(
    val ephemeralPublicKeyBase64: String,
    val ivBase64: String,
    val ciphertextBase64: String
)

data class OnlineChatPlaintextPayload(
    val text: String,
    val timestampMillis: Long,
    val replyToText: String? = null,
    val senderDeviceId: String? = null,
    val senderDisplayName: String? = null
)

data class OnlinePhotoRelayPayload(
    val transferId: String,
    val keyB64: String,
    val ivB64: String,
    val messageId: String,
    val sizeBytes: Long,
    val mimeType: String = "image/jpeg",
    val fileName: String? = null,
    val timestampMillis: Long = System.currentTimeMillis(),
    val senderDeviceId: String? = null,
    val senderDisplayName: String? = null
)

data class EncryptedRelayPhotoBlob(
    val keyBytes: ByteArray,
    val ivBytes: ByteArray,
    val ciphertext: ByteArray
) {
    val keyB64: String
        get() = Base64.getEncoder().encodeToString(keyBytes)

    val ivB64: String
        get() = Base64.getEncoder().encodeToString(ivBytes)
}

/**
 * End-to-end encryption for online Wi-Fi / Mobile Data fallback chat frames relayed through
 * `SignalingWS` using ephemeral EC P-256 ECDH + SHA-256 key derivation + AES-256-GCM.
 *
 * The signaling server only ever observes opaque ciphertext and routing metadata (`to`/`from`).
 */
object OnlineChatCrypto {
    private const val DOMAIN_PREFIX = "layover-online-chat-v1"
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128

    private val secureRandom = SecureRandom()

    fun encryptPayload(
        kind: String,
        senderOnlineKey: String,
        receiverOnlineKey: String,
        msgId: String,
        peerIdentityPublicKeyBase64: String,
        plaintext: String
    ): OnlineEncryptedCiphertext? {
        val normSender = senderOnlineKey.trim().lowercase(Locale.ROOT)
        val normReceiver = receiverOnlineKey.trim().lowercase(Locale.ROOT)
        val cleanKind = kind.trim().uppercase(Locale.ROOT)
        val cleanMsgId = msgId.trim()
        if (normSender.isEmpty() || normReceiver.isEmpty() || cleanKind.isEmpty() || cleanMsgId.isEmpty()) {
            return null
        }

        val (_, peerPubKey) = VoiceCallE2eeHandshake.decodeEcP256PublicKey(peerIdentityPublicKeyBase64)
            ?: return null

        return runCatching {
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec("secp256r1"))
            val ephemeralPair = kpg.generateKeyPair()

            val ka = KeyAgreement.getInstance("ECDH")
            ka.init(ephemeralPair.private)
            ka.doPhase(peerPubKey, true)
            val sharedSecret = ka.generateSecret()

            val aesKey = deriveAesKey(
                sharedSecret = sharedSecret,
                kind = cleanKind,
                senderOnlineKey = normSender,
                receiverOnlineKey = normReceiver,
                msgId = cleanMsgId
            )

            val iv = ByteArray(GCM_IV_BYTES).also { secureRandom.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(buildAad(cleanKind, normSender, normReceiver, cleanMsgId))
            val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))

            val encoder = Base64.getEncoder()
            OnlineEncryptedCiphertext(
                ephemeralPublicKeyBase64 = encoder.encodeToString(ephemeralPair.public.encoded),
                ivBase64 = encoder.encodeToString(iv),
                ciphertextBase64 = encoder.encodeToString(ciphertext)
            )
        }.getOrNull()
    }

    fun decryptPayload(
        kind: String,
        senderOnlineKey: String,
        receiverOnlineKey: String,
        msgId: String,
        localPrivateKeyBase64: String,
        ephemeralPublicKeyBase64: String,
        ivBase64: String,
        ciphertextBase64: String
    ): String? {
        val normSender = senderOnlineKey.trim().lowercase(Locale.ROOT)
        val normReceiver = receiverOnlineKey.trim().lowercase(Locale.ROOT)
        val cleanKind = kind.trim().uppercase(Locale.ROOT)
        val cleanMsgId = msgId.trim()
        if (normSender.isEmpty() || normReceiver.isEmpty() || cleanKind.isEmpty() || cleanMsgId.isEmpty()) {
            return null
        }

        val (_, ephemeralPubKey) = VoiceCallE2eeHandshake.decodeEcP256PublicKey(ephemeralPublicKeyBase64)
            ?: return null

        return runCatching {
            val decoder = Base64.getDecoder()
            val privBytes = decoder.decode(localPrivateKeyBase64.trim())
            val privateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(privBytes))

            val ka = KeyAgreement.getInstance("ECDH")
            ka.init(privateKey)
            ka.doPhase(ephemeralPubKey, true)
            val sharedSecret = ka.generateSecret()

            val aesKey = deriveAesKey(
                sharedSecret = sharedSecret,
                kind = cleanKind,
                senderOnlineKey = normSender,
                receiverOnlineKey = normReceiver,
                msgId = cleanMsgId
            )

            val iv = decoder.decode(ivBase64.trim())
            val ciphertext = decoder.decode(ciphertextBase64.trim())
            if (iv.size != GCM_IV_BYTES || ciphertext.isEmpty()) return null

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(buildAad(cleanKind, normSender, normReceiver, cleanMsgId))
            val plaintextBytes = cipher.doFinal(ciphertext)
            String(plaintextBytes, Charsets.UTF_8)
        }.getOrNull()
    }

    fun encodeChatPlaintextJson(payload: OnlineChatPlaintextPayload): String {
        return JSONObject().apply {
            put("text", payload.text)
            put("ts", payload.timestampMillis)
            if (!payload.replyToText.isNullOrBlank()) {
                put("replyTo", payload.replyToText)
            }
            if (!payload.senderDeviceId.isNullOrBlank()) {
                put("senderId", payload.senderDeviceId)
            }
            if (!payload.senderDisplayName.isNullOrBlank()) {
                put("senderName", payload.senderDisplayName)
            }
        }.toString()
    }

    fun decodeChatPlaintextJson(rawJson: String): OnlineChatPlaintextPayload? {
        return runCatching {
            val obj = JSONObject(rawJson)
            if (!obj.has("text")) return null
            val text = obj.getString("text")
            val ts = obj.optLong("ts", System.currentTimeMillis())
            val replyTo = obj.optString("replyTo", "").trim().takeIf { it.isNotEmpty() }
            val senderId = obj.optString("senderId", "").trim().takeIf { it.isNotEmpty() }
            val senderName = obj.optString("senderName", "").trim().takeIf { it.isNotEmpty() }
            OnlineChatPlaintextPayload(
                text = text,
                timestampMillis = if (ts > 0L) ts else System.currentTimeMillis(),
                replyToText = replyTo,
                senderDeviceId = senderId,
                senderDisplayName = senderName
            )
        }.getOrNull()
    }

    fun encodeAckMsgIdsJson(msgIds: List<String>): String {
        val arr = JSONArray()
        msgIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { arr.put(it) }
        return JSONObject().apply {
            put("msgIds", arr)
        }.toString()
    }

    fun decodeAckMsgIdsJson(rawJson: String): List<String> {
        return runCatching {
            val obj = JSONObject(rawJson)
            val arr = obj.optJSONArray("msgIds") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val id = arr.optString(i, "").trim()
                    if (id.isNotEmpty()) add(id)
                }
            }.distinct()
        }.getOrDefault(emptyList())
    }

    fun encodePhotoRelayPlaintextJson(payload: OnlinePhotoRelayPayload): String {
        return JSONObject().apply {
            put("transferId", payload.transferId.trim())
            put("keyB64", payload.keyB64.trim())
            put("ivB64", payload.ivB64.trim())
            put("messageId", payload.messageId.trim())
            put("sizeBytes", payload.sizeBytes.coerceAtLeast(0L))
            put("mimeType", payload.mimeType.ifBlank { "image/jpeg" })
            put("ts", payload.timestampMillis)
            if (!payload.fileName.isNullOrBlank()) {
                put("fileName", payload.fileName.trim())
            }
            if (!payload.senderDeviceId.isNullOrBlank()) {
                put("senderId", payload.senderDeviceId.trim())
            }
            if (!payload.senderDisplayName.isNullOrBlank()) {
                put("senderName", payload.senderDisplayName.trim())
            }
        }.toString()
    }

    fun decodePhotoRelayPlaintextJson(rawJson: String): OnlinePhotoRelayPayload? {
        return runCatching {
            val obj = JSONObject(rawJson)
            val transferId = obj.optString("transferId", "").trim()
            val keyB64 = obj.optString("keyB64", "").trim()
            val ivB64 = obj.optString("ivB64", "").trim()
            val messageId = obj.optString("messageId", "").trim()
            if (transferId.isEmpty() || keyB64.isEmpty() || ivB64.isEmpty() || messageId.isEmpty()) {
                return null
            }
            val sizeBytes = obj.optLong("sizeBytes", 0L).coerceAtLeast(0L)
            val mimeType = obj.optString("mimeType", "").trim().ifEmpty { "image/jpeg" }
            val fileName = obj.optString("fileName", "").trim().takeIf { it.isNotEmpty() }
            val ts = obj.optLong("ts", System.currentTimeMillis())
            val senderId = obj.optString("senderId", "").trim().takeIf { it.isNotEmpty() }
            val senderName = obj.optString("senderName", "").trim().takeIf { it.isNotEmpty() }
            OnlinePhotoRelayPayload(
                transferId = transferId,
                keyB64 = keyB64,
                ivB64 = ivB64,
                messageId = messageId,
                sizeBytes = sizeBytes,
                mimeType = mimeType,
                fileName = fileName,
                timestampMillis = if (ts > 0L) ts else System.currentTimeMillis(),
                senderDeviceId = senderId,
                senderDisplayName = senderName
            )
        }.getOrNull()
    }

    /**
     * Encrypts photo bytes with a fresh random 256-bit AES key and 12-byte random IV using
     * AES-256-GCM (128-bit auth tag) for opaque relay upload to `/api/media/relay/:transferId`.
     */
    fun encryptRelayPhotoBytes(plainBytes: ByteArray): EncryptedRelayPhotoBlob {
        require(plainBytes.isNotEmpty()) { "Relay photo bytes must not be empty" }
        val keyBytes = ByteArray(32).also { secureRandom.nextBytes(it) }
        val ivBytes = ByteArray(GCM_IV_BYTES).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, ivBytes))
        val ciphertext = cipher.doFinal(plainBytes)
        return EncryptedRelayPhotoBlob(
            keyBytes = keyBytes,
            ivBytes = ivBytes,
            ciphertext = ciphertext
        )
    }

    /**
     * Decrypts an AES-256-GCM encrypted photo blob downloaded from `/api/media/relay/:transferId`.
     */
    fun decryptRelayPhotoBytes(
        ciphertext: ByteArray,
        keyB64: String,
        ivB64: String
    ): ByteArray {
        val decoder = Base64.getDecoder()
        val keyBytes = decoder.decode(keyB64.trim())
        val ivBytes = decoder.decode(ivB64.trim())
        require(keyBytes.size == 32) { "Relay photo AES key must be 32 bytes" }
        require(ivBytes.size == GCM_IV_BYTES) { "Relay photo AES-GCM IV must be $GCM_IV_BYTES bytes" }
        require(ciphertext.size >= 16) { "Relay photo ciphertext is too short" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, ivBytes))
        return cipher.doFinal(ciphertext)
    }

    private fun deriveAesKey(
        sharedSecret: ByteArray,
        kind: String,
        senderOnlineKey: String,
        receiverOnlineKey: String,
        msgId: String
    ): SecretKeySpec {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(DOMAIN_PREFIX.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(kind.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(senderOnlineKey.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(receiverOnlineKey.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(msgId.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(sharedSecret)
        return SecretKeySpec(digest.digest(), "AES")
    }

    private fun buildAad(
        kind: String,
        senderOnlineKey: String,
        receiverOnlineKey: String,
        msgId: String
    ): ByteArray {
        return "$DOMAIN_PREFIX|$kind|$senderOnlineKey|$receiverOnlineKey|$msgId".toByteArray(Charsets.UTF_8)
    }
}
