package com.intj.layover

import androidx.compose.ui.graphics.Color
import com.intj.layover.ble.GattSessionManager
import com.intj.layover.ble.LayoverAppRuntime
import com.intj.layover.ble.LayoverBlePayloadEncoder
import com.intj.layover.ble.PeerAliasRegistry
import com.intj.layover.crypto.EncryptedPayload
import com.intj.layover.crypto.SessionCryptoManager
import com.intj.layover.model.ChatMessage
import com.intj.layover.model.MessageDeliveryStatus
import com.intj.layover.model.PhotoAttachment
import com.intj.layover.model.PhotoTransferState
import com.intj.layover.p2p.WireFrame
import com.intj.layover.p2p.WireFrameCodec
import com.intj.layover.ui.screens.DELIVERED_TICK_GREEN
import com.intj.layover.ui.screens.SEEN_TICK_RED
import com.intj.layover.ui.screens.outgoingDeliveryTickTint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class BlockSyncAndMessageTicksTest {

    @Test
    fun blocklistMatching_usesOnlyStableIdentifiers_andNeverCollidesOnSharedDisplayNames() {
        val peerADevId = "dev_block_sync_alpha_01"
        val peerAKey = LayoverBlePayloadEncoder.getInstanceIdHex(peerADevId)
        val peerAMac = "11:22:33:44:55:01"

        val peerBDevId = "dev_block_sync_beta_02"
        val peerBKey = LayoverBlePayloadEncoder.getInstanceIdHex(peerBDevId)
        val peerBMac = "AA:BB:CC:DD:EE:02"

        // Stable vs non-stable classification
        assertTrue(PeerAliasRegistry.isStablePeerIdentifier(peerADevId))
        assertTrue(PeerAliasRegistry.isStablePeerIdentifier(peerAKey))
        assertTrue(PeerAliasRegistry.isStablePeerIdentifier(peerAMac))
        assertTrue(PeerAliasRegistry.isStablePeerIdentifier("peer_synthetic_42"))

        assertFalse(PeerAliasRegistry.isStablePeerIdentifier("Alex"))
        assertFalse(PeerAliasRegistry.isStablePeerIdentifier("Name=Alex"))
        assertFalse(PeerAliasRegistry.isStablePeerIdentifier("Layover Peer (1234)"))
        assertFalse(PeerAliasRegistry.isStablePeerIdentifier("00000000"))
        assertFalse(PeerAliasRegistry.isStablePeerIdentifier("user"))

        // Even if linkAliases receives the same display name alongside each peer's stable IDs,
        // the two distinct peers must never merge or cross-match.
        PeerAliasRegistry.linkAliases(listOf(peerADevId, peerAKey, peerAMac, "Alex"))
        PeerAliasRegistry.linkAliases(listOf(peerBDevId, peerBKey, peerBMac, "Alex"))

        // Legacy/polluted blocklist containing Peer A's devId plus raw display names
        val blocklist = setOf(peerADevId, "Alex", "Name=Alex")

        // Peer A matches via devId, derived 8-hex key, or linked MAC
        assertTrue(PeerAliasRegistry.matchesBlocklist(listOf(peerADevId), blocklist))
        assertTrue(PeerAliasRegistry.matchesBlocklist(listOf(peerAKey), blocklist))
        assertTrue(PeerAliasRegistry.matchesBlocklist(listOf(peerAMac), blocklist))

        // Peer B (sharing display name "Alex") must NEVER match Peer A's blocklist
        assertFalse(PeerAliasRegistry.matchesBlocklist(listOf(peerBDevId, peerBKey, peerBMac, "Alex"), blocklist))
        assertFalse(PeerAliasRegistry.matchesBlocklist(listOf("Alex"), blocklist))
    }

    @Test
    fun peerBlockStateSync_updatesAndClearsBlockedByPeerIds_andValidatesWireFrame() {
        val peerDevId = "dev_blocker_gamma_03"
        val peerKey = LayoverBlePayloadEncoder.getInstanceIdHex(peerDevId)
        val peerMac = "22:33:44:55:66:03"
        val otherBlockerDevId = "dev_blocker_delta_04"

        PeerAliasRegistry.linkAliases(listOf(peerDevId, peerKey, peerMac))

        // Wire frame round-trip for PEER_BLOCK_STATE
        val blockFrame = WireFrameCodec.encodePeerBlockState(peerDevId, blocked = true)
        assertTrue(WireFrameCodec.isValidOutboundFrame(blockFrame))
        assertTrue(GattSessionManager.isAllowedOutboundFrame(blockFrame))
        val decodedBlock = WireFrameCodec.decodeFrame(blockFrame) as? WireFrame.PeerBlockState
        assertNotNull(decodedBlock)
        assertEquals(peerDevId, decodedBlock!!.senderId)
        assertTrue(decodedBlock.blocked)

        val unblockFrame = WireFrameCodec.encodePeerBlockState(peerDevId, blocked = false)
        assertTrue(WireFrameCodec.isValidOutboundFrame(unblockFrame))
        assertTrue(GattSessionManager.isAllowedOutboundFrame(unblockFrame))
        val decodedUnblock = WireFrameCodec.decodeFrame(unblockFrame) as? WireFrame.PeerBlockState
        assertNotNull(decodedUnblock)
        assertFalse(decodedUnblock!!.blocked)

        // Apply block=true: strips legacy display-name entries, keeps other blockers, adds all stable IDs for peer
        val afterBlocked = LayoverAppRuntime.applyPeerBlockStateUpdate(
            currentBlockedByPeerIds = setOf(otherBlockerDevId, "Alex", "Name=Alex"),
            peerId = peerDevId,
            additionalStableIds = listOf(peerMac, "Alex"),
            isBlockedByPeer = true
        )
        assertTrue(PeerAliasRegistry.matchesBlocklist(listOf(peerDevId), afterBlocked))
        assertTrue(PeerAliasRegistry.matchesBlocklist(listOf(peerKey), afterBlocked))
        assertTrue(PeerAliasRegistry.matchesBlocklist(listOf(peerMac), afterBlocked))
        assertTrue(PeerAliasRegistry.matchesBlocklist(listOf(otherBlockerDevId), afterBlocked))
        assertFalse(afterBlocked.contains("Alex"))
        assertFalse(afterBlocked.contains("Name=Alex"))

        // Apply block=false using only the rotated MAC or 8-hex key -> removes all aliases of that peer cleanly
        val afterUnblocked = LayoverAppRuntime.applyPeerBlockStateUpdate(
            currentBlockedByPeerIds = afterBlocked,
            peerId = peerKey,
            additionalStableIds = emptyList(),
            isBlockedByPeer = false
        )
        assertFalse(PeerAliasRegistry.matchesBlocklist(listOf(peerDevId, peerKey, peerMac), afterUnblocked))
        assertTrue(PeerAliasRegistry.matchesBlocklist(listOf(otherBlockerDevId), afterUnblocked))
    }

    @Test
    fun deliveryAndSeenAckWireFrames_roundTripEncryptedMsgIds_andRejectMalformedFrames() {
        val senderCrypto = SessionCryptoManager(forceEcOnly = true)
        val receiverCrypto = SessionCryptoManager(forceEcOnly = true)

        val senderPub = senderCrypto.ensureLocalKeyPair("EC")
        val receiverPub = receiverCrypto.ensureLocalKeyPair("EC")
        assertTrue(senderCrypto.establishRemoteKeyForPeer("dev_peer_rx", emptySet(), receiverPub, "EC").isUsableSession)
        assertTrue(receiverCrypto.establishRemoteKeyForPeer("dev_peer_tx", emptySet(), senderPub, "EC").isUsableSession)

        // Single MESSAGE_DELIVERED frame
        val deliveredPayload = senderCrypto.encryptText("msg_1764318000111", listOf("dev_peer_rx"))
        assertNotNull(deliveredPayload)
        val deliveredWire = WireFrameCodec.encodeMessageDelivered("dev_peer_tx", deliveredPayload!!)
        assertTrue(WireFrameCodec.isValidOutboundFrame(deliveredWire))
        assertTrue(GattSessionManager.isAllowedOutboundFrame(deliveredWire))

        val decodedDelivered = WireFrameCodec.decodeFrame(deliveredWire) as? WireFrame.MessageDelivered
        assertNotNull(decodedDelivered)
        assertEquals("dev_peer_tx", decodedDelivered!!.senderId)
        val decryptedDelivered = receiverCrypto.decryptText(
            payload = EncryptedPayload(
                iv = Base64.getDecoder().decode(decodedDelivered.ivBase64),
                ciphertext = Base64.getDecoder().decode(decodedDelivered.ciphertextBase64)
            ),
            peerCandidates = listOf("dev_peer_tx")
        )
        assertEquals("msg_1764318000111", decryptedDelivered)

        // Batched comma-separated MESSAGE_SEEN frame
        val seenBatch = listOf("msg_1764318000111", "photo_ph_99aabbccdd")
        val seenPayload = senderCrypto.encryptText(seenBatch.joinToString(","), listOf("dev_peer_rx"))
        assertNotNull(seenPayload)
        val seenWire = WireFrameCodec.encodeMessageSeen("dev_peer_tx", seenPayload!!)
        assertTrue(WireFrameCodec.isValidOutboundFrame(seenWire))
        assertTrue(GattSessionManager.isAllowedOutboundFrame(seenWire))

        val decodedSeen = WireFrameCodec.decodeFrame(seenWire) as? WireFrame.MessageSeen
        assertNotNull(decodedSeen)
        assertEquals("dev_peer_tx", decodedSeen!!.senderId)
        val decryptedSeen = receiverCrypto.decryptText(
            payload = EncryptedPayload(
                iv = Base64.getDecoder().decode(decodedSeen.ivBase64),
                ciphertext = Base64.getDecoder().decode(decodedSeen.ciphertextBase64)
            ),
            peerCandidates = listOf("dev_peer_tx")
        )
        assertEquals(seenBatch, decryptedSeen?.split(","))

        // Malformed frames must be rejected
        listOf(
            "MESSAGE_DELIVERED|only_sender",
            "MESSAGE_DELIVERED|dev_peer_tx|only_iv",
            "MESSAGE_DELIVERED||iv|cipher",
            "MESSAGE_DELIVERED|dev_peer_tx||cipher",
            "MESSAGE_DELIVERED|dev_peer_tx|iv|",
            "MESSAGE_SEEN|only_sender",
            "MESSAGE_SEEN|dev_peer_tx|only_iv",
            "MESSAGE_SEEN||iv|cipher",
            "MESSAGE_SEEN|dev_peer_tx||cipher",
            "MESSAGE_SEEN|dev_peer_tx|iv|"
        ).forEach { invalid ->
            assertNull("Expected null decode for '$invalid'", WireFrameCodec.decodeFrame(invalid))
            assertFalse("Expected invalid outbound frame for '$invalid'", WireFrameCodec.isValidOutboundFrame(invalid))
            assertFalse("Expected GATT rejection for '$invalid'", GattSessionManager.isAllowedOutboundFrame(invalid))
        }
    }

    @Test
    fun messageDeliveryStatusTransitions_advanceMonotonicallyAcrossAliases_andPersistCleanly() {
        val outgoingText = ChatMessage(
            id = "msg_100",
            senderId = "user",
            text = "Hello there",
            isOutgoing = true,
            timestampMillis = 1_764_318_000_000L,
            deliveryStatus = MessageDeliveryStatus.SENDING
        )
        val outgoingPhoto = ChatMessage(
            id = "photo_ph_1234567890",
            senderId = "user",
            text = "",
            isOutgoing = true,
            timestampMillis = 1_764_318_001_000L,
            deliveryStatus = MessageDeliveryStatus.SENDING,
            photoAttachment = PhotoAttachment(
                transferId = "ph_1234567890",
                fileSizeBytes = 250_000L,
                state = PhotoTransferState.AVAILABLE
            )
        )
        val incomingText = ChatMessage(
            id = "msg_200",
            senderId = "dev_peer_z",
            text = "Hey!",
            isOutgoing = false,
            timestampMillis = 1_764_318_002_000L,
            deliveryStatus = MessageDeliveryStatus.DELIVERED
        )

        val initial = mapOf(
            "dev_peer_z" to listOf(outgoingText, outgoingPhoto, incomingText),
            "33:44:55:66:77:88" to listOf(outgoingText, outgoingPhoto, incomingText)
        )

        // 1. SENDING -> SENT on BLE write/notify success
        val (afterSent, sentModified) = LayoverAppRuntime.applyMessageDeliveryStatusUpdate(
            chatMessages = initial,
            msgIds = listOf("msg_100", "photo_ph_1234567890"),
            newStatus = MessageDeliveryStatus.SENT,
            eventTimestampMillis = 1_764_318_005_000L
        )
        assertTrue(sentModified)
        assertEquals(MessageDeliveryStatus.SENT, afterSent["dev_peer_z"]!![0].deliveryStatus)
        assertEquals(MessageDeliveryStatus.SENT, afterSent["33:44:55:66:77:88"]!![1].deliveryStatus)
        assertNull(afterSent["dev_peer_z"]!![0].deliveredAtMillis)

        // 2. SENT -> DELIVERED on MESSAGE_DELIVERED ACK
        val (afterDelivered, deliveredModified) = LayoverAppRuntime.applyMessageDeliveryStatusUpdate(
            chatMessages = afterSent,
            msgIds = listOf("msg_100"),
            newStatus = MessageDeliveryStatus.DELIVERED,
            eventTimestampMillis = 1_764_318_010_000L
        )
        assertTrue(deliveredModified)
        val deliveredMsg = afterDelivered["dev_peer_z"]!![0]
        assertEquals(MessageDeliveryStatus.DELIVERED, deliveredMsg.deliveryStatus)
        assertEquals(1_764_318_010_000L, deliveredMsg.deliveredAtMillis)
        assertNull(deliveredMsg.seenAtMillis)

        // 3. DELIVERED -> SEEN (and SENT -> SEEN directly for photo) on MESSAGE_SEEN ACK
        val (afterSeen, seenModified) = LayoverAppRuntime.applyMessageDeliveryStatusUpdate(
            chatMessages = afterDelivered,
            msgIds = listOf("msg_100", "photo_ph_1234567890", "msg_200"),
            newStatus = MessageDeliveryStatus.SEEN,
            eventTimestampMillis = 1_764_318_020_000L
        )
        assertTrue(seenModified)
        val seenText = afterSeen["dev_peer_z"]!![0]
        assertEquals(MessageDeliveryStatus.SEEN, seenText.deliveryStatus)
        assertEquals(1_764_318_010_000L, seenText.deliveredAtMillis)
        assertEquals(1_764_318_020_000L, seenText.seenAtMillis)

        val seenPhoto = afterSeen["33:44:55:66:77:88"]!![1]
        assertEquals(MessageDeliveryStatus.SEEN, seenPhoto.deliveryStatus)
        assertEquals(1_764_318_020_000L, seenPhoto.deliveredAtMillis)
        assertEquals(1_764_318_020_000L, seenPhoto.seenAtMillis)

        // Incoming message must remain untouched
        assertEquals(MessageDeliveryStatus.DELIVERED, afterSeen["dev_peer_z"]!![2].deliveryStatus)

        // 4. Out-of-order late DELIVERED/SENT must NEVER regress SEEN
        val (afterLateDelivered, regressed) = LayoverAppRuntime.applyMessageDeliveryStatusUpdate(
            chatMessages = afterSeen,
            msgIds = listOf("msg_100"),
            newStatus = MessageDeliveryStatus.DELIVERED,
            eventTimestampMillis = 1_764_318_030_000L
        )
        assertFalse(regressed)
        assertEquals(MessageDeliveryStatus.SEEN, afterLateDelivered["dev_peer_z"]!![0].deliveryStatus)

        // 5. Persistence round-trip preserves deliveryStatus and timestamps
        val serialized = LayoverAppRuntime.serializeChatHistory(afterSeen)
        val restored = LayoverAppRuntime.deserializeChatHistory(serialized)
        val restoredText = restored["dev_peer_z"]!!.first { it.id == "msg_100" }
        assertEquals(MessageDeliveryStatus.SEEN, restoredText.deliveryStatus)
        assertEquals(1_764_318_010_000L, restoredText.deliveredAtMillis)
        assertEquals(1_764_318_020_000L, restoredText.seenAtMillis)

        val restoredPhoto = restored["dev_peer_z"]!!.first { it.id == "photo_ph_1234567890" }
        assertEquals(MessageDeliveryStatus.SEEN, restoredPhoto.deliveryStatus)
        assertEquals(1_764_318_020_000L, restoredPhoto.seenAtMillis)

        // 6. Legacy 7-field history line deserializes safely with default SENT for outgoing
        val legacyLine = listOf(
            Base64.getEncoder().encodeToString("dev_legacy_peer".toByteArray()),
            Base64.getEncoder().encodeToString("msg_legacy".toByteArray()),
            Base64.getEncoder().encodeToString("user".toByteArray()),
            "1764318000000",
            "1",
            Base64.getEncoder().encodeToString("Old msg".toByteArray()),
            ""
        ).joinToString("|")
        val legacyRestored = LayoverAppRuntime.deserializeChatHistory(legacyLine)
        val legacyMsg = legacyRestored["dev_legacy_peer"]!!.single()
        assertEquals(MessageDeliveryStatus.SENT, legacyMsg.deliveryStatus)
        assertNull(legacyMsg.deliveredAtMillis)
        assertNull(legacyMsg.seenAtMillis)
    }

    @Test
    fun outgoingDeliveryTickTint_usesGreenForDelivered_redForSeen_andNeutralForSentAndSending() {
        assertEquals(Color.White.copy(alpha = 0.72f), outgoingDeliveryTickTint(MessageDeliveryStatus.SENDING))
        assertEquals(Color.White, outgoingDeliveryTickTint(MessageDeliveryStatus.SENT))
        assertEquals(DELIVERED_TICK_GREEN, outgoingDeliveryTickTint(MessageDeliveryStatus.DELIVERED))
        assertEquals(SEEN_TICK_RED, outgoingDeliveryTickTint(MessageDeliveryStatus.SEEN))
        assertFalse(
            "DELIVERED tick tint must be green and distinct from neutral SENT tick",
            outgoingDeliveryTickTint(MessageDeliveryStatus.DELIVERED) == Color.White
        )
        assertFalse(
            "SEEN tick tint must be red and distinct from DELIVERED green and SENT neutral ticks",
            outgoingDeliveryTickTint(MessageDeliveryStatus.SEEN) == DELIVERED_TICK_GREEN ||
                outgoingDeliveryTickTint(MessageDeliveryStatus.SEEN) == Color.White
        )
    }

    @Test
    fun activeChatMatching_resolvesRotatedAliasesAndOnlineKeys_onlyWhenInForeground() {
        val peerDevId = "dev_seen_active_peer_01"
        val peerKey = LayoverBlePayloadEncoder.getInstanceIdHex(peerDevId)
        val oldMac = "44:55:66:77:88:01"
        val rotatedMac = "44:55:66:77:88:02"
        val onlineAlias = "peer_online_112233445566"

        val otherDevId = "dev_seen_other_peer_02"
        val otherMac = "99:88:77:66:55:02"

        PeerAliasRegistry.linkAliases(listOf(peerDevId, peerKey, oldMac, rotatedMac))
        PeerAliasRegistry.linkAliases(listOf(otherDevId, otherMac))

        // Immediate match when foreground ChatScreen is open on devId and message arrives via rotated MAC or 8-hex key
        assertTrue(
            LayoverAppRuntime.isPeerViewedInActiveChat(
                isAppInForeground = true,
                activeChatPeerId = peerDevId,
                incomingPeerCandidates = listOf(rotatedMac)
            )
        )
        assertTrue(
            LayoverAppRuntime.isPeerViewedInActiveChat(
                isAppInForeground = true,
                activeChatPeerId = oldMac,
                incomingPeerCandidates = listOf(peerKey)
            )
        )
        // Match via shared online-key alias when MAC rotated before BLE alias link refreshed
        assertTrue(
            LayoverAppRuntime.isPeerViewedInActiveChat(
                isAppInForeground = true,
                activeChatPeerId = peerDevId,
                incomingPeerCandidates = listOf("AA:11:22:33:44:55"),
                activeChatExtraAliases = listOf(onlineAlias),
                incomingExtraAliases = listOf(onlineAlias)
            )
        )
        // Backgrounded app or null activeChat must NEVER auto-mark seen
        assertFalse(
            LayoverAppRuntime.isPeerViewedInActiveChat(
                isAppInForeground = false,
                activeChatPeerId = peerDevId,
                incomingPeerCandidates = listOf(peerDevId, rotatedMac)
            )
        )
        assertFalse(
            LayoverAppRuntime.isPeerViewedInActiveChat(
                isAppInForeground = true,
                activeChatPeerId = null,
                incomingPeerCandidates = listOf(peerDevId)
            )
        )
        // Unrelated peer must never match activeChat
        assertFalse(
            LayoverAppRuntime.isPeerViewedInActiveChat(
                isAppInForeground = true,
                activeChatPeerId = peerDevId,
                incomingPeerCandidates = listOf(otherDevId, otherMac)
            )
        )
    }

    @Test
    fun collectUnseenIncomingMessageIds_collectsAllAcrossRotatedAliasBuckets_inChronologicalOrder() {
        val peerDevId = "dev_batch_seen_peer_03"
        val oldMac = "12:34:56:78:9A:01"
        val rotatedMac = "12:34:56:78:9A:02"
        val otherPeer = "dev_unrelated_peer_04"

        // Create 28 unseen incoming messages spread across rotated alias buckets to verify >25 batching
        val oldBucketMessages = (1..15).map { idx ->
            ChatMessage(
                id = "msg_in_$idx",
                senderId = oldMac,
                text = "Incoming $idx",
                isOutgoing = false,
                timestampMillis = 1_764_400_000_000L + idx * 1_000L
            )
        } + listOf(
            // Outgoing message (must be excluded)
            ChatMessage(
                id = "msg_out_1",
                senderId = "user",
                text = "My reply",
                isOutgoing = true,
                timestampMillis = 1_764_400_016_000L
            ),
            // Missed calls (must be excluded from MESSAGE_SEEN)
            ChatMessage(
                id = "missed_call_voice_1",
                senderId = peerDevId,
                text = "Missed voice call",
                isOutgoing = false,
                timestampMillis = 1_764_400_017_000L,
                messageType = com.intj.layover.model.ChatMessageType.MISSED_VOICE_CALL
            ),
            ChatMessage(
                id = "missed_call_video_1",
                senderId = peerDevId,
                text = "Missed video call",
                isOutgoing = false,
                timestampMillis = 1_764_400_018_000L,
                messageType = com.intj.layover.model.ChatMessageType.MISSED_VIDEO_CALL
            )
        )

        val rotatedBucketMessages = (16..28).map { idx ->
            ChatMessage(
                id = "msg_in_$idx",
                senderId = rotatedMac,
                text = "Incoming $idx",
                isOutgoing = false,
                timestampMillis = 1_764_400_000_000L + idx * 1_000L
            )
        } + listOf(
            // Duplicate of msg_in_15 under rotated bucket (must be deduplicated)
            ChatMessage(
                id = "msg_in_15",
                senderId = peerDevId,
                text = "Incoming 15",
                isOutgoing = false,
                timestampMillis = 1_764_400_015_000L
            ),
            // Incoming photo message (must be included)
            ChatMessage(
                id = "photo_ph_seen_01",
                senderId = peerDevId,
                text = "",
                isOutgoing = false,
                timestampMillis = 1_764_400_029_000L,
                photoAttachment = PhotoAttachment(
                    transferId = "ph_seen_01",
                    fileSizeBytes = 120_000L,
                    state = PhotoTransferState.AVAILABLE
                )
            )
        )

        val unrelatedMessages = listOf(
            ChatMessage(
                id = "msg_other_peer",
                senderId = otherPeer,
                text = "Different chat",
                isOutgoing = false,
                timestampMillis = 1_764_400_000_500L
            )
        )

        val chatMessages = mapOf(
            oldMac to oldBucketMessages,
            rotatedMac to rotatedBucketMessages,
            otherPeer to unrelatedMessages
        )

        val alreadySent = setOf("msg_in_1", "msg_in_2")
        val collected = LayoverAppRuntime.collectUnseenIncomingMessageIds(
            chatMessages = chatMessages,
            peerAliases = setOf(peerDevId, oldMac, rotatedMac),
            alreadySentSeenAckIds = alreadySent
        )

        val expected = (3..28).map { "msg_in_$it" } + "photo_ph_seen_01"
        assertEquals(expected, collected)
        // Verify chunking by 25 preserves all 27 IDs across 2 batches without dropping older ones
        val batches = collected.chunked(25)
        assertEquals(2, batches.size)
        assertEquals(25, batches[0].size)
        assertEquals(2, batches[1].size)
    }

    @Test
    fun preserveHighestDeliveryStatuses_preventsStaleUiDowngrades_appliesCachedSeen_andRespectsDeletions() {
        val peerDevId = "dev_monotonic_peer_05"
        val rotatedMac = "AA:BB:CC:DD:EE:05"
        val onlineKeyBucket = "peer_online_abcdef123456"

        val msg1Seen = ChatMessage(
            id = "msg_m1",
            senderId = "user",
            text = "First",
            isOutgoing = true,
            timestampMillis = 1_764_500_001_000L,
            deliveryStatus = MessageDeliveryStatus.SEEN,
            deliveredAtMillis = 1_764_500_002_000L,
            seenAtMillis = 1_764_500_003_000L
        )
        val msg2Deleted = ChatMessage(
            id = "msg_m2_deleted",
            senderId = "user",
            text = "To be deleted",
            isOutgoing = true,
            timestampMillis = 1_764_500_004_000L,
            deliveryStatus = MessageDeliveryStatus.SEEN,
            deliveredAtMillis = 1_764_500_005_000L,
            seenAtMillis = 1_764_500_006_000L
        )

        val currentRuntimeMap = mapOf(
            peerDevId to listOf(msg1Seen, msg2Deleted),
            rotatedMac to listOf(msg1Seen, msg2Deleted)
        )

        // Stale Compose snapshot has msg_m1 still at SENT, omits deleted msg_m2_deleted,
        // and adds newly sent msg_m3 whose SEEN receipt arrived early in highestStatusByMsgId.
        val staleMsg1 = msg1Seen.copy(
            deliveryStatus = MessageDeliveryStatus.SENT,
            deliveredAtMillis = null,
            seenAtMillis = null
        )
        val newMsg3 = ChatMessage(
            id = "msg_m3_early_seen",
            senderId = "user",
            text = "Third",
            isOutgoing = true,
            timestampMillis = 1_764_500_007_000L,
            deliveryStatus = MessageDeliveryStatus.SENDING
        )
        val incomingUiMap = mapOf(
            peerDevId to listOf(staleMsg1, newMsg3),
            rotatedMac to listOf(staleMsg1, newMsg3),
            onlineKeyBucket to listOf(staleMsg1, newMsg3)
        )

        val merged = LayoverAppRuntime.preserveHighestDeliveryStatuses(
            currentChatMessages = currentRuntimeMap,
            incomingChatMessages = incomingUiMap,
            highestStatusByMsgId = mapOf(
                "msg_m3_early_seen" to (MessageDeliveryStatus.SEEN to 1_764_500_009_000L)
            )
        )

        // All rotated alias buckets preserve SEEN on msg_m1 and promote msg_m3 to SEEN
        listOf(peerDevId, rotatedMac, onlineKeyBucket).forEach { bucket ->
            val list = merged[bucket]!!
            assertEquals("Deleted message must not be resurrected in $bucket", 2, list.size)
            val m1 = list.first { it.id == "msg_m1" }
            assertEquals(MessageDeliveryStatus.SEEN, m1.deliveryStatus)
            assertEquals(1_764_500_002_000L, m1.deliveredAtMillis)
            assertEquals(1_764_500_003_000L, m1.seenAtMillis)

            val m3 = list.first { it.id == "msg_m3_early_seen" }
            assertEquals(MessageDeliveryStatus.SEEN, m3.deliveryStatus)
            assertEquals(1_764_500_009_000L, m3.deliveredAtMillis)
            assertEquals(1_764_500_009_000L, m3.seenAtMillis)
        }
    }
}
