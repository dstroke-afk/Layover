package com.intj.layover

import com.intj.layover.ble.AcceptedConnectionRequestUi
import com.intj.layover.ble.BleProximityTransport
import com.intj.layover.ble.ConnectionRequestPolicy
import com.intj.layover.ble.GattOutboundRoute
import com.intj.layover.ble.GattOutboundRoutePlan
import com.intj.layover.ble.GattRoutePreference
import com.intj.layover.ble.GattSessionManager
import com.intj.layover.ble.IncomingConnectionRequestUi
import com.intj.layover.ble.OutgoingConnectionDeclineTracker
import com.intj.layover.ble.PeerAliasRegistry
import com.intj.layover.ble.RequesterPillVisual
import com.intj.layover.model.ConnectionStatus
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedDeque

class ConnectionRequestAndDialogFlowTest {

    @Before
    fun setUp() {
        PeerAliasRegistry.clear()
    }

    @After
    fun tearDown() {
        PeerAliasRegistry.clear()
    }

    @Test
    fun outboundQueue_prioritizesConnectionRequestAndAcceptAheadOfProfileSyncAndAfterKeyExchange() {
        val queue = ConcurrentLinkedDeque<String>()
        GattSessionManager.enqueueOutboundFrame(queue, "PROFILE_SYNC|dev_a|Alice|FEMALE|25|BASE64_AVATAR")
        GattSessionManager.enqueueOutboundFrame(queue, "KEY_EXCHANGE|dev_a|PUB_KEY|EC|0")
        GattSessionManager.enqueueOutboundFrame(queue, "CONNECTION_REQUEST|dev_a|Alice|FEMALE|25")

        val orderedAfterRequest = queue.toList()
        assertEquals(3, orderedAfterRequest.size)
        assertEquals("KEY_EXCHANGE|dev_a|PUB_KEY|EC|0", orderedAfterRequest[0])
        assertEquals("CONNECTION_REQUEST|dev_a|Alice|FEMALE|25", orderedAfterRequest[1])
        assertEquals("PROFILE_SYNC|dev_a|Alice|FEMALE|25|BASE64_AVATAR", orderedAfterRequest[2])

        // Queueing CONNECTION_ACCEPT while PROFILE_SYNC is queued places it ahead of PROFILE_SYNC
        val acceptQueue = ConcurrentLinkedDeque<String>()
        GattSessionManager.enqueueOutboundFrame(acceptQueue, "PROFILE_SYNC|dev_b|Bob|MALE|28|LARGE_AVATAR")
        GattSessionManager.enqueueOutboundFrame(acceptQueue, "CONNECTION_ACCEPT|dev_b")

        val orderedAfterAccept = acceptQueue.toList()
        assertEquals(2, orderedAfterAccept.size)
        assertEquals("CONNECTION_ACCEPT|dev_b", orderedAfterAccept[0])
        assertEquals("PROFILE_SYNC|dev_b|Bob|MALE|28|LARGE_AVATAR", orderedAfterAccept[1])
    }

    @Test
    fun outboundQueue_deduplicatesDuplicateConnectionControlFrames() {
        val queue = ConcurrentLinkedDeque<String>()
        GattSessionManager.enqueueOutboundFrame(queue, "CONNECTION_REQUEST|dev_a|Alice|FEMALE|25")
        GattSessionManager.enqueueOutboundFrame(queue, "PROFILE_SYNC|dev_a|Alice|FEMALE|25|AV1")
        GattSessionManager.enqueueOutboundFrame(queue, "CONNECTION_REQUEST|dev_a|Alice|FEMALE|26")

        val ordered = queue.toList()
        assertEquals(2, ordered.size)
        assertEquals("CONNECTION_REQUEST|dev_a|Alice|FEMALE|26", ordered[0])
        assertEquals("PROFILE_SYNC|dev_a|Alice|FEMALE|25|AV1", ordered[1])
    }

