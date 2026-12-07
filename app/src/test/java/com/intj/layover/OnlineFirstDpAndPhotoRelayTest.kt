package com.intj.layover

import com.intj.layover.calling.LayoverApiClient
import com.intj.layover.calling.OnlineChatCrypto
import com.intj.layover.calling.OnlineChatEnvelopeKind
import com.intj.layover.calling.OnlinePhotoRelayPayload
import com.intj.layover.calling.SignalingEvent
import com.intj.layover.calling.SignalingJsonCodec
import com.intj.layover.wifi.OnlinePhotoTransferPolicy
import com.intj.layover.wifi.PeerDpCacheStore
import com.intj.layover.wifi.PhotoTransportRoute
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnlineFirstDpAndPhotoRelayTest {

    @Test
    fun apiClient_parsesAvatarUploadAndAvatarUpdatedAtInAuthAndLookup() {
        val uploadBody = """{"ok":true,"avatarUpdatedAt":1733560000123}"""
        assertEquals(1_733_560_000_123L, LayoverApiClient.parseUploadAvatarResponse(uploadBody))

        val authBody = """
            {
              "token": "jwt_abc",
              "user": {
                "onlineId": "Balaji_07",
                "username": "Balaji",
                "age": 27,
                "gender": "MALE",
                "onlinePublicKey": "PUBKEY_B64",
                "avatarUpdatedAt": 1733560000999
              }
            }
        """.trimIndent()
        val authResult = LayoverApiClient.parseAuthResponse(authBody)
        assertEquals(1_733_560_000_999L, authResult.user.avatarUpdatedAtMillis)

        val lookupBody = """
            {
              "onlineId": "Alex_99",
              "username": "Alex",
              "age": 25,
              "gender": "FEMALE",
              "onlinePublicKey": "ALEX_PUB",
              "avatarUpdatedAt": 1733560001500,
              "isOnline": true
            }
        """.trimIndent()
        val lookupResult = LayoverApiClient.parseUserLookupResponse(lookupBody)
        assertEquals(1_733_560_001_500L, lookupResult.avatarUpdatedAtMillis)

        val lookupNoAvatarBody = """
            {
              "onlineId": "Sam_12",
              "username": "Sam",
              "avatarUpdatedAt": null,
              "isOnline": false
            }
        """.trimIndent()
        assertNull(LayoverApiClient.parseUserLookupResponse(lookupNoAvatarBody).avatarUpdatedAtMillis)
    }

    @Test
    fun apiClient_parsesRelayPhotoUploadResponseAndErrorCodes() {
        val relayBody = """{"ok":true,"transferId":"ph_1234567890","sizeBytes":248912}"""
        val parsed = LayoverApiClient.parseUploadRelayPhotoResponse(relayBody)
        assertEquals("ph_1234567890", parsed.transferId)
        assertEquals(248_912L, parsed.sizeBytes)

        val (avatarCode, avatarMsg) = LayoverApiClient.parseErrorCodeAndMessage(404, """{"error":"AVATAR_NOT_FOUND"}""")
        assertEquals("AVATAR_NOT_FOUND", avatarCode)
        assertTrue(avatarMsg.contains("photo", ignoreCase = true))

        val (relayCode, relayMsg) = LayoverApiClient.parseErrorCodeAndMessage(404, """{"error":"RELAY_MEDIA_NOT_FOUND"}""")
        assertEquals("RELAY_MEDIA_NOT_FOUND", relayCode)
        assertTrue(relayMsg.contains("relay", ignoreCase = true))
    }

    @Test(expected = IllegalArgumentException::class)
    fun apiClient_rejectsRelayPhotoUploadResponseMissingTransferId() {
        LayoverApiClient.parseUploadRelayPhotoResponse("""{"ok":true,"sizeBytes":100}""")
    }

    @Test
    fun photoTransportPolicy_prefersOnlineRelayAndFallsBackToHotspotOnlyOnFailureOrOffline() {
        // Online relay selected when authenticated, peer Online ID known, signaling registered, and not known offline
        assertEquals(
            PhotoTransportRoute.ONLINE_RELAY,
            OnlinePhotoTransferPolicy.selectInitialPhotoRoute(
                hasAuthToken = true,
                hasPeerOnlineKey = true,
                isSignalingRegistered = true,
                isPeerKnownOffline = false
            )
        )

        // Falls back to LocalOnlyHotspot when offline / unregistered / missing auth / missing online key / known offline
        assertEquals(
            PhotoTransportRoute.LOCAL_HOTSPOT_FALLBACK,
            OnlinePhotoTransferPolicy.selectInitialPhotoRoute(
                hasAuthToken = false,
                hasPeerOnlineKey = true,
                isSignalingRegistered = true
            )
        )
        assertEquals(
            PhotoTransportRoute.LOCAL_HOTSPOT_FALLBACK,
            OnlinePhotoTransferPolicy.selectInitialPhotoRoute(
                hasAuthToken = true,
                hasPeerOnlineKey = false,
                isSignalingRegistered = true
            )
        )
        assertEquals(
            PhotoTransportRoute.LOCAL_HOTSPOT_FALLBACK,
            OnlinePhotoTransferPolicy.selectInitialPhotoRoute(
                hasAuthToken = true,
                hasPeerOnlineKey = true,
                isSignalingRegistered = false
            )
        )
        assertEquals(
            PhotoTransportRoute.LOCAL_HOTSPOT_FALLBACK,
            OnlinePhotoTransferPolicy.selectInitialPhotoRoute(
                hasAuthToken = true,
                hasPeerOnlineKey = true,
                isSignalingRegistered = true,
                isPeerKnownOffline = true
            )
        )

        // Post-attempt fallback decision
        assertFalse(
            OnlinePhotoTransferPolicy.shouldFallbackToLocalHotspot(
                uploadSucceeded = true,
                signalingFrameSent = true,
                peerReportedOffline = false
            )
        )
        assertTrue(
            OnlinePhotoTransferPolicy.shouldFallbackToLocalHotspot(
                uploadSucceeded = false,
                signalingFrameSent = true,
                peerReportedOffline = false
            )
        )
        assertTrue(
            OnlinePhotoTransferPolicy.shouldFallbackToLocalHotspot(
                uploadSucceeded = true,
                signalingFrameSent = false,
                peerReportedOffline = false
            )
        )
        assertTrue(
            OnlinePhotoTransferPolicy.shouldFallbackToLocalHotspot(
                uploadSucceeded = true,
                signalingFrameSent = true,
                peerReportedOffline = true
            )
        )
    }

    @Test
    fun onlinePhotoRelayCryptoAndSignalingCodec_roundTripEndToEnd() {
        val originalPhotoBytes = ByteArray(2048) { idx -> ((idx * 17 + 3) and 0xFF).toByte() }
        val encryptedBlob = OnlineChatCrypto.encryptRelayPhotoBytes(originalPhotoBytes)
        assertEquals(32, encryptedBlob.keyBytes.size)
        assertEquals(12, encryptedBlob.ivBytes.size)
        assertFalse(encryptedBlob.ciphertext.contentEquals(originalPhotoBytes))

        val decryptedBytes = OnlineChatCrypto.decryptRelayPhotoBytes(
            ciphertext = encryptedBlob.ciphertext,
            keyB64 = encryptedBlob.keyB64,
            ivB64 = encryptedBlob.ivB64
        )
        assertArrayEquals(originalPhotoBytes, decryptedBytes)

        val relayPayload = OnlinePhotoRelayPayload(
            transferId = "ph_abcdef1234",
            keyB64 = encryptedBlob.keyB64,
            ivB64 = encryptedBlob.ivB64,
            messageId = "photo_ph_abcdef1234",
            sizeBytes = originalPhotoBytes.size.toLong(),
            mimeType = "image/jpeg",
            fileName = "ph_abcdef1234.jpg",
            timestampMillis = 1_733_560_100_000L,
            senderDeviceId = "dev_11223344",
            senderDisplayName = "Balaji"
        )
        val decodedPayload = OnlineChatCrypto.decodePhotoRelayPlaintextJson(
            OnlineChatCrypto.encodePhotoRelayPlaintextJson(relayPayload)
        )
        assertEquals(relayPayload, decodedPayload)

        val wireFrame = SignalingJsonCodec.encodeOnlineChatEnvelope(
            to = "alex_99",
            kind = OnlineChatEnvelopeKind.PHOTO_RELAY,
            msgId = relayPayload.messageId,
            ephemeralPublicKey = "EPH_PUB",
            senderIdentityPublicKey = "ID_PUB",
            iv = "IV_B64",
            ciphertext = "CT_B64"
        )
        // Simulate server adding "from" before relaying
        val forwardedJson = wireFrame.replaceFirst("{", """{"from":"balaji_07",""")
        val parsedEvent = SignalingJsonCodec.parseIncoming(forwardedJson)
        assertTrue(parsedEvent is SignalingEvent.OnlineChatEnvelope)
        val env = parsedEvent as SignalingEvent.OnlineChatEnvelope
        assertEquals(OnlineChatEnvelopeKind.PHOTO_RELAY, env.kind)
        assertEquals("balaji_07", env.from)
        assertEquals(relayPayload.messageId, env.msgId)
        assertNotNull(env.ciphertext)
    }

    @Test
    fun peerDpCacheStore_acceptsOnlineAvatarCachePathsAndRejectsLegacyUncropped() {
        assertTrue(PeerDpCacheStore.isCroppedPeerDpPath("/data/user/0/com.intj.layover/files/layover_avatars/alex_99.jpg"))
        assertTrue(PeerDpCacheStore.isCroppedPeerDpPath("/data/user/0/com.intj.layover/files/layover_dp_cache/dp_v2_peer_abc.jpg"))
        assertFalse(PeerDpCacheStore.isCroppedPeerDpPath("/data/user/0/com.intj.layover/files/layover_dp_cache/dp_legacy_peer.jpg"))
    }
}
