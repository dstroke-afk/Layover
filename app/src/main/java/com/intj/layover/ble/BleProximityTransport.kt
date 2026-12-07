package com.intj.layover.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.util.Base64
import com.intj.layover.crypto.EncryptedPayload
import com.intj.layover.crypto.KeyEstablishStatus
import com.intj.layover.crypto.SessionCryptoManager
import com.intj.layover.diagnostics.LayoverFileLogger
import com.intj.layover.diagnostics.SessionDiagnosticsTracker
import com.intj.layover.model.ChatMessage
import com.intj.layover.model.GenderOption
import com.intj.layover.model.ProximityTransport
import com.intj.layover.model.UserProfile
import com.intj.layover.p2p.RfcommConnectionState
import com.intj.layover.p2p.WireFrame
import com.intj.layover.p2p.WireFrameCodec
import com.intj.layover.safety.PeerRateLimiter
import com.intj.layover.ui.screens.formatMessageBubbleTimestamp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

object PeerAliasRegistry {
    private val aliasGroups = CopyOnWriteArraySet<MutableSet<String>>()
    private val macRegex = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")
    private val instanceHexRegex = Regex("^[0-9A-Fa-f]{8}$")
    private val devIdRegex = Regex("^dev_[0-9A-Za-z_-]+$", RegexOption.IGNORE_CASE)
    private val peerIdRegex = Regex("^peer_[0-9A-Za-z_-]+$", RegexOption.IGNORE_CASE)

    private fun isValidAlias(value: String?): Boolean {
        if (value == null) return false
        val trimmed = value.trim()
        return trimmed.isNotEmpty() &&
                !trimmed.equals("00000000", ignoreCase = true) &&
                !trimmed.equals("user", ignoreCase = true) &&
                !trimmed.equals("local", ignoreCase = true) &&
                !trimmed.equals("remote_peer", ignoreCase = true) &&
                !trimmed.equals("unknown_mac", ignoreCase = true) &&
                !trimmed.startsWith("Layover Peer (", ignoreCase = true)
    }

    /**
     * Returns true only for stable peer identifiers (`dev_...`, 8-hex BLE advertisement `Key`,
     * Bluetooth MAC addresses, or synthetic `peer_...` IDs), explicitly excluding raw display
     * names (`Name=...` or free-text names) so unrelated users sharing a display name never collide.
     */
    fun isStablePeerIdentifier(value: String?): Boolean {
        if (!isValidAlias(value)) return false
        val trimmed = value!!.trim()
        if (trimmed.startsWith("Name=", ignoreCase = true)) return false
        return devIdRegex.matches(trimmed) ||
                instanceHexRegex.matches(trimmed) ||
                macRegex.matches(trimmed) ||
                peerIdRegex.matches(trimmed)
    }

    private fun expandSeedWithDerivedInstanceId(raw: String): Set<String> {
        val out = linkedSetOf(raw)
        if (raw.startsWith("dev_", ignoreCase = true)) {
            val derivedInstanceHex = LayoverBlePayloadEncoder.getInstanceIdHex(raw)
            if (isValidAlias(derivedInstanceHex)) {
                out.add(derivedInstanceHex)
            }
        }
        return out
    }

    private fun extractDevIds(values: Collection<String>): Set<String> {
        return values.filter { it.startsWith("dev_", ignoreCase = true) }
            .map { it.lowercase() }
            .toSet()
    }

    private fun hasConflictingDevIds(a: Collection<String>, b: Collection<String>): Boolean {
        val devA = extractDevIds(a)
        val devB = extractDevIds(b)
        return devA.isNotEmpty() && devB.isNotEmpty() && devA.intersect(devB).isEmpty()
    }

    @Synchronized
    fun linkAliases(rawAliases: Collection<String?>) {
        val clean = linkedSetOf<String>()
        for (raw in rawAliases) {
            if (!isValidAlias(raw)) continue
            clean.addAll(expandSeedWithDerivedInstanceId(raw!!.trim()))
        }
        if (clean.isEmpty()) return

        val stableClean = clean.filter { isStablePeerIdentifier(it) }
        val overlapping = aliasGroups.filter { group ->
            if (hasConflictingDevIds(group, clean)) return@filter false
            if (stableClean.isNotEmpty()) {
                group.any { existing ->
                    isStablePeerIdentifier(existing) &&
                        stableClean.any { candidate -> existing.equals(candidate, ignoreCase = true) }
                }
            } else {
                group.any { existing -> clean.any { candidate -> existing.equals(candidate, ignoreCase = true) } }
            }
        }

        val merged = linkedSetOf<String>().apply {
            addAll(clean)
            overlapping.forEach { addAll(it) }
        }

        aliasGroups.removeAll(overlapping.toSet())
        aliasGroups.add(merged)
    }

    @Synchronized
    fun resolveAliases(identifier: String?): Set<String> {
        if (!isValidAlias(identifier)) return emptySet()
        val trimmed = identifier!!.trim()
        val seeds = expandSeedWithDerivedInstanceId(trimmed)
        val result = linkedSetOf<String>().apply { addAll(seeds) }
        val requireStableOverlap = isStablePeerIdentifier(trimmed)

        aliasGroups.filter { group ->
            if (hasConflictingDevIds(group, seeds)) return@filter false
            group.any { existing ->
                (!requireStableOverlap || isStablePeerIdentifier(existing)) &&
                    seeds.any { seed -> existing.equals(seed, ignoreCase = true) }
            }
        }.forEach { group ->
            result.addAll(group)
        }

        return result
    }

    /**
     * Resolves only stable peer identifiers (`dev_...`, BLE advertisement `Key`, MACs, `peer_...`)
     * for [identifier], strictly excluding raw display names.
     */
    @Synchronized
    fun resolveStableIdentifiers(identifier: String?): Set<String> {
        if (!isStablePeerIdentifier(identifier)) return emptySet()
        return resolveAliases(identifier)
            .filter { isStablePeerIdentifier(it) }
            .toSet()
    }

    @Synchronized
    fun resolveStableIdentifiers(identifiers: Collection<String?>): Set<String> {
        val out = linkedSetOf<String>()
        for (raw in identifiers) {
            if (!isStablePeerIdentifier(raw)) continue
            out.addAll(resolveStableIdentifiers(raw))
        }
        return out
    }

    /**
     * Matches [candidates] against [blocklist] strictly via stable identifiers (`peerId`,
     * advertisement `Key`, and rotating/known MACs). Raw display names (`Name=...` or free-text
     * names) are never used for matching, preventing false blocks across users with the same name.
     */
    @Synchronized
    fun matchesBlocklist(candidates: Collection<String?>, blocklist: Collection<String>): Boolean {
        val expandedCandidates = resolveStableIdentifiers(candidates)
        if (expandedCandidates.isEmpty()) return false
        val expandedBlocklist = resolveStableIdentifiers(blocklist)
        if (expandedBlocklist.isEmpty()) return false
        return expandedCandidates.any { cand ->
            expandedBlocklist.any { blocked -> cand.equals(blocked, ignoreCase = true) }
        }
    }

    @Synchronized
    fun resolveMacAddresses(identifier: String?): Set<String> {
        return resolveAliases(identifier)
            .filter { macRegex.matches(it) }
            .toSet()
    }

    @Synchronized
    fun areSamePeer(first: String?, second: String?): Boolean {
        if (!isValidAlias(first) || !isValidAlias(second)) return false
        if (first!!.trim().equals(second!!.trim(), ignoreCase = true)) return true
        val firstAliases = resolveAliases(first)
        val secondAliases = resolveAliases(second)
        if (hasConflictingDevIds(firstAliases, secondAliases)) return false
        val firstStable = firstAliases.filter { isStablePeerIdentifier(it) }
        val secondStable = secondAliases.filter { isStablePeerIdentifier(it) }
        if (firstStable.isNotEmpty() && secondStable.isNotEmpty()) {
            return firstStable.any { a -> secondStable.any { b -> a.equals(b, ignoreCase = true) } }
        }
        return firstAliases.any { a -> secondAliases.any { b -> a.equals(b, ignoreCase = true) } }
    }

    @Synchronized
    fun clear() {
        aliasGroups.clear()
    }
}

