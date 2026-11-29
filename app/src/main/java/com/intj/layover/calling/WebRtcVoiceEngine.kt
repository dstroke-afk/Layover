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
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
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
    fun onEngineError(message: String)
}

/**
 * Audio-only WebRTC `PeerConnection` engine configured for:
 * - `UNIFIED_PLAN` + `GATHER_CONTINUALLY`
 * - STUN + Metered Open Relay TURN (UDP & TCP) ICE servers
 * - Hardware AEC/NS + voice audio constraints (zero video tracks)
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
                iceCandidateBuffer.reset()
                configureCallAudioLocked()

                val pc = createAudioOnlyPeerConnectionLocked(callbacks)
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
                iceCandidateBuffer.reset()
                preBufferedCandidates.forEach { candidate ->
                    iceCandidateBuffer.enqueueOrDeliver(candidate) {}
                }
                configureCallAudioLocked()

                val pc = createAudioOnlyPeerConnectionLocked(callbacks)
                    ?: throw IllegalStateException("Failed to create PeerConnection")

                val remoteDesc = SessionDescription(SessionDescription.Type.OFFER, remoteOfferSdp)
                pc.setRemoteDescription(
                    object : SimpleSdpObserver("setRemoteOffer") {
                        override fun onSetSuccess() {
                            executor.execute {
                                val currentPc = peerConnection ?: return@execute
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

    private fun createAudioOnlyPeerConnectionLocked(callbacks: VoiceEngineCallbacks): PeerConnection? {
        val factory = ensureFactoryLocked()
        val iceServers = iceServersProvider()
        LayoverFileLogger.log("WebRTC: creating PeerConnection with ${iceServers.size} ICE servers (UNIFIED_PLAN + GATHER_CONTINUALLY)")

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
                    val track = receiver?.track()
                    if (track is AudioTrack) {
                        track.setEnabled(true)
                        LayoverFileLogger.log("WebRTC: remote audio track enabled id=${track.id()}")
                    }
                }

                override fun onTrack(transceiver: RtpTransceiver?) {
                    val track = transceiver?.receiver?.track()
                    if (track is AudioTrack) {
                        track.setEnabled(true)
                        LayoverFileLogger.log("WebRTC: remote audio transceiver track enabled id=${track.id()}")
                    }
                }
            }
        ) ?: return null

        val source = factory.createAudioSource(audioProcessingConstraints())
        val track = factory.createAudioTrack(LOCAL_AUDIO_TRACK_ID, source).apply {
            setEnabled(!isMuted)
        }
        pc.addTrack(track, listOf(LOCAL_STREAM_ID))

        peerConnection = pc
        audioSource = source
        localAudioTrack = track
        return pc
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
