package com.intj.layover.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.intj.layover.model.ChatMessage
import com.intj.layover.model.ChatMessageType
import com.intj.layover.model.ConnectionStatus
import com.intj.layover.model.GenderOption
import com.intj.layover.model.MessageDeliveryStatus
import com.intj.layover.model.NearbyPeer
import com.intj.layover.model.PeerAvatar
import com.intj.layover.model.PhotoAttachment
import com.intj.layover.model.PhotoTransferState
import com.intj.layover.ui.screens.formatMessageBubbleTimestamp
import com.intj.layover.ui.screens.initialsForName

@Entity(tableName = "chat_messages")
data class ChatMessageEntity(
    @PrimaryKey
    val id: String,
    val peerKey: String,
    val senderId: String,
    val text: String,
    val isOutgoing: Boolean,
    val isFromMe: Boolean = isOutgoing,
    val replyToText: String? = null,
    val timestampMillis: Long,
    val messageType: String = ChatMessageType.TEXT.name,
    val photoTransferId: String? = null,
    val photoFileSizeBytes: Long? = null,
    val photoLocalFilePath: String? = null,
    val photoState: String? = null,
    val photoMimeType: String? = null,
    val deliveryStatus: String = MessageDeliveryStatus.DELIVERED.name,
    val deliveredAtMillis: Long? = null,
    val seenAtMillis: Long? = null
) {
    fun toChatMessage(): ChatMessage {
        val effectiveIsFromMe = isFromMe || isOutgoing
        val parsedType = runCatching { ChatMessageType.valueOf(messageType) }
            .getOrDefault(ChatMessageType.TEXT)
        val parsedDelivery = runCatching { MessageDeliveryStatus.valueOf(deliveryStatus) }
            .getOrDefault(if (effectiveIsFromMe) MessageDeliveryStatus.SENT else MessageDeliveryStatus.DELIVERED)
        val restoredPhoto = if (!photoTransferId.isNullOrBlank()) {
            val parsedState = photoState
                ?.let { runCatching { PhotoTransferState.valueOf(it) }.getOrNull() }
                ?: PhotoTransferState.AVAILABLE
            val effectiveState = when {
                parsedState == PhotoTransferState.COMPLETED && !photoLocalFilePath.isNullOrBlank() ->
                    PhotoTransferState.COMPLETED
                parsedState == PhotoTransferState.DOWNLOADING ||
                    parsedState == PhotoTransferState.CONNECTING_WIFI ||
                    parsedState == PhotoTransferState.QUEUED ->
                    PhotoTransferState.AVAILABLE
                else -> parsedState
            }
            PhotoAttachment(
                transferId = photoTransferId,
                fileSizeBytes = photoFileSizeBytes ?: 0L,
                mimeType = photoMimeType?.takeIf { it.isNotBlank() } ?: "image/jpeg",
                localFilePath = photoLocalFilePath,
                state = effectiveState,
                progress = if (effectiveState == PhotoTransferState.COMPLETED) 1f else 0f
            )
        } else {
            null
        }
        return ChatMessage(
            id = id,
            senderId = senderId,
            text = text,
            timestampLabel = formatMessageBubbleTimestamp(timestampMillis),
            isOutgoing = effectiveIsFromMe,
            replyToText = replyToText,
            timestampMillis = timestampMillis,
            photoAttachment = restoredPhoto,
            deliveryStatus = parsedDelivery,
            deliveredAtMillis = deliveredAtMillis,
            seenAtMillis = seenAtMillis,
            messageType = parsedType
        )
    }

    companion object {
        fun fromChatMessage(peerKey: String, message: ChatMessage): ChatMessageEntity {
            val photo = message.photoAttachment
            return ChatMessageEntity(
                id = message.id,
                peerKey = peerKey.trim(),
                senderId = message.senderId,
                text = message.text,
                isOutgoing = message.isOutgoing,
                isFromMe = message.isOutgoing,
                replyToText = message.replyToText,
                timestampMillis = if (message.timestampMillis > 0L) message.timestampMillis else System.currentTimeMillis(),
                messageType = message.messageType.name,
                photoTransferId = photo?.transferId,
                photoFileSizeBytes = photo?.fileSizeBytes,
                photoLocalFilePath = photo?.localFilePath,
                photoState = photo?.state?.name,
                photoMimeType = photo?.mimeType,
                deliveryStatus = message.deliveryStatus.name,
                deliveredAtMillis = message.deliveredAtMillis,
                seenAtMillis = message.seenAtMillis
            )
        }
    }
}

