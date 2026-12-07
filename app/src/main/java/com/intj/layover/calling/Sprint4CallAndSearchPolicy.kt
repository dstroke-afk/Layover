package com.intj.layover.calling

import com.intj.layover.model.ChatMessage
import com.intj.layover.model.ChatMessageType
import com.intj.layover.model.ConnectionStatus
import com.intj.layover.model.MessageDeliveryStatus
import com.intj.layover.model.NearbyPeer
import com.intj.layover.model.PeerAvatar
import com.intj.layover.ui.screens.formatMessageBubbleTimestamp
import com.intj.layover.ui.screens.initialsForName
import java.util.Locale

enum class MissedCallReason {
    TIMEOUT,
    CALLER_HANGUP
}

data class MissedCallEvent(
    val callId: String,
    val callerOnlineKey: String,
    val callerDisplayName: String,
    val callMediaType: CallMediaType,
    val timestampMillis: Long = System.currentTimeMillis(),
    val reason: MissedCallReason
)

/**
 * Pure policy for Sprint 4 missed-call detection, chat history bubble creation,
 * and People Around "Missed call" subtext resolution.
 */
object MissedCallPolicy {
    const val PEOPLE_AROUND_MISSED_CALL_SUBTEXT = "Missed call"
    const val MISSED_VOICE_CALL_LABEL = "Missed voice call"
    const val MISSED_VIDEO_CALL_LABEL = "Missed video call"

    /**
     * An incoming call is logged as missed ONLY when it ends while still in [VoiceCallPhase.INCOMING_RINGING]
     * due to ringing timeout or caller hangup before the callee answered or declined.
     */
    fun shouldLogMissedCall(
        callPhase: VoiceCallPhase,
        reason: MissedCallReason
    ): Boolean {
        return callPhase == VoiceCallPhase.INCOMING_RINGING &&
            (reason == MissedCallReason.TIMEOUT || reason == MissedCallReason.CALLER_HANGUP)
    }

    fun buildMissedCallText(callMediaType: CallMediaType): String {
        return if (callMediaType.isVideo) MISSED_VIDEO_CALL_LABEL else MISSED_VOICE_CALL_LABEL
    }

    fun buildMissedCallMessage(
        event: MissedCallEvent,
        senderId: String
    ): ChatMessage {
        val cleanCallId = event.callId.trim().ifEmpty { "${event.timestampMillis}" }
        val messageType = if (event.callMediaType.isVideo) {
            ChatMessageType.MISSED_VIDEO_CALL
        } else {
            ChatMessageType.MISSED_VOICE_CALL
        }
        val safeTs = if (event.timestampMillis > 0L) event.timestampMillis else System.currentTimeMillis()
        return ChatMessage(
            id = "missed_call_$cleanCallId",
            senderId = senderId.trim().ifEmpty { "peer_online_${event.callerOnlineKey.trim().lowercase(Locale.ROOT)}" },
            text = buildMissedCallText(event.callMediaType),
            timestampLabel = formatMessageBubbleTimestamp(safeTs),
            isOutgoing = false,
            timestampMillis = safeTs,
            deliveryStatus = MessageDeliveryStatus.DELIVERED,
            messageType = messageType
        )
    }

    data class MarkMissedCallsSeenResult(
        val updatedChatMessages: Map<String, List<ChatMessage>>,
        val markedMessageIds: Set<String>
    ) {
        val modified: Boolean
            get() = markedMessageIds.isNotEmpty()
    }

    /**
     * Returns `true` when [message] is a missed call that the user has already viewed by opening
     * the peer's chat.
     */
    fun isMissedCallSeen(message: ChatMessage): Boolean {
        return message.isMissedCall &&
            (message.deliveryStatus == MessageDeliveryStatus.SEEN || message.seenAtMillis != null)
    }

    /**
     * Returns `true` when the chronologically latest event in a peer's chat history is an unseen
     * missed call (so People Around shows the "Missed call" subtext until the user opens that chat
     * or exchanges a newer message).
     */
    fun isLatestEventMissedCall(messages: List<ChatMessage>): Boolean {
        if (messages.isEmpty()) return false
        var latest = messages.first()
        for (i in 1 until messages.size) {
            val candidate = messages[i]
            if (candidate.timestampMillis >= latest.timestampMillis) {
                latest = candidate
            }
        }
        return latest.messageType.isMissedCall && !isMissedCallSeen(latest)
    }