    @Test
    fun gattReusePolicy_reusesActiveChannelAndAvoidsTearingDownInFlightConnect() {
        // Explicit peer alias match -> reuse
        assertTrue(
            ConnectionRequestPolicy.shouldReuseExistingGattChannel(
                isReadyForPeer = true,
                hasReadyChannel = true,
                isDistinctPeer = false
            )
        )
        // Rotated RPA MAC (hasReadyChannel=true, not a distinct dev_ peer) -> reuse instead of reconnect storm
        assertTrue(
            ConnectionRequestPolicy.shouldReuseExistingGattChannel(
                isReadyForPeer = false,
                hasReadyChannel = true,
                isDistinctPeer = false
            )
        )
        // Distinct dev_ peer -> do not reuse wrong peer's channel
        assertFalse(
            ConnectionRequestPolicy.shouldReuseExistingGattChannel(
                isReadyForPeer = false,
                hasReadyChannel = true,
                isDistinctPeer = true
            )
        )
        // When a GATT client connect is already in flight, do not tear it down
        assertFalse(
            ConnectionRequestPolicy.shouldInitiateNewGattClientConnect(
                canReuseExistingChannel = false,
                isClientConnecting = true
            )
        )
        // Only initiate a fresh GATT client connect when neither reusable nor already connecting
        assertTrue(
            ConnectionRequestPolicy.shouldInitiateNewGattClientConnect(
                canReuseExistingChannel = false,
                isClientConnecting = false
            )
        )
    }

    @Test
    fun incomingConnectionRequest_alwaysSurfacesForNonBlockedPeersAndMonotonicallyDistinguishesEvents() {
        assertTrue(ConnectionRequestPolicy.shouldSurfaceIncomingConnectionRequest(isBlocked = false))
        assertFalse(ConnectionRequestPolicy.shouldSurfaceIncomingConnectionRequest(isBlocked = true))

        val first = IncomingConnectionRequestUi(peerId = "dev_11223344", displayName = "Alice", requestSeq = 1L)
        val second = IncomingConnectionRequestUi(peerId = "dev_11223344", displayName = "Alice", requestSeq = 2L)
        assertNotEquals(first, second)

        val acceptedFirst = AcceptedConnectionRequestUi(peerId = "dev_11223344", displayName = "Alice", acceptSeq = 3L)
        val acceptedSecond = AcceptedConnectionRequestUi(peerId = "dev_11223344", displayName = "Alice", acceptSeq = 4L)
        assertNotEquals(acceptedFirst, acceptedSecond)
    }

    @Test
    fun acceptedRequest_clearsMatchingIncomingDialogAndResolvesSafeDisplayName() {
        PeerAliasRegistry.linkAliases(listOf("dev_aabbccdd", "AA:BB:CC:DD:EE:01"))

        // Same peer via alias -> clears simultaneous incoming dialog so Message/Close dialog shows cleanly
        assertTrue(
            ConnectionRequestPolicy.shouldClearPendingIncomingOnAccept(
                pendingIncomingPeerId = "AA:BB:CC:DD:EE:01",
                acceptedPeerId = "dev_aabbccdd",
                areSamePeer = { a, b -> PeerAliasRegistry.areSamePeer(a, b) }
            )
        )
        // Unrelated peer -> preserves pending incoming dialog
        assertFalse(
            ConnectionRequestPolicy.shouldClearPendingIncomingOnAccept(
                pendingIncomingPeerId = "dev_99887766",
                acceptedPeerId = "dev_aabbccdd",
                areSamePeer = { a, b -> PeerAliasRegistry.areSamePeer(a, b) }
            )
        )

        assertEquals(
            "Alice",
            ConnectionRequestPolicy.resolveAcceptedPeerDisplayName("Alice", "CachedAlice")
        )
        assertEquals(
            "CachedAlice",
            ConnectionRequestPolicy.resolveAcceptedPeerDisplayName(null, "CachedAlice")
        )
        assertEquals(
            "Peer",
            ConnectionRequestPolicy.resolveAcceptedPeerDisplayName(" ", null)
        )
    }

    @Test
    fun successfulConnectionAndHandshakeFrames_clearStaleGattErrors() {
        assertTrue(ConnectionRequestPolicy.shouldClearStaleErrorOnFrameSuccess("CONNECTION_REQUEST"))
        assertTrue(ConnectionRequestPolicy.shouldClearStaleErrorOnFrameSuccess("CONNECTION_ACCEPT"))
        assertTrue(ConnectionRequestPolicy.shouldClearStaleErrorOnFrameSuccess("CONNECTION_DECLINE"))
        assertTrue(ConnectionRequestPolicy.shouldClearStaleErrorOnFrameSuccess("KEY_EXCHANGE"))
        assertTrue(ConnectionRequestPolicy.shouldClearStaleErrorOnFrameSuccess("PROFILE_SYNC"))
        assertFalse(ConnectionRequestPolicy.shouldClearStaleErrorOnFrameSuccess("CHAT_ENCRYPTED"))
    }

