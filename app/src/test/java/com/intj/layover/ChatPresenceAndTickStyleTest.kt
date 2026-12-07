package com.intj.layover

import androidx.compose.ui.graphics.Color
import com.intj.layover.ble.LayoverAppRuntime
import com.intj.layover.ble.LayoverAppRuntime.Companion.ExplicitPeerPresenceState
import com.intj.layover.calling.OnlineChatEnvelopeKind
import com.intj.layover.calling.SignalingEvent
import com.intj.layover.calling.SignalingJsonCodec
import com.intj.layover.model.MessageDeliveryStatus
import com.intj.layover.model.PeerPresence
import com.intj.layover.p2p.WireFrame
import com.intj.layover.p2p.WireFrameCodec
import com.intj.layover.ui.screens.BUBBLE_BORDER_SUBTLE
import com.intj.layover.ui.screens.BUBBLE_REPLY_BG
import com.intj.layover.ui.screens.BUBBLE_TEXT_PRIMARY
import com.intj.layover.ui.screens.BUBBLE_TIMESTAMP_GRAY
import com.intj.layover.ui.screens.RECEIVED_BUBBLE_BG
import com.intj.layover.ui.screens.SEEN_TICK_BLUE
import com.intj.layover.ui.screens.SENT_BUBBLE_BG
import com.intj.layover.ui.screens.TICK_GRAY
import com.intj.layover.ui.screens.formatLastSeen
import com.intj.layover.ui.screens.outgoingDeliveryTickTint
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

class ChatPresenceAndTickStyleTest {

    private val testZone = ZoneId.of("Asia/Kolkata")
    private val testLocale = Locale.US

