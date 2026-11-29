package com.intj.layover.calling

import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale
import java.util.UUID

enum class VoiceCallRole {
    CALLER,
    CALLEE
}

/**
 * Signed key-exchange metadata attached to `CALL_INVITE` and `CALL_ANSWER` signaling frames.
 */
data class VoiceCallE2eePayload(
    val e2eeVersion: Int,
    val callId: String,
    val identityPublicKeyBase64: String,
    val ephemeralPublicKeyBase64: String,
    val keySignatureBase64: String
) {
    override fun toString(): String {
        return "VoiceCallE2eePayload(v=$e2eeVersion, callId=$callId, " +
            "idPubLen=${identityPublicKeyBase64.length}, ephPubLen=${ephemeralPublicKeyBase64.length}, " +
            "sigLen=${keySignatureBase64.length})"
    }
}

/**
 * Per-call directional AES-256 media frame encryption keys derived via ephemeral X25519 ECDH
 * + HKDF-SHA256 bound to the authenticated call transcript.
 */
class VoiceCallMediaKeys(
    val callId: String,
    val callerToCalleeKey: ByteArray,
    val calleeToCallerKey: ByteArray,
    val ratchetSalt: ByteArray,
    val safetyCode: String
) {
    init {
        require(callerToCalleeKey.size == 32) { "callerToCalleeKey must be 32 bytes" }
        require(calleeToCallerKey.size == 32) { "calleeToCallerKey must be 32 bytes" }
        require(ratchetSalt.size == 32) { "ratchetSalt must be 32 bytes" }
    }

    fun sendKeyFor(role: VoiceCallRole): ByteArray = when (role) {
        VoiceCallRole.CALLER -> callerToCalleeKey
        VoiceCallRole.CALLEE -> calleeToCallerKey
    }

    fun receiveKeyFor(role: VoiceCallRole): ByteArray = when (role) {
        VoiceCallRole.CALLER -> calleeToCallerKey
        VoiceCallRole.CALLEE -> callerToCalleeKey
    }

    fun zeroize() {
        callerToCalleeKey.fill(0)
        calleeToCallerKey.fill(0)
        ratchetSalt.fill(0)
    }

    override fun toString(): String {
        return "VoiceCallMediaKeys(callId=$callId, safetyCode=$safetyCode, keys=<redacted>)"
    }
}

class PendingOutgoingHandshake(
    val callId: String,
    val callerOnlineKey: String,
    val calleeOnlineKey: String,
    val callerIdentityPublicKeyBase64: String,
    val callerEphemeralKeyPair: X25519KeyPair,
    val pinnedCalleeIdentityPublicKeyBase64: String?
) {
    val callerEphemeralPublicKeyBase64: String =
        Base64.getEncoder().encodeToString(callerEphemeralKeyPair.publicKey)

    fun zeroize() {
        callerEphemeralKeyPair.zeroizePrivateKey()
    }
}

data class VerifiedIncomingInvite(
    val callId: String,
    val callerOnlineKey: String,
    val calleeOnlineKey: String,
    val callerIdentityPublicKeyBase64: String,
    val callerEphemeralPublicKey: ByteArray,
    val callerEphemeralPublicKeyBase64: String,
    val offerSdp: String
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as VerifiedIncomingInvite
        return callId == other.callId &&
            callerOnlineKey == other.callerOnlineKey &&
            calleeOnlineKey == other.calleeOnlineKey &&
            callerIdentityPublicKeyBase64 == other.callerIdentityPublicKeyBase64 &&
            callerEphemeralPublicKey.contentEquals(other.callerEphemeralPublicKey) &&
            callerEphemeralPublicKeyBase64 == other.callerEphemeralPublicKeyBase64 &&
            offerSdp == other.offerSdp
    }

    override fun hashCode(): Int {
        var result = callId.hashCode()
        result = 31 * result + callerOnlineKey.hashCode()
        result = 31 * result + calleeOnlineKey.hashCode()
        result = 31 * result + callerIdentityPublicKeyBase64.hashCode()
        result = 31 * result + callerEphemeralPublicKey.contentHashCode()
        result = 31 * result + callerEphemeralPublicKeyBase64.hashCode()
        result = 31 * result + offerSdp.hashCode()
        return result
    }
}