    /**
     * Marks all unseen missed-call messages belonging to any peer key/sender matching [peerAliases]
     * as [MessageDeliveryStatus.SEEN] (preserving the missed call bubbles in chat history while
     * clearing the People Around "Missed call" subtext for that peer only).
     */
    fun markMissedCallsSeenForPeer(
        chatMessages: Map<String, List<ChatMessage>>,
        peerAliases: Collection<String?>,
        seenAtMillis: Long = System.currentTimeMillis()
    ): MarkMissedCallsSeenResult {
        val normalizedAliases = peerAliases
            .mapNotNull { it?.trim()?.lowercase(Locale.ROOT)?.takeIf { s -> s.isNotEmpty() } }
            .toSet()
        if (normalizedAliases.isEmpty() || chatMessages.isEmpty()) {
            return MarkMissedCallsSeenResult(chatMessages, emptySet())
        }

        val targetMissedCallIds = LinkedHashSet<String>()
        for ((key, list) in chatMessages) {
            val keyMatches = key.trim().lowercase(Locale.ROOT) in normalizedAliases
            for (msg in list) {
                if (msg.isMissedCall && !isMissedCallSeen(msg)) {
                    val senderMatches = msg.senderId.trim().lowercase(Locale.ROOT) in normalizedAliases
                    if (keyMatches || senderMatches) {
                        targetMissedCallIds.add(msg.id)
                    }
                }
            }
        }
        if (targetMissedCallIds.isEmpty()) {
            return MarkMissedCallsSeenResult(chatMessages, emptySet())
        }

        val updatedMap = LinkedHashMap<String, List<ChatMessage>>(chatMessages.size)
        for ((key, list) in chatMessages) {
            var bucketChanged = false
            val updatedList = list.map { msg ->
                if (msg.id in targetMissedCallIds && msg.isMissedCall && !isMissedCallSeen(msg)) {
                    bucketChanged = true
                    msg.copy(
                        deliveryStatus = MessageDeliveryStatus.SEEN,
                        seenAtMillis = msg.seenAtMillis ?: seenAtMillis
                    )
                } else {
                    msg
                }
            }
            updatedMap[key] = if (bucketChanged) updatedList else list
        }
        return MarkMissedCallsSeenResult(updatedMap, targetMissedCallIds)
    }
}

/**
 * Strict visibility rules for Sprint 4 Online ID placement:
 * - Own Online ID: shown ONLY on the Profile page ([ScreenSurface.PROFILE]).
 * - Peer Online ID: shown ONLY on the Peer Profile page ([ScreenSurface.PEER_PROFILE]).
 * - People Around page ([ScreenSurface.PEOPLE_AROUND]): NEVER displays any Online ID.
 */
object OnlineIdVisibilityPolicy {
    enum class ScreenSurface {
        PEOPLE_AROUND,
        PROFILE,
        PEER_PROFILE,
        CHAT,
        INCOMING_CALL
    }

    fun shouldShowOwnOnlineId(surface: ScreenSurface): Boolean = surface == ScreenSurface.PROFILE

    fun shouldShowPeerOnlineId(surface: ScreenSurface): Boolean = surface == ScreenSurface.PEER_PROFILE

    fun formatOwnOnlineId(onlineKey: String?): String {
        val raw = onlineKey?.trim().orEmpty()
        if (raw.isEmpty()) return "Generating..."
        val lowered = raw.lowercase(Locale.ROOT)
        if (OnlineIdentityRules.isLegacyOnlineKey(lowered)) return lowered
        return if (OnlineIdentityRules.isValidOnlineKey(raw)) raw else "Generating..."
    }

    fun formatPeerOnlineId(onlineKey: String?): String {
        val raw = onlineKey?.trim().orEmpty()
        if (raw.isEmpty()) return "Not shared yet"
        val lowered = raw.lowercase(Locale.ROOT)
        if (OnlineIdentityRules.isLegacyOnlineKey(lowered)) return lowered
        return if (OnlineIdentityRules.isValidOnlineKey(raw)) raw else "Not shared yet"
    }
}

/**
 * Pure search & Online ID reconnect policy for People Around.
 */
object PeerSearchAndReconnectPolicy {
    const val SEARCH_BAR_PLACEHOLDER =
        "Search for people around you or people you have connected with already"

    const val ONLINE_PEER_ID_PREFIX = "peer_online_"

    data class ReconnectCandidate(
        val normalizedOnlineKey: String,
        val suggestedDisplayName: String,
        val existingMatchedPeer: NearbyPeer?
    )