@Entity(tableName = "known_peers")
data class KnownPeerEntity(
    @PrimaryKey
    val peerId: String,
    val displayName: String,
    val handle: String,
    val gender: String? = null,
    val age: Int? = null,
    val status: String = ConnectionStatus.ACCEPTED.name,
    val onlineKey: String? = null,
    val onlinePublicKey: String? = null,
    val lastInteractionMillis: Long = System.currentTimeMillis()
) {
    fun toNearbyPeer(): NearbyPeer {
        val parsedGender = gender?.takeIf { it.isNotBlank() }?.let {
            runCatching { GenderOption.valueOf(it) }.getOrNull()
        }
        val parsedStatus = runCatching { ConnectionStatus.valueOf(status) }
            .getOrDefault(ConnectionStatus.ACCEPTED)
        val safeName = displayName.trim().ifEmpty { "Layover Peer" }
        return NearbyPeer(
            id = peerId,
            displayName = safeName,
            handle = handle.ifBlank { peerId },
            gender = parsedGender,
            age = age?.takeIf { it in 1..255 },
            status = parsedStatus,
            onlineKey = onlineKey?.trim()?.takeIf { it.isNotEmpty() },
            onlinePublicKey = onlinePublicKey?.trim()?.takeIf { it.isNotEmpty() },
            avatar = PeerAvatar(
                peerId = peerId,
                initials = initialsForName(safeName)
            )
        )
    }

    companion object {
        fun fromNearbyPeer(peer: NearbyPeer, lastInteractionMillis: Long = System.currentTimeMillis()): KnownPeerEntity {
            return KnownPeerEntity(
                peerId = peer.id.trim(),
                displayName = peer.displayName.trim().ifEmpty { "Layover Peer" },
                handle = peer.handle.trim().ifEmpty { peer.id.trim() },
                gender = peer.gender?.name,
                age = peer.age?.takeIf { it in 1..255 },
                status = peer.status.name,
                onlineKey = peer.onlineKey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() },
                onlinePublicKey = peer.onlinePublicKey?.trim()?.takeIf { it.isNotEmpty() },
                lastInteractionMillis = lastInteractionMillis
            )
        }
    }
}

@Dao
interface ChatMessageDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessage(entity: ChatMessageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessages(entities: List<ChatMessageEntity>)

    @Query("SELECT * FROM chat_messages ORDER BY timestampMillis ASC")
    suspend fun getAllMessages(): List<ChatMessageEntity>

    @Query("SELECT * FROM chat_messages WHERE LOWER(peerKey) = LOWER(:peerKey) ORDER BY timestampMillis ASC")
    suspend fun getMessagesForPeer(peerKey: String): List<ChatMessageEntity>

    @Query("DELETE FROM chat_messages WHERE id = :msgId")
    suspend fun deleteMessageById(msgId: String)

    @Query(
        "UPDATE chat_messages SET deliveryStatus = 'SEEN', seenAtMillis = COALESCE(seenAtMillis, :seenAtMillis) " +
            "WHERE id IN (:messageIds) AND messageType IN ('MISSED_VOICE_CALL', 'MISSED_VIDEO_CALL')"
    )
    suspend fun markMissedCallsSeenByIds(messageIds: List<String>, seenAtMillis: Long)

    @Query(
        "UPDATE chat_messages SET deliveryStatus = 'SEEN', seenAtMillis = COALESCE(seenAtMillis, :seenAtMillis) " +
            "WHERE LOWER(peerKey) IN (:normalizedPeerKeys) " +
            "AND messageType IN ('MISSED_VOICE_CALL', 'MISSED_VIDEO_CALL') " +
            "AND (deliveryStatus != 'SEEN' OR seenAtMillis IS NULL)"
    )
    suspend fun markMissedCallsSeenForPeerKeys(normalizedPeerKeys: List<String>, seenAtMillis: Long)

    @Query(
        "UPDATE chat_messages SET " +
            "deliveryStatus = 'SEEN', " +
            "deliveredAtMillis = COALESCE(deliveredAtMillis, :eventTimestampMillis), " +
            "seenAtMillis = COALESCE(seenAtMillis, :eventTimestampMillis) " +
            "WHERE id IN (:messageIds) AND isOutgoing = 1"
    )
    suspend fun markOutgoingMessagesSeen(messageIds: List<String>, eventTimestampMillis: Long)

    @Query(
        "UPDATE chat_messages SET " +
            "deliveryStatus = 'DELIVERED', " +
            "deliveredAtMillis = COALESCE(deliveredAtMillis, :eventTimestampMillis) " +
            "WHERE id IN (:messageIds) AND isOutgoing = 1 AND deliveryStatus NOT IN ('DELIVERED', 'SEEN')"
    )
    suspend fun markOutgoingMessagesDelivered(messageIds: List<String>, eventTimestampMillis: Long)

    @Query(
        "UPDATE chat_messages SET deliveryStatus = 'SENT' " +
            "WHERE id IN (:messageIds) AND isOutgoing = 1 AND deliveryStatus = 'SENDING'"
    )
    suspend fun markOutgoingMessagesSent(messageIds: List<String>)
}

