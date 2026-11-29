package com.intj.layover.calling

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import com.intj.layover.diagnostics.LayoverFileLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.FrameCryptor
import org.webrtc.FrameCryptorAlgorithm
import org.webrtc.FrameCryptorFactory
import org.webrtc.FrameCryptorKeyProvider
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

interface VoiceEngineCallbacks {
    fun onLocalIceCandidate(candidate: RemoteIceCandidateData)
    fun onIceConnectionStateChanged(state: PeerConnection.IceConnectionState)
    fun onActiveIcePairResolved(description: String)
    fun onFrameEncryptionStateChanged(
        isSender: Boolean,
        state: FrameCryptor.FrameCryptionState
    )
    fun onEngineError(message: String)
}

/**
 * WebRTC `PeerConnection` engine supporting:
 * - Two-way encrypted audio (`UNIFIED_PLAN` + `GATHER_CONTINUALLY`, STUN + Metered TURN)
 * - Optional two-way front-camera video (`Camera2Enumerator`, `SEND_RECV` on both caller & receiver)
 * - End-to-end frame-level AES-GCM encryption via native WebRTC [FrameCryptor] above DTLS-SRTP
 *   for both directions of audio and video frames (`discardFrameWhenCryptorNotReady = true`)
 * - Unified microphone mute across audio-only and video calls
 * - Trickle ICE candidate buffering + Android [AudioManager] focus & routing
 */
