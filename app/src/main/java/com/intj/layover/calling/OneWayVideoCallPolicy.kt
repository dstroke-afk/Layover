package com.intj.layover.calling

import org.webrtc.RtpTransceiver
import java.util.Locale

/**
 * Media mode for Layover online WebRTC calls.
 * - [AUDIO]: Two-way encrypted voice only.
 * - [VIDEO_ONE_WAY]: Two-way encrypted voice + two-way front-camera video (wire value retained for
 *   signaling compatibility).
 */
enum class CallMediaType(val wireValue: String) {
    AUDIO("AUDIO"),
    VIDEO_ONE_WAY("VIDEO_ONE_WAY");

    val isVideo: Boolean
        get() = this == VIDEO_ONE_WAY

    companion object {
        fun fromWireValue(raw: String?, sdpFallback: String? = null): CallMediaType {
            val normalized = raw?.trim()?.uppercase(Locale.ROOT).orEmpty()
            return when (normalized) {
                "VIDEO_ONE_WAY", "VIDEO", "VIDEO_TWO_WAY" -> VIDEO_ONE_WAY
                "AUDIO" -> AUDIO
                else -> if (!sdpFallback.isNullOrBlank() && OneWayVideoCallPolicy.sdpContainsVideoSection(sdpFallback)) {
                    VIDEO_ONE_WAY
                } else {
                    AUDIO
                }
            }
        }
    }
}

/**
 * Pure policy rules for Layover two-way front-camera video calling (both caller and receiver send
 * their front camera and display the remote peer's video on the main surface), incoming
 * Answer/Decline transitions, and unified audio mute across audio & video calls.
 */
object OneWayVideoCallPolicy {

    /**
     * Both caller and receiver/callee capture and send front-camera video during a video call
     * ([CallMediaType.VIDEO_ONE_WAY]); audio-only calls never open the camera.
     */
    fun shouldCaptureLocalCamera(role: VoiceCallRole, mediaType: CallMediaType): Boolean {
        return mediaType.isVideo
    }

    /**
     * Both caller and receiver/callee subscribe to and render incoming remote video on their main
     * surface during a video call ([CallMediaType.VIDEO_ONE_WAY]); audio-only calls never receive video.
     */
    fun shouldReceiveRemoteVideo(role: VoiceCallRole, mediaType: CallMediaType): Boolean {
        return mediaType.isVideo
    }

    /**
     * Returns the enforced WebRTC UNIFIED_PLAN video transceiver direction:
     * - Caller & Receiver/Callee in video call: `SEND_RECV`
     * - Audio-only call: `null` (no video transceiver)
     */
    fun expectedVideoTransceiverDirection(
        role: VoiceCallRole,
        mediaType: CallMediaType
    ): RtpTransceiver.RtpTransceiverDirection? {
        if (!mediaType.isVideo) return null
        return RtpTransceiver.RtpTransceiverDirection.SEND_RECV
    }

    /**
     * SDP `OfferToReceiveVideo` constraint:
     * - `true` on both caller and receiver/callee for video calls (`SEND_RECV`).
     * - `false` for audio-only calls.
     */
    fun shouldOfferToReceiveVideo(role: VoiceCallRole, mediaType: CallMediaType): Boolean {
        return shouldReceiveRemoteVideo(role, mediaType)
    }

    /**
     * Resolves which track belongs in the main full-screen remote surface.
     * The main remote surface NEVER binds the local camera track as a fallback.
     */
    fun <T> resolveMainRemoteTrack(
        mediaType: CallMediaType,
        role: VoiceCallRole?,
        callPhase: VoiceCallPhase,
        remoteTrack: T?
    ): T? {
        if (!mediaType.isVideo || role == null) return null
        if (!shouldReceiveRemoteVideo(role, mediaType)) return null
        if (callPhase == VoiceCallPhase.IDLE ||
            callPhase == VoiceCallPhase.INCOMING_RINGING ||
            callPhase == VoiceCallPhase.OUTGOING_RINGING
        ) {
            return null
        }
        return remoteTrack
    }

    /**
     * Resolves the local front-camera self-preview track (for the dedicated PiP overlay only).
     */
    fun <T> resolveLocalPreviewTrack(
        mediaType: CallMediaType,
        role: VoiceCallRole?,
        callPhase: VoiceCallPhase,
        localTrack: T?
    ): T? {
        if (!mediaType.isVideo || role == null) return null
        if (!shouldCaptureLocalCamera(role, mediaType)) return null
        if (callPhase == VoiceCallPhase.IDLE || callPhase == VoiceCallPhase.INCOMING_RINGING) {
            return null
        }
        return localTrack
    }

