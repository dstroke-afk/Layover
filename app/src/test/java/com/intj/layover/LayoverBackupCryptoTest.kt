package com.intj.layover

import com.intj.layover.backup.BackupCrypto
import com.intj.layover.backup.BackupMessageRecord
import com.intj.layover.backup.BackupPeerRecord
import com.intj.layover.backup.BackupSnapshot
import com.intj.layover.backup.BackupSnapshotCodec
import com.intj.layover.calling.LayoverApiClient
import com.intj.layover.model.ChatMessageType
import com.intj.layover.model.ConnectionStatus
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
}
