package com.intj.layover.calling

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import com.intj.layover.diagnostics.LayoverFileLogger
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.FrameCryptor
import org.webrtc.FrameCryptorAlgorithm
import org.webrtc.FrameCryptorFactory
import org.webrtc.FrameCryptorKeyProvider
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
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
 * Audio-only WebRTC `PeerConnection` engine configured for:
 * - `UNIFIED_PLAN` + `GATHER_CONTINUALLY`
 * - STUN + Metered Open Relay TURN (UDP & TCP) ICE servers
 * - Hardware AEC/NS + voice audio constraints (zero video tracks)
 * - End-to-end frame-level AES-GCM encryption via native WebRTC [FrameCryptor] above DTLS-SRTP,
 *   with `discardFrameWhenCryptorNotReady = true` so no unencrypted audio frame ever leaves or plays
 * - Trickle ICE candidate buffering before `setRemoteDescription` completes
 * - Android [AudioManager] focus + earpiece/speakerphone routing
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
        private const val LOCAL_STREAM_ID = "layover_voice_stream"
        private const val PARTICIPANT_CALLER = "caller"
        private const val PARTICIPANT_CALLEE = "callee"
        private const val FRAME_KEY_INDEX = 0
        private val FRAME_CRYPTOR_RATCHET_SALT =
            "layover-voice-e2ee-v1-frame-salt".toByteArray(Charsets.UTF_8)
    }

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LayoverWebRtcVoice").apply { isDaemon = true }
    }
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val iceCandidateBuffer = IceCandidateBuffer()

    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var audioDeviceModule: JavaAudioDeviceModule? = null
    private var peerConnection: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var localAudioRtpSender: RtpSender? = null
    private var remoteAudioRtpReceiver: RtpReceiver? = null
    private var frameCryptorKeyProvider: FrameCryptorKeyProvider? = null
    private var senderFrameCryptor: FrameCryptor? = null
    private var receiverFrameCryptor: FrameCryptor? = null
    private var activeCallRole: VoiceCallRole? = null
    private var activeMediaKeys: VoiceCallMediaKeys? = null
    private var callbacks: VoiceEngineCallbacks? = null

    private var savedAudioMode: Int = AudioManager.MODE_NORMAL
    private var audioFocusRequest: AudioFocusRequest? = null
    private var audioSessionActive: Boolean = false
    private var isMuted: Boolean = false
    private var isSpeakerOn: Boolean = false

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

        val factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setOptions(PeerConnectionFactory.Options())
            .createPeerConnectionFactory()
        peerConnectionFactory = factory
        return factory
    }

    fun startOutgoingOffer(
        callbacks: VoiceEngineCallbacks,
        onOfferCreated: (sdp: String) -> Unit,
        onFailure: (reason: String) -> Unit
    ) {
        executor.execute {
            runCatching {
                disposePeerConnectionLocked()
                this.callbacks = callbacks
                this.activeCallRole = VoiceCallRole.CALLER
                iceCandidateBuffer.reset()
                configureCallAudioLocked()

                val pc = createAudioOnlyPeerConnectionLocked(VoiceCallRole.CALLER, callbacks)
                    ?: throw IllegalStateException("Failed to create PeerConnection")

                pc.createOffer(
                    object : SimpleSdpObserver("createOffer") {
                        override fun onCreateSuccess(desc: SessionDescription?) {
                            if (desc == null) {
                                onFailure("Empty SDP offer generated")
                                return
                            }
                            executor.execute {
                                val currentPc = peerConnection ?: return@execute
                                currentPc.setLocalDescription(
                                    object : SimpleSdpObserver("setLocalOffer") {
                                        override fun onSetSuccess() {
                                            LayoverFileLogger.log("WebRTC: local SDP offer set (len=${desc.description.length})")
                                            onOfferCreated(desc.description)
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
                    audioOnlySdpConstraints()
                )
            }.onFailure { err ->
                LayoverFileLogger.logError("WebRTC startOutgoingOffer failed", err)
                onFailure(err.message ?: "Failed to start outgoing call")
            }
        }
    }

    fun acceptIncomingOffer(
        remoteOfferSdp: String,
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
                iceCandidateBuffer.reset()
                preBufferedCandidates.forEach { candidate ->
                    iceCandidateBuffer.enqueueOrDeliver(candidate) {}
                }
                configureCallAudioLocked()

                val pc = createAudioOnlyPeerConnectionLocked(VoiceCallRole.CALLEE, callbacks)
                    ?: throw IllegalStateException("Failed to create PeerConnection")

                val remoteDesc = SessionDescription(SessionDescription.Type.OFFER, remoteOfferSdp)
                pc.setRemoteDescription(
                    object : SimpleSdpObserver("setRemoteOffer") {
                        override fun onSetSuccess() {
                            executor.execute {
                                val currentPc = peerConnection ?: return@execute
                                ensureReceiverFrameCryptorAttachedLocked(currentPc)
                                drainBufferedCandidatesLocked(currentPc)
                                currentPc.createAnswer(
                                    object : SimpleSdpObserver("createAnswer") {
                                        override fun onCreateSuccess(desc: SessionDescription?) {
                                            if (desc == null) {
                                                onFailure("Empty SDP answer generated")
                                                return
                                            }
                                            executor.execute {
                                                val pcNow = peerConnection ?: return@execute
                                                pcNow.setLocalDescription(
                                                    object : SimpleSdpObserver("setLocalAnswer") {
                                                        override fun onSetSuccess() {
                                                            LayoverFileLogger.log(
                                                                "WebRTC: local SDP answer set (len=${desc.description.length})"
                                                            )
                                                            onAnswerCreated(desc.description)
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
                                    audioOnlySdpConstraints()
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

                val callerKeySet = keyProvider.setKey(
                    PARTICIPANT_CALLER,
                    FRAME_KEY_INDEX,
                    keys.callerToCalleeKey
                )
                val calleeKeySet = keyProvider.setKey(
                    PARTICIPANT_CALLEE,
                    FRAME_KEY_INDEX,
                    keys.calleeToCallerKey
                )
                if (!callerKeySet || !calleeKeySet) {
                    throw IllegalStateException("Failed to install directional FrameCryptor keys")
                }

                senderFrameCryptor?.apply {
                    setKeyIndex(FRAME_KEY_INDEX)
                    setEnabled(true)
                }
                peerConnection?.let { pc ->
                    ensureReceiverFrameCryptorAttachedLocked(pc)
                }
                receiverFrameCryptor?.apply {
                    setKeyIndex(FRAME_KEY_INDEX)
                    setEnabled(true)
                }

                LayoverFileLogger.log(
                    "WebRTC E2EE: installed directional AES-GCM FrameCryptor keys (role=$role, callId=${keys.callId})"
                )
                onInstalled()
            }.onFailure { err ->
                LayoverFileLogger.logError("WebRTC E2EE: failed to install frame encryption keys", err)
                onFailure("Failed to activate end-to-end audio frame encryption.")
            }
        }
    }

    fun applyRemoteAnswer(
        remoteAnswerSdp: String,
        onApplied: () -> Unit,
        onFailure: (reason: String) -> Unit
    ) {
        executor.execute {
            val pc = peerConnection
            if (pc == null) {
                onFailure("No active PeerConnection for CALL_ANSWER")
                return@execute
            }
            val remoteDesc = SessionDescription(SessionDescription.Type.ANSWER, remoteAnswerSdp)
            pc.setRemoteDescription(
                object : SimpleSdpObserver("setRemoteAnswer") {
                    override fun onSetSuccess() {
                        executor.execute {
                            val currentPc = peerConnection ?: return@execute
                            ensureReceiverFrameCryptorAttachedLocked(currentPc)
                            drainBufferedCandidatesLocked(currentPc)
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

    fun setMuted(muted: Boolean) {
        executor.execute {
            isMuted = muted
            localAudioTrack?.setEnabled(!muted)
            runCatching { audioDeviceModule?.setMicrophoneMute(muted) }
            LayoverFileLogger.log("WebRTC: microphone muted=$muted")
        }
    }

    fun setSpeakerphone(enabled: Boolean) {
        executor.execute {
            isSpeakerOn = enabled
            applySpeakerRoutingLocked(enabled)
            LayoverFileLogger.log("WebRTC: speakerphone enabled=$enabled")
        }
    }

    fun endCall() {
        executor.execute {
            disposePeerConnectionLocked()
            restoreCallAudioLocked()
            callbacks = null
        }
    }

    private fun createAudioOnlyPeerConnectionLocked(
        role: VoiceCallRole,
        callbacks: VoiceEngineCallbacks
    ): PeerConnection? {
        val factory = ensureFactoryLocked()
        val iceServers = iceServersProvider()
        LayoverFileLogger.log(
            "WebRTC: creating PeerConnection with ${iceServers.size} ICE servers (UNIFIED_PLAN + AES-GCM FrameCryptor)"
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
                        handleRemoteAudioReceiverLocked(receiver)
                    }
                }

                override fun onTrack(transceiver: RtpTransceiver?) {
                    val receiver = transceiver?.receiver ?: return
                    executor.execute {
                        handleRemoteAudioReceiverLocked(receiver)
                    }
                }
            }
        ) ?: return null

        val source = factory.createAudioSource(audioProcessingConstraints())
        val track = factory.createAudioTrack(LOCAL_AUDIO_TRACK_ID, source).apply {
            setEnabled(!isMuted)
        }
        val sender = pc.addTrack(track, listOf(LOCAL_STREAM_ID))
        localAudioRtpSender = sender

        if (sender != null) {
            val sendParticipant = participantForSend(role)
            val cryptor = FrameCryptorFactory.createFrameCryptorForRtpSender(
                factory,
                sender,
                sendParticipant,
                FrameCryptorAlgorithm.AES_GCM,
                keyProvider
            )
            cryptor.setKeyIndex(FRAME_KEY_INDEX)
            cryptor.setEnabled(true)
            cryptor.setObserver { participantId, newState ->
                LayoverFileLogger.log("WebRTC E2EE sender FrameCryptor[$participantId] -> $newState")
                this.callbacks?.onFrameEncryptionStateChanged(isSender = true, state = newState)
            }
            senderFrameCryptor = cryptor
            LayoverFileLogger.log("WebRTC E2EE: attached sender AES-GCM FrameCryptor (participant=$sendParticipant)")
        } else {
            throw IllegalStateException("Failed to create audio RtpSender for FrameCryptor")
        }

        peerConnection = pc
        audioSource = source
        localAudioTrack = track
        return pc
    }

    private fun ensureReceiverFrameCryptorAttachedLocked(pc: PeerConnection) {
        if (receiverFrameCryptor != null) return
        val audioReceiver = pc.receivers.firstOrNull { it.track() is AudioTrack }
            ?: pc.receivers.firstOrNull()
        if (audioReceiver != null) {
            handleRemoteAudioReceiverLocked(audioReceiver)
        }
    }

    private fun handleRemoteAudioReceiverLocked(receiver: RtpReceiver) {
        val track = receiver.track()
        if (track is AudioTrack) {
            track.setEnabled(true)
        }
        if (receiverFrameCryptor != null && remoteAudioRtpReceiver?.id() == receiver.id()) {
            return
        }
        val factory = peerConnectionFactory ?: return
        val keyProvider = frameCryptorKeyProvider ?: return
        val role = activeCallRole ?: return

        runCatching { receiverFrameCryptor?.setObserver(null) }
        runCatching { receiverFrameCryptor?.dispose() }
        receiverFrameCryptor = null

        val receiveParticipant = participantForReceive(role)
        val cryptor = FrameCryptorFactory.createFrameCryptorForRtpReceiver(
            factory,
            receiver,
            receiveParticipant,
            FrameCryptorAlgorithm.AES_GCM,
            keyProvider
        )
        cryptor.setKeyIndex(FRAME_KEY_INDEX)
        cryptor.setEnabled(true)
        cryptor.setObserver { participantId, newState ->
            LayoverFileLogger.log("WebRTC E2EE receiver FrameCryptor[$participantId] -> $newState")
            callbacks?.onFrameEncryptionStateChanged(isSender = false, state = newState)
        }
        remoteAudioRtpReceiver = receiver
        receiverFrameCryptor = cryptor
        LayoverFileLogger.log(
            "WebRTC E2EE: attached receiver AES-GCM FrameCryptor (participant=$receiveParticipant, trackId=${track?.id()})"
        )
    }

    private fun participantForSend(role: VoiceCallRole): String = when (role) {
        VoiceCallRole.CALLER -> PARTICIPANT_CALLER
        VoiceCallRole.CALLEE -> PARTICIPANT_CALLEE
    }

    private fun participantForReceive(role: VoiceCallRole): String = when (role) {
        VoiceCallRole.CALLER -> PARTICIPANT_CALLEE
        VoiceCallRole.CALLEE -> PARTICIPANT_CALLER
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
        iceCandidateBuffer.reset()
        activeMediaKeys?.zeroize()
        activeMediaKeys = null
        activeCallRole = null

        runCatching { senderFrameCryptor?.setObserver(null) }
        runCatching { senderFrameCryptor?.setEnabled(false) }
        runCatching { senderFrameCryptor?.dispose() }
        senderFrameCryptor = null

        runCatching { receiverFrameCryptor?.setObserver(null) }
        runCatching { receiverFrameCryptor?.setEnabled(false) }
        runCatching { receiverFrameCryptor?.dispose() }
        receiverFrameCryptor = null

        runCatching { frameCryptorKeyProvider?.dispose() }
        frameCryptorKeyProvider = null

        localAudioRtpSender = null
        remoteAudioRtpReceiver = null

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

    private fun audioOnlySdpConstraints(): MediaConstraints = MediaConstraints().apply {
        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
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
