package com.intj.layover.ble

import com.intj.layover.model.ConnectionStatus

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
 * Visual style for the requester's connection-request pill on `PeopleAroundScreen`.
 */
enum class RequesterPillVisual {
    GREEN_REQUEST_ENABLED,
    GREY_REQUESTED,
    GREEN_CONNECTED,
    GREY_DECLINED_DISABLED
}

/**
 * UI state for the requester's connection-request pill and optional second-chance subtext
 * on `PeopleAroundScreen`.
 */
data class RequesterPillUiState(
    val effectiveStatus: ConnectionStatus,
    val pillVisual: RequesterPillVisual,
    val isRequestEnabled: Boolean,
    val showDeclinedGreyedOutPill: Boolean,
    val secondChanceSubtext: String?
)

/**
 * Result of recording an incoming `CONNECTION_DECLINE` against an outgoing request attempt.
 */
data class OutgoingDeclineResult(
    val declineCount: Int,
    val incremented: Boolean,
    val resultingStatus: ConnectionStatus
)

/**
 * Thread-safe, alias-aware tracker for per-peer outgoing connection-request decline counts.
 *
 * Guarantees:
 * - Tracks `declineCount` across all peer IDs/aliases (rotated BLE MACs, `dev_*`, display name, etc.).
 * - Deduplicates dual-route (`SERVER_NOTIFY` + `CLIENT_WRITE`) deliveries of the same single
 *   `CONNECTION_DECLINE` so one decline never double-increments to permanent lockout.
 * - First decline (`declineCount == 1`) returns [ConnectionStatus.NONE] so the requester gets a
 *   second chance; second decline (`declineCount >= 2`) locks to [ConnectionStatus.DECLINED].
 * - Accepting a connection resets/clears `declineCount` across all peer aliases.
 */
class OutgoingConnectionDeclineTracker {
    private val declineCountByAlias = LinkedHashMap<String, Int>()
    private val pendingOutgoingRequestAliases = LinkedHashSet<String>()
    private val lastDeclineMsByAlias = LinkedHashMap<String, Long>()

    private fun normalizeAliases(aliases: Collection<String>): Set<String> =
        aliases.mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() }?.lowercase() }.toSet()

    @Synchronized
    fun recordOutgoingRequestSent(aliases: Collection<String>) {
        val keys = normalizeAliases(aliases)
        if (keys.isEmpty()) return
        val existingCount = keys.mapNotNull { declineCountByAlias[it] }.maxOrNull() ?: 0
        if (existingCount > 0) {
            keys.forEach { declineCountByAlias[it] = existingCount }
        }
        pendingOutgoingRequestAliases.addAll(keys)
    }

    @Synchronized
    fun recordIncomingDecline(
        aliases: Collection<String>,
        nowMs: Long = System.currentTimeMillis()
    ): OutgoingDeclineResult {
        val keys = normalizeAliases(aliases)
        if (keys.isEmpty()) {
            return OutgoingDeclineResult(
                declineCount = 0,
                incremented = false,
                resultingStatus = ConnectionStatus.NONE
            )
        }
        val currentCount = keys.mapNotNull { declineCountByAlias[it] }.maxOrNull() ?: 0
        val hadPendingRequest = keys.any { it in pendingOutgoingRequestAliases }
        val lastDeclineMs = keys.mapNotNull { lastDeclineMsByAlias[it] }.maxOrNull()

        if (!hadPendingRequest && lastDeclineMs != null) {
            // Duplicate delivery of the same decline (e.g. BOTH_IF_AVAILABLE sent notify + write)
            // without an intervening second outgoing request attempt.
            keys.forEach {
                declineCountByAlias[it] = currentCount
                lastDeclineMsByAlias[it] = lastDeclineMs
            }
            return OutgoingDeclineResult(
                declineCount = currentCount,
                incremented = false,
                resultingStatus = ConnectionRequestPolicy.resolveStatusAfterOutgoingDecline(currentCount)
            )
        }

        val newCount = currentCount + 1
        pendingOutgoingRequestAliases.removeAll(keys)
        keys.forEach {
            declineCountByAlias[it] = newCount
            lastDeclineMsByAlias[it] = nowMs
        }
        return OutgoingDeclineResult(
            declineCount = newCount,
            incremented = true,
            resultingStatus = ConnectionRequestPolicy.resolveStatusAfterOutgoingDecline(newCount)
        )
    }

    @Synchronized
    fun resetForPeer(aliases: Collection<String>) {
        val keys = normalizeAliases(aliases)
        if (keys.isEmpty()) return
        keys.forEach { key ->
            declineCountByAlias.remove(key)
            pendingOutgoingRequestAliases.remove(key)
            lastDeclineMsByAlias.remove(key)
        }
    }

    @Synchronized
    fun hasPendingOutgoingRequest(aliases: Collection<String>): Boolean {
        val keys = normalizeAliases(aliases)
        if (keys.isEmpty()) return false
        return keys.any { it in pendingOutgoingRequestAliases }
    }

    @Synchronized
    fun getDeclineCount(aliases: Collection<String>): Int {
        val keys = normalizeAliases(aliases)
        if (keys.isEmpty()) return 0
        return keys.mapNotNull { declineCountByAlias[it] }.maxOrNull() ?: 0
    }

    @Synchronized
    fun snapshot(): Map<String, Int> = HashMap(declineCountByAlias)

    @Synchronized
    fun reset() {
        declineCountByAlias.clear()
        pendingOutgoingRequestAliases.clear()
        lastDeclineMsByAlias.clear()
    }
}

