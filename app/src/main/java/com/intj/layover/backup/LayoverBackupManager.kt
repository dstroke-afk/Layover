package com.intj.layover.backup

import android.content.Context
import android.content.SharedPreferences
import com.intj.layover.calling.LayoverApiClient
import com.intj.layover.calling.OnlineIdentityManager
import com.intj.layover.data.ChatMessageEntity
import com.intj.layover.data.KnownPeerEntity
import com.intj.layover.data.LayoverDatabase
import com.intj.layover.diagnostics.LayoverFileLogger
import com.intj.layover.model.ChatMessageType
import com.intj.layover.model.ConnectionStatus
import com.intj.layover.model.MessageDeliveryStatus
import com.intj.layover.model.PhotoTransferState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64

data class BackupPeerRecord(
    val peerId: String,
    val displayName: String,
    val handle: String,
    val gender: String? = null,
    val age: Int? = null,
    val status: String = ConnectionStatus.ACCEPTED.name,
    val onlineKey: String? = null,
    val onlinePublicKey: String? = null,
    val lastInteractionMillis: Long = 0L
) {
    fun toEntity(): KnownPeerEntity = KnownPeerEntity(
        peerId = peerId,
        displayName = displayName,
        handle = handle,
        gender = gender,
        age = age,
        status = status,
        onlineKey = onlineKey,
        onlinePublicKey = onlinePublicKey,
        lastInteractionMillis = lastInteractionMillis
    )

    companion object {
        fun fromEntity(entity: KnownPeerEntity): BackupPeerRecord = BackupPeerRecord(
            peerId = entity.peerId,
            displayName = entity.displayName,
            handle = entity.handle,
            gender = entity.gender,
            age = entity.age,
            status = entity.status,
            onlineKey = entity.onlineKey,
            onlinePublicKey = entity.onlinePublicKey,
            lastInteractionMillis = entity.lastInteractionMillis
        )
    }
}

data class BackupMessageRecord(
    val id: String,
    val peerKey: String,
    val senderId: String,
    val text: String,
    val isOutgoing: Boolean,
    val replyToText: String? = null,
    val timestampMillis: Long,
    val messageType: String = ChatMessageType.TEXT.name,
    val photoTransferId: String? = null,
    val photoFileSizeBytes: Long? = null,
    val photoState: String? = null,
    val photoMimeType: String? = null,
    val mediaFileId: String? = null,
    val deliveryStatus: String = MessageDeliveryStatus.DELIVERED.name,
    val deliveredAtMillis: Long? = null,
    val seenAtMillis: Long? = null
) {
    fun toEntity(
        resolvedLocalPhotoPath: String? = null,
        resolvedPhotoState: String? = photoState,
        resolvedPhotoSizeBytes: Long? = photoFileSizeBytes
    ): ChatMessageEntity = ChatMessageEntity(
        id = id,
        peerKey = peerKey,
        senderId = senderId,
        text = text,
        isOutgoing = isOutgoing,
        replyToText = replyToText,
        timestampMillis = timestampMillis,
        messageType = messageType,
        photoTransferId = photoTransferId ?: mediaFileId,
        photoFileSizeBytes = resolvedPhotoSizeBytes,
        photoLocalFilePath = resolvedLocalPhotoPath,
        photoState = resolvedPhotoState,
        photoMimeType = photoMimeType,
        deliveryStatus = deliveryStatus,
        deliveredAtMillis = deliveredAtMillis,
        seenAtMillis = seenAtMillis
    )

    companion object {
        fun fromEntity(entity: ChatMessageEntity, mediaFileId: String? = null): BackupMessageRecord =
            BackupMessageRecord(
                id = entity.id,
                peerKey = entity.peerKey,
                senderId = entity.senderId,
                text = entity.text,
                isOutgoing = entity.isOutgoing,
                replyToText = entity.replyToText,
                timestampMillis = entity.timestampMillis,
                messageType = entity.messageType,
                photoTransferId = entity.photoTransferId,
                photoFileSizeBytes = entity.photoFileSizeBytes,
                photoState = entity.photoState,
                photoMimeType = entity.photoMimeType,
                mediaFileId = mediaFileId,
                deliveryStatus = entity.deliveryStatus,
                deliveredAtMillis = entity.deliveredAtMillis,
                seenAtMillis = entity.seenAtMillis
            )
    }
}

data class BackupSnapshot(
    val version: Int = SNAPSHOT_VERSION,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val peers: List<BackupPeerRecord> = emptyList(),
    val messages: List<BackupMessageRecord> = emptyList()
) {
    companion object {
        const val SNAPSHOT_VERSION = 1
    }
}

/**
 * Pure JSON codec for [BackupSnapshot] using `org.json` so it runs identically on Android and JVM tests.
 */
object BackupSnapshotCodec {
    private val INVALID_FILE_ID_CHARS = Regex("[^a-zA-Z0-9_-]")

