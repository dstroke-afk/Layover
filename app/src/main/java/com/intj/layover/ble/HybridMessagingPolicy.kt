package com.intj.layover.ble

import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

enum class OutboundMessageRoute {
    BLE_PRIMARY,
    ONLINE_FALLBACK,
    QUEUE_OUTBOX
}

enum class OutboxPayloadType {
    CHAT_ENCRYPTED,
    MESSAGE_DELIVERED,
    MESSAGE_SEEN
}

/**
 * Thread-safe per-peer outbox synchronization and in-flight message deduplication guard.
 *
 * Prevents concurrent triggers (`ble_session_ready`, `onScanResult`, `scheduled_sweep`,
 * `BleProximityService`) from dispatching duplicate frames for the same `msgId` or racing
 * out-of-order FIFO flushes for the same peer.
 */
class OutboxInFlightTracker(
    private val defaultInFlightTtlMs: Long = DEFAULT_IN_FLIGHT_TTL_MS
) {
    companion object {
        const val DEFAULT_IN_FLIGHT_TTL_MS = 12_000L
    }

    private val peerMutexes = ConcurrentHashMap<String, Mutex>()
    private val inFlightMsgIdTimestamps = ConcurrentHashMap<String, Long>()
    private val lastProactiveConnectByPeer = ConcurrentHashMap<String, Long>()
    private val consecutiveConnectFailuresByPeer = ConcurrentHashMap<String, Int>()
    private val lastFailedMacByPeer = ConcurrentHashMap<String, String>()

    fun mutexForPeer(canonicalPeerKey: String): Mutex {
        val normKey = canonicalPeerKey.trim().lowercase().ifEmpty { "__default__" }
        return peerMutexes.computeIfAbsent(normKey) { Mutex() }
    }

    /**
     * Atomically marks [msgId] as in-flight if it is not currently active (or has exceeded [ttlMs]).
     * Returns `true` if the caller owns this dispatch attempt, or `false` if another trigger
     * already has [msgId] in-flight.
     */
    fun tryMarkInFlight(
        msgId: String,
        nowMillis: Long = System.currentTimeMillis(),
        ttlMs: Long = defaultInFlightTtlMs
    ): Boolean {
        val clean = msgId.trim()
        if (clean.isEmpty()) return false
        var acquired = false
        inFlightMsgIdTimestamps.compute(clean) { _, existingTs ->
            if (existingTs == null || (nowMillis - existingTs) >= ttlMs) {
                acquired = true
                nowMillis
            } else {
                existingTs
            }
        }
        return acquired
    }

    fun isInFlight(
        msgId: String,
        nowMillis: Long = System.currentTimeMillis(),
        ttlMs: Long = defaultInFlightTtlMs
    ): Boolean {
        val clean = msgId.trim()
        if (clean.isEmpty()) return false
        val ts = inFlightMsgIdTimestamps[clean] ?: return false
        return (nowMillis - ts) < ttlMs
    }

    fun clearInFlight(msgId: String) {
        val clean = msgId.trim()
        if (clean.isNotEmpty()) {
            inFlightMsgIdTimestamps.remove(clean)
        }
    }

    fun clearInFlight(msgIds: Collection<String>) {
        msgIds.forEach { clearInFlight(it) }
    }

    fun lastProactiveConnectMillis(canonicalPeerKey: String): Long {
        val normKey = canonicalPeerKey.trim().lowercase()
        if (normKey.isEmpty()) return 0L
        return lastProactiveConnectByPeer[normKey] ?: 0L
    }

    fun consecutiveProactiveConnectFailures(canonicalPeerKey: String): Int {
        val normKey = canonicalPeerKey.trim().lowercase()
        if (normKey.isEmpty()) return 0
        return consecutiveConnectFailuresByPeer[normKey] ?: 0
    }

    fun recordProactiveConnectAttempt(
        canonicalPeerKey: String,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        val normKey = canonicalPeerKey.trim().lowercase()
        if (normKey.isNotEmpty()) {
            lastProactiveConnectByPeer[normKey] = nowMillis
        }
    }

    fun recordProactiveConnectFailure(
        canonicalPeerKey: String,
        failedMac: String? = null,
        nowMillis: Long = System.currentTimeMillis()
    ): Int {
        val normKey = canonicalPeerKey.trim().lowercase()
        if (normKey.isEmpty()) return 0
        lastProactiveConnectByPeer[normKey] = nowMillis
        failedMac?.trim()?.takeIf { it.isNotEmpty() }?.let {
            lastFailedMacByPeer[normKey] = it.uppercase()
        }
        return consecutiveConnectFailuresByPeer.compute(normKey) { _, prev ->
            ((prev ?: 0) + 1).coerceAtMost(6)
        } ?: 1
    }

    /**
     * If a peer previously failed GATT connect (e.g. status 133 on a stale RPA MAC) and BLE scan
     * now reports a different fresh MAC address, clear the failure backoff so we reconnect promptly.
     */
    fun onFreshPeerMacObserved(canonicalPeerKey: String, macAddress: String): Boolean {
        val normKey = canonicalPeerKey.trim().lowercase()
        val cleanMac = macAddress.trim().uppercase()
        if (normKey.isEmpty() || cleanMac.isEmpty()) return false
        val failedMac = lastFailedMacByPeer[normKey] ?: return false
        if (!failedMac.equals(cleanMac, ignoreCase = true)) {
            consecutiveConnectFailuresByPeer.remove(normKey)
            lastFailedMacByPeer.remove(normKey)
            lastProactiveConnectByPeer.remove(normKey)
            return true
        }
        return false
    }

    fun clearProactiveConnectCooldown(canonicalPeerKey: String) {
        val normKey = canonicalPeerKey.trim().lowercase()
        if (normKey.isNotEmpty()) {
            lastProactiveConnectByPeer.remove(normKey)
            consecutiveConnectFailuresByPeer.remove(normKey)
            lastFailedMacByPeer.remove(normKey)
        }
    }
}