    /**
     * Checks whether an SDP string declares a video media section (`m=video`).
     */
    fun sdpContainsVideoSection(sdp: String): Boolean {
        return sdp.lineSequence().any { line ->
            line.trim().startsWith("m=video ", ignoreCase = true)
        }
    }

    /**
     * Extracts the media direction attribute (`sendonly`, `recvonly`, `sendrecv`, `inactive`) of
     * the first `m=video` section in [sdp], or `null` if no video section exists.
     */
    fun extractVideoSectionDirection(sdp: String): String? {
        var inVideoSection = false
        for (rawLine in sdp.lineSequence()) {
            val line = rawLine.trim().lowercase(Locale.ROOT)
            if (line.startsWith("m=")) {
                inVideoSection = line.startsWith("m=video ")
                continue
            }
            if (inVideoSection) {
                when (line) {
                    "a=sendonly", "a=recvonly", "a=sendrecv", "a=inactive" -> {
                        return line.removePrefix("a=")
                    }
                }
            }
        }
        return if (inVideoSection) "sendrecv" else null
    }

    /**
     * Pure unified mute state transition: toggles [VoiceCallUiState.isMuted] identically for both
     * audio-only and one-way video calls without altering call media type or role.
     */
    fun toggleUnifiedMute(state: VoiceCallUiState): VoiceCallUiState {
        return state.copy(isMuted = !state.isMuted)
    }

    /**
     * Pure state transition when the receiver taps **Answer** on the dedicated incoming call page.
     */
    fun transitionOnIncomingAnswer(state: VoiceCallUiState): VoiceCallUiState {
        if (state.callPhase != VoiceCallPhase.INCOMING_RINGING) return state
        return state.copy(
            callPhase = VoiceCallPhase.CONNECTING,
            isKeyVerified = true,
            statusBanner = if (state.callMediaType.isVideo) {
                "Connecting verified one-way video call..."
            } else {
                "Establishing frame-encrypted audio..."
            },
            isPeerOfflineError = false
        )
    }

    /**
     * Pure state transition when the receiver taps **Decline** on the dedicated incoming call page.
     */
    fun transitionOnIncomingDecline(state: VoiceCallUiState): VoiceCallUiState {
        if (state.callPhase != VoiceCallPhase.INCOMING_RINGING) return state
        return state.copy(
            callPhase = VoiceCallPhase.IDLE,
            callMediaType = CallMediaType.AUDIO,
            callRole = null,
            remotePeerName = null,
            remotePeerAvatarBytes = null,
            remotePeerCroppedAvatarPath = null,
            isMuted = false,
            isSpeakerOn = false,
            callConnectedAtMillis = null,
            iceRouteLabel = null,
            isKeyVerified = false,
            isFrameEncryptionActive = false,
            hasRemoteVideoTrack = false,
            safetyCode = null,
            statusBanner = "Call declined.",
            isPeerOfflineError = false
        )
    }

    /**
     * Determines whether a server `SIGNAL_FAILED` frame should tear down the current call.
     * - NEVER tears down on `CALL_HANGUP` (e.g., stale or offline hangup acknowledgement).
     * - NEVER tears down an already `CONNECTED` call on a failed `ICE_CANDIDATE` relay.
     * - Tears down call setup (`CALL_INVITE` / `CALL_ANSWER`) when peer is unreachable.
     */
    fun shouldAbortCallOnSignalFailed(
        signalType: String,
        callPhase: VoiceCallPhase
    ): Boolean {
        if (callPhase == VoiceCallPhase.IDLE) return false
        val normalized = signalType.trim().uppercase(Locale.ROOT)
        if (normalized == SignalingTypes.CALL_HANGUP) return false
        if (normalized == SignalingTypes.ICE_CANDIDATE &&
            (callPhase == VoiceCallPhase.CONNECTED || callPhase == VoiceCallPhase.CONNECTING)
        ) {
            return false
        }
        return normalized == SignalingTypes.CALL_INVITE ||
            normalized == SignalingTypes.CALL_ANSWER ||
            callPhase == VoiceCallPhase.OUTGOING_RINGING
    }

    /**
     * Determines whether an ICE connection state change should immediately terminate the call.
     * Transient [org.webrtc.PeerConnection.IceConnectionState.DISCONNECTED] events must NOT
     * immediately tear down an active call; only terminal [org.webrtc.PeerConnection.IceConnectionState.FAILED]
     * aborts immediately.
     */
    fun shouldAbortImmediatelyOnIceState(state: org.webrtc.PeerConnection.IceConnectionState): Boolean {
        return state == org.webrtc.PeerConnection.IceConnectionState.FAILED
    }
}