    @Test
    fun connectionAcceptDelivery_fallsBackToClientWriteAfterPostHotspotServerOnlyNotify() = runBlocking {
        var pruneCalls = 0
        var refreshCalls = 0
        var upgradedToClientWrite = false
        val dispatchedRoutes = mutableListOf<GattRoutePreference>()
        var dispatchCallbacks = 0

        val delivered = BleProximityTransport.deliverConnectionAcceptWithFallback(
            peerId = "dev_android13_peer",
            acceptFrame = "CONNECTION_ACCEPT|dev_android16_self",
            isPeerBlocked = { false },
            hasPeerRespondedSinceAccept = { false },
            pruneStaleSubscribers = { pruneCalls++ },
            inspectRouteState = {
                if (!upgradedToClientWrite) {
                    // Attempt 1: Android 16 only has a stale SERVER_NOTIFY subscriber after hotspot & MAC rotation
                    Triple(
                        GattOutboundRoutePlan(
                            primary = GattOutboundRoute.SERVER_NOTIFY,
                            fallback = GattOutboundRoute.NONE
                        ),
                        false,
                        false
                    )
                } else {
                    // Attempt 2: Fresh GATT Client connected to Android 13's rotated RPA MAC
                    Triple(
                        GattOutboundRoutePlan(
                            primary = GattOutboundRoute.CLIENT_WRITE,
                            fallback = GattOutboundRoute.SERVER_NOTIFY
                        ),
                        true,
                        true
                    )
                }
            },
            refreshClientChannelForAccept = { preferFresh ->
                refreshCalls++
                assertFalse("Should open fresh client when prior route was SERVER_NOTIFY", preferFresh)
                upgradedToClientWrite = true
                true
            },
            sendAcceptFrameWithRoute = { _, routePref ->
                dispatchedRoutes.add(routePref)
                true
            },
            onAcceptFrameDispatched = { dispatchCallbacks++ },
            fallbackDelayMs = 0L,
            logInfo = {}
        )

        assertTrue(delivered)
        assertEquals(1, pruneCalls)
        assertEquals(1, refreshCalls)
        assertEquals(listOf(GattRoutePreference.BOTH_IF_AVAILABLE, GattRoutePreference.PREFER_CLIENT), dispatchedRoutes)
        assertEquals(2, dispatchCallbacks)
    }

    @Test
    fun connectionAcceptDelivery_skipsFallbackWhenLiveClientWriteSucceeds_orPeerAlreadyResponds() = runBlocking {
        // Case 1: Live matched CLIENT_WRITE succeeds immediately -> single attempt, zero channel refreshes
        var refreshCalls = 0
        val routes1 = mutableListOf<GattRoutePreference>()
        val ok1 = BleProximityTransport.deliverConnectionAcceptWithFallback(
            peerId = "dev_peer_live",
            acceptFrame = "CONNECTION_ACCEPT|dev_self",
            isPeerBlocked = { false },
            hasPeerRespondedSinceAccept = { false },
            pruneStaleSubscribers = {},
            inspectRouteState = {
                Triple(
                    GattOutboundRoutePlan(GattOutboundRoute.CLIENT_WRITE, GattOutboundRoute.SERVER_NOTIFY),
                    true,
                    true
                )
            },
            refreshClientChannelForAccept = {
                refreshCalls++
                true
            },
            sendAcceptFrameWithRoute = { _, pref ->
                routes1.add(pref)
                true
            },
            fallbackDelayMs = 0L,
            logInfo = {}
        )
        assertTrue(ok1)
        assertEquals(0, refreshCalls)
        assertEquals(listOf(GattRoutePreference.BOTH_IF_AVAILABLE), routes1)

        // Case 2: Attempt 1 went via SERVER_NOTIFY, and peer already responded with post-accept traffic -> skip refresh
        var peerResponded = false
        var refreshCalls2 = 0
        val ok2 = BleProximityTransport.deliverConnectionAcceptWithFallback(
            peerId = "dev_peer_server_ok",
            acceptFrame = "CONNECTION_ACCEPT|dev_self",
            isPeerBlocked = { false },
            hasPeerRespondedSinceAccept = { peerResponded },
            pruneStaleSubscribers = {},
            inspectRouteState = {
                Triple(
                    GattOutboundRoutePlan(GattOutboundRoute.SERVER_NOTIFY, GattOutboundRoute.NONE),
                    false,
                    true
                )
            },
            refreshClientChannelForAccept = {
                refreshCalls2++
                true
            },
            sendAcceptFrameWithRoute = { _, _ ->
                peerResponded = true // Peer received SERVER_NOTIFY and sent KEY_EXCHANGE / CHAT
                true
            },
            fallbackDelayMs = 0L,
            logInfo = {}
        )
        assertTrue(ok2)
        assertEquals(0, refreshCalls2)
    }