class BleProximityTransport(
    private val context: Context,
    private val discoveryManager: BleDiscoveryManager,
    private val bleStateController: BleStateController,
    private val gattSessionManager: GattSessionManager,
    private var currentUserProfile: UserProfile = UserProfile()
) : ProximityTransport {

    companion object {
        private const val HANDSHAKE_DEBOUNCE_MS = 3_000L
        private const val DECRYPT_RECOVERY_COOLDOWN_MS = 5_000L
        private const val MAX_CONSECUTIVE_DECRYPT_RECOVERIES = 3
        private const val RESET_RESPONSE_DEBOUNCE_MS = 2_000L
        private const val COMPACT_FALLBACK_DIM_PX = 112
        private const val COMPACT_FALLBACK_TARGET_BYTES = 6 * 1024
        internal const val MAX_CHAT_DELIVERY_ATTEMPTS = 3
        internal const val CHAT_DELIVERY_ACK_TIMEOUT_MS = 2_500L
        internal const val CHAT_DELIVERY_RETRY_ACK_TIMEOUT_MS = 3_000L
        internal const val MAX_ACCEPT_DELIVERY_ATTEMPTS = 3
        internal const val ACCEPT_FALLBACK_DELAY_MS = 700L
        internal const val MAX_DECLINE_DELIVERY_ATTEMPTS = 3
        internal const val DECLINE_FALLBACK_DELAY_MS = 250L
        internal const val CHAT_CLIENT_FRESH_GRACE_MS = 3_000L
        internal const val DISCOVERED_MAC_STALE_MS = 15_000L
        private const val POST_HOTSPOT_CLEANUP_DEBOUNCE_MS = 1_500L

        /**
         * Pure-coroutine coordinator for reliable outbound `CHAT_ENCRYPTED` delivery:
         * - Attempt 1 prefers ATT-acknowledged `CLIENT_WRITE` when available (still allowing
         *   immediate `SERVER_NOTIFY` when server-only) and uses `BOTH_IF_AVAILABLE` if no live
         *   session explicitly matches any of the peer's known aliases/MACs yet.
         * - Monitors for remote `MESSAGE_DELIVERED` / `MESSAGE_SEEN` acknowledgement.
         * - If a notification-routed (or otherwise unacknowledged) `CHAT_ENCRYPTED` frame receives
         *   no delivery ACK within [initialAckTimeoutMs], proactively triggers
         *   [refreshPeerChannelForRetry] (pruning stale server subscribers, scanning for rotated
         *   RPA MACs, opening an ATT-acknowledged `CLIENT_WRITE` link, and confirming E2EE),
         *   re-encrypts with the current E2EE session key, and retries with the same [msgId]
         *   (idempotently deduplicated on the receiver) up to [maxAttempts] times.
         */
        internal suspend fun deliverOutgoingChatMessageWithFallback(
            msgId: String,
            peerId: String,
            text: String,
            localPeerIdProvider: () -> String,
            isPeerBlocked: () -> Boolean,
            isAcknowledged: () -> Boolean,
            awaitAckOrTimeout: suspend (timeoutMs: Long) -> Boolean,
            inspectRouteState: () -> Triple<GattOutboundRoutePlan, Boolean, Boolean>,
            proactivelyEnsureClientLink: () -> Unit,
            refreshPeerChannelForRetry: suspend (preferFreshClientReconnect: Boolean) -> Boolean,
            encryptTextForPeer: (String) -> EncryptedPayload?,
            sendFrameWithRoute: (rawWireFrame: String, routePreference: GattRoutePreference) -> Boolean,
            maxAttempts: Int = MAX_CHAT_DELIVERY_ATTEMPTS,
            initialAckTimeoutMs: Long = CHAT_DELIVERY_ACK_TIMEOUT_MS,
            retryAckTimeoutMs: Long = CHAT_DELIVERY_RETRY_ACK_TIMEOUT_MS,
            nowMillisProvider: () -> Long = { System.currentTimeMillis() },
            logInfo: (String) -> Unit = { LayoverFileLogger.log(it) },
            logError: (String, Throwable?) -> Unit = { msg, err -> LayoverFileLogger.logError(msg, err) }
        ): Boolean {
            val totalAttempts = maxAttempts.coerceAtLeast(1)
            var lastAttemptPrimaryRoute = GattOutboundRoute.NONE

            for (attempt in 1..totalAttempts) {
                if (!currentCoroutineContext().isActive || isAcknowledged()) {
                    return isAcknowledged()
                }
                if (isPeerBlocked()) {
                    logInfo("Aborted chat delivery retry for msgId=$msgId: peerId=$peerId is blocked.")
                    return false
                }

                if (attempt >= 2) {
                    val preferFreshClient = lastAttemptPrimaryRoute == GattOutboundRoute.CLIENT_WRITE
                    logInfo(
                        "Outgoing CHAT_ENCRYPTED(msgId=$msgId) not acknowledged after attempt ${attempt - 1} " +
                            "(lastPrimary=$lastAttemptPrimaryRoute); refreshing GATT channel for CLIENT_WRITE fallback " +
                            "(attempt $attempt/$totalAttempts, preferFreshClient=$preferFreshClient)."
                    )
                    refreshPeerChannelForRetry(preferFreshClient)
                    if (!currentCoroutineContext().isActive || isAcknowledged()) {
                        return isAcknowledged()
                    }
                    if (isPeerBlocked()) {
                        return false
                    }
                }

                val (routePlan, hasReadyClientForPeer, readyForPeer) = inspectRouteState()
                val routePref = GattSessionManager.selectChatRoutePreference(
                    attempt = attempt,
                    hasReadyClientRoute = hasReadyClientForPeer || routePlan.primary == GattOutboundRoute.CLIENT_WRITE,
                    readyForPeer = readyForPeer
                )
                lastAttemptPrimaryRoute = routePlan.primary

                val encryptedPayload = encryptTextForPeer(text)
                if (encryptedPayload == null) {
                    logError(
                        "Failed to encrypt CHAT_ENCRYPTED(msgId=$msgId) for peerId=$peerId on attempt $attempt/$totalAttempts.",
                        null
                    )
                    if (attempt == 1 && !readyForPeer && !hasReadyClientForPeer) {
                        proactivelyEnsureClientLink()
                    }
                    if (attempt == totalAttempts) {
                        return false
                    }
                    if (awaitAckOrTimeout(initialAckTimeoutMs.coerceAtMost(1_000L))) {
                        return true
                    }
                    continue
                }

                val localId = localPeerIdProvider().ifBlank { "user" }
                val wirePayload = WireFrameCodec.encodeChatEncrypted(
                    msgId = msgId,
                    senderId = localId,
                    timestamp = nowMillisProvider(),
                    payload = encryptedPayload
                )
                val sent = sendFrameWithRoute(wirePayload, routePref)
                logInfo(
                    "Sent CHAT_ENCRYPTED(msgId=$msgId) attempt $attempt/$totalAttempts -> peerId=$peerId, " +
                        "pref=$routePref, primary=${routePlan.primary}, fallback=${routePlan.fallback}, " +
                        "readyForPeer=$readyForPeer, hasReadyClient=$hasReadyClientForPeer, sent=$sent"
                )

                // If attempt 1 has no live/subscribed route explicitly matching the peer's aliases/MACs
                // and no ready client route, proactively initiate a GATT Client connection right away
                // so CLIENT_WRITE is already coming up while awaiting any SERVER_NOTIFY ACK.
                if (attempt == 1 && !readyForPeer && !hasReadyClientForPeer) {
                    logInfo(
                        "sendMessage(msgId=$msgId) has no live peer-matched GATT session (primary=${routePlan.primary}, " +
                            "fallback=${routePlan.fallback}); proactively starting CLIENT_WRITE connect."
                    )
                    proactivelyEnsureClientLink()
                }

                val waitMs = if (attempt == 1) initialAckTimeoutMs else retryAckTimeoutMs
                if (awaitAckOrTimeout(waitMs) || isAcknowledged()) {
                    return true
                }
            }

            if (!isAcknowledged()) {
                logInfo(
                    "Outgoing CHAT_ENCRYPTED(msgId=$msgId) remained unacknowledged after $totalAttempts attempts for peerId=$peerId."
                )
            }
            return isAcknowledged()
        }

        /**
         * Pure-coroutine coordinator for reliable outbound `CONNECTION_ACCEPT` delivery:
         * - Attempt 1 prunes stale GATT server subscribers, inspects route state, and sends
         *   `CONNECTION_ACCEPT` immediately (typically `BOTH_IF_AVAILABLE`).
         * - If Attempt 1 succeeded over a live, peer-matched `CLIENT_WRITE` route, returns
         *   immediately without redundant retries.
         * - If Attempt 1 fell back to a potentially stale/unacknowledged `SERVER_NOTIFY`-only route
         *   (e.g., after a `LocalOnlyHotspot` photo transfer and BLE RPA MAC rotations) or failed,
         *   refreshes/connects a fresh ATT-acknowledged `CLIENT_WRITE` channel (scanning for rotated
         *   RPA MACs when needed) and resends `CONNECTION_ACCEPT` over `PREFER_CLIENT` unless the
         *   peer has already shown post-accept inbound activity.
         */
        internal suspend fun deliverConnectionAcceptWithFallback(
            peerId: String,
            acceptFrame: String,
            isPeerBlocked: () -> Boolean,
            hasPeerRespondedSinceAccept: () -> Boolean,
            pruneStaleSubscribers: () -> Unit,
            inspectRouteState: () -> Triple<GattOutboundRoutePlan, Boolean, Boolean>,
            refreshClientChannelForAccept: suspend (preferFreshClientReconnect: Boolean) -> Boolean,
            sendAcceptFrameWithRoute: (rawWireFrame: String, routePreference: GattRoutePreference) -> Boolean,
            onAcceptFrameDispatched: () -> Unit = {},
            maxAttempts: Int = MAX_ACCEPT_DELIVERY_ATTEMPTS,
            fallbackDelayMs: Long = ACCEPT_FALLBACK_DELAY_MS,
            logInfo: (String) -> Unit = { LayoverFileLogger.log(it) }
        ): Boolean {
            val totalAttempts = maxAttempts.coerceAtLeast(1)
            var anySendSucceeded = false
            var lastAttemptPrimaryRoute = GattOutboundRoute.NONE

            for (attempt in 1..totalAttempts) {
                if (!currentCoroutineContext().isActive) return anySendSucceeded
                if (isPeerBlocked()) {
                    logInfo("Aborted CONNECTION_ACCEPT delivery for peerId=$peerId: peer is blocked.")
                    return false
                }
                if (attempt >= 2) {
                    if (hasPeerRespondedSinceAccept()) {
                        logInfo(
                            "CONNECTION_ACCEPT for peerId=$peerId confirmed by post-accept inbound traffic; " +
                                "skipping fallback attempt $attempt."
                        )
                        return true
                    }
                    if (fallbackDelayMs > 0L && anySendSucceeded) {
                        delay(fallbackDelayMs)
                        if (!currentCoroutineContext().isActive || hasPeerRespondedSinceAccept()) {
                            return true
                        }
                    }
                    val preferFreshClient = lastAttemptPrimaryRoute == GattOutboundRoute.CLIENT_WRITE
                    logInfo(
                        "CONNECTION_ACCEPT for peerId=$peerId needs reliable CLIENT_WRITE fallback " +
                            "(attempt $attempt/$totalAttempts, lastPrimary=$lastAttemptPrimaryRoute, " +
                            "preferFreshClient=$preferFreshClient); refreshing GATT client channel."
                    )
                    refreshClientChannelForAccept(preferFreshClient)
                    if (!currentCoroutineContext().isActive || isPeerBlocked()) {
                        return anySendSucceeded && !isPeerBlocked()
                    }
                    if (hasPeerRespondedSinceAccept()) {
                        return true
                    }
                } else {
                    pruneStaleSubscribers()
                }

                val (routePlan, hasReadyClientForPeer, readyForPeer) = inspectRouteState()
                lastAttemptPrimaryRoute = routePlan.primary
                val routePref = if (attempt == 1) {
                    GattRoutePreference.BOTH_IF_AVAILABLE
                } else {
                    GattRoutePreference.PREFER_CLIENT
                }
                val sent = sendAcceptFrameWithRoute(acceptFrame, routePref)
                if (sent) {
                    anySendSucceeded = true
                    onAcceptFrameDispatched()
                }
                val needsFallback = ConnectionRequestPolicy.needsClientFallbackForAccept(
                    primaryRoute = routePlan.primary,
                    fallbackRoute = routePlan.fallback,
                    hasReadyClientForPeer = hasReadyClientForPeer,
                    isReadyForPeer = readyForPeer,
                    initialSendSucceeded = sent
                )
                logInfo(
                    "CONNECTION_ACCEPT attempt $attempt/$totalAttempts -> peerId=$peerId, " +
                        "routePref=$routePref, primary=${routePlan.primary}, fallback=${routePlan.fallback}, " +
                        "hasReadyClientForPeer=$hasReadyClientForPeer, readyForPeer=$readyForPeer, " +
                        "sent=$sent, needsClientFallback=$needsFallback"
                )
                if (!needsFallback) {
                    return true
                }
            }

            if (anySendSucceeded) {
                logInfo(
                    "CONNECTION_ACCEPT for peerId=$peerId completed fallback attempts without confirmed CLIENT_WRITE " +
                        "(server/notify attempt succeeded)."
                )
            }
            return anySendSucceeded
        }

        /**
         * Pure-coroutine coordinator for reliable outbound `CONNECTION_DECLINE` delivery:
         * - Attempt 1 prunes stale GATT server subscribers, inspects route state, and sends
         *   `CONNECTION_DECLINE` with `BOTH_IF_AVAILABLE`.
         * - If Attempt 1 succeeded over a live, peer-matched `CLIENT_WRITE` route, returns
         *   immediately without redundant retries.
         * - If Attempt 1 only had `SERVER_NOTIFY` (`fallback=NONE` / `clientMac=null`) or failed
         *   (e.g., after a `LocalOnlyHotspot` DP transfer and BLE RPA MAC rotation), proactively
         *   establishes/refreshes an ATT-acknowledged `CLIENT_WRITE` connection to the peer's
         *   latest discovered MAC and resends `CONNECTION_DECLINE` over `BOTH_IF_AVAILABLE`
         *   (`CLIENT_WRITE` + `SERVER_NOTIFY`).
         */
        internal suspend fun deliverConnectionDeclineWithFallback(
            peerId: String,
            declineFrame: String,
            isPeerBlocked: () -> Boolean,
            pruneStaleSubscribers: () -> Unit,
            inspectRouteState: () -> Triple<GattOutboundRoutePlan, Boolean, Boolean>,
            refreshClientChannelForDecline: suspend (preferFreshClientReconnect: Boolean) -> Boolean,
            sendDeclineFrameWithRoute: (rawWireFrame: String, routePreference: GattRoutePreference) -> Boolean,
            onDeclineFrameDispatched: () -> Unit = {},
            maxAttempts: Int = MAX_DECLINE_DELIVERY_ATTEMPTS,
            fallbackDelayMs: Long = DECLINE_FALLBACK_DELAY_MS,
            logInfo: (String) -> Unit = { LayoverFileLogger.log(it) }
        ): Boolean {
            val totalAttempts = maxAttempts.coerceAtLeast(1)
            var anySendSucceeded = false
            var lastAttemptPrimaryRoute = GattOutboundRoute.NONE

            for (attempt in 1..totalAttempts) {
                if (!currentCoroutineContext().isActive) return anySendSucceeded
                if (isPeerBlocked()) {
                    logInfo("Aborted CONNECTION_DECLINE delivery for peerId=$peerId: peer is blocked.")
                    return false
                }
                if (attempt >= 2) {
                    if (fallbackDelayMs > 0L && anySendSucceeded) {
                        delay(fallbackDelayMs)
                        if (!currentCoroutineContext().isActive || isPeerBlocked()) {
                            return !isPeerBlocked()
                        }
                    }
                    val preferFreshClient = lastAttemptPrimaryRoute == GattOutboundRoute.CLIENT_WRITE
                    logInfo(
                        "CONNECTION_DECLINE for peerId=$peerId needs reliable CLIENT_WRITE fallback " +
                            "(attempt $attempt/$totalAttempts, lastPrimary=$lastAttemptPrimaryRoute, " +
                            "preferFreshClient=$preferFreshClient); refreshing GATT client channel."
                    )
                    refreshClientChannelForDecline(preferFreshClient)
                    if (!currentCoroutineContext().isActive || isPeerBlocked()) {
                        return anySendSucceeded && !isPeerBlocked()
                    }
                } else {
                    pruneStaleSubscribers()
                }

                val (routePlan, hasReadyClientForPeer, readyForPeer) = inspectRouteState()
                lastAttemptPrimaryRoute = routePlan.primary
                val routePref = GattRoutePreference.BOTH_IF_AVAILABLE
                val sent = sendDeclineFrameWithRoute(declineFrame, routePref)
                if (sent) {
                    anySendSucceeded = true
                    onDeclineFrameDispatched()
                }
                val needsFallback = ConnectionRequestPolicy.needsClientFallbackForDecline(
                    primaryRoute = routePlan.primary,
                    fallbackRoute = routePlan.fallback,
                    hasReadyClientForPeer = hasReadyClientForPeer,
                    isReadyForPeer = readyForPeer,
                    initialSendSucceeded = sent
                )
                logInfo(
                    "CONNECTION_DECLINE attempt $attempt/$totalAttempts -> peerId=$peerId, " +
                        "routePref=$routePref, primary=${routePlan.primary}, fallback=${routePlan.fallback}, " +
                        "hasReadyClientForPeer=$hasReadyClientForPeer, readyForPeer=$readyForPeer, " +
                        "sent=$sent, needsClientFallback=$needsFallback"
                )
                if (!needsFallback) {
                    return true
                }
            }

            if (anySendSucceeded) {
                logInfo(
                    "CONNECTION_DECLINE for peerId=$peerId completed fallback attempts without confirmed CLIENT_WRITE " +
                        "(server/notify attempt succeeded)."
                )
            }
            return anySendSucceeded
        }

        /**
         * Ensures raw avatar bytes fit safely within BLE GATT avatar & PROFILE_SYNC wire limits,
         * downscaling oversized legacy avatars to a compact JPEG when Android's Bitmap APIs are available.
         */
        fun ensureCompactBleAvatarBytes(rawBytes: ByteArray?): ByteArray? {
            if (rawBytes == null || rawBytes.isEmpty()) return null
            if (rawBytes.size <= GattSessionManager.MAX_BLE_COMPACT_AVATAR_TRANSFER_BYTES) {
                return rawBytes
            }
            return runCatching {
                val decoded = android.graphics.BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
                    ?: return@runCatching null
                val scaled = android.graphics.Bitmap.createScaledBitmap(
                    decoded,
                    COMPACT_FALLBACK_DIM_PX,
                    COMPACT_FALLBACK_DIM_PX,
                    true
                )
                try {
                    val qualities = intArrayOf(82, 72, 60, 48, 36)
                    for (q in qualities) {
                        val out = java.io.ByteArrayOutputStream()
                        scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, q, out)
                        val bytes = out.toByteArray()
                        if (bytes.isNotEmpty() && bytes.size <= COMPACT_FALLBACK_TARGET_BYTES) {
                            return@runCatching bytes
                        }
                    }
                    val out = java.io.ByteArrayOutputStream()
                    scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 40, out)
                    out.toByteArray().takeIf { it.isNotEmpty() && it.size <= GattSessionManager.MAX_BLE_COMPACT_AVATAR_TRANSFER_BYTES }
                } finally {
                    if (scaled !== decoded) scaled.recycle()
                    decoded.recycle()
                }
            }.getOrNull()
        }

        fun resolveTransferableCompactAvatarBytes(profile: UserProfile): ByteArray? {
            val compact = profile.compactTransferAvatarBytes?.takeIf { it.isNotEmpty() }
            if (compact != null) {
                return ensureCompactBleAvatarBytes(compact)
            }
            val display = profile.avatarBytes?.takeIf { it.isNotEmpty() }
            return ensureCompactBleAvatarBytes(display)
        }
    }

    private val scope = CoroutineScope(Dispatchers.Default + Job())

    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter

    private val sessionCryptoManager = SessionCryptoManager()
    private val rateLimiter = PeerRateLimiter()

    val diagnosticsTracker = SessionDiagnosticsTracker()

    var onMissingPermissions: (() -> Unit)? = null

    private val activeAcceptDeliveryJobs = ConcurrentHashMap<String, Job>()
    private val activeDeclineDeliveryJobs = ConcurrentHashMap<String, Job>()
    private val lastInboundPeerActivityMs = ConcurrentHashMap<String, Long>()

    private fun recordInboundPeerActivity(vararg identifiers: String?) {
        val now = System.currentTimeMillis()
        val aliases = collectPeerAliases(*identifiers)
        aliases.forEach { alias ->
            lastInboundPeerActivityMs[alias.lowercase()] = now
        }
    }

    private fun hasInboundPeerActivitySince(peerAliases: Set<String>, sinceMs: Long): Boolean {
        return peerAliases.any { alias ->
            val lastTs = lastInboundPeerActivityMs[alias.lowercase()] ?: 0L
            lastTs > sinceMs
        }
    }

    private var blockedPeerIds: Set<String> = emptySet()
    private var mutedPeerIds: Set<String> = emptySet()

    @Volatile
    var onBleChatDeliveryFallbackNeeded: ((peerId: String, msgId: String, text: String) -> Unit)? = null

    @Volatile
    var onBleSessionReadyForPeer: ((peerId: String?) -> Unit)? = null

    @Volatile
    var onClientConnectFailedForOutbox: ((peerId: String?, failedMac: String?, status: Int) -> Unit)? = null

    @Volatile
    var isPeerAcceptedProvider: ((aliases: Collection<String>) -> Boolean)? = null

    private val _incomingMessagesFlow = MutableSharedFlow<Pair<String, ChatMessage>>(extraBufferCapacity = 32)
    val incomingMessagesFlow: SharedFlow<Pair<String, ChatMessage>> = _incomingMessagesFlow.asSharedFlow()

    private val _incomingMessageDeletesFlow = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 32)
    val incomingMessageDeletesFlow: SharedFlow<Pair<String, String>> = _incomingMessageDeletesFlow.asSharedFlow()

    private val _outgoingMessageSentFlow = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val outgoingMessageSentFlow: SharedFlow<String> = _outgoingMessageSentFlow.asSharedFlow()

    private val _incomingMessageDeliveredFlow = MutableSharedFlow<Pair<String, List<String>>>(extraBufferCapacity = 64)
    val incomingMessageDeliveredFlow: SharedFlow<Pair<String, List<String>>> = _incomingMessageDeliveredFlow.asSharedFlow()

    private val _incomingMessageSeenFlow = MutableSharedFlow<Pair<String, List<String>>>(extraBufferCapacity = 64)
    val incomingMessageSeenFlow: SharedFlow<Pair<String, List<String>>> = _incomingMessageSeenFlow.asSharedFlow()

    private val _incomingConnectionRequestFlow = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 16)
    val incomingConnectionRequestFlow: SharedFlow<Pair<String, String>> = _incomingConnectionRequestFlow.asSharedFlow()

    private val _incomingConnectionAcceptFlow = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val incomingConnectionAcceptFlow: SharedFlow<String> = _incomingConnectionAcceptFlow.asSharedFlow()

    private val _incomingConnectionDeclineFlow = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val incomingConnectionDeclineFlow: SharedFlow<String> = _incomingConnectionDeclineFlow.asSharedFlow()

    private val _incomingPeerBlockStateFlow = MutableSharedFlow<Pair<String, Boolean>>(extraBufferCapacity = 16)
    val incomingPeerBlockStateFlow: SharedFlow<Pair<String, Boolean>> = _incomingPeerBlockStateFlow.asSharedFlow()

    private val _incomingPeerPresenceFlow = MutableSharedFlow<Triple<String, Boolean, Long>>(extraBufferCapacity = 32)
    val incomingPeerPresenceFlow: SharedFlow<Triple<String, Boolean, Long>> = _incomingPeerPresenceFlow.asSharedFlow()

    private val _incomingProfileSyncFlow = MutableSharedFlow<WireFrame.ProfileSync>(extraBufferCapacity = 16)
    val incomingProfileSyncFlow: SharedFlow<WireFrame.ProfileSync> = _incomingProfileSyncFlow.asSharedFlow()

    var onPeerProfileUpdated: ((
        peerId: String,
        displayName: String?,
        gender: GenderOption?,
        age: Int?,
        avatarBytes: ByteArray?
    ) -> Unit)? = null

    var onIncomingPhotoWireFrame: ((senderPeerId: String, frame: WireFrame) -> Unit)? = null
    var onSendPhotoRequested: ((peerId: String, uriString: String) -> Unit)? = null
    var onDownloadPhotoRequested: ((peerId: String, transferId: String) -> Unit)? = null
    var onDownloadPeerDpRequested: ((peerId: String, avatarDigest: String) -> Unit)? = null
    var onCancelPhotoRequested: ((transferId: String) -> Unit)? = null
    var onDeleteMessageForMeRequested: ((peerId: String, msgId: String) -> Unit)? = null
    var onDeleteMessageForEveryoneRequested: ((peerId: String, msgId: String) -> Unit)? = null

    private val _e2eeSessionReadyFlow = MutableSharedFlow<String>(extraBufferCapacity = 16)

    fun isEncryptedChannelReadyForPeer(peerId: String): Boolean {
        val peerAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
        val channelReady = gattSessionManager.isReadyForPeer(peerAliases) || gattSessionManager.hasReadyChannel()
        if (!channelReady) return false
        return sessionCryptoManager.hasSessionForPeer(peerAliases) &&
            !sessionCryptoManager.needsReconnectConfirmation(peerAliases)
    }

    /**
     * Ensures both the GATT transport link and E2EE key exchange are established for [peerId]
     * before encrypting/sending photo frames, initiating connection and handshake automatically
     * instead of requiring a manual text message first.
     */
    suspend fun ensureEncryptedChannelReady(
        peerId: String,
        timeoutMs: Long = 12_000L
    ): Boolean {
        if (isPeerIdentifierBlocked(peerId, activePeerId, lastGattMac)) {
            diagnosticsTracker.incrementBlockedDrops()
            return false
        }
        if (peerId.isNotBlank()) {
            activePeerId = peerId
            linkOutboundPeerAliases(peerId)
        }
        if (isEncryptedChannelReadyForPeer(peerId)) {
            return true
        }

        val initialAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
        val initialChannelReady = gattSessionManager.isReadyForPeer(initialAliases) || gattSessionManager.hasReadyChannel()
        val initialHasSession = sessionCryptoManager.hasSessionForPeer(initialAliases)
        val initialNeedsConfirm = sessionCryptoManager.needsReconnectConfirmation(initialAliases)

        LayoverFileLogger.log(
            "ensureEncryptedChannelReady: establishing GATT/E2EE for peerId=$peerId " +
                "(channelReady=$initialChannelReady, hasSession=$initialHasSession, needsConfirm=$initialNeedsConfirm, " +
                "clientConnecting=${gattSessionManager.isClientConnecting()})"
        )

        if (!initialChannelReady && !gattSessionManager.isClientConnecting() && peerId.isNotBlank()) {
            connectGattDevice(peerId)
        } else if (initialChannelReady) {
            if (!initialHasSession) {
                synchronized(handshakeLock) { hasSentKeyExchange = false }
            }
            initiateE2eeHandshake(isReset = false)
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        var lastConnectAttemptMs = System.currentTimeMillis()
        while (System.currentTimeMillis() < deadline) {
            if (isEncryptedChannelReadyForPeer(peerId)) {
                LayoverFileLogger.log("ensureEncryptedChannelReady: GATT & E2EE ready for peerId=$peerId")
                return true
            }

            val peerAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
            val channelReady = gattSessionManager.isReadyForPeer(peerAliases) || gattSessionManager.hasReadyChannel()
            if (channelReady) {
                if (!sessionCryptoManager.hasSessionForPeer(peerAliases) ||
                    sessionCryptoManager.needsReconnectConfirmation(peerAliases)
                ) {
                    initiateE2eeHandshake(isReset = false)
                }
            } else if (!gattSessionManager.isClientConnecting() &&
                peerId.isNotBlank() &&
                System.currentTimeMillis() - lastConnectAttemptMs >= 2_500L
            ) {
                lastConnectAttemptMs = System.currentTimeMillis()
                connectGattDevice(peerId)
            }

            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
            withTimeoutOrNull(minOf(250L, remaining)) {
                _e2eeSessionReadyFlow.first()
            }
        }

        val ready = isEncryptedChannelReadyForPeer(peerId)
        if (!ready) {
            LayoverFileLogger.logError(
                "ensureEncryptedChannelReady: timed out after ${timeoutMs}ms for peerId=$peerId " +
                    "(channelReady=${gattSessionManager.hasReadyChannel()}, e2eeEstablished=$isE2eeEstablished)"
            )
        }
        return ready
    }

    fun encryptKeyBytesForPeer(peerId: String, keyBytes: ByteArray): EncryptedPayload? {
        if (peerId.isNotBlank()) {
            linkOutboundPeerAliases(peerId)
        }
        val aliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
        return sessionCryptoManager.encryptBytes(keyBytes, aliases)
    }

    fun decryptKeyBytesFromPeer(peerId: String, payload: EncryptedPayload): ByteArray? {
        if (peerId.isNotBlank()) {
            linkOutboundPeerAliases(peerId)
        }
        val aliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
        return sessionCryptoManager.decryptBytes(payload, aliases)
    }

    /**
     * Proactively refreshes the GATT client link to [peerId] when a critical frame (such as
     * `CHAT_ENCRYPTED`, `PHOTO_PREVIEW`, or `PHOTO_DOWNLOAD_REQUEST`) received no
     * acknowledgement/response across existing routes.
     *
     * Crucially:
     * - Prunes any stale post-hotspot GATT Server subscribers before inspecting routes.
     * - When the sender only has a GATT Server route (`CLIENT_WRITE` unavailable) or no live
     *   client matching the peer's aliases/MACs, scans briefly if needed for rotated RPA MACs,
     *   initiates an ATT-acknowledged GATT Client connection, and waits up to [timeoutMs] for
     *   `CLIENT_WRITE` + E2EE to actually come up instead of returning immediately on a stale
     *   `SERVER_NOTIFY` link.
     */
    suspend fun refreshPeerGattChannelForRetry(
        peerId: String,
        timeoutMs: Long = 5_000L,
        preferFreshClientReconnect: Boolean = false
    ): Boolean {
        if (isPeerIdentifierBlocked(peerId, activePeerId, lastGattMac)) {
            diagnosticsTracker.incrementBlockedDrops()
            return false
        }
        if (peerId.isNotBlank()) {
            activePeerId = peerId
            linkOutboundPeerAliases(peerId)
        }
        gattSessionManager.pruneStaleServerSubscribers("refreshPeerGattChannelForRetry")
        val peerAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
        val plan = gattSessionManager.inspectOutboundRoutePlan(peerAliases, GattRoutePreference.PREFER_CLIENT)
        val hasReadyClientForPeer = gattSessionManager.hasReadyClientForPeer(peerAliases)
        val hasAnyClientRoute = plan.primary == GattOutboundRoute.CLIENT_WRITE ||
            plan.fallback == GattOutboundRoute.CLIENT_WRITE
        val clientRecentlyReady = (System.currentTimeMillis() - gattSessionManager.lastClientReadyTimestampMs()) < CHAT_CLIENT_FRESH_GRACE_MS
        LayoverFileLogger.log(
            "refreshPeerGattChannelForRetry: peerId=$peerId, currentPrimary=${plan.primary}, " +
                "currentFallback=${plan.fallback}, hasAnyClientRoute=$hasAnyClientRoute, " +
                "hasReadyClientForPeer=$hasReadyClientForPeer, clientRecentlyReady=$clientRecentlyReady, " +
                "preferFreshClientReconnect=$preferFreshClientReconnect"
        )

        var waitingForClientUpgrade = false
        if (peerId.isNotBlank() && (!hasAnyClientRoute || !hasReadyClientForPeer)) {
            if (!gattSessionManager.isClientConnecting()) {
                // Open a fresh GATT Client connection (scanning briefly if cached MAC is stale/failed)
                // so retries can deliver via ATT-acknowledged CLIENT_WRITE.
                connectGattDeviceWithFreshScanIfNeeded(peerId, failedMac = lastFailedClientMac)
            }
            waitingForClientUpgrade = true
        } else if (peerId.isNotBlank() &&
            !clientRecentlyReady &&
            (preferFreshClientReconnect ||
                (plan.primary == GattOutboundRoute.CLIENT_WRITE && plan.fallback == GattOutboundRoute.NONE))
        ) {
            val currentClientMac = gattSessionManager.activeClientMacAddress() ?: lastGattMac
            connectGattDeviceWithFreshScanIfNeeded(peerId, failedMac = currentClientMac)
            waitingForClientUpgrade = true
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        if (waitingForClientUpgrade) {
            while (System.currentTimeMillis() < deadline) {
                val updatedAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
                val updatedPlan = gattSessionManager.inspectOutboundRoutePlan(
                    updatedAliases,
                    GattRoutePreference.PREFER_CLIENT
                )
                if (updatedPlan.primary == GattOutboundRoute.CLIENT_WRITE &&
                    isEncryptedChannelReadyForPeer(peerId)
                ) {
                    LayoverFileLogger.log(
                        "refreshPeerGattChannelForRetry: upgraded to ATT-acknowledged CLIENT_WRITE for peerId=$peerId"
                    )
                    return true
                }
                if (!gattSessionManager.isClientConnecting() &&
                    updatedPlan.primary != GattOutboundRoute.CLIENT_WRITE
                ) {
                    break
                }
                val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
                delay(minOf(150L, remaining))
            }
        }

        val remainingForE2ee = (deadline - System.currentTimeMillis()).coerceAtLeast(1_500L)
        return ensureEncryptedChannelReady(peerId, timeoutMs = remainingForE2ee)
    }

    /**
     * Refreshes or establishes an ATT-acknowledged `CLIENT_WRITE` channel for plaintext control
     * frames such as `CONNECTION_ACCEPT` (which do not need to wait on E2EE session completion).
     */
    private suspend fun refreshClientLinkForControlFrame(
        peerId: String,
        timeoutMs: Long = 4_000L,
        preferFreshClientReconnect: Boolean = false
    ): Boolean {
        if (isPeerIdentifierBlocked(peerId, activePeerId, lastGattMac)) {
            diagnosticsTracker.incrementBlockedDrops()
            return false
        }
        if (peerId.isNotBlank()) {
            activePeerId = peerId
            linkOutboundPeerAliases(peerId)
        }
        gattSessionManager.pruneStaleServerSubscribers("refreshClientLinkForControlFrame")
        val peerAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
        val plan = gattSessionManager.inspectOutboundRoutePlan(peerAliases, GattRoutePreference.PREFER_CLIENT)
        val hasReadyClientForPeer = gattSessionManager.hasReadyClientForPeer(peerAliases)
        val hasAnyClientRoute = plan.primary == GattOutboundRoute.CLIENT_WRITE ||
            plan.fallback == GattOutboundRoute.CLIENT_WRITE

        if (peerId.isNotBlank() && (!hasAnyClientRoute || !hasReadyClientForPeer || preferFreshClientReconnect)) {
            val failedOrCurrentMac = if (preferFreshClientReconnect) {
                gattSessionManager.activeClientMacAddress() ?: lastFailedClientMac ?: lastGattMac
            } else {
                lastFailedClientMac
            }
            if (!gattSessionManager.isClientConnecting()) {
                connectGattDeviceWithFreshScanIfNeeded(peerId, failedMac = failedOrCurrentMac)
            }
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val updatedAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
            val updatedPlan = gattSessionManager.inspectOutboundRoutePlan(
                updatedAliases,
                GattRoutePreference.PREFER_CLIENT
            )
            if (updatedPlan.primary == GattOutboundRoute.CLIENT_WRITE &&
                gattSessionManager.hasReadyClientForPeer(updatedAliases)
            ) {
                if (!sessionCryptoManager.hasSessionForPeer(updatedAliases)) {
                    initiateE2eeHandshake(isReset = false)
                }
                LayoverFileLogger.log(
                    "refreshClientLinkForControlFrame: ready ATT-acknowledged CLIENT_WRITE for peerId=$peerId"
                )
                return true
            }
            if (!gattSessionManager.isClientConnecting() &&
                updatedPlan.primary != GattOutboundRoute.CLIENT_WRITE
            ) {
                break
            }
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
            delay(minOf(150L, remaining))
        }
        val finalAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
        val finalPlan = gattSessionManager.inspectOutboundRoutePlan(finalAliases, GattRoutePreference.PREFER_CLIENT)
        return finalPlan.primary == GattOutboundRoute.CLIENT_WRITE
    }

    /**
     * Invoked right after a `LocalOnlyHotspot` photo/DP transfer finishes or tears down.
     * Clears stale GATT Server notification subscribers that may have dropped silently during
     * Wi-Fi/BLE coexistence and ensures BLE scan/advertise + GATT Server are active so rotated
     * RPA MACs are rediscovered promptly without blocking outbound `CHAT_ENCRYPTED` writes.
     */
    @SuppressLint("MissingPermission")
    fun onPostHotspotCleanup(peerId: String? = null) {
        val now = System.currentTimeMillis()
        if (now - lastPostHotspotCleanupMs < POST_HOTSPOT_CLEANUP_DEBOUNCE_MS) {
            return
        }
        lastPostHotspotCleanupMs = now

        val prunedCount = gattSessionManager.pruneStaleServerSubscribers("post_hotspot_cleanup")
        if (BlePermissionHelper.hasAllRequiredPermissions(context) && bluetoothAdapter?.isEnabled == true) {
            gattSessionManager.startServer()
            if (!gattSessionManager.isClientConnecting()) {
                resumeScanningIfEligible(forceRestart = true)
            }
            if (currentUserProfile.isVisibleToNearby) {
                discoveryManager.startAdvertising(currentUserProfile)
            }
        }

        val targetId = peerId?.takeIf { it.isNotBlank() } ?: activePeerId
        val aliases = collectPeerAliases(targetId, activePeerId, lastGattMac)
        val plan = gattSessionManager.inspectOutboundRoutePlan(aliases, GattRoutePreference.PREFER_CLIENT)
        LayoverFileLogger.log(
            "Post-hotspot BLE/GATT recovery completed: peerId=$targetId, prunedStaleServerSubscribers=$prunedCount, " +
                "primary=${plan.primary}, fallback=${plan.fallback}, readyForPeer=${gattSessionManager.isReadyForPeer(aliases)}"
        )
        if (gattSessionManager.hasReadyChannel()) {
            flushPendingRetries()
        }
    }

    fun sendPhotoWireFrame(
        targetPeerId: String,
        rawWireFrame: String,
        routePreference: GattRoutePreference = GattRoutePreference.AUTO
    ): Boolean {
        if (isPeerIdentifierBlocked(targetPeerId, activePeerId, lastGattMac)) {
            diagnosticsTracker.incrementBlockedDrops()
            return false
        }
        if (targetPeerId.isNotBlank()) {
            activePeerId = targetPeerId
            linkOutboundPeerAliases(targetPeerId)
        }
        val peerAliases = collectPeerAliases(targetPeerId, activePeerId, lastGattMac)
        val channelReady = gattSessionManager.isReadyForPeer(peerAliases) || gattSessionManager.hasReadyChannel()
        val routePlan = gattSessionManager.inspectOutboundRoutePlan(peerAliases, routePreference)
        val frameType = rawWireFrame.substringBefore("|")
        LayoverFileLogger.log(
            "sendPhotoWireFrame: type=$frameType, targetPeerId=$targetPeerId, pref=$routePreference, " +
                "primary=${routePlan.primary}, fallback=${routePlan.fallback}, channelReady=$channelReady"
        )
        if (!channelReady && !gattSessionManager.isClientConnecting() && targetPeerId.isNotBlank()) {
            connectGattDevice(targetPeerId)
        }
        val sent = gattSessionManager.sendFrame(
            text = rawWireFrame,
            targetAliases = peerAliases,
            routePreference = routePreference
        )
        if (sent) {
            diagnosticsTracker.incrementMessagesSent()
            diagnosticsTracker.updateLastErrorMessage(null)
        } else {
            LayoverFileLogger.logError("sendPhotoWireFrame failed to enqueue/send frame: type=$frameType, targetPeerId=$targetPeerId")
            diagnosticsTracker.updateLastErrorMessage("Failed to send $frameType frame")
        }
        return sent
    }

    override fun sendPhoto(peerId: String, uriString: String) {
        onSendPhotoRequested?.invoke(peerId, uriString)
    }

    override fun downloadPhoto(peerId: String, transferId: String) {
        onDownloadPhotoRequested?.invoke(peerId, transferId)
    }

    override fun downloadPeerProfilePicture(peerId: String, avatarDigest: String) {
        onDownloadPeerDpRequested?.invoke(peerId, avatarDigest)
    }

    override fun cancelPhotoTransfer(transferId: String) {
        onCancelPhotoRequested?.invoke(transferId)
    }

    override fun deleteMessageForMe(peerId: String, msgId: String) {
        onDeleteMessageForMeRequested?.invoke(peerId, msgId)
    }

    override fun deleteMessageForEveryone(peerId: String, msgId: String) {
        onDeleteMessageForEveryoneRequested?.invoke(peerId, msgId)
    }

    fun sendProfileSync(
        targetPeerId: String? = null,
        includeAvatar: Boolean = true
    ): Boolean {
        val localId = currentUserProfile.handle.ifEmpty { "user" }
        val compactAvatar = if (includeAvatar) {
            resolveTransferableCompactAvatarBytes(currentUserProfile)
        } else {
            null
        }
        val frame = WireFrameCodec.encodeProfileSync(
            senderId = localId,
            displayName = currentUserProfile.displayName,
            gender = currentUserProfile.gender,
            age = currentUserProfile.age,
            compactAvatarBytes = compactAvatar,
            onlineKey = currentUserProfile.onlineKey,
            onlinePublicKey = currentUserProfile.onlinePublicKey
        )
        if (targetPeerId != null && targetPeerId.isNotBlank()) {
            activePeerId = targetPeerId
        }
        val targetAliases = collectPeerAliases(targetPeerId, activePeerId, lastGattMac)
        val sent = gattSessionManager.sendFrame(frame, targetAliases)
        LayoverFileLogger.log(
            "sendProfileSync queued=$sent: targetPeerId=$targetPeerId, avatarBytes=${compactAvatar?.size ?: 0}, " +
                "frameBytes=${frame.length}, hasOnlineKey=${!currentUserProfile.onlineKey.isNullOrBlank()}"
        )
        if (sent) {
            diagnosticsTracker.incrementMessagesSent()
        }
        return sent
    }

    @Volatile
    private var activePeerId: String? = null
    @Volatile
    private var lastGattMac: String? = null
    @Volatile
    private var lastFailedClientMac: String? = null
    @Volatile
    private var lastPostHotspotCleanupMs: Long = 0L

    private var lastDiscoveryStartMs = 0L
    private var lastDiscoveryVisible = !currentUserProfile.isVisibleToNearby
    private val lastRequestTimeMap = ConcurrentHashMap<String, Long>()

    private val handshakeLock = Any()
    private var hasSentKeyExchange = false
    private var lastRespondedRemotePublicKey: String? = null
    private var lastResetResponseTimeMs: Long = 0L
    private var lastKeyExchangeSentMs: Long = 0L
    private var awaitingResetResponse: Boolean = false
    private val lastDecryptRecoveryTimeMs = ConcurrentHashMap<String, Long>()
    private val consecutiveDecryptRecoveries = ConcurrentHashMap<String, Int>()
    private val pendingEncryptedRetries = java.util.concurrent.ConcurrentLinkedQueue<Triple<String, String, String>>()
    private val pendingEncryptedDeleteRetries = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, String>>()
    private val pendingDeliveredAckRetries = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, List<String>>>()
    private val pendingSeenAckRetries = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, List<String>>>()
    private val activeChatDeliveryJobs = ConcurrentHashMap<String, Job>()
    private val acknowledgedOutgoingMsgIds = LinkedHashSet<String>()
    private val _outgoingMessageAckedFlow = MutableSharedFlow<String>(extraBufferCapacity = 64)

    val isE2eeEstablished: Boolean
        get() = sessionCryptoManager.isSessionKeyEstablished

    val sessionFingerprint: String?
        get() = sessionCryptoManager.sessionFingerprint

    private fun isDistinctPeerDevId(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        val aClean = a.trim()
        val bClean = b.trim()
        return aClean.startsWith("dev_", ignoreCase = true) &&
            bClean.startsWith("dev_", ignoreCase = true) &&
            !aClean.equals(bClean, ignoreCase = true)
    }

    private fun collectPeerAliases(vararg seeds: String?): Set<String> {
        val out = LinkedHashSet<String>()
        for (raw in seeds) {
            if (raw.isNullOrBlank() || raw == "00000000" || raw == "user" || raw == "local") continue
            val trimmed = raw.trim()
            if (PeerAliasRegistry.isStablePeerIdentifier(trimmed)) {
                out.addAll(PeerAliasRegistry.resolveStableIdentifiers(trimmed))
            } else {
                out.add(trimmed)
                out.addAll(PeerAliasRegistry.resolveAliases(trimmed))
            }
        }
        return out
    }

    private fun canonicalRecoveryKey(peerId: String): String {
        val aliases = collectPeerAliases(peerId)
        return aliases.firstOrNull { it.startsWith("dev_", ignoreCase = true) }?.lowercase()
            ?: peerId.trim().lowercase()
    }

    fun isPeerIdentifierBlocked(vararg candidates: String?): Boolean {
        val matched = PeerAliasRegistry.matchesBlocklist(candidates.toList(), blockedPeerIds)
        if (matched) {
            val stableCandidates = PeerAliasRegistry.resolveStableIdentifiers(candidates.toList())
            LayoverFileLogger.log("BLOCK EVALUATION: Matched blocked stable alias across candidates=$stableCandidates")
        }
        return matched
    }

    fun isPeerIdentifierMuted(vararg candidates: String?): Boolean {
        return LayoverAppRuntime.isPeerMutedByAliases(candidates.toList(), mutedPeerIds)
    }

    fun purgePendingSeenAcksForPeer(aliases: Collection<String>) {
        if (aliases.isEmpty()) return
        val normalizedTargets = aliases
            .flatMap { alias ->
                PeerAliasRegistry.resolveAliases(alias) +
                    PeerAliasRegistry.resolveStableIdentifiers(alias) +
                    alias
            }
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && it != "00000000" && it != "user" }
            .toSet()
        if (normalizedTargets.isEmpty()) return
        val iterator = pendingSeenAckRetries.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            val itemAliases = (PeerAliasRegistry.resolveAliases(item.first) +
                PeerAliasRegistry.resolveStableIdentifiers(item.first) +
                item.first)
                .map { it.trim().lowercase() }
            if (itemAliases.any { it in normalizedTargets }) {
                iterator.remove()
            }
        }
    }

    fun isBleReadyForPeerChat(peerId: String): Boolean {
        if (peerId.isBlank()) return false
        gattSessionManager.pruneStaleServerSubscribers("isBleReadyForPeerChat")
        linkOutboundPeerAliases(peerId)
        val peerAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
        val readyForPeer = gattSessionManager.isReadyForPeer(peerAliases)
        val hasSession = sessionCryptoManager.hasSessionForPeer(peerAliases) &&
            !sessionCryptoManager.needsReconnectConfirmation(peerAliases)
        return readyForPeer && hasSession
    }

    fun isClientConnecting(): Boolean = gattSessionManager.isClientConnecting()

    fun isMessageCurrentlyInFlightOverBle(msgId: String): Boolean {
        val clean = msgId.trim()
        if (clean.isEmpty()) return false
        return activeChatDeliveryJobs[clean]?.isActive == true
    }

    fun getLatestDiscoveredMacForPeer(
        peerId: String,
        extraAliases: Collection<String> = emptyList()
    ): String? {
        if (peerId.isBlank()) return null
        val enrichedAliases = LinkedHashSet<String>()
        fun addWithDerived(raw: String) {
            val clean = raw.trim()
            if (clean.isEmpty()) return
            enrichedAliases.add(clean)
            if (clean.startsWith("dev_", ignoreCase = true)) {
                enrichedAliases.add(LayoverBlePayloadEncoder.getInstanceIdHex(clean))
            }
        }
        addWithDerived(peerId)
        extraAliases.forEach { addWithDerived(it) }

        val record = discoveryManager.getDiscoveredDeviceRecord(peerId, enrichedAliases)
        if (record != null) {
            return record.device.address
        }
        for (alias in enrichedAliases) {
            val mac = PeerAliasRegistry.resolveMacAddresses(alias).lastOrNull()
            if (!mac.isNullOrBlank()) return mac
        }
        return peerId.takeIf { BluetoothAdapter.checkBluetoothAddress(it) }
    }

    @SuppressLint("MissingPermission")
    fun initiateProactiveOutboxGattConnect(
        peerId: String,
        extraAliases: Collection<String> = emptyList()
    ): Boolean {
        if (peerId.isBlank()) return false
        if (isPeerIdentifierBlocked(peerId, activePeerId, lastGattMac)) return false
        if (!BlePermissionHelper.hasAllRequiredPermissions(context)) return false
        val adapter = bluetoothAdapter ?: return false
        if (!adapter.isEnabled) return false

        val enrichedAliases = LinkedHashSet<String>()
        fun addWithDerived(raw: String) {
            val clean = raw.trim()
            if (clean.isEmpty()) return
            enrichedAliases.add(clean)
            if (clean.startsWith("dev_", ignoreCase = true)) {
                enrichedAliases.add(LayoverBlePayloadEncoder.getInstanceIdHex(clean))
            }
        }
        addWithDerived(peerId)
        extraAliases.forEach { addWithDerived(it) }

        val stableExtra = enrichedAliases.filter { PeerAliasRegistry.isStablePeerIdentifier(it) }
        if (stableExtra.isNotEmpty()) {
            PeerAliasRegistry.linkAliases(listOf(peerId) + stableExtra)
        }
        if (isBleReadyForPeerChat(peerId)) {
            return true
        }
        if (gattSessionManager.isClientConnecting()) {
            return false
        }

        val discoveredRecord = discoveryManager.getDiscoveredDeviceRecord(peerId, enrichedAliases)
        val peerAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
        val alreadyReadyOnSameMac = gattSessionManager.isReadyForPeer(peerAliases) &&
            (discoveredRecord == null ||
                gattSessionManager.hasReadyClientForPeer(setOf(discoveredRecord.device.address)) ||
                gattSessionManager.hasLiveServerSubscriberForPeer(setOf(discoveredRecord.device.address)))
        if (alreadyReadyOnSameMac) {
            activePeerId = peerId
            LayoverFileLogger.log(
                "Outbox proactive E2EE refresh on existing ready GATT channel for peerId=$peerId"
            )
            initiateE2eeHandshake(isReset = false)
            return true
        }

        if (discoveredRecord != null) {
            activePeerId = peerId
            lastGattMac = discoveredRecord.device.address
            PeerAliasRegistry.linkAliases(
                listOf(peerId, discoveredRecord.peer.id, discoveredRecord.device.address) + stableExtra
            )
            LayoverFileLogger.log(
                "Outbox proactive GATT connect -> discovered device MAC=${discoveredRecord.device.address} " +
                    "(peerId=$peerId, ageMs=${System.currentTimeMillis() - discoveredRecord.lastSeenTimestamp})"
            )
            discoveryManager.stopScanning()
            gattSessionManager.connectToDevice(discoveredRecord.device)
            return true
        }

        val fallbackMac = getLatestDiscoveredMacForPeer(peerId, enrichedAliases)
        if (fallbackMac != null) {
            val remote = runCatching { adapter.getRemoteDevice(fallbackMac) }.getOrNull()
            if (remote != null) {
                activePeerId = peerId
                lastGattMac = fallbackMac
                PeerAliasRegistry.linkAliases(listOf(peerId, fallbackMac) + stableExtra)
                LayoverFileLogger.log(
                    "Outbox proactive GATT connect -> alias MAC=$fallbackMac for peerId=$peerId"
                )
                discoveryManager.stopScanning()
                gattSessionManager.connectToDevice(remote)
                return true
            }
        }

        resumeScanningIfEligible()
        gattSessionManager.startServer()
        return false
    }

    fun resumeScanningForOutboxIfNeeded() {
        resumeScanningIfEligible()
    }

    fun markExternalMessagesAcknowledged(msgIds: Collection<String>) {
        val cleanIds = msgIds.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (cleanIds.isEmpty()) return
        markOutgoingMessagesAcknowledged(cleanIds)
        val iterator = pendingEncryptedRetries.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (item.third in cleanIds) {
                iterator.remove()
            }
        }
    }

    init {
        gattSessionManager.compactAvatarBytesProvider = {
            resolveTransferableCompactAvatarBytes(currentUserProfile)
        }
        gattSessionManager.updateLocalAvatarBytes(resolveTransferableCompactAvatarBytes(currentUserProfile))

        gattSessionManager.onOutboundFrameTransmitted = { rawFrame ->
            val frameType = rawFrame.substringBefore("|")
            if (ConnectionRequestPolicy.shouldClearStaleErrorOnFrameSuccess(frameType)) {
                diagnosticsTracker.updateLastErrorMessage(null)
            }
            when (val decoded = WireFrameCodec.decodeFrame(rawFrame)) {
                is WireFrame.ChatEncrypted -> {
                    _outgoingMessageSentFlow.tryEmit(decoded.msgId)
                }
                is WireFrame.PhotoPreview -> {
                    if (!decoded.transferId.startsWith("dp_", ignoreCase = true)) {
                        _outgoingMessageSentFlow.tryEmit("photo_${decoded.transferId}")
                    }
                }
                else -> Unit
            }
        }

        gattSessionManager.startServer()

        gattSessionManager.onGattReady = {
            initiateE2eeHandshake(isReset = false)
            sendProfileSync()
            scope.launch {
                delay(500)
                resumeScanningIfEligible()
            }
        }

        gattSessionManager.onReconnectRequested = { failedMac, reason ->
            handleGattReconnectRequest(failedMac, reason)
        }

        gattSessionManager.onClientLinkClosed = { closedMac, status ->
            if (status != 0 && !closedMac.isNullOrBlank()) {
                lastFailedClientMac = closedMac
                onClientConnectFailedForOutbox?.invoke(activePeerId ?: closedMac, closedMac, status)
            }
            // Always resume BLE scanning when a GATT Client link disconnects/fails, even if
            // GATT Server still has a subscribed client (where connectionState stays CONNECTED),
            // so rotated RPA MACs are discovered promptly for CLIENT_WRITE recovery.
            resumeScanningIfEligible()
        }

        scope.launch {
            gattSessionManager.connectionState.collect { state ->
                LayoverFileLogger.log("GATT connection state changed: ${state.name}")
                diagnosticsTracker.updateRfcommStateLabel(state.name)
                if (state == RfcommConnectionState.CONNECTED) {
                    diagnosticsTracker.updateLastErrorMessage(null)
                } else if (state == RfcommConnectionState.DISCONNECTED || state == RfcommConnectionState.FAILED) {
                    // Preserve local key pair and cached peer session across transient BLE disconnects
                    // so reconnects reuse the exact same key & fingerprint unless the peer actually restarted.
                    sessionCryptoManager.markPeerDisconnected(collectPeerAliases(activePeerId, lastGattMac))
                    synchronized(handshakeLock) {
                        hasSentKeyExchange = false
                        lastRespondedRemotePublicKey = null
                        lastKeyExchangeSentMs = 0L
                        awaitingResetResponse = false
                    }
                    diagnosticsTracker.updateKeyHandshakeComplete(false)
                    if (state == RfcommConnectionState.FAILED) {
                        diagnosticsTracker.updateLastErrorMessage("GATT connection failed")
                    }
                    resumeScanningIfEligible()
                }
            }
        }

        scope.launch {
            gattSessionManager.incomingMessages.collect { rawFrame ->
                val rawSenderMac = rawFrame.senderId
                val rawType = rawFrame.text.substringBefore("|")

                if (rawType != "KEY_EXCHANGE") {
                    LayoverFileLogger.log("FRAME INGESTION [1/3]: rawType=$rawType, rawSender=$rawSenderMac, activePeer=$activePeerId, len=${rawFrame.text.length}")
                }

                val frame = WireFrameCodec.decodeFrame(rawFrame.text)
                if (frame == null) {
                    LayoverFileLogger.logError("Failed to decode incoming wire frame payload.")
                    diagnosticsTracker.updateLastErrorMessage("Failed to decode wire frame")
                    return@collect
                }

                val frameSenderId = when (frame) {
                    is WireFrame.KeyExchange -> frame.senderId
                    is WireFrame.ConnectionRequest -> frame.senderId
                    is WireFrame.ConnectionAccept -> frame.senderId
                    is WireFrame.ConnectionDecline -> frame.senderId
                    is WireFrame.ProfileSync -> frame.senderId
                    is WireFrame.PeerBlockState -> frame.senderId
                    is WireFrame.PeerPresence -> frame.senderId
                    is WireFrame.ChatEncrypted -> frame.senderId
                    is WireFrame.DeleteMessage -> frame.senderId
                    is WireFrame.MessageDelivered -> frame.senderId
                    is WireFrame.MessageSeen -> frame.senderId
                    is WireFrame.PhotoPreview -> frame.senderId
                    is WireFrame.PhotoDownloadRequest -> frame.senderId
                    is WireFrame.WifiApReady -> frame.senderId
                    is WireFrame.WifiApFallback -> frame.senderId
                    is WireFrame.PhotoTransferDone -> frame.senderId
                }

                val frameDisplayName = when (frame) {
                    is WireFrame.ConnectionRequest -> frame.displayName
                    is WireFrame.ProfileSync -> frame.displayName
                    else -> ""
                }

                val activeMatchesSender = !isDistinctPeerDevId(activePeerId, frameSenderId)
                val matchedDiscovered = discoveryManager.findDiscoveredPeer(frameSenderId)
                    ?: discoveryManager.findDiscoveredPeer(rawSenderMac)
                    ?: activePeerId?.takeIf { activeMatchesSender }?.let { discoveryManager.findDiscoveredPeer(it) }
                val latestDiscoveredMac = discoveryManager.getDiscoveredDevice(frameSenderId)?.address
                    ?: matchedDiscovered?.id?.let { discoveryManager.getDiscoveredDevice(it)?.address }

                if (BluetoothAdapter.checkBluetoothAddress(rawSenderMac)) {
                    lastGattMac = rawSenderMac
                }

                val aliasesToLink = buildList {
                    add(rawSenderMac)
                    add(frameSenderId)
                    latestDiscoveredMac?.let { add(it) }
                    matchedDiscovered?.id?.let { add(it) }
                    matchedDiscovered?.handle?.takeIf { it.isNotEmpty() }?.let { add(it) }
                    if (activeMatchesSender && activePeerId != null) {
                        add(activePeerId)
                    }
                    if (activeMatchesSender && lastGattMac != null) {
                        add(lastGattMac)
                    }
                }.filter { PeerAliasRegistry.isStablePeerIdentifier(it) }
                PeerAliasRegistry.linkAliases(aliasesToLink)

                val effectivePeerId = frameSenderId
                    .takeIf { it.isNotBlank() && it != "user" && it != "local" }
                    ?: activePeerId?.takeIf { activeMatchesSender }
                    ?: rawSenderMac

                if (frame !is WireFrame.PeerBlockState) {
                    val isBlocked = isPeerIdentifierBlocked(
                        effectivePeerId,
                        frameSenderId,
                        rawSenderMac,
                        lastGattMac.takeIf { activeMatchesSender }
                    )
                    if (isBlocked) {
                        diagnosticsTracker.incrementBlockedDrops()
                        LayoverFileLogger.log("FRAME INGESTION [3/3]: DROPPED frame from blocked peer. Blocked Drops=${diagnosticsTracker.diagnosticsState.value.blockedDrops}")
                        return@collect
                    }
                }

                val isControlFrame = frame is WireFrame.KeyExchange ||
                        frame is WireFrame.ConnectionRequest ||
                        frame is WireFrame.ConnectionAccept ||
                        frame is WireFrame.ConnectionDecline ||
                        frame is WireFrame.ProfileSync ||
                        frame is WireFrame.PeerBlockState ||
                        frame is WireFrame.PeerPresence ||
                        frame is WireFrame.DeleteMessage ||
                        frame is WireFrame.MessageDelivered ||
                        frame is WireFrame.MessageSeen ||
                        frame is WireFrame.PhotoDownloadRequest ||
                        frame is WireFrame.WifiApReady ||
                        frame is WireFrame.WifiApFallback ||
                        frame is WireFrame.PhotoTransferDone

                val inboundPeerAliases = collectPeerAliases(effectivePeerId, frameSenderId, rawSenderMac)
                val hasVerifiedE2eeSession = sessionCryptoManager.hasSessionForPeer(inboundPeerAliases)
                val isAcceptedPeer = isPeerAcceptedProvider?.invoke(inboundPeerAliases) == true

                if (HybridMessagingPolicy.shouldApplyInboundRateLimit(
                        isControlFrame = isControlFrame,
                        isAcceptedPeer = isAcceptedPeer,
                        hasE2eeSession = hasVerifiedE2eeSession
                    ) && !rateLimiter.allowMessage(effectivePeerId)
                ) {
                    LayoverFileLogger.log("Dropping rate-limited frame from peer: $effectivePeerId")
                    diagnosticsTracker.incrementRateLimitedDrops()
                    return@collect
                }

                diagnosticsTracker.incrementMessagesReceived()
                if (frame !is WireFrame.ConnectionRequest) {
                    recordInboundPeerActivity(effectivePeerId, frameSenderId, rawSenderMac)
                }
                if (frame !is WireFrame.KeyExchange) {
                    LayoverFileLogger.log("FRAME INGESTION [3/3]: PASSED frame from sender=$frameSenderId. Messages Received=${diagnosticsTracker.diagnosticsState.value.messagesReceived}")
                }

                when (frame) {
                    is WireFrame.KeyExchange -> {
                        handleIncomingKeyExchange(
                            frame = frame,
                            effectivePeerId = effectivePeerId,
                            rawSenderMac = rawSenderMac
                        )
                    }

                    is WireFrame.ConnectionRequest -> {
                        if (effectivePeerId.isNotEmpty()) {
                            activePeerId = effectivePeerId
                        }
                        diagnosticsTracker.updateLastErrorMessage(null)
                        runCatching {
                            onPeerProfileUpdated?.invoke(
                                effectivePeerId,
                                frame.displayName,
                                frame.gender,
                                frame.age,
                                null
                            )
                        }.onFailure { err ->
                            LayoverFileLogger.logError("onPeerProfileUpdated failed during ConnectionRequest for $effectivePeerId", err)
                        }
                        LayoverFileLogger.log("Received ConnectionRequest from $effectivePeerId (${frame.displayName}, age=${frame.age})")
                        _incomingConnectionRequestFlow.emit(Pair(effectivePeerId, frame.displayName))
                    }

                    is WireFrame.ProfileSync -> {
                        if (effectivePeerId.isNotEmpty()) {
                            activePeerId = effectivePeerId
                        }
                        val decodedAvatar = frame.compactAvatarBase64
                            ?.takeIf { it.isNotBlank() }
                            ?.let { b64 -> runCatching { Base64.decode(b64, Base64.NO_WRAP) }.getOrNull() }
                        runCatching {
                            onPeerProfileUpdated?.invoke(
                                effectivePeerId,
                                frame.displayName,
                                frame.gender,
                                frame.age,
                                decodedAvatar
                            )
                        }.onFailure { err ->
                            LayoverFileLogger.logError("onPeerProfileUpdated failed during ProfileSync for $effectivePeerId", err)
                        }
                        LayoverFileLogger.log(
                            "Received ProfileSync from $effectivePeerId: age=${frame.age}, " +
                                "gender=${frame.gender}, avatarBytes=${decodedAvatar?.size ?: 0}"
                        )
                        _incomingProfileSyncFlow.emit(frame)
                    }

                    is WireFrame.ConnectionAccept -> {
                        if (effectivePeerId.isNotEmpty()) {
                            activePeerId = effectivePeerId
                        }
                        diagnosticsTracker.updateLastErrorMessage(null)
                        LayoverFileLogger.log("Received ConnectionAccept from $effectivePeerId")
                        _incomingConnectionAcceptFlow.emit(effectivePeerId)
                    }

                    is WireFrame.ConnectionDecline -> {
                        if (effectivePeerId.isNotEmpty()) {
                            activePeerId = effectivePeerId
                        }
                        LayoverFileLogger.log("Received ConnectionDecline from $effectivePeerId")
                        _incomingConnectionDeclineFlow.emit(effectivePeerId)
                    }

                    is WireFrame.PeerBlockState -> {
                        if (effectivePeerId.isNotEmpty()) {
                            activePeerId = effectivePeerId
                        }
                        LayoverFileLogger.log("Received PeerBlockState from $effectivePeerId: blocked=${frame.blocked}")
                        _incomingPeerBlockStateFlow.emit(Pair(effectivePeerId, frame.blocked))
                    }

                    is WireFrame.PeerPresence -> {
                        LayoverFileLogger.log(
                            "Received PeerPresence from $effectivePeerId: isOnline=${frame.isOnline}, ts=${frame.timestampMillis}"
                        )
                        _incomingPeerPresenceFlow.emit(Triple(effectivePeerId, frame.isOnline, frame.timestampMillis))
                    }

                    is WireFrame.ChatEncrypted -> {
                        if (effectivePeerId.isNotEmpty()) {
                            activePeerId = effectivePeerId
                        }
                        val iv = try {
                            Base64.decode(frame.ivBase64.trim(), Base64.NO_WRAP)
                        } catch (e: Exception) {
                            diagnosticsTracker.updateLastErrorMessage("Invalid IV Base64")
                            return@collect
                        }
                        val cipherBytes = try {
                            Base64.decode(frame.ciphertextBase64.trim(), Base64.NO_WRAP)
                        } catch (e: Exception) {
                            diagnosticsTracker.updateLastErrorMessage("Invalid Ciphertext Base64")
                            return@collect
                        }

                        val peerAliases = collectPeerAliases(effectivePeerId, frame.senderId, rawSenderMac, lastGattMac)
                        val decryptedText = sessionCryptoManager.decryptText(
                            payload = EncryptedPayload(iv = iv, ciphertext = cipherBytes),
                            peerCandidates = peerAliases
                        )

                        if (decryptedText != null) {
                            consecutiveDecryptRecoveries.remove(canonicalRecoveryKey(effectivePeerId))
                            LayoverFileLogger.log(
                                "DISPATCH CHAT_ENCRYPTED -> UI/flow: msgId=${frame.msgId}, effectivePeerId=$effectivePeerId, " +
                                    "frameSenderId=${frame.senderId}, rawSenderMac=$rawSenderMac, aliases=$peerAliases"
                            )
                            diagnosticsTracker.updateLastErrorMessage(null)
                            val arrivalMillis = System.currentTimeMillis()
                            val newMsg = ChatMessage(
                                id = frame.msgId,
                                senderId = effectivePeerId,
                                text = decryptedText,
                                timestampLabel = formatMessageBubbleTimestamp(arrivalMillis),
                                isOutgoing = false,
                                timestampMillis = arrivalMillis
                            )
                            _incomingMessagesFlow.emit(Pair(effectivePeerId, newMsg))
                            sendMessageDeliveredAck(effectivePeerId, listOf(frame.msgId))
                        } else {
                            val currentFp = sessionCryptoManager.getSessionFingerprintForPeer(peerAliases)
                                ?: sessionCryptoManager.sessionFingerprint
                            val established = sessionCryptoManager.hasSessionForPeer(peerAliases)
                            LayoverFileLogger.logError(
                                "Failed to decrypt incoming chat message from $effectivePeerId " +
                                    "(msgId=${frame.msgId}, established=$established, fingerprint=${currentFp ?: "N/A"}, " +
                                    "algo=${sessionCryptoManager.getAlgorithmName()}, gattReady=${gattSessionManager.hasReadyChannel()})"
                            )
                            diagnosticsTracker.updateLastErrorMessage("Failed to decrypt chat message")
                            triggerDecryptRecoveryRehandshake(effectivePeerId, peerAliases)
                        }
                    }

                    is WireFrame.DeleteMessage -> {
                        if (effectivePeerId.isNotEmpty()) {
                            activePeerId = effectivePeerId
                        }
                        val iv = try {
                            Base64.decode(frame.ivBase64.trim(), Base64.NO_WRAP)
                        } catch (_: Exception) {
                            diagnosticsTracker.updateLastErrorMessage("Invalid DELETE_MESSAGE IV Base64")
                            return@collect
                        }
                        val cipherBytes = try {
                            Base64.decode(frame.ciphertextBase64.trim(), Base64.NO_WRAP)
                        } catch (_: Exception) {
                            diagnosticsTracker.updateLastErrorMessage("Invalid DELETE_MESSAGE Ciphertext Base64")
                            return@collect
                        }
                        val peerAliases = collectPeerAliases(effectivePeerId, frame.senderId, rawSenderMac, lastGattMac)
                        val decryptedMsgId = sessionCryptoManager.decryptText(
                            payload = EncryptedPayload(iv = iv, ciphertext = cipherBytes),
                            peerCandidates = peerAliases
                        )?.trim()
                        if (!decryptedMsgId.isNullOrEmpty()) {
                            consecutiveDecryptRecoveries.remove(canonicalRecoveryKey(effectivePeerId))
                            LayoverFileLogger.log(
                                "DISPATCH DELETE_MESSAGE -> runtime: msgId=$decryptedMsgId, effectivePeerId=$effectivePeerId"
                            )
                            _incomingMessageDeletesFlow.emit(Pair(effectivePeerId, decryptedMsgId))
                        } else {
                            LayoverFileLogger.logError(
                                "Failed to decrypt incoming DELETE_MESSAGE from $effectivePeerId (aliases=$peerAliases)"
                            )
                            triggerDecryptRecoveryRehandshake(effectivePeerId, peerAliases)
                        }
                    }

                    is WireFrame.MessageDelivered -> {
                        if (effectivePeerId.isNotEmpty()) {
                            activePeerId = effectivePeerId
                        }
                        val iv = runCatching { Base64.decode(frame.ivBase64.trim(), Base64.NO_WRAP) }.getOrNull() ?: return@collect
                        val cipherBytes = runCatching { Base64.decode(frame.ciphertextBase64.trim(), Base64.NO_WRAP) }.getOrNull() ?: return@collect
                        val peerAliases = collectPeerAliases(effectivePeerId, frame.senderId, rawSenderMac, lastGattMac)
                        val decryptedPayload = sessionCryptoManager.decryptText(
                            payload = EncryptedPayload(iv = iv, ciphertext = cipherBytes),
                            peerCandidates = peerAliases
                        )
                        val msgIds = decryptedPayload
                            ?.split(",")
                            ?.map { it.trim() }
                            ?.filter { it.isNotEmpty() }
                            .orEmpty()
                        if (msgIds.isNotEmpty()) {
                            markOutgoingMessagesAcknowledged(msgIds)
                            LayoverFileLogger.log("DISPATCH MESSAGE_DELIVERED -> runtime: peerId=$effectivePeerId, msgIds=$msgIds")
                            _incomingMessageDeliveredFlow.emit(Pair(effectivePeerId, msgIds))
                        }
                    }

                    is WireFrame.MessageSeen -> {
                        if (effectivePeerId.isNotEmpty()) {
                            activePeerId = effectivePeerId
                        }
                        val iv = runCatching { Base64.decode(frame.ivBase64.trim(), Base64.NO_WRAP) }.getOrNull() ?: return@collect
                        val cipherBytes = runCatching { Base64.decode(frame.ciphertextBase64.trim(), Base64.NO_WRAP) }.getOrNull() ?: return@collect
                        val peerAliases = collectPeerAliases(effectivePeerId, frame.senderId, rawSenderMac, lastGattMac)
                        val decryptedPayload = sessionCryptoManager.decryptText(
                            payload = EncryptedPayload(iv = iv, ciphertext = cipherBytes),
                            peerCandidates = peerAliases
                        )
                        val msgIds = decryptedPayload
                            ?.split(",")
                            ?.map { it.trim() }
                            ?.filter { it.isNotEmpty() }
                            .orEmpty()
                        if (msgIds.isNotEmpty()) {
                            markOutgoingMessagesAcknowledged(msgIds)
                            LayoverFileLogger.log("DISPATCH MESSAGE_SEEN -> runtime: peerId=$effectivePeerId, msgIds=$msgIds")
                            _incomingMessageSeenFlow.emit(Pair(effectivePeerId, msgIds))
                        }
                    }

                    is WireFrame.PhotoPreview,
                    is WireFrame.PhotoDownloadRequest,
                    is WireFrame.WifiApReady,
                    is WireFrame.WifiApFallback,
                    is WireFrame.PhotoTransferDone -> {
                        if (effectivePeerId.isNotEmpty()) {
                            activePeerId = effectivePeerId
                        }
                        onIncomingPhotoWireFrame?.invoke(effectivePeerId, frame)
                    }
                }
            }
        }
    }

    private fun handleIncomingKeyExchange(
        frame: WireFrame.KeyExchange,
        effectivePeerId: String,
        rawSenderMac: String
    ) {
        if (effectivePeerId.isNotEmpty()) {
            activePeerId = effectivePeerId
        }
        val peerAliases = collectPeerAliases(effectivePeerId, frame.senderId, rawSenderMac, lastGattMac)

        val allowOverwrite = synchronized(handshakeLock) {
            when {
                frame.isReset && !frame.isResponse -> true
                frame.isReset && awaitingResetResponse -> true
                else -> false
            }
        }

        // Reject stray isResponse=true frames when we already have an established session unless
        // it matches the same key or we explicitly requested a reset.
        val hasExistingSession = sessionCryptoManager.hasSessionForPeer(peerAliases)
        if (frame.isResponse && !allowOverwrite && hasExistingSession && !sessionCryptoManager.needsReconnectConfirmation(peerAliases)) {
            val outcome = sessionCryptoManager.establishRemoteKeyForPeer(
                peerId = effectivePeerId,
                peerAliases = peerAliases,
                remotePublicKeyBase64 = frame.publicKeyBase64,
                algorithmName = frame.algorithm,
                allowOverwrite = false
            )
            if (outcome.status == KeyEstablishStatus.ALREADY_ESTABLISHED_SAME_KEY) {
                diagnosticsTracker.updateKeyHandshakeComplete(true)
                diagnosticsTracker.updateSessionFingerprint(outcome.fingerprint)
                diagnosticsTracker.updateLastErrorMessage(null)
                _e2eeSessionReadyFlow.tryEmit(effectivePeerId)
                flushPendingRetries(readyPeerId = effectivePeerId)
            } else {
                LayoverFileLogger.log(
                    "Ignoring out-of-order KeyExchange response from $effectivePeerId " +
                        "(status=${outcome.status}, keeping fingerprint=${outcome.fingerprint})"
                )
            }
            return
        }

        val outcome = sessionCryptoManager.establishRemoteKeyForPeer(
            peerId = effectivePeerId,
            peerAliases = peerAliases,
            remotePublicKeyBase64 = frame.publicKeyBase64,
            algorithmName = frame.algorithm,
            allowOverwrite = allowOverwrite
        )

        when (outcome.status) {
            KeyEstablishStatus.ALGORITHM_UNSUPPORTED -> {
                // Remote sent X25519 to a device that only supports EC; reply with our EC key
                // (isResponse=false) so remote adopts EC and completes the handshake.
                val fallbackPub = outcome.localPublicKeyBase64 ?: sessionCryptoManager.ensureLocalKeyPair("EC")
                val fallbackAlgo = outcome.localAlgorithm ?: "EC"
                val shouldSendFallback = synchronized(handshakeLock) {
                    val now = System.currentTimeMillis()
                    if (now - lastKeyExchangeSentMs >= 1_500L) {
                        hasSentKeyExchange = true
                        lastKeyExchangeSentMs = now
                        true
                    } else {
                        false
                    }
                }
                if (shouldSendFallback) {
                    val localId = currentUserProfile.handle.ifEmpty { "local" }
                    val fallbackFrame = WireFrameCodec.encodeKeyExchange(
                        senderId = localId,
                        publicKeyBase64 = fallbackPub,
                        algorithm = fallbackAlgo,
                        isResponse = false,
                        isReset = frame.isReset
                    )
                    LayoverFileLogger.log("Remote requested unsupported ${frame.algorithm}; sending $fallbackAlgo KeyExchange fallback to $effectivePeerId")
                    gattSessionManager.sendFrame(fallbackFrame)
                }
                diagnosticsTracker.updateKeyHandshakeComplete(false)
                return
            }

            KeyEstablishStatus.ALREADY_ESTABLISHED_SAME_KEY -> {
                synchronized(handshakeLock) {
                    if (frame.isReset && frame.isResponse) {
                        awaitingResetResponse = false
                    }
                }
                diagnosticsTracker.updateKeyHandshakeComplete(true)
                diagnosticsTracker.updateSessionFingerprint(outcome.fingerprint)
                diagnosticsTracker.updateLastErrorMessage(null)

                if (!frame.isResponse) {
                    sendKeyExchangeResponseIfNeeded(
                        peerId = effectivePeerId,
                        remotePublicKeyBase64 = frame.publicKeyBase64,
                        localPub = outcome.localPublicKeyBase64,
                        localAlgo = outcome.localAlgorithm,
                        isReset = frame.isReset
                    )
                } else {
                    LayoverFileLogger.logThrottled(
                        "key_exchange_dup_$effectivePeerId",
                        "Confirmed existing E2EE session with $effectivePeerId (fingerprint=${outcome.fingerprint}); ignoring duplicate response."
                    )
                }
                _e2eeSessionReadyFlow.tryEmit(effectivePeerId)
                flushPendingRetries(readyPeerId = effectivePeerId)
                return
            }

            KeyEstablishStatus.IGNORED_EXISTING_SESSION,
            KeyEstablishStatus.IGNORED_STALE_KEY -> {
                LayoverFileLogger.log(
                    "Preserved existing E2EE session for $effectivePeerId (status=${outcome.status}, " +
                        "fingerprint=${outcome.fingerprint}, incomingIsResponse=${frame.isResponse}, incomingIsReset=${frame.isReset})"
                )
                return
            }

            KeyEstablishStatus.ESTABLISHED -> {
                synchronized(handshakeLock) {
                    if (frame.isReset && frame.isResponse) {
                        awaitingResetResponse = false
                    }
                }
                consecutiveDecryptRecoveries.remove(canonicalRecoveryKey(effectivePeerId))
                LayoverFileLogger.log(
                    "SUCCESS: E2EE Key Exchange established for peer=$effectivePeerId " +
                        "(algo=${outcome.localAlgorithm}, isResponse=${frame.isResponse}, isReset=${frame.isReset}). " +
                        "Fingerprint=${outcome.fingerprint}"
                )
                diagnosticsTracker.updateKeyHandshakeComplete(true)
                diagnosticsTracker.updateSessionFingerprint(outcome.fingerprint)
                diagnosticsTracker.updateLastErrorMessage(null)

                if (!frame.isResponse) {
                    sendKeyExchangeResponseIfNeeded(
                        peerId = effectivePeerId,
                        remotePublicKeyBase64 = frame.publicKeyBase64,
                        localPub = outcome.localPublicKeyBase64,
                        localAlgo = outcome.localAlgorithm,
                        isReset = frame.isReset
                    )
                }
                _e2eeSessionReadyFlow.tryEmit(effectivePeerId)
                flushPendingRetries(readyPeerId = effectivePeerId)
                return
            }

            KeyEstablishStatus.FAILED -> {
                LayoverFileLogger.logError("Key exchange failed for peer=$effectivePeerId (algo=${frame.algorithm})")
                diagnosticsTracker.updateLastErrorMessage("E2EE key exchange failed")
            }
        }
    }

    private fun sendKeyExchangeResponseIfNeeded(
        peerId: String,
        remotePublicKeyBase64: String,
        localPub: String?,
        localAlgo: String?,
        isReset: Boolean
    ) {
        val pub = localPub ?: sessionCryptoManager.getLocalPublicKeyBase64() ?: return
        val algo = localAlgo ?: sessionCryptoManager.getAlgorithmName()
        val now = System.currentTimeMillis()
        val shouldRespond = synchronized(handshakeLock) {
            val alreadyRespondedSame = lastRespondedRemotePublicKey == remotePublicKeyBase64
            val allowResetReply = isReset && (now - lastResetResponseTimeMs) >= RESET_RESPONSE_DEBOUNCE_MS
            if (!alreadyRespondedSame || allowResetReply) {
                hasSentKeyExchange = true
                lastRespondedRemotePublicKey = remotePublicKeyBase64
                lastKeyExchangeSentMs = now
                if (isReset) {
                    lastResetResponseTimeMs = now
                }
                true
            } else {
                false
            }
        }
        if (!shouldRespond) return

        val localId = currentUserProfile.handle.ifEmpty { "local" }
        val responsePayload = WireFrameCodec.encodeKeyExchange(
            senderId = localId,
            publicKeyBase64 = pub,
            algorithm = algo,
            isResponse = true,
            isReset = isReset
        )
        LayoverFileLogger.log("Sending KeyExchange response to peer=$peerId (algo=$algo, isReset=$isReset)")
        gattSessionManager.sendFrame(responsePayload, collectPeerAliases(peerId, activePeerId, lastGattMac))
    }

    private fun triggerDecryptRecoveryRehandshake(peerId: String, peerAliases: Set<String>) {
        val recoveryKey = canonicalRecoveryKey(peerId)
        val now = System.currentTimeMillis()
        val attempts = synchronized(handshakeLock) {
            val lastMs = lastDecryptRecoveryTimeMs[recoveryKey] ?: 0L
            val count = consecutiveDecryptRecoveries[recoveryKey] ?: 0
            if (now - lastMs < DECRYPT_RECOVERY_COOLDOWN_MS) {
                LayoverFileLogger.log("Decrypt recovery re-handshake throttled for peer=$peerId (cooldown active).")
                return
            }
            if (count >= MAX_CONSECUTIVE_DECRYPT_RECOVERIES) {
                LayoverFileLogger.logError(
                    "Decrypt recovery re-handshake cap ($MAX_CONSECUTIVE_DECRYPT_RECOVERIES) reached for peer=$peerId; " +
                        "avoiding infinite re-handshake loop."
                )
                return
            }
            val nextCount = count + 1
            lastDecryptRecoveryTimeMs[recoveryKey] = now
            consecutiveDecryptRecoveries[recoveryKey] = nextCount
            hasSentKeyExchange = false
            lastRespondedRemotePublicKey = null
            awaitingResetResponse = true
            nextCount
        }

        LayoverFileLogger.log(
            "Clearing stale E2EE session and initiating controlled recovery re-handshake " +
                "(attempt $attempts/$MAX_CONSECUTIVE_DECRYPT_RECOVERIES) for peer=$peerId"
        )
        sessionCryptoManager.clearPeerSession(peerAliases)
        diagnosticsTracker.updateKeyHandshakeComplete(false)
        diagnosticsTracker.updateSessionFingerprint(null)

        if (gattSessionManager.hasReadyChannel()) {
            initiateE2eeHandshake(isReset = true)
        } else {
            connectGattDevice(peerId)
        }
    }

    fun requestAvatarFetch(device: BluetoothDevice, mapKey: String, onLoaded: (ByteArray) -> Unit) {
        if (isPeerIdentifierBlocked(mapKey, device.address)) return
        gattSessionManager.fetchAvatarFromDevice(device, onLoaded)
    }

    override fun resetDiagnosticsCounters() {
        diagnosticsTracker.resetCounters()
    }

    fun updateSafetySettings(blocked: Set<String>, muted: Set<String>) {
        blockedPeerIds = blocked
        mutedPeerIds = muted
        val activeSessionIds = setOfNotNull(activePeerId, lastGattMac)
        discoveryManager.updateProtectedIdentifiers(blocked, muted, activeSessionIds)
        LayoverFileLogger.log("SAFETY SETTINGS UPDATE: blockedPeerIds=$blockedPeerIds, activePeerId=$activePeerId")
    }

    override fun sendBlockState(peerId: String, blocked: Boolean) {
        if (peerId.isBlank()) return
        linkOutboundPeerAliases(peerId)
        val peerAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
        val channelReady = gattSessionManager.isReadyForPeer(peerAliases) || gattSessionManager.hasReadyChannel()
        LayoverFileLogger.log(
            "sendBlockState to peerId=$peerId, blocked=$blocked, channelReady=$channelReady, aliases=$peerAliases"
        )
        if (!channelReady && !gattSessionManager.isClientConnecting()) {
            connectGattDevice(peerId)
        }
        val localId = currentUserProfile.handle.ifEmpty { "user" }
        val frame = WireFrameCodec.encodePeerBlockState(
            senderId = localId,
            blocked = blocked
        )
        val sent = gattSessionManager.sendFrame(
            text = frame,
            targetAliases = peerAliases,
            routePreference = GattRoutePreference.BOTH_IF_AVAILABLE
        )
        if (sent) {
            diagnosticsTracker.incrementMessagesSent()
        }
    }

    fun sendPeerPresence(
        peerId: String,
        isOnline: Boolean,
        timestampMillis: Long = System.currentTimeMillis()
    ): Boolean {
        if (peerId.isBlank()) return false
        if (isPeerIdentifierBlocked(peerId, activePeerId, lastGattMac)) return false
        if (isOnline && isPeerIdentifierMuted(peerId)) return false
        linkOutboundPeerAliases(peerId)
        val peerAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
        if (!gattSessionManager.isReadyForPeer(peerAliases)) {
            return false
        }
        val localId = currentUserProfile.handle.ifEmpty { "user" }
        val frame = WireFrameCodec.encodePeerPresence(
            senderId = localId,
            isOnline = isOnline,
            timestampMillis = timestampMillis
        )
        return gattSessionManager.sendFrame(
            text = frame,
            targetAliases = peerAliases,
            routePreference = GattRoutePreference.BOTH_IF_AVAILABLE
        )
    }

    private fun initiateE2eeHandshake(isReset: Boolean = false) {
        if (!gattSessionManager.hasReadyChannel()) {
            LayoverFileLogger.logThrottled(
                "key_exchange_skip_not_ready",
                "Skipping initiateE2eeHandshake(isReset=$isReset): GATT channel not yet ready."
            )
            return
        }

        val now = System.currentTimeMillis()
        val activeAliases = collectPeerAliases(activePeerId, lastGattMac)
        val alreadyConfirmed = !isReset &&
            sessionCryptoManager.hasSessionForPeer(activeAliases) &&
            !sessionCryptoManager.needsReconnectConfirmation(activeAliases)

        val shouldSend = synchronized(handshakeLock) {
            if (alreadyConfirmed && hasSentKeyExchange) {
                LayoverFileLogger.logThrottled(
                    "key_exchange_skip_established",
                    "KeyExchange already confirmed for active peer. Skipping duplicate send."
                )
                return
            }
            if (!isReset && hasSentKeyExchange && (now - lastKeyExchangeSentMs) < HANDSHAKE_DEBOUNCE_MS) {
                LayoverFileLogger.logThrottled(
                    "key_exchange_skip_debounce",
                    "KeyExchange recently sent; debouncing duplicate initiateE2eeHandshake."
                )
                return
            }
            hasSentKeyExchange = true
            lastKeyExchangeSentMs = now
            if (isReset) {
                awaitingResetResponse = true
            }
            true
        }
        if (!shouldSend) return

        LayoverFileLogger.log("Initiating E2EE key exchange handshake over GATT (isReset=$isReset)...")
        val pubKeyB64 = sessionCryptoManager.ensureLocalKeyPair()
        val algo = sessionCryptoManager.getAlgorithmName()
        val localId = currentUserProfile.handle.ifEmpty { "local" }

        val keyExchangePayload = WireFrameCodec.encodeKeyExchange(
            senderId = localId,
            publicKeyBase64 = pubKeyB64,
            algorithm = algo,
            isResponse = false,
            isReset = isReset
        )
        val sent = gattSessionManager.sendFrame(keyExchangePayload, activeAliases)
        if (sent) {
            diagnosticsTracker.incrementMessagesSent()
            if (!isReset) {
                diagnosticsTracker.updateLastErrorMessage(null)
            }
        } else {
            synchronized(handshakeLock) {
                hasSentKeyExchange = false
                lastKeyExchangeSentMs = 0L
                if (isReset) awaitingResetResponse = false
            }
            diagnosticsTracker.updateLastErrorMessage("Failed to send key exchange frame")
        }
    }

    fun updateProfile(userProfile: UserProfile) {
        val previousProfile = currentUserProfile
        val previousCompact = resolveTransferableCompactAvatarBytes(previousProfile)
        currentUserProfile = userProfile
        val newCompact = resolveTransferableCompactAvatarBytes(userProfile)

        // Always keep GATT Server's avatar characteristic immediately synced with the latest compact bytes.
        gattSessionManager.updateLocalAvatarBytes(newCompact)

        val avatarChanged = !previousCompact.contentEquals(newCompact)
        val profileMetaChanged = previousProfile.displayName != userProfile.displayName ||
            previousProfile.gender != userProfile.gender ||
            previousProfile.age != userProfile.age ||
            previousProfile.onlineKey != userProfile.onlineKey ||
            previousProfile.onlinePublicKey != userProfile.onlinePublicKey

        if ((avatarChanged || profileMetaChanged) && gattSessionManager.hasReadyChannel()) {
            LayoverFileLogger.log(
                "Local profile/avatar updated while GATT channel is active " +
                    "(avatarChanged=$avatarChanged, metaChanged=$profileMetaChanged, compactBytes=${newCompact?.size ?: 0}); " +
                    "pushing PROFILE_SYNC."
            )
            sendProfileSync(includeAvatar = true)
        }
    }

    override fun startDiscovery(visible: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastDiscoveryStartMs < 1000L && lastDiscoveryVisible == visible) {
            LayoverFileLogger.log("Debouncing duplicate startDiscovery(visible=$visible) call within 1s.")
            return
        }
        lastDiscoveryStartMs = now
        lastDiscoveryVisible = visible

        LayoverFileLogger.log("startDiscovery requested. visible=$visible")
        bleStateController.refreshPermissionAndAdapterState()
        val hasPerms = BlePermissionHelper.hasAllRequiredPermissions(context)
        val isEnabled = bluetoothAdapter?.isEnabled == true

        if (!hasPerms) {
            val err = "Required Bluetooth permissions are missing"
            LayoverFileLogger.logError("startDiscovery failed: $err")
            diagnosticsTracker.updateLastErrorMessage(err)
            onMissingPermissions?.invoke()
            return
        }

        if (!isEnabled) {
            val err = "Bluetooth is turned off"
            LayoverFileLogger.logError("startDiscovery failed: $err")
            diagnosticsTracker.updateLastErrorMessage(err)
            return
        }

        discoveryManager.startScanning()
        gattSessionManager.startServer()

        if (visible) {
            discoveryManager.startAdvertising(currentUserProfile.copy(isVisibleToNearby = true))
        } else {
            discoveryManager.stopAdvertising()
        }
    }

    override fun stopDiscovery() {
        LayoverFileLogger.log("stopDiscovery requested.")
        discoveryManager.stopScanning()
        discoveryManager.stopAdvertising()
    }

    private fun linkOutboundPeerAliases(peerId: String) {
        val discovered = discoveryManager.findDiscoveredPeer(peerId)
        val deviceMac = discoveryManager.getDiscoveredDevice(peerId)?.address
        val activeMatchesTarget = !isDistinctPeerDevId(activePeerId, peerId)
        PeerAliasRegistry.linkAliases(
            buildList {
                add(peerId)
                deviceMac?.let { add(it) }
                discovered?.id?.let { add(it) }
                discovered?.handle?.takeIf { it.isNotEmpty() }?.let { add(it) }
                if (activeMatchesTarget && activePeerId != null) add(activePeerId)
                if (activeMatchesTarget && lastGattMac != null) add(lastGattMac)
            }.filter { PeerAliasRegistry.isStablePeerIdentifier(it) }
        )
    }

    override fun sendConnectionRequest(peerId: String) {
        linkOutboundPeerAliases(peerId)
        val requestJobKey = PeerAliasRegistry.resolveStableIdentifiers(peerId).firstOrNull()?.lowercase()
            ?: peerId.trim().lowercase()
        activeDeclineDeliveryJobs.remove(requestJobKey)?.cancel()
        val now = System.currentTimeMillis()
        val peerAliases = collectPeerAliases(peerId, lastGattMac)
        val recentRequestExists = peerAliases.any { alias ->
            val lastTime = lastRequestTimeMap[alias.lowercase()] ?: 0L
            (now - lastTime) < 800L
        }
        if (recentRequestExists) {
            LayoverFileLogger.log("Debouncing duplicate sendConnectionRequest for peerId=$peerId within 800ms.")
            return
        }
        peerAliases.forEach { alias ->
            lastRequestTimeMap[alias.lowercase()] = now
        }

        LayoverFileLogger.log("sendConnectionRequest to peerId=$peerId")
        if (isPeerIdentifierBlocked(peerId)) {
            diagnosticsTracker.incrementBlockedDrops()
            return
        }
        val previousActivePeer = activePeerId
        activePeerId = peerId

        gattSessionManager.pruneStaleServerSubscribers("sendConnectionRequest")
        val canReuseChannel = ConnectionRequestPolicy.shouldReuseExistingGattChannel(
            isReadyForPeer = gattSessionManager.isReadyForPeer(peerAliases),
            hasReadyChannel = gattSessionManager.hasReadyChannel(),
            isDistinctPeer = isDistinctPeerDevId(previousActivePeer, peerId)
        )
        if (canReuseChannel) {
            LayoverFileLogger.log("Reusing active ready GATT channel for sendConnectionRequest to peerId=$peerId")
            if (!sessionCryptoManager.hasSessionForPeer(peerAliases)) {
                initiateE2eeHandshake(isReset = false)
            }
        } else if (ConnectionRequestPolicy.shouldInitiateNewGattClientConnect(
                canReuseExistingChannel = canReuseChannel,
                isClientConnecting = gattSessionManager.isClientConnecting()
            )
        ) {
            connectGattDevice(peerId)
        } else {
            LayoverFileLogger.log("GATT client connect already in progress for sendConnectionRequest to peerId=$peerId; queueing frame.")
        }

        val localName = currentUserProfile.displayName.ifEmpty { "Layover User" }
        val reqFrame = WireFrameCodec.encodeConnectionRequest(
            senderId = currentUserProfile.handle.ifEmpty { "user" },
            displayName = localName,
            gender = currentUserProfile.gender,
            age = currentUserProfile.age
        )
        val sent = gattSessionManager.sendFrame(
            text = reqFrame,
            targetAliases = peerAliases,
            routePreference = GattRoutePreference.BOTH_IF_AVAILABLE
        )
        if (sent) {
            diagnosticsTracker.incrementMessagesSent()
            diagnosticsTracker.updateLastErrorMessage(null)
        }
        sendProfileSync(peerId)
    }

    override fun acceptConnectionRequest(peerId: String) {
        linkOutboundPeerAliases(peerId)
        LayoverFileLogger.log("acceptConnectionRequest for peerId=$peerId")
        if (isPeerIdentifierBlocked(peerId)) {
            diagnosticsTracker.incrementBlockedDrops()
            return
        }
        val previousActivePeer = activePeerId
        activePeerId = peerId

        gattSessionManager.pruneStaleServerSubscribers("acceptConnectionRequest")
        val initialAliases = collectPeerAliases(peerId, lastGattMac)
        val canReuseChannel = ConnectionRequestPolicy.shouldReuseExistingGattChannel(
            isReadyForPeer = gattSessionManager.isReadyForPeer(initialAliases),
            hasReadyChannel = gattSessionManager.hasReadyChannel(),
            isDistinctPeer = isDistinctPeerDevId(previousActivePeer, peerId)
        )
        if (canReuseChannel) {
            LayoverFileLogger.log("Reusing active ready GATT channel for acceptConnectionRequest to peerId=$peerId")
            if (!sessionCryptoManager.hasSessionForPeer(initialAliases)) {
                initiateE2eeHandshake(isReset = false)
            }
        } else if (ConnectionRequestPolicy.shouldInitiateNewGattClientConnect(
                canReuseExistingChannel = canReuseChannel,
                isClientConnecting = gattSessionManager.isClientConnecting()
            )
        ) {
            connectGattDevice(peerId)
        } else {
            LayoverFileLogger.log("GATT client connect already in progress for acceptConnectionRequest to peerId=$peerId; queueing frame.")
        }

        val acceptFrame = WireFrameCodec.encodeConnectionAccept(
            senderId = currentUserProfile.handle.ifEmpty { "user" }
        )
        val acceptStartedAtMs = System.currentTimeMillis()
        val jobKey = PeerAliasRegistry.resolveStableIdentifiers(peerId).firstOrNull()?.lowercase()
            ?: peerId.trim().lowercase()
        activeDeclineDeliveryJobs.remove(jobKey)?.cancel()
        activeAcceptDeliveryJobs.remove(jobKey)?.cancel()
        val deliveryJob = scope.launch {
            try {
                deliverConnectionAcceptWithFallback(
                    peerId = peerId,
                    acceptFrame = acceptFrame,
                    isPeerBlocked = { isPeerIdentifierBlocked(peerId, activePeerId, lastGattMac) },
                    hasPeerRespondedSinceAccept = {
                        val currentAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
                        hasInboundPeerActivitySince(currentAliases, acceptStartedAtMs)
                    },
                    pruneStaleSubscribers = {
                        gattSessionManager.pruneStaleServerSubscribers("acceptConnectionRequest_attempt")
                    },
                    inspectRouteState = {
                        val currentAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
                        val plan = gattSessionManager.inspectOutboundRoutePlan(
                            currentAliases,
                            GattRoutePreference.PREFER_CLIENT
                        )
                        val hasReadyClient = gattSessionManager.hasReadyClientForPeer(currentAliases)
                        val readyForPeer = gattSessionManager.isReadyForPeer(currentAliases)
                        Triple(plan, hasReadyClient, readyForPeer)
                    },
                    refreshClientChannelForAccept = { preferFreshClient ->
                        refreshClientLinkForControlFrame(
                            peerId = peerId,
                            timeoutMs = 4_000L,
                            preferFreshClientReconnect = preferFreshClient
                        )
                    },
                    sendAcceptFrameWithRoute = { rawFrame, routePref ->
                        val currentAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
                        gattSessionManager.sendFrame(
                            text = rawFrame,
                            targetAliases = currentAliases,
                            routePreference = routePref
                        )
                    },
                    onAcceptFrameDispatched = {
                        diagnosticsTracker.incrementMessagesSent()
                        diagnosticsTracker.updateLastErrorMessage(null)
                        sendProfileSync(peerId)
                    }
                )
            } finally {
                activeAcceptDeliveryJobs.remove(jobKey)
            }
        }
        activeAcceptDeliveryJobs[jobKey] = deliveryJob
    }

    override fun declineConnectionRequest(peerId: String) {
        linkOutboundPeerAliases(peerId)
        val jobKey = PeerAliasRegistry.resolveStableIdentifiers(peerId).firstOrNull()?.lowercase()
            ?: peerId.trim().lowercase()
        activeAcceptDeliveryJobs.remove(jobKey)?.cancel()
        activeDeclineDeliveryJobs.remove(jobKey)?.cancel()
        LayoverFileLogger.log("declineConnectionRequest for peerId=$peerId")
        val declineFrame = WireFrameCodec.encodeConnectionDecline(
            senderId = currentUserProfile.handle.ifEmpty { "user" }
        )
        val deliveryJob = scope.launch {
            try {
                deliverConnectionDeclineWithFallback(
                    peerId = peerId,
                    declineFrame = declineFrame,
                    isPeerBlocked = { isPeerIdentifierBlocked(peerId, activePeerId, lastGattMac) },
                    pruneStaleSubscribers = {
                        gattSessionManager.pruneStaleServerSubscribers("declineConnectionRequest_attempt")
                    },
                    inspectRouteState = {
                        val currentAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
                        val plan = gattSessionManager.inspectOutboundRoutePlan(
                            currentAliases,
                            GattRoutePreference.PREFER_CLIENT
                        )
                        val hasReadyClient = gattSessionManager.hasReadyClientForPeer(currentAliases)
                        val readyForPeer = gattSessionManager.isReadyForPeer(currentAliases)
                        Triple(plan, hasReadyClient, readyForPeer)
                    },
                    refreshClientChannelForDecline = { preferFreshClient ->
                        refreshClientLinkForControlFrame(
                            peerId = peerId,
                            timeoutMs = 4_000L,
                            preferFreshClientReconnect = preferFreshClient
                        )
                    },
                    sendDeclineFrameWithRoute = { rawFrame, routePref ->
                        val currentAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
                        gattSessionManager.sendFrame(
                            text = rawFrame,
                            targetAliases = currentAliases,
                            routePreference = routePref
                        )
                    },
                    onDeclineFrameDispatched = {
                        diagnosticsTracker.incrementMessagesSent()
                        diagnosticsTracker.updateLastErrorMessage(null)
                    }
                )
            } finally {
                activeDeclineDeliveryJobs.remove(jobKey)
            }
        }
        activeDeclineDeliveryJobs[jobKey] = deliveryJob
    }

    @SuppressLint("MissingPermission")
    private fun resumeScanningIfEligible(forceRestart: Boolean = false) {
        if (!BlePermissionHelper.hasAllRequiredPermissions(context)) return
        if (bluetoothAdapter?.isEnabled != true) return
        if (forceRestart || !bleStateController.statusState.value.isScanning) {
            LayoverFileLogger.log("Resuming BLE scanning to track peer RPA MAC rotations (forceRestart=$forceRestart).")
            discoveryManager.startScanning()
        }
    }

    /**
     * Opens a GATT Client connection for [peerId], briefly restarting BLE scanning first if the
     * cached device MAC is missing, stale (older than [DISCOVERED_MAC_STALE_MS]), or matches a
     * recently failed/rotated [failedMac] so post-hotspot rotated RPA MACs are picked up cleanly.
     */
    @SuppressLint("MissingPermission")
    private suspend fun connectGattDeviceWithFreshScanIfNeeded(
        peerId: String,
        failedMac: String? = null
    ) {
        if (!BlePermissionHelper.hasAllRequiredPermissions(context) || bluetoothAdapter?.isEnabled != true) {
            return
        }
        val now = System.currentTimeMillis()
        val cachedRecord = discoveryManager.getDiscoveredDeviceRecord(peerId)
        val cachedMac = cachedRecord?.device?.address
        val isCachedStale = cachedRecord == null || (now - cachedRecord.lastSeenTimestamp) > DISCOVERED_MAC_STALE_MS
        val matchesFailed = failedMac != null && cachedMac != null && cachedMac.equals(failedMac, ignoreCase = true)

        if (isCachedStale || matchesFailed) {
            val scanStartMs = System.currentTimeMillis()
            LayoverFileLogger.log(
                "Scanning briefly for fresh/rotated BLE RPA MAC before CLIENT_WRITE connect: " +
                    "peerId=$peerId, cachedMac=$cachedMac, failedMac=$failedMac, isCachedStale=$isCachedStale"
            )
            resumeScanningIfEligible(forceRestart = true)
            val scanDeadline = scanStartMs + 1_800L
            while (System.currentTimeMillis() < scanDeadline) {
                delay(150L)
                val freshRecord = discoveryManager.getDiscoveredDeviceRecord(peerId)
                if (freshRecord != null) {
                    val freshMac = freshRecord.device.address
                    val rotated = failedMac != null && !freshMac.equals(failedMac, ignoreCase = true)
                    val refreshed = freshRecord.lastSeenTimestamp >= scanStartMs
                    if (rotated || refreshed) {
                        LayoverFileLogger.log(
                            "Fresh BLE scan result observed for CLIENT_WRITE recovery: peerId=$peerId, " +
                                "mac=$freshMac, rotated=$rotated, refreshed=$refreshed"
                        )
                        break
                    }
                }
            }
        }
        connectGattDevice(peerId)
    }

    @SuppressLint("MissingPermission")
    private fun handleGattReconnectRequest(failedMac: String?, reason: String): Boolean {
        val targetPeerId = activePeerId ?: failedMac
        LayoverFileLogger.log(
            "GATT reconnect/fallback requested: targetPeerId=$targetPeerId, failedMac=$failedMac, reason=$reason"
        )
        if (!failedMac.isNullOrBlank()) {
            lastFailedClientMac = failedMac
        }
        if (targetPeerId.isNullOrBlank()) {
            resumeScanningIfEligible()
            return false
        }
        if (!BlePermissionHelper.hasAllRequiredPermissions(context) || bluetoothAdapter?.isEnabled != true) {
            return false
        }

        val freshDevice = discoveryManager.getDiscoveredDevice(targetPeerId)
        if (freshDevice != null) {
            val rotated = failedMac != null && !freshDevice.address.equals(failedMac, ignoreCase = true)
            LayoverFileLogger.log(
                "GATT reconnect resolved peer device: targetPeerId=$targetPeerId, mac=${freshDevice.address}, " +
                    "rotatedFromFailedMac=$rotated (failedMac=$failedMac)"
            )
            lastGattMac = freshDevice.address
            PeerAliasRegistry.linkAliases(listOfNotNull(targetPeerId, failedMac, freshDevice.address))
            discoveryManager.stopScanning()
            gattSessionManager.connectToDevice(freshDevice)
            return true
        }

        LayoverFileLogger.log("GATT reconnect: no cached BluetoothDevice for $targetPeerId; resuming BLE scan for fresh RPA MAC.")
        resumeScanningIfEligible(forceRestart = true)
        return false
    }

    @SuppressLint("MissingPermission")
    private fun connectGattDevice(peerId: String) {
        if (!BlePermissionHelper.hasAllRequiredPermissions(context)) {
            LayoverFileLogger.logError("Cannot connect GATT device: permissions missing.")
            return
        }
        val adapter = bluetoothAdapter ?: return

        val targetDevice = discoveryManager.getDiscoveredDevice(peerId)
        if (targetDevice != null) {
            lastGattMac = targetDevice.address
            PeerAliasRegistry.linkAliases(listOf(peerId, targetDevice.address))
            LayoverFileLogger.log("Connecting GATT client to discovered BluetoothDevice: address=${targetDevice.address}")
            discoveryManager.stopScanning()
            gattSessionManager.connectToDevice(targetDevice)
            return
        }

        val resolvedMac = PeerAliasRegistry.resolveMacAddresses(peerId).lastOrNull()
            ?: peerId.takeIf { BluetoothAdapter.checkBluetoothAddress(it) }
        if (resolvedMac != null) {
            lastGattMac = resolvedMac
            PeerAliasRegistry.linkAliases(listOf(peerId, resolvedMac))
            val device = try {
                adapter.getRemoteDevice(resolvedMac)
            } catch (e: Exception) {
                LayoverFileLogger.logError("Failed to get remote device for MAC=$resolvedMac", e)
                null
            }

            if (device != null) {
                LayoverFileLogger.log("Connecting GATT client to resolved alias MAC=$resolvedMac for peerId=$peerId")
                discoveryManager.stopScanning()
                gattSessionManager.connectToDevice(device)
            } else {
                resumeScanningIfEligible()
                gattSessionManager.startServer()
            }
        } else {
            LayoverFileLogger.log("PeerId $peerId has no known Bluetooth MAC yet. Resuming scan & ensuring GATT server is listening.")
            resumeScanningIfEligible()
            gattSessionManager.startServer()
        }
    }

    private fun flushPendingRetries(readyPeerId: String? = null) {
        val effectiveReadyPeerId = readyPeerId?.takeIf { it.isNotBlank() } ?: activePeerId ?: lastGattMac
        val activeAliases = collectPeerAliases(readyPeerId, activePeerId, lastGattMac)
        if (!sessionCryptoManager.hasSessionForPeer(activeAliases)) return
        if (!gattSessionManager.hasReadyChannel()) return
        val remaining = mutableListOf<Triple<String, String, String>>()
        while (pendingEncryptedRetries.isNotEmpty()) {
            val item = pendingEncryptedRetries.poll() ?: break
            if (isOutgoingMessageAcknowledged(item.third)) {
                continue
            }
            val itemAliases = collectPeerAliases(item.first, readyPeerId, activePeerId, lastGattMac)
            if (sessionCryptoManager.hasSessionForPeer(itemAliases) &&
                !sessionCryptoManager.needsReconnectConfirmation(itemAliases)
            ) {
                sendMessage(item.first, item.second, item.third)
            } else {
                remaining.add(item)
            }
        }
        remaining.forEach { pendingEncryptedRetries.add(it) }

        val remainingDeletes = mutableListOf<Pair<String, String>>()
        while (pendingEncryptedDeleteRetries.isNotEmpty()) {
            val item = pendingEncryptedDeleteRetries.poll() ?: break
            val itemAliases = collectPeerAliases(item.first, readyPeerId, activePeerId, lastGattMac)
            if (sessionCryptoManager.hasSessionForPeer(itemAliases) &&
                !sessionCryptoManager.needsReconnectConfirmation(itemAliases)
            ) {
                sendDeleteMessage(item.first, item.second)
            } else {
                remainingDeletes.add(item)
            }
        }
        remainingDeletes.forEach { pendingEncryptedDeleteRetries.add(it) }

        val deliveredSnapshot = mutableListOf<Pair<String, List<String>>>()
        while (pendingDeliveredAckRetries.isNotEmpty()) {
            pendingDeliveredAckRetries.poll()?.let { deliveredSnapshot.add(it) }
        }
        val remainingDeliveredAcks = mutableListOf<Pair<String, List<String>>>()
        for (item in deliveredSnapshot) {
            val itemAliases = collectPeerAliases(item.first, readyPeerId, activePeerId, lastGattMac)
            if (sessionCryptoManager.hasSessionForPeer(itemAliases) &&
                !sessionCryptoManager.needsReconnectConfirmation(itemAliases)
            ) {
                sendMessageDeliveredAck(item.first, item.second)
            } else {
                remainingDeliveredAcks.add(item)
            }
        }
        remainingDeliveredAcks.forEach { pendingDeliveredAckRetries.add(it) }

        val seenSnapshot = mutableListOf<Pair<String, List<String>>>()
        while (pendingSeenAckRetries.isNotEmpty()) {
            pendingSeenAckRetries.poll()?.let { seenSnapshot.add(it) }
        }
        val remainingSeenAcks = mutableListOf<Pair<String, List<String>>>()
        for (item in seenSnapshot) {
            if (isPeerIdentifierMuted(item.first)) {
                LayoverFileLogger.log("Dropping queued MESSAGE_SEEN retry for muted peerId=${item.first}")
                continue
            }
            val itemAliases = collectPeerAliases(item.first, readyPeerId, activePeerId, lastGattMac)
            if (sessionCryptoManager.hasSessionForPeer(itemAliases) &&
                !sessionCryptoManager.needsReconnectConfirmation(itemAliases)
            ) {
                sendMessageSeenAck(item.first, item.second)
            } else {
                remainingSeenAcks.add(item)
            }
        }
        remainingSeenAcks.forEach { pendingSeenAckRetries.add(it) }

        onBleSessionReadyForPeer?.invoke(effectiveReadyPeerId)
    }

    fun sendMessageDeliveredAck(peerId: String, msgIds: List<String>): Boolean {
        return sendEncryptedMessageAck(peerId = peerId, msgIds = msgIds, isSeen = false)
    }

    fun sendMessageSeenAck(peerId: String, msgIds: List<String>): Boolean {
        return sendEncryptedMessageAck(peerId = peerId, msgIds = msgIds, isSeen = true)
    }

    private fun enqueuePendingAckRetry(peerId: String, cleanIds: List<String>, isSeen: Boolean) {
        val queue = if (isSeen) pendingSeenAckRetries else pendingDeliveredAckRetries
        if (queue.none { it.first.equals(peerId, ignoreCase = true) && it.second == cleanIds }) {
            queue.add(peerId to cleanIds)
        }
    }

    private fun sendEncryptedMessageAck(
        peerId: String,
        msgIds: List<String>,
        isSeen: Boolean
    ): Boolean {
        val cleanIds = msgIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (peerId.isBlank() || cleanIds.isEmpty()) return false
        if (isPeerIdentifierBlocked(peerId, activePeerId, lastGattMac)) {
            return false
        }
        if (isSeen && isPeerIdentifierMuted(peerId)) {
            LayoverFileLogger.log("Suppressed BLE MESSAGE_SEEN ACK for muted peerId=$peerId, msgIds=$cleanIds")
            return false
        }
        gattSessionManager.pruneStaleServerSubscribers(if (isSeen) "sendMessageSeenAck" else "sendMessageDeliveredAck")
        linkOutboundPeerAliases(peerId)
        val peerAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
        val readyForPeer = gattSessionManager.isReadyForPeer(peerAliases)
        val channelReady = readyForPeer || gattSessionManager.hasReadyChannel()
        val hasSession = sessionCryptoManager.hasSessionForPeer(peerAliases) &&
            !sessionCryptoManager.needsReconnectConfirmation(peerAliases)

        if (!channelReady || !hasSession) {
            enqueuePendingAckRetry(peerId, cleanIds, isSeen)
            if (!channelReady && !gattSessionManager.isClientConnecting()) {
                connectGattDevice(peerId)
            } else if (channelReady) {
                initiateE2eeHandshake(isReset = false)
            }
            return false
        }

        val localId = currentUserProfile.handle.ifEmpty { "user" }
        val payloadText = cleanIds.joinToString(",")
        val encrypted = sessionCryptoManager.encryptText(payloadText, peerAliases)
        if (encrypted == null) {
            enqueuePendingAckRetry(peerId, cleanIds, isSeen)
            initiateE2eeHandshake(isReset = false)
            return false
        }
        val wireFrame = if (isSeen) {
            WireFrameCodec.encodeMessageSeen(senderId = localId, encryptedMsgIdsPayload = encrypted)
        } else {
            WireFrameCodec.encodeMessageDelivered(senderId = localId, encryptedMsgIdsPayload = encrypted)
        }
        val ackRoutePreference = GattRoutePreference.BOTH_IF_AVAILABLE
        val sent = gattSessionManager.sendFrame(
            text = wireFrame,
            targetAliases = peerAliases,
            routePreference = ackRoutePreference
        )
        if (!sent) {
            enqueuePendingAckRetry(peerId, cleanIds, isSeen)
            if (!gattSessionManager.isClientConnecting()) {
                connectGattDevice(peerId)
            }
        } else if (isSeen && !readyForPeer && !gattSessionManager.hasReadyClientForPeer(peerAliases) && !gattSessionManager.isClientConnecting()) {
            connectGattDevice(peerId)
        }
        LayoverFileLogger.log(
            "Sent encrypted ${if (isSeen) "MESSAGE_SEEN" else "MESSAGE_DELIVERED"} ACK -> peerId=$peerId, msgIds=$cleanIds, route=$ackRoutePreference, sent=$sent"
        )
        return sent
    }

    private fun markOutgoingMessagesAcknowledged(msgIds: Collection<String>) {
        val cleanIds = msgIds.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleanIds.isEmpty()) return
        synchronized(acknowledgedOutgoingMsgIds) {
            acknowledgedOutgoingMsgIds.addAll(cleanIds)
            while (acknowledgedOutgoingMsgIds.size > 1_000) {
                val oldest = acknowledgedOutgoingMsgIds.firstOrNull() ?: break
                acknowledgedOutgoingMsgIds.remove(oldest)
            }
        }
        cleanIds.forEach { id ->
            _outgoingMessageAckedFlow.tryEmit(id)
            activeChatDeliveryJobs.remove(id)?.cancel()
        }
    }

    private fun isOutgoingMessageAcknowledged(msgId: String): Boolean {
        return synchronized(acknowledgedOutgoingMsgIds) {
            acknowledgedOutgoingMsgIds.contains(msgId)
        }
    }

    fun sendDeleteMessage(peerId: String, msgId: String): Boolean {
        if (msgId.isBlank()) return false
        if (isPeerIdentifierBlocked(peerId, activePeerId, lastGattMac)) {
            diagnosticsTracker.incrementBlockedDrops()
            return false
        }
        if (peerId.isNotEmpty()) {
            activePeerId = peerId
        }
        linkOutboundPeerAliases(peerId)
        val peerAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
        val readyForPeer = gattSessionManager.isReadyForPeer(peerAliases)
        val channelReady = readyForPeer || gattSessionManager.hasReadyChannel()
        val needsConfirm = sessionCryptoManager.needsReconnectConfirmation(peerAliases)

        if (!channelReady || needsConfirm) {
            LayoverFileLogger.log(
                "Deferring encrypted DELETE_MESSAGE(msgId=$msgId) for peerId=$peerId until GATT & E2EE confirmed " +
                    "(channelReady=$channelReady, needsConfirm=$needsConfirm)."
            )
            pendingEncryptedDeleteRetries.add(peerId to msgId)
            if (!channelReady && !gattSessionManager.isClientConnecting()) {
                connectGattDevice(peerId)
            } else if (channelReady) {
                initiateE2eeHandshake(isReset = false)
            }
            return false
        }

        val localId = currentUserProfile.handle.ifEmpty { "user" }
        val encryptedPayload = sessionCryptoManager.encryptText(msgId, peerAliases)
        return if (encryptedPayload != null) {
            val wirePayload = WireFrameCodec.encodeDeleteMessage(
                senderId = localId,
                encryptedMsgIdPayload = encryptedPayload
            )
            val sent = gattSessionManager.sendFrame(
                text = wirePayload,
                targetAliases = peerAliases,
                routePreference = GattRoutePreference.BOTH_IF_AVAILABLE
            )
            LayoverFileLogger.log("Sent encrypted DELETE_MESSAGE(msgId=$msgId) -> peerId=$peerId, sent=$sent")
            if (sent) {
                diagnosticsTracker.incrementMessagesSent()
            }
            sent
        } else {
            LayoverFileLogger.logError("Failed to encrypt DELETE_MESSAGE(msgId=$msgId) for peerId=$peerId; queueing retry.")
            pendingEncryptedDeleteRetries.add(peerId to msgId)
            if (gattSessionManager.hasReadyChannel()) {
                synchronized(handshakeLock) { hasSentKeyExchange = false }
                initiateE2eeHandshake(isReset = false)
            } else if (!gattSessionManager.isClientConnecting()) {
                connectGattDevice(peerId)
            }
            false
        }
    }

    override fun sendMessage(peerId: String, text: String, msgId: String) {
        if (isPeerIdentifierBlocked(peerId, activePeerId, lastGattMac)) {
            diagnosticsTracker.incrementBlockedDrops()
            return
        }
        if (peerId.isNotEmpty()) {
            activePeerId = peerId
        }
        gattSessionManager.pruneStaleServerSubscribers("sendMessage")
        linkOutboundPeerAliases(peerId)
        val peerAliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
        val readyForPeer = gattSessionManager.isReadyForPeer(peerAliases)
        val hasReadyClientForPeer = gattSessionManager.hasReadyClientForPeer(peerAliases)
        val hasLiveServerForPeer = gattSessionManager.hasLiveServerSubscriberForPeer(peerAliases)
        val channelReady = readyForPeer || gattSessionManager.hasReadyChannel()
        val needsConfirm = sessionCryptoManager.needsReconnectConfirmation(peerAliases)
        val routePlan = gattSessionManager.inspectOutboundRoutePlan(peerAliases, GattRoutePreference.PREFER_CLIENT)
        val resolvedMsgId = msgId.ifBlank { "msg_${System.currentTimeMillis()}" }

        LayoverFileLogger.log(
            "sendMessage routing for peerId=$peerId: msgId=$resolvedMsgId, primary=${routePlan.primary}, fallback=${routePlan.fallback}, " +
                "channelReady=$channelReady, readyForPeer=$readyForPeer, hasReadyClient=$hasReadyClientForPeer, " +
                "hasLiveServer=$hasLiveServerForPeer, needsConfirm=$needsConfirm, " +
                "clientConnecting=${gattSessionManager.isClientConnecting()}, aliases=$peerAliases"
        )

        if (!channelReady || needsConfirm) {
            LayoverFileLogger.log(
                "Deferring encrypted chat message for peerId=$peerId until GATT & E2EE session confirmed " +
                    "(channelReady=$channelReady, needsConfirm=$needsConfirm)."
            )
            pendingEncryptedRetries.add(Triple(peerId, text, resolvedMsgId))
            if (!channelReady && !gattSessionManager.isClientConnecting()) {
                connectGattDevice(peerId)
            } else if (channelReady) {
                initiateE2eeHandshake(isReset = false)
            }
            onBleChatDeliveryFallbackNeeded?.invoke(peerId, resolvedMsgId, text)
            return
        }

        if (!sessionCryptoManager.hasSessionForPeer(peerAliases)) {
            LayoverFileLogger.logError("E2EE key session missing for peerId=$peerId. Queueing message & initiating E2EE key exchange...")
            pendingEncryptedRetries.add(Triple(peerId, text, resolvedMsgId))
            if (gattSessionManager.hasReadyChannel()) {
                synchronized(handshakeLock) { hasSentKeyExchange = false }
                initiateE2eeHandshake(isReset = false)
            } else if (!gattSessionManager.isClientConnecting()) {
                connectGattDevice(peerId)
            }
            diagnosticsTracker.updateLastErrorMessage("E2EE key session missing - re-initiating handshake")
            onBleChatDeliveryFallbackNeeded?.invoke(peerId, resolvedMsgId, text)
            return
        }

        // Launch ACK-monitored delivery with automatic CLIENT_WRITE fallback/channel refresh if a
        // SERVER_NOTIFY-routed message receives no MESSAGE_DELIVERED ACK (e.g. after LocalOnlyHotspot
        // teardown or BLE RPA MAC rotation).
        activeChatDeliveryJobs.remove(resolvedMsgId)?.cancel()
        val deliveryJob = scope.launch {
            val thisJob = coroutineContext[Job]
            try {
                val deliveredOverBle = deliverOutgoingChatMessageWithFallback(
                    msgId = resolvedMsgId,
                    peerId = peerId,
                    text = text,
                    localPeerIdProvider = { currentUserProfile.handle.ifEmpty { "user" } },
                    isPeerBlocked = { isPeerIdentifierBlocked(peerId, activePeerId, lastGattMac) },
                    isAcknowledged = { isOutgoingMessageAcknowledged(resolvedMsgId) },
                    awaitAckOrTimeout = { timeoutMs ->
                        if (isOutgoingMessageAcknowledged(resolvedMsgId)) {
                            true
                        } else {
                            val acked = withTimeoutOrNull(timeoutMs) {
                                _outgoingMessageAckedFlow.first { it == resolvedMsgId }
                            } != null
                            acked || isOutgoingMessageAcknowledged(resolvedMsgId)
                        }
                    },
                    inspectRouteState = {
                        gattSessionManager.pruneStaleServerSubscribers("chat_delivery_inspect")
                        linkOutboundPeerAliases(peerId)
                        val aliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
                        val plan = gattSessionManager.inspectOutboundRoutePlan(aliases, GattRoutePreference.PREFER_CLIENT)
                        val readyClient = gattSessionManager.hasReadyClientForPeer(aliases)
                        val readyPeer = gattSessionManager.isReadyForPeer(aliases)
                        Triple(plan, readyClient, readyPeer)
                    },
                    proactivelyEnsureClientLink = {
                        if (!gattSessionManager.isClientConnecting() && peerId.isNotBlank()) {
                            connectGattDevice(peerId)
                        }
                    },
                    refreshPeerChannelForRetry = { preferFreshClient ->
                        refreshPeerGattChannelForRetry(
                            peerId = peerId,
                            timeoutMs = 4_500L,
                            preferFreshClientReconnect = preferFreshClient
                        )
                    },
                    encryptTextForPeer = { plainText ->
                        val aliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
                        sessionCryptoManager.encryptText(plainText, aliases)
                    },
                    sendFrameWithRoute = { wirePayload, routePref ->
                        val aliases = collectPeerAliases(peerId, activePeerId, lastGattMac)
                        val sent = gattSessionManager.sendFrame(
                            text = wirePayload,
                            targetAliases = aliases,
                            routePreference = routePref
                        )
                        if (sent) {
                            diagnosticsTracker.incrementMessagesSent()
                            diagnosticsTracker.updateLastErrorMessage(null)
                        } else {
                            diagnosticsTracker.updateLastErrorMessage("Failed to send message frame")
                        }
                        sent
                    }
                )
                if (!deliveredOverBle &&
                    !isOutgoingMessageAcknowledged(resolvedMsgId) &&
                    !isPeerIdentifierBlocked(peerId, activePeerId, lastGattMac)
                ) {
                    onBleChatDeliveryFallbackNeeded?.invoke(peerId, resolvedMsgId, text)
                }
            } finally {
                if (thisJob != null) {
                    activeChatDeliveryJobs.remove(resolvedMsgId, thisJob)
                }
            }
        }
        activeChatDeliveryJobs[resolvedMsgId] = deliveryJob
    }

    fun cleanup() {
        stopDiscovery()
        rateLimiter.clearAll()
        sessionCryptoManager.clearSession()
        synchronized(handshakeLock) {
            hasSentKeyExchange = false
            lastRespondedRemotePublicKey = null
            lastResetResponseTimeMs = 0L
            lastKeyExchangeSentMs = 0L
            awaitingResetResponse = false
        }
        lastDecryptRecoveryTimeMs.clear()
        consecutiveDecryptRecoveries.clear()
        activeChatDeliveryJobs.values.forEach { it.cancel() }
        activeChatDeliveryJobs.clear()
        activeAcceptDeliveryJobs.values.forEach { it.cancel() }
        activeAcceptDeliveryJobs.clear()
        activeDeclineDeliveryJobs.values.forEach { it.cancel() }
        activeDeclineDeliveryJobs.clear()
        synchronized(acknowledgedOutgoingMsgIds) {
            acknowledgedOutgoingMsgIds.clear()
        }
        pendingEncryptedRetries.clear()
        pendingEncryptedDeleteRetries.clear()
        pendingDeliveredAckRetries.clear()
        pendingSeenAckRetries.clear()
        gattSessionManager.cleanup()
    }
}
