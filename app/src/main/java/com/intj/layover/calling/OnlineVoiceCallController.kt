package com.intj.layover.calling

import android.content.Context
import com.intj.layover.diagnostics.LayoverFileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.webrtc.PeerConnection
import java.util.Locale

enum class VoiceCallPhase {
    IDLE,
    OUTGOING_RINGING,
    INCOMING_RINGING,
    CONNECTING,
    CONNECTED
}

/**
 * UI state for Phase 2 online WebRTC voice calling.
 *
 * IMPORTANT: Never display [identity]'s `onlineKey` or any internal routing key in UI text,
 * dialogs, snackbars, or banners. UI components must only render [remotePeerName] (human-readable
 * display name) and non-identifying call/status messages.
 */
data class VoiceCallUiState(
    val identity: OnlineIdentity? = null,
    val signalingUrl: String = "",
    val connectionState: SignalingConnectionState = SignalingConnectionState.Disconnected,
    val callPhase: VoiceCallPhase = VoiceCallPhase.IDLE,
    val remotePeerName: String? = null,
    val isMuted: Boolean = false,
    val isSpeakerOn: Boolean = false,
    val callConnectedAtMillis: Long? = null,
    val iceRouteLabel: String? = null,
    val statusBanner: String? = null,
    val isPeerOfflineError: Boolean = false
)

/**
 * Coordinates [OnlineIdentityManager], [SignalingWebSocketClient], and [WebRtcVoiceEngine]
 * for Phase 2 online WebRTC E2EE voice calling without exposing `online_key` anywhere in the UI.
 */
