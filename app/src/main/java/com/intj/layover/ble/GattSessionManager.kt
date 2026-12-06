package com.intj.layover.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import com.intj.layover.diagnostics.LayoverFileLogger
import com.intj.layover.p2p.P2PMessageFrame
import com.intj.layover.p2p.RfcommConnectionState
import com.intj.layover.p2p.WireFrameCodec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

enum class GattOutboundRoute {
    CLIENT_WRITE,
    SERVER_NOTIFY,
    NONE
}

enum class GattRoutePreference {
    AUTO,
    PREFER_CLIENT,
    PREFER_SERVER,
    BOTH_IF_AVAILABLE
}

data class GattOutboundRoutePlan(
    val primary: GattOutboundRoute,
    val fallback: GattOutboundRoute = GattOutboundRoute.NONE
)

data class GattReadinessSnapshot(
    val hasActiveClient: Boolean,
    val clientConnected: Boolean,
    val clientServicesDiscovered: Boolean,
    val clientRxAvailable: Boolean,
    val clientDescriptorWriteInFlight: Boolean,
    val clientNotificationsReady: Boolean,
    val hasActiveServer: Boolean,
    val serverHasSubscribedClient: Boolean,
    val connectionState: RfcommConnectionState
)

class GattSessionManager(
    private val context: Context
) {
    companion object {
        val LAYOVER_GATT_SERVICE_UUID: UUID = UUID.fromString("7f41a0d8-5526-4b6a-9f5b-6147e4b2a8d1")
        val LAYOVER_TX_CHAR_UUID: UUID = UUID.fromString("9a51c3e2-4b18-4d7a-8c2f-1e6b9f3a7042")
        val LAYOVER_RX_CHAR_UUID: UUID = UUID.fromString("9a51c3e2-4b18-4d7a-8c2f-1e6b9f3a7043")
        val LAYOVER_AVATAR_CHAR_UUID: UUID = UUID.fromString("9a51c3e2-4b18-4d7a-8c2f-1e6b9f3a7044")
        val CLIENT_CONFIG_DESCRIPTOR_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val AVATAR_CHUNK_SIZE = 500
        private const val MAX_DESCRIPTOR_START_RETRIES = 3
        const val DEFAULT_ATT_MTU = 23
        const val ATT_HEADER_OVERHEAD = 3
        const val MIN_SAFE_GATT_CHUNK_BYTES = 20
        const val MAX_SAFE_GATT_CHUNK_BYTES = 480
        const val MAX_OUTBOUND_FRAME_BYTES = 65_536
        const val MAX_BLE_COMPACT_AVATAR_TRANSFER_BYTES = 24 * 1024
        const val STALE_INCOMING_BUFFER_MS = 3_500L
        const val SERVER_MULTI_CHUNK_PACING_MS = 12L
        const val SERVER_LARGE_MULTI_CHUNK_PACING_MS = 4L

        /**
         * Resolves the safe ATT MTU to use when sending GATT Server notifications to a client.
         * Never falls back to an unrelated outbound GATT Client's [negotiatedClientMtu], because
         * using a larger MTU than the inbound client negotiated causes silent BLE truncation on
         * multi-chunk frames such as `PHOTO_PREVIEW`.
         */
        fun resolveServerClientMtu(knownServerMtu: Int?): Int {
            return knownServerMtu?.takeIf { it >= DEFAULT_ATT_MTU } ?: DEFAULT_ATT_MTU
        }

        /**
         * Wraps raw compact avatar bytes with the 4-byte big-endian length prefix expected by
         * [fetchAvatarFromDevice]. Returns a 4-byte zero header only when [avatarBytes] is empty.
         */
        fun buildFramedAvatarPayload(avatarBytes: ByteArray?): ByteArray {
            if (avatarBytes == null || avatarBytes.isEmpty()) {
                return ByteBuffer.allocate(4).putInt(0).array()
            }
            return ByteBuffer.allocate(4 + avatarBytes.size)
                .putInt(avatarBytes.size)
                .put(avatarBytes)
                .array()
        }

        /**
         * Computes a safe GATT Read Response chunk size for [LAYOVER_AVATAR_CHAR_UUID] reads,
         * capping to the client's negotiated ATT MTU - 1 when known so slices are never silently
         * truncated while advancing [avatarReadOffsets].
         */
        fun computeAvatarReadChunkSize(negotiatedMtu: Int?): Int {
            if (negotiatedMtu == null || negotiatedMtu <= 0) return AVATAR_CHUNK_SIZE
            return min(AVATAR_CHUNK_SIZE, (negotiatedMtu - 1).coerceAtLeast(MIN_SAFE_GATT_CHUNK_BYTES))
        }

        fun isAllowedOutboundFrame(text: String): Boolean {
            return WireFrameCodec.isValidOutboundFrame(text)
        }

        /**
         * Returns true when [data] starts with a valid 4-byte Layover frame length header
         * followed immediately by a known `WireFrameCodec.VALID_FRAME_PREFIXES` type + `|`.
         * Used to self-heal if an earlier multi-chunk frame was truncated/dropped mid-flight.
         */
        fun startsWithValidWireFrameHeader(data: ByteArray): Boolean {
            if (data.size < 8) return false
            val frameLen = ByteBuffer.wrap(data, 0, 4).int
            if (frameLen <= 0 || frameLen > MAX_OUTBOUND_FRAME_BYTES) return false
            val inspectEnd = min(data.size, 4 + 32)
            var pipeIdx = -1
            for (i in 4 until inspectEnd) {
                if (data[i] == '|'.code.toByte()) {
                    pipeIdx = i
                    break
                }
            }
            if (pipeIdx <= 4) return false
            val prefix = String(data, 4, pipeIdx - 4, Charsets.UTF_8)
            return prefix in WireFrameCodec.VALID_FRAME_PREFIXES
        }

        /**
         * Pure reassembly step used by [GattSessionManager.parseIncomingBytes] and unit tests.
         * Automatically clears stale (> [staleTimeoutMs]) or orphaned incomplete partial buffers
         * when a new framed WireFrame header arrives.
         */
        fun reassembleIncomingChunk(
            buffer: MutableList<Byte>,
            data: ByteArray,
            lastAppendMs: Long,
            nowMs: Long,
            staleTimeoutMs: Long = STALE_INCOMING_BUFFER_MS
        ): Pair<List<String>, String?> {
            var resetReason: String? = null
            if (buffer.isNotEmpty()) {
                val ageMs = if (lastAppendMs > 0L) (nowMs - lastAppendMs) else 0L
                if (lastAppendMs > 0L && ageMs > staleTimeoutMs) {
                    resetReason = "stale_partial_buffer_${buffer.size}B_age_${ageMs}ms"
                    buffer.clear()
                } else if (startsWithValidWireFrameHeader(data)) {
                    resetReason = "orphaned_partial_buffer_${buffer.size}B_new_frame_header"
                    buffer.clear()
                }
            }

            for (b in data) {
                buffer.add(b)
            }

            val frames = mutableListOf<String>()
            while (buffer.size >= 4) {
                val lenBytes = byteArrayOf(buffer[0], buffer[1], buffer[2], buffer[3])
                val frameLen = ByteBuffer.wrap(lenBytes).int
                if (frameLen <= 0 || frameLen > MAX_OUTBOUND_FRAME_BYTES) {
                    resetReason = "invalid_frame_len_$frameLen"
                    buffer.clear()
                    break
                }
                if (buffer.size >= 4 + frameLen) {
                    val frameBytes = ByteArray(frameLen)
                    for (idx in 0 until frameLen) {
                        frameBytes[idx] = buffer[4 + idx]
                    }
                    repeat(4 + frameLen) {
                        buffer.removeAt(0)
                    }
                    frames.add(String(frameBytes, Charsets.UTF_8))
                } else {
                    break
                }
            }
            return frames to resetReason
        }

        fun computeSafeChunkSize(negotiatedMtu: Int): Int {
            val mtuPayload = negotiatedMtu - ATT_HEADER_OVERHEAD
            return mtuPayload.coerceIn(MIN_SAFE_GATT_CHUNK_BYTES, MAX_SAFE_GATT_CHUNK_BYTES)
        }

        fun chunkGattPacket(
            packet: ByteArray,
            maxChunkSize: Int = MAX_SAFE_GATT_CHUNK_BYTES
        ): List<ByteArray> {
            if (packet.isEmpty()) return emptyList()
            val safeChunkSize = maxChunkSize.coerceIn(MIN_SAFE_GATT_CHUNK_BYTES, MAX_SAFE_GATT_CHUNK_BYTES)
            if (packet.size <= safeChunkSize) return listOf(packet)
            val chunks = ArrayList<ByteArray>((packet.size + safeChunkSize - 1) / safeChunkSize)
            var offset = 0
            while (offset < packet.size) {
                val end = min(packet.size, offset + safeChunkSize)
                chunks.add(packet.copyOfRange(offset, end))
                offset = end
            }
            return chunks
        }

        fun isClientReadyForOutbound(snapshot: GattReadinessSnapshot): Boolean {
            return snapshot.hasActiveClient &&
                snapshot.connectionState == RfcommConnectionState.CONNECTED &&
                snapshot.clientConnected &&
                snapshot.clientServicesDiscovered &&
                snapshot.clientRxAvailable &&
                !snapshot.clientDescriptorWriteInFlight &&
                snapshot.clientNotificationsReady
        }

        fun isServerReadyForOutbound(snapshot: GattReadinessSnapshot): Boolean {
            return snapshot.hasActiveServer &&
                snapshot.connectionState == RfcommConnectionState.CONNECTED &&
                snapshot.serverHasSubscribedClient
        }

        /**
         * Selects primary and fallback outbound GATT delivery routes:
         * - When a GATT client is connected and actively discovering services/subscribing, holds flush
         *   until client setup completes (preventing premature races during initial handshake).
         * - When both GATT client and GATT server are ready, enables automatic fallback to the
         *   opposite GATT direction if the primary direction fails.
         * - When no client is active (or a client hasn't connected yet) and GATT server has a
         *   subscribed peer, routes via GATT Server notify.
         */
        fun selectOutboundRoutePlan(
            snapshot: GattReadinessSnapshot,
            preferServer: Boolean = false
        ): GattOutboundRoutePlan {
            val clientReady = isClientReadyForOutbound(snapshot)
            val serverReady = isServerReadyForOutbound(snapshot)
            return when {
                clientReady && serverReady -> {
                    if (preferServer) {
                        GattOutboundRoutePlan(
                            primary = GattOutboundRoute.SERVER_NOTIFY,
                            fallback = GattOutboundRoute.CLIENT_WRITE
                        )
                    } else {
                        GattOutboundRoutePlan(
                            primary = GattOutboundRoute.CLIENT_WRITE,
                            fallback = GattOutboundRoute.SERVER_NOTIFY
                        )
                    }
                }
                clientReady -> GattOutboundRoutePlan(
                    primary = GattOutboundRoute.CLIENT_WRITE,
                    fallback = GattOutboundRoute.NONE
                )
                (!snapshot.hasActiveClient || !snapshot.clientConnected) && serverReady -> GattOutboundRoutePlan(
                    primary = GattOutboundRoute.SERVER_NOTIFY,
                    fallback = GattOutboundRoute.NONE
                )
                else -> GattOutboundRoutePlan(
                    primary = GattOutboundRoute.NONE,
                    fallback = GattOutboundRoute.NONE
                )
            }
        }

        fun shouldPreferServerRoute(
            snapshot: GattReadinessSnapshot,
            targetAliases: Set<String>,
            lastServerInboundMac: String?,
            lastServerInboundMs: Long,
            lastClientOutboundSuccessMs: Long,
            lastClientInboundMs: Long
        ): Boolean {
            if (!isServerReadyForOutbound(snapshot)) return false
            if (!isClientReadyForOutbound(snapshot)) return true
            val targetMatchesServer = lastServerInboundMac != null &&
                (targetAliases.isEmpty() || targetAliases.any { it.equals(lastServerInboundMac, ignoreCase = true) })
            val latestClientActivityMs = maxOf(lastClientOutboundSuccessMs, lastClientInboundMs)
            return targetMatchesServer && lastServerInboundMs > latestClientActivityMs
        }

        /**
         * Strict readiness gate:
         * - When a GATT client connection is connected and mid-discovery/subscription, waits before
         *   flushing.
         * - Otherwise allows flushing whenever either a ready GATT client or a subscribed GATT
         *   server channel is available.
         */
        fun canFlushOutboundQueue(snapshot: GattReadinessSnapshot): Boolean {
            return selectOutboundRoutePlan(snapshot).primary != GattOutboundRoute.NONE
        }

        /**
         * Orders subscribed GATT Server client addresses so live connected addresses matching the
         * target peer's known aliases/MACs are notified first (preferring [mostRecentInboundAddress]
         * and newest subscriptions), followed by any other live subscribed clients as a resilience
         * fallback across unlinked RPA MAC rotations.
         *
         * When [connectedAddresses] is non-empty and intersects [subscribedAddresses], disconnected
         * stale entries are excluded so notifications are never wasted on dead MACs.
         */
        fun selectServerNotificationTargets(
            subscribedAddresses: List<String>,
            preferredAliases: Set<String>,
            connectedAddresses: Set<String> = emptySet(),
            mostRecentInboundAddress: String? = null
        ): List<String> {
            if (subscribedAddresses.isEmpty()) return emptyList()
            val dedupedNewestFirst = LinkedHashMap<String, String>()
            for (addr in subscribedAddresses.asReversed()) {
                val clean = addr.trim()
                if (clean.isNotEmpty()) {
                    dedupedNewestFirst.putIfAbsent(clean.lowercase(), clean)
                }
            }
            val orderedAll = dedupedNewestFirst.values.toList()
            val normalizedConnected = connectedAddresses
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .toSet()
            val liveCandidates = if (normalizedConnected.isNotEmpty()) {
                orderedAll.filter { it.lowercase() in normalizedConnected }.ifEmpty { orderedAll }
            } else {
                orderedAll
            }

            val normalizedRecent = mostRecentInboundAddress?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            fun promoteMostRecent(list: List<String>): List<String> {
                if (normalizedRecent == null || list.size <= 1) return list
                val recent = list.firstOrNull { it.lowercase() == normalizedRecent } ?: return list
                return listOf(recent) + list.filterNot { it.lowercase() == normalizedRecent }
            }

            if (preferredAliases.isEmpty()) return promoteMostRecent(liveCandidates)
            val normalizedAliases = preferredAliases.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
            val matching = promoteMostRecent(liveCandidates.filter { it.lowercase() in normalizedAliases })
            val others = promoteMostRecent(liveCandidates.filterNot { it.lowercase() in normalizedAliases })
            return matching + others
        }

        /**
         * Identifies stale subscribed GATT Server client addresses that are no longer reported as
         * connected by the Bluetooth stack, while honoring a brief recent-inbound grace window so
         * transient Android `getConnectedDevices(GATT_SERVER)` lag never drops an actively writing peer.
         */
        fun identifyStaleSubscribedAddresses(
            subscribedAddresses: List<String>,
            liveConnectedAddresses: Set<String>,
            lastServerInboundMac: String?,
            lastServerInboundMs: Long,
            nowMs: Long,
            recentInboundGraceMs: Long = 5_000L
        ): Set<String> {
            if (subscribedAddresses.isEmpty()) return emptySet()
            val normalizedLive = liveConnectedAddresses
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .toSet()
            val inboundAgeMs = if (lastServerInboundMs > 0L && nowMs >= lastServerInboundMs) {
                nowMs - lastServerInboundMs
            } else {
                Long.MAX_VALUE
            }
            val stale = LinkedHashSet<String>()
            for (raw in subscribedAddresses) {
                val addr = raw.trim()
                if (addr.isEmpty()) continue
                val addrLower = addr.lowercase()
                val matchesRecentInbound = lastServerInboundMac?.equals(addr, ignoreCase = true) == true
                val isLive = if (normalizedLive.isNotEmpty()) {
                    addrLower in normalizedLive || (matchesRecentInbound && inboundAgeMs < 2_000L)
                } else {
                    matchesRecentInbound && inboundAgeMs < recentInboundGraceMs
                }
                if (!isLive) {
                    stale.add(addr)
                }
            }
            return stale
        }

        /**
         * Evaluates whether a live, outbound-ready GATT channel exists specifically for one of
         * [candidateAliasesOrMacs]:
         * - Ready outbound GATT Client (`CLIENT_WRITE`) whose remote MAC matches an alias, OR
         * - Live subscribed GATT Server client (`SERVER_NOTIFY`, verified against
         *   [liveServerConnectedAddresses] when [hasAuthoritativeServerConnectedList] is true)
         *   whose MAC matches an alias.
         */
        fun hasLiveRouteForPeer(
            snapshot: GattReadinessSnapshot,
            activeClientMac: String?,
            subscribedServerAddresses: List<String>,
            candidateAliasesOrMacs: Set<String>,
            liveServerConnectedAddresses: Set<String> = emptySet(),
            hasAuthoritativeServerConnectedList: Boolean = false,
            lastServerInboundMac: String? = null,
            lastServerInboundMs: Long = 0L,
            nowMs: Long = 0L
        ): Boolean {
            if (!canFlushOutboundQueue(snapshot)) return false
            val normalizedTargets = candidateAliasesOrMacs
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .toSet()

            if (isClientReadyForOutbound(snapshot)) {
                val clientMac = activeClientMac?.trim()?.lowercase()
                if (normalizedTargets.isEmpty() || (clientMac != null && clientMac in normalizedTargets)) {
                    return true
                }
            }

            if (isServerReadyForOutbound(snapshot)) {
                val stale = if (hasAuthoritativeServerConnectedList) {
                    identifyStaleSubscribedAddresses(
                        subscribedAddresses = subscribedServerAddresses,
                        liveConnectedAddresses = liveServerConnectedAddresses,
                        lastServerInboundMac = lastServerInboundMac,
                        lastServerInboundMs = lastServerInboundMs,
                        nowMs = nowMs
                    ).map { it.lowercase() }.toSet()
                } else {
                    emptySet()
                }
                val liveSubscribed = subscribedServerAddresses
                    .map { it.trim().lowercase() }
                    .filter { it.isNotEmpty() && it !in stale }
                if (normalizedTargets.isEmpty()) {
                    return liveSubscribed.isNotEmpty()
                }
                if (liveSubscribed.any { it in normalizedTargets }) {
                    return true
                }
            }

            return false
        }

        /**
         * Selects the outbound [GattRoutePreference] for a `CHAT_ENCRYPTED` delivery attempt:
         * - Attempt 1: Prefers ATT-acknowledged `CLIENT_WRITE` when a live peer route exists (still
         *   falling back seamlessly to `SERVER_NOTIFY` when server-only); uses `BOTH_IF_AVAILABLE`
         *   if no live session explicitly matches the peer's known aliases/MACs yet.
         * - Attempt 2: Uses `PREFER_CLIENT` when a ready `CLIENT_WRITE` route is now available,
         *   otherwise `BOTH_IF_AVAILABLE` to reach all live subscribed clients.
         * - Attempt 3+: Uses `BOTH_IF_AVAILABLE` to maximize delivery across every live route.
         */
        fun selectChatRoutePreference(
            attempt: Int,
            hasReadyClientRoute: Boolean,
            readyForPeer: Boolean
        ): GattRoutePreference = when {
            attempt <= 1 -> if (readyForPeer) GattRoutePreference.PREFER_CLIENT else GattRoutePreference.BOTH_IF_AVAILABLE
            attempt == 2 -> if (hasReadyClientRoute) GattRoutePreference.PREFER_CLIENT else GattRoutePreference.BOTH_IF_AVAILABLE
            else -> GattRoutePreference.BOTH_IF_AVAILABLE
        }

        /**
         * Enqueues an outbound frame while deduplicating stale queued KEY_EXCHANGE, connection
         * control frames, PROFILE_SYNC, retried per-transfer photo frames, and retried per-message
         * `CHAT_ENCRYPTED` frames:
         * - Latest KEY_EXCHANGE is prioritized at the very front.
         * - CONNECTION_REQUEST / CONNECTION_ACCEPT / CONNECTION_DECLINE are placed immediately
         *   after any leading KEY_EXCHANGE and ALWAYS ahead of large multi-chunk PROFILE_SYNC
         *   and bulk frames so connection handshakes are never head-of-line blocked.
         */
        fun enqueueOutboundFrame(queue: ConcurrentLinkedDeque<String>, frame: String) {
            val frameType = frame.substringBefore("|")
            if (frameType == "KEY_EXCHANGE") {
                queue.removeIf { it.startsWith("KEY_EXCHANGE|") }
                queue.addFirst(frame)
            } else if (ConnectionRequestPolicy.isConnectionControlFrame(frameType)) {
                val prefix = "$frameType|"
                queue.removeIf { it.startsWith(prefix) }
                val leadingKeyExchanges = mutableListOf<String>()
                while (queue.peekFirst()?.startsWith("KEY_EXCHANGE|") == true) {
                    queue.pollFirst()?.let { leadingKeyExchanges.add(it) }
                }
                queue.addFirst(frame)
                for (i in leadingKeyExchanges.lastIndex downTo 0) {
                    queue.addFirst(leadingKeyExchanges[i])
                }
            } else if (frameType == "PROFILE_SYNC") {
                queue.removeIf { it.startsWith("PROFILE_SYNC|") }
                queue.addLast(frame)
            } else if (frameType == "PHOTO_DOWNLOAD_REQUEST") {
                queue.removeIf { it == frame }
                queue.addLast(frame)
            } else if (frameType == "PHOTO_PREVIEW" || frameType == "WIFI_AP_READY" || frameType == "CHAT_ENCRYPTED") {
                val parts = frame.split("|", limit = 3)
                if (parts.size >= 2 && parts[1].isNotBlank()) {
                    val itemPrefix = "${parts[0]}|${parts[1]}|"
                    queue.removeIf { it.startsWith(itemPrefix) }
                }
                queue.addLast(frame)
            } else {
                queue.addLast(frame)
            }
        }
    }

    private val scope = CoroutineScope(Dispatchers.IO + Job())

    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter = bluetoothManager?.adapter

    private val _connectionState = MutableStateFlow(RfcommConnectionState.DISCONNECTED)
    val connectionState: StateFlow<RfcommConnectionState> = _connectionState.asStateFlow()

    private val _isGattReady = MutableStateFlow(false)
    val isGattReady: StateFlow<Boolean> = _isGattReady.asStateFlow()

    private val _incomingMessages = MutableSharedFlow<P2PMessageFrame>(extraBufferCapacity = 128)
    val incomingMessages: SharedFlow<P2PMessageFrame> = _incomingMessages.asSharedFlow()

    var onGattReady: (() -> Unit)? = null
    var onReconnectRequested: ((failedMac: String?, reason: String) -> Boolean)? = null
    var onClientLinkClosed: ((closedMac: String?, status: Int) -> Unit)? = null
    var onOutboundFrameTransmitted: ((rawFrame: String) -> Unit)? = null
    var compactAvatarBytesProvider: (() -> ByteArray?)? = null

    @Volatile
    private var cachedCompactAvatarBytes: ByteArray = ByteArray(0)
    @Volatile
    private var hostedAvatarCharacteristic: BluetoothGattCharacteristic? = null

    private var gattServer: BluetoothGattServer? = null
    @Volatile
    private var activeGattClient: BluetoothGatt? = null
    @Volatile
    private var connectedDevice: BluetoothDevice? = null

    private val incomingBuffers = ConcurrentHashMap<String, MutableList<Byte>>()
    private val incomingBufferLastAppendMs = ConcurrentHashMap<String, Long>()
    private val pendingOutboundFrames = ConcurrentLinkedDeque<String>()
    private val frameTargetAliases = ConcurrentHashMap<String, Set<String>>()
    private val frameRoutePreferences = ConcurrentHashMap<String, GattRoutePreference>()
    private val isFlushingQueue = AtomicBoolean(false)
    private val subscribedClients = mutableListOf<BluetoothDevice>()
    private val avatarReadBuffers = ConcurrentHashMap<String, ByteArrayOutputStream>()
    private val avatarReadOffsets = ConcurrentHashMap<String, Int>()
    private val serverClientMtuByAddress = ConcurrentHashMap<String, Int>()

    @Volatile
    private var negotiatedClientMtu: Int = DEFAULT_ATT_MTU

    @Volatile
    private var writeCompletion: CompletableDeferred<Boolean>? = null

    @Volatile
    private var notificationSentCompletion: CompletableDeferred<Boolean>? = null

    @Volatile
    private var clientConnectStartedMs: Long = 0L

    @Volatile
    private var lastClientReadyMs: Long = 0L

    @Volatile
    private var lastServerInboundMs: Long = 0L

    @Volatile
    private var lastServerInboundMac: String? = null

    @Volatile
    private var lastClientOutboundSuccessMs: Long = 0L

    @Volatile
    private var lastClientInboundMs: Long = 0L

    @Volatile
    private var lastClientInboundMac: String? = null

    @Volatile
    private var isClientConnected: Boolean = false

    @Volatile
    private var isClientServicesDiscovered: Boolean = false

    @Volatile
    private var isClientRxAvailable: Boolean = false

    @Volatile
    private var isDescriptorWriteInFlight: Boolean = false

    @Volatile
    private var isClientNotificationsReady: Boolean = false

    @Volatile
    private var hasTriggeredClientGattReady: Boolean = false

    @Volatile
    private var serverHasSubscribedClient: Boolean = false

    private fun currentReadinessSnapshot(): GattReadinessSnapshot {
        return GattReadinessSnapshot(
            hasActiveClient = activeGattClient != null,
            clientConnected = isClientConnected,
            clientServicesDiscovered = isClientServicesDiscovered,
            clientRxAvailable = isClientRxAvailable,
            clientDescriptorWriteInFlight = isDescriptorWriteInFlight,
            clientNotificationsReady = isClientNotificationsReady,
            hasActiveServer = gattServer != null,
            serverHasSubscribedClient = serverHasSubscribedClient,
            connectionState = _connectionState.value
        )
    }

    private fun shouldPreferServerFor(targetAliases: Set<String>): Boolean {
        return shouldPreferServerRoute(
            snapshot = currentReadinessSnapshot(),
            targetAliases = targetAliases,
            lastServerInboundMac = lastServerInboundMac,
            lastServerInboundMs = lastServerInboundMs,
            lastClientOutboundSuccessMs = lastClientOutboundSuccessMs,
            lastClientInboundMs = lastClientInboundMs
        )
    }

    fun inspectOutboundRoutePlan(
        targetAliases: Set<String> = emptySet(),
        routePreference: GattRoutePreference = GattRoutePreference.AUTO
    ): GattOutboundRoutePlan {
        val preferServer = when (routePreference) {
            GattRoutePreference.PREFER_CLIENT -> false
            GattRoutePreference.PREFER_SERVER -> true
            GattRoutePreference.AUTO,
            GattRoutePreference.BOTH_IF_AVAILABLE -> shouldPreferServerFor(targetAliases)
        }
        return selectOutboundRoutePlan(
            snapshot = currentReadinessSnapshot(),
            preferServer = preferServer
        )
    }

    fun hasReadyChannel(): Boolean = canFlushOutboundQueue(currentReadinessSnapshot())

    fun lastClientReadyTimestampMs(): Long = lastClientReadyMs

    fun activeClientMacAddress(): String? = activeGattClient?.device?.address

    @SuppressLint("MissingPermission")
    private fun queryLiveServerConnectedAddresses(): Pair<Set<String>, Boolean> {
        if (!BlePermissionHelper.hasAllRequiredPermissions(context)) return emptySet<String>() to false
        val bm = bluetoothManager ?: return emptySet<String>() to false
        if (bluetoothAdapter?.isEnabled != true) return emptySet<String>() to false
        return runCatching {
            val connected = bm.getConnectedDevices(BluetoothProfile.GATT_SERVER)
                ?.mapNotNull { it.address?.trim()?.takeIf { addr -> addr.isNotEmpty() } }
                ?.toSet()
                .orEmpty()
            connected to true
        }.getOrDefault(emptySet<String>() to false)
    }

    /**
     * Removes stale GATT Server subscribers that are no longer reported connected by Android's
     * Bluetooth stack (for example after `LocalOnlyHotspot` Wi-Fi/BLE coexistence or RPA MAC
     * rotation where `onConnectionStateChange(STATE_DISCONNECTED)` was delayed or dropped).
     */
    fun pruneStaleServerSubscribers(reason: String = "manual"): Int {
        val currentSubscribed = synchronized(subscribedClients) { subscribedClients.map { it.address } }
        if (currentSubscribed.isEmpty()) {
            serverHasSubscribedClient = false
            return 0
        }
        val (liveConnected, authoritative) = queryLiveServerConnectedAddresses()
        if (!authoritative) return 0

        val nowMs = System.currentTimeMillis()
        val staleAddresses = identifyStaleSubscribedAddresses(
            subscribedAddresses = currentSubscribed,
            liveConnectedAddresses = liveConnected,
            lastServerInboundMac = lastServerInboundMac,
            lastServerInboundMs = lastServerInboundMs,
            nowMs = nowMs
        )
        if (staleAddresses.isEmpty()) return 0

        val staleLower = staleAddresses.map { it.lowercase() }.toSet()
        val remaining = synchronized(subscribedClients) {
            subscribedClients.removeAll { it.address.lowercase() in staleLower }
            subscribedClients.toList()
        }
        staleAddresses.forEach { addr ->
            serverClientMtuByAddress.remove(addr.uppercase())
            avatarReadOffsets.remove(addr)
        }
        serverHasSubscribedClient = remaining.isNotEmpty()
        if (connectedDevice?.address?.lowercase() in staleLower) {
            connectedDevice = remaining.lastOrNull() ?: activeGattClient?.device
        }
        LayoverFileLogger.log(
            "Pruned ${staleAddresses.size} stale GATT Server subscriber(s) (reason=$reason): " +
                "removed=$staleAddresses, liveConnected=$liveConnected, remainingSubscribed=${remaining.size}"
        )
        if (!serverHasSubscribedClient && !isClientReadyForOutbound(currentReadinessSnapshot()) && activeGattClient == null) {
            _isGattReady.value = false
            setConnectionState(RfcommConnectionState.DISCONNECTED, "Pruned stale GATT server subscribers ($reason)")
        }
        return staleAddresses.size
    }

    fun hasReadyClientForPeer(candidateAliasesOrMacs: Set<String> = emptySet()): Boolean {
        if (!isClientReadyForOutbound(currentReadinessSnapshot())) return false
        if (candidateAliasesOrMacs.isEmpty()) return true
        val clientMac = activeGattClient?.device?.address ?: return false
        return candidateAliasesOrMacs.any { cand -> clientMac.equals(cand.trim(), ignoreCase = true) }
    }

    fun hasLiveServerSubscriberForPeer(candidateAliasesOrMacs: Set<String> = emptySet()): Boolean {
        val snapshot = currentReadinessSnapshot()
        if (!isServerReadyForOutbound(snapshot)) return false
        val subscribedAddresses = synchronized(subscribedClients) { subscribedClients.map { it.address } }
        val (liveConnected, authoritative) = queryLiveServerConnectedAddresses()
        val stale = if (authoritative) {
            identifyStaleSubscribedAddresses(
                subscribedAddresses = subscribedAddresses,
                liveConnectedAddresses = liveConnected,
                lastServerInboundMac = lastServerInboundMac,
                lastServerInboundMs = lastServerInboundMs,
                nowMs = System.currentTimeMillis()
            ).map { it.lowercase() }.toSet()
        } else {
            emptySet()
        }
        val liveSubscribed = subscribedAddresses.filter { it.lowercase() !in stale }
        if (candidateAliasesOrMacs.isEmpty()) return liveSubscribed.isNotEmpty()
        return liveSubscribed.any { addr ->
            candidateAliasesOrMacs.any { cand -> addr.equals(cand.trim(), ignoreCase = true) }
        }
    }

    fun isClientConnecting(): Boolean {
        val client = activeGattClient ?: return false
        if (isClientNotificationsReady && isClientRxAvailable) return false
        val elapsed = System.currentTimeMillis() - clientConnectStartedMs
        if (elapsed > 8_000L && !isClientConnected) {
            LayoverFileLogger.log("GATT Client connect to ${client.device?.address} appears stalled (${elapsed}ms); allowing reconnect.")
            return false
        }
        if (elapsed > 12_000L) {
            LayoverFileLogger.log("GATT Client setup to ${client.device?.address} appears stalled (${elapsed}ms, connected=$isClientConnected); allowing reconnect.")
            return false
        }
        return true
    }

    fun isSessionActiveOrConnectingFor(macAddress: String, peerKey: String): Boolean {
        val expanded = PeerAliasRegistry.resolveAliases(macAddress) +
            PeerAliasRegistry.resolveAliases(peerKey) +
            setOf(macAddress, peerKey)
        val hasLiveSessionOrConnect = _isGattReady.value || isClientConnecting() || serverHasSubscribedClient
        val activeAddresses = buildSet {
            activeGattClient?.device?.address?.let { add(it) }
            if (hasLiveSessionOrConnect) {
                connectedDevice?.address?.let { add(it) }
            }
            synchronized(subscribedClients) {
                subscribedClients.forEach { add(it.address) }
            }
        }
        return activeAddresses.any { active ->
            expanded.any { cand -> active.equals(cand, ignoreCase = true) }
        }
    }

    fun isReadyForPeer(candidateAliasesOrMacs: Set<String> = emptySet()): Boolean {
        val snapshot = currentReadinessSnapshot()
        val subscribedAddresses = synchronized(subscribedClients) { subscribedClients.map { it.address } }
        val (liveConnected, authoritative) = queryLiveServerConnectedAddresses()
        return hasLiveRouteForPeer(
            snapshot = snapshot,
            activeClientMac = activeGattClient?.device?.address,
            subscribedServerAddresses = subscribedAddresses,
            candidateAliasesOrMacs = candidateAliasesOrMacs,
            liveServerConnectedAddresses = liveConnected,
            hasAuthoritativeServerConnectedList = authoritative,
            lastServerInboundMac = lastServerInboundMac,
            lastServerInboundMs = lastServerInboundMs,
            nowMs = System.currentTimeMillis()
        )
    }

    private fun resetClientReadinessFlags() {
        isClientConnected = false
        isClientServicesDiscovered = false
        isClientRxAvailable = false
        isDescriptorWriteInFlight = false
        isClientNotificationsReady = false
        hasTriggeredClientGattReady = false
    }

    private fun setConnectionState(newState: RfcommConnectionState, errorDetail: String? = null) {
        _connectionState.value = newState
        val msg = "GATT ConnectionState: ${newState.name}" + (if (errorDetail != null) " - $errorDetail" else "")
        if (newState == RfcommConnectionState.FAILED) {
            LayoverFileLogger.logError(msg)
        } else {
            LayoverFileLogger.log(msg)
        }
    }

    /**
     * Immediately synchronizes the GATT Server's avatar characteristic payload whenever the local
     * [com.intj.layover.model.UserProfile] initializes or its profile picture changes, clearing
     * any in-progress per-device read offsets so peers never read stale/mixed chunks.
     */
    fun updateLocalAvatarBytes(avatarBytes: ByteArray?) {
        val nextBytes = avatarBytes?.takeIf { it.isNotEmpty() }?.copyOf() ?: ByteArray(0)
        val changed = !cachedCompactAvatarBytes.contentEquals(nextBytes)
        cachedCompactAvatarBytes = nextBytes
        if (changed) {
            avatarReadOffsets.clear()
        }
        val framedPayload = buildFramedAvatarPayload(nextBytes)
        hostedAvatarCharacteristic?.let { avatarChar ->
            @Suppress("DEPRECATION")
            avatarChar.value = framedPayload
        }
        if (changed || nextBytes.isNotEmpty()) {
            LayoverFileLogger.log(
                "GATT Server local avatar synced: rawBytes=${nextBytes.size}, framedTotal=${framedPayload.size}, " +
                    "serverActive=${gattServer != null}, offsetsCleared=$changed"
            )
        }
    }

    private fun resolveCurrentLocalAvatarBytes(): ByteArray {
        val cached = cachedCompactAvatarBytes
        if (cached.isNotEmpty()) return cached
        val provided = compactAvatarBytesProvider?.invoke()?.takeIf { it.isNotEmpty() }
        if (provided != null) {
            val copy = provided.copyOf()
            cachedCompactAvatarBytes = copy
            hostedAvatarCharacteristic?.let { avatarChar ->
                @Suppress("DEPRECATION")
                avatarChar.value = buildFramedAvatarPayload(copy)
            }
            return copy
        }
        return ByteArray(0)
    }

    @SuppressLint("MissingPermission")
    fun startServer() {
        if (!BlePermissionHelper.hasAllRequiredPermissions(context)) {
            setConnectionState(RfcommConnectionState.FAILED, "Bluetooth permissions missing for GATT server")
            return
        }
        val adapter = bluetoothAdapter ?: return
        if (!adapter.isEnabled) return

        if (gattServer != null) {
            LayoverFileLogger.log("GATT Server already active and hosting service.")
            return
        }

        setConnectionState(RfcommConnectionState.CONNECTING, "GATT Server starting...")

        val serverCallback = object : BluetoothGattServerCallback() {
            override fun onConnectionStateChange(device: BluetoothDevice?, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    LayoverFileLogger.log("GATT Server: Client connected: ${device?.address} (awaiting 0x2902 notification subscription)")
                    device?.address?.let {
                        avatarReadOffsets.remove(it)
                        incomingBuffers.remove(it)
                        incomingBufferLastAppendMs.remove(it)
                    }
                    // Do NOT mark ready or trigger E2EE handshake here; transient avatar probes connect
                    // only to read LAYOVER_AVATAR_CHAR_UUID and never subscribe to 0x2902 notifications.
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    val addr = device?.address
                    if (addr != null) {
                        avatarReadOffsets.remove(addr)
                        serverClientMtuByAddress.remove(addr.uppercase())
                        incomingBuffers.remove(addr)
                        incomingBufferLastAppendMs.remove(addr)
                    }
                    val wasSubscribed = device != null && synchronized(subscribedClients) {
                        subscribedClients.removeAll { it.address.equals(device.address, ignoreCase = true) }
                    }
                    val remainingSubscribed = synchronized(subscribedClients) { subscribedClients.isNotEmpty() }
                    serverHasSubscribedClient = remainingSubscribed

                    if (!wasSubscribed) {
                        LayoverFileLogger.log("GATT Server: Non-subscribed client disconnected (likely avatar probe): $addr; preserving session.")
                        return
                    }

                    LayoverFileLogger.log("GATT Server: Subscribed client disconnected: $addr (remainingSubscribed=$remainingSubscribed)")
                    notificationSentCompletion?.complete(false)
                    if (connectedDevice?.address.equals(addr, ignoreCase = true)) {
                        connectedDevice = synchronized(subscribedClients) { subscribedClients.lastOrNull() }
                            ?: activeGattClient?.device
                    }
                    if (!remainingSubscribed) {
                        val clientReady = isClientReadyForOutbound(currentReadinessSnapshot())
                        if (!clientReady && activeGattClient == null) {
                            setConnectionState(RfcommConnectionState.DISCONNECTED)
                            _isGattReady.value = false
                        }
                    }
                }
            }

            override fun onNotificationSent(device: BluetoothDevice?, status: Int) {
                val success = status == BluetoothGatt.GATT_SUCCESS
                if (!success) {
                    LayoverFileLogger.logError("GATT Server onNotificationSent FAILED: device=${device?.address}, status=$status")
                }
                notificationSentCompletion?.complete(success)
            }

            override fun onMtuChanged(device: BluetoothDevice?, mtu: Int) {
                if (device != null && mtu > DEFAULT_ATT_MTU) {
                    serverClientMtuByAddress[device.address.uppercase()] = mtu
                    LayoverFileLogger.log("GATT Server: Client MTU updated for ${device.address}: mtu=$mtu")
                }
            }

            override fun onCharacteristicReadRequest(
                device: BluetoothDevice?,
                requestId: Int,
                offset: Int,
                characteristic: BluetoothGattCharacteristic?
            ) {
                val targetDevice = device ?: return
                if (characteristic?.uuid?.equals(LAYOVER_AVATAR_CHAR_UUID) == true) {
                    val rawAvatar = resolveCurrentLocalAvatarBytes()
                    val framedPayload = buildFramedAvatarPayload(rawAvatar)
                    val chunkSize = computeAvatarReadChunkSize(serverClientMtuByAddress[targetDevice.address.uppercase()])

                    val trackedOffset = avatarReadOffsets[targetDevice.address]
                    val effectiveOffset = when {
                        offset > 0 -> offset
                        trackedOffset != null && trackedOffset < framedPayload.size -> trackedOffset
                        else -> 0
                    }

                    val slice = if (effectiveOffset >= framedPayload.size) {
                        avatarReadOffsets.remove(targetDevice.address)
                        ByteArray(0)
                    } else {
                        val end = min(framedPayload.size, effectiveOffset + chunkSize)
                        val chunk = framedPayload.copyOfRange(effectiveOffset, end)
                        val nextPos = end
                        if (nextPos >= framedPayload.size) {
                            avatarReadOffsets.remove(targetDevice.address)
                        } else {
                            avatarReadOffsets[targetDevice.address] = nextPos
                        }
                        chunk
                    }

                    LayoverFileLogger.log("GATT Server avatar read: device=${targetDevice.address}, reqOffset=$offset, effectiveOffset=$effectiveOffset, chunkSize=$chunkSize, framedTotal=${framedPayload.size}, sent=${slice.size}")
                    gattServer?.sendResponse(targetDevice, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
                } else {
                    gattServer?.sendResponse(targetDevice, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, null)
                }
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice?,
                requestId: Int,
                characteristic: BluetoothGattCharacteristic?,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?
            ) {
                LayoverFileLogger.log("GATT Server onCharacteristicWriteRequest ENTRY: device=${device?.address}, charUUID=${characteristic?.uuid}, requestId=$requestId, offset=$offset, prepared=$preparedWrite, responseNeeded=$responseNeeded, len=${value?.size ?: 0}")
                if (value != null && (characteristic?.uuid?.equals(LAYOVER_RX_CHAR_UUID) == true || characteristic?.uuid?.equals(LAYOVER_TX_CHAR_UUID) == true)) {
                    if (responseNeeded) {
                        device?.let { gattServer?.sendResponse(it, requestId, BluetoothGatt.GATT_SUCCESS, offset, value) }
                    }
                    if (device != null) {
                        lastServerInboundMs = System.currentTimeMillis()
                        lastServerInboundMac = device.address
                    }
                    parseIncomingBytes(value, device?.address ?: "remote_peer")
                } else {
                    if (responseNeeded) {
                        device?.let { gattServer?.sendResponse(it, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, null) }
                    }
                }
            }

            override fun onDescriptorWriteRequest(
                device: BluetoothDevice?,
                requestId: Int,
                descriptor: BluetoothGattDescriptor?,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?
            ) {
                if (descriptor?.uuid?.equals(CLIENT_CONFIG_DESCRIPTOR_UUID) == true) {
                    if (responseNeeded) {
                        device?.let { gattServer?.sendResponse(it, requestId, BluetoothGatt.GATT_SUCCESS, offset, value) }
                    }
                    val isDisabling = value != null && value.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
                    if (isDisabling) {
                        if (device != null) {
                            synchronized(subscribedClients) {
                                subscribedClients.removeAll { it.address.equals(device.address, ignoreCase = true) }
                            }
                            serverHasSubscribedClient = synchronized(subscribedClients) { subscribedClients.isNotEmpty() }
                        }
                        LayoverFileLogger.log("GATT Server: Client ${device?.address} unsubscribed from notifications.")
                        return
                    }

                    val newlySubscribed = if (device != null) {
                        synchronized(subscribedClients) {
                            val alreadyPresent = subscribedClients.any { it.address.equals(device.address, ignoreCase = true) }
                            subscribedClients.removeAll { it.address.equals(device.address, ignoreCase = true) }
                            subscribedClients.add(device)
                            !alreadyPresent
                        }
                    } else {
                        false
                    }
                    if (device != null) {
                        connectedDevice = device
                        lastServerInboundMs = System.currentTimeMillis()
                        lastServerInboundMac = device.address
                    }
                    serverHasSubscribedClient = synchronized(subscribedClients) { subscribedClients.isNotEmpty() }

                    LayoverFileLogger.log(
                        "GATT Server: Client ${device?.address} subscribed to 0x2902 notifications " +
                            "(newlySubscribed=$newlySubscribed, activeClient=${activeGattClient != null}, clientConnected=$isClientConnected)."
                    )

                    // If an outbound GATT client was stalled unconnected (e.g., stale rotated RPA MAC),
                    // close it so the live subscribed GATT Server channel takes over cleanly.
                    val stalledClient = activeGattClient
                    if (stalledClient != null && !isClientConnected) {
                        LayoverFileLogger.log(
                            "Closing stalled unconnected GATT client (${stalledClient.device?.address}) " +
                                "in favor of live subscribed GATT Server peer ${device?.address}."
                        )
                        activeGattClient = null
                        resetClientReadinessFlags()
                        writeCompletion?.complete(false)
                        writeCompletion = null
                        try {
                            stalledClient.disconnect()
                            stalledClient.close()
                        } catch (_: Exception) {
                        }
                    }

                    if (activeGattClient == null) {
                        setConnectionState(RfcommConnectionState.CONNECTED)
                        _isGattReady.value = true
                        scope.launch {
                            delay(60)
                            if (newlySubscribed && serverHasSubscribedClient) {
                                onGattReady?.invoke()
                            }
                            flushQueue()
                        }
                    } else if (pendingOutboundFrames.isNotEmpty() && hasReadyChannel()) {
                        flushQueue()
                    }
                }
            }
        }

        try {
            val server = bluetoothManager?.openGattServer(context, serverCallback)
            if (server != null) {
                val service = android.bluetooth.BluetoothGattService(
                    LAYOVER_GATT_SERVICE_UUID,
                    android.bluetooth.BluetoothGattService.SERVICE_TYPE_PRIMARY
                )

                val txChar = BluetoothGattCharacteristic(
                    LAYOVER_TX_CHAR_UUID,
                    BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                    BluetoothGattCharacteristic.PERMISSION_WRITE
                )

                val rxChar = BluetoothGattCharacteristic(
                    LAYOVER_RX_CHAR_UUID,
                    BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                    BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE
                )

                val avatarChar = BluetoothGattCharacteristic(
                    LAYOVER_AVATAR_CHAR_UUID,
                    BluetoothGattCharacteristic.PROPERTY_READ,
                    BluetoothGattCharacteristic.PERMISSION_READ
                )
                val initialAvatarBytes = resolveCurrentLocalAvatarBytes()
                val initialFramedAvatar = buildFramedAvatarPayload(initialAvatarBytes)
                @Suppress("DEPRECATION")
                avatarChar.value = initialFramedAvatar

                val rxDesc = BluetoothGattDescriptor(
                    CLIENT_CONFIG_DESCRIPTOR_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
                )
                rxChar.addDescriptor(rxDesc)

                service.addCharacteristic(txChar)
                service.addCharacteristic(rxChar)
                service.addCharacteristic(avatarChar)

                server.addService(service)
                gattServer = server
                hostedAvatarCharacteristic = avatarChar
                LayoverFileLogger.log(
                    "GATT Server successfully started and hosting service $LAYOVER_GATT_SERVICE_UUID " +
                        "(initialAvatarBytes=${initialAvatarBytes.size}, framedTotal=${initialFramedAvatar.size})"
                )
            } else {
                setConnectionState(RfcommConnectionState.FAILED, "Failed to open GATT Server")
            }
        } catch (e: Exception) {
            LayoverFileLogger.logError("Exception starting GATT Server", e)
            setConnectionState(RfcommConnectionState.FAILED, e.message)
        }
    }

    @SuppressLint("MissingPermission")
    fun fetchAvatarFromDevice(
        device: BluetoothDevice,
        onAvatarLoaded: (ByteArray) -> Unit
    ) {
        if (!BlePermissionHelper.hasAllRequiredPermissions(context)) {
            LayoverFileLogger.logError("Avatar probe skipped: missing Bluetooth permissions.")
            onAvatarLoaded(ByteArray(0))
            return
        }
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            LayoverFileLogger.logError("Avatar probe skipped: Bluetooth adapter null or off.")
            onAvatarLoaded(ByteArray(0))
            return
        }

        val probeKey = "${device.address}_${System.nanoTime()}"
        val buffer = ByteArrayOutputStream()
        avatarReadBuffers[probeKey] = buffer

        var probeGatt: BluetoothGatt? = null
        var completed = false

        fun readNextChunk(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            gatt.readCharacteristic(characteristic)
        }

        fun finishAndClose(gatt: BluetoothGatt?, reason: String) {
            if (completed) return
            completed = true
            val raw = avatarReadBuffers.remove(probeKey)?.toByteArray() ?: ByteArray(0)
            val collected = if (raw.size > 4) {
                val expectedLen = ByteBuffer.wrap(raw, 0, 4).int
                val availablePayload = raw.copyOfRange(4, raw.size)
                if (expectedLen in 1..availablePayload.size) {
                    availablePayload.copyOfRange(0, expectedLen)
                } else {
                    ByteArray(0)
                }
            } else {
                ByteArray(0)
            }
            val magicHex = collected.take(4).joinToString("") { "%02X".format(it) }
            val tailHex = collected.takeLast(2).joinToString("") { "%02X".format(it) }
            LayoverFileLogger.log("Avatar probe finished (${device.address}): reason=$reason, raw=${raw.size}, avatarBytes=${collected.size}, magic=$magicHex, tail=$tailHex")
            try {
                gatt?.disconnect()
                gatt?.close()
            } catch (_: Exception) {
            }
            scope.launch(Dispatchers.Main) {
                onAvatarLoaded(collected)
            }
        }

        val probeCallback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    LayoverFileLogger.log("Avatar probe connected to ${device.address}. Discovering services...")
                    scope.launch {
                        delay(120)
                        gatt?.discoverServices()
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    finishAndClose(gatt, "connState=$newState, status=$status")
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS && gatt != null) {
                    gatt.requestMtu(512)
                } else {
                    finishAndClose(gatt, "servicesStatus=$status")
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt?, mtu: Int, status: Int) {
                val service = gatt?.services?.find { it.uuid.equals(LAYOVER_GATT_SERVICE_UUID) }
                    ?: gatt?.getService(LAYOVER_GATT_SERVICE_UUID)
                val avatarChar = service?.characteristics?.find { it.uuid.equals(LAYOVER_AVATAR_CHAR_UUID) }
                    ?: service?.getCharacteristic(LAYOVER_AVATAR_CHAR_UUID)
                if (avatarChar != null && gatt != null) {
                    LayoverFileLogger.log("Avatar probe reading characteristic from ${device.address} (mtu=$mtu)...")
                    readNextChunk(gatt, avatarChar)
                } else {
                    finishAndClose(gatt, "avatarCharMissing")
                }
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int
            ) {
                if (status == BluetoothGatt.GATT_SUCCESS && characteristic.uuid.equals(LAYOVER_AVATAR_CHAR_UUID)) {
                    if (value.isNotEmpty()) {
                        buffer.write(value)
                        val currentBytes = buffer.toByteArray()
                        if (currentBytes.size >= 4) {
                            val payloadLen = ByteBuffer.wrap(currentBytes, 0, 4).int
                            if (payloadLen <= 0) {
                                finishAndClose(gatt, "emptyAvatar")
                                return
                            }
                            val totalNeeded = 4 + payloadLen
                            LayoverFileLogger.log("Avatar probe progress (${device.address}): got=${currentBytes.size}/$totalNeeded")
                            if (currentBytes.size >= totalNeeded) {
                                finishAndClose(gatt, "complete")
                                return
                            }
                        }
                        readNextChunk(gatt, characteristic)
                    } else {
                        finishAndClose(gatt, "emptyChunk")
                    }
                } else {
                    finishAndClose(gatt, "readStatus=$status")
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt?,
                characteristic: BluetoothGattCharacteristic?,
                status: Int
            ) {
                @Suppress("DEPRECATION")
                val bytes = characteristic?.value ?: ByteArray(0)
                if (gatt != null && characteristic != null) {
                    onCharacteristicRead(gatt, characteristic, bytes, status)
                } else {
                    finishAndClose(gatt, "nullCallbackArgs")
                }
            }
        }

        try {
            LayoverFileLogger.log("Avatar probe starting connectGatt to ${device.address}...")
            probeGatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(context, false, probeCallback, BluetoothDevice.TRANSPORT_LE)
            } else {
                @Suppress("DEPRECATION")
                device.connectGatt(context, false, probeCallback)
            }
            scope.launch {
                delay(7000)
                finishAndClose(probeGatt, "timeout")
            }
        } catch (e: Exception) {
            LayoverFileLogger.logError("Avatar probe exception for ${device.address}", e)
            finishAndClose(probeGatt, "exception")
        }
    }

    @SuppressLint("MissingPermission")
    fun stopServer() {
        try {
            gattServer?.close()
        } catch (_: Exception) {
        }
        gattServer = null
        hostedAvatarCharacteristic = null
        synchronized(subscribedClients) { subscribedClients.clear() }
        serverHasSubscribedClient = false
        avatarReadOffsets.clear()
        _isGattReady.value = false
    }

    @SuppressLint("MissingPermission")
    fun connectToDevice(device: BluetoothDevice) {
        if (!BlePermissionHelper.hasAllRequiredPermissions(context)) {
            setConnectionState(RfcommConnectionState.FAILED, "Bluetooth permissions missing for GATT client")
            return
        }

        // Null activeGattClient before closing so stale callbacks from the prior GATT instance are ignored.
        val previousClient = activeGattClient
        activeGattClient = null
        resetClientReadinessFlags()
        if (!(serverHasSubscribedClient && gattServer != null)) {
            _isGattReady.value = false
        }
        writeCompletion?.complete(false)
        writeCompletion = null

        try {
            previousClient?.disconnect()
            previousClient?.close()
        } catch (_: Exception) {
        }

        clientConnectStartedMs = System.currentTimeMillis()
        if (!serverHasSubscribedClient) {
            setConnectionState(RfcommConnectionState.CONNECTING, "GATT Client connecting to ${device.address}...")
        } else {
            LayoverFileLogger.log("GATT Client connecting to ${device.address} while GATT Server already has subscribed peer(s).")
        }
        negotiatedClientMtu = DEFAULT_ATT_MTU
        connectedDevice = device
        incomingBuffers.remove(device.address)

        var serviceDiscoveryRetryCount = 0
        var descriptorFailureRetryCount = 0

        val clientCallback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
                if (gatt == null || activeGattClient !== gatt) {
                    LayoverFileLogger.log("Ignoring stale GATT client onConnectionStateChange (status=$status, newState=$newState)")
                    return
                }
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    isClientConnected = true
                    LayoverFileLogger.log("GATT Client connected to ${device.address}. Waiting 150ms settle delay before discovering services...")
                    scope.launch {
                        delay(150)
                        if (activeGattClient === gatt && isClientConnected) {
                            gatt.discoverServices()
                        }
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    LayoverFileLogger.log("GATT Client disconnected from ${device.address} (status=$status, serverHasSubscribed=$serverHasSubscribedClient)")
                    resetClientReadinessFlags()
                    writeCompletion?.complete(false)
                    incomingBuffers.remove(device.address)
                    activeGattClient = null
                    try {
                        gatt.close()
                    } catch (_: Exception) {
                    }
                    onClientLinkClosed?.invoke(device.address, status)
                    if (serverHasSubscribedClient && gattServer != null) {
                        LayoverFileLogger.log("GATT Client disconnected; falling back to active GATT Server with subscribed client(s).")
                        connectedDevice = synchronized(subscribedClients) { subscribedClients.lastOrNull() }
                        setConnectionState(RfcommConnectionState.CONNECTED, "Fallback to active GATT Server")
                        _isGattReady.value = true
                        flushQueue()
                    } else {
                        connectedDevice = null
                        _isGattReady.value = false
                        setConnectionState(RfcommConnectionState.DISCONNECTED)
                    }
                } else if (status != BluetoothGatt.GATT_SUCCESS) {
                    LayoverFileLogger.logError("GATT Client connection error status: $status (serverHasSubscribed=$serverHasSubscribedClient)")
                    resetClientReadinessFlags()
                    writeCompletion?.complete(false)
                    incomingBuffers.remove(device.address)
                    activeGattClient = null
                    try {
                        gatt.disconnect()
                        gatt.close()
                    } catch (_: Exception) {
                    }
                    onClientLinkClosed?.invoke(device.address, status)
                    if (serverHasSubscribedClient && gattServer != null) {
                        LayoverFileLogger.log("GATT Client failed (status=$status); falling back to active GATT Server with subscribed client(s).")
                        connectedDevice = synchronized(subscribedClients) { subscribedClients.lastOrNull() }
                        setConnectionState(RfcommConnectionState.CONNECTED, "Fallback to active GATT Server")
                        _isGattReady.value = true
                        flushQueue()
                    } else {
                        connectedDevice = null
                        _isGattReady.value = false
                        setConnectionState(RfcommConnectionState.FAILED, "GATT status $status")
                    }
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
                if (gatt == null || activeGattClient !== gatt) return
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    val service = gatt.services?.find { it.uuid.equals(LAYOVER_GATT_SERVICE_UUID) }
                        ?: gatt.getService(LAYOVER_GATT_SERVICE_UUID)
                    val rxChar = service?.characteristics?.find { it.uuid.equals(LAYOVER_RX_CHAR_UUID) }
                        ?: service?.getCharacteristic(LAYOVER_RX_CHAR_UUID)
                    val txChar = service?.characteristics?.find { it.uuid.equals(LAYOVER_TX_CHAR_UUID) }
                        ?: service?.getCharacteristic(LAYOVER_TX_CHAR_UUID)

                    if (service == null || rxChar == null) {
                        serviceDiscoveryRetryCount++
                        if (serviceDiscoveryRetryCount <= 2) {
                            LayoverFileLogger.logError(
                                "GATT Services discovered but Layover service/RX missing " +
                                    "(service=${service != null}, rx=${rxChar != null}, attempt $serviceDiscoveryRetryCount). Retrying in 250ms..."
                            )
                            if (serviceDiscoveryRetryCount == 2) {
                                runCatching {
                                    val refreshMethod = gatt.javaClass.getMethod("refresh")
                                    refreshMethod.invoke(gatt)
                                    LayoverFileLogger.log("Executed BluetoothGatt.refresh() to clear stale GATT cache.")
                                }
                            }
                            scope.launch {
                                delay(250)
                                if (activeGattClient === gatt && isClientConnected) {
                                    gatt.discoverServices()
                                }
                            }
                            return
                        } else {
                            LayoverFileLogger.logError("GATT Services discovery failed: Layover service/RX not found after retries.")
                            resetClientReadinessFlags()
                            activeGattClient = null
                            try {
                                gatt.disconnect()
                                gatt.close()
                            } catch (_: Exception) {
                            }
                            onClientLinkClosed?.invoke(device.address, BluetoothGatt.GATT_FAILURE)
                            if (serverHasSubscribedClient && gattServer != null) {
                                LayoverFileLogger.log("GATT Client service discovery missing; falling back to active GATT Server with subscribed client(s).")
                                connectedDevice = synchronized(subscribedClients) { subscribedClients.lastOrNull() }
                                setConnectionState(RfcommConnectionState.CONNECTED, "Fallback to active GATT Server")
                                _isGattReady.value = true
                                flushQueue()
                            } else {
                                setConnectionState(RfcommConnectionState.FAILED, "Layover service/RX not found")
                                _isGattReady.value = false
                            }
                            return
                        }
                    }

                    serviceDiscoveryRetryCount = 0
                    isClientServicesDiscovered = true
                    isClientRxAvailable = true
                    LayoverFileLogger.log(
                        "GATT Services discovered successfully. Service found: true, RX found: true, TX found: ${txChar != null}. Requesting MTU=512..."
                    )
                    val mtuRequested = gatt.requestMtu(512)
                    if (!mtuRequested) {
                        LayoverFileLogger.log("GATT Client requestMtu did not start; proceeding to enable notifications after 80ms.")
                        scope.launch {
                            delay(80)
                            if (activeGattClient === gatt && isClientConnected) {
                                enableNotifications(gatt, attempt = 1)
                            }
                        }
                    }
                } else {
                    serviceDiscoveryRetryCount = 0
                    LayoverFileLogger.logError("GATT Services discovery failed with status: $status")
                    resetClientReadinessFlags()
                    activeGattClient = null
                    try {
                        gatt.disconnect()
                        gatt.close()
                    } catch (_: Exception) {
                    }
                    onClientLinkClosed?.invoke(device.address, status)
                    if (serverHasSubscribedClient && gattServer != null) {
                        LayoverFileLogger.log("GATT Client service discovery status=$status; falling back to active GATT Server with subscribed client(s).")
                        connectedDevice = synchronized(subscribedClients) { subscribedClients.lastOrNull() }
                        setConnectionState(RfcommConnectionState.CONNECTED, "Fallback to active GATT Server")
                        _isGattReady.value = true
                        flushQueue()
                    } else {
                        setConnectionState(RfcommConnectionState.FAILED, "Services discovery status $status")
                        _isGattReady.value = false
                    }
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt?, mtu: Int, status: Int) {
                if (gatt == null || activeGattClient !== gatt) return
                if (status == BluetoothGatt.GATT_SUCCESS && mtu > DEFAULT_ATT_MTU) {
                    negotiatedClientMtu = mtu
                }
                LayoverFileLogger.log(
                    "GATT MTU updated to $mtu (status=$status, effectiveChunk=${computeSafeChunkSize(negotiatedClientMtu)}B). " +
                        "Waiting 80ms settle delay before enabling notifications..."
                )
                scope.launch {
                    delay(80)
                    if (activeGattClient === gatt && isClientConnected && isClientServicesDiscovered) {
                        enableNotifications(gatt, attempt = 1)
                    }
                }
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt?, descriptor: BluetoothGattDescriptor?, status: Int) {
                if (gatt == null || activeGattClient !== gatt) return
                if (descriptor?.uuid?.equals(CLIENT_CONFIG_DESCRIPTOR_UUID) != true) return

                isDescriptorWriteInFlight = false
                val rxChar = resolveClientRxCharacteristic(gatt)
                isClientRxAvailable = rxChar != null

                if (status == BluetoothGatt.GATT_SUCCESS && rxChar != null) {
                    LayoverFileLogger.log("GATT Client successfully subscribed to 0x2902 notifications (onDescriptorWrite SUCCESS).")
                    isClientNotificationsReady = true
                    markClientReadyAndFlush(gatt)
                } else if (status != BluetoothGatt.GATT_SUCCESS &&
                    descriptorFailureRetryCount < 2 &&
                    isClientConnected &&
                    rxChar != null
                ) {
                    descriptorFailureRetryCount++
                    LayoverFileLogger.logError("GATT Client onDescriptorWrite failed (status=$status, retry $descriptorFailureRetryCount/2); retrying enableNotifications in 250ms...")
                    scope.launch {
                        delay(250)
                        if (activeGattClient === gatt && isClientConnected) {
                            enableNotifications(gatt, attempt = 1)
                        }
                    }
                } else if (rxChar != null && isClientConnected && isClientServicesDiscovered) {
                    LayoverFileLogger.logError("GATT Client failed to write descriptor (status=$status) after retry; RX confirmed non-null, marking ready for writes.")
                    isClientNotificationsReady = true
                    markClientReadyAndFlush(gatt)
                } else {
                    LayoverFileLogger.logError("GATT Client descriptor write failed and RX unavailable (status=$status); keeping GATT not ready.")
                    isClientNotificationsReady = false
                    _isGattReady.value = false
                }
            }

            override fun onCharacteristicWrite(gatt: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?, status: Int) {
                if (gatt == null || activeGattClient !== gatt) return
                LayoverFileLogger.log("GATT Client callback onCharacteristicWrite: UUID=${characteristic?.uuid}, status=$status")
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    writeCompletion?.complete(true)
                } else {
                    writeCompletion?.complete(false)
                }
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                if (activeGattClient !== gatt) return
                LayoverFileLogger.log("GATT Client onCharacteristicChanged ENTRY: charUUID=${characteristic.uuid}, len=${value.size}")
                if (characteristic.uuid.equals(LAYOVER_RX_CHAR_UUID)) {
                    lastClientInboundMs = System.currentTimeMillis()
                    lastClientInboundMac = device.address
                    parseIncomingBytes(value, device.address)
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(gatt: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?) {
                if (gatt == null || activeGattClient !== gatt) return
                LayoverFileLogger.log("GATT Client onCharacteristicChanged (deprecated) ENTRY: charUUID=${characteristic?.uuid}, len=${characteristic?.value?.size ?: 0}")
                if (characteristic?.uuid?.equals(LAYOVER_RX_CHAR_UUID) == true) {
                    lastClientInboundMs = System.currentTimeMillis()
                    lastClientInboundMac = device.address
                    @Suppress("DEPRECATION")
                    characteristic.value?.let { parseIncomingBytes(it, device.address) }
                }
            }
        }

        try {
            bluetoothAdapter?.cancelDiscovery()
            val createdClient = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(context, false, clientCallback, BluetoothDevice.TRANSPORT_LE)
            } else {
                @Suppress("DEPRECATION")
                device.connectGatt(context, false, clientCallback)
            }
            activeGattClient = createdClient
            if (createdClient != null) {
                scope.launch {
                    delay(10_000L)
                    if (activeGattClient === createdClient && !isClientConnected) {
                        LayoverFileLogger.logError(
                            "GATT Client connect watchdog timeout (10s, not connected) for ${device.address}; closing stalled client."
                        )
                        resetClientReadinessFlags()
                        activeGattClient = null
                        writeCompletion?.complete(false)
                        writeCompletion = null
                        try {
                            createdClient.disconnect()
                            createdClient.close()
                        } catch (_: Exception) {
                        }
                        if (!serverHasSubscribedClient) {
                            connectedDevice = null
                            _isGattReady.value = false
                            setConnectionState(RfcommConnectionState.FAILED, "GATT client connect timeout")
                        }
                        onClientLinkClosed?.invoke(device.address, 133)
                        return@launch
                    }
                    delay(5_000L)
                    if (activeGattClient === createdClient && !(isClientNotificationsReady && isClientRxAvailable)) {
                        LayoverFileLogger.logError(
                            "GATT Client setup watchdog timeout (15s, notificationsReady=$isClientNotificationsReady, rx=$isClientRxAvailable) for ${device.address}; closing stalled client."
                        )
                        resetClientReadinessFlags()
                        activeGattClient = null
                        writeCompletion?.complete(false)
                        writeCompletion = null
                        try {
                            createdClient.disconnect()
                            createdClient.close()
                        } catch (_: Exception) {
                        }
                        if (!serverHasSubscribedClient) {
                            connectedDevice = null
                            _isGattReady.value = false
                            setConnectionState(RfcommConnectionState.FAILED, "GATT client setup timeout")
                        }
                        onClientLinkClosed?.invoke(device.address, 133)
                    }
                }
            }
        } catch (e: Exception) {
            LayoverFileLogger.logError("Exception connecting GATT client", e)
            resetClientReadinessFlags()
            activeGattClient = null
            if (serverHasSubscribedClient && gattServer != null) {
                connectedDevice = synchronized(subscribedClients) { subscribedClients.lastOrNull() }
                setConnectionState(RfcommConnectionState.CONNECTED, "Fallback to active GATT Server")
                _isGattReady.value = true
                flushQueue()
            } else {
                connectedDevice = null
                setConnectionState(RfcommConnectionState.FAILED, e.message)
                _isGattReady.value = false
            }
        }
    }

    private fun resolveClientRxCharacteristic(gatt: BluetoothGatt?): BluetoothGattCharacteristic? {
        val service = gatt?.services?.find { it.uuid.equals(LAYOVER_GATT_SERVICE_UUID) }
            ?: gatt?.getService(LAYOVER_GATT_SERVICE_UUID)
        return service?.characteristics?.find { it.uuid.equals(LAYOVER_RX_CHAR_UUID) }
            ?: service?.getCharacteristic(LAYOVER_RX_CHAR_UUID)
    }

    private fun markClientReadyAndFlush(gatt: BluetoothGatt) {
        if (activeGattClient !== gatt) return
        if (!isClientConnected || !isClientServicesDiscovered || !isClientRxAvailable) return
        lastClientReadyMs = System.currentTimeMillis()
        setConnectionState(RfcommConnectionState.CONNECTED)
        _isGattReady.value = true
        val shouldTriggerReady = !hasTriggeredClientGattReady
        hasTriggeredClientGattReady = true
        scope.launch {
            delay(80)
            if (activeGattClient !== gatt || !hasReadyChannel()) return@launch
            if (shouldTriggerReady) {
                onGattReady?.invoke()
            }
            flushQueue()
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableNotifications(gatt: BluetoothGatt?, attempt: Int) {
        if (gatt == null || activeGattClient !== gatt || !isClientConnected) return
        val rxChar = resolveClientRxCharacteristic(gatt)
        if (rxChar == null) {
            isClientRxAvailable = false
            isDescriptorWriteInFlight = false
            isClientNotificationsReady = false
            _isGattReady.value = false
            LayoverFileLogger.logError("GATT RX characteristic not found for enabling notifications; keeping GATT not ready.")
            return
        }
        isClientRxAvailable = true
        gatt.setCharacteristicNotification(rxChar, true)

        val desc = rxChar.descriptors?.find { it.uuid.equals(CLIENT_CONFIG_DESCRIPTOR_UUID) }
            ?: rxChar.getDescriptor(CLIENT_CONFIG_DESCRIPTOR_UUID)
        if (desc == null) {
            isDescriptorWriteInFlight = false
            LayoverFileLogger.logError("GATT CCCD Descriptor 0x2902 not found on RX characteristic; RX confirmed non-null, marking ready for writes.")
            isClientNotificationsReady = true
            markClientReadyAndFlush(gatt)
            return
        }

        isDescriptorWriteInFlight = true
        val descStarted = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(desc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                    android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(desc)
            }
        } catch (e: Exception) {
            LayoverFileLogger.logError("GATT Client writeDescriptor exception on attempt $attempt", e)
            false
        }

        if (descStarted) {
            LayoverFileLogger.log("GATT Client initiated writeDescriptor for 0x2902 notifications (attempt $attempt/$MAX_DESCRIPTOR_START_RETRIES).")
        } else if (attempt < MAX_DESCRIPTOR_START_RETRIES) {
            val retryDelayMs = 150L * attempt
            LayoverFileLogger.log("GATT Client writeDescriptor busy/not started (attempt $attempt/$MAX_DESCRIPTOR_START_RETRIES); retrying in ${retryDelayMs}ms...")
            scope.launch {
                delay(retryDelayMs)
                if (activeGattClient === gatt && isClientConnected) {
                    enableNotifications(gatt, attempt + 1)
                }
            }
        } else {
            isDescriptorWriteInFlight = false
            LayoverFileLogger.logError(
                "GATT Client writeDescriptor did not start after $MAX_DESCRIPTOR_START_RETRIES attempts; " +
                    "RX confirmed non-null, marking GATT ready for writes."
            )
            isClientNotificationsReady = true
            markClientReadyAndFlush(gatt)
        }
    }

    private fun parseIncomingBytes(data: ByteArray, remoteId: String) {
        val buffer = incomingBuffers.getOrPut(remoteId) { mutableListOf() }
        val emittedFrames: List<String>
        synchronized(buffer) {
            val nowMs = System.currentTimeMillis()
            val lastAppendMs = incomingBufferLastAppendMs[remoteId] ?: 0L
            LayoverFileLogger.log("GATT reassembler ($remoteId): appending ${data.size} bytes. Current buffer size: ${buffer.size}")
            val (frames, resetReason) = reassembleIncomingChunk(
                buffer = buffer,
                data = data,
                lastAppendMs = lastAppendMs,
                nowMs = nowMs
            )
            if (resetReason != null) {
                LayoverFileLogger.logError("GATT reassembler ($remoteId) self-healed buffer: $resetReason")
            }
            if (buffer.isEmpty()) {
                incomingBufferLastAppendMs.remove(remoteId)
            } else {
                incomingBufferLastAppendMs[remoteId] = nowMs
            }
            emittedFrames = frames
        }
        for (text in emittedFrames) {
            val frameType = text.substringBefore("|")
            LayoverFileLogger.log("GATT frame parsed successfully: type=$frameType, length=${text.toByteArray(Charsets.UTF_8).size}")
            val frame = P2PMessageFrame(senderId = remoteId, text = text)
            if (!_incomingMessages.tryEmit(frame)) {
                scope.launch {
                    _incomingMessages.emit(frame)
                }
            }
        }
    }

    fun flushQueue() {
        if (!hasReadyChannel()) {
            LayoverFileLogger.logThrottled(
                "flush_skip_not_ready",
                "flushQueue deferred: GATT not ready (${pendingOutboundFrames.size} queued, clientActive=${activeGattClient != null}, " +
                    "clientDiscovered=$isClientServicesDiscovered, clientRx=$isClientRxAvailable, " +
                    "descInFlight=$isDescriptorWriteInFlight, clientNotif=$isClientNotificationsReady, serverSubscribed=$serverHasSubscribedClient)."
            )
            return
        }
        if (!isFlushingQueue.compareAndSet(false, true)) return
        scope.launch {
            try {
                val retryCounts = mutableMapOf<String, Int>()
                val maxRetriesPerFrame = 8

                LayoverFileLogger.log("Flushing ${pendingOutboundFrames.size} queued outbound frames...")
                while (pendingOutboundFrames.isNotEmpty()) {
                    if (activeGattClient != null && isDescriptorWriteInFlight) {
                        LayoverFileLogger.log("flushQueue: waiting for in-flight 0x2902 descriptor write before writeCharacteristic...")
                        delay(120)
                        continue
                    }

                    if (!hasReadyChannel()) {
                        LayoverFileLogger.log("flushQueue: GATT no longer ready (${pendingOutboundFrames.size} queued). Pausing until ready callback.")
                        break
                    }

                    val frame = pendingOutboundFrames.peekFirst() ?: break
                    val targetAliases = frameTargetAliases[frame].orEmpty()
                    val routePreference = frameRoutePreferences[frame] ?: GattRoutePreference.AUTO
                    val success = sendFrameSuspended(frame, targetAliases, routePreference)
                    if (success) {
                        pendingOutboundFrames.removeFirstOccurrence(frame)
                        frameTargetAliases.remove(frame)
                        frameRoutePreferences.remove(frame)
                        retryCounts.remove(frame)
                        onOutboundFrameTransmitted?.invoke(frame)
                        delay(60)
                    } else {
                        if (!hasReadyChannel()) {
                            LayoverFileLogger.log("flushQueue: channel became unready during send; attempting reconnect/pause.")
                            val failedMac = activeGattClient?.device?.address ?: connectedDevice?.address
                            onReconnectRequested?.invoke(failedMac, "channel_unready_during_send")
                            break
                        }
                        val attempts = (retryCounts[frame] ?: 0) + 1
                        retryCounts[frame] = attempts
                        if (attempts == 2 || attempts == 4) {
                            val failedMac = activeGattClient?.device?.address ?: connectedDevice?.address
                            val frameType = frame.substringBefore("|")
                            LayoverFileLogger.logError(
                                "GATT outbound delivery failing (attempt $attempts/$maxRetriesPerFrame, type=$frameType, mac=$failedMac); " +
                                    "requesting fresh GATT reconnect/fallback..."
                            )
                            val reconnectedByTransport = onReconnectRequested?.invoke(
                                failedMac,
                                "outbound_delivery_failed_attempt_$attempts"
                            ) == true
                            if (reconnectedByTransport) {
                                break
                            }
                            if (attempts == 4 && activeGattClient != null && connectedDevice != null) {
                                val dev = connectedDevice
                                LayoverFileLogger.logError("Fallback reconnect directly to cached GATT device ${dev?.address}...")
                                if (dev != null) {
                                    connectToDevice(dev)
                                    break
                                }
                            }
                        }
                        if (attempts >= maxRetriesPerFrame) {
                            LayoverFileLogger.logError("GATT outbound exhausted $maxRetriesPerFrame retries for frame type=${frame.substringBefore("|")}. Dropping frame.")
                            pendingOutboundFrames.removeFirstOccurrence(frame)
                            frameTargetAliases.remove(frame)
                            frameRoutePreferences.remove(frame)
                            retryCounts.remove(frame)
                        } else {
                            val backoffMs = (250L * attempts).coerceAtMost(1500L)
                            LayoverFileLogger.logError("GATT outbound deferred/failed (attempt $attempts/$maxRetriesPerFrame) for type=${frame.substringBefore("|")}. Retrying in ${backoffMs}ms...")
                            delay(backoffMs)
                        }
                    }
                }
            } finally {
                isFlushingQueue.set(false)
                if (pendingOutboundFrames.isNotEmpty() && hasReadyChannel()) {
                    flushQueue()
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun sendFrameSuspended(
        text: String,
        targetAliases: Set<String> = emptySet(),
        routePreference: GattRoutePreference = GattRoutePreference.AUTO
    ): Boolean {
        val payload = text.toByteArray(Charsets.UTF_8)
        val fullPacket = ByteBuffer.allocate(4 + payload.size).putInt(payload.size).put(payload).array()
        val frameType = text.substringBefore("|")
        val plan = inspectOutboundRoutePlan(targetAliases, routePreference)
        val notifyAll = routePreference == GattRoutePreference.BOTH_IF_AVAILABLE

        LayoverFileLogger.log(
            "GATT outbound route selected: type=$frameType, pref=$routePreference, primary=${plan.primary}, fallback=${plan.fallback}, " +
                "clientMac=${activeGattClient?.device?.address}, subscribedCount=${synchronized(subscribedClients) { subscribedClients.size }}"
        )

        suspend fun executeRoute(route: GattOutboundRoute): Boolean {
            return when (route) {
                GattOutboundRoute.CLIENT_WRITE -> sendViaGattClient(fullPacket, payload.size, frameType)
                GattOutboundRoute.SERVER_NOTIFY -> sendViaGattServer(
                    fullPacket = fullPacket,
                    payloadSize = payload.size,
                    frameType = frameType,
                    targetAliases = targetAliases,
                    notifyAllSubscribed = notifyAll
                )
                GattOutboundRoute.NONE -> false
            }
        }

        if (plan.primary == GattOutboundRoute.NONE) {
            LayoverFileLogger.log("GATT outbound skipped (no ready route) for type=$frameType; keeping frame queued.")
            return false
        }

        if (routePreference == GattRoutePreference.BOTH_IF_AVAILABLE) {
            val primarySuccess = executeRoute(plan.primary)
            val secondaryRoute = when {
                plan.fallback != GattOutboundRoute.NONE -> plan.fallback
                plan.primary == GattOutboundRoute.CLIENT_WRITE && isServerReadyForOutbound(currentReadinessSnapshot()) ->
                    GattOutboundRoute.SERVER_NOTIFY
                plan.primary == GattOutboundRoute.SERVER_NOTIFY && isClientReadyForOutbound(currentReadinessSnapshot()) ->
                    GattOutboundRoute.CLIENT_WRITE
                else -> GattOutboundRoute.NONE
            }
            val secondarySuccess = if (secondaryRoute != GattOutboundRoute.NONE) {
                LayoverFileLogger.log(
                    "GATT redundant delivery (BOTH_IF_AVAILABLE): also sending type=$frameType via $secondaryRoute."
                )
                executeRoute(secondaryRoute)
            } else {
                false
            }
            return primarySuccess || secondarySuccess
        }

        val primarySuccess = executeRoute(plan.primary)
        if (primarySuccess) return true

        val dynamicFallback = when {
            plan.fallback != GattOutboundRoute.NONE -> plan.fallback
            plan.primary == GattOutboundRoute.CLIENT_WRITE && isServerReadyForOutbound(currentReadinessSnapshot()) ->
                GattOutboundRoute.SERVER_NOTIFY
            plan.primary == GattOutboundRoute.SERVER_NOTIFY && isClientReadyForOutbound(currentReadinessSnapshot()) ->
                GattOutboundRoute.CLIENT_WRITE
            else -> GattOutboundRoute.NONE
        }

        if (dynamicFallback != GattOutboundRoute.NONE) {
            LayoverFileLogger.log(
                "GATT primary route ${plan.primary} failed for type=$frameType; triggering fallback to $dynamicFallback."
            )
            val fallbackSuccess = executeRoute(dynamicFallback)
            if (fallbackSuccess) {
                LayoverFileLogger.log("GATT fallback route $dynamicFallback SUCCEEDED for type=$frameType.")
                return true
            }
            LayoverFileLogger.logError("GATT fallback route $dynamicFallback also FAILED for type=$frameType.")
        }

        return false
    }

    @SuppressLint("MissingPermission")
    private suspend fun sendViaGattClient(
        fullPacket: ByteArray,
        payloadSize: Int,
        frameType: String
    ): Boolean {
        val client = activeGattClient ?: return false
        if (!isClientReadyForOutbound(currentReadinessSnapshot())) {
            LayoverFileLogger.log("GATT Client not ready for writeCharacteristic (type=$frameType); keeping frame queued.")
            return false
        }
        val rxChar = resolveClientRxCharacteristic(client)
        if (rxChar == null) {
            isClientRxAvailable = false
            if (!serverHasSubscribedClient) {
                _isGattReady.value = false
            }
            LayoverFileLogger.logError("GATT RX characteristic null on client; cannot write type=$frameType.")
            return false
        }

        val remoteMac = client.device?.address ?: connectedDevice?.address ?: "unknown_mac"
        val chunkSize = computeSafeChunkSize(negotiatedClientMtu)
        val chunks = chunkGattPacket(fullPacket, chunkSize)
        LayoverFileLogger.log(
            "GATT Client attempting writeCharacteristic: type=$frameType, size=$payloadSize, " +
                "totalBytes=${fullPacket.size}, chunks=${chunks.size}, maxChunk=${chunkSize}B, " +
                "targetCharUUID=$LAYOVER_RX_CHAR_UUID, writeType=WRITE_TYPE_DEFAULT, remoteMac=$remoteMac"
        )

        for ((chunkIndex, chunk) in chunks.withIndex()) {
            val deferred = CompletableDeferred<Boolean>()
            writeCompletion = deferred
            val initiated = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    client.writeCharacteristic(
                        rxChar,
                        chunk,
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    ) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    rxChar.value = chunk
                    rxChar.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION")
                    client.writeCharacteristic(rxChar)
                }
            } catch (e: IllegalArgumentException) {
                if (writeCompletion === deferred) writeCompletion = null
                LayoverFileLogger.logError(
                    "GATT Client writeCharacteristic IllegalArgumentException for type=$frameType " +
                        "(chunk ${chunkIndex + 1}/${chunks.size}, chunkLen=${chunk.size})",
                    e
                )
                return false
            } catch (e: Exception) {
                if (writeCompletion === deferred) writeCompletion = null
                LayoverFileLogger.logError(
                    "GATT Client writeCharacteristic exception for type=$frameType " +
                        "(chunk ${chunkIndex + 1}/${chunks.size}, chunkLen=${chunk.size})",
                    e
                )
                return false
            }

            if (!initiated) {
                if (writeCompletion === deferred) writeCompletion = null
                LayoverFileLogger.logError(
                    "GATT Client failed to initiate writeCharacteristic for type=$frameType " +
                        "(chunk ${chunkIndex + 1}/${chunks.size}, chunkLen=${chunk.size})"
                )
                return false
            }

            val chunkWritten = try {
                withTimeout(2500) {
                    deferred.await()
                }
            } catch (e: Exception) {
                LayoverFileLogger.logError(
                    "GATT Client writeCharacteristic timeout waiting for onCharacteristicWrite for type=$frameType " +
                        "(chunk ${chunkIndex + 1}/${chunks.size})",
                    e
                )
                false
            } finally {
                if (writeCompletion === deferred) writeCompletion = null
            }

            if (!chunkWritten) {
                LayoverFileLogger.logError(
                    "GATT Client writeCharacteristic chunk ${chunkIndex + 1}/${chunks.size} failed for type=$frameType"
                )
                return false
            }
        }

        lastClientOutboundSuccessMs = System.currentTimeMillis()
        LayoverFileLogger.log("GATT Client writeCharacteristic result for type=$frameType: success=true (${chunks.size} chunk(s), remoteMac=$remoteMac)")
        return true
    }

    @SuppressLint("MissingPermission")
    private suspend fun sendViaGattServer(
        fullPacket: ByteArray,
        payloadSize: Int,
        frameType: String,
        targetAliases: Set<String>,
        notifyAllSubscribed: Boolean = false
    ): Boolean {
        val server = gattServer ?: return false.also { LayoverFileLogger.logError("GATT Server is null when sending frame.") }
        pruneStaleServerSubscribers("sendViaGattServer_$frameType")
        val subscribedSnapshot = synchronized(subscribedClients) { subscribedClients.toList() }
        if (subscribedSnapshot.isEmpty()) {
            serverHasSubscribedClient = false
            LayoverFileLogger.logError("GATT Server has no live subscribed client when sending frame; keeping frame queued.")
            return false
        }
        val service = server.getService(LAYOVER_GATT_SERVICE_UUID) ?: server.services?.find { it.uuid.equals(LAYOVER_GATT_SERVICE_UUID) }
        val rxChar = service?.getCharacteristic(LAYOVER_RX_CHAR_UUID) ?: service?.characteristics?.find { it.uuid.equals(LAYOVER_RX_CHAR_UUID) }
            ?: return false.also { LayoverFileLogger.logError("GATT RX characteristic null on server.") }

        val (liveConnectedAddresses, _) = queryLiveServerConnectedAddresses()

        val prioritizedAddresses = selectServerNotificationTargets(
            subscribedAddresses = subscribedSnapshot.map { it.address },
            preferredAliases = targetAliases,
            connectedAddresses = liveConnectedAddresses,
            mostRecentInboundAddress = lastServerInboundMac
        )
        val orderedTargets = prioritizedAddresses.mapNotNull { addr ->
            subscribedSnapshot.lastOrNull { it.address.equals(addr, ignoreCase = true) }
        }
        val matchedTargetAddresses = targetAliases
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()

        var anySuccess = false
        for (targetDevice in orderedTargets) {
            val deviceMtu = resolveServerClientMtu(serverClientMtuByAddress[targetDevice.address.uppercase()])
            val chunkSize = computeSafeChunkSize(deviceMtu)
            val chunks = chunkGattPacket(fullPacket, chunkSize)
            val isExplicitAliasMatch = targetDevice.address.lowercase() in matchedTargetAddresses
            val isMostRecentInbound = lastServerInboundMac?.equals(targetDevice.address, ignoreCase = true) == true
            val chunkPacingMs = if (chunks.size > 60) SERVER_LARGE_MULTI_CHUNK_PACING_MS else SERVER_MULTI_CHUNK_PACING_MS
            LayoverFileLogger.log(
                "GATT Server attempting notify: type=$frameType, size=$payloadSize, " +
                    "mtu=$deviceMtu, chunks=${chunks.size}, maxChunk=${chunkSize}B, targetCharUUID=$LAYOVER_RX_CHAR_UUID, " +
                    "remoteMac=${targetDevice.address}, aliasMatch=$isExplicitAliasMatch, recentInbound=$isMostRecentInbound, " +
                    "liveConnected=${liveConnectedAddresses.size}, notifyAll=$notifyAllSubscribed"
            )
            var allChunksSent = true
            for ((chunkIndex, chunk) in chunks.withIndex()) {
                val sentDeferred = CompletableDeferred<Boolean>()
                notificationSentCompletion = sentDeferred
                val initiated = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        server.notifyCharacteristicChanged(targetDevice, rxChar, false, chunk) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        rxChar.value = chunk
                        @Suppress("DEPRECATION")
                        server.notifyCharacteristicChanged(targetDevice, rxChar, false)
                    }
                } catch (e: IllegalArgumentException) {
                    if (notificationSentCompletion === sentDeferred) notificationSentCompletion = null
                    LayoverFileLogger.logError(
                        "GATT Server notifyCharacteristicChanged IllegalArgumentException for type=$frameType " +
                            "(chunk ${chunkIndex + 1}/${chunks.size}, chunkLen=${chunk.size})",
                        e
                    )
                    false
                } catch (e: Exception) {
                    if (notificationSentCompletion === sentDeferred) notificationSentCompletion = null
                    LayoverFileLogger.logError(
                        "GATT Server notifyCharacteristicChanged exception for type=$frameType " +
                            "(chunk ${chunkIndex + 1}/${chunks.size}, chunkLen=${chunk.size})",
                        e
                    )
                    false
                }
                if (!initiated) {
                    if (notificationSentCompletion === sentDeferred) notificationSentCompletion = null
                    LayoverFileLogger.logError(
                        "GATT Server failed to initiate notifyCharacteristicChanged for type=$frameType " +
                            "(chunk ${chunkIndex + 1}/${chunks.size}, remoteMac=${targetDevice.address})"
                    )
                    allChunksSent = false
                    break
                }

                val chunkConfirmed = try {
                    withTimeout(1500) {
                        sentDeferred.await()
                    }
                } catch (e: Exception) {
                    LayoverFileLogger.logError(
                        "GATT Server timeout waiting for onNotificationSent for type=$frameType " +
                            "(chunk ${chunkIndex + 1}/${chunks.size}, remoteMac=${targetDevice.address})",
                        e
                    )
                    false
                } finally {
                    if (notificationSentCompletion === sentDeferred) notificationSentCompletion = null
                }

                if (!chunkConfirmed) {
                    allChunksSent = false
                    break
                }

                if (chunks.size > 1 && chunkIndex < chunks.lastIndex) {
                    delay(chunkPacingMs)
                }
            }
            if (allChunksSent) {
                anySuccess = true
                // Only stop after the first matched target when notifyAllSubscribed is false AND
                // either it is the sole live target or it is the confirmed most-recent inbound MAC.
                if (isExplicitAliasMatch && !notifyAllSubscribed &&
                    (orderedTargets.size == 1 || isMostRecentInbound)
                ) {
                    break
                }
            }
        }

        if (anySuccess) {
            LayoverFileLogger.log("GATT Server notification SUCCESS: type=$frameType, size=$payloadSize")
        } else {
            LayoverFileLogger.logError("GATT Server notification FAILED: type=$frameType, size=$payloadSize")
        }
        return anySuccess
    }

    @SuppressLint("MissingPermission")
    fun sendFrame(
        text: String,
        targetAliases: Set<String> = emptySet(),
        routePreference: GattRoutePreference = GattRoutePreference.AUTO
    ): Boolean {
        val frameType = text.substringBefore("|")
        if (!isAllowedOutboundFrame(text)) {
            LayoverFileLogger.logError("Dropping malformed/unframed outbound payload: ${text.take(30)}")
            return false
        }

        val byteSize = text.toByteArray(Charsets.UTF_8).size
        if (byteSize <= 0 || byteSize > MAX_OUTBOUND_FRAME_BYTES) {
            LayoverFileLogger.logError("Dropping oversized outbound frame: type=$frameType, bytes=$byteSize (max=$MAX_OUTBOUND_FRAME_BYTES)")
            return false
        }

        if (frameType == "KEY_EXCHANGE" ||
            frameType == "PROFILE_SYNC" ||
            ConnectionRequestPolicy.isConnectionControlFrame(frameType)
        ) {
            val prefix = "$frameType|"
            frameTargetAliases.keys.removeIf { it.startsWith(prefix) }
            frameRoutePreferences.keys.removeIf { it.startsWith(prefix) }
        } else if (frameType == "PHOTO_PREVIEW" || frameType == "WIFI_AP_READY" || frameType == "CHAT_ENCRYPTED") {
            val parts = text.split("|", limit = 3)
            if (parts.size >= 2 && parts[1].isNotBlank()) {
                val itemPrefix = "${parts[0]}|${parts[1]}|"
                frameTargetAliases.keys.removeIf { it.startsWith(itemPrefix) }
                frameRoutePreferences.keys.removeIf { it.startsWith(itemPrefix) }
            }
        }
        if (targetAliases.isNotEmpty()) {
            frameTargetAliases[text] = targetAliases
        }
        if (routePreference != GattRoutePreference.AUTO) {
            frameRoutePreferences[text] = routePreference
        } else {
            frameRoutePreferences.remove(text)
        }
        LayoverFileLogger.log(
            "GATT sendFrame queued: type=$frameType, size=$byteSize, targetAliasCount=${targetAliases.size}, routePref=$routePreference"
        )
        enqueueOutboundFrame(pendingOutboundFrames, text)
        if (hasReadyChannel()) {
            flushQueue()
        } else {
            LayoverFileLogger.log("GATT channel not yet ready. Enqueued outbound frame: type=$frameType")
        }
        return true
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        val clientToClose = activeGattClient
        activeGattClient = null
        resetClientReadinessFlags()
        writeCompletion?.complete(false)
        writeCompletion = null
        notificationSentCompletion?.complete(false)
        notificationSentCompletion = null
        try {
            clientToClose?.disconnect()
            clientToClose?.close()
        } catch (_: Exception) {
        }
        connectedDevice = null
        negotiatedClientMtu = DEFAULT_ATT_MTU
        serverClientMtuByAddress.clear()
        incomingBuffers.clear()
        incomingBufferLastAppendMs.clear()
        pendingOutboundFrames.clear()
        frameTargetAliases.clear()
        frameRoutePreferences.clear()
        stopServer()
        _connectionState.value = RfcommConnectionState.DISCONNECTED
    }

    fun cleanup() {
        disconnect()
    }
}