/**
 * Pure decision helpers governing BLE GATT connection request routing, failure recovery,
 * second-chance decline behavior, and incoming/accepted dialog state transitions.
 */
object ConnectionRequestPolicy {

    const val MAX_DECLINES_BEFORE_LOCKOUT = 2

    const val SECOND_CHANCE_DECLINE_SUBTEXT =
        "You have one more attempt to request a connection"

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
     * Resolves the requester's peer [ConnectionStatus] after an incoming `CONNECTION_DECLINE`:
     * - First decline (`newDeclineCount == 1`): keeps status [ConnectionStatus.NONE] so the
     *   requester's pill stays open and enabled for a second attempt.
     * - Second or subsequent decline (`newDeclineCount >= 2`): transitions permanently to
     *   [ConnectionStatus.DECLINED] (greyed-out, disabled `"Declined"` pill).
     */
    fun resolveStatusAfterOutgoingDecline(newDeclineCount: Int): ConnectionStatus {
        return if (newDeclineCount >= MAX_DECLINES_BEFORE_LOCKOUT) {
            ConnectionStatus.DECLINED
        } else {
            ConnectionStatus.NONE
        }
    }

    /**
     * Returns `true` when the local user is allowed to send a connection request to a peer.
     * Blocks already-connected peers and peers permanently locked out after 2 declines.
     */
    fun canSendConnectionRequest(
        status: ConnectionStatus,
        declineCount: Int
    ): Boolean {
        if (status == ConnectionStatus.ACCEPTED) return false
        if (status == ConnectionStatus.DECLINED || declineCount >= MAX_DECLINES_BEFORE_LOCKOUT) {
            return false
        }
        return true
    }

    /**
     * Resolves the requester pill appearance and subtext for `PeopleAroundScreen`:
     * - `ACCEPTED`: connected state, no subtext.
     * - `DECLINED` or `declineCount >= 2`: greyed-out disabled `"Declined"` pill, no subtext.
     * - `declineCount == 1` and `NONE`: open, enabled `"Request"` pill with subtext
     *   `"You have one more attempt to request a connection"`.
     */
    fun resolveRequesterPillState(
        status: ConnectionStatus,
        declineCount: Int
    ): RequesterPillUiState {
        if (status == ConnectionStatus.ACCEPTED) {
            return RequesterPillUiState(
                effectiveStatus = ConnectionStatus.ACCEPTED,
                pillVisual = RequesterPillVisual.GREEN_CONNECTED,
                isRequestEnabled = false,
                showDeclinedGreyedOutPill = false,
                secondChanceSubtext = null
            )
        }
        if (status == ConnectionStatus.DECLINED || declineCount >= MAX_DECLINES_BEFORE_LOCKOUT) {
            return RequesterPillUiState(
                effectiveStatus = ConnectionStatus.DECLINED,
                pillVisual = RequesterPillVisual.GREY_DECLINED_DISABLED,
                isRequestEnabled = false,
                showDeclinedGreyedOutPill = true,
                secondChanceSubtext = null
            )
        }
        val pillVisual = if (status == ConnectionStatus.REQUESTED) {
            RequesterPillVisual.GREY_REQUESTED
        } else {
            RequesterPillVisual.GREEN_REQUEST_ENABLED
        }
        val subtext = if (declineCount == 1 && status == ConnectionStatus.NONE) {
            SECOND_CHANCE_DECLINE_SUBTEXT
        } else {
            null
        }
        return RequesterPillUiState(
            effectiveStatus = status,
            pillVisual = pillVisual,
            isRequestEnabled = true,
            showDeclinedGreyedOutPill = false,
            secondChanceSubtext = subtext
        )
    }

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

