package com.intj.layover

import com.intj.layover.ble.LayoverAppRuntime
import com.intj.layover.calling.DialTargetValidationResult
import com.intj.layover.calling.IceCandidateBuffer
import com.intj.layover.calling.OnlineIdentity
import com.intj.layover.calling.OnlineIdentityRules
import com.intj.layover.calling.RemoteIceCandidateData
import com.intj.layover.calling.SignalingConnectionState
import com.intj.layover.calling.SignalingEvent
import com.intj.layover.calling.SignalingJsonCodec
import com.intj.layover.calling.SignalingSocket
import com.intj.layover.calling.SignalingSocketCallbacks
import com.intj.layover.calling.SignalingSocketFactory
import com.intj.layover.calling.SignalingTypes
import com.intj.layover.calling.SignalingWebSocketClient
import com.intj.layover.calling.UsernameValidationResult
import com.intj.layover.calling.WebRtcIceConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

@OptIn(ExperimentalCoroutinesApi::class)
class OnlineVoiceCallingTest {

    @Test
    fun normalizeUsernameAndGenerateOnlineKey_matchesContractRegex() {
        assertEquals("balajie", OnlineIdentityRules.normalizeUsername("BalajiE"))
        assertEquals("alex_rivera", OnlineIdentityRules.normalizeUsername("  Alex Rivera!  "))
        assertEquals("user_42", OnlineIdentityRules.normalizeUsername("User---42"))

        val fixedRandom = object : Random() {
            override fun nextInt(bound: Int): Int = 948120
        }
        val generated = OnlineIdentityRules.generateOnlineKey("BalajiE", fixedRandom)
        assertEquals("balajie_948120", generated)
        assertTrue(OnlineIdentityRules.isValidOnlineKey(generated))

        val zeroPaddedRandom = object : Random() {
            override fun nextInt(bound: Int): Int = 42
        }
        val padded = OnlineIdentityRules.generateOnlineKey("BalajiE", zeroPaddedRandom)
        assertEquals("balajie_000042", padded)
        assertTrue(OnlineIdentityRules.isValidOnlineKey(padded))
    }

    @Test
    fun usernameAndDialTargetValidation_rejectsEmptyInvalidAndSelfDial() {
        assertTrue(OnlineIdentityRules.validateUsername("   ") is UsernameValidationResult.Invalid)
        assertTrue(OnlineIdentityRules.validateUsername("!!!@@@") is UsernameValidationResult.Invalid)
        assertTrue(OnlineIdentityRules.validateUsername("BalajiE") is UsernameValidationResult.Valid)

        assertTrue(
            OnlineIdentityRules.validateDialTarget("", "balajie_948120") is DialTargetValidationResult.Invalid
        )
        assertTrue(
            OnlineIdentityRules.validateDialTarget("bad format!", "balajie_948120") is DialTargetValidationResult.Invalid
        )
        assertTrue(
            OnlineIdentityRules.validateDialTarget("abc", "balajie_948120") is DialTargetValidationResult.Invalid
        )
        assertTrue(
            OnlineIdentityRules.validateDialTarget("balajie_948120", "balajie_948120") is DialTargetValidationResult.Invalid
        )
        assertTrue(
            OnlineIdentityRules.validateDialTarget("BALAJIE_948120", "balajie_948120") is DialTargetValidationResult.Invalid
        )

        val valid = OnlineIdentityRules.validateDialTarget("  Alex_123456 ", "balajie_948120")
        assertTrue(valid is DialTargetValidationResult.Valid)
        assertEquals("alex_123456", (valid as DialTargetValidationResult.Valid).normalizedTargetKey)

        val validServerId = OnlineIdentityRules.validateDialTarget("  A1B2C3D4E5F6 ", "balajie_948120")
        assertTrue(validServerId is DialTargetValidationResult.Valid)
        assertEquals("a1b2c3d4e5f6", (validServerId as DialTargetValidationResult.Valid).normalizedTargetKey)
    }