    /**
     * Extracts a sanitized media fileId (`[a-zA-Z0-9_-]`) from a filename or local path by stripping
     * directory segments and file extension.
     */
    fun sanitizeMediaFileId(rawPathOrName: String?): String? {
        val trimmed = rawPathOrName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val fileName = trimmed.substringAfterLast('/').substringAfterLast('\\')
        if (fileName.isEmpty()) return null
        val dotIndex = fileName.lastIndexOf('.')
        val baseName = if (dotIndex > 0) fileName.substring(0, dotIndex) else fileName
        val sanitized = INVALID_FILE_ID_CHARS.replace(baseName, "")
        return sanitized.takeIf { it.isNotEmpty() }
    }

    fun encode(snapshot: BackupSnapshot): String {
        val root = JSONObject().apply {
            put("version", snapshot.version)
            put("createdAtMillis", snapshot.createdAtMillis)
            put("peers", JSONArray().apply {
                for (peer in snapshot.peers) {
                    put(JSONObject().apply {
                        put("peerId", peer.peerId)
                        put("displayName", peer.displayName)
                        put("handle", peer.handle)
                        putNullableString("gender", peer.gender)
                        putNullableInt("age", peer.age)
                        put("status", peer.status)
                        putNullableString("onlineKey", peer.onlineKey)
                        putNullableString("onlinePublicKey", peer.onlinePublicKey)
                        put("lastInteractionMillis", peer.lastInteractionMillis)
                    })
                }
            })
            put("messages", JSONArray().apply {
                for (msg in snapshot.messages) {
                    put(JSONObject().apply {
                        put("id", msg.id)
                        put("peerKey", msg.peerKey)
                        put("senderId", msg.senderId)
                        put("text", msg.text)
                        put("isOutgoing", msg.isOutgoing)
                        putNullableString("replyToText", msg.replyToText)
                        put("timestampMillis", msg.timestampMillis)
                        put("messageType", msg.messageType)
                        putNullableString("photoTransferId", msg.photoTransferId)
                        putNullableLong("photoFileSizeBytes", msg.photoFileSizeBytes)
                        putNullableString("photoState", msg.photoState)
                        putNullableString("photoMimeType", msg.photoMimeType)
                        putNullableString("mediaFileId", msg.mediaFileId)
                        put("deliveryStatus", msg.deliveryStatus)
                        putNullableLong("deliveredAtMillis", msg.deliveredAtMillis)
                        putNullableLong("seenAtMillis", msg.seenAtMillis)
                    })
                }
            })
        }
        return root.toString()
    }

    fun decode(jsonText: String): BackupSnapshot {
        val root = JSONObject(jsonText)
        val version = root.optInt("version", BackupSnapshot.SNAPSHOT_VERSION)
        val createdAtMillis = root.optLong("createdAtMillis", 0L)

        val peersArray = root.optJSONArray("peers") ?: JSONArray()
        val peers = ArrayList<BackupPeerRecord>(peersArray.length())
        for (i in 0 until peersArray.length()) {
            val obj = peersArray.optJSONObject(i) ?: continue
            val peerId = obj.optString("peerId", "").trim()
            if (peerId.isEmpty()) continue
            val displayName = obj.optString("displayName", "").trim().ifEmpty { "Layover Peer" }
            val handle = obj.optString("handle", "").trim().ifEmpty { peerId }
            peers.add(
                BackupPeerRecord(
                    peerId = peerId,
                    displayName = displayName,
                    handle = handle,
                    gender = obj.optStringOrNull("gender"),
                    age = obj.optIntOrNull("age"),
                    status = obj.optString("status", ConnectionStatus.ACCEPTED.name)
                        .trim()
                        .ifEmpty { ConnectionStatus.ACCEPTED.name },
                    onlineKey = obj.optStringOrNull("onlineKey"),
                    onlinePublicKey = obj.optStringOrNull("onlinePublicKey"),
                    lastInteractionMillis = obj.optLong("lastInteractionMillis", 0L)
                )
            )
        }

        val messagesArray = root.optJSONArray("messages") ?: JSONArray()
        val messages = ArrayList<BackupMessageRecord>(messagesArray.length())
        for (i in 0 until messagesArray.length()) {
            val obj = messagesArray.optJSONObject(i) ?: continue
            val id = obj.optString("id", "").trim()
            val peerKey = obj.optString("peerKey", "").trim()
            if (id.isEmpty() || peerKey.isEmpty()) continue
            val isOutgoing = obj.optBoolean("isOutgoing", false)
            val defaultDelivery = if (isOutgoing) {
                MessageDeliveryStatus.SENT.name
            } else {
                MessageDeliveryStatus.DELIVERED.name
            }
            messages.add(
                BackupMessageRecord(
                    id = id,
                    peerKey = peerKey,
                    senderId = obj.optString("senderId", ""),
                    text = obj.optString("text", ""),
                    isOutgoing = isOutgoing,
                    replyToText = obj.optStringOrNull("replyToText"),
                    timestampMillis = obj.optLong("timestampMillis", 0L),
                    messageType = obj.optString("messageType", ChatMessageType.TEXT.name)
                        .trim()
                        .ifEmpty { ChatMessageType.TEXT.name },
                    photoTransferId = obj.optStringOrNull("photoTransferId"),
                    photoFileSizeBytes = obj.optLongOrNull("photoFileSizeBytes"),
                    photoState = obj.optStringOrNull("photoState"),
                    photoMimeType = obj.optStringOrNull("photoMimeType"),
                    mediaFileId = obj.optStringOrNull("mediaFileId"),
                    deliveryStatus = obj.optString("deliveryStatus", defaultDelivery)
                        .trim()
                        .ifEmpty { defaultDelivery },
                    deliveredAtMillis = obj.optLongOrNull("deliveredAtMillis"),
                    seenAtMillis = obj.optLongOrNull("seenAtMillis")
                )
            )
        }

        return BackupSnapshot(
            version = version,
            createdAtMillis = createdAtMillis,
            peers = peers,
            messages = messages
        )
    }

