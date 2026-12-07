package com.intj.layover.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import com.intj.layover.audio.ChatSoundPlayer
import com.intj.layover.audio.ChatSoundPolicy
import com.intj.layover.backup.BackupSnapshotCodec
import com.intj.layover.backup.BackupSnapshotNormalizer
import com.intj.layover.backup.LayoverBackupManager
import com.intj.layover.calling.CallMediaType
import com.intj.layover.calling.DialTargetValidationResult
import com.intj.layover.calling.LayoverApiClient
import com.intj.layover.calling.MissedCallEvent
import com.intj.layover.calling.MissedCallPolicy
import com.intj.layover.calling.OnlineChatCrypto
import com.intj.layover.calling.OnlineChatEnvelopeKind
import com.intj.layover.calling.OnlineChatPlaintextPayload
import com.intj.layover.calling.OnlinePhotoRelayPayload
import com.intj.layover.calling.OnlineIdentity
import com.intj.layover.calling.OnlineIdentityManager
import com.intj.layover.calling.OnlineIdentityRules
import com.intj.layover.calling.OnlineVoiceCallController
import com.intj.layover.calling.PeerSearchAndReconnectPolicy
import com.intj.layover.calling.RemoteUserLookup
import com.intj.layover.calling.SignalingEvent
import com.intj.layover.calling.VoiceCallE2eeHandshake
import com.intj.layover.calling.VoiceCallPhase
import com.intj.layover.data.ChatMessageEntity
import com.intj.layover.data.KnownPeerEntity
import com.intj.layover.data.LayoverDatabase
import com.intj.layover.data.PendingOutboxEntity
import com.intj.layover.diagnostics.LayoverFileLogger
import com.intj.layover.model.ChatMessage
import com.intj.layover.model.ChatMessageType
import com.intj.layover.model.ConnectionStatus
import com.intj.layover.model.GenderOption
import com.intj.layover.model.LayoverUiState
import com.intj.layover.model.MessageDeliveryStatus
import com.intj.layover.model.NearbyPeer
import com.intj.layover.model.PeerAvatar
import com.intj.layover.model.PeerDpDownloadState
import com.intj.layover.model.PeerPresence
import com.intj.layover.model.PhotoAttachment
import com.intj.layover.model.PhotoTransferState
import com.intj.layover.model.UserProfile
import com.intj.layover.notifications.LayoverNotificationManager
import com.intj.layover.notifications.NotificationEligibilityEvaluator
import com.intj.layover.notifications.UnreadMessageTracker
import com.intj.layover.p2p.WireFrame
import com.intj.layover.ui.screens.canonicalDeduplicatePeers
import com.intj.layover.ui.screens.formatMessageBubbleTimestamp
import com.intj.layover.wifi.OnlinePhotoTransferPolicy
import com.intj.layover.wifi.PeerDpCacheStore
import com.intj.layover.wifi.PhotoLoadResult
import com.intj.layover.wifi.PhotoSizeValidator
import com.intj.layover.wifi.PhotoTransportRoute
import com.intj.layover.wifi.WifiPhotoTransferManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Application-scoped BLE, chat state, and notification runtime shared between
 * [com.intj.layover.MainActivity] and [BleProximityService] so incoming messages
 * and connection requests keep working when the app is minimized or closed.
 */
class LayoverAppRuntime private constructor(private val appContext: Context) {

    companion object {
        private const val TAG = "LayoverBLE"
        const val PREFS_NAME = "layover_user_profile"
        private const val KEY_BLOCKED_PEER_IDS = "blocked_peer_ids"
        private const val KEY_BLOCKED_BY_PEER_IDS = "blocked_by_peer_ids"
        private const val KEY_MUTED_PEER_IDS = "muted_peer_ids"
        private const val KEY_ACCEPTED_PEER_IDS = "accepted_peer_ids"
        private const val KEY_CHAT_HISTORY = "chat_history_v1"
        private const val KEY_PEER_ONLINE_KEYS = "peer_online_keys_v1"
        private const val KEY_PEER_ONLINE_NAMES = "peer_online_names_v1"
        private const val KEY_PEER_ONLINE_PUBLIC_KEYS = "peer_online_public_keys_v1"
        internal const val KEY_CUSTOM_BACKGROUND_PATH = "custom_background_path"
        internal const val KEY_CUSTOM_BACKGROUND_UPDATED_AT = "custom_background_updated_at"
        internal const val CUSTOM_BACKGROUND_DIR_NAME = "layover_background"
        internal const val CUSTOM_BACKGROUND_FILE_NAME = "app_background.jpg"
        private const val MAX_PERSISTED_MESSAGES_PER_PEER = 200
        private const val PEER_PRESENCE_SWEEP_INTERVAL_MS = 10_000L
        private const val BACKUP_DEBOUNCE_MS = 15_000L
        private const val ONLINE_AVATARS_DIR_NAME = "layover_avatars"
        private const val ONLINE_AVATAR_MAX_BYTES = 2 * 1024 * 1024
        private const val PEER_AVATAR_REFRESH_TTL_MS = 5 * 60 * 1000L
        private const val PEER_AVATAR_RETRY_BACKOFF_MS = 30_000L
        private const val ONLINE_PHOTO_FALLBACK_WINDOW_MS = 10_000L

        internal fun customBackgroundFile(filesDir: File): File =
            File(File(filesDir, CUSTOM_BACKGROUND_DIR_NAME), CUSTOM_BACKGROUND_FILE_NAME)

        internal fun resolveHydratedCustomBackground(
            storedPath: String?,
            storedVersion: Long,
            fileExists: (String) -> Boolean = { path -> File(path).let { it.exists() && it.isFile } }
        ): Pair<String?, Long> {
            val clean = storedPath?.trim()?.takeIf { it.isNotEmpty() } ?: return null to 0L
            return if (fileExists(clean)) {
                clean to storedVersion.coerceAtLeast(1L)
            } else {
                null to 0L
            }
        }

        internal fun writeCustomBackgroundBytes(filesDir: File, jpegBytes: ByteArray): File? {
            if (jpegBytes.isEmpty()) return null
            return runCatching {
                val targetFile = customBackgroundFile(filesDir)
                targetFile.parentFile?.let { parent ->
                    if (!parent.exists()) parent.mkdirs()
                }
                val tempFile = File(targetFile.parentFile, "$CUSTOM_BACKGROUND_FILE_NAME.tmp")
                tempFile.writeBytes(jpegBytes)
                if (!tempFile.renameTo(targetFile)) {
                    targetFile.writeBytes(jpegBytes)
                    tempFile.delete()
                }
                targetFile
            }.getOrNull()
        }

        internal fun deleteCustomBackgroundFile(filesDir: File): Boolean {
            val targetFile = customBackgroundFile(filesDir)
            return if (targetFile.exists()) {
                runCatching { targetFile.delete() }.getOrDefault(false)
            } else {
                true
            }
        }

        internal fun wipeLocalUserStorageDirectories(filesDir: File, cacheDir: File? = null) {
            val userDirs = listOf(
                File(filesDir, CUSTOM_BACKGROUND_DIR_NAME),
                File(filesDir, ONLINE_AVATARS_DIR_NAME),
                File(filesDir, LayoverBackupManager.PHOTOS_DIR_NAME),
                File(filesDir, "layover_dp_cache")
            )
            userDirs.forEach { dir ->
                runCatching {
                    if (dir.exists()) {
                        dir.deleteRecursively()
                    }
                }
            }
            if (cacheDir != null && cacheDir.exists()) {
                cacheDir.listFiles()?.forEach { entry ->
                    runCatching { entry.deleteRecursively() }
                }
            }
        }

        internal fun evaluateBackgroundListeningEligibility(
            isSetupComplete: Boolean,
            hasValidOnlineSession: Boolean,
            isBleDiscoveryEligible: Boolean
        ): Boolean {
            if (!isSetupComplete) return false
            return hasValidOnlineSession || isBleDiscoveryEligible
        }

        internal fun clearUserSharedPreferences(
            prefs: android.content.SharedPreferences,
            preservedDeviceId: String
        ) {
            prefs.edit()
                .clear()
                .putString("device_id", preservedDeviceId)
                .putBoolean("username_set", false)
                .commit()
        }

        internal data class RoomRehydrationResult(
            val mergedChatMessages: Map<String, List<ChatMessage>>,
            val hydratedPeers: List<NearbyPeer>,
            val peerCount: Int,
            val conversationCount: Int,
            val messageCount: Int,
            val sentCount: Int = 0,
            val receivedCount: Int = 0,
            val messagesChanged: Boolean
        )

        /**
         * Pure Room-to-memory rehydration helper used both on app startup and immediately after
         * post-login backup restore (including logout -> login in the same process).
         *
         * Links restored peer aliases, merges all Room [ChatMessageEntity] rows into the in-memory
         * conversation buckets (preserving monotonic delivery ticks and restored local photo paths),
         * and returns the updated conversation map plus hydration counts.
         */
        internal fun rehydrateRoomSnapshotIntoMemory(
            currentChatMessages: Map<String, List<ChatMessage>>,
            roomPeers: List<KnownPeerEntity>,
            roomMessages: List<ChatMessageEntity>,
            highestStatusByMsgId: Map<String, Pair<MessageDeliveryStatus, Long>> = emptyMap(),
            currentLocalDeviceId: String? = null
        ): RoomRehydrationResult {
            // Normalize & merge any peers/messages sharing the same onlineId or alias across deviceId changes
            val normalized = BackupSnapshotNormalizer.normalize(
                peers = roomPeers,
                messages = roomMessages,
                currentLocalDeviceId = currentLocalDeviceId
            )
            normalized.aliasGroups.forEach { group ->
                PeerAliasRegistry.linkAliases(group)
            }

            val hydratedPeers = normalized.peers.map { it.toNearbyPeer() }

            // Build lookup from any peer alias -> canonical peer keys
            val peerKeysByAliasLower = HashMap<String, Set<String>>()
            for (i in normalized.peers.indices) {
                val peer = hydratedPeers[i]
                val groupAliases = normalized.aliasGroups.getOrNull(i).orEmpty()
                val onlinePeerId = peer.onlineKey?.trim()?.takeIf { it.isNotEmpty() }?.let { "peer_online_${it.lowercase()}" }
                val canonicalBuckets = LinkedHashSet<String>().apply {
                    if (peer.id.isNotBlank()) add(peer.id.trim())
                    if (peer.handle.isNotBlank()) add(peer.handle.trim())
                }
                val matchAliases = LinkedHashSet<String>().apply {
                    addAll(groupAliases)
                    if (peer.id.isNotBlank()) add(peer.id.trim())
                    if (peer.handle.isNotBlank()) add(peer.handle.trim())
                    peer.onlineKey?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                    if (onlinePeerId != null) add(onlinePeerId)
                    if (peer.displayName.isNotBlank()) add(peer.displayName.trim())
                }
                for (alias in matchAliases) {
                    peerKeysByAliasLower[alias.lowercase()] = canonicalBuckets
                }
            }

            val effectiveMessages = normalized.messages
            if (effectiveMessages.isEmpty()) {
                return RoomRehydrationResult(
                    mergedChatMessages = currentChatMessages,
                    hydratedPeers = hydratedPeers,
                    peerCount = hydratedPeers.size,
                    conversationCount = currentChatMessages.count { it.value.isNotEmpty() },
                    messageCount = 0,
                    sentCount = 0,
                    receivedCount = 0,
                    messagesChanged = false
                )
            }

            val merged = currentChatMessages.mapValues { it.value.toMutableList() }.toMutableMap()
            var changed = false

            for (entity in effectiveMessages) {
                val cleanPeerKey = entity.peerKey.trim()
                if (cleanPeerKey.isEmpty()) continue
                val roomMsg = entity.toChatMessage()
                val isFromMe = entity.isFromMe || entity.isOutgoing
                val targetBuckets = LinkedHashSet<String>().apply {
                    add(cleanPeerKey)
                    peerKeysByAliasLower[cleanPeerKey.lowercase()]?.let { addAll(it) }
                    if (!isFromMe && entity.senderId.isNotBlank()) {
                        peerKeysByAliasLower[entity.senderId.trim().lowercase()]?.let { addAll(it) }
                    }
                }

                for (bucketKey in targetBuckets) {
                    val bucket = merged.getOrPut(bucketKey) { mutableListOf() }
                    val existingIdx = bucket.indexOfFirst { it.id == entity.id }
                    if (existingIdx < 0) {
                        bucket.add(roomMsg)
                        changed = true
                    } else {
                        val existing = bucket[existingIdx]
                        var updated = existing
                        val existingRank = deliveryStatusRank(existing.deliveryStatus)
                        val roomRank = deliveryStatusRank(roomMsg.deliveryStatus)
                        if (existing.isMissedCall &&
                            !MissedCallPolicy.isMissedCallSeen(existing) &&
                            MissedCallPolicy.isMissedCallSeen(roomMsg)
                        ) {
                            updated = updated.copy(
                                deliveryStatus = MessageDeliveryStatus.SEEN,
                                seenAtMillis = roomMsg.seenAtMillis ?: updated.seenAtMillis
                            )
                        } else if (existing.isOutgoing && roomRank > existingRank) {
                            updated = updated.copy(
                                deliveryStatus = roomMsg.deliveryStatus,
                                deliveredAtMillis = updated.deliveredAtMillis ?: roomMsg.deliveredAtMillis,
                                seenAtMillis = updated.seenAtMillis ?: roomMsg.seenAtMillis
                            )
                        }
                        val existingPhoto = updated.photoAttachment
                        val roomPhoto = roomMsg.photoAttachment
                        if (roomPhoto != null && !roomPhoto.localFilePath.isNullOrBlank() &&
                            (existingPhoto == null || existingPhoto.localFilePath.isNullOrBlank() ||
                                (roomPhoto.state == PhotoTransferState.COMPLETED &&
                                    existingPhoto.state != PhotoTransferState.COMPLETED))
                        ) {
                            updated = updated.copy(photoAttachment = roomPhoto)
                        }
                        if (updated != existing) {
                            bucket[existingIdx] = updated
                            changed = true
                        }
                    }
                }
            }

            val finalChatMessages = if (changed) {
                preserveHighestDeliveryStatuses(
                    currentChatMessages = currentChatMessages,
                    incomingChatMessages = merged.mapValues { (_, list) ->
                        list.sortedBy { it.timestampMillis }
                    },
                    highestStatusByMsgId = highestStatusByMsgId
                )
            } else {
                currentChatMessages
            }

            return RoomRehydrationResult(
                mergedChatMessages = finalChatMessages,
                hydratedPeers = hydratedPeers,
                peerCount = hydratedPeers.size,
                conversationCount = normalized.mergedConversations,
                messageCount = effectiveMessages.size,
                sentCount = normalized.sentCount,
                receivedCount = normalized.receivedCount,
                messagesChanged = changed
            )
        }

        internal fun buildLoggedOutUiState(
            current: LayoverUiState,
            localDeviceId: String
        ): LayoverUiState {
            return LayoverUiState(
                userProfile = UserProfile(
                    displayName = "",
                    handle = localDeviceId,
                    gender = GenderOption.MALE,
                    age = null,
                    avatarBytes = null,
                    compactTransferAvatarBytes = null,
                    croppedResolutionLabel = null,
                    fullResAvatarFilePath = null,
                    fullResAvatarSha256 = null,
                    pendingFullResAvatarBytes = null,
                    isVisibleToNearby = false,
                    onlineKey = null,
                    onlinePublicKey = null
                ),
                nearbyPeers = emptyList(),
                peerPresence = emptyMap(),
                chatMessages = emptyMap(),
                unreadCountsByPeerId = emptyMap(),
                outgoingDeclineCountsByPeerKey = emptyMap(),
                photoErrorsByPeerId = emptyMap(),
                peerDpDownloadsByKey = emptyMap(),
                blockedPeerIds = emptySet(),
                blockedByPeerIds = emptySet(),
                mutedPeerIds = emptySet(),
                rateLimitedPeerIds = emptySet(),
                isScanning = false,
                searchQuery = "",
                isSearchActive = false,
                customBackgroundPath = null,
                customBackgroundVersion = 0L,
                lastBackupAtMillis = null,
                transport = current.transport,
                diagnostics = current.diagnostics
            )
        }
        internal const val PRESENCE_ONLINE_TTL_MS = 35_000L
        internal const val PRESENCE_HEARTBEAT_INTERVAL_MS = 20_000L

        internal data class ExplicitPeerPresenceState(
            val isExplicitlyOnline: Boolean,
            val lastForegroundOnlineMillis: Long?,
            val lastPresenceUpdateMillis: Long
        )

        internal fun shouldSendPresenceUpdate(
            isOnline: Boolean,
            isPeerMuted: Boolean,
            isPeerBlockedOrBlockedBy: Boolean
        ): Boolean {
            if (isPeerBlockedOrBlockedBy) return false
            if (isOnline && isPeerMuted) return false
            return true
        }

        internal fun resolvePeerPresence(
            explicitState: ExplicitPeerPresenceState?,
            previousPresence: PeerPresence?,
            knownPeerLastInteractionMillis: Long?,
            nowMillis: Long,
            isPeerMuted: Boolean = false,
            isPeerBlockedOrBlockedBy: Boolean = false,
            onlineTtlMs: Long = PRESENCE_ONLINE_TTL_MS
        ): PeerPresence {
            val isFreshExplicitOnline = explicitState != null &&
                explicitState.isExplicitlyOnline &&
                explicitState.lastPresenceUpdateMillis > 0L &&
                (nowMillis - explicitState.lastPresenceUpdateMillis) <= onlineTtlMs
            val isOnline = !isPeerMuted && !isPeerBlockedOrBlockedBy && isFreshExplicitOnline

            val bestLastSeen = listOfNotNull(
                explicitState?.lastForegroundOnlineMillis?.takeIf { it > 0L },
                previousPresence?.lastSeenMillis?.takeIf { it > 0L },
                knownPeerLastInteractionMillis?.takeIf { it > 0L }
            ).maxOrNull()

            return PeerPresence(
                isOnline = isOnline,
                lastSeenMillis = bestLastSeen
            )
        }

        internal fun serializeChatHistory(chatMessages: Map<String, List<ChatMessage>>): String {
            val encoder = java.util.Base64.getEncoder()
            fun encode(value: String): String = encoder.encodeToString(value.toByteArray(Charsets.UTF_8))

            val lines = ArrayList<String>()
            for ((peerKey, messages) in chatMessages) {
                if (peerKey.isBlank() || messages.isEmpty()) continue
                val trimmed = if (messages.size > MAX_PERSISTED_MESSAGES_PER_PEER) {
                    messages.takeLast(MAX_PERSISTED_MESSAGES_PER_PEER)
                } else {
                    messages
                }
                for (msg in trimmed) {
                    val ts = if (msg.timestampMillis > 0L) msg.timestampMillis else System.currentTimeMillis()
                    val replyEncoded = msg.replyToText?.let { encode(it) } ?: ""
                    val outgoingFlag = if (msg.isOutgoing) "1" else "0"
                    val base = "${encode(peerKey)}|${encode(msg.id)}|${encode(msg.senderId)}|" +
                        "$ts|$outgoingFlag|${encode(msg.text)}|$replyEncoded"
                    val photo = msg.photoAttachment
                    val photoPart = if (photo != null) {
                        val pathEncoded = photo.localFilePath?.let { encode(it) } ?: ""
                        "${encode(photo.transferId)}|${photo.fileSizeBytes}|$pathEncoded|${photo.state.name}|${encode(photo.mimeType)}"
                    } else {
                        "||||"
                    }
                    val deliveredAtPart = msg.deliveredAtMillis?.toString() ?: ""
                    val seenAtPart = msg.seenAtMillis?.toString() ?: ""
                    lines.add("$base|$photoPart|${msg.deliveryStatus.name}|$deliveredAtPart|$seenAtPart|${msg.messageType.name}")
                }
            }
            return lines.joinToString("\n")
        }

        internal fun deserializeChatHistory(
            serialized: String?,
            fallbackNowMillis: Long = System.currentTimeMillis()
        ): Map<String, List<ChatMessage>> {
            if (serialized.isNullOrBlank()) return emptyMap()
            val decoder = java.util.Base64.getDecoder()
            fun decode(value: String): String = String(decoder.decode(value), Charsets.UTF_8)

            val result = LinkedHashMap<String, MutableList<ChatMessage>>()
            for (line in serialized.lineSequence()) {
                if (line.isBlank()) continue
                val parts = line.split("|")
                if (parts.size < 6) continue
                runCatching {
                    val peerKey = decode(parts[0])
                    val msgId = decode(parts[1])
                    val senderId = decode(parts[2])
                    val parsedTs = parts[3].toLongOrNull() ?: 0L
                    val effectiveTs = if (parsedTs > 0L) parsedTs else fallbackNowMillis
                    val isOutgoing = parts[4] == "1"
                    val text = decode(parts[5])
                    val replyTo = parts.getOrNull(6)?.takeIf { it.isNotEmpty() }?.let { decode(it) }
                    val photoAttachment = if (parts.size >= 12 && parts[7].isNotEmpty()) {
                        val transferId = decode(parts[7])
                        val fileSize = parts[8].toLongOrNull() ?: 0L
                        val localPath = parts[9].takeIf { it.isNotEmpty() }?.let { decode(it) }
                        val parsedState = runCatching { PhotoTransferState.valueOf(parts[10]) }
                            .getOrDefault(PhotoTransferState.AVAILABLE)
                        val mime = parts[11].takeIf { it.isNotEmpty() }?.let { decode(it) } ?: "image/jpeg"
                        val restoredState = if (parsedState == PhotoTransferState.COMPLETED && localPath != null) {
                            PhotoTransferState.COMPLETED
                        } else if (parsedState == PhotoTransferState.DOWNLOADING ||
                            parsedState == PhotoTransferState.CONNECTING_WIFI ||
                            parsedState == PhotoTransferState.QUEUED
                        ) {
                            PhotoTransferState.AVAILABLE
                        } else {
                            parsedState
                        }
                        PhotoAttachment(
                            transferId = transferId,
                            fileSizeBytes = fileSize,
                            mimeType = mime,
                            localFilePath = localPath,
                            state = restoredState,
                            progress = if (restoredState == PhotoTransferState.COMPLETED) 1f else 0f
                        )
                    } else {
                        null
                    }
                    val defaultStatus = if (isOutgoing) MessageDeliveryStatus.SENT else MessageDeliveryStatus.DELIVERED
                    val deliveryStatus = parts.getOrNull(12)
                        ?.takeIf { it.isNotBlank() }
                        ?.let { runCatching { MessageDeliveryStatus.valueOf(it) }.getOrNull() }
                        ?: defaultStatus
                    val deliveredAtMillis = parts.getOrNull(13)?.takeIf { it.isNotBlank() }?.toLongOrNull()
                    val seenAtMillis = parts.getOrNull(14)?.takeIf { it.isNotBlank() }?.toLongOrNull()
                    val messageType = parts.getOrNull(15)
                        ?.takeIf { it.isNotBlank() }
                        ?.let { runCatching { ChatMessageType.valueOf(it) }.getOrNull() }
                        ?: ChatMessageType.TEXT
                    if (peerKey.isNotBlank() && msgId.isNotBlank()) {
                        val list = result.getOrPut(peerKey) { mutableListOf() }
                        if (list.none { it.id == msgId }) {
                            list.add(
                                ChatMessage(
                                    id = msgId,
                                    senderId = senderId,
                                    text = text,
                                    timestampLabel = formatMessageBubbleTimestamp(effectiveTs),
                                    isOutgoing = isOutgoing,
                                    replyToText = replyTo,
                                    timestampMillis = effectiveTs,
                                    photoAttachment = photoAttachment,
                                    deliveryStatus = deliveryStatus,
                                    deliveredAtMillis = deliveredAtMillis,
                                    seenAtMillis = seenAtMillis,
                                    messageType = messageType
                                )
                            )
                        }
                    }
                }
            }
            return result
        }

        internal data class MessageDeletionResult(
            val updatedChatMessages: Map<String, List<ChatMessage>>,
            val removedMessages: List<ChatMessage>,
            val orphanedPhotoFilePaths: Set<String>
        )

        /**
         * Removes [msgId] from matching peer alias buckets (or all buckets when [peerAliases] is
         * empty) and computes any photo local file paths that are no longer referenced by any
         * remaining message across the entire history.
         */
        internal fun removeMessageFromHistory(
            chatMessages: Map<String, List<ChatMessage>>,
            msgId: String,
            peerAliases: Collection<String> = emptyList()
        ): MessageDeletionResult {
            if (msgId.isBlank() || chatMessages.isEmpty()) {
                return MessageDeletionResult(chatMessages, emptyList(), emptySet())
            }
            val cleanAliases = peerAliases
                .mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
                .toSet()

            val removedByKey = LinkedHashMap<String, ChatMessage>()
            val updatedMap = LinkedHashMap<String, List<ChatMessage>>(chatMessages.size)

            for ((key, list) in chatMessages) {
                val keyMatchesPeer = cleanAliases.isEmpty() ||
                    cleanAliases.any { alias -> key.equals(alias, ignoreCase = true) }
                if (!keyMatchesPeer) {
                    // Check if any message with this msgId in this bucket has a matching senderId alias
                    val hasSenderMatch = list.any { msg ->
                        msg.id == msgId && cleanAliases.any { alias -> msg.senderId.equals(alias, ignoreCase = true) }
                    }
                    if (!hasSenderMatch) {
                        updatedMap[key] = list
                        continue
                    }
                }

                val remaining = ArrayList<ChatMessage>(list.size)
                for (msg in list) {
                    if (msg.id == msgId) {
                        removedByKey.putIfAbsent(msg.id + "|" + (msg.photoAttachment?.localFilePath ?: ""), msg)
                    } else {
                        remaining.add(msg)
                    }
                }
                if (remaining.isNotEmpty()) {
                    updatedMap[key] = remaining
                }
            }

            if (removedByKey.isEmpty()) {
                return MessageDeletionResult(chatMessages, emptyList(), emptySet())
            }

            val removedList = removedByKey.values.toList()
            val candidatePaths = removedList
                .mapNotNull { it.photoAttachment?.localFilePath?.takeIf { path -> path.isNotBlank() } }
                .toSet()
            val stillReferencedPaths = updatedMap.values
                .asSequence()
                .flatten()
                .mapNotNull { it.photoAttachment?.localFilePath?.takeIf { path -> path.isNotBlank() } }
                .toSet()
            val orphanedPaths = candidatePaths - stillReferencedPaths

            return MessageDeletionResult(
                updatedChatMessages = updatedMap,
                removedMessages = removedList,
                orphanedPhotoFilePaths = orphanedPaths
            )
        }

        internal fun deliveryStatusRank(status: MessageDeliveryStatus): Int = when (status) {
            MessageDeliveryStatus.SENDING -> 0
            MessageDeliveryStatus.SENT -> 1
            MessageDeliveryStatus.DELIVERED -> 2
            MessageDeliveryStatus.SEEN -> 3
        }

        /**
         * Monotonically advances outgoing message delivery ticks (`SENDING -> SENT -> DELIVERED -> SEEN`)
         * across all peer alias buckets, preserving timestamps and never regressing an already-higher tick.
         */
        internal fun applyMessageDeliveryStatusUpdate(
            chatMessages: Map<String, List<ChatMessage>>,
            msgIds: Collection<String>,
            newStatus: MessageDeliveryStatus,
            eventTimestampMillis: Long = System.currentTimeMillis()
        ): Pair<Map<String, List<ChatMessage>>, Boolean> {
            val targetIds = msgIds.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            if (targetIds.isEmpty() || chatMessages.isEmpty()) return chatMessages to false

            val newRank = deliveryStatusRank(newStatus)
            var modified = false
            val updated = chatMessages.mapValues { (_, list) ->
                list.map { msg ->
                    if (msg.isOutgoing && msg.id.trim() in targetIds) {
                        val currentRank = deliveryStatusRank(msg.deliveryStatus)
                        if (newRank > currentRank) {
                            modified = true
                            val nextDeliveredAt = when (newStatus) {
                                MessageDeliveryStatus.DELIVERED -> msg.deliveredAtMillis ?: eventTimestampMillis
                                MessageDeliveryStatus.SEEN -> msg.deliveredAtMillis ?: eventTimestampMillis
                                else -> msg.deliveredAtMillis
                            }
                            val nextSeenAt = if (newStatus == MessageDeliveryStatus.SEEN) {
                                msg.seenAtMillis ?: eventTimestampMillis
                            } else {
                                msg.seenAtMillis
                            }
                            msg.copy(
                                deliveryStatus = newStatus,
                                deliveredAtMillis = nextDeliveredAt,
                                seenAtMillis = nextSeenAt
                            )
                        } else {
                            msg
                        }
                    } else {
                        msg
                    }
                }
            }
            return (if (modified) updated else chatMessages) to modified
        }

        /**
         * Preserves the highest monotonic outgoing delivery status (`SENDING -> SENT -> DELIVERED -> SEEN`)
         * and timestamps across all alias buckets when merging a UI-originated `chatMessages` update
         * against the latest runtime state and cached delivery receipts, ensuring stale Compose
         * snapshots can never regress a green `SEEN` tick back to white `SENT`/`DELIVERED`.
         */
        internal fun preserveHighestDeliveryStatuses(
            currentChatMessages: Map<String, List<ChatMessage>>,
            incomingChatMessages: Map<String, List<ChatMessage>>,
            highestStatusByMsgId: Map<String, Pair<MessageDeliveryStatus, Long>> = emptyMap()
        ): Map<String, List<ChatMessage>> {
            if (incomingChatMessages.isEmpty()) return incomingChatMessages

            data class BestStatus(
                val status: MessageDeliveryStatus,
                val deliveredAtMillis: Long?,
                val seenAtMillis: Long?
            )

            val bestById = HashMap<String, BestStatus>()
            fun recordCandidate(
                msgId: String,
                status: MessageDeliveryStatus,
                deliveredAt: Long?,
                seenAt: Long?
            ) {
                val key = msgId.trim()
                if (key.isEmpty()) return
                val existing = bestById[key]
                if (existing == null) {
                    bestById[key] = BestStatus(status, deliveredAt, seenAt)
                } else {
                    val existingRank = deliveryStatusRank(existing.status)
                    val newRank = deliveryStatusRank(status)
                    val winningStatus = if (newRank > existingRank) status else existing.status
                    val winningDeliveredAt = existing.deliveredAtMillis ?: deliveredAt
                    val winningSeenAt = existing.seenAtMillis ?: seenAt
                    bestById[key] = BestStatus(winningStatus, winningDeliveredAt, winningSeenAt)
                }
            }

            currentChatMessages.values.forEach { list ->
                list.forEach { msg ->
                    if (msg.isOutgoing) {
                        recordCandidate(msg.id, msg.deliveryStatus, msg.deliveredAtMillis, msg.seenAtMillis)
                    }
                }
            }
            incomingChatMessages.values.forEach { list ->
                list.forEach { msg ->
                    if (msg.isOutgoing) {
                        recordCandidate(msg.id, msg.deliveryStatus, msg.deliveredAtMillis, msg.seenAtMillis)
                    }
                }
            }
            highestStatusByMsgId.forEach { (id, statusAndTs) ->
                val (status, ts) = statusAndTs
                recordCandidate(
                    msgId = id,
                    status = status,
                    deliveredAt = if (status == MessageDeliveryStatus.DELIVERED || status == MessageDeliveryStatus.SEEN) ts else null,
                    seenAt = if (status == MessageDeliveryStatus.SEEN) ts else null
                )
            }

            return incomingChatMessages.mapValues { (_, list) ->
                list.map { msg ->
                    if (!msg.isOutgoing) return@map msg
                    val best = bestById[msg.id.trim()] ?: return@map msg
                    val bestRank = deliveryStatusRank(best.status)
                    val msgRank = deliveryStatusRank(msg.deliveryStatus)
                    val nextStatus = if (bestRank > msgRank) best.status else msg.deliveryStatus
                    val nextDeliveredAt = msg.deliveredAtMillis ?: best.deliveredAtMillis
                    val nextSeenAt = msg.seenAtMillis ?: best.seenAtMillis
                    if (nextStatus != msg.deliveryStatus ||
                        nextDeliveredAt != msg.deliveredAtMillis ||
                        nextSeenAt != msg.seenAtMillis
                    ) {
                        msg.copy(
                            deliveryStatus = nextStatus,
                            deliveredAtMillis = nextDeliveredAt,
                            seenAtMillis = nextSeenAt
                        )
                    } else {
                        msg
                    }
                }
            }
        }

        /**
         * Determines whether the peer identified by [incomingPeerCandidates] matches the currently
         * viewed foreground chat ([activeChatPeerId]), resolving across all stable peer aliases,
         * rotated BLE RPA MACs, 8-hex advertisement keys, and optional online-key aliases.
         */
        internal fun isPeerViewedInActiveChat(
            isAppInForeground: Boolean,
            activeChatPeerId: String?,
            incomingPeerCandidates: Collection<String?>,
            activeChatExtraAliases: Collection<String?> = emptyList(),
            incomingExtraAliases: Collection<String?> = emptyList()
        ): Boolean {
            if (!isAppInForeground) return false
            val activeClean = activeChatPeerId?.trim()?.takeIf { it.isNotEmpty() } ?: return false

            val activeSeeds = buildList {
                add(activeClean)
                activeChatExtraAliases.mapNotNull { it?.trim()?.takeIf { s -> s.isNotEmpty() } }.forEach { add(it) }
            }
            val incomingSeeds = buildList {
                incomingPeerCandidates.mapNotNull { it?.trim()?.takeIf { s -> s.isNotEmpty() } }.forEach { add(it) }
                incomingExtraAliases.mapNotNull { it?.trim()?.takeIf { s -> s.isNotEmpty() } }.forEach { add(it) }
            }
            if (incomingSeeds.isEmpty()) return false

            val activeStable = PeerAliasRegistry.resolveStableIdentifiers(activeSeeds)
            val incomingStable = PeerAliasRegistry.resolveStableIdentifiers(incomingSeeds)
            if (activeStable.isNotEmpty() && incomingStable.isNotEmpty()) {
                if (activeStable.any { a -> incomingStable.any { b -> a.equals(b, ignoreCase = true) } }) {
                    return true
                }
            }
            if (activeSeeds.any { a -> incomingSeeds.any { b -> a.equals(b, ignoreCase = true) } }) {
                return true
            }
            val activeExpanded = activeSeeds.flatMap { PeerAliasRegistry.resolveAliases(it) + it }
            val incomingExpanded = incomingSeeds.flatMap { PeerAliasRegistry.resolveAliases(it) + it }
            return activeExpanded.any { a ->
                PeerAliasRegistry.isStablePeerIdentifier(a) &&
                    incomingExpanded.any { b -> a.equals(b, ignoreCase = true) }
            }
        }

        /**
         * Collects all unseen incoming (non-outgoing, non-missed-call) message IDs for a peer
         * across all matching alias buckets in [chatMessages], ordered chronologically and
         * deduplicated so opening or resuming `ChatScreen` dispatches a complete `MESSAGE_SEEN`
         * receipt even after MAC rotations or background/foreground transitions.
         */
        internal fun collectUnseenIncomingMessageIds(
            chatMessages: Map<String, List<ChatMessage>>,
            peerAliases: Set<String>,
            alreadySentSeenAckIds: Set<String>
        ): List<String> {
            val normalizedAliases = peerAliases
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .toSet()
            if (normalizedAliases.isEmpty() || chatMessages.isEmpty()) return emptyList()

            val unseenById = LinkedHashMap<String, Long>()
            for ((bucketKey, list) in chatMessages) {
                val bucketMatches = bucketKey.trim().lowercase() in normalizedAliases
                for (msg in list) {
                    if (msg.isOutgoing || msg.isMissedCall) continue
                    val id = msg.id.trim()
                    if (id.isEmpty() || id in alreadySentSeenAckIds) continue
                    val senderMatches = msg.senderId.trim().lowercase() in normalizedAliases
                    if (bucketMatches || senderMatches) {
                        val existingTs = unseenById[id]
                        if (existingTs == null || msg.timestampMillis < existingTs) {
                            unseenById[id] = msg.timestampMillis
                        }
                    }
                }
            }
            return unseenById.entries
                .sortedBy { it.value }
                .map { it.key }
        }

        /**
         * Updates `blockedByPeerIds` using ONLY stable peer identifiers (`dev_...`, BLE advertisement
         * `Key`, known/rotating MACs, `peer_...`), stripping raw display names so unrelated peers
         * sharing a display name are never marked as blocked.
         */
        internal fun applyPeerBlockStateUpdate(
            currentBlockedByPeerIds: Set<String>,
            peerId: String,
            additionalStableIds: Collection<String?> = emptyList(),
            isBlockedByPeer: Boolean
        ): Set<String> {
            val stableTargets = PeerAliasRegistry.resolveStableIdentifiers(
                buildList {
                    add(peerId)
                    addAll(additionalStableIds)
                }
            )
            val sanitizedCurrent = currentBlockedByPeerIds
                .filter { PeerAliasRegistry.isStablePeerIdentifier(it) }
                .toMutableSet()
            if (stableTargets.isEmpty()) return sanitizedCurrent

            if (isBlockedByPeer) {
                sanitizedCurrent.addAll(stableTargets)
            } else {
                sanitizedCurrent.removeAll { existing ->
                    val expandedExisting = PeerAliasRegistry.resolveStableIdentifiers(existing)
                    stableTargets.any { target ->
                        existing.equals(target, ignoreCase = true) ||
                            expandedExisting.any { it.equals(target, ignoreCase = true) }
                    }
                }
            }
            return sanitizedCurrent
        }

        /**
         * Resolves whether any of [candidateAliases] matches the local user's [mutedPeerIds],
         * expanding across all linked stable/rotating peer aliases via [PeerAliasRegistry].
         */
        internal fun isPeerMutedByAliases(
            candidateAliases: Collection<String?>,
            mutedPeerIds: Set<String>
        ): Boolean {
            if (mutedPeerIds.isEmpty()) return false
            val expandedCandidates = LinkedHashSet<String>()
            fun addExpanded(raw: String?) {
                val clean = raw?.trim()?.takeIf {
                    it.isNotEmpty() && !it.equals("00000000", ignoreCase = true) && !it.equals("user", ignoreCase = true)
                } ?: return
                expandedCandidates.add(clean.lowercase())
                PeerAliasRegistry.resolveAliases(clean).forEach { alias ->
                    val trimmed = alias.trim()
                    if (trimmed.isNotEmpty() && !trimmed.equals("00000000", ignoreCase = true) && !trimmed.equals("user", ignoreCase = true)) {
                        expandedCandidates.add(trimmed.lowercase())
                    }
                }
                PeerAliasRegistry.resolveStableIdentifiers(clean).forEach { stable ->
                    expandedCandidates.add(stable.lowercase())
                }
            }
            candidateAliases.forEach { addExpanded(it) }
            if (expandedCandidates.isEmpty()) return false

            for (mutedEntry in mutedPeerIds) {
                val cleanMuted = mutedEntry.trim()
                if (cleanMuted.isEmpty() || cleanMuted.equals("00000000", ignoreCase = true) || cleanMuted.equals("user", ignoreCase = true)) {
                    continue
                }
                if (cleanMuted.lowercase() in expandedCandidates) return true
                val expandedMuted = PeerAliasRegistry.resolveStableIdentifiers(cleanMuted)
                if (expandedMuted.any { it.lowercase() in expandedCandidates }) return true
            }
            return false
        }

        @Volatile
        private var instance: LayoverAppRuntime? = null

        fun getInstance(context: Context): LayoverAppRuntime {
            return instance ?: synchronized(this) {
                instance ?: LayoverAppRuntime(context.applicationContext).also { instance = it }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val bluetoothManager: BluetoothManager? =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    val bleStateController = BleStateController(appContext)
    val gattSessionManager = GattSessionManager(appContext)
    val bleDiscoveryManager: BleDiscoveryManager
    val bleTransport: BleProximityTransport
    val peerDpCacheStore = PeerDpCacheStore(appContext)
    val database: LayoverDatabase = LayoverDatabase.getInstance(appContext)
    private val chatMessageDao = database.chatMessageDao()
    private val knownPeerDao = database.knownPeerDao()
    private val pendingOutboxDao = database.pendingOutboxDao()
    val wifiPhotoTransferManager: WifiPhotoTransferManager
    val onlineIdentityManager: OnlineIdentityManager = OnlineIdentityManager(appContext)
    val apiClient: LayoverApiClient = LayoverApiClient(
        baseUrlProvider = { onlineIdentityManager.signalingUrl.value }
    )
    val backupManager: LayoverBackupManager
    val localDeviceId: String
    val onlineVoiceCallController: OnlineVoiceCallController
    val notificationEvaluator = NotificationEligibilityEvaluator()
    val unreadTracker = UnreadMessageTracker()
    val outgoingDeclineTracker = OutgoingConnectionDeclineTracker()

    private val outboxInFlightTracker = OutboxInFlightTracker()
    private val pendingOutboxPeerAliasesCache = ConcurrentHashMap.newKeySet<String>()
    @Volatile
    private var outboxSweepJob: Job? = null
    private data class SentOnlineAckRecord(
        val entity: PendingOutboxEntity,
        val sentAtMillis: Long
    )
    private val recentlySentOnlineAcks = ConcurrentHashMap<String, MutableList<SentOnlineAckRecord>>()

    private val peerOnlineKeyByAlias = ConcurrentHashMap<String, String>()
    private val peerDisplayNameByOnlineKey = ConcurrentHashMap<String, String>()
    private val peerPinnedPublicKeyByOnlineKey = ConcurrentHashMap<String, String>()
    private val knownPeerLastInteractionByAlias = ConcurrentHashMap<String, Long>()
    private val explicitPeerPresenceByAlias = ConcurrentHashMap<String, ExplicitPeerPresenceState>()
    private val peersNotifiedOnline = ConcurrentHashMap.newKeySet<String>()
    @Volatile
    private var presenceHeartbeatJob: Job? = null
    @Volatile
    private var debouncedBackupJob: Job? = null
    @Volatile
    private var hasPendingBackupChanges: Boolean = false

    private class CachedPeerProfileMeta(
        val displayName: String? = null,
        val gender: GenderOption? = null,
        val age: Int? = null,
        val avatarBytes: ByteArray? = null
    )

    private val cachedPeerMetaByAlias = ConcurrentHashMap<String, CachedPeerProfileMeta>()
    private val inFlightOnlineAvatarKeys = ConcurrentHashMap.newKeySet<String>()
    private val lastOnlineAvatarAttemptMillis = ConcurrentHashMap<String, Long>()
    private val lastOnlineAvatarSucceededKeys = ConcurrentHashMap.newKeySet<String>()
    private data class PendingOnlinePhotoFallback(
        val peerId: String,
        val uriString: String,
        val transferId: String,
        val messageId: String,
        val sentAtMillis: Long,
        val fallbackTriggered: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false)
    )
    private val pendingOnlinePhotoFallbacksByPeerKey = ConcurrentHashMap<String, PendingOnlinePhotoFallback>()
    private val sentSeenAckMsgIds = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
    private val highestDeliveryStatusByMsgId = ConcurrentHashMap<String, Pair<MessageDeliveryStatus, Long>>()

    private val _hasSetUsername: MutableStateFlow<Boolean>
    val hasSetUsername: StateFlow<Boolean>

    private val _uiState: MutableStateFlow<LayoverUiState>
    val uiState: StateFlow<LayoverUiState>

    private val connectionEventSeq = java.util.concurrent.atomic.AtomicLong(0L)

    private val _incomingRequestPeer = MutableStateFlow<IncomingConnectionRequestUi?>(null)
    val incomingRequestPeer: StateFlow<IncomingConnectionRequestUi?> = _incomingRequestPeer.asStateFlow()

    private val _acceptedRequestPeer = MutableStateFlow<AcceptedConnectionRequestUi?>(null)
    val acceptedRequestPeer: StateFlow<AcceptedConnectionRequestUi?> = _acceptedRequestPeer.asStateFlow()
    private val lastAcceptedDialogMsByPeerKey = ConcurrentHashMap<String, Long>()

    private val _isAppInForeground = MutableStateFlow(false)
    val isAppInForeground: StateFlow<Boolean> = _isAppInForeground.asStateFlow()

    /**
     * Tracks the currently mounted `ChatScreen` peer route independently of background/foreground
     * lifecycle transitions so returning from screen lock, app switch, or system pickers/sheets
     * immediately restores [_activeChatPeerId] and dispatches pending `MESSAGE_SEEN` ACKs.
     */
    @Volatile
    private var openChatRoutePeerId: String? = null

    private val _activeChatPeerId = MutableStateFlow<String?>(null)
    val activeChatPeerId: StateFlow<String?> = _activeChatPeerId.asStateFlow()

    private val _isRuntimeReady = MutableStateFlow(false)
    val isRuntimeReady: StateFlow<Boolean> = _isRuntimeReady.asStateFlow()

    @Volatile
    private var acceptedPeerIds: Set<String> = emptySet()

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            LayoverFileLogger.log("BluetoothAdapter.ACTION_STATE_CHANGED received: state=$state")
            bleStateController.refreshPermissionAndAdapterState()

            when (state) {
                BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> {
                    LayoverFileLogger.log(
                        "Bluetooth turned off; stopping BLE discovery and GATT cleanly while keeping online background service & SignalingWS alive."
                    )
                    bleTransport.stopDiscovery()
                    gattSessionManager.disconnect()
                    if (isBackgroundListeningEligible()) {
                        ensureOnlineSignalingConnected()
                        if (BleProximityService.isRunning || _isAppInForeground.value) {
                            BleProximityService.syncServiceState(appContext)
                        }
                    } else {
                        BleProximityService.stop(appContext)
                    }
                }
                BluetoothAdapter.STATE_ON -> {
                    LayoverFileLogger.log("Bluetooth turned on; re-evaluating BLE discovery and background service.")
                    if (isBackgroundListeningEligible()) {
                        if (_isAppInForeground.value || BleProximityService.isRunning) {
                            BleProximityService.syncServiceState(appContext)
                        }
                        startDiscoveryIfEligible()
                    }
                }
            }
        }
    }

