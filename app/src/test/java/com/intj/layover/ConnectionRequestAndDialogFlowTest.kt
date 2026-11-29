package com.intj.layover

import com.intj.layover.ble.AcceptedConnectionRequestUi
import com.intj.layover.ble.ConnectionRequestPolicy
import com.intj.layover.ble.GattSessionManager
import com.intj.layover.ble.IncomingConnectionRequestUi
import com.intj.layover.ble.PeerAliasRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
}
