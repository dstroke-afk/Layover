package com.intj.layover

import com.intj.layover.ble.BleProximityTransport
import com.intj.layover.ble.GattSessionManager
import com.intj.layover.model.GenderOption
import com.intj.layover.model.UserProfile
import com.intj.layover.p2p.WireFrame
import com.intj.layover.p2p.WireFrameCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedDeque

class PeerAvatarGattSyncTest {

    @Test
    fun buildFramedAvatarPayload_includesLengthPrefixAndNeverReturns4BytesWhenAvatarPresent() {
        val sampleAvatar = ByteArray(3_200) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val framed = GattSessionManager.buildFramedAvatarPayload(sampleAvatar)

        assertTrue("Framed avatar payload must exceed 4 bytes when avatar exists", framed.size > 4)
        assertEquals(4 + sampleAvatar.size, framed.size)
        val headerLength = ByteBuffer.wrap(framed, 0, 4).int
        assertEquals(sampleAvatar.size, headerLength)
        assertArrayEquals(sampleAvatar, framed.copyOfRange(4, framed.size))

        val emptyFramed = GattSessionManager.buildFramedAvatarPayload(null)
        assertEquals(4, emptyFramed.size)
        assertEquals(0, ByteBuffer.wrap(emptyFramed, 0, 4).int)

        val zeroLenFramed = GattSessionManager.buildFramedAvatarPayload(ByteArray(0))
        assertEquals(4, zeroLenFramed.size)
        assertEquals(0, ByteBuffer.wrap(zeroLenFramed, 0, 4).int)
    }

    @Test
    fun computeAvatarReadChunkSize_respectsNegotiatedClientMtu() {
        assertEquals(500, GattSessionManager.computeAvatarReadChunkSize(null))
        assertEquals(500, GattSessionManager.computeAvatarReadChunkSize(517))
        assertEquals(246, GattSessionManager.computeAvatarReadChunkSize(247))
        assertEquals(22, GattSessionManager.computeAvatarReadChunkSize(23))
        assertEquals(GattSessionManager.MIN_SAFE_GATT_CHUNK_BYTES, GattSessionManager.computeAvatarReadChunkSize(18))
    }

    @Test
    fun profileSync_roundTripsCompactAvatarBytesAndOnlineIdentityWithinGattFrameLimit() {
        val compactAvatar = ByteArray(4_800) { idx -> ((idx * 17 + 3) and 0xFF).toByte() }
        val encoded = WireFrameCodec.encodeProfileSync(
            senderId = "dev_a1b2c3d4",
            displayName = "Alex",
            gender = GenderOption.MALE,
            age = 27,
            compactAvatarBytes = compactAvatar,
            onlineKey = "ab12cd34ef56",
            onlinePublicKey = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtestPubKey"
        )

        val wireSize = encoded.toByteArray(Charsets.UTF_8).size
        assertTrue(
            "PROFILE_SYNC with compact avatar ($wireSize B) must fit within GATT MAX_OUTBOUND_FRAME_BYTES",
            wireSize < GattSessionManager.MAX_OUTBOUND_FRAME_BYTES
        )
        assertTrue(GattSessionManager.isAllowedOutboundFrame(encoded))

        val decoded = WireFrameCodec.decodeFrame(encoded) as? WireFrame.ProfileSync
        assertNotNull(decoded)
        decoded!!
        assertEquals("dev_a1b2c3d4", decoded.senderId)
        assertEquals("Alex", decoded.displayName)
        assertEquals(GenderOption.MALE, decoded.gender)
        assertEquals(27, decoded.age)
        assertEquals("ab12cd34ef56", decoded.onlineKey)
        assertEquals("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtestPubKey", decoded.onlinePublicKey)
        assertNotNull(decoded.compactAvatarBase64)
        val decodedAvatarBytes = Base64.getDecoder().decode(decoded.compactAvatarBase64)
        assertArrayEquals(compactAvatar, decodedAvatarBytes)
    }

