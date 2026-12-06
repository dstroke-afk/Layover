package com.intj.layover

import com.intj.layover.ble.HybridMessagingPolicy
import com.intj.layover.ble.LayoverAppRuntime
import com.intj.layover.ble.LayoverBlePayloadEncoder
import com.intj.layover.ble.OutboundMessageRoute
import com.intj.layover.ble.OutboxInFlightTracker
import com.intj.layover.ble.PeerAliasRegistry
import com.intj.layover.calling.OnlineChatCrypto
import com.intj.layover.calling.OnlineChatEnvelopeKind
import com.intj.layover.calling.OnlineChatPlaintextPayload
import com.intj.layover.calling.SignalingEvent
import com.intj.layover.calling.SignalingJsonCodec
import com.intj.layover.calling.SignalingTypes
import com.intj.layover.model.ChatMessage
import com.intj.layover.model.ConnectionStatus
import com.intj.layover.model.MessageDeliveryStatus
import com.intj.layover.notifications.NotificationDecisionReason
import com.intj.layover.notifications.NotificationEligibilityEvaluator
import com.intj.layover.ui.screens.DELIVERED_TICK_GREEN
import com.intj.layover.ui.screens.SEEN_TICK_RED
import com.intj.layover.ui.screens.outgoingDeliveryTickTint
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class HybridMessagingAndMuteTicksTest {

    private fun generateEcKeyPairBase64(): Pair<String, String> {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val enc = Base64.getEncoder()
        return enc.encodeToString(kp.public.encoded) to enc.encodeToString(kp.private.encoded)
    }

    @Test
    fun tickColorsAndMonotonicProgression_neverDowngradeRedSeenBackToGreenDelivered() {
        assertEquals(DELIVERED_TICK_GREEN, outgoingDeliveryTickTint(MessageDeliveryStatus.DELIVERED))
        assertEquals(SEEN_TICK_RED, outgoingDeliveryTickTint(MessageDeliveryStatus.SEEN))

        val msg = ChatMessage(
            id = "msg_red_tick_1",
            senderId = "user",
            text = "Hello",
            isOutgoing = true,
            timestampMillis = 1_765_000_000_000L,
            deliveryStatus = MessageDeliveryStatus.SENT
        )
        val initial = mapOf("dev_peer_1" to listOf(msg))

        val (afterDelivered, modDel) = LayoverAppRuntime.applyMessageDeliveryStatusUpdate(
            chatMessages = initial,
            msgIds = listOf("msg_red_tick_1"),
            newStatus = MessageDeliveryStatus.DELIVERED,
            eventTimestampMillis = 1_765_000_001_000L
        )
        assertTrue(modDel)
        assertEquals(
            DELIVERED_TICK_GREEN,
            outgoingDeliveryTickTint(afterDelivered["dev_peer_1"]!!.single().deliveryStatus)
        )

        val (afterSeen, modSeen) = LayoverAppRuntime.applyMessageDeliveryStatusUpdate(
            chatMessages = afterDelivered,
            msgIds = listOf("msg_red_tick_1"),
            newStatus = MessageDeliveryStatus.SEEN,
            eventTimestampMillis = 1_765_000_002_000L
        )
        assertTrue(modSeen)
        assertEquals(
            SEEN_TICK_RED,
            outgoingDeliveryTickTint(afterSeen["dev_peer_1"]!!.single().deliveryStatus)
        )

        // Late MESSAGE_DELIVERED must never downgrade SEEN (Red) back to DELIVERED (Green)
        val (afterLateDelivered, regressed) = LayoverAppRuntime.applyMessageDeliveryStatusUpdate(
            chatMessages = afterSeen,
            msgIds = listOf("msg_red_tick_1"),
            newStatus = MessageDeliveryStatus.DELIVERED,
            eventTimestampMillis = 1_765_000_003_000L
        )
        assertFalse(regressed)
        assertEquals(MessageDeliveryStatus.SEEN, afterLateDelivered["dev_peer_1"]!!.single().deliveryStatus)
        assertEquals(
            SEEN_TICK_RED,
            outgoingDeliveryTickTint(afterLateDelivered["dev_peer_1"]!!.single().deliveryStatus)
        )
    }

    @Test
    fun mutePrivacy_suppressesSeenAcksAcrossAliases_whileAllowingDeliveredAcks_andResumesOnUnmute() {
        val devId = "dev_muted_privacy_01"
        val advKey = LayoverBlePayloadEncoder.getInstanceIdHex(devId)
        val oldMac = "AA:11:22:33:44:01"
        val rotatedMac = "AA:11:22:33:44:02"
        val onlineAlias = "peer_online_alex_123456"
        val otherDevId = "dev_unmuted_privacy_02"

        PeerAliasRegistry.linkAliases(listOf(devId, advKey, oldMac, rotatedMac, onlineAlias))

        // Muted via devId -> matches rotated MAC, 8-hex key, and online alias
        val mutedSet = setOf(devId)
        assertTrue(LayoverAppRuntime.isPeerMutedByAliases(listOf(rotatedMac), mutedSet))
        assertTrue(LayoverAppRuntime.isPeerMutedByAliases(listOf(advKey), mutedSet))
        assertTrue(LayoverAppRuntime.isPeerMutedByAliases(listOf(onlineAlias), mutedSet))
        assertFalse(LayoverAppRuntime.isPeerMutedByAliases(listOf(otherDevId), mutedSet))

        // While muted: MESSAGE_SEEN (red tick) is suppressed, MESSAGE_DELIVERED (green tick) still allowed
        assertTrue(HybridMessagingPolicy.shouldSuppressSeenAck(isPeerBlocked = false, isPeerMuted = true))
        assertFalse(HybridMessagingPolicy.shouldSuppressDeliveredAck(isPeerBlocked = false))

        // After unmuting: MESSAGE_SEEN resumes
        assertFalse(LayoverAppRuntime.isPeerMutedByAliases(listOf(devId, rotatedMac), emptySet()))
        assertFalse(HybridMessagingPolicy.shouldSuppressSeenAck(isPeerBlocked = false, isPeerMuted = false))

        // Blocked peers suppress both DELIVERED and SEEN
        assertTrue(HybridMessagingPolicy.shouldSuppressSeenAck(isPeerBlocked = true, isPeerMuted = false))
        assertTrue(HybridMessagingPolicy.shouldSuppressDeliveredAck(isPeerBlocked = true))
    }

    @Test
    fun hybridRoutingPolicy_prefersBlePrimary_fallsBackToOnline_andQueuesOutboxWhenOffline() {
        // 1. In BLE range with ready GATT + E2EE -> BLE primary even if signaling is also registered
        assertEquals(
            OutboundMessageRoute.BLE_PRIMARY,
            HybridMessagingPolicy.selectInitialOutboundRoute(
                isBleLiveReadyForPeer = true,
                hasPeerOnlineKey = true,
                isSignalingRegistered = true
            )
        )

        // 2. Out of BLE range, peer has exchanged online_key, SignalingWS registered -> Online fallback
        assertEquals(
            OutboundMessageRoute.ONLINE_FALLBACK,
            HybridMessagingPolicy.selectInitialOutboundRoute(
                isBleLiveReadyForPeer = false,
                hasPeerOnlineKey = true,
                isSignalingRegistered = true
            )
        )

        // 3. Out of BLE range and SignalingWS offline -> durable outbox cache
        assertEquals(
            OutboundMessageRoute.QUEUE_OUTBOX,
            HybridMessagingPolicy.selectInitialOutboundRoute(
                isBleLiveReadyForPeer = false,
                hasPeerOnlineKey = true,
                isSignalingRegistered = false
            )
        )

        // 4. Out of BLE range and no online_key yet -> durable outbox cache
        assertEquals(
            OutboundMessageRoute.QUEUE_OUTBOX,
            HybridMessagingPolicy.selectInitialOutboundRoute(
                isBleLiveReadyForPeer = false,
                hasPeerOnlineKey = false,
                isSignalingRegistered = true
            )
        )

        // Exponential backoff progression capped at 30s
        assertEquals(4_000L, HybridMessagingPolicy.computeNextRetryDelayMs(1))
        assertEquals(8_000L, HybridMessagingPolicy.computeNextRetryDelayMs(2))
        assertEquals(16_000L, HybridMessagingPolicy.computeNextRetryDelayMs(3))
        assertEquals(30_000L, HybridMessagingPolicy.computeNextRetryDelayMs(4))
        assertEquals(30_000L, HybridMessagingPolicy.computeNextRetryDelayMs(10))

        // Outbox expiry checks
        val now = 2_000_000_000_000L
        assertFalse(HybridMessagingPolicy.isOutboxItemExpired(now - 60_000L, now))
        assertTrue(
            HybridMessagingPolicy.isOutboxItemExpired(
                createdAtMillis = now - HybridMessagingPolicy.DEFAULT_OUTBOX_MAX_AGE_MS - 1L,
                nowMillis = now
            )
        )
    }

    @Test
    fun onlineChatCrypto_roundTripsE2eeChatAndAckPayloads_andRejectsTampering() {
        val (receiverPub, receiverPriv) = generateEcKeyPairBase64()
        val (_, wrongPriv) = generateEcKeyPairBase64()

        val original = OnlineChatPlaintextPayload(
            text = "Are you at Gate B12?",
            timestampMillis = 1_765_001_234_567L,
            replyToText = "Landing soon!",
            senderDeviceId = "dev_alice_01",
            senderDisplayName = "Alice"
        )
        val encodedJson = OnlineChatCrypto.encodeChatPlaintextJson(original)

        val encrypted = OnlineChatCrypto.encryptPayload(
            kind = OnlineChatEnvelopeKind.CHAT_ENCRYPTED,
            senderOnlineKey = "alice_111111",
            receiverOnlineKey = "bob_222222",
            msgId = "msg_online_01",
            peerIdentityPublicKeyBase64 = receiverPub,
            plaintext = encodedJson
        )
        assertNotNull(encrypted)
        assertFalse(encrypted!!.ciphertextBase64.contains("Gate B12"))

        val decryptedJson = OnlineChatCrypto.decryptPayload(
            kind = OnlineChatEnvelopeKind.CHAT_ENCRYPTED,
            senderOnlineKey = "alice_111111",
            receiverOnlineKey = "bob_222222",
            msgId = "msg_online_01",
            localPrivateKeyBase64 = receiverPriv,
            ephemeralPublicKeyBase64 = encrypted.ephemeralPublicKeyBase64,
            ivBase64 = encrypted.ivBase64,
            ciphertextBase64 = encrypted.ciphertextBase64
        )
        assertNotNull(decryptedJson)
        val decoded = OnlineChatCrypto.decodeChatPlaintextJson(decryptedJson!!)
        assertEquals(original, decoded)

        // Wrong receiver private key fails GCM authentication
        assertNull(
            OnlineChatCrypto.decryptPayload(
                kind = OnlineChatEnvelopeKind.CHAT_ENCRYPTED,
                senderOnlineKey = "alice_111111",
                receiverOnlineKey = "bob_222222",
                msgId = "msg_online_01",
                localPrivateKeyBase64 = wrongPriv,
                ephemeralPublicKeyBase64 = encrypted.ephemeralPublicKeyBase64,
                ivBase64 = encrypted.ivBase64,
                ciphertextBase64 = encrypted.ciphertextBase64
            )
        )

        // Tampered msgId (AAD mismatch) fails GCM authentication
        assertNull(
            OnlineChatCrypto.decryptPayload(
                kind = OnlineChatEnvelopeKind.CHAT_ENCRYPTED,
                senderOnlineKey = "alice_111111",
                receiverOnlineKey = "bob_222222",
                msgId = "msg_tampered_99",
                localPrivateKeyBase64 = receiverPriv,
                ephemeralPublicKeyBase64 = encrypted.ephemeralPublicKeyBase64,
                ivBase64 = encrypted.ivBase64,
                ciphertextBase64 = encrypted.ciphertextBase64
            )
        )

        // Batched ACK round-trip
        val ackIds = listOf("msg_online_01", "msg_online_02")
        val ackEnc = OnlineChatCrypto.encryptPayload(
            kind = OnlineChatEnvelopeKind.MESSAGE_DELIVERED,
            senderOnlineKey = "bob_222222",
            receiverOnlineKey = "alice_111111",
            msgId = "ack_del_1",
            peerIdentityPublicKeyBase64 = receiverPub,
            plaintext = OnlineChatCrypto.encodeAckMsgIdsJson(ackIds)
        )
        assertNotNull(ackEnc)
        val ackDec = OnlineChatCrypto.decryptPayload(
            kind = OnlineChatEnvelopeKind.MESSAGE_DELIVERED,
            senderOnlineKey = "bob_222222",
            receiverOnlineKey = "alice_111111",
            msgId = "ack_del_1",
            localPrivateKeyBase64 = receiverPriv,
            ephemeralPublicKeyBase64 = ackEnc!!.ephemeralPublicKeyBase64,
            ivBase64 = ackEnc.ivBase64,
            ciphertextBase64 = ackEnc.ciphertextBase64
        )
        assertEquals(ackIds, OnlineChatCrypto.decodeAckMsgIdsJson(ackDec!!))
    }

    @Test
    fun signalingCodec_relaysOnlineChatViaIceCandidateCarrierWithoutLeakingIntoWebRtc() {
        val wire = SignalingJsonCodec.encodeOnlineChatEnvelope(
            to = "bob_222222",
            kind = OnlineChatEnvelopeKind.CHAT_ENCRYPTED,
            msgId = "msg_relay_42",
            ephemeralPublicKey = "EPH_PUB_B64",
            senderIdentityPublicKey = "ID_PUB_B64",
            iv = "IV_B64",
            ciphertext = "CT_B64"
        )
        val json = JSONObject(wire)
        assertEquals(SignalingTypes.ICE_CANDIDATE, json.getString("type"))
        assertEquals("bob_222222", json.getString("to"))
        assertTrue(json.getString("candidate").startsWith(SignalingJsonCodec.ONLINE_CHAT_CARRIER_PREFIX))

        // Simulate server.js relaying { type, from, candidate, sdpMid, sdpMLineIndex }
        val relayedByServer = JSONObject().apply {
            put("type", SignalingTypes.ICE_CANDIDATE)
            put("from", "alice_111111")
            put("candidate", json.getString("candidate"))
            put("sdpMid", json.getString("sdpMid"))
            put("sdpMLineIndex", json.getInt("sdpMLineIndex"))
        }.toString()

        val parsed = SignalingJsonCodec.parseIncoming(relayedByServer)
        assertTrue(
            "Online chat carrier must parse into OnlineChatEnvelope, never IceCandidate",
            parsed is SignalingEvent.OnlineChatEnvelope
        )
        val env = parsed as SignalingEvent.OnlineChatEnvelope
        assertEquals("alice_111111", env.from)
        assertEquals(OnlineChatEnvelopeKind.CHAT_ENCRYPTED, env.kind)
        assertEquals("msg_relay_42", env.msgId)
        assertEquals("EPH_PUB_B64", env.ephemeralPublicKey)
        assertEquals("ID_PUB_B64", env.senderIdentityPublicKey)
        assertEquals("IV_B64", env.iv)
        assertEquals("CT_B64", env.ciphertext)

        // Regular WebRTC ICE candidates still parse as SignalingEvent.IceCandidate
        val realIce = """{"type":"ICE_CANDIDATE","from":"alice_111111","candidate":"candidate:1 1 UDP 2122252543 10.0.0.2 50000 typ host","sdpMid":"0","sdpMLineIndex":0}"""
        val parsedIce = SignalingJsonCodec.parseIncoming(realIce)
        assertTrue(parsedIce is SignalingEvent.IceCandidate)
    }

    @Test
    fun notificationEvaluator_notifiesOnlineMessagesWhenBluetoothIsOff_butRespectsMute() {
        val evaluator = NotificationEligibilityEvaluator()
        val onlineAllowed = evaluator.evaluateIncomingMessage(
            isSetupComplete = true,
            localDisplayName = "Balaji",
            isBluetoothEnabled = false,
            hasNotificationPermission = true,
            senderCandidates = listOf("dev_online_peer_1"),
            messageId = "msg_online_notify_1",
            peerStatus = ConnectionStatus.ACCEPTED,
            acceptedPeerIds = setOf("dev_online_peer_1"),
            blockedPeerIds = emptySet(),
            blockedByPeerIds = emptySet(),
            mutedPeerIds = emptySet(),
            isAppInForeground = false,
            activeChatPeerId = null,
            requireBluetoothEnabled = false
        )
        assertTrue(onlineAllowed.shouldNotify)
        assertEquals(NotificationDecisionReason.ALLOW, onlineAllowed.reason)

        val onlineMuted = evaluator.evaluateIncomingMessage(
            isSetupComplete = true,
            localDisplayName = "Balaji",
            isBluetoothEnabled = false,
            hasNotificationPermission = true,
            senderCandidates = listOf("dev_online_peer_1"),
            messageId = "msg_online_notify_2",
            peerStatus = ConnectionStatus.ACCEPTED,
            acceptedPeerIds = setOf("dev_online_peer_1"),
            blockedPeerIds = emptySet(),
            blockedByPeerIds = emptySet(),
            mutedPeerIds = setOf("dev_online_peer_1"),
            isAppInForeground = false,
            activeChatPeerId = null,
            requireBluetoothEnabled = false
        )
        assertFalse(onlineMuted.shouldNotify)
        assertEquals(NotificationDecisionReason.PEER_MUTED, onlineMuted.reason)
    }

    @Test
    fun proactiveOutboxBleConnect_triggersWhenPeerRediscoveredWithoutReadyGatt_andRespectsCooldown() {
        val now = 1_765_100_000_000L

        // Peer rediscovered with pending outbox, no ready GATT, not connecting -> MUST initiate connect
        assertTrue(
            HybridMessagingPolicy.shouldInitiateProactiveBleConnectForOutbox(
                hasPendingOutboxForPeer = true,
                isBleReadyForPeer = false,
                isClientConnecting = false,
                isBluetoothEnabled = true,
                hasDiscoveredMacOrAlias = true,
                nowMillis = now,
                lastConnectAttemptMillis = 0L
            )
        )

        // Suppressed when already ready, already connecting, BT off, no MAC, or within cooldown
        assertFalse(
            HybridMessagingPolicy.shouldInitiateProactiveBleConnectForOutbox(
                hasPendingOutboxForPeer = true,
                isBleReadyForPeer = true,
                isClientConnecting = false,
                isBluetoothEnabled = true,
                hasDiscoveredMacOrAlias = true,
                nowMillis = now,
                lastConnectAttemptMillis = 0L
            )
        )
        assertFalse(
            HybridMessagingPolicy.shouldInitiateProactiveBleConnectForOutbox(
                hasPendingOutboxForPeer = true,
                isBleReadyForPeer = false,
                isClientConnecting = true,
                isBluetoothEnabled = true,
                hasDiscoveredMacOrAlias = true,
                nowMillis = now,
                lastConnectAttemptMillis = 0L
            )
        )
        assertFalse(
            HybridMessagingPolicy.shouldInitiateProactiveBleConnectForOutbox(
                hasPendingOutboxForPeer = true,
                isBleReadyForPeer = false,
                isClientConnecting = false,
                isBluetoothEnabled = true,
                hasDiscoveredMacOrAlias = true,
                nowMillis = now,
                lastConnectAttemptMillis = now - 2_000L
            )
        )
        // Allowed again once cooldown expires
        assertTrue(
            HybridMessagingPolicy.shouldInitiateProactiveBleConnectForOutbox(
                hasPendingOutboxForPeer = true,
                isBleReadyForPeer = false,
                isClientConnecting = false,
                isBluetoothEnabled = true,
                hasDiscoveredMacOrAlias = true,
                nowMillis = now,
                lastConnectAttemptMillis = now - HybridMessagingPolicy.PROACTIVE_BLE_CONNECT_COOLDOWN_MS - 1L
            )
        )
    }

    @Test
    fun outboxInFlightTracker_deduplicatesConcurrentFlushes_andProvidesPerPeerMutexes() {
        val tracker = OutboxInFlightTracker(defaultInFlightTtlMs = 10_000L)
        val t0 = 1_765_200_000_000L

        // Per-peer mutexes are identical for same peer (case-insensitive) and distinct across peers
        assertTrue(tracker.mutexForPeer("dev_peer_A") === tracker.mutexForPeer("DEV_PEER_A"))
        assertFalse(tracker.mutexForPeer("dev_peer_A") === tracker.mutexForPeer("dev_peer_B"))

        // First trigger (e.g., ble_session_ready) acquires ownership; concurrent scheduled_sweep skips
        assertTrue(tracker.tryMarkInFlight("msg_fifo_1", nowMillis = t0))
        assertFalse(tracker.tryMarkInFlight("msg_fifo_1", nowMillis = t0 + 100L))
        assertTrue(tracker.isInFlight("msg_fifo_1", nowMillis = t0 + 100L))

        // Different msgId in same FIFO batch can still be marked
        assertTrue(tracker.tryMarkInFlight("msg_fifo_2", nowMillis = t0 + 120L))

        // Clearing on ACK or fallback releases ownership immediately
        tracker.clearInFlight("msg_fifo_1")
        assertFalse(tracker.isInFlight("msg_fifo_1", nowMillis = t0 + 200L))
        assertTrue(tracker.tryMarkInFlight("msg_fifo_1", nowMillis = t0 + 200L))

        // Expired TTL allows safe retry
        assertTrue(tracker.tryMarkInFlight("msg_fifo_2", nowMillis = t0 + 10_500L))
    }

    @Test
    fun inboundRateLimiterPolicy_neverDropsAcceptedOrE2eeVerifiedOutboxBursts() {
        // Accepted and/or E2EE-verified peers must NEVER be rate-limited during FIFO outbox bursts
        assertFalse(
            HybridMessagingPolicy.shouldApplyInboundRateLimit(
                isControlFrame = false,
                isAcceptedPeer = true,
                hasE2eeSession = true
            )
        )
        assertFalse(
            HybridMessagingPolicy.shouldApplyInboundRateLimit(
                isControlFrame = false,
                isAcceptedPeer = true,
                hasE2eeSession = false
            )
        )
        assertFalse(
            HybridMessagingPolicy.shouldApplyInboundRateLimit(
                isControlFrame = false,
                isAcceptedPeer = false,
                hasE2eeSession = true
            )
        )
        assertFalse(
            HybridMessagingPolicy.shouldApplyInboundRateLimit(
                isControlFrame = true,
                isAcceptedPeer = false,
                hasE2eeSession = false
            )
        )
        // Unknown / unaccepted / unverified non-control frames remain rate-limited
        assertTrue(
            HybridMessagingPolicy.shouldApplyInboundRateLimit(
                isControlFrame = false,
                isAcceptedPeer = false,
                hasE2eeSession = false
            )
        )
    }

    @Test
    fun proactiveBleConnect_backsOffOnStatus133Failures_andResetsOnRotatedMac() {
        val tracker = OutboxInFlightTracker()
        val peerKey = "dev_peer_alpha"
        val oldMac = "AA:BB:CC:DD:EE:01"
        val rotatedMac = "AA:BB:CC:DD:EE:99"
        val t0 = 1_765_300_000_000L

        assertEquals(5_000L, HybridMessagingPolicy.computeProactiveBleConnectCooldownMs(0))
        assertEquals(8_000L, HybridMessagingPolicy.computeProactiveBleConnectCooldownMs(1))
        assertEquals(16_000L, HybridMessagingPolicy.computeProactiveBleConnectCooldownMs(2))
        assertEquals(30_000L, HybridMessagingPolicy.computeProactiveBleConnectCooldownMs(3))

        // Record status 133 failure on oldMac -> 8s backoff
        val f1 = tracker.recordProactiveConnectFailure(peerKey, failedMac = oldMac, nowMillis = t0)
        assertEquals(1, f1)
        assertFalse(
            HybridMessagingPolicy.shouldInitiateProactiveBleConnectForOutbox(
                hasPendingOutboxForPeer = true,
                isBleReadyForPeer = false,
                isClientConnecting = false,
                isBluetoothEnabled = true,
                hasDiscoveredMacOrAlias = true,
                nowMillis = t0 + 6_000L,
                lastConnectAttemptMillis = tracker.lastProactiveConnectMillis(peerKey),
                consecutiveConnectFailures = tracker.consecutiveProactiveConnectFailures(peerKey)
            )
        )
        assertTrue(
            HybridMessagingPolicy.shouldInitiateProactiveBleConnectForOutbox(
                hasPendingOutboxForPeer = true,
                isBleReadyForPeer = false,
                isClientConnecting = false,
                isBluetoothEnabled = true,
                hasDiscoveredMacOrAlias = true,
                nowMillis = t0 + 8_500L,
                lastConnectAttemptMillis = tracker.lastProactiveConnectMillis(peerKey),
                consecutiveConnectFailures = tracker.consecutiveProactiveConnectFailures(peerKey)
            )
        )

        // Second consecutive failure -> 16s backoff
        val f2 = tracker.recordProactiveConnectFailure(peerKey, failedMac = oldMac, nowMillis = t0 + 8_500L)
        assertEquals(2, f2)
        assertFalse(
            HybridMessagingPolicy.shouldInitiateProactiveBleConnectForOutbox(
                hasPendingOutboxForPeer = true,
                isBleReadyForPeer = false,
                isClientConnecting = false,
                isBluetoothEnabled = true,
                hasDiscoveredMacOrAlias = true,
                nowMillis = t0 + 18_500L,
                lastConnectAttemptMillis = tracker.lastProactiveConnectMillis(peerKey),
                consecutiveConnectFailures = tracker.consecutiveProactiveConnectFailures(peerKey)
            )
        )

        // Fresh scan with rotated RPA MAC clears failure backoff immediately
        assertTrue(tracker.onFreshPeerMacObserved(peerKey, rotatedMac))
        assertEquals(0, tracker.consecutiveProactiveConnectFailures(peerKey))
        assertTrue(
            HybridMessagingPolicy.shouldInitiateProactiveBleConnectForOutbox(
                hasPendingOutboxForPeer = true,
                isBleReadyForPeer = false,
                isClientConnecting = false,
                isBluetoothEnabled = true,
                hasDiscoveredMacOrAlias = true,
                nowMillis = t0 + 9_000L,
                lastConnectAttemptMillis = tracker.lastProactiveConnectMillis(peerKey),
                consecutiveConnectFailures = tracker.consecutiveProactiveConnectFailures(peerKey)
            )
        )
    }

    @Test
    fun scannedPeerWithPendingOutbox_triggersGattConnect_andFlushesFifoOnceOnBleSessionReady() =
        runBlocking {
            val tracker = OutboxInFlightTracker(defaultInFlightTtlMs = 10_000L)
            val peerDevId = "dev_a1b2c3d4"
            val derivedInstanceHex = LayoverBlePayloadEncoder.getInstanceIdHex(peerDevId)
            assertEquals(8, derivedInstanceHex.length)

            // Out-of-order storage list with chronological timestamps
            val pendingOutbox = mutableListOf(
                Triple("msg_3", "third", 1_000_300L),
                Triple("msg_1", "first", 1_000_100L),
                Triple("msg_2", "second", 1_000_200L)
            )

            var bleReady = false
            var clientConnecting = false
            var gattConnectAttempts = 0
            val dispatchedFifo = java.util.Collections.synchronizedList(mutableListOf<String>())

            // Step 1: Peer scanned via BLE (by derived instanceIdHex) while bleReady=false -> triggers GATT connect
            val scanMatchesOutboxPeer = derivedInstanceHex.equals(
                LayoverBlePayloadEncoder.getInstanceIdHex(peerDevId),
                ignoreCase = true
            )
            assertTrue(scanMatchesOutboxPeer)

            val tScan = 1_765_400_000_000L
            if (HybridMessagingPolicy.shouldInitiateProactiveBleConnectForOutbox(
                    hasPendingOutboxForPeer = pendingOutbox.isNotEmpty(),
                    isBleReadyForPeer = bleReady,
                    isClientConnecting = clientConnecting,
                    isBluetoothEnabled = true,
                    hasDiscoveredMacOrAlias = true,
                    nowMillis = tScan,
                    lastConnectAttemptMillis = tracker.lastProactiveConnectMillis(peerDevId),
                    consecutiveConnectFailures = tracker.consecutiveProactiveConnectFailures(peerDevId)
                )
            ) {
                tracker.recordProactiveConnectAttempt(peerDevId, tScan)
                clientConnecting = true
                gattConnectAttempts++
            }
            assertEquals(1, gattConnectAttempts)

            // Concurrent scheduled_sweep while clientConnecting=true must NOT trigger duplicate connectGatt
            assertFalse(
                HybridMessagingPolicy.shouldInitiateProactiveBleConnectForOutbox(
                    hasPendingOutboxForPeer = pendingOutbox.isNotEmpty(),
                    isBleReadyForPeer = bleReady,
                    isClientConnecting = clientConnecting,
                    isBluetoothEnabled = true,
                    hasDiscoveredMacOrAlias = true,
                    nowMillis = tScan + 1_000L,
                    lastConnectAttemptMillis = tracker.lastProactiveConnectMillis(peerDevId),
                    consecutiveConnectFailures = tracker.consecutiveProactiveConnectFailures(peerDevId)
                )
            )

            // Step 2: GATT + E2EE handshake completes -> ble_session_ready + concurrent scheduled_sweep race
            clientConnecting = false
            bleReady = true
            tracker.clearProactiveConnectCooldown(peerDevId)
            assertFalse(clientConnecting)

            suspend fun runPerPeerFifoFlush(nowMs: Long) {
                tracker.mutexForPeer(peerDevId).withLock {
                    if (!bleReady) return@withLock
                    for ((msgId, _, _) in pendingOutbox.sortedBy { it.third }) {
                        if (tracker.tryMarkInFlight(msgId, nowMillis = nowMs)) {
                            dispatchedFifo.add(msgId)
                        }
                    }
                }
            }

            val tReady = tScan + 1_500L
            val j1 = async { runPerPeerFifoFlush(tReady) }
            val j2 = async { runPerPeerFifoFlush(tReady + 20L) }
            val j3 = async { runPerPeerFifoFlush(tReady + 40L) }
            j1.await()
            j2.await()
            j3.await()

            // Every cached message sent exactly once, strictly in chronological FIFO order
            assertEquals(listOf("msg_1", "msg_2", "msg_3"), dispatchedFifo)
        }
}