    @Test
    fun acceptedDialogPolicy_surfacesOnInitialAccept_andSuppressesDuplicatesOrWhenAlreadyInChat() {
        // Initial acceptance outside chat -> emit Request Accepted (Message / Close) dialog
        assertTrue(
            ConnectionRequestPolicy.shouldEmitAcceptedDialog(
                peerAlreadyAccepted = false,
                isPeerCurrentlyViewedInChat = false,
                lastAcceptedDialogMs = null,
                nowMs = 10_000L
            )
        )

        // Duplicate CONNECTION_ACCEPT delivered via CLIENT_WRITE fallback 2s later -> suppress duplicate popup
        assertFalse(
            ConnectionRequestPolicy.shouldEmitAcceptedDialog(
                peerAlreadyAccepted = true,
                isPeerCurrentlyViewedInChat = false,
                lastAcceptedDialogMs = 10_000L,
                nowMs = 12_000L
            )
        )

        // Already inside active ChatScreen with this peer -> do not overlay popup on top of active chat
        assertFalse(
            ConnectionRequestPolicy.shouldEmitAcceptedDialog(
                peerAlreadyAccepted = false,
                isPeerCurrentlyViewedInChat = true,
                lastAcceptedDialogMs = null,
                nowMs = 10_000L
            )
        )

        // Fresh acceptance after dedupe window -> allowed cleanly
        assertTrue(
            ConnectionRequestPolicy.shouldEmitAcceptedDialog(
                peerAlreadyAccepted = true,
                isPeerCurrentlyViewedInChat = false,
                lastAcceptedDialogMs = 10_000L,
                nowMs = 30_000L
            )
        )
    }