    @Test
    fun signalingJsonCodec_encodesAndParsesServerContractFrames() {
        val regJson = JSONObject(
            SignalingJsonCodec.encodeRegister(
                onlineKey = "balajie_948120",
                username = "BalajiE",
                publicKey = "PUB_KEY_B64"
            )
        )
        assertEquals("REGISTER", regJson.getString("type"))
        assertEquals("balajie_948120", regJson.getString("online_key"))
        assertEquals("BalajiE", regJson.getString("username"))
        assertEquals("PUB_KEY_B64", regJson.getString("public_key"))

        val inviteJson = JSONObject(
            SignalingJsonCodec.encodeCallInvite(
                to = "alex_123456",
                sdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\n",
                callerUsername = "BalajiE"
            )
        )
        assertEquals("CALL_INVITE", inviteJson.getString("type"))
        assertEquals("alex_123456", inviteJson.getString("to"))
        assertTrue(inviteJson.getString("sdp").startsWith("v=0"))

        val iceJson = JSONObject(
            SignalingJsonCodec.encodeIceCandidate(
                to = "alex_123456",
                candidate = "candidate:1 1 UDP 2122252543 10.0.0.2 50000 typ relay",
                sdpMid = "0",
                sdpMLineIndex = 0
            )
        )
        assertEquals("ICE_CANDIDATE", iceJson.getString("type"))
        assertEquals("alex_123456", iceJson.getString("to"))
        assertEquals("0", iceJson.getString("sdpMid"))
        assertEquals(0, iceJson.getInt("sdpMLineIndex"))

        val regOk = SignalingJsonCodec.parseIncoming(
            """{"type":"REGISTER_RESULT","ok":true,"online_key":"balajie_948120"}"""
        ) as SignalingEvent.RegisterResult
        assertTrue(regOk.ok)
        assertEquals("balajie_948120", regOk.onlineKey)
        assertFalse(regOk.isKeyCollision)

        val collision = SignalingJsonCodec.parseIncoming(
            """{"type":"REGISTER_RESULT","ok":false,"reason":"KEY_COLLISION","message":"Key already belongs to another user"}"""
        ) as SignalingEvent.RegisterResult
        assertFalse(collision.ok)
        assertTrue(collision.isKeyCollision)

        val offline = SignalingJsonCodec.parseIncoming(
            """{"type":"SIGNAL_FAILED","to":"alex_123456","signalType":"CALL_INVITE","reason":"PEER_OFFLINE"}"""
        ) as SignalingEvent.SignalFailed
        assertTrue(offline.isPeerOffline)
        assertEquals("alex_123456", offline.to)
        assertEquals(SignalingTypes.CALL_INVITE, offline.signalType)

        val incomingInvite = SignalingJsonCodec.parseIncoming(
            """{"type":"CALL_INVITE","from":"alex_123456","sdp":"v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111"}"""
        ) as SignalingEvent.CallInvite
        assertEquals("alex_123456", incomingInvite.from)
        assertTrue(incomingInvite.sdp.contains("m=audio"))
    }

    @Test
    fun simulatedKeyCollision_regeneratesSixDigitSuffixAndSucceedsOnRetry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val fakeFactory = FakeSocketFactory()

        var regeneratedCount = 0
        val client = SignalingWebSocketClient(
            scope = scope,
            socketFactory = fakeFactory,
            onKeyCollision = { collidedKey ->
                regeneratedCount += 1
                val nextKey = OnlineIdentityRules.generateDifferentOnlineKey(
                    username = "BalajiE",
                    collidedKey = collidedKey,
                    random = Random(42L + regeneratedCount)
                )
                OnlineIdentity("BalajiE", nextKey, "PUB_KEY_1")
            }
        )

        val initialIdentity = OnlineIdentity("BalajiE", "balajie_111111", "PUB_KEY_1")
        client.connect("wss://providers-carbon-crimes-operation.trycloudflare.com", initialIdentity)