/**
 * Pure, deterministic routing and offline outbox policy for hybrid BLE -> Online (`SignalingWS`)
 * chat messages and receipts (`CHAT_ENCRYPTED`, `MESSAGE_DELIVERED`, `MESSAGE_SEEN`).
 */
object HybridMessagingPolicy {
    const val INITIAL_RETRY_BACKOFF_MS = 4_000L
    const val MAX_RETRY_BACKOFF_MS = 30_000L
    const val DEFAULT_OUTBOX_MAX_AGE_MS = 7L * 24L * 60L * 60L * 1_000L
    const val PROACTIVE_BLE_CONNECT_COOLDOWN_MS = 5_000L
    const val MAX_PROACTIVE_BLE_CONNECT_BACKOFF_MS = 30_000L
    const val FIFO_BURST_PACING_DELAY_MS = 120L

    /**
     * Selects the initial delivery path for an outbound chat message or receipt:
     * 1. Prefer BLE/GATT whenever a live peer-matched GATT channel + E2EE session is ready.
     * 2. Otherwise, immediately fall back to Online (`SignalingWS`) if the peer has a valid
     *    `online_key` and the WebSocket signaling session is currently registered.
     * 3. Otherwise, hold in the durable offline outbox cache until BLE or Online becomes available.
     */
    fun selectInitialOutboundRoute(
        isBleLiveReadyForPeer: Boolean,
        hasPeerOnlineKey: Boolean,
        isSignalingRegistered: Boolean
    ): OutboundMessageRoute {
        return when {
            isBleLiveReadyForPeer -> OutboundMessageRoute.BLE_PRIMARY
            hasPeerOnlineKey && isSignalingRegistered -> OutboundMessageRoute.ONLINE_FALLBACK
            else -> OutboundMessageRoute.QUEUE_OUTBOX
        }
    }