    private fun JSONObject.putNullableString(key: String, value: String?) {
        if (value == null) put(key, JSONObject.NULL) else put(key, value)
    }

    private fun JSONObject.putNullableInt(key: String, value: Int?) {
        if (value == null) put(key, JSONObject.NULL) else put(key, value)
    }

    private fun JSONObject.putNullableLong(key: String, value: Long?) {
        if (value == null) put(key, JSONObject.NULL) else put(key, value)
    }

    private fun JSONObject.optStringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key, "").takeIf { it.isNotEmpty() }
    }

    private fun JSONObject.optIntOrNull(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        val raw = opt(key) ?: return null
        return when (raw) {
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        }
    }

    private fun JSONObject.optLongOrNull(key: String): Long? {
        if (!has(key) || isNull(key)) return null
        val raw = opt(key) ?: return null
        return when (raw) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull()
            else -> null
        }
    }
}

data class BackupRestoreOutcome(
    val restoredFromServer: Boolean,
    val peersRestored: Int = 0,
    val messagesRestored: Int = 0,
    val mediaRestored: Int = 0,
    val lastBackupAtMillis: Long? = null
)

/**
 * Coordinates end-to-end encrypted chat history & photo media backups to the Layover backend,
 * plus automatic decryption and Room/filesystem restoration upon login.
 */
