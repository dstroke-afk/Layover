package com.intj.layover

import com.intj.layover.calling.AnswerVerifyResult
import com.intj.layover.calling.CallMediaType
import com.intj.layover.calling.InviteVerifyResult
import com.intj.layover.calling.OneWayVideoCallPolicy
import com.intj.layover.calling.PendingOutgoingHandshake
import com.intj.layover.calling.SignalingEvent
import com.intj.layover.calling.SignalingJsonCodec
import com.intj.layover.calling.SignalingTypes
import com.intj.layover.calling.VideoSurfaceBindingCoordinator
import com.intj.layover.calling.VoiceCallE2eeHandshake
import com.intj.layover.calling.VoiceCallPhase
import com.intj.layover.calling.VoiceCallRole
import com.intj.layover.calling.VoiceCallUiState
import com.intj.layover.calling.WebRtcVoiceEngine
import com.intj.layover.calling.X25519Crypto
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.webrtc.PeerConnection
import org.webrtc.RtpTransceiver
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class VideoCallSprint2Test {

    private data class TestKeyPair(val pubB64: String, val privB64: String)

    private fun generateIdentity(): TestKeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val enc = Base64.getEncoder()
        return TestKeyPair(
            pubB64 = enc.encodeToString(kp.public.encoded),
            privB64 = enc.encodeToString(kp.private.encoded)
        )
    }

    private fun sampleTwoWayVideoOfferSdp(): String = """
        v=0
        o=- 111111 2 IN IP4 127.0.0.1
        s=-
        t=0 0
        m=audio 9 UDP/TLS/RTP/SAVPF 111
        c=IN IP4 0.0.0.0
        a=fingerprint:sha-256 AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99
        a=sendrecv
        m=video 9 UDP/TLS/RTP/SAVPF 96
        c=IN IP4 0.0.0.0
        a=fingerprint:sha-256 AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99
        a=sendrecv
    """.trimIndent()

    private fun sampleTwoWayVideoAnswerSdp(): String = """
        v=0
        o=- 222222 2 IN IP4 127.0.0.1
        s=-
        t=0 0
        m=audio 9 UDP/TLS/RTP/SAVPF 111
        c=IN IP4 0.0.0.0
        a=fingerprint:sha-256 11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00
        a=sendrecv
        m=video 9 UDP/TLS/RTP/SAVPF 96
        c=IN IP4 0.0.0.0
        a=fingerprint:sha-256 11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00
        a=sendrecv
    """.trimIndent()

    @Test
    fun twoWayVideoPolicyEnforcesSendRecvAndRemoteMainVsLocalPipSeparation() {
        // Two-way video call: BOTH caller and receiver/callee capture local front camera
        assertTrue(OneWayVideoCallPolicy.shouldCaptureLocalCamera(VoiceCallRole.CALLER, CallMediaType.VIDEO_ONE_WAY))
        assertTrue(OneWayVideoCallPolicy.shouldCaptureLocalCamera(VoiceCallRole.CALLEE, CallMediaType.VIDEO_ONE_WAY))

        // Two-way video call: BOTH caller and receiver/callee receive remote video
        assertTrue(OneWayVideoCallPolicy.shouldReceiveRemoteVideo(VoiceCallRole.CALLER, CallMediaType.VIDEO_ONE_WAY))
        assertTrue(OneWayVideoCallPolicy.shouldReceiveRemoteVideo(VoiceCallRole.CALLEE, CallMediaType.VIDEO_ONE_WAY))

        // Enforced UNIFIED_PLAN video transceiver directions: SEND_RECV on both sides
        assertEquals(
            RtpTransceiver.RtpTransceiverDirection.SEND_RECV,
            OneWayVideoCallPolicy.expectedVideoTransceiverDirection(VoiceCallRole.CALLER, CallMediaType.VIDEO_ONE_WAY)
        )
        assertEquals(
            RtpTransceiver.RtpTransceiverDirection.SEND_RECV,
            OneWayVideoCallPolicy.expectedVideoTransceiverDirection(VoiceCallRole.CALLEE, CallMediaType.VIDEO_ONE_WAY)
        )

        // SDP OfferToReceiveVideo constraints: true on both sides for video calls
        assertTrue(OneWayVideoCallPolicy.shouldOfferToReceiveVideo(VoiceCallRole.CALLER, CallMediaType.VIDEO_ONE_WAY))
        assertTrue(OneWayVideoCallPolicy.shouldOfferToReceiveVideo(VoiceCallRole.CALLEE, CallMediaType.VIDEO_ONE_WAY))

        // Main remote surface strictly binds remote track (never local camera) on both caller & callee
        assertEquals(
            "caller_remote_track",
            OneWayVideoCallPolicy.resolveMainRemoteTrack(
                mediaType = CallMediaType.VIDEO_ONE_WAY,
                role = VoiceCallRole.CALLEE,
                callPhase = VoiceCallPhase.CONNECTED,
                remoteTrack = "caller_remote_track"
            )
        )
        assertEquals(
            "callee_remote_track",
            OneWayVideoCallPolicy.resolveMainRemoteTrack(
                mediaType = CallMediaType.VIDEO_ONE_WAY,
                role = VoiceCallRole.CALLER,
                callPhase = VoiceCallPhase.CONNECTED,
                remoteTrack = "callee_remote_track"
            )
        )
        // Main remote surface stays null while ringing or when remote track hasn't arrived yet
        assertNull(
            OneWayVideoCallPolicy.resolveMainRemoteTrack<String>(
                mediaType = CallMediaType.VIDEO_ONE_WAY,
                role = VoiceCallRole.CALLER,
                callPhase = VoiceCallPhase.OUTGOING_RINGING,
                remoteTrack = "callee_remote_track"
            )
        )
        assertNull(
            OneWayVideoCallPolicy.resolveMainRemoteTrack<String>(
                mediaType = CallMediaType.VIDEO_ONE_WAY,
                role = VoiceCallRole.CALLEE,
                callPhase = VoiceCallPhase.CONNECTED,
                remoteTrack = null
            )
        )
        // Dedicated local PiP binds local front camera track cleanly on both sides
        assertEquals(
            "callee_local_cam",
            OneWayVideoCallPolicy.resolveLocalPreviewTrack(
                mediaType = CallMediaType.VIDEO_ONE_WAY,
                role = VoiceCallRole.CALLEE,
                callPhase = VoiceCallPhase.CONNECTED,
                localTrack = "callee_local_cam"
            )
        )
        assertEquals(
            "caller_local_cam",
            OneWayVideoCallPolicy.resolveLocalPreviewTrack(
                mediaType = CallMediaType.VIDEO_ONE_WAY,
                role = VoiceCallRole.CALLER,
                callPhase = VoiceCallPhase.OUTGOING_RINGING,
                localTrack = "caller_local_cam"
            )
        )

        // Audio-only calls never capture or receive video
        assertFalse(OneWayVideoCallPolicy.shouldCaptureLocalCamera(VoiceCallRole.CALLER, CallMediaType.AUDIO))
        assertFalse(OneWayVideoCallPolicy.shouldCaptureLocalCamera(VoiceCallRole.CALLEE, CallMediaType.AUDIO))
        assertFalse(OneWayVideoCallPolicy.shouldReceiveRemoteVideo(VoiceCallRole.CALLER, CallMediaType.AUDIO))
        assertFalse(OneWayVideoCallPolicy.shouldReceiveRemoteVideo(VoiceCallRole.CALLEE, CallMediaType.AUDIO))
        assertNull(OneWayVideoCallPolicy.expectedVideoTransceiverDirection(VoiceCallRole.CALLER, CallMediaType.AUDIO))
        assertNull(OneWayVideoCallPolicy.expectedVideoTransceiverDirection(VoiceCallRole.CALLEE, CallMediaType.AUDIO))
        assertNull(
            OneWayVideoCallPolicy.resolveMainRemoteTrack(
                mediaType = CallMediaType.AUDIO,
                role = VoiceCallRole.CALLEE,
                callPhase = VoiceCallPhase.CONNECTED,
                remoteTrack = "caller_remote_track"
            )
        )
        assertNull(
            OneWayVideoCallPolicy.resolveLocalPreviewTrack(
                mediaType = CallMediaType.AUDIO,
                role = VoiceCallRole.CALLEE,
                callPhase = VoiceCallPhase.CONNECTED,
                localTrack = "callee_local_cam"
            )
        )
    }

    @Test
    fun sdpVideoDirectionAndMediaTypeInferenceWorkForTwoWayVideo() {
        val offerSdp = sampleTwoWayVideoOfferSdp()
        val answerSdp = sampleTwoWayVideoAnswerSdp()

        assertTrue(OneWayVideoCallPolicy.sdpContainsVideoSection(offerSdp))
        assertEquals("sendrecv", OneWayVideoCallPolicy.extractVideoSectionDirection(offerSdp))
        assertEquals("sendrecv", OneWayVideoCallPolicy.extractVideoSectionDirection(answerSdp))

        // Explicit wire values
        assertEquals(CallMediaType.VIDEO_ONE_WAY, CallMediaType.fromWireValue("VIDEO_ONE_WAY"))
        assertEquals(CallMediaType.VIDEO_ONE_WAY, CallMediaType.fromWireValue("video"))
        assertEquals(CallMediaType.AUDIO, CallMediaType.fromWireValue("AUDIO"))

        // Fallback inference from SDP when relay omits call_media_type
        assertEquals(CallMediaType.VIDEO_ONE_WAY, CallMediaType.fromWireValue(null, sdpFallback = offerSdp))
        assertEquals(
            CallMediaType.AUDIO,
            CallMediaType.fromWireValue(null, sdpFallback = "v=0\nm=audio 9 UDP/TLS/RTP/SAVPF 111\n")
        )
    }

    @Test
    fun unifiedMuteTogglesIdenticallyInAudioAndOneWayVideoCalls() {
        val audioState = VoiceCallUiState(
            callPhase = VoiceCallPhase.CONNECTED,
            callMediaType = CallMediaType.AUDIO,
            callRole = VoiceCallRole.CALLER,
            remotePeerName = "Samira",
            isMuted = false
        )
        val audioMuted = OneWayVideoCallPolicy.toggleUnifiedMute(audioState)
        assertTrue(audioMuted.isMuted)
        assertEquals(CallMediaType.AUDIO, audioMuted.callMediaType)
        assertEquals(VoiceCallRole.CALLER, audioMuted.callRole)

        val audioUnmuted = OneWayVideoCallPolicy.toggleUnifiedMute(audioMuted)
        assertFalse(audioUnmuted.isMuted)

        val videoCallerState = VoiceCallUiState(
            callPhase = VoiceCallPhase.CONNECTED,
            callMediaType = CallMediaType.VIDEO_ONE_WAY,
            callRole = VoiceCallRole.CALLER,
            remotePeerName = "Samira",
            isMuted = false
        )
        val videoCallerMuted = OneWayVideoCallPolicy.toggleUnifiedMute(videoCallerState)
        assertTrue(videoCallerMuted.isMuted)
        assertEquals(CallMediaType.VIDEO_ONE_WAY, videoCallerMuted.callMediaType)
        assertEquals(VoiceCallRole.CALLER, videoCallerMuted.callRole)
        assertFalse(OneWayVideoCallPolicy.toggleUnifiedMute(videoCallerMuted).isMuted)

        val videoReceiverState = VoiceCallUiState(
            callPhase = VoiceCallPhase.CONNECTED,
            callMediaType = CallMediaType.VIDEO_ONE_WAY,
            callRole = VoiceCallRole.CALLEE,
            remotePeerName = "Balaji",
            isMuted = false
        )
        val videoReceiverMuted = OneWayVideoCallPolicy.toggleUnifiedMute(videoReceiverState)
        assertTrue(videoReceiverMuted.isMuted)
        assertEquals(CallMediaType.VIDEO_ONE_WAY, videoReceiverMuted.callMediaType)
        assertEquals(VoiceCallRole.CALLEE, videoReceiverMuted.callRole)
        assertFalse(OneWayVideoCallPolicy.toggleUnifiedMute(videoReceiverMuted).isMuted)
    }

    @Test
    fun incomingCallPageAnswerAndDeclineTransitionsPreserveOrResetStateCleanly() {
        val sampleAvatar = byteArrayOf(1, 2, 3, 4)
        val sampleCroppedPath = "/tmp/dp_v2_peer_abcdef.jpg"
        val incomingVideoState = VoiceCallUiState(
            callPhase = VoiceCallPhase.INCOMING_RINGING,
            callMediaType = CallMediaType.VIDEO_ONE_WAY,
            callRole = VoiceCallRole.CALLEE,
            remotePeerName = "Balaji",
            remotePeerAvatarBytes = sampleAvatar,
            remotePeerCroppedAvatarPath = sampleCroppedPath,
            isKeyVerified = true,
            statusBanner = "Incoming verified E2EE video call"
        )

        // Answer transitions INCOMING_RINGING -> CONNECTING while keeping VIDEO_ONE_WAY + CALLEE + peer avatar
        val answered = OneWayVideoCallPolicy.transitionOnIncomingAnswer(incomingVideoState)
        assertEquals(VoiceCallPhase.CONNECTING, answered.callPhase)
        assertEquals(CallMediaType.VIDEO_ONE_WAY, answered.callMediaType)
        assertEquals(VoiceCallRole.CALLEE, answered.callRole)
        assertEquals("Balaji", answered.remotePeerName)
        assertArrayEquals(sampleAvatar, answered.remotePeerAvatarBytes)
        assertEquals(sampleCroppedPath, answered.remotePeerCroppedAvatarPath)
        assertTrue(answered.isKeyVerified)

        // Decline transitions INCOMING_RINGING -> IDLE and resets call state & peer avatar cleanly
        val declined = OneWayVideoCallPolicy.transitionOnIncomingDecline(incomingVideoState)
        assertEquals(VoiceCallPhase.IDLE, declined.callPhase)
        assertEquals(CallMediaType.AUDIO, declined.callMediaType)
        assertNull(declined.callRole)
        assertNull(declined.remotePeerName)
        assertNull(declined.remotePeerAvatarBytes)
        assertNull(declined.remotePeerCroppedAvatarPath)
        assertFalse(declined.isMuted)
        assertFalse(declined.isKeyVerified)
        assertEquals("Call declined.", declined.statusBanner)

        // VoiceCallUiState value equality compares avatar ByteArray content properly
        val equalState = incomingVideoState.copy(remotePeerAvatarBytes = byteArrayOf(1, 2, 3, 4))
        assertEquals(incomingVideoState, equalState)
        assertEquals(incomingVideoState.hashCode(), equalState.hashCode())

        // Non-incoming states are untouched by incoming-specific transitions
        val idle = VoiceCallUiState(callPhase = VoiceCallPhase.IDLE)
        assertEquals(idle, OneWayVideoCallPolicy.transitionOnIncomingAnswer(idle))
        assertEquals(idle, OneWayVideoCallPolicy.transitionOnIncomingDecline(idle))
    }

    @Test
    fun oneWayVideoInviteSignalingAndSprint1E2eeHandshakeStayVerifiedEndToEnd() {
        val callerId = generateIdentity()
        val calleeId = generateIdentity()
        val offerSdp = sampleTwoWayVideoOfferSdp()
        val answerSdp = sampleTwoWayVideoAnswerSdp()

        val pending = PendingOutgoingHandshake(
            callId = VoiceCallE2eeHandshake.generateCallId(),
            callerOnlineKey = "balajie_112233",
            calleeOnlineKey = "samira_445566",
            callerIdentityPublicKeyBase64 = callerId.pubB64,
            callerEphemeralKeyPair = X25519Crypto.generateKeyPair(),
            pinnedCalleeIdentityPublicKeyBase64 = calleeId.pubB64
        )
        val invitePayload = VoiceCallE2eeHandshake.signInvite(pending, callerId.privB64, offerSdp)

        val encodedInvite = SignalingJsonCodec.encodeCallInvite(
            to = "samira_445566",
            sdp = offerSdp,
            callerUsername = "Balaji",
            e2ee = invitePayload,
            callMediaType = CallMediaType.VIDEO_ONE_WAY
        )

        // Simulate signaling server stripping all unknown top-level keys (relaying only type/from/sdp)
        val strippedServerFrame = JSONObject().apply {
            put("type", SignalingTypes.CALL_INVITE)
            put("from", "balajie_112233")
            put("sdp", JSONObject(encodedInvite).getString("sdp"))
        }.toString()

        val parsedInvite = SignalingJsonCodec.parseIncoming(strippedServerFrame) as? SignalingEvent.CallInvite
        assertNotNull(parsedInvite)
        assertEquals(CallMediaType.VIDEO_ONE_WAY, parsedInvite!!.callMediaType)
        assertEquals(invitePayload, parsedInvite.e2ee)
        assertFalse(parsedInvite.sdp.contains("x-layover-e2ee"))

        val verifiedInvite = VoiceCallE2eeHandshake.verifyInvite(
            callerOnlineKey = parsedInvite.from,
            calleeOnlineKey = "samira_445566",
            offerSdp = parsedInvite.sdp,
            payload = parsedInvite.e2ee,
            pinnedCallerIdentityPublicKeyBase64 = callerId.pubB64
        )
        assertTrue(verifiedInvite is InviteVerifyResult.Verified)

        val signedAnswer = VoiceCallE2eeHandshake.signAnswerAndDeriveKeys(
            verifiedInvite = (verifiedInvite as InviteVerifyResult.Verified).invite,
            localCalleeIdentityPublicKeyBase64 = calleeId.pubB64,
            localCalleeIdentityPrivateKeyBase64 = calleeId.privB64,
            answerSdp = answerSdp
        )

        val answerResult = VoiceCallE2eeHandshake.verifyAnswerAndDeriveKeys(
            pendingHandshake = pending,
            answerSdp = answerSdp,
            payload = signedAnswer.payload
        )
        assertTrue(answerResult is AnswerVerifyResult.Verified)
        val callerKeys = (answerResult as AnswerVerifyResult.Verified).mediaKeys
        assertArrayEquals(signedAnswer.mediaKeys.callerToCalleeKey, callerKeys.callerToCalleeKey)
        assertArrayEquals(signedAnswer.mediaKeys.calleeToCallerKey, callerKeys.calleeToCallerKey)
        assertEquals(signedAnswer.mediaKeys.safetyCode, callerKeys.safetyCode)
    }

    @Test
    fun signalFailedOnCallHangupAndMidCallIceDoesNotAbortActiveCall() {
        // SIGNAL_FAILED on CALL_HANGUP must never abort a call regardless of phase
        for (phase in VoiceCallPhase.entries) {
            assertFalse(
                "Expected CALL_HANGUP failure not to abort in phase=$phase",
                OneWayVideoCallPolicy.shouldAbortCallOnSignalFailed(SignalingTypes.CALL_HANGUP, phase)
            )
        }

        // Transient ICE_CANDIDATE delivery failure while CONNECTING/CONNECTED must not tear down the call
        assertFalse(
            OneWayVideoCallPolicy.shouldAbortCallOnSignalFailed(
                SignalingTypes.ICE_CANDIDATE,
                VoiceCallPhase.CONNECTING
            )
        )
        assertFalse(
            OneWayVideoCallPolicy.shouldAbortCallOnSignalFailed(
                SignalingTypes.ICE_CANDIDATE,
                VoiceCallPhase.CONNECTED
            )
        )

        // Setup failures (CALL_INVITE / CALL_ANSWER / OUTGOING_RINGING) should still abort
        assertTrue(
            OneWayVideoCallPolicy.shouldAbortCallOnSignalFailed(
                SignalingTypes.CALL_INVITE,
                VoiceCallPhase.OUTGOING_RINGING
            )
        )
        assertTrue(
            OneWayVideoCallPolicy.shouldAbortCallOnSignalFailed(
                SignalingTypes.CALL_ANSWER,
                VoiceCallPhase.CONNECTING
            )
        )
        assertTrue(
            OneWayVideoCallPolicy.shouldAbortCallOnSignalFailed(
                "",
                VoiceCallPhase.OUTGOING_RINGING
            )
        )
    }

    @Test
    fun transientIceDisconnectedDoesNotImmediatelyAbortCallUnlikeFailed() {
        assertFalse(OneWayVideoCallPolicy.shouldAbortImmediatelyOnIceState(PeerConnection.IceConnectionState.NEW))
        assertFalse(OneWayVideoCallPolicy.shouldAbortImmediatelyOnIceState(PeerConnection.IceConnectionState.CHECKING))
        assertFalse(OneWayVideoCallPolicy.shouldAbortImmediatelyOnIceState(PeerConnection.IceConnectionState.CONNECTED))
        assertFalse(OneWayVideoCallPolicy.shouldAbortImmediatelyOnIceState(PeerConnection.IceConnectionState.COMPLETED))
        assertFalse(OneWayVideoCallPolicy.shouldAbortImmediatelyOnIceState(PeerConnection.IceConnectionState.DISCONNECTED))
        assertFalse(OneWayVideoCallPolicy.shouldAbortImmediatelyOnIceState(PeerConnection.IceConnectionState.CLOSED))
        assertTrue(OneWayVideoCallPolicy.shouldAbortImmediatelyOnIceState(PeerConnection.IceConnectionState.FAILED))
    }

    @Test
    fun remoteVideoTrackRetentionAndForegroundRebindPreserveActiveCallState() {
        val activeCallerVideoState = VoiceCallUiState(
            callPhase = VoiceCallPhase.CONNECTED,
            callMediaType = CallMediaType.VIDEO_ONE_WAY,
            callRole = VoiceCallRole.CALLER,
            remotePeerName = "Samira",
            hasRemoteVideoTrack = true,
            foregroundRebindGeneration = 0
        )

        val reboundState = activeCallerVideoState.copy(
            foregroundRebindGeneration = activeCallerVideoState.foregroundRebindGeneration + 1
        )
        assertEquals(VoiceCallPhase.CONNECTED, reboundState.callPhase)
        assertEquals(CallMediaType.VIDEO_ONE_WAY, reboundState.callMediaType)
        assertEquals(VoiceCallRole.CALLER, reboundState.callRole)
        assertTrue(reboundState.hasRemoteVideoTrack)
        assertEquals(1, reboundState.foregroundRebindGeneration)

        val incomingWithRemoteVideoFlag = VoiceCallUiState(
            callPhase = VoiceCallPhase.INCOMING_RINGING,
            callMediaType = CallMediaType.VIDEO_ONE_WAY,
            callRole = VoiceCallRole.CALLEE,
            remotePeerName = "Balaji",
            hasRemoteVideoTrack = true
        )
        val declined = OneWayVideoCallPolicy.transitionOnIncomingDecline(incomingWithRemoteVideoFlag)
        assertFalse(declined.hasRemoteVideoTrack)
        assertEquals(VoiceCallPhase.IDLE, declined.callPhase)
    }

    @Test
    fun videoSurfaceBindingCoordinatorAttachesOnlyAfterInitAndLayoutAndReattachesCleanly() {
        val events = mutableListOf<String>()
        var initCount = 0
        var releaseCount = 0
        var addSinkCount = 0
        var removeSinkCount = 0
        var enableCount = 0

        val coordinator = VideoSurfaceBindingCoordinator<String, String>(
            onInitRenderer = { renderer, egl ->
                initCount++
                events.add("init:$renderer:$egl")
                true
            },
            onReleaseRenderer = { renderer ->
                releaseCount++
                events.add("release:$renderer")
            },
            onEnableTrack = { track ->
                enableCount++
                events.add("enable:$track")
            },
            onAddSink = { track, renderer ->
                addSinkCount++
                events.add("addSink:$track->$renderer")
            },
            onRemoveSink = { track, renderer ->
                removeSinkCount++
                events.add("removeSink:$track->$renderer")
            }
        )

        // Track arrives before renderer is initialized or laid out -> must NOT attach yet
        coordinator.setVideoTrack("remote_video_track")
        assertNull(coordinator.currentAttachedTrack)
        assertEquals(0, addSinkCount)

        // Renderer is bound & initialized, but SurfaceView is not laid out/visible yet -> still must NOT attach
        assertTrue(coordinator.bindRenderer("renderer_1", "egl_ctx_1"))
        assertTrue(coordinator.isInitialized)
        assertNull(coordinator.currentAttachedTrack)
        assertEquals(0, addSinkCount)

        // Surface becomes visible & laid out -> must enable track and attach sink exactly once
        coordinator.setViewReady(true)
        assertEquals("remote_video_track", coordinator.currentAttachedTrack)
        assertEquals(1, enableCount)
        assertEquals(1, addSinkCount)
        assertEquals(0, removeSinkCount)

        // App moves to background (surfaceDestroyed) -> detaches sink cleanly without releasing track/renderer
        coordinator.setViewReady(false)
        assertNull(coordinator.currentAttachedTrack)
        assertEquals(1, removeSinkCount)
        assertEquals(0, releaseCount)

        // App returns to foreground (surfaceCreated) -> re-attaches active track cleanly
        coordinator.setViewReady(true)
        assertEquals("remote_video_track", coordinator.currentAttachedTrack)
        assertEquals(2, addSinkCount)
        assertEquals(1, removeSinkCount)

        // Dispose is idempotent (calling release twice must NOT double-release renderer or double-remove sink)
        coordinator.release()
        coordinator.release()
        assertNull(coordinator.currentAttachedTrack)
        assertEquals(2, removeSinkCount)
        assertEquals(1, releaseCount)
        assertTrue(coordinator.isReleased)
        assertEquals(1, initCount)
        assertTrue(events.indexOf("init:renderer_1:egl_ctx_1") < events.indexOf("addSink:remote_video_track->renderer_1"))
    }

    @Test
    fun videoSurfaceBindingCoordinatorReinitializesAcrossLifecycleWithoutDoubleReleaseOrSinkLeaks() {
        var initCount = 0
        var releaseCount = 0
        var activeSinks = 0
        val initContexts = mutableListOf<Any>()

        val coordinator = VideoSurfaceBindingCoordinator<String, String>(
            onInitRenderer = { _, egl ->
                initCount++
                initContexts.add(egl)
                true
            },
            onReleaseRenderer = { releaseCount++ },
            onEnableTrack = {},
            onAddSink = { _, _ -> activeSinks++ },
            onRemoveSink = { _, _ -> activeSinks-- }
        )

        // Initial bind on foreground start
        coordinator.bindRenderer("renderer_A", "egl_1")
        coordinator.setViewReady(true)
        coordinator.setVideoTrack("local_front_cam_track")
        assertEquals(1, activeSinks)
        assertEquals(1, initCount)
        assertEquals(0, releaseCount)

        // Foreground rebind with a new EglBase context re-initializes renderer cleanly with zero leaked sinks
        assertTrue(coordinator.rebindForForeground("egl_2"))
        assertEquals(2, initCount)
        assertEquals(1, releaseCount)
        assertEquals(1, activeSinks)
        assertEquals(listOf<Any>("egl_1", "egl_2"), initContexts)

        // Recreated SurfaceViewRenderer instance detaches old sink, releases old renderer once, and attaches new one
        assertTrue(coordinator.bindRenderer("renderer_B", "egl_2"))
        assertEquals(3, initCount)
        assertEquals(2, releaseCount)
        assertEquals(1, activeSinks)

        // Final release leaves zero active sinks and releases renderer_B once
        coordinator.release()
        coordinator.release()
        assertEquals(0, activeSinks)
        assertEquals(3, releaseCount)
    }

    @Test
    fun signalFailedPeerOfflineOnCallHangupIsParsedAndNonFatal() {
        val raw = JSONObject().apply {
            put("type", SignalingTypes.SIGNAL_FAILED)
            put("to", "samira_445566")
            put("signalType", SignalingTypes.CALL_HANGUP)
            put("reason", SignalingTypes.REASON_PEER_OFFLINE)
        }.toString()

        val parsed = SignalingJsonCodec.parseIncoming(raw) as? SignalingEvent.SignalFailed
        assertNotNull(parsed)
        assertTrue(parsed!!.isPeerOffline)
        assertEquals(SignalingTypes.CALL_HANGUP, parsed.signalType)
        assertFalse(
            OneWayVideoCallPolicy.shouldAbortCallOnSignalFailed(
                parsed.signalType,
                VoiceCallPhase.CONNECTED
            )
        )
        assertFalse(
            OneWayVideoCallPolicy.shouldAbortCallOnSignalFailed(
                parsed.signalType,
                VoiceCallPhase.IDLE
            )
        )
    }

    @Test
    fun disposedRtpReceiverGuardAndReceiverScanDeduplicationPreventCrashAndVideoDisposal() {
        var capturedError: Throwable? = null
        val disposedIdResult: String? = WebRtcVoiceEngine.safeNativeCall(
            onFailure = { capturedError = it }
        ) {
            throw IllegalStateException("RtpReceiver has been disposed.")
        }
        assertNull(disposedIdResult)
        assertTrue(capturedError is IllegalStateException)

        val liveIdResult = WebRtcVoiceEngine.safeNativeCall { "receiver_audio_0" }
        assertEquals("receiver_audio_0", liveIdResult)

        // Audio-only call: once audio receiver cryptor is attached, NO further scan is needed.
        assertFalse(
            WebRtcVoiceEngine.needsReceiverScan(
                role = VoiceCallRole.CALLEE,
                mediaType = CallMediaType.AUDIO,
                hasAudioCryptorAndId = true,
                hasVideoCryptorAndTrack = false
            )
        )

        // Two-way video call: BOTH caller and callee scan until BOTH audio AND remote video
        // receiver cryptor/track are attached, then stop scanning so WebRTC never disposes the retained VideoTrack.
        assertTrue(
            WebRtcVoiceEngine.needsReceiverScan(
                role = VoiceCallRole.CALLEE,
                mediaType = CallMediaType.VIDEO_ONE_WAY,
                hasAudioCryptorAndId = true,
                hasVideoCryptorAndTrack = false
            )
        )
        assertFalse(
            WebRtcVoiceEngine.needsReceiverScan(
                role = VoiceCallRole.CALLEE,
                mediaType = CallMediaType.VIDEO_ONE_WAY,
                hasAudioCryptorAndId = true,
                hasVideoCryptorAndTrack = true
            )
        )
        assertTrue(
            WebRtcVoiceEngine.needsReceiverScan(
                role = VoiceCallRole.CALLER,
                mediaType = CallMediaType.VIDEO_ONE_WAY,
                hasAudioCryptorAndId = true,
                hasVideoCryptorAndTrack = false
            )
        )
        assertFalse(
            WebRtcVoiceEngine.needsReceiverScan(
                role = VoiceCallRole.CALLER,
                mediaType = CallMediaType.VIDEO_ONE_WAY,
                hasAudioCryptorAndId = true,
                hasVideoCryptorAndTrack = true
            )
        )
    }
}