    /**
     * Computes proactive GATT reconnect cooldown with exponential backoff after consecutive
     * failures (e.g. Android GATT status 133) so repeated failures do not spam `connectGatt`.
     */
    fun computeProactiveBleConnectCooldownMs(
        consecutiveFailures: Int,
        baseCooldownMs: Long = PROACTIVE_BLE_CONNECT_COOLDOWN_MS
    ): Long {
        if (consecutiveFailures <= 0) return baseCooldownMs
        val shift = (consecutiveFailures - 1).coerceIn(0, 3)
        val backedOff = (8_000L shl shift).coerceAtLeast(baseCooldownMs)
        return min(backedOff, MAX_PROACTIVE_BLE_CONNECT_BACKOFF_MS)
    }

    /**
     * Determines whether the outbox / BLE scan path should proactively initiate a GATT client
     * connection (`connectGatt` / `ensureEncryptedChannelReady`) to flush cached outbox messages
     * when a peer is in range or rediscovered.
     */
    fun shouldInitiateProactiveBleConnectForOutbox(
        hasPendingOutboxForPeer: Boolean,
        isBleReadyForPeer: Boolean,
        isClientConnecting: Boolean,
        isBluetoothEnabled: Boolean,
        hasDiscoveredMacOrAlias: Boolean,
        nowMillis: Long,
        lastConnectAttemptMillis: Long,
        consecutiveConnectFailures: Int = 0,
        minConnectCooldownMs: Long = computeProactiveBleConnectCooldownMs(consecutiveConnectFailures)
    ): Boolean {
        if (!hasPendingOutboxForPeer) return false
        if (!isBluetoothEnabled) return false
        if (isBleReadyForPeer || isClientConnecting) return false
        if (!hasDiscoveredMacOrAlias) return false
        if (lastConnectAttemptMillis > 0L && (nowMillis - lastConnectAttemptMillis) < minConnectCooldownMs) {
            return false
        }
        return true
    }

    /**
     * Determines whether inbound rate limiting should be enforced for an incoming BLE wire frame.
     * Valid frames from accepted or E2EE-session-verified peers (e.g. rapid FIFO outbox bursts
     * arriving after a peer re-enters range) must never be dropped by the spam rate limiter.
     */
    fun shouldApplyInboundRateLimit(
        isControlFrame: Boolean,
        isAcceptedPeer: Boolean,
        hasE2eeSession: Boolean
    ): Boolean {
        if (isControlFrame) return false
        if (isAcceptedPeer || hasE2eeSession) return false
        return true
    }

    /**
     * Exponential backoff delay for retrying unacknowledged offline outbox entries.
     */
    fun computeNextRetryDelayMs(attemptCount: Int): Long {
        val safeAttempt = attemptCount.coerceAtLeast(1)
        val shift = (safeAttempt - 1).coerceIn(0, 4)
        return min(INITIAL_RETRY_BACKOFF_MS * (1L shl shift), MAX_RETRY_BACKOFF_MS)
    }

    fun isOutboxItemExpired(
        createdAtMillis: Long,
        nowMillis: Long,
        maxAgeMs: Long = DEFAULT_OUTBOX_MAX_AGE_MS
    ): Boolean {
        if (createdAtMillis <= 0L) return false
        return (nowMillis - createdAtMillis) > maxAgeMs
    }

    /**
     * `MESSAGE_SEEN` (red ticks) must never be sent to a blocked or muted peer.
     */
    fun shouldSuppressSeenAck(
        isPeerBlocked: Boolean,
        isPeerMuted: Boolean
    ): Boolean = isPeerBlocked || isPeerMuted

    /**
     * `MESSAGE_DELIVERED` (green ticks) is still sent for muted peers, and only suppressed
     * when the peer is blocked or has blocked the local user.
     */
    fun shouldSuppressDeliveredAck(
        isPeerBlocked: Boolean
    ): Boolean = isPeerBlocked
}
