package com.intj.layover

import com.intj.layover.backup.BackupCrypto
import com.intj.layover.backup.BackupMessageRecord
import com.intj.layover.backup.BackupPeerRecord
import com.intj.layover.backup.BackupSnapshot
import com.intj.layover.backup.BackupSnapshotCodec
import com.intj.layover.backup.BackupSnapshotNormalizer
import com.intj.layover.ble.LayoverAppRuntime
import com.intj.layover.ble.LayoverBlePayloadEncoder
import com.intj.layover.ble.PeerAliasRegistry
import com.intj.layover.calling.LayoverApiClient
import com.intj.layover.data.ChatMessageEntity
import com.intj.layover.data.KnownPeerEntity
import com.intj.layover.model.ChatMessageType
import com.intj.layover.model.ConnectionStatus
import com.intj.layover.model.LayoverUiState
import com.intj.layover.model.MessageDeliveryStatus
import com.intj.layover.model.PhotoTransferState
import com.intj.layover.ui.screens.formatBackupTimestamp
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.GeneralSecurityException
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class LayoverBackupCryptoTest {

    @Test
    fun backupCrypto_random256BitKey_roundTripForPasswordlessBackupAndMedia() {
        val key1 = BackupCrypto.generateRandomKeyBytes()
        val key2 = BackupCrypto.generateRandomKeyBytes()
        assertEquals(BackupCrypto.KEY_LENGTH_BYTES, key1.size)
        assertEquals(BackupCrypto.KEY_LENGTH_BYTES, key2.size)
        assertFalse("Generated 256-bit keys must be unique", key1.contentEquals(key2))

        val keyB64 = java.util.Base64.getEncoder().encodeToString(key1)
        val restoredKey = java.util.Base64.getDecoder().decode(keyB64)

        val chatJson = """{"version":1,"peers":[{"peerId":"dev_99"}],"messages":[{"id":"m1","text":"OTP login restore"}]}"""
        val (iv, ciphertext) = BackupCrypto.encrypt(chatJson.toByteArray(Charsets.UTF_8), key1)
        val decryptedChat = String(BackupCrypto.decrypt(ciphertext, iv, restoredKey), Charsets.UTF_8)
        assertEquals(chatJson, decryptedChat)

        val mediaPlain = ByteArray(1024) { idx -> ((idx * 13 + 5) and 0xFF).toByte() }
        val mediaBlob = BackupCrypto.encryptMediaBlob(mediaPlain, key1)
        assertArrayEquals(mediaPlain, BackupCrypto.decryptMediaBlob(mediaBlob, restoredKey))

        try {
            BackupCrypto.decrypt(ciphertext, iv, key2)
            fail("Expected decryption to fail with wrong random key")
        } catch (_: GeneralSecurityException) {
            // expected
        }
    }

    @Test
    fun backupCrypto_pbkdf2AndAesGcm_roundTripForChatJson() {
        val password = "Correct-Horse-Battery-Staple-42!"
        val salt = BackupCrypto.generateSalt()
        assertEquals(BackupCrypto.SALT_LENGTH_BYTES, salt.size)

        val key1 = BackupCrypto.deriveKey(password, salt)
        val key2 = BackupCrypto.deriveKey(password, salt)
        assertEquals(BackupCrypto.KEY_LENGTH_BYTES, key1.size)
        assertArrayEquals(key1, key2)

        val otherSalt = BackupCrypto.generateSalt()
        val keyDifferentSalt = BackupCrypto.deriveKey(password, otherSalt)
        assertFalse(key1.contentEquals(keyDifferentSalt))

        val plainJson = """{"version":1,"peers":[{"peerId":"dev_1"}],"messages":[{"id":"m1","text":"Hello Layover!"}]}"""
        val plainBytes = plainJson.toByteArray(Charsets.UTF_8)

        val (iv1, ciphertext1) = BackupCrypto.encrypt(plainBytes, key1)
        val (iv2, ciphertext2) = BackupCrypto.encrypt(plainBytes, key1)

        assertEquals(BackupCrypto.IV_LENGTH_BYTES, iv1.size)
        assertFalse("Fresh random IV must be generated per encryption", iv1.contentEquals(iv2))
        assertFalse("Ciphertext must differ for distinct IVs", ciphertext1.contentEquals(ciphertext2))
        assertFalse("Ciphertext must not match plaintext", ciphertext1.contentEquals(plainBytes))

        val decrypted1 = BackupCrypto.decrypt(ciphertext1, iv1, key2)
        val decrypted2 = BackupCrypto.decrypt(ciphertext2, iv2, key2)
        assertEquals(plainJson, String(decrypted1, Charsets.UTF_8))
        assertEquals(plainJson, String(decrypted2, Charsets.UTF_8))
    }

    @Test
    fun backupCrypto_mediaBlob_roundTripAndIvPrefixLayout() {
        val salt = BackupCrypto.generateSalt()
        val key = BackupCrypto.deriveKey("media-passphrase-99", salt)
        val fakeJpegBytes = ByteArray(4096) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }

        val encryptedBlob = BackupCrypto.encryptMediaBlob(fakeJpegBytes, key)
        assertEquals(
            BackupCrypto.IV_LENGTH_BYTES + fakeJpegBytes.size + BackupCrypto.GCM_TAG_LENGTH_BYTES,
            encryptedBlob.size
        )

        val decryptedBytes = BackupCrypto.decryptMediaBlob(encryptedBlob, key)
        assertArrayEquals(fakeJpegBytes, decryptedBytes)
    }

    @Test
    fun backupCrypto_wrongPasswordAndTampering_failCleanly() {
        val salt = BackupCrypto.generateSalt()
        val correctKey = BackupCrypto.deriveKey("right-password", salt)
        val wrongKey = BackupCrypto.deriveKey("wrong-password", salt)

        val plainBytes = "Top secret chat history".toByteArray(Charsets.UTF_8)
        val (iv, ciphertext) = BackupCrypto.encrypt(plainBytes, correctKey)

        // 1. Wrong password on chat payload
        try {
            BackupCrypto.decrypt(ciphertext, iv, wrongKey)
            fail("Expected decryption to fail with wrong password")
        } catch (_: GeneralSecurityException) {
            // expected AEADBadTagException
        }

        // 2. Tampered chat ciphertext
        val tampered = ciphertext.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()
        try {
            BackupCrypto.decrypt(tampered, iv, correctKey)
            fail("Expected decryption to fail on tampered ciphertext")
        } catch (_: GeneralSecurityException) {
            // expected
        }

        // 3. Wrong password on media blob
        val mediaPlain = ByteArray(512) { it.toByte() }
        val mediaBlob = BackupCrypto.encryptMediaBlob(mediaPlain, correctKey)
        try {
            BackupCrypto.decryptMediaBlob(mediaBlob, wrongKey)
            fail("Expected media blob decryption to fail with wrong password")
        } catch (_: GeneralSecurityException) {
            // expected
        }

        // 4. Tampered media blob
        val tamperedBlob = mediaBlob.copyOf()
        tamperedBlob[BackupCrypto.IV_LENGTH_BYTES + 10] =
            (tamperedBlob[BackupCrypto.IV_LENGTH_BYTES + 10].toInt() xor 0x55).toByte()
        try {
            BackupCrypto.decryptMediaBlob(tamperedBlob, correctKey)
            fail("Expected media blob decryption to fail on tampered bytes")
        } catch (_: GeneralSecurityException) {
            // expected
        }
    }

    @Test
    fun snapshotCodec_roundTripPreservesPeersMessagesDeliveryStatusAndMediaFileId() {
        val original = BackupSnapshot(
            version = 1,
            createdAtMillis = 1_733_550_000_000L,
            peers = listOf(
                BackupPeerRecord(
                    peerId = "dev_a1b2c3d4",
                    displayName = "Alex Rivera",
                    handle = "dev_a1b2c3d4",
                    gender = "MALE",
                    age = 28,
                    status = ConnectionStatus.ACCEPTED.name,
                    onlineKey = "a1b2c3d4e5f6",
                    onlinePublicKey = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEalex==",
                    lastInteractionMillis = 1_733_549_900_000L
                ),
                BackupPeerRecord(
                    peerId = "online_998877665544",
                    displayName = "Maya Lin",
                    handle = "online_998877665544",
                    gender = null,
                    age = null,
                    status = ConnectionStatus.ACCEPTED.name,
                    onlineKey = "998877665544",
                    onlinePublicKey = null,
                    lastInteractionMillis = 1_733_540_000_000L
                )
            ),
            messages = listOf(
                BackupMessageRecord(
                    id = "msg_1001",
                    peerKey = "dev_a1b2c3d4",
                    senderId = "user",
                    text = "Hey Alex, landed at gate B12!",
                    isOutgoing = true,
                    replyToText = null,
                    timestampMillis = 1_733_549_000_000L,
                    messageType = ChatMessageType.TEXT.name,
                    deliveryStatus = MessageDeliveryStatus.SEEN.name,
                    deliveredAtMillis = 1_733_549_001_000L,
                    seenAtMillis = 1_733_549_005_000L
                ),
                BackupMessageRecord(
                    id = "photo_ph_0123456789",
                    peerKey = "dev_a1b2c3d4",
                    senderId = "dev_a1b2c3d4",
                    text = "",
                    isOutgoing = false,
                    replyToText = "Hey Alex, landed at gate B12!",
                    timestampMillis = 1_733_549_100_000L,
                    messageType = ChatMessageType.TEXT.name,
                    photoTransferId = "ph_0123456789",
                    photoFileSizeBytes = 245_760L,
                    photoState = PhotoTransferState.COMPLETED.name,
                    photoMimeType = "image/jpeg",
                    mediaFileId = "ph_0123456789",
                    deliveryStatus = MessageDeliveryStatus.DELIVERED.name,
                    deliveredAtMillis = 1_733_549_100_500L,
                    seenAtMillis = null
                ),
                BackupMessageRecord(
                    id = "missed_call_55",
                    peerKey = "online_998877665544",
                    senderId = "online_998877665544",
                    text = "Missed voice call",
                    isOutgoing = false,
                    timestampMillis = 1_733_549_500_000L,
                    messageType = ChatMessageType.MISSED_VOICE_CALL.name,
                    deliveryStatus = MessageDeliveryStatus.SEEN.name,
                    seenAtMillis = 1_733_549_600_000L
                )
            )
        )

        val encodedJson = BackupSnapshotCodec.encode(original)
        val decoded = BackupSnapshotCodec.decode(encodedJson)
        assertEquals(original, decoded)

        // End-to-end encrypted round-trip of the serialized snapshot
        val salt = BackupCrypto.generateSalt()
        val key = BackupCrypto.deriveKey("layover-e2ee-test", salt)
        val (iv, ciphertext) = BackupCrypto.encrypt(encodedJson.toByteArray(Charsets.UTF_8), key)
        val decryptedJson = String(BackupCrypto.decrypt(ciphertext, iv, key), Charsets.UTF_8)
        val restored = BackupSnapshotCodec.decode(decryptedJson)
        assertEquals(original, restored)
        assertEquals("ph_0123456789", restored.messages[1].mediaFileId)
        assertEquals(MessageDeliveryStatus.SEEN.name, restored.messages[0].deliveryStatus)
    }

    @Test
    fun snapshotCodec_sanitizeMediaFileId_handlesPathsAndSpecialChars() {
        assertEquals(
            "ph_a1b2c3d4e5",
            BackupSnapshotCodec.sanitizeMediaFileId("/data/user/0/com.intj.layover/files/layover_photos/ph_a1b2c3d4e5.jpg")
        )
        assertEquals(
            "photo-123_abc",
            BackupSnapshotCodec.sanitizeMediaFileId("""C:\files\layover_photos\photo-123_abc.jpeg""")
        )
        assertEquals(
            "cleanid_99",
            BackupSnapshotCodec.sanitizeMediaFileId("clean id!@#_99.png")
        )
        assertNull(BackupSnapshotCodec.sanitizeMediaFileId("   "))
        assertNull(BackupSnapshotCodec.sanitizeMediaFileId(null))
    }

    @Test
    fun apiClient_parsesChatBackupResponses() {
        val uploadIsoBody = """{"ok":true,"onlineId":"A1B2C3D4E5F6","version":1,"updatedAt":"2026-12-07T08:15:30.000Z"}"""
        val parsedIsoMillis = LayoverApiClient.parseUploadChatBackupResponse(uploadIsoBody)
        assertTrue(parsedIsoMillis > 1_700_000_000_000L)

        val uploadNumericBody = """{"ok":true,"updatedAt":1733550000123}"""
        assertEquals(1_733_550_000_123L, LayoverApiClient.parseUploadChatBackupResponse(uploadNumericBody))

        val downloadBody = """
            {
              "onlineId": "A1B2C3D4E5F6",
              "encryptedPayload": "ZW5jcnlwdGVk",
              "iv": "MTJieXRlaXZ2",
              "salt": "MTZieXRlc2FsdDE2",
              "version": 1,
              "updatedAt": "2026-12-07T08:15:30.000Z"
            }
        """.trimIndent()
        val parsed = LayoverApiClient.parseDownloadChatBackupResponse(downloadBody)
        assertEquals("A1B2C3D4E5F6", parsed.onlineId)
        assertEquals("ZW5jcnlwdGVk", parsed.encryptedPayload)
        assertEquals("MTJieXRlaXZ2", parsed.iv)
        assertEquals("MTZieXRlc2FsdDE2", parsed.salt)
        assertEquals(1, parsed.version)
        assertEquals(parsedIsoMillis, parsed.updatedAtMillis)
    }

    @Test
    fun formatBackupTimestamp_formatsNullTodayAndYesterday() {
        val tz = TimeZone.getTimeZone("UTC")
        val nowCal = Calendar.getInstance(tz, Locale.US).apply {
            set(2026, Calendar.DECEMBER, 7, 14, 30, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val todayBackupCal = Calendar.getInstance(tz, Locale.US).apply {
            set(2026, Calendar.DECEMBER, 7, 9, 5, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val yesterdayBackupCal = Calendar.getInstance(tz, Locale.US).apply {
            set(2026, Calendar.DECEMBER, 6, 21, 45, 0)
            set(Calendar.MILLISECOND, 0)
        }

        assertEquals(
            "Not backed up yet",
            formatBackupTimestamp(null, nowMillis = nowCal.timeInMillis, timeZone = tz, locale = Locale.US)
        )
        assertEquals(
            "Last backed up: today at 09:05",
            formatBackupTimestamp(todayBackupCal.timeInMillis, nowMillis = nowCal.timeInMillis, timeZone = tz, locale = Locale.US)
        )
        assertEquals(
            "Last backed up: yesterday at 21:45",
            formatBackupTimestamp(yesterdayBackupCal.timeInMillis, nowMillis = nowCal.timeInMillis, timeZone = tz, locale = Locale.US)
        )
    }

    @Test
    fun postLoginRoomRehydration_afterLogoutClear_repopulatesInMemoryMessagesAndPhotos() {
        // 1. Simulate logout clearing in-memory UI state and alias registry within the same app process
        PeerAliasRegistry.clear()
        val loggedOutState = LayoverAppRuntime.buildLoggedOutUiState(
            current = LayoverUiState(),
            localDeviceId = "dev_local9999"
        )
        assertTrue(loggedOutState.chatMessages.isEmpty())
        assertTrue(loggedOutState.nearbyPeers.isEmpty())

        // 2. Simulate restored Room entities written by restoreBackupOnOtpLogin()
        val restoredPeers = listOf(
            KnownPeerEntity(
                peerId = "dev_alex1234",
                displayName = "Alex",
                handle = "dev_alex1234",
                gender = "MALE",
                age = 28,
                status = ConnectionStatus.ACCEPTED.name,
                onlineKey = "alex_99",
                onlinePublicKey = "ALEX_PUB_KEY",
                lastInteractionMillis = 1_733_560_500_000L
            ),
            KnownPeerEntity(
                peerId = "peer_online_maya_42",
                displayName = "Maya",
                handle = "peer_online_maya_42",
                gender = "FEMALE",
                age = 25,
                status = ConnectionStatus.ACCEPTED.name,
                onlineKey = "maya_42",
                lastInteractionMillis = 1_733_560_200_000L
            )
        )
        val restoredMessages = listOf(
            ChatMessageEntity(
                id = "msg_1",
                peerKey = "peer_online_alex_99",
                senderId = "user",
                text = "Welcome back!",
                isOutgoing = true,
                timestampMillis = 1_733_560_100_000L,
                deliveryStatus = MessageDeliveryStatus.SEEN.name,
                deliveredAtMillis = 1_733_560_101_000L,
                seenAtMillis = 1_733_560_102_000L
            ),
            ChatMessageEntity(
                id = "photo_ph_abc123",
                peerKey = "dev_alex1234",
                senderId = "dev_alex1234",
                text = "",
                isOutgoing = false,
                timestampMillis = 1_733_560_300_000L,
                photoTransferId = "ph_abc123",
                photoFileSizeBytes = 102_400L,
                photoLocalFilePath = "/data/user/0/com.intj.layover/files/layover_photos/ph_abc123.jpg",
                photoState = PhotoTransferState.COMPLETED.name,
                photoMimeType = "image/jpeg",
                deliveryStatus = MessageDeliveryStatus.DELIVERED.name
            ),
            ChatMessageEntity(
                id = "msg_maya_1",
                peerKey = "peer_online_maya_42",
                senderId = "peer_online_maya_42",
                text = "See you at gate 4!",
                isOutgoing = false,
                timestampMillis = 1_733_560_200_000L,
                deliveryStatus = MessageDeliveryStatus.DELIVERED.name
            )
        )

        // 3. Rehydrate in-memory state from restored Room snapshot
        val rehydrated = LayoverAppRuntime.rehydrateRoomSnapshotIntoMemory(
            currentChatMessages = loggedOutState.chatMessages,
            roomPeers = restoredPeers,
            roomMessages = restoredMessages
        )

        assertTrue(rehydrated.messagesChanged)
        assertEquals(2, rehydrated.peerCount)
        assertEquals(3, rehydrated.messageCount)
        assertTrue(rehydrated.conversationCount >= 2)

        // Both the message stored under alias "peer_online_alex_99" and the photo stored under "dev_alex1234"
        // are immediately accessible in the canonical "dev_alex1234" bucket for ChatScreen
        val alexMessages = rehydrated.mergedChatMessages["dev_alex1234"]
        assertEquals(2, alexMessages?.size)
        assertEquals("msg_1", alexMessages?.get(0)?.id)
        assertEquals(MessageDeliveryStatus.SEEN, alexMessages?.get(0)?.deliveryStatus)
        assertEquals("photo_ph_abc123", alexMessages?.get(1)?.id)
        assertEquals(
            "/data/user/0/com.intj.layover/files/layover_photos/ph_abc123.jpg",
            alexMessages?.get(1)?.photoAttachment?.localFilePath
        )
        assertEquals(PhotoTransferState.COMPLETED, alexMessages?.get(1)?.photoAttachment?.state)

        // Maya's conversation is also populated immediately
        val mayaMessages = rehydrated.mergedChatMessages["peer_online_maya_42"]
        assertEquals(1, mayaMessages?.size)
        assertEquals("See you at gate 4!", mayaMessages?.first()?.text)

        // Aliases were re-linked cleanly after logout cleared PeerAliasRegistry
        assertTrue(PeerAliasRegistry.resolveAliases("dev_alex1234").contains("peer_online_alex_99"))
    }

    @Test
    fun backupRestoreNormalization_mergesSplitDeviceIdConversationsSharingSameOnlineId() {
        PeerAliasRegistry.clear()

        // Same peer ("alex_99") interacted before reinstall (dev_old1111), over online relay
        // (peer_online_alex_99), and after reinstall (dev_new2222)
        val splitPeers = listOf(
            KnownPeerEntity(
                peerId = "dev_old1111",
                displayName = "Alex",
                handle = "dev_old1111",
                gender = "MALE",
                age = 28,
                status = ConnectionStatus.ACCEPTED.name,
                onlineKey = "alex_99",
                lastInteractionMillis = 1_733_550_000_000L
            ),
            KnownPeerEntity(
                peerId = "peer_online_alex_99",
                displayName = "Alex",
                handle = "peer_online_alex_99",
                status = ConnectionStatus.ACCEPTED.name,
                onlineKey = "ALEX_99",
                lastInteractionMillis = 1_733_555_000_000L
            ),
            KnownPeerEntity(
                peerId = "dev_new2222",
                displayName = "Alex",
                handle = "dev_new2222",
                gender = "MALE",
                age = 28,
                status = ConnectionStatus.ACCEPTED.name,
                onlineKey = "alex_99",
                onlinePublicKey = "ALEX_PUB_LATEST",
                lastInteractionMillis = 1_733_560_000_000L
            )
        )
        val splitMessages = listOf(
            ChatMessageEntity(
                id = "msg_before_reinstall",
                peerKey = "dev_old1111",
                senderId = "dev_old1111",
                text = "Message before deviceId changed",
                isOutgoing = false,
                timestampMillis = 1_733_550_001_000L,
                deliveryStatus = MessageDeliveryStatus.DELIVERED.name
            ),
            ChatMessageEntity(
                id = "msg_online_relay",
                peerKey = "peer_online_alex_99",
                senderId = "user",
                text = "Message sent over mobile data",
                isOutgoing = true,
                timestampMillis = 1_733_555_001_000L,
                deliveryStatus = MessageDeliveryStatus.SEEN.name
            ),
            ChatMessageEntity(
                id = "msg_after_reinstall",
                peerKey = "dev_new2222",
                senderId = "dev_new2222",
                text = "Message after deviceId changed",
                isOutgoing = false,
                timestampMillis = 1_733_560_001_000L,
                deliveryStatus = MessageDeliveryStatus.DELIVERED.name
            )
        )

        val normalized = BackupSnapshotNormalizer.normalize(splitPeers, splitMessages)
        assertEquals("Three split peer rows should merge into one canonical peer", 1, normalized.peers.size)
        assertEquals("dev_new2222", normalized.peers.first().peerId)
        assertEquals("alex_99", normalized.peers.first().onlineKey)
        assertEquals("ALEX_PUB_LATEST", normalized.peers.first().onlinePublicKey)
        assertEquals(1, normalized.mergedConversations)
        assertEquals(3, normalized.messages.size)
        assertTrue(normalized.messages.all { it.peerKey == "dev_new2222" })

        // Rehydration should also expose all 3 messages in chronological order under the canonical key
        val rehydrated = LayoverAppRuntime.rehydrateRoomSnapshotIntoMemory(
            currentChatMessages = emptyMap(),
            roomPeers = splitPeers,
            roomMessages = splitMessages
        )
        assertEquals(1, rehydrated.peerCount)
        assertEquals(1, rehydrated.conversationCount)
        assertEquals(3, rehydrated.messageCount)
        val mergedList = rehydrated.mergedChatMessages["dev_new2222"]
        assertEquals(
            listOf("msg_before_reinstall", "msg_online_relay", "msg_after_reinstall"),
            mergedList?.map { it.id }
        )
        assertTrue(PeerAliasRegistry.resolveAliases("dev_new2222").contains("dev_old1111"))
    }

    @Test
    fun backupExportAndRestore_mixedPeerAliasesAndChangedLocalDeviceId_restoresSentAndReceivedInSingleConversation() {
        PeerAliasRegistry.clear()

        val oldLocalDeviceId = "dev_local_before_logout"
        val newLocalDeviceId = "dev_local_after_relogin"
        val peerDevId = "dev_peer_old"
        val peerInstanceHex = LayoverBlePayloadEncoder.getInstanceIdHex(peerDevId)
        val peerMac = "AA:BB:CC:DD:EE:FF"

        // Live BLE session knew the peer's MAC, 8-hex key, dev_ ID, and online alias before logout
        PeerAliasRegistry.linkAliases(listOf(peerDevId, peerMac, "peer_online_alex_99"))

        val rawPeers = listOf(
            KnownPeerEntity(
                peerId = peerDevId,
                displayName = "Alex",
                handle = peerDevId,
                gender = "MALE",
                age = 28,
                status = ConnectionStatus.ACCEPTED.name,
                onlineKey = "alex_99",
                onlinePublicKey = "ALEX_PUB_KEY",
                lastInteractionMillis = 1_733_560_500_000L
            ),
            KnownPeerEntity(
                peerId = "peer_online_alex_99",
                displayName = "Alex",
                handle = "peer_online_alex_99",
                status = ConnectionStatus.ACCEPTED.name,
                onlineKey = "ALEX_99",
                lastInteractionMillis = 1_733_560_100_000L
            )
        )

        val rawMessages = listOf(
            ChatMessageEntity(
                id = "msg_sent_mac",
                peerKey = peerMac,
                senderId = oldLocalDeviceId,
                text = "Sent while MAC was active",
                isOutgoing = true,
                isFromMe = true,
                timestampMillis = 1_733_560_001_000L,
                deliveryStatus = MessageDeliveryStatus.SEEN.name
            ),
            ChatMessageEntity(
                id = "msg_recv_dev",
                peerKey = peerDevId,
                senderId = peerDevId,
                text = "Reply over BLE",
                isOutgoing = false,
                isFromMe = false,
                timestampMillis = 1_733_560_002_000L,
                deliveryStatus = MessageDeliveryStatus.DELIVERED.name
            ),
            ChatMessageEntity(
                id = "msg_sent_online",
                peerKey = "peer_online_alex_99",
                senderId = "user",
                text = "Sent over online relay",
                isOutgoing = true,
                isFromMe = true,
                timestampMillis = 1_733_560_003_000L,
                deliveryStatus = MessageDeliveryStatus.DELIVERED.name
            ),
            ChatMessageEntity(
                id = "msg_sent_hex",
                peerKey = peerInstanceHex,
                senderId = oldLocalDeviceId,
                text = "Sent keyed by 8-hex BLE key",
                isOutgoing = true,
                isFromMe = true,
                timestampMillis = 1_733_560_004_000L,
                deliveryStatus = MessageDeliveryStatus.SENT.name
            ),
            ChatMessageEntity(
                id = "msg_recv_online",
                peerKey = "peer_online_alex_99",
                senderId = "peer_online_alex_99",
                text = "Reply over mobile data",
                isOutgoing = false,
                isFromMe = false,
                timestampMillis = 1_733_560_005_000L,
                deliveryStatus = MessageDeliveryStatus.DELIVERED.name
            )
        )

        // 1. Export: normalize before encoding, verify explicit isFromMe in JSON, encrypt & decrypt
        val normalizedExport = BackupSnapshotNormalizer.normalize(
            peers = rawPeers,
            messages = rawMessages,
            currentLocalDeviceId = oldLocalDeviceId
        )
        assertEquals(1, normalizedExport.peers.size)
        assertEquals(1, normalizedExport.mergedConversations)
        assertEquals(3, normalizedExport.sentCount)
        assertEquals(2, normalizedExport.receivedCount)

        val exportSnapshot = BackupSnapshot(
            peers = normalizedExport.peers.map { BackupPeerRecord.fromEntity(it) },
            messages = normalizedExport.messages.map { BackupMessageRecord.fromEntity(it) }
        )
        val encodedJson = BackupSnapshotCodec.encode(exportSnapshot)
        assertTrue("Backup JSON must explicitly serialize isFromMe", encodedJson.contains("\"isFromMe\":true"))
        assertTrue("Backup JSON must explicitly serialize isFromMe=false", encodedJson.contains("\"isFromMe\":false"))

        val keyBytes = BackupCrypto.generateRandomKeyBytes()
        val (iv, ciphertext) = BackupCrypto.encrypt(encodedJson.toByteArray(Charsets.UTF_8), keyBytes)

        // 2. Simulate full logout clearing aliases and changing local deviceId on re-login
        PeerAliasRegistry.clear()
        val loggedOutState = LayoverAppRuntime.buildLoggedOutUiState(
            current = LayoverUiState(),
            localDeviceId = newLocalDeviceId
        )
        assertTrue(loggedOutState.chatMessages.isEmpty())

        // 3. Decrypt, decode, normalize on restore, and rehydrate into memory with the NEW local deviceId
        val decryptedJson = String(BackupCrypto.decrypt(ciphertext, iv, keyBytes), Charsets.UTF_8)
        val decodedSnapshot = BackupSnapshotCodec.decode(decryptedJson)
        val restoredNormalized = BackupSnapshotNormalizer.normalize(
            peers = decodedSnapshot.peers.map { it.toEntity() },
            messages = decodedSnapshot.messages.map { it.toEntity() },
            currentLocalDeviceId = newLocalDeviceId
        )
        assertEquals(1, restoredNormalized.peers.size)
        assertEquals(1, restoredNormalized.mergedConversations)
        assertEquals(5, restoredNormalized.messages.size)
        assertEquals(3, restoredNormalized.sentCount)
        assertEquals(2, restoredNormalized.receivedCount)

        val rehydrated = LayoverAppRuntime.rehydrateRoomSnapshotIntoMemory(
            currentChatMessages = loggedOutState.chatMessages,
            roomPeers = restoredNormalized.peers,
            roomMessages = restoredNormalized.messages,
            currentLocalDeviceId = newLocalDeviceId
        )

        assertEquals(1, rehydrated.peerCount)
        assertEquals("Sent and received messages must merge into exactly 1 conversation", 1, rehydrated.conversationCount)
        assertEquals(5, rehydrated.messageCount)
        assertEquals(3, rehydrated.sentCount)
        assertEquals(2, rehydrated.receivedCount)

        val canonicalPeerId = rehydrated.hydratedPeers.first().id
        val convo = rehydrated.mergedChatMessages[canonicalPeerId]
        assertEquals(
            listOf("msg_sent_mac", "msg_recv_dev", "msg_sent_online", "msg_sent_hex", "msg_recv_online"),
            convo?.map { it.id }
        )
        assertEquals(
            listOf(true, false, true, true, false),
            convo?.map { it.isOutgoing }
        )
        // Sent messages whose old senderId was a rotated local dev_* ID are remapped to the new local deviceId
        assertEquals(newLocalDeviceId, convo?.get(0)?.senderId)
        assertEquals("user", convo?.get(2)?.senderId)
        assertEquals(newLocalDeviceId, convo?.get(3)?.senderId)
    }

    @Test
    fun backupRestore_legacySnapshotWithOrphanedMacSentMessages_selfHealsIntoSingleConversation() {
        PeerAliasRegistry.clear()

        // Legacy backup JSON without isFromMe field, where sent messages were previously written under an orphaned MAC
        val legacyJson = """
            {
              "version": 1,
              "createdAtMillis": 1733560999000,
              "peers": [
                {"peerId":"dev_peer_1","displayName":"Alex","handle":"dev_peer_1","status":"ACCEPTED","onlineKey":"alex_99","lastInteractionMillis":1733560500000},
                {"peerId":"peer_online_alex_99","displayName":"Alex","handle":"peer_online_alex_99","status":"ACCEPTED","onlineKey":"alex_99","lastInteractionMillis":1733560200000}
              ],
              "messages": [
                {"id":"m_sent_legacy","peerKey":"11:22:33:44:55:66","senderId":"user","text":"Hey!","isOutgoing":true,"timestampMillis":1733560100000,"deliveryStatus":"SEEN"},
                {"id":"m_recv_legacy","peerKey":"dev_peer_1","senderId":"dev_peer_1","text":"Hi back!","isOutgoing":false,"timestampMillis":1733560200000,"deliveryStatus":"DELIVERED"}
              ]
            }
        """.trimIndent()

        val decoded = BackupSnapshotCodec.decode(legacyJson)
        val normalized = BackupSnapshotNormalizer.normalize(
            peers = decoded.peers.map { it.toEntity() },
            messages = decoded.messages.map { it.toEntity() },
            currentLocalDeviceId = "dev_new_local_after_reinstall"
        )

        assertEquals(1, normalized.peers.size)
        assertEquals(1, normalized.mergedConversations)
        assertEquals(2, normalized.messages.size)
        assertEquals(1, normalized.sentCount)
        assertEquals(1, normalized.receivedCount)
        assertTrue(normalized.messages.all { it.peerKey == "dev_peer_1" })
        assertTrue(normalized.messages[0].isFromMe && normalized.messages[0].isOutgoing)
        assertFalse(normalized.messages[1].isFromMe || normalized.messages[1].isOutgoing)
    }
}