    private val chatSoundPlayer = ChatSoundPlayer(appContext)

    init {
        LayoverNotificationManager.ensureChannelsCreated(appContext)
        chatSoundPlayer.preload()
        loadPersistedPeerOnlineKeys()

        onlineVoiceCallController = OnlineVoiceCallController(
            appContext = appContext,
            identityManager = onlineIdentityManager,
            isAppInForegroundFlow = isAppInForeground,
            peerDisplayNameResolver = { onlineKey -> resolveDisplayNameForOnlineKey(onlineKey) },
            peerAvatarResolver = { onlineKey -> resolveAvatarForOnlineKey(onlineKey) },
            peerPinnedIdentityKeyResolver = { onlineKey -> resolvePinnedIdentityKeyForOnlineKey(onlineKey) },
            onPeerIdentityKeyVerified = { onlineKey, identityPubKeyB64 ->
                pinPeerIdentityPublicKey(onlineKey, identityPubKeyB64)
            },
            onLocalIdentityReady = { identity -> handleLocalOnlineIdentityReady(identity) },
            onMissedIncomingCall = { event -> recordMissedIncomingCall(event) },
            onOnlineChatEnvelope = { envelope -> handleIncomingOnlineChatEnvelope(envelope) },
            onOnlineSignalFailed = { failed -> handleOnlineSignalFailed(failed) },
            onSignalingRegistered = { _ ->
                if (_isAppInForeground.value) {
                    broadcastForegroundPresenceOnline()
                }
                scheduleOutboxFlush(reason = "signaling_registered", immediate = true)
            }
        )

        val savedDeviceId = prefs.getString("device_id", null) ?: run {
            val newId = "dev_" + UUID.randomUUID().toString().take(8)
            prefs.edit().putString("device_id", newId).apply()
            LayoverFileLogger.log("Generated new deviceId=$newId")
            newId
        }
        localDeviceId = savedDeviceId
        val usernameAlreadySet = prefs.getBoolean("username_set", false)
        val rawSavedName = if (usernameAlreadySet) (prefs.getString("display_name", "") ?: "") else ""
        val savedName = rawSavedName.trim().take(LayoverBleConstants.MAX_NAME_BYTE_LENGTH)
        if (usernameAlreadySet && savedName != rawSavedName) {
            prefs.edit().putString("display_name", savedName).apply()
        }
        val savedHandle = prefs.getString("handle", savedDeviceId) ?: savedDeviceId
        val savedGender = GenderOption.fromLabelOrName(prefs.getString("gender", GenderOption.MALE.name))
        val savedAge = if (prefs.contains("age")) prefs.getInt("age", -1).takeIf { it > 0 } else null
        val savedAvatarBytes = prefs.getString("avatar_b64", null)?.let {
            runCatching { Base64.decode(it, Base64.DEFAULT) }.getOrNull()
        }
        val savedCompactAvatarBytes = prefs.getString("compact_avatar_b64", null)?.let {
            runCatching { Base64.decode(it, Base64.DEFAULT) }.getOrNull()
        }
        val savedResolutionLabel = prefs.getString("cropped_resolution", null)
        val rawSavedFullResAvatarPath = prefs.getString("full_res_avatar_path", null)
        val hasValidCroppedFullRes = PeerDpCacheStore.isCroppedOwnFullResPath(rawSavedFullResAvatarPath)
        if (!rawSavedFullResAvatarPath.isNullOrBlank() && !hasValidCroppedFullRes) {
            prefs.edit()
                .remove("full_res_avatar_path")
                .remove("full_res_avatar_sha256")
                .apply()
        }
        val savedFullResAvatarPath = if (hasValidCroppedFullRes) rawSavedFullResAvatarPath else null
        val savedFullResAvatarSha256 = if (hasValidCroppedFullRes) {
            prefs.getString("full_res_avatar_sha256", null)
        } else {
            null
        }
        val resolvedCompactAvatarBytes = savedCompactAvatarBytes?.takeIf { it.isNotEmpty() }
            ?.let { BleProximityTransport.ensureCompactBleAvatarBytes(it) }
            ?: savedAvatarBytes?.takeIf { it.isNotEmpty() }
                ?.let { BleProximityTransport.ensureCompactBleAvatarBytes(it) }
            ?: savedFullResAvatarPath?.let { path ->
                runCatching { java.io.File(path).takeIf { it.exists() }?.readBytes() }.getOrNull()
                    ?.let { BleProximityTransport.ensureCompactBleAvatarBytes(it) }
            }
        if (savedCompactAvatarBytes == null && resolvedCompactAvatarBytes != null && resolvedCompactAvatarBytes.isNotEmpty()) {
            prefs.edit()
                .putString("compact_avatar_b64", Base64.encodeToString(resolvedCompactAvatarBytes, Base64.NO_WRAP))
                .apply()
            LayoverFileLogger.log(
                "Backfilled compact_avatar_b64 on startup (${resolvedCompactAvatarBytes.size} bytes) for immediate BLE/GATT avatar sync."
            )
        }
        // Visibility toggle was removed from My Profile UI; keep users discoverable whenever setup is complete.
        val savedVisible = usernameAlreadySet
        if (usernameAlreadySet && !prefs.getBoolean("is_visible", true)) {
            prefs.edit().putBoolean("is_visible", true).apply()
        }

        val initialProfile = UserProfile(
            displayName = savedName,
            handle = savedHandle,
            gender = savedGender,
            age = savedAge,
            avatarBytes = savedAvatarBytes ?: resolvedCompactAvatarBytes,
            compactTransferAvatarBytes = resolvedCompactAvatarBytes,
            croppedResolutionLabel = savedResolutionLabel,
            fullResAvatarFilePath = savedFullResAvatarPath,
            fullResAvatarSha256 = savedFullResAvatarSha256,
            isVisibleToNearby = savedVisible
        )

        val savedBlocked = prefs.getStringSet(KEY_BLOCKED_PEER_IDS, emptySet())
            ?.filter { PeerAliasRegistry.isStablePeerIdentifier(it) }
            ?.toSet()
            .orEmpty()
        val savedBlockedBy = prefs.getStringSet(KEY_BLOCKED_BY_PEER_IDS, emptySet())
            ?.filter { PeerAliasRegistry.isStablePeerIdentifier(it) }
            ?.toSet()
            .orEmpty()
        val savedMuted = prefs.getStringSet(KEY_MUTED_PEER_IDS, emptySet())?.toSet().orEmpty()
        acceptedPeerIds = prefs.getStringSet(KEY_ACCEPTED_PEER_IDS, emptySet())?.toSet().orEmpty()

        var transportRef: BleProximityTransport? = null
        bleDiscoveryManager = BleDiscoveryManager(
            context = appContext,
            bleStateController = bleStateController,
            onRequestAvatarFetch = { device, mapKey, onLoaded ->
                LayoverFileLogger.log("onRequestAvatarFetch invoked: mapKey=$mapKey, transportReady=${transportRef != null}")
                transportRef?.requestAvatarFetch(device, mapKey, onLoaded)
            },
            isChatSessionActiveOrConnecting = { device, mapKey ->
                gattSessionManager.isSessionActiveOrConnectingFor(device.address, mapKey)
            }
        )
        bleTransport = BleProximityTransport(
            context = appContext,
            discoveryManager = bleDiscoveryManager,
            bleStateController = bleStateController,
            gattSessionManager = gattSessionManager,
            currentUserProfile = initialProfile
        ).also {
            transportRef = it
            it.updateSafetySettings(blocked = savedBlocked, muted = savedMuted)
        }

        _hasSetUsername = MutableStateFlow(usernameAlreadySet)
        hasSetUsername = _hasSetUsername.asStateFlow()

        val savedChatHistory = deserializeChatHistory(prefs.getString(KEY_CHAT_HISTORY, null))
        val rawCustomBgPath = prefs.getString(KEY_CUSTOM_BACKGROUND_PATH, null)
        val rawCustomBgUpdatedAt = prefs.getLong(KEY_CUSTOM_BACKGROUND_UPDATED_AT, 0L)
        val (hydratedCustomBgPath, hydratedCustomBgVersion) = resolveHydratedCustomBackground(
            storedPath = rawCustomBgPath,
            storedVersion = rawCustomBgUpdatedAt
        )
        if (rawCustomBgPath != null && hydratedCustomBgPath == null) {
            prefs.edit()
                .remove(KEY_CUSTOM_BACKGROUND_PATH)
                .remove(KEY_CUSTOM_BACKGROUND_UPDATED_AT)
                .apply()
        }

        val initialLastBackupAt = prefs.getLong(LayoverBackupManager.KEY_LAST_BACKUP_AT, 0L).takeIf { it > 0L }

        _uiState = MutableStateFlow(
            LayoverUiState(
                userProfile = initialProfile,
                nearbyPeers = emptyList(),
                chatMessages = savedChatHistory,
                blockedPeerIds = savedBlocked,
                blockedByPeerIds = savedBlockedBy,
                mutedPeerIds = savedMuted,
                isScanning = true,
                customBackgroundPath = hydratedCustomBgPath,
                customBackgroundVersion = hydratedCustomBgVersion,
                lastBackupAtMillis = initialLastBackupAt,
                transport = bleTransport,
                diagnostics = bleTransport.diagnosticsTracker.diagnosticsState.value
            )
        )
        uiState = _uiState.asStateFlow()

        backupManager = LayoverBackupManager(
            appContext = appContext,
            prefs = prefs,
            database = database,
            apiClient = apiClient,
            onlineIdentityManager = onlineIdentityManager,
            onLastBackupAtUpdated = { updatedAt ->
                _uiState.update { it.copy(lastBackupAtMillis = updatedAt) }
            }
        )

        wifiPhotoTransferManager = WifiPhotoTransferManager(
            context = appContext,
            localPeerIdProvider = { _uiState.value.userProfile.handle.ifBlank { savedDeviceId } },
            sendBleFrame = { targetPeerId, rawWireFrame ->
                bleTransport.sendPhotoWireFrame(targetPeerId, rawWireFrame)
            },
            sendBleFrameWithRoute = { targetPeerId, rawWireFrame, routePreference ->
                bleTransport.sendPhotoWireFrame(targetPeerId, rawWireFrame, routePreference)
            },
            ensureEncryptedChannelReady = { peerId ->
                bleTransport.ensureEncryptedChannelReady(peerId)
            },
            refreshPeerChannelForRetry = { peerId ->
                bleTransport.refreshPeerGattChannelForRetry(peerId)
            },
            encryptBytesForPeer = { peerId, plaintextBytes ->
                bleTransport.encryptKeyBytesForPeer(peerId, plaintextBytes)
            },
            decryptBytesFromPeer = { peerId, payload ->
                bleTransport.decryptKeyBytesFromPeer(peerId, payload)
            },
            onOutgoingPhotoCreated = { peerId, message ->
                appendPhotoMessageToState(peerId, message, isIncoming = false)
            },
            onIncomingPhotoPreview = { peerId, message ->
                appendPhotoMessageToState(peerId, message, isIncoming = true)
            },
            onPhotoStateUpdated = { transferId, state, progress, localFilePath, statusDetail ->
                updatePhotoAttachmentState(transferId, state, progress, localFilePath, statusDetail)
            },
            onPhotoValidationError = { peerId, errorMessage ->
                setPhotoErrorForPeer(peerId, errorMessage)
            },
            onClearPhotoError = { peerId ->
                clearPhotoErrorForPeer(peerId)
            },
            peerDpCacheStore = peerDpCacheStore,
            ownFullResAvatarProvider = {
                val currentProfile = _uiState.value.userProfile
                peerDpCacheStore.loadOwnFullResAvatar(
                    fullResFilePath = currentProfile.fullResAvatarFilePath,
                    fallbackAvatarBytes = currentProfile.avatarBytes,
                    fallbackCompactBytes = currentProfile.compactTransferAvatarBytes
                )
            },
            onPeerDpStateUpdated = { peerId, avatarDigest, dpState ->
                updatePeerDpDownloadState(peerId, avatarDigest, dpState)
            },
            onHotspotTransferEnded = { peerId ->
                bleTransport.onPostHotspotCleanup(peerId)
            }
        )

        bleTransport.onSendPhotoRequested = { peerId, uriString ->
            sendPhotoOnlineFirstOrHotspotFallback(peerId, uriString)
        }
        bleTransport.onDownloadPhotoRequested = { peerId, transferId ->
            wifiPhotoTransferManager.requestDownload(peerId, transferId)
        }
        bleTransport.onDownloadPeerDpRequested = { peerId, avatarDigest ->
            requestPeerFullResDpOnlineFirst(peerId, avatarDigest)
        }
        bleTransport.onCancelPhotoRequested = { transferId ->
            wifiPhotoTransferManager.cancelTransfer(transferId)
        }
        bleTransport.onDeleteMessageForMeRequested = { peerId, msgId ->
            deleteMessage(peerId = peerId, msgId = msgId, deleteForEveryone = false)
        }
        bleTransport.onDeleteMessageForEveryoneRequested = { peerId, msgId ->
            deleteMessage(peerId = peerId, msgId = msgId, deleteForEveryone = true)
        }
        bleTransport.onIncomingPhotoWireFrame = { senderPeerId, frame ->
            when (frame) {
                is WireFrame.PhotoPreview -> wifiPhotoTransferManager.handleIncomingPhotoPreview(senderPeerId, frame)
                is WireFrame.PhotoDownloadRequest -> wifiPhotoTransferManager.handleIncomingPhotoDownloadRequest(senderPeerId, frame)
                is WireFrame.WifiApReady -> wifiPhotoTransferManager.handleIncomingWifiApReady(senderPeerId, frame)
                is WireFrame.WifiApFallback -> wifiPhotoTransferManager.handleIncomingWifiApFallback(senderPeerId, frame)
                is WireFrame.PhotoTransferDone -> wifiPhotoTransferManager.handleIncomingPhotoTransferDone(senderPeerId, frame)
                else -> Unit
            }
        }

        LayoverFileLogger.log(
            "LayoverAppRuntime initialized: deviceId=$savedDeviceId, handle=$savedHandle, " +
                "usernameSet=$usernameAlreadySet, visible=$savedVisible, " +
                "blocked=${savedBlocked.size}, muted=${savedMuted.size}, accepted=${acceptedPeerIds.size}"
        )

        bleTransport.isPeerAcceptedProvider = { aliases ->
            isPeerInAcceptedSet(*aliases.toTypedArray())
        }
        bleTransport.onBleChatDeliveryFallbackNeeded = { peerId, msgId, text ->
            triggerOnlineChatFallbackAfterBleMiss(peerId = peerId, msgId = msgId, text = text)
        }
        bleTransport.onBleSessionReadyForPeer = { peerId ->
            if (!peerId.isNullOrBlank()) {
                outboxInFlightTracker.clearProactiveConnectCooldown(canonicalOutboxPeerKey(peerId))
                if (_isAppInForeground.value) {
                    sendPresenceUpdateToPeer(peerId = peerId, isOnline = true)
                }
            }
            refreshAllPeerPresence()
            scheduleOutboxFlush(reason = "ble_session_ready_${peerId ?: "any"}", immediate = true)
        }
        bleTransport.onClientConnectFailedForOutbox = { peerId, failedMac, status ->
            val keySeed = peerId?.takeIf { it.isNotBlank() } ?: failedMac.orEmpty()
            if (keySeed.isNotBlank()) {
                val peerKey = canonicalOutboxPeerKey(keySeed)
                val failures = outboxInFlightTracker.recordProactiveConnectFailure(
                    canonicalPeerKey = peerKey,
                    failedMac = failedMac,
                    nowMillis = System.currentTimeMillis()
                )
                val nextCooldownMs = HybridMessagingPolicy.computeProactiveBleConnectCooldownMs(failures)
                LayoverFileLogger.log(
                    "Outbox proactive GATT connect failure recorded: peerKey=$peerKey, mac=$failedMac, " +
                        "status=$status, consecutiveFailures=$failures, nextCooldownMs=$nextCooldownMs"
                )
            }
        }
        bleDiscoveryManager.onPeerScanActivity = { scannedPeerId, macAddress, displayName ->
            handlePeerBleScanActivityForOutbox(
                scannedPeerId = scannedPeerId,
                macAddress = macAddress,
                displayName = displayName
            )
        }

        registerBluetoothReceiver()
        wireTransportCollectors()
        hydrateHistoryAndKnownPeersFromRoom()
        // Phase 2 online WebRTC E2EE voice calling: restore/generate persisted online_key & register
        onlineVoiceCallController.syncUsernameAndConnect(if (usernameAlreadySet) savedName else "")
        scheduleOutboxFlush(reason = "runtime_startup", immediate = true)
        _isRuntimeReady.value = true
    }

    private fun registerBluetoothReceiver() {
        runCatching {
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            ContextCompat.registerReceiver(
                appContext,
                bluetoothStateReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
        }.onFailure { err ->
            LayoverFileLogger.logError("Failed to register Bluetooth state receiver", err)
        }
    }

    private fun UserProfile.effectiveCompactAvatarBytes(): ByteArray? =
        compactTransferAvatarBytes ?: avatarBytes

    fun isBluetoothEnabled(): Boolean {
        return bluetoothManager?.adapter?.isEnabled == true
    }

    fun isSetupComplete(): Boolean {
        return _hasSetUsername.value && _uiState.value.userProfile.displayName.isNotBlank()
    }

    fun hasValidOnlineSession(): Boolean {
        return onlineIdentityManager.hasCachedSession() ||
            !_uiState.value.userProfile.onlineKey.isNullOrBlank() ||
            isSetupComplete()
    }

    fun isBleDiscoveryEligible(): Boolean {
        return isSetupComplete() &&
            isBluetoothEnabled() &&
            BlePermissionHelper.hasAllRequiredPermissions(appContext) &&
            _uiState.value.isScanning
    }

    fun isBackgroundListeningEligible(): Boolean {
        return evaluateBackgroundListeningEligibility(
            isSetupComplete = isSetupComplete(),
            hasValidOnlineSession = hasValidOnlineSession(),
            isBleDiscoveryEligible = isBleDiscoveryEligible()
        )
    }

    fun ensureOnlineSignalingConnected() {
        if (!isSetupComplete()) return
        if (!hasValidOnlineSession()) return
        onlineVoiceCallController.reconnectNow()
    }

    fun setAppInForeground(inForeground: Boolean) {
        val wasForeground = _isAppInForeground.value
        _isAppInForeground.value = inForeground
        onlineVoiceCallController.onAppForegroundStateChanged(inForeground)
        if (!inForeground) {
            // Clear foreground activeChatPeerId so background notifications fire, while preserving
            // openChatRoutePeerId so returning to the same ChatScreen restores activeChat immediately.
            _activeChatPeerId.value = null
            stopPresenceHeartbeatJob()
            if (wasForeground || peersNotifiedOnline.isNotEmpty()) {
                broadcastForegroundPresenceOffline()
            }
            if ((wasForeground || hasPendingBackupChanges) && isSetupComplete() && backupManager.hasBackupKey()) {
                triggerBestEffortBackgroundBackup(reason = "app_backgrounded")
            }
        } else {
            val restoredPeer = openChatRoutePeerId
            _activeChatPeerId.value = restoredPeer
            if (restoredPeer != null) {
                onActiveChatViewed(restoredPeer)
            }
            if (!wasForeground || presenceHeartbeatJob?.isActive != true) {
                broadcastForegroundPresenceOnline()
                startPresenceHeartbeatJob()
            }
        }
        LayoverFileLogger.log(
            "LayoverAppRuntime foreground state changed: inForeground=$inForeground, " +
                "activeChat=${_activeChatPeerId.value}, openChatRoute=$openChatRoutePeerId"
        )
    }

    fun setActiveChatPeerId(peerId: String?) {
        val clean = peerId?.trim()?.takeIf { it.isNotEmpty() }
        openChatRoutePeerId = clean
        _activeChatPeerId.value = if (_isAppInForeground.value) clean else null
        if (clean != null) {
            LayoverNotificationManager.cancelMessageNotification(appContext, clean)
            val matchedPeers = findAllMatchingPeers(_uiState.value.nearbyPeers, clean)
            val unreadKeys = buildList {
                add(clean)
                matchedPeers.forEach { p ->
                    if (p.id.isNotBlank()) add(p.id)
                    if (p.handle.isNotBlank()) add(p.handle)
                    if (p.displayName.isNotBlank()) add(p.displayName)
                }
            }
            val updatedUnread = unreadTracker.markChatRead(unreadKeys)
            _uiState.update { it.copy(unreadCountsByPeerId = updatedUnread) }
            clearMissedCallsForPeer(clean)
            ensureChatMessagesLoadedFromRoomIfEmpty(clean, matchedPeers)
            if (_isAppInForeground.value) {
                sendPendingSeenAcksForChat(clean)
                sendPresenceUpdateToPeer(peerId = clean, isOnline = true)
            }
        }
    }

    private fun ensureChatMessagesLoadedFromRoomIfEmpty(
        peerId: String,
        matchedPeers: List<NearbyPeer>
    ) {
        val aliases = expandAllKnownAliasesForPeer(peerId, matchedPeers) + listOfNotNull(
            peerId.trim().takeIf { it.isNotEmpty() },
            resolvePeerOnlineKeyForPeer(peerId, matchedPeers),
            resolvePeerOnlineKeyForPeer(peerId, matchedPeers)?.let { "peer_online_${it.lowercase()}" }
        ) + matchedPeers.mapNotNull { it.displayName.trim().takeIf { s -> s.isNotEmpty() } }
        val normalizedAliases = aliases.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        val currentMap = _uiState.value.chatMessages
        val hasInMemoryMessages = currentMap.entries.any { (bucketKey, list) ->
            list.isNotEmpty() && bucketKey.trim().lowercase() in normalizedAliases
        }
        if (hasInMemoryMessages) return

        scope.launch(Dispatchers.IO) {
            runCatching {
                val roomPeers = knownPeerDao.getAllPeers()
                val roomMessages = chatMessageDao.getAllMessages()
                val matchingRoomMessages = roomMessages.filter { entity ->
                    entity.peerKey.trim().lowercase() in normalizedAliases ||
                        (!entity.isOutgoing && entity.senderId.trim().lowercase() in normalizedAliases)
                }
                if (matchingRoomMessages.isEmpty()) return@runCatching

                var recoveredCount = 0
                _uiState.update { current ->
                    val rehydrated = rehydrateRoomSnapshotIntoMemory(
                        currentChatMessages = current.chatMessages,
                        roomPeers = roomPeers,
                        roomMessages = matchingRoomMessages,
                        highestStatusByMsgId = highestDeliveryStatusByMsgId,
                        currentLocalDeviceId = localDeviceId
                    )
                    // Also mirror under the active route peerId so ChatScreen observes them immediately
                    val patched = rehydrated.mergedChatMessages.toMutableMap()
                    val combinedForRoute = LinkedHashMap<String, ChatMessage>()
                    for ((k, list) in patched) {
                        if (k.trim().lowercase() in normalizedAliases) {
                            list.forEach { combinedForRoute[it.id] = it }
                        }
                    }
                    if (combinedForRoute.isNotEmpty()) {
                        val sorted = combinedForRoute.values.sortedBy { it.timestampMillis }
                        recoveredCount = sorted.size
                        patched[peerId] = sorted
                        current.copy(chatMessages = patched)
                    } else if (rehydrated.messagesChanged) {
                        recoveredCount = rehydrated.messageCount
                        current.copy(chatMessages = rehydrated.mergedChatMessages)
                    } else {
                        current
                    }
                }
                if (recoveredCount > 0) {
                    LayoverFileLogger.log(
                        "Room: loaded $recoveredCount messages on chat open for peerId=$peerId"
                    )
                }
            }.onFailure { err ->
                LayoverFileLogger.logError("Room: failed lazy-loading chat messages for peerId=$peerId", err)
            }
        }
    }

    private fun onActiveChatViewed(peerId: String) {
        LayoverNotificationManager.cancelMessageNotification(appContext, peerId)
        val matchedPeers = findAllMatchingPeers(_uiState.value.nearbyPeers, peerId)
        val unreadKeys = buildList {
            add(peerId)
            matchedPeers.forEach { p ->
                if (p.id.isNotBlank()) add(p.id)
                if (p.handle.isNotBlank()) add(p.handle)
                if (p.displayName.isNotBlank()) add(p.displayName)
            }
        }
        val updatedUnread = unreadTracker.markChatRead(unreadKeys)
        _uiState.update { it.copy(unreadCountsByPeerId = updatedUnread) }
        clearMissedCallsForPeer(peerId)
        sendPendingSeenAcksForChat(peerId)
        sendPresenceUpdateToPeer(peerId = peerId, isOnline = true)
    }

    /**
     * Marks all unseen missed-call entries for [peerId] (and its resolved stable/online aliases)
     * as seen in both in-memory UI state and Room/SharedPreferences persistence, immediately
     * clearing the "Missed call" subtext on PeopleAroundScreen and dismissing peer notifications.
     */
    fun clearMissedCallsForPeer(peerId: String) {
        val clean = peerId.trim()
        if (clean.isEmpty()) return

        val stateSnapshot = _uiState.value
        val matchedPeers = findAllMatchingPeers(stateSnapshot.nearbyPeers, clean)
        val candidateOnlineKeys = LinkedHashSet<String>()
        fun collectOnlineKey(alias: String?) {
            if (alias.isNullOrBlank()) return
            peerOnlineKeyByAlias[alias.trim().lowercase()]?.let { candidateOnlineKeys.add(it.lowercase()) }
        }
        collectOnlineKey(clean)
        matchedPeers.forEach { peer ->
            peer.onlineKey?.trim()?.takeIf { it.isNotEmpty() }?.let { candidateOnlineKeys.add(it.lowercase()) }
            collectOnlineKey(peer.id)
            collectOnlineKey(peer.handle)
        }

        val targetAliases = LinkedHashSet<String>()
        fun addIfNotBlank(value: String?) {
            if (!value.isNullOrBlank()) targetAliases.add(value.trim())
        }
        addIfNotBlank(clean)
        PeerAliasRegistry.resolveStableIdentifiers(clean).forEach { addIfNotBlank(it) }
        matchedPeers.forEach { peer ->
            addIfNotBlank(peer.id)
            addIfNotBlank(peer.handle)
            PeerAliasRegistry.resolveStableIdentifiers(peer.id).forEach { addIfNotBlank(it) }
            if (peer.handle.isNotBlank()) {
                PeerAliasRegistry.resolveStableIdentifiers(peer.handle).forEach { addIfNotBlank(it) }
            }
        }
        candidateOnlineKeys.forEach { onlineKey ->
            addIfNotBlank("peer_online_$onlineKey")
            peerOnlineKeyByAlias.entries
                .filter { it.value.equals(onlineKey, ignoreCase = true) && PeerAliasRegistry.isStablePeerIdentifier(it.key) }
                .forEach { addIfNotBlank(it.key) }
        }

        targetAliases.forEach { alias ->
            LayoverNotificationManager.cancelMissedCallNotification(appContext, alias)
        }

        val seenAtMillis = System.currentTimeMillis()
        var markedIds: Set<String> = emptySet()
        _uiState.update { state ->
            val result = MissedCallPolicy.markMissedCallsSeenForPeer(
                chatMessages = state.chatMessages,
                peerAliases = targetAliases,
                seenAtMillis = seenAtMillis
            )
            if (result.modified) {
                markedIds = result.markedMessageIds
                persistChatHistory(result.updatedChatMessages)
                state.copy(chatMessages = result.updatedChatMessages)
            } else {
                state
            }
        }

        val normalizedKeys = targetAliases.map { it.lowercase() }.distinct()
        scope.launch(Dispatchers.IO) {
            runCatching {
                if (markedIds.isNotEmpty()) {
                    chatMessageDao.markMissedCallsSeenByIds(markedIds.toList(), seenAtMillis)
                }
                if (normalizedKeys.isNotEmpty()) {
                    chatMessageDao.markMissedCallsSeenForPeerKeys(normalizedKeys, seenAtMillis)
                }
            }.onFailure { err ->
                LayoverFileLogger.logError("Room: failed to mark missed calls seen for peerId=$clean", err)
            }
        }

        if (markedIds.isNotEmpty()) {
            LayoverFileLogger.log(
                "Cleared missed call indicator for peerId=$clean: markedIds=$markedIds, aliases=$targetAliases"
            )
        }
    }

    fun initiateOnlineVoiceCallForPeer(
        peerId: String,
        peerDisplayName: String,
        candidateAliases: Collection<String> = emptyList(),
        callMediaType: CallMediaType = CallMediaType.AUDIO
    ) {
        val state = _uiState.value
        val allCandidates = buildList {
            if (peerId.isNotBlank()) add(peerId)
            addAll(candidateAliases)
            if (peerDisplayName.isNotBlank()) add(peerDisplayName)
        }
        val matchedPeer = findMatchingPeer(state.nearbyPeers, peerId, peerDisplayName)
        val safeName = peerDisplayName.trim()
            .ifBlank { matchedPeer?.displayName?.trim().orEmpty() }
            .ifBlank { "Layover Peer" }

        val targetOnlineKey = matchedPeer?.onlineKey?.takeIf { OnlineIdentityRules.isValidOnlineKey(it) }
            ?: lookupPeerOnlineKey(
                allCandidates + listOfNotNull(
                    matchedPeer?.id,
                    matchedPeer?.handle,
                    matchedPeer?.displayName
                )
            )

        if (targetOnlineKey.isNullOrBlank()) {
            val callLabel = if (callMediaType.isVideo) "online video calls" else "online voice calls"
            onlineVoiceCallController.notifyPeerUnavailableForCall(
                peerDisplayName = safeName,
                message = "Connect nearby with $safeName once to enable $callLabel."
            )
            return
        }

        val resolvedAvatar = resolveAvatarForOnlineKey(
            onlineKey = targetOnlineKey,
            extraAliases = allCandidates + listOfNotNull(
                matchedPeer?.id,
                matchedPeer?.handle,
                matchedPeer?.displayName
            )
        )
        onlineVoiceCallController.startOutgoingCall(
            rawTargetOnlineKey = targetOnlineKey,
            targetDisplayName = safeName,
            callMediaType = callMediaType,
            targetAvatar = resolvedAvatar
        )
    }

    private fun handleLocalOnlineIdentityReady(identity: OnlineIdentity) {
        val currentProfile = _uiState.value.userProfile
        if (currentProfile.onlineKey == identity.onlineKey &&
            currentProfile.onlinePublicKey == identity.publicKeyBase64
        ) {
            return
        }
        val updatedProfile = currentProfile.copy(
            onlineKey = identity.onlineKey,
            onlinePublicKey = identity.publicKeyBase64
        )
        _uiState.update { it.copy(userProfile = updatedProfile) }
        // updateProfile syncs GATT avatar state and pushes PROFILE_SYNC if a GATT channel is ready.
        bleTransport.updateProfile(updatedProfile)
    }

    private fun recordPeerOnlineKey(
        aliases: Collection<String>,
        onlineKey: String,
        displayName: String?,
        onlinePublicKey: String? = null
    ) {
        val normalizedKey = onlineKey.trim().lowercase()
        if (!OnlineIdentityRules.isValidOnlineKey(normalizedKey)) return

        val canonicalPubKey = VoiceCallE2eeHandshake.decodeEcP256PublicKey(onlinePublicKey)?.first

        val expanded = LinkedHashSet<String>()
        aliases.forEach { raw ->
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty()) {
                expanded.add(trimmed.lowercase())
                PeerAliasRegistry.resolveAliases(trimmed).forEach { alias ->
                    val clean = alias.trim()
                    if (clean.isNotEmpty()) expanded.add(clean.lowercase())
                }
            }
        }
        val state = _uiState.value
        val matchedPeers = state.nearbyPeers.filter { peer ->
            expanded.any { a ->
                peer.id.equals(a, ignoreCase = true) ||
                    peer.handle.equals(a, ignoreCase = true) ||
                    (peer.displayName.isNotBlank() && peer.displayName.equals(a, ignoreCase = true))
            }
        }
        matchedPeers.forEach { peer ->
            if (peer.id.isNotBlank()) expanded.add(peer.id.lowercase())
            if (peer.handle.isNotBlank()) expanded.add(peer.handle.lowercase())
            if (peer.displayName.isNotBlank()) expanded.add(peer.displayName.lowercase())
        }

        expanded.forEach { key ->
            peerOnlineKeyByAlias[key] = normalizedKey
        }
        val cleanName = displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: matchedPeers.firstOrNull { it.displayName.isNotBlank() }?.displayName
        if (!cleanName.isNullOrBlank()) {
            peerDisplayNameByOnlineKey[normalizedKey] = cleanName
        }
        if (canonicalPubKey != null) {
            // Pin out-of-band BLE identity key only if not previously pinned to a different key.
            val existingPinned = peerPinnedPublicKeyByOnlineKey[normalizedKey]
            if (existingPinned == null) {
                peerPinnedPublicKeyByOnlineKey[normalizedKey] = canonicalPubKey
            } else if (!VoiceCallE2eeHandshake.publicKeysMatch(existingPinned, canonicalPubKey)) {
                LayoverFileLogger.logError(
                    "VoiceCall E2EE: ignoring conflicting BLE onlinePublicKey update for pinned peer"
                )
            }
        }
        persistPeerOnlineKeys()

        if (matchedPeers.isNotEmpty()) {
            val matchedIds = matchedPeers.map { it.id }.toSet()
            _uiState.update { current ->
                val updatedPeers = canonicalDeduplicatePeers(
                    current.nearbyPeers.map { peer ->
                        if (peer.id in matchedIds) {
                            peer.copy(
                                onlineKey = normalizedKey,
                                onlinePublicKey = peerPinnedPublicKeyByOnlineKey[normalizedKey]
                                    ?: canonicalPubKey
                                    ?: peer.onlinePublicKey
                            )
                        } else {
                            peer
                        }
                    }
                )
                updatedPeers
                    .filter { it.id in matchedIds || it.onlineKey.equals(normalizedKey, ignoreCase = true) }
                    .forEach { persistKnownPeerToRoom(it) }
                current.copy(nearbyPeers = updatedPeers)
            }
        }
        ensurePeerOnlineAvatarLoaded(normalizedKey)
    }

