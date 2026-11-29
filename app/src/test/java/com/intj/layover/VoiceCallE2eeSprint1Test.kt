package com.intj.layover

import com.intj.layover.calling.AnswerVerifyResult
import com.intj.layover.calling.HandshakeFailureReason
import com.intj.layover.calling.HkdfSha256
import com.intj.layover.calling.InviteVerifyResult
import com.intj.layover.calling.PendingOutgoingHandshake
import com.intj.layover.calling.SignalingEvent
import com.intj.layover.calling.SignalingJsonCodec
import com.intj.layover.calling.SignalingTypes
import com.intj.layover.calling.VoiceCallE2eeHandshake
import com.intj.layover.calling.VoiceCallE2eePayload
import com.intj.layover.calling.VoiceCallRole
import com.intj.layover.calling.VoiceMediaFrameCipher
import com.intj.layover.calling.X25519Crypto
import com.intj.layover.model.GenderOption
import com.intj.layover.p2p.WireFrame
import com.intj.layover.p2p.WireFrameCodec
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class VoiceCallE2eeSprint1Test {

    private data class TestIdentityKeyPair(
        val publicKeyBase64: String,
        val privateKeyBase64: String
    )

    private fun generateEcP256Identity(): TestIdentityKeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val enc = Base64.getEncoder()
        return TestIdentityKeyPair(
            publicKeyBase64 = enc.encodeToString(kp.public.encoded),
            privateKeyBase64 = enc.encodeToString(kp.private.encoded)
        )
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "").trim()
        require(clean.length % 2 == 0)
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun sampleOfferSdp(fingerprintHex: String = "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99"): String {
        return """
            v=0
            o=- 123456 2 IN IP4 127.0.0.1
            s=-
            t=0 0
            m=audio 9 UDP/TLS/RTP/SAVPF 111
            c=IN IP4 0.0.0.0
            a=fingerprint:sha-256 $fingerprintHex
            a=setup:actpass
            a=sendrecv
        """.trimIndent()
    }

    private fun sampleAnswerSdp(fingerprintHex: String = "11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00"): String {
        return """
            v=0
            o=- 654321 2 IN IP4 127.0.0.1
            s=-
            t=0 0
            m=audio 9 UDP/TLS/RTP/SAVPF 111
            c=IN IP4 0.0.0.0
            a=fingerprint:sha-256 $fingerprintHex
            a=setup:active
            a=sendrecv
        """.trimIndent()
    }

    // -------------------------------------------------------------------------
    // 1. X25519 & HKDF-SHA256 RFC Test Vectors
    // -------------------------------------------------------------------------

    @Test
    fun x25519MatchesOfficialRfc7748Section61TestVector() {
        val alicePriv = hexToBytes("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val expectedAlicePub = hexToBytes("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")
        val bobPriv = hexToBytes("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        val expectedBobPub = hexToBytes("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f")
        val expectedShared = hexToBytes("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742")

        val alicePub = X25519Crypto.publicKeyFromPrivate(alicePriv)
        val bobPub = X25519Crypto.publicKeyFromPrivate(bobPriv)
        assertArrayEquals(expectedAlicePub, alicePub)
        assertArrayEquals(expectedBobPub, bobPub)

        val sharedAlice = X25519Crypto.computeSharedSecret(alicePriv, bobPub)
        val sharedBob = X25519Crypto.computeSharedSecret(bobPriv, alicePub)
        assertArrayEquals(expectedShared, sharedAlice)
        assertArrayEquals(expectedShared, sharedBob)
    }

    @Test
    fun x25519RejectsLowOrderAndMalformedKeys() {
        val kp = X25519Crypto.generateKeyPair()

        // All-zero low-order point produces all-zero secret and must be rejected.
        try {
            X25519Crypto.computeSharedSecret(kp.privateKey, ByteArray(32))
            fail("Expected IllegalArgumentException for all-zero peer public key")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        // Low-order point u = 1 also produces all-zero secret and must be rejected.
        val lowOrderOne = ByteArray(32).apply { this[0] = 1 }
        try {
            X25519Crypto.computeSharedSecret(kp.privateKey, lowOrderOne)
            fail("Expected IllegalArgumentException for low-order u=1 peer public key")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        // Wrong key length must fail.
        try {
            X25519Crypto.computeSharedSecret(kp.privateKey, ByteArray(31))
            fail("Expected IllegalArgumentException for 31-byte key")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun hkdfSha256MatchesRfc5869TestCase1() {
        val ikm = hexToBytes("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b")
        val salt = hexToBytes("000102030405060708090a0b0c")
        val info = hexToBytes("f0f1f2f3f4f5f6f7f8f9")
        val expectedPrk = hexToBytes("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5")
        val expectedOkm = hexToBytes("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865")

        val prk = HkdfSha256.extract(salt, ikm)
        assertArrayEquals(expectedPrk, prk)

        val okm = HkdfSha256.expand(prk, info, 42)
        assertArrayEquals(expectedOkm, okm)
    }

    // -------------------------------------------------------------------------
    // 2. Verified Key Exchange Over Signaling (Pass, Forward Secrecy & Tamper)
    // -------------------------------------------------------------------------

    @Test
    fun verifiedHandshakeDerivesMatchingDirectionalKeysAndSafetyCode() {
        val callerIdentity = generateEcP256Identity()
        val calleeIdentity = generateEcP256Identity()
        val callerOnlineKey = "balajie_112233"
        val calleeOnlineKey = "samira_445566"
        val offerSdp = sampleOfferSdp()
        val answerSdp = sampleAnswerSdp()

        val callId = VoiceCallE2eeHandshake.generateCallId()
        val pending = PendingOutgoingHandshake(
            callId = callId,
            callerOnlineKey = callerOnlineKey,
            calleeOnlineKey = calleeOnlineKey,
            callerIdentityPublicKeyBase64 = callerIdentity.publicKeyBase64,
            callerEphemeralKeyPair = X25519Crypto.generateKeyPair(),
            pinnedCalleeIdentityPublicKeyBase64 = calleeIdentity.publicKeyBase64
        )

        val invitePayload = VoiceCallE2eeHandshake.signInvite(
            handshake = pending,
            localIdentityPrivateKeyBase64 = callerIdentity.privateKeyBase64,
            offerSdp = offerSdp
        )

        val inviteResult = VoiceCallE2eeHandshake.verifyInvite(
            callerOnlineKey = callerOnlineKey,
            calleeOnlineKey = calleeOnlineKey,
            offerSdp = offerSdp,
            payload = invitePayload,
            pinnedCallerIdentityPublicKeyBase64 = callerIdentity.publicKeyBase64
        )
        assertTrue("Invite verification should succeed: $inviteResult", inviteResult is InviteVerifyResult.Verified)
        val verifiedInvite = (inviteResult as InviteVerifyResult.Verified).invite

        val signedAnswer = VoiceCallE2eeHandshake.signAnswerAndDeriveKeys(
            verifiedInvite = verifiedInvite,
            localCalleeIdentityPublicKeyBase64 = calleeIdentity.publicKeyBase64,
            localCalleeIdentityPrivateKeyBase64 = calleeIdentity.privateKeyBase64,
            answerSdp = answerSdp
        )

        val answerResult = VoiceCallE2eeHandshake.verifyAnswerAndDeriveKeys(
            pendingHandshake = pending,
            answerSdp = answerSdp,
            payload = signedAnswer.payload
        )
        assertTrue("Answer verification should succeed: $answerResult", answerResult is AnswerVerifyResult.Verified)
        val callerKeys = (answerResult as AnswerVerifyResult.Verified).mediaKeys
        val calleeKeys = signedAnswer.mediaKeys

        assertArrayEquals(calleeKeys.callerToCalleeKey, callerKeys.callerToCalleeKey)
        assertArrayEquals(calleeKeys.calleeToCallerKey, callerKeys.calleeToCallerKey)
        assertArrayEquals(calleeKeys.ratchetSalt, callerKeys.ratchetSalt)
        assertEquals(calleeKeys.safetyCode, callerKeys.safetyCode)
        assertFalse(
            "Directional keys must be cryptographically distinct",
            callerKeys.callerToCalleeKey.contentEquals(callerKeys.calleeToCallerKey)
        )
        assertArrayEquals(
            callerKeys.sendKeyFor(VoiceCallRole.CALLER),
            calleeKeys.receiveKeyFor(VoiceCallRole.CALLEE)
        )
        assertArrayEquals(
            calleeKeys.sendKeyFor(VoiceCallRole.CALLEE),
            callerKeys.receiveKeyFor(VoiceCallRole.CALLER)
        )

        // Second call between same peers must derive fresh ephemeral keys (forward secrecy)
        val pending2 = PendingOutgoingHandshake(
            callId = VoiceCallE2eeHandshake.generateCallId(),
            callerOnlineKey = callerOnlineKey,
            calleeOnlineKey = calleeOnlineKey,
            callerIdentityPublicKeyBase64 = callerIdentity.publicKeyBase64,
            callerEphemeralKeyPair = X25519Crypto.generateKeyPair(),
            pinnedCalleeIdentityPublicKeyBase64 = calleeIdentity.publicKeyBase64
        )
        val invitePayload2 = VoiceCallE2eeHandshake.signInvite(pending2, callerIdentity.privateKeyBase64, offerSdp)
        val verifiedInvite2 = (VoiceCallE2eeHandshake.verifyInvite(
            callerOnlineKey, calleeOnlineKey, offerSdp, invitePayload2, callerIdentity.publicKeyBase64
        ) as InviteVerifyResult.Verified).invite
        val signedAnswer2 = VoiceCallE2eeHandshake.signAnswerAndDeriveKeys(
            verifiedInvite2, calleeIdentity.publicKeyBase64, calleeIdentity.privateKeyBase64, answerSdp
        )
        assertFalse(
            "Each call must derive unique per-call keys",
            callerKeys.callerToCalleeKey.contentEquals(signedAnswer2.mediaKeys.callerToCalleeKey)
        )
    }

    @Test
    fun verifyInviteRejectsMissingPayloadIdentityMismatchAndTampering() {
        val callerIdentity = generateEcP256Identity()
        val attackerIdentity = generateEcP256Identity()
        val callerKey = "balajie_112233"
        val calleeKey = "samira_445566"
        val offerSdp = sampleOfferSdp()

        val pending = PendingOutgoingHandshake(
            callId = VoiceCallE2eeHandshake.generateCallId(),
            callerOnlineKey = callerKey,
            calleeOnlineKey = calleeKey,
            callerIdentityPublicKeyBase64 = callerIdentity.publicKeyBase64,
            callerEphemeralKeyPair = X25519Crypto.generateKeyPair(),
            pinnedCalleeIdentityPublicKeyBase64 = null
        )
        val validPayload = VoiceCallE2eeHandshake.signInvite(
            pending, callerIdentity.privateKeyBase64, offerSdp
        )

        // Missing E2EE payload
        val missing = VoiceCallE2eeHandshake.verifyInvite(callerKey, calleeKey, offerSdp, null, callerIdentity.publicKeyBase64)
        assertTrue(missing is InviteVerifyResult.Failed)
        assertEquals(HandshakeFailureReason.MISSING_E2EE_PAYLOAD, (missing as InviteVerifyResult.Failed).reason)
        assertFalse(missing.userSafeMessage.contains(callerKey))
        assertFalse(missing.userSafeMessage.contains(calleeKey))

        // Unsupported version
        val badVersion = VoiceCallE2eeHandshake.verifyInvite(
            callerKey, calleeKey, offerSdp, validPayload.copy(e2eeVersion = 99), callerIdentity.publicKeyBase64
        )
        assertEquals(HandshakeFailureReason.UNSUPPORTED_VERSION, (badVersion as InviteVerifyResult.Failed).reason)

        // MITM attacker substitutes their own validly signed identity key when caller key is pinned
        val attackerPending = PendingOutgoingHandshake(
            callId = pending.callId,
            callerOnlineKey = callerKey,
            calleeOnlineKey = calleeKey,
            callerIdentityPublicKeyBase64 = attackerIdentity.publicKeyBase64,
            callerEphemeralKeyPair = X25519Crypto.generateKeyPair(),
            pinnedCalleeIdentityPublicKeyBase64 = null
        )
        val attackerPayload = VoiceCallE2eeHandshake.signInvite(
            attackerPending, attackerIdentity.privateKeyBase64, offerSdp
        )
        val mismatch = VoiceCallE2eeHandshake.verifyInvite(
            callerKey, calleeKey, offerSdp, attackerPayload, callerIdentity.publicKeyBase64
        )
        assertEquals(HandshakeFailureReason.IDENTITY_KEY_MISMATCH, (mismatch as InviteVerifyResult.Failed).reason)
        assertFalse(mismatch.userSafeMessage.contains(callerKey))

        // Tampered ephemeral key fails ECDSA verification
        val swappedEph = Base64.getEncoder().encodeToString(X25519Crypto.generateKeyPair().publicKey)
        val tamperedEph = VoiceCallE2eeHandshake.verifyInvite(
            callerKey, calleeKey, offerSdp, validPayload.copy(ephemeralPublicKeyBase64 = swappedEph), callerIdentity.publicKeyBase64
        )
        assertEquals(HandshakeFailureReason.INVALID_SIGNATURE, (tamperedEph as InviteVerifyResult.Failed).reason)

        // Tampered SDP DTLS fingerprint fails ECDSA verification
        val tamperedOfferSdp = sampleOfferSdp(
            fingerprintHex = "FF:EE:DD:CC:BB:AA:99:88:77:66:55:44:33:22:11:00:FF:EE:DD:CC:BB:AA:99:88:77:66:55:44:33:22:11:00"
        )
        val tamperedSdp = VoiceCallE2eeHandshake.verifyInvite(
            callerKey, calleeKey, tamperedOfferSdp, validPayload, callerIdentity.publicKeyBase64
        )
        assertEquals(HandshakeFailureReason.INVALID_SIGNATURE, (tamperedSdp as InviteVerifyResult.Failed).reason)

        // Missing SDP fingerprint rejected
        val noFpSdp = "v=0\nm=audio 9 UDP/TLS/RTP/SAVPF 111\n"
        val missingFp = VoiceCallE2eeHandshake.verifyInvite(
            callerKey, calleeKey, noFpSdp, validPayload, callerIdentity.publicKeyBase64
        )
        assertEquals(HandshakeFailureReason.MISSING_SDP_FINGERPRINT, (missingFp as InviteVerifyResult.Failed).reason)
    }

    @Test
    fun verifyAnswerRejectsCallIdMismatchPinnedKeyMismatchAndTamperedSignature() {
        val callerIdentity = generateEcP256Identity()
        val calleeIdentity = generateEcP256Identity()
        val attackerIdentity = generateEcP256Identity()
        val callerKey = "balajie_112233"
        val calleeKey = "samira_445566"
        val offerSdp = sampleOfferSdp()
        val answerSdp = sampleAnswerSdp()

        val pending = PendingOutgoingHandshake(
            callId = VoiceCallE2eeHandshake.generateCallId(),
            callerOnlineKey = callerKey,
            calleeOnlineKey = calleeKey,
            callerIdentityPublicKeyBase64 = callerIdentity.publicKeyBase64,
            callerEphemeralKeyPair = X25519Crypto.generateKeyPair(),
            pinnedCalleeIdentityPublicKeyBase64 = calleeIdentity.publicKeyBase64
        )
        val invitePayload = VoiceCallE2eeHandshake.signInvite(pending, callerIdentity.privateKeyBase64, offerSdp)
        val verifiedInvite = (VoiceCallE2eeHandshake.verifyInvite(
            callerKey, calleeKey, offerSdp, invitePayload, callerIdentity.publicKeyBase64
        ) as InviteVerifyResult.Verified).invite
        val validAnswer = VoiceCallE2eeHandshake.signAnswerAndDeriveKeys(
            verifiedInvite, calleeIdentity.publicKeyBase64, calleeIdentity.privateKeyBase64, answerSdp
        )

        // Missing payload
        val missing = VoiceCallE2eeHandshake.verifyAnswerAndDeriveKeys(pending, answerSdp, null)
        assertEquals(HandshakeFailureReason.MISSING_E2EE_PAYLOAD, (missing as AnswerVerifyResult.Failed).reason)

        // Wrong call_id
        val wrongCallId = VoiceCallE2eeHandshake.verifyAnswerAndDeriveKeys(
            pending, answerSdp, validAnswer.payload.copy(callId = "call_other_session_123")
        )
        assertEquals(HandshakeFailureReason.CALL_ID_MISMATCH, (wrongCallId as AnswerVerifyResult.Failed).reason)

        // MITM callee key swap against pinned callee key
        val attackerAnswer = VoiceCallE2eeHandshake.signAnswerAndDeriveKeys(
            verifiedInvite, attackerIdentity.publicKeyBase64, attackerIdentity.privateKeyBase64, answerSdp
        )
        val pinnedMismatch = VoiceCallE2eeHandshake.verifyAnswerAndDeriveKeys(
            pending, answerSdp, attackerAnswer.payload
        )
        assertEquals(HandshakeFailureReason.IDENTITY_KEY_MISMATCH, (pinnedMismatch as AnswerVerifyResult.Failed).reason)
        assertFalse(pinnedMismatch.userSafeMessage.contains(calleeKey))

        // Tampered answer SDP fingerprint
        val alteredAnswerSdp = sampleAnswerSdp(
            fingerprintHex = "99:88:77:66:55:44:33:22:11:00:AA:BB:CC:DD:EE:FF:99:88:77:66:55:44:33:22:11:00:AA:BB:CC:DD:EE:FF"
        )
        val tamperedSdp = VoiceCallE2eeHandshake.verifyAnswerAndDeriveKeys(
            pending, alteredAnswerSdp, validAnswer.payload
        )
        assertEquals(HandshakeFailureReason.INVALID_SIGNATURE, (tamperedSdp as AnswerVerifyResult.Failed).reason)

        // Tampered signature bytes
        val badSig = Base64.getEncoder().encodeToString(ByteArray(64) { 0x42 })
        val tamperedSig = VoiceCallE2eeHandshake.verifyAnswerAndDeriveKeys(
            pending, answerSdp, validAnswer.payload.copy(keySignatureBase64 = badSig)
        )
        assertEquals(HandshakeFailureReason.INVALID_SIGNATURE, (tamperedSig as AnswerVerifyResult.Failed).reason)
    }

    // -------------------------------------------------------------------------
    // 3. Signaling JSON & BLE PROFILE_SYNC Round-Trip
    // -------------------------------------------------------------------------

    @Test
    fun signalingCodecRoundTripsE2eeInviteAndAnswerPayloads() {
        val payload = VoiceCallE2eePayload(
            e2eeVersion = VoiceCallE2eeHandshake.E2EE_VERSION,
            callId = "call_1234567890abcdef",
            identityPublicKeyBase64 = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtest",
            ephemeralPublicKeyBase64 = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            keySignatureBase64 = "MEUCIQCsigtest"
        )

        val inviteEncoded = SignalingJsonCodec.encodeCallInvite(
            to = "samira_445566",
            sdp = sampleOfferSdp(),
            callerUsername = "BalajiE",
            e2ee = payload
        )
        val inviteServerRelay = JSONObject(inviteEncoded).apply {
            put("from", "balajie_112233")
        }.toString()
        val parsedInvite = SignalingJsonCodec.parseIncoming(inviteServerRelay) as? SignalingEvent.CallInvite
        assertNotNull(parsedInvite)
        assertEquals(payload, parsedInvite!!.e2ee)

        val answerEncoded = SignalingJsonCodec.encodeCallAnswer(
            to = "balajie_112233",
            sdp = sampleAnswerSdp(),
            e2ee = payload
        )
        val answerServerRelay = JSONObject(answerEncoded).apply {
            put("from", "samira_445566")
        }.toString()
        val parsedAnswer = SignalingJsonCodec.parseIncoming(answerServerRelay) as? SignalingEvent.CallAnswer
        assertNotNull(parsedAnswer)
        assertEquals(payload, parsedAnswer!!.e2ee)

        // Relay that strips unknown top-level keys (forwarding only type/from/sdp) still preserves E2EE via SDP carrier
        val strippedRelayJson = JSONObject().apply {
            put("type", SignalingTypes.CALL_INVITE)
            put("from", "balajie_112233")
            put("sdp", JSONObject(inviteEncoded).getString("sdp"))
        }.toString()
        val parsedStripped = SignalingJsonCodec.parseIncoming(strippedRelayJson) as? SignalingEvent.CallInvite
        assertNotNull(parsedStripped)
        assertEquals(payload, parsedStripped!!.e2ee)
        assertFalse(
            "Clean SDP passed to WebRTC must not contain custom carrier line",
            parsedStripped.sdp.contains("x-layover-e2ee")
        )

        // Conflicting top-level vs embedded E2EE payload is rejected as tampered (parsed as null)
        val conflictingJson = JSONObject(inviteServerRelay).apply {
            put("call_id", "call_tampered_top_level")
        }.toString()
        val parsedConflicting = SignalingJsonCodec.parseIncoming(conflictingJson) as? SignalingEvent.CallInvite
        assertNotNull(parsedConflicting)
        assertNull(parsedConflicting!!.e2ee)

        // Missing E2EE fields parse cleanly to null (and will be rejected by verifier)
        val legacyInvite = """{"type":"CALL_INVITE","from":"balajie_112233","sdp":"v=0"}"""
        val parsedLegacy = SignalingJsonCodec.parseIncoming(legacyInvite) as? SignalingEvent.CallInvite
        assertNotNull(parsedLegacy)
        assertNull(parsedLegacy!!.e2ee)

        // KEY_VERIFICATION_FAILED hangup reason parses cleanly
        val hangup = SignalingJsonCodec.parseIncoming(
            """{"type":"CALL_HANGUP","from":"samira_445566","reason":"${SignalingTypes.REASON_KEY_VERIFICATION_FAILED}"}"""
        ) as? SignalingEvent.CallHangup
        assertEquals(SignalingTypes.REASON_KEY_VERIFICATION_FAILED, hangup?.reason)
    }

    @Test
    fun profileSyncCodecRoundTripsOnlinePublicKeyAndRemainsBackwardCompatible() {
        val identity = generateEcP256Identity()
        val encoded = WireFrameCodec.encodeProfileSync(
            senderId = "dev_1234",
            displayName = "Balaji",
            gender = GenderOption.MALE,
            age = 27,
            compactAvatarBytes = null,
            onlineKey = "balaji_123456",
            onlinePublicKey = identity.publicKeyBase64
        )
        val decoded = WireFrameCodec.decodeFrame(encoded) as? WireFrame.ProfileSync
        assertNotNull(decoded)
        assertEquals("balaji_123456", decoded!!.onlineKey)
        assertEquals(identity.publicKeyBase64, decoded.onlinePublicKey)

        // Legacy 7-field frame without public key still decodes cleanly
        val legacy7 = "PROFILE_SYNC|dev_1234|Balaji|MALE|27||balaji_123456"
        val decodedLegacy = WireFrameCodec.decodeFrame(legacy7) as? WireFrame.ProfileSync
        assertNotNull(decodedLegacy)
        assertEquals("balaji_123456", decodedLegacy!!.onlineKey)
        assertNull(decodedLegacy.onlinePublicKey)
    }

    // -------------------------------------------------------------------------
    // 4. Frame-Level AES-256-GCM Media Encryption & Decryption Round-Trips
    // -------------------------------------------------------------------------

    @Test
    fun mediaFrameCipherRoundTripsBidirectionalAudioFramesAndRejectsTampering() {
        val callerIdentity = generateEcP256Identity()
        val calleeIdentity = generateEcP256Identity()
        val offerSdp = sampleOfferSdp()
        val answerSdp = sampleAnswerSdp()

        val pending = PendingOutgoingHandshake(
            callId = VoiceCallE2eeHandshake.generateCallId(),
            callerOnlineKey = "balajie_112233",
            calleeOnlineKey = "samira_445566",
            callerIdentityPublicKeyBase64 = callerIdentity.publicKeyBase64,
            callerEphemeralKeyPair = X25519Crypto.generateKeyPair(),
            pinnedCalleeIdentityPublicKeyBase64 = calleeIdentity.publicKeyBase64
        )
        val invitePayload = VoiceCallE2eeHandshake.signInvite(pending, callerIdentity.privateKeyBase64, offerSdp)
        val verifiedInvite = (VoiceCallE2eeHandshake.verifyInvite(
            "balajie_112233", "samira_445566", offerSdp, invitePayload, callerIdentity.publicKeyBase64
        ) as InviteVerifyResult.Verified).invite
        val signedAnswer = VoiceCallE2eeHandshake.signAnswerAndDeriveKeys(
            verifiedInvite, calleeIdentity.publicKeyBase64, calleeIdentity.privateKeyBase64, answerSdp
        )
        val callerKeys = (VoiceCallE2eeHandshake.verifyAnswerAndDeriveKeys(
            pending, answerSdp, signedAnswer.payload
        ) as AnswerVerifyResult.Verified).mediaKeys
        val calleeKeys = signedAnswer.mediaKeys

        val opusFrame1 = "OPUS_AUDIO_FRAME_20MS_PAYLOAD_001".toByteArray(Charsets.UTF_8)
        val opusFrame2 = "OPUS_AUDIO_FRAME_20MS_PAYLOAD_002".toByteArray(Charsets.UTF_8)
        val aad = "ssrc=1001;pt=111".toByteArray(Charsets.UTF_8)

        // Caller -> Callee encryption & decryption
        val encFromCaller1 = VoiceMediaFrameCipher.encryptFrame(
            key = callerKeys.sendKeyFor(VoiceCallRole.CALLER),
            frameCounter = 1L,
            plaintextFrame = opusFrame1,
            associatedData = aad
        )
        val encFromCaller1Again = VoiceMediaFrameCipher.encryptFrame(
            key = callerKeys.sendKeyFor(VoiceCallRole.CALLER),
            frameCounter = 2L,
            plaintextFrame = opusFrame1,
            associatedData = aad
        )
        assertFalse("Encrypted frame must differ from plaintext", encFromCaller1.contentEquals(opusFrame1))
        assertFalse("Different counters must yield different ciphertexts", encFromCaller1.contentEquals(encFromCaller1Again))

        val decAtCallee = VoiceMediaFrameCipher.decryptFrame(
            key = calleeKeys.receiveKeyFor(VoiceCallRole.CALLEE),
            encryptedFrame = encFromCaller1,
            associatedData = aad
        )
        assertArrayEquals(opusFrame1, decAtCallee)

        // Callee -> Caller encryption & decryption
        val encFromCallee = VoiceMediaFrameCipher.encryptFrame(
            key = calleeKeys.sendKeyFor(VoiceCallRole.CALLEE),
            frameCounter = 1L,
            plaintextFrame = opusFrame2,
            associatedData = aad
        )
        val decAtCaller = VoiceMediaFrameCipher.decryptFrame(
            key = callerKeys.receiveKeyFor(VoiceCallRole.CALLER),
            encryptedFrame = encFromCallee,
            associatedData = aad
        )
        assertArrayEquals(opusFrame2, decAtCaller)

        // Wrong directional key must fail authentication
        try {
            VoiceMediaFrameCipher.decryptFrame(
                key = callerKeys.receiveKeyFor(VoiceCallRole.CALLER),
                encryptedFrame = encFromCaller1,
                associatedData = aad
            )
            fail("Decrypting caller->callee frame with callee->caller key must fail")
        } catch (_: GeneralSecurityException) {
            // Expected
        }

        // Bit-flipped ciphertext must fail GCM tag verification
        val tampered = encFromCaller1.copyOf()
        tampered[tampered.lastIndex - 3] = (tampered[tampered.lastIndex - 3].toInt() xor 0x01).toByte()
        try {
            VoiceMediaFrameCipher.decryptFrame(
                key = calleeKeys.receiveKeyFor(VoiceCallRole.CALLEE),
                encryptedFrame = tampered,
                associatedData = aad
            )
            fail("Tampered encrypted audio frame must fail authentication")
        } catch (_: GeneralSecurityException) {
            // Expected
        }

        // Wrong AAD must fail authentication
        try {
            VoiceMediaFrameCipher.decryptFrame(
                key = calleeKeys.receiveKeyFor(VoiceCallRole.CALLEE),
                encryptedFrame = encFromCaller1,
                associatedData = "ssrc=9999;pt=111".toByteArray(Charsets.UTF_8)
            )
            fail("Mismatched AAD must fail authentication")
        } catch (_: GeneralSecurityException) {
            // Expected
        }

        // Verify keys are zeroized cleanly on call teardown
        assertNotEquals(0, callerKeys.callerToCalleeKey.count { it != 0.toByte() })
        callerKeys.zeroize()
        assertTrue(X25519Crypto.isAllZero(callerKeys.callerToCalleeKey))
        assertTrue(X25519Crypto.isAllZero(callerKeys.calleeToCallerKey))
    }
}