class WebRtcVoiceEngine(
    private val appContext: Context,
    private val iceServersProvider: () -> List<PeerConnection.IceServer> = {
        WebRtcIceConfig.toWebRtcIceServers()
    }
) {
    companion object {
        private val factoryInitialized = AtomicBoolean(false)
        private const val LOCAL_AUDIO_TRACK_ID = "layover_audio_track_0"
        private const val LOCAL_VIDEO_TRACK_ID = "layover_video_track_0"
        private const val LOCAL_STREAM_ID = "layover_voice_stream"
        private const val PARTICIPANT_CALLER_AUDIO = "caller_audio"
        private const val PARTICIPANT_CALLEE_AUDIO = "callee_audio"
        private const val PARTICIPANT_CALLER_VIDEO = "caller_video"
        private const val PARTICIPANT_CALLEE_VIDEO = "callee_video"
        private const val FRAME_KEY_INDEX = 0
        private const val FRONT_CAMERA_WIDTH = 640
        private const val FRONT_CAMERA_HEIGHT = 480
        private const val FRONT_CAMERA_FPS = 24
        private val FRAME_CRYPTOR_RATCHET_SALT =
            "layover-voice-e2ee-v1-frame-salt".toByteArray(Charsets.UTF_8)

        /**
         * Safely invokes a native WebRTC wrapper accessor (such as `RtpReceiver.id()` or
         * `RtpReceiver.track()`), returning `null` if the native handle was already disposed.
         */
        internal inline fun <T> safeNativeCall(
            onFailure: (Throwable) -> Unit = {},
            block: () -> T?
        ): T? {
            return try {
                block()
            } catch (err: IllegalStateException) {
                onFailure(err)
                null
            } catch (err: Throwable) {
                onFailure(err)
                null
            }
        }

        /**
         * Returns `true` only when expected receiver cryptors/tracks are still missing, so we avoid
         * redundant `PeerConnection.getTransceivers()` / `getReceivers()` calls that dispose prior
         * Java `RtpReceiver` and `VideoTrack` wrappers.
         */
        internal fun needsReceiverScan(
            role: VoiceCallRole,
            mediaType: CallMediaType,
            hasAudioCryptorAndId: Boolean,
            hasVideoCryptorAndTrack: Boolean
        ): Boolean {
            val expectsRemoteVideo = OneWayVideoCallPolicy.shouldReceiveRemoteVideo(role, mediaType)
            return !hasAudioCryptorAndId || (expectsRemoteVideo && !hasVideoCryptorAndTrack)
        }
    }

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LayoverWebRtcVoice").apply { isDaemon = true }
    }
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val iceCandidateBuffer = IceCandidateBuffer()
    private val eglLock = Any()

    @Volatile
    private var sharedEglBase: EglBase? = null

    private val _localVideoTrack = MutableStateFlow<VideoTrack?>(null)
    val localVideoTrack: StateFlow<VideoTrack?> = _localVideoTrack.asStateFlow()

    private val _remoteVideoTrack = MutableStateFlow<VideoTrack?>(null)
    val remoteVideoTrack: StateFlow<VideoTrack?> = _remoteVideoTrack.asStateFlow()

    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var audioDeviceModule: JavaAudioDeviceModule? = null
    private var peerConnection: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var localAudioRtpSender: RtpSender? = null
    // Store immutable String receiver IDs instead of RtpReceiver wrappers, because WebRTC Android
    // disposes previous Java RtpReceiver wrappers whenever pc.transceivers / pc.receivers is read.
    private var remoteAudioReceiverId: String? = null
    private var remoteVideoReceiverId: String? = null
    private var currentSessionToken: Long = 0L

    // Caller-only front camera capture state (never instantiated on receiver)
    private var cameraCapturer: CameraVideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var activeLocalVideoTrack: VideoTrack? = null
    private var activeRemoteVideoTrack: VideoTrack? = null
    private var localVideoRtpSender: RtpSender? = null
    private var frontCameraDisconnected: Boolean = false
    private var frontCameraCapturing: Boolean = false

    private var frameCryptorKeyProvider: FrameCryptorKeyProvider? = null
    private var senderAudioFrameCryptor: FrameCryptor? = null
    private var receiverAudioFrameCryptor: FrameCryptor? = null
    private var senderVideoFrameCryptor: FrameCryptor? = null
    private var receiverVideoFrameCryptor: FrameCryptor? = null

    private var activeCallRole: VoiceCallRole? = null
    private var activeCallMediaType: CallMediaType = CallMediaType.AUDIO
    private var activeMediaKeys: VoiceCallMediaKeys? = null
    private var callbacks: VoiceEngineCallbacks? = null

    private var savedAudioMode: Int = AudioManager.MODE_NORMAL
    private var audioFocusRequest: AudioFocusRequest? = null
    private var audioSessionActive: Boolean = false
    private var isMuted: Boolean = false
    private var isSpeakerOn: Boolean = false

    fun getEglBaseContext(): EglBase.Context {
        return ensureEglBase().eglBaseContext
    }

    private fun ensureEglBase(): EglBase {
        sharedEglBase?.let { return it }
        synchronized(eglLock) {
            sharedEglBase?.let { return it }
            val created = EglBase.create()
            sharedEglBase = created
            return created
        }
    }

    private fun ensureFactoryLocked(): PeerConnectionFactory {
        peerConnectionFactory?.let { return it }
        if (factoryInitialized.compareAndSet(false, true)) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(appContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
        }
        val adm = JavaAudioDeviceModule.builder(appContext)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(errorMessage: String) {
                    LayoverFileLogger.logError("WebRTC AudioRecord init error: $errorMessage")
                    callbacks?.onEngineError("Microphone init failed: $errorMessage")
                }

                override fun onWebRtcAudioRecordStartError(
                    errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode,
                    errorMessage: String
                ) {
                    LayoverFileLogger.logError("WebRTC AudioRecord start error ($errorCode): $errorMessage")
                    callbacks?.onEngineError("Microphone start failed: $errorMessage")
                }

                override fun onWebRtcAudioRecordError(errorMessage: String) {
                    LayoverFileLogger.logError("WebRTC AudioRecord error: $errorMessage")
                }
            })
            .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                override fun onWebRtcAudioTrackInitError(errorMessage: String) {
                    LayoverFileLogger.logError("WebRTC AudioTrack init error: $errorMessage")
                }

                override fun onWebRtcAudioTrackStartError(
                    errorCode: JavaAudioDeviceModule.AudioTrackStartErrorCode,
                    errorMessage: String
                ) {
                    LayoverFileLogger.logError("WebRTC AudioTrack start error ($errorCode): $errorMessage")
                }

                override fun onWebRtcAudioTrackError(errorMessage: String) {
                    LayoverFileLogger.logError("WebRTC AudioTrack error: $errorMessage")
                }
            })
            .createAudioDeviceModule()
        audioDeviceModule = adm

        val eglContext = ensureEglBase().eglBaseContext
        val videoEncoderFactory = DefaultVideoEncoderFactory(
            eglContext,
            /* enableIntelVp8Encoder = */ true,
            /* enableH264HighProfile = */ true
        )
        val videoDecoderFactory = DefaultVideoDecoderFactory(eglContext)

        val factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoEncoderFactory(videoEncoderFactory)
            .setVideoDecoderFactory(videoDecoderFactory)
            .setOptions(PeerConnectionFactory.Options())
            .createPeerConnectionFactory()
        peerConnectionFactory = factory
        return factory
    }

    fun startOutgoingOffer(
        callMediaType: CallMediaType = CallMediaType.AUDIO,
        callbacks: VoiceEngineCallbacks,
        onOfferCreated: (sdp: String) -> Unit,
        onFailure: (reason: String) -> Unit
    ) {
        executor.execute {
            runCatching {
                disposePeerConnectionLocked()
                this.callbacks = callbacks
                this.activeCallRole = VoiceCallRole.CALLER
                this.activeCallMediaType = callMediaType
                this.isMuted = false
                this.isSpeakerOn = callMediaType.isVideo
                iceCandidateBuffer.reset()
                configureCallAudioLocked()

                val sessionToken = currentSessionToken
                val pc = createPeerConnectionLocked(
                    role = VoiceCallRole.CALLER,
                    callMediaType = callMediaType,
                    sessionToken = sessionToken,
                    callbacks = callbacks
                ) ?: throw IllegalStateException("Failed to create PeerConnection")

                pc.createOffer(
                    object : SimpleSdpObserver("createOffer") {
                        override fun onCreateSuccess(desc: SessionDescription?) {
                            if (desc == null) {
                                onFailure("Empty SDP offer generated")
                                return
                            }
                            executor.execute {
                                if (!isCallSessionActiveLocked(expectedPc = pc, expectedSessionToken = sessionToken)) {
                                    return@execute
                                }
                                pc.setLocalDescription(
                                    object : SimpleSdpObserver("setLocalOffer") {
                                        override fun onSetSuccess() {
                                            executor.execute {
                                                if (!isCallSessionActiveLocked(expectedPc = pc, expectedSessionToken = sessionToken)) {
                                                    return@execute
                                                }
                                                LayoverFileLogger.log(
                                                    "WebRTC: local SDP offer set (media=$callMediaType, len=${desc.description.length})"
                                                )
                                                onOfferCreated(desc.description)
                                            }
                                        }

                                        override fun onSetFailure(error: String?) {
                                            val msg = "Failed to set local offer: ${error ?: "unknown"}"
                                            LayoverFileLogger.logError("WebRTC: $msg")
                                            onFailure(msg)
                                        }
                                    },
                                    desc
                                )
                            }
                        }

                        override fun onCreateFailure(error: String?) {
                            val msg = "Failed to create offer: ${error ?: "unknown"}"
                            LayoverFileLogger.logError("WebRTC: $msg")
                            onFailure(msg)
                        }
                    },
                    sdpConstraintsFor(VoiceCallRole.CALLER, callMediaType)
                )
            }.onFailure { err ->
                LayoverFileLogger.logError("WebRTC startOutgoingOffer failed", err)
                disposePeerConnectionLocked()
                restoreCallAudioLocked()
                onFailure(err.message ?: "Failed to start outgoing call")
            }
        }
    }

    fun acceptIncomingOffer(
        remoteOfferSdp: String,
        callMediaType: CallMediaType = CallMediaType.AUDIO,
        preBufferedCandidates: List<RemoteIceCandidateData>,
        callbacks: VoiceEngineCallbacks,
        onAnswerCreated: (sdp: String) -> Unit,
        onFailure: (reason: String) -> Unit
    ) {
        executor.execute {
            runCatching {
                disposePeerConnectionLocked()
                this.callbacks = callbacks
                this.activeCallRole = VoiceCallRole.CALLEE
                this.activeCallMediaType = callMediaType
                this.isMuted = false
                this.isSpeakerOn = callMediaType.isVideo
                iceCandidateBuffer.reset()
                preBufferedCandidates.forEach { candidate ->
                    iceCandidateBuffer.enqueueOrDeliver(candidate) {}
                }
                configureCallAudioLocked()

                // Caller offers SEND_RECV video; callee binds its front camera onto the offered
                // video transceiver inside setRemoteOffer so both peers negotiate a single m=video.
                val sessionToken = currentSessionToken
                val pc = createPeerConnectionLocked(
                    role = VoiceCallRole.CALLEE,
                    callMediaType = callMediaType,
                    sessionToken = sessionToken,
                    callbacks = callbacks
                ) ?: throw IllegalStateException("Failed to create PeerConnection")

                val remoteDesc = SessionDescription(SessionDescription.Type.OFFER, remoteOfferSdp)
                pc.setRemoteDescription(
                    object : SimpleSdpObserver("setRemoteOffer") {
                        override fun onSetSuccess() {
                            executor.execute {
                                if (!isCallSessionActiveLocked(expectedPc = pc, expectedSessionToken = sessionToken)) {
                                    return@execute
                                }
                                val transceiversSnapshot = runCatching {
                                    prepareCalleeVideoTransceiverLocked(pc, callMediaType)
                                }.getOrElse { err ->
                                    val msg = err.message ?: "Failed to start front camera for video call"
                                    LayoverFileLogger.logError("WebRTC: callee front camera attach failed", err)
                                    disposePeerConnectionLocked()
                                    restoreCallAudioLocked()
                                    onFailure(msg)
                                    return@execute
                                }
                                ensureReceiverFrameCryptorsAttachedLocked(
                                    pc = pc,
                                    preloadedTransceivers = transceiversSnapshot
                                )
                                drainBufferedCandidatesLocked(pc)
                                pc.createAnswer(
                                    object : SimpleSdpObserver("createAnswer") {
                                        override fun onCreateSuccess(desc: SessionDescription?) {
                                            if (desc == null) {
                                                onFailure("Empty SDP answer generated")
                                                return
                                            }
                                            executor.execute {
                                                if (!isCallSessionActiveLocked(expectedPc = pc, expectedSessionToken = sessionToken)) {
                                                    return@execute
                                                }
                                                pc.setLocalDescription(
                                                    object : SimpleSdpObserver("setLocalAnswer") {
                                                        override fun onSetSuccess() {
                                                            executor.execute {
                                                                if (!isCallSessionActiveLocked(expectedPc = pc, expectedSessionToken = sessionToken)) {
                                                                    return@execute
                                                                }
                                                                LayoverFileLogger.log(
                                                                    "WebRTC: local SDP answer set (media=$callMediaType, len=${desc.description.length})"
                                                                )
                                                                onAnswerCreated(desc.description)
                                                            }
                                                        }

                                                        override fun onSetFailure(error: String?) {
                                                            val msg = "Failed to set local answer: ${error ?: "unknown"}"
                                                            LayoverFileLogger.logError("WebRTC: $msg")
                                                            onFailure(msg)
                                                        }
                                                    },
                                                    desc
                                                )
                                            }
                                        }

                                        override fun onCreateFailure(error: String?) {
                                            val msg = "Failed to create answer: ${error ?: "unknown"}"
                                            LayoverFileLogger.logError("WebRTC: $msg")
                                            onFailure(msg)
                                        }
                                    },
                                    sdpConstraintsFor(VoiceCallRole.CALLEE, callMediaType)
                                )
                            }
                        }

                        override fun onSetFailure(error: String?) {
                            val msg = "Failed to set remote offer: ${error ?: "unknown"}"
                            LayoverFileLogger.logError("WebRTC: $msg")
                            onFailure(msg)
                        }
                    },
                    remoteDesc
                )
            }.onFailure { err ->
                LayoverFileLogger.logError("WebRTC acceptIncomingOffer failed", err)
                disposePeerConnectionLocked()
                restoreCallAudioLocked()
                onFailure(err.message ?: "Failed to accept incoming call")
            }
        }
    }

    /**
     * Installs the verified per-call directional AES-GCM frame encryption keys into the native
     * WebRTC [FrameCryptorKeyProvider]. Must be invoked strictly after key verification succeeds.
     */
    fun installMediaEncryptionKeys(
        role: VoiceCallRole,
        keys: VoiceCallMediaKeys,
        onInstalled: () -> Unit = {},
        onFailure: (reason: String) -> Unit = {}
    ) {
        executor.execute {
            runCatching {
                val keyProvider = frameCryptorKeyProvider
                    ?: throw IllegalStateException("FrameCryptorKeyProvider not initialized")
                activeCallRole = role
                activeMediaKeys?.zeroize()
                activeMediaKeys = keys

                val callerAudioSet = keyProvider.setKey(
                    PARTICIPANT_CALLER_AUDIO,
                    FRAME_KEY_INDEX,
                    keys.callerToCalleeKey
                )
                val calleeAudioSet = keyProvider.setKey(
                    PARTICIPANT_CALLEE_AUDIO,
                    FRAME_KEY_INDEX,
                    keys.calleeToCallerKey
                )
                val callerVideoSet = keyProvider.setKey(
                    PARTICIPANT_CALLER_VIDEO,
                    FRAME_KEY_INDEX,
                    keys.callerToCalleeKey
                )
                val calleeVideoSet = keyProvider.setKey(
                    PARTICIPANT_CALLEE_VIDEO,
                    FRAME_KEY_INDEX,
                    keys.calleeToCallerKey
                )
                if (!callerAudioSet || !calleeAudioSet || !callerVideoSet || !calleeVideoSet) {
                    throw IllegalStateException("Failed to install directional FrameCryptor keys")
                }

                val pc = peerConnection
                if (pc == null || !isCallSessionActiveLocked(expectedPc = pc)) {
                    throw IllegalStateException("No active PeerConnection for FrameCryptor keys")
                }

                runCatching {
                    senderAudioFrameCryptor?.apply {
                        setKeyIndex(FRAME_KEY_INDEX)
                        setEnabled(true)
                    }
                }
                runCatching {
                    senderVideoFrameCryptor?.apply {
                        setKeyIndex(FRAME_KEY_INDEX)
                        setEnabled(true)
                    }
                }
                ensureReceiverFrameCryptorsAttachedLocked(pc)
                safeSetTrackEnabled(activeRemoteVideoTrack, true)
                runCatching {
                    receiverAudioFrameCryptor?.apply {
                        setKeyIndex(FRAME_KEY_INDEX)
                        setEnabled(true)
                    }
                }
                runCatching {
                    receiverVideoFrameCryptor?.apply {
                        setKeyIndex(FRAME_KEY_INDEX)
                        setEnabled(true)
                    }
                }

                LayoverFileLogger.log(
                    "WebRTC E2EE: installed directional AES-GCM FrameCryptor keys (role=$role, media=$activeCallMediaType, callId=${keys.callId})"
                )
                onInstalled()
            }.onFailure { err ->
                LayoverFileLogger.logError("WebRTC E2EE: failed to install frame encryption keys", err)
                onFailure("Failed to activate end-to-end frame encryption.")
            }
        }
    }

    fun applyRemoteAnswer(
        remoteAnswerSdp: String,
        onApplied: () -> Unit,
        onFailure: (reason: String) -> Unit
    ) {
        executor.execute {
            val sessionToken = currentSessionToken
            val pc = peerConnection
            if (pc == null || !isCallSessionActiveLocked(expectedPc = pc, expectedSessionToken = sessionToken)) {
                onFailure("No active PeerConnection for CALL_ANSWER")
                return@execute
            }
            val remoteDesc = SessionDescription(SessionDescription.Type.ANSWER, remoteAnswerSdp)
            pc.setRemoteDescription(
                object : SimpleSdpObserver("setRemoteAnswer") {
                    override fun onSetSuccess() {
                        executor.execute {
                            if (!isCallSessionActiveLocked(expectedPc = pc, expectedSessionToken = sessionToken)) {
                                return@execute
                            }
                            ensureReceiverFrameCryptorsAttachedLocked(pc)
                            drainBufferedCandidatesLocked(pc)
                            LayoverFileLogger.log("WebRTC: remote SDP answer applied successfully")
                            onApplied()
                        }
                    }

                    override fun onSetFailure(error: String?) {
                        val msg = "Failed to set remote answer: ${error ?: "unknown"}"
                        LayoverFileLogger.logError("WebRTC: $msg")
                        onFailure(msg)
                    }
                },
                remoteDesc
            )
        }
    }

    fun addRemoteIceCandidate(candidate: RemoteIceCandidateData) {
        executor.execute {
            iceCandidateBuffer.enqueueOrDeliver(candidate) { item ->
                addIceCandidateToPeerConnectionLocked(peerConnection, item)
            }
        }
    }

    /**
     * Unified microphone mute across both audio-only and one-way video calls.
     */
    fun setMuted(muted: Boolean) {
        executor.execute {
            isMuted = muted
            localAudioTrack?.setEnabled(!muted)
            runCatching { audioDeviceModule?.setMicrophoneMute(muted) }
            LayoverFileLogger.log("WebRTC: unified microphone muted=$muted (media=$activeCallMediaType)")
        }
    }

    fun setSpeakerphone(enabled: Boolean) {
        executor.execute {
            isSpeakerOn = enabled
            applySpeakerRoutingLocked(enabled)
            LayoverFileLogger.log("WebRTC: speakerphone enabled=$enabled")
        }
    }

    /**
     * Called when the Activity returns to foreground (`ON_START` / `ON_RESUME`) while a call is
     * active in process-scoped [com.intj.layover.ble.LayoverAppRuntime]. Re-applies call audio
     * routing, ensures retained video tracks remain enabled, and restarts the caller's front
     * camera capture if Android paused/disconnected the camera while minimized.
     */
    fun onAppReturnedToForeground() {
        executor.execute {
            val pc = peerConnection ?: return@execute
            if (!isCallSessionActiveLocked(expectedPc = pc)) return@execute
            runCatching {
                configureCallAudioLocked()
                safeSetTrackEnabled(localAudioTrack, !isMuted)
                runCatching { audioDeviceModule?.setMicrophoneMute(isMuted) }

                val role = activeCallRole
                if (role != null && OneWayVideoCallPolicy.shouldCaptureLocalCamera(role, activeCallMediaType)) {
                    safeSetTrackEnabled(activeLocalVideoTrack, true)
                    if (frontCameraDisconnected || !frontCameraCapturing) {
                        restartFrontCameraCaptureLocked()
                    }
                    activeLocalVideoTrack?.let { _localVideoTrack.value = it }
                }
                if (role != null && OneWayVideoCallPolicy.shouldReceiveRemoteVideo(role, activeCallMediaType)) {
                    refreshRemoteVideoTrackLocked(pc)
                }
                LayoverFileLogger.log(
                    "WebRTC: foreground resync completed (role=$role, media=$activeCallMediaType, " +
                        "localVideo=${_localVideoTrack.value != null}, remoteVideo=${_remoteVideoTrack.value != null})"
                )
            }.onFailure { err ->
                LayoverFileLogger.logError("WebRTC: foreground resync failed", err)
            }
        }
    }

    /**
     * Lightweight recovery hook invoked when the window regains focus (e.g., on Android 16 where
     * camera access may become available slightly after `ON_RESUME`). Restarts local front camera
     * capture if disconnected/paused AND re-asserts enabled state on the retained remote video track.
     */
    fun ensureActiveCallMediaResumed() {
        executor.execute {
            val pc = peerConnection ?: return@execute
            if (!isCallSessionActiveLocked(expectedPc = pc)) return@execute
            runCatching {
                val role = activeCallRole
                if (role != null && OneWayVideoCallPolicy.shouldCaptureLocalCamera(role, activeCallMediaType)) {
                    safeSetTrackEnabled(activeLocalVideoTrack, true)
                    if (frontCameraDisconnected || !frontCameraCapturing) {
                        restartFrontCameraCaptureLocked()
                    }
                }
                if (role != null && OneWayVideoCallPolicy.shouldReceiveRemoteVideo(role, activeCallMediaType)) {
                    refreshRemoteVideoTrackLocked(pc)
                }
            }.onFailure { err ->
                LayoverFileLogger.logError("WebRTC: ensureActiveCallMediaResumed failed", err)
            }
        }
    }

    fun endCall() {
        executor.execute {
            disposePeerConnectionLocked()
            restoreCallAudioLocked()
            callbacks = null
        }
    }

    private fun createPeerConnectionLocked(
        role: VoiceCallRole,
        callMediaType: CallMediaType,
        sessionToken: Long,
        callbacks: VoiceEngineCallbacks
    ): PeerConnection? {
        val factory = ensureFactoryLocked()
        val iceServers = iceServersProvider()
        LayoverFileLogger.log(
            "WebRTC: creating PeerConnection with ${iceServers.size} ICE servers (role=$role, media=$callMediaType, UNIFIED_PLAN + AES-GCM FrameCryptor)"
        )

        val keyProvider = FrameCryptorFactory.createFrameCryptorKeyProvider(
            /* sharedKey = */ false,
            /* ratchetSalt = */ FRAME_CRYPTOR_RATCHET_SALT,
            /* ratchetWindowSize = */ 0,
            /* uncryptedMagicBytes = */ ByteArray(0),
            /* failureTolerance = */ -1,
            /* keyRingSize = */ 4,
            /* discardFrameWhenCryptorNotReady = */ true
        )
        frameCryptorKeyProvider = keyProvider

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
        }

        val pc = factory.createPeerConnection(
            rtcConfig,
            object : PeerConnection.Observer {
                override fun onSignalingChange(newState: PeerConnection.SignalingState?) {
                    LayoverFileLogger.log("WebRTC signalingState=$newState")
                }

                override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                    if (newState == null) return
                    LayoverFileLogger.log("WebRTC iceConnectionState=$newState")
                    callbacks.onIceConnectionStateChanged(newState)
                    if (newState == PeerConnection.IceConnectionState.CONNECTED ||
                        newState == PeerConnection.IceConnectionState.COMPLETED
                    ) {
                        executor.execute {
                            val currentPc = peerConnection ?: return@execute
                            if (!isCallSessionActiveLocked(expectedPc = currentPc, expectedSessionToken = sessionToken)) {
                                return@execute
                            }
                            val roleNow = activeCallRole
                            if (roleNow != null && OneWayVideoCallPolicy.shouldReceiveRemoteVideo(roleNow, activeCallMediaType)) {
                                refreshRemoteVideoTrackLocked(currentPc)
                            } else {
                                ensureReceiverFrameCryptorsAttachedLocked(currentPc)
                            }
                        }
                        inspectSelectedIcePair(callbacks)
                    }
                }

                override fun onIceConnectionReceivingChange(receiving: Boolean) {}

                override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {
                    LayoverFileLogger.log("WebRTC iceGatheringState=$newState")
                }

                override fun onIceCandidate(candidate: IceCandidate?) {
                    if (candidate == null) return
                    callbacks.onLocalIceCandidate(
                        RemoteIceCandidateData(
                            sdpMid = candidate.sdpMid,
                            sdpMLineIndex = candidate.sdpMLineIndex,
                            candidate = candidate.sdp
                        )
                    )
                }

                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}

                override fun onAddStream(stream: MediaStream?) {}

                override fun onRemoveStream(stream: MediaStream?) {}

                override fun onDataChannel(dataChannel: DataChannel?) {}

                override fun onRenegotiationNeeded() {}

                override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                    if (receiver == null) return
                    executor.execute {
                        if (!isCallSessionActiveLocked(expectedSessionToken = sessionToken)) return@execute
                        handleRemoteReceiverLocked(receiver)
                    }
                }

                override fun onTrack(transceiver: RtpTransceiver?) {
                    val receiver = runCatching { transceiver?.receiver }.getOrNull() ?: return
                    executor.execute {
                        if (!isCallSessionActiveLocked(expectedSessionToken = sessionToken)) return@execute
                        handleRemoteReceiverLocked(receiver)
                    }
                }
            }
        ) ?: return null

        // Always attach two-way local audio track + AES-GCM FrameCryptor
        val source = factory.createAudioSource(audioProcessingConstraints())
        val track = factory.createAudioTrack(LOCAL_AUDIO_TRACK_ID, source).apply {
            setEnabled(!isMuted)
        }
        runCatching { audioDeviceModule?.setMicrophoneMute(isMuted) }
        val audioSender = pc.addTrack(track, listOf(LOCAL_STREAM_ID))
            ?: throw IllegalStateException("Failed to create audio RtpSender for FrameCryptor")
        localAudioRtpSender = audioSender

        val sendAudioParticipant = participantForAudioSend(role)
        val audioCryptor = FrameCryptorFactory.createFrameCryptorForRtpSender(
            factory,
            audioSender,
            sendAudioParticipant,
            FrameCryptorAlgorithm.AES_GCM,
            keyProvider
        )
        audioCryptor.setKeyIndex(FRAME_KEY_INDEX)
        audioCryptor.setEnabled(true)
        audioCryptor.setObserver { participantId, newState ->
            LayoverFileLogger.log("WebRTC E2EE sender audio FrameCryptor[$participantId] -> $newState")
            this.callbacks?.onFrameEncryptionStateChanged(isSender = true, state = newState)
        }
        senderAudioFrameCryptor = audioCryptor

        peerConnection = pc
        audioSource = source
        localAudioTrack = track

        // Caller in a video call attaches its front camera on a SEND_RECV video transceiver so
        // the offer negotiates two-way video. Callee binds its front camera onto that offered
        // video transceiver inside setRemoteOffer.onSetSuccess().
        if (role == VoiceCallRole.CALLER && OneWayVideoCallPolicy.shouldCaptureLocalCamera(role, callMediaType)) {
            attachLocalFrontCameraVideoLocked(
                role = role,
                factory = factory,
                pc = pc,
                keyProvider = keyProvider,
                existingVideoTransceiver = null
            )
        }

        return pc
    }

    private fun createFrontCameraCapturer(): CameraVideoCapturer {
        val enumerator = Camera2Enumerator(appContext)
        val frontCameraName = enumerator.deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
            ?: throw IllegalStateException("Front camera is not available on this device.")

        return enumerator.createCapturer(
            frontCameraName,
            object : CameraVideoCapturer.CameraEventsHandler {
                override fun onCameraError(errorDescription: String?) {
                    frontCameraDisconnected = true
                    frontCameraCapturing = false
                    LayoverFileLogger.logError("WebRTC front camera error: $errorDescription")
                }

                override fun onCameraDisconnected() {
                    frontCameraDisconnected = true
                    frontCameraCapturing = false
                    LayoverFileLogger.log("WebRTC front camera disconnected")
                }

                override fun onCameraFreezed(errorDescription: String?) {
                    frontCameraDisconnected = true
                    LayoverFileLogger.logError("WebRTC front camera frozen: $errorDescription")
                }

                override fun onCameraOpening(cameraName: String?) {
                    LayoverFileLogger.log("WebRTC opening front camera")
                }

                override fun onFirstFrameAvailable() {
                    frontCameraDisconnected = false
                    frontCameraCapturing = true
                    LayoverFileLogger.log("WebRTC front camera first frame available")
                }

                override fun onCameraClosed() {
                    frontCameraDisconnected = true
                    frontCameraCapturing = false
                    LayoverFileLogger.log("WebRTC front camera closed")
                }
            }
        ) ?: throw IllegalStateException("Unable to open front camera.")
    }

    private fun attachLocalFrontCameraVideoLocked(
        role: VoiceCallRole,
        factory: PeerConnectionFactory,
        pc: PeerConnection,
        keyProvider: FrameCryptorKeyProvider,
        existingVideoTransceiver: RtpTransceiver?
    ) {
        val capturer = createFrontCameraCapturer()
        val textureHelper = SurfaceTextureHelper.create(
            "LayoverFrontCameraThread",
            ensureEglBase().eglBaseContext
        )
        val vSource = factory.createVideoSource(capturer.isScreencast)
        capturer.initialize(textureHelper, appContext, vSource.capturerObserver)
        capturer.startCapture(FRONT_CAMERA_WIDTH, FRONT_CAMERA_HEIGHT, FRONT_CAMERA_FPS)
        frontCameraDisconnected = false
        frontCameraCapturing = true

        val vTrack = factory.createVideoTrack(LOCAL_VIDEO_TRACK_ID, vSource).apply {
            setEnabled(true)
        }

        val desiredDirection = OneWayVideoCallPolicy.expectedVideoTransceiverDirection(
            role = role,
            mediaType = activeCallMediaType
        ) ?: RtpTransceiver.RtpTransceiverDirection.SEND_RECV

        val videoSender: RtpSender = if (existingVideoTransceiver != null) {
            val sender = existingVideoTransceiver.sender
            val trackBound = runCatching { sender.setTrack(vTrack, false) }.getOrDefault(false)
            if (!trackBound) {
                throw IllegalStateException("Failed to bind front camera track to offered video transceiver")
            }
            runCatching { sender.setStreams(listOf(LOCAL_STREAM_ID)) }
            runCatching { existingVideoTransceiver.direction = desiredDirection }
            sender
        } else {
            val transceiverInit = RtpTransceiver.RtpTransceiverInit(
                desiredDirection,
                listOf(LOCAL_STREAM_ID)
            )
            val addedTransceiver = pc.addTransceiver(vTrack, transceiverInit)
                ?: throw IllegalStateException("Failed to attach $desiredDirection video transceiver")
            addedTransceiver.sender
        }

        val sendVideoParticipant = participantForVideoSend(role)
        val videoCryptor = FrameCryptorFactory.createFrameCryptorForRtpSender(
            factory,
            videoSender,
            sendVideoParticipant,
            FrameCryptorAlgorithm.AES_GCM,
            keyProvider
        )
        videoCryptor.setKeyIndex(FRAME_KEY_INDEX)
        videoCryptor.setEnabled(true)
        videoCryptor.setObserver { participantId, newState ->
            LayoverFileLogger.log("WebRTC E2EE sender video FrameCryptor[$participantId] -> $newState")
            callbacks?.onFrameEncryptionStateChanged(isSender = true, state = newState)
        }

        cameraCapturer = capturer
        surfaceTextureHelper = textureHelper
        videoSource = vSource
        activeLocalVideoTrack = vTrack
        localVideoRtpSender = videoSender
        senderVideoFrameCryptor = videoCryptor
        _localVideoTrack.value = vTrack

        LayoverFileLogger.log(
            "WebRTC: attached $role $desiredDirection front camera ($FRONT_CAMERA_WIDTH" +
                "x$FRONT_CAMERA_HEIGHT@${FRONT_CAMERA_FPS}fps, participant=$sendVideoParticipant) with AES-GCM FrameCryptor"
        )
    }

    private fun restartFrontCameraCaptureLocked() {
        val vSource = videoSource ?: return
        LayoverFileLogger.log("WebRTC: restarting front camera capture after returning to foreground")
        runCatching { cameraCapturer?.stopCapture() }
        runCatching { cameraCapturer?.dispose() }
        cameraCapturer = null
        runCatching { surfaceTextureHelper?.dispose() }
        surfaceTextureHelper = null

        val freshTextureHelper = SurfaceTextureHelper.create(
            "LayoverFrontCameraThread",
            ensureEglBase().eglBaseContext
        )
        val restarted = createFrontCameraCapturer()
        restarted.initialize(freshTextureHelper, appContext, vSource.capturerObserver)
        restarted.startCapture(FRONT_CAMERA_WIDTH, FRONT_CAMERA_HEIGHT, FRONT_CAMERA_FPS)
        surfaceTextureHelper = freshTextureHelper
        cameraCapturer = restarted
        frontCameraDisconnected = false
        frontCameraCapturing = true
        activeLocalVideoTrack?.setEnabled(true)
    }

    private fun isCallSessionActiveLocked(
        expectedPc: PeerConnection? = null,
        expectedSessionToken: Long? = null
    ): Boolean {
        if (expectedSessionToken != null && expectedSessionToken != currentSessionToken) {
            return false
        }
        val currentPc = peerConnection ?: return false
        if (expectedPc != null && currentPc !== expectedPc) {
            return false
        }
        if (activeCallRole == null || peerConnectionFactory == null || frameCryptorKeyProvider == null) {
            return false
        }
        val signalingState = runCatching { currentPc.signalingState() }.getOrNull()
        return signalingState != null && signalingState != PeerConnection.SignalingState.CLOSED
    }

    private fun safeReceiverId(receiver: RtpReceiver?): String? {
        if (receiver == null) return null
        return safeNativeCall(
            onFailure = { err ->
                LayoverFileLogger.log("WebRTC: ignoring disposed/invalid RtpReceiver.id(): ${err.message}")
            }
        ) { receiver.id() }
    }

    private fun safeReceiverTrack(receiver: RtpReceiver?): MediaStreamTrack? {
        if (receiver == null) return null
        return safeNativeCall(
            onFailure = { err ->
                LayoverFileLogger.log("WebRTC: ignoring disposed/invalid RtpReceiver.track(): ${err.message}")
            }
        ) { receiver.track() }
    }

    private fun safeSetTrackEnabled(track: MediaStreamTrack?, enabled: Boolean): Boolean {
        if (track == null) return false
        return runCatching {
            track.setEnabled(enabled)
            true
        }.onFailure { err ->
            LayoverFileLogger.log("WebRTC: skipped setEnabled($enabled) on disposed MediaStreamTrack: ${err.message}")
        }.getOrDefault(false)
    }

    private fun refreshRemoteVideoTrackLocked(pc: PeerConnection) {
        val currentTrack = activeRemoteVideoTrack
        if (currentTrack != null && safeSetTrackEnabled(currentTrack, true)) {
            if (_remoteVideoTrack.value !== currentTrack) {
                _remoteVideoTrack.value = currentTrack
            }
            if (receiverAudioFrameCryptor != null && receiverVideoFrameCryptor != null) {
                return
            }
        } else if (currentTrack != null) {
            // Track wrapper was invalidated; clear so ensureReceiverFrameCryptorsAttachedLocked can re-acquire.
            activeRemoteVideoTrack = null
            remoteVideoReceiverId = null
        }
        ensureReceiverFrameCryptorsAttachedLocked(pc)
    }

    private fun prepareCalleeVideoTransceiverLocked(
        pc: PeerConnection,
        callMediaType: CallMediaType
    ): List<RtpTransceiver> {
        if (!isCallSessionActiveLocked(expectedPc = pc)) return emptyList()
        val transceivers = runCatching { pc.transceivers }.getOrElse { err ->
            LayoverFileLogger.log("WebRTC: failed reading pc.transceivers for callee video setup: ${err.message}")
            return emptyList()
        }
        val videoTransceiver = transceivers.firstOrNull { transceiver ->
            runCatching { transceiver.mediaType }.getOrNull() == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO
        }
        if (callMediaType.isVideo) {
            val factory = peerConnectionFactory
                ?: throw IllegalStateException("PeerConnectionFactory not initialized")
            val keyProvider = frameCryptorKeyProvider
                ?: throw IllegalStateException("FrameCryptorKeyProvider not initialized")
            attachLocalFrontCameraVideoLocked(
                role = VoiceCallRole.CALLEE,
                factory = factory,
                pc = pc,
                keyProvider = keyProvider,
                existingVideoTransceiver = videoTransceiver
            )
        } else if (videoTransceiver != null) {
            runCatching { videoTransceiver.direction = RtpTransceiver.RtpTransceiverDirection.INACTIVE }
        }
        return transceivers
    }

    /**
     * Ensures receiver audio (and on callee in one-way video calls, remote video) [FrameCryptor]s
     * and retained tracks are attached.
     *
     * IMPORTANT: In WebRTC Android, every invocation of `pc.transceivers` or `pc.receivers`
     * disposes the previous Java wrapper list (including cached `RtpReceiver` and `VideoTrack`
     * wrappers!). Therefore we return immediately once all expected receivers are already attached,
     * and never call `pc.transceivers` / `pc.receivers` unnecessarily after tracks are live.
     */
    private fun ensureReceiverFrameCryptorsAttachedLocked(
        pc: PeerConnection,
        preloadedTransceivers: List<RtpTransceiver>? = null
    ) {
        if (!isCallSessionActiveLocked(expectedPc = pc)) return
        val role = activeCallRole ?: return
        if (!needsReceiverScan(
                role = role,
                mediaType = activeCallMediaType,
                hasAudioCryptorAndId = receiverAudioFrameCryptor != null && remoteAudioReceiverId != null,
                hasVideoCryptorAndTrack = receiverVideoFrameCryptor != null && activeRemoteVideoTrack != null
            )
        ) {
            return
        }

        val seenIds = HashSet<String>()
        if (preloadedTransceivers != null) {
            for (transceiver in preloadedTransceivers) {
                val receiver = runCatching { transceiver.receiver }.getOrNull() ?: continue
                val receiverId = safeReceiverId(receiver) ?: continue
                if (seenIds.add(receiverId)) {
                    handleRemoteReceiverLocked(receiver)
                }
            }
        }

        if (!needsReceiverScan(
                role = role,
                mediaType = activeCallMediaType,
                hasAudioCryptorAndId = receiverAudioFrameCryptor != null && remoteAudioReceiverId != null,
                hasVideoCryptorAndTrack = receiverVideoFrameCryptor != null && activeRemoteVideoTrack != null
            )
        ) {
            return
        }

        val receivers = runCatching { pc.receivers }.getOrElse { err ->
            LayoverFileLogger.log("WebRTC: failed reading pc.receivers: ${err.message}")
            emptyList()
        }
        for (receiver in receivers) {
            val receiverId = safeReceiverId(receiver) ?: continue
            if (seenIds.add(receiverId)) {
                handleRemoteReceiverLocked(receiver)
            }
        }
    }

    private fun handleRemoteReceiverLocked(receiver: RtpReceiver) {
        if (!isCallSessionActiveLocked()) return
        val receiverId = safeReceiverId(receiver) ?: return
        val track = safeReceiverTrack(receiver) ?: return
        val factory = peerConnectionFactory ?: return
        val keyProvider = frameCryptorKeyProvider ?: return
        val role = activeCallRole ?: return

        when (track) {
            is AudioTrack -> {
                safeSetTrackEnabled(track, true)
                if (receiverAudioFrameCryptor != null && remoteAudioReceiverId == receiverId) {
                    return
                }
                runCatching { receiverAudioFrameCryptor?.setObserver(null) }
                runCatching { receiverAudioFrameCryptor?.dispose() }
                receiverAudioFrameCryptor = null

                val receiveParticipant = participantForAudioReceive(role)
                val cryptor = runCatching {
                    FrameCryptorFactory.createFrameCryptorForRtpReceiver(
                        factory,
                        receiver,
                        receiveParticipant,
                        FrameCryptorAlgorithm.AES_GCM,
                        keyProvider
                    )
                }.onFailure { err ->
                    LayoverFileLogger.logError("WebRTC E2EE: failed creating receiver audio FrameCryptor", err)
                }.getOrNull() ?: return

                runCatching {
                    cryptor.setKeyIndex(FRAME_KEY_INDEX)
                    cryptor.setEnabled(true)
                    cryptor.setObserver { participantId, newState ->
                        LayoverFileLogger.log("WebRTC E2EE receiver audio FrameCryptor[$participantId] -> $newState")
                        callbacks?.onFrameEncryptionStateChanged(isSender = false, state = newState)
                    }
                }.onFailure { err ->
                    LayoverFileLogger.logError("WebRTC E2EE: failed configuring receiver audio FrameCryptor", err)
                    runCatching { cryptor.dispose() }
                    return
                }
                remoteAudioReceiverId = receiverId
                receiverAudioFrameCryptor = cryptor
                LayoverFileLogger.log(
                    "WebRTC E2EE: attached receiver audio AES-GCM FrameCryptor (participant=$receiveParticipant, receiverId=$receiverId)"
                )
            }

            is VideoTrack -> {
                // Never treat a local camera track as a remote video track.
                if (track === activeLocalVideoTrack) {
                    return
                }
                if (!OneWayVideoCallPolicy.shouldReceiveRemoteVideo(role, activeCallMediaType)) {
                    safeSetTrackEnabled(track, false)
                    return
                }
                safeSetTrackEnabled(track, true)
                val receiveVideoParticipant = participantForVideoReceive(role)
                val sameReceiver = remoteVideoReceiverId == receiverId
                if (receiverVideoFrameCryptor == null || !sameReceiver) {
                    runCatching { receiverVideoFrameCryptor?.setObserver(null) }
                    runCatching { receiverVideoFrameCryptor?.dispose() }
                    receiverVideoFrameCryptor = null

                    val cryptor = runCatching {
                        FrameCryptorFactory.createFrameCryptorForRtpReceiver(
                            factory,
                            receiver,
                            receiveVideoParticipant,
                            FrameCryptorAlgorithm.AES_GCM,
                            keyProvider
                        )
                    }.onFailure { err ->
                        LayoverFileLogger.logError("WebRTC E2EE: failed creating receiver video FrameCryptor", err)
                    }.getOrNull() ?: return

                    runCatching {
                        cryptor.setKeyIndex(FRAME_KEY_INDEX)
                        cryptor.setEnabled(true)
                        cryptor.setObserver { participantId, newState ->
                            LayoverFileLogger.log("WebRTC E2EE receiver video FrameCryptor[$participantId] -> $newState")
                            callbacks?.onFrameEncryptionStateChanged(isSender = false, state = newState)
                        }
                    }.onFailure { err ->
                        LayoverFileLogger.logError("WebRTC E2EE: failed configuring receiver video FrameCryptor", err)
                        runCatching { cryptor.dispose() }
                        return
                    }
                    remoteVideoReceiverId = receiverId
                    receiverVideoFrameCryptor = cryptor
                    activeRemoteVideoTrack = track
                    _remoteVideoTrack.value = track
                    val trackId = runCatching { track.id() }.getOrDefault("unknown")
                    LayoverFileLogger.log(
                        "WebRTC E2EE: attached receiver video AES-GCM FrameCryptor (participant=$receiveVideoParticipant) & retained remote VideoTrack id=$trackId (receiverId=$receiverId)"
                    )
                } else {
                    val existing = activeRemoteVideoTrack
                    val liveTrack = if (existing != null && safeSetTrackEnabled(existing, true)) {
                        existing
                    } else {
                        safeSetTrackEnabled(track, true)
                        activeRemoteVideoTrack = track
                        track
                    }
                    if (_remoteVideoTrack.value !== liveTrack) {
                        _remoteVideoTrack.value = liveTrack
                    }
                }
            }
        }
    }

    private fun participantForAudioSend(role: VoiceCallRole): String = when (role) {
        VoiceCallRole.CALLER -> PARTICIPANT_CALLER_AUDIO
        VoiceCallRole.CALLEE -> PARTICIPANT_CALLEE_AUDIO
    }

    private fun participantForAudioReceive(role: VoiceCallRole): String = when (role) {
        VoiceCallRole.CALLER -> PARTICIPANT_CALLEE_AUDIO
        VoiceCallRole.CALLEE -> PARTICIPANT_CALLER_AUDIO
    }

    private fun participantForVideoSend(role: VoiceCallRole): String = when (role) {
        VoiceCallRole.CALLER -> PARTICIPANT_CALLER_VIDEO
        VoiceCallRole.CALLEE -> PARTICIPANT_CALLEE_VIDEO
    }

    private fun participantForVideoReceive(role: VoiceCallRole): String = when (role) {
        VoiceCallRole.CALLER -> PARTICIPANT_CALLEE_VIDEO
        VoiceCallRole.CALLEE -> PARTICIPANT_CALLER_VIDEO
    }

    private fun drainBufferedCandidatesLocked(pc: PeerConnection) {
        val count = iceCandidateBuffer.markRemoteDescriptionReadyAndDrain { item ->
            addIceCandidateToPeerConnectionLocked(pc, item)
        }
        if (count > 0) {
            LayoverFileLogger.log("WebRTC: flushed $count buffered remote ICE candidate(s)")
        }
    }

    private fun addIceCandidateToPeerConnectionLocked(
        pc: PeerConnection?,
        item: RemoteIceCandidateData
    ) {
        if (pc == null) return
        val webrtcCandidate = IceCandidate(item.sdpMid ?: "0", item.sdpMLineIndex, item.candidate)
        val added = runCatching { pc.addIceCandidate(webrtcCandidate) }.getOrDefault(false)
        if (!added) {
            LayoverFileLogger.log("WebRTC: addIceCandidate returned false for mid=${item.sdpMid}")
        }
    }

    private fun inspectSelectedIcePair(callbacks: VoiceEngineCallbacks) {
        executor.execute {
            val pc = peerConnection ?: return@execute
            runCatching {
                pc.getStats { report ->
                    val statsMap = report.statsMap
                    val selectedPair = statsMap.values.firstOrNull { stat ->
                        stat.type == "candidate-pair" &&
                            (stat.members["nominated"] == true || stat.members["state"] == "succeeded")
                    } ?: return@getStats
                    val localCandId = selectedPair.members["localCandidateId"] as? String
                    val remoteCandId = selectedPair.members["remoteCandidateId"] as? String
                    val localType = localCandId?.let { statsMap[it]?.members?.get("candidateType") as? String }
                    val remoteType = remoteCandId?.let { statsMap[it]?.members?.get("candidateType") as? String }
                    val label = when {
                        localType == "relay" || remoteType == "relay" -> "TURN relay"
                        localType == "srflx" || remoteType == "srflx" -> "STUN srflx"
                        localType == "prflx" || remoteType == "prflx" -> "NAT prflx"
                        localType != null || remoteType != null -> "Direct (${localType ?: "?"}/${remoteType ?: "?"})"
                        else -> "ICE connected"
                    }
                    LayoverFileLogger.log("WebRTC: selected ICE pair local=$localType remote=$remoteType -> $label")
                    callbacks.onActiveIcePairResolved(label)
                }
            }
        }
    }

    private fun configureCallAudioLocked() {
        if (!audioSessionActive) {
            savedAudioMode = audioManager.mode
            val focusAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(focusAttrs)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener {}
                .build()
            runCatching { audioManager.requestAudioFocus(req) }
            audioFocusRequest = req
            audioSessionActive = true
        }
        runCatching { audioManager.mode = AudioManager.MODE_IN_COMMUNICATION }
        applySpeakerRoutingLocked(isSpeakerOn)
    }

    private fun applySpeakerRoutingLocked(speakerEnabled: Boolean) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (speakerEnabled) {
                    val speakerDevice = audioManager.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                    if (speakerDevice != null) {
                        audioManager.setCommunicationDevice(speakerDevice)
                        return@runCatching
                    }
                } else {
                    val earpiece = audioManager.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE ||
                            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    }
                    if (earpiece != null) {
                        audioManager.setCommunicationDevice(earpiece)
                        return@runCatching
                    } else {
                        audioManager.clearCommunicationDevice()
                        return@runCatching
                    }
                }
            }
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = speakerEnabled
        }.onFailure {
            LayoverFileLogger.logError("WebRTC: failed to switch speaker routing ($speakerEnabled)", it)
        }
    }

    private fun restoreCallAudioLocked() {
        if (!audioSessionActive) return
        audioSessionActive = false
        isMuted = false
        isSpeakerOn = false
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
            }
            audioManager.mode = savedAudioMode
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            audioFocusRequest = null
        }
    }

    private fun disposePeerConnectionLocked() {
        currentSessionToken += 1L
        iceCandidateBuffer.reset()
        activeMediaKeys?.zeroize()
        activeMediaKeys = null
        activeCallRole = null
        activeCallMediaType = CallMediaType.AUDIO

        _localVideoTrack.value = null
        _remoteVideoTrack.value = null
        activeRemoteVideoTrack = null
        frontCameraDisconnected = false
        frontCameraCapturing = false

        // Stop front camera capturer cleanly before releasing texture helper / video source
        runCatching { cameraCapturer?.stopCapture() }
        runCatching { cameraCapturer?.dispose() }
        cameraCapturer = null

        runCatching { activeLocalVideoTrack?.setEnabled(false) }
        runCatching { activeLocalVideoTrack?.dispose() }
        activeLocalVideoTrack = null

        runCatching { videoSource?.dispose() }
        videoSource = null

        runCatching { surfaceTextureHelper?.dispose() }
        surfaceTextureHelper = null

        runCatching { senderAudioFrameCryptor?.setObserver(null) }
        runCatching { senderAudioFrameCryptor?.setEnabled(false) }
        runCatching { senderAudioFrameCryptor?.dispose() }
        senderAudioFrameCryptor = null

        runCatching { receiverAudioFrameCryptor?.setObserver(null) }
        runCatching { receiverAudioFrameCryptor?.setEnabled(false) }
        runCatching { receiverAudioFrameCryptor?.dispose() }
        receiverAudioFrameCryptor = null

        runCatching { senderVideoFrameCryptor?.setObserver(null) }
        runCatching { senderVideoFrameCryptor?.setEnabled(false) }
        runCatching { senderVideoFrameCryptor?.dispose() }
        senderVideoFrameCryptor = null

        runCatching { receiverVideoFrameCryptor?.setObserver(null) }
        runCatching { receiverVideoFrameCryptor?.setEnabled(false) }
        runCatching { receiverVideoFrameCryptor?.dispose() }
        receiverVideoFrameCryptor = null

        runCatching { frameCryptorKeyProvider?.dispose() }
        frameCryptorKeyProvider = null

        localAudioRtpSender = null
        localVideoRtpSender = null
        remoteAudioReceiverId = null
        remoteVideoReceiverId = null

        runCatching { localAudioTrack?.setEnabled(false) }
        runCatching { localAudioTrack?.dispose() }
        localAudioTrack = null
        runCatching { audioSource?.dispose() }
        audioSource = null
        runCatching { peerConnection?.close() }
        runCatching { peerConnection?.dispose() }
        peerConnection = null
    }

    private fun audioProcessingConstraints(): MediaConstraints = MediaConstraints().apply {
        mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
        mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
        mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
        mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
    }

    private fun sdpConstraintsFor(
        role: VoiceCallRole,
        callMediaType: CallMediaType
    ): MediaConstraints = MediaConstraints().apply {
        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
        mandatory.add(
            MediaConstraints.KeyValuePair(
                "OfferToReceiveVideo",
                if (OneWayVideoCallPolicy.shouldOfferToReceiveVideo(role, callMediaType)) "true" else "false"
            )
        )
    }

    private open class SimpleSdpObserver(private val label: String) : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {
            LayoverFileLogger.logError("WebRTC $label onCreateFailure: $error")
        }

        override fun onSetFailure(error: String?) {
            LayoverFileLogger.logError("WebRTC $label onSetFailure: $error")
        }
    }
}
