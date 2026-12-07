package com.intj.layover.calling

import android.content.Context
import com.intj.layover.diagnostics.LayoverFileLogger
import com.intj.layover.notifications.AndroidIncomingCallNotificationPresenter
import com.intj.layover.notifications.IncomingCallNotificationCoordinator
import com.intj.layover.notifications.IncomingCallNotificationPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.webrtc.EglBase
import org.webrtc.FrameCryptor
import org.webrtc.PeerConnection
import org.webrtc.VideoTrack
import java.util.Locale

enum class VoiceCallPhase {
    IDLE,
    OUTGOING_RINGING,
    INCOMING_RINGING,
    CONNECTING,
    CONNECTED
}

/**
 * Resolved profile picture data for a remote call peer (cropped full-res disk path preferred,
 * compact BLE avatar bytes as fallback).
 */
data class ResolvedPeerAvatar(
    val croppedFullResPath: String? = null,
    val avatarBytes: ByteArray? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as ResolvedPeerAvatar
        if (croppedFullResPath != other.croppedFullResPath) return false
        if (avatarBytes != null) {
            if (other.avatarBytes == null) return false
            if (!avatarBytes.contentEquals(other.avatarBytes)) return false
        } else if (other.avatarBytes != null) {
            return false
        }
        return true
    }

    override fun hashCode(): Int {
        var result = croppedFullResPath?.hashCode() ?: 0
        result = 31 * result + (avatarBytes?.contentHashCode() ?: 0)
        return result
    }
}

/**
 * UI state for Phase 2 online WebRTC voice & Sprint 2 video calling.
 *
 * IMPORTANT: Never display [identity]'s `onlineKey` or any internal routing key in UI text,
 * dialogs, snackbars, or banners. UI components must only render [remotePeerName] (human-readable
 * display name), peer avatar, verification status, and non-identifying call/status messages.
 */
data class VoiceCallUiState(
    val identity: OnlineIdentity? = null,
    val signalingUrl: String = "",
    val connectionState: SignalingConnectionState = SignalingConnectionState.Disconnected,
    val callPhase: VoiceCallPhase = VoiceCallPhase.IDLE,
    val callMediaType: CallMediaType = CallMediaType.AUDIO,
    val callRole: VoiceCallRole? = null,
    val remotePeerName: String? = null,
    val remotePeerAvatarBytes: ByteArray? = null,
    val remotePeerCroppedAvatarPath: String? = null,
    val isMuted: Boolean = false,
    val isSpeakerOn: Boolean = false,
    val callConnectedAtMillis: Long? = null,
    val iceRouteLabel: String? = null,
    val isKeyVerified: Boolean = false,
    val isFrameEncryptionActive: Boolean = false,
    val hasRemoteVideoTrack: Boolean = false,
    val foregroundRebindGeneration: Int = 0,
    val safetyCode: String? = null,
    val statusBanner: String? = null,
    val isPeerOfflineError: Boolean = false
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as VoiceCallUiState
        if (identity != other.identity) return false
        if (signalingUrl != other.signalingUrl) return false
        if (connectionState != other.connectionState) return false
        if (callPhase != other.callPhase) return false
        if (callMediaType != other.callMediaType) return false
        if (callRole != other.callRole) return false
        if (remotePeerName != other.remotePeerName) return false
        if (remotePeerAvatarBytes != null) {
            if (other.remotePeerAvatarBytes == null) return false
            if (!remotePeerAvatarBytes.contentEquals(other.remotePeerAvatarBytes)) return false
        } else if (other.remotePeerAvatarBytes != null) {
            return false
        }
        if (remotePeerCroppedAvatarPath != other.remotePeerCroppedAvatarPath) return false
        if (isMuted != other.isMuted) return false
        if (isSpeakerOn != other.isSpeakerOn) return false
        if (callConnectedAtMillis != other.callConnectedAtMillis) return false
        if (iceRouteLabel != other.iceRouteLabel) return false
        if (isKeyVerified != other.isKeyVerified) return false
        if (isFrameEncryptionActive != other.isFrameEncryptionActive) return false
        if (hasRemoteVideoTrack != other.hasRemoteVideoTrack) return false
        if (foregroundRebindGeneration != other.foregroundRebindGeneration) return false
        if (safetyCode != other.safetyCode) return false
        if (statusBanner != other.statusBanner) return false
        if (isPeerOfflineError != other.isPeerOfflineError) return false
        return true
    }

    override fun hashCode(): Int {
        var result = identity?.hashCode() ?: 0
        result = 31 * result + signalingUrl.hashCode()
        result = 31 * result + connectionState.hashCode()
        result = 31 * result + callPhase.hashCode()
        result = 31 * result + callMediaType.hashCode()
        result = 31 * result + (callRole?.hashCode() ?: 0)
        result = 31 * result + (remotePeerName?.hashCode() ?: 0)
        result = 31 * result + (remotePeerAvatarBytes?.contentHashCode() ?: 0)
        result = 31 * result + (remotePeerCroppedAvatarPath?.hashCode() ?: 0)
        result = 31 * result + isMuted.hashCode()
        result = 31 * result + isSpeakerOn.hashCode()
        result = 31 * result + (callConnectedAtMillis?.hashCode() ?: 0)
        result = 31 * result + (iceRouteLabel?.hashCode() ?: 0)
        result = 31 * result + isKeyVerified.hashCode()
        result = 31 * result + isFrameEncryptionActive.hashCode()
        result = 31 * result + hasRemoteVideoTrack.hashCode()
        result = 31 * result + foregroundRebindGeneration
        result = 31 * result + (safetyCode?.hashCode() ?: 0)
        result = 31 * result + (statusBanner?.hashCode() ?: 0)
        result = 31 * result + isPeerOfflineError.hashCode()
        return result
    }
}

/**
 * Coordinates [OnlineIdentityManager], [SignalingWebSocketClient], [VoiceCallE2eeHandshake],
 * and [WebRtcVoiceEngine] for verified end-to-end encrypted WebRTC audio and video calling
 * without exposing `online_key` anywhere in the UI.
 */