enum class HandshakeFailureReason {
    MISSING_E2EE_PAYLOAD,
    UNSUPPORTED_VERSION,
    MALFORMED_CALL_ID,
    INVALID_IDENTITY_KEY,
    IDENTITY_KEY_MISMATCH,
    INVALID_EPHEMERAL_KEY,
    MISSING_SDP_FINGERPRINT,
    INVALID_SIGNATURE,
    CALL_ID_MISMATCH,
    KEY_AGREEMENT_FAILED
}

sealed interface InviteVerifyResult {
    data class Verified(val invite: VerifiedIncomingInvite) : InviteVerifyResult
    data class Failed(
        val reason: HandshakeFailureReason,
        val userSafeMessage: String
    ) : InviteVerifyResult
}

sealed interface AnswerVerifyResult {
    data class Verified(
        val mediaKeys: VoiceCallMediaKeys,
        val remoteIdentityPublicKeyBase64: String
    ) : AnswerVerifyResult

    data class Failed(
        val reason: HandshakeFailureReason,
        val userSafeMessage: String
    ) : AnswerVerifyResult
}

data class SignedAnswerResult(
    val payload: VoiceCallE2eePayload,
    val mediaKeys: VoiceCallMediaKeys
)

/**
 * Authenticated per-call E2EE handshake for Layover online voice calls:
 * - Binds each peer's long-term EC P-256 `public_key` (registered with signaling & optionally
 *   pre-pinned over BLE `PROFILE_SYNC` or prior verified calls) to `CALL_INVITE` and `CALL_ANSWER`.
 * - Performs fresh ephemeral X25519 ECDH per call signed with `SHA256withECDSA`.
 * - Cryptographically binds the WebRTC SDP DTLS fingerprint(s) into both signed transcripts so
 *   neither identity keys, ephemeral keys, nor SDP fingerprints can be swapped mid-handshake.
 * - Derives directional AES-256 media keys (`callerToCalleeKey`, `calleeToCallerKey`) via HKDF-SHA256.
 */
object VoiceCallE2eeHandshake {
    const val E2EE_VERSION = 1
    private const val SIGNATURE_ALGORITHM = "SHA256withECDSA"
    private const val MAX_CALL_ID_LEN = 64
    private const val MIN_CALL_ID_LEN = 8
    private val CALL_ID_REGEX = Regex("^[A-Za-z0-9_-]{8,64}$")

    fun generateCallId(): String = "call_" + UUID.randomUUID().toString().replace("-", "")