    fun matchesSearchQuery(peer: NearbyPeer, rawQuery: String): Boolean {
        val query = rawQuery.trim()
        if (query.isEmpty()) return true
        if (peer.displayName.contains(query, ignoreCase = true)) return true
        if (peer.handle.isNotEmpty() && peer.handle.contains(query, ignoreCase = true)) return true
        if (!peer.onlineKey.isNullOrBlank() && peer.onlineKey.contains(query, ignoreCase = true)) return true
        return false
    }

    fun filterPeers(peers: List<NearbyPeer>, rawQuery: String): List<NearbyPeer> {
        val query = rawQuery.trim()
        if (query.isEmpty()) return peers
        return peers.filter { matchesSearchQuery(it, query) }
    }

    fun formatDisplayNameFromOnlineKey(onlineKey: String): String {
        val prefix = OnlineIdentityRules.extractPrefixFromOnlineKey(onlineKey.trim().lowercase(Locale.ROOT))
            ?: return "Layover Peer"
        val words = prefix.split('_')
            .filter { it.isNotBlank() }
            .map { word ->
                word.replaceFirstChar { ch ->
                    if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString()
                }
            }
        return words.joinToString(" ").ifBlank { "Layover Peer" }
    }

    fun syntheticOnlinePeerId(onlineKey: String): String {
        return "$ONLINE_PEER_ID_PREFIX${onlineKey.trim().lowercase(Locale.ROOT)}"
    }

    /**
     * Resolves an actionable Online ID reconnect candidate when the user enters a valid peer
     * Online ID in the search bar (e.g., to reconnect with a previously connected peer after an
     * app reinstall or re-registration).
     *
     * Returns `null` when:
     * - [rawQuery] is not a valid peer Online ID or matches [selfOnlineKey], OR
     * - a peer with that exact Online ID is already present and [ConnectionStatus.ACCEPTED].
     */
    fun resolveOnlineIdReconnectCandidate(
        rawQuery: String,
        selfOnlineKey: String?,
        existingPeers: List<NearbyPeer>
    ): ReconnectCandidate? {
        val validation = OnlineIdentityRules.validateDialTarget(rawQuery, selfOnlineKey)
        if (validation !is DialTargetValidationResult.Valid) return null
        val normalizedKey = validation.normalizedTargetKey
        val existingExact = existingPeers.firstOrNull {
            it.onlineKey.equals(normalizedKey, ignoreCase = true)
        }
        if (existingExact != null && existingExact.status == ConnectionStatus.ACCEPTED) {
            return null
        }
        val displayName = existingExact?.displayName?.takeIf { it.isNotBlank() }
            ?: formatDisplayNameFromOnlineKey(normalizedKey)
        return ReconnectCandidate(
            normalizedOnlineKey = normalizedKey,
            suggestedDisplayName = displayName,
            existingMatchedPeer = existingExact
        )
    }

    /**
     * Builds or upgrades a [NearbyPeer] entry for an Online ID reconnect so the user can open chat
     * and place online voice/video calls immediately (including after app reinstall/re-registration).
     */
    fun buildReconnectedPeer(
        normalizedOnlineKey: String,
        existingPeer: NearbyPeer? = null,
        displayNameOverride: String? = null
    ): NearbyPeer {
        val cleanKey = normalizedOnlineKey.trim().lowercase(Locale.ROOT)
        if (existingPeer != null) {
            val resolvedName = displayNameOverride?.trim()?.takeIf { it.isNotEmpty() }
                ?: existingPeer.displayName.trim().ifEmpty { formatDisplayNameFromOnlineKey(cleanKey) }
            return existingPeer.copy(
                displayName = resolvedName,
                status = ConnectionStatus.ACCEPTED,
                onlineKey = cleanKey,
                // Clear stale pinned key when explicitly reconnecting to a new/re-registered key
                onlinePublicKey = if (existingPeer.onlineKey.equals(cleanKey, ignoreCase = true)) {
                    existingPeer.onlinePublicKey
                } else {
                    null
                }
            )
        }
        val peerId = syntheticOnlinePeerId(cleanKey)
        val displayName = displayNameOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: formatDisplayNameFromOnlineKey(cleanKey)
        return NearbyPeer(
            id = peerId,
            displayName = displayName,
            handle = peerId,
            status = ConnectionStatus.ACCEPTED,
            onlineKey = cleanKey,
            avatar = PeerAvatar(
                peerId = peerId,
                initials = initialsForName(displayName)
            )
        )
    }
}