        val socket = fakeFactory.lastSocket
        assertNotNull(socket)
        fakeFactory.lastCallbacks!!.onOpen(socket!!)

        assertEquals(1, socket.sentFrames.size)
        val firstRegister = JSONObject(socket.sentFrames[0])
        assertEquals("REGISTER", firstRegister.getString("type"))
        assertEquals("balajie_111111", firstRegister.getString("online_key"))

        // Simulate MySQL KEY_COLLISION response from server.js
        fakeFactory.lastCallbacks!!.onMessage(
            socket,
            """{"type":"REGISTER_RESULT","ok":false,"reason":"KEY_COLLISION","message":"online_key already registered to another user"}"""
        )
        advanceUntilIdle()

        assertEquals(1, regeneratedCount)
        assertEquals(2, socket.sentFrames.size)
        val retryRegister = JSONObject(socket.sentFrames[1])
        val retriedKey = retryRegister.getString("online_key")
        assertNotEquals("balajie_111111", retriedKey)
        assertTrue(OnlineIdentityRules.isValidOnlineKey(retriedKey))
        assertTrue(retriedKey.startsWith("balajie_"))

        // Server accepts retried key
        fakeFactory.lastCallbacks!!.onMessage(
            socket,
            """{"type":"REGISTER_RESULT","ok":true,"online_key":"$retriedKey"}"""
        )
        advanceUntilIdle()