    @Test
    fun profileSyncWithCompactAvatar_reassemblesCleanlyAcrossGattChunks() {
        val compactAvatar = ByteArray(5_120) { idx -> ((idx * 13 + 5) and 0xFF).toByte() }
        val rawFrame = WireFrameCodec.encodeProfileSync(
            senderId = "dev_caller01",
            displayName = "Balazs",
            gender = GenderOption.MALE,
            age = 30,
            compactAvatarBytes = compactAvatar,
            onlineKey = "112233445566"
        )
        val payload = rawFrame.toByteArray(Charsets.UTF_8)
        val fullPacket = ByteBuffer.allocate(4 + payload.size).putInt(payload.size).put(payload).array()

        // Simulate Android 13 client receiving 244-byte GATT chunks over an active chat session.
        val chunks = GattSessionManager.chunkGattPacket(fullPacket, maxChunkSize = 244)
        assertTrue("Expected multi-chunk GATT transfer", chunks.size > 10)

        val receiveBuffer = mutableListOf<Byte>()
        val completedFrames = mutableListOf<String>()
        var now = 1_000L
        for (chunk in chunks) {
            val (frames, resetReason) = GattSessionManager.reassembleIncomingChunk(
                buffer = receiveBuffer,
                data = chunk,
                lastAppendMs = now,
                nowMs = now + 10L
            )
            assertNull("Unexpected reassembly reset: $resetReason", resetReason)
            completedFrames.addAll(frames)
            now += 10L
        }

        assertEquals(1, completedFrames.size)
        val parsed = WireFrameCodec.decodeFrame(completedFrames.first()) as? WireFrame.ProfileSync
        assertNotNull(parsed)
        assertArrayEquals(compactAvatar, Base64.getDecoder().decode(parsed!!.compactAvatarBase64))
    }

    @Test
    fun enqueueOutboundFrame_deduplicatesProfileSyncAndPreservesKeyExchangePriority() {
        val queue = ConcurrentLinkedDeque<String>()
        val oldSync = WireFrameCodec.encodeProfileSync(
            senderId = "dev_11112222",
            displayName = "Old",
            gender = GenderOption.MALE,
            age = 25,
            compactAvatarBytes = byteArrayOf(1, 2, 3)
        )
        val newSync = WireFrameCodec.encodeProfileSync(
            senderId = "dev_11112222",
            displayName = "New",
            gender = GenderOption.MALE,
            age = 25,
            compactAvatarBytes = byteArrayOf(4, 5, 6, 7)
        )
        val keyExchange = "KEY_EXCHANGE|dev_11112222|PUBKEY|X25519|0|0"

        GattSessionManager.enqueueOutboundFrame(queue, oldSync)
        GattSessionManager.enqueueOutboundFrame(queue, newSync)
        GattSessionManager.enqueueOutboundFrame(queue, keyExchange)

        assertEquals(2, queue.size)
        assertEquals(keyExchange, queue.pollFirst())
        assertEquals(newSync, queue.pollFirst())
    }

    @Test
    fun resolveTransferableCompactAvatarBytes_prefersCompactAndFallsBackToDisplayBytes() {
        val compact = byteArrayOf(10, 20, 30, 40)
        val display = byteArrayOf(50, 60, 70, 80, 90)

        val withBoth = UserProfile(
            displayName = "Peer",
            avatarBytes = display,
            compactTransferAvatarBytes = compact
        )
        assertArrayEquals(compact, BleProximityTransport.resolveTransferableCompactAvatarBytes(withBoth))

        val displayOnly = UserProfile(
            displayName = "Peer",
            avatarBytes = display,
            compactTransferAvatarBytes = null
        )
        assertArrayEquals(display, BleProximityTransport.resolveTransferableCompactAvatarBytes(displayOnly))

        val neither = UserProfile(displayName = "Peer")
        assertNull(BleProximityTransport.resolveTransferableCompactAvatarBytes(neither))
    }
}