class LayoverBackupManager(
    private val appContext: Context,
    private val prefs: SharedPreferences,
    private val database: LayoverDatabase,
    private val apiClient: LayoverApiClient,
    private val onlineIdentityManager: OnlineIdentityManager,
    private val onLastBackupAtUpdated: (Long?) -> Unit = {}
) {
    companion object {
        const val KEY_BACKUP_KEY_B64 = "backup_key_b64"
        const val KEY_BACKUP_SALT_B64 = "backup_salt_b64"
        const val KEY_LAST_BACKUP_AT = "last_backup_at"
        const val KEY_UPLOADED_MEDIA_IDS = "uploaded_media_ids"
        const val PHOTOS_DIR_NAME = "layover_photos"
        const val BACKUP_VERSION = BackupSnapshot.SNAPSHOT_VERSION
    }

    private val backupMutex = Mutex()
    private val base64Encoder = Base64.getEncoder()
    private val base64Decoder = Base64.getDecoder()

    fun getLastBackupAtMillis(): Long? {
        val raw = prefs.getLong(KEY_LAST_BACKUP_AT, 0L)
        return raw.takeIf { it > 0L }
    }

    fun hasBackupKey(): Boolean {
        val keyB64 = prefs.getString(KEY_BACKUP_KEY_B64, null)?.trim()
        val saltB64 = prefs.getString(KEY_BACKUP_SALT_B64, null)?.trim()
        return !keyB64.isNullOrEmpty() && !saltB64.isNullOrEmpty()
    }

    /**
     * Generates a fresh random 256-bit AES backup key (Base64) for passwordless signup.
     */
    fun generateRandomBackupKeyB64(): String {
        val keyBytes = BackupCrypto.generateRandomKeyBytes()
        return base64Encoder.encodeToString(keyBytes)
    }

    /**
     * Persists the client-generated random 256-bit [backupKeyB64] and a random 16-byte salt
     * locally in SharedPreferences after successful OTP signup.
     */
    suspend fun persistBackupKeyForSignUp(backupKeyB64: String) = backupMutex.withLock {
        val cleanKeyB64 = backupKeyB64.trim()
        val decoded = runCatching { base64Decoder.decode(cleanKeyB64) }.getOrNull()
        val effectiveKeyB64 = if (decoded != null && decoded.size == BackupCrypto.KEY_LENGTH_BYTES) {
            cleanKeyB64
        } else {
            generateRandomBackupKeyB64()
        }
        val saltB64 = base64Encoder.encodeToString(BackupCrypto.generateSalt())
        prefs.edit()
            .putString(KEY_BACKUP_KEY_B64, effectiveKeyB64)
            .putString(KEY_BACKUP_SALT_B64, saltB64)
            .putLong(KEY_LAST_BACKUP_AT, 0L)
            .putStringSet(KEY_UPLOADED_MEDIA_IDS, emptySet())
            .apply()
        onLastBackupAtUpdated(null)
        LayoverFileLogger.log("BackupManager: persisted random 256-bit backup key on OTP signup.")
    }

    /**
     * Clears persisted backup key/salt/tracking state on logout.
     */
    suspend fun clearLocalBackupCredentials() = backupMutex.withLock {
        prefs.edit()
            .remove(KEY_BACKUP_KEY_B64)
            .remove(KEY_BACKUP_SALT_B64)
            .remove(KEY_LAST_BACKUP_AT)
            .remove(KEY_UPLOADED_MEDIA_IDS)
            .apply()
        onLastBackupAtUpdated(null)
        LayoverFileLogger.log("BackupManager: cleared local backup credentials on logout.")
    }

    /**
     * Restores the random 256-bit backup key returned by OTP login (`user.backupKeyB64`), downloads
     * any existing encrypted chat backup + missing photo media, decrypts and upserts them into
     * Room + `filesDir/layover_photos`, and persists key material for future automatic backups.
     */
    suspend fun restoreBackupOnOtpLogin(
        authToken: String,
        serverBackupKeyB64: String?
    ): BackupRestoreOutcome = backupMutex.withLock {
        val cleanToken = authToken.trim()
        if (cleanToken.isEmpty()) {
            return@withLock BackupRestoreOutcome(restoredFromServer = false)
        }

        val resolvedKeyPair: Pair<String, ByteArray> = run {
            val serverClean = serverBackupKeyB64?.trim()?.takeIf { it.isNotEmpty() }
            val serverDecoded = serverClean?.let { runCatching { base64Decoder.decode(it) }.getOrNull() }
            if (serverClean != null && serverDecoded != null && serverDecoded.size == BackupCrypto.KEY_LENGTH_BYTES) {
                serverClean to serverDecoded
            } else {
                val storedClean = prefs.getString(KEY_BACKUP_KEY_B64, null)?.trim()?.takeIf { it.isNotEmpty() }
                val storedDecoded = storedClean?.let { runCatching { base64Decoder.decode(it) }.getOrNull() }
                if (storedClean != null && storedDecoded != null && storedDecoded.size == BackupCrypto.KEY_LENGTH_BYTES) {
                    storedClean to storedDecoded
                } else {
                    val freshBytes = BackupCrypto.generateRandomKeyBytes()
                    base64Encoder.encodeToString(freshBytes) to freshBytes
                }
            }
        }
        val (effectiveKeyB64, keyBytes) = resolvedKeyPair

        val downloadResult = apiClient.downloadChatBackup(cleanToken)
        if (downloadResult.isFailure) {
            val err = downloadResult.exceptionOrNull()
            LayoverFileLogger.logError("BackupManager: downloadChatBackup failed on OTP login", err)
            val fallbackSaltB64 = prefs.getString(KEY_BACKUP_SALT_B64, null)?.trim()?.takeIf { it.isNotEmpty() }
                ?: base64Encoder.encodeToString(BackupCrypto.generateSalt())
            prefs.edit()
                .putString(KEY_BACKUP_KEY_B64, effectiveKeyB64)
                .putString(KEY_BACKUP_SALT_B64, fallbackSaltB64)
                .apply()
            return@withLock BackupRestoreOutcome(
                restoredFromServer = false,
                lastBackupAtMillis = getLastBackupAtMillis()
            )
        }

        val remoteBackup = downloadResult.getOrNull()
        if (remoteBackup == null) {
            LayoverFileLogger.log("BackupManager: no existing server backup found on OTP login; storing backup key.")
            val freshSaltB64 = base64Encoder.encodeToString(BackupCrypto.generateSalt())
            prefs.edit()
                .putString(KEY_BACKUP_KEY_B64, effectiveKeyB64)
                .putString(KEY_BACKUP_SALT_B64, freshSaltB64)
                .putLong(KEY_LAST_BACKUP_AT, 0L)
                .putStringSet(KEY_UPLOADED_MEDIA_IDS, emptySet())
                .apply()
            onLastBackupAtUpdated(null)
            return@withLock BackupRestoreOutcome(restoredFromServer = false, lastBackupAtMillis = null)
        }

        return@withLock withContext(Dispatchers.IO) {
            runCatching {
                val ivBytes = base64Decoder.decode(remoteBackup.iv)
                val ciphertextBytes = base64Decoder.decode(remoteBackup.encryptedPayload)

                val plainJsonBytes = withContext(Dispatchers.Default) {
                    BackupCrypto.decrypt(ciphertext = ciphertextBytes, iv = ivBytes, keyBytes = keyBytes)
                }
                val snapshot = BackupSnapshotCodec.decode(String(plainJsonBytes, Charsets.UTF_8))

                val uploadedMediaIds = HashSet<String>(
                    prefs.getStringSet(KEY_UPLOADED_MEDIA_IDS, emptySet()).orEmpty()
                )

                val peerEntities = snapshot.peers.map { it.toEntity() }
                if (peerEntities.isNotEmpty()) {
                    database.knownPeerDao().upsertPeers(peerEntities)
                }

                val photosDir = File(appContext.filesDir, PHOTOS_DIR_NAME).apply {
                    if (!exists()) mkdirs()
                }
                var mediaRestoredCount = 0
                val restoredMessages = ArrayList<ChatMessageEntity>(snapshot.messages.size)

                for (record in snapshot.messages) {
                    val safeFileId = BackupSnapshotCodec.sanitizeMediaFileId(record.mediaFileId)
                    if (safeFileId != null) {
                        val targetFile = File(photosDir, "$safeFileId.jpg")
                        var localPath: String? = null
                        var resolvedState = record.photoState ?: PhotoTransferState.AVAILABLE.name
                        var resolvedSize = record.photoFileSizeBytes

                        if (targetFile.exists() && targetFile.isFile && targetFile.length() > 0L) {
                            localPath = targetFile.absolutePath
                            resolvedState = PhotoTransferState.COMPLETED.name
                            resolvedSize = resolvedSize?.takeIf { it > 0L } ?: targetFile.length()
                            uploadedMediaIds.add(safeFileId)
                        } else {
                            val mediaResult = apiClient.downloadMediaBackup(cleanToken, safeFileId)
                            val encryptedMedia = mediaResult.getOrNull()
                            if (encryptedMedia != null && encryptedMedia.isNotEmpty()) {
                                val decryptedMedia = runCatching {
                                    withContext(Dispatchers.Default) {
                                        BackupCrypto.decryptMediaBlob(encryptedMedia, keyBytes)
                                    }
                                }.onFailure { err ->
                                    LayoverFileLogger.logError(
                                        "BackupManager: failed to decrypt restored media fileId=$safeFileId",
                                        err
                                    )
                                }.getOrNull()

                                if (decryptedMedia != null && decryptedMedia.isNotEmpty()) {
                                    val written = writeFileAtomically(targetFile, decryptedMedia)
                                    if (written) {
                                        localPath = targetFile.absolutePath
                                        resolvedState = PhotoTransferState.COMPLETED.name
                                        resolvedSize = resolvedSize?.takeIf { it > 0L } ?: decryptedMedia.size.toLong()
                                        uploadedMediaIds.add(safeFileId)
                                        mediaRestoredCount++
                                    } else {
                                        resolvedState = PhotoTransferState.AVAILABLE.name
                                    }
                                } else {
                                    resolvedState = PhotoTransferState.AVAILABLE.name
                                }
                            } else {
                                if (mediaResult.isFailure) {
                                    LayoverFileLogger.logError(
                                        "BackupManager: failed to download media fileId=$safeFileId",
                                        mediaResult.exceptionOrNull()
                                    )
                                }
                                resolvedState = PhotoTransferState.AVAILABLE.name
                            }
                        }

                        restoredMessages.add(
                            record.toEntity(
                                resolvedLocalPhotoPath = localPath,
                                resolvedPhotoState = resolvedState,
                                resolvedPhotoSizeBytes = resolvedSize
                            )
                        )
                    } else {
                        restoredMessages.add(record.toEntity())
                    }
                }

                if (restoredMessages.isNotEmpty()) {
                    database.chatMessageDao().upsertMessages(restoredMessages)
                }

                val restoredBackupAt = remoteBackup.updatedAtMillis ?: System.currentTimeMillis()
                val saltToPersist = remoteBackup.salt.trim().takeIf { it.isNotEmpty() }
                    ?: base64Encoder.encodeToString(BackupCrypto.generateSalt())
                prefs.edit()
                    .putString(KEY_BACKUP_KEY_B64, effectiveKeyB64)
                    .putString(KEY_BACKUP_SALT_B64, saltToPersist)
                    .putLong(KEY_LAST_BACKUP_AT, restoredBackupAt)
                    .putStringSet(KEY_UPLOADED_MEDIA_IDS, HashSet(uploadedMediaIds))
                    .apply()
                onLastBackupAtUpdated(restoredBackupAt)

                LayoverFileLogger.log(
                    "BackupManager: restored backup on OTP login: peers=${peerEntities.size}, " +
                        "messages=${restoredMessages.size}, media=$mediaRestoredCount"
                )
                BackupRestoreOutcome(
                    restoredFromServer = true,
                    peersRestored = peerEntities.size,
                    messagesRestored = restoredMessages.size,
                    mediaRestored = mediaRestoredCount,
                    lastBackupAtMillis = restoredBackupAt
                )
            }.getOrElse { err ->
                LayoverFileLogger.logError("BackupManager: failed to decrypt/restore server backup on OTP login", err)
                val fallbackSaltB64 = remoteBackup.salt.trim().takeIf { it.isNotEmpty() }
                    ?: base64Encoder.encodeToString(BackupCrypto.generateSalt())
                prefs.edit()
                    .putString(KEY_BACKUP_KEY_B64, effectiveKeyB64)
                    .putString(KEY_BACKUP_SALT_B64, fallbackSaltB64)
                    .apply()
                BackupRestoreOutcome(
                    restoredFromServer = false,
                    lastBackupAtMillis = getLastBackupAtMillis()
                )
            }
        }
    }

    /**
     * Generates a fresh 16-byte salt, derives the 256-bit backup key from [password], and persists
     * both in SharedPreferences so future background backups run without re-prompting.
     */
    suspend fun initializeBackupKeyForSignUp(password: String) = backupMutex.withLock {
        if (password.isEmpty()) return@withLock
        val (saltB64, keyB64) = withContext(Dispatchers.Default) {
            val salt = BackupCrypto.generateSalt()
            val key = BackupCrypto.deriveKey(password, salt)
            base64Encoder.encodeToString(salt) to base64Encoder.encodeToString(key)
        }
        prefs.edit()
            .putString(KEY_BACKUP_KEY_B64, keyB64)
            .putString(KEY_BACKUP_SALT_B64, saltB64)
            .putLong(KEY_LAST_BACKUP_AT, 0L)
            .putStringSet(KEY_UPLOADED_MEDIA_IDS, emptySet())
            .apply()
        onLastBackupAtUpdated(null)
        LayoverFileLogger.log("BackupManager: derived and persisted fresh backup key on signup.")
    }

    /**
     * Downloads any existing encrypted chat backup for the logged-in user, derives the backup key
     * from [password] + the backup's salt (or a new 16-byte salt when no backup exists), restores
     * all peers, messages, and missing photo media into Room + `filesDir/layover_photos`, and
     * persists the backup key & metadata in SharedPreferences.
     */
    suspend fun restoreBackupOnLogin(
        authToken: String,
        password: String
    ): BackupRestoreOutcome = backupMutex.withLock {
        val cleanToken = authToken.trim()
        if (cleanToken.isEmpty() || password.isEmpty()) {
            return@withLock BackupRestoreOutcome(restoredFromServer = false)
        }

        val downloadResult = apiClient.downloadChatBackup(cleanToken)
        if (downloadResult.isFailure) {
            val err = downloadResult.exceptionOrNull()
            LayoverFileLogger.logError("BackupManager: downloadChatBackup failed on login", err)
            if (!hasBackupKey()) {
                deriveAndPersistFreshKeyUnlocked(password, resetTracking = false)
            }
            return@withLock BackupRestoreOutcome(
                restoredFromServer = false,
                lastBackupAtMillis = getLastBackupAtMillis()
            )
        }

        val remoteBackup = downloadResult.getOrNull()
        if (remoteBackup == null) {
            LayoverFileLogger.log("BackupManager: no existing server backup found on login; deriving fresh backup key.")
            deriveAndPersistFreshKeyUnlocked(password, resetTracking = true)
            return@withLock BackupRestoreOutcome(restoredFromServer = false, lastBackupAtMillis = null)
        }

        return@withLock withContext(Dispatchers.IO) {
            runCatching {
                val saltBytes = base64Decoder.decode(remoteBackup.salt)
                val ivBytes = base64Decoder.decode(remoteBackup.iv)
                val ciphertextBytes = base64Decoder.decode(remoteBackup.encryptedPayload)

                val keyBytes = withContext(Dispatchers.Default) {
                    BackupCrypto.deriveKey(password, saltBytes)
                }
                val keyB64 = base64Encoder.encodeToString(keyBytes)

                // Decrypt and parse snapshot before committing restored data
                val plainJsonBytes = withContext(Dispatchers.Default) {
                    BackupCrypto.decrypt(ciphertext = ciphertextBytes, iv = ivBytes, keyBytes = keyBytes)
                }
                val snapshot = BackupSnapshotCodec.decode(String(plainJsonBytes, Charsets.UTF_8))

                // Persist derived key + server salt so future backups use the same key material
                val uploadedMediaIds = HashSet<String>(
                    prefs.getStringSet(KEY_UPLOADED_MEDIA_IDS, emptySet()).orEmpty()
                )

                val peerEntities = snapshot.peers.map { it.toEntity() }
                if (peerEntities.isNotEmpty()) {
                    database.knownPeerDao().upsertPeers(peerEntities)
                }

                val photosDir = File(appContext.filesDir, PHOTOS_DIR_NAME).apply {
                    if (!exists()) mkdirs()
                }
                var mediaRestoredCount = 0
                val restoredMessages = ArrayList<ChatMessageEntity>(snapshot.messages.size)

                for (record in snapshot.messages) {
                    val safeFileId = BackupSnapshotCodec.sanitizeMediaFileId(record.mediaFileId)
                    if (safeFileId != null) {
                        val targetFile = File(photosDir, "$safeFileId.jpg")
                        var localPath: String? = null
                        var resolvedState = record.photoState ?: PhotoTransferState.AVAILABLE.name
                        var resolvedSize = record.photoFileSizeBytes

                        if (targetFile.exists() && targetFile.isFile && targetFile.length() > 0L) {
                            localPath = targetFile.absolutePath
                            resolvedState = PhotoTransferState.COMPLETED.name
                            resolvedSize = resolvedSize?.takeIf { it > 0L } ?: targetFile.length()
                            uploadedMediaIds.add(safeFileId)
                        } else {
                            val mediaResult = apiClient.downloadMediaBackup(cleanToken, safeFileId)
                            val encryptedMedia = mediaResult.getOrNull()
                            if (encryptedMedia != null && encryptedMedia.isNotEmpty()) {
                                val decryptedMedia = runCatching {
                                    withContext(Dispatchers.Default) {
                                        BackupCrypto.decryptMediaBlob(encryptedMedia, keyBytes)
                                    }
                                }.onFailure { err ->
                                    LayoverFileLogger.logError(
                                        "BackupManager: failed to decrypt restored media fileId=$safeFileId",
                                        err
                                    )
                                }.getOrNull()

                                if (decryptedMedia != null && decryptedMedia.isNotEmpty()) {
                                    val written = writeFileAtomically(targetFile, decryptedMedia)
                                    if (written) {
                                        localPath = targetFile.absolutePath
                                        resolvedState = PhotoTransferState.COMPLETED.name
                                        resolvedSize = resolvedSize?.takeIf { it > 0L } ?: decryptedMedia.size.toLong()
                                        uploadedMediaIds.add(safeFileId)
                                        mediaRestoredCount++
                                    } else {
                                        resolvedState = PhotoTransferState.AVAILABLE.name
                                    }
                                } else {
                                    resolvedState = PhotoTransferState.AVAILABLE.name
                                }
                            } else {
                                if (mediaResult.isFailure) {
                                    LayoverFileLogger.logError(
                                        "BackupManager: failed to download media fileId=$safeFileId",
                                        mediaResult.exceptionOrNull()
                                    )
                                }
                                resolvedState = PhotoTransferState.AVAILABLE.name
                            }
                        }

                        restoredMessages.add(
                            record.toEntity(
                                resolvedLocalPhotoPath = localPath,
                                resolvedPhotoState = resolvedState,
                                resolvedPhotoSizeBytes = resolvedSize
                            )
                        )
                    } else {
                        restoredMessages.add(record.toEntity())
                    }
                }

                if (restoredMessages.isNotEmpty()) {
                    database.chatMessageDao().upsertMessages(restoredMessages)
                }

                val restoredBackupAt = remoteBackup.updatedAtMillis ?: System.currentTimeMillis()
                prefs.edit()
                    .putString(KEY_BACKUP_KEY_B64, keyB64)
                    .putString(KEY_BACKUP_SALT_B64, remoteBackup.salt)
                    .putLong(KEY_LAST_BACKUP_AT, restoredBackupAt)
                    .putStringSet(KEY_UPLOADED_MEDIA_IDS, HashSet(uploadedMediaIds))
                    .apply()
                onLastBackupAtUpdated(restoredBackupAt)

                LayoverFileLogger.log(
                    "BackupManager: restored backup on login: peers=${peerEntities.size}, " +
                        "messages=${restoredMessages.size}, media=$mediaRestoredCount"
                )
                BackupRestoreOutcome(
                    restoredFromServer = true,
                    peersRestored = peerEntities.size,
                    messagesRestored = restoredMessages.size,
                    mediaRestored = mediaRestoredCount,
                    lastBackupAtMillis = restoredBackupAt
                )
            }.getOrElse { err ->
                LayoverFileLogger.logError("BackupManager: failed to decrypt/restore server backup on login", err)
                if (!hasBackupKey()) {
                    deriveAndPersistFreshKeyUnlocked(password, resetTracking = false)
                }
                BackupRestoreOutcome(
                    restoredFromServer = false,
                    lastBackupAtMillis = getLastBackupAtMillis()
                )
            }
        }
    }

    /**
     * Encrypts and uploads any unbacked-up local photo media followed by an encrypted JSON snapshot
     * of all Room `known_peers` and `chat_messages`. Fails gracefully without crashing offline usage.
     */
    suspend fun backupChatsAndMediaNow(): Result<Long> = backupMutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                val authToken = onlineIdentityManager.getAuthToken()?.trim().orEmpty()
                if (authToken.isEmpty()) {
                    throw IllegalStateException("Please sign in to back up your chats.")
                }
                val keyB64 = prefs.getString(KEY_BACKUP_KEY_B64, null)?.trim().orEmpty()
                val saltB64 = prefs.getString(KEY_BACKUP_SALT_B64, null)?.trim().orEmpty()
                if (keyB64.isEmpty() || saltB64.isEmpty()) {
                    throw IllegalStateException("Backup encryption key unavailable. Please log in again.")
                }
                val keyBytes = base64Decoder.decode(keyB64)
                require(keyBytes.size == BackupCrypto.KEY_LENGTH_BYTES) {
                    "Stored backup encryption key is corrupted."
                }

                val peers = database.knownPeerDao().getAllPeers()
                val messages = database.chatMessageDao().getAllMessages()

                val photosDirCanonical = runCatching {
                    File(appContext.filesDir, PHOTOS_DIR_NAME).canonicalFile
                }.getOrNull()

                val uploadedMediaIds = HashSet<String>(
                    prefs.getStringSet(KEY_UPLOADED_MEDIA_IDS, emptySet()).orEmpty()
                )

                val messageRecords = ArrayList<BackupMessageRecord>(messages.size)
                var newlyUploadedMediaCount = 0

                for (entity in messages) {
                    val localPhotoFile = resolveEligiblePhotoFile(entity.photoLocalFilePath, photosDirCanonical)
                    val mediaFileId = if (localPhotoFile != null) {
                        val fileId = BackupSnapshotCodec.sanitizeMediaFileId(localPhotoFile.name)
                            ?: BackupSnapshotCodec.sanitizeMediaFileId(entity.photoTransferId)
                        if (fileId != null && fileId !in uploadedMediaIds) {
                            val plainBytes = localPhotoFile.readBytes()
                            if (plainBytes.isNotEmpty()) {
                                val encryptedBlob = withContext(Dispatchers.Default) {
                                    BackupCrypto.encryptMediaBlob(plainBytes, keyBytes)
                                }
                                val uploadMediaResult = apiClient.uploadMediaBackup(
                                    authToken = authToken,
                                    fileId = fileId,
                                    encryptedBytes = encryptedBlob
                                )
                                if (uploadMediaResult.isFailure) {
                                    throw uploadMediaResult.exceptionOrNull()
                                        ?: IllegalStateException("Media upload failed for $fileId")
                                }
                                uploadedMediaIds.add(fileId)
                                newlyUploadedMediaCount++
                                prefs.edit()
                                    .putStringSet(KEY_UPLOADED_MEDIA_IDS, HashSet(uploadedMediaIds))
                                    .apply()
                            }
                        }
                        fileId
                    } else {
                        // Preserve already-uploaded media reference if the transferId was previously uploaded
                        val candidateId = BackupSnapshotCodec.sanitizeMediaFileId(entity.photoTransferId)
                        if (candidateId != null && candidateId in uploadedMediaIds) candidateId else null
                    }
                    messageRecords.add(BackupMessageRecord.fromEntity(entity, mediaFileId = mediaFileId))
                }

                val snapshot = BackupSnapshot(
                    version = BACKUP_VERSION,
                    createdAtMillis = System.currentTimeMillis(),
                    peers = peers.map { BackupPeerRecord.fromEntity(it) },
                    messages = messageRecords
                )
                val snapshotJson = BackupSnapshotCodec.encode(snapshot)
                val (ivBytes, ciphertextBytes) = withContext(Dispatchers.Default) {
                    BackupCrypto.encrypt(snapshotJson.toByteArray(Charsets.UTF_8), keyBytes)
                }

                val uploadChatResult = apiClient.uploadChatBackup(
                    authToken = authToken,
                    encryptedPayloadB64 = base64Encoder.encodeToString(ciphertextBytes),
                    ivB64 = base64Encoder.encodeToString(ivBytes),
                    saltB64 = saltB64,
                    version = BACKUP_VERSION
                )
                val updatedAtMillis = uploadChatResult.getOrThrow()

                prefs.edit()
                    .putLong(KEY_LAST_BACKUP_AT, updatedAtMillis)
                    .putStringSet(KEY_UPLOADED_MEDIA_IDS, HashSet(uploadedMediaIds))
                    .apply()
                onLastBackupAtUpdated(updatedAtMillis)

                LayoverFileLogger.log(
                    "BackupManager: chat & media backup succeeded: peers=${peers.size}, " +
                        "messages=${messages.size}, newMedia=$newlyUploadedMediaCount, updatedAt=$updatedAtMillis"
                )
                updatedAtMillis
            }.onFailure { err ->
                LayoverFileLogger.logError("BackupManager: backupChatsAndMediaNow failed", err)
            }
        }
    }

    private suspend fun deriveAndPersistFreshKeyUnlocked(password: String, resetTracking: Boolean) {
        val (saltB64, keyB64) = withContext(Dispatchers.Default) {
            val salt = BackupCrypto.generateSalt()
            val key = BackupCrypto.deriveKey(password, salt)
            base64Encoder.encodeToString(salt) to base64Encoder.encodeToString(key)
        }
        val editor = prefs.edit()
            .putString(KEY_BACKUP_KEY_B64, keyB64)
            .putString(KEY_BACKUP_SALT_B64, saltB64)
        if (resetTracking) {
            editor.putLong(KEY_LAST_BACKUP_AT, 0L)
            editor.putStringSet(KEY_UPLOADED_MEDIA_IDS, emptySet())
        }
        editor.apply()
        if (resetTracking) {
            onLastBackupAtUpdated(null)
        }
    }

    private fun resolveEligiblePhotoFile(rawPath: String?, photosDirCanonical: File?): File? {
        val cleanPath = rawPath?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val allowedRoot = photosDirCanonical ?: return null
        val candidate = runCatching { File(cleanPath).canonicalFile }.getOrNull() ?: return null
        if (!candidate.exists() || !candidate.isFile || candidate.length() <= 0L) return null
        val allowedPrefix = allowedRoot.path + File.separator
        if (!candidate.path.startsWith(allowedPrefix)) return null
        return candidate
    }

    private fun writeFileAtomically(targetFile: File, bytes: ByteArray): Boolean {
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
}