        val state = client.connectionState.value
        assertTrue(state is SignalingConnectionState.Registered)
        assertEquals(retriedKey, (state as SignalingConnectionState.Registered).onlineKey)
    }

    @Test
    fun keyCollision_stopsAfterThreeRetriesAndEntersErrorState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val fakeFactory = FakeSocketFactory()
        var retries = 0

        val client = SignalingWebSocketClient(
            scope = scope,
            socketFactory = fakeFactory,
            onKeyCollision = { collidedKey ->
                retries += 1
                OnlineIdentity(
                    "BalajiE",
                    OnlineIdentityRules.generateDifferentOnlineKey("BalajiE", collidedKey, Random(retries.toLong())),
                    "PUB"
                )
            }
        )

        client.connect("wss://providers-carbon-crimes-operation.trycloudflare.com", OnlineIdentity("BalajiE", "balajie_100001", "PUB"))
        val socket = fakeFactory.lastSocket!!
        fakeFactory.lastCallbacks!!.onOpen(socket)

        repeat(4) {
            fakeFactory.lastCallbacks!!.onMessage(
                socket,
                """{"type":"REGISTER_RESULT","ok":false,"reason":"KEY_COLLISION"}"""
            )
            advanceUntilIdle()
        }

        assertEquals(SignalingWebSocketClient.MAX_COLLISION_RETRIES, retries)
        assertTrue(client.connectionState.value is SignalingConnectionState.Error)
    }

    @Test
    fun websocketDrop_triggersExponentialBackoffReconnectAndReRegister() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val fakeFactory = FakeSocketFactory()

        val client = SignalingWebSocketClient(
            scope = scope,
            socketFactory = fakeFactory,
            onKeyCollision = { null },
            initialBackoffMs = 1_000L,
            maxBackoffMs = 8_000L
        )

        val identity = OnlineIdentity("BalajiE", "balajie_948120", "PUB")
        client.connect("wss://providers-carbon-crimes-operation.trycloudflare.com", identity)
        val firstSocket = fakeFactory.lastSocket!!
        fakeFactory.lastCallbacks!!.onOpen(firstSocket)
        fakeFactory.lastCallbacks!!.onMessage(
            firstSocket,
            """{"type":"REGISTER_RESULT","ok":true,"online_key":"balajie_948120"}"""
        )
        assertTrue(client.isRegistered())

        // Simulate abrupt connection drop (e.g. Wi-Fi -> mobile data switch)
        fakeFactory.lastCallbacks!!.onFailure(firstSocket, "Software caused connection abort")
        assertTrue(client.connectionState.value is SignalingConnectionState.Reconnecting)

        advanceTimeBy(1_001L)
        advanceUntilIdle()

        assertEquals(2, fakeFactory.openCount)
        val secondSocket = fakeFactory.lastSocket!!
        fakeFactory.lastCallbacks!!.onOpen(secondSocket)
        assertEquals(1, secondSocket.sentFrames.size)
        assertEquals("REGISTER", JSONObject(secondSocket.sentFrames[0]).getString("type"))
    }

    @Test
    fun websocketNetworkSwitch_forceClosesStaleSocketAndImmediatelyReRegisters() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val fakeFactory = FakeSocketFactory()

        val client = SignalingWebSocketClient(
            scope = scope,
            socketFactory = fakeFactory,
            onKeyCollision = { null }
        )

        val identity = OnlineIdentity("BalajiE", "balajie_948120", "PUB")
        client.connect("wss://providers-carbon-crimes-operation.trycloudflare.com", identity)
        val wifiSocket = fakeFactory.lastSocket!!
        fakeFactory.lastCallbacks!!.onOpen(wifiSocket)
        fakeFactory.lastCallbacks!!.onMessage(
            wifiSocket,
            """{"type":"REGISTER_RESULT","ok":true,"online_key":"balajie_948120"}"""
        )
        assertTrue(client.isRegistered())

        // Record initial Wi-Fi network
        client.onNetworkEvent(
            networkHandle = 101L,
            transportSignature = "WIFI|v=true",
            reason = "onAvailable",
            nowMillis = 10_000L
        )
        assertEquals(1, fakeFactory.openCount)

        // Switch from Wi-Fi to Mobile Data while old socket still appears Registered
        client.onNetworkEvent(
            networkHandle = 202L,
            transportSignature = "CELLULAR|v=true",
            reason = "onCapabilitiesChanged",
            nowMillis = 15_000L
        )
        assertTrue("Stale Wi-Fi socket must be force-closed on network switch", wifiSocket.closed)
        assertEquals(2, fakeFactory.openCount)

        val cellularSocket = fakeFactory.lastSocket!!
        fakeFactory.lastCallbacks!!.onOpen(cellularSocket)
        assertEquals(1, cellularSocket.sentFrames.size)
        assertEquals("REGISTER", JSONObject(cellularSocket.sentFrames[0]).getString("type"))
    }

    @Test
    fun backgroundServiceEligibility_staysTrueWithBluetoothOffWhenLoggedIn() {
        // Logged in with online session -> stays eligible even when Bluetooth is OFF (isBleDiscoveryEligible = false)
        assertTrue(
            LayoverAppRuntime.evaluateBackgroundListeningEligibility(
                isSetupComplete = true,
                hasValidOnlineSession = true,
                isBleDiscoveryEligible = false
            )
        )
        // Logged out -> must NOT stay eligible
        assertFalse(
            LayoverAppRuntime.evaluateBackgroundListeningEligibility(
                isSetupComplete = false,
                hasValidOnlineSession = true,
                isBleDiscoveryEligible = true
            )
        )
        // Logged in without online session yet, BLE active -> still eligible
        assertTrue(
            LayoverAppRuntime.evaluateBackgroundListeningEligibility(
                isSetupComplete = true,
                hasValidOnlineSession = false,
                isBleDiscoveryEligible = true
            )
        )
        // Logged in with neither online session nor BLE -> not eligible
        assertFalse(
            LayoverAppRuntime.evaluateBackgroundListeningEligibility(
                isSetupComplete = true,
                hasValidOnlineSession = false,
                isBleDiscoveryEligible = false
            )
        )
    }

    @Test
    fun websocketKeepalive_sendsPeriodicPingAndReconnectsIfPongMissed() = runTest {
        val fakeFactory = FakeSocketFactory()
        val client = SignalingWebSocketClient(
            scope = backgroundScope,
            socketFactory = fakeFactory,
            onKeyCollision = { null },
            keepaliveIntervalMs = 5_000L
        )

        val identity = OnlineIdentity("BalajiE", "balajie_948120", "PUB")
        client.connect("wss://providers-carbon-crimes-operation.trycloudflare.com", identity)
        val firstSocket = fakeFactory.lastSocket!!
        fakeFactory.lastCallbacks!!.onOpen(firstSocket)
        fakeFactory.lastCallbacks!!.onMessage(
            firstSocket,
            """{"type":"REGISTER_RESULT","ok":true,"online_key":"balajie_948120"}"""
        )
        assertTrue(client.isRegistered())
        assertEquals(1, firstSocket.sentFrames.size)

        // First keepalive interval sends PING
        advanceTimeBy(5_001L)
        assertEquals(2, firstSocket.sentFrames.size)
        assertEquals("PING", JSONObject(firstSocket.sentFrames[1]).getString("type"))

        // Server responds PONG -> socket remains healthy
        fakeFactory.lastCallbacks!!.onMessage(firstSocket, """{"type":"PONG"}""")
        advanceTimeBy(5_000L)
        assertEquals(3, firstSocket.sentFrames.size)
        assertEquals("PING", JSONObject(firstSocket.sentFrames[2]).getString("type"))
        assertEquals(1, fakeFactory.openCount)

        // No PONG arrives before the next keepalive tick -> stale socket is force-closed & reconnected
        advanceTimeBy(5_000L)
        assertTrue("Stale socket without PONG must be closed", firstSocket.closed)
        assertEquals(2, fakeFactory.openCount)

        client.disconnect()
    }

    @Test
    fun iceServerConfig_includesStunAndTurnUdpTcpWhenCredentialsProvided() {
        val specs = WebRtcIceConfig.buildIceServerSpecs(
            stunUrl = "stun:stun.l.google.com:19302",
            turnUdpUrl = "turn:global.relay.metered.ca:443?transport=udp",
            turnTcpUrl = "turn:global.relay.metered.ca:443?transport=tcp",
            turnUsername = "test_user",
            turnPassword = "test_password"
        )
        assertEquals(3, specs.size)
        assertEquals("stun:stun.l.google.com:19302", specs[0].uri)
        assertFalse(specs[0].isTurn)
        assertTrue(specs[1].isTurn)
        assertTrue(specs[1].uri.contains("transport=udp"))
        assertEquals("test_user", specs[1].username)
        assertTrue(specs[2].isTurn)
        assertTrue(specs[2].uri.contains("transport=tcp"))

        val stunOnly = WebRtcIceConfig.buildIceServerSpecs(
            stunUrl = "stun:stun.l.google.com:19302",
            turnUdpUrl = "turn:global.relay.metered.ca:443?transport=udp",
            turnTcpUrl = "turn:global.relay.metered.ca:443?transport=tcp",
            turnUsername = "",
            turnPassword = ""
        )
        assertEquals(1, stunOnly.size)
    }

    @Test
    fun iceCandidateBuffer_queuesUntilRemoteDescriptionReadyThenDrainsInOrder() {
        val buffer = IceCandidateBuffer()
        val delivered = mutableListOf<RemoteIceCandidateData>()

        val c1 = RemoteIceCandidateData("0", 0, "candidate:1 typ srflx")
        val c2 = RemoteIceCandidateData("0", 0, "candidate:2 typ relay")
        val c3 = RemoteIceCandidateData("0", 0, "candidate:3 typ host")

        buffer.enqueueOrDeliver(c1) { delivered.add(it) }
        buffer.enqueueOrDeliver(c2) { delivered.add(it) }
        assertEquals(0, delivered.size)
        assertEquals(2, buffer.pendingCount())

        val drainedCount = buffer.markRemoteDescriptionReadyAndDrain { delivered.add(it) }
        assertEquals(2, drainedCount)
        assertEquals(listOf(c1, c2), delivered)
        assertEquals(0, buffer.pendingCount())

        buffer.enqueueOrDeliver(c3) { delivered.add(it) }
        assertEquals(listOf(c1, c2, c3), delivered)
    }

    @Test
    fun profileSyncWireFrame_encodesAndDecodesInternalOnlineKeyBackwardsCompatibly() {
        val encoded = com.intj.layover.p2p.WireFrameCodec.encodeProfileSync(
            senderId = "dev_a1b2c3d4",
            displayName = "BalajiE",
            gender = com.intj.layover.model.GenderOption.MALE,
            age = 27,
            compactAvatarBytes = null,
            onlineKey = "balajie_948120"
        )
        val decoded = com.intj.layover.p2p.WireFrameCodec.decodeFrame(encoded)
            as com.intj.layover.p2p.WireFrame.ProfileSync
        assertEquals("dev_a1b2c3d4", decoded.senderId)
        assertEquals("BalajiE", decoded.displayName)
        assertEquals("balajie_948120", decoded.onlineKey)

        // Legacy 6-part PROFILE_SYNC without onlineKey still decodes cleanly
        val legacyEncoded = "PROFILE_SYNC|dev_11223344|Alex|MALE|28|"
        val legacyDecoded = com.intj.layover.p2p.WireFrameCodec.decodeFrame(legacyEncoded)
            as com.intj.layover.p2p.WireFrame.ProfileSync
        assertEquals("dev_11223344", legacyDecoded.senderId)
        assertEquals("Alex", legacyDecoded.displayName)
        assertEquals(null, legacyDecoded.onlineKey)
    }

    @Test
    fun buildConfigSignalingUrl_usesActiveWssCloudflareTunnel() {
        assertEquals(
            "wss://providers-carbon-crimes-operation.trycloudflare.com",
            BuildConfig.LAYOVER_SIGNALING_URL
        )
        assertTrue(BuildConfig.LAYOVER_SIGNALING_URL.startsWith("wss://"))
        assertTrue(OnlineIdentityRules.isValidSignalingUrl(BuildConfig.LAYOVER_SIGNALING_URL))
    }

    @Test
    fun resolveEffectiveSignalingUrl_ignoresStaleTryCloudflareOverride_andKeepsCustomServer() {
        val activeDefault = BuildConfig.LAYOVER_SIGNALING_URL
        val staleQuickTunnel = "wss://old-expired-tunnel-host.trycloudflare.com"
        assertEquals(
            activeDefault,
            OnlineIdentityRules.resolveEffectiveSignalingUrl(staleQuickTunnel, activeDefault)
        )
        assertEquals(
            activeDefault,
            OnlineIdentityRules.resolveEffectiveSignalingUrl("", activeDefault)
        )
        assertEquals(
            "wss://signaling.custom-layover.example.com",
            OnlineIdentityRules.resolveEffectiveSignalingUrl(
                "wss://signaling.custom-layover.example.com",
                activeDefault
            )
        )
    }

    private class FakeSignalingSocket : SignalingSocket {
        val sentFrames = mutableListOf<String>()
        var closed = false
        override fun send(text: String): Boolean {
            sentFrames.add(text)
            return true
        }

        override fun close(code: Int, reason: String): Boolean {
            closed = true
            return true
        }

        override fun cancel() {
            closed = true
        }
    }

    private class FakeSocketFactory : SignalingSocketFactory {
        var openCount = 0
        var lastSocket: FakeSignalingSocket? = null
        var lastCallbacks: SignalingSocketCallbacks? = null

        override fun open(url: String, callbacks: SignalingSocketCallbacks): SignalingSocket {
            openCount += 1
            val s = FakeSignalingSocket()
            lastSocket = s
            lastCallbacks = callbacks
            return s
        }
    }
}