    @Test
    fun secondChanceDeclinePolicy_keepsPillOpenWithSubtextOnFirstDecline_locksOnSecond_andResetsOnAccept() {
        val tracker = OutgoingConnectionDeclineTracker()
        val initialAliases = listOf("dev_peer_b", "AA:BB:CC:DD:EE:01", "Bob")

        // 1. Send first connection request
        assertTrue(ConnectionRequestPolicy.canSendConnectionRequest(ConnectionStatus.NONE, declineCount = 0))
        tracker.recordOutgoingRequestSent(initialAliases)

        // 2. First decline arrives (even if BLE MAC rotated to :02) -> declineCount == 1, status stays NONE (NOT DECLINED)
        val rotatedAliasesAfterFirstDecline = listOf("dev_peer_b", "AA:BB:CC:DD:EE:02", "Bob")
        val firstDecline = tracker.recordIncomingDecline(rotatedAliasesAfterFirstDecline, nowMs = 1_000L)
        assertTrue(firstDecline.incremented)
        assertEquals(1, firstDecline.declineCount)
        assertEquals(ConnectionStatus.NONE, firstDecline.resultingStatus)

        // Duplicate delivery of the SAME first decline (e.g. BOTH_IF_AVAILABLE notify + write) must NOT double-increment!
        val duplicateFirstDecline = tracker.recordIncomingDecline(rotatedAliasesAfterFirstDecline, nowMs = 1_025L)
        assertFalse(duplicateFirstDecline.incremented)
        assertEquals(1, duplicateFirstDecline.declineCount)
        assertEquals(ConnectionStatus.NONE, duplicateFirstDecline.resultingStatus)

        // Verify requester pill state after first decline: clears Requested, renders green enabled
        // "Request" pill with exact second-chance subtext, and clears pending outgoing request flag
        assertFalse(tracker.hasPendingOutgoingRequest(rotatedAliasesAfterFirstDecline))
        val afterFirstPill = ConnectionRequestPolicy.resolveRequesterPillState(
            status = firstDecline.resultingStatus,
            declineCount = firstDecline.declineCount
        )
        assertEquals(ConnectionStatus.NONE, afterFirstPill.effectiveStatus)
        assertEquals(RequesterPillVisual.GREEN_REQUEST_ENABLED, afterFirstPill.pillVisual)
        assertTrue(afterFirstPill.isRequestEnabled)
        assertFalse(afterFirstPill.showDeclinedGreyedOutPill)
        assertEquals(
            "You have one more attempt to request a connection",
            afterFirstPill.secondChanceSubtext
        )
        assertTrue(ConnectionRequestPolicy.canSendConnectionRequest(firstDecline.resultingStatus, firstDecline.declineCount))

        // 3. Requester sends second attempt -> pill enters grey REQUESTED, allowed
        tracker.recordOutgoingRequestSent(rotatedAliasesAfterFirstDecline)
        assertTrue(tracker.hasPendingOutgoingRequest(rotatedAliasesAfterFirstDecline))
        val duringSecondRequestPill = ConnectionRequestPolicy.resolveRequesterPillState(
            status = ConnectionStatus.REQUESTED,
            declineCount = tracker.getDeclineCount(rotatedAliasesAfterFirstDecline)
        )
        assertEquals(ConnectionStatus.REQUESTED, duringSecondRequestPill.effectiveStatus)
        assertEquals(RequesterPillVisual.GREY_REQUESTED, duringSecondRequestPill.pillVisual)
        assertFalse(duringSecondRequestPill.showDeclinedGreyedOutPill)

        // 4. Second decline arrives (with yet another rotated MAC :03) -> declineCount == 2 -> greyed-out disabled DECLINED pill
        val rotatedAliasesAfterSecondDecline = listOf("dev_peer_b", "AA:BB:CC:DD:EE:03", "Bob")
        val secondDecline = tracker.recordIncomingDecline(rotatedAliasesAfterSecondDecline, nowMs = 5_000L)
        assertTrue(secondDecline.incremented)
        assertEquals(2, secondDecline.declineCount)
        assertEquals(ConnectionStatus.DECLINED, secondDecline.resultingStatus)

        val afterSecondPill = ConnectionRequestPolicy.resolveRequesterPillState(
            status = secondDecline.resultingStatus,
            declineCount = secondDecline.declineCount
        )
        assertEquals(ConnectionStatus.DECLINED, afterSecondPill.effectiveStatus)
        assertEquals(RequesterPillVisual.GREY_DECLINED_DISABLED, afterSecondPill.pillVisual)
        assertFalse(afterSecondPill.isRequestEnabled)
        assertTrue(afterSecondPill.showDeclinedGreyedOutPill)
        assertNull(afterSecondPill.secondChanceSubtext)
        assertFalse(ConnectionRequestPolicy.canSendConnectionRequest(secondDecline.resultingStatus, secondDecline.declineCount))

        // 5. Acceptance on a peer (e.g., accepted on the 2nd attempt) resets/clears declineCount completely
        val acceptTracker = OutgoingConnectionDeclineTracker()
        val peerCAliases = listOf("dev_peer_c", "11:22:33:44:55:66", "Clara")
        acceptTracker.recordOutgoingRequestSent(peerCAliases)
        val cFirstDecline = acceptTracker.recordIncomingDecline(peerCAliases, nowMs = 2_000L)
        assertEquals(1, cFirstDecline.declineCount)
        assertEquals(ConnectionStatus.NONE, cFirstDecline.resultingStatus)

        acceptTracker.recordOutgoingRequestSent(peerCAliases)
        acceptTracker.resetForPeer(peerCAliases)
        assertEquals(0, acceptTracker.getDeclineCount(peerCAliases))
        val acceptedPill = ConnectionRequestPolicy.resolveRequesterPillState(
            status = ConnectionStatus.ACCEPTED,
            declineCount = acceptTracker.getDeclineCount(peerCAliases)
        )
        assertEquals(ConnectionStatus.ACCEPTED, acceptedPill.effectiveStatus)
        assertEquals(RequesterPillVisual.GREEN_CONNECTED, acceptedPill.pillVisual)
        assertFalse(acceptedPill.showDeclinedGreyedOutPill)
        assertNull(acceptedPill.secondChanceSubtext)
    }