class OnlineVoiceCallController(
    private val appContext: Context,
    private val identityManager: OnlineIdentityManager = OnlineIdentityManager(appContext),
    private val voiceEngine: WebRtcVoiceEngine = WebRtcVoiceEngine(appContext),
    private val peerDisplayNameResolver: (onlineKey: String) -> String? = { null },
    private val onLocalIdentityReady: (OnlineIdentity) -> Unit = {}
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val signalingClient = SignalingWebSocketClient(
        scope = scope,
        onKeyCollision = { collidedKey ->
            identityManager.regenerateOnKeyCollision(collidedKey)?.also { updated ->
                onLocalIdentityReady(updated)
            }
        }
    )

    private val _uiState = MutableStateFlow(
        VoiceCallUiState(signalingUrl = identityManager.signalingUrl.value)
    )
    val uiState: StateFlow<VoiceCallUiState> = _uiState.asStateFlow()

    private val pendingLock = Any()

    // Strictly internal routing key for the active/ringing call; never surfaced to UI state text.
    @Volatile
    private var activeRemotePeerKey: String? = null
    private var pendingIncomingOfferSdp: String? = null
    private val pendingIncomingCandidates = mutableListOf<RemoteIceCandidateData>()

    init {
        signalingClient.attachNetworkMonitor(appContext)

        scope.launch {
            identityManager.identity.collect { identity ->
                _uiState.update { it.copy(identity = identity) }
                if (identity != null) {
                    onLocalIdentityReady(identity)
                }
            }
        }
        scope.launch {
            identityManager.signalingUrl.collect { url ->
                _uiState.update { it.copy(signalingUrl = url) }
            }
        }
        scope.launch {
            signalingClient.connectionState.collect { connState ->
                _uiState.update { it.copy(connectionState = connState) }
            }
        }
        scope.launch {
            signalingClient.events.collect { event ->
                handleSignalingEvent(event)
            }
        }
    }

    /**
     * Initializes persisted identity for [username] (if non-blank) and connects to the signaling
     * server. Safe to call repeatedly across lifecycle events and profile updates.
     */
    fun syncUsernameAndConnect(username: String) {
        scope.launch {
            val loaded = if (username.isNotBlank()) {
                identityManager.ensureIdentityForUsername(username)
            } else {
                identityManager.loadPersistedState()
            }
            val url = identityManager.signalingUrl.value
            if (loaded != null) {
                onLocalIdentityReady(loaded)
                if (OnlineIdentityRules.isValidSignalingUrl(url)) {
                    signalingClient.connect(url, loaded)
                }
            }
        }
    }

    fun reconnectNow() {
        scope.launch {
            val identity = identityManager.identity.value ?: identityManager.loadPersistedState()
            val url = identityManager.signalingUrl.value
            if (identity != null && OnlineIdentityRules.isValidSignalingUrl(url)) {
                signalingClient.connect(url, identity)
            }
        }
    }

    fun clearStatusBanner() {
        _uiState.update { it.copy(statusBanner = null, isPeerOfflineError = false) }
    }

    fun notifyPeerUnavailableForCall(peerDisplayName: String, message: String) {
        val safeName = peerDisplayName.trim().ifBlank { "This peer" }
        _uiState.update {
            it.copy(
                statusBanner = message.ifBlank { "$safeName cannot be reached for voice calls right now." },
                isPeerOfflineError = true
            )
        }
    }

    /**
     * Directly initiates an encrypted WebRTC voice call to [rawTargetOnlineKey] while presenting
     * ONLY [targetDisplayName] in all UI state and status banners.
     */
    fun startOutgoingCall(
        rawTargetOnlineKey: String,
        targetDisplayName: String
    ): DialTargetValidationResult {
        val currentState = _uiState.value
        val selfIdentity = currentState.identity
        val safeDisplayName = targetDisplayName.trim().ifBlank { "Layover Peer" }

        val validation = OnlineIdentityRules.validateDialTarget(
            rawTarget = rawTargetOnlineKey,
            selfOnlineKey = selfIdentity?.onlineKey
        )
        if (validation is DialTargetValidationResult.Invalid) {
            _uiState.update {
                it.copy(
                    statusBanner = "Voice calling isn't ready for $safeDisplayName yet.",
                    isPeerOfflineError = false
                )
            }
            return validation
        }

        if (currentState.callPhase != VoiceCallPhase.IDLE) {
            val err = DialTargetValidationResult.Invalid("Another call is already in progress.")
            _uiState.update { it.copy(statusBanner = err.reason, isPeerOfflineError = false) }
            return err
        }

        if (!signalingClient.isRegistered() || selfIdentity == null) {
            reconnectNow()
            val err = DialTargetValidationResult.Invalid(
                "Connecting to voice calling service. Please try again in a moment."
            )
            _uiState.update { it.copy(statusBanner = err.reason, isPeerOfflineError = false) }
            return err
        }

        val targetKey = (validation as DialTargetValidationResult.Valid).normalizedTargetKey
        synchronized(pendingLock) {
            activeRemotePeerKey = targetKey
            pendingIncomingOfferSdp = null
            pendingIncomingCandidates.clear()
        }

        _uiState.update {
            it.copy(
                callPhase = VoiceCallPhase.OUTGOING_RINGING,
                remotePeerName = safeDisplayName,
                isMuted = false,
                isSpeakerOn = false,
                callConnectedAtMillis = null,
                iceRouteLabel = null,
                statusBanner = "Calling $safeDisplayName...",
                isPeerOfflineError = false
            )
        }

        voiceEngine.startOutgoingOffer(
            callbacks = createVoiceCallbacks(targetKey),
            onOfferCreated = { offerSdp ->
                val inviteJson = SignalingJsonCodec.encodeCallInvite(
                    to = targetKey,
                    sdp = offerSdp,
                    callerUsername = selfIdentity.username
                )
                val sent = signalingClient.sendJson(inviteJson)
                if (!sent) {
                    LayoverFileLogger.logError("VoiceCall: failed to send CALL_INVITE")
                    resetCallToIdle(
                        banner = "Could not reach voice calling server. Check your internet connection.",
                        isPeerOffline = false
                    )
                } else {
                    LayoverFileLogger.log("VoiceCall -> CALL_INVITE sent for peer=$safeDisplayName")
                }
            },
            onFailure = { reason ->
                resetCallToIdle(banner = reason, isPeerOffline = false)
            }
        )
        return validation
    }

    fun acceptIncomingCall() {
        val state = _uiState.value
        val callerKey: String?
        val offerSdp: String?
        val bufferedCandidates: List<RemoteIceCandidateData>
        synchronized(pendingLock) {
            callerKey = activeRemotePeerKey
            offerSdp = pendingIncomingOfferSdp
            bufferedCandidates = pendingIncomingCandidates.toList()
            pendingIncomingOfferSdp = null
            pendingIncomingCandidates.clear()
        }
        if (state.callPhase != VoiceCallPhase.INCOMING_RINGING || callerKey.isNullOrBlank()) {
            return
        }
        if (offerSdp.isNullOrBlank()) {
            resetCallToIdle(banner = "Incoming call expired.", isPeerOffline = false)
            return
        }

        _uiState.update {
            it.copy(
                callPhase = VoiceCallPhase.CONNECTING,
                statusBanner = "Connecting audio...",
                isPeerOfflineError = false
            )
        }

        voiceEngine.acceptIncomingOffer(
            remoteOfferSdp = offerSdp,
            preBufferedCandidates = bufferedCandidates,
            callbacks = createVoiceCallbacks(callerKey),
            onAnswerCreated = { answerSdp ->
                val answerJson = SignalingJsonCodec.encodeCallAnswer(
                    to = callerKey,
                    sdp = answerSdp
                )
                val sent = signalingClient.sendJson(answerJson)
                if (!sent) {
                    resetCallToIdle(
                        banner = "Could not answer call (disconnected from server).",
                        isPeerOffline = false
                    )
                } else {
                    LayoverFileLogger.log("VoiceCall -> CALL_ANSWER sent")
                }
            },
            onFailure = { reason ->
                resetCallToIdle(banner = reason, isPeerOffline = false)
            }
        )
    }

    fun rejectIncomingCall() {
        val state = _uiState.value
        val callerKey = activeRemotePeerKey
        if (state.callPhase == VoiceCallPhase.INCOMING_RINGING && !callerKey.isNullOrBlank()) {
            val hangupJson = SignalingJsonCodec.encodeCallHangup(to = callerKey, reason = "REJECTED")
            signalingClient.sendJson(hangupJson)
            LayoverFileLogger.log("VoiceCall -> rejected incoming call")
        }
        resetCallToIdle(banner = "Call declined.", isPeerOffline = false)
    }

    fun hangUp() {
        val state = _uiState.value
        val targetKey = activeRemotePeerKey
        if (state.callPhase != VoiceCallPhase.IDLE && !targetKey.isNullOrBlank()) {
            val hangupJson = SignalingJsonCodec.encodeCallHangup(to = targetKey, reason = "HANGUP")
            signalingClient.sendJson(hangupJson)
            LayoverFileLogger.log("VoiceCall -> CALL_HANGUP sent")
        }
        resetCallToIdle(banner = "Call ended.", isPeerOffline = false)
    }

    fun toggleMute() {
        val next = !_uiState.value.isMuted
        voiceEngine.setMuted(next)
        _uiState.update { it.copy(isMuted = next) }
    }

    fun toggleSpeaker() {
        val next = !_uiState.value.isSpeakerOn
        voiceEngine.setSpeakerphone(next)
        _uiState.update { it.copy(isSpeakerOn = next) }
    }

    private fun handleSignalingEvent(event: SignalingEvent) {
        when (event) {
            is SignalingEvent.RegisterResult -> {
                // Connection state is tracked directly by SignalingWebSocketClient.
            }

            is SignalingEvent.CallInvite -> {
                val fromKey = event.from.trim().lowercase(Locale.ROOT)
                val current = _uiState.value
                if (current.callPhase != VoiceCallPhase.IDLE) {
                    LayoverFileLogger.log("VoiceCall: busy; rejecting incoming CALL_INVITE")
                    signalingClient.sendJson(
                        SignalingJsonCodec.encodeCallHangup(to = fromKey, reason = "BUSY")
                    )
                    return
                }
                val resolvedCallerName = peerDisplayNameResolver(fromKey)
                    ?.takeIf { it.isNotBlank() }
                    ?: event.callerUsername?.trim()?.takeIf { it.isNotBlank() }
                    ?: "Layover Peer"

                synchronized(pendingLock) {
                    activeRemotePeerKey = fromKey
                    pendingIncomingOfferSdp = event.sdp
                    pendingIncomingCandidates.clear()
                }
                LayoverFileLogger.log("VoiceCall <- incoming CALL_INVITE from peer=$resolvedCallerName")
                _uiState.update {
                    it.copy(
                        callPhase = VoiceCallPhase.INCOMING_RINGING,
                        remotePeerName = resolvedCallerName,
                        isMuted = false,
                        isSpeakerOn = false,
                        callConnectedAtMillis = null,
                        iceRouteLabel = null,
                        statusBanner = "Incoming encrypted voice call",
                        isPeerOfflineError = false
                    )
                }
            }

            is SignalingEvent.CallAnswer -> {
                val fromKey = event.from.trim().lowercase(Locale.ROOT)
                val current = _uiState.value
                val expectedKey = activeRemotePeerKey
                if (current.callPhase != VoiceCallPhase.OUTGOING_RINGING ||
                    !fromKey.equals(expectedKey, ignoreCase = true)
                ) {
                    LayoverFileLogger.log("VoiceCall: ignoring unexpected CALL_ANSWER")
                    return
                }
                LayoverFileLogger.log("VoiceCall <- CALL_ANSWER received; applying remote SDP")
                _uiState.update {
                    it.copy(
                        callPhase = VoiceCallPhase.CONNECTING,
                        statusBanner = "Connecting audio..."
                    )
                }
                voiceEngine.applyRemoteAnswer(
                    remoteAnswerSdp = event.sdp,
                    onApplied = {
                        LayoverFileLogger.log("VoiceCall: remote answer applied")
                    },
                    onFailure = { reason ->
                        resetCallToIdle(banner = reason, isPeerOffline = false)
                    }
                )
            }

            is SignalingEvent.IceCandidate -> {
                val fromKey = event.from.trim().lowercase(Locale.ROOT)
                val current = _uiState.value
                val expectedKey = activeRemotePeerKey
                if (!fromKey.equals(expectedKey, ignoreCase = true)) {
                    return
                }
                val candidate = RemoteIceCandidateData(
                    sdpMid = event.sdpMid,
                    sdpMLineIndex = event.sdpMLineIndex,
                    candidate = event.candidate
                )
                if (current.callPhase == VoiceCallPhase.INCOMING_RINGING) {
                    synchronized(pendingLock) {
                        pendingIncomingCandidates.add(candidate)
                    }
                } else if (current.callPhase != VoiceCallPhase.IDLE) {
                    voiceEngine.addRemoteIceCandidate(candidate)
                }
            }

            is SignalingEvent.CallHangup -> {
                val fromKey = event.from.trim().lowercase(Locale.ROOT)
                val current = _uiState.value
                val expectedKey = activeRemotePeerKey
                if (current.callPhase != VoiceCallPhase.IDLE &&
                    fromKey.equals(expectedKey, ignoreCase = true)
                ) {
                    val peerName = current.remotePeerName?.takeIf { it.isNotBlank() } ?: "Peer"
                    val reasonText = when (event.reason?.uppercase(Locale.ROOT)) {
                        "BUSY" -> "$peerName is busy on another call."
                        "REJECTED" -> "$peerName declined the call."
                        else -> "Call ended by $peerName."
                    }
                    resetCallToIdle(banner = reasonText, isPeerOffline = false)
                }
            }

            is SignalingEvent.SignalFailed -> {
                val current = _uiState.value
                val expectedKey = activeRemotePeerKey
                val matchesActive = expectedKey.isNullOrBlank() ||
                    event.to.equals(expectedKey, ignoreCase = true)
                val peerName = current.remotePeerName?.takeIf { it.isNotBlank() }
                    ?: peerDisplayNameResolver(event.to)?.takeIf { it.isNotBlank() }
                    ?: "Peer"
                if (event.isPeerOffline && matchesActive) {
                    LayoverFileLogger.log(
                        "VoiceCall <- SIGNAL_FAILED PEER_OFFLINE signalType=${event.signalType}"
                    )
                    resetCallToIdle(
                        banner = "$peerName is currently offline.",
                        isPeerOffline = true
                    )
                } else if (matchesActive) {
                    resetCallToIdle(
                        banner = "Could not connect voice call to $peerName.",
                        isPeerOffline = false
                    )
                }
            }

            is SignalingEvent.ServerError -> {
                LayoverFileLogger.log("VoiceCall <- ServerError code=${event.code}")
                if (_uiState.value.callPhase != VoiceCallPhase.IDLE) {
                    resetCallToIdle(
                        banner = "Voice call service error. Please try again.",
                        isPeerOffline = false
                    )
                }
            }
        }
    }

    private fun createVoiceCallbacks(targetPeerKey: String): VoiceEngineCallbacks {
        return object : VoiceEngineCallbacks {
            override fun onLocalIceCandidate(candidate: RemoteIceCandidateData) {
                val json = SignalingJsonCodec.encodeIceCandidate(
                    to = targetPeerKey,
                    candidate = candidate.candidate,
                    sdpMid = candidate.sdpMid,
                    sdpMLineIndex = candidate.sdpMLineIndex
                )
                signalingClient.sendJson(json)
            }

            override fun onIceConnectionStateChanged(state: PeerConnection.IceConnectionState) {
                when (state) {
                    PeerConnection.IceConnectionState.CHECKING -> {
                        _uiState.update { current ->
                            if (current.callPhase == VoiceCallPhase.IDLE) current
                            else current.copy(
                                callPhase = VoiceCallPhase.CONNECTING,
                                statusBanner = "Connecting encrypted audio..."
                            )
                        }
                    }

                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        _uiState.update { current ->
                            if (current.callPhase == VoiceCallPhase.IDLE) current
                            else current.copy(
                                callPhase = VoiceCallPhase.CONNECTED,
                                callConnectedAtMillis = current.callConnectedAtMillis
                                    ?: System.currentTimeMillis(),
                                statusBanner = "End-to-end encrypted voice call"
                            )
                        }
                    }

                    PeerConnection.IceConnectionState.FAILED -> {
                        resetCallToIdle(
                            banner = "Call connection failed. Please try again.",
                            isPeerOffline = false
                        )
                    }

                    PeerConnection.IceConnectionState.DISCONNECTED -> {
                        _uiState.update { current ->
                            if (current.callPhase == VoiceCallPhase.CONNECTED) {
                                current.copy(statusBanner = "Reconnecting audio...")
                            } else {
                                current
                            }
                        }
                    }

                    else -> {}
                }
            }

            override fun onActiveIcePairResolved(description: String) {
                _uiState.update { current ->
                    if (current.callPhase == VoiceCallPhase.IDLE) current
                    else current.copy(iceRouteLabel = description)
                }
            }

            override fun onEngineError(message: String) {
                resetCallToIdle(banner = message, isPeerOffline = false)
            }
        }
    }

    private fun resetCallToIdle(banner: String?, isPeerOffline: Boolean) {
        synchronized(pendingLock) {
            activeRemotePeerKey = null
            pendingIncomingOfferSdp = null
            pendingIncomingCandidates.clear()
        }
        voiceEngine.endCall()
        _uiState.update {
            it.copy(
                callPhase = VoiceCallPhase.IDLE,
                remotePeerName = null,
                isMuted = false,
                isSpeakerOn = false,
                callConnectedAtMillis = null,
                iceRouteLabel = null,
                statusBanner = banner,
                isPeerOfflineError = isPeerOffline
            )
        }
    }
}
