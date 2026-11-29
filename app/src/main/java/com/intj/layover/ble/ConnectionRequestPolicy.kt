package com.intj.layover.ble

/**
 * UI state for an incoming peer connection request dialog (Accept / Decline).
 * Includes a monotonic [requestSeq] so repeated requests from the same peer are never
 * silently conflated by StateFlow equality checks.
 */
data class IncomingConnectionRequestUi(
    val peerId: String,
    val displayName: String,
    val requestSeq: Long
)

/**
 * UI state for an accepted outgoing connection request dialog (Message / Close).
 * Includes a monotonic [acceptSeq] so repeated or retried acceptances always surface
 * cleanly in the UI.
 */
data class AcceptedConnectionRequestUi(
    val peerId: String,
    val displayName: String,
    val acceptSeq: Long
)

/**
 * Pure decision helpers governing BLE GATT connection request routing, failure recovery,
 * and incoming/accepted dialog state transitions.
 */
object ConnectionRequestPolicy {

    private val CONNECTION_CONTROL_FRAME_TYPES = setOf(
        "CONNECTION_REQUEST",
        "CONNECTION_ACCEPT",
        "CONNECTION_DECLINE"
    )

    private val SUCCESS_ERROR_CLEARING_FRAME_TYPES = setOf(
        "CONNECTION_REQUEST",
        "CONNECTION_ACCEPT",
        "CONNECTION_DECLINE",
        "KEY_EXCHANGE",
        "PROFILE_SYNC"
    )

    fun isConnectionControlFrame(frameType: String): Boolean =
        frameType in CONNECTION_CONTROL_FRAME_TYPES

    fun shouldClearStaleErrorOnFrameSuccess(frameType: String): Boolean =
        frameType in SUCCESS_ERROR_CLEARING_FRAME_TYPES

    /**
     * Reuses an existing ready GATT link whenever it explicitly matches the target peer's aliases,
     * OR when a ready GATT channel already exists and does not belong to a distinct `dev_...` peer
     * (covering rotated RPA MACs that haven't been alias-linked yet).
     */
    fun shouldReuseExistingGattChannel(
        isReadyForPeer: Boolean,
        hasReadyChannel: Boolean,
        isDistinctPeer: Boolean
    ): Boolean {
        if (isReadyForPeer) return true
        return hasReadyChannel && !isDistinctPeer
    }

    /**
     * Avoids tearing down an in-flight GATT client connection when sending or accepting a
     * connection request while connection setup is already underway.
     */
    fun shouldInitiateNewGattClientConnect(
        canReuseExistingChannel: Boolean,
        isClientConnecting: Boolean
    ): Boolean {
        return !canReuseExistingChannel && !isClientConnecting
    }

    /**
     * Every incoming `CONNECTION_REQUEST` from a non-blocked peer must update the incoming
     * connection request UI state — even when a GATT session is already connected, `PROFILE_SYNC`
     * is in flight, or the peer previously interacted.
     */
    fun shouldSurfaceIncomingConnectionRequest(isBlocked: Boolean): Boolean = !isBlocked

    /**
     * Clears a pending incoming connection request dialog when `CONNECTION_ACCEPT` arrives for
     * the same peer so the Request Accepted (Message / Close) dialog is never buried underneath
     * a simultaneous-request dialog.
     */
    fun shouldClearPendingIncomingOnAccept(
        pendingIncomingPeerId: String?,
        acceptedPeerId: String,
        areSamePeer: (String, String) -> Boolean
    ): Boolean {
        val pending = pendingIncomingPeerId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val accepted = acceptedPeerId.trim().takeIf { it.isNotEmpty() } ?: return false
        if (pending.equals(accepted, ignoreCase = true)) return true
        return areSamePeer(pending, accepted)
    }

    fun resolveAcceptedPeerDisplayName(
        peerDisplayName: String?,
        cachedDisplayName: String?,
        fallback: String = "Peer"
    ): String {
        val live = peerDisplayName?.trim()?.takeIf { it.isNotEmpty() }
        if (live != null) return live
        val cached = cachedDisplayName?.trim()?.takeIf { it.isNotEmpty() }
        if (cached != null) return cached
        return fallback
    }
}