    @Test
    fun connectionDeclineDelivery_refreshesAndUpgradesToClientWriteWhenOnlyServerNotifyIsAvailable() = runBlocking {
        // Reproduces layover_ble_log (24) / (11): after LocalOnlyHotspot DP transfer & BLE RPA MAC
        // rotation, Attempt 1 only has primary=SERVER_NOTIFY, fallback=NONE, clientMac=null.
        // declineConnectionRequest must refresh the GATT client channel and resend over BOTH_IF_AVAILABLE
        // once ATT-acknowledged CLIENT_WRITE is ready.
        var pruneCalls = 0
        var refreshCalls = 0
        var upgradedToClientWrite = false
        val dispatchedRoutes = mutableListOf<GattRoutePreference>()
        var dispatchCallbacks = 0

        val delivered = BleProximityTransport.deliverConnectionDeclineWithFallback(
            peerId = "dev_android13_peer",
            declineFrame = "CONNECTION_DECLINE|dev_android16_self",
            isPeerBlocked = { false },
            pruneStaleSubscribers = { pruneCalls++ },
            inspectRouteState = {
                if (!upgradedToClientWrite) {
                    Triple(
                        GattOutboundRoutePlan(
                            primary = GattOutboundRoute.SERVER_NOTIFY,
                            fallback = GattOutboundRoute.NONE
                        ),
                        false,
                        false
                    )
                } else {
                    Triple(
                        GattOutboundRoutePlan(
                            primary = GattOutboundRoute.CLIENT_WRITE,
                            fallback = GattOutboundRoute.SERVER_NOTIFY
                        ),
                        true,
                        true
                    )
                }
            },
            refreshClientChannelForDecline = { preferFresh ->
                refreshCalls++
                assertFalse("Should connect fresh GATT client when prior route was SERVER_NOTIFY", preferFresh)
                upgradedToClientWrite = true
                true
            },
            sendDeclineFrameWithRoute = { _, routePref ->
                dispatchedRoutes.add(routePref)
                true
            },
            onDeclineFrameDispatched = { dispatchCallbacks++ },
            fallbackDelayMs = 0L,
            logInfo = {}
        )

        assertTrue(delivered)
        assertEquals(1, pruneCalls)
        assertEquals(1, refreshCalls)
        assertEquals(
            listOf(GattRoutePreference.BOTH_IF_AVAILABLE, GattRoutePreference.BOTH_IF_AVAILABLE),
            dispatchedRoutes
        )
        assertEquals(2, dispatchCallbacks)

        // When live matched CLIENT_WRITE already succeeds on Attempt 1 -> zero unnecessary refreshes
        var liveRefreshCalls = 0
        val liveRoutes = mutableListOf<GattRoutePreference>()
        val deliveredLive = BleProximityTransport.deliverConnectionDeclineWithFallback(
            peerId = "dev_peer_live_client",
            declineFrame = "CONNECTION_DECLINE|dev_self",
            isPeerBlocked = { false },
            pruneStaleSubscribers = {},
            inspectRouteState = {
                Triple(
                    GattOutboundRoutePlan(GattOutboundRoute.CLIENT_WRITE, GattOutboundRoute.SERVER_NOTIFY),
                    true,
                    true
                )
            },
            refreshClientChannelForDecline = {
                liveRefreshCalls++
                true
            },
            sendDeclineFrameWithRoute = { _, routePref ->
                liveRoutes.add(routePref)
                true
            },
            fallbackDelayMs = 0L,
            logInfo = {}
        )
        assertTrue(deliveredLive)
        assertEquals(0, liveRefreshCalls)
        assertEquals(listOf(GattRoutePreference.BOTH_IF_AVAILABLE), liveRoutes)
    }
}