class OnlineVoiceCallController(
    private val appContext: Context,
    private val identityManager: OnlineIdentityManager = OnlineIdentityManager(appContext),
    private val voiceEngine: WebRtcVoiceEngine = WebRtcVoiceEngine(appContext),
    private val isAppInForegroundFlow: StateFlow<Boolean> = MutableStateFlow(true),
    private val callToneCoordinator: CallToneCoordinator = CallToneCoordinator(AndroidCallTonePlayer(appContext)),
    private val incomingCallNotificationCoordinator: IncomingCallNotificationCoordinator =
        IncomingCallNotificationCoordinator(AndroidIncomingCallNotificationPresenter(appContext)),
    private val peerDisplayNameResolver: (onlineKey: String) -> String? = { null },
    private val peerAvatarResolver: (onlineKey: String) -> ResolvedPeerAvatar? = { null },
    private val peerPinnedIdentityKeyResolver: (onlineKey: String) -> String? = { null },
    private val onPeerIdentityKeyVerified: (onlineKey: String, identityPublicKeyBase64: String) -> Unit = { _, _ -> },
    private val onLocalIdentityReady: (OnlineIdentity) -> Unit = {},
    private val onMissedIncomingCall: (MissedCallEvent) -> Unit = {},
    private val onOnlineChatEnvelope: (SignalingEvent.OnlineChatEnvelope) -> Unit = {},
    private val onOnlineSignalFailed: (SignalingEvent.SignalFailed) -> Unit = {},
    private val onSignalingRegistered: (String) -> Unit = {}
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val signalingClient = SignalingWebSocketClient(
        scope = scope,
        onKeyCollision = { collidedKey ->
            identityManager.regenerateOnKeyCollision(collidedKey)?.also { updated ->
                onLocalIdentityReady(updated)
            }
        },
        keepaliveIntervalMs = SignalingWebSocketClient.DEFAULT_KEEPALIVE_INTERVAL_MS
    )

    private val _uiState = MutableStateFlow(
        VoiceCallUiState(signalingUrl = identityManager.signalingUrl.value)
    )
    val uiState: StateFlow<VoiceCallUiState> = _uiState.asStateFlow()

    val localVideoTrack: StateFlow<VideoTrack?> = voiceEngine.localVideoTrack
    val remoteVideoTrack: StateFlow<VideoTrack?> = voiceEngine.remoteVideoTrack

    fun getEglBaseContext(): EglBase.Context = voiceEngine.getEglBaseContext()

    private val pendingLock = Any()

    companion object {
        private const val TRANSIENT_ICE_DISCONNECT_GRACE_MS = 15_000L
        private const val OUTGOING_RING_TIMEOUT_MS = 45_000L
        const val INCOMING_RING_TIMEOUT_MS = IncomingCallNotificationPolicy.INCOMING_CALL_TIMEOUT_MS
    }

    // Strictly internal routing & handshake state; never surfaced to UI state text.
    @Volatile
    private var activeRemotePeerKey: String? = null
    @Volatile
    private var wasBackgroundedDuringCall: Boolean = false
    @Volatile
    private var outgoingInviteSent: Boolean = false
    private var pendingOutgoingHandshake: PendingOutgoingHandshake? = null
    private var pendingVerifiedIncomingInvite: VerifiedIncomingInvite? = null
    private var pendingIncomingMediaType: CallMediaType = CallMediaType.AUDIO
    private val pendingIncomingCandidates = mutableListOf<RemoteIceCandidateData>()
    private val loggedMissedCallIds = LinkedHashSet<String>()
    private var iceDisconnectGraceJob: Job? = null
    private var ringTimeoutJob: Job? = null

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
            voiceEngine.remoteVideoTrack.collect { track ->
                _uiState.update { current ->
                    val hasTrack = track != null && current.callPhase != VoiceCallPhase.IDLE
                    if (current.hasRemoteVideoTrack == hasTrack) current
                    else current.copy(hasRemoteVideoTrack = hasTrack)
                }
            }
        }
        scope.launch {
            isAppInForegroundFlow.collect { inForeground ->
                syncCallToneState(isAppInForeground = inForeground)
                syncCallNotificationState(isAppInForeground = inForeground)
            }
        }
        scope.launch {
            signalingClient.events.collect { event ->
                handleSignalingEvent(event)
            }
        }
    }

    fun onAppForegroundStateChanged(inForeground: Boolean) {
        syncCallToneState(isAppInForeground = inForeground)
        syncCallNotificationState(isAppInForeground = inForeground)
    }

    fun matchesIncomingCallId(callId: String?): Boolean {
        val activeCallId = synchronized(pendingLock) { pendingVerifiedIncomingInvite?.callId }
        return IncomingCallNotificationPolicy.matchesExpectedCallId(
            activeCallPhase = _uiState.value.callPhase,
            activeCallId = activeCallId,
            expectedCallId = callId
        )
    }

    fun onIncomingCallNotificationDismissed(expectedCallId: String? = null) {
        if (matchesIncomingCallId(expectedCallId)) {
            LayoverFileLogger.log("VoiceCall: incoming call notification dismissed/expired; stopping ringtone")
            callToneCoordinator.stopAll()
            incomingCallNotificationCoordinator.cancel()
        }
    }

    fun stopAllCallTones() {
        callToneCoordinator.stopAll()
    }

    fun releaseCallTones() {
        cancelRingTimeoutTimer()
        callToneCoordinator.release()
        incomingCallNotificationCoordinator.cancel()
    }

    private fun syncCallToneState(
        callPhase: VoiceCallPhase = _uiState.value.callPhase,
        isAppInForeground: Boolean = isAppInForegroundFlow.value
    ) {
        callToneCoordinator.updateState(
            callPhase = callPhase,
            isAppInForeground = isAppInForeground,
            outgoingInviteSent = outgoingInviteSent
        )
    }

    private fun syncCallNotificationState(
        callPhase: VoiceCallPhase = _uiState.value.callPhase,
        isAppInForeground: Boolean = isAppInForegroundFlow.value
    ) {
        val current = _uiState.value
        val activeCallId = synchronized(pendingLock) { pendingVerifiedIncomingInvite?.callId }
        incomingCallNotificationCoordinator.updateState(
            callPhase = callPhase,
            isAppInForeground = isAppInForeground,
            callId = activeCallId,
            callerName = current.remotePeerName,
            callMediaType = current.callMediaType,
            callerAvatarBytes = current.remotePeerAvatarBytes,
            callerCroppedAvatarPath = current.remotePeerCroppedAvatarPath
        )
    }

    private fun cancelRingTimeoutTimer() {
        ringTimeoutJob?.cancel()
        ringTimeoutJob = null
    }

    private fun startOutgoingRingTimeoutTimer(targetKey: String, peerDisplayName: String) {
        cancelRingTimeoutTimer()
        ringTimeoutJob = scope.launch {
            delay(OUTGOING_RING_TIMEOUT_MS)
            val current = _uiState.value
            if (current.callPhase == VoiceCallPhase.OUTGOING_RINGING &&
                activeRemotePeerKey.equals(targetKey, ignoreCase = true)
            ) {
                LayoverFileLogger.log("VoiceCall: outgoing ring timed out after ${OUTGOING_RING_TIMEOUT_MS}ms")
                runCatching {
                    signalingClient.sendJson(
                        SignalingJsonCodec.encodeCallHangup(to = targetKey, reason = "TIMEOUT")
                    )
                }
                resetCallToIdle(
                    banner = "No answer from $peerDisplayName.",
                    isPeerOffline = false
                )
            }
        }
    }

    private fun maybeEmitMissedIncomingCall(
        callerKey: String,
        reason: MissedCallReason
    ) {
        val current = _uiState.value
        if (!MissedCallPolicy.shouldLogMissedCall(current.callPhase, reason)) return
        val normalizedCallerKey = callerKey.trim().lowercase(Locale.ROOT)
        if (normalizedCallerKey.isEmpty()) return

        val callId: String
        val mediaType: CallMediaType
        val shouldEmit: Boolean
        synchronized(pendingLock) {
            callId = pendingVerifiedIncomingInvite?.callId?.takeIf { it.isNotBlank() }
                ?: "${normalizedCallerKey}_${System.currentTimeMillis()}"
            mediaType = pendingIncomingMediaType
            shouldEmit = loggedMissedCallIds.add(callId)
            while (loggedMissedCallIds.size > 128) {
                val oldest = loggedMissedCallIds.firstOrNull() ?: break
                loggedMissedCallIds.remove(oldest)
            }
        }
        if (!shouldEmit) return

        val callerDisplayName = current.remotePeerName?.takeIf { it.isNotBlank() }
            ?: peerDisplayNameResolver(normalizedCallerKey)?.takeIf { it.isNotBlank() }
            ?: PeerSearchAndReconnectPolicy.formatDisplayNameFromOnlineKey(normalizedCallerKey)

        val event = MissedCallEvent(
            callId = callId,
            callerOnlineKey = normalizedCallerKey,
            callerDisplayName = callerDisplayName,
            callMediaType = mediaType,
            timestampMillis = System.currentTimeMillis(),
            reason = reason
        )
        LayoverFileLogger.log(
            "VoiceCall: logging missed incoming call (callId=$callId, reason=$reason, media=$mediaType)"
        )
        runCatching { onMissedIncomingCall(event) }.onFailure { err ->
            LayoverFileLogger.logError("VoiceCall: failed to record missed incoming call", err)
        }
    }

    private fun startIncomingRingTimeoutTimer(callerKey: String) {
        cancelRingTimeoutTimer()
        ringTimeoutJob = scope.launch {
            delay(INCOMING_RING_TIMEOUT_MS)
            val current = _uiState.value
            if (current.callPhase == VoiceCallPhase.INCOMING_RINGING &&
                activeRemotePeerKey.equals(callerKey, ignoreCase = true)
            ) {
                LayoverFileLogger.log("VoiceCall: incoming ring timed out after ${INCOMING_RING_TIMEOUT_MS}ms")
                maybeEmitMissedIncomingCall(callerKey = callerKey, reason = MissedCallReason.TIMEOUT)
                resetCallToIdle(banner = null, isPeerOffline = false)
            }
        }
    }

    /**
     * Records that the Activity moved to background (`ON_STOP`) while a call is active without
     * altering or clearing any process-scoped call state.
     */
    fun onAppBackgrounded() {
        val current = _uiState.value
        syncCallToneState(callPhase = current.callPhase, isAppInForeground = false)
        syncCallNotificationState(callPhase = current.callPhase, isAppInForeground = false)
        if (current.callPhase == VoiceCallPhase.IDLE) return
        wasBackgroundedDuringCall = true
        LayoverFileLogger.log(
            "VoiceCall: app moved to background during active call (phase=${current.callPhase}, media=${current.callMediaType}); preserving process-scoped state"
        )
    }

    /**
     * Re-binds the active video renderer and refreshes WebRTC camera/audio/track state when the
     * Activity returns to foreground (`ON_RESUME` / `onNewIntent`) after minimizing during a call.
     */
    fun onAppReturnedToForeground() {
        val current = _uiState.value
        syncCallToneState(callPhase = current.callPhase, isAppInForeground = true)
        syncCallNotificationState(callPhase = current.callPhase, isAppInForeground = true)
        if (current.callPhase == VoiceCallPhase.IDLE) return
        val shouldTriggerSurfaceRebind = wasBackgroundedDuringCall
        wasBackgroundedDuringCall = false
        LayoverFileLogger.log(
            "VoiceCall: returning to foreground during active call (phase=${current.callPhase}, media=${current.callMediaType}, rebindSurface=$shouldTriggerSurfaceRebind)"
        )
        voiceEngine.onAppReturnedToForeground()
        if (shouldTriggerSurfaceRebind) {
            _uiState.update { state ->
                if (state.callPhase == VoiceCallPhase.IDLE) state
                else state.copy(foregroundRebindGeneration = state.foregroundRebindGeneration + 1)
            }
        }
    }

    /**
     * Ensures caller front-camera capture and receiver remote video track remain enabled once the
     * Activity window acquires focus on Android 16+.
     */
    fun ensureActiveCallMediaResumed() {
        val current = _uiState.value
        if (current.callPhase == VoiceCallPhase.IDLE) return
        voiceEngine.ensureActiveCallMediaResumed()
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

    fun isSignalingRegistered(): Boolean = signalingClient.isRegistered()

    fun disconnectSignaling() {
        if (_uiState.value.callPhase != VoiceCallPhase.IDLE) {
            runCatching { hangUp() }
        }
        signalingClient.disconnect()
        _uiState.update {
            VoiceCallUiState(
                signalingUrl = it.signalingUrl,
                connectionState = SignalingConnectionState.Disconnected
            )
        }
        LayoverFileLogger.log("OnlineVoiceCallController: cleared active call state and disconnected signaling WebSocket on logout.")
    }

    fun getLocalOnlineIdentity(): OnlineIdentity? =
        identityManager.identity.value ?: _uiState.value.identity

    suspend fun getLocalSigningPrivateKeyBase64(): String? =
        identityManager.getSigningPrivateKeyBase64()

    fun sendOnlineChatEnvelope(
        toOnlineKey: String,
        kind: String,
        msgId: String,
        ephemeralPublicKey: String? = null,
        senderIdentityPublicKey: String? = null,
        iv: String? = null,
        ciphertext: String? = null,
        requestReply: Boolean = false,
        isOnline: Boolean? = null,
        timestampMillis: Long? = null
    ): Boolean {
        val cleanTo = toOnlineKey.trim().lowercase(Locale.ROOT)
        if (!OnlineIdentityRules.isValidOnlineKey(cleanTo) || !signalingClient.isRegistered()) {
            return false
        }
        val frame = SignalingJsonCodec.encodeOnlineChatEnvelope(
            to = cleanTo,
            kind = kind,
            msgId = msgId,
            ephemeralPublicKey = ephemeralPublicKey,
            senderIdentityPublicKey = senderIdentityPublicKey,
            iv = iv,
            ciphertext = ciphertext,
            requestReply = requestReply,
            isOnline = isOnline,
            timestampMillis = timestampMillis
        )
        return signalingClient.sendJson(frame)
    }

    fun clearStatusBanner() {
        _uiState.update { it.copy(statusBanner = null, isPeerOfflineError = false) }
    }

    fun notifyPeerUnavailableForCall(peerDisplayName: String, message: String) {
        val safeName = peerDisplayName.trim().ifBlank { "This peer" }
        _uiState.update {
            it.copy(
                statusBanner = message.ifBlank { "$safeName cannot be reached for calls right now." },
                isPeerOfflineError = true
            )
        }
    }

    /**
     * Directly initiates a verified, frame-encrypted WebRTC audio or one-way front-camera video
     * call to [rawTargetOnlineKey] while presenting ONLY [targetDisplayName] in all UI state.
     */
    fun startOutgoingCall(
        rawTargetOnlineKey: String,
        targetDisplayName: String,
        callMediaType: CallMediaType = CallMediaType.AUDIO,
        targetAvatar: ResolvedPeerAvatar? = null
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
                    statusBanner = "Calling isn't ready for $safeDisplayName yet.",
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
                "Connecting to calling service. Please try again in a moment."
            )
            _uiState.update { it.copy(statusBanner = err.reason, isPeerOfflineError = false) }
            return err
        }

        val targetKey = (validation as DialTargetValidationResult.Valid).normalizedTargetKey
        val resolvedAvatar = targetAvatar ?: peerAvatarResolver(targetKey)
        val callId = VoiceCallE2eeHandshake.generateCallId()
        val callerEphKeyPair = X25519Crypto.generateKeyPair()
        val pinnedRemoteIdentityKey = peerPinnedIdentityKeyResolver(targetKey)
        val outgoingHandshake = PendingOutgoingHandshake(
            callId = callId,
            callerOnlineKey = selfIdentity.onlineKey,
            calleeOnlineKey = targetKey,
            callerIdentityPublicKeyBase64 = selfIdentity.publicKeyBase64,
            callerEphemeralKeyPair = callerEphKeyPair,
            pinnedCalleeIdentityPublicKeyBase64 = pinnedRemoteIdentityKey
        )

        synchronized(pendingLock) {
            pendingOutgoingHandshake?.zeroize()
            activeRemotePeerKey = targetKey
            outgoingInviteSent = false
            pendingOutgoingHandshake = outgoingHandshake
            pendingVerifiedIncomingInvite = null
            pendingIncomingMediaType = CallMediaType.AUDIO
            pendingIncomingCandidates.clear()
        }

        _uiState.update {
            it.copy(
                callPhase = VoiceCallPhase.OUTGOING_RINGING,
                callMediaType = callMediaType,
                callRole = VoiceCallRole.CALLER,
                remotePeerName = safeDisplayName,
                remotePeerAvatarBytes = resolvedAvatar?.avatarBytes,
                remotePeerCroppedAvatarPath = resolvedAvatar?.croppedFullResPath,
                isMuted = false,
                isSpeakerOn = callMediaType.isVideo,
                callConnectedAtMillis = null,
                iceRouteLabel = null,
                isKeyVerified = false,
                isFrameEncryptionActive = false,
                safetyCode = null,
                statusBanner = if (callMediaType.isVideo) {
                    "Video calling $safeDisplayName..."
                } else {
                    "Calling $safeDisplayName..."
                },
                isPeerOfflineError = false
            )
        }
        startOutgoingRingTimeoutTimer(targetKey = targetKey, peerDisplayName = safeDisplayName)

        voiceEngine.startOutgoingOffer(
            callMediaType = callMediaType,
            callbacks = createVoiceCallbacks(targetKey),
            onOfferCreated = { offerSdp ->
                scope.launch {
                    val privateKeyBase64 = identityManager.getSigningPrivateKeyBase64()
                    if (privateKeyBase64.isNullOrBlank()) {
                        LayoverFileLogger.logError("VoiceCall E2EE: missing local signing key for CALL_INVITE")
                        resetCallToIdle(
                            banner = "Encryption identity is not ready. Please try again.",
                            isPeerOffline = false
                        )
                        return@launch
                    }

                    val e2eePayload = runCatching {
                        VoiceCallE2eeHandshake.signInvite(
                            handshake = outgoingHandshake,
                            localIdentityPrivateKeyBase64 = privateKeyBase64,
                            offerSdp = offerSdp
                        )
                    }.getOrElse { err ->
                        LayoverFileLogger.logError("VoiceCall E2EE: failed to sign CALL_INVITE", err)
                        resetCallToIdle(
                            banner = "Could not create verified encryption handshake.",
                            isPeerOffline = false
                        )
                        return@launch
                    }

                    val stillActive = synchronized(pendingLock) {
                        pendingOutgoingHandshake === outgoingHandshake && activeRemotePeerKey == targetKey
                    }
                    if (!stillActive) return@launch

                    val inviteJson = SignalingJsonCodec.encodeCallInvite(
                        to = targetKey,
                        sdp = offerSdp,
                        callerUsername = selfIdentity.username,
                        e2ee = e2eePayload,
                        callMediaType = callMediaType
                    )
                    val sent = signalingClient.sendJson(inviteJson)
                    if (!sent) {
                        LayoverFileLogger.logError("VoiceCall: failed to send signed CALL_INVITE")
                        resetCallToIdle(
                            banner = "Could not reach calling server. Check your internet connection.",
                            isPeerOffline = false
                        )
                    } else {
                        val stillRingingAfterSend = synchronized(pendingLock) {
                            val active = pendingOutgoingHandshake === outgoingHandshake &&
                                activeRemotePeerKey == targetKey &&
                                _uiState.value.callPhase == VoiceCallPhase.OUTGOING_RINGING
                            if (active) {
                                outgoingInviteSent = true
                            }
                            active
                        }
                        if (stillRingingAfterSend) {
                            // Start outgoing ringback cleanly AFTER WebRTC has configured MODE_IN_COMMUNICATION
                            // and CALL_INVITE has been sent (applies identically to both AUDIO and VIDEO_ONE_WAY).
                            syncCallToneState(callPhase = VoiceCallPhase.OUTGOING_RINGING)
                        }
                        LayoverFileLogger.log(
                            "VoiceCall -> signed E2EE CALL_INVITE sent for peer=$safeDisplayName " +
                                "(media=$callMediaType, callId=$callId, ringbackStarted=$stillRingingAfterSend)"
                        )
                    }
                }
            },
            onFailure = { reason ->
                resetCallToIdle(banner = reason, isPeerOffline = false)
            }
        )
        return validation
    }

    fun acceptIncomingCall(expectedCallId: String? = null) {
        val state = _uiState.value
        val selfIdentity = state.identity
        val callerKey: String?
        val verifiedInvite: VerifiedIncomingInvite?
        val mediaType: CallMediaType
        val bufferedCandidates: List<RemoteIceCandidateData>
        synchronized(pendingLock) {
            callerKey = activeRemotePeerKey
            verifiedInvite = pendingVerifiedIncomingInvite
            mediaType = pendingIncomingMediaType
            if (!IncomingCallNotificationPolicy.matchesExpectedCallId(
                    activeCallPhase = state.callPhase,
                    activeCallId = verifiedInvite?.callId,
                    expectedCallId = expectedCallId
                )
            ) {
                LayoverFileLogger.log(
                    "VoiceCall: ignoring acceptIncomingCall for mismatched/stale callId=$expectedCallId (active=${verifiedInvite?.callId}, phase=${state.callPhase})"
                )
                return
            }
            bufferedCandidates = pendingIncomingCandidates.toList()
            pendingIncomingCandidates.clear()
        }
        if (state.callPhase != VoiceCallPhase.INCOMING_RINGING || callerKey.isNullOrBlank()) {
            return
        }
        if (verifiedInvite == null || selfIdentity == null) {
            resetCallToIdle(banner = "Incoming call expired.", isPeerOffline = false)
            return
        }

        cancelRingTimeoutTimer()
        incomingCallNotificationCoordinator.cancel()
        _uiState.update { current ->
            OneWayVideoCallPolicy.transitionOnIncomingAnswer(current)
                .copy(isSpeakerOn = mediaType.isVideo)
        }
        // Stop any active incoming ringtone immediately before WebRTC configures call audio focus.
        syncCallToneState(callPhase = VoiceCallPhase.CONNECTING)

        voiceEngine.acceptIncomingOffer(
            remoteOfferSdp = verifiedInvite.offerSdp,
            callMediaType = mediaType,
            preBufferedCandidates = bufferedCandidates,
            callbacks = createVoiceCallbacks(callerKey),
            onAnswerCreated = { answerSdp ->
                scope.launch {
                    val privateKeyBase64 = identityManager.getSigningPrivateKeyBase64()
                    if (privateKeyBase64.isNullOrBlank()) {
                        LayoverFileLogger.logError("VoiceCall E2EE: missing local signing key for CALL_ANSWER")
                        abortWithVerificationFailure(
                            peerKey = callerKey,
                            banner = "Encryption identity is not ready. Call aborted."
                        )
                        return@launch
                    }

                    val signedAnswer = runCatching {
                        VoiceCallE2eeHandshake.signAnswerAndDeriveKeys(
                            verifiedInvite = verifiedInvite,
                            localCalleeIdentityPublicKeyBase64 = selfIdentity.publicKeyBase64,
                            localCalleeIdentityPrivateKeyBase64 = privateKeyBase64,
                            answerSdp = answerSdp
                        )
                    }.getOrElse { err ->
                        LayoverFileLogger.logError("VoiceCall E2EE: failed to sign CALL_ANSWER / derive keys", err)
                        abortWithVerificationFailure(
                            peerKey = callerKey,
                            banner = "Secure key exchange failed. Call aborted."
                        )
                        return@launch
                    }

                    val stillActive = synchronized(pendingLock) {
                        activeRemotePeerKey == callerKey && pendingVerifiedIncomingInvite == verifiedInvite
                    }
                    if (!stillActive) {
                        signedAnswer.mediaKeys.zeroize()
                        return@launch
                    }

                    onPeerIdentityKeyVerified(callerKey, verifiedInvite.callerIdentityPublicKeyBase64)
                    voiceEngine.installMediaEncryptionKeys(
                        role = VoiceCallRole.CALLEE,
                        keys = signedAnswer.mediaKeys,
                        onInstalled = {
                            _uiState.update { current ->
                                if (current.callPhase == VoiceCallPhase.IDLE) current
                                else current.copy(
                                    isKeyVerified = true,
                                    isFrameEncryptionActive = true,
                                    safetyCode = signedAnswer.mediaKeys.safetyCode
                                )
                            }
                            val answerJson = SignalingJsonCodec.encodeCallAnswer(
                                to = callerKey,
                                sdp = answerSdp,
                                e2ee = signedAnswer.payload
                            )
                            val sent = signalingClient.sendJson(answerJson)
                            if (!sent) {
                                resetCallToIdle(
                                    banner = "Could not answer call (disconnected from server).",
                                    isPeerOffline = false
                                )
                            } else {
                                LayoverFileLogger.log(
                                    "VoiceCall -> signed E2EE CALL_ANSWER sent (media=$mediaType, callId=${verifiedInvite.callId})"
                                )
                            }
                        },
                        onFailure = { reason ->
                            abortWithVerificationFailure(peerKey = callerKey, banner = reason)
                        }
                    )
                }
            },
            onFailure = { reason ->
                resetCallToIdle(banner = reason, isPeerOffline = false)
            }
        )
    }

    fun rejectIncomingCall(expectedCallId: String? = null) {
        val state = _uiState.value
        val activeCallId = synchronized(pendingLock) { pendingVerifiedIncomingInvite?.callId }
        if (!expectedCallId.isNullOrBlank() &&
            !IncomingCallNotificationPolicy.matchesExpectedCallId(
                activeCallPhase = state.callPhase,
                activeCallId = activeCallId,
                expectedCallId = expectedCallId
            )
        ) {
            LayoverFileLogger.log(
                "VoiceCall: ignoring stale rejectIncomingCall for callId=$expectedCallId (active=$activeCallId, phase=${state.callPhase})"
            )
            incomingCallNotificationCoordinator.cancel()
            return
        }
        val callerKey = activeRemotePeerKey
        if (state.callPhase == VoiceCallPhase.INCOMING_RINGING && !callerKey.isNullOrBlank()) {
            val hangupJson = SignalingJsonCodec.encodeCallHangup(to = callerKey, reason = "REJECTED")
            runCatching { signalingClient.sendJson(hangupJson) }
            LayoverFileLogger.log("VoiceCall -> declined incoming call")
        }
        cancelIceDisconnectGraceTimer()
        cancelRingTimeoutTimer()
        outgoingInviteSent = false
        callToneCoordinator.stopAll()
        incomingCallNotificationCoordinator.cancel()
        wasBackgroundedDuringCall = false
        synchronized(pendingLock) {
            activeRemotePeerKey = null
            pendingOutgoingHandshake?.zeroize()
            pendingOutgoingHandshake = null
            pendingVerifiedIncomingInvite = null
            pendingIncomingMediaType = CallMediaType.AUDIO
            pendingIncomingCandidates.clear()
        }
        voiceEngine.endCall()
        _uiState.update { current ->
            if (current.callPhase == VoiceCallPhase.INCOMING_RINGING) {
                OneWayVideoCallPolicy.transitionOnIncomingDecline(current)
            } else {
                current.copy(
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
        }
    }

    fun hangUp() {
        val state = _uiState.value
        val targetKey = activeRemotePeerKey
        if (state.callPhase != VoiceCallPhase.IDLE && !targetKey.isNullOrBlank()) {
            val hangupJson = SignalingJsonCodec.encodeCallHangup(to = targetKey, reason = "HANGUP")
            val sent = runCatching { signalingClient.sendJson(hangupJson) }.getOrDefault(false)
            LayoverFileLogger.log("VoiceCall -> CALL_HANGUP sent=$sent")
        }
        // Always execute full local WebRTC/UI cleanup even if peer is offline or CALL_HANGUP fails.
        resetCallToIdle(banner = "Call ended.", isPeerOffline = false)
    }

    /**
     * Unified microphone mute toggle across both audio-only and one-way video calls.
     */
    fun toggleMute() {
        val updated = OneWayVideoCallPolicy.toggleUnifiedMute(_uiState.value)
        voiceEngine.setMuted(updated.isMuted)
        _uiState.value = updated
    }

    fun toggleSpeaker() {
        val next = !_uiState.value.isSpeakerOn
        voiceEngine.setSpeakerphone(next)
        _uiState.update { it.copy(isSpeakerOn = next) }
    }

    private fun handleSignalingEvent(event: SignalingEvent) {
        when (event) {
            is SignalingEvent.RegisterResult -> {
                if (event.ok) {
                    val confirmed = event.onlineKey ?: _uiState.value.identity?.onlineKey.orEmpty()
                    if (confirmed.isNotBlank()) {
                        onSignalingRegistered(confirmed)
                    }
                }
            }

            is SignalingEvent.OnlineChatEnvelope -> {
                onOnlineChatEnvelope(event)
            }

            is SignalingEvent.Pong -> Unit

            is SignalingEvent.CallInvite -> {
                val fromKey = event.from.trim().lowercase(Locale.ROOT)
                val current = _uiState.value
                val selfIdentity = current.identity
                if (current.callPhase != VoiceCallPhase.IDLE) {
                    LayoverFileLogger.log("VoiceCall: busy; rejecting incoming CALL_INVITE")
                    signalingClient.sendJson(
                        SignalingJsonCodec.encodeCallHangup(to = fromKey, reason = "BUSY")
                    )
                    return
                }
                if (selfIdentity == null) {
                    LayoverFileLogger.log("VoiceCall: ignoring CALL_INVITE before local identity is ready")
                    signalingClient.sendJson(
                        SignalingJsonCodec.encodeCallHangup(
                            to = fromKey,
                            reason = SignalingTypes.REASON_KEY_VERIFICATION_FAILED
                        )
                    )
                    return
                }

                val pinnedCallerIdentityKey = peerPinnedIdentityKeyResolver(fromKey)
                val verification = VoiceCallE2eeHandshake.verifyInvite(
                    callerOnlineKey = fromKey,
                    calleeOnlineKey = selfIdentity.onlineKey,
                    offerSdp = event.sdp,
                    payload = event.e2ee,
                    pinnedCallerIdentityPublicKeyBase64 = pinnedCallerIdentityKey
                )
                if (verification is InviteVerifyResult.Failed) {
                    LayoverFileLogger.logError(
                        "VoiceCall E2EE: rejected incoming CALL_INVITE reason=${verification.reason}"
                    )
                    signalingClient.sendJson(
                        SignalingJsonCodec.encodeCallHangup(
                            to = fromKey,
                            reason = SignalingTypes.REASON_KEY_VERIFICATION_FAILED
                        )
                    )
                    _uiState.update {
                        it.copy(
                            statusBanner = verification.userSafeMessage,
                            isPeerOfflineError = false
                        )
                    }
                    return
                }

                val verifiedInvite = (verification as InviteVerifyResult.Verified).invite
                val incomingMediaType = event.callMediaType
                val resolvedCallerName = peerDisplayNameResolver(fromKey)
                    ?.takeIf { it.isNotBlank() }
                    ?: event.callerUsername?.trim()?.takeIf { it.isNotBlank() }
                    ?: "Layover Peer"
                val resolvedCallerAvatar = peerAvatarResolver(fromKey)

                synchronized(pendingLock) {
                    pendingOutgoingHandshake?.zeroize()
                    pendingOutgoingHandshake = null
                    activeRemotePeerKey = fromKey
                    pendingVerifiedIncomingInvite = verifiedInvite
                    pendingIncomingMediaType = incomingMediaType
                    pendingIncomingCandidates.clear()
                }
                LayoverFileLogger.log(
                    "VoiceCall <- verified E2EE CALL_INVITE from peer=$resolvedCallerName (media=$incomingMediaType, callId=${verifiedInvite.callId})"
                )
                _uiState.update {
                    it.copy(
                        callPhase = VoiceCallPhase.INCOMING_RINGING,
                        callMediaType = incomingMediaType,
                        callRole = VoiceCallRole.CALLEE,
                        remotePeerName = resolvedCallerName,
                        remotePeerAvatarBytes = resolvedCallerAvatar?.avatarBytes,
                        remotePeerCroppedAvatarPath = resolvedCallerAvatar?.croppedFullResPath,
                        isMuted = false,
                        isSpeakerOn = incomingMediaType.isVideo,
                        callConnectedAtMillis = null,
                        iceRouteLabel = null,
                        isKeyVerified = true,
                        isFrameEncryptionActive = false,
                        safetyCode = null,
                        statusBanner = if (incomingMediaType.isVideo) {
                            "Incoming verified E2EE video call"
                        } else {
                            "Incoming verified E2EE voice call"
                        },
                        isPeerOfflineError = false
                    )
                }
                syncCallToneState(callPhase = VoiceCallPhase.INCOMING_RINGING)
                syncCallNotificationState(callPhase = VoiceCallPhase.INCOMING_RINGING)
                startIncomingRingTimeoutTimer(callerKey = fromKey)
            }

            is SignalingEvent.CallAnswer -> {
                val fromKey = event.from.trim().lowercase(Locale.ROOT)
                val current = _uiState.value
                val expectedKey: String?
                val outgoingHandshake: PendingOutgoingHandshake?
                synchronized(pendingLock) {
                    expectedKey = activeRemotePeerKey
                    outgoingHandshake = pendingOutgoingHandshake
                }
                if (current.callPhase != VoiceCallPhase.OUTGOING_RINGING ||
                    !fromKey.equals(expectedKey, ignoreCase = true) ||
                    outgoingHandshake == null
                ) {
                    LayoverFileLogger.log("VoiceCall: ignoring unexpected CALL_ANSWER")
                    return
                }

                val verification = VoiceCallE2eeHandshake.verifyAnswerAndDeriveKeys(
                    pendingHandshake = outgoingHandshake,
                    answerSdp = event.sdp,
                    payload = event.e2ee
                )
                if (verification is AnswerVerifyResult.Failed) {
                    LayoverFileLogger.logError(
                        "VoiceCall E2EE: CALL_ANSWER verification FAILED reason=${verification.reason}; aborting call"
                    )
                    abortWithVerificationFailure(
                        peerKey = fromKey,
                        banner = verification.userSafeMessage
                    )
                    return
                }

                val verified = verification as AnswerVerifyResult.Verified
                synchronized(pendingLock) {
                    outgoingInviteSent = false
                    pendingOutgoingHandshake?.zeroize()
                    pendingOutgoingHandshake = null
                }
                onPeerIdentityKeyVerified(fromKey, verified.remoteIdentityPublicKeyBase64)

                LayoverFileLogger.log(
                    "VoiceCall <- verified E2EE CALL_ANSWER (callId=${verified.mediaKeys.callId}); installing FrameCryptor keys"
                )
                cancelRingTimeoutTimer()
                _uiState.update {
                    it.copy(
                        callPhase = VoiceCallPhase.CONNECTING,
                        isKeyVerified = true,
                        safetyCode = verified.mediaKeys.safetyCode,
                        statusBanner = if (it.callMediaType.isVideo) {
                            "Verified keys • connecting encrypted video..."
                        } else {
                            "Verified keys • connecting encrypted audio..."
                        }
                    )
                }
                // Stop outgoing caller dialer/ringback tone immediately once callee answers.
                syncCallToneState(callPhase = VoiceCallPhase.CONNECTING)

                voiceEngine.installMediaEncryptionKeys(
                    role = VoiceCallRole.CALLER,
                    keys = verified.mediaKeys,
                    onInstalled = {
                        _uiState.update { stateNow ->
                            if (stateNow.callPhase == VoiceCallPhase.IDLE) stateNow
                            else stateNow.copy(isFrameEncryptionActive = true)
                        }
                        voiceEngine.applyRemoteAnswer(
                            remoteAnswerSdp = event.sdp,
                            onApplied = {
                                LayoverFileLogger.log("VoiceCall: verified remote answer applied")
                            },
                            onFailure = { reason ->
                                resetCallToIdle(banner = reason, isPeerOffline = false)
                            }
                        )
                    },
                    onFailure = { reason ->
                        abortWithVerificationFailure(peerKey = fromKey, banner = reason)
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
                    val wasIncomingRinging = current.callPhase == VoiceCallPhase.INCOMING_RINGING
                    if (wasIncomingRinging) {
                        maybeEmitMissedIncomingCall(
                            callerKey = fromKey,
                            reason = MissedCallReason.CALLER_HANGUP
                        )
                    }
                    val peerName = current.remotePeerName?.takeIf { it.isNotBlank() } ?: "Peer"
                    val reasonText = when (event.reason?.uppercase(Locale.ROOT)) {
                        "BUSY" -> "$peerName is busy on another call."
                        "REJECTED" -> "$peerName declined the call."
                        SignalingTypes.REASON_KEY_VERIFICATION_FAILED ->
                            "Call aborted: security key verification failed."
                        else -> if (wasIncomingRinging) "Missed call from $peerName." else "Call ended by $peerName."
                    }
                    resetCallToIdle(banner = reasonText, isPeerOffline = false)
                }
            }

            is SignalingEvent.SignalFailed -> {
                onOnlineSignalFailed(event)
                val current = _uiState.value
                val isNonCallEnvelopeFailure = current.callPhase == VoiceCallPhase.IDLE &&
                    (event.signalType.equals(SignalingTypes.ICE_CANDIDATE, ignoreCase = true) ||
                        event.signalType.equals(SignalingTypes.CHAT_RELAY, ignoreCase = true))
                if (isNonCallEnvelopeFailure) {
                    LayoverFileLogger.log(
                        "SignalingWS <- non-call envelope SIGNAL_FAILED to=${event.to} reason=${event.reason}"
                    )
                    return
                }
                val expectedKey = activeRemotePeerKey
                val matchesActive = expectedKey.isNullOrBlank() ||
                    event.to.equals(expectedKey, ignoreCase = true)
                if (!matchesActive) return
                if (!OneWayVideoCallPolicy.shouldAbortCallOnSignalFailed(event.signalType, current.callPhase)) {
                    LayoverFileLogger.log(
                        "VoiceCall <- ignoring non-fatal SIGNAL_FAILED signalType=${event.signalType} reason=${event.reason} phase=${current.callPhase}"
                    )
                    return
                }
                val peerName = current.remotePeerName?.takeIf { it.isNotBlank() }
                    ?: peerDisplayNameResolver(event.to)?.takeIf { it.isNotBlank() }
                    ?: "Peer"
                if (event.isPeerOffline) {
                    LayoverFileLogger.log(
                        "VoiceCall <- SIGNAL_FAILED PEER_OFFLINE signalType=${event.signalType}"
                    )
                    resetCallToIdle(
                        banner = "$peerName is currently offline.",
                        isPeerOffline = true
                    )
                } else {
                    resetCallToIdle(
                        banner = "Could not connect call to $peerName.",
                        isPeerOffline = false
                    )
                }
            }

            is SignalingEvent.ServerError -> {
                LayoverFileLogger.log("VoiceCall <- ServerError code=${event.code}")
                if (_uiState.value.callPhase != VoiceCallPhase.IDLE) {
                    resetCallToIdle(
                        banner = "Calling service error. Please try again.",
                        isPeerOffline = false
                    )
                }
            }
        }
    }

    private fun cancelIceDisconnectGraceTimer() {
        synchronized(pendingLock) {
            iceDisconnectGraceJob?.cancel()
            iceDisconnectGraceJob = null
        }
    }

    private fun scheduleIceDisconnectGraceTimer() {
        synchronized(pendingLock) {
            if (iceDisconnectGraceJob?.isActive == true) return
            iceDisconnectGraceJob = scope.launch {
                delay(TRANSIENT_ICE_DISCONNECT_GRACE_MS)
                val current = _uiState.value
                if (current.callPhase == VoiceCallPhase.CONNECTED || current.callPhase == VoiceCallPhase.CONNECTING) {
                    LayoverFileLogger.logError(
                        "VoiceCall: ICE remained DISCONNECTED for ${TRANSIENT_ICE_DISCONNECT_GRACE_MS}ms; ending call"
                    )
                    resetCallToIdle(
                        banner = "Call connection lost. Please try again.",
                        isPeerOffline = false
                    )
                }
            }
        }
    }

    private fun abortWithVerificationFailure(peerKey: String, banner: String) {
        if (peerKey.isNotBlank()) {
            signalingClient.sendJson(
                SignalingJsonCodec.encodeCallHangup(
                    to = peerKey,
                    reason = SignalingTypes.REASON_KEY_VERIFICATION_FAILED
                )
            )
        }
        resetCallToIdle(banner = banner, isPeerOffline = false)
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
                        cancelIceDisconnectGraceTimer()
                        _uiState.update { current ->
                            if (current.callPhase == VoiceCallPhase.IDLE) current
                            else current.copy(
                                callPhase = VoiceCallPhase.CONNECTING,
                                statusBanner = if (current.callMediaType.isVideo) {
                                    "Connecting encrypted one-way video..."
                                } else {
                                    "Connecting encrypted audio..."
                                }
                            )
                        }
                    }

                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        cancelIceDisconnectGraceTimer()
                        _uiState.update { current ->
                            if (current.callPhase == VoiceCallPhase.IDLE) current
                            else current.copy(
                                callPhase = VoiceCallPhase.CONNECTED,
                                callConnectedAtMillis = current.callConnectedAtMillis
                                    ?: System.currentTimeMillis(),
                                statusBanner = if (current.callMediaType.isVideo) {
                                    "Verified E2EE • One-way video call"
                                } else {
                                    "Verified E2EE • Frame-encrypted voice call"
                                }
                            )
                        }
                    }

                    PeerConnection.IceConnectionState.FAILED -> {
                        cancelIceDisconnectGraceTimer()
                        if (OneWayVideoCallPolicy.shouldAbortImmediatelyOnIceState(state)) {
                            resetCallToIdle(
                                banner = "Call connection failed. Please try again.",
                                isPeerOffline = false
                            )
                        }
                    }

                    PeerConnection.IceConnectionState.DISCONNECTED -> {
                        // Do NOT immediately tear down on transient ICE DISCONNECTED; allow grace recovery.
                        LayoverFileLogger.log("VoiceCall: transient ICE DISCONNECTED; waiting for automatic recovery")
                        _uiState.update { current ->
                            if (current.callPhase == VoiceCallPhase.CONNECTED ||
                                current.callPhase == VoiceCallPhase.CONNECTING
                            ) {
                                current.copy(statusBanner = "Reconnecting call...")
                            } else {
                                current
                            }
                        }
                        scheduleIceDisconnectGraceTimer()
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

            override fun onFrameEncryptionStateChanged(
                isSender: Boolean,
                state: FrameCryptor.FrameCryptionState
            ) {
                when (state) {
                    FrameCryptor.FrameCryptionState.OK -> {
                        _uiState.update { current ->
                            if (current.callPhase == VoiceCallPhase.IDLE) current
                            else current.copy(isFrameEncryptionActive = true)
                        }
                    }

                    FrameCryptor.FrameCryptionState.DECRYPTIONFAILED,
                    FrameCryptor.FrameCryptionState.ENCRYPTIONFAILED,
                    FrameCryptor.FrameCryptionState.INTERNALERROR -> {
                        LayoverFileLogger.logError(
                            "VoiceCall E2EE: frame cryptor error (isSender=$isSender, state=$state)"
                        )
                    }

                    else -> {}
                }
            }

            override fun onEngineError(message: String) {
                resetCallToIdle(banner = message, isPeerOffline = false)
            }
        }
    }

    private fun resetCallToIdle(banner: String?, isPeerOffline: Boolean) {
        cancelIceDisconnectGraceTimer()
        cancelRingTimeoutTimer()
        outgoingInviteSent = false
        callToneCoordinator.stopAll()
        incomingCallNotificationCoordinator.cancel()
        wasBackgroundedDuringCall = false
        synchronized(pendingLock) {
            activeRemotePeerKey = null
            pendingOutgoingHandshake?.zeroize()
            pendingOutgoingHandshake = null
            pendingVerifiedIncomingInvite = null
            pendingIncomingMediaType = CallMediaType.AUDIO
            pendingIncomingCandidates.clear()
        }
        voiceEngine.endCall()
        _uiState.update {
            it.copy(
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
                statusBanner = banner,
                isPeerOfflineError = isPeerOffline
            )
        }
    }
}