    /**
     * Determines whether an outgoing `CONNECTION_ACCEPT` requires a `CLIENT_WRITE` channel refresh
     * and fallback retry after its initial send attempt:
     * - Returns `true` if the initial send failed, if no live GATT session explicitly matched the
     *   peer's known aliases/MACs, or if no live ATT-acknowledged `CLIENT_WRITE` route was available
     *   (e.g., stale post-hotspot `SERVER_NOTIFY`-only route after BLE RPA MAC rotation).
     * - Returns `false` only when the initial send succeeded over a live matched `CLIENT_WRITE` route.
     */
    fun needsClientFallbackForAccept(
        primaryRoute: GattOutboundRoute,
        fallbackRoute: GattOutboundRoute,
        hasReadyClientForPeer: Boolean,
        isReadyForPeer: Boolean,
        initialSendSucceeded: Boolean
    ): Boolean {
        if (!initialSendSucceeded || !isReadyForPeer) return true
        val hasClientRoute = primaryRoute == GattOutboundRoute.CLIENT_WRITE ||
            fallbackRoute == GattOutboundRoute.CLIENT_WRITE
        return !hasReadyClientForPeer || !hasClientRoute
    }

    /**
     * Determines whether an outgoing `CONNECTION_DECLINE` requires a `CLIENT_WRITE` channel refresh
     * and fallback retry after its initial send attempt (e.g., when only `SERVER_NOTIFY` with
     * `fallback=NONE` / `clientMac=null` was available after `LocalOnlyHotspot` and BLE MAC rotation).
     */
    fun needsClientFallbackForDecline(
        primaryRoute: GattOutboundRoute,
        fallbackRoute: GattOutboundRoute,
        hasReadyClientForPeer: Boolean,
        isReadyForPeer: Boolean,
        initialSendSucceeded: Boolean
    ): Boolean = needsClientFallbackForAccept(
        primaryRoute = primaryRoute,
        fallbackRoute = fallbackRoute,
        hasReadyClientForPeer = hasReadyClientForPeer,
        isReadyForPeer = isReadyForPeer,
        initialSendSucceeded = initialSendSucceeded
    )

    /**
     * Decides whether an incoming `CONNECTION_ACCEPT` should surface the "Request Accepted"
     * (Message / Close) dialog:
     * - Suppresses the popup if the user is already viewing that peer's active `ChatScreen`.
     * - Suppresses duplicate popups within [dedupeWindowMs] if the peer was already accepted
     *   (e.g., when both `SERVER_NOTIFY` and `CLIENT_WRITE` fallback deliver `CONNECTION_ACCEPT`).
     * - Surfaces the popup cleanly on initial acceptance.
     */
    fun shouldEmitAcceptedDialog(
        peerAlreadyAccepted: Boolean,
        isPeerCurrentlyViewedInChat: Boolean,
        lastAcceptedDialogMs: Long?,
        nowMs: Long,
        dedupeWindowMs: Long = 15_000L
    ): Boolean {
        if (isPeerCurrentlyViewedInChat) return false
        if (peerAlreadyAccepted && lastAcceptedDialogMs != null && (nowMs - lastAcceptedDialogMs) < dedupeWindowMs) {
            return false
        }
        return true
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