    private fun epochMillis(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long {
        return ZonedDateTime.of(year, month, day, hour, minute, 0, 0, testZone)
            .toInstant()
            .toEpochMilli()
    }

    @Test
    fun formatLastSeen_sameCalendarDay_usesToday24HourFormat() {
        val nowMillis = epochMillis(2026, 12, 6, 18, 30)
        val earlierToday = epochMillis(2026, 12, 6, 16, 58)
        val morningToday = epochMillis(2026, 12, 6, 7, 5)

        assertEquals(
            "last seen today at 16:58",
            formatLastSeen(earlierToday, nowMillis = nowMillis, zoneId = testZone, locale = testLocale)
        )
        assertEquals(
            "last seen today at 07:05",
            formatLastSeen(morningToday, nowMillis = nowMillis, zoneId = testZone, locale = testLocale)
        )
    }

    @Test
    fun formatLastSeen_yesterday_usesYesterday24HourFormat() {
        val nowMillis = epochMillis(2026, 12, 6, 10, 0)
        val yesterdayEvening = epochMillis(2026, 12, 5, 22, 15)

        assertEquals(
            "last seen yesterday at 22:15",
            formatLastSeen(yesterdayEvening, nowMillis = nowMillis, zoneId = testZone, locale = testLocale)
        )
    }

    @Test
    fun formatLastSeen_olderDate_usesDdMmmAt24HourFormat() {
        val nowMillis = epochMillis(2026, 12, 6, 18, 30)
        val twoDaysAgo = epochMillis(2026, 12, 4, 16, 58)
        val lastMonth = epochMillis(2026, 11, 2, 9, 4)

        assertEquals(
            "last seen 04 Dec at 16:58",
            formatLastSeen(twoDaysAgo, nowMillis = nowMillis, zoneId = testZone, locale = testLocale)
        )
        assertEquals(
            "last seen 02 Nov at 09:04",
            formatLastSeen(lastMonth, nowMillis = nowMillis, zoneId = testZone, locale = testLocale)
        )
    }

    @Test
    fun formatLastSeen_nullOrNonPositive_returnsOffline() {
        val nowMillis = epochMillis(2026, 12, 6, 18, 30)

        assertEquals(
            "offline",
            formatLastSeen(null, nowMillis = nowMillis, zoneId = testZone, locale = testLocale)
        )
        assertEquals(
            "offline",
            formatLastSeen(0L, nowMillis = nowMillis, zoneId = testZone, locale = testLocale)
        )
        assertEquals(
            "offline",
            formatLastSeen(-1_000L, nowMillis = nowMillis, zoneId = testZone, locale = testLocale)
        )
    }

    @Test
    fun outgoingDeliveryTickTint_andBubblePalette_matchExactSpec() {
        assertEquals(Color(0xFFD9FDD3), SENT_BUBBLE_BG)
        assertEquals(Color(0xFFFFFFFF), RECEIVED_BUBBLE_BG)
        assertEquals(Color(0x1F000000), BUBBLE_BORDER_SUBTLE)
        assertEquals(Color(0xFF111B21), BUBBLE_TEXT_PRIMARY)
        assertEquals(Color(0xFF667781), BUBBLE_TIMESTAMP_GRAY)
        assertEquals(Color(0x14000000), BUBBLE_REPLY_BG)

        assertEquals(Color(0xFF667781), TICK_GRAY)
        assertEquals(Color(0xFF53BDEB), SEEN_TICK_BLUE)

        assertEquals(Color(0xFF667781), outgoingDeliveryTickTint(MessageDeliveryStatus.SENDING))
        assertEquals(Color(0xFF667781), outgoingDeliveryTickTint(MessageDeliveryStatus.SENT))
        assertEquals(Color(0xFF667781), outgoingDeliveryTickTint(MessageDeliveryStatus.DELIVERED))
        assertEquals(Color(0xFF53BDEB), outgoingDeliveryTickTint(MessageDeliveryStatus.SEEN))
    }

    @Test
    fun resolvePeerPresence_withoutExplicitForegroundSignal_isNeverOnline() {
        val now = 1_765_000_000_000L
        val knownLastInteraction = now - 5_000L

        // Even with a very recent KnownPeerEntity interaction (or passive BLE scan/GATT reachability),
        // absence of an explicit foreground presence state must NOT mark the peer online.
        val passiveOnly = LayoverAppRuntime.resolvePeerPresence(
            explicitState = null,
            previousPresence = null,
            knownPeerLastInteractionMillis = knownLastInteraction,
            nowMillis = now
        )
        assertFalse(passiveOnly.isOnline)
        assertEquals(knownLastInteraction, passiveOnly.lastSeenMillis)

        val neverSeen = LayoverAppRuntime.resolvePeerPresence(
            explicitState = null,
            previousPresence = null,
            knownPeerLastInteractionMillis = null,
            nowMillis = now
        )
        assertFalse(neverSeen.isOnline)
        assertNull(neverSeen.lastSeenMillis)
    }

    @Test
    fun peerPresence_wireFrameAndSignalingCodec_roundTripOnlineAndOffline() {
        val tsOnline = 1_765_000_123_456L
        val tsOffline = 1_765_000_145_000L

        // BLE/GATT WireFrameCodec round-trip
        val bleOnlineEncoded = WireFrameCodec.encodePeerPresence("dev_alice", isOnline = true, timestampMillis = tsOnline)
        assertEquals("PEER_PRESENCE|dev_alice|1|$tsOnline", bleOnlineEncoded)
        val bleOnlineDecoded = WireFrameCodec.decodeFrame(bleOnlineEncoded)
        assertTrue(bleOnlineDecoded is WireFrame.PeerPresence)
        bleOnlineDecoded as WireFrame.PeerPresence
        assertEquals("dev_alice", bleOnlineDecoded.senderId)
        assertTrue(bleOnlineDecoded.isOnline)
        assertEquals(tsOnline, bleOnlineDecoded.timestampMillis)

        val bleOfflineEncoded = WireFrameCodec.encodePeerPresence("dev_alice", isOnline = false, timestampMillis = tsOffline)
        assertEquals("PEER_PRESENCE|dev_alice|0|$tsOffline", bleOfflineEncoded)
        val bleOfflineDecoded = WireFrameCodec.decodeFrame(bleOfflineEncoded)
        assertTrue(bleOfflineDecoded is WireFrame.PeerPresence)
        bleOfflineDecoded as WireFrame.PeerPresence
        assertEquals("dev_alice", bleOfflineDecoded.senderId)
        assertFalse(bleOfflineDecoded.isOnline)
        assertEquals(tsOffline, bleOfflineDecoded.timestampMillis)

        // SignalingWS SignalingJsonCodec round-trip
        val wsOnlineRaw = SignalingJsonCodec.encodeOnlineChatEnvelope(
            to = "bob_222222",
            kind = OnlineChatEnvelopeKind.PEER_PRESENCE,
            msgId = "pres_on_1",
            isOnline = true,
            timestampMillis = tsOnline
        )
        val wsOnlineForwarded = JSONObject(wsOnlineRaw).apply { put("from", "alice_111111") }.toString()
        val wsOnlineEvent = SignalingJsonCodec.parseIncoming(wsOnlineForwarded)
        assertTrue(wsOnlineEvent is SignalingEvent.OnlineChatEnvelope)
        wsOnlineEvent as SignalingEvent.OnlineChatEnvelope
        assertEquals("alice_111111", wsOnlineEvent.from)
        assertEquals(OnlineChatEnvelopeKind.PEER_PRESENCE, wsOnlineEvent.kind)
        assertEquals(true, wsOnlineEvent.isOnline)
        assertEquals(tsOnline, wsOnlineEvent.timestampMillis)

        val wsOfflineRaw = SignalingJsonCodec.encodeOnlineChatEnvelope(
            to = "bob_222222",
            kind = OnlineChatEnvelopeKind.PEER_PRESENCE,
            msgId = "pres_off_2",
            isOnline = false,
            timestampMillis = tsOffline
        )
        val wsOfflineForwarded = JSONObject(wsOfflineRaw).apply { put("from", "alice_111111") }.toString()
        val wsOfflineEvent = SignalingJsonCodec.parseIncoming(wsOfflineForwarded)
        assertTrue(wsOfflineEvent is SignalingEvent.OnlineChatEnvelope)
        wsOfflineEvent as SignalingEvent.OnlineChatEnvelope
        assertEquals(OnlineChatEnvelopeKind.PEER_PRESENCE, wsOfflineEvent.kind)
        assertEquals(false, wsOfflineEvent.isOnline)
        assertEquals(tsOffline, wsOfflineEvent.timestampMillis)
    }

    @Test
    fun resolvePeerPresence_explicitOnlineThenOffline_flipsAndPreservesLastSeen() {
        val tOnline = 1_765_000_000_000L
        val tOffline = tOnline + 12_000L

        val online = LayoverAppRuntime.resolvePeerPresence(
            explicitState = ExplicitPeerPresenceState(
                isExplicitlyOnline = true,
                lastForegroundOnlineMillis = tOnline,
                lastPresenceUpdateMillis = tOnline
            ),
            previousPresence = null,
            knownPeerLastInteractionMillis = tOnline - 60_000L,
            nowMillis = tOnline + 5_000L
        )
        assertTrue(online.isOnline)
        assertEquals(tOnline, online.lastSeenMillis)

        val offline = LayoverAppRuntime.resolvePeerPresence(
            explicitState = ExplicitPeerPresenceState(
                isExplicitlyOnline = false,
                lastForegroundOnlineMillis = tOffline,
                lastPresenceUpdateMillis = tOffline
            ),
            previousPresence = online,
            knownPeerLastInteractionMillis = tOnline - 60_000L,
            nowMillis = tOffline + 1_000L
        )
        assertFalse(offline.isOnline)
        assertEquals(tOffline, offline.lastSeenMillis)
    }

    @Test
    fun resolvePeerPresence_ttlExpiryOver35Seconds_flipsToOfflineAndPreservesLastSeen() {
        val tHeartbeat = 1_765_000_000_000L
        val explicitState = ExplicitPeerPresenceState(
            isExplicitlyOnline = true,
            lastForegroundOnlineMillis = tHeartbeat,
            lastPresenceUpdateMillis = tHeartbeat
        )

        // Exactly at 35s TTL boundary -> still online
        val atTtlBoundary = LayoverAppRuntime.resolvePeerPresence(
            explicitState = explicitState,
            previousPresence = null,
            knownPeerLastInteractionMillis = tHeartbeat - 120_000L,
            nowMillis = tHeartbeat + LayoverAppRuntime.PRESENCE_ONLINE_TTL_MS
        )
        assertTrue(atTtlBoundary.isOnline)
        assertEquals(tHeartbeat, atTtlBoundary.lastSeenMillis)

        // 1ms past 35s TTL without heartbeat (e.g., force-killed app) -> offline, preserves lastSeenMillis
        val expired = LayoverAppRuntime.resolvePeerPresence(
            explicitState = explicitState,
            previousPresence = atTtlBoundary,
            knownPeerLastInteractionMillis = tHeartbeat - 120_000L,
            nowMillis = tHeartbeat + LayoverAppRuntime.PRESENCE_ONLINE_TTL_MS + 1L
        )
        assertFalse(expired.isOnline)
        assertEquals(tHeartbeat, expired.lastSeenMillis)
    }

    @Test
    fun mutedPeer_neverResolvesOnline_andSuppressesOutboundOnlineSignals() {
        val now = 1_765_000_000_000L
        val freshOnlineState = ExplicitPeerPresenceState(
            isExplicitlyOnline = true,
            lastForegroundOnlineMillis = now - 2_000L,
            lastPresenceUpdateMillis = now - 2_000L
        )

        val mutedPresence = LayoverAppRuntime.resolvePeerPresence(
            explicitState = freshOnlineState,
            previousPresence = PeerPresence(isOnline = true, lastSeenMillis = now - 2_000L),
            knownPeerLastInteractionMillis = now - 60_000L,
            nowMillis = now,
            isPeerMuted = true
        )
        assertFalse(mutedPresence.isOnline)
        assertEquals(now - 2_000L, mutedPresence.lastSeenMillis)

        // Outbound presence policy: suppress online=true for muted peers, allow offline=false on mute
        assertFalse(
            LayoverAppRuntime.shouldSendPresenceUpdate(
                isOnline = true,
                isPeerMuted = true,
                isPeerBlockedOrBlockedBy = false
            )
        )
        assertTrue(
            LayoverAppRuntime.shouldSendPresenceUpdate(
                isOnline = false,
                isPeerMuted = true,
                isPeerBlockedOrBlockedBy = false
            )
        )
        // Blocked peers suppress both online and offline presence signals
        assertFalse(
            LayoverAppRuntime.shouldSendPresenceUpdate(
                isOnline = true,
                isPeerMuted = false,
                isPeerBlockedOrBlockedBy = true
            )
        )
        assertFalse(
            LayoverAppRuntime.shouldSendPresenceUpdate(
                isOnline = false,
                isPeerMuted = false,
                isPeerBlockedOrBlockedBy = true
            )
        )
    }
}
