package com.intj.layover

import com.intj.layover.ble.LayoverAppRuntime
import com.intj.layover.ble.PeerAliasRegistry
import com.intj.layover.calling.CallMediaType
import com.intj.layover.calling.MissedCallEvent
import com.intj.layover.calling.MissedCallPolicy
import com.intj.layover.calling.MissedCallReason
import com.intj.layover.calling.OnlineIdVisibilityPolicy
import com.intj.layover.calling.PeerSearchAndReconnectPolicy
import com.intj.layover.calling.VoiceCallPhase
import com.intj.layover.data.ChatMessageEntity
import com.intj.layover.data.KnownPeerEntity
import com.intj.layover.model.ChatMessage
import com.intj.layover.model.ChatMessageType
import com.intj.layover.model.ConnectionStatus
import com.intj.layover.model.GenderOption
import com.intj.layover.model.MessageDeliveryStatus
import com.intj.layover.model.NearbyPeer
import com.intj.layover.ui.screens.canonicalDeduplicatePeers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Sprint4MissedCallsOnlineIdAndSearchTest {

    @Test
    fun missedCallPolicy_logsOnlyIncomingRingingTimeoutOrCallerHangup() {
        assertTrue(MissedCallPolicy.shouldLogMissedCall(VoiceCallPhase.INCOMING_RINGING, MissedCallReason.TIMEOUT))
        assertTrue(MissedCallPolicy.shouldLogMissedCall(VoiceCallPhase.INCOMING_RINGING, MissedCallReason.CALLER_HANGUP))

        listOf(
            VoiceCallPhase.IDLE,
            VoiceCallPhase.OUTGOING_RINGING,
            VoiceCallPhase.CONNECTING,
            VoiceCallPhase.CONNECTED
        ).forEach { phase ->
            assertFalse(MissedCallPolicy.shouldLogMissedCall(phase, MissedCallReason.TIMEOUT))
            assertFalse(MissedCallPolicy.shouldLogMissedCall(phase, MissedCallReason.CALLER_HANGUP))
        }
    }

    @Test
    fun missedCallMessage_roomEntityAndHistorySerializationRoundTrip() {
        val voiceEvent = MissedCallEvent(
            callId = "call-voice-timeout-1",
            callerOnlineKey = "alex_482910",
            callerDisplayName = "Alex",
            callMediaType = CallMediaType.AUDIO,
            timestampMillis = 1_700_000_100_000L,
            reason = MissedCallReason.TIMEOUT
        )
        val videoEvent = MissedCallEvent(
            callId = "call-video-hangup-2",
            callerOnlineKey = "maya_112233",
            callerDisplayName = "Maya",
            callMediaType = CallMediaType.VIDEO_ONE_WAY,
            timestampMillis = 1_700_000_200_000L,
            reason = MissedCallReason.CALLER_HANGUP
        )

        val voiceMsg = MissedCallPolicy.buildMissedCallMessage(voiceEvent, senderId = "dev_alex1234")
        val videoMsg = MissedCallPolicy.buildMissedCallMessage(videoEvent, senderId = "dev_maya5678")

        assertEquals("missed_call_call-voice-timeout-1", voiceMsg.id)
        assertEquals("Missed voice call", voiceMsg.text)
        assertEquals(ChatMessageType.MISSED_VOICE_CALL, voiceMsg.messageType)
        assertTrue(voiceMsg.isMissedCall)
        assertFalse(voiceMsg.isOutgoing)

        assertEquals("missed_call_call-video-hangup-2", videoMsg.id)
        assertEquals("Missed video call", videoMsg.text)
        assertEquals(ChatMessageType.MISSED_VIDEO_CALL, videoMsg.messageType)
        assertTrue(videoMsg.isMissedCall)
        assertFalse(videoMsg.isOutgoing)

        // Room ChatMessageEntity round-trip preserves missed call metadata
        val voiceEntity = ChatMessageEntity.fromChatMessage("dev_alex1234", voiceMsg)
        val restoredVoice = voiceEntity.toChatMessage()
        assertEquals(voiceMsg.id, restoredVoice.id)
        assertEquals(voiceMsg.text, restoredVoice.text)
        assertEquals(ChatMessageType.MISSED_VOICE_CALL, restoredVoice.messageType)
        assertEquals(voiceMsg.timestampMillis, restoredVoice.timestampMillis)

        val videoEntity = ChatMessageEntity.fromChatMessage("dev_maya5678", videoMsg)
        val restoredVideo = videoEntity.toChatMessage()
        assertEquals(ChatMessageType.MISSED_VIDEO_CALL, restoredVideo.messageType)
        assertEquals("Missed video call", restoredVideo.text)

        // Legacy + current chat history serializer round-trip preserves missed call types
        val serialized = LayoverAppRuntime.serializeChatHistory(
            mapOf(
                "dev_alex1234" to listOf(voiceMsg),
                "dev_maya5678" to listOf(videoMsg)
            )
        )
        val deserialized = LayoverAppRuntime.deserializeChatHistory(serialized)
        assertEquals(ChatMessageType.MISSED_VOICE_CALL, deserialized["dev_alex1234"]?.single()?.messageType)
        assertEquals(ChatMessageType.MISSED_VIDEO_CALL, deserialized["dev_maya5678"]?.single()?.messageType)
    }

    @Test
    fun peopleAroundMissedCallSubtext_shownOnlyWhenMissedCallIsLatestEvent() {
        assertEquals("Missed call", MissedCallPolicy.PEOPLE_AROUND_MISSED_CALL_SUBTEXT)
        assertFalse(MissedCallPolicy.isLatestEventMissedCall(emptyList()))

        val earlierText = ChatMessage(
            id = "msg_1",
            senderId = "dev_peer1",
            text = "Hey there!",
            isOutgoing = false,
            timestampMillis = 1_000L,
            deliveryStatus = MessageDeliveryStatus.DELIVERED,
            messageType = ChatMessageType.TEXT
        )
        val missedCall = ChatMessage(
            id = "missed_call_1",
            senderId = "dev_peer1",
            text = "Missed voice call",
            isOutgoing = false,
            timestampMillis = 2_000L,
            deliveryStatus = MessageDeliveryStatus.DELIVERED,
            messageType = ChatMessageType.MISSED_VOICE_CALL
        )
        val laterText = ChatMessage(
            id = "msg_2",
            senderId = "user",
            text = "Calling you back!",
            isOutgoing = true,
            timestampMillis = 3_000L,
            deliveryStatus = MessageDeliveryStatus.SENT,
            messageType = ChatMessageType.TEXT
        )

        // Text followed by missed call -> latest event IS missed call
        assertTrue(MissedCallPolicy.isLatestEventMissedCall(listOf(earlierText, missedCall)))
        // Even if list order is unsorted, timestamp determines latest event
        assertTrue(MissedCallPolicy.isLatestEventMissedCall(listOf(missedCall, earlierText)))
        // New message after missed call -> latest event is NO LONGER missed call
        assertFalse(MissedCallPolicy.isLatestEventMissedCall(listOf(earlierText, missedCall, laterText)))
        // Only regular text messages -> false
        assertFalse(MissedCallPolicy.isLatestEventMissedCall(listOf(earlierText, laterText)))
    }

    @Test
    fun onlineIdVisibilityPolicy_enforcesStrictPerScreenPlacement() {
        // Own Online ID: Profile page ONLY
        assertTrue(OnlineIdVisibilityPolicy.shouldShowOwnOnlineId(OnlineIdVisibilityPolicy.ScreenSurface.PROFILE))
        assertFalse(OnlineIdVisibilityPolicy.shouldShowOwnOnlineId(OnlineIdVisibilityPolicy.ScreenSurface.PEOPLE_AROUND))
        assertFalse(OnlineIdVisibilityPolicy.shouldShowOwnOnlineId(OnlineIdVisibilityPolicy.ScreenSurface.PEER_PROFILE))
        assertFalse(OnlineIdVisibilityPolicy.shouldShowOwnOnlineId(OnlineIdVisibilityPolicy.ScreenSurface.CHAT))
        assertFalse(OnlineIdVisibilityPolicy.shouldShowOwnOnlineId(OnlineIdVisibilityPolicy.ScreenSurface.INCOMING_CALL))

        // Peer Online ID: Peer Profile page ONLY
        assertTrue(OnlineIdVisibilityPolicy.shouldShowPeerOnlineId(OnlineIdVisibilityPolicy.ScreenSurface.PEER_PROFILE))
        assertFalse(OnlineIdVisibilityPolicy.shouldShowPeerOnlineId(OnlineIdVisibilityPolicy.ScreenSurface.PEOPLE_AROUND))
        assertFalse(OnlineIdVisibilityPolicy.shouldShowPeerOnlineId(OnlineIdVisibilityPolicy.ScreenSurface.PROFILE))
        assertFalse(OnlineIdVisibilityPolicy.shouldShowPeerOnlineId(OnlineIdVisibilityPolicy.ScreenSurface.CHAT))
        assertFalse(OnlineIdVisibilityPolicy.shouldShowPeerOnlineId(OnlineIdVisibilityPolicy.ScreenSurface.INCOMING_CALL))

        assertEquals("balaji_123456", OnlineIdVisibilityPolicy.formatOwnOnlineId("BALAJI_123456"))
        assertEquals("Generating...", OnlineIdVisibilityPolicy.formatOwnOnlineId(null))
        assertEquals("maya_482910", OnlineIdVisibilityPolicy.formatPeerOnlineId("  maya_482910  "))
        assertEquals("Not shared yet", OnlineIdVisibilityPolicy.formatPeerOnlineId(""))
    }

    @Test
    fun searchPlaceholderAndQueryMatching_findsNearbyAndConnectedPeersByNameHandleOrOnlineId() {
        assertEquals(
            "Search for people around you or people you have connected with already",
            PeerSearchAndReconnectPolicy.SEARCH_BAR_PLACEHOLDER
        )

        val nearbyPeer = NearbyPeer(
            id = "dev_a1b2c3d4",
            displayName = "Alex",
            handle = "dev_a1b2c3d4",
            status = ConnectionStatus.NONE,
            onlineKey = "alex_111111"
        )
        val connectedRemotePeer = NearbyPeer(
            id = "peer_online_maya_482910",
            displayName = "Maya",
            handle = "peer_online_maya_482910",
            status = ConnectionStatus.ACCEPTED,
            onlineKey = "maya_482910"
        )
        val peers = listOf(nearbyPeer, connectedRemotePeer)

        // Blank query returns everyone
        assertEquals(2, PeerSearchAndReconnectPolicy.filterPeers(peers, "").size)
        // Match by display name
        assertEquals(listOf(nearbyPeer), PeerSearchAndReconnectPolicy.filterPeers(peers, "al"))
        // Match by exact or partial Online ID (case-insensitive)
        assertEquals(listOf(connectedRemotePeer), PeerSearchAndReconnectPolicy.filterPeers(peers, "MAYA_482910"))
        assertEquals(listOf(connectedRemotePeer), PeerSearchAndReconnectPolicy.filterPeers(peers, "482910"))
        // Non-matching query
        assertTrue(PeerSearchAndReconnectPolicy.filterPeers(peers, "nobody_999999").isEmpty())
    }

    @Test
    fun onlineIdReconnect_handlesReinstallReRegistrationAndMergesWithLaterBleDiscovery() {
        val selfOnlineKey = "balaji_100001"

        // 1. Fresh install (empty peer list): searching a valid peer Online ID yields reconnect candidate
        val candidate = PeerSearchAndReconnectPolicy.resolveOnlineIdReconnectCandidate(
            rawQuery = "  MAYA_482910  ",
            selfOnlineKey = selfOnlineKey,
            existingPeers = emptyList()
        )
        assertNotNull(candidate)
        assertEquals("maya_482910", candidate!!.normalizedOnlineKey)
        assertEquals("Maya", candidate.suggestedDisplayName)
        assertNull(candidate.existingMatchedPeer)

        // Own Online ID or malformed query never produces a reconnect candidate
        assertNull(
            PeerSearchAndReconnectPolicy.resolveOnlineIdReconnectCandidate(
                rawQuery = selfOnlineKey,
                selfOnlineKey = selfOnlineKey,
                existingPeers = emptyList()
            )
        )
        assertNull(
            PeerSearchAndReconnectPolicy.resolveOnlineIdReconnectCandidate(
                rawQuery = "maya",
                selfOnlineKey = selfOnlineKey,
                existingPeers = emptyList()
            )
        )

        // 2. Building the reconnected peer yields a stable peer ID and ACCEPTED status
        val reconnectedPeer = PeerSearchAndReconnectPolicy.buildReconnectedPeer(candidate.normalizedOnlineKey)
        assertEquals("peer_online_maya_482910", reconnectedPeer.id)
        assertTrue(PeerAliasRegistry.isStablePeerIdentifier(reconnectedPeer.id))
        assertEquals(ConnectionStatus.ACCEPTED, reconnectedPeer.status)
        assertEquals("maya_482910", reconnectedPeer.onlineKey)
        assertEquals("Maya", reconnectedPeer.displayName)

        // Once already ACCEPTED with that Online ID, no redundant reconnect card is shown
        assertNull(
            PeerSearchAndReconnectPolicy.resolveOnlineIdReconnectCandidate(
                rawQuery = "maya_482910",
                selfOnlineKey = selfOnlineKey,
                existingPeers = listOf(reconnectedPeer)
            )
        )

        // 3. Re-registration with a new Online ID clears stale pinned public key
        val oldPeerWithStaleKey = reconnectedPeer.copy(onlinePublicKey = "OLD_PINNED_PUB_KEY")
        val upgradedPeer = PeerSearchAndReconnectPolicy.buildReconnectedPeer(
            normalizedOnlineKey = "maya_987654",
            existingPeer = oldPeerWithStaleKey
        )
        assertEquals("maya_987654", upgradedPeer.onlineKey)
        assertNull(upgradedPeer.onlinePublicKey)
        assertEquals(ConnectionStatus.ACCEPTED, upgradedPeer.status)

        // 4. Room KnownPeerEntity round-trip persists connected peer + Online ID across restarts
        val knownEntity = KnownPeerEntity.fromNearbyPeer(
            reconnectedPeer.copy(age = 27, gender = GenderOption.FEMALE)
        )
        val restoredPeer = knownEntity.toNearbyPeer()
        assertEquals(reconnectedPeer.id, restoredPeer.id)
        assertEquals("maya_482910", restoredPeer.onlineKey)
        assertEquals(ConnectionStatus.ACCEPTED, restoredPeer.status)
        assertEquals(27, restoredPeer.age)
        assertEquals(GenderOption.FEMALE, restoredPeer.gender)

        // 5. Later BLE discovery sharing the same Online ID deduplicates cleanly into one peer row
        val laterBlePeer = NearbyPeer(
            id = "dev_99aabbcc",
            displayName = "Maya",
            handle = "dev_99aabbcc",
            age = 27,
            gender = GenderOption.FEMALE,
            status = ConnectionStatus.NONE,
            onlineKey = "maya_482910"
        )
        val merged = canonicalDeduplicatePeers(listOf(reconnectedPeer, laterBlePeer))
        assertEquals(1, merged.size)
        assertEquals(ConnectionStatus.ACCEPTED, merged.single().status)
        assertEquals("maya_482910", merged.single().onlineKey)
        assertEquals(27, merged.single().age)
        assertEquals(GenderOption.FEMALE, merged.single().gender)
    }

    @Test
    fun openingChatClearsMissedCallIndicatorOnlyForThatPeerAcrossAliasesAndPersists() {
        val peerAVoiceMissed = ChatMessage(
            id = "missed_call_peerA_1",
            senderId = "peer_online_alex_111111",
            text = "Missed voice call",
            isOutgoing = false,
            timestampMillis = 2_000L,
            deliveryStatus = MessageDeliveryStatus.DELIVERED,
            messageType = ChatMessageType.MISSED_VOICE_CALL
        )
        val peerBVideoMissed = ChatMessage(
            id = "missed_call_peerB_1",
            senderId = "dev_maya5678",
            text = "Missed video call",
            isOutgoing = false,
            timestampMillis = 2_500L,
            deliveryStatus = MessageDeliveryStatus.DELIVERED,
            messageType = ChatMessageType.MISSED_VIDEO_CALL
        )

        // Peer A's missed call is mirrored across both its online key bucket and a rotated BLE MAC bucket
        val initialMap = mapOf(
            "peer_online_alex_111111" to listOf(peerAVoiceMissed),
            "48:D1:70:49:DE:E9" to listOf(peerAVoiceMissed),
            "dev_maya5678" to listOf(peerBVideoMissed)
        )

        assertTrue(MissedCallPolicy.isLatestEventMissedCall(initialMap["peer_online_alex_111111"]!!))
        assertTrue(MissedCallPolicy.isLatestEventMissedCall(initialMap["48:D1:70:49:DE:E9"]!!))
        assertTrue(MissedCallPolicy.isLatestEventMissedCall(initialMap["dev_maya5678"]!!))

        // Opening chat with Peer A clears Peer A's missed call across ALL buckets holding that missed call
        val clearResult = MissedCallPolicy.markMissedCallsSeenForPeer(
            chatMessages = initialMap,
            peerAliases = setOf("dev_alex1234", "peer_online_alex_111111"),
            seenAtMillis = 5_000L
        )
        assertTrue(clearResult.modified)
        assertEquals(setOf("missed_call_peerA_1"), clearResult.markedMessageIds)

        // Peer A's People Around "Missed call" subtext is cleared on both buckets, while the chat bubble remains
        val peerAMessages = clearResult.updatedChatMessages["peer_online_alex_111111"]!!
        assertEquals(1, peerAMessages.size)
        assertTrue(peerAMessages.single().isMissedCall)
        assertTrue(MissedCallPolicy.isMissedCallSeen(peerAMessages.single()))
        assertFalse(MissedCallPolicy.isLatestEventMissedCall(peerAMessages))
        assertFalse(MissedCallPolicy.isLatestEventMissedCall(clearResult.updatedChatMessages["48:D1:70:49:DE:E9"]!!))

        // Peer B's missed call indicator is completely untouched
        val peerBMessages = clearResult.updatedChatMessages["dev_maya5678"]!!
        assertFalse(MissedCallPolicy.isMissedCallSeen(peerBMessages.single()))
        assertTrue(MissedCallPolicy.isLatestEventMissedCall(peerBMessages))

        // Seen state round-trips through Room ChatMessageEntity & chat history serialization
        val restoredRoom = ChatMessageEntity
            .fromChatMessage("peer_online_alex_111111", peerAMessages.single())
            .toChatMessage()
        assertTrue(MissedCallPolicy.isMissedCallSeen(restoredRoom))
        assertFalse(MissedCallPolicy.isLatestEventMissedCall(listOf(restoredRoom)))

        val serialized = LayoverAppRuntime.serializeChatHistory(clearResult.updatedChatMessages)
        val deserialized = LayoverAppRuntime.deserializeChatHistory(serialized)
        assertFalse(MissedCallPolicy.isLatestEventMissedCall(deserialized["peer_online_alex_111111"]!!))
        assertTrue(MissedCallPolicy.isLatestEventMissedCall(deserialized["dev_maya5678"]!!))

        // A new subsequent missed call from Peer A re-activates the "Missed call" subtext until viewed again
        val secondMissedFromPeerA = ChatMessage(
            id = "missed_call_peerA_2",
            senderId = "peer_online_alex_111111",
            text = "Missed video call",
            isOutgoing = false,
            timestampMillis = 9_000L,
            deliveryStatus = MessageDeliveryStatus.DELIVERED,
            messageType = ChatMessageType.MISSED_VIDEO_CALL
        )
        assertTrue(MissedCallPolicy.isLatestEventMissedCall(peerAMessages + secondMissedFromPeerA))
    }
}