@Dao
interface KnownPeerDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPeer(entity: KnownPeerEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPeers(entities: List<KnownPeerEntity>)

    @Query("SELECT * FROM known_peers ORDER BY lastInteractionMillis DESC")
    suspend fun getAllPeers(): List<KnownPeerEntity>

    @Query("SELECT * FROM known_peers WHERE LOWER(onlineKey) = LOWER(:onlineKey) LIMIT 1")
    suspend fun findByOnlineKey(onlineKey: String): KnownPeerEntity?
}

@Entity(tableName = "pending_outbox_messages")
data class PendingOutboxEntity(
    @PrimaryKey
    val msgId: String,
    val peerId: String,
    val peerOnlineKey: String? = null,
    val payloadType: String,
    val text: String,
    val replyToText: String? = null,
    val createdAtMillis: Long,
    val attemptCount: Int = 0,
    val lastAttemptAtMillis: Long = 0L,
    val nextRetryAtMillis: Long = 0L
)

@Dao
interface PendingOutboxDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: PendingOutboxEntity)

    @Query("SELECT * FROM pending_outbox_messages ORDER BY createdAtMillis ASC")
    suspend fun getAllPending(): List<PendingOutboxEntity>

    @Query("SELECT * FROM pending_outbox_messages WHERE nextRetryAtMillis <= :nowMillis ORDER BY createdAtMillis ASC")
    suspend fun getDuePending(nowMillis: Long): List<PendingOutboxEntity>

    @Query("DELETE FROM pending_outbox_messages WHERE msgId = :msgId")
    suspend fun deleteByMsgId(msgId: String)

    @Query("DELETE FROM pending_outbox_messages WHERE msgId IN (:msgIds)")
    suspend fun deleteByMsgIds(msgIds: List<String>)

    @Query(
        "DELETE FROM pending_outbox_messages WHERE payloadType = 'MESSAGE_SEEN' " +
            "AND (LOWER(peerId) IN (:normalizedPeerIds) OR LOWER(COALESCE(peerOnlineKey, '')) IN (:normalizedPeerIds))"
    )
    suspend fun deleteSeenAcksForPeers(normalizedPeerIds: List<String>)

    @Query(
        "DELETE FROM pending_outbox_messages " +
            "WHERE LOWER(peerId) IN (:normalizedPeerIds) OR LOWER(COALESCE(peerOnlineKey, '')) IN (:normalizedPeerIds)"
    )
    suspend fun deleteAllForPeers(normalizedPeerIds: List<String>)

    @Query("DELETE FROM pending_outbox_messages WHERE createdAtMillis < :cutoffMillis")
    suspend fun deleteExpired(cutoffMillis: Long)
}

@Database(
    entities = [ChatMessageEntity::class, KnownPeerEntity::class, PendingOutboxEntity::class],
    version = 3,
    exportSchema = false
)
abstract class LayoverDatabase : RoomDatabase() {
    abstract fun chatMessageDao(): ChatMessageDao
    abstract fun knownPeerDao(): KnownPeerDao
    abstract fun pendingOutboxDao(): PendingOutboxDao

    companion object {
        private const val DATABASE_NAME = "layover_history.db"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `pending_outbox_messages` (
                        `msgId` TEXT NOT NULL,
                        `peerId` TEXT NOT NULL,
                        `peerOnlineKey` TEXT,
                        `payloadType` TEXT NOT NULL,
                        `text` TEXT NOT NULL,
                        `replyToText` TEXT,
                        `createdAtMillis` INTEGER NOT NULL,
                        `attemptCount` INTEGER NOT NULL,
                        `lastAttemptAtMillis` INTEGER NOT NULL,
                        `nextRetryAtMillis` INTEGER NOT NULL,
                        PRIMARY KEY(`msgId`)
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `chat_messages` ADD COLUMN `isFromMe` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE `chat_messages` SET `isFromMe` = `isOutgoing`")
            }
        }

        @Volatile
        private var instance: LayoverDatabase? = null

        fun getInstance(context: Context): LayoverDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    LayoverDatabase::class.java,
                    DATABASE_NAME
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