    /**
     * Extracts and canonicalizes all `a=fingerprint:` lines from a WebRTC SDP offer/answer so
     * DTLS identity fingerprints are signed as part of the E2EE call transcript.
     */
    fun extractSdpFingerprints(sdp: String): String {
        return sdp.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("a=fingerprint:", ignoreCase = true) }
            .map { line ->
                val value = line.substringAfter(':').trim()
                    .replace(Regex("\\s+"), " ")
                    .lowercase(Locale.ROOT)
                "a=fingerprint:$value"
            }
            .filter { it.length > "a=fingerprint:".length }
            .distinct()
            .sorted()
            .joinToString(";")
    }

    /**
     * Validates and canonicalizes an X.509 SPKI Base64-encoded EC P-256 (`secp256r1`) public key.
     * Returns `(canonicalBase64, ECPublicKey)` or `null` if malformed/unsupported.
     */
    fun decodeEcP256PublicKey(base64: String?): Pair<String, ECPublicKey>? {
        val trimmed = base64?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return runCatching {
            val bytes = Base64.getDecoder().decode(trimmed)
            val keySpec = X509EncodedKeySpec(bytes)
            val publicKey: PublicKey = KeyFactory.getInstance("EC").generatePublic(keySpec)
            val ecKey = publicKey as? ECPublicKey ?: return null
            val fieldBits = ecKey.params?.curve?.field?.fieldSize ?: return null
            if (fieldBits != 256) return null
            val canonical = Base64.getEncoder().encodeToString(ecKey.encoded)
            canonical to ecKey
        }.getOrNull()
    }

    /**
     * Validates a Base64-encoded EC P-256 public key string for storage/pinning.
     */
    fun isValidIdentityPublicKey(base64: String?): Boolean = decodeEcP256PublicKey(base64) != null

    /**
     * Compares two Base64-encoded EC P-256 public keys by decoded SPKI bytes in constant time.
     */
    fun publicKeysMatch(firstBase64: String?, secondBase64: String?): Boolean {
        val first = decodeEcP256PublicKey(firstBase64)?.second?.encoded ?: return false
        val second = decodeEcP256PublicKey(secondBase64)?.second?.encoded ?: return false
        return X25519Crypto.constantTimeEquals(first, second)
    }

    /**
     * Signs a caller's `CALL_INVITE` payload with the caller's long-term EC P-256 private key.
     */
    fun signInvite(
        handshake: PendingOutgoingHandshake,
        localIdentityPrivateKeyBase64: String,
        offerSdp: String
    ): VoiceCallE2eePayload {
        val canonicalCallerIdPub = decodeEcP256PublicKey(handshake.callerIdentityPublicKeyBase64)?.first
            ?: throw IllegalArgumentException("Invalid local identity public key")
        val offerFingerprint = extractSdpFingerprints(offerSdp)
        require(offerFingerprint.isNotEmpty()) {
            "Outgoing SDP offer is missing a DTLS fingerprint"
        }
        val transcript = buildInviteTranscript(
            callId = handshake.callId,
            callerOnlineKey = handshake.callerOnlineKey,
            calleeOnlineKey = handshake.calleeOnlineKey,
            callerIdentityPublicKeyBase64 = canonicalCallerIdPub,
            callerEphemeralPublicKeyBase64 = handshake.callerEphemeralPublicKeyBase64,
            offerSdpFingerprint = offerFingerprint
        )
        val signatureB64 = signTranscript(localIdentityPrivateKeyBase64, transcript)
        return VoiceCallE2eePayload(
            e2eeVersion = E2EE_VERSION,
            callId = handshake.callId,
            identityPublicKeyBase64 = canonicalCallerIdPub,
            ephemeralPublicKeyBase64 = handshake.callerEphemeralPublicKeyBase64,
            keySignatureBase64 = signatureB64
        )
    }

    /**
     * Strictly verifies an incoming `CALL_INVITE`'s E2EE payload before ringing the user.
     */
    fun verifyInvite(
        callerOnlineKey: String,
        calleeOnlineKey: String,
        offerSdp: String,
        payload: VoiceCallE2eePayload?,
        pinnedCallerIdentityPublicKeyBase64: String?
    ): InviteVerifyResult {
        if (payload == null) {
            return InviteVerifyResult.Failed(
                reason = HandshakeFailureReason.MISSING_E2EE_PAYLOAD,
                userSafeMessage = "Blocked unverified incoming call (missing encryption handshake)."
            )
        }
        if (payload.e2eeVersion != E2EE_VERSION) {
            return InviteVerifyResult.Failed(
                reason = HandshakeFailureReason.UNSUPPORTED_VERSION,
                userSafeMessage = "Blocked incoming call with unsupported encryption version."
            )
        }
        val callId = payload.callId.trim()
        if (callId.length !in MIN_CALL_ID_LEN..MAX_CALL_ID_LEN || !CALL_ID_REGEX.matches(callId)) {
            return InviteVerifyResult.Failed(
                reason = HandshakeFailureReason.MALFORMED_CALL_ID,
                userSafeMessage = "Blocked incoming call with invalid security handshake."
            )
        }

        val decodedIdentity = decodeEcP256PublicKey(payload.identityPublicKeyBase64)
            ?: return InviteVerifyResult.Failed(
                reason = HandshakeFailureReason.INVALID_IDENTITY_KEY,
                userSafeMessage = "Blocked incoming call with invalid peer identity key."
            )
        val (canonicalCallerIdPub, callerPublicKey) = decodedIdentity

        if (!pinnedCallerIdentityPublicKeyBase64.isNullOrBlank()) {
            val pinnedDecoded = decodeEcP256PublicKey(pinnedCallerIdentityPublicKeyBase64)
            if (pinnedDecoded == null ||
                !X25519Crypto.constantTimeEquals(callerPublicKey.encoded, pinnedDecoded.second.encoded)
            ) {
                return InviteVerifyResult.Failed(
                    reason = HandshakeFailureReason.IDENTITY_KEY_MISMATCH,
                    userSafeMessage = "Security alert: caller identity key mismatch. Call rejected."
                )
            }
        }

        val callerEphBytes = decodeX25519PublicKey(payload.ephemeralPublicKeyBase64)
            ?: return InviteVerifyResult.Failed(
                reason = HandshakeFailureReason.INVALID_EPHEMERAL_KEY,
                userSafeMessage = "Blocked incoming call with invalid ephemeral encryption key."
            )
        val canonicalCallerEphB64 = Base64.getEncoder().encodeToString(callerEphBytes)

        val offerFingerprint = extractSdpFingerprints(offerSdp)
        if (offerFingerprint.isEmpty()) {
            return InviteVerifyResult.Failed(
                reason = HandshakeFailureReason.MISSING_SDP_FINGERPRINT,
                userSafeMessage = "Blocked incoming call missing media transport fingerprint."
            )
        }

        val transcript = buildInviteTranscript(
            callId = callId,
            callerOnlineKey = callerOnlineKey,
            calleeOnlineKey = calleeOnlineKey,
            callerIdentityPublicKeyBase64 = canonicalCallerIdPub,
            callerEphemeralPublicKeyBase64 = canonicalCallerEphB64,
            offerSdpFingerprint = offerFingerprint
        )
        if (!verifyTranscriptSignature(callerPublicKey, transcript, payload.keySignatureBase64)) {
            return InviteVerifyResult.Failed(
                reason = HandshakeFailureReason.INVALID_SIGNATURE,
                userSafeMessage = "Security alert: incoming call signature verification failed."
            )
        }

        return InviteVerifyResult.Verified(
            VerifiedIncomingInvite(
                callId = callId,
                callerOnlineKey = callerOnlineKey.trim().lowercase(Locale.ROOT),
                calleeOnlineKey = calleeOnlineKey.trim().lowercase(Locale.ROOT),
                callerIdentityPublicKeyBase64 = canonicalCallerIdPub,
                callerEphemeralPublicKey = callerEphBytes,
                callerEphemeralPublicKeyBase64 = canonicalCallerEphB64,
                offerSdp = offerSdp
            )
        )
    }

    /**
     * Generates the callee's ephemeral X25519 key pair, derives the directional per-call
     * [VoiceCallMediaKeys], and signs the `CALL_ANSWER` payload with the callee's long-term EC key.
     */
    fun signAnswerAndDeriveKeys(
        verifiedInvite: VerifiedIncomingInvite,
        localCalleeIdentityPublicKeyBase64: String,
        localCalleeIdentityPrivateKeyBase64: String,
        answerSdp: String,
        random: SecureRandom = SecureRandom()
    ): SignedAnswerResult {
        val canonicalCalleeIdPub = decodeEcP256PublicKey(localCalleeIdentityPublicKeyBase64)?.first
            ?: throw IllegalArgumentException("Invalid local callee identity public key")
        val answerFingerprint = extractSdpFingerprints(answerSdp)
        require(answerFingerprint.isNotEmpty()) {
            "Outgoing SDP answer is missing a DTLS fingerprint"
        }

        val calleeEphKeyPair = X25519Crypto.generateKeyPair(random)
        try {
            val canonicalCalleeEphB64 = Base64.getEncoder().encodeToString(calleeEphKeyPair.publicKey)
            val sharedSecret = X25519Crypto.computeSharedSecret(
                privateKey = calleeEphKeyPair.privateKey,
                peerPublicKey = verifiedInvite.callerEphemeralPublicKey
            )
            val mediaKeys = deriveMediaKeys(
                callId = verifiedInvite.callId,
                callerOnlineKey = verifiedInvite.callerOnlineKey,
                calleeOnlineKey = verifiedInvite.calleeOnlineKey,
                callerIdentityPublicKeyBase64 = verifiedInvite.callerIdentityPublicKeyBase64,
                calleeIdentityPublicKeyBase64 = canonicalCalleeIdPub,
                callerEphemeralPublicKeyBase64 = verifiedInvite.callerEphemeralPublicKeyBase64,
                calleeEphemeralPublicKeyBase64 = canonicalCalleeEphB64,
                sharedSecret = sharedSecret
            )
            sharedSecret.fill(0)

            val answerTranscript = buildAnswerTranscript(
                callId = verifiedInvite.callId,
                callerOnlineKey = verifiedInvite.callerOnlineKey,
                calleeOnlineKey = verifiedInvite.calleeOnlineKey,
                callerIdentityPublicKeyBase64 = verifiedInvite.callerIdentityPublicKeyBase64,
                calleeIdentityPublicKeyBase64 = canonicalCalleeIdPub,
                callerEphemeralPublicKeyBase64 = verifiedInvite.callerEphemeralPublicKeyBase64,
                calleeEphemeralPublicKeyBase64 = canonicalCalleeEphB64,
                answerSdpFingerprint = answerFingerprint
            )
            val signatureB64 = signTranscript(localCalleeIdentityPrivateKeyBase64, answerTranscript)
            val payload = VoiceCallE2eePayload(
                e2eeVersion = E2EE_VERSION,
                callId = verifiedInvite.callId,
                identityPublicKeyBase64 = canonicalCalleeIdPub,
                ephemeralPublicKeyBase64 = canonicalCalleeEphB64,
                keySignatureBase64 = signatureB64
            )
            return SignedAnswerResult(payload = payload, mediaKeys = mediaKeys)
        } finally {
            calleeEphKeyPair.zeroizePrivateKey()
        }
    }

    /**
     * Strictly verifies the callee's `CALL_ANSWER` E2EE payload and derives matching directional
     * [VoiceCallMediaKeys] on the caller side.
     */
    fun verifyAnswerAndDeriveKeys(
        pendingHandshake: PendingOutgoingHandshake,
        answerSdp: String,
        payload: VoiceCallE2eePayload?
    ): AnswerVerifyResult {
        if (payload == null) {
            return AnswerVerifyResult.Failed(
                reason = HandshakeFailureReason.MISSING_E2EE_PAYLOAD,
                userSafeMessage = "Call aborted: peer did not provide verified encryption handshake."
            )
        }
        if (payload.e2eeVersion != E2EE_VERSION) {
            return AnswerVerifyResult.Failed(
                reason = HandshakeFailureReason.UNSUPPORTED_VERSION,
                userSafeMessage = "Call aborted: unsupported encryption version."
            )
        }
        val receivedCallId = payload.callId.trim()
        if (receivedCallId != pendingHandshake.callId) {
            return AnswerVerifyResult.Failed(
                reason = HandshakeFailureReason.CALL_ID_MISMATCH,
                userSafeMessage = "Call aborted: security handshake call ID mismatch."
            )
        }

        val decodedCalleeId = decodeEcP256PublicKey(payload.identityPublicKeyBase64)
            ?: return AnswerVerifyResult.Failed(
                reason = HandshakeFailureReason.INVALID_IDENTITY_KEY,
                userSafeMessage = "Call aborted: invalid peer identity key."
            )
        val (canonicalCalleeIdPub, calleePublicKey) = decodedCalleeId

        val pinned = pendingHandshake.pinnedCalleeIdentityPublicKeyBase64
        if (!pinned.isNullOrBlank()) {
            val pinnedDecoded = decodeEcP256PublicKey(pinned)
            if (pinnedDecoded == null ||
                !X25519Crypto.constantTimeEquals(calleePublicKey.encoded, pinnedDecoded.second.encoded)
            ) {
                return AnswerVerifyResult.Failed(
                    reason = HandshakeFailureReason.IDENTITY_KEY_MISMATCH,
                    userSafeMessage = "Security alert: peer identity key mismatch. Call aborted."
                )
            }
        }

        val calleeEphBytes = decodeX25519PublicKey(payload.ephemeralPublicKeyBase64)
            ?: return AnswerVerifyResult.Failed(
                reason = HandshakeFailureReason.INVALID_EPHEMERAL_KEY,
                userSafeMessage = "Call aborted: invalid peer ephemeral key."
            )
        val canonicalCalleeEphB64 = Base64.getEncoder().encodeToString(calleeEphBytes)

        val answerFingerprint = extractSdpFingerprints(answerSdp)
        if (answerFingerprint.isEmpty()) {
            return AnswerVerifyResult.Failed(
                reason = HandshakeFailureReason.MISSING_SDP_FINGERPRINT,
                userSafeMessage = "Call aborted: missing peer media transport fingerprint."
            )
        }

        val canonicalCallerIdPub = decodeEcP256PublicKey(pendingHandshake.callerIdentityPublicKeyBase64)?.first
            ?: return AnswerVerifyResult.Failed(
                reason = HandshakeFailureReason.INVALID_IDENTITY_KEY,
                userSafeMessage = "Call aborted: local identity key unavailable."
            )

        val answerTranscript = buildAnswerTranscript(
            callId = pendingHandshake.callId,
            callerOnlineKey = pendingHandshake.callerOnlineKey,
            calleeOnlineKey = pendingHandshake.calleeOnlineKey,
            callerIdentityPublicKeyBase64 = canonicalCallerIdPub,
            calleeIdentityPublicKeyBase64 = canonicalCalleeIdPub,
            callerEphemeralPublicKeyBase64 = pendingHandshake.callerEphemeralPublicKeyBase64,
            calleeEphemeralPublicKeyBase64 = canonicalCalleeEphB64,
            answerSdpFingerprint = answerFingerprint
        )
        if (!verifyTranscriptSignature(calleePublicKey, answerTranscript, payload.keySignatureBase64)) {
            return AnswerVerifyResult.Failed(
                reason = HandshakeFailureReason.INVALID_SIGNATURE,
                userSafeMessage = "Security alert: peer call answer signature failed verification."
            )
        }

        val sharedSecret = runCatching {
            X25519Crypto.computeSharedSecret(
                privateKey = pendingHandshake.callerEphemeralKeyPair.privateKey,
                peerPublicKey = calleeEphBytes
            )
        }.getOrElse {
            return AnswerVerifyResult.Failed(
                reason = HandshakeFailureReason.KEY_AGREEMENT_FAILED,
                userSafeMessage = "Call aborted: secure key agreement failed."
            )
        }

        return try {
            val mediaKeys = deriveMediaKeys(
                callId = pendingHandshake.callId,
                callerOnlineKey = pendingHandshake.callerOnlineKey,
                calleeOnlineKey = pendingHandshake.calleeOnlineKey,
                callerIdentityPublicKeyBase64 = canonicalCallerIdPub,
                calleeIdentityPublicKeyBase64 = canonicalCalleeIdPub,
                callerEphemeralPublicKeyBase64 = pendingHandshake.callerEphemeralPublicKeyBase64,
                calleeEphemeralPublicKeyBase64 = canonicalCalleeEphB64,
                sharedSecret = sharedSecret
            )
            AnswerVerifyResult.Verified(
                mediaKeys = mediaKeys,
                remoteIdentityPublicKeyBase64 = canonicalCalleeIdPub
            )
        } finally {
            sharedSecret.fill(0)
        }
    }

    private fun deriveMediaKeys(
        callId: String,
        callerOnlineKey: String,
        calleeOnlineKey: String,
        callerIdentityPublicKeyBase64: String,
        calleeIdentityPublicKeyBase64: String,
        callerEphemeralPublicKeyBase64: String,
        calleeEphemeralPublicKeyBase64: String,
        sharedSecret: ByteArray
    ): VoiceCallMediaKeys {
        val transcriptMaterial = buildString {
            append("LAYOVER-VOICE-KEYS-V1|")
            append(callId)
            append('|')
            append(callerOnlineKey.trim().lowercase(Locale.ROOT))
            append('|')
            append(calleeOnlineKey.trim().lowercase(Locale.ROOT))
            append('|')
            append(callerIdentityPublicKeyBase64)
            append('|')
            append(calleeIdentityPublicKeyBase64)
            append('|')
            append(callerEphemeralPublicKeyBase64)
            append('|')
            append(calleeEphemeralPublicKeyBase64)
        }.toByteArray(Charsets.UTF_8)

        val salt = MessageDigest.getInstance("SHA-256").digest(transcriptMaterial)
        val prk = HkdfSha256.extract(salt = salt, ikm = sharedSecret)
        val callerToCallee = HkdfSha256.expand(
            prk = prk,
            info = "layover-voice-e2ee-v1-caller-to-callee".toByteArray(Charsets.UTF_8),
            length = 32
        )
        val calleeToCaller = HkdfSha256.expand(
            prk = prk,
            info = "layover-voice-e2ee-v1-callee-to-caller".toByteArray(Charsets.UTF_8),
            length = 32
        )
        val ratchetSalt = HkdfSha256.expand(
            prk = prk,
            info = "layover-voice-e2ee-v1-ratchet-salt".toByteArray(Charsets.UTF_8),
            length = 32
        )
        val safetyBytes = HkdfSha256.expand(
            prk = prk,
            info = "layover-voice-e2ee-v1-safety-code".toByteArray(Charsets.UTF_8),
            length = 8
        )
        prk.fill(0)

        return VoiceCallMediaKeys(
            callId = callId,
            callerToCalleeKey = callerToCallee,
            calleeToCallerKey = calleeToCaller,
            ratchetSalt = ratchetSalt,
            safetyCode = formatSafetyCode(safetyBytes)
        )
    }

    private fun formatSafetyCode(bytes8: ByteArray): String {
        val raw = ByteBuffer.wrap(bytes8).long and Long.MAX_VALUE
        val mod = raw % 1_000_000_000_000L
        val digits = String.format(Locale.ROOT, "%012d", mod)
        return "${digits.substring(0, 4)} ${digits.substring(4, 8)} ${digits.substring(8, 12)}"
    }

    private fun buildInviteTranscript(
        callId: String,
        callerOnlineKey: String,
        calleeOnlineKey: String,
        callerIdentityPublicKeyBase64: String,
        callerEphemeralPublicKeyBase64: String,
        offerSdpFingerprint: String
    ): ByteArray {
        return buildString {
            append("LAYOVER-VOICE-E2EE-V1|INVITE|")
            append(callId)
            append('|')
            append(callerOnlineKey.trim().lowercase(Locale.ROOT))
            append('|')
            append(calleeOnlineKey.trim().lowercase(Locale.ROOT))
            append('|')
            append(callerIdentityPublicKeyBase64)
            append('|')
            append(callerEphemeralPublicKeyBase64)
            append('|')
            append(offerSdpFingerprint)
        }.toByteArray(Charsets.UTF_8)
    }

    private fun buildAnswerTranscript(
        callId: String,
        callerOnlineKey: String,
        calleeOnlineKey: String,
        callerIdentityPublicKeyBase64: String,
        calleeIdentityPublicKeyBase64: String,
        callerEphemeralPublicKeyBase64: String,
        calleeEphemeralPublicKeyBase64: String,
        answerSdpFingerprint: String
    ): ByteArray {
        return buildString {
            append("LAYOVER-VOICE-E2EE-V1|ANSWER|")
            append(callId)
            append('|')
            append(callerOnlineKey.trim().lowercase(Locale.ROOT))
            append('|')
            append(calleeOnlineKey.trim().lowercase(Locale.ROOT))
            append('|')
            append(callerIdentityPublicKeyBase64)
            append('|')
            append(calleeIdentityPublicKeyBase64)
            append('|')
            append(callerEphemeralPublicKeyBase64)
            append('|')
            append(calleeEphemeralPublicKeyBase64)
            append('|')
            append(answerSdpFingerprint)
        }.toByteArray(Charsets.UTF_8)
    }

    private fun decodeX25519PublicKey(base64: String?): ByteArray? {
        val trimmed = base64?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val decoded = runCatching { Base64.getDecoder().decode(trimmed) }.getOrNull() ?: return null
        if (decoded.size != X25519Crypto.KEY_SIZE_BYTES) return null
        if (X25519Crypto.isAllZero(decoded)) return null
        return decoded
    }

    private fun decodeEcPrivateKey(base64: String): PrivateKey {
        val bytes = Base64.getDecoder().decode(base64.trim())
        return KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(bytes))
    }

    private fun signTranscript(privateKeyBase64: String, transcript: ByteArray): String {
        val privateKey = decodeEcPrivateKey(privateKeyBase64)
        val signer = Signature.getInstance(SIGNATURE_ALGORITHM)
        signer.initSign(privateKey)
        signer.update(transcript)
        return Base64.getEncoder().encodeToString(signer.sign())
    }

    private fun verifyTranscriptSignature(
        publicKey: ECPublicKey,
        transcript: ByteArray,
        signatureBase64: String?
    ): Boolean {
        val trimmed = signatureBase64?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        return runCatching {
            val sigBytes = Base64.getDecoder().decode(trimmed)
            val verifier = Signature.getInstance(SIGNATURE_ALGORITHM)
            verifier.initVerify(publicKey)
            verifier.update(transcript)
            verifier.verify(sigBytes)
        }.getOrDefault(false)
    }
}
