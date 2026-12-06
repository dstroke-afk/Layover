package com.intj.layover

import com.intj.layover.ble.BleProximityTransport
import com.intj.layover.ble.GattOutboundRoute
import com.intj.layover.ble.GattOutboundRoutePlan
import com.intj.layover.ble.GattReadinessSnapshot
import com.intj.layover.ble.GattRoutePreference
import com.intj.layover.ble.GattSessionManager
import com.intj.layover.ble.LayoverBlePayloadEncoder
import com.intj.layover.ble.PeerAliasRegistry
import com.intj.layover.crypto.EncryptedPayload
import com.intj.layover.model.ChatMessage
import com.intj.layover.navigation.resolveChatMessagesForPeer
import com.intj.layover.p2p.RfcommConnectionState
import com.intj.layover.p2p.WireFrame
import com.intj.layover.p2p.WireFrameCodec
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class BidirectionalGattRoutingAndAliasResolutionTest {

    @Before
    fun setUp() {
        PeerAliasRegistry.clear()
    }

    @After
    fun tearDown() {
        PeerAliasRegistry.clear()
    }

    @Test
    fun selectOutboundRoutePlan_dualReadyEnablesBidirectionalFallbackInBothDirections() {
        val dualReady = GattReadinessSnapshot(
            hasActiveClient = true,
            clientConnected = true,
            clientServicesDiscovered = true,
            clientRxAvailable = true,
            clientDescriptorWriteInFlight = false,
            clientNotificationsReady = true,
            hasActiveServer = true,
            serverHasSubscribedClient = true,
            connectionState = RfcommConnectionState.CONNECTED
        )

        val clientPrimary = GattSessionManager.selectOutboundRoutePlan(dualReady, preferServer = false)
        assertEquals(GattOutboundRoute.CLIENT_WRITE, clientPrimary.primary)
        assertEquals(GattOutboundRoute.SERVER_NOTIFY, clientPrimary.fallback)

        val serverPrimary = GattSessionManager.selectOutboundRoutePlan(dualReady, preferServer = true)
        assertEquals(GattOutboundRoute.SERVER_NOTIFY, serverPrimary.primary)
        assertEquals(GattOutboundRoute.CLIENT_WRITE, serverPrimary.fallback)
    }

    @Test
    fun selectOutboundRoutePlan_unconnectedStalledClientFallsBackToSubscribedServer() {
        val stalledClientWithLiveServer = GattReadinessSnapshot(
            hasActiveClient = true,
            clientConnected = false,
            clientServicesDiscovered = false,
            clientRxAvailable = false,
            clientDescriptorWriteInFlight = false,
            clientNotificationsReady = false,
            hasActiveServer = true,
            serverHasSubscribedClient = true,
            connectionState = RfcommConnectionState.CONNECTED
        )

        val plan = GattSessionManager.selectOutboundRoutePlan(stalledClientWithLiveServer)
        assertEquals(GattOutboundRoute.SERVER_NOTIFY, plan.primary)
        assertEquals(GattOutboundRoute.NONE, plan.fallback)
        assertTrue(GattSessionManager.canFlushOutboundQueue(stalledClientWithLiveServer))
    }

    @Test
    fun selectServerNotificationTargets_prioritizesMatchingAliasesAndNewestSubscriptions() {
        val subscribed = listOf(
            "48:D1:70:49:DE:E9",
            "59:23:E1:77:B8:7C",
            "6C:91:AA:12:34:56",
            "59:23:e1:77:b8:7c"
        )

        val prioritized = GattSessionManager.selectServerNotificationTargets(
            subscribedAddresses = subscribed,
            preferredAliases = setOf("dev_b08e8828", "48:d1:70:49:de:e9")
        )

        // Matching alias placed first, remaining clients ordered newest-first and deduplicated case-insensitively
        assertEquals(
            listOf("48:D1:70:49:DE:E9", "59:23:e1:77:b8:7c", "6C:91:AA:12:34:56"),
            prioritized
        )
    }

    @Test
    fun peerAliasRegistry_resolvesDevIdInstanceIdAndRotatedRpaMacsWithoutCrossPeerPollution() {
        val devIdA = "dev_b08e8828"
        val derivedInstanceA = LayoverBlePayloadEncoder.getInstanceIdHex(devIdA)
        val oldMacA = "48:D1:70:49:DE:E9"
        val rotatedMacA = "6C:91:AA:12:34:56"

        // Initial BLE scan links instanceId + old RPA MAC + display name
        PeerAliasRegistry.linkAliases(listOf(derivedInstanceA, oldMacA, "Alex"))
        // GATT frame arrives with devIdA + oldMacA
        PeerAliasRegistry.linkAliases(listOf(devIdA, oldMacA))
        // Subsequent BLE scan observes RPA MAC rotation on the same instanceId
        PeerAliasRegistry.linkAliases(listOf(derivedInstanceA, oldMacA, rotatedMacA, "Alex"))

        // Second distinct peer happens to share display name "Alex"
        val devIdB = "dev_99aa1122"
        val macB = "AA:BB:CC:DD:EE:FF"
        PeerAliasRegistry.linkAliases(listOf(devIdB, macB, "Alex"))

        assertTrue(PeerAliasRegistry.areSamePeer(devIdA, derivedInstanceA))
        assertTrue(PeerAliasRegistry.areSamePeer(devIdA, oldMacA))
        assertTrue(PeerAliasRegistry.areSamePeer(devIdA, rotatedMacA))
        assertTrue(PeerAliasRegistry.areSamePeer(oldMacA, rotatedMacA))

        val resolvedMacsA = PeerAliasRegistry.resolveMacAddresses(devIdA)
        assertTrue(resolvedMacsA.any { it.equals(oldMacA, ignoreCase = true) })
        assertTrue(resolvedMacsA.any { it.equals(rotatedMacA, ignoreCase = true) })
        assertFalse(resolvedMacsA.any { it.equals(macB, ignoreCase = true) })

        // Distinct dev_xxx peers MUST remain isolated even if they share a display name
        assertFalse(PeerAliasRegistry.areSamePeer(devIdA, devIdB))
    }

    @Test
    fun resolveChatMessagesForPeer_mergesOutgoingAndIncomingMessagesAcrossRotatedAliasesAndCasing() {
        val baseTs = 1_764_317_100_000L
        val outgoing = ChatMessage(
            id = "msg_1",
            senderId = "user",
            text = "Hey from Phone A",
            isOutgoing = true,
            timestampMillis = baseTs
        )
        val incomingFromDevId = ChatMessage(
            id = "msg_2",
            senderId = "dev_b08e8828",
            text = "Reply from Phone B",
            isOutgoing = false,
            timestampMillis = baseTs + 10_000L
        )
        val incomingFromRotatedMac = ChatMessage(
            id = "msg_3",
            senderId = "6C:91:AA:12:34:56",
            text = "Second reply after RPA rotation",
            isOutgoing = false,
            timestampMillis = baseTs + 20_000L
        )

        val chatMap = mapOf(
            "7375b46b" to listOf(outgoing),
            "dev_b08e8828" to listOf(incomingFromDevId, outgoing),
            "6C:91:AA:12:34:56" to listOf(incomingFromRotatedMac)
        )

        val merged = resolveChatMessagesForPeer(
            chatMessages = chatMap,
            candidateAliases = setOf("7375B46B", "dev_b08e8828", "6c:91:aa:12:34:56")
        )

        assertEquals(3, merged.size)
        assertEquals(listOf("msg_1", "msg_2", "msg_3"), merged.map { it.id })
    }

    @Test
    fun shouldPreferServerRoute_prefersClientWriteWhenRecentInboundArrivedOnClientLink() {
        val dualReady = GattReadinessSnapshot(
            hasActiveClient = true,
            clientConnected = true,
            clientServicesDiscovered = true,
            clientRxAvailable = true,
            clientDescriptorWriteInFlight = false,
            clientNotificationsReady = true,
            hasActiveServer = true,
            serverHasSubscribedClient = true,
            connectionState = RfcommConnectionState.CONNECTED
        )

        // Earlier server inbound (t=1000), then PHOTO_PREVIEW arrived via GATT client notify (t=5000).
        // Reply (PHOTO_DOWNLOAD_REQUEST) MUST prefer ATT-acknowledged CLIENT_WRITE, not stale SERVER_NOTIFY.
        val preferServerAfterClientInbound = GattSessionManager.shouldPreferServerRoute(
            snapshot = dualReady,
            targetAliases = setOf("AA:BB:CC:DD:EE:FF"),
            lastServerInboundMac = "AA:BB:CC:DD:EE:FF",
            lastServerInboundMs = 1_000L,
            lastClientOutboundSuccessMs = 0L,
            lastClientInboundMs = 5_000L
        )
        assertFalse(preferServerAfterClientInbound)

        // When newer inbound traffic arrived on the GATT server link for that peer, prefer server.
        val preferServerAfterNewerServerInbound = GattSessionManager.shouldPreferServerRoute(
            snapshot = dualReady,
            targetAliases = setOf("AA:BB:CC:DD:EE:FF"),
            lastServerInboundMac = "AA:BB:CC:DD:EE:FF",
            lastServerInboundMs = 8_000L,
            lastClientOutboundSuccessMs = 2_000L,
            lastClientInboundMs = 5_000L
        )
        assertTrue(preferServerAfterNewerServerInbound)
    }

    @Test
    fun reassembleIncomingChunk_selfHealsOrphanedPartialBufferWhenNewWireFrameHeaderArrives() {
        val buffer = mutableListOf<Byte>()

        // Simulate a truncated multi-chunk PHOTO_PREVIEW (declared length 4000 bytes, only 64 bytes arrived)
        val previewPrefix = "PHOTO_PREVIEW|ph_prev|dev_a|iv123|cipher_truncated_chunk_payload".toByteArray(Charsets.UTF_8)
        val truncatedPacket = java.nio.ByteBuffer.allocate(4 + previewPrefix.size)
            .putInt(4_000)
            .put(previewPrefix)
            .array()

        val (firstFrames, firstReset) = GattSessionManager.reassembleIncomingChunk(
            buffer = buffer,
            data = truncatedPacket,
            lastAppendMs = 0L,
            nowMs = 10_000L
        )
        assertTrue(firstFrames.isEmpty())
        assertEquals(null, firstReset)
        assertTrue(buffer.isNotEmpty())

        // Subsequent PHOTO_DOWNLOAD_REQUEST arrives 200ms later on the same link
        val downloadReq = "PHOTO_DOWNLOAD_REQUEST|ph_25053aa06c|dev_recv"
        val reqBytes = downloadReq.toByteArray(Charsets.UTF_8)
        val reqPacket = java.nio.ByteBuffer.allocate(4 + reqBytes.size)
            .putInt(reqBytes.size)
            .put(reqBytes)
            .array()

        assertTrue(GattSessionManager.startsWithValidWireFrameHeader(reqPacket))

        val (secondFrames, secondReset) = GattSessionManager.reassembleIncomingChunk(
            buffer = buffer,
            data = reqPacket,
            lastAppendMs = 10_000L,
            nowMs = 10_200L
        )
        assertTrue("Expected orphaned partial buffer reset", secondReset?.startsWith("orphaned_partial_buffer_") == true)
        assertEquals(listOf(downloadReq), secondFrames)
        assertTrue(buffer.isEmpty())
    }

    @Test
    fun reassembleIncomingChunk_preservesNormalMultiChunkFramesAndClearsStaleBufferAfterTimeout() {
        val buffer = mutableListOf<Byte>()
        val fullFrame = "PHOTO_PREVIEW|ph_ok|dev_a|abcd1234|${"X".repeat(300)}"
        val payload = fullFrame.toByteArray(Charsets.UTF_8)
        val packet = java.nio.ByteBuffer.allocate(4 + payload.size)
            .putInt(payload.size)
            .put(payload)
            .array()

        val chunk1 = packet.copyOfRange(0, 120)
        val chunk2 = packet.copyOfRange(120, packet.size)

        val (frames1, reset1) = GattSessionManager.reassembleIncomingChunk(
            buffer = buffer,
            data = chunk1,
            lastAppendMs = 0L,
            nowMs = 1_000L
        )
        assertTrue(frames1.isEmpty())
        assertEquals(null, reset1)

        val (frames2, reset2) = GattSessionManager.reassembleIncomingChunk(
            buffer = buffer,
            data = chunk2,
            lastAppendMs = 1_000L,
            nowMs = 1_060L
        )
        assertEquals(null, reset2)
        assertEquals(listOf(fullFrame), frames2)
        assertTrue(buffer.isEmpty())

        // Now leave garbage partial bytes and let STALE_INCOMING_BUFFER_MS expire
        buffer.addAll(byteArrayOf(0, 0, 1, 0, 10, 20, 30).toList())
        val doneFrame = "PHOTO_TRANSFER_DONE|ph_ok|dev_b|1"
        val donePayload = doneFrame.toByteArray(Charsets.UTF_8)
        val donePacket = java.nio.ByteBuffer.allocate(4 + donePayload.size)
            .putInt(donePayload.size)
            .put(donePayload)
            .array()

        val (framesAfterStale, staleReset) = GattSessionManager.reassembleIncomingChunk(
            buffer = buffer,
            data = donePacket,
            lastAppendMs = 2_000L,
            nowMs = 2_000L + GattSessionManager.STALE_INCOMING_BUFFER_MS + 500L
        )
        assertTrue("Expected stale partial buffer reset", staleReset?.startsWith("stale_partial_buffer_") == true)
        assertEquals(listOf(doneFrame), framesAfterStale)
        assertTrue(buffer.isEmpty())
    }

    @Test
    fun selectServerNotificationTargets_excludesStaleDisconnectedAliasMacAndPrioritizesMostRecentLiveInbound() {
        val staleAliasMac = "48:D1:70:49:DE:E9"
        val liveAliasMacOld = "59:23:E1:77:B8:7C"
        val liveAliasMacRecent = "6C:91:AA:12:34:56"
        val otherLiveMac = "AA:BB:CC:DD:EE:FF"

        val targets = GattSessionManager.selectServerNotificationTargets(
            subscribedAddresses = listOf(staleAliasMac, liveAliasMacRecent, liveAliasMacOld, otherLiveMac),
            preferredAliases = setOf(staleAliasMac, liveAliasMacOld, liveAliasMacRecent),
            connectedAddresses = setOf(liveAliasMacOld, liveAliasMacRecent, otherLiveMac),
            mostRecentInboundAddress = liveAliasMacRecent
        )

        // Stale disconnected MAC must be excluded; most-recent live inbound MAC comes first.
        assertEquals(
            listOf(liveAliasMacRecent, liveAliasMacOld, otherLiveMac),
            targets
        )
    }

    @Test
    fun resolveServerClientMtu_defaultsToDefaultAttMtuWhenServerMtuUnknown() {
        assertEquals(GattSessionManager.DEFAULT_ATT_MTU, GattSessionManager.resolveServerClientMtu(null))
        assertEquals(GattSessionManager.DEFAULT_ATT_MTU, GattSessionManager.resolveServerClientMtu(0))
        assertEquals(GattSessionManager.DEFAULT_ATT_MTU, GattSessionManager.resolveServerClientMtu(18))
        assertEquals(247, GattSessionManager.resolveServerClientMtu(247))
        assertEquals(512, GattSessionManager.resolveServerClientMtu(512))
    }

    @Test
    fun enqueueOutboundFrame_deduplicatesRetriedPhotoPreviewAndWifiApReadyPerTransferId() {
        val queue = java.util.concurrent.ConcurrentLinkedDeque<String>()
        GattSessionManager.enqueueOutboundFrame(queue, "PHOTO_PREVIEW|ph_1|dev_a|iv1|cipher1")
        GattSessionManager.enqueueOutboundFrame(queue, "PHOTO_PREVIEW|ph_2|dev_a|iv2|cipher2")
        GattSessionManager.enqueueOutboundFrame(queue, "PHOTO_PREVIEW|ph_1|dev_a|iv1_retry|cipher1_retry")
        GattSessionManager.enqueueOutboundFrame(queue, "WIFI_AP_READY|ph_1|dev_a|ssid1|pass1|5000|192.168.43.1|0")
        GattSessionManager.enqueueOutboundFrame(queue, "WIFI_AP_READY|ph_1|dev_a|ssid2|pass2|5001|192.168.43.1|0")

        assertEquals(
            listOf(
                "PHOTO_PREVIEW|ph_2|dev_a|iv2|cipher2",
                "PHOTO_PREVIEW|ph_1|dev_a|iv1_retry|cipher1_retry",
                "WIFI_AP_READY|ph_1|dev_a|ssid2|pass2|5001|192.168.43.1|0"
            ),
            queue.toList()
        )
    }

    @Test
    fun enqueueOutboundFrame_deduplicatesRetriedChatEncryptedByMsgIdWithoutDroppingDistinctMessages() {
        val queue = java.util.concurrent.ConcurrentLinkedDeque<String>()
        GattSessionManager.enqueueOutboundFrame(queue, "CHAT_ENCRYPTED|msg_100|dev_a|1000|iv1|cipher1")
        GattSessionManager.enqueueOutboundFrame(queue, "CHAT_ENCRYPTED|msg_101|dev_a|1001|iv2|cipher2")
        GattSessionManager.enqueueOutboundFrame(queue, "CHAT_ENCRYPTED|msg_100|dev_a|1005|iv3|cipher1_retry")

        assertEquals(
            listOf(
                "CHAT_ENCRYPTED|msg_101|dev_a|1001|iv2|cipher2",
                "CHAT_ENCRYPTED|msg_100|dev_a|1005|iv3|cipher1_retry"
            ),
            queue.toList()
        )
    }

    @Test
    fun identifyStaleSubscribedAddresses_prunesDisconnectedPostHotspotMacsWhileHonoringRecentInboundGrace() {
        val stalePreHotspotMac = "48:D1:70:49:DE:E9"
        val liveRotatedMac = "6C:91:AA:12:34:56"

        // Case 1: Live connected set contains only the rotated MAC; stale pre-hotspot MAC must be pruned
        val staleWithLivePeer = GattSessionManager.identifyStaleSubscribedAddresses(
            subscribedAddresses = listOf(stalePreHotspotMac, liveRotatedMac),
            liveConnectedAddresses = setOf(liveRotatedMac),
            lastServerInboundMac = liveRotatedMac,
            lastServerInboundMs = 10_000L,
            nowMs = 18_000L
        )
        assertEquals(setOf(stalePreHotspotMac), staleWithLivePeer)

        // Case 2: Empty connected list right after inbound write (< 5s grace) preserves active inbound MAC
        val withinGrace = GattSessionManager.identifyStaleSubscribedAddresses(
            subscribedAddresses = listOf(liveRotatedMac, stalePreHotspotMac),
            liveConnectedAddresses = emptySet(),
            lastServerInboundMac = liveRotatedMac,
            lastServerInboundMs = 10_000L,
            nowMs = 12_000L
        )
        assertEquals(setOf(stalePreHotspotMac), withinGrace)

        // Case 3: Empty connected list after grace expires prunes all ghost subscribers
        val afterGrace = GattSessionManager.identifyStaleSubscribedAddresses(
            subscribedAddresses = listOf(liveRotatedMac),
            liveConnectedAddresses = emptySet(),
            lastServerInboundMac = liveRotatedMac,
            lastServerInboundMs = 10_000L,
            nowMs = 20_000L
        )
        assertEquals(setOf(liveRotatedMac), afterGrace)
    }

    @Test
    fun hasLiveRouteForPeer_rejectsStaleSubscribedServerMacAndDetectsRotatedPeerAliases() {
        val serverOnlySnapshot = GattReadinessSnapshot(
            hasActiveClient = false,
            clientConnected = false,
            clientServicesDiscovered = false,
            clientRxAvailable = false,
            clientDescriptorWriteInFlight = false,
            clientNotificationsReady = false,
            hasActiveServer = true,
            serverHasSubscribedClient = true,
            connectionState = RfcommConnectionState.CONNECTED
        )

        val oldMac = "48:D1:70:49:DE:E9"
        val rotatedMac = "6C:91:AA:12:34:56"

        // Stale pre-hotspot subscriber (not in authoritative live connected set) MUST NOT count as live route
        assertFalse(
            GattSessionManager.hasLiveRouteForPeer(
                snapshot = serverOnlySnapshot,
                activeClientMac = null,
                subscribedServerAddresses = listOf(oldMac),
                candidateAliasesOrMacs = setOf("dev_android13", oldMac),
                liveServerConnectedAddresses = emptySet(),
                hasAuthoritativeServerConnectedList = true,
                lastServerInboundMac = oldMac,
                lastServerInboundMs = 1_000L,
                nowMs = 20_000L
            )
        )

        // Unlinked rotated MAC subscribed on server does NOT match old peer aliases until linked/connected
        assertFalse(
            GattSessionManager.hasLiveRouteForPeer(
                snapshot = serverOnlySnapshot,
                activeClientMac = null,
                subscribedServerAddresses = listOf(rotatedMac),
                candidateAliasesOrMacs = setOf("dev_android13", oldMac),
                liveServerConnectedAddresses = setOf(rotatedMac),
                hasAuthoritativeServerConnectedList = true,
                lastServerInboundMac = rotatedMac,
                lastServerInboundMs = 19_000L,
                nowMs = 20_000L
            )
        )

        // Once rotated MAC is linked into aliases (or active GATT client is ready), route is live for peer
        assertTrue(
            GattSessionManager.hasLiveRouteForPeer(
                snapshot = serverOnlySnapshot,
                activeClientMac = null,
                subscribedServerAddresses = listOf(rotatedMac),
                candidateAliasesOrMacs = setOf("dev_android13", oldMac, rotatedMac),
                liveServerConnectedAddresses = setOf(rotatedMac),
                hasAuthoritativeServerConnectedList = true,
                lastServerInboundMac = rotatedMac,
                lastServerInboundMs = 19_000L,
                nowMs = 20_000L
            )
        )
    }

    @Test
    fun selectChatRoutePreference_prefersClientWriteAndEscalatesToBothWhenUnmatchedOrFinalRetry() {
        assertEquals(
            GattRoutePreference.PREFER_CLIENT,
            GattSessionManager.selectChatRoutePreference(attempt = 1, hasReadyClientRoute = false, readyForPeer = true)
        )
        assertEquals(
            GattRoutePreference.BOTH_IF_AVAILABLE,
            GattSessionManager.selectChatRoutePreference(attempt = 1, hasReadyClientRoute = false, readyForPeer = false)
        )
        assertEquals(
            GattRoutePreference.PREFER_CLIENT,
            GattSessionManager.selectChatRoutePreference(attempt = 2, hasReadyClientRoute = true, readyForPeer = true)
        )
        assertEquals(
            GattRoutePreference.BOTH_IF_AVAILABLE,
            GattSessionManager.selectChatRoutePreference(attempt = 2, hasReadyClientRoute = false, readyForPeer = true)
        )
        assertEquals(
            GattRoutePreference.BOTH_IF_AVAILABLE,
            GattSessionManager.selectChatRoutePreference(attempt = 3, hasReadyClientRoute = true, readyForPeer = true)
        )
    }

    @Test
    fun outgoingChatDelivery_fallsBackToClientWriteAndReencryptsWhenServerNotifyLacksDeliveryAck() = runBlocking {
        // Reproduces Android 16 -> Android 13 post-hotspot bug:
        // Attempt 1 routes via primary=SERVER_NOTIFY, fallback=NONE and succeeds locally,
        // but remote peer never receives CHAT_ENCRYPTED or returns MESSAGE_DELIVERED.
        val acked = AtomicBoolean(false)
        val clientUpgraded = AtomicBoolean(false)
        val refreshCount = AtomicInteger(0)
        val encryptCount = AtomicInteger(0)
        val proactiveConnectCount = AtomicInteger(0)
        val sentAttempts = mutableListOf<Pair<String, GattRoutePreference>>()

        val delivered = BleProximityTransport.deliverOutgoingChatMessageWithFallback(
            msgId = "msg_post_hotspot_1",
            peerId = "dev_android13",
            text = "Hello after photo transfer!",
            localPeerIdProvider = { "dev_android16" },
            isPeerBlocked = { false },
            isAcknowledged = { acked.get() },
            awaitAckOrTimeout = { timeoutMs ->
                delay(timeoutMs)
                acked.get()
            },
            inspectRouteState = {
                if (!clientUpgraded.get()) {
                    Triple(
                        GattOutboundRoutePlan(primary = GattOutboundRoute.SERVER_NOTIFY, fallback = GattOutboundRoute.NONE),
                        false,
                        true
                    )
                } else {
                    Triple(
                        GattOutboundRoutePlan(primary = GattOutboundRoute.CLIENT_WRITE, fallback = GattOutboundRoute.SERVER_NOTIFY),
                        true,
                        true
                    )
                }
            },
            proactivelyEnsureClientLink = { proactiveConnectCount.incrementAndGet() },
            refreshPeerChannelForRetry = { preferFreshClient ->
                assertFalse("Server-only attempt 1 should request client upgrade, not force-close active client", preferFreshClient)
                refreshCount.incrementAndGet()
                clientUpgraded.set(true)
                true
            },
            encryptTextForPeer = {
                val n = encryptCount.incrementAndGet()
                EncryptedPayload(
                    iv = ByteArray(12) { n.toByte() },
                    ciphertext = ByteArray(24) { (n * 11).toByte() }
                )
            },
            sendFrameWithRoute = { wireFrame, pref ->
                sentAttempts.add(wireFrame to pref)
                // Attempt 1 via SERVER_NOTIFY returns true locally, but peer never ACKs.
                // Attempt 2 via upgraded CLIENT_WRITE reaches peer -> peer sends MESSAGE_DELIVERED!
                if (sentAttempts.size == 2 && clientUpgraded.get()) {
                    acked.set(true)
                }
                true
            },
            maxAttempts = 3,
            initialAckTimeoutMs = 25L,
            retryAckTimeoutMs = 25L,
            nowMillisProvider = { 1_764_317_200_000L },
            logInfo = {},
            logError = { _, _ -> }
        )

        assertTrue("Expected chat message to be acknowledged after CLIENT_WRITE fallback", delivered)
        assertEquals(1, refreshCount.get())
        assertEquals(2, encryptCount.get())
        assertEquals(2, sentAttempts.size)
        assertEquals(0, proactiveConnectCount.get())
        assertEquals(GattRoutePreference.PREFER_CLIENT, sentAttempts[0].second)
        assertEquals(GattRoutePreference.PREFER_CLIENT, sentAttempts[1].second)

        val firstDecoded = WireFrameCodec.decodeFrame(sentAttempts[0].first) as WireFrame.ChatEncrypted
        val secondDecoded = WireFrameCodec.decodeFrame(sentAttempts[1].first) as WireFrame.ChatEncrypted
        assertEquals("msg_post_hotspot_1", firstDecoded.msgId)
        assertEquals("msg_post_hotspot_1", secondDecoded.msgId)
        // Each retry must re-encrypt so a refreshed E2EE key after reconnect is used
        assertFalse(firstDecoded.ciphertextBase64 == secondDecoded.ciphertextBase64)
    }

    @Test
    fun outgoingChatDelivery_proactivelyConnectsClientWhenNoLiveSessionMatchesPeerAliasesAfterMacRotation() = runBlocking {
        val acked = AtomicBoolean(false)
        val clientUpgraded = AtomicBoolean(false)
        val proactiveConnectCount = AtomicInteger(0)
        val refreshCount = AtomicInteger(0)
        val sentPrefs = mutableListOf<GattRoutePreference>()

        val delivered = BleProximityTransport.deliverOutgoingChatMessageWithFallback(
            msgId = "msg_mac_rotated_2",
            peerId = "dev_android13",
            text = "Still there after MAC rotation?",
            localPeerIdProvider = { "dev_android16" },
            isPeerBlocked = { false },
            isAcknowledged = { acked.get() },
            awaitAckOrTimeout = { timeoutMs ->
                delay(timeoutMs)
                acked.get()
            },
            inspectRouteState = {
                if (!clientUpgraded.get()) {
                    Triple(
                        GattOutboundRoutePlan(primary = GattOutboundRoute.SERVER_NOTIFY, fallback = GattOutboundRoute.NONE),
                        false,
                        false // No live/subscribed session matches peer's known aliases/MACs!
                    )
                } else {
                    Triple(
                        GattOutboundRoutePlan(primary = GattOutboundRoute.CLIENT_WRITE, fallback = GattOutboundRoute.NONE),
                        true,
                        true
                    )
                }
            },
            proactivelyEnsureClientLink = { proactiveConnectCount.incrementAndGet() },
            refreshPeerChannelForRetry = {
                refreshCount.incrementAndGet()
                clientUpgraded.set(true)
                true
            },
            encryptTextForPeer = {
                EncryptedPayload(iv = ByteArray(12) { 3 }, ciphertext = ByteArray(16) { 9 })
            },
            sendFrameWithRoute = { _, pref ->
                sentPrefs.add(pref)
                if (clientUpgraded.get()) {
                    acked.set(true)
                }
                true
            },
            maxAttempts = 3,
            initialAckTimeoutMs = 20L,
            retryAckTimeoutMs = 20L,
            logInfo = {},
            logError = { _, _ -> }
        )

        assertTrue(delivered)
        assertEquals(1, proactiveConnectCount.get())
        assertEquals(1, refreshCount.get())
        assertEquals(listOf(GattRoutePreference.BOTH_IF_AVAILABLE, GattRoutePreference.PREFER_CLIENT), sentPrefs)
    }

    @Test
    fun outgoingChatDelivery_completesImmediatelyOnFirstAttemptWhenDeliveredAckArrives() = runBlocking {
        val acked = AtomicBoolean(false)
        val refreshCount = AtomicInteger(0)
        val sendCount = AtomicInteger(0)

        val delivered = BleProximityTransport.deliverOutgoingChatMessageWithFallback(
            msgId = "msg_happy_path_3",
            peerId = "dev_android13",
            text = "Instant delivery",
            localPeerIdProvider = { "dev_android16" },
            isPeerBlocked = { false },
            isAcknowledged = { acked.get() },
            awaitAckOrTimeout = { acked.get() },
            inspectRouteState = {
                Triple(
                    GattOutboundRoutePlan(primary = GattOutboundRoute.SERVER_NOTIFY, fallback = GattOutboundRoute.NONE),
                    false,
                    true
                )
            },
            proactivelyEnsureClientLink = { throw AssertionError("Should not proactively reconnect when readyForPeer=true and ACK arrives") },
            refreshPeerChannelForRetry = {
                refreshCount.incrementAndGet()
                true
            },
            encryptTextForPeer = {
                EncryptedPayload(iv = ByteArray(12) { 5 }, ciphertext = ByteArray(16) { 6 })
            },
            sendFrameWithRoute = { _, _ ->
                sendCount.incrementAndGet()
                acked.set(true)
                true
            },
            maxAttempts = 3,
            initialAckTimeoutMs = 20L,
            retryAckTimeoutMs = 20L,
            logInfo = {},
            logError = { _, _ -> }
        )

        assertTrue(delivered)
        assertEquals(1, sendCount.get())
        assertEquals(0, refreshCount.get())
    }

    @Test
    fun outgoingChatDelivery_stopsCleanlyAfterMaxAttemptsAndRespectsBlocking() = runBlocking {
        val refreshCount = AtomicInteger(0)
        val sendCount = AtomicInteger(0)
        val sentPrefs = mutableListOf<GattRoutePreference>()

        val unreachableResult = BleProximityTransport.deliverOutgoingChatMessageWithFallback(
            msgId = "msg_unacked_4",
            peerId = "dev_android13",
            text = "Peer walked away",
            localPeerIdProvider = { "dev_android16" },
            isPeerBlocked = { false },
            isAcknowledged = { false },
            awaitAckOrTimeout = { timeoutMs ->
                delay(timeoutMs)
                false
            },
            inspectRouteState = {
                Triple(
                    GattOutboundRoutePlan(primary = GattOutboundRoute.SERVER_NOTIFY, fallback = GattOutboundRoute.NONE),
                    false,
                    true
                )
            },
            proactivelyEnsureClientLink = {},
            refreshPeerChannelForRetry = {
                refreshCount.incrementAndGet()
                false
            },
            encryptTextForPeer = {
                EncryptedPayload(iv = ByteArray(12) { 1 }, ciphertext = ByteArray(16) { 2 })
            },
            sendFrameWithRoute = { _, pref ->
                sendCount.incrementAndGet()
                sentPrefs.add(pref)
                true
            },
            maxAttempts = 3,
            initialAckTimeoutMs = 15L,
            retryAckTimeoutMs = 15L,
            logInfo = {},
            logError = { _, _ -> }
        )

        assertFalse(unreachableResult)
        assertEquals(3, sendCount.get())
        assertEquals(2, refreshCount.get())
        // Attempt 1 PREFER_CLIENT, Attempt 2 & 3 escalate to BOTH_IF_AVAILABLE when CLIENT_WRITE never came up
        assertEquals(
            listOf(
                GattRoutePreference.PREFER_CLIENT,
                GattRoutePreference.BOTH_IF_AVAILABLE,
                GattRoutePreference.BOTH_IF_AVAILABLE
            ),
            sentPrefs
        )

        // Blocked peer aborts immediately before sending
        val blockedSendCount = AtomicInteger(0)
        val blockedResult = BleProximityTransport.deliverOutgoingChatMessageWithFallback(
            msgId = "msg_blocked_5",
            peerId = "dev_android13",
            text = "Should not send",
            localPeerIdProvider = { "dev_android16" },
            isPeerBlocked = { true },
            isAcknowledged = { false },
            awaitAckOrTimeout = { false },
            inspectRouteState = {
                Triple(
                    GattOutboundRoutePlan(primary = GattOutboundRoute.CLIENT_WRITE, fallback = GattOutboundRoute.NONE),
                    true,
                    true
                )
            },
            proactivelyEnsureClientLink = {},
            refreshPeerChannelForRetry = { false },
            encryptTextForPeer = {
                EncryptedPayload(iv = ByteArray(12) { 1 }, ciphertext = ByteArray(16) { 2 })
            },
            sendFrameWithRoute = { _, _ ->
                blockedSendCount.incrementAndGet()
                true
            },
            logInfo = {},
            logError = { _, _ -> }
        )
        assertFalse(blockedResult)
        assertEquals(0, blockedSendCount.get())
    }
}