    fun resolvePeerOnlineKey(aliases: Collection<String>): String? = lookupPeerOnlineKey(aliases)

    private fun lookupPeerOnlineKey(aliases: Collection<String>): String? {
        for (raw in aliases) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            peerOnlineKeyByAlias[trimmed.lowercase()]?.let { return it }
            PeerAliasRegistry.resolveAliases(trimmed).forEach { alias ->
                peerOnlineKeyByAlias[alias.trim().lowercase()]?.let { return it }
            }
        }
        return null
    }

    private fun resolveDisplayNameForOnlineKey(onlineKey: String): String? {
        val normalized = onlineKey.trim().lowercase()
        if (normalized.isEmpty()) return null
        _uiState.value.nearbyPeers
            .firstOrNull { it.onlineKey.equals(normalized, ignoreCase = true) && it.displayName.isNotBlank() }
            ?.displayName
            ?.let { return it }
        return peerDisplayNameByOnlineKey[normalized]
    }

    private fun resolveAvatarForOnlineKey(
        onlineKey: String,
        extraAliases: Collection<String> = emptyList()
    ): com.intj.layover.calling.ResolvedPeerAvatar? {
        val normalized = onlineKey.trim().lowercase()
        val aliases = LinkedHashSet<String>()
        extraAliases.forEach { raw ->
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty()) aliases.add(trimmed)
        }
        if (normalized.isNotEmpty()) {
            peerOnlineKeyByAlias.entries.forEach { (aliasKey, mappedOnlineKey) ->
                if (mappedOnlineKey.equals(normalized, ignoreCase = true) && aliasKey.isNotBlank()) {
                    aliases.add(aliasKey)
                }
            }
            peerDisplayNameByOnlineKey[normalized]?.takeIf { it.isNotBlank() }?.let { aliases.add(it) }
        }

        val expandedBeforePeers = LinkedHashSet<String>(aliases)
        aliases.forEach { alias ->
            PeerAliasRegistry.resolveAliases(alias).forEach { resolved ->
                if (resolved.isNotBlank()) expandedBeforePeers.add(resolved)
            }
        }

        val state = _uiState.value
        val matchingPeers = state.nearbyPeers.filter { peer ->
            (normalized.isNotEmpty() && peer.onlineKey.equals(normalized, ignoreCase = true)) ||
                expandedBeforePeers.any { alias ->
                    peer.id.equals(alias, ignoreCase = true) ||
                        peer.handle.equals(alias, ignoreCase = true) ||
                        (peer.displayName.isNotBlank() && peer.displayName.equals(alias, ignoreCase = true))
                }
        }

        val allAliases = LinkedHashSet<String>(expandedBeforePeers)
        matchingPeers.forEach { peer ->
            if (peer.id.isNotBlank()) allAliases.add(peer.id)
            if (peer.handle.isNotBlank()) allAliases.add(peer.handle)
            if (peer.displayName.isNotBlank()) allAliases.add(peer.displayName)
            PeerAliasRegistry.resolveAliases(peer.id).forEach { if (it.isNotBlank()) allAliases.add(it) }
            PeerAliasRegistry.resolveAliases(peer.handle).forEach { if (it.isNotBlank()) allAliases.add(it) }
        }

        val avatarBytes = matchingPeers
            .firstNotNullOfOrNull { it.avatar.avatarBase64OrBytes?.takeIf { bytes -> bytes.isNotEmpty() } }
            ?: allAliases.firstNotNullOfOrNull { alias ->
                cachedPeerMetaByAlias[alias]?.avatarBytes?.takeIf { it.isNotEmpty() }
                    ?: cachedPeerMetaByAlias[alias.lowercase()]?.avatarBytes?.takeIf { it.isNotEmpty() }
                    ?: cachedPeerMetaByAlias.entries.firstOrNull { (k, _) ->
                        k.equals(alias, ignoreCase = true)
                    }?.value?.avatarBytes?.takeIf { it.isNotEmpty() }
            }

        val currentDigest = PeerDpCacheStore.computeAvatarDigest(avatarBytes)
        val directCroppedPath = matchingPeers.firstNotNullOfOrNull { peer ->
            peer.avatar.croppedFullResPath?.takeIf { path ->
                PeerDpCacheStore.isCroppedPeerDpPath(path) && java.io.File(path).exists()
            }
        }
        val cachedCroppedPath = directCroppedPath
            ?: currentDigest?.let { digest ->
                peerDpCacheStore.getCachedPeerDpFile(allAliases, digest)?.absolutePath
            }
            ?: peerDpCacheStore.getLatestCachedPeerDpFile(allAliases)?.absolutePath

        if (cachedCroppedPath == null && avatarBytes == null) return null
        return com.intj.layover.calling.ResolvedPeerAvatar(
            croppedFullResPath = cachedCroppedPath,
            avatarBytes = avatarBytes
        )
    }

    private fun resolvePinnedIdentityKeyForOnlineKey(onlineKey: String): String? {
        val normalized = onlineKey.trim().lowercase()
        if (normalized.isEmpty()) return null
        peerPinnedPublicKeyByOnlineKey[normalized]?.let { return it }
        return _uiState.value.nearbyPeers
            .firstOrNull { it.onlineKey.equals(normalized, ignoreCase = true) }
            ?.onlinePublicKey
    }

    private fun pinPeerIdentityPublicKey(onlineKey: String, identityPublicKeyBase64: String) {
        val normalized = onlineKey.trim().lowercase()
        if (!OnlineIdentityRules.isValidOnlineKey(normalized)) return
        val canonical = VoiceCallE2eeHandshake.decodeEcP256PublicKey(identityPublicKeyBase64)?.first ?: return
        val existing = peerPinnedPublicKeyByOnlineKey[normalized]
        if (existing != null) return
        peerPinnedPublicKeyByOnlineKey[normalized] = canonical
        persistPeerOnlineKeys()
        LayoverFileLogger.log("VoiceCall E2EE: pinned verified peer identity public key")
    }

    private fun loadPersistedPeerOnlineKeys() {
        val rawKeys = prefs.getString(KEY_PEER_ONLINE_KEYS, null)
        if (!rawKeys.isNullOrBlank()) {
            rawKeys.lineSequence().forEach { line ->
                val idx = line.indexOf('=')
                if (idx > 0 && idx < line.lastIndex) {
                    val alias = line.substring(0, idx).trim().lowercase()
                    val onlineKey = line.substring(idx + 1).trim().lowercase()
                    if (alias.isNotEmpty() && OnlineIdentityRules.isValidOnlineKey(onlineKey)) {
                        peerOnlineKeyByAlias[alias] = onlineKey
                    }
                }
            }
        }
        val rawNames = prefs.getString(KEY_PEER_ONLINE_NAMES, null)
        if (!rawNames.isNullOrBlank()) {
            rawNames.lineSequence().forEach { line ->
                val idx = line.indexOf('=')
                if (idx > 0 && idx < line.lastIndex) {
                    val onlineKey = line.substring(0, idx).trim().lowercase()
                    val name = line.substring(idx + 1).trim()
                    if (OnlineIdentityRules.isValidOnlineKey(onlineKey) && name.isNotEmpty()) {
                        peerDisplayNameByOnlineKey[onlineKey] = name
                    }
                }
            }
        }
        val rawPubKeys = prefs.getString(KEY_PEER_ONLINE_PUBLIC_KEYS, null)
        if (!rawPubKeys.isNullOrBlank()) {
            rawPubKeys.lineSequence().forEach { line ->
                val idx = line.indexOf('=')
                if (idx > 0 && idx < line.lastIndex) {
                    val onlineKey = line.substring(0, idx).trim().lowercase()
                    val pubKey = line.substring(idx + 1).trim()
                    val canonical = VoiceCallE2eeHandshake.decodeEcP256PublicKey(pubKey)?.first
                    if (OnlineIdentityRules.isValidOnlineKey(onlineKey) && canonical != null) {
                        peerPinnedPublicKeyByOnlineKey[onlineKey] = canonical
                    }
                }
            }
        }
    }

    private fun persistPeerOnlineKeys() {
        val serializedKeys = peerOnlineKeyByAlias.entries
            .joinToString("\n") { (alias, key) -> "$alias=$key" }
        val serializedNames = peerDisplayNameByOnlineKey.entries
            .joinToString("\n") { (key, name) -> "$key=${name.replace('\n', ' ')}" }
        val serializedPubKeys = peerPinnedPublicKeyByOnlineKey.entries
            .joinToString("\n") { (key, pub) -> "$key=${pub.replace("\n", "")}" }
        prefs.edit()
            .putString(KEY_PEER_ONLINE_KEYS, serializedKeys)
            .putString(KEY_PEER_ONLINE_NAMES, serializedNames)
            .putString(KEY_PEER_ONLINE_PUBLIC_KEYS, serializedPubKeys)
            .apply()
    }

    private fun expandAllKnownAliasesForPeer(
        peerId: String,
        matchedPeers: List<NearbyPeer> = findAllMatchingPeers(_uiState.value.nearbyPeers, peerId)
    ): Set<String> {
        val out = LinkedHashSet<String>()
        val candidateOnlineKeys = LinkedHashSet<String>()
        fun addDerivedInstanceIdIfDev(id: String) {
            if (id.startsWith("dev_", ignoreCase = true)) {
                val instanceHex = LayoverBlePayloadEncoder.getInstanceIdHex(id)
                if (instanceHex.isNotBlank()) {
                    out.add(instanceHex)
                    PeerAliasRegistry.resolveAliases(instanceHex).forEach { if (it.isNotBlank()) out.add(it) }
                }
            }
        }
        fun addSeed(raw: String?) {
            val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return
            out.add(clean)
            addDerivedInstanceIdIfDev(clean)
            PeerAliasRegistry.resolveStableIdentifiers(clean).forEach {
                out.add(it)
                addDerivedInstanceIdIfDev(it)
            }
            PeerAliasRegistry.resolveAliases(clean).forEach {
                if (it.isNotBlank()) {
                    out.add(it)
                    addDerivedInstanceIdIfDev(it)
                }
            }
            peerOnlineKeyByAlias[clean.lowercase()]?.let { candidateOnlineKeys.add(it.lowercase()) }
        }
        addSeed(peerId)
        matchedPeers.forEach { peer ->
            addSeed(peer.id)
            addSeed(peer.handle)
            peer.onlineKey?.trim()?.takeIf { it.isNotEmpty() }?.let { candidateOnlineKeys.add(it.lowercase()) }
        }
        candidateOnlineKeys.forEach { onlineKey ->
            out.add("peer_online_$onlineKey")
            peerOnlineKeyByAlias.entries
                .filter { it.value.equals(onlineKey, ignoreCase = true) && PeerAliasRegistry.isStablePeerIdentifier(it.key) }
                .forEach { alias ->
                    out.add(alias.key)
                    addDerivedInstanceIdIfDev(alias.key)
                    PeerAliasRegistry.resolveStableIdentifiers(alias.key).forEach {
                        out.add(it)
                        addDerivedInstanceIdIfDev(it)
                    }
                }
        }
        return out
    }

    private fun isPeerCurrentlyViewedInChat(peerId: String, matchedPeer: NearbyPeer?): Boolean {
        val activeChat = _activeChatPeerId.value ?: return false
        val activeAliases = expandAllKnownAliasesForPeer(activeChat)
        val matchedPeers = findAllMatchingPeers(_uiState.value.nearbyPeers, peerId)
        val incomingAliases = expandAllKnownAliasesForPeer(peerId, matchedPeers)
        return isPeerViewedInActiveChat(
            isAppInForeground = _isAppInForeground.value,
            activeChatPeerId = activeChat,
            incomingPeerCandidates = listOfNotNull(peerId, matchedPeer?.id, matchedPeer?.handle),
            activeChatExtraAliases = activeAliases,
            incomingExtraAliases = incomingAliases
        )
    }

    /**
     * Plays the crisp outgoing sent chime when sending a chat message from an active foreground
     * `ChatScreen`, respecting ringer mode and active voice/video call state.
     */
    fun playOutgoingChatChime(peerId: String) {
        val currentState = _uiState.value
        val matchedPeer = findMatchingPeer(currentState.nearbyPeers, peerId)
        val stableIds = PeerAliasRegistry.resolveStableIdentifiers(
            listOfNotNull(peerId, matchedPeer?.id, matchedPeer?.handle)
        )
        val isBlocked = PeerAliasRegistry.matchesBlocklist(stableIds, currentState.blockedPeerIds) ||
            PeerAliasRegistry.matchesBlocklist(stableIds, currentState.blockedByPeerIds)
        val isCallActive = onlineVoiceCallController.uiState.value.callPhase != VoiceCallPhase.IDLE
        val viewingTarget = isPeerCurrentlyViewedInChat(peerId, matchedPeer)
        if (ChatSoundPolicy.shouldPlaySentChime(
                isAppInForeground = _isAppInForeground.value,
                isViewingTargetChat = viewingTarget,
                isBlockedOrBlockedByPeer = isBlocked,
                ringerMode = chatSoundPlayer.currentRingerMode(),
                isCallActive = isCallActive,
                audioMode = chatSoundPlayer.currentAudioMode()
            )
        ) {
            chatSoundPlayer.playSent(isCallActive = isCallActive)
        }
    }

    private fun playIncomingChatChimeIfActive(
        peerId: String,
        matchedPeer: NearbyPeer?,
        isOutgoing: Boolean,
        isMissedCall: Boolean,
        isDuplicate: Boolean
    ) {
        val isCallActive = onlineVoiceCallController.uiState.value.callPhase != VoiceCallPhase.IDLE
        val viewingSender = isPeerCurrentlyViewedInChat(peerId, matchedPeer)
        if (ChatSoundPolicy.shouldPlayReceivedChime(
                isAppInForeground = _isAppInForeground.value,
                isViewingSenderChat = viewingSender,
                isOutgoingMessage = isOutgoing,
                isMissedCallEntry = isMissedCall,
                isDuplicateMessage = isDuplicate,
                isBlockedOrBlockedByPeer = false,
                ringerMode = chatSoundPlayer.currentRingerMode(),
                isCallActive = isCallActive,
                audioMode = chatSoundPlayer.currentAudioMode()
            )
        ) {
            chatSoundPlayer.playReceived(isCallActive = isCallActive)
        }
    }

    fun releaseChatSoundPlayer() {
        chatSoundPlayer.release()
    }

    private fun recordSentSeenAckMsgIds(msgIds: Collection<String>) {
        if (msgIds.isEmpty()) return
        synchronized(sentSeenAckMsgIds) {
            sentSeenAckMsgIds.addAll(msgIds)
            while (sentSeenAckMsgIds.size > 1_000) {
                val oldest = sentSeenAckMsgIds.firstOrNull() ?: break
                sentSeenAckMsgIds.remove(oldest)
            }
        }
    }

    private fun isPeerMuted(
        peerId: String,
        matchedPeers: List<NearbyPeer> = findAllMatchingPeers(_uiState.value.nearbyPeers, peerId),
        extraAliases: Collection<String?> = emptyList()
    ): Boolean {
        val state = _uiState.value
        if (state.mutedPeerIds.isEmpty()) return false
        val candidates = LinkedHashSet<String>()
        expandAllKnownAliasesForPeer(peerId, matchedPeers).forEach { candidates.add(it) }
        matchedPeers.forEach { p ->
            if (p.displayName.isNotBlank()) candidates.add(p.displayName)
            p.onlineKey?.takeIf { it.isNotBlank() }?.let { candidates.add(it) }
        }
        extraAliases.forEach { raw ->
            raw?.trim()?.takeIf { it.isNotEmpty() }?.let { candidates.add(it) }
        }
        return isPeerMutedByAliases(candidates, state.mutedPeerIds)
    }

    private fun isPeerBlockedOrBlockedBy(
        peerId: String,
        matchedPeers: List<NearbyPeer> = findAllMatchingPeers(_uiState.value.nearbyPeers, peerId),
        extraAliases: Collection<String?> = emptyList()
    ): Boolean {
        val state = _uiState.value
        val expanded = LinkedHashSet<String>().apply {
            addAll(expandAllKnownAliasesForPeer(peerId, matchedPeers))
            extraAliases.forEach { raw -> raw?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) } }
        }
        val stableIds = PeerAliasRegistry.resolveStableIdentifiers(expanded)
        return PeerAliasRegistry.matchesBlocklist(stableIds, state.blockedPeerIds) ||
            PeerAliasRegistry.matchesBlocklist(stableIds, state.blockedByPeerIds)
    }

    private fun resolvePeerOnlineKeyForPeer(
        peerId: String,
        matchedPeers: List<NearbyPeer> = findAllMatchingPeers(_uiState.value.nearbyPeers, peerId)
    ): String? {
        matchedPeers.firstNotNullOfOrNull { p ->
            p.onlineKey?.trim()?.lowercase()?.takeIf { OnlineIdentityRules.isValidOnlineKey(it) }
        }?.let { return it }
        val expanded = expandAllKnownAliasesForPeer(peerId, matchedPeers)
        lookupPeerOnlineKey(expanded)?.let { return it }
        val clean = peerId.trim().lowercase()
        if (clean.startsWith("peer_online_")) {
            val extracted = clean.removePrefix("peer_online_")
            if (OnlineIdentityRules.isValidOnlineKey(extracted)) return extracted
        }
        return null
    }

    private fun sendPendingSeenAcksForChat(peerId: String) {
        val state = _uiState.value
        val matchedPeers = findAllMatchingPeers(state.nearbyPeers, peerId)
        val matchedPeer = matchedPeers.firstOrNull()
        val expandedAliases = expandAllKnownAliasesForPeer(peerId, matchedPeers)
        val isBlocked = isPeerBlockedOrBlockedBy(peerId, matchedPeers)
        val muted = isPeerMuted(peerId, matchedPeers)
        if (HybridMessagingPolicy.shouldSuppressSeenAck(isPeerBlocked = isBlocked, isPeerMuted = muted)) {
            if (muted) {
                LayoverFileLogger.log("Suppressed MESSAGE_SEEN batch for muted peerId=$peerId")
            }
            return
        }
        val chatAliases = LinkedHashSet<String>().apply {
            addAll(expandedAliases)
            matchedPeers.forEach { p ->
                p.displayName.takeIf { it.isNotBlank() }?.let { add(it) }
            }
        }
        val sentSnapshot = synchronized(sentSeenAckMsgIds) { sentSeenAckMsgIds.toSet() }
        val unseenIncomingIds = collectUnseenIncomingMessageIds(
            chatMessages = state.chatMessages,
            peerAliases = chatAliases,
            alreadySentSeenAckIds = sentSnapshot
        )
        if (unseenIncomingIds.isEmpty()) return

        val targetPeerId = matchedPeer?.id?.takeIf { it.isNotBlank() } ?: peerId
        val peerOnlineKey = resolvePeerOnlineKeyForPeer(targetPeerId, matchedPeers)
        for (batch in unseenIncomingIds.chunked(25)) {
            sendSeenAckHybrid(
                peerId = targetPeerId,
                msgIds = batch,
                preferredOnlineKey = peerOnlineKey
            )
        }
    }

    /**
     * Hybrid outbound chat message dispatcher:
     * 1. Persists the outgoing message to the durable Room outbox cache so it survives offline periods.
     * 2. Uses BLE/GATT first whenever a live peer-matched GATT + E2EE session is ready.
     * 3. Automatically falls back to E2EE Online delivery via `SignalingWS` when out of BLE range
     *    or when BLE delivery times out/fails.
     */
    fun sendChatMessage(
        peerId: String,
        text: String,
        msgId: String,
        replyToText: String? = null
    ) {
        val cleanPeerId = peerId.trim()
        val resolvedMsgId = msgId.trim().ifEmpty { "msg_${System.currentTimeMillis()}" }
        if (cleanPeerId.isEmpty() || text.isBlank()) return

        val matchedPeers = findAllMatchingPeers(_uiState.value.nearbyPeers, cleanPeerId)
        val matchedPeer = matchedPeers.firstOrNull()
        if (isPeerBlockedOrBlockedBy(cleanPeerId, matchedPeers)) {
            LayoverFileLogger.log("Hybrid sendChatMessage blocked for peerId=$cleanPeerId")
            return
        }

        val routePeerId = matchedPeer?.id?.takeIf { it.isNotBlank() } ?: cleanPeerId
        val peerOnlineKey = resolvePeerOnlineKeyForPeer(routePeerId, matchedPeers)
        val now = System.currentTimeMillis()

        val outboxEntry = PendingOutboxEntity(
            msgId = resolvedMsgId,
            peerId = routePeerId,
            peerOnlineKey = peerOnlineKey,
            payloadType = OutboxPayloadType.CHAT_ENCRYPTED.name,
            text = text,
            replyToText = replyToText,
            createdAtMillis = now,
            attemptCount = 0,
            lastAttemptAtMillis = 0L,
            nextRetryAtMillis = now
        )

        val bleReady = bleTransport.isBleReadyForPeerChat(routePeerId)
        val signalingReady = onlineVoiceCallController.isSignalingRegistered()
        val route = HybridMessagingPolicy.selectInitialOutboundRoute(
            isBleLiveReadyForPeer = bleReady,
            hasPeerOnlineKey = !peerOnlineKey.isNullOrBlank(),
            isSignalingRegistered = signalingReady
        )

        LayoverFileLogger.log(
            "Hybrid sendChatMessage: msgId=$resolvedMsgId, peerId=$routePeerId, route=$route, " +
                "bleReady=$bleReady, hasOnlineKey=${!peerOnlineKey.isNullOrBlank()}, signalingReady=$signalingReady"
        )

        scope.launch(Dispatchers.IO) {
            runCatching { pendingOutboxDao.upsert(outboxEntry) }
                .onFailure { LayoverFileLogger.logError("Outbox: failed to persist $resolvedMsgId", it) }
            registerPendingOutboxAliases(routePeerId, peerOnlineKey, matchedPeers)
            scheduleDebouncedBackup(reason = "send_chat_message")

            when (route) {
                OutboundMessageRoute.BLE_PRIMARY -> {
                    if (outboxInFlightTracker.tryMarkInFlight(resolvedMsgId, now)) {
                        bleTransport.sendMessage(routePeerId, text, resolvedMsgId)
                    }
                    scheduleOutboxFlush(reason = "ble_primary_safety_net", immediate = false)
                }

                OutboundMessageRoute.ONLINE_FALLBACK -> {
                    val sentOnline = if (outboxInFlightTracker.tryMarkInFlight(resolvedMsgId, now)) {
                        tryDeliverOutboxItemOnline(outboxEntry).also { sent ->
                            if (!sent) outboxInFlightTracker.clearInFlight(resolvedMsgId)
                        }
                    } else {
                        false
                    }
                    if (!sentOnline) {
                        onlineVoiceCallController.reconnectNow()
                    }
                    scheduleOutboxFlush(reason = "online_fallback_queued", immediate = false)
                }

                OutboundMessageRoute.QUEUE_OUTBOX -> {
                    onlineVoiceCallController.reconnectNow()
                    if (isBluetoothEnabled()) {
                        val expandedAliases = expandAllKnownAliasesForPeer(routePeerId, matchedPeers)
                        val peerKey = canonicalOutboxPeerKey(routePeerId, matchedPeers)
                        val hasMac = bleTransport.getLatestDiscoveredMacForPeer(routePeerId, expandedAliases) != null
                        if (HybridMessagingPolicy.shouldInitiateProactiveBleConnectForOutbox(
                                hasPendingOutboxForPeer = true,
                                isBleReadyForPeer = false,
                                isClientConnecting = bleTransport.isClientConnecting(),
                                isBluetoothEnabled = true,
                                hasDiscoveredMacOrAlias = hasMac,
                                nowMillis = now,
                                lastConnectAttemptMillis = outboxInFlightTracker.lastProactiveConnectMillis(peerKey),
                                consecutiveConnectFailures = outboxInFlightTracker.consecutiveProactiveConnectFailures(peerKey)
                            )
                        ) {
                            outboxInFlightTracker.recordProactiveConnectAttempt(peerKey, now)
                            if (bleTransport.initiateProactiveOutboxGattConnect(routePeerId, expandedAliases)) {
                                launchProactiveOutboxHandshakeAndFlush(
                                    routePeerId = routePeerId,
                                    peerKey = peerKey,
                                    reason = "queue_outbox_connected"
                                )
                            }
                        }
                    }
                    scheduleOutboxFlush(reason = "offline_outbox_queued", immediate = false)
                }
            }
        }
    }

    private fun triggerOnlineChatFallbackAfterBleMiss(peerId: String, msgId: String, text: String) {
        val cleanMsgId = msgId.trim()
        if (cleanMsgId.isEmpty()) return
        outboxInFlightTracker.clearInFlight(cleanMsgId)
        val existingRank = highestDeliveryStatusByMsgId[cleanMsgId]?.first?.let { deliveryStatusRank(it) } ?: -1
        if (existingRank >= deliveryStatusRank(MessageDeliveryStatus.DELIVERED)) return

        scope.launch(Dispatchers.IO) {
            val matchedPeers = findAllMatchingPeers(_uiState.value.nearbyPeers, peerId)
            if (isPeerBlockedOrBlockedBy(peerId, matchedPeers)) return@launch
            val routePeerId = matchedPeers.firstOrNull()?.id?.takeIf { it.isNotBlank() } ?: peerId
            val peerOnlineKey = resolvePeerOnlineKeyForPeer(routePeerId, matchedPeers)
            val existing = pendingOutboxDao.getAllPending().firstOrNull { it.msgId == cleanMsgId }
            val entry = existing?.copy(
                peerOnlineKey = existing.peerOnlineKey ?: peerOnlineKey
            ) ?: PendingOutboxEntity(
                msgId = cleanMsgId,
                peerId = routePeerId,
                peerOnlineKey = peerOnlineKey,
                payloadType = OutboxPayloadType.CHAT_ENCRYPTED.name,
                text = text,
                replyToText = null,
                createdAtMillis = System.currentTimeMillis(),
                attemptCount = 0,
                lastAttemptAtMillis = 0L,
                nextRetryAtMillis = System.currentTimeMillis()
            )
            runCatching { pendingOutboxDao.upsert(entry) }
            registerPendingOutboxAliases(routePeerId, entry.peerOnlineKey, matchedPeers)
            LayoverFileLogger.log(
                "Hybrid fallback: BLE unacknowledged for msgId=$cleanMsgId (peerId=$routePeerId); " +
                    "attempting Online SignalingWS delivery (hasOnlineKey=${!entry.peerOnlineKey.isNullOrBlank()}, " +
                    "signalingReady=${onlineVoiceCallController.isSignalingRegistered()})"
            )
            if (!entry.peerOnlineKey.isNullOrBlank() && onlineVoiceCallController.isSignalingRegistered()) {
                val now = System.currentTimeMillis()
                if (outboxInFlightTracker.tryMarkInFlight(cleanMsgId, now)) {
                    val sent = tryDeliverOutboxItemOnline(entry)
                    if (!sent) {
                        outboxInFlightTracker.clearInFlight(cleanMsgId)
                    }
                }
            } else {
                onlineVoiceCallController.reconnectNow()
            }
            scheduleOutboxFlush(reason = "ble_fallback_trigger", immediate = false)
        }
    }

    private fun sendDeliveredAckHybrid(
        peerId: String,
        msgIds: List<String>,
        preferredOnlineKey: String? = null
    ) {
        val cleanIds = msgIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (peerId.isBlank() || cleanIds.isEmpty()) return
        val matchedPeers = findAllMatchingPeers(_uiState.value.nearbyPeers, peerId)
        if (HybridMessagingPolicy.shouldSuppressDeliveredAck(isPeerBlockedOrBlockedBy(peerId, matchedPeers))) {
            return
        }
        val routePeerId = matchedPeers.firstOrNull()?.id?.takeIf { it.isNotBlank() } ?: peerId
        val peerOnlineKey = preferredOnlineKey?.trim()?.lowercase()?.takeIf { OnlineIdentityRules.isValidOnlineKey(it) }
            ?: resolvePeerOnlineKeyForPeer(routePeerId, matchedPeers)

        val bleReady = bleTransport.isBleReadyForPeerChat(routePeerId)
        if (bleReady && bleTransport.sendMessageDeliveredAck(routePeerId, cleanIds)) {
            return
        }

        val ackKey = "ack_del_${routePeerId.lowercase()}_${cleanIds.sorted().joinToString(",").hashCode()}"
        val now = System.currentTimeMillis()
        val entry = PendingOutboxEntity(
            msgId = ackKey,
            peerId = routePeerId,
            peerOnlineKey = peerOnlineKey,
            payloadType = OutboxPayloadType.MESSAGE_DELIVERED.name,
            text = cleanIds.joinToString(","),
            createdAtMillis = now,
            nextRetryAtMillis = now
        )
        scope.launch(Dispatchers.IO) {
            val sentOnline = if (!peerOnlineKey.isNullOrBlank() && onlineVoiceCallController.isSignalingRegistered()) {
                tryDeliverOutboxItemOnline(entry)
            } else {
                false
            }
            if (!sentOnline) {
                runCatching { pendingOutboxDao.upsert(entry) }
                if (!bleReady && isBluetoothEnabled()) {
                    bleTransport.sendMessageDeliveredAck(routePeerId, cleanIds)
                }
                scheduleOutboxFlush(reason = "delivered_ack_queued", immediate = false)
            }
        }
    }

    private fun sendSeenAckHybrid(
        peerId: String,
        msgIds: List<String>,
        preferredOnlineKey: String? = null
    ): Boolean {
        val cleanIds = msgIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (peerId.isBlank() || cleanIds.isEmpty()) return false
        val matchedPeers = findAllMatchingPeers(_uiState.value.nearbyPeers, peerId)
        val isBlocked = isPeerBlockedOrBlockedBy(peerId, matchedPeers)
        val muted = isPeerMuted(peerId, matchedPeers)
        if (HybridMessagingPolicy.shouldSuppressSeenAck(isPeerBlocked = isBlocked, isPeerMuted = muted)) {
            if (muted) {
                LayoverFileLogger.log("Suppressed hybrid MESSAGE_SEEN ACK for muted peerId=$peerId, msgIds=$cleanIds")
            }
            return false
        }

        val routePeerId = matchedPeers.firstOrNull()?.id?.takeIf { it.isNotBlank() } ?: peerId
        val peerOnlineKey = preferredOnlineKey?.trim()?.lowercase()?.takeIf { OnlineIdentityRules.isValidOnlineKey(it) }
            ?: resolvePeerOnlineKeyForPeer(routePeerId, matchedPeers)

        val bleReady = bleTransport.isBleReadyForPeerChat(routePeerId)
        if (bleReady && bleTransport.sendMessageSeenAck(routePeerId, cleanIds)) {
            recordSentSeenAckMsgIds(cleanIds)
            return true
        }

        val ackKey = "ack_seen_${routePeerId.lowercase()}_${cleanIds.sorted().joinToString(",").hashCode()}"
        val now = System.currentTimeMillis()
        val entry = PendingOutboxEntity(
            msgId = ackKey,
            peerId = routePeerId,
            peerOnlineKey = peerOnlineKey,
            payloadType = OutboxPayloadType.MESSAGE_SEEN.name,
            text = cleanIds.joinToString(","),
            createdAtMillis = now,
            nextRetryAtMillis = now
        )
        scope.launch(Dispatchers.IO) {
            val sentOnline = if (!peerOnlineKey.isNullOrBlank() && onlineVoiceCallController.isSignalingRegistered()) {
                tryDeliverOutboxItemOnline(entry)
            } else {
                false
            }
            if (sentOnline) {
                recordSentSeenAckMsgIds(cleanIds)
            } else {
                runCatching { pendingOutboxDao.upsert(entry) }
                scheduleOutboxFlush(reason = "seen_ack_queued", immediate = false)
            }
        }
        return true
    }

    private suspend fun tryDeliverOutboxItemOnline(item: PendingOutboxEntity): Boolean {
        val matchedPeers = findAllMatchingPeers(_uiState.value.nearbyPeers, item.peerId)
        val isBlocked = isPeerBlockedOrBlockedBy(item.peerId, matchedPeers, listOf(item.peerOnlineKey))
        val isSeenAck = item.payloadType == OutboxPayloadType.MESSAGE_SEEN.name
        val isMuted = isSeenAck && isPeerMuted(item.peerId, matchedPeers, listOf(item.peerOnlineKey))
        if (isBlocked || isMuted) {
            runCatching { pendingOutboxDao.deleteByMsgId(item.msgId) }
            return false
        }

        val peerOnlineKey = item.peerOnlineKey?.trim()?.lowercase()
            ?.takeIf { OnlineIdentityRules.isValidOnlineKey(it) }
            ?: resolvePeerOnlineKeyForPeer(item.peerId, matchedPeers)
            ?: return false

        val localIdentity = onlineVoiceCallController.getLocalOnlineIdentity() ?: return false
        if (!onlineVoiceCallController.isSignalingRegistered()) return false

        val peerPubKey = resolvePinnedIdentityKeyForOnlineKey(peerOnlineKey)
        if (peerPubKey.isNullOrBlank()) {
            LayoverFileLogger.log(
                "Online chat: peer public key not pinned yet; sending ONLINE_KEY_EXCHANGE for msgId=${item.msgId}"
            )
            onlineVoiceCallController.sendOnlineChatEnvelope(
                toOnlineKey = peerOnlineKey,
                kind = OnlineChatEnvelopeKind.ONLINE_KEY_EXCHANGE,
                msgId = "kex_${System.currentTimeMillis()}",
                senderIdentityPublicKey = localIdentity.publicKeyBase64,
                requestReply = true
            )
            val now = System.currentTimeMillis()
            val nextAttempt = item.attemptCount + 1
            runCatching {
                pendingOutboxDao.upsert(
                    item.copy(
                        peerOnlineKey = peerOnlineKey,
                        attemptCount = nextAttempt,
                        lastAttemptAtMillis = now,
                        nextRetryAtMillis = now + HybridMessagingPolicy.computeNextRetryDelayMs(nextAttempt)
                    )
                )
            }
            return false
        }

        val kind = when (item.payloadType) {
            OutboxPayloadType.MESSAGE_DELIVERED.name -> OnlineChatEnvelopeKind.MESSAGE_DELIVERED
            OutboxPayloadType.MESSAGE_SEEN.name -> OnlineChatEnvelopeKind.MESSAGE_SEEN
            else -> OnlineChatEnvelopeKind.CHAT_ENCRYPTED
        }

        val plaintextJson = when (kind) {
            OnlineChatEnvelopeKind.CHAT_ENCRYPTED -> {
                val profile = _uiState.value.userProfile
                OnlineChatCrypto.encodeChatPlaintextJson(
                    OnlineChatPlaintextPayload(
                        text = item.text,
                        timestampMillis = item.createdAtMillis,
                        replyToText = item.replyToText,
                        senderDeviceId = profile.handle.ifBlank { null },
                        senderDisplayName = profile.displayName.ifBlank { null }
                    )
                )
            }
            else -> {
                val ids = item.text.split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                if (ids.isEmpty()) {
                    runCatching { pendingOutboxDao.deleteByMsgId(item.msgId) }
                    return false
                }
                OnlineChatCrypto.encodeAckMsgIdsJson(ids)
            }
        }

        val encrypted = OnlineChatCrypto.encryptPayload(
            kind = kind,
            senderOnlineKey = localIdentity.onlineKey,
            receiverOnlineKey = peerOnlineKey,
            msgId = item.msgId,
            peerIdentityPublicKeyBase64 = peerPubKey,
            plaintext = plaintextJson
        ) ?: return false

        val sent = onlineVoiceCallController.sendOnlineChatEnvelope(
            toOnlineKey = peerOnlineKey,
            kind = kind,
            msgId = item.msgId,
            ephemeralPublicKey = encrypted.ephemeralPublicKeyBase64,
            senderIdentityPublicKey = localIdentity.publicKeyBase64,
            iv = encrypted.ivBase64,
            ciphertext = encrypted.ciphertextBase64
        )
        val now = System.currentTimeMillis()
        if (sent) {
            LayoverFileLogger.log("Online chat sent ($kind): msgId=${item.msgId} -> peerId=${item.peerId}")
            if (kind == OnlineChatEnvelopeKind.CHAT_ENCRYPTED) {
                advanceOutgoingMessageDeliveryStatus(
                    msgIds = listOf(item.msgId),
                    newStatus = MessageDeliveryStatus.SENT
                )
                val nextAttempt = item.attemptCount + 1
                runCatching {
                    pendingOutboxDao.upsert(
                        item.copy(
                            peerOnlineKey = peerOnlineKey,
                            attemptCount = nextAttempt,
                            lastAttemptAtMillis = now,
                            nextRetryAtMillis = now + HybridMessagingPolicy.computeNextRetryDelayMs(nextAttempt)
                        )
                    )
                }
            } else {
                val bucket = recentlySentOnlineAcks.computeIfAbsent(peerOnlineKey) {
                    java.util.Collections.synchronizedList(mutableListOf())
                }
                synchronized(bucket) {
                    bucket.removeAll { (now - it.sentAtMillis) > 15_000L }
                    bucket.add(SentOnlineAckRecord(item.copy(peerOnlineKey = peerOnlineKey), now))
                }
                runCatching { pendingOutboxDao.deleteByMsgId(item.msgId) }
            }
        } else {
            val nextAttempt = item.attemptCount + 1
            runCatching {
                pendingOutboxDao.upsert(
                    item.copy(
                        peerOnlineKey = peerOnlineKey,
                        attemptCount = nextAttempt,
                        lastAttemptAtMillis = now,
                        nextRetryAtMillis = now + HybridMessagingPolicy.computeNextRetryDelayMs(nextAttempt)
                    )
                )
            }
        }
        return sent
    }

    private fun handleOnlineSignalFailed(event: SignalingEvent.SignalFailed) {
        if (!event.isPeerOffline) return
        val targetOnlineKey = event.to.trim().lowercase()
        if (targetOnlineKey.isEmpty()) return
        markPeerOfflineFromSignaling(targetOnlineKey)
        val now = System.currentTimeMillis()
        val pendingPhoto = pendingOnlinePhotoFallbacksByPeerKey.remove(targetOnlineKey)
        if (pendingPhoto != null &&
            (now - pendingPhoto.sentAtMillis) <= ONLINE_PHOTO_FALLBACK_WINDOW_MS &&
            pendingPhoto.fallbackTriggered.compareAndSet(false, true)
        ) {
            LayoverFileLogger.log(
                "Online photo relay SIGNAL_FAILED (PEER_OFFLINE) for peer=$targetOnlineKey; " +
                    "falling back to LocalOnlyHotspot for transferId=${pendingPhoto.transferId}"
            )
            triggerHotspotPhotoFallbackAfterOnlineFailure(pendingPhoto)
        }
        val recentAcks = recentlySentOnlineAcks.remove(targetOnlineKey)
        if (!recentAcks.isNullOrEmpty()) {
            scope.launch(Dispatchers.IO) {
                val snapshot = synchronized(recentAcks) { recentAcks.toList() }
                snapshot.filter { (now - it.sentAtMillis) <= 15_000L }.forEach { rec ->
                    val nextAttempt = rec.entity.attemptCount + 1
                    runCatching {
                        pendingOutboxDao.upsert(
                            rec.entity.copy(
                                attemptCount = nextAttempt,
                                lastAttemptAtMillis = now,
                                nextRetryAtMillis = now + HybridMessagingPolicy.computeNextRetryDelayMs(nextAttempt)
                            )
                        )
                    }
                }
                scheduleOutboxFlush(reason = "peer_offline_ack_requeue", immediate = false)
            }
        }
    }

    private fun handleIncomingOnlineChatEnvelope(envelope: SignalingEvent.OnlineChatEnvelope) {
        scope.launch(Dispatchers.IO) {
            val fromOnlineKey = envelope.from.trim().lowercase()
            if (!OnlineIdentityRules.isValidOnlineKey(fromOnlineKey)) return@launch

            val localIdentity = onlineVoiceCallController.getLocalOnlineIdentity() ?: return@launch
            if (fromOnlineKey.equals(localIdentity.onlineKey, ignoreCase = true)) return@launch

            val canonicalPeerIdHint = "peer_online_$fromOnlineKey"
            val existingPeers = _uiState.value.nearbyPeers.filter { peer ->
                peer.onlineKey.equals(fromOnlineKey, ignoreCase = true) ||
                    peer.id.equals(canonicalPeerIdHint, ignoreCase = true) ||
                    peerOnlineKeyByAlias[peer.id.lowercase()].equals(fromOnlineKey, ignoreCase = true) ||
                    peerOnlineKeyByAlias[peer.handle.lowercase()].equals(fromOnlineKey, ignoreCase = true)
            }
            val primaryPeerId = existingPeers.firstOrNull()?.id ?: canonicalPeerIdHint
            if (isPeerBlockedOrBlockedBy(primaryPeerId, existingPeers, listOf(fromOnlineKey, canonicalPeerIdHint))) {
                LayoverFileLogger.log("Dropped online chat envelope (${envelope.kind}) from blocked peer")
                return@launch
            }

            // Pin or verify sender's EC P-256 identity key if attached
            val incomingIdentityKey = envelope.senderIdentityPublicKey?.trim()?.takeIf { it.isNotEmpty() }
            if (incomingIdentityKey != null) {
                val canonicalIncoming = VoiceCallE2eeHandshake.decodeEcP256PublicKey(incomingIdentityKey)?.first
                val existingPinned = resolvePinnedIdentityKeyForOnlineKey(fromOnlineKey)
                if (canonicalIncoming != null) {
                    if (existingPinned != null && existingPinned != canonicalIncoming) {
                        LayoverFileLogger.logError(
                            "Online chat E2EE: rejecting envelope (${envelope.kind}) due to mismatched pinned identity key"
                        )
                        return@launch
                    } else if (existingPinned == null) {
                        pinPeerIdentityPublicKey(fromOnlineKey, canonicalIncoming)
                    }
                }
            }

            if (envelope.kind.equals(OnlineChatEnvelopeKind.ONLINE_KEY_EXCHANGE, ignoreCase = true)) {
                if (envelope.requestReply) {
                    onlineVoiceCallController.sendOnlineChatEnvelope(
                        toOnlineKey = fromOnlineKey,
                        kind = OnlineChatEnvelopeKind.ONLINE_KEY_EXCHANGE,
                        msgId = "kex_ack_${envelope.msgId}",
                        senderIdentityPublicKey = localIdentity.publicKeyBase64,
                        requestReply = false
                    )
                }
                scheduleOutboxFlush(reason = "online_key_exchange", immediate = true)
                return@launch
            }

            if (envelope.kind.equals(OnlineChatEnvelopeKind.PEER_PRESENCE, ignoreCase = true)) {
                val peerOnline = envelope.isOnline ?: return@launch
                recordExplicitPeerPresence(
                    peerId = primaryPeerId,
                    isOnline = peerOnline,
                    extraAliases = listOf(fromOnlineKey, canonicalPeerIdHint)
                )
                return@launch
            }

            val localPrivKey = onlineVoiceCallController.getLocalSigningPrivateKeyBase64() ?: return@launch
            val ephPub = envelope.ephemeralPublicKey ?: return@launch
            val iv = envelope.iv ?: return@launch
            val ct = envelope.ciphertext ?: return@launch

            val decryptedJson = OnlineChatCrypto.decryptPayload(
                kind = envelope.kind,
                senderOnlineKey = fromOnlineKey,
                receiverOnlineKey = localIdentity.onlineKey,
                msgId = envelope.msgId,
                localPrivateKeyBase64 = localPrivKey,
                ephemeralPublicKeyBase64 = ephPub,
                ivBase64 = iv,
                ciphertextBase64 = ct
            ) ?: run {
                LayoverFileLogger.logError("Online chat E2EE: failed to decrypt ${envelope.kind} msgId=${envelope.msgId}")
                return@launch
            }

            when (envelope.kind.uppercase()) {
                OnlineChatEnvelopeKind.MESSAGE_DELIVERED -> {
                    val ackedIds = OnlineChatCrypto.decodeAckMsgIdsJson(decryptedJson)
                    if (ackedIds.isNotEmpty()) {
                        val pendingPhoto = pendingOnlinePhotoFallbacksByPeerKey[fromOnlineKey]
                        if (pendingPhoto != null && pendingPhoto.messageId in ackedIds) {
                            pendingOnlinePhotoFallbacksByPeerKey.remove(fromOnlineKey, pendingPhoto)
                        }
                        LayoverFileLogger.log("Online MESSAGE_DELIVERED received: msgIds=$ackedIds")
                        advanceOutgoingMessageDeliveryStatus(ackedIds, MessageDeliveryStatus.DELIVERED)
                        outboxInFlightTracker.clearInFlight(ackedIds)
                        runCatching { pendingOutboxDao.deleteByMsgIds(ackedIds) }
                        bleTransport.markExternalMessagesAcknowledged(ackedIds)
                        refreshPendingOutboxCacheFromDb()
                    }
                    scheduleOutboxFlush(reason = "peer_online_delivered_ack", immediate = true)
                }

                OnlineChatEnvelopeKind.MESSAGE_SEEN -> {
                    recordExplicitPeerPresence(
                        peerId = primaryPeerId,
                        isOnline = true,
                        extraAliases = listOf(fromOnlineKey, canonicalPeerIdHint)
                    )
                    val seenIds = OnlineChatCrypto.decodeAckMsgIdsJson(decryptedJson)
                    if (seenIds.isNotEmpty()) {
                        LayoverFileLogger.log("Online MESSAGE_SEEN received: msgIds=$seenIds")
                        advanceOutgoingMessageDeliveryStatus(seenIds, MessageDeliveryStatus.SEEN)
                        outboxInFlightTracker.clearInFlight(seenIds)
                        runCatching { pendingOutboxDao.deleteByMsgIds(seenIds) }
                        bleTransport.markExternalMessagesAcknowledged(seenIds)
                        refreshPendingOutboxCacheFromDb()
                    }
                    scheduleOutboxFlush(reason = "peer_online_seen_ack", immediate = true)
                }

                OnlineChatEnvelopeKind.CHAT_ENCRYPTED -> {
                    val payload = OnlineChatCrypto.decodeChatPlaintextJson(decryptedJson) ?: return@launch
                    val senderAliasList = listOfNotNull(
                        primaryPeerId,
                        canonicalPeerIdHint,
                        payload.senderDeviceId,
                        existingPeers.firstOrNull()?.handle?.takeIf { it.isNotBlank() }
                    ).distinct()
                    PeerAliasRegistry.linkAliases(senderAliasList.filter { PeerAliasRegistry.isStablePeerIdentifier(it) })

                    val resolvedPeer = existingPeers.firstOrNull()
                        ?: PeerSearchAndReconnectPolicy.buildReconnectedPeer(
                            normalizedOnlineKey = fromOnlineKey,
                            displayNameOverride = payload.senderDisplayName
                        ).copy(
                            id = payload.senderDeviceId?.takeIf { PeerAliasRegistry.isStablePeerIdentifier(it) }
                                ?: canonicalPeerIdHint,
                            handle = payload.senderDeviceId?.takeIf { PeerAliasRegistry.isStablePeerIdentifier(it) }
                                ?: canonicalPeerIdHint,
                            onlinePublicKey = resolvePinnedIdentityKeyForOnlineKey(fromOnlineKey)
                        )
                    val routePeerId = resolvedPeer.id
                    recordPeerOnlineKey(
                        aliases = listOfNotNull(routePeerId, resolvedPeer.handle, payload.senderDeviceId, canonicalPeerIdHint),
                        onlineKey = fromOnlineKey,
                        displayName = resolvedPeer.displayName,
                        onlinePublicKey = resolvePinnedIdentityKeyForOnlineKey(fromOnlineKey)
                    )
                    recordAcceptedPeer(routePeerId, resolvedPeer.handle, canonicalPeerIdHint)
                    persistKnownPeerToRoom(resolvedPeer)

                    val safeTs = if (payload.timestampMillis > 0L) payload.timestampMillis else System.currentTimeMillis()
                    val incomingMsg = ChatMessage(
                        id = envelope.msgId,
                        senderId = routePeerId,
                        text = payload.text,
                        timestampLabel = formatMessageBubbleTimestamp(safeTs),
                        isOutgoing = false,
                        replyToText = payload.replyToText,
                        timestampMillis = safeTs,
                        deliveryStatus = MessageDeliveryStatus.DELIVERED
                    )

                    var insertedCount = 0
                    _uiState.update { state ->
                        val updatedPeers = if (existingPeers.isEmpty()) {
                            canonicalDeduplicatePeers(state.nearbyPeers + resolvedPeer)
                        } else {
                            state.nearbyPeers
                        }
                        val targetKeys = LinkedHashSet<String>().apply {
                            add(routePeerId)
                            add(canonicalPeerIdHint)
                            if (resolvedPeer.handle.isNotBlank()) add(resolvedPeer.handle)
                            payload.senderDeviceId?.let { add(it) }
                            addAll(expandAllKnownAliasesForPeer(routePeerId, listOf(resolvedPeer)))
                        }
                        val updatedMap = state.chatMessages.toMutableMap()
                        updatedMap.keys.filter { existingKey ->
                            targetKeys.any { target -> existingKey.equals(target, ignoreCase = true) }
                        }.forEach { targetKeys.add(it) }

                        for (key in targetKeys) {
                            val list = updatedMap[key]?.toMutableList() ?: mutableListOf()
                            if (list.none { it.id == incomingMsg.id }) {
                                list.add(incomingMsg)
                                list.sortBy { it.timestampMillis }
                                updatedMap[key] = list
                                insertedCount++
                            }
                        }
                        if (insertedCount > 0) {
                            persistChatHistory(updatedMap)
                        }
                        val unreadCandidates = listOfNotNull(
                            routePeerId,
                            canonicalPeerIdHint,
                            resolvedPeer.handle,
                            resolvedPeer.displayName,
                            payload.senderDeviceId
                        )
                        val updatedUnread = unreadTracker.recordIncomingMessage(
                            senderCandidates = unreadCandidates,
                            messageId = incomingMsg.id,
                            isAppInForeground = _isAppInForeground.value,
                            activeChatPeerId = _activeChatPeerId.value
                        )
                        state.copy(
                            nearbyPeers = updatedPeers,
                            chatMessages = updatedMap,
                            unreadCountsByPeerId = updatedUnread
                        )
                    }

                    LayoverFileLogger.log(
                        "Online CHAT_ENCRYPTED processed: peerId=$routePeerId, msgId=${incomingMsg.id}, insertedKeys=$insertedCount"
                    )
                    recordExplicitPeerPresence(
                        peerId = routePeerId,
                        isOnline = true,
                        extraAliases = listOfNotNull(fromOnlineKey, canonicalPeerIdHint, resolvedPeer.handle, payload.senderDeviceId)
                    )

                    // Always send MESSAGE_DELIVERED (green tick) — even when muted
                    sendDeliveredAckHybrid(
                        peerId = routePeerId,
                        msgIds = listOf(incomingMsg.id),
                        preferredOnlineKey = fromOnlineKey
                    )

                    val matchedNow = findAllMatchingPeers(_uiState.value.nearbyPeers, routePeerId)
                    val peerMuted = isPeerMuted(routePeerId, matchedNow, listOf(fromOnlineKey, canonicalPeerIdHint))
                    if (isPeerCurrentlyViewedInChat(routePeerId, resolvedPeer)) {
                        if (!peerMuted) {
                            sendSeenAckHybrid(
                                peerId = routePeerId,
                                msgIds = listOf(incomingMsg.id),
                                preferredOnlineKey = fromOnlineKey
                            )
                        } else {
                            LayoverFileLogger.log("Suppressed online MESSAGE_SEEN for muted peerId=$routePeerId")
                        }
                        playIncomingChatChimeIfActive(
                            peerId = routePeerId,
                            matchedPeer = resolvedPeer,
                            isOutgoing = false,
                            isMissedCall = false,
                            isDuplicate = insertedCount == 0
                        )
                    }

                    val currentState = _uiState.value
                    val senderCandidates = (listOfNotNull(
                        routePeerId,
                        canonicalPeerIdHint,
                        resolvedPeer.handle,
                        resolvedPeer.displayName,
                        payload.senderDeviceId
                    ) + expandAllKnownAliasesForPeer(routePeerId, matchedNow)).distinct()
                    val activeChatAliases = _activeChatPeerId.value
                        ?.let { expandAllKnownAliasesForPeer(it) }
                        ?: emptySet()
                    val decision = notificationEvaluator.evaluateIncomingMessage(
                        isSetupComplete = _hasSetUsername.value,
                        localDisplayName = currentState.userProfile.displayName,
                        isBluetoothEnabled = isBluetoothEnabled(),
                        hasNotificationPermission = LayoverNotificationManager.hasNotificationPermission(appContext),
                        senderCandidates = senderCandidates,
                        messageId = incomingMsg.id,
                        peerStatus = resolvedPeer.status,
                        acceptedPeerIds = acceptedPeerIds,
                        blockedPeerIds = currentState.blockedPeerIds,
                        blockedByPeerIds = currentState.blockedByPeerIds,
                        mutedPeerIds = currentState.mutedPeerIds,
                        isAppInForeground = _isAppInForeground.value,
                        activeChatPeerId = _activeChatPeerId.value,
                        activeChatExtraAliases = activeChatAliases,
                        requireBluetoothEnabled = false
                    )
                    if (decision.shouldNotify) {
                        LayoverNotificationManager.showIncomingMessageNotification(
                            context = appContext,
                            peerId = routePeerId,
                            senderName = resolvedPeer.displayName.ifBlank { "Layover Peer" },
                            messageText = incomingMsg.text
                        )
                    }

                    // Receiving a message proves this peer is online right now -> flush any queued outbox items
                    scheduleOutboxFlush(reason = "peer_online_chat_received", immediate = true)
                }

                OnlineChatEnvelopeKind.PHOTO_RELAY -> {
                    val payload = OnlineChatCrypto.decodePhotoRelayPlaintextJson(decryptedJson) ?: return@launch
                    val authToken = onlineIdentityManager.getAuthToken()?.trim().orEmpty()
                    if (authToken.isEmpty()) {
                        LayoverFileLogger.logError("Online PHOTO_RELAY: missing auth token for transferId=${payload.transferId}")
                        return@launch
                    }

                    val senderAliasList = listOfNotNull(
                        primaryPeerId,
                        canonicalPeerIdHint,
                        payload.senderDeviceId,
                        existingPeers.firstOrNull()?.handle?.takeIf { it.isNotBlank() }
                    ).distinct()
                    PeerAliasRegistry.linkAliases(senderAliasList.filter { PeerAliasRegistry.isStablePeerIdentifier(it) })

                    val resolvedPeer = existingPeers.firstOrNull()
                        ?: PeerSearchAndReconnectPolicy.buildReconnectedPeer(
                            normalizedOnlineKey = fromOnlineKey,
                            displayNameOverride = payload.senderDisplayName
                        ).copy(
                            id = payload.senderDeviceId?.takeIf { PeerAliasRegistry.isStablePeerIdentifier(it) }
                                ?: canonicalPeerIdHint,
                            handle = payload.senderDeviceId?.takeIf { PeerAliasRegistry.isStablePeerIdentifier(it) }
                                ?: canonicalPeerIdHint,
                            onlinePublicKey = resolvePinnedIdentityKeyForOnlineKey(fromOnlineKey)
                        )
                    val routePeerId = resolvedPeer.id
                    recordPeerOnlineKey(
                        aliases = listOfNotNull(routePeerId, resolvedPeer.handle, payload.senderDeviceId, canonicalPeerIdHint),
                        onlineKey = fromOnlineKey,
                        displayName = resolvedPeer.displayName,
                        onlinePublicKey = resolvePinnedIdentityKeyForOnlineKey(fromOnlineKey)
                    )
                    recordAcceptedPeer(routePeerId, resolvedPeer.handle, canonicalPeerIdHint)
                    persistKnownPeerToRoom(resolvedPeer)
                    if (existingPeers.isEmpty()) {
                        _uiState.update { state ->
                            state.copy(nearbyPeers = canonicalDeduplicatePeers(state.nearbyPeers + resolvedPeer))
                        }
                    }

                    val downloadResult = apiClient.downloadRelayPhoto(authToken, payload.transferId)
                    val encryptedBlob = downloadResult.getOrNull()
                    if (encryptedBlob == null || encryptedBlob.isEmpty()) {
                        LayoverFileLogger.logError(
                            "Online PHOTO_RELAY: failed to download relay blob transferId=${payload.transferId}",
                            downloadResult.exceptionOrNull()
                        )
                        return@launch
                    }

                    val decryptedBytes = runCatching {
                        OnlineChatCrypto.decryptRelayPhotoBytes(
                            ciphertext = encryptedBlob,
                            keyB64 = payload.keyB64,
                            ivB64 = payload.ivB64
                        )
                    }.onFailure { err ->
                        LayoverFileLogger.logError(
                            "Online PHOTO_RELAY: failed to decrypt relay blob transferId=${payload.transferId}",
                            err
                        )
                    }.getOrNull() ?: return@launch

                    val safeTransferId = BackupSnapshotCodec.sanitizeMediaFileId(payload.transferId)
                        ?: "ph_${System.currentTimeMillis()}"
                    val savedFile = savePhotoBytesToPrivateDir(safeTransferId, decryptedBytes) ?: run {
                        LayoverFileLogger.logError("Online PHOTO_RELAY: failed to write decrypted photo $safeTransferId")
                        return@launch
                    }

                    val safeTs = if (payload.timestampMillis > 0L) payload.timestampMillis else System.currentTimeMillis()
                    val incomingPhotoMsg = ChatMessage(
                        id = payload.messageId,
                        senderId = routePeerId,
                        text = "",
                        timestampLabel = formatMessageBubbleTimestamp(safeTs),
                        isOutgoing = false,
                        timestampMillis = safeTs,
                        photoAttachment = PhotoAttachment(
                            transferId = safeTransferId,
                            fileSizeBytes = decryptedBytes.size.toLong(),
                            mimeType = payload.mimeType,
                            localFilePath = savedFile.absolutePath,
                            state = PhotoTransferState.COMPLETED,
                            progress = 1f
                        ),
                        deliveryStatus = MessageDeliveryStatus.DELIVERED
                    )

                    runCatching {
                        chatMessageDao.upsertMessage(ChatMessageEntity.fromChatMessage(routePeerId, incomingPhotoMsg))
                    }.onFailure { err ->
                        LayoverFileLogger.logError("Online PHOTO_RELAY: failed to upsert ChatMessageEntity", err)
                    }

                    appendPhotoMessageToState(
                        peerId = routePeerId,
                        message = incomingPhotoMsg,
                        isIncoming = true,
                        requireBluetoothForNotification = false
                    )
                    recordExplicitPeerPresence(
                        peerId = routePeerId,
                        isOnline = true,
                        extraAliases = listOfNotNull(fromOnlineKey, canonicalPeerIdHint, resolvedPeer.handle, payload.senderDeviceId)
                    )
                    LayoverFileLogger.log(
                        "Online PHOTO_RELAY received & saved: peerId=$routePeerId, transferId=$safeTransferId, bytes=${decryptedBytes.size}"
                    )
                    scheduleOutboxFlush(reason = "peer_online_photo_received", immediate = true)
                }
            }
        }
    }

    /**
     * Invoked when [BleProximityService] starts or refreshes in foreground mode so any cached
     * outbox messages for peers currently in proximity immediately initiate GATT connect & flush.
     */
    fun onProximityServiceActive() {
        ensureOnlineSignalingConnected()
        scheduleOutboxFlush(reason = "proximity_service_active", immediate = true)
    }

    private fun canonicalOutboxPeerKey(
        peerId: String,
        matchedPeers: List<NearbyPeer> = findAllMatchingPeers(_uiState.value.nearbyPeers, peerId)
    ): String {
        val expanded = expandAllKnownAliasesForPeer(peerId, matchedPeers)
        return expanded.firstOrNull { it.startsWith("dev_", ignoreCase = true) }?.lowercase()
            ?: matchedPeers.firstOrNull()?.id?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: peerId.trim().lowercase()
    }

    private fun registerPendingOutboxAliases(
        peerId: String,
        peerOnlineKey: String?,
        matchedPeers: List<NearbyPeer> = findAllMatchingPeers(_uiState.value.nearbyPeers, peerId)
    ) {
        val aliases = LinkedHashSet<String>()
        fun addAlias(raw: String?) {
            val clean = raw?.trim()?.lowercase()
            if (!clean.isNullOrEmpty() && clean != "00000000" && clean != "user") {
                aliases.add(clean)
            }
        }
        addAlias(peerId)
        addAlias(peerOnlineKey)
        peerOnlineKey?.trim()?.takeIf { it.isNotEmpty() }?.let { addAlias("peer_online_$it") }
        expandAllKnownAliasesForPeer(peerId, matchedPeers).forEach { addAlias(it) }
        matchedPeers.forEach { p ->
            addAlias(p.id)
            addAlias(p.handle)
            addAlias(p.onlineKey)
            if (p.displayName.isNotBlank() && !p.displayName.startsWith("Layover Peer (", ignoreCase = true)) {
                addAlias(p.displayName)
            }
        }
        pendingOutboxPeerAliasesCache.addAll(aliases)
    }

    private suspend fun refreshPendingOutboxCacheFromDb(): List<PendingOutboxEntity> {
        val pending = runCatching { pendingOutboxDao.getAllPending() }.getOrDefault(emptyList())
        val updated = HashSet<String>()
        for (item in pending) {
            val matchedPeers = findAllMatchingPeers(_uiState.value.nearbyPeers, item.peerId)
            fun addAlias(raw: String?) {
                val clean = raw?.trim()?.lowercase()
                if (!clean.isNullOrEmpty() && clean != "00000000" && clean != "user") {
                    updated.add(clean)
                }
            }
            addAlias(item.peerId)
            addAlias(item.peerOnlineKey)
            item.peerOnlineKey?.trim()?.takeIf { it.isNotEmpty() }?.let { addAlias("peer_online_$it") }
            expandAllKnownAliasesForPeer(item.peerId, matchedPeers).forEach { addAlias(it) }
            matchedPeers.forEach { p ->
                addAlias(p.id)
                addAlias(p.handle)
                addAlias(p.onlineKey)
                if (p.displayName.isNotBlank() && !p.displayName.startsWith("Layover Peer (", ignoreCase = true)) {
                    addAlias(p.displayName)
                }
            }
        }
        pendingOutboxPeerAliasesCache.clear()
        pendingOutboxPeerAliasesCache.addAll(updated)
        return pending
    }

    private fun launchProactiveOutboxHandshakeAndFlush(
        routePeerId: String,
        peerKey: String,
        reason: String
    ) {
        scope.launch(Dispatchers.IO) {
            val ready = bleTransport.ensureEncryptedChannelReady(routePeerId, timeoutMs = 10_000L)
            if (ready) {
                outboxInFlightTracker.clearProactiveConnectCooldown(peerKey)
                flushOutboxPendingItems(
                    reason = "${reason}_$peerKey",
                    forceDue = true,
                    targetPeerKey = peerKey
                )
            }
        }
    }

    private fun handlePeerBleScanActivityForOutbox(
        scannedPeerId: String,
        macAddress: String,
        displayName: String
    ): Boolean {
        if (pendingOutboxPeerAliasesCache.isEmpty()) return false
        val scannedCandidates = LinkedHashSet<String>().apply {
            listOf(scannedPeerId, macAddress, displayName).forEach { raw ->
                val clean = raw.trim()
                if (clean.isNotEmpty()) {
                    add(clean.lowercase())
                    if (clean.startsWith("dev_", ignoreCase = true)) {
                        add(LayoverBlePayloadEncoder.getInstanceIdHex(clean).lowercase())
                    }
                    PeerAliasRegistry.resolveAliases(clean).forEach { add(it.trim().lowercase()) }
                    PeerAliasRegistry.resolveStableIdentifiers(clean).forEach { add(it.trim().lowercase()) }
                }
            }
        }
        if (scannedCandidates.none { it in pendingOutboxPeerAliasesCache }) return false

        val matchedPeers = findAllMatchingPeers(_uiState.value.nearbyPeers, scannedPeerId, displayName)
        val routePeerId = matchedPeers.firstOrNull()?.id?.takeIf { it.isNotBlank() } ?: scannedPeerId
        if (isPeerBlockedOrBlockedBy(routePeerId, matchedPeers, listOf(macAddress))) return false

        val stableLinkIds = (listOf(scannedPeerId, macAddress, routePeerId) +
            matchedPeers.flatMap { listOfNotNull(it.id, it.handle.ifBlank { null }) })
            .filter { PeerAliasRegistry.isStablePeerIdentifier(it) }
        if (stableLinkIds.isNotEmpty()) {
            PeerAliasRegistry.linkAliases(stableLinkIds)
        }

        val peerKey = canonicalOutboxPeerKey(routePeerId, matchedPeers)
        val expandedAliases = expandAllKnownAliasesForPeer(routePeerId, matchedPeers) +
            setOf(scannedPeerId, macAddress) +
            listOfNotNull(displayName.trim().takeIf { it.isNotEmpty() && !it.startsWith("Layover Peer (", ignoreCase = true) })
        if (outboxInFlightTracker.onFreshPeerMacObserved(peerKey, macAddress)) {
            LayoverFileLogger.log(
                "Outbox scan rediscovery: peerKey=$peerKey rotated to fresh MAC=$macAddress; cleared prior GATT failure backoff."
            )
        }
        if (bleTransport.isBleReadyForPeerChat(routePeerId)) {
            scope.launch(Dispatchers.IO) {
                flushOutboxPendingItems(
                    reason = "ble_scan_already_ready_$peerKey",
                    forceDue = true,
                    targetPeerKey = peerKey
                )
            }
            return true
        }

        val now = System.currentTimeMillis()
        val consecutiveFailures = outboxInFlightTracker.consecutiveProactiveConnectFailures(peerKey)
        val shouldConnect = HybridMessagingPolicy.shouldInitiateProactiveBleConnectForOutbox(
            hasPendingOutboxForPeer = true,
            isBleReadyForPeer = false,
            isClientConnecting = bleTransport.isClientConnecting(),
            isBluetoothEnabled = isBluetoothEnabled(),
            hasDiscoveredMacOrAlias = true,
            nowMillis = now,
            lastConnectAttemptMillis = outboxInFlightTracker.lastProactiveConnectMillis(peerKey),
            consecutiveConnectFailures = consecutiveFailures
        )
        if (!shouldConnect) return true

        outboxInFlightTracker.recordProactiveConnectAttempt(peerKey, now)
        scope.launch(Dispatchers.IO) {
            LayoverFileLogger.log(
                "Outbox scan rediscovery: peerId=$routePeerId (MAC=$macAddress, priorFailures=$consecutiveFailures) " +
                    "has cached outbox items; initiating proactive GATT/E2EE connect."
            )
            if (bleTransport.initiateProactiveOutboxGattConnect(routePeerId, expandedAliases)) {
                launchProactiveOutboxHandshakeAndFlush(
                    routePeerId = routePeerId,
                    peerKey = peerKey,
                    reason = "ble_scan_connected"
                )
            }
        }
        return true
    }

    private fun scheduleOutboxFlush(
        reason: String,
        immediate: Boolean,
        targetPeerKey: String? = null
    ) {
        if (immediate) {
            scope.launch(Dispatchers.IO) {
                flushOutboxPendingItems(
                    reason = reason,
                    forceDue = true,
                    targetPeerKey = targetPeerKey
                )
            }
        }
        if (outboxSweepJob?.isActive == true) return
        outboxSweepJob = scope.launch(Dispatchers.IO) {
            while (true) {
                val pending = refreshPendingOutboxCacheFromDb()
                if (pending.isEmpty()) break
                val now = System.currentTimeMillis()
                val nextDueAt = pending.minOf { it.nextRetryAtMillis }
                val waitMs = (nextDueAt - now).coerceIn(2_000L, HybridMessagingPolicy.MAX_RETRY_BACKOFF_MS)
                delay(waitMs)
                flushOutboxPendingItems(reason = "scheduled_sweep", forceDue = false)
            }
        }
    }

    private suspend fun flushOutboxPendingItems(
        reason: String,
        forceDue: Boolean,
        targetPeerKey: String? = null
    ) {
        val now = System.currentTimeMillis()
        val cutoff = now - HybridMessagingPolicy.DEFAULT_OUTBOX_MAX_AGE_MS
        runCatching { pendingOutboxDao.deleteExpired(cutoff) }

        val allPending = refreshPendingOutboxCacheFromDb()
        if (allPending.isEmpty()) return

        // Group pending items by canonical peer key, preserving strict chronological FIFO order
        val groupedByPeer = LinkedHashMap<String, MutableList<PendingOutboxEntity>>()
        for (item in allPending.sortedBy { it.createdAtMillis }) {
            val matchedPeers = findAllMatchingPeers(_uiState.value.nearbyPeers, item.peerId)
            val peerKey = canonicalOutboxPeerKey(item.peerId, matchedPeers)
            if (targetPeerKey != null && !peerKey.equals(targetPeerKey, ignoreCase = true)) {
                continue
            }
            groupedByPeer.getOrPut(peerKey) { mutableListOf() }.add(item)
        }
        if (groupedByPeer.isEmpty()) return

        for ((peerKey, peerItems) in groupedByPeer) {
            outboxInFlightTracker.mutexForPeer(peerKey).withLock {
                val peerNow = System.currentTimeMillis()
                val currentPeerItems = peerItems.sortedBy { it.createdAtMillis }
                val firstItem = currentPeerItems.firstOrNull() ?: return@withLock
                val matchedPeers = findAllMatchingPeers(_uiState.value.nearbyPeers, firstItem.peerId)
                val routePeerId = matchedPeers.firstOrNull()?.id?.takeIf { it.isNotBlank() } ?: firstItem.peerId
                val expandedAliases = expandAllKnownAliasesForPeer(routePeerId, matchedPeers)
                val isBlocked = isPeerBlockedOrBlockedBy(routePeerId, matchedPeers, listOf(firstItem.peerOnlineKey))
                if (isBlocked) {
                    runCatching { pendingOutboxDao.deleteByMsgIds(currentPeerItems.map { it.msgId }) }
                    outboxInFlightTracker.clearInFlight(currentPeerItems.map { it.msgId })
                    return@withLock
                }

                // Filter out expired, already-delivered, or muted SEEN items before dispatch
                val actionable = mutableListOf<PendingOutboxEntity>()
                for (item in currentPeerItems) {
                    if (HybridMessagingPolicy.isOutboxItemExpired(item.createdAtMillis, peerNow)) {
                        runCatching { pendingOutboxDao.deleteByMsgId(item.msgId) }
                        outboxInFlightTracker.clearInFlight(item.msgId)
                        continue
                    }
                    if (item.payloadType == OutboxPayloadType.CHAT_ENCRYPTED.name) {
                        val highest = highestDeliveryStatusByMsgId[item.msgId]?.first
                        if (highest != null && deliveryStatusRank(highest) >= deliveryStatusRank(MessageDeliveryStatus.DELIVERED)) {
                            runCatching { pendingOutboxDao.deleteByMsgId(item.msgId) }
                            outboxInFlightTracker.clearInFlight(item.msgId)
                            continue
                        }
                    }
                    if (item.payloadType == OutboxPayloadType.MESSAGE_SEEN.name &&
                        isPeerMuted(routePeerId, matchedPeers, listOf(item.peerOnlineKey))
                    ) {
                        runCatching { pendingOutboxDao.deleteByMsgId(item.msgId) }
                        outboxInFlightTracker.clearInFlight(item.msgId)
                        continue
                    }
                    actionable.add(item)
                }
                if (actionable.isEmpty()) return@withLock

                val bleReady = bleTransport.isBleReadyForPeerChat(routePeerId)
                val dueItems = if (forceDue || bleReady) {
                    actionable
                } else {
                    actionable.filter { it.nextRetryAtMillis <= peerNow }
                }

                if (bleReady) {
                    if (dueItems.isEmpty()) return@withLock
                    LayoverFileLogger.log(
                        "Outbox flush ($reason): peerKey=$peerKey, routePeerId=$routePeerId, " +
                            "bleReady=true, clientConnecting=${bleTransport.isClientConnecting()}, " +
                            "fifoCount=${dueItems.size}"
                    )
                    outboxInFlightTracker.clearProactiveConnectCooldown(peerKey)
                    var dispatchedOverBleCount = 0
                    for (item in dueItems) {
                        val itemNow = System.currentTimeMillis()
                        if (item.payloadType == OutboxPayloadType.CHAT_ENCRYPTED.name) {
                            if (bleTransport.isMessageCurrentlyInFlightOverBle(item.msgId) ||
                                !outboxInFlightTracker.tryMarkInFlight(item.msgId, itemNow)
                            ) {
                                LayoverFileLogger.log(
                                    "Outbox flush ($reason): skipping already in-flight msgId=${item.msgId}"
                                )
                                continue
                            }
                            if (dispatchedOverBleCount > 0) {
                                delay(HybridMessagingPolicy.FIFO_BURST_PACING_DELAY_MS)
                            }
                            bleTransport.sendMessage(routePeerId, item.text, item.msgId)
                            dispatchedOverBleCount++
                            val nextAttempt = item.attemptCount + 1
                            runCatching {
                                pendingOutboxDao.upsert(
                                    item.copy(
                                        attemptCount = nextAttempt,
                                        lastAttemptAtMillis = itemNow,
                                        nextRetryAtMillis = itemNow + HybridMessagingPolicy.computeNextRetryDelayMs(nextAttempt)
                                    )
                                )
                            }
                        } else if (item.payloadType == OutboxPayloadType.MESSAGE_DELIVERED.name) {
                            if (!outboxInFlightTracker.tryMarkInFlight(item.msgId, itemNow)) continue
                            val ids = item.text.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                            val sent = bleTransport.sendMessageDeliveredAck(routePeerId, ids)
                            outboxInFlightTracker.clearInFlight(item.msgId)
                            if (sent) {
                                runCatching { pendingOutboxDao.deleteByMsgId(item.msgId) }
                            }
                        } else if (item.payloadType == OutboxPayloadType.MESSAGE_SEEN.name) {
                            if (!outboxInFlightTracker.tryMarkInFlight(item.msgId, itemNow)) continue
                            val ids = item.text.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                            val sent = bleTransport.sendMessageSeenAck(routePeerId, ids)
                            outboxInFlightTracker.clearInFlight(item.msgId)
                            if (sent) {
                                recordSentSeenAckMsgIds(ids)
                                runCatching { pendingOutboxDao.deleteByMsgId(item.msgId) }
                            }
                        }
                    }
                    return@withLock
                }

                // BLE channel not yet ready: even if exponential retry backoff hasn't elapsed yet for
                // online fallback, proactively connect GATT whenever actionable outbox messages exist
                // and the peer has a discovered/known BLE MAC.
                val macLookupAliases = expandedAliases + matchedPeers.mapNotNull { p ->
                    p.displayName.trim().takeIf { it.isNotEmpty() && !it.startsWith("Layover Peer (", ignoreCase = true) }
                }
                val latestMac = bleTransport.getLatestDiscoveredMacForPeer(routePeerId, macLookupAliases)
                val consecutiveFailures = outboxInFlightTracker.consecutiveProactiveConnectFailures(peerKey)
                val shouldProactiveConnect = HybridMessagingPolicy.shouldInitiateProactiveBleConnectForOutbox(
                    hasPendingOutboxForPeer = true,
                    isBleReadyForPeer = false,
                    isClientConnecting = bleTransport.isClientConnecting(),
                    isBluetoothEnabled = isBluetoothEnabled(),
                    hasDiscoveredMacOrAlias = !latestMac.isNullOrBlank(),
                    nowMillis = peerNow,
                    lastConnectAttemptMillis = outboxInFlightTracker.lastProactiveConnectMillis(peerKey),
                    consecutiveConnectFailures = consecutiveFailures
                )
                if (shouldProactiveConnect) {
                    outboxInFlightTracker.recordProactiveConnectAttempt(peerKey, peerNow)
                    LayoverFileLogger.log(
                        "Outbox flush ($reason): bleReady=false & clientConnecting=false; " +
                            "proactively connecting GATT to latest MAC=$latestMac for peerId=$routePeerId " +
                            "(actionableCount=${actionable.size}, priorFailures=$consecutiveFailures)"
                    )
                    if (bleTransport.initiateProactiveOutboxGattConnect(routePeerId, macLookupAliases)) {
                        launchProactiveOutboxHandshakeAndFlush(
                            routePeerId = routePeerId,
                            peerKey = peerKey,
                            reason = "outbox_sweep_connected"
                        )
                    }
                } else if (latestMac.isNullOrBlank() && isBluetoothEnabled() && !bleTransport.isClientConnecting()) {
                    bleTransport.resumeScanningForOutboxIfNeeded()
                }

                if (dueItems.isEmpty()) return@withLock

                LayoverFileLogger.log(
                    "Outbox flush ($reason): peerKey=$peerKey, routePeerId=$routePeerId, " +
                        "bleReady=false, clientConnecting=${bleTransport.isClientConnecting()}, " +
                        "latestMac=$latestMac, dueCount=${dueItems.size}"
                )

                // Concurrently attempt Online fallback via SignalingWS for due items not already in-flight
                for (item in dueItems) {
                    val itemNow = System.currentTimeMillis()
                    if (!outboxInFlightTracker.tryMarkInFlight(item.msgId, itemNow)) continue
                    val sentOnline = tryDeliverOutboxItemOnline(item)
                    if (!sentOnline || item.payloadType != OutboxPayloadType.CHAT_ENCRYPTED.name) {
                        outboxInFlightTracker.clearInFlight(item.msgId)
                    }
                }
            }
        }
        refreshPendingOutboxCacheFromDb()
    }

    private fun advanceOutgoingMessageDeliveryStatus(
        msgIds: Collection<String>,
        newStatus: MessageDeliveryStatus,
        eventTimestampMillis: Long = System.currentTimeMillis()
    ) {
        val cleanIds = msgIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanIds.isEmpty()) return

        val newRank = deliveryStatusRank(newStatus)
        cleanIds.forEach { id ->
            highestDeliveryStatusByMsgId.compute(id) { _, existing ->
                if (existing == null || newRank > deliveryStatusRank(existing.first)) {
                    newStatus to eventTimestampMillis
                } else {
                    existing
                }
            }
        }
        if (highestDeliveryStatusByMsgId.size > 2_000) {
            val iterator = highestDeliveryStatusByMsgId.keys.iterator()
            var removed = 0
            while (iterator.hasNext() && removed < 500) {
                iterator.next()
                iterator.remove()
                removed++
            }
        }

        var updatedSnapshot: Map<String, List<ChatMessage>>? = null
        _uiState.update { state ->
            val (updatedMap, modified) = applyMessageDeliveryStatusUpdate(
                chatMessages = state.chatMessages,
                msgIds = cleanIds,
                newStatus = newStatus,
                eventTimestampMillis = eventTimestampMillis
            )
            if (modified) {
                updatedSnapshot = updatedMap
                state.copy(chatMessages = updatedMap)
            } else {
                state
            }
        }
        updatedSnapshot?.let { persistChatHistory(it) }

        // Immediately execute monotonic Room SQL UPDATE across all peerKey aliases so Room never
        // stays stale and concurrent lower-rank writes cannot downgrade SEEN.
        scope.launch(Dispatchers.IO) {
            runCatching {
                when (newStatus) {
                    MessageDeliveryStatus.SEEN ->
                        chatMessageDao.markOutgoingMessagesSeen(cleanIds, eventTimestampMillis)
                    MessageDeliveryStatus.DELIVERED ->
                        chatMessageDao.markOutgoingMessagesDelivered(cleanIds, eventTimestampMillis)
                    MessageDeliveryStatus.SENT ->
                        chatMessageDao.markOutgoingMessagesSent(cleanIds)
                    MessageDeliveryStatus.SENDING -> Unit
                }
            }.onFailure { err ->
                LayoverFileLogger.logError("Room: failed to update outgoing delivery status ($newStatus) for $cleanIds", err)
            }
        }
    }

    fun startDiscoveryIfEligible() {
        if (!isSetupComplete()) return
        if (!BlePermissionHelper.hasAllRequiredPermissions(appContext)) return
        if (!isBluetoothEnabled()) return
        if (!_uiState.value.isScanning) {
            bleTransport.stopDiscovery()
            return
        }
        val visible = _uiState.value.userProfile.isVisibleToNearby && _hasSetUsername.value
        bleTransport.startDiscovery(visible)
    }

    suspend fun generateServerOnlineId(): Result<String> {
        onlineIdentityManager.loadPersistedState()
        return apiClient.generateOnlineId()
    }

    suspend fun checkOnlineIdAvailability(onlineId: String): Result<Boolean> {
        onlineIdentityManager.loadPersistedState()
        val cleanId = onlineId.trim()
        val baseUrl = apiClient.currentHttpBaseUrl()
        LayoverFileLogger.log("Auth: check-id requested for onlineId=$cleanId (baseUrl=$baseUrl)")
        val result = apiClient.checkOnlineIdAvailability(cleanId)
        result.onSuccess { available ->
            LayoverFileLogger.log("Auth: check-id result for onlineId=$cleanId -> available=$available")
        }.onFailure { err ->
            val detail = LayoverApiClient.formatThrowableForDiagnostics(err)
            Log.w(TAG, "Auth: check-id failed for onlineId=$cleanId -> $detail")
            LayoverFileLogger.logError("Auth: check-id failed for onlineId=$cleanId -> $detail")
        }
        return result
    }

    suspend fun requestSignupOtp(
        onlineId: String,
        username: String,
        email: String,
        age: Int,
        gender: GenderOption
    ): Result<Unit> {
        onlineIdentityManager.loadPersistedState()
        val cleanId = onlineId.trim()
        val cleanUsername = username.trim()
        val cleanEmail = email.trim().lowercase()
        val baseUrl = apiClient.currentHttpBaseUrl()
        LayoverFileLogger.log(
            "Auth: signup/request-otp requested for onlineId=$cleanId, username=$cleanUsername, " +
                "email=$cleanEmail, baseUrl=$baseUrl"
        )
        val result = apiClient.requestSignupOtp(
            onlineId = cleanId,
            username = cleanUsername,
            email = cleanEmail,
            age = age,
            gender = gender.name
        )
        result.onSuccess {
            LayoverFileLogger.log("Auth: signup/request-otp succeeded for onlineId=$cleanId, email=$cleanEmail")
        }.onFailure { err ->
            val detail = LayoverApiClient.formatThrowableForDiagnostics(err)
            Log.w(TAG, "Auth: signup/request-otp failed for onlineId=$cleanId -> $detail")
            LayoverFileLogger.logError("Auth: signup/request-otp failed for onlineId=$cleanId -> $detail")
        }
        return result
    }

    suspend fun verifySignupOtp(
        onlineId: String,
        username: String,
        email: String,
        otp: String,
        age: Int,
        gender: GenderOption
    ): Result<Unit> {
        onlineIdentityManager.loadPersistedState()
        val cleanId = onlineId.trim()
        val cleanUsername = username.trim()
        val cleanEmail = email.trim().lowercase()
        val baseUrl = apiClient.currentHttpBaseUrl()
        LayoverFileLogger.log(
            "Auth: signup/verify-otp requested for onlineId=$cleanId, username=$cleanUsername, " +
                "email=$cleanEmail, baseUrl=$baseUrl"
        )
        val localPublicKey = onlineIdentityManager.ensureKeyPairPublicKeyBase64()
        val generatedBackupKeyB64 = backupManager.generateRandomBackupKeyB64()
        val response = apiClient.verifySignupOtp(
            onlineId = cleanId,
            username = cleanUsername,
            email = cleanEmail,
            otp = otp.trim(),
            age = age,
            gender = gender.name,
            deviceId = localDeviceId,
            onlinePublicKey = localPublicKey,
            backupKeyB64 = generatedBackupKeyB64
        )
        response.onFailure { err ->
            val detail = LayoverApiClient.formatThrowableForDiagnostics(err)
            Log.w(TAG, "Auth: signup/verify-otp failed for onlineId=$cleanId -> $detail")
            LayoverFileLogger.logError("Auth: signup/verify-otp failed for onlineId=$cleanId -> $detail")
        }
        return response.map { auth ->
            LayoverFileLogger.log(
                "Auth: signup/verify-otp succeeded for onlineId=${auth.user.onlineId}, username=${auth.user.username}"
            )
            onlineIdentityManager.saveAuthToken(auth.token)
            val persistedIdentity = onlineIdentityManager.setServerAssignedIdentity(
                username = auth.user.username,
                onlineKey = auth.user.onlineId
            )
            handleLocalOnlineIdentityReady(persistedIdentity)
            confirmInitialProfile(
                chosenName = auth.user.username,
                chosenGender = gender,
                chosenAge = age
            )
            backupManager.persistBackupKeyForSignUp(auth.user.backupKeyB64 ?: generatedBackupKeyB64)
            if (hasLocalOwnAvatar()) {
                uploadOwnAvatarInBackground(reason = "signup_dp_sync")
            }
        }
    }

    suspend fun requestLoginOtp(identifier: String): Result<String> {
        onlineIdentityManager.loadPersistedState()
        val cleanIdentifier = identifier.trim()
        val baseUrl = apiClient.currentHttpBaseUrl()
        LayoverFileLogger.log(
            "Auth: login/request-otp requested for identifier=$cleanIdentifier, baseUrl=$baseUrl"
        )
        val result = apiClient.requestLoginOtp(
            identifier = cleanIdentifier,
            deviceId = localDeviceId
        )
        result.onSuccess { maskedEmail ->
            LayoverFileLogger.log(
                "Auth: login/request-otp succeeded for identifier=$cleanIdentifier -> maskedEmail=$maskedEmail"
            )
        }.onFailure { err ->
            val detail = LayoverApiClient.formatThrowableForDiagnostics(err)
            Log.w(TAG, "Auth: login/request-otp failed for identifier=$cleanIdentifier -> $detail")
            LayoverFileLogger.logError("Auth: login/request-otp failed for identifier=$cleanIdentifier -> $detail")
        }
        return result
    }

    suspend fun verifyLoginOtp(
        identifier: String,
        otp: String
    ): Result<Unit> {
        onlineIdentityManager.loadPersistedState()
        val cleanIdentifier = identifier.trim()
        val baseUrl = apiClient.currentHttpBaseUrl()
        LayoverFileLogger.log(
            "Auth: login/verify-otp requested for identifier=$cleanIdentifier, baseUrl=$baseUrl"
        )
        val localPublicKey = onlineIdentityManager.ensureKeyPairPublicKeyBase64()
        val response = apiClient.verifyLoginOtp(
            identifier = cleanIdentifier,
            otp = otp.trim(),
            deviceId = localDeviceId,
            onlinePublicKey = localPublicKey
        )
        response.onFailure { err ->
            val detail = LayoverApiClient.formatThrowableForDiagnostics(err)
            Log.w(TAG, "Auth: login/verify-otp failed for identifier=$cleanIdentifier -> $detail")
            LayoverFileLogger.logError("Auth: login/verify-otp failed for identifier=$cleanIdentifier -> $detail")
        }
        return response.map { auth ->
            LayoverFileLogger.log(
                "Auth: login/verify-otp succeeded for onlineId=${auth.user.onlineId}, username=${auth.user.username}"
            )
            onlineIdentityManager.saveAuthToken(auth.token)
            val persistedIdentity = onlineIdentityManager.setServerAssignedIdentity(
                username = auth.user.username,
                onlineKey = auth.user.onlineId
            )
            handleLocalOnlineIdentityReady(persistedIdentity)
            val resolvedGender = GenderOption.fromLabelOrName(auth.user.gender)
            val resolvedAge = auth.user.age?.takeIf { it in 13..120 } ?: 18
            confirmInitialProfile(
                chosenName = auth.user.username,
                chosenGender = resolvedGender,
                chosenAge = resolvedAge
            )
            if (hasLocalOwnAvatar()) {
                uploadOwnAvatarInBackground(reason = "login_dp_sync")
            } else if (auth.user.avatarUpdatedAtMillis != null) {
                downloadAndApplyOwnAvatarOnLogin(auth.token, auth.user.onlineId)
            }
            val restoreOutcome = backupManager.restoreBackupOnOtpLogin(
                authToken = auth.token,
                serverBackupKeyB64 = auth.user.backupKeyB64
            )
            hydrateHistoryAndKnownPeersFromRoomNow(
                logAsRestoreRehydration = restoreOutcome.restoredFromServer ||
                    restoreOutcome.messagesRestored > 0 ||
                    restoreOutcome.peersRestored > 0
            )
        }
    }

    suspend fun logoutCurrentUser(): Result<Unit> = runCatching {
        val currentOnlineId = _uiState.value.userProfile.onlineKey
            ?: onlineIdentityManager.identity.value?.onlineKey
            ?: "<unknown>"
        LayoverFileLogger.log("Auth: logout requested for onlineId=$currentOnlineId")

        // 1. Best-effort encrypted backup before disconnecting
        runCatching { backupChatsAndMediaNow() }
            .onFailure { err ->
                LayoverFileLogger.logError("Auth: best-effort pre-logout backup failed", err)
            }

        // 2. Notify server to release active single-device session
        val token = onlineIdentityManager.getAuthToken()?.trim().orEmpty()
        if (token.isNotEmpty()) {
            val logoutResult = apiClient.logout(token)
            logoutResult.onSuccess {
                LayoverFileLogger.log("Auth: server logout succeeded for onlineId=$currentOnlineId")
            }.onFailure { err ->
                val detail = LayoverApiClient.formatThrowableForDiagnostics(err)
                Log.w(TAG, "Auth: server logout failed for onlineId=$currentOnlineId -> $detail")
                LayoverFileLogger.logError("Auth: server logout failed for onlineId=$currentOnlineId -> $detail")
            }
        }

        // 3. Cancel background tasks, disconnect SignalingWS / active call / BLE & clear all local storage
        debouncedBackupJob?.cancel()
        debouncedBackupJob = null
        outboxSweepJob?.cancel()
        outboxSweepJob = null
        hasPendingBackupChanges = false
        stopPresenceHeartbeatJob()

        onlineVoiceCallController.disconnectSignaling()
        bleTransport.stopDiscovery()
        gattSessionManager.disconnect()
        BleProximityService.stop(appContext)
        bleDiscoveryManager.clearDiscoveredPeers()
        bleTransport.updateSafetySettings(blocked = emptySet(), muted = emptySet())
        bleTransport.resetDiagnosticsCounters()
        PeerAliasRegistry.clear()

        onlineIdentityManager.clearSession()
        backupManager.clearLocalBackupCredentials()

        kotlinx.coroutines.withContext(Dispatchers.IO) {
            runCatching { database.clearAllTables() }
                .onFailure { err ->
                    LayoverFileLogger.logError("Auth: failed clearing Room tables on logout", err)
                }
            runCatching { clearUserSharedPreferences(prefs, localDeviceId) }
                .onFailure { err ->
                    LayoverFileLogger.logError("Auth: failed clearing SharedPreferences on logout", err)
                }
            peerDpCacheStore.clearAll()
            wipeLocalUserStorageDirectories(appContext.filesDir, appContext.cacheDir)
        }

        // 4. Reset all in-memory trackers, caches, and StateFlows
        unreadTracker.reset()
        outgoingDeclineTracker.reset()
        acceptedPeerIds = emptySet()
        peerOnlineKeyByAlias.clear()
        peerDisplayNameByOnlineKey.clear()
        peerPinnedPublicKeyByOnlineKey.clear()
        knownPeerLastInteractionByAlias.clear()
        explicitPeerPresenceByAlias.clear()
        peersNotifiedOnline.clear()
        cachedPeerMetaByAlias.clear()
        inFlightOnlineAvatarKeys.clear()
        lastOnlineAvatarAttemptMillis.clear()
        lastOnlineAvatarSucceededKeys.clear()
        pendingOnlinePhotoFallbacksByPeerKey.clear()
        pendingOutboxPeerAliasesCache.clear()
        recentlySentOnlineAcks.clear()
        sentSeenAckMsgIds.clear()
        highestDeliveryStatusByMsgId.clear()
        lastAcceptedDialogMsByPeerKey.clear()

        _incomingRequestPeer.value = null
        _acceptedRequestPeer.value = null
        _activeChatPeerId.value = null
        openChatRoutePeerId = null
        _hasSetUsername.value = false

        _uiState.update { current ->
            val resetState = buildLoggedOutUiState(
                current = current.copy(
                    diagnostics = bleTransport.diagnosticsTracker.diagnosticsState.value
                ),
                localDeviceId = localDeviceId
            )
            bleTransport.updateProfile(resetState.userProfile)
            resetState
        }
        LayoverFileLogger.log("Auth: logout completed; all local data and media cleared.")
    }

    suspend fun backupChatsAndMediaNow(): Result<Long> {
        debouncedBackupJob?.cancel()
        debouncedBackupJob = null
        syncChatHistoryToRoomNow(_uiState.value.chatMessages)
        return backupManager.backupChatsAndMediaNow().onSuccess {
            hasPendingBackupChanges = false
        }
    }

    private fun scheduleDebouncedBackup(reason: String) {
        hasPendingBackupChanges = true
        if (!backupManager.hasBackupKey()) return
        debouncedBackupJob?.cancel()
        debouncedBackupJob = scope.launch(Dispatchers.IO) {
            delay(BACKUP_DEBOUNCE_MS)
            LayoverFileLogger.log("BackupManager: running debounced background backup (reason=$reason)")
            backupChatsAndMediaNow()
        }
    }

    private fun triggerBestEffortBackgroundBackup(reason: String) {
        debouncedBackupJob?.cancel()
        debouncedBackupJob = null
        scope.launch(Dispatchers.IO) {
            LayoverFileLogger.log("BackupManager: running best-effort background backup (reason=$reason)")
            backupChatsAndMediaNow()
        }
    }

    private fun hasLocalOwnAvatar(): Boolean {
        val profile = _uiState.value.userProfile
        if (profile.avatarBytes?.isNotEmpty() == true) return true
        if (profile.compactTransferAvatarBytes?.isNotEmpty() == true) return true
        val fullResPath = profile.fullResAvatarFilePath?.trim()
        return !fullResPath.isNullOrEmpty() && File(fullResPath).let { it.exists() && it.length() > 0L }
    }

    private fun uploadOwnAvatarInBackground(reason: String, overrideJpegBytes: ByteArray? = null) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val authToken = onlineIdentityManager.getAuthToken()?.trim().orEmpty()
                if (authToken.isEmpty()) return@runCatching
                val profile = _uiState.value.userProfile
                val fullResBytes = profile.fullResAvatarFilePath
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { path ->
                        val file = File(path)
                        if (file.exists() && file.isFile && file.length() in 1L..ONLINE_AVATAR_MAX_BYTES.toLong()) {
                            runCatching { file.readBytes() }.getOrNull()
                        } else {
                            null
                        }
                    }
                val jpegBytes = overrideJpegBytes?.takeIf { it.isNotEmpty() && it.size <= ONLINE_AVATAR_MAX_BYTES }
                    ?: fullResBytes
                    ?: profile.avatarBytes?.takeIf { it.isNotEmpty() && it.size <= ONLINE_AVATAR_MAX_BYTES }
                    ?: profile.compactTransferAvatarBytes?.takeIf { it.isNotEmpty() && it.size <= ONLINE_AVATAR_MAX_BYTES }
                    ?: return@runCatching

                val result = apiClient.uploadAvatar(authToken, jpegBytes)
                result.onSuccess { updatedAt ->
                    LayoverFileLogger.log(
                        "Online DP: uploaded own avatar (reason=$reason, bytes=${jpegBytes.size}, updatedAt=$updatedAt)"
                    )
                }.onFailure { err ->
                    LayoverFileLogger.logError("Online DP: failed to upload own avatar (reason=$reason)", err)
                }
            }.onFailure { err ->
                LayoverFileLogger.logError("Online DP: unexpected error uploading own avatar (reason=$reason)", err)
            }
        }
    }

    private suspend fun downloadAndApplyOwnAvatarOnLogin(authToken: String, onlineId: String) {
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            runCatching {
                val downloadResult = apiClient.downloadAvatar(authToken, onlineId)
                val jpegBytes = downloadResult.getOrNull() ?: return@runCatching
                if (jpegBytes.isEmpty()) return@runCatching

                val savedFullRes = peerDpCacheStore.saveOwnFullResAvatar(jpegBytes)
                val compactBytes = BleProximityTransport.ensureCompactBleAvatarBytes(jpegBytes) ?: jpegBytes
                val now = System.currentTimeMillis()
                val editor = prefs.edit()
                    .putString("avatar_base64", Base64.encodeToString(jpegBytes, Base64.NO_WRAP))
                    .putString("avatar_compact_base64", Base64.encodeToString(compactBytes, Base64.NO_WRAP))
                    .putLong("avatar_updated_at", now)
                if (savedFullRes != null) {
                    editor.putString("full_res_avatar_path", savedFullRes.first.absolutePath)
                    editor.putString("full_res_avatar_sha256", savedFullRes.second)
                }
                editor.apply()

                _uiState.update { current ->
                    val updatedProfile = current.userProfile.copy(
                        avatarBytes = jpegBytes,
                        compactTransferAvatarBytes = compactBytes,
                        fullResAvatarFilePath = savedFullRes?.first?.absolutePath ?: current.userProfile.fullResAvatarFilePath,
                        fullResAvatarSha256 = savedFullRes?.second ?: current.userProfile.fullResAvatarSha256
                    )
                    bleTransport.updateProfile(updatedProfile)
                    current.copy(userProfile = updatedProfile)
                }
                LayoverFileLogger.log("Online DP: downloaded and applied own avatar on login (bytes=${jpegBytes.size})")
            }.onFailure { err ->
                LayoverFileLogger.logError("Online DP: failed to download own avatar on login", err)
            }
        }
    }

    private fun onlineAvatarCacheFile(normalizedOnlineKey: String): File? {
        val safeKey = BackupSnapshotCodec.sanitizeMediaFileId(normalizedOnlineKey.trim().lowercase()) ?: return null
        val dir = File(appContext.filesDir, ONLINE_AVATARS_DIR_NAME)
        return File(dir, "$safeKey.jpg")
    }

    /**
     * Online-first peer DP loader: checks local `filesDir/layover_avatars/<onlineKey>.jpg` cache,
     * deduplicates in-flight HTTP downloads, and updates `LayoverUiState.nearbyPeers` immediately
     * when the online DP arrives. Falls back cleanly to existing BLE avatar transfer/cache when
     * offline or when the server has no avatar (404).
     */
    fun ensurePeerOnlineAvatarLoaded(rawOnlineKey: String?, forceRefresh: Boolean = false) {
        val normalizedKey = rawOnlineKey?.trim()?.lowercase()?.takeIf { OnlineIdentityRules.isValidOnlineKey(it) }
            ?: return
        val selfOnlineKey = _uiState.value.userProfile.onlineKey?.trim()?.lowercase()
        if (!selfOnlineKey.isNullOrEmpty() && normalizedKey == selfOnlineKey) return

        val cacheFile = onlineAvatarCacheFile(normalizedKey) ?: return
        if (cacheFile.exists() && cacheFile.isFile && cacheFile.length() > 0L) {
            val needsHydration = _uiState.value.nearbyPeers.any { peer ->
                peerMatchesOnlineKey(peer, normalizedKey) &&
                    peer.avatar.croppedFullResPath != cacheFile.absolutePath
            }
            if (needsHydration) {
                scope.launch(Dispatchers.IO) {
                    val cachedBytes = runCatching { cacheFile.readBytes() }.getOrNull()
                    if (cachedBytes != null && cachedBytes.isNotEmpty()) {
                        applyOnlineAvatarToMatchingPeers(normalizedKey, cacheFile, cachedBytes)
                    }
                }
            }
        }

        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val lastAttempt = lastOnlineAvatarAttemptMillis[normalizedKey] ?: 0L
            val ttl = if (normalizedKey in lastOnlineAvatarSucceededKeys) {
                PEER_AVATAR_REFRESH_TTL_MS
            } else {
                PEER_AVATAR_RETRY_BACKOFF_MS
            }
            if (lastAttempt > 0L && (now - lastAttempt) < ttl) {
                return
            }
        }

        if (!inFlightOnlineAvatarKeys.add(normalizedKey)) return
        scope.launch(Dispatchers.IO) {
            try {
                val authToken = onlineIdentityManager.getAuthToken()?.trim().orEmpty()
                if (authToken.isEmpty()) return@launch
                lastOnlineAvatarAttemptMillis[normalizedKey] = System.currentTimeMillis()
                val result = apiClient.downloadAvatar(authToken, normalizedKey)
                result.onSuccess { jpegBytes ->
                    lastOnlineAvatarSucceededKeys.add(normalizedKey)
                    if (jpegBytes != null && jpegBytes.isNotEmpty()) {
                        if (writeBytesAtomically(cacheFile, jpegBytes)) {
                            applyOnlineAvatarToMatchingPeers(normalizedKey, cacheFile, jpegBytes)
                            LayoverFileLogger.log(
                                "Online DP: downloaded & cached avatar for onlineKey=$normalizedKey (bytes=${jpegBytes.size})"
                            )
                        }
                    }
                }.onFailure { err ->
                    lastOnlineAvatarSucceededKeys.remove(normalizedKey)
                    LayoverFileLogger.logThrottled(
                        "online_dp_fail_$normalizedKey",
                        "Online DP: fetch failed for $normalizedKey (${err.message}); keeping BLE fallback."
                    )
                }
            } finally {
                inFlightOnlineAvatarKeys.remove(normalizedKey)
            }
        }
    }

    private fun peerMatchesOnlineKey(peer: NearbyPeer, normalizedOnlineKey: String): Boolean {
        if (peer.onlineKey.equals(normalizedOnlineKey, ignoreCase = true)) return true
        if (peerOnlineKeyByAlias[peer.id.lowercase()].equals(normalizedOnlineKey, ignoreCase = true)) return true
        if (peer.handle.isNotBlank() &&
            peerOnlineKeyByAlias[peer.handle.lowercase()].equals(normalizedOnlineKey, ignoreCase = true)
        ) {
            return true
        }
        return peer.id.equals("peer_online_$normalizedOnlineKey", ignoreCase = true)
    }

    private fun applyOnlineAvatarToMatchingPeers(
        normalizedOnlineKey: String,
        cachedFile: File,
        jpegBytes: ByteArray
    ) {
        val compactBytes = BleProximityTransport.ensureCompactBleAvatarBytes(jpegBytes) ?: jpegBytes
        val digest = PeerDpCacheStore.computeAvatarDigest(compactBytes)
        val existingMeta = cachedPeerMetaByAlias[normalizedOnlineKey]
        cachedPeerMetaByAlias[normalizedOnlineKey] = CachedPeerProfileMeta(
            displayName = existingMeta?.displayName,
            gender = existingMeta?.gender,
            age = existingMeta?.age,
            avatarBytes = compactBytes
        )

        _uiState.update { current ->
            var modified = false
            val updatedPeers = current.nearbyPeers.map { peer ->
                if (peerMatchesOnlineKey(peer, normalizedOnlineKey)) {
                    modified = true
                    if (peer.id.isNotBlank()) {
                        val prevIdMeta = cachedPeerMetaByAlias[peer.id]
                        cachedPeerMetaByAlias[peer.id] = CachedPeerProfileMeta(
                            displayName = prevIdMeta?.displayName ?: peer.displayName,
                            gender = prevIdMeta?.gender ?: peer.gender,
                            age = prevIdMeta?.age ?: peer.age,
                            avatarBytes = compactBytes
                        )
                    }
                    peer.copy(
                        avatar = peer.avatar.copy(
                            avatarBase64OrBytes = compactBytes,
                            croppedFullResPath = cachedFile.absolutePath,
                            croppedFullResDigest = digest
                        )
                    )
                } else {
                    peer
                }
            }
            if (modified) current.copy(nearbyPeers = updatedPeers) else current
        }
    }

    private fun requestPeerFullResDpOnlineFirst(peerId: String, avatarDigest: String) {
        val matchedPeers = findAllMatchingPeers(_uiState.value.nearbyPeers, peerId)
        val matchedPeer = matchedPeers.firstOrNull()
        val targetPeerId = matchedPeer?.id?.takeIf { it.isNotBlank() } ?: peerId
        val peerOnlineKey = resolvePeerOnlineKeyForPeer(targetPeerId, matchedPeers)

        if (!peerOnlineKey.isNullOrBlank()) {
            scope.launch(Dispatchers.IO) {
                val authToken = onlineIdentityManager.getAuthToken()?.trim().orEmpty()
                if (authToken.isNotEmpty()) {
                    val result = apiClient.downloadAvatar(authToken, peerOnlineKey)
                    val bytes = result.getOrNull()
                    val cacheFile = onlineAvatarCacheFile(peerOnlineKey)
                    if (bytes != null && bytes.isNotEmpty() && cacheFile != null && writeBytesAtomically(cacheFile, bytes)) {
                        lastOnlineAvatarAttemptMillis[peerOnlineKey.lowercase()] = System.currentTimeMillis()
                        lastOnlineAvatarSucceededKeys.add(peerOnlineKey.lowercase())
                        applyOnlineAvatarToMatchingPeers(peerOnlineKey.lowercase(), cacheFile, bytes)
                        LayoverFileLogger.log("Online DP: full-res DP loaded over internet for peerId=$targetPeerId")
                        return@launch
                    }
                }
                // Fallback to BLE/Hotspot DP transfer if offline or server returned 404/error
                val stableSeeds = listOfNotNull(peerId, matchedPeer?.id, matchedPeer?.handle)
                    .filter { it.isNotBlank() }
                val expandedAliases = (
                    PeerAliasRegistry.resolveStableIdentifiers(stableSeeds) + stableSeeds
                ).filter { it.isNotBlank() }.toSet()
                wifiPhotoTransferManager.requestPeerFullResDp(
                    peerId = targetPeerId,
                    peerAliases = expandedAliases,
                    avatarDigest = avatarDigest
                )
            }
            return
        }

        val stableSeeds = listOfNotNull(peerId, matchedPeer?.id, matchedPeer?.handle)
            .filter { it.isNotBlank() }
        val expandedAliases = (
            PeerAliasRegistry.resolveStableIdentifiers(stableSeeds) + stableSeeds
        ).filter { it.isNotBlank() }.toSet()
        wifiPhotoTransferManager.requestPeerFullResDp(
            peerId = targetPeerId,
            peerAliases = expandedAliases,
            avatarDigest = avatarDigest
        )
    }

    private fun sendPhotoOnlineFirstOrHotspotFallback(peerId: String, uriString: String) {
        val parsedUri = runCatching { Uri.parse(uriString) }.getOrNull()
        if (parsedUri == null) {
            setPhotoErrorForPeer(peerId, "Unable to read selected photo")
            return
        }

        scope.launch(Dispatchers.IO) {
            val matchedPeers = findAllMatchingPeers(_uiState.value.nearbyPeers, peerId)
            val matchedPeer = matchedPeers.firstOrNull()
            val routePeerId = matchedPeer?.id?.takeIf { it.isNotBlank() } ?: peerId
            val peerOnlineKey = resolvePeerOnlineKeyForPeer(routePeerId, matchedPeers)
            val authToken = onlineIdentityManager.getAuthToken()?.trim().orEmpty()
            val signalingReady = onlineVoiceCallController.isSignalingRegistered()

            val initialRoute = OnlinePhotoTransferPolicy.selectInitialPhotoRoute(
                hasAuthToken = authToken.isNotEmpty(),
                hasPeerOnlineKey = !peerOnlineKey.isNullOrBlank(),
                isSignalingRegistered = signalingReady
            )
            if (initialRoute == PhotoTransportRoute.LOCAL_HOTSPOT_FALLBACK) {
                LayoverFileLogger.log(
                    "Photo send: initial route=LOCAL_HOTSPOT_FALLBACK (hasAuth=${authToken.isNotEmpty()}, " +
                        "hasOnlineKey=${!peerOnlineKey.isNullOrBlank()}, signalingReady=$signalingReady)"
                )
                wifiPhotoTransferManager.sendPhotoFromUri(peerId, parsedUri)
                return@launch
            }

            // Load & validate photo size (<= 3 MB) before attempting online relay
            val loadResult = PhotoSizeValidator.loadAndValidatePhotoUri(appContext, parsedUri)
            if (loadResult is PhotoLoadResult.Rejected) {
                setPhotoErrorForPeer(routePeerId, loadResult.message)
                return@launch
            }
            val payload = (loadResult as PhotoLoadResult.Success).payload
            val cleanPeerOnlineKey = peerOnlineKey!!.trim().lowercase()

            val localIdentity = onlineVoiceCallController.getLocalOnlineIdentity()
            var peerPublicKey = resolvePinnedIdentityKeyForOnlineKey(cleanPeerOnlineKey)
            if (peerPublicKey.isNullOrBlank()) {
                val lookupResult = apiClient.lookupUserByOnlineId(cleanPeerOnlineKey, authToken)
                val fetchedKey = lookupResult.getOrNull()?.onlinePublicKey
                val canonical = VoiceCallE2eeHandshake.decodeEcP256PublicKey(fetchedKey)?.first
                if (!canonical.isNullOrBlank()) {
                    pinPeerIdentityPublicKey(cleanPeerOnlineKey, canonical)
                    peerPublicKey = canonical
                }
            }
            if (localIdentity == null || peerPublicKey.isNullOrBlank()) {
                LayoverFileLogger.log(
                    "Photo send: missing local identity or peer public key for onlineKey=$cleanPeerOnlineKey; " +
                        "falling back to LocalOnlyHotspot"
                )
                wifiPhotoTransferManager.sendPhotoFromUri(peerId, parsedUri)
                return@launch
            }

            val transferId = "ph_" + UUID.randomUUID().toString().replace("-", "").take(10)
            val messageId = "photo_$transferId"
            val now = System.currentTimeMillis()

            val encryptedBlob = runCatching {
                kotlinx.coroutines.withContext(Dispatchers.Default) {
                    OnlineChatCrypto.encryptRelayPhotoBytes(payload.bytes)
                }
            }.getOrNull()
            if (encryptedBlob == null) {
                wifiPhotoTransferManager.sendPhotoFromUri(peerId, parsedUri)
                return@launch
            }

            val uploadResult = apiClient.uploadRelayPhoto(
                authToken = authToken,
                transferId = transferId,
                encryptedBytes = encryptedBlob.ciphertext
            )
            if (uploadResult.isFailure) {
                LayoverFileLogger.logError(
                    "Photo send: online relay upload failed for transferId=$transferId; falling back to LocalOnlyHotspot",
                    uploadResult.exceptionOrNull()
                )
                wifiPhotoTransferManager.sendPhotoFromUri(peerId, parsedUri)
                return@launch
            }

            val profile = _uiState.value.userProfile
            val relayPayload = OnlinePhotoRelayPayload(
                transferId = transferId,
                keyB64 = encryptedBlob.keyB64,
                ivB64 = encryptedBlob.ivB64,
                messageId = messageId,
                sizeBytes = payload.bytes.size.toLong(),
                mimeType = payload.mimeType,
                fileName = "$transferId.jpg",
                timestampMillis = now,
                senderDeviceId = profile.handle.takeIf { it.isNotBlank() },
                senderDisplayName = profile.displayName.takeIf { it.isNotBlank() }
            )
            val encryptedEnvelope = OnlineChatCrypto.encryptPayload(
                kind = OnlineChatEnvelopeKind.PHOTO_RELAY,
                senderOnlineKey = localIdentity.onlineKey,
                receiverOnlineKey = cleanPeerOnlineKey,
                msgId = messageId,
                peerIdentityPublicKeyBase64 = peerPublicKey,
                plaintext = OnlineChatCrypto.encodePhotoRelayPlaintextJson(relayPayload)
            )
            if (encryptedEnvelope == null) {
                LayoverFileLogger.logError("Photo send: failed to encrypt signaling photo frame; falling back to LocalOnlyHotspot")
                wifiPhotoTransferManager.sendPhotoFromUri(peerId, parsedUri)
                return@launch
            }

            val fallbackEntry = PendingOnlinePhotoFallback(
                peerId = routePeerId,
                uriString = uriString,
                transferId = transferId,
                messageId = messageId,
                sentAtMillis = now
            )
            pendingOnlinePhotoFallbacksByPeerKey[cleanPeerOnlineKey] = fallbackEntry

            val frameSent = onlineVoiceCallController.sendOnlineChatEnvelope(
                toOnlineKey = cleanPeerOnlineKey,
                kind = OnlineChatEnvelopeKind.PHOTO_RELAY,
                msgId = messageId,
                ephemeralPublicKey = encryptedEnvelope.ephemeralPublicKeyBase64,
                senderIdentityPublicKey = localIdentity.publicKeyBase64,
                iv = encryptedEnvelope.ivBase64,
                ciphertext = encryptedEnvelope.ciphertextBase64
            )
            if (OnlinePhotoTransferPolicy.shouldFallbackToLocalHotspot(
                    uploadSucceeded = true,
                    signalingFrameSent = frameSent,
                    peerReportedOffline = false
                )
            ) {
                pendingOnlinePhotoFallbacksByPeerKey.remove(cleanPeerOnlineKey, fallbackEntry)
                LayoverFileLogger.log(
                    "Photo send: signaling frame dispatch failed for transferId=$transferId; falling back to LocalOnlyHotspot"
                )
                wifiPhotoTransferManager.sendPhotoFromUri(peerId, parsedUri)
                return@launch
            }

            val savedLocalFile = savePhotoBytesToPrivateDir(transferId, payload.bytes)
            val outgoingPhotoMsg = ChatMessage(
                id = messageId,
                senderId = "user",
                text = "",
                timestampLabel = formatMessageBubbleTimestamp(now),
                isOutgoing = true,
                timestampMillis = now,
                photoAttachment = PhotoAttachment(
                    transferId = transferId,
                    fileSizeBytes = payload.bytes.size.toLong(),
                    mimeType = payload.mimeType,
                    localFilePath = savedLocalFile?.absolutePath,
                    state = PhotoTransferState.COMPLETED,
                    progress = 1f
                ),
                deliveryStatus = MessageDeliveryStatus.SENT
            )
            clearPhotoErrorForPeer(routePeerId)
            appendPhotoMessageToState(routePeerId, outgoingPhotoMsg, isIncoming = false)
            LayoverFileLogger.log(
                "Photo send: delivered via online relay transferId=$transferId to onlineKey=$cleanPeerOnlineKey " +
                    "(bytes=${payload.bytes.size})"
            )
        }
    }

    private fun triggerHotspotPhotoFallbackAfterOnlineFailure(pending: PendingOnlinePhotoFallback) {
        scope.launch(Dispatchers.IO) {
            val matchedPeers = findAllMatchingPeers(_uiState.value.nearbyPeers, pending.peerId)
            val aliases = expandAllKnownAliasesForPeer(pending.peerId, matchedPeers)
            _uiState.update { state ->
                val removed = removeMessageFromHistory(
                    chatMessages = state.chatMessages,
                    msgId = pending.messageId,
                    peerAliases = aliases
                )
                if (removed.removedMessages.isNotEmpty()) {
                    persistChatHistory(removed.updatedChatMessages)
                    state.copy(chatMessages = removed.updatedChatMessages)
                } else {
                    state
                }
            }
            runCatching { chatMessageDao.deleteMessageById(pending.messageId) }
            runCatching { Uri.parse(pending.uriString) }
                .onSuccess { uri -> wifiPhotoTransferManager.sendPhotoFromUri(pending.peerId, uri) }
                .onFailure { setPhotoErrorForPeer(pending.peerId, "Unable to read selected photo") }
        }
    }

    private fun savePhotoBytesToPrivateDir(transferId: String, bytes: ByteArray): File? {
        val safeId = BackupSnapshotCodec.sanitizeMediaFileId(transferId) ?: return null
        val photosDir = File(appContext.filesDir, LayoverBackupManager.PHOTOS_DIR_NAME)
        val outFile = File(photosDir, "$safeId.jpg")
        return if (writeBytesAtomically(outFile, bytes)) outFile else null
    }

    private fun writeBytesAtomically(targetFile: File, bytes: ByteArray): Boolean {
        return runCatching {
            targetFile.parentFile?.let { parent ->
                if (!parent.exists()) parent.mkdirs()
            }
            val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp.${System.currentTimeMillis()}")
            tmpFile.writeBytes(bytes)
            if (!tmpFile.renameTo(targetFile)) {
                targetFile.writeBytes(bytes)
                tmpFile.delete()
            }
            true
        }.getOrDefault(false)
    }

    suspend fun lookupRemoteUserByOnlineId(rawOnlineId: String): Result<RemoteUserLookup?> {
        val trimmed = rawOnlineId.trim()
        if (!OnlineIdentityRules.isValidOnlineKey(trimmed)) {
            return Result.success(null)
        }
        val token = onlineIdentityManager.getAuthToken()
        if (token.isNullOrBlank()) {
            return Result.failure(IllegalStateException("NOT_AUTHENTICATED"))
        }
        return apiClient.lookupUserByOnlineId(trimmed, token)
    }

    fun confirmInitialProfile(chosenName: String, chosenGender: GenderOption, chosenAge: Int) {
        val cleanedName = chosenName.trim().take(LayoverBleConstants.MAX_NAME_BYTE_LENGTH)
        val visiblePref = true
        val updatedProfile = _uiState.value.userProfile.copy(
            displayName = cleanedName,
            gender = chosenGender,
            age = chosenAge,
            isVisibleToNearby = visiblePref
        )
        prefs.edit()
            .putString("display_name", cleanedName)
            .putString("gender", chosenGender.name)
            .putInt("age", chosenAge)
            .putBoolean("is_visible", true)
            .putBoolean("username_set", true)
            .apply()

        LayoverFileLogger.log("Confirmed profile: name=$cleanedName, gender=${chosenGender.name}, age=$chosenAge, visible=$visiblePref")
        Log.d(TAG, "Confirmed profile: name=$cleanedName, gender=${chosenGender.name}, age=$chosenAge")

        bleTransport.updateProfile(updatedProfile)
        _hasSetUsername.value = true
        _uiState.update { it.copy(userProfile = updatedProfile, isScanning = true) }

        // Generate/persist online_key and register on signaling server
        onlineVoiceCallController.syncUsernameAndConnect(cleanedName)

        if (isBackgroundListeningEligible()) {
            BleProximityService.syncServiceState(appContext)
        }
        if (isBleDiscoveryEligible()) {
            if (updatedProfile.isVisibleToNearby) {
                bleDiscoveryManager.startAdvertising(updatedProfile)
            }
            bleTransport.startDiscovery(updatedProfile.isVisibleToNearby)
        }
    }

    fun updateUiState(newState: LayoverUiState) {
        val oldState = _uiState.value
        val oldProfile = oldState.userProfile
        var resolvedFullResPath = newState.userProfile.fullResAvatarFilePath
        var resolvedFullResSha = newState.userProfile.fullResAvatarSha256
        newState.userProfile.pendingFullResAvatarBytes?.let { pendingBytes ->
            val saved = peerDpCacheStore.saveOwnFullResAvatar(pendingBytes)
            if (saved != null) {
                resolvedFullResPath = saved.first.absolutePath
                resolvedFullResSha = saved.second
                LayoverFileLogger.log(
                    "Saved own full-res avatar to disk: bytes=${pendingBytes.size}, sha256=${saved.second.take(12)}, path=${saved.first.absolutePath}"
                )
            } else {
                LayoverFileLogger.logError("Failed to save own full-res avatar (bytes=${pendingBytes.size})")
            }
        }
        val resolvedCompactBytes = newState.userProfile.compactTransferAvatarBytes
            ?.takeIf { it.isNotEmpty() }
            ?.let { BleProximityTransport.ensureCompactBleAvatarBytes(it) }
            ?: newState.userProfile.avatarBytes
                ?.takeIf { it.isNotEmpty() }
                ?.let { BleProximityTransport.ensureCompactBleAvatarBytes(it) }
        val sanitizedProfile = newState.userProfile.copy(
            displayName = newState.userProfile.displayName.trim().take(LayoverBleConstants.MAX_NAME_BYTE_LENGTH),
            compactTransferAvatarBytes = resolvedCompactBytes,
            fullResAvatarFilePath = resolvedFullResPath,
            fullResAvatarSha256 = resolvedFullResSha,
            pendingFullResAvatarBytes = null,
            isVisibleToNearby = _hasSetUsername.value,
            onlineKey = newState.userProfile.onlineKey ?: oldProfile.onlineKey,
            onlinePublicKey = newState.userProfile.onlinePublicKey ?: oldProfile.onlinePublicKey
        )
        val sanitizedBlocked = newState.blockedPeerIds
            .filter { PeerAliasRegistry.isStablePeerIdentifier(it) }
            .toSet()
        val sanitizedBlockedBy = newState.blockedByPeerIds
            .filter { PeerAliasRegistry.isStablePeerIdentifier(it) }
            .toSet()
        val sanitizedState = newState.copy(
            userProfile = sanitizedProfile,
            blockedPeerIds = sanitizedBlocked,
            blockedByPeerIds = sanitizedBlockedBy
        )
        bleTransport.updateProfile(sanitizedProfile)
        bleTransport.updateSafetySettings(
            blocked = sanitizedState.blockedPeerIds,
            muted = sanitizedState.mutedPeerIds
        )

        if (sanitizedState.blockedPeerIds != oldState.blockedPeerIds) {
            prefs.edit().putStringSet(KEY_BLOCKED_PEER_IDS, sanitizedState.blockedPeerIds.toSet()).apply()
            sanitizedState.blockedPeerIds.forEach { blockedId ->
                LayoverNotificationManager.cancelMessageNotification(appContext, blockedId)
                LayoverNotificationManager.cancelConnectionRequestNotification(appContext, blockedId)
            }
            val newlyBlocked = sanitizedState.blockedPeerIds - oldState.blockedPeerIds
            if (newlyBlocked.isNotEmpty()) {
                val normBlocked = newlyBlocked.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
                if (normBlocked.isNotEmpty()) {
                    scope.launch(Dispatchers.IO) {
                        runCatching { pendingOutboxDao.deleteAllForPeers(normBlocked) }
                    }
                }
            }
        }
        val newlyMutedIds: Set<String>
        val newlyUnmutedIds: Set<String>
        if (sanitizedState.mutedPeerIds != oldState.mutedPeerIds) {
            prefs.edit().putStringSet(KEY_MUTED_PEER_IDS, sanitizedState.mutedPeerIds.toSet()).apply()
            newlyMutedIds = sanitizedState.mutedPeerIds - oldState.mutedPeerIds
            newlyUnmutedIds = oldState.mutedPeerIds - sanitizedState.mutedPeerIds
            newlyMutedIds.forEach { mutedId ->
                LayoverNotificationManager.cancelMessageNotification(appContext, mutedId)
                LayoverNotificationManager.cancelConnectionRequestNotification(appContext, mutedId)
            }
            if (newlyMutedIds.isNotEmpty()) {
                bleTransport.purgePendingSeenAcksForPeer(newlyMutedIds)
                val normMuted = newlyMutedIds
                    .flatMap { id ->
                        val matched = findAllMatchingPeers(sanitizedState.nearbyPeers, id)
                        expandAllKnownAliasesForPeer(id, matched) + listOfNotNull(resolvePeerOnlineKeyForPeer(id, matched))
                    }
                    .map { it.trim().lowercase() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                if (normMuted.isNotEmpty()) {
                    scope.launch(Dispatchers.IO) {
                        runCatching { pendingOutboxDao.deleteSeenAcksForPeers(normMuted) }
                    }
                }
            }
            if (newlyUnmutedIds.isNotEmpty() && _isAppInForeground.value) {
                val activeChat = _activeChatPeerId.value
                if (!activeChat.isNullOrBlank()) {
                    scope.launch {
                        // Allow _uiState update below to settle before dispatching pending SEEN ACKs
                        delay(50)
                        sendPendingSeenAcksForChat(activeChat)
                    }
                }
            }
        } else {
            newlyMutedIds = emptySet()
            newlyUnmutedIds = emptySet()
        }
        if (sanitizedState.blockedByPeerIds != oldState.blockedByPeerIds) {
            prefs.edit().putStringSet(KEY_BLOCKED_BY_PEER_IDS, sanitizedState.blockedByPeerIds.toSet()).apply()
        }

        if (sanitizedProfile != oldProfile) {
            LayoverFileLogger.log(
                "UserProfile updated: name=${sanitizedProfile.displayName}, " +
                    "gender=${sanitizedProfile.gender.name}, visible=${sanitizedProfile.isVisibleToNearby}"
            )
            val editor = prefs.edit()
                .putString("display_name", sanitizedProfile.displayName)
                .putString("handle", sanitizedProfile.handle)
                .putString("gender", sanitizedProfile.gender.name)
                .putBoolean("is_visible", sanitizedProfile.isVisibleToNearby)
            val ageValue = sanitizedProfile.age
            if (ageValue != null) {
                editor.putInt("age", ageValue)
            } else {
                editor.remove("age")
            }
            sanitizedProfile.avatarBytes?.let {
                editor.putString("avatar_b64", Base64.encodeToString(it, Base64.NO_WRAP))
            }
            sanitizedProfile.compactTransferAvatarBytes?.let {
                editor.putString("compact_avatar_b64", Base64.encodeToString(it, Base64.NO_WRAP))
            }
            sanitizedProfile.croppedResolutionLabel?.let {
                editor.putString("cropped_resolution", it)
            }
            sanitizedProfile.fullResAvatarFilePath?.let {
                editor.putString("full_res_avatar_path", it)
            }
            sanitizedProfile.fullResAvatarSha256?.let {
                editor.putString("full_res_avatar_sha256", it)
            }
            if (sanitizedProfile.displayName.isNotBlank() &&
                sanitizedProfile.displayName != oldProfile.displayName
            ) {
                onlineVoiceCallController.syncUsernameAndConnect(sanitizedProfile.displayName)
            }
            val avatarChanged = !oldProfile.compactTransferAvatarBytes.contentEquals(sanitizedProfile.compactTransferAvatarBytes) ||
                !oldProfile.avatarBytes.contentEquals(sanitizedProfile.avatarBytes) ||
                oldProfile.fullResAvatarSha256 != sanitizedProfile.fullResAvatarSha256
            if (avatarChanged) {
                LayoverFileLogger.log("Avatar bytes changed; updating avatar_updated_at timestamp.")
                editor.putLong("avatar_updated_at", System.currentTimeMillis())
            }
            editor.apply()
            if (avatarChanged) {
                val uploadCandidate = newState.userProfile.pendingFullResAvatarBytes
                    ?.takeIf { it.isNotEmpty() && it.size <= ONLINE_AVATAR_MAX_BYTES }
                    ?: sanitizedProfile.avatarBytes?.takeIf { it.isNotEmpty() && it.size <= ONLINE_AVATAR_MAX_BYTES }
                    ?: sanitizedProfile.compactTransferAvatarBytes?.takeIf { it.isNotEmpty() }
                uploadOwnAvatarInBackground(reason = "profile_updated", overrideJpegBytes = uploadCandidate)
            }

            if (sanitizedProfile.isVisibleToNearby && _hasSetUsername.value && isBluetoothEnabled()) {
                bleDiscoveryManager.startAdvertising(sanitizedProfile)
            } else {
                bleDiscoveryManager.stopAdvertising()
            }
        }

        val compactBytes = sanitizedProfile.effectiveCompactAvatarBytes()
        val updatedNearbyPeers = sanitizedState.nearbyPeers.map { peer ->
            val isSelf = peer.id.equals(sanitizedProfile.handle, ignoreCase = true) ||
                (peer.displayName.isNotEmpty() && peer.displayName.equals(sanitizedProfile.displayName, ignoreCase = true))
            if (isSelf && compactBytes != null) {
                peer.copy(avatar = peer.avatar.copy(avatarBase64OrBytes = compactBytes))
            } else {
                peer
            }
        }

        val sanitizedChatMessages = preserveHighestDeliveryStatuses(
            currentChatMessages = _uiState.value.chatMessages,
            incomingChatMessages = sanitizedState.chatMessages.mapValues { (_, list) ->
                list.map { msg ->
                    if (msg.timestampMillis <= 0L) {
                        val safeTs = System.currentTimeMillis()
                        msg.copy(
                            timestampMillis = safeTs,
                            timestampLabel = formatMessageBubbleTimestamp(safeTs)
                        )
                    } else {
                        msg
                    }
                }
            },
            highestStatusByMsgId = highestDeliveryStatusByMsgId
        )

        if (sanitizedChatMessages != oldState.chatMessages) {
            persistChatHistory(sanitizedChatMessages)
        }

        val dedupedNearbyPeers = canonicalDeduplicatePeers(updatedNearbyPeers)
        _uiState.update { latest ->
            val mergedMessages = preserveHighestDeliveryStatuses(
                currentChatMessages = latest.chatMessages,
                incomingChatMessages = sanitizedChatMessages,
                highestStatusByMsgId = highestDeliveryStatusByMsgId
            )
            val updatedPresence = computePeerPresenceMap(
                peers = dedupedNearbyPeers,
                existingPresence = latest.peerPresence,
                mutedPeerIds = sanitizedState.mutedPeerIds,
                blockedPeerIds = sanitizedState.blockedPeerIds,
                blockedByPeerIds = sanitizedState.blockedByPeerIds
            )
            sanitizedState.copy(
                nearbyPeers = dedupedNearbyPeers,
                chatMessages = mergedMessages,
                peerPresence = updatedPresence,
                unreadCountsByPeerId = unreadTracker.snapshot(),
                customBackgroundPath = latest.customBackgroundPath,
                customBackgroundVersion = latest.customBackgroundVersion,
                lastBackupAtMillis = latest.lastBackupAtMillis,
                transport = bleTransport,
                diagnostics = bleTransport.diagnosticsTracker.diagnosticsState.value
            )
        }

        if (newlyMutedIds.isNotEmpty()) {
            newlyMutedIds
                .map { mutedId ->
                    findAllMatchingPeers(dedupedNearbyPeers, mutedId).firstOrNull()?.id?.takeIf { it.isNotBlank() }
                        ?: mutedId
                }
                .distinct()
                .forEach { canonicalPeerId ->
                    sendPresenceUpdateToPeer(peerId = canonicalPeerId, isOnline = false)
                }
        }
        if (newlyUnmutedIds.isNotEmpty() && _isAppInForeground.value) {
            newlyUnmutedIds
                .map { unmutedId ->
                    findAllMatchingPeers(dedupedNearbyPeers, unmutedId).firstOrNull()?.id?.takeIf { it.isNotBlank() }
                        ?: unmutedId
                }
                .distinct()
                .forEach { canonicalPeerId ->
                    sendPresenceUpdateToPeer(peerId = canonicalPeerId, isOnline = true)
                }
        }

        if (newState.isScanning != oldState.isScanning) {
            if (newState.isScanning) {
                if (isBackgroundListeningEligible()) {
                    BleProximityService.syncServiceState(appContext)
                }
                startDiscoveryIfEligible()
            } else {
                bleTransport.stopDiscovery()
                if (!isBackgroundListeningEligible()) {
                    BleProximityService.stop(appContext)
                }
            }
        }
    }

    fun saveCustomBackground(jpegBytes: ByteArray) {
        if (jpegBytes.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val savedFile = writeCustomBackgroundBytes(appContext.filesDir, jpegBytes)
            if (savedFile != null) {
                val updatedAt = System.currentTimeMillis()
                prefs.edit()
                    .putString(KEY_CUSTOM_BACKGROUND_PATH, savedFile.absolutePath)
                    .putLong(KEY_CUSTOM_BACKGROUND_UPDATED_AT, updatedAt)
                    .apply()
                _uiState.update { current ->
                    current.copy(
                        customBackgroundPath = savedFile.absolutePath,
                        customBackgroundVersion = updatedAt
                    )
                }
                LayoverFileLogger.log(
                    "Saved custom app background: bytes=${jpegBytes.size}, version=$updatedAt, path=${savedFile.absolutePath}"
                )
            } else {
                LayoverFileLogger.logError("Failed to save custom app background (bytes=${jpegBytes.size})")
            }
        }
    }

    fun clearCustomBackground() {
        scope.launch(Dispatchers.IO) {
            deleteCustomBackgroundFile(appContext.filesDir)
            prefs.edit()
                .remove(KEY_CUSTOM_BACKGROUND_PATH)
                .remove(KEY_CUSTOM_BACKGROUND_UPDATED_AT)
                .apply()
            _uiState.update { current ->
                current.copy(
                    customBackgroundPath = null,
                    customBackgroundVersion = 0L
                )
            }
            LayoverFileLogger.log("Cleared custom app background; reverted to default theme background.")
        }
    }

    fun requestConnectionToPeer(peerId: String) {
        if (peerId.isBlank()) return
        val currentPeers = _uiState.value.nearbyPeers
        val matchingPeers = findAllMatchingPeers(currentPeers, peerId)
        val targetPeer = matchingPeers.firstOrNull()
        val allAliases = (listOfNotNull(
            peerId,
            targetPeer?.id,
            targetPeer?.handle?.ifEmpty { null },
            targetPeer?.displayName?.ifEmpty { null },
            targetPeer?.onlineKey?.ifEmpty { null }
        ) + expandAllKnownAliasesForPeer(peerId, matchingPeers) + PeerAliasRegistry.resolveStableIdentifiers(peerId))
            .filter { it.isNotBlank() }
        val existingDeclineCount = maxOf(
            outgoingDeclineTracker.getDeclineCount(allAliases),
            matchingPeers.maxOfOrNull { it.declineCount } ?: 0
        )
        val currentStatus = targetPeer?.status ?: ConnectionStatus.NONE
        if (!ConnectionRequestPolicy.canSendConnectionRequest(currentStatus, existingDeclineCount)) {
            LayoverFileLogger.log(
                "Blocked outgoing CONNECTION_REQUEST to peerId=$peerId: status=$currentStatus, declineCount=$existingDeclineCount"
            )
            return
        }
        PeerAliasRegistry.linkAliases(allAliases)
        outgoingDeclineTracker.recordOutgoingRequestSent(allAliases)
        val targetId = targetPeer?.id?.takeIf { it.isNotBlank() } ?: peerId
        bleTransport.sendConnectionRequest(targetId)
        bleDiscoveryManager.updatePeerStatus(targetId, ConnectionStatus.REQUESTED)

        _uiState.update { state ->
            val matchedIds = findAllMatchingPeers(state.nearbyPeers, targetId).map { it.id }.toSet()
            val updatedPeers = canonicalDeduplicatePeers(
                state.nearbyPeers.map { peer ->
                    if (peer.id in matchedIds && peer.status != ConnectionStatus.ACCEPTED) {
                        peer.copy(
                            status = ConnectionStatus.REQUESTED,
                            declineCount = maxOf(peer.declineCount, existingDeclineCount)
                        )
                    } else {
                        peer
                    }
                }
            )
            state.copy(
                nearbyPeers = updatedPeers,
                outgoingDeclineCountsByPeerKey = outgoingDeclineTracker.snapshot()
            )
        }
    }

    fun acceptIncomingRequest(peerId: String, displayName: String) {
        LayoverFileLogger.log("Accepted connection request from peerId=$peerId ($displayName)")
        _incomingRequestPeer.value = null
        notificationEvaluator.clearRequestDedupe(peerId, displayName)
        LayoverNotificationManager.cancelConnectionRequestNotification(appContext, peerId)
        val initialMatchedPeers = findAllMatchingPeers(_uiState.value.nearbyPeers, peerId, displayName)
        val expandedAliases = expandAllKnownAliasesForPeer(peerId, initialMatchedPeers)
        val acceptAliases = (listOfNotNull(peerId, displayName.ifBlank { null }) +
            expandedAliases +
            PeerAliasRegistry.resolveStableIdentifiers(peerId) +
            initialMatchedPeers.flatMap {
                listOfNotNull(it.id, it.handle.ifEmpty { null }, it.displayName.ifEmpty { null }, it.onlineKey?.ifEmpty { null })
            })
            .filter { it.isNotBlank() }
        PeerAliasRegistry.linkAliases(acceptAliases)
        outgoingDeclineTracker.resetForPeer(acceptAliases)
        recordAcceptedPeer(peerId, displayName, *initialMatchedPeers.map { it.id }.toTypedArray())
        bleTransport.acceptConnectionRequest(peerId)
        (listOf(peerId) + initialMatchedPeers.map { it.id } + PeerAliasRegistry.resolveStableIdentifiers(peerId))
            .distinct()
            .forEach { alias -> bleDiscoveryManager.updatePeerStatus(alias, ConnectionStatus.ACCEPTED) }

        val cachedMeta = lookupCachedPeerMeta(peerId, displayName)
        _uiState.update { state ->
            val matchedPeers = findAllMatchingPeers(state.nearbyPeers, peerId, displayName)
            PeerAliasRegistry.linkAliases(
                listOfNotNull(peerId, displayName.ifBlank { null }) +
                    matchedPeers.flatMap { listOfNotNull(it.id, it.handle.ifEmpty { null }, it.displayName.ifEmpty { null }) }
            )
            val updatedPeers = if (matchedPeers.isEmpty()) {
                val resolvedName = displayName.ifBlank { cachedMeta?.displayName ?: "Layover Peer" }
                state.nearbyPeers + NearbyPeer(
                    id = peerId,
                    displayName = resolvedName,
                    handle = peerId,
                    gender = cachedMeta?.gender,
                    age = cachedMeta?.age,
                    status = ConnectionStatus.ACCEPTED,
                    declineCount = 0,
                    avatar = PeerAvatar(
                        peerId = peerId,
                        initials = resolvedName.split(" ").mapNotNull { it.firstOrNull()?.toString() }.take(2).joinToString("").ifEmpty { "?" },
                        avatarBase64OrBytes = cachedMeta?.avatarBytes
                    )
                )
            } else {
                val matchedIds = matchedPeers.map { it.id }.toSet()
                state.nearbyPeers.map { p ->
                    if (p.id in matchedIds) {
                        p.copy(
                            gender = p.gender ?: cachedMeta?.gender,
                            age = p.age ?: cachedMeta?.age,
                            status = ConnectionStatus.ACCEPTED,
                            declineCount = 0,
                            avatar = if (p.avatar.avatarBase64OrBytes == null && cachedMeta?.avatarBytes != null) {
                                p.avatar.copy(avatarBase64OrBytes = cachedMeta.avatarBytes)
                            } else {
                                p.avatar
                            }
                        )
                    } else {
                        p
                    }
                }
            }
            state.copy(
                nearbyPeers = canonicalDeduplicatePeers(updatedPeers),
                outgoingDeclineCountsByPeerKey = outgoingDeclineTracker.snapshot()
            )
        }
    }

    fun declineIncomingRequest(peerId: String) {
        LayoverFileLogger.log("Declined connection request from peerId=$peerId")
        _incomingRequestPeer.value = null
        notificationEvaluator.clearRequestDedupe(peerId)
        LayoverNotificationManager.cancelConnectionRequestNotification(appContext, peerId)
        removeAcceptedPeer(peerId)
        bleTransport.declineConnectionRequest(peerId)
        bleDiscoveryManager.updatePeerStatus(peerId, ConnectionStatus.DECLINED)

        _uiState.update { state ->
            val matchedPeers = findAllMatchingPeers(state.nearbyPeers, peerId)
            PeerAliasRegistry.linkAliases(
                listOf(peerId) + matchedPeers.flatMap { listOfNotNull(it.id, it.handle.ifEmpty { null }, it.displayName.ifEmpty { null }) }
            )
            val matchedIds = matchedPeers.map { it.id }.toSet()
            val updatedPeers = state.nearbyPeers.map { p ->
                if (p.id in matchedIds) p.copy(status = ConnectionStatus.DECLINED) else p
            }
            state.copy(nearbyPeers = canonicalDeduplicatePeers(updatedPeers))
        }
    }

    fun dismissIncomingRequest() {
        val current = _incomingRequestPeer.value
        _incomingRequestPeer.value = null
        if (current != null) {
            notificationEvaluator.clearRequestDedupe(current.peerId, current.displayName)
            LayoverNotificationManager.cancelConnectionRequestNotification(appContext, current.peerId)
            _uiState.update { state ->
                val matchedIds = findAllMatchingPeers(state.nearbyPeers, current.peerId, current.displayName)
                    .map { it.id }
                    .toSet()
                if (matchedIds.isEmpty()) {
                    state
                } else {
                    val updatedPeers = state.nearbyPeers.map { p ->
                        if (p.id in matchedIds && p.status == ConnectionStatus.REQUESTED) {
                            p.copy(status = ConnectionStatus.NONE)
                        } else {
                            p
                        }
                    }
                    state.copy(nearbyPeers = canonicalDeduplicatePeers(updatedPeers))
                }
            }
        }
    }

    fun dismissAcceptedRequest(peerId: String) {
        _acceptedRequestPeer.value = null
        recordAcceptedPeer(peerId)
        _uiState.update { state ->
            val matchedPeers = findAllMatchingPeers(state.nearbyPeers, peerId)
            PeerAliasRegistry.linkAliases(
                listOf(peerId) + matchedPeers.flatMap { listOfNotNull(it.id, it.handle.ifEmpty { null }, it.displayName.ifEmpty { null }) }
            )
            val matchedIds = matchedPeers.map { it.id }.toSet()
            val updatedPeers = state.nearbyPeers.map { p ->
                if (p.id in matchedIds) p.copy(status = ConnectionStatus.ACCEPTED) else p
            }
            state.copy(nearbyPeers = canonicalDeduplicatePeers(updatedPeers))
        }
    }

    fun clearAcceptedRequestDialog() {
        _acceptedRequestPeer.value = null
    }

    private fun persistChatHistory(chatMessages: Map<String, List<ChatMessage>>) {
        runCatching {
            val encoded = serializeChatHistory(chatMessages)
            prefs.edit().putString(KEY_CHAT_HISTORY, encoded).apply()
        }.onFailure { err ->
            LayoverFileLogger.logError("Failed to persist chat history", err)
        }
        syncChatHistoryToRoom(chatMessages)
        scheduleDebouncedBackup(reason = "chat_history_updated")
    }

    private fun roomPeerKeyPriority(peerKey: String): Int {
        val trimmed = peerKey.trim()
        return when {
            trimmed.startsWith("dev_", ignoreCase = true) -> 4
            trimmed.startsWith("peer_online_", ignoreCase = true) ||
                trimmed.startsWith("online_", ignoreCase = true) -> 3
            trimmed.matches(Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")) -> 0
            trimmed.matches(Regex("^[0-9A-Fa-f]{8}$")) -> 1
            else -> 2
        }
    }

    private fun resolveCanonicalRoomPeerKey(rawPeerKey: String, knownPeers: List<NearbyPeer>): String {
        val trimmed = rawPeerKey.trim()
        if (trimmed.isEmpty()) return ""
        val matched = findAllMatchingPeers(knownPeers, trimmed)
        val bestPeerId = matched.firstOrNull { it.id.startsWith("dev_", ignoreCase = true) }?.id?.trim()
            ?: matched.firstOrNull { it.id.isNotBlank() }?.id?.trim()
        if (!bestPeerId.isNullOrEmpty()) return bestPeerId

        val stableAliases = PeerAliasRegistry.resolveStableIdentifiers(trimmed)
        return stableAliases.firstOrNull { it.startsWith("dev_", ignoreCase = true) }?.trim()
            ?: stableAliases.firstOrNull { it.startsWith("peer_online_", ignoreCase = true) }?.trim()
            ?: trimmed
    }

    private fun buildRoomMessageSnapshot(chatMessages: Map<String, List<ChatMessage>>): List<ChatMessageEntity> {
        val knownPeers = _uiState.value.nearbyPeers
        val bestById = LinkedHashMap<String, ChatMessageEntity>()
        for ((rawPeerKey, list) in chatMessages) {
            if (rawPeerKey.isBlank()) continue
            val canonicalPeerKey = resolveCanonicalRoomPeerKey(rawPeerKey, knownPeers)
            if (canonicalPeerKey.isBlank()) continue
            for (msg in list) {
                val candidate = ChatMessageEntity.fromChatMessage(canonicalPeerKey, msg)
                val existing = bestById[msg.id]
                if (existing == null) {
                    bestById[msg.id] = candidate
                } else {
                    val existingRank = deliveryStatusRank(
                        runCatching { MessageDeliveryStatus.valueOf(existing.deliveryStatus) }
                            .getOrDefault(MessageDeliveryStatus.SENDING)
                    )
                    val candRank = deliveryStatusRank(msg.deliveryStatus)
                    val winningStatus = if (candRank > existingRank) candidate.deliveryStatus else existing.deliveryStatus
                    val winningDeliveredAt = existing.deliveredAtMillis ?: candidate.deliveredAtMillis
                    val winningSeenAt = existing.seenAtMillis ?: candidate.seenAtMillis
                    val winningPeerKey = if (roomPeerKeyPriority(candidate.peerKey) > roomPeerKeyPriority(existing.peerKey)) {
                        candidate.peerKey
                    } else {
                        existing.peerKey
                    }
                    val winningPhotoPath = existing.photoLocalFilePath?.takeIf { it.isNotBlank() }
                        ?: candidate.photoLocalFilePath
                    val winningIsFromMe = existing.isFromMe || existing.isOutgoing ||
                        candidate.isFromMe || candidate.isOutgoing
                    val base = if (candRank > existingRank) candidate else existing
                    bestById[msg.id] = base.copy(
                        peerKey = winningPeerKey,
                        isOutgoing = winningIsFromMe,
                        isFromMe = winningIsFromMe,
                        deliveryStatus = winningStatus,
                        deliveredAtMillis = winningDeliveredAt,
                        seenAtMillis = winningSeenAt,
                        photoLocalFilePath = winningPhotoPath
                    )
                }
            }
        }
        return bestById.values.toList()
    }

    private suspend fun syncChatHistoryToRoomNow(chatMessages: Map<String, List<ChatMessage>>) {
        val snapshot = buildRoomMessageSnapshot(chatMessages)
        if (snapshot.isEmpty()) return
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            runCatching {
                chatMessageDao.upsertMessages(snapshot)
            }.onFailure { err ->
                LayoverFileLogger.logError("Room: failed to upsert chat history", err)
            }
        }
    }

    private fun syncChatHistoryToRoom(chatMessages: Map<String, List<ChatMessage>>) {
        val snapshot = buildRoomMessageSnapshot(chatMessages)
        if (snapshot.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                chatMessageDao.upsertMessages(snapshot)
            }.onFailure { err ->
                LayoverFileLogger.logError("Room: failed to upsert chat history", err)
            }
        }
    }

    private fun persistKnownPeerToRoom(peer: NearbyPeer) {
        if (peer.id.isBlank()) return
        val nowMillis = System.currentTimeMillis()
        recordKnownPeerLastInteraction(peer, nowMillis)
        val entity = KnownPeerEntity.fromNearbyPeer(peer, lastInteractionMillis = nowMillis)
        scope.launch(Dispatchers.IO) {
            runCatching {
                knownPeerDao.upsertPeer(entity)
            }.onFailure { err ->
                LayoverFileLogger.logError("Room: failed to upsert known peer ${peer.id}", err)
            }
        }
    }

    private fun recordKnownPeerLastInteraction(peer: NearbyPeer, timestampMillis: Long) {
        if (timestampMillis <= 0L) return
        val keys = listOfNotNull(
            peer.id.trim().takeIf { it.isNotEmpty() },
            peer.handle.trim().takeIf { it.isNotEmpty() },
            peer.onlineKey?.trim()?.takeIf { it.isNotEmpty() }
        )
        keys.forEach { key ->
            knownPeerLastInteractionByAlias.merge(key.lowercase(), timestampMillis) { old, incoming ->
                maxOf(old, incoming)
            }
        }
    }

    private fun collectPresenceAliases(peer: NearbyPeer): Set<String> {
        val result = LinkedHashSet<String>()
        fun add(raw: String?) {
            val clean = raw?.trim().orEmpty()
            if (clean.isNotEmpty()) result.add(clean)
        }
        add(peer.id)
        add(peer.handle)
        add(peer.onlineKey)
        expandAllKnownAliasesForPeer(peer.id, listOf(peer)).forEach { add(it) }
        return result
    }

    private fun computePeerPresenceMap(
        peers: List<NearbyPeer>,
        existingPresence: Map<String, PeerPresence>,
        mutedPeerIds: Set<String> = _uiState.value.mutedPeerIds,
        blockedPeerIds: Set<String> = _uiState.value.blockedPeerIds,
        blockedByPeerIds: Set<String> = _uiState.value.blockedByPeerIds,
        nowMillis: Long = System.currentTimeMillis()
    ): Map<String, PeerPresence> {
        val updated = LinkedHashMap<String, PeerPresence>()
        for (peer in peers) {
            val canonicalId = peer.id.trim()
            if (canonicalId.isEmpty()) continue
            val aliases = collectPresenceAliases(peer)
            val muteCandidates = LinkedHashSet<String>(aliases).apply {
                if (peer.displayName.isNotBlank()) add(peer.displayName)
            }
            val peerMuted = mutedPeerIds.isNotEmpty() && isPeerMutedByAliases(muteCandidates, mutedPeerIds)
            val stableIds = PeerAliasRegistry.resolveStableIdentifiers(aliases)
            val peerBlocked = PeerAliasRegistry.matchesBlocklist(stableIds, blockedPeerIds) ||
                PeerAliasRegistry.matchesBlocklist(stableIds, blockedByPeerIds)

            val explicitState = aliases
                .mapNotNull { alias -> explicitPeerPresenceByAlias[alias.lowercase()] }
                .maxWithOrNull(
                    compareBy<ExplicitPeerPresenceState> { it.lastPresenceUpdateMillis }
                        .thenBy { if (it.isExplicitlyOnline) 0 else 1 }
                )
            val knownLastInteraction = aliases.mapNotNull { alias ->
                knownPeerLastInteractionByAlias[alias.lowercase()]
            }.maxOrNull()
            val previousForPeer = existingPresence[canonicalId]
                ?: aliases.firstNotNullOfOrNull { alias ->
                    existingPresence.entries.firstOrNull { (k, _) ->
                        k.equals(alias, ignoreCase = true)
                    }?.value
                }
            updated[canonicalId] = resolvePeerPresence(
                explicitState = explicitState,
                previousPresence = previousForPeer,
                knownPeerLastInteractionMillis = knownLastInteraction,
                nowMillis = nowMillis,
                isPeerMuted = peerMuted,
                isPeerBlockedOrBlockedBy = peerBlocked
            )
        }
        return updated
    }

    private fun recordExplicitPeerPresence(
        peerId: String,
        isOnline: Boolean,
        extraAliases: Collection<String> = emptyList(),
        receivedAtMillis: Long = System.currentTimeMillis()
    ) {
        if (peerId.isBlank() && extraAliases.isEmpty()) return
        val peersSnapshot = _uiState.value.nearbyPeers
        val matchedPeers = findAllMatchingPeers(peersSnapshot, peerId) +
            extraAliases.flatMap { alias -> findAllMatchingPeers(peersSnapshot, alias) }
        val canonicalId = matchedPeers.firstOrNull()?.id?.takeIf { it.isNotBlank() }
            ?: peerId.trim().takeIf { it.isNotEmpty() }
            ?: return
        val allAliases = LinkedHashSet<String>().apply {
            add(canonicalId)
            if (peerId.isNotBlank()) add(peerId.trim())
            extraAliases.forEach { if (it.isNotBlank()) add(it.trim()) }
            matchedPeers.forEach { peer ->
                add(peer.id)
                if (peer.handle.isNotBlank()) add(peer.handle)
                peer.onlineKey?.takeIf { it.isNotBlank() }?.let { add(it) }
            }
            addAll(expandAllKnownAliasesForPeer(canonicalId, matchedPeers))
        }
        val prevLastForeground = allAliases
            .mapNotNull { explicitPeerPresenceByAlias[it.lowercase()]?.lastForegroundOnlineMillis }
            .maxOrNull()
        val updatedLastForeground = maxOf(prevLastForeground ?: 0L, receivedAtMillis)
        val nextState = ExplicitPeerPresenceState(
            isExplicitlyOnline = isOnline,
            lastForegroundOnlineMillis = updatedLastForeground,
            lastPresenceUpdateMillis = receivedAtMillis
        )
        allAliases.forEach { raw ->
            val norm = raw.trim().lowercase()
            if (norm.isNotEmpty()) {
                explicitPeerPresenceByAlias[norm] = nextState
            }
        }
        refreshAllPeerPresence(nowMillis = receivedAtMillis)
    }

    private fun markPeerOfflineFromSignaling(targetOnlineKey: String) {
        val normalizedKey = targetOnlineKey.trim().lowercase()
        if (normalizedKey.isEmpty()) return
        val now = System.currentTimeMillis()
        val matchedPeers = _uiState.value.nearbyPeers.filter { peer ->
            peer.onlineKey.equals(normalizedKey, ignoreCase = true) ||
                peer.id.equals("peer_online_$normalizedKey", ignoreCase = true) ||
                peerOnlineKeyByAlias[peer.id.lowercase()].equals(normalizedKey, ignoreCase = true)
        }
        val aliasesToUpdate = LinkedHashSet<String>().apply {
            add(normalizedKey)
            add("peer_online_$normalizedKey")
            matchedPeers.forEach { peer ->
                addAll(collectPresenceAliases(peer).map { it.lowercase() })
            }
        }
        val prevLastForeground = aliasesToUpdate
            .mapNotNull { explicitPeerPresenceByAlias[it]?.lastForegroundOnlineMillis }
            .maxOrNull()
        val offlineState = ExplicitPeerPresenceState(
            isExplicitlyOnline = false,
            lastForegroundOnlineMillis = prevLastForeground,
            lastPresenceUpdateMillis = now
        )
        aliasesToUpdate.forEach { alias ->
            explicitPeerPresenceByAlias[alias] = offlineState
        }
        refreshAllPeerPresence(nowMillis = now)
    }

    private fun collectForegroundPresenceTargetPeerIds(): List<String> {
        val state = _uiState.value
        val targets = LinkedHashSet<String>()
        _activeChatPeerId.value?.trim()?.takeIf { it.isNotEmpty() }?.let { active ->
            val matched = findAllMatchingPeers(state.nearbyPeers, active)
            targets.add(matched.firstOrNull()?.id?.takeIf { it.isNotBlank() } ?: active)
        }
        openChatRoutePeerId?.trim()?.takeIf { it.isNotEmpty() }?.let { open ->
            val matched = findAllMatchingPeers(state.nearbyPeers, open)
            targets.add(matched.firstOrNull()?.id?.takeIf { it.isNotBlank() } ?: open)
        }
        state.nearbyPeers.forEach { peer ->
            val id = peer.id.trim()
            if (id.isEmpty()) return@forEach
            val isAcceptedOrConnected = peer.status == ConnectionStatus.ACCEPTED ||
                isPeerInAcceptedSet(peer.id, peer.handle, peer.onlineKey) ||
                bleTransport.isBleReadyForPeerChat(id)
            if (isAcceptedOrConnected) {
                targets.add(id)
            }
        }
        return targets.toList()
    }

    private fun sendPresenceUpdateToPeer(peerId: String, isOnline: Boolean) {
        val clean = peerId.trim()
        if (clean.isEmpty()) return
        val state = _uiState.value
        val matchedPeers = findAllMatchingPeers(state.nearbyPeers, clean)
        val canonicalId = matchedPeers.firstOrNull()?.id?.takeIf { it.isNotBlank() } ?: clean
        val peerOnlineKey = resolvePeerOnlineKeyForPeer(canonicalId, matchedPeers)
        val extraAliases = listOfNotNull(clean, peerOnlineKey)
        val peerMuted = isPeerMuted(canonicalId, matchedPeers, extraAliases)
        val peerBlocked = isPeerBlockedOrBlockedBy(canonicalId, matchedPeers, extraAliases)

        if (!shouldSendPresenceUpdate(
                isOnline = isOnline,
                isPeerMuted = peerMuted,
                isPeerBlockedOrBlockedBy = peerBlocked
            )
        ) {
            if (!isOnline) {
                peersNotifiedOnline.remove(canonicalId)
            }
            return
        }

        val now = System.currentTimeMillis()
        var sentViaBle = false
        if (bleTransport.isBleReadyForPeerChat(canonicalId)) {
            sentViaBle = bleTransport.sendPeerPresence(
                peerId = canonicalId,
                isOnline = isOnline,
                timestampMillis = now
            )
        }

        var sentViaSignaling = false
        if (!sentViaBle && !peerOnlineKey.isNullOrBlank() && onlineVoiceCallController.isSignalingRegistered()) {
            val localIdentity = onlineVoiceCallController.getLocalOnlineIdentity()
            sentViaSignaling = onlineVoiceCallController.sendOnlineChatEnvelope(
                toOnlineKey = peerOnlineKey,
                kind = OnlineChatEnvelopeKind.PEER_PRESENCE,
                msgId = "pres_${if (isOnline) "on" else "off"}_$now",
                senderIdentityPublicKey = localIdentity?.publicKeyBase64,
                isOnline = isOnline,
                timestampMillis = now
            )
        }

        if (sentViaBle || sentViaSignaling) {
            if (isOnline) {
                peersNotifiedOnline.add(canonicalId)
            } else {
                peersNotifiedOnline.remove(canonicalId)
            }
        } else if (!isOnline) {
            peersNotifiedOnline.remove(canonicalId)
        }
    }

    private fun broadcastForegroundPresenceOnline() {
        if (!_isAppInForeground.value) return
        val targets = collectForegroundPresenceTargetPeerIds()
        targets.forEach { peerId ->
            sendPresenceUpdateToPeer(peerId = peerId, isOnline = true)
        }
    }

    private fun broadcastForegroundPresenceOffline() {
        val targets = LinkedHashSet<String>().apply {
            addAll(peersNotifiedOnline)
            openChatRoutePeerId?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
        }
        peersNotifiedOnline.clear()
        targets.forEach { peerId ->
            sendPresenceUpdateToPeer(peerId = peerId, isOnline = false)
        }
    }

    private fun startPresenceHeartbeatJob() {
        presenceHeartbeatJob?.cancel()
        presenceHeartbeatJob = scope.launch {
            while (isActive && _isAppInForeground.value) {
                delay(PRESENCE_HEARTBEAT_INTERVAL_MS)
                if (!_isAppInForeground.value) break
                broadcastForegroundPresenceOnline()
            }
        }
    }

    private fun stopPresenceHeartbeatJob() {
        presenceHeartbeatJob?.cancel()
        presenceHeartbeatJob = null
    }

    private fun refreshAllPeerPresence(nowMillis: Long = System.currentTimeMillis()) {
        _uiState.update { current ->
            val nextPresence = computePeerPresenceMap(
                peers = current.nearbyPeers,
                existingPresence = current.peerPresence,
                mutedPeerIds = current.mutedPeerIds,
                blockedPeerIds = current.blockedPeerIds,
                blockedByPeerIds = current.blockedByPeerIds,
                nowMillis = nowMillis
            )
            if (nextPresence == current.peerPresence) {
                current
            } else {
                current.copy(peerPresence = nextPresence)
            }
        }
    }

    private fun hydrateHistoryAndKnownPeersFromRoom() {
        scope.launch(Dispatchers.IO) {
            hydrateHistoryAndKnownPeersFromRoomNow(logAsRestoreRehydration = false)
        }
    }

    private suspend fun hydrateHistoryAndKnownPeersFromRoomNow(
        logAsRestoreRehydration: Boolean = false
    ) {
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            runCatching {
                val roomMessages = chatMessageDao.getAllMessages()
                val roomPeers = knownPeerDao.getAllPeers()

                val restoredAcceptedIds = LinkedHashSet(acceptedPeerIds)
                var acceptedChanged = false
                var onlineKeyMetaChanged = false

                // 1. Register peer metadata, online keys, pinned public keys, and accepted state
                for (entity in roomPeers) {
                    val base = entity.toNearbyPeer()
                    recordKnownPeerLastInteraction(base, entity.lastInteractionMillis)
                    val onlinePeerId = base.onlineKey?.trim()?.takeIf { it.isNotEmpty() }
                        ?.let { "peer_online_${it.lowercase()}" }
                    PeerAliasRegistry.linkAliases(
                        listOfNotNull(
                            base.id.takeIf { it.isNotBlank() },
                            base.handle.takeIf { it.isNotBlank() },
                            base.onlineKey?.takeIf { it.isNotBlank() },
                            onlinePeerId
                        )
                    )
                    base.onlineKey?.let { ok ->
                        val normOk = ok.trim().lowercase()
                        peerOnlineKeyByAlias[base.id.lowercase()] = normOk
                        if (base.handle.isNotBlank()) peerOnlineKeyByAlias[base.handle.lowercase()] = normOk
                        if (base.displayName.isNotBlank()) {
                            peerDisplayNameByOnlineKey[normOk] = base.displayName
                        }
                        base.onlinePublicKey?.takeIf { it.isNotBlank() }?.let { pubKey ->
                            peerPinnedPublicKeyByOnlineKey[normOk] = pubKey
                        }
                        onlineKeyMetaChanged = true
                    }
                    if (base.status == ConnectionStatus.ACCEPTED) {
                        if (base.id.isNotBlank() && restoredAcceptedIds.add(base.id)) acceptedChanged = true
                        if (base.handle.isNotBlank() && restoredAcceptedIds.add(base.handle)) acceptedChanged = true
                    }
                }
                if (onlineKeyMetaChanged) {
                    persistPeerOnlineKeys()
                }
                if (acceptedChanged) {
                    acceptedPeerIds = restoredAcceptedIds
                    prefs.edit().putStringSet(KEY_ACCEPTED_PEER_IDS, HashSet(restoredAcceptedIds)).apply()
                }

                // 2. Atomically rehydrate messages, peers, presence, unread snapshot, and backup timestamp into _uiState
                var rehydrationResult: RoomRehydrationResult? = null
                _uiState.update { current ->
                    val rehydrated = rehydrateRoomSnapshotIntoMemory(
                        currentChatMessages = current.chatMessages,
                        roomPeers = roomPeers,
                        roomMessages = roomMessages,
                        highestStatusByMsgId = highestDeliveryStatusByMsgId,
                        currentLocalDeviceId = localDeviceId
                    )
                    rehydrationResult = rehydrated
                    val combinedPeers = if (rehydrated.hydratedPeers.isNotEmpty()) {
                        canonicalDeduplicatePeers(current.nearbyPeers + rehydrated.hydratedPeers)
                    } else {
                        current.nearbyPeers
                    }
                    val updatedPresence = computePeerPresenceMap(
                        peers = combinedPeers,
                        existingPresence = current.peerPresence,
                        mutedPeerIds = current.mutedPeerIds,
                        blockedPeerIds = current.blockedPeerIds,
                        blockedByPeerIds = current.blockedByPeerIds
                    )
                    current.copy(
                        nearbyPeers = combinedPeers,
                        chatMessages = rehydrated.mergedChatMessages,
                        peerPresence = updatedPresence,
                        unreadCountsByPeerId = unreadTracker.snapshot(),
                        lastBackupAtMillis = backupManager.getLastBackupAtMillis() ?: current.lastBackupAtMillis
                    )
                }

                val result = rehydrationResult
                if (result != null && result.messagesChanged && roomMessages.isNotEmpty()) {
                    runCatching {
                        prefs.edit()
                            .putString(KEY_CHAT_HISTORY, serializeChatHistory(result.mergedChatMessages))
                            .apply()
                    }
                } else if (roomMessages.isEmpty() && !logAsRestoreRehydration) {
                    // Backfill Room on first run from any existing SharedPreferences chat history
                    syncChatHistoryToRoomNow(_uiState.value.chatMessages)
                }

                // 3. Kick off online-first DP hydration for all restored peers
                result?.hydratedPeers?.forEach { peer ->
                    peer.onlineKey?.let { ensurePeerOnlineAvatarLoaded(it) }
                }

                if (logAsRestoreRehydration && result != null) {
                    LayoverFileLogger.log(
                        "BackupManager: rehydrated in-memory state after restore " +
                            "(peers=${result.peerCount}, conversations=${result.conversationCount}, " +
                            "messages=${result.messageCount}, sentCount=${result.sentCount}, " +
                            "receivedCount=${result.receivedCount})"
                    )
                }
            }.onFailure { err ->
                LayoverFileLogger.logError("Room: failed to hydrate chat history / known peers", err)
            }
        }
    }

    /**
     * Records a missed incoming call (timeout or caller hangup before answer) into Room chat
     * history and active UI state so both ChatScreen and PeopleAroundScreen immediately reflect it.
     */
    internal fun recordMissedIncomingCall(event: MissedCallEvent) {
        val normalizedKey = event.callerOnlineKey.trim().lowercase()
        if (normalizedKey.isEmpty()) return

        val stateSnapshot = _uiState.value
        val aliasMatches = peerOnlineKeyByAlias.entries
            .filter { it.value.equals(normalizedKey, ignoreCase = true) }
            .map { it.key }
        val existingPeer = stateSnapshot.nearbyPeers.firstOrNull { peer ->
            peer.onlineKey.equals(normalizedKey, ignoreCase = true) ||
                aliasMatches.any { alias ->
                    peer.id.equals(alias, ignoreCase = true) ||
                        peer.handle.equals(alias, ignoreCase = true)
                }
        }

        val resolvedPeer = existingPeer ?: PeerSearchAndReconnectPolicy.buildReconnectedPeer(
            normalizedOnlineKey = normalizedKey,
            displayNameOverride = event.callerDisplayName
        )
        val canonicalPeerId = resolvedPeer.id
        val baseMissedMessage = MissedCallPolicy.buildMissedCallMessage(
            event = event,
            senderId = canonicalPeerId
        )
        val alreadyViewingPeerChat = isPeerCurrentlyViewedInChat(canonicalPeerId, resolvedPeer)
        val missedMessage = if (alreadyViewingPeerChat) {
            baseMissedMessage.copy(
                deliveryStatus = MessageDeliveryStatus.SEEN,
                seenAtMillis = baseMissedMessage.timestampMillis
            )
        } else {
            baseMissedMessage
        }

        recordPeerOnlineKey(
            aliases = listOfNotNull(canonicalPeerId, resolvedPeer.handle, resolvedPeer.displayName),
            onlineKey = normalizedKey,
            displayName = resolvedPeer.displayName
        )
        recordAcceptedPeer(canonicalPeerId, resolvedPeer.handle, resolvedPeer.displayName)
        persistKnownPeerToRoom(resolvedPeer)

        scope.launch(Dispatchers.IO) {
            runCatching {
                chatMessageDao.upsertMessage(
                    ChatMessageEntity.fromChatMessage(canonicalPeerId, missedMessage)
                )
            }.onFailure { err ->
                LayoverFileLogger.logError("Room: failed to persist missed call message", err)
            }
        }

        _uiState.update { current ->
            val updatedPeers = if (existingPeer == null) {
                canonicalDeduplicatePeers(current.nearbyPeers + resolvedPeer)
            } else {
                current.nearbyPeers
            }
            val targetKeys = buildSet {
                add(canonicalPeerId)
                if (resolvedPeer.handle.isNotBlank()) add(resolvedPeer.handle)
                addAll(PeerAliasRegistry.resolveAliases(canonicalPeerId))
            }.filter { it.isNotBlank() }

            val updatedChat = current.chatMessages.toMutableMap()
            var changed = false
            for (key in targetKeys) {
                val list = updatedChat[key]?.toMutableList() ?: mutableListOf()
                if (list.none { it.id == missedMessage.id }) {
                    list.add(missedMessage)
                    list.sortBy { it.timestampMillis }
                    updatedChat[key] = list
                    changed = true
                }
            }
            if (changed) {
                persistChatHistory(updatedChat)
            }
            current.copy(
                nearbyPeers = updatedPeers,
                chatMessages = updatedChat
            )
        }

        LayoverFileLogger.log(
            "MissedCall logged to Room & chat history: peerId=$canonicalPeerId, " +
                "callId=${event.callId}, media=${event.callMediaType}, reason=${event.reason}"
        )
    }

    /**
     * Reconnects with a peer using their Online ID (including after app reinstall/re-registration).
     * Persists the reconnected peer in Room and refreshes signaling connectivity so chat and
     * online voice/video calls work immediately.
     */
    fun reconnectPeerByOnlineId(rawOnlineId: String): NearbyPeer? {
        val selfOnlineKey = _uiState.value.userProfile.onlineKey
        val validation = OnlineIdentityRules.validateDialTarget(rawOnlineId, selfOnlineKey)
        if (validation !is DialTargetValidationResult.Valid) {
            LayoverFileLogger.log("Reconnect by Online ID rejected: ${(validation as DialTargetValidationResult.Invalid).reason}")
            return null
        }
        val normalizedKey = validation.normalizedTargetKey
        // Clear any stale pinned key for this online ID so a peer who reinstalled / re-registered
        // can complete a fresh verified E2EE handshake cleanly.
        if (peerPinnedPublicKeyByOnlineKey.remove(normalizedKey) != null) {
            persistPeerOnlineKeys()
        }

        val currentPeers = _uiState.value.nearbyPeers
        val existingExact = currentPeers.firstOrNull { peer ->
            peer.onlineKey.equals(normalizedKey, ignoreCase = true)
        }
        val reconnectedPeer = PeerSearchAndReconnectPolicy.buildReconnectedPeer(
            normalizedOnlineKey = normalizedKey,
            existingPeer = existingExact
        )

        recordPeerOnlineKey(
            aliases = listOfNotNull(reconnectedPeer.id, reconnectedPeer.handle, reconnectedPeer.displayName),
            onlineKey = normalizedKey,
            displayName = reconnectedPeer.displayName
        )
        recordAcceptedPeer(reconnectedPeer.id, reconnectedPeer.handle, reconnectedPeer.displayName)
        persistKnownPeerToRoom(reconnectedPeer)

        _uiState.update { current ->
            val updatedList = canonicalDeduplicatePeers(
                current.nearbyPeers.filterNot {
                    it.id.equals(reconnectedPeer.id, ignoreCase = true) ||
                        it.onlineKey.equals(normalizedKey, ignoreCase = true)
                } + reconnectedPeer
            )
            current.copy(nearbyPeers = updatedList)
        }

        onlineVoiceCallController.reconnectNow()
        ensurePeerOnlineAvatarLoaded(normalizedKey, forceRefresh = true)
        LayoverFileLogger.log("Reconnected peer by Online ID: peerId=${reconnectedPeer.id}")
        return reconnectedPeer
    }

    /**
     * Upserts a remote user discovered via `/api/users/lookup/:onlineId` into Room and runtime
     * state (storing their `onlineKey`, `username`, optional `age`/`gender`, and `onlinePublicKey`),
     * marks them ACCEPTED, refreshes signaling connectivity, and returns the peer for immediate chat.
     */
    fun connectOrOpenRemotePeerByOnlineId(remoteUser: RemoteUserLookup): NearbyPeer? {
        val selfOnlineKey = _uiState.value.userProfile.onlineKey
        val validation = OnlineIdentityRules.validateDialTarget(remoteUser.onlineId, selfOnlineKey)
        if (validation !is DialTargetValidationResult.Valid) {
            LayoverFileLogger.log(
                "Connect remote peer by Online ID rejected: ${(validation as DialTargetValidationResult.Invalid).reason}"
            )
            return null
        }
        val normalizedKey = validation.normalizedTargetKey
        val canonicalPubKey = VoiceCallE2eeHandshake.decodeEcP256PublicKey(remoteUser.onlinePublicKey)?.first
        val parsedGender = remoteUser.gender?.takeIf { it.isNotBlank() }?.let { GenderOption.fromLabelOrName(it) }
        val parsedAge = remoteUser.age?.takeIf { it in 13..120 }

        val currentPeers = _uiState.value.nearbyPeers
        val existingExact = currentPeers.firstOrNull { peer ->
            peer.onlineKey.equals(normalizedKey, ignoreCase = true)
        }
        val basePeer = PeerSearchAndReconnectPolicy.buildReconnectedPeer(
            normalizedOnlineKey = normalizedKey,
            existingPeer = existingExact,
            displayNameOverride = remoteUser.username
        )
        val enrichedPeer = basePeer.copy(
            age = parsedAge ?: basePeer.age,
            gender = parsedGender ?: basePeer.gender,
            onlinePublicKey = canonicalPubKey ?: basePeer.onlinePublicKey
        )

        recordPeerOnlineKey(
            aliases = listOfNotNull(enrichedPeer.id, enrichedPeer.handle, enrichedPeer.displayName),
            onlineKey = normalizedKey,
            displayName = enrichedPeer.displayName,
            onlinePublicKey = canonicalPubKey
        )
        if (!canonicalPubKey.isNullOrBlank()) {
            pinPeerIdentityPublicKey(normalizedKey, canonicalPubKey)
        }
        recordAcceptedPeer(enrichedPeer.id, enrichedPeer.handle, enrichedPeer.displayName)
        persistKnownPeerToRoom(enrichedPeer)

        _uiState.update { current ->
            val updatedList = canonicalDeduplicatePeers(
                current.nearbyPeers.filterNot {
                    it.id.equals(enrichedPeer.id, ignoreCase = true) ||
                        it.onlineKey.equals(normalizedKey, ignoreCase = true)
                } + enrichedPeer
            )
            current.copy(nearbyPeers = updatedList)
        }

        onlineVoiceCallController.reconnectNow()
        ensurePeerOnlineAvatarLoaded(normalizedKey, forceRefresh = true)
        LayoverFileLogger.log("Connected remote peer by Online ID: peerId=${enrichedPeer.id}, name=${enrichedPeer.displayName}")
        return enrichedPeer
    }

    /**
     * WhatsApp-style message deletion:
     * - [deleteForEveryone] == false ("Delete for me"): removes locally from state & persisted
     *   history, cancels any active transfer, and deletes unreferenced local media.
     * - [deleteForEveryone] == true ("Delete for everyone"): performs local removal + cleanup
     *   AND sends an encrypted `DELETE_MESSAGE(msgId)` BLE control frame to the peer.
     */
    fun deleteMessage(peerId: String, msgId: String, deleteForEveryone: Boolean) {
        if (msgId.isBlank()) return
        val matchedPeer = findMatchingPeer(_uiState.value.nearbyPeers, peerId)
        val targetPeerId = matchedPeer?.id?.takeIf { it.isNotBlank() } ?: peerId
        val peerAliases = buildSet {
            addAll(notificationEvaluator.expandIdentifiers(listOfNotNull(peerId, matchedPeer?.id, matchedPeer?.handle, matchedPeer?.displayName)))
            listOfNotNull(peerId, matchedPeer?.id, matchedPeer?.handle, matchedPeer?.displayName)
                .filter { it.isNotBlank() }
                .forEach { add(it.trim()) }
        }

        val deletionResult = applyMessageDeletionToState(msgId = msgId, peerAliases = peerAliases)
        LayoverFileLogger.log(
            "Local message delete (deleteForEveryone=$deleteForEveryone): peerId=$targetPeerId, msgId=$msgId, " +
                "removed=${deletionResult.removedMessages.size}, orphanedFiles=${deletionResult.orphanedPhotoFilePaths.size}"
        )

        if (deleteForEveryone && targetPeerId.isNotBlank()) {
            bleTransport.sendDeleteMessage(targetPeerId, msgId)
        }
    }

    private fun handleIncomingRemoteMessageDeletion(peerId: String, msgId: String) {
        if (msgId.isBlank()) return
        val matchedPeer = findMatchingPeer(_uiState.value.nearbyPeers, peerId)
        val peerAliases = buildSet {
            addAll(notificationEvaluator.expandIdentifiers(listOfNotNull(peerId, matchedPeer?.id, matchedPeer?.handle, matchedPeer?.displayName)))
            listOfNotNull(peerId, matchedPeer?.id, matchedPeer?.handle, matchedPeer?.displayName)
                .filter { it.isNotBlank() }
                .forEach { add(it.trim()) }
        }
        val deletionResult = applyMessageDeletionToState(msgId = msgId, peerAliases = peerAliases)
        LayoverFileLogger.log(
            "Applied remote DELETE_MESSAGE from peerId=$peerId: msgId=$msgId, " +
                "removed=${deletionResult.removedMessages.size}, orphanedFiles=${deletionResult.orphanedPhotoFilePaths.size}"
        )
    }

    private fun applyMessageDeletionToState(
        msgId: String,
        peerAliases: Set<String>
    ): MessageDeletionResult {
        var result = MessageDeletionResult(_uiState.value.chatMessages, emptyList(), emptySet())
        _uiState.update { state ->
            val computed = removeMessageFromHistory(
                chatMessages = state.chatMessages,
                msgId = msgId,
                peerAliases = peerAliases
            )
            result = computed
            if (computed.removedMessages.isNotEmpty()) {
                persistChatHistory(computed.updatedChatMessages)
                scope.launch(Dispatchers.IO) {
                    runCatching { chatMessageDao.deleteMessageById(msgId) }
                    runCatching { pendingOutboxDao.deleteByMsgId(msgId) }
                }
                state.copy(chatMessages = computed.updatedChatMessages)
            } else {
                state
            }
        }

        // Cancel any active/queued photo transfer tied to the deleted message
        result.removedMessages
            .mapNotNull { it.photoAttachment?.transferId }
            .distinct()
            .forEach { transferId ->
                wifiPhotoTransferManager.cancelTransfer(transferId)
            }

        // Delete unreferenced photo files inside our private layover_photos cache directory
        val allowedPhotosDir = runCatching { File(appContext.filesDir, "layover_photos").canonicalFile }.getOrNull()
        result.orphanedPhotoFilePaths.forEach { path ->
            runCatching {
                val targetFile = File(path).canonicalFile
                val insideAppPhotosDir = allowedPhotosDir != null &&
                    targetFile.path.startsWith(allowedPhotosDir.path + File.separator)
                if (insideAppPhotosDir && targetFile.exists()) {
                    val deleted = targetFile.delete()
                    LayoverFileLogger.log("Cleaned up orphaned photo file for deleted message $msgId: deleted=$deleted, path=$path")
                }
            }.onFailure { err ->
                LayoverFileLogger.logError("Failed to delete orphaned photo file $path", err)
            }
        }

        return result
    }

    private fun setPhotoErrorForPeer(peerId: String, message: String) {
        _uiState.update { state ->
            val updated = state.photoErrorsByPeerId.toMutableMap()
            val aliases = notificationEvaluator.expandIdentifiers(listOf(peerId)) + peerId
            aliases.filter { it.isNotBlank() }.forEach { alias ->
                updated[alias] = message
            }
            state.copy(photoErrorsByPeerId = updated)
        }
    }

    private fun clearPhotoErrorForPeer(peerId: String) {
        _uiState.update { state ->
            val aliases = notificationEvaluator.expandIdentifiers(listOf(peerId)) + peerId
            val updated = state.photoErrorsByPeerId.filterKeys { existingKey ->
                aliases.none { alias -> existingKey.equals(alias, ignoreCase = true) }
            }
            state.copy(photoErrorsByPeerId = updated)
        }
    }

    private fun appendPhotoMessageToState(
        peerId: String,
        message: ChatMessage,
        isIncoming: Boolean,
        requireBluetoothForNotification: Boolean = true
    ) {
        var matchedPeer: NearbyPeer? = null
        var photoMessageInserted = false
        _uiState.update { state ->
            val updatedMap = state.chatMessages.toMutableMap()
            val targetKeys = LinkedHashSet<String>()
            fun collectKey(key: String?) {
                if (!key.isNullOrBlank()) targetKeys.add(key.trim())
            }
            collectKey(peerId)
            PeerAliasRegistry.resolveAliases(peerId).forEach { collectKey(it) }
            val peer = findMatchingPeer(state.nearbyPeers, peerId)
            matchedPeer = peer
            peer?.let { p ->
                collectKey(p.id)
                collectKey(p.handle)
                collectKey(p.displayName)
                PeerAliasRegistry.resolveAliases(p.id).forEach { collectKey(it) }
            }
            updatedMap.keys.filter { existingKey ->
                targetKeys.any { target -> existingKey.equals(target, ignoreCase = true) }
            }.forEach { targetKeys.add(it) }

            var changed = false
            for (key in targetKeys) {
                val list = updatedMap[key]?.toMutableList() ?: mutableListOf()
                if (list.none { it.id == message.id }) {
                    list.add(message)
                    updatedMap[key] = list
                    changed = true
                }
            }
            photoMessageInserted = changed
            if (changed) {
                persistChatHistory(updatedMap)
            }

            val updatedUnread = if (isIncoming) {
                val unreadCandidates = listOfNotNull(
                    peerId,
                    message.senderId,
                    peer?.id,
                    peer?.handle,
                    peer?.displayName
                )
                unreadTracker.recordIncomingMessage(
                    senderCandidates = unreadCandidates,
                    messageId = message.id,
                    isAppInForeground = _isAppInForeground.value,
                    activeChatPeerId = _activeChatPeerId.value
                )
            } else {
                state.unreadCountsByPeerId
            }

            state.copy(
                chatMessages = updatedMap,
                unreadCountsByPeerId = updatedUnread
            )
        }

        if (isIncoming) {
            val currentState = _uiState.value
            val routePeerId = matchedPeer?.id?.takeIf { it.isNotBlank() } ?: peerId
            val stableIds = PeerAliasRegistry.resolveStableIdentifiers(
                listOfNotNull(peerId, matchedPeer?.id, matchedPeer?.handle)
            )
            val notBlocked = !PeerAliasRegistry.matchesBlocklist(stableIds, currentState.blockedPeerIds) &&
                !PeerAliasRegistry.matchesBlocklist(stableIds, currentState.blockedByPeerIds)
            val matchedPeersForAck = findAllMatchingPeers(currentState.nearbyPeers, peerId)
            val peerMuted = isPeerMuted(peerId, matchedPeersForAck, listOf(message.senderId))
            if (notBlocked) {
                sendDeliveredAckHybrid(routePeerId, listOf(message.id))
                if (isPeerCurrentlyViewedInChat(peerId, matchedPeer)) {
                    if (!peerMuted) {
                        sendSeenAckHybrid(routePeerId, listOf(message.id))
                    } else {
                        LayoverFileLogger.log("Suppressed photo MESSAGE_SEEN ACK for muted peerId=$routePeerId")
                    }
                    playIncomingChatChimeIfActive(
                        peerId = peerId,
                        matchedPeer = matchedPeer,
                        isOutgoing = message.isOutgoing,
                        isMissedCall = message.isMissedCall,
                        isDuplicate = !photoMessageInserted
                    )
                }
            }
            val expandedSenderAliases = expandAllKnownAliasesForPeer(
                peerId,
                findAllMatchingPeers(currentState.nearbyPeers, peerId)
            )
            val senderCandidates = (listOfNotNull(
                peerId,
                message.senderId,
                matchedPeer?.id,
                matchedPeer?.handle,
                matchedPeer?.displayName
            ) + expandedSenderAliases).distinct()
            val activeChatAliases = _activeChatPeerId.value
                ?.let { expandAllKnownAliasesForPeer(it) }
                ?: emptySet()
            val decision = notificationEvaluator.evaluateIncomingMessage(
                isSetupComplete = _hasSetUsername.value,
                localDisplayName = currentState.userProfile.displayName,
                isBluetoothEnabled = isBluetoothEnabled(),
                hasNotificationPermission = LayoverNotificationManager.hasNotificationPermission(appContext),
                senderCandidates = senderCandidates,
                messageId = message.id,
                peerStatus = matchedPeer?.status,
                acceptedPeerIds = acceptedPeerIds,
                blockedPeerIds = currentState.blockedPeerIds,
                blockedByPeerIds = currentState.blockedByPeerIds,
                mutedPeerIds = currentState.mutedPeerIds,
                isAppInForeground = _isAppInForeground.value,
                activeChatPeerId = _activeChatPeerId.value,
                activeChatExtraAliases = activeChatAliases,
                requireBluetoothEnabled = requireBluetoothForNotification
            )
            if (decision.shouldNotify) {
                val notifyRoutePeerId = matchedPeer?.id?.takeIf { it.isNotBlank() } ?: peerId
                val senderDisplayName = matchedPeer?.displayName?.takeIf { it.isNotBlank() }
                    ?: if (notifyRoutePeerId.isNotBlank()) "Peer (${notifyRoutePeerId.takeLast(4)})" else "Nearby Peer"
                LayoverNotificationManager.showIncomingMessageNotification(
                    context = appContext,
                    peerId = notifyRoutePeerId,
                    senderName = senderDisplayName,
                    messageText = "Sent a photo"
                )
            }
        }
    }

    private fun updatePhotoAttachmentState(
        transferId: String,
        newState: PhotoTransferState,
        progress: Float,
        localFilePath: String?,
        statusDetail: String?
    ) {
        _uiState.update { state ->
            var modified = false
            val updatedMap = state.chatMessages.mapValues { (_, list) ->
                list.map { msg ->
                    val att = msg.photoAttachment
                    if (att != null && att.transferId == transferId) {
                        modified = true
                        msg.copy(
                            photoAttachment = att.copy(
                                state = newState,
                                progress = progress.coerceIn(0f, 1f),
                                localFilePath = localFilePath ?: att.localFilePath,
                                statusDetail = statusDetail
                            )
                        )
                    } else {
                        msg
                    }
                }
            }
            if (modified && newState == PhotoTransferState.COMPLETED) {
                persistChatHistory(updatedMap)
            }
            if (modified) state.copy(chatMessages = updatedMap) else state
        }
    }

    private fun hydrateCroppedFullResAvatar(
        avatar: PeerAvatar,
        peerIds: Collection<String?>,
        downloadsByKey: Map<String, PeerDpDownloadState>
    ): PeerAvatar {
        val currentDigest = PeerDpCacheStore.computeAvatarDigest(avatar.avatarBase64OrBytes)
        if (currentDigest.isNullOrBlank()) {
            return if (avatar.croppedFullResPath != null || avatar.croppedFullResDigest != null) {
                avatar.copy(croppedFullResPath = null, croppedFullResDigest = null)
            } else {
                avatar
            }
        }
        val stableSeeds = peerIds.mapNotNull { it?.takeIf { s -> s.isNotBlank() } }
        val aliases = (PeerAliasRegistry.resolveStableIdentifiers(stableSeeds) + stableSeeds)
            .filter { it.isNotBlank() }
            .toSet()

        val statePath = aliases.firstNotNullOfOrNull { alias ->
            downloadsByKey["${alias.lowercase()}|$currentDigest"]
                ?.takeIf { it.state == PhotoTransferState.COMPLETED }
                ?.localFilePath
        }?.takeIf { PeerDpCacheStore.isCroppedPeerDpPath(it) && java.io.File(it).exists() }

        val existingPath = avatar.croppedFullResPath
            ?.takeIf {
                avatar.croppedFullResDigest == currentDigest &&
                    PeerDpCacheStore.isCroppedPeerDpPath(it) &&
                    java.io.File(it).exists()
            }

        val resolvedPath = statePath
            ?: existingPath
            ?: peerDpCacheStore.getCachedPeerDpFile(aliases, currentDigest)?.absolutePath

        return if (resolvedPath != null) {
            if (avatar.croppedFullResPath == resolvedPath && avatar.croppedFullResDigest == currentDigest) {
                avatar
            } else {
                avatar.copy(
                    croppedFullResPath = resolvedPath,
                    croppedFullResDigest = currentDigest
                )
            }
        } else if (avatar.croppedFullResPath != null || avatar.croppedFullResDigest != null) {
            avatar.copy(croppedFullResPath = null, croppedFullResDigest = null)
        } else {
            avatar
        }
    }

    private fun updatePeerDpDownloadState(
        peerId: String,
        avatarDigest: String,
        dpState: PeerDpDownloadState
    ) {
        _uiState.update { state ->
            val updatedDownloads = state.peerDpDownloadsByKey.toMutableMap()
            val matchedPeers = findAllMatchingPeers(state.nearbyPeers, peerId, "")
            val stableSeeds = buildList {
                add(peerId)
                matchedPeers.forEach { peer ->
                    if (peer.id.isNotBlank()) add(peer.id)
                    if (peer.handle.isNotBlank()) add(peer.handle)
                }
            }.filter { it.isNotBlank() }
            val aliases = (
                PeerAliasRegistry.resolveStableIdentifiers(stableSeeds) + stableSeeds
            ).filter { it.isNotBlank() }.toSet()
            aliases.forEach { alias ->
                updatedDownloads["${alias.lowercase()}|$avatarDigest"] = dpState
            }

            val completedPath = dpState.localFilePath
                ?.takeIf {
                    dpState.state == PhotoTransferState.COMPLETED &&
                        PeerDpCacheStore.isCroppedPeerDpPath(it) &&
                        java.io.File(it).exists()
                }
            val updatedNearbyPeers = if (completedPath != null) {
                state.nearbyPeers.map { peer ->
                    val peerMatches = aliases.any { alias ->
                        peer.id.equals(alias, ignoreCase = true) ||
                            peer.handle.equals(alias, ignoreCase = true)
                    }
                    if (peerMatches) {
                        val peerDigest = PeerDpCacheStore.computeAvatarDigest(peer.avatar.avatarBase64OrBytes)
                        if (peerDigest == null || peerDigest == avatarDigest) {
                            peer.copy(
                                avatar = peer.avatar.copy(
                                    croppedFullResPath = completedPath,
                                    croppedFullResDigest = avatarDigest
                                )
                            )
                        } else {
                            peer
                        }
                    } else {
                        peer
                    }
                }
            } else {
                state.nearbyPeers
            }

            state.copy(
                peerDpDownloadsByKey = updatedDownloads,
                nearbyPeers = updatedNearbyPeers
            )
        }
    }

    fun surfacePendingConnectionRequestFromNotification(peerId: String, displayName: String) {
        if (peerId.isBlank()) return
        LayoverNotificationManager.cancelConnectionRequestNotification(appContext, peerId)
        notificationEvaluator.clearRequestDedupe(peerId, displayName)
        val isBlocked = bleTransport.isPeerIdentifierBlocked(peerId, displayName)
        if (!ConnectionRequestPolicy.shouldSurfaceIncomingConnectionRequest(isBlocked)) return

        val state = _uiState.value
        val existingPeer = findMatchingPeer(state.nearbyPeers, peerId, displayName)
        val resolvedName = existingPeer?.displayName?.takeIf { it.isNotBlank() }
            ?: displayName.ifBlank { "Layover Peer" }
        _incomingRequestPeer.value = IncomingConnectionRequestUi(
            peerId = existingPeer?.id?.takeIf { it.isNotBlank() } ?: peerId,
            displayName = resolvedName,
            requestSeq = connectionEventSeq.incrementAndGet()
        )
    }

    private fun recordAcceptedPeer(vararg identifiers: String?) {
        val expanded = notificationEvaluator.expandIdentifiers(identifiers.toList())
        if (expanded.isEmpty()) return
        val updated = acceptedPeerIds + expanded
        acceptedPeerIds = updated
        prefs.edit().putStringSet(KEY_ACCEPTED_PEER_IDS, updated).apply()
        val matched = _uiState.value.nearbyPeers.firstOrNull { peer ->
            expanded.any { id ->
                peer.id.equals(id, ignoreCase = true) || peer.handle.equals(id, ignoreCase = true)
            }
        }
        if (matched != null) {
            persistKnownPeerToRoom(matched.copy(status = ConnectionStatus.ACCEPTED))
        }
    }

    private fun removeAcceptedPeer(vararg identifiers: String?) {
        val expanded = notificationEvaluator.expandIdentifiers(identifiers.toList())
        if (expanded.isEmpty()) return
        val updated = acceptedPeerIds.filterNot { existing ->
            expanded.any { candidate -> existing.equals(candidate, ignoreCase = true) }
        }.toSet()
        acceptedPeerIds = updated
        prefs.edit().putStringSet(KEY_ACCEPTED_PEER_IDS, updated).apply()
    }

    private fun findAllMatchingPeers(
        peers: List<NearbyPeer>,
        peerId: String,
        displayName: String = ""
    ): List<NearbyPeer> {
        val aliases = notificationEvaluator.expandIdentifiers(listOf(peerId, displayName))
        val cleanName = displayName.trim().takeUnless { it.isEmpty() || it.startsWith("Layover Peer (", ignoreCase = true) }
        return peers.filter { p ->
            val peerAliases = notificationEvaluator.expandIdentifiers(listOf(p.id, p.handle))
            val aliasOverlap = aliases.any { a ->
                peerAliases.any { pa -> pa.equals(a, ignoreCase = true) }
            }
            val nameMatch = cleanName != null &&
                p.displayName.isNotBlank() &&
                !p.displayName.startsWith("Layover Peer (", ignoreCase = true) &&
                p.displayName.equals(cleanName, ignoreCase = true)
            aliasOverlap || nameMatch
        }
    }

    private fun findMatchingPeer(
        peers: List<NearbyPeer>,
        peerId: String,
        displayName: String = ""
    ): NearbyPeer? {
        return findAllMatchingPeers(peers, peerId, displayName).firstOrNull()
    }

    private fun isPeerInAcceptedSet(vararg candidates: String?): Boolean {
        val expanded = notificationEvaluator.expandIdentifiers(candidates.toList())
        if (expanded.isEmpty() || acceptedPeerIds.isEmpty()) return false
        val expandedAccepted = notificationEvaluator.expandIdentifiers(acceptedPeerIds)
        return expanded.any { cand -> expandedAccepted.any { acc -> cand.equals(acc, ignoreCase = true) } }
    }

    private fun lookupCachedPeerMeta(vararg identifiers: String?): CachedPeerProfileMeta? {
        val aliases = notificationEvaluator.expandIdentifiers(identifiers.toList())
        return aliases.firstNotNullOfOrNull { cachedPeerMetaByAlias[it.lowercase()] }
    }

    private fun storeCachedPeerMeta(
        identifiers: Collection<String?>,
        displayName: String?,
        gender: GenderOption?,
        age: Int?,
        avatarBytes: ByteArray?
    ) {
        val aliases = notificationEvaluator.expandIdentifiers(identifiers)
        if (aliases.isEmpty()) return
        val existing = aliases.firstNotNullOfOrNull { cachedPeerMetaByAlias[it.lowercase()] }
        val merged = CachedPeerProfileMeta(
            displayName = displayName?.takeIf { it.isNotBlank() } ?: existing?.displayName,
            gender = gender ?: existing?.gender,
            age = age?.takeIf { it > 0 } ?: existing?.age,
            avatarBytes = avatarBytes?.takeIf { it.isNotEmpty() } ?: existing?.avatarBytes
        )
        aliases.forEach { alias ->
            cachedPeerMetaByAlias[alias.lowercase()] = merged
        }
    }

    private fun wireTransportCollectors() {
        bleTransport.onPeerProfileUpdated = { peerId, displayName, gender, age, avatarBytes ->
            val derivedInstanceId = peerId.takeIf { it.startsWith("dev_", ignoreCase = true) }
                ?.let { LayoverBlePayloadEncoder.getInstanceIdHex(it) }
            PeerAliasRegistry.linkAliases(
                listOfNotNull(
                    peerId.takeIf { it.isNotBlank() },
                    derivedInstanceId?.takeIf { it.isNotBlank() },
                    displayName?.ifBlank { null }
                )
            )
            storeCachedPeerMeta(
                identifiers = listOfNotNull(peerId, derivedInstanceId, displayName),
                displayName = displayName,
                gender = gender,
                age = age,
                avatarBytes = avatarBytes
            )
            var matchedExtraAliases: List<String> = emptyList()
            _uiState.update { state ->
                val matchedPeers = findAllMatchingPeers(state.nearbyPeers, peerId, displayName ?: "")
                matchedExtraAliases = matchedPeers.flatMap {
                    listOfNotNull(it.id.ifBlank { null }, it.handle.ifBlank { null }, it.displayName.ifBlank { null })
                }
                PeerAliasRegistry.linkAliases(
                    listOfNotNull(peerId.ifBlank { null }, derivedInstanceId?.ifBlank { null }, displayName?.ifBlank { null }) +
                        matchedExtraAliases
                )
                val matchedIds = matchedPeers.map { it.id }.toSet()
                val updatedPeers = state.nearbyPeers.map { p ->
                    if (p.id in matchedIds) {
                        val baseAvatar = if (avatarBytes != null && avatarBytes.isNotEmpty()) {
                            p.avatar.copy(avatarBase64OrBytes = avatarBytes)
                        } else {
                            p.avatar
                        }
                        val hydratedAvatar = hydrateCroppedFullResAvatar(
                            avatar = baseAvatar,
                            peerIds = listOf(peerId, derivedInstanceId, p.id, p.handle),
                            downloadsByKey = state.peerDpDownloadsByKey
                        )
                        p.copy(
                            displayName = displayName?.takeIf { it.isNotBlank() } ?: p.displayName,
                            gender = gender ?: p.gender,
                            age = age ?: p.age,
                            avatar = hydratedAvatar
                        )
                    } else {
                        p
                    }
                }
                state.copy(nearbyPeers = canonicalDeduplicatePeers(updatedPeers))
            }
            if (avatarBytes != null && avatarBytes.isNotEmpty()) {
                bleDiscoveryManager.updatePeerAvatarFromProfileSync(
                    peerId = peerId,
                    avatarBytes = avatarBytes,
                    extraAliases = listOfNotNull(
                        derivedInstanceId?.takeIf { it.isNotBlank() },
                        displayName?.takeIf { it.isNotBlank() }
                    ) + matchedExtraAliases
                )
            }
        }

        scope.launch {
            bleTransport.incomingProfileSyncFlow.collect { frame ->
                val remoteOnlineKey = frame.onlineKey?.trim()?.lowercase()
                if (!remoteOnlineKey.isNullOrBlank() && OnlineIdentityRules.isValidOnlineKey(remoteOnlineKey)) {
                    recordPeerOnlineKey(
                        aliases = listOfNotNull(
                            frame.senderId.takeIf { it.isNotBlank() },
                            frame.displayName.takeIf { it.isNotBlank() }
                        ),
                        onlineKey = remoteOnlineKey,
                        displayName = frame.displayName,
                        onlinePublicKey = frame.onlinePublicKey
                    )
                }
            }
        }

        scope.launch {
            bleTransport.diagnosticsTracker.diagnosticsState.collect { diagnostics ->
                _uiState.update { it.copy(diagnostics = diagnostics) }
            }
        }

        scope.launch {
            bleDiscoveryManager.discoveredPeers.collect { liveDiscoveredPeers ->
                _uiState.update { current ->
                    val existingList = current.nearbyPeers
                    val mergedLive = canonicalDeduplicatePeers(liveDiscoveredPeers).map { discovered ->
                        val existing = findMatchingPeer(existingList, discovered.id, discovered.displayName)
                            ?: findMatchingPeer(existingList, discovered.handle, discovered.displayName)
                        if (existing != null) {
                            PeerAliasRegistry.linkAliases(
                                listOfNotNull(
                                    discovered.id,
                                    discovered.handle.ifEmpty { null },
                                    discovered.displayName.ifEmpty { null },
                                    existing.id,
                                    existing.handle.ifEmpty { null },
                                    existing.displayName.ifEmpty { null }
                                )
                            )
                        }
                        val cachedMeta = lookupCachedPeerMeta(
                            discovered.id,
                            discovered.handle,
                            discovered.displayName,
                            existing?.id,
                            existing?.handle
                        )
                        val baseResolvedAvatar = when {
                            discovered.avatar.avatarBase64OrBytes != null -> discovered.avatar
                            existing != null && existing.avatar.avatarBase64OrBytes != null -> existing.avatar
                            cachedMeta?.avatarBytes != null -> discovered.avatar.copy(avatarBase64OrBytes = cachedMeta.avatarBytes)
                            else -> discovered.avatar
                        }
                        val resolvedAvatar = hydrateCroppedFullResAvatar(
                            avatar = baseResolvedAvatar,
                            peerIds = listOf(discovered.id, discovered.handle, existing?.id, existing?.handle),
                            downloadsByKey = current.peerDpDownloadsByKey
                        )
                        val resolvedAge = discovered.age ?: existing?.age ?: cachedMeta?.age
                        val resolvedGender = discovered.gender ?: existing?.gender ?: cachedMeta?.gender
                        val existingName = existing?.displayName?.takeIf { it.isNotBlank() }
                        val cachedName = cachedMeta?.displayName?.takeIf { it.isNotBlank() }
                        val discoveredName = discovered.displayName.takeIf { it.isNotBlank() }
                        val resolvedDisplayName = when {
                            cachedName != null && discoveredName != null &&
                                cachedName.length > discoveredName.length &&
                                cachedName.startsWith(discoveredName, ignoreCase = true) -> cachedName
                            existingName != null && discoveredName != null &&
                                existingName.length > discoveredName.length &&
                                existingName.startsWith(discoveredName, ignoreCase = true) -> existingName
                            discoveredName != null && !discoveredName.startsWith("Layover Peer (", ignoreCase = true) -> discoveredName
                            existingName != null -> existingName
                            cachedName != null -> cachedName
                            else -> discovered.displayName
                        }
                        val resolvedOnlineKey = discovered.onlineKey
                            ?: existing?.onlineKey
                            ?: lookupPeerOnlineKey(
                                listOfNotNull(
                                    discovered.id,
                                    discovered.handle,
                                    existing?.id,
                                    existing?.handle,
                                    resolvedDisplayName
                                )
                            )
                        val resolvedOnlinePublicKey = discovered.onlinePublicKey
                            ?: existing?.onlinePublicKey
                            ?: resolvedOnlineKey?.let { peerPinnedPublicKeyByOnlineKey[it] }
                        val declineLookupAliases = (listOfNotNull(
                            discovered.id,
                            discovered.handle.ifEmpty { null },
                            existing?.id,
                            existing?.handle?.ifEmpty { null },
                            resolvedDisplayName.ifEmpty { null },
                            resolvedOnlineKey?.ifEmpty { null }
                        ) + PeerAliasRegistry.resolveAliases(discovered.id) +
                            existing?.id?.let { PeerAliasRegistry.resolveAliases(it) }.orEmpty())
                            .filter { it.isNotBlank() }
                        val trackedDeclineCount = maxOf(
                            existing?.declineCount ?: 0,
                            discovered.declineCount,
                            outgoingDeclineTracker.getDeclineCount(declineLookupAliases)
                        )
                        val hasPendingOutgoingRequest = outgoingDeclineTracker.hasPendingOutgoingRequest(declineLookupAliases)
                        val sanitizedDiscoveredStatus = if (discovered.status == ConnectionStatus.REQUESTED &&
                            trackedDeclineCount > 0 &&
                            !hasPendingOutgoingRequest
                        ) {
                            ConnectionStatus.NONE
                        } else {
                            discovered.status
                        }
                        val baseResolvedStatus = when {
                            existing != null && existing.status != ConnectionStatus.NONE -> existing.status
                            sanitizedDiscoveredStatus != ConnectionStatus.NONE -> sanitizedDiscoveredStatus
                            isPeerInAcceptedSet(discovered.id, discovered.handle, resolvedDisplayName) -> ConnectionStatus.ACCEPTED
                            else -> ConnectionStatus.NONE
                        }
                        val resolvedDeclineCount = if (baseResolvedStatus == ConnectionStatus.ACCEPTED) {
                            0
                        } else {
                            trackedDeclineCount
                        }
                        val resolvedStatus = if (baseResolvedStatus != ConnectionStatus.ACCEPTED &&
                            resolvedDeclineCount >= ConnectionRequestPolicy.MAX_DECLINES_BEFORE_LOCKOUT
                        ) {
                            ConnectionStatus.DECLINED
                        } else {
                            baseResolvedStatus
                        }
                        if (existing != null && (resolvedStatus != ConnectionStatus.NONE || resolvedDeclineCount > 0)) {
                            discovered.copy(
                                id = existing.id,
                                handle = existing.handle.ifEmpty { discovered.handle },
                                displayName = resolvedDisplayName,
                                gender = resolvedGender,
                                age = resolvedAge,
                                status = resolvedStatus,
                                declineCount = resolvedDeclineCount,
                                onlineKey = resolvedOnlineKey,
                                onlinePublicKey = resolvedOnlinePublicKey,
                                avatar = resolvedAvatar
                            )
                        } else {
                            discovered.copy(
                                displayName = resolvedDisplayName,
                                gender = resolvedGender,
                                age = resolvedAge,
                                status = resolvedStatus,
                                declineCount = resolvedDeclineCount,
                                onlineKey = resolvedOnlineKey,
                                onlinePublicKey = resolvedOnlinePublicKey,
                                avatar = resolvedAvatar
                            )
                        }
                    }

                    val retainedActivePeers = existingList.filter { existing ->
                        existing.status == ConnectionStatus.ACCEPTED || existing.status == ConnectionStatus.REQUESTED
                    }
                    val merged = canonicalDeduplicatePeers(mergedLive + retainedActivePeers)
                    bleTransport.diagnosticsTracker.updateDiscoveredPeersCount(merged.size)
                    val updatedPresence = computePeerPresenceMap(
                        peers = merged,
                        existingPresence = current.peerPresence,
                        mutedPeerIds = current.mutedPeerIds,
                        blockedPeerIds = current.blockedPeerIds,
                        blockedByPeerIds = current.blockedByPeerIds
                    )
                    current.copy(
                        nearbyPeers = merged,
                        peerPresence = updatedPresence,
                        outgoingDeclineCountsByPeerKey = outgoingDeclineTracker.snapshot()
                    )
                }
            }
        }

        scope.launch {
            gattSessionManager.connectionState.collect {
                refreshAllPeerPresence()
            }
        }

        scope.launch {
            gattSessionManager.isGattReady.collect {
                refreshAllPeerPresence()
            }
        }

        scope.launch {
            while (isActive) {
                delay(PEER_PRESENCE_SWEEP_INTERVAL_MS)
                refreshAllPeerPresence()
            }
        }

        scope.launch {
            bleTransport.incomingMessagesFlow.collect { (peerId, message) ->
                LayoverFileLogger.log("Incoming message collected in runtime: from=$peerId, msgId=${message.id}")

                var matchedPeer: NearbyPeer? = null
                var updatedKeysCount = 0
                _uiState.update { state ->
                    val updatedMap = state.chatMessages.toMutableMap()
                    val targetKeys = LinkedHashSet<String>()
                    fun collectKey(key: String?) {
                        if (!key.isNullOrBlank()) targetKeys.add(key.trim())
                    }

                    collectKey(peerId)
                    PeerAliasRegistry.resolveAliases(peerId).forEach { collectKey(it) }
                    val peer = findMatchingPeer(state.nearbyPeers, peerId)
                    matchedPeer = peer
                    peer?.let { p ->
                        collectKey(p.id)
                        collectKey(p.handle)
                        collectKey(p.displayName)
                        PeerAliasRegistry.resolveAliases(p.id).forEach { collectKey(it) }
                    }

                    // Also include any existing map keys that match case-insensitively across aliases
                    val existingMatchingKeys = updatedMap.keys.filter { existingKey ->
                        targetKeys.any { target -> existingKey.equals(target, ignoreCase = true) }
                    }
                    targetKeys.addAll(existingMatchingKeys)

                    val safeMessage = if (message.timestampMillis <= 0L) {
                        val safeTs = System.currentTimeMillis()
                        message.copy(
                            timestampMillis = safeTs,
                            timestampLabel = formatMessageBubbleTimestamp(safeTs)
                        )
                    } else {
                        message
                    }

                    for (key in targetKeys) {
                        val list = updatedMap[key]?.toMutableList() ?: mutableListOf()
                        if (!list.any { it.id == safeMessage.id }) {
                            list.add(safeMessage)
                            updatedMap[key] = list
                            updatedKeysCount++
                        }
                    }

                    if (updatedKeysCount > 0) {
                        persistChatHistory(updatedMap)
                    }

                    val unreadCandidates = listOfNotNull(
                        peerId,
                        message.senderId,
                        peer?.id,
                        peer?.handle,
                        peer?.displayName
                    )
                    val updatedUnread = if (!message.isOutgoing) {
                        unreadTracker.recordIncomingMessage(
                            senderCandidates = unreadCandidates,
                            messageId = message.id,
                            isAppInForeground = _isAppInForeground.value,
                            activeChatPeerId = _activeChatPeerId.value
                        )
                    } else {
                        state.unreadCountsByPeerId
                    }
                    state.copy(
                        chatMessages = updatedMap,
                        unreadCountsByPeerId = updatedUnread
                    )
                }

                LayoverFileLogger.log(
                    "Runtime UI state updated for incoming CHAT_ENCRYPTED: from=$peerId, " +
                        "matchedPeerId=${matchedPeer?.id}, msgId=${message.id}, keysUpdated=$updatedKeysCount"
                )
                if (!message.isOutgoing) {
                    recordExplicitPeerPresence(
                        peerId = matchedPeer?.id?.takeIf { it.isNotBlank() } ?: peerId,
                        isOnline = true,
                        extraAliases = listOfNotNull(peerId, message.senderId, matchedPeer?.handle)
                    )
                }

                val currentState = _uiState.value
                val routePeerIdForAck = matchedPeer?.id?.takeIf { it.isNotBlank() } ?: peerId
                val ackStableIds = PeerAliasRegistry.resolveStableIdentifiers(
                    listOfNotNull(peerId, message.senderId, matchedPeer?.id, matchedPeer?.handle)
                )
                val peerNotBlocked = !PeerAliasRegistry.matchesBlocklist(ackStableIds, currentState.blockedPeerIds) &&
                    !PeerAliasRegistry.matchesBlocklist(ackStableIds, currentState.blockedByPeerIds)
                val matchedPeersForChatAck = findAllMatchingPeers(currentState.nearbyPeers, peerId)
                val peerMuted = isPeerMuted(peerId, matchedPeersForChatAck, listOf(message.senderId))
                if (!message.isOutgoing && peerNotBlocked &&
                    isPeerCurrentlyViewedInChat(peerId, matchedPeer)
                ) {
                    if (!peerMuted) {
                        sendSeenAckHybrid(routePeerIdForAck, listOf(message.id))
                    } else {
                        LayoverFileLogger.log("Suppressed BLE MESSAGE_SEEN ACK for muted peerId=$routePeerIdForAck")
                    }
                    playIncomingChatChimeIfActive(
                        peerId = peerId,
                        matchedPeer = matchedPeer,
                        isOutgoing = message.isOutgoing,
                        isMissedCall = message.isMissedCall,
                        isDuplicate = updatedKeysCount == 0
                    )
                }

                val expandedSenderAliases = expandAllKnownAliasesForPeer(
                    peerId,
                    findAllMatchingPeers(currentState.nearbyPeers, peerId)
                )
                val senderCandidates = (listOfNotNull(
                    peerId,
                    message.senderId,
                    matchedPeer?.id,
                    matchedPeer?.handle,
                    matchedPeer?.displayName
                ) + expandedSenderAliases).distinct()
                val activeChatAliases = _activeChatPeerId.value
                    ?.let { expandAllKnownAliasesForPeer(it) }
                    ?: emptySet()
                val decision = notificationEvaluator.evaluateIncomingMessage(
                    isSetupComplete = _hasSetUsername.value,
                    localDisplayName = currentState.userProfile.displayName,
                    isBluetoothEnabled = isBluetoothEnabled(),
                    hasNotificationPermission = LayoverNotificationManager.hasNotificationPermission(appContext),
                    senderCandidates = senderCandidates,
                    messageId = message.id,
                    peerStatus = matchedPeer?.status,
                    acceptedPeerIds = acceptedPeerIds,
                    blockedPeerIds = currentState.blockedPeerIds,
                    blockedByPeerIds = currentState.blockedByPeerIds,
                    mutedPeerIds = currentState.mutedPeerIds,
                    isAppInForeground = _isAppInForeground.value,
                    activeChatPeerId = _activeChatPeerId.value,
                    activeChatExtraAliases = activeChatAliases
                )

                LayoverFileLogger.log(
                    "Incoming message notification decision: shouldNotify=${decision.shouldNotify}, " +
                        "reason=${decision.reason}, peerId=$peerId, msgId=${message.id}, " +
                        "foreground=${_isAppInForeground.value}, activeChat=${_activeChatPeerId.value}"
                )

                if (decision.shouldNotify) {
                    val routePeerId = matchedPeer?.id?.takeIf { it.isNotBlank() } ?: peerId
                    val senderDisplayName = matchedPeer?.displayName?.takeIf { it.isNotBlank() }
                        ?: if (routePeerId.isNotBlank()) "Peer (${routePeerId.takeLast(4)})" else "Nearby Peer"
                    LayoverNotificationManager.showIncomingMessageNotification(
                        context = appContext,
                        peerId = routePeerId,
                        senderName = senderDisplayName,
                        messageText = message.text
                    )
                }
            }
        }

        scope.launch {
            bleTransport.incomingMessageDeletesFlow.collect { (peerId, msgId) ->
                LayoverFileLogger.log("Incoming DELETE_MESSAGE collected in runtime: from=$peerId, msgId=$msgId")
                handleIncomingRemoteMessageDeletion(peerId = peerId, msgId = msgId)
            }
        }

        scope.launch {
            bleTransport.incomingConnectionRequestFlow.collect { (peerId, displayName) ->
                val isBlocked = bleTransport.isPeerIdentifierBlocked(peerId, displayName)
                if (!ConnectionRequestPolicy.shouldSurfaceIncomingConnectionRequest(isBlocked)) {
                    LayoverFileLogger.log("Dropped CONNECTION_REQUEST for blocked peer: id=$peerId, name=$displayName")
                    return@collect
                }

                LayoverFileLogger.log("Incoming CONNECTION_REQUEST in runtime: id=$peerId, name=$displayName")

                val cachedMeta = lookupCachedPeerMeta(peerId, displayName)

                _uiState.update { state ->
                    val matchedPeers = findAllMatchingPeers(state.nearbyPeers, peerId, displayName)
                    PeerAliasRegistry.linkAliases(
                        listOfNotNull(peerId, displayName.ifBlank { null }) +
                            matchedPeers.flatMap { listOfNotNull(it.id, it.handle.ifEmpty { null }, it.displayName.ifEmpty { null }) }
                    )
                    val updatedPeers = if (matchedPeers.isEmpty()) {
                        val fallbackName = displayName.ifBlank { cachedMeta?.displayName ?: "Layover Peer" }
                        state.nearbyPeers + NearbyPeer(
                            id = peerId,
                            displayName = fallbackName,
                            handle = peerId,
                            gender = cachedMeta?.gender,
                            age = cachedMeta?.age,
                            status = ConnectionStatus.REQUESTED,
                            avatar = PeerAvatar(
                                peerId = peerId,
                                initials = fallbackName.split(" ").mapNotNull { it.firstOrNull()?.toString() }.take(2).joinToString("").ifEmpty { "?" },
                                avatarBase64OrBytes = cachedMeta?.avatarBytes
                            )
                        )
                    } else {
                        val primaryMatch = matchedPeers.first()
                        val mergedName = displayName.ifBlank { primaryMatch.displayName.ifBlank { cachedMeta?.displayName ?: "Layover Peer" } }
                        val matchedIds = matchedPeers.map { it.id }.toSet()
                        state.nearbyPeers.map { p ->
                            if (p.id in matchedIds) {
                                p.copy(
                                    handle = peerId.ifEmpty { p.handle },
                                    displayName = mergedName,
                                    gender = cachedMeta?.gender ?: p.gender,
                                    age = cachedMeta?.age ?: p.age,
                                    status = if (p.status == ConnectionStatus.ACCEPTED) ConnectionStatus.ACCEPTED else ConnectionStatus.REQUESTED,
                                    avatar = if (p.avatar.avatarBase64OrBytes == null && cachedMeta?.avatarBytes != null) {
                                        p.avatar.copy(avatarBase64OrBytes = cachedMeta.avatarBytes)
                                    } else {
                                        p.avatar
                                    }
                                )
                            } else {
                                p
                            }
                        }
                    }
                    state.copy(nearbyPeers = canonicalDeduplicatePeers(updatedPeers))
                }

                val currentState = _uiState.value
                val resolvedMatch = findMatchingPeer(currentState.nearbyPeers, peerId, displayName)
                val resolvedPeerId = if (peerId.startsWith("dev_", ignoreCase = true)) {
                    peerId
                } else {
                    resolvedMatch?.id?.takeIf { it.isNotBlank() } ?: peerId
                }
                val resolvedName = displayName.ifBlank {
                    resolvedMatch?.displayName?.takeIf { it.isNotBlank() }
                        ?: cachedMeta?.displayName?.takeIf { it.isNotBlank() }
                        ?: "Layover Peer"
                }

                // Always update the incoming connection request UI state with a fresh monotonic
                // sequence number so non-blocked requests always surface cleanly even when GATT
                // is already connected or PROFILE_SYNC is concurrently updating peer metadata.
                _incomingRequestPeer.value = IncomingConnectionRequestUi(
                    peerId = resolvedPeerId,
                    displayName = resolvedName,
                    requestSeq = connectionEventSeq.incrementAndGet()
                )

                val requesterAliases = (listOfNotNull(
                    peerId,
                    resolvedPeerId,
                    displayName.ifBlank { null },
                    resolvedName.ifBlank { null },
                    resolvedMatch?.id,
                    resolvedMatch?.handle?.ifBlank { null }
                ) + expandAllKnownAliasesForPeer(resolvedPeerId)).distinct()
                val decision = notificationEvaluator.evaluateConnectionRequest(
                    isSetupComplete = _hasSetUsername.value,
                    localDisplayName = currentState.userProfile.displayName,
                    isBluetoothEnabled = isBluetoothEnabled(),
                    hasNotificationPermission = LayoverNotificationManager.hasNotificationPermission(appContext),
                    senderCandidates = requesterAliases,
                    blockedPeerIds = currentState.blockedPeerIds,
                    blockedByPeerIds = currentState.blockedByPeerIds,
                    mutedPeerIds = currentState.mutedPeerIds,
                    isAppInForeground = _isAppInForeground.value
                )

                LayoverFileLogger.log(
                    "Incoming connection request notification decision: shouldNotify=${decision.shouldNotify}, " +
                        "reason=${decision.reason}, peerId=$resolvedPeerId, name=$resolvedName, " +
                        "foreground=${_isAppInForeground.value}"
                )

                if (decision.shouldNotify) {
                    LayoverNotificationManager.showConnectionRequestNotification(
                        context = appContext,
                        peerId = resolvedPeerId,
                        requesterName = resolvedName
                    )
                }
            }
        }

        scope.launch {
            bleTransport.incomingConnectionAcceptFlow.collect { peerId ->
                if (bleTransport.isPeerIdentifierBlocked(peerId)) {
                    LayoverFileLogger.log("Dropped CONNECTION_ACCEPT for blocked peer: id=$peerId")
                    return@collect
                }
                LayoverFileLogger.log("Incoming CONNECTION_ACCEPT in runtime: peerId=$peerId")
                val cachedMeta = lookupCachedPeerMeta(peerId)
                val existingPeers = findAllMatchingPeers(_uiState.value.nearbyPeers, peerId)
                val expandedAcceptAliases = expandAllKnownAliasesForPeer(peerId, existingPeers)
                val acceptAliases = (listOf(peerId) +
                    expandedAcceptAliases +
                    PeerAliasRegistry.resolveStableIdentifiers(peerId) +
                    existingPeers.flatMap {
                        listOfNotNull(it.id, it.handle.ifEmpty { null }, it.displayName.ifEmpty { null }, it.onlineKey?.ifEmpty { null })
                    })
                    .filter { it.isNotBlank() }
                PeerAliasRegistry.linkAliases(acceptAliases)
                outgoingDeclineTracker.resetForPeer(acceptAliases)
                val existingPeer = existingPeers.firstOrNull()
                val wasAlreadyAccepted = existingPeers.any { it.status == ConnectionStatus.ACCEPTED }
                notificationEvaluator.clearRequestDedupe(peerId, existingPeer?.id, existingPeer?.displayName)
                LayoverNotificationManager.cancelConnectionRequestNotification(appContext, peerId)
                (listOf(peerId) + existingPeers.map { it.id } + PeerAliasRegistry.resolveStableIdentifiers(peerId))
                    .distinct()
                    .forEach { alias -> bleDiscoveryManager.updatePeerStatus(alias, ConnectionStatus.ACCEPTED) }

                _uiState.update { state ->
                    val matchedPeers = findAllMatchingPeers(state.nearbyPeers, peerId)
                    val matchedIds = matchedPeers.map { it.id }.toSet()
                    val updatedPeers = if (matchedIds.isEmpty()) {
                        val fallbackName = cachedMeta?.displayName?.takeIf { it.isNotBlank() } ?: "Layover Peer"
                        state.nearbyPeers + NearbyPeer(
                            id = peerId,
                            displayName = fallbackName,
                            handle = peerId,
                            gender = cachedMeta?.gender,
                            age = cachedMeta?.age,
                            status = ConnectionStatus.ACCEPTED,
                            declineCount = 0,
                            avatar = PeerAvatar(
                                peerId = peerId,
                                initials = fallbackName.split(" ").mapNotNull { it.firstOrNull()?.toString() }.take(2).joinToString("").ifEmpty { "?" },
                                avatarBase64OrBytes = cachedMeta?.avatarBytes
                            )
                        )
                    } else {
                        state.nearbyPeers.map { p ->
                            if (p.id in matchedIds) p.copy(status = ConnectionStatus.ACCEPTED, declineCount = 0) else p
                        }
                    }
                    state.copy(
                        nearbyPeers = canonicalDeduplicatePeers(updatedPeers),
                        outgoingDeclineCountsByPeerKey = outgoingDeclineTracker.snapshot()
                    )
                }

                val resolvedPeer = findMatchingPeer(_uiState.value.nearbyPeers, peerId)
                val resolvedAcceptedPeerId = resolvedPeer?.id?.takeIf { it.isNotBlank() } ?: peerId
                val resolvedAcceptedName = ConnectionRequestPolicy.resolveAcceptedPeerDisplayName(
                    peerDisplayName = resolvedPeer?.displayName,
                    cachedDisplayName = cachedMeta?.displayName
                )
                recordAcceptedPeer(peerId, resolvedAcceptedPeerId, resolvedPeer?.handle, resolvedPeer?.displayName)

                val pendingIncoming = _incomingRequestPeer.value
                if (ConnectionRequestPolicy.shouldClearPendingIncomingOnAccept(
                        pendingIncomingPeerId = pendingIncoming?.peerId,
                        acceptedPeerId = resolvedAcceptedPeerId,
                        areSamePeer = { a, b -> PeerAliasRegistry.areSamePeer(a, b) }
                    )
                ) {
                    _incomingRequestPeer.value = null
                }

                val nowMs = System.currentTimeMillis()
                val dialogAliases = (expandAllKnownAliasesForPeer(resolvedAcceptedPeerId) +
                    PeerAliasRegistry.resolveStableIdentifiers(listOf(peerId, resolvedAcceptedPeerId)))
                    .map { it.lowercase() }
                    .toSet()
                val lastShownMs = dialogAliases.mapNotNull { lastAcceptedDialogMsByPeerKey[it] }.maxOrNull()
                val viewingChatNow = isPeerCurrentlyViewedInChat(resolvedAcceptedPeerId, resolvedPeer)
                if (ConnectionRequestPolicy.shouldEmitAcceptedDialog(
                        peerAlreadyAccepted = wasAlreadyAccepted,
                        isPeerCurrentlyViewedInChat = viewingChatNow,
                        lastAcceptedDialogMs = lastShownMs,
                        nowMs = nowMs
                    )
                ) {
                    dialogAliases.forEach { alias -> lastAcceptedDialogMsByPeerKey[alias] = nowMs }
                    _acceptedRequestPeer.value = AcceptedConnectionRequestUi(
                        peerId = resolvedAcceptedPeerId,
                        displayName = resolvedAcceptedName,
                        acceptSeq = connectionEventSeq.incrementAndGet()
                    )
                } else {
                    LayoverFileLogger.log(
                        "Incoming CONNECTION_ACCEPT applied cleanly without duplicate popup: " +
                            "peerId=$resolvedAcceptedPeerId, wasAlreadyAccepted=$wasAlreadyAccepted, viewingChatNow=$viewingChatNow"
                    )
                }
            }
        }

        scope.launch {
            bleTransport.incomingConnectionDeclineFlow.collect { peerId ->
                val directMatches = findAllMatchingPeers(_uiState.value.nearbyPeers, peerId)
                val existingPeers = if (directMatches.isNotEmpty()) {
                    directMatches
                } else {
                    val requestedPeers = _uiState.value.nearbyPeers.filter { it.status == ConnectionStatus.REQUESTED }
                    if (requestedPeers.size == 1 &&
                        !(peerId.startsWith("dev_", ignoreCase = true) &&
                            requestedPeers.first().id.startsWith("dev_", ignoreCase = true) &&
                            !peerId.equals(requestedPeers.first().id, ignoreCase = true))
                    ) {
                        requestedPeers
                    } else {
                        emptyList()
                    }
                }
                val expandedDeclineAliases = expandAllKnownAliasesForPeer(peerId, existingPeers)
                val declineAliases = (listOf(peerId) +
                    expandedDeclineAliases +
                    PeerAliasRegistry.resolveStableIdentifiers(peerId) +
                    existingPeers.flatMap {
                        listOfNotNull(it.id, it.handle.ifEmpty { null }, it.displayName.ifEmpty { null }, it.onlineKey?.ifEmpty { null })
                    })
                    .filter { it.isNotBlank() }
                PeerAliasRegistry.linkAliases(declineAliases)
                val declineResult = outgoingDeclineTracker.recordIncomingDecline(declineAliases)
                LayoverFileLogger.log(
                    "Incoming CONNECTION_DECLINE in runtime: peerId=$peerId, " +
                        "declineCount=${declineResult.declineCount}, incremented=${declineResult.incremented}, " +
                        "resultingStatus=${declineResult.resultingStatus}"
                )
                removeAcceptedPeer(peerId)
                notificationEvaluator.clearRequestDedupe(peerId)
                LayoverNotificationManager.cancelConnectionRequestNotification(appContext, peerId)
                declineAliases
                    .distinct()
                    .forEach { alias -> bleDiscoveryManager.updatePeerStatus(alias, declineResult.resultingStatus) }

                _uiState.update { state ->
                    val matchedIds = (findAllMatchingPeers(state.nearbyPeers, peerId) + existingPeers)
                        .map { it.id }
                        .toSet()
                    val updatedPeers = state.nearbyPeers.map { p ->
                        if (p.id in matchedIds) {
                            p.copy(
                                status = declineResult.resultingStatus,
                                declineCount = declineResult.declineCount
                            )
                        } else {
                            p
                        }
                    }
                    state.copy(
                        nearbyPeers = canonicalDeduplicatePeers(updatedPeers),
                        outgoingDeclineCountsByPeerKey = outgoingDeclineTracker.snapshot()
                    )
                }
            }
        }

        scope.launch {
            bleTransport.outgoingMessageSentFlow.collect { msgId ->
                LayoverFileLogger.log("Outgoing GATT frame confirmed SENT: msgId=$msgId")
                advanceOutgoingMessageDeliveryStatus(
                    msgIds = listOf(msgId),
                    newStatus = MessageDeliveryStatus.SENT
                )
            }
        }

        scope.launch {
            bleTransport.incomingMessageDeliveredFlow.collect { (peerId, msgIds) ->
                LayoverFileLogger.log("Incoming MESSAGE_DELIVERED in runtime: peerId=$peerId, msgIds=$msgIds")
                msgIds.forEach { msgId ->
                    if (msgId.startsWith("photo_", ignoreCase = true)) {
                        wifiPhotoTransferManager.onPhotoPreviewAcknowledged(msgId.substring(6))
                    }
                }
                advanceOutgoingMessageDeliveryStatus(
                    msgIds = msgIds,
                    newStatus = MessageDeliveryStatus.DELIVERED
                )
                if (msgIds.isNotEmpty()) {
                    outboxInFlightTracker.clearInFlight(msgIds)
                    scope.launch(Dispatchers.IO) {
                        runCatching { pendingOutboxDao.deleteByMsgIds(msgIds) }
                        refreshPendingOutboxCacheFromDb()
                    }
                }
            }
        }

        scope.launch {
            bleTransport.incomingMessageSeenFlow.collect { (peerId, msgIds) ->
                LayoverFileLogger.log("Incoming MESSAGE_SEEN in runtime: peerId=$peerId, msgIds=$msgIds")
                recordExplicitPeerPresence(peerId = peerId, isOnline = true)
                msgIds.forEach { msgId ->
                    if (msgId.startsWith("photo_", ignoreCase = true)) {
                        wifiPhotoTransferManager.onPhotoPreviewAcknowledged(msgId.substring(6))
                    }
                }
                advanceOutgoingMessageDeliveryStatus(
                    msgIds = msgIds,
                    newStatus = MessageDeliveryStatus.SEEN
                )
                if (msgIds.isNotEmpty()) {
                    outboxInFlightTracker.clearInFlight(msgIds)
                    scope.launch(Dispatchers.IO) {
                        runCatching { pendingOutboxDao.deleteByMsgIds(msgIds) }
                        refreshPendingOutboxCacheFromDb()
                    }
                }
            }
        }

        scope.launch {
            bleTransport.incomingPeerPresenceFlow.collect { (peerId, isOnline, _) ->
                LayoverFileLogger.log("Incoming BLE PEER_PRESENCE in runtime: peerId=$peerId, isOnline=$isOnline")
                recordExplicitPeerPresence(peerId = peerId, isOnline = isOnline)
            }
        }

        scope.launch {
            bleTransport.incomingPeerBlockStateFlow.collect { (peerId, isBlockedByPeer) ->
                LayoverFileLogger.log("Incoming peer block state in runtime: peerId=$peerId, isBlockedByPeer=$isBlockedByPeer")
                _uiState.update { state ->
                    val matchedPeers = findAllMatchingPeers(state.nearbyPeers, peerId)
                    val matchedStableIds = matchedPeers.flatMap { listOfNotNull(it.id, it.handle.ifEmpty { null }) }
                    PeerAliasRegistry.linkAliases((listOf(peerId) + matchedStableIds).filter { PeerAliasRegistry.isStablePeerIdentifier(it) })
                    val updatedBlockedBy = applyPeerBlockStateUpdate(
                        currentBlockedByPeerIds = state.blockedByPeerIds,
                        peerId = peerId,
                        additionalStableIds = matchedStableIds,
                        isBlockedByPeer = isBlockedByPeer
                    )
                    prefs.edit().putStringSet(KEY_BLOCKED_BY_PEER_IDS, updatedBlockedBy).apply()
                    val updatedPresence = computePeerPresenceMap(
                        peers = state.nearbyPeers,
                        existingPresence = state.peerPresence,
                        mutedPeerIds = state.mutedPeerIds,
                        blockedPeerIds = state.blockedPeerIds,
                        blockedByPeerIds = updatedBlockedBy
                    )
                    state.copy(
                        blockedByPeerIds = updatedBlockedBy,
                        peerPresence = updatedPresence
                    )
                }
                if (isBlockedByPeer) {
                    LayoverNotificationManager.cancelMessageNotification(appContext, peerId)
                    LayoverNotificationManager.cancelConnectionRequestNotification(appContext, peerId)
                }
            }
        }
    }
}
